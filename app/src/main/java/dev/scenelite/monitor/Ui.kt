package dev.scenelite.monitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.View
import java.util.Locale

object Theme {
    val bg = 0xFF0E121B.toInt()
    val card = 0xFF1A2030.toInt()
    val card2 = 0xFF252D42.toInt()
    val accent = 0xFF5CE0B0.toInt()
    val text = 0xFFF2F5FA.toInt()
    val sub = 0xFF9AA6BA.toInt()
    val warn = 0xFFFFB86B.toInt()
    val bad = 0xFFFF6B6B.toInt()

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
}

/** 圆角进度条，颜色随负载变化。 */
class BarView(ctx: Context) : View(ctx) {
    var value: Int = 0
        set(v) {
            field = v.coerceIn(0, 100)
            invalidate()
        }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2A3350.toInt() }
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
