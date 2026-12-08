package dev.scenelite.monitor

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings

data class Proc(
    val pid: Int,
    val uid: Int,
    val rssKb: Long,
    val name: String,
    val pkg: String,          // 非应用进程为空
    val label: String,
    val cpu: Float            // 占单核百分比，可超过 100
)

/** 进程保护：0 = 可操作，1 = 需二次确认，2 = 禁止。 */
object Guard {
    private val blockedNames = setOf(
        "system_server", "zygote", "zygote64", "init", "surfaceflinger", "servicemanager",
        "hwservicemanager", "vndservicemanager", "vold", "lmkd", "logd", "adbd", "netd",
        "installd", "keystore2", "audioserver", "cameraserver", "mediaserver", "statsd",
        "ueventd", "healthd", "su", "magiskd", "ksud", "apd"
    )
    private val basePkgs = setOf(
        "android", "com.android.systemui", "com.android.phone",
        "com.android.server.telecom", "com.android.providers.telephony"
    )
    @Volatile private var protectedPkgs: Set<String> = basePkgs

    @Suppress("DEPRECATION")
    fun refresh(ctx: Context) {
        val s = HashSet<String>(basePkgs)
        s.add(ctx.packageName)
        try {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val ri = ctx.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
            val p = ri?.activityInfo?.packageName
            if (p != null) s.add(p)
        } catch (_: Exception) {}
        try {
            val ime = Settings.Secure.getString(ctx.contentResolver, "default_input_method")
            if (ime != null) s.add(ime.substringBefore('/'))
        } catch (_: Exception) {}
        protectedPkgs = s
    }

    fun level(p: Proc, fg: String): Int {
        if (p.name in blockedNames || p.name.startsWith("/")) return 2
        if (p.uid < 10000 && p.pkg.isEmpty()) return 2
        if (p.pkg in protectedPkgs) return 2
        if (p.uid < 10000) return 1
        if (fg.isNotEmpty() && p.pkg == fg) return 1
        return 0
    }
}

object ProcActions {
    private val pkgRe = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")

    fun forceStop(pkg: String): Boolean {
        if (!pkgRe.matches(pkg)) return false
        return RootShell.run("am force-stop $pkg 2>&1") != null
    }

    fun forceStopAll(pkgs: Collection<String>): Int {
        val ok = pkgs.filter { pkgRe.matches(it) }
        if (ok.isEmpty()) return 0
        val r = RootShell.run(ok.joinToString("\n") { "am force-stop $it 2>&1" }, 30000)
        return if (r == null) 0 else ok.size
    }

    fun kill(pid: Int): Boolean = RootShell.run("kill -9 $pid 2>&1") != null
}

class ProcSampler(private val ctx: Context) {
    private var prevTicks = HashMap<Int, Long>()
    private var prevTime = 0L
    private val labels = HashMap<String, String>()
    private val pkgRe = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
    private val ignore = setOf("ps", "cat", "sh", "grep", "toybox", "echo")

    /** 需要 root；失败返回 null。 */
    fun sample(): List<Proc>? {
        val out = RootShell.run(
            "ps -A -o PID,UID,RSS,NAME 2>/dev/null || ps -A -o PID,UID,RSS,ARGS 2>/dev/null\n" +
                "echo '##STAT'\n" +
                "cat /proc/[0-9]*/stat 2>/dev/null",
            10000
        ) ?: return null
        val now = SystemClock.elapsedRealtime()

        val psLines = ArrayList<String>()
        val ticks = HashMap<Int, Long>()
        var inStat = false
        for (l in out.lineSequence()) {
            if (l == "##STAT") { inStat = true; continue }
            if (!inStat) { psLines.add(l); continue }
            val sp = l.indexOf(' ')
            val rp = l.lastIndexOf(')')
            if (sp <= 0 || rp < 0 || rp + 2 > l.length) continue
            val pid = l.substring(0, sp).toIntOrNull() ?: continue
            val rest = l.substring(rp + 2).split(' ')
            if (rest.size < 13) continue
            ticks[pid] = (rest[11].toLongOrNull() ?: 0L) + (rest[12].toLongOrNull() ?: 0L)
        }

        val dt = (now - prevTime) / 1000f
        val result = ArrayList<Proc>()
        for (l in psLines) {
            val p = l.trim().split(Regex("\\s+"))
            if (p.size < 4) continue
            val pid = p[0].toIntOrNull() ?: continue          // 跳过表头
            val rss = p[2].toLongOrNull() ?: continue
            if (rss <= 0L) continue
            val name = p[3]
            if (name in ignore || name.startsWith("[")) continue
            val uid = parseUid(p[1])
            val base = name.substringBefore(':')
            val pkg = if (pkgRe.matches(base)) base else ""
            val old = prevTicks[pid]
            val cur = ticks[pid]
            val cpu = if (old != null && cur != null && prevTime > 0 && dt > 0.2f) (cur - old) / dt else 0f
            result.add(Proc(pid, uid, rss, name, pkg, if (pkg.isNotEmpty()) labelOf(pkg) else name, if (cpu < 0f) 0f else cpu))
        }
        prevTicks = ticks
        prevTime = now
        return result
    }

    private fun parseUid(s: String): Int {
        s.toIntOrNull()?.let { return it % 100000 }
        val m = Regex("u(\\d+)_(a|i)(\\d+)").find(s)
        if (m != null) {
            val base = if (m.groupValues[2] == "a") 10000 else 90000
            return base + (m.groupValues[3].toIntOrNull() ?: 0)
        }
        return when (s) { "root" -> 0; "system" -> 1000; "shell" -> 2000; else -> 1000 }
    }

    @Suppress("DEPRECATION")
    private fun labelOf(pkg: String): String = labels.getOrPut(pkg) {
        try {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            pkg
        }
    }
}
