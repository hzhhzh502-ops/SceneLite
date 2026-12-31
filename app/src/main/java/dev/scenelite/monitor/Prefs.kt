package dev.scenelite.monitor

import android.content.Context

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("scene_lite", Context.MODE_PRIVATE)

    fun autoStart(c: Context): Boolean = sp(c).getBoolean("autostart", false)
    fun setAutoStart(c: Context, v: Boolean) { sp(c).edit().putBoolean("autostart", v).apply() }

    fun hud(c: Context, id: Int): Boolean = sp(c).getBoolean("hud_$id", false)
    fun setHud(c: Context, id: Int, v: Boolean) { sp(c).edit().putBoolean("hud_$id", v).apply() }

    /** 界面/悬浮窗可见时的采样间隔（秒）：1 / 2 / 3。只有常驻通知时至少 2 秒，保留自适应省电。 */
    fun sampleInterval(c: Context): Int = sp(c).getInt("sample_interval", 1).coerceIn(1, 3)
    fun setSampleInterval(c: Context, v: Int) { sp(c).edit().putInt("sample_interval", v.coerceIn(1, 3)).apply() }
}
