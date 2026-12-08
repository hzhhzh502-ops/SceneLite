package dev.scenelite.monitor

import android.content.Context

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("scene_lite", Context.MODE_PRIVATE)

    fun autoStart(c: Context): Boolean = sp(c).getBoolean("autostart", false)
    fun setAutoStart(c: Context, v: Boolean) { sp(c).edit().putBoolean("autostart", v).apply() }

    fun hud(c: Context, id: Int): Boolean = sp(c).getBoolean("hud_$id", false)
    fun setHud(c: Context, id: Int, v: Boolean) { sp(c).edit().putBoolean("hud_$id", v).apply() }
}
