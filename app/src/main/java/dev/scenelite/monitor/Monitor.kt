package dev.scenelite.monitor

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs
import kotlin.math.roundToInt

data class Core(val name: String, val usage: Int, val freqMhz: Int)

data class Snapshot(
    val rootOk: Boolean,
    val cpuTotal: Int,                       // -1 = 未知
    val cores: List<Core>,
    val gpuUsage: Int,                       // -1 = 未知
    val gpuFreqMhz: Int,                     // -1 = 未知
    val tempGroups: List<Pair<String, Float>>,
    val tempRaw: List<Pair<String, Float>>,
    val battTemp: Float,
    val battPct: Int,
    val charging: Boolean,
    val currentMa: Int,
    val voltageMv: Int,
    val powerW: Float,
    val fgPkg: String,
    val fgLabel: String,
    val fps: Int,                            // -1 = 未知/未测量
    val memUsedMb: Int,
    val memTotalMb: Int
)

/** 全局采样器：有监听者时每秒采样一次，没有则停止。 */
object Monitor {
    interface Listener { fun onSnapshot(s: Snapshot) }

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val fpsWanted = ConcurrentHashMap.newKeySet<String>()

    @Volatile var last: Snapshot? = null
        private set

    @Volatile private var token: Any? = null

    fun setFpsWanted(key: String, wanted: Boolean) {
        if (wanted) fpsWanted.add(key) else fpsWanted.remove(key)
    }

    fun addListener(ctx: Context, l: Listener) {
        listeners.add(l)
        start(ctx.applicationContext)
    }

    @Synchronized
    fun removeListener(l: Listener) {
        listeners.remove(l)
        if (listeners.isEmpty()) token = null
    }

    @Synchronized
    private fun start(app: Context) {
        if (token != null) return
        val my = Any()
        token = my
        Thread({
            val collector = Collector(app)
            while (token === my) {
                val t0 = SystemClock.elapsedRealtime()
                try {
                    val s = collector.sample(fpsWanted.isNotEmpty())
                    last = s
                    for (l in listeners) {
                        try { l.onSnapshot(s) } catch (_: Exception) {}
                    }
                } catch (_: Exception) {
                }
                val wait = 1000 - (SystemClock.elapsedRealtime() - t0)
                if (wait > 0) {
                    try { Thread.sleep(wait) } catch (_: InterruptedException) {}
                }
            }
        }, "scene-lite-monitor").apply { isDaemon = true; start() }
    }
}

private const val FAST_SCRIPT = """
grep -E '^cpu' /proc/stat 2>/dev/null
echo '##FREQ'
grep -H . /sys/devices/system/cpu/cpu[0-9]*/cpufreq/scaling_cur_freq 2>/dev/null
echo '##GPU'
grep -H . /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage /sys/class/kgsl/kgsl-3d0/gpubusy /sys/class/kgsl/kgsl-3d0/gpuclk /sys/class/kgsl/kgsl-3d0/devfreq/cur_freq /sys/class/kgsl/kgsl-3d0/clock_mhz 2>/dev/null
echo '##TEMP'
grep -H . /sys/class/thermal/thermal_zone*/temp 2>/dev/null
"""

private val TEMP_ORDER = listOf("CPU", "GPU", "NPU/DSP", "内存 DDR", "电池", "机身/外壳", "电源/充电", "基带/射频", "相机/视频")

class Collector(private val ctx: Context) {
    private val prev = HashMap<String, LongArray>()
    private val zoneTypes = HashMap<String, String>()
    private val fpsMeter = FpsMeter()
    private val labelCache = HashMap<String, String>()
    private var tick = 0
    private var fgPkg = ""
    private var fgLabel = ""
    private val fgRe = Regex("\\bu\\d+\\s+([A-Za-z][A-Za-z0-9_.]*)/")

