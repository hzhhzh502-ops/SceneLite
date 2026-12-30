package dev.scenelite.monitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.widget.ImageView
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

object ChartUtil {
    private val windows = floatArrayOf(300f, 600f, 1200f, 1800f, 3600f, 7200f, 14400f, 28800f, 43200f, 86400f, 172800f)
    private val steps = floatArrayOf(30f, 60f, 120f, 300f, 600f, 900f, 1800f, 3600f, 7200f, 14400f, 21600f, 43200f, 86400f)

    /** 横轴总长度：不小于 minSec，并取整到常用刻度。 */
    fun window(elapsedSec: Float, minSec: Float): Float {
        val need = if (elapsedSec > minSec) elapsedSec else minSec
        for (w in windows) if (w >= need) return w
        return windows[windows.size - 1]
    }

    fun step(xMax: Float): Float {
        for (s in steps) if (xMax / s <= 5.01f) return s
        return steps[steps.size - 1]
    }

    fun axis(sec: Float): String {
        val s = sec.toInt()
        return when {
            s == 0 -> "0"
            s < 60 -> s.toString() + "s"
            s < 3600 -> (s / 60).toString() + "m"
            s % 3600 == 0 -> (s / 3600).toString() + "h"
            else -> (s / 3600).toString() + "h" + ((s % 3600) / 60) + "m"
        }
    }

    fun dur(ms: Long): String {
        val s = ms / 1000
        return when {
            s < 60 -> s.toString() + "s"
            s < 3600 -> (s / 60).toString() + "m" + (s % 60) + "s"
            else -> (s / 3600).toString() + "h" + ((s % 3600) / 60) + "m"
        }
    }

    fun hours(h: Double): String {
        if (h.isNaN() || h.isInfinite() || h <= 0.0) return "—"
        val totalMin = (h * 60).toInt()
        return (totalMin / 60).toString() + "h" + (totalMin % 60) + "m"
    }
}

/** 圆环电量。 */
class RingView(ctx: Context) : View(ctx) {
    var value: Int = 0
        set(v) {
            field = v.coerceIn(0, 100)
            invalidate()
        }
    var ringColor: Int = Theme.accent
    var centerText: String? = null
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Theme.track
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.text
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val sw = w * 0.11f
        track.strokeWidth = sw
        arc.strokeWidth = sw
        arc.color = ringColor
        rect.set(sw / 2, sw / 2, w - sw / 2, h - sw / 2)
        canvas.drawArc(rect, 0f, 360f, false, track)
        canvas.drawArc(rect, -90f, 360f * value / 100f, false, arc)
        val ct = centerText
        if (ct != null) {
            txt.color = Theme.sub
            txt.textSize = w * 0.17f
            canvas.drawText(ct, w / 2, h / 2 + txt.textSize * 0.35f, txt)
        } else {
            txt.color = Theme.text
            txt.textSize = w * 0.26f
            canvas.drawText(value.toString() + "%", w / 2, h / 2 + txt.textSize * 0.35f, txt)
        }
    }
}

