package dev.scenelite.monitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import java.util.Locale

object Theme {
    val bg = 0xFFEEEEEE.toInt()
    val card = 0xFFFFFFFF.toInt()
    val card2 = 0xFFEEF2F9.toInt()
    val accent = 0xFF4A90D9.toInt()
    val accentSoft = 0xFF8FBBE8.toInt()
    val barBlue = 0xFF8FBBE8.toInt()
    val barPink = 0xFFF2A49C.toInt()
    val barOrange = 0xFFF5B26B.toInt()
    val text = 0xFF333333.toInt()
    val sub = 0xFF999999.toInt()
    val navOff = 0xFFB8CBEA.toInt()
    val good = 0xFF2FA84F.toInt()
    val warn = 0xFFE08A1E.toInt()
    val bad = 0xFFE5484D.toInt()
    val track = 0xFFE8E8E8.toInt()

    // 悬浮窗始终使用深色半透明底，文字用亮色
    val hudText = 0xFFF2F5FA.toInt()
    val hudSub = 0xFFAEB8CC.toInt()
    val hudAccent = 0xFF5CE0B0.toInt()

    fun dp(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    fun rounded(argb: Int, rad: Int): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(argb)
        d.cornerRadius = rad.toFloat()
        return d
    }
}

object Fmt {
    fun f1(x: Float): String = String.format(Locale.US, "%.1f", x)
    fun f2(x: Float): String = String.format(Locale.US, "%.2f", x)
    fun pct(v: Int): String = if (v < 0) "—" else "$v%"

    /** 频率短格式：2400MHz -> 2.40GHz，格子窄不换行。 */
    fun ghz(mhz: Int): String = if (mhz <= 0) "—" else f2(mhz / 1000f) + "GHz"

    /** 原版写法：2400Mhz，拿不到显示 --Mhz。 */
    fun mhz(mhz: Int): String = if (mhz <= 0) "--Mhz" else mhz.toString() + "Mhz"

    /** 充电显示 +，放电显示 -。 */
    fun watts(charging: Boolean, w: Float): String =
        if (w < 0.005f) "0.00W" else (if (charging) "+" else "-") + f2(w) + "W"

    /** 字节数 → 人类可读（存储用 GB，网络速率用 KB/s、MB/s）。 */
    fun bytes(b: Long): String = when {
        b < 0 -> "—"
        b < 1024L -> b.toString() + "B"
        b < 1024L * 1024 -> f1(b / 1024f) + "KB"
        b < 1024L * 1024 * 1024 -> f1(b / 1048576f) + "MB"
        else -> f2(b / 1073741824f) + "GB"
    }

    fun rate(bps: Long): String = if (bps < 0) "—" else bytes(bps) + "/s"
}

/** 圆角进度条，颜色随负载变化。 */
class BarView(ctx: Context) : View(ctx) {
    /** 非 0 时固定颜色（存储条用 Scene 蓝，不随占用变色）。 */
    var fixedColor: Int = 0
    var value: Int = 0
        set(v) {
            field = v.coerceIn(0, 100)
            invalidate()
        }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.track }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val r = height / 2f
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, track)
        if (value > 0) {
            fill.color = when {
                fixedColor != 0 -> fixedColor
                value < 60 -> Theme.accent
                value < 85 -> Theme.warn
                else -> Theme.bad
            }
            canvas.drawRoundRect(0f, 0f, width * value / 100f, height.toFloat(), r, r, fill)
        }
    }
}


/** CPU 总占用柱状历史：原版式宽柱、浅蓝、方角。 */
class SparkView(ctx: Context, private val n: Int = 6) : View(ctx) {
    private val vals = IntArray(n)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    fun push(v: Int) {
        System.arraycopy(vals, 1, vals, 0, n - 1)
        vals[n - 1] = v.coerceIn(0, 100)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val slot = w / n
        val bw = slot * 0.78f
        for (i in 0 until n) {
            val bh = maxOf(h * 0.06f, h * vals[i] / 100f)
            val left = i * slot + (slot - bw) / 2f
            p.color = if (i == n - 1) Theme.accent else Theme.accentSoft
            canvas.drawRect(left, h - bh, left + bw, h, p)
        }
    }
}

