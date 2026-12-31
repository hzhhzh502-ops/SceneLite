package dev.scenelite.monitor

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.net.TrafficStats
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs
import kotlin.math.roundToInt

data class Core(val name: String, val usage: Int, val freqMhz: Int, val minMhz: Int = 0, val maxMhz: Int = 0)

data class Mem(
    val totalKb: Long,
    val freeKb: Long,
    val availKb: Long,
    val swapTotalKb: Long,
    val swapFreeKb: Long,
    val swapCachedKb: Long,
    val dirtyKb: Long = 0
)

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
    val memTotalMb: Int,
    val mem: Mem,
    val gpuInfo: String,
    val fpsNote: String,
    val netRxBps: Long = -1,                 // 全局下行速率，-1 = 未知
    val netTxBps: Long = -1,                 // 全局上行速率，-1 = 未知
    val storageTotal: Long = 0,              // 内部存储总字节，0 = 未知
    val storageAvail: Long = 0,
    val loadAvg: Float = -1f                 // 1 分钟负载，-1 = 未知
)

/** 全局采样器：有监听者时每秒采样一次，没有则停止。 */
object Monitor {
    interface Listener { fun onSnapshot(s: Snapshot) }

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val fpsWanted = ConcurrentHashMap.newKeySet<String>()
    private val fastWanted = ConcurrentHashMap.newKeySet<String>()

    @Volatile var last: Snapshot? = null
        private set

    @Volatile private var token: Any? = null

    fun setFpsWanted(key: String, wanted: Boolean) {
        if (wanted) fpsWanted.add(key) else fpsWanted.remove(key)
    }

