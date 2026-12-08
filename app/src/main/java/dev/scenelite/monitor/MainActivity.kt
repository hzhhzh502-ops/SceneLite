package dev.scenelite.monitor

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

class MainActivity : Activity(), Monitor.Listener {
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    private val ui = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private var page = 0
    private var resumed = false

    private lateinit var pages: List<View>
    private lateinit var tabViews: List<TextView>

    // ---- 概览页 ----
    private lateinit var tvRoot: TextView
    private lateinit var btnService: Button
    private lateinit var tvCpu: TextView
    private lateinit var barCpu: BarView
    private lateinit var coreBox: LinearLayout
    private val coreVals = ArrayList<TextView>()
    private val coreBars = ArrayList<BarView>()
    private lateinit var tvGpu: TextView
    private lateinit var tvGpuSub: TextView
    private lateinit var barGpu: BarView
    private lateinit var tvPower: TextView
    private lateinit var tvPowerSub: TextView
    private lateinit var tvBatt: TextView
    private lateinit var tvFps: TextView
    private lateinit var tvFgApp: TextView
    private lateinit var tvTemps: TextView
    private lateinit var tvTempRaw: TextView
    private lateinit var tvMem: TextView
    private lateinit var barMem: BarView

    // ---- 进程页 ----
    private lateinit var procList: ListView
    private lateinit var procHint: TextView
    private lateinit var btnSortMem: Button
    private lateinit var btnSortCpu: Button
    private val adapter = ProcAdapter()
    private var sortMode = 0
    private var procs: List<Proc> = emptyList()
    private var procBusy = false
    private lateinit var sampler: ProcSampler

    // ---- 设置页 ----
    private lateinit var tvOverlay: TextView
    private lateinit var tvNotif: TextView
    private lateinit var tvRootState: TextView

