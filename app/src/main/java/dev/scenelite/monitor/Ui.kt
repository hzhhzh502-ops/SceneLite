package dev.scenelite.monitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.View
import java.util.Locale

object Theme {
    val bg = 0xFFEBEBEB.toInt()
    val card = 0xFFFFFFFF.toInt()
    val card2 = 0xFFEEF2F9.toInt()
    val accent = 0xFF3574DB.toInt()
    val accentSoft = 0xFF8FB0E8.toInt()
    val text = 0xFF1C1C1E.toInt()
    val sub = 0xFF7A7F8A.toInt()
    val warn = 0xFFE08A1E.toInt()
    val bad = 0xFFE5484D.toInt()
    val track = 0xFFE4E8EF.toInt()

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

    /** 充电显示 +，放电显示 -。 */
    fun watts(charging: Boolean, w: Float): String =
        if (w < 0.005f) "0.00W" else (if (charging) "+" else "-") + f2(w) + "W"
}

/** 圆角进度条，颜色随负载变化。 */
class BarView(ctx: Context) : View(ctx) {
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
                value < 60 -> Theme.accent
                value < 85 -> Theme.warn
                else -> Theme.bad
            }
            canvas.drawRoundRect(0f, 0f, width * value / 100f, height.toFloat(), r, r, fill)
        }
    }
}


/** 迷你柱状历史（最近 n 次采样）。 */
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
        val bw = slot * 0.72f
        for (i in 0 until n) {
            val bh = maxOf(h * 0.2f, h * vals[i] / 100f)
            val left = i * slot + (slot - bw) / 2f
            p.color = if (i == n - 1) Theme.accent else Theme.accentSoft
            canvas.drawRoundRect(left, h - bh, left + bw, h, bw / 2f, bw / 2f, p)
        }
    }
}
