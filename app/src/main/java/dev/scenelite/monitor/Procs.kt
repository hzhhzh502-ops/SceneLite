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

    /** 0 = 普通第三方应用；1 = 系统应用 / 当前前台；2 = 系统关键进程（停止风险高）。 */
    fun level(p: Proc, fg: String): Int {
        if (p.name in blockedNames || p.name.startsWith("/")) return 2
        if (p.uid < 10000 && p.pkg.isEmpty()) return 2
        if (p.pkg in protectedPkgs) return 2
        if (p.uid < 10000) return 1
        if (fg.isNotEmpty() && p.pkg == fg) return 1
        return 0
    }

    /** 清理后台时自动跳过的应用（只有 level 0 才会被批量清理）。 */
    fun cleanable(p: Proc, fg: String): Boolean = p.uid >= 10000 && p.pkg.isNotEmpty() && level(p, fg) == 0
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

    /** 冻结应用（pm disable）：应用从桌面消失、不能自启，可在进程页「已冻结」里解冻。 */
    fun freeze(pkg: String): Boolean {
        if (!pkgRe.matches(pkg)) return false
        val r = RootShell.run("pm disable $pkg 2>&1") ?: return false
        return r.contains("disabled", ignoreCase = true) || r.contains("new state", ignoreCase = true)
    }

    fun unfreeze(pkg: String): Boolean {
        if (!pkgRe.matches(pkg)) return false
        val r = RootShell.run("pm enable $pkg 2>&1") ?: return false
        return r.contains("enabled", ignoreCase = true) || r.contains("new state", ignoreCase = true)
    }
}

class ProcSampler(private val ctx: Context) {
    private var prevTicks = HashMap<Int, Long>()
    private var prevTime = 0L
    private val labels = HashMap<String, String>()
    private val pkgRe = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
    private val ignore = setOf("ps", "cat", "sh", "grep", "toybox", "echo")
    private val reWs = Regex("\\s+")
    private val reUid = Regex("u(\\d+)_(a|i)(\\d+)")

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
            val p = l.trim().split(reWs)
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
        val m = reUid.find(s)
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


/** 单个进程的详细信息（读自 /proc 下该 PID 的各个文件）。 */
data class ProcDetail(
    val pid: Int,
    val ppid: Int,
    val uid: Int,
    val name: String,
    val state: String,
    val rssKb: Long,
    val shrKb: Long,
    val swapKb: Long,
    val cmdline: String,
    val cpuset: String,
    val cgroup: String,
    val cpus: String,
    val oomAdj: String,
    val oomScoreAdj: String,
    val cpuAvg: Float,
    val threads: Int
)

data class ThreadInfo(val tid: Int, val name: String, val cpu: Float)

object ProcInspector {
    private val reWs = Regex("\\s+")

    private fun statusKb(status: String, key: String): Long {
        for (l in status.lineSequence()) {
            if (l.startsWith("$key:")) {
                return l.substring(key.length + 1).trim().split(reWs).firstOrNull()?.toLongOrNull() ?: 0L
            }
        }
        return 0L
    }

    private fun statusStr(status: String, key: String): String {
        for (l in status.lineSequence()) {
            if (l.startsWith("$key:")) return l.substring(key.length + 1).trim()
        }
        return ""
    }

