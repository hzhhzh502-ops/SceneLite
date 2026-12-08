package dev.scenelite.monitor

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 悬浮窗管理：点击通知弹出选项菜单 → 选择 1.芯片/温度 2.帧率 3.CPU/GPU 后出现可拖动的监控小窗。
 * 所有方法都在主线程执行（对外入口会自行 post）。
 */
class OverlayManager(private val ctx: Context) {
    companion object {
        val TITLES = arrayOf("芯片 / 温度", "帧率", "CPU / GPU 占用")
    }

    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val huds = HashMap<Int, Hud>()
    private var menu: View? = null

    private fun dp(v: Int): Int = Theme.dp(ctx, v.toFloat())
    private fun toast(s: String) { Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show() }

    private fun newParams(): WindowManager.LayoutParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    )

    // ---------------- 监控小窗 ----------------

    private inner class Hud(val hid: Int) {
        val params = newParams().apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(10)
            y = dp(90 + hid * 150)
        }
        val body = TextView(ctx).apply {
            textSize = if (hid == 1) 22f else 12f
            setTextColor(Theme.text)
            setTypeface(Typeface.MONOSPACE, if (hid == 1) Typeface.BOLD else Typeface.NORMAL)
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.rounded(0xE6121826.toInt(), dp(12))
            setPadding(dp(10), dp(6), dp(10), dp(8))
        }

        init {
            val head = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val title = TextView(ctx).apply {
                text = TITLES[hid]
                textSize = 10f
                setTextColor(Theme.accent)
            }
            val close = TextView(ctx).apply {
                text = "✕"
                textSize = 13f
                setTextColor(Theme.sub)
                setPadding(dp(16), dp(2), 0, dp(2))
                setOnClickListener { hide(hid, true) }
            }
            head.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            head.addView(close)
            root.addView(head)
            root.addView(body)

            var sx = 0f
            var sy = 0f
            var ox = 0
            var oy = 0
            root.setOnTouchListener { _, e ->
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = e.rawX; sy = e.rawY; ox = params.x; oy = params.y
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = ox + (e.rawX - sx).toInt()
                        params.y = oy + (e.rawY - sy).toInt()
                        try { wm.updateViewLayout(root, params) } catch (_: Exception) {}
                    }
                }
                true
            }
        }
    }

    fun restore() {
        main.post {
            if (!Settings.canDrawOverlays(ctx)) return@post
            for (i in 0..2) if (Prefs.hud(ctx, i)) show(i)
        }
    }

    fun toggle(id: Int) {
        if (huds.containsKey(id)) hide(id, true) else show(id)
    }

    private fun show(id: Int) {
        if (huds.containsKey(id)) return
        if (!Settings.canDrawOverlays(ctx)) { toast("请先授予悬浮窗权限"); return }
        val h = Hud(id)
        try {
            wm.addView(h.root, h.params)
            huds[id] = h
            Prefs.setHud(ctx, id, true)
            Monitor.last?.let { h.body.text = render(id, it) }
        } catch (_: Exception) {
            toast("无法显示悬浮窗")
        }
        syncFps()
    }

    private fun hide(id: Int, persist: Boolean) {
        val h = huds.remove(id) ?: return
        try { wm.removeView(h.root) } catch (_: Exception) {}
        if (persist) Prefs.setHud(ctx, id, false)
        syncFps()
    }

    private fun syncFps() {
        Monitor.setFpsWanted("hud", huds.containsKey(1))
    }

    fun update(s: Snapshot) {
        main.post {
            for (h in huds.values) h.body.text = render(h.hid, s)
        }
    }

    fun destroy() {
        main.post {
            for (id in huds.keys.toList()) hide(id, false)
            hideMenu()
        }
    }

    private fun render(id: Int, s: Snapshot): String {
        when (id) {
            0 -> {
                if (!s.rootOk) return "需要 Root 授权"
                if (s.tempGroups.isEmpty()) return "未读到温度节点"
                return s.tempGroups.joinToString("\n") { it.first + "  " + Fmt.f1(it.second) + "°C" }
            }
            1 -> {
                if (!s.rootOk) return "需要 Root 授权"
                val f = if (s.fps < 0) "—" else s.fps.toString()
                val app = if (s.fgLabel.isEmpty()) "" else "\n" + s.fgLabel
                return "FPS $f$app"
            }
            else -> {
                if (!s.rootOk) return "需要 Root 授权"
                val sb = StringBuilder()
                sb.append("CPU  ").append(Fmt.pct(s.cpuTotal)).append('\n')
                val g = if (s.gpuFreqMhz > 0) "  " + s.gpuFreqMhz + "MHz" else ""
                sb.append("GPU  ").append(Fmt.pct(s.gpuUsage)).append(g)
                s.cores.forEachIndexed { i, c ->
                    sb.append(if (i % 4 == 0) '\n' else ' ')
                    sb.append('C').append(i).append(' ').append(c.usage).append('%')
                }
                return sb.toString()
            }
        }
    }

    // ---------------- 点击通知后的选项菜单 ----------------

    fun showMenu() {
        main.post {
            if (!Settings.canDrawOverlays(ctx)) {
                toast("请先在 Scene Lite 里授予悬浮窗权限")
                return@post
            }
            hideMenu()
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = Theme.rounded(0xF2161C2B.toInt(), dp(18))
                setPadding(dp(18), dp(16), dp(18), dp(8))
            }
            card.addView(TextView(ctx).apply {
                text = "Scene Lite · 悬浮监控"
                textSize = 13f
                setTextColor(Theme.accent)
                setTypeface(null, Typeface.BOLD)
                setPadding(0, 0, 0, dp(6))
            })
            for (i in 0..2) {
                val on = huds.containsKey(i)
                card.addView(menuRow((i + 1).toString(), TITLES[i] + (if (on) "   · 已开启，点击关闭" else "")) {
                    toggle(i)
                    hideMenu()
                })
            }
            card.addView(menuRow("↗", "打开 Scene Lite") {
                hideMenu()
                try {
                    ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {}
            })
            card.addView(menuRow("✕", "关闭菜单") { hideMenu() })
            card.setOnTouchListener { _, e ->
                if (e.action == MotionEvent.ACTION_OUTSIDE) hideMenu()
                false
            }
            val p = newParams().apply {
                gravity = Gravity.CENTER
                width = (ctx.resources.displayMetrics.widthPixels * 0.78f).toInt()
                flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            }
            try {
                wm.addView(card, p)
                menu = card
            } catch (_: Exception) {
                toast("无法显示菜单")
            }
        }
    }

    private fun hideMenu() {
        val m = menu ?: return
        try { wm.removeView(m) } catch (_: Exception) {}
        menu = null
    }

    private fun menuRow(badge: String, caption: String, onTap: () -> Unit): View {
        val r = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(12), dp(4), dp(12))
            setOnClickListener { onTap() }
        }
        r.addView(
            TextView(ctx).apply {
                text = badge
                textSize = 16f
                gravity = Gravity.CENTER
                setTextColor(Theme.accent)
                setTypeface(null, Typeface.BOLD)
            },
            LinearLayout.LayoutParams(dp(30), LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        r.addView(TextView(ctx).apply {
            text = caption
            textSize = 15f
            setTextColor(Theme.text)
        })
        return r
    }
}
