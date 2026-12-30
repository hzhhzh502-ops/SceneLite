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
import android.os.SystemClock
import android.graphics.drawable.Drawable
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

class MainActivity : Activity(), Monitor.Listener {
    internal val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    internal val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    private val ui = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private var page = 0
    private var resumed = false

    private lateinit var usagePage: UsagePage
    private lateinit var chargePage: ChargePage
    private lateinit var pages: List<View>
    private lateinit var navIcons: List<ImageView>
    private lateinit var navLabels: List<TextView>
    private lateinit var ivPower: ImageView
    private lateinit var ivGear: ImageView

    // ---- 概览页 ----
    private class CoreCell(val pct: TextView, val spark: SparkView, val freq: TextView, val range: TextView)

    private lateinit var tvRoot: TextView
    private lateinit var btnService: Button
    private lateinit var memRing: RingView
    private lateinit var barPhys: BarView
    private lateinit var barSwap: BarView
    private lateinit var tvPhys: TextView
    private lateinit var tvSwap: TextView
    private lateinit var tvMemTail: TextView
    private lateinit var gpuRing: RingView
    private lateinit var tvGpuFreq: TextView
    private lateinit var tvGpuLoad: TextView
    private lateinit var tvGpuInfo: TextView
    private lateinit var topBox: LinearLayout
    private lateinit var tvCpuTemp: TextView
    private lateinit var tvSoc: TextView
    private lateinit var tvCpuLoad: TextView
    private lateinit var cpuSpark: SparkView
    private lateinit var coreGrid: LinearLayout
    private val coreCells = ArrayList<CoreCell>()
    private lateinit var tvPower: TextView
    private lateinit var tvBattV: TextView
    private lateinit var tvBattT: TextView
    private lateinit var tvUptime: TextView
    private lateinit var tvFps: TextView
    private lateinit var tvFpsSub: TextView
    private val appIcons = HashMap<String, Drawable?>()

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

    internal fun dp(v: Int): Int = Theme.dp(this, v.toFloat())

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
        BatteryLog.load(this)
        usagePage = UsagePage(this)
        chargePage = ChargePage(this)
        pages = listOf(buildOverview(), buildProcesses(), usagePage.view, chargePage.view, buildSettings())
        for (p in pages) frame.addView(p, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(buildTopBar(), LinearLayout.LayoutParams(MATCH, WRAP))
        root.addView(frame, LinearLayout.LayoutParams(MATCH, 0, 1f))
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
        syncMonitorDemand()
        refreshStatus()
        ui.post(procTick)
        ui.post(statTick)
        // 在后台检测 root（首次会触发 su 授权弹窗）
        exec.execute {
            if (RootShell.ok == null) RootShell.check()
            runOnUiThread { refreshStatus() }
        }
    }

    /** 只有概览页需要帧率和 1 秒采样；进程/耗电/充电/设置页不跑 SurfaceFlinger dumpsys。 */
    private fun syncMonitorDemand() {
        val overview = resumed && page == 0
        Monitor.setFpsWanted("activity", overview)
        Monitor.setFastWanted("activity", overview)
    }

    override fun onPause() {
        resumed = false
        ui.removeCallbacks(procTick)
        ui.removeCallbacks(statTick)
        Monitor.setFpsWanted("activity", false)
        Monitor.setFastWanted("activity", false)
        Monitor.removeListener(this)
        super.onPause()
    }

    override fun onDestroy() {
        exec.shutdown()
        super.onDestroy()
    }

    override fun onSnapshot(s: Snapshot) {
        runOnUiThread { if (resumed) bind(s) }
    }

    // ================= 通用控件 =================

