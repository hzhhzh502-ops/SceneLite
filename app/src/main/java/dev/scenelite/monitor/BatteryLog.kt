package dev.scenelite.monitor

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/** 一个采样点。w 为功率绝对值（瓦）。 */
class Pt(val t: Long, val lvl: Int, val w: Float, val temp: Float, val mv: Int)

/** 某个应用在一次放电过程中的累计数据。 */
class AppAgg {
    var ms = 0L
    var wh = 0.0
    var tempSum = 0.0
    var n = 0
    var maxTemp = 0f
    val avgW: Double get() = if (ms > 0) wh * 3600000.0 / ms else 0.0
    val avgTemp: Double get() = if (n > 0) tempSum / n else 0.0
}

/** 一次充电或一次放电过程。 */
class Session(val charging: Boolean, val start: Long) {
    var end = start
    var startLvl = -1
    var endLvl = -1
    var wh = 0.0
    var gap = 5000L
    var lastPt = 0L
    val pts = ArrayList<Pt>()
    val apps = HashMap<String, AppAgg>()
    val durationMs: Long get() = end - start
    val avgW: Double get() = if (durationMs > 0) wh * 3600000.0 / durationMs else 0.0
}

class BatInfo(
    val level: Int,
    val plugged: Int,
    val tempC: Float,
    val mv: Int,
    val ma: Int,
    val cycle: Int,
    val capMah: Int
) {
    val charging: Boolean get() = plugged != 0
    val powerW: Float get() = abs(ma) / 1000f * mv / 1000f
}

object BatteryReader {
    fun read(ctx: Context): BatInfo {
        val bi = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val rawLevel = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
        val scale = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val level = if (scale > 0) rawLevel * 100 / scale else rawLevel
        val plugged = bi?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val temp = (bi?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val mv = bi?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val cycle = if (Build.VERSION.SDK_INT >= 34) (bi?.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1) ?: -1) else -1

        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val raw = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val ma = if (raw == Int.MIN_VALUE) 0 else if (abs(raw) >= 20000) raw / 1000 else raw

        var cap = -1
        val cc = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        if (cc > 0L && cc != Long.MIN_VALUE && level >= 20) {
            cap = (cc / 1000f / (level / 100f)).toInt()
        }
        return BatInfo(level, plugged, temp, mv, ma, cycle, cap)
    }
}

/** 电池记录：按「充电 / 放电」切分为 Session，保存在 filesDir/battery_log.json。 */
object BatteryLog {
    val lock = Any()
    private val sessions = ArrayList<Session>()
    private var loaded = false
    private var file: File? = null
    private var lastSave = 0L

    @Volatile var cycle = -1
    @Volatile var capMah = -1

    fun capWh(): Double = if (capMah > 0) capMah * 3.87 / 1000.0 else -1.0

    fun load(ctx: Context) {
        synchronized(lock) {
            if (loaded) return
            loaded = true
            val f = File(ctx.applicationContext.filesDir, "battery_log.json")
            file = f
            try {
                if (f.exists()) decode(f.readText())
            } catch (_: Exception) {
                sessions.clear()
            }
        }
    }

    fun <T> read(block: (List<Session>) -> T): T = synchronized(lock) { block(sessions) }

    fun reset() {
        synchronized(lock) {
            sessions.clear()
            lastSave = 0L
            saveLocked()
        }
    }

    fun saveNow() {
        synchronized(lock) { saveLocked() }
    }

    fun onSample(b: BatInfo, pkg: String, now: Long) {
        synchronized(lock) {
            if (b.cycle >= 0) cycle = b.cycle
            if (b.capMah > 0) capMah = if (capMah <= 0) b.capMah else (capMah * 0.8 + b.capMah * 0.2).toInt()

            val last = sessions.lastOrNull()
            val s: Session
            if (last == null || last.charging != b.charging || now - last.end > 30 * 60000L) {
                if (last != null) closeSession(last)
                s = Session(b.charging, now)
                s.startLvl = b.level
                sessions.add(s)
                while (sessions.size > 40) sessions.removeAt(0)
                val keep = sessions.size - 10
                for (i in 0 until keep) {
                    if (sessions[i].pts.isNotEmpty()) { sessions[i].pts.clear(); sessions[i].pts.trimToSize() }
                }
            } else {
                s = last
            }
            val dt = (now - s.end).coerceIn(0L, 120000L)
            s.end = now
            s.endLvl = b.level
            val w = b.powerW
            s.wh += w * dt / 3600000.0

            if (s.pts.isEmpty() || now - s.lastPt >= s.gap) {
                s.pts.add(Pt(now, b.level, w, b.tempC, b.mv))
                s.lastPt = now
                if (s.pts.size > 1200) {
                    val half = ArrayList<Pt>(600)
                    for (i in s.pts.indices) if (i % 2 == 0 || i == s.pts.size - 1) half.add(s.pts[i])
                    s.pts.clear()
                    s.pts.addAll(half)
                    s.gap *= 2
                }
            }
            if (!b.charging) {
                val key = if (pkg.isEmpty()) "?" else pkg
                val a = s.apps.getOrPut(key) { AppAgg() }
                a.ms += dt
                a.wh += w * dt / 3600000.0
                a.tempSum += b.tempC
                a.n++
                if (b.tempC > a.maxTemp) a.maxTemp = b.tempC
            }
            if (now - lastSave > 120000L) saveLocked()
        }
    }