    fun sample(wantFps: Boolean): Snapshot {
        tick++
        val out = RootShell.run(FAST_SCRIPT, 6000)
        val rootOk = out != null

        val sec = HashMap<String, MutableList<String>>()
        if (out != null) {
            var cur = "CPU"
            for (line in out.lineSequence()) {
                if (line.startsWith("##")) { cur = line.substring(2).trim(); continue }
                if (line.isBlank()) continue
                sec.getOrPut(cur) { ArrayList() }.add(line)
            }
        }

        // ---- CPU 频率 ----
        val freqs = HashMap<String, Int>()
        for (l in sec["FREQ"].orEmpty()) {
            val i = l.indexOf(':')
            if (i < 0) continue
            val v = l.substring(i + 1).trim().toLongOrNull() ?: continue
            val m = Regex("cpu(\\d+)/cpufreq").find(l.substring(0, i)) ?: continue
            freqs["cpu" + m.groupValues[1]] = (v / 1000).toInt()
        }

        // ---- CPU 占用（/proc/stat 差分）----
        var cpuTotal = -1
        val cores = ArrayList<Core>()
        for (l in sec["CPU"].orEmpty()) {
            val p = l.trim().split(Regex("\\s+"))
            val name = p[0]
            val v = p.drop(1).mapNotNull { it.toLongOrNull() }
            if (v.size < 5) continue
            val idle = v[3] + v[4]
            val total = v.take(8).sum()
            val old = prev[name]
            prev[name] = longArrayOf(total, idle)
            var u = 0
            if (old != null) {
                val dt = total - old[0]
                val di = idle - old[1]
                if (dt > 0) u = ((dt - di) * 100 / dt).toInt().coerceIn(0, 100)
            }
            if (name == "cpu") {
                if (old != null) cpuTotal = u
            } else {
                cores.add(Core(name, u, freqs[name] ?: 0))
            }
        }

        // ---- GPU（Adreno kgsl）----
        var gpuUsage = -1
        var gpuFreq = -1
        var busyA = -1L
        var busyB = -1L
        for (l in sec["GPU"].orEmpty()) {
            val i = l.indexOf(':')
            if (i < 0) continue
            val path = l.substring(0, i)
            val nums = Regex("-?\\d+").findAll(l.substring(i + 1)).map { it.value.toLong() }.toList()
            if (nums.isEmpty()) continue
            when {
                path.endsWith("gpu_busy_percentage") -> gpuUsage = nums[0].toInt().coerceIn(0, 100)
                path.endsWith("gpubusy") -> if (nums.size >= 2) { busyA = nums[0]; busyB = nums[1] }
                path.endsWith("gpuclk") || path.endsWith("cur_freq") ->
                    if (nums[0] > 0) gpuFreq = if (nums[0] >= 100000) (nums[0] / 1_000_000).toInt() else nums[0].toInt()
                path.endsWith("clock_mhz") -> if (nums[0] > 0) gpuFreq = nums[0].toInt()
            }
        }
        if (gpuUsage < 0 && busyB > 0) gpuUsage = (busyA * 100 / busyB).toInt().coerceIn(0, 100)

        // ---- 温度 ----
        if (rootOk && (zoneTypes.isEmpty() || tick % 60 == 0)) loadZoneTypes()
        val groupMax = HashMap<String, Float>()
        val raw = ArrayList<Pair<String, Float>>()
        for (l in sec["TEMP"].orEmpty()) {
            val m = Regex("thermal_zone(\\d+)/temp:(-?\\d+)").find(l) ?: continue
            val idx = m.groupValues[1]
            val rv = m.groupValues[2].toLong()
            val c = if (abs(rv) >= 1000) rv / 1000f else rv.toFloat()
            if (c < 1f || c > 150f) continue
            val type = zoneTypes[idx] ?: "zone$idx"
            raw.add(Pair(type, c))
            val g = groupOf(type)
            if (g != null) {
                val o = groupMax[g]
                if (o == null || c > o) groupMax[g] = c
            }
        }

        // ---- 电池 / 功耗（无需 root）----
        val bi = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val battTemp = (bi?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val level = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
        val scale = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val plugged = bi?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val voltMv = bi?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val curRaw = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        var curMa = 0
        if (curRaw != Int.MIN_VALUE) curMa = if (abs(curRaw) >= 20000) curRaw / 1000 else curRaw
        val powerW = abs(curMa) / 1000f * voltMv / 1000f
        if (battTemp > 0f) groupMax["电池"] = battTemp

        val groups = ArrayList<Pair<String, Float>>()
        for (g in TEMP_ORDER) {
            val v = groupMax[g]
            if (v != null) groups.add(Pair(g, v))
        }
        raw.sortByDescending { it.second }

        // ---- 前台应用 ----
        if (rootOk && (tick % 2 == 1 || fgPkg.isEmpty())) {
            val p = detectForeground()
            if (p.isNotEmpty() && p != fgPkg) { fgPkg = p; fgLabel = labelOf(p) }
        }

        // ---- 帧率 ----
        val fps = if (wantFps && rootOk && fgPkg.isNotEmpty()) fpsMeter.measure(fgPkg) else -1

        // ---- 内存 ----
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val totalMb = (mi.totalMem / 1048576L).toInt()
        val usedMb = ((mi.totalMem - mi.availMem) / 1048576L).toInt()

        return Snapshot(
            rootOk, cpuTotal, cores, gpuUsage, gpuFreq, groups, raw,
            battTemp, if (scale > 0) level * 100 / scale else level, plugged != 0, curMa, voltMv, powerW,
            fgPkg, fgLabel, fps, usedMb, totalMb
        )
    }

    private fun loadZoneTypes() {
        val t = RootShell.run("grep -H . /sys/class/thermal/thermal_zone*/type 2>/dev/null") ?: return
        zoneTypes.clear()
        for (l in t.lineSequence()) {
            val m = Regex("thermal_zone(\\d+)/type:(.*)").find(l) ?: continue
            zoneTypes[m.groupValues[1]] = m.groupValues[2].trim()
        }
    }

    private fun groupOf(type: String): String? {
        val t = type.lowercase()
        return when {
            t.startsWith("cpu") || t.contains("cluster") -> "CPU"
            t.contains("gpu") -> "GPU"
            t.contains("nsp") || t.contains("npu") || t.contains("hvx") || t.contains("dsp") -> "NPU/DSP"
            t.contains("ddr") || t.contains("dram") -> "内存 DDR"
            t.contains("battery") || t.startsWith("bms") || t.contains("fuel") -> "电池"
            t.contains("mdm") || t.contains("modem") || t.contains("qmi") || t.contains("pa-") || t.contains("sdr") || t.contains("qfe") || t.contains("beamer") -> "基带/射频"
            t.contains("cam") || t.contains("video") || t.contains("isp") -> "相机/视频"
            t.contains("pm") || t.contains("charger") || t.contains("usb") || t.contains("wireless") || t.contains("chg") -> "电源/充电"
            t.contains("skin") || t.contains("sys-therm") || t.contains("xo-therm") || t.contains("quiet") || t.contains("case") || t.contains("shell") || t.contains("back") || t.contains("front") -> "机身/外壳"
            else -> null
        }
    }

    private fun detectForeground(): String {
        val a = RootShell.run("dumpsys activity activities 2>/dev/null | grep -E 'topResumedActivity|ResumedActivity'", 6000)
        if (a != null) {
            val lines = a.lines()
            val ordered = lines.filter { it.contains("topResumedActivity") } + lines
            for (l in ordered) {
                val m = fgRe.find(l)
                if (m != null) return m.groupValues[1]
            }
        }
        val w = RootShell.run("dumpsys window 2>/dev/null | grep -E 'mCurrentFocus'", 6000)
        if (w != null) {
            for (l in w.lines()) {
                val m = fgRe.find(l)
                if (m != null) return m.groupValues[1]
            }
        }
        return ""
    }

    @Suppress("DEPRECATION")
    private fun labelOf(pkg: String): String = labelCache.getOrPut(pkg) {
        try {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            pkg
        }
    }
}

/**
 * 通过 SurfaceFlinger --latency 估算前台应用帧率（需要 root）。
 * 不同 ROM / Android 版本图层命名不同，可用「设置 → 运行诊断」查看实际结果。
 */
class FpsMeter {
    private var pkg = ""
    private var layers: List<String> = emptyList()
    private var layerAt = 0L
    private val lastMax = HashMap<String, Long>()