    private fun dp(v: Int): Int = Theme.dp(this, v.toFloat())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Theme.bg))
        sampler = ProcSampler(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.bg)
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        val frame = FrameLayout(this)
        pages = listOf(buildOverview(), buildProcesses(), buildSettings())
        for (p in pages) frame.addView(p, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(frame, LinearLayout.LayoutParams(MATCH, 0, 1f))
        root.addView(buildTabs(), LinearLayout.LayoutParams(MATCH, WRAP))
        setContentView(root)
        selectPage(0)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
        exec.execute { Guard.refresh(this) }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        Monitor.addListener(this, this)
        Monitor.setFpsWanted("activity", true)
        refreshStatus()
        ui.post(procTick)
        // 在后台检测 root（首次会触发 su 授权弹窗）
        exec.execute {
            if (RootShell.ok == null) RootShell.check()
            runOnUiThread { refreshStatus() }
        }
    }

    override fun onPause() {
        resumed = false
        ui.removeCallbacks(procTick)
        Monitor.setFpsWanted("activity", false)
        Monitor.removeListener(this)
        super.onPause()
    }

    override fun onSnapshot(s: Snapshot) {
        runOnUiThread { if (resumed) bind(s) }
    }

    // ================= 通用控件 =================

    private fun tv(text: String, sp: Float, color: Int = Theme.text, bold: Boolean = false, mono: Boolean = false): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = sp
        t.setTextColor(color)
        val face = if (mono) Typeface.MONOSPACE else Typeface.DEFAULT
        t.setTypeface(face, if (bold) Typeface.BOLD else Typeface.NORMAL)
        return t
    }

    private fun card(title: String): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.background = Theme.rounded(Theme.card, dp(16))
        c.setPadding(dp(16), dp(14), dp(16), dp(14))
        c.addView(tv(title, 12f, Theme.sub, true))
        return c
    }

    private fun lp(top: Int = 0): LinearLayout.LayoutParams {
        val p = LinearLayout.LayoutParams(MATCH, WRAP)
        p.topMargin = dp(top)
        return p
    }

    private fun bar(): BarView = BarView(this)
    private fun barLp(top: Int = 8): LinearLayout.LayoutParams {
        val p = LinearLayout.LayoutParams(MATCH, dp(8))
        p.topMargin = dp(top)
        return p
    }

    private fun button(label: String, onTap: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.setTextColor(Theme.text)
        b.isAllCaps = false
        b.background = Theme.rounded(Theme.card2, dp(12))
        b.setOnClickListener { onTap() }
        return b
    }

    private fun toast(s: String) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    // ================= 概览页 =================

    private fun buildOverview(): View {
        val sv = ScrollView(this)
        sv.isVerticalScrollBarEnabled = false
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(16), dp(12), dp(16), dp(20))
        sv.addView(col, FrameLayout.LayoutParams(MATCH, WRAP))

        col.addView(tv("SCENE LITE", 12f, Theme.accent, true))
        col.addView(tv("设备性能", 28f, Theme.text, true))
        col.addView(tv(Build.MANUFACTURER + " " + Build.MODEL + " · Android " + Build.VERSION.RELEASE, 12f, Theme.sub))

        tvRoot = tv("", 13f, Theme.warn)
        tvRoot.background = Theme.rounded(0x33FFB86B, dp(10))
        tvRoot.setPadding(dp(12), dp(10), dp(12), dp(10))
        tvRoot.visibility = View.GONE
        col.addView(tvRoot, lp(12))

        val svc = card("常驻监控")
        svc.addView(tv("通知栏实时显示当前应用与功耗；点击通知弹出悬浮菜单：1 芯片/温度　2 帧率　3 CPU/GPU。", 12f, Theme.sub), lp(6))
        btnService = button("") { toggleService() }
        svc.addView(btnService, lp(10))
        col.addView(svc, lp(14))

        val cpu = card("CPU")
        tvCpu = tv("—", 30f, Theme.text, true, true)
        cpu.addView(tvCpu, lp(4))
        barCpu = bar()
        cpu.addView(barCpu, barLp(6))
        coreBox = LinearLayout(this)
        coreBox.orientation = LinearLayout.VERTICAL
        cpu.addView(coreBox, lp(10))
        col.addView(cpu, lp(12))

        val gpu = card("GPU")
        tvGpu = tv("—", 30f, Theme.text, true, true)
        gpu.addView(tvGpu, lp(4))
        tvGpuSub = tv("", 12f, Theme.sub)
        gpu.addView(tvGpuSub)
        barGpu = bar()
        gpu.addView(barGpu, barLp(8))
        col.addView(gpu, lp(12))

        val fps = card("帧率（前台应用）")
        tvFps = tv("—", 30f, Theme.text, true, true)
        fps.addView(tvFps, lp(4))
        tvFgApp = tv("", 12f, Theme.sub)
        fps.addView(tvFgApp)
        col.addView(fps, lp(12))

        val pw = card("功耗 / 电池")
        tvPower = tv("—", 30f, Theme.text, true, true)
        pw.addView(tvPower, lp(4))
        tvPowerSub = tv("", 12f, Theme.sub)
        pw.addView(tvPowerSub)
        tvBatt = tv("", 13f, Theme.text)
        pw.addView(tvBatt, lp(6))
        col.addView(pw, lp(12))

        val tp = card("芯片温度")
        tvTemps = tv("—", 14f, Theme.text, false, true)
        tp.addView(tvTemps, lp(6))
        val more = tv("展开全部温区 ▾", 12f, Theme.accent)
        tvTempRaw = tv("", 11f, Theme.sub, false, true)
        tvTempRaw.visibility = View.GONE
        more.setPadding(0, dp(10), 0, dp(4))
        more.setOnClickListener {
            val show = tvTempRaw.visibility != View.VISIBLE
            tvTempRaw.visibility = if (show) View.VISIBLE else View.GONE
            more.text = if (show) "收起 ▴" else "展开全部温区 ▾"
        }
        tp.addView(more)
        tp.addView(tvTempRaw)
        col.addView(tp, lp(12))

        val mem = card("内存")
        tvMem = tv("—", 18f, Theme.text, true, true)
        mem.addView(tvMem, lp(4))
        barMem = bar()
        mem.addView(barMem, barLp(8))
        col.addView(mem, lp(12))

        return sv
    }

    private fun ensureCoreRows(n: Int) {
        if (coreVals.size == n) return
        coreBox.removeAllViews()
        coreVals.clear()
        coreBars.clear()
        for (i in 0 until n) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            val name = tv("C$i", 12f, Theme.sub, false, true)
            row.addView(name, LinearLayout.LayoutParams(dp(34), WRAP))
            val b = bar()
            val blp = LinearLayout.LayoutParams(0, dp(6), 1f)
            blp.leftMargin = dp(6)
            blp.rightMargin = dp(10)
            row.addView(b, blp)
            val v = tv("", 12f, Theme.text, false, true)
            v.gravity = Gravity.END
            row.addView(v, LinearLayout.LayoutParams(dp(112), WRAP))
            coreBox.addView(row, lp(4))
            coreBars.add(b)
            coreVals.add(v)
        }
    }

    private fun bind(s: Snapshot) {
        if (s.rootOk) {
            tvRoot.visibility = View.GONE
        } else {
            tvRoot.visibility = View.VISIBLE
            tvRoot.text = "未获得 Root 授权：CPU / GPU / 温度 / 帧率 / 进程需要 Root。请在 KernelSU / APatch / Magisk 中授权 Scene Lite。"
        }
        tvCpu.text = Fmt.pct(s.cpuTotal)
        barCpu.value = if (s.cpuTotal < 0) 0 else s.cpuTotal
        ensureCoreRows(s.cores.size)
        for (i in s.cores.indices) {
            val c = s.cores[i]
            coreBars[i].value = c.usage
            coreVals[i].text = (if (c.freqMhz > 0) c.freqMhz.toString() + "MHz " else "") + c.usage + "%"
        }

        tvGpu.text = Fmt.pct(s.gpuUsage)
        barGpu.value = if (s.gpuUsage < 0) 0 else s.gpuUsage
        tvGpuSub.text = if (s.gpuFreqMhz > 0) "频率 " + s.gpuFreqMhz + " MHz"
        else if (s.rootOk) "未读到 GPU 节点（可在设置里运行诊断）" else ""

        tvFps.text = if (s.fps < 0) "—" else s.fps.toString() + " FPS"
        tvFgApp.text = if (s.fgLabel.isEmpty()) "未取得前台应用" else s.fgLabel + "\n" + s.fgPkg

        tvPower.text = Fmt.f2(s.powerW) + " W"
        tvPowerSub.text = (if (s.charging) "充电" else "放电") + " " + Math.abs(s.currentMa) + " mA · " + Fmt.f2(s.voltageMv / 1000f) + " V"
        tvBatt.text = "电量 " + s.battPct + "%　电池温度 " + Fmt.f1(s.battTemp) + "°C"

        tvTemps.text = if (s.tempGroups.isEmpty()) "—" else s.tempGroups.joinToString("\n") { it.first + "　" + Fmt.f1(it.second) + "°C" }
        if (tvTempRaw.visibility == View.VISIBLE) {
            tvTempRaw.text = s.tempRaw.take(60).joinToString("\n") { it.first + "  " + Fmt.f1(it.second) + "°C" }
        }

        val pct = if (s.memTotalMb > 0) s.memUsedMb * 100 / s.memTotalMb else 0
        tvMem.text = s.memUsedMb.toString() + " / " + s.memTotalMb + " MB"
        barMem.value = pct
    }

    private fun toggleService() {
        if (MonitorService.running) {
            MonitorService.stop(this)
        } else {
            if (!Settings.canDrawOverlays(this)) {
                toast("请先授予悬浮窗权限")
                openOverlaySettings()
                return
            }
            MonitorService.start(this)
        }
        ui.postDelayed({ refreshStatus() }, 500)
    }

    private fun openOverlaySettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            toast("无法打开悬浮窗设置")
        }
    }

    // ================= 进程页 =================

    private val procTick = object : Runnable {
        override fun run() {
            if (page == 1 && resumed) refreshProcs()
            ui.postDelayed(this, 3000)
        }
    }

    private fun buildProcesses(): View {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(16), dp(12), dp(16), 0)
        col.addView(tv("后台进程", 24f, Theme.text, true))
        procHint = tv("读取中…", 12f, Theme.sub)
        col.addView(procHint)

        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        btnSortMem = button("按内存") { sortMode = 0; applySort() }
        btnSortCpu = button("按 CPU") { sortMode = 1; applySort() }
        val clean = button("清理后台") { confirmClean() }
        val w = LinearLayout.LayoutParams(0, WRAP, 1f)
        w.rightMargin = dp(6)
        bar.addView(btnSortMem, w)
        bar.addView(btnSortCpu, w)
        bar.addView(clean, LinearLayout.LayoutParams(0, WRAP, 1f))
        col.addView(bar, lp(8))

        procList = ListView(this)
        procList.divider = null
        procList.dividerHeight = 0
        procList.adapter = adapter
        procList.setOnItemClickListener { _, _, pos, _ ->
            if (pos in adapter.data.indices) showProcDialog(adapter.data[pos])
        }
        col.addView(procList, LinearLayout.LayoutParams(MATCH, 0, 1f))
        return col
    }

    private fun refreshProcs() {
        if (procBusy) return
        procBusy = true
        exec.execute {
            val list = try { sampler.sample() } catch (_: Exception) { null }
            runOnUiThread {
                procBusy = false
                if (list == null) {
                    procs = emptyList()
                    procHint.text = "需要 Root 才能读取全部进程（普通应用只能看到自己）。"
                } else {
                    procs = list
                }
                applySort()
            }
        }
    }

    private fun applySort() {
        val sorted = if (sortMode == 0) procs.sortedByDescending { it.rssKb } else procs.sortedByDescending { it.cpu }
        adapter.data = sorted.take(150)
        adapter.notifyDataSetChanged()
        btnSortMem.alpha = if (sortMode == 0) 1f else 0.55f
        btnSortCpu.alpha = if (sortMode == 1) 1f else 0.55f
        if (procs.isNotEmpty()) procHint.text = "共 " + procs.size + " 个进程，点击一项可停止 / 查看"
    }

    private class Holder(val title: TextView, val sub: TextView, val right: TextView)

    private inner class ProcAdapter : BaseAdapter() {
        var data: List<Proc> = emptyList()

        override fun getCount(): Int = data.size
        override fun getItem(position: Int): Any = data[position]
        override fun getItemId(position: Int): Long = data[position].pid.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val v: View
            val h: Holder
            if (convertView == null) {
                val row = LinearLayout(this@MainActivity)
                row.orientation = LinearLayout.HORIZONTAL
                row.gravity = Gravity.CENTER_VERTICAL
                row.background = Theme.rounded(Theme.card, dp(12))
                row.setPadding(dp(14), dp(10), dp(14), dp(10))
                val texts = LinearLayout(this@MainActivity)
                texts.orientation = LinearLayout.VERTICAL
                val t = tv("", 14f, Theme.text, true)
                t.maxLines = 1
                t.ellipsize = android.text.TextUtils.TruncateAt.END
                val s = tv("", 11f, Theme.sub)
                s.maxLines = 1
                s.ellipsize = android.text.TextUtils.TruncateAt.END
                texts.addView(t)
                texts.addView(s)
                val r = tv("", 12f, Theme.accent, true, true)
                r.gravity = Gravity.END
                row.addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f))
                row.addView(r, LinearLayout.LayoutParams(WRAP, WRAP))
                val outer = LinearLayout(this@MainActivity)
                outer.setPadding(0, 0, 0, dp(6))
                outer.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
                outer.tag = Holder(t, s, r)
                v = outer
                h = outer.tag as Holder
            } else {
                v = convertView
                h = convertView.tag as Holder
            }
            val p = data[position]
            h.title.text = p.label
            h.sub.text = (if (p.pkg.isNotEmpty() && p.pkg != p.label) p.name else "PID " + p.pid) + " · UID " + p.uid
            h.right.text = (p.rssKb / 1024).toString() + " MB\n" + Fmt.f1(p.cpu) + "%"
            return v
        }
    }

    private class Act(val label: String, val action: () -> Unit)

    private fun showProcDialog(p: Proc) {
        val fg = Monitor.last?.fgPkg.orEmpty()
        val lvl = Guard.level(p, fg)
        val acts = ArrayList<Act>()
        if (lvl < 2) {
            if (p.pkg.isNotEmpty()) {
                acts.add(Act("强制停止应用（am force-stop）") {
                    confirmThen(lvl, "强制停止「" + p.label + "」？") { runRoot("已强制停止 " + p.label) { ProcActions.forceStop(p.pkg) } }
                })
            }
            acts.add(Act("结束此进程（kill -9）") {
                confirmThen(lvl, "结束进程 " + p.name + "（PID " + p.pid + "）？") { runRoot("已发送 kill -9") { ProcActions.kill(p.pid) } }
            })
        }
        if (p.pkg.isNotEmpty()) {
            acts.add(Act("应用详情") {
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + p.pkg)))
                } catch (_: Exception) { toast("无法打开") }
            })
        }
        acts.add(Act("复制进程名") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("process", p.name))
            toast("已复制")
        })
        val title = if (lvl == 2) p.label + "（系统关键进程，已保护）" else p.label
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title)
            .setItems(acts.map { it.label }.toTypedArray()) { _, which -> acts[which].action() }
            .show()
    }

    private fun confirmThen(level: Int, msg: String, block: () -> Unit) {
        if (level < 1) { block(); return }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("确认操作")
            .setMessage(msg + "\n\n这是系统应用或当前前台应用，停止后可能导致功能异常或闪退。")
            .setPositiveButton("继续") { _, _ -> block() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun runRoot(okMsg: String, job: () -> Boolean) {
        exec.execute {
            val ok = try { job() } catch (_: Exception) { false }
            runOnUiThread {
                toast(if (ok) okMsg else "操作失败（Root 不可用？）")
                if (ok) ui.postDelayed({ refreshProcs() }, 600)
            }
        }
    }

    private fun confirmClean() {
        val fg = Monitor.last?.fgPkg.orEmpty()
        val targets = procs.filter { it.uid >= 10000 && it.pkg.isNotEmpty() && Guard.level(it, fg) == 0 }
            .map { it.pkg }.toSet()
        if (targets.isEmpty()) { toast("没有可清理的后台应用"); return }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("清理后台")
            .setMessage("将强制停止 " + targets.size + " 个第三方应用。\n当前前台应用、桌面、输入法、本应用不会被停止。")
            .setPositiveButton("清理") { _, _ ->
                runRoot("已清理 " + targets.size + " 个应用") { ProcActions.forceStopAll(targets) > 0 }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ================= 设置页 =================

    private fun buildSettings(): View {
        val sv = ScrollView(this)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(16), dp(12), dp(16), dp(20))
        sv.addView(col, FrameLayout.LayoutParams(MATCH, WRAP))
        col.addView(tv("设置", 24f, Theme.text, true))

        val perm = card("权限")
        tvOverlay = tv("", 14f, Theme.text)
        perm.addView(tvOverlay, lp(8))
        perm.addView(button("悬浮窗权限") { openOverlaySettings() }, lp(6))
        tvNotif = tv("", 14f, Theme.text)
        perm.addView(tvNotif, lp(12))
        perm.addView(button("通知设置") {
            try {
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            } catch (_: Exception) { toast("无法打开") }
        }, lp(6))
        perm.addView(button("加入电池优化白名单") {
            try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) { toast("无法打开") }
        }, lp(12))
        col.addView(perm, lp(12))

        val rt = card("Root")
        tvRootState = tv("", 14f, Theme.text)
        rt.addView(tvRootState, lp(8))
        rt.addView(button("重新检测 Root") {
            tvRootState.text = "检测中…（如弹出授权请点允许）"
            exec.execute {
                RootShell.close()
                RootShell.check()
                runOnUiThread { refreshStatus() }
            }
        }, lp(6))
        col.addView(rt, lp(12))

        val boot = card("启动")
        val sw = Switch(this)
        sw.text = "开机自动启动常驻监控"
        sw.setTextColor(Theme.text)
        sw.isChecked = Prefs.autoStart(this)
        sw.setOnCheckedChangeListener { _, checked -> Prefs.setAutoStart(this, checked) }
        boot.addView(sw, lp(8))
        col.addView(boot, lp(12))

        val diag = card("诊断")
        diag.addView(tv("在你的 K80 Pro 上读取各节点、前台应用和帧率图层的实际情况，用来排查某项显示为「—」的原因。", 12f, Theme.sub), lp(6))
        diag.addView(button("运行诊断并显示") { runDiag() }, lp(10))
        col.addView(diag, lp(12))

        return sv
    }

    private fun runDiag() {
        toast("诊断中，约需几秒…")
        exec.execute {
            val text = try { Diag.run(this) } catch (e: Exception) { "诊断失败: " + e }
            runOnUiThread {
                val t = TextView(this)
                t.text = text
                t.textSize = 11f
                t.typeface = Typeface.MONOSPACE
                t.setTextIsSelectable(true)
                t.setPadding(dp(16), dp(8), dp(16), dp(8))
                val sc = ScrollView(this)
                sc.addView(t)
                AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("诊断结果")
                    .setView(sc)
                    .setPositiveButton("复制") { _, _ ->
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("scene-lite-diag", text))
                        toast("已复制")
                    }
                    .setNegativeButton("关闭", null)
                    .show()
            }
        }
    }

    private fun refreshStatus() {
        btnService.text = if (MonitorService.running) "停止常驻监控" else "启动常驻监控"
        val canOverlay = Settings.canDrawOverlays(this)
        tvOverlay.text = "悬浮窗：" + if (canOverlay) "已授权" else "未授权"
        tvOverlay.setTextColor(if (canOverlay) Theme.accent else Theme.warn)
        val notifOk = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        tvNotif.text = "通知：" + if (notifOk) "已授权" else "未授权"
        tvNotif.setTextColor(if (notifOk) Theme.accent else Theme.warn)
        val r = RootShell.ok
        tvRootState.text = "Root：" + when (r) { true -> "已授权（su 可用）"; false -> "未授权 / 不可用"; null -> "尚未检测" }
        tvRootState.setTextColor(if (r == true) Theme.accent else Theme.warn)
    }

    // ================= 底部标签 =================

    private fun buildTabs(): View {
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.setBackgroundColor(Theme.card)
        val names = listOf("概览", "进程", "设置")
        val list = ArrayList<TextView>()
        for (i in names.indices) {
            val t = tv(names[i], 14f, Theme.sub, true)
            t.gravity = Gravity.CENTER
            t.setPadding(0, dp(14), 0, dp(14))
            t.setOnClickListener { selectPage(i) }
            bar.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f))
            list.add(t)
        }
        tabViews = list
        return bar
    }

    private fun selectPage(i: Int) {
        page = i
        for (k in pages.indices) pages[k].visibility = if (k == i) View.VISIBLE else View.GONE
        for (k in tabViews.indices) tabViews[k].setTextColor(if (k == i) Theme.accent else Theme.sub)
        if (i == 1) refreshProcs()
        if (i == 2) refreshStatus()
    }
}