/** 简易折线图：带网格、纵轴刻度、横轴时间。 */
class LineChartView(ctx: Context) : View(ctx) {
    private var xs = FloatArray(0)
    private var ys = FloatArray(0)
    private var xMax = 300f
    private var yMin = 0f
    private var yMax = 100f
    private var yFmt: (Float) -> String = { it.toInt().toString() }
    var lineColor: Int = Theme.accent
    private val d = ctx.resources.displayMetrics.density
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.track
        strokeWidth = 1f
        style = Paint.Style.STROKE
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.sub
        textSize = 10f * d
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * d
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    fun set(xs: FloatArray, ys: FloatArray, xMax: Float, yMin: Float, yMax: Float, yFmt: (Float) -> String) {
        this.xs = xs
        this.ys = ys
        this.xMax = if (xMax > 0f) xMax else 1f
        this.yMin = yMin
        this.yMax = if (yMax > yMin) yMax else yMin + 1f
        this.yFmt = yFmt
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val l = 44f * d
        val r = width - 10f * d
        val t = 8f * d
        val b = height - 22f * d
        if (r <= l || b <= t) return

        for (i in 0..4) {
            val y = b - (b - t) * i / 4f
            canvas.drawLine(l, y, r, y, grid)
            canvas.drawText(yFmt(yMin + (yMax - yMin) * i / 4f), 2f * d, y + 4f * d, labelPaint)
        }
        val step = ChartUtil.step(xMax)
        var x = 0f
        while (x <= xMax + 0.01f) {
            val px = l + (r - l) * x / xMax
            canvas.drawLine(px, t, px, b, grid)
            canvas.drawText(ChartUtil.axis(x), px - 8f * d, height - 6f * d, labelPaint)
            x += step
        }
        if (xs.isEmpty()) return
        line.color = lineColor
        path.reset()
        var lastX = 0f
        var lastY = 0f
        for (i in xs.indices) {
            val px = l + (r - l) * (xs[i] / xMax).coerceIn(0f, 1f)
            val py = b - (b - t) * ((ys[i] - yMin) / (yMax - yMin)).coerceIn(0f, 1f)
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
            lastX = px
            lastY = py
        }
        canvas.drawPath(path, line)
        canvas.drawCircle(lastX, lastY, 3f * d, line)
    }
}

private fun fmtPowerAxis(v: Float): String = v.toInt().toString() + "W"
private fun fmtPctAxis(v: Float): String = v.toInt().toString() + "%"
private fun fmtTempAxis(v: Float): String = v.toInt().toString() + "°"

private fun niceMaxPower(xs: FloatArray): Float {
    var m = 0f
    for (v in xs) if (v > m) m = v
    return maxOf(5f, ceil(m / 5f) * 5f)
}

// ======================= 耗电统计页 =======================

private class AppRow(val pkg: String, val ms: Long, val avgW: Double, val avgT: Double, val maxT: Float)
private class UsageData(
    val xs: FloatArray,
    val ys: FloatArray,
    val window: Float,
    val avgW: Double,
    val usedMs: Long,
    val rows: List<AppRow>
)

class UsagePage(private val a: MainActivity) {
    val view: View
    private val tvHint: TextView
    private val tvPct: TextView
    private val chart = LineChartView(a)
    private val tvWh: TextView
    private val tvTemp: TextView
    private val tvVolt: TextView
    private val tvState: TextView
    private val tvAvg: TextView
    private val tvUsed: TextView
    private val tvLife: TextView
    private val appsBox = LinearLayout(a)
    private val labels = HashMap<String, String>()

    init {
        val sv = ScrollView(a)
        sv.isVerticalScrollBarEnabled = false
        val col = LinearLayout(a)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(20))
        sv.addView(col, android.widget.FrameLayout.LayoutParams(a.MATCH, a.WRAP))

        val head = LinearLayout(a)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.addView(a.tv("耗电统计", 24f, Theme.text, true), LinearLayout.LayoutParams(0, a.WRAP, 1f))
        val clear = a.tv("清空", 14f, Theme.accent, true)
        clear.setPadding(a.dp(12), a.dp(6), a.dp(4), a.dp(6))
        clear.setOnClickListener { a.confirmResetStats() }
        head.addView(clear)
        col.addView(head)

        tvHint = a.tv("需要先启动「常驻监控」才会记录耗电数据。", 12f, Theme.warn)
        col.addView(tvHint, a.lp(6))

        val c1 = a.card("使用过程")
        tvPct = a.tv("—", 14f, Theme.sub)
        tvPct.gravity = Gravity.END
        c1.addView(tvPct)
        c1.addView(chart, LinearLayout.LayoutParams(a.MATCH, a.dp(190)))
        val r1 = LinearLayout(a)
        r1.orientation = LinearLayout.HORIZONTAL
        tvWh = a.tv("—", 13f, Theme.text, false, true)
        tvTemp = a.tv("—", 13f, Theme.text, false, true)
        tvVolt = a.tv("—", 13f, Theme.text, false, true)
        tvState = a.tv("—", 13f, Theme.text)
        for (t in listOf(tvWh, tvTemp, tvVolt, tvState)) {
            t.gravity = Gravity.CENTER
            r1.addView(t, LinearLayout.LayoutParams(0, a.WRAP, 1f))
        }
        c1.addView(r1, a.lp(8))
        col.addView(c1, a.lp(12))