    fun measure(target: String): Int {
        val now = SystemClock.elapsedRealtime()
        if (target != pkg || (layers.isEmpty() && now - layerAt > 3000) || now - layerAt > 20000) {
            pkg = target
            layerAt = now
            lastMax.clear()
            layers = findLayers(target)
        }
        for (name in layers.take(3)) {
            val v = latency(name)
            if (v != null) return v
        }
        return -1
    }

    private fun findLayers(target: String): List<String> {
        val out = RootShell.run("dumpsys SurfaceFlinger --list 2>/dev/null", 6000) ?: return emptyList()
        return out.lines()
            .map { it.trim() }
            .filter { it.contains(target) && !it.startsWith("Background for") && !it.startsWith("Bounds for") && !it.contains("Task=") }
            .sortedByDescending {
                (if (it.startsWith("SurfaceView")) 4 else 0) + (if (it.contains("BLAST")) 2 else 0) + (if (it.contains("/")) 1 else 0)
            }
    }

    fun latency(name: String): Int? {
        val esc = name.replace("'", "'\\''")
        val out = RootShell.run("dumpsys SurfaceFlinger --latency '$esc' 2>/dev/null", 5000) ?: return null
        val ts = ArrayList<Long>()
        val lines = out.lines()
        for (i in 1 until lines.size) {
            val p = lines[i].trim().split(Regex("\\s+"))
            if (p.size < 3) continue
            val t = p[1].toLongOrNull() ?: continue
            if (t > 0L && t < 9_000_000_000_000_000_000L) ts.add(t)
        }
        if (ts.size < 2) return null
        val tmax = ts.max()
        val tmin = ts.min()
        val old = lastMax[name]
        lastMax[name] = tmax
        if (old != null && old == tmax) return 0          // 画面静止，没有新帧
        val span = tmax - tmin
        if (span <= 0L) return 0
        return if (span >= 1_000_000_000L) {
            ts.count { it > tmax - 1_000_000_000L }
        } else {
            ((ts.size - 1) * 1_000_000_000.0 / span).roundToInt()
        }
    }
}

/** 一键诊断：用于把真实机型上的节点情况贴出来做适配。 */
object Diag {
    fun run(ctx: Context): String {
        val sb = StringBuilder()
        fun sec(title: String, cmd: String) {
            sb.append("### ").append(title).append('\n')
            sb.append(RootShell.run(cmd, 10000)?.trim() ?: "(无输出 / 无 Root)").append("\n\n")
        }
        sec("设备", "getprop ro.product.model; getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.mi.os.version.name; getprop ro.board.platform; id")
        sec("GPU 节点列表", "ls /sys/class/kgsl/kgsl-3d0/ 2>&1 | head -60")
        sec("GPU 读数", "grep -H . /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage /sys/class/kgsl/kgsl-3d0/gpubusy /sys/class/kgsl/kgsl-3d0/gpuclk /sys/class/kgsl/kgsl-3d0/devfreq/cur_freq 2>&1")
        sec("热区类型", "grep -H . /sys/class/thermal/thermal_zone*/type 2>&1 | head -250")
        sec("前台 Activity", "dumpsys activity activities 2>&1 | grep -E 'topResumedActivity|ResumedActivity' | head -5")
        sec("SurfaceFlinger 图层", "dumpsys SurfaceFlinger --list 2>&1 | head -40")
        val pkg = Monitor.last?.fgPkg.orEmpty()
        sb.append("### 帧率测量（前台包名: ").append(pkg).append(")\n")
        if (pkg.isNotEmpty()) {
            val m = FpsMeter()
            val a = m.measure(pkg)
            try { Thread.sleep(1000) } catch (_: InterruptedException) {}
            val b = m.measure(pkg)
            sb.append("第一次=").append(a).append("  第二次=").append(b).append('\n')
        } else {
            sb.append("未取得前台包名\n")
        }
        return sb.toString()
    }
}
