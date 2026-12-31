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
 * 悬浮窗管理：点击通知弹出选项菜单 → 芯片/温度、帧率、CPU/GPU、综合、功耗 五种可拖动小窗，可同时开多个。
 * 所有方法都在主线程执行（对外入口会自行 post）。
 */
class OverlayManager(private val ctx: Context) {
    companion object {
        val TITLES = arrayOf("芯片 / 温度", "帧率", "CPU / GPU 占用", "综合监控", "功耗")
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
            y = dp(40 + hid * 70)
        }
        val body = TextView(ctx).apply {
            textSize = if (hid == 1 || hid == 4) 16f else 10f
            setTextColor(Theme.hudText)
            setTypeface(Typeface.MONOSPACE, if (hid == 1 || hid == 4) Typeface.BOLD else Typeface.NORMAL)
            setLineSpacing(0f, 0.95f)
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.rounded(0xB3121826.toInt(), dp(10))
            if (hid == 1 || hid == 4) setPadding(dp(9), dp(3), dp(9), dp(3)) else setPadding(dp(8), dp(5), dp(8), dp(6))
        }

        init {
            // 帧率/功耗小窗只有一个大数字，没有标题栏；长按关闭。其余小窗带小标题和 ✕
            if (hid != 1 && hid != 4) {
                val head = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val title = TextView(ctx).apply {
                    text = TITLES[hid]
                    textSize = 8f
                    setTextColor(Theme.hudAccent)
                }
                val close = TextView(ctx).apply {
                    text = "✕"
                    textSize = 10f
                    setTextColor(Theme.hudSub)
                    setPadding(dp(12), dp(1), 0, dp(1))
                    setOnClickListener { hide(hid, true) }
                }
                head.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                head.addView(close)
                root.addView(head)
            }
            root.addView(body)

            var sx = 0f
            var sy = 0f
            var ox = 0
            var oy = 0
            var downAt = 0L
            var moved = false
            val slop = dp(8)
            root.setOnTouchListener { _, e ->
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = e.rawX; sy = e.rawY; ox = params.x; oy = params.y
                        downAt = System.currentTimeMillis(); moved = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - sx
                        val dy = e.rawY - sy
                        if (Math.abs(dx) > slop || Math.abs(dy) > slop) moved = true
                        params.x = ox + dx.toInt()
                        params.y = oy + dy.toInt()
                        try { wm.updateViewLayout(root, params) } catch (_: Exception) {}
                    }
                    MotionEvent.ACTION_UP -> {
                        if ((hid == 1 || hid == 4) && !moved && System.currentTimeMillis() - downAt > 700L) hide(hid, true)
                    }
                }
                true
            }
        }
    }

    fun restore() {
        main.post {
            if (!Settings.canDrawOverlays(ctx)) return@post
            for (i in TITLES.indices) if (Prefs.hud(ctx, i)) show(i)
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
        Monitor.setFpsWanted("hud", huds.containsKey(1) || huds.containsKey(3))
        Monitor.setFastWanted("hud", huds.isNotEmpty())
    }

    fun update(s: Snapshot) {
        if (huds.isEmpty()) return
        main.post {
            for (h in huds.values) {
                val t = render(h.hid, s)
                if (h.body.text.toString() != t) h.body.text = t
            }
        }
    }

    fun destroy() {
        main.post {
            for (id in huds.keys.toList()) hide(id, false)
            hideMenu()
        }
    }

    private fun shortName(n: String): String = when (n) {
        "内存 DDR" -> "DDR"
        "机身/外壳" -> "机身"
        "电源/充电" -> "电源"
        "基带/射频" -> "基带"
        "相机/视频" -> "相机"
        else -> n
    }

    private fun render(id: Int, s: Snapshot): String {
        when (id) {
            0 -> {
                val sb = StringBuilder()
                sb.append(Fmt.watts(s.charging, s.powerW))
                if (!s.rootOk) return sb.append("\n需要 Root").toString()
                var i = 0
                for (g in s.tempGroups) {
                    if (i % 2 == 0) sb.append('\n') else sb.append("  ")
                    sb.append(shortName(g.first)).append(' ').append(Fmt.f1(g.second)).append('°')
                    i++
                }
                return sb.toString()
            }
            1 -> {
                return if (!s.rootOk || s.fps < 0) "--" else s.fps.toString()
            }
            3 -> {
                // 综合：CPU/GPU/温度/功耗/帧率/网络，一屏看全（数据都来自现有 Snapshot，不新增采样）
                val sb = StringBuilder()
                sb.append(Fmt.watts(s.charging, s.powerW))
                sb.append("  ").append(if (s.fps < 0) "--" else s.fps.toString()).append(" FPS")
                if (!s.rootOk) return sb.append("\n需要 Root").toString()
                sb.append("\nCPU ").append(Fmt.pct(s.cpuTotal))
                val cpuT = s.tempGroups.firstOrNull { it.first == "CPU" }
                if (cpuT != null) sb.append(' ').append(Fmt.f1(cpuT.second)).append('°')
                sb.append("\nGPU ").append(Fmt.pct(s.gpuUsage))
                if (s.gpuFreqMhz > 0) sb.append(' ').append(s.gpuFreqMhz).append("MHz")
                val gpuT = s.tempGroups.firstOrNull { it.first == "GPU" }
                if (gpuT != null) sb.append(' ').append(Fmt.f1(gpuT.second)).append('°')
                sb.append("\n电池 ").append(Fmt.f1(s.battTemp)).append("°  ").append(s.battPct).append('%')
                if (s.netRxBps >= 0 || s.netTxBps >= 0) {
                    sb.append("\n↓").append(Fmt.rate(s.netRxBps)).append(" ↑").append(Fmt.rate(s.netTxBps))
                }
                return sb.toString()
            }
            4 -> {
                return Fmt.watts(s.charging, s.powerW)
            }
            else -> {
                if (!s.rootOk) return "需要 Root"
                val sb = StringBuilder()
                sb.append("CPU ").append(Fmt.pct(s.cpuTotal))
                sb.append("  GPU ").append(Fmt.pct(s.gpuUsage))
                if (s.gpuFreqMhz > 0) sb.append(' ').append(s.gpuFreqMhz).append("MHz")
                s.cores.forEachIndexed { i, c ->
                    sb.append(if (i % 4 == 0) '\n' else ' ')
                    sb.append(c.usage).append('%')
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
                setTextColor(Theme.hudAccent)
                setTypeface(null, Typeface.BOLD)
                setPadding(0, 0, 0, dp(6))
            })
            for (i in TITLES.indices) {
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
                setTextColor(Theme.hudAccent)
                setTypeface(null, Typeface.BOLD)
            },
            LinearLayout.LayoutParams(dp(30), LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        r.addView(TextView(ctx).apply {
            text = caption
            textSize = 15f
            setTextColor(Theme.hudText)
        })
        return r
    }
}