        val c2 = LinearLayout(a)
        c2.orientation = LinearLayout.HORIZONTAL
        c2.background = Theme.rounded(Theme.card, a.dp(16))
        c2.setPadding(a.dp(8), a.dp(14), a.dp(8), a.dp(14))
        tvAvg = a.tv("—", 20f, Theme.accent, true, true)
        tvUsed = a.tv("—", 20f, Theme.accent, true, true)
        tvLife = a.tv("—", 20f, Theme.accent, true, true)
        val names = listOf("平均功耗", "已使用", "理论续航")
        val vals = listOf(tvAvg, tvUsed, tvLife)
        for (i in 0..2) {
            val cell = LinearLayout(a)
            cell.orientation = LinearLayout.VERTICAL
            cell.gravity = Gravity.CENTER
            vals[i].gravity = Gravity.CENTER
            cell.addView(vals[i])
            val n = a.tv(names[i], 12f, Theme.sub)
            n.gravity = Gravity.CENTER
            cell.addView(n)
            c2.addView(cell, LinearLayout.LayoutParams(0, a.WRAP, 1f))
        }
        col.addView(c2, a.lp(12))

        val c3 = a.card("使用场景")
        appsBox.orientation = LinearLayout.VERTICAL
        c3.addView(appsBox, a.lp(6))
        col.addView(c3, a.lp(12))