    internal fun tv(text: String, sp: Float, color: Int = Theme.text, bold: Boolean = false, mono: Boolean = false): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = sp
        t.setTextColor(color)
        val face = if (mono) Typeface.MONOSPACE else Typeface.DEFAULT
        t.setTypeface(face, if (bold) Typeface.BOLD else Typeface.NORMAL)
        return t
    }

    internal fun card(title: String): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.background = Theme.rounded(Theme.card, dp(16))
        c.setPadding(dp(16), dp(14), dp(16), dp(14))
        c.addView(tv(title, 12f, Theme.sub, true))
        return c
    }

    internal fun lp(top: Int = 0): LinearLayout.LayoutParams {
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

    // ================= 概览页（仿 Scene）=================

    private fun plainCard(): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.background = Theme.rounded(Theme.card, dp(16))
        c.setPadding(dp(16), dp(14), dp(16), dp(14))
        return c
    }

    private fun iconRow(res: Int, t: TextView): View {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, dp(8), 0, dp(8))
        val iv = ImageView(this)
        iv.setImageResource(res)
        iv.setColorFilter(Theme.sub)
        row.addView(iv, LinearLayout.LayoutParams(dp(22), dp(22)))
        t.setPadding(dp(10), 0, 0, 0)
        row.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f))
        return row
    }

    private fun centered(t: TextView): TextView {
        t.gravity = Gravity.CENTER
        return t
    }

    private fun buildOverview(): View {
        val sv = ScrollView(this)
        sv.isVerticalScrollBarEnabled = false
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(12), dp(6), dp(12), dp(16))
        sv.addView(col, FrameLayout.LayoutParams(MATCH, WRAP))

        tvRoot = tv("", 13f, Theme.warn)
        tvRoot.background = Theme.rounded(0x33E08A1E, dp(10))
        tvRoot.setPadding(dp(12), dp(10), dp(12), dp(10))
        tvRoot.visibility = View.GONE
        col.addView(tvRoot)

        // ---- 内存 ----
        val mem = plainCard()
        val memRow = LinearLayout(this)
        memRow.orientation = LinearLayout.HORIZONTAL
        memRow.gravity = Gravity.CENTER_VERTICAL
        memRing = RingView(this)
        memRing.ringColor = Theme.accentSoft
        memRing.centerText = "Memory"
        memRow.addView(memRing, LinearLayout.LayoutParams(dp(100), dp(100)))
        val mc = LinearLayout(this)
        mc.orientation = LinearLayout.VERTICAL
        barPhys = bar()
        mc.addView(barPhys, barLp(0))
        tvPhys = tv("", 14f, Theme.text)
        mc.addView(tvPhys, lp(4))
        barSwap = bar()
        mc.addView(barSwap, barLp(12))
        tvSwap = tv("", 14f, Theme.text)
        mc.addView(tvSwap, lp(4))
        tvMemTail = tv("", 12f, Theme.sub)
        mc.addView(tvMemTail, lp(10))
        val mlp = LinearLayout.LayoutParams(0, WRAP, 1f)
        mlp.leftMargin = dp(16)
        mlp.rightMargin = dp(10)
        memRow.addView(mc, mlp)
        val clean = ImageView(this)
        clean.setImageResource(R.drawable.ic_clean)
        clean.setPadding(dp(9), dp(9), dp(9), dp(9))
        clean.background = Theme.rounded(Theme.accentSoft, dp(20))
        clean.setOnClickListener { cleanMemory() }
        memRow.addView(clean, LinearLayout.LayoutParams(dp(40), dp(40)))
        mem.addView(memRow)
        col.addView(mem, lp(0))

        // ---- GPU ----
        val gpu = plainCard()
        val gpuRow = LinearLayout(this)
        gpuRow.orientation = LinearLayout.HORIZONTAL
        gpuRow.gravity = Gravity.CENTER_VERTICAL
        gpuRing = RingView(this)
        gpuRing.ringColor = Theme.accentSoft
        gpuRing.centerText = "GPU"
        gpuRow.addView(gpuRing, LinearLayout.LayoutParams(dp(100), dp(100)))
        val gc = LinearLayout(this)
        gc.orientation = LinearLayout.VERTICAL
        tvGpuFreq = tv("—", 26f, Theme.text, true)
        gc.addView(tvGpuFreq)
        tvGpuLoad = tv("", 15f, Theme.sub)
        gc.addView(tvGpuLoad, lp(2))
        tvGpuInfo = tv("", 11f, Theme.sub)
        gc.addView(tvGpuInfo, lp(6))
        val glp = LinearLayout.LayoutParams(0, WRAP, 1f)
        glp.leftMargin = dp(16)
        gpuRow.addView(gc, glp)
        gpu.addView(gpuRow)
        col.addView(gpu, lp(12))

        // ---- CPU ----
        val cpu = plainCard()
        val cpuTop = LinearLayout(this)
        cpuTop.orientation = LinearLayout.HORIZONTAL
        topBox = LinearLayout(this)
        topBox.orientation = LinearLayout.VERTICAL
        cpuTop.addView(topBox, LinearLayout.LayoutParams(0, WRAP, 1.15f))
        val divider = View(this)
        divider.setBackgroundColor(Theme.track)
        val dlp = LinearLayout.LayoutParams(dp(1), MATCH)
        dlp.leftMargin = dp(10)
        dlp.rightMargin = dp(10)
        cpuTop.addView(divider, dlp)
        val rc = LinearLayout(this)
        rc.orientation = LinearLayout.VERTICAL
        rc.gravity = Gravity.CENTER_HORIZONTAL
        tvCpuTemp = tv("", 14f, Theme.sub)
        tvCpuTemp.gravity = Gravity.END
        rc.addView(tvCpuTemp, LinearLayout.LayoutParams(MATCH, WRAP))
        rc.addView(centered(tv("CPU", 26f, Theme.sub, true)), lp(10))
        cpuSpark = SparkView(this, 14)
        rc.addView(cpuSpark, LinearLayout.LayoutParams(dp(150), dp(22)))
        tvSoc = centered(tv("", 20f, Theme.text, true))
        rc.addView(tvSoc, lp(4))
        tvCpuLoad = centered(tv("", 14f, Theme.sub))
        rc.addView(tvCpuLoad, lp(2))
        cpuTop.addView(rc, LinearLayout.LayoutParams(0, WRAP, 1f))
        cpu.addView(cpuTop)
        val hr = View(this)
        hr.setBackgroundColor(Theme.track)
        val hlp = LinearLayout.LayoutParams(MATCH, dp(1))
        hlp.topMargin = dp(12)
        cpu.addView(hr, hlp)
        coreGrid = LinearLayout(this)
        coreGrid.orientation = LinearLayout.VERTICAL
        cpu.addView(coreGrid, lp(12))
        col.addView(cpu, lp(12))

        // ---- 功耗 + 系统 ----
        val bottom = LinearLayout(this)
        bottom.orientation = LinearLayout.HORIZONTAL
        val pc = plainCard()
        tvPower = tv("—", 22f, Theme.text, true)
        pc.addView(iconRow(R.drawable.ic_nav_bolt, tvPower))
        tvBattV = tv("—", 18f, Theme.text, true)
        pc.addView(iconRow(R.drawable.ic_nav_battery, tvBattV))
        tvBattT = tv("—", 18f, Theme.text, true)
        pc.addView(iconRow(R.drawable.ic_temp, tvBattT))
        val pcl = LinearLayout.LayoutParams(0, WRAP, 1f)
        pcl.rightMargin = dp(6)
        bottom.addView(pc, pcl)
        val sc = plainCard()
        sc.addView(tv("Android " + Build.VERSION.RELEASE, 20f, Theme.sub, true), lp(8))
        tvUptime = tv("", 16f, Theme.sub, true)
        sc.addView(tvUptime, lp(18))
        sc.addView(tv(Build.MANUFACTURER + " " + Build.MODEL, 13f, Theme.sub), lp(18))
        val scl = LinearLayout.LayoutParams(0, MATCH, 1f)
        scl.leftMargin = dp(6)
        bottom.addView(sc, scl)
        col.addView(bottom, lp(12))

        // ---- 帧率 ----
        val fps = plainCard()
        fps.addView(tv("前台应用帧率", 12f, Theme.sub, true))
        tvFps = tv("--", 28f, Theme.text, true)
        fps.addView(tvFps, lp(4))
        tvFpsSub = tv("", 12f, Theme.sub)
        fps.addView(tvFpsSub)
        col.addView(fps, lp(12))

        return sv
    }

    private fun cleanMemory() {
        exec.execute {
            val r = RootShell.run("sync; echo 3 > /proc/sys/vm/drop_caches 2>&1")
            runOnUiThread { toast(if (r != null) "已清理系统缓存" else "需要 Root 授权") }
        }
    }

    private fun ensureCoreCells(n: Int) {
        if (coreCells.size == n) return
        coreGrid.removeAllViews()
        coreCells.clear()
        var rowBox: LinearLayout? = null
        for (i in 0 until n) {
            if (i % 4 == 0) {
                val r = LinearLayout(this)
                r.orientation = LinearLayout.HORIZONTAL
                coreGrid.addView(r, lp(if (i == 0) 0 else 14))
                rowBox = r
            }
            val cell = LinearLayout(this)
            cell.orientation = LinearLayout.VERTICAL
            cell.gravity = Gravity.CENTER_HORIZONTAL
            val pct = centered(tv("", 17f, Theme.sub, true))
            val spark = SparkView(this, 6)
            val freq = centered(tv("", 17f, Theme.text, true))
            val range = centered(tv("", 10f, Theme.sub))
            cell.addView(pct, LinearLayout.LayoutParams(MATCH, WRAP))
            cell.addView(spark, LinearLayout.LayoutParams(dp(50), dp(14)))
            cell.addView(freq, LinearLayout.LayoutParams(MATCH, WRAP))
            cell.addView(range, LinearLayout.LayoutParams(MATCH, WRAP))
            rowBox?.addView(cell, LinearLayout.LayoutParams(0, WRAP, 1f))
            coreCells.add(CoreCell(pct, spark, freq, range))
        }
    }

    private fun socLayout(cores: List<Core>): String {
        val maxes = cores.map { it.maxMhz }.filter { it > 0 }
        if (maxes.isEmpty()) return ""
        val groups = maxes.groupBy { it }.toSortedMap()
        return groups.values.joinToString("+") { it.size.toString() }
    }

    private fun bind(s: Snapshot) {
        if (s.rootOk) {
            tvRoot.visibility = View.GONE
        } else {
            tvRoot.visibility = View.VISIBLE
            tvRoot.text = "未获得 Root 授权：CPU / GPU / 温度 / 帧率 / 进程需要 Root。请在 KernelSU / APatch / Magisk 中授权 Scene Lite。"
        }

        // 内存
        val m = s.mem
        if (m.totalKb > 0) {
            val phys = ((m.totalKb - m.availKb) * 100 / m.totalKb).toInt()
            val usedFree = ((m.totalKb - m.freeKb) * 100 / m.totalKb).toInt()
            memRing.value = phys
            barPhys.value = phys
            tvPhys.text = "物理内存    " + phys + "% (" + Fmt.f1(m.totalKb / 1048576f) + "GB)"
            val swapPct = if (m.swapTotalKb > 0) ((m.swapTotalKb - m.swapFreeKb) * 100 / m.swapTotalKb).toInt() else 0
            barSwap.value = swapPct
            tvSwap.text = "交换分区    " + swapPct + "% (" + Fmt.f1(m.swapTotalKb / 1048576f) + "GB)"
            tvMemTail.text = "Used " + usedFree + "%  (" + phys + "%)      SwapCached " + (m.swapCachedKb / 1024) + "MB"
        }

        // GPU
        gpuRing.value = if (s.gpuUsage < 0) 0 else s.gpuUsage
        tvGpuFreq.text = if (s.gpuFreqMhz > 0) s.gpuFreqMhz.toString() + "MHz" else "—"
        tvGpuLoad.text = "负载： " + Fmt.pct(s.gpuUsage)
        tvGpuInfo.text = s.gpuInfo

        // CPU
        val cpuT = s.tempGroups.firstOrNull { it.first == "CPU" }
        tvCpuTemp.text = if (cpuT != null) Fmt.f1(cpuT.second) + "°C" else ""
        val lay = socLayout(s.cores)
        tvSoc.text = (if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE) + (if (lay.isNotEmpty()) " (" + lay + ")" else "")
        tvCpuLoad.text = "负载： " + Fmt.pct(s.cpuTotal)
        cpuSpark.push(if (s.cpuTotal < 0) 0 else s.cpuTotal)
        ensureCoreCells(s.cores.size)
        for (i in s.cores.indices) {
            val c = s.cores[i]
            val cell = coreCells[i]
            cell.pct.text = c.usage.toString() + "%"
            cell.spark.push(c.usage)
            cell.freq.text = if (c.freqMhz > 0) c.freqMhz.toString() + "MHz" else "—"
            cell.range.text = if (c.maxMhz > 0) c.minMhz.toString() + "~" + c.maxMhz + "MHz" else ""
        }

        // 功耗 / 电池
        tvPower.text = Fmt.watts(s.charging, s.powerW)
        tvBattV.text = s.battPct.toString() + "%  " + Fmt.f2(s.voltageMv / 1000f) + "v"
        tvBattT.text = Fmt.f1(s.battTemp) + "°C"
        val up = SystemClock.elapsedRealtime() / 1000
        tvUptime.text = "已开机  " + String.format(java.util.Locale.US, "%02d:%02d:%02d", up / 3600, (up % 3600) / 60, up % 60)

        // 帧率
        tvFps.text = if (s.fps < 0) "--" else s.fps.toString()
        tvFpsSub.text = (if (s.fgLabel.isEmpty()) "未识别前台应用" else s.fgLabel) + (if (s.fpsNote.isNotEmpty()) "  ·  " + s.fpsNote else "")
    }

    private fun iconFor(p: Proc): Drawable? {
        if (appIcons.size > 60) appIcons.clear()
        val key = if (p.pkg.isNotEmpty()) p.pkg else "?"
        return appIcons.getOrPut(key) {
            try {
                if (p.pkg.isNotEmpty()) packageManager.getApplicationIcon(p.pkg) else getDrawable(android.R.drawable.sym_def_app_icon)
            } catch (_: Exception) {
                getDrawable(android.R.drawable.sym_def_app_icon)
            }
        }
    }

    /** 概览 CPU 卡片左侧：CPU 占用最高的 5 个进程。 */
    private fun bindTop5() {
        topBox.removeAllViews()
        val top = procs.sortedByDescending { it.cpu }.take(5)
        if (top.isEmpty()) {
            topBox.addView(tv("需要 Root 才能显示进程占用", 12f, Theme.sub))
            return
        }
        for (p in top) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(0, dp(4), 0, dp(4))
            val iv = ImageView(this)
            iv.setImageDrawable(iconFor(p))
            row.addView(iv, LinearLayout.LayoutParams(dp(26), dp(26)))
            val name = tv(p.label, 13f, Theme.text)
            name.maxLines = 1
            name.ellipsize = android.text.TextUtils.TruncateAt.END
            val nlp = LinearLayout.LayoutParams(0, WRAP, 1f)
            nlp.leftMargin = dp(8)
            row.addView(name, nlp)
            row.addView(tv(Fmt.f1(p.cpu) + "%", 12f, Theme.sub))
            topBox.addView(row)
        }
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

    private val statTick = object : Runnable {
        override fun run() {
            if (resumed) {
                if (page == 2) usagePage.refresh() else if (page == 3) chargePage.refresh()
            }
            ui.postDelayed(this, 5000)
        }
    }

    internal fun confirmResetStats() {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
            .setTitle("清空统计")
            .setMessage("将删除所有耗电和充电记录，且无法恢复。")
            .setPositiveButton("清空") { _, _ ->
                BatteryLog.reset()
                usagePage.refresh()
                chargePage.refresh()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private val procTick = object : Runnable {
        override fun run() {
            if ((page == 0 || page == 1) && resumed) refreshProcs()
            ui.postDelayed(this, 5000)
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
                bindTop5()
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
            h.sub.text = (if (p.uid < 10000) "系统 · " else "") + (if (p.pkg.isNotEmpty() && p.pkg != p.label) p.name else "PID " + p.pid) + " · UID " + p.uid
            h.right.text = (p.rssKb / 1024).toString() + " MB\n" + Fmt.f1(p.cpu) + "%"
            return v
        }
    }

    // ---------- 进程详情（仿 Scene）----------

    private fun kv(label: String, value: String, mono: Boolean = true): View {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        val l = tv(label, 13f, Theme.text, true)
        val v = tv(value, 13f, Theme.sub, false, mono)
        v.setTextIsSelectable(true)
        row.addView(l, LinearLayout.LayoutParams(dp(84), WRAP))
        row.addView(v, LinearLayout.LayoutParams(0, WRAP, 1f))
        row.setPadding(0, dp(3), 0, dp(3))
        return row
    }

    private fun triple(a: String, av: String, b: String, bv: String, c: String, cv: String): View {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.setPadding(0, dp(4), 0, dp(4))
        for ((k, v) in listOf(Pair(a, av), Pair(b, bv), Pair(c, cv))) {
            if (k.isEmpty()) continue
            val cell = LinearLayout(this)
            cell.orientation = LinearLayout.HORIZONTAL
            cell.addView(tv(k, 13f, Theme.text, true))
            val t = tv("  " + v, 13f, Theme.sub, false, true)
            cell.addView(t)
            row.addView(cell, LinearLayout.LayoutParams(0, WRAP, 1f))
        }
        return row
    }

    private fun mb(kb: Long): String = (kb / 1024).toString() + "MB"

    private fun showProcDialog(p: Proc) {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(20), dp(14), dp(20), dp(4))
        box.addView(tv(p.label, 20f, Theme.text, true))
        val loading = tv("读取中…", 13f, Theme.sub)
        box.addView(loading, lp(8))
        val sv = ScrollView(this)
        sv.addView(box)

        val dlg = AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
            .setView(sv)
            .setPositiveButton("停止", null)
            .setNeutralButton("结束进程", null)
            .setNegativeButton("关闭", null)
            .create()
        dlg.show()
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { stopProc(p, false, dlg) }
        dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { stopProc(p, true, dlg) }

        exec.execute {
            val d = try { ProcInspector.load(p.pid) } catch (_: Exception) { null }
            runOnUiThread { fillDetail(box, loading, p, d) }
        }
    }

    private fun fillDetail(box: LinearLayout, loading: TextView, p: Proc, d: ProcDetail?) {
        box.removeView(loading)
        if (d == null) {
            box.addView(tv("读取失败：进程已退出或没有 Root 权限。", 13f, Theme.warn), lp(8))
            return
        }
        box.addView(triple("Pid", d.pid.toString(), "PPid", d.ppid.toString(), "User", d.uid.toString()), lp(10))

        // CPU(AVG) + Show Threads
        val cpuRow = LinearLayout(this)
        cpuRow.orientation = LinearLayout.HORIZONTAL
        cpuRow.setPadding(0, dp(4), 0, dp(4))
        val c1 = tv("CPU(AVG)", 13f, Theme.text, true)
        val c2 = tv("  " + Fmt.f2(d.cpuAvg) + "%  (当前 " + Fmt.f1(p.cpu) + "%)", 13f, Theme.sub, false, true)
        val showThreads = tv("Show Threads…", 13f, Theme.accent)
        showThreads.setPadding(dp(14), 0, 0, 0)
        cpuRow.addView(c1)
        cpuRow.addView(c2, LinearLayout.LayoutParams(0, WRAP, 1f))
        cpuRow.addView(showThreads)
        box.addView(cpuRow)

        box.addView(triple("RES", mb(d.rssKb), "SHR", mb(d.shrKb), "SWAP", mb(d.swapKb)))

        val threadBox = tv("", 12f, Theme.sub, false, true)
        threadBox.visibility = View.GONE
        showThreads.setOnClickListener {
            if (threadBox.visibility == View.VISIBLE) {
                threadBox.visibility = View.GONE
                showThreads.text = "Show Threads…"
            } else {
                threadBox.visibility = View.VISIBLE
                threadBox.text = "线程采样中…"
                showThreads.text = "Hide Threads"
                exec.execute {
                    val list = try { ProcInspector.threads(p.pid) } catch (_: Exception) { emptyList() }
                    runOnUiThread {
                        threadBox.text = if (list.isEmpty()) "无法读取线程"
                        else "共 " + d.threads + " 个线程（按当前 CPU 排序，显示前 40）\n" +
                            list.take(40).joinToString("\n") { String.format(java.util.Locale.US, "%-6d %5.1f%%  %s", it.tid, it.cpu, it.name) }
                    }
                }
            }
        }
        box.addView(threadBox, lp(4))

        val gap = View(this)
        box.addView(gap, LinearLayout.LayoutParams(MATCH, dp(10)))
        box.addView(kv("应用名", p.label, false))
        box.addView(kv("命令", d.name))
        box.addView(kv("命令行", d.cmdline.ifEmpty { d.name }))
        box.addView(kv("运行状态", d.state, false))
        if (d.cpuset.isNotEmpty()) box.addView(kv("cpuset", d.cpuset))
        if (d.cgroup.isNotEmpty()) box.addView(kv("cgroup", d.cgroup))
        if (d.cpus.isNotEmpty()) box.addView(kv("cpus", d.cpus))
        box.addView(triple("oom_adj", d.oomAdj, "oom_score_adj", d.oomScoreAdj, "", ""))

        if (p.pkg.isNotEmpty()) {
            val info = tv("应用详情 ›", 13f, Theme.accent)
            info.setPadding(0, dp(10), 0, dp(6))
            info.setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + p.pkg)))
                } catch (_: Exception) { toast("无法打开") }
            }
            box.addView(info)
        }
    }

    /** onlyKill=false：应用 → force-stop 整个应用；非应用进程 → kill -9。onlyKill=true：仅 kill -9 当前 PID。 */
    private fun stopProc(p: Proc, onlyKill: Boolean, dlg: AlertDialog) {
        if (p.pid == 1) { toast("PID 1（init）无法停止"); return }
        val fg = Monitor.last?.fgPkg.orEmpty()
        val lvl = Guard.level(p, fg)
        val useForceStop = !onlyKill && p.pkg.isNotEmpty()
        val action = if (useForceStop) "强制停止应用「" + p.label + "」" else "结束进程 " + p.name + "（PID " + p.pid + "）"
        val doIt = {
            dlg.dismiss()
            runRoot("已执行：" + action) { if (useForceStop) ProcActions.forceStop(p.pkg) else ProcActions.kill(p.pid) }
        }
        when (lvl) {
            0 -> doIt()
            1 -> AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
                .setTitle("确认停止")
                .setMessage(action + "\n\n这是系统应用或当前前台应用，停止后相关功能可能暂时异常。")
                .setPositiveButton("停止") { _, _ -> doIt() }
                .setNegativeButton("取消", null)
                .show()
            else -> AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
                .setTitle("⚠ 系统关键进程")
                .setMessage(action + "\n\n这是系统关键进程。停止后可能导致：黑屏 / 系统软重启 / 通话与通知异常 / Root 失效，未保存的数据会丢失。\n\n请确认你清楚后果。")
                .setPositiveButton("仍然停止") { _, _ -> doIt() }
                .setNegativeButton("取消", null)
                .show()
        }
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
        val targets = procs.filter { Guard.cleanable(it, fg) }
            .map { it.pkg }.toSet()
        if (targets.isEmpty()) { toast("没有可清理的后台应用"); return }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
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

        val svc = card("常驻监控")
        svc.addView(tv("通知栏显示当前应用与功耗，点击通知弹出悬浮菜单；同时在后台记录耗电 / 充电统计。", 12f, Theme.sub), lp(6))
        btnService = button("") { toggleService() }
        svc.addView(btnService, lp(10))
        col.addView(svc, lp(12))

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
                AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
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
        ivPower.setColorFilter(if (MonitorService.running) Theme.accent else Theme.sub)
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

    // ================= 顶部导航（仿 Scene）=================

    private fun buildTopBar(): View {
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setPadding(dp(8), dp(6), dp(8), dp(4))
        val res = intArrayOf(R.drawable.ic_nav_home, R.drawable.ic_nav_list, R.drawable.ic_nav_battery, R.drawable.ic_nav_bolt)
        val names = listOf("概览", "进程", "耗电", "充电")
        val ivs = ArrayList<ImageView>()
        val tvs = ArrayList<TextView>()
        for (i in 0..3) {
            val cell = LinearLayout(this)
            cell.orientation = LinearLayout.VERTICAL
            cell.gravity = Gravity.CENTER_HORIZONTAL
            cell.setPadding(0, dp(4), 0, dp(2))
            val iv = ImageView(this)
            iv.setImageResource(res[i])
            cell.addView(iv, LinearLayout.LayoutParams(dp(30), dp(30)))
            val t = centered(tv(names[i], 12f, Theme.sub, true))
            cell.addView(t, LinearLayout.LayoutParams(MATCH, WRAP))
            cell.setOnClickListener { selectPage(i) }
            bar.addView(cell, LinearLayout.LayoutParams(0, WRAP, 1f))
            ivs.add(iv)
            tvs.add(t)
        }
        navIcons = ivs
        navLabels = tvs
        ivPower = ImageView(this)
        ivPower.setImageResource(R.drawable.ic_nav_power)
        ivPower.setPadding(dp(10), dp(10), dp(10), dp(10))
        ivPower.setOnClickListener { toggleService() }
        bar.addView(ivPower, LinearLayout.LayoutParams(dp(46), dp(46)))
        ivGear = ImageView(this)
        ivGear.setImageResource(R.drawable.ic_nav_tune)
        ivGear.setPadding(dp(10), dp(10), dp(10), dp(10))
        ivGear.setOnClickListener { selectPage(4) }
        bar.addView(ivGear, LinearLayout.LayoutParams(dp(46), dp(46)))
        return bar
    }

    private fun selectPage(i: Int) {
        page = i
        for (k in pages.indices) pages[k].visibility = if (k == i) View.VISIBLE else View.GONE
        for (k in 0..3) {
            navIcons[k].setColorFilter(if (k == i) Theme.accent else 0xFFB4C6EE.toInt())
            navLabels[k].setTextColor(if (k == i) Theme.text else Theme.sub)
        }
        ivGear.setColorFilter(if (i == 4) Theme.accent else Theme.sub)
        syncMonitorDemand()
        if (i == 0 || i == 1) refreshProcs()
        if (i == 2) usagePage.refresh()
        if (i == 3) chargePage.refresh()
        if (i == 4) refreshStatus()
    }
}