    /** 界面/悬浮窗可见时 1 秒采样；只有常驻通知时降到 2 秒，减半 shell 与 dumpsys 开销。 */
    fun setFastWanted(key: String, wanted: Boolean) {
        if (wanted) fastWanted.add(key) else fastWanted.remove(key)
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
            val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            while (token === my) {
                // 息屏时没人看，直接暂停采样，省电省内存
                if (!pm.isInteractive) {
                    try { Thread.sleep(3000) } catch (_: InterruptedException) {}
                    continue
                }
                val t0 = SystemClock.elapsedRealtime()
                try {
                    val s = collector.sample(fpsWanted.isNotEmpty())
                    last = s
                    for (l in listeners) {
                        try { l.onSnapshot(s) } catch (_: Exception) {}
                    }
                } catch (_: Exception) {
                }
                // 用户可在设置里选 1/2/3 秒；只有常驻通知时至少 2 秒，保留自适应省电下限
                val base = Prefs.sampleInterval(app) * 1000L
                val interval = if (fastWanted.isEmpty()) maxOf(2000L, base) else base
                val wait = interval - (SystemClock.elapsedRealtime() - t0)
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
"""

// 温度变化慢，且 thermal_zone 有上百个文件：单独每 3 次采样读一次，其余复用缓存。
private const val TEMP_SCRIPT = "grep -H . /sys/class/thermal/thermal_zone*/temp 2>/dev/null"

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
    private val reWs = Regex("\\s+")
    private val reNum = Regex("-?\\d+")
    private val reFreq = Regex("cpu(\\d+)/cpufreq")
    private val reTemp = Regex("thermal_zone(\\d+)/temp:(-?\\d+)")
    private val reType = Regex("thermal_zone(\\d+)/type:(.*)")
    private val reRange = Regex("cpu(\\d+)/cpufreq/cpuinfo_(min|max)_freq:(\\d+)")
    private val coreRange = HashMap<String, IntArray>()   // cpuN -> [minMhz, maxMhz]
    private var gpuInfo = ""
    private var gpuInfoTried = false
    private var tempGroupsCache: List<Pair<String, Float>> = emptyList()
    private var tempRawCache: List<Pair<String, Float>> = emptyList()
    private var prevRx = -1L
    private var prevTx = -1L
    private var prevNetAt = 0L
    private var storageTotal = 0L
    private var storageAvail = 0L
    private val bm by lazy { ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager }
    private val am by lazy { ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager }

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
            val m = reFreq.find(l.substring(0, i)) ?: continue
            freqs["cpu" + m.groupValues[1]] = (v / 1000).toInt()
        }

        // ---- CPU 占用（/proc/stat 差分）----
        var cpuTotal = -1
        val cores = ArrayList<Core>()
        for (l in sec["CPU"].orEmpty()) {
            val p = l.trim().split(reWs)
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
                val rg = coreRange[name]
                cores.add(Core(name, u, freqs[name] ?: 0, rg?.get(0) ?: 0, rg?.get(1) ?: 0))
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
            val nums = reNum.findAll(l.substring(i + 1)).map { it.value.toLong() }.toList()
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

        if (rootOk && coreRange.isEmpty()) loadCoreRange()
        if (rootOk && !gpuInfoTried) { gpuInfoTried = true; gpuInfo = fetchGpuInfo() }

        // ---- 温度（每 3 次采样读一次，其余复用缓存）----
        if (rootOk && zoneTypes.isEmpty()) loadZoneTypes()
        if (rootOk && (tempRawCache.isEmpty() || tick % 3 == 0)) {
            val groupMax = HashMap<String, Float>()
            val raw = ArrayList<Pair<String, Float>>()
            val tempOut = RootShell.run(TEMP_SCRIPT, 6000)
            if (tempOut != null) {
                for (l in tempOut.lineSequence()) {
                    val m = reTemp.find(l) ?: continue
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
            }
            if (raw.isNotEmpty()) {
                raw.sortByDescending { it.second }
                tempRawCache = raw
                val groups = ArrayList<Pair<String, Float>>()
                for (g in TEMP_ORDER) {
                    val v = groupMax[g]
                    if (v != null) groups.add(Pair(g, v))
                }
                tempGroupsCache = groups
            }
        }
        val raw = tempRawCache

        // ---- 电池 / 功耗（无需 root）----
        val bi = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val battTemp = (bi?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val level = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
        val scale = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val plugged = bi?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val voltMv = bi?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val curRaw = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        var curMa = 0
        if (curRaw != Int.MIN_VALUE) curMa = if (abs(curRaw) >= 20000) curRaw / 1000 else curRaw
        val powerW = abs(curMa) / 1000f * voltMv / 1000f
        val groups = ArrayList(tempGroupsCache)
        if (battTemp > 0f) {
            val bi2 = groups.indexOfFirst { it.first == "电池" }
            if (bi2 >= 0) groups[bi2] = Pair("电池", battTemp) else groups.add(Pair("电池", battTemp))
        }

        // ---- 前台应用 ----
        if (rootOk && (tick % 5 == 1 || fgPkg.isEmpty())) {
            val p = detectForeground()
            if (p.isNotEmpty() && p != fgPkg) { fgPkg = p; fgLabel = labelOf(p) }
        }

        // ---- 帧率 ----
        var fpsNote = ""
        var fps = -1
        if (wantFps && rootOk) {
            if (fgPkg.isEmpty()) {
                fpsNote = "未识别前台应用"
            } else {
                fps = fpsMeter.measure(fgPkg)
                fpsNote = fpsMeter.status
            }
        }

        // ---- 内存 ----
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val totalMb = (mi.totalMem / 1048576L).toInt()
        val usedMb = ((mi.totalMem - mi.availMem) / 1048576L).toInt()

        // ---- 网络速率（TrafficStats 全局计数差分，无需 root，不跑 shell）----
        var rxBps = -1L
        var txBps = -1L
        val rx = TrafficStats.getTotalRxBytes()
        val tx = TrafficStats.getTotalTxBytes()
        val nowMs = SystemClock.elapsedRealtime()
        if (rx >= 0 && tx >= 0 && prevRx >= 0 && nowMs > prevNetAt) {
            val dt = (nowMs - prevNetAt) / 1000f
            if (rx >= prevRx) rxBps = ((rx - prevRx) / dt).toLong()
            if (tx >= prevTx) txBps = ((tx - prevTx) / dt).toLong()
        }
        if (rx >= 0 && tx >= 0) { prevRx = rx; prevTx = tx; prevNetAt = nowMs }

        // ---- 存储（变化慢，每 10 次采样读一次 StatFs 并缓存）----
        if (storageTotal == 0L || tick % 10 == 0) {
            try {
                val sf = StatFs(Environment.getDataDirectory().path)
                storageTotal = sf.totalBytes
                storageAvail = sf.availableBytes
            } catch (_: Exception) {
            }
        }

        // ---- 系统负载（/proc/loadavg 直接读文件，无需 root）----
        var load = -1f
        try {
            load = File("/proc/loadavg").readText().trim().split(reWs).firstOrNull()?.toFloatOrNull() ?: -1f
        } catch (_: Exception) {
        }

        return Snapshot(
            rootOk, cpuTotal, cores, gpuUsage, gpuFreq, groups, raw,
            battTemp, if (scale > 0) level * 100 / scale else level, plugged != 0, curMa, voltMv, powerW,
            fgPkg, fgLabel, fps, usedMb, totalMb, readMem(), gpuInfo, fpsNote,
            rxBps, txBps, storageTotal, storageAvail, load
        )
    }

    private fun loadCoreRange() {
        val t = RootShell.run("grep -H . /sys/devices/system/cpu/cpu[0-9]*/cpufreq/cpuinfo_min_freq /sys/devices/system/cpu/cpu[0-9]*/cpufreq/cpuinfo_max_freq 2>/dev/null") ?: return
        for (l in t.lineSequence()) {
            val m = reRange.find(l) ?: continue
            val key = "cpu" + m.groupValues[1]
            val arr = coreRange.getOrPut(key) { IntArray(2) }
            val mhz = ((m.groupValues[3].toLongOrNull() ?: 0L) / 1000).toInt()
            if (m.groupValues[2] == "min") arr[0] = mhz else arr[1] = mhz
        }
    }

    private fun fetchGpuInfo(): String {
        // 注意：dumpsys 里还有 "----RE GLES (Ganesh)----" 分隔行，必须匹配 "GLES:" 才拿到型号行
        val t = RootShell.run("dumpsys SurfaceFlinger 2>/dev/null | grep -m1 'GLES:'", 10000)?.trim().orEmpty()
        if (!t.contains("GLES:")) return ""
        val body = t.substringAfter("GLES:").trim()
        val adreno = Regex("Adreno[^0-9]*(\\d+)").find(body)
        if (adreno != null) return "Adreno " + adreno.groupValues[1]
        val parts = body.split(",").map { it.trim().trim('-', ' ') }.filter { it.isNotEmpty() && !it.contains("---") }
        val name = if (parts.size >= 2) parts[1] else parts.firstOrNull().orEmpty()
        return if (name.length in 2..40 && name.any { it.isLetter() }) name else ""
    }

    private fun readMem(): Mem {
        var total = 0L
        var free = 0L
        var avail = 0L
        var swapT = 0L
        var swapF = 0L
        var swapC = 0L
        var dirty = 0L
        try {
            var found = 0
            File("/proc/meminfo").bufferedReader().useLines { lines ->
              for (l in lines) {
                val i = l.indexOf(':')
                if (i > 0) {
                    val v = l.substring(i + 1).trim().split(' ')[0].toLongOrNull() ?: 0L
                    when (l.substring(0, i)) {
                        "MemTotal" -> { total = v; found++ }
                        "MemFree" -> { free = v; found++ }
                        "MemAvailable" -> { avail = v; found++ }
                        "SwapTotal" -> { swapT = v; found++ }
                        "SwapFree" -> { swapF = v; found++ }
                        "SwapCached" -> { swapC = v; found++ }
                        "Dirty" -> { dirty = v; found++ }
                    }
                    if (found >= 7) break
                }
              }
            }
        } catch (_: Exception) {
        }
        return Mem(total, free, avail, swapT, swapF, swapC, dirty)
    }

    private fun loadZoneTypes() {
        val t = RootShell.run("grep -H . /sys/class/thermal/thermal_zone*/type 2>/dev/null") ?: return
        zoneTypes.clear()
        for (l in t.lineSequence()) {
            val m = reType.find(l) ?: continue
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
        // dumpsys window 比 dumpsys activity activities 输出小得多，先用它；
        // 只有拿不到时才走贵的 activity，避免每几秒把 system_server 叫醒一大轮。
        val w = RootShell.run("dumpsys window 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp'", 6000)
        if (w != null) {
            for (l in w.lines()) {
                val m = fgRe.find(l)
                if (m != null) return m.groupValues[1]
            }
        }
        val a = RootShell.run("dumpsys activity activities 2>/dev/null | grep -E 'topResumedActivity|ResumedActivity'", 6000)
        if (a != null) {
            val lines = a.lines()
            val ordered = lines.filter { it.contains("topResumedActivity") } + lines
            for (l in ordered) {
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
 * 帧率估算（需要 Root），依次尝试：
 *  1) SurfaceFlinger --latency（按前台包名匹配图层）
 *  2) gfxinfo framestats（普通 HWUI 应用）
 *  3) 屏幕驱动 measured_fps（整屏刷新率，兜底）
 * status 记录最后使用的方式或失败原因，显示在概览的帧率卡片里。
 */
class FpsMeter {
    private var pkg = ""
    private var layers: List<String> = emptyList()
    private var layerAt = 0L
    private val lastMax = HashMap<String, Long>()
    private val reWs = Regex("\\s+")
    private val reNum = Regex("\\d+(\\.\\d+)?")
    private val pkgRe = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
    @Volatile var status = ""
        private set
    private var gfxFailUntil = 0L
    private var measuredFailUntil = 0L

    fun measure(target: String): Int {
        val now = SystemClock.elapsedRealtime()
        if (target != pkg || (layers.isEmpty() && now - layerAt > 10000) || now - layerAt > 60000) {
            pkg = target
            layerAt = now
            lastMax.clear()
            layers = findLayers(target)
        }
        for (name in layers.take(2)) {
            val v = latency(name)
            if (v != null) { status = "SurfaceFlinger"; return v }
        }
        // latency 失败时别每秒再跑 gfxinfo + measured_fps 两个 dumpsys，失败后冷却 10 秒
        if (now >= gfxFailUntil) {
            val g = gfxinfo(target)
            if (g != null) { status = "gfxinfo"; return g }
            gfxFailUntil = now + 10000
        }
        if (now >= measuredFailUntil) {
            val m = measuredFps()
            if (m != null) { status = "屏幕刷新率（近似）"; return m }
            measuredFailUntil = now + 10000
        }
        status = if (layers.isEmpty()) "未找到图层，可在设置里运行诊断" else "图层无帧数据，可在设置里运行诊断"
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

    private fun calc(key: String, ts: List<Long>): Int? {
        if (ts.size < 2) return null
        val tmax = ts.max()
        val tmin = ts.min()
        val old = lastMax[key]
        lastMax[key] = tmax
        if (old != null && old == tmax) return 0          // 画面静止，没有新帧
        val span = tmax - tmin
        if (span <= 0L) return 0
        return if (span >= 1_000_000_000L) {
            ts.count { it > tmax - 1_000_000_000L }
        } else {
            ((ts.size - 1) * 1_000_000_000.0 / span).roundToInt()
        }
    }

    fun latency(name: String): Int? {
        val esc = name.replace("'", "'\\''")
        val out = RootShell.run("dumpsys SurfaceFlinger --latency '$esc' 2>/dev/null", 5000) ?: return null
        val ts = ArrayList<Long>()
        val lines = out.lines()
        for (i in 1 until lines.size) {
            val p = lines[i].trim().split(reWs)
            if (p.size < 3) continue
            val t = p[1].toLongOrNull() ?: continue
            if (t > 0L && t < 9_000_000_000_000_000_000L) ts.add(t)
        }
        return calc(name, ts)
    }

    private fun gfxinfo(target: String): Int? {
        if (!pkgRe.matches(target)) return null
        val out = RootShell.run("dumpsys gfxinfo $target framestats 2>/dev/null", 6000) ?: return null
        var idx = -1
        val ts = ArrayList<Long>()
        for (l in out.lines()) {
            if (l.startsWith("Flags,")) {
                idx = l.trim().split(',').indexOf("FrameCompleted")
                continue
            }
            if (idx < 0) continue
            if (l.startsWith("---")) { idx = -1; continue }
            val f = l.trim().split(',')
            if (f.size <= idx || f[0] != "0") continue
            val t = f[idx].toLongOrNull() ?: continue
            if (t > 0L && t < 9_000_000_000_000_000_000L) ts.add(t)
        }
        return calc("gfx:" + target, ts)
    }

    private fun measuredFps(): Int? {
        val out = RootShell.run("cat /sys/class/graphics/fb0/measured_fps 2>/dev/null", 3000)?.trim().orEmpty()
        if (out.isEmpty()) return null
        val m = reNum.find(out.substringAfter("fps:", out)) ?: return null
        return m.value.toFloatOrNull()?.roundToInt()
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
        if (pkg.isNotEmpty() && Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+").matches(pkg)) {
            sec("gfxinfo framestats（前 12 行）", "dumpsys gfxinfo $pkg framestats 2>&1 | head -12")
            sec("SurfaceFlinger latency（前 6 行）", "L=\$(dumpsys SurfaceFlinger --list 2>/dev/null | grep -F '$pkg' | head -1); echo \"layer=\$L\"; dumpsys SurfaceFlinger --latency \"\$L\" 2>&1 | head -6")
        }
        sec("屏幕 measured_fps", "cat /sys/class/graphics/fb0/measured_fps 2>&1; ls /sys/class/graphics/fb0 2>&1 | head -30")
        sb.append("### 帧率测量（前台包名: ").append(pkg).append(")\n")
        if (pkg.isNotEmpty()) {
            val m = FpsMeter()
            val a = m.measure(pkg)
            try { Thread.sleep(1000) } catch (_: InterruptedException) {}
            val b = m.measure(pkg)
            sb.append("第一次=").append(a).append("  第二次=").append(b).append("  方式=").append(m.status).append('\n')
        } else {
            sb.append("未取得前台包名\n")
        }
        return sb.toString()
    }
}