/** 每核柱状图：历史浅蓝、当前一柱橙色，百分比叠在柱图上（原版式）。 */
class CoreSparkView(ctx: Context) : View(ctx) {
    private val n = 6
    private val vals = IntArray(n)
    private val d = ctx.resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF666666.toInt()
        textAlign = Paint.Align.CENTER
        textSize = 11f * d
    }

    fun push(v: Int) {
        System.arraycopy(vals, 1, vals, 0, n - 1)
        vals[n - 1] = v.coerceIn(0, 100)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val slot = w / n
        val bw = slot * 0.78f
        for (i in 0 until n) {
            val bh = maxOf(h * 0.08f, h * vals[i] / 100f)
            val left = i * slot + (slot - bw) / 2f
            p.color = if (i == n - 1) Theme.barOrange else Theme.accentSoft
            canvas.drawRect(left, h - bh, left + bw, h, p)
        }
        canvas.drawText(vals[n - 1].toString() + "%", w / 2f, 11f * d, txt)
    }
}

/**
 * 应用图标缓存：有包名用真实应用图标，系统进程/无包名/取不到用 Linux 小企鹅。
 * 缓存的是 Drawable 原型，每次返回克隆，避免同一实例被多个 ImageView 共用串 bounds。
 */
object AppIcons {
    private val cache = HashMap<String, Drawable?>()

    @Synchronized
    fun get(ctx: Context, pkg: String): Drawable {
        val key = if (pkg.isEmpty()) "" else pkg
        if (cache.size > 200) cache.clear()
        var base = cache[key]
        if (base == null && !cache.containsKey(key)) {
            base = try {
                if (key.isEmpty()) null else ctx.packageManager.getApplicationIcon(key)
            } catch (_: Exception) {
                null
            }
            cache[key] = base
        }
        val src = base ?: penguin(ctx)
        return src.constantState?.newDrawable()?.mutate() ?: src
    }

    /** 后台预取一批包名图标，列表刷新时主线程只读缓存。 */
    fun preload(ctx: Context, pkgs: Collection<String>) {
        for (pkg in pkgs) if (pkg.isNotEmpty()) get(ctx, pkg)
    }

    private var penguinCache: Drawable? = null
    private fun penguin(ctx: Context): Drawable {
        var d = penguinCache
        if (d == null) {
            d = ctx.getDrawable(R.drawable.ic_penguin)
                ?: ctx.getDrawable(android.R.drawable.sym_def_app_icon)!!
            penguinCache = d
        }
        return d
    }
}

/** 帧率历史曲线（最近 60 次有效采样），带 30/60 参考线。 */
class FpsChartView(ctx: Context) : View(ctx) {
    private var data: List<Int> = emptyList()
    private val d = ctx.resources.displayMetrics.density
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.track
        strokeWidth = 1f
        style = Paint.Style.STROKE
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.sub
        textSize = 9f * d
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.accent
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * d
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x1F2F6FDE
        style = Paint.Style.FILL
    }
    private val path = Path()

    fun setData(v: List<Int>) {
        data = v
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val l = 26f * d
        val r = width - 4f * d
        val t = 4f * d
        val b = height - 4f * d
        if (r <= l || b <= t) return
        var top = 60
        for (v in data) if (v > top) top = v
        top = ((top + 29) / 30) * 30
        for (g in intArrayOf(30, 60, 90, 120)) {
            if (g > top) continue
            val y = b - (b - t) * g / top
            canvas.drawLine(l, y, r, y, grid)
            canvas.drawText(g.toString(), 2f * d, y + 3f * d, label)
        }
        if (data.size < 2) return
        path.reset()
        for (i in data.indices) {
            val x = l + (r - l) * i / 59f
            val y = b - (b - t) * data[i].coerceIn(0, top) / top
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, line)
        path.lineTo(l + (r - l) * (data.size - 1) / 59f, b)
        path.lineTo(l, b)
        path.close()
        canvas.drawPath(path, fill)
    }
}