    private fun closeSession(s: Session) {
        if (s.charging && s.durationMs < 10000L) sessions.remove(s)
        saveLocked()
    }

    private fun saveLocked() {
        val f = file ?: return
        lastSave = System.currentTimeMillis()
        try { f.writeText(encode()) } catch (_: Exception) {}
    }

    private fun encode(): String {
        val arr = JSONArray()
        for (s in sessions) {
            val o = JSONObject()
            o.put("c", s.charging)
            o.put("s", s.start)
            o.put("e", s.end)
            o.put("sl", s.startLvl)
            o.put("el", s.endLvl)
            o.put("wh", s.wh)
            o.put("g", s.gap)
            val p = JSONArray()
            for (pt in s.pts) {
                val r = JSONArray()
                r.put(pt.t)
                r.put(pt.lvl)
                r.put(pt.w.toDouble())
                r.put(pt.temp.toDouble())
                r.put(pt.mv)
                p.put(r)
            }
            o.put("p", p)
            val a = JSONObject()
            for ((k, v) in s.apps) {
                val r = JSONArray()
                r.put(v.ms)
                r.put(v.wh)
                r.put(v.tempSum)
                r.put(v.n)
                r.put(v.maxTemp.toDouble())
                a.put(k, r)
            }
            o.put("a", a)
            arr.put(o)
        }
        return arr.toString()
    }

    private fun decode(text: String) {
        val arr = JSONArray(text)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val s = Session(o.getBoolean("c"), o.getLong("s"))
            s.end = o.getLong("e")
            s.startLvl = o.getInt("sl")
            s.endLvl = o.getInt("el")
            s.wh = o.getDouble("wh")
            s.gap = o.getLong("g")
            val p = o.getJSONArray("p")
            for (j in 0 until p.length()) {
                val r = p.getJSONArray(j)
                s.pts.add(Pt(r.getLong(0), r.getInt(1), r.getDouble(2).toFloat(), r.getDouble(3).toFloat(), r.getInt(4)))
            }
            s.lastPt = if (s.pts.isEmpty()) 0L else s.pts[s.pts.size - 1].t
            val a = o.getJSONObject("a")
            val keys = a.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val r = a.getJSONArray(k)
                val g = AppAgg()
                g.ms = r.getLong(0)
                g.wh = r.getDouble(1)
                g.tempSum = r.getDouble(2)
                g.n = r.getInt(3)
                g.maxTemp = r.getDouble(4).toFloat()
                s.apps[k] = g
            }
            sessions.add(s)
        }
    }
}

/** 后台记录线程：亮屏每 3 秒、息屏每 30 秒采样一次电池数据（不需要 Root）。 */
object BatteryRecorder {
    @Volatile private var token: Any? = null

    @Synchronized
    fun start(ctx: Context) {
        if (token != null) return
        val app = ctx.applicationContext
        val my = Any()
        token = my
        Thread({
            BatteryLog.load(app)
            val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            var lastCycle = 0L
            while (token === my) {
                val on = pm.isInteractive
                try {
                    val now = System.currentTimeMillis()
                    val b = BatteryReader.read(app)
                    val pkg = if (!on) "__off__" else Monitor.last?.fgPkg.orEmpty()
                    BatteryLog.onSample(b, pkg, now)
                    // 部分机型的广播里没有循环次数，用 Root 读 sysfs 兜底（每 10 分钟一次）
                    if (BatteryLog.cycle < 0 && RootShell.ok == true && now - lastCycle > 600000L) {
                        lastCycle = now
                        val c = RootShell.run("cat /sys/class/power_supply/battery/cycle_count 2>/dev/null")?.trim()?.toIntOrNull()
                        if (c != null) BatteryLog.cycle = c
                    }
                } catch (_: Exception) {
                }
                try { Thread.sleep(if (on) 3000L else 30000L) } catch (_: InterruptedException) {}
            }
        }, "scene-lite-battery").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun stop() {
        token = null
        BatteryLog.saveNow()
    }
}