        col.addView(
            a.tv("耗电数据来自电池电流 × 电压（整机功率），按前台应用归属。前台应用识别需要 Root；息屏期间记为「息屏待机」。", 11f, Theme.sub),
            a.lp(12)
        )
        view = sv
    }

    private val icons = HashMap<String, Drawable?>()

    /** 取应用真实图标（缓存，避免每次刷新都重新加载）；息屏/未知使用系统自带图标。 */
    private fun iconOf(pkg: String): Drawable? {
        if (icons.size > 40) icons.clear()
        return icons.getOrPut(pkg) {
            try {
                when (pkg) {
                    "__off__" -> a.getDrawable(android.R.drawable.ic_lock_idle_lock)
                    "?" -> a.getDrawable(android.R.drawable.ic_menu_help)
                    else -> a.packageManager.getApplicationIcon(pkg)
                }
            } catch (_: Exception) {
                a.getDrawable(android.R.drawable.sym_def_app_icon)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun labelOf(pkg: String): String {
        if (pkg == "__off__") return "息屏待机"
        if (pkg == "?") return "未知（需 Root 识别前台应用）"
        return labels.getOrPut(pkg) {
            try {
                val pm = a.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            } catch (_: Exception) {
                pkg
            }
        }
    }

    private fun appRow(r: AppRow): View {
        val row = LinearLayout(a)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, a.dp(6), 0, a.dp(6))
        val name = labelOf(r.pkg)
        val iv = ImageView(a)
        iv.scaleType = ImageView.ScaleType.FIT_CENTER
        val ic = iconOf(r.pkg)
        if (ic != null) iv.setImageDrawable(ic)
        row.addView(iv, LinearLayout.LayoutParams(a.dp(44), a.dp(44)))
        val mid = LinearLayout(a)
        mid.orientation = LinearLayout.VERTICAL
        val t1 = a.tv(name, 15f, Theme.text, true)
        t1.maxLines = 1
        t1.ellipsize = android.text.TextUtils.TruncateAt.END
        mid.addView(t1)
        mid.addView(
            a.tv("AVG: " + Fmt.f2(r.avgW.toFloat()) + "W, " + r.avgT.toInt() + "°C   MAX: " + r.maxT.toInt() + "°C", 12f, Theme.sub)
        )
        val lp = LinearLayout.LayoutParams(0, a.WRAP, 1f)
        lp.leftMargin = a.dp(12)
        row.addView(mid, lp)
        row.addView(a.tv(ChartUtil.dur(r.ms), 13f, Theme.sub, false, true))
        return row
    }

    fun refresh() {
        tvHint.visibility = if (MonitorService.running) View.GONE else View.VISIBLE
        val b = BatteryReader.read(a)
        tvState.text = if (b.charging) "充电中" else "未充电"
        tvTemp.text = Fmt.f1(b.tempC) + "°C"
        tvVolt.text = String.format(Locale.US, "%.3fv", b.mv / 1000f)
        val capWh = BatteryLog.capWh()
        tvWh.text = if (capWh > 0) Fmt.f1(capWh.toFloat()) + "Wh" else "—"
        tvPct.text = b.level.toString() + "%"

        val data = BatteryLog.read { list ->
            val s = list.lastOrNull { !it.charging }
            if (s == null) {
                null
            } else {
                val n = s.pts.size
                val xs = FloatArray(n) { (s.pts[it].t - s.start) / 1000f }
                val ys = FloatArray(n) { s.pts[it].lvl.toFloat() }
                val rows = s.apps.entries.sortedByDescending { it.value.ms }.take(15)
                    .map { AppRow(it.key, it.value.ms, it.value.avgW, it.value.avgTemp, it.value.maxTemp) }
                UsageData(xs, ys, ChartUtil.window(s.durationMs / 1000f, 600f), s.avgW, s.durationMs, rows)
            }
        }
        if (data == null) {
            chart.set(FloatArray(0), FloatArray(0), 600f, 0f, 100f) { fmtPctAxis(it) }
            tvAvg.text = "—"
            tvUsed.text = "—"
            tvLife.text = "—"
            appsBox.removeAllViews()
            return
        }
        chart.lineColor = Theme.accent
        chart.set(data.xs, data.ys, data.window, 0f, 100f) { fmtPctAxis(it) }
        tvAvg.text = Fmt.f2(data.avgW.toFloat()) + "W"
        tvUsed.text = ChartUtil.dur(data.usedMs)
        tvLife.text = if (capWh > 0 && data.avgW > 0.05) ChartUtil.hours(capWh * b.level / 100.0 / data.avgW) else "—"
        appsBox.removeAllViews()
        for (r in data.rows) appsBox.addView(appRow(r))
    }
}

// ======================= 充电统计页 =======================

private class SessRow(val start: Long, val end: Long, val durMs: Long, val dLvl: Int, val wh: Double)
private class ChargeData(
    val rows: List<SessRow>,
    val selStart: Long,
    val xs: FloatArray,
    val power: FloatArray,
    val level: FloatArray,
    val temp: FloatArray,
    val window: Float
)

class ChargePage(private val a: MainActivity) {
    val view: View
    private val ring = RingView(a)
    private val tvStatus: TextView
    private val tvPower: TextView
    private val tvPlug: TextView
    private val tvTemp: TextView
    private val tvVolt: TextView
    private val tvCycle: TextView
    private val tvCap: TextView
    private val tvHint: TextView
    private val tvEmpty: TextView
    private val listBox = LinearLayout(a)
    private val chPower = LineChartView(a)
    private val chLevel = LineChartView(a)
    private val chTemp = LineChartView(a)
    private var selectedStart = -1L
    private var rowsKey = ""
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd  HH:mm", Locale.US)
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.US)

    init {
        val sv = ScrollView(a)
        sv.isVerticalScrollBarEnabled = false
        val col = LinearLayout(a)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(20))
        sv.addView(col, android.widget.FrameLayout.LayoutParams(a.MATCH, a.WRAP))

        val head = LinearLayout(a)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.addView(a.tv("充电统计", 24f, Theme.text, true), LinearLayout.LayoutParams(0, a.WRAP, 1f))
        val clear = a.tv("清空", 14f, Theme.accent, true)
        clear.setPadding(a.dp(12), a.dp(6), a.dp(4), a.dp(6))
        clear.setOnClickListener { a.confirmResetStats() }
        head.addView(clear)
        col.addView(head)

        tvHint = a.tv("需要先启动「常驻监控」才会记录充电数据。", 12f, Theme.warn)
        col.addView(tvHint, a.lp(6))

        // 顶部状态卡
        val top = LinearLayout(a)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        top.background = Theme.rounded(Theme.card, a.dp(16))
        top.setPadding(a.dp(16), a.dp(16), a.dp(16), a.dp(16))
        top.addView(ring, LinearLayout.LayoutParams(a.dp(110), a.dp(110)))
        val right = LinearLayout(a)
        right.orientation = LinearLayout.VERTICAL
        tvStatus = a.tv("—", 18f, Theme.text, true)
        right.addView(tvStatus)
        tvPower = a.tv("—", 14f, Theme.text, false, true)
        tvPlug = a.tv("—", 14f, Theme.text, false, true)
        tvTemp = a.tv("—", 14f, Theme.text, false, true)
        tvVolt = a.tv("—", 14f, Theme.text, false, true)
        right.addView(pair(tvPower, tvPlug), a.lp(8))
        right.addView(pair(tvTemp, tvVolt), a.lp(6))
        tvCycle = a.tv("—", 13f, Theme.text, false, true)
        tvCap = a.tv("—", 13f, Theme.text, false, true)
        right.addView(pair(tvCycle, tvCap), a.lp(6))
        val rlp = LinearLayout.LayoutParams(0, a.WRAP, 1f)
        rlp.leftMargin = a.dp(16)
        top.addView(right, rlp)
        col.addView(top, a.lp(12))

        // 充电记录
        val c1 = a.card("充电记录（点击查看曲线）")
        tvEmpty = a.tv("暂无充电记录。插上充电器后会自动记录。", 12f, Theme.sub)
        c1.addView(tvEmpty, a.lp(6))
        listBox.orientation = LinearLayout.VERTICAL
        c1.addView(listBox, a.lp(6))
        col.addView(c1, a.lp(12))

        val c2 = a.card("功率 / 时间")
        c2.addView(chPower, LinearLayout.LayoutParams(a.MATCH, a.dp(180)))
        col.addView(c2, a.lp(12))
        val c3 = a.card("电量 / 时间")
        c3.addView(chLevel, LinearLayout.LayoutParams(a.MATCH, a.dp(180)))
        col.addView(c3, a.lp(12))
        val c4 = a.card("温度 / 时间")
        c4.addView(chTemp, LinearLayout.LayoutParams(a.MATCH, a.dp(180)))
        col.addView(c4, a.lp(12))

        col.addView(
            a.tv("充电功率为电池端电流 × 电压，可能略低于充电器标称功率。容量按电池计数器估算。「充电控制」和「电流单位校准」暂未实现。", 11f, Theme.sub),
            a.lp(12)
        )
        view = sv
    }

    private fun pair(x: TextView, y: TextView): View {
        val row = LinearLayout(a)
        row.orientation = LinearLayout.HORIZONTAL
        row.addView(x, LinearLayout.LayoutParams(0, a.WRAP, 1f))
        row.addView(y, LinearLayout.LayoutParams(0, a.WRAP, 1f))
        return row
    }

    private fun plugName(p: Int): String = when (p) {
        1 -> "AC 充电器"
        2 -> "USB"
        4 -> "无线"
        0 -> "--"
        else -> "已连接"
    }

    fun refresh() {
        tvHint.visibility = if (MonitorService.running) View.GONE else View.VISIBLE
        val b = BatteryReader.read(a)
        ring.value = b.level
        ring.ringColor = if (b.charging) Theme.accent else 0xFF4C7DF0.toInt()
        tvStatus.text = if (b.charging) "充电中" else "未充电"
        val signed = if (b.charging) b.powerW else -b.powerW
        tvPower.text = (if (signed > 0) "+" else "") + Fmt.f2(signed) + "W"
        tvPlug.text = plugName(b.plugged)
        tvTemp.text = Fmt.f1(b.tempC) + "°C"
        tvVolt.text = String.format(Locale.US, "%.2fv", b.mv / 1000f)
        val cyc = BatteryLog.cycle
        tvCycle.text = if (cyc >= 0) "循环 " + cyc + " 次" else "循环 —"
        val cap = BatteryLog.capMah
        tvCap.text = if (cap > 0) cap.toString() + "mAh (≈" + Fmt.f1(BatteryLog.capWh().toFloat()) + "Wh)" else "容量 —"

        val sel = selectedStart
        val data = BatteryLog.read { list ->
            val charges = list.filter { it.charging }.reversed().take(15)
            val rows = charges.map { SessRow(it.start, it.end, it.durationMs, it.endLvl - it.startLvl, it.wh) }
            val s = charges.firstOrNull { it.start == sel } ?: charges.firstOrNull()
            if (s == null) {
                ChargeData(rows, -1L, FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0), 300f)
            } else {
                val n = s.pts.size
                ChargeData(
                    rows, s.start,
                    FloatArray(n) { (s.pts[it].t - s.start) / 1000f },
                    FloatArray(n) { s.pts[it].w },
                    FloatArray(n) { s.pts[it].lvl.toFloat() },
                    FloatArray(n) { s.pts[it].temp },
                    ChartUtil.window(s.durationMs / 1000f, 300f)
                )
            }
        }

        tvEmpty.visibility = if (data.rows.isEmpty()) View.VISIBLE else View.GONE
        val key = data.selStart.toString() + "|" + data.rows.joinToString(",") { it.start.toString() + "/" + it.end + "/" + it.dLvl }
        if (key != rowsKey) {
            rowsKey = key
            listBox.removeAllViews()
            for (r in data.rows) listBox.addView(sessionRow(r, r.start == data.selStart))
        }

        chPower.lineColor = Theme.accent
        chPower.set(data.xs, data.power, data.window, 0f, niceMaxPower(data.power)) { fmtPowerAxis(it) }
        chLevel.lineColor = 0xFF4C7DF0.toInt()
        chLevel.set(data.xs, data.level, data.window, 0f, 100f) { fmtPctAxis(it) }
        var tMin = 100f
        var tMax = 0f
        for (v in data.temp) {
            if (v < tMin) tMin = v
            if (v > tMax) tMax = v
        }
        if (data.temp.isEmpty()) { tMin = 20f; tMax = 40f }
        val lo = floor(tMin) - 1f
        var hi = ceil(tMax) + 1f
        if (hi - lo < 4f) hi = lo + 4f
        chTemp.lineColor = Theme.warn
        chTemp.set(data.xs, data.temp, data.window, lo, hi) { fmtTempAxis(it) }
    }

    private fun sessionRow(r: SessRow, selected: Boolean): View {
        val row = LinearLayout(a)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(a.dp(10), a.dp(10), a.dp(10), a.dp(10))
        if (selected) row.background = Theme.rounded(Theme.card2, a.dp(10))
        val time = dateFmt.format(Date(r.start)) + " ~ " + timeFmt.format(Date(r.end))
        val t1 = a.tv(time, 12f, Theme.text, false, true)
        row.addView(t1, LinearLayout.LayoutParams(0, a.WRAP, 1f))
        val gain = (if (r.dLvl >= 0) "+" else "") + r.dLvl + "%"
        val t2 = a.tv(ChartUtil.dur(r.durMs) + "  " + gain + "  +" + Fmt.f1(r.wh.toFloat()) + "Wh", 12f, Theme.sub, false, true)
        row.addView(t2)
        row.setOnClickListener {
            selectedStart = r.start
            rowsKey = ""
            refresh()
        }
        return row
    }
}