    fun load(pid: Int): ProcDetail? {
        val out = RootShell.run(
            "P=$pid\n" +
                "echo '##STATUS'; cat /proc/\$P/status 2>/dev/null\n" +
                "echo '##CMD'; tr '\\0' ' ' < /proc/\$P/cmdline 2>/dev/null; echo\n" +
                "echo '##CPUSET'; cat /proc/\$P/cpuset 2>/dev/null\n" +
                "echo '##CGROUP'; cat /proc/\$P/cgroup 2>/dev/null\n" +
                "echo '##OOMADJ'; cat /proc/\$P/oom_adj 2>/dev/null\n" +
                "echo '##OOMSCORE'; cat /proc/\$P/oom_score_adj 2>/dev/null\n" +
                "echo '##STAT'; cat /proc/\$P/stat 2>/dev/null\n" +
                "echo '##UP'; cat /proc/uptime 2>/dev/null",
            8000
        ) ?: return null

        val sec = HashMap<String, StringBuilder>()
        var cur = ""
        for (l in out.lineSequence()) {
            if (l.startsWith("##")) { cur = l.substring(2).trim(); sec[cur] = StringBuilder(); continue }
            sec[cur]?.append(l)?.append('\n')
        }
        val status = sec["STATUS"]?.toString().orEmpty()
        if (status.isBlank()) return null

        // CPU(AVG)：进程累计 CPU 时间 / 进程已运行时间
        var avg = 0f
        val stat = sec["STAT"]?.toString().orEmpty().trim()
        val up = sec["UP"]?.toString().orEmpty().trim().split(reWs).firstOrNull()?.toFloatOrNull()
        val rp = stat.lastIndexOf(')')
        if (rp > 0 && rp + 2 <= stat.length && up != null) {
            val f = stat.substring(rp + 2).split(' ')
            if (f.size > 19) {
                val ticks = (f[11].toLongOrNull() ?: 0L) + (f[12].toLongOrNull() ?: 0L)
                val start = (f[19].toLongOrNull() ?: 0L) / 100f
                val alive = up - start
                if (alive > 0.5f) avg = ticks / 100f / alive * 100f
            }
        }

        val uidField = statusStr(status, "Uid").split(reWs).firstOrNull()?.toIntOrNull() ?: 0
        return ProcDetail(
            pid = pid,
            ppid = statusStr(status, "PPid").toIntOrNull() ?: 0,
            uid = uidField,
            name = statusStr(status, "Name"),
            state = statusStr(status, "State"),
            rssKb = statusKb(status, "VmRSS"),
            shrKb = statusKb(status, "RssFile") + statusKb(status, "RssShmem"),
            swapKb = statusKb(status, "VmSwap"),
            cmdline = sec["CMD"]?.toString().orEmpty().trim(),
            cpuset = sec["CPUSET"]?.toString().orEmpty().trim(),
            cgroup = sec["CGROUP"]?.toString().orEmpty().trim(),
            cpus = statusStr(status, "Cpus_allowed_list"),
            oomAdj = sec["OOMADJ"]?.toString().orEmpty().trim(),
            oomScoreAdj = sec["OOMSCORE"]?.toString().orEmpty().trim(),
            cpuAvg = avg,
            threads = statusStr(status, "Threads").toIntOrNull() ?: 0
        )
    }

    private fun readThreadTicks(pid: Int): Pair<Map<Int, Long>, Map<Int, String>> {
        val out = RootShell.run("cat /proc/$pid/task/*/stat 2>/dev/null", 8000)
            ?: return Pair(emptyMap(), emptyMap())
        val ticks = HashMap<Int, Long>()
        val names = HashMap<Int, String>()
        for (l in out.lineSequence()) {
            val lp = l.indexOf('(')
            val rp = l.lastIndexOf(')')
            if (lp <= 0 || rp < lp || rp + 2 > l.length) continue
            val tid = l.substring(0, lp).trim().toIntOrNull() ?: continue
            val f = l.substring(rp + 2).split(' ')
            if (f.size < 13) continue
            ticks[tid] = (f[11].toLongOrNull() ?: 0L) + (f[12].toLongOrNull() ?: 0L)
            names[tid] = l.substring(lp + 1, rp)
        }
        return Pair(ticks, names)
    }

    /** 采样两次（间隔 600ms）得到各线程当前 CPU 占用。 */
    fun threads(pid: Int): List<ThreadInfo> {
        val t0 = SystemClock.elapsedRealtime()
        val (a, names) = readThreadTicks(pid)
        if (a.isEmpty()) return emptyList()
        try { Thread.sleep(600) } catch (_: InterruptedException) {}
        val (b, names2) = readThreadTicks(pid)
        val dt = (SystemClock.elapsedRealtime() - t0) / 1000f
        val list = ArrayList<ThreadInfo>()
        for ((tid, t1) in b) {
            val t = a[tid] ?: continue
            val cpu = if (dt > 0.1f) (t1 - t) / dt else 0f
            list.add(ThreadInfo(tid, names2[tid] ?: names[tid] ?: "?", if (cpu < 0f) 0f else cpu))
        }
        list.sortByDescending { it.cpu }
        return list
    }
}
