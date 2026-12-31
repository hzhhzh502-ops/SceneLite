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
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.BaseAdapter
import android.widget.EditText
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
    private lateinit var ivGear: ImageView

    // ---- 概览页 ----
    private class CoreCell(val spark: CoreSparkView, val freq: TextView, val range: TextView)

    private lateinit var tvRoot: TextView
    private lateinit var btnService: TextView
    private lateinit var memRing: RingView
    private lateinit var barPhys: BarView
    private lateinit var barSwap: BarView
    private lateinit var tvPhys: TextView
    private lateinit var tvSwap: TextView
    private lateinit var tvMemTail: TextView
    private lateinit var tvMemDirty: TextView
    private lateinit var gpuRing: RingView
    private lateinit var tvGpuFreq: TextView
    private lateinit var tvGpuLoad: TextView
    private lateinit var tvGpuInfo: TextView
    private lateinit var topBox: LinearLayout
    private lateinit var tvSoc: TextView
    private lateinit var tvCpuLoad: TextView
    private lateinit var cpuSpark: SparkView
    private lateinit var coreGrid: LinearLayout
    private val coreCells = ArrayList<CoreCell>()
    private lateinit var tvPower: TextView
    private lateinit var tvSysLine: TextView
    private lateinit var tvFps: TextView
    private lateinit var tvFpsSub: TextView
    private lateinit var tvFpsStats: TextView
    private lateinit var fpsChart: FpsChartView
    private val fpsHist = ArrayList<Int>()
    private lateinit var tempBox: LinearLayout
    private var tempSig = ""
    private lateinit var barStorage: BarView
    private lateinit var tvStorage: TextView
    private lateinit var tvStorageSub: TextView
    private lateinit var tvNetDown: TextView
    private lateinit var tvNetUp: TextView

    // ---- 进程页 ----
    private lateinit var procList: ListView
    private lateinit var procHint: TextView
    private lateinit var btnSortMem: TextView
    private lateinit var btnSortCpu: TextView
    private val adapter = ProcAdapter()
    private var sortMode = 0
    private var procQuery = ""
    private var procs: List<Proc> = emptyList()
    private var procBusy = false
    private lateinit var sampler: ProcSampler

    // ---- 设备页 ----
    private val deviceVals = HashMap<String, TextView>()

    // ---- 设置页 ----
    private val hudSwitches = ArrayList<Switch>()
    private val intervalBtns = ArrayList<TextView>()
    private var syncingSwitches = false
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
        pages = listOf(buildOverview(), buildProcesses(), usagePage.view, chargePage.view, buildDevice(), buildSettings())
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
        c.background = Theme.rounded(Theme.card, dp(12))
        c.setPadding(dp(14), dp(12), dp(14), dp(12))
        c.addView(tv(title, 11.5f, Theme.sub))
        return c
    }

    internal fun lp(top: Int = 0): LinearLayout.LayoutParams {
        val p = LinearLayout.LayoutParams(MATCH, WRAP)
        p.topMargin = dp(top)
        return p
    }

    private fun bar(): BarView = BarView(this)
    private fun barLp(top: Int = 8): LinearLayout.LayoutParams {
        val p = LinearLayout.LayoutParams(MATCH, dp(6))
        p.topMargin = dp(top)
        return p
    }

    /** 扁平小按钮（原版式文字/胶囊按钮，不用系统 Button 的厚重默认样式）。 */
    private fun button(label: String, onTap: () -> Unit): TextView {
        val b = tv(label, 13f, Theme.text)
        b.gravity = Gravity.CENTER
        b.setPadding(dp(12), dp(9), dp(12), dp(9))
        b.background = Theme.rounded(Theme.card2, dp(10))
        b.isClickable = true
        b.isFocusable = true
        b.setOnClickListener { onTap() }
        return b
    }

    /** 胶囊按钮选中态：蓝底白字；未选浅底深字。 */
    private fun styleChip(b: TextView, selected: Boolean) {
        b.background = Theme.rounded(if (selected) Theme.accent else Theme.card2, dp(10))
        b.setTextColor(if (selected) Theme.card else Theme.text)
    }

    private fun toast(s: String) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    // ================= 概览页（仿 Scene）=================

    private fun plainCard(): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.background = Theme.rounded(Theme.card, dp(12))
        c.setPadding(dp(14), dp(12), dp(14), dp(12))
        return c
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
        col.setPadding(dp(12), dp(4), dp(12), dp(14))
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
        memRing.ringColor = Theme.accent
        memRing.centerText = "Memory"
        memRow.addView(memRing, LinearLayout.LayoutParams(dp(84), dp(84)))
        val mc = LinearLayout(this)
        mc.orientation = LinearLayout.VERTICAL
        barPhys = bar()
        barPhys.fixedColor = Theme.barBlue
        mc.addView(barPhys, barLp(0))
        tvPhys = tv("", 13f, Theme.text)
        tvPhys.maxLines = 1
        mc.addView(tvPhys, lp(4))
        barSwap = bar()
        barSwap.fixedColor = Theme.barPink
        mc.addView(barSwap, barLp(10))
        tvSwap = tv("", 13f, Theme.text)
        tvSwap.maxLines = 1
        mc.addView(tvSwap, lp(4))
        val tailRow = LinearLayout(this)
        tailRow.orientation = LinearLayout.HORIZONTAL
        tvMemTail = tv("", 11.5f, Theme.sub)
        tvMemTail.maxLines = 1
        tailRow.addView(tvMemTail, LinearLayout.LayoutParams(0, WRAP, 1f))
        tvMemDirty = tv("", 11.5f, Theme.sub)
        tvMemDirty.maxLines = 1
        tailRow.addView(tvMemDirty)
        mc.addView(tailRow, lp(8))
        val mlp = LinearLayout.LayoutParams(0, WRAP, 1f)
        mlp.leftMargin = dp(14)
        mlp.rightMargin = dp(2)
        memRow.addView(mc, mlp)
        val clean = ImageView(this)
        clean.setImageResource(R.drawable.ic_clean)
        clean.setPadding(dp(5), dp(5), dp(5), dp(5))
        clean.setColorFilter(Theme.sub)
        clean.setOnClickListener { cleanMemory() }
        memRow.addView(clean, LinearLayout.LayoutParams(dp(28), dp(28)))
        mem.addView(memRow)
        col.addView(mem, lp(0))

        // ---- GPU ----
        val gpu = plainCard()
        val gpuRow = LinearLayout(this)
        gpuRow.orientation = LinearLayout.HORIZONTAL
        gpuRow.gravity = Gravity.CENTER_VERTICAL
        gpuRing = RingView(this)
        gpuRing.ringColor = Theme.accent
        gpuRing.centerText = "GPU"
        gpuRow.addView(gpuRing, LinearLayout.LayoutParams(dp(84), dp(84)))
        val gc = LinearLayout(this)
        gc.orientation = LinearLayout.VERTICAL
        tvGpuFreq = tv("--Mhz", 18f, Theme.text, true)
        tvGpuFreq.maxLines = 1
        gc.addView(tvGpuFreq)
        tvGpuLoad = tv("", 13f, Theme.sub)
        gc.addView(tvGpuLoad, lp(2))
        tvGpuInfo = tv("", 11.5f, Theme.sub)
        tvGpuInfo.maxLines = 2
        gc.addView(tvGpuInfo, lp(6))
        val glp = LinearLayout.LayoutParams(0, WRAP, 1f)
        glp.leftMargin = dp(14)
        gpuRow.addView(gc, glp)
        gpu.addView(gpuRow)
        col.addView(gpu, lp(10))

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
        dlp.leftMargin = dp(8)
        dlp.rightMargin = dp(8)
        cpuTop.addView(divider, dlp)
        val rc = LinearLayout(this)
        rc.orientation = LinearLayout.VERTICAL
        rc.gravity = Gravity.CENTER_HORIZONTAL
        val cpuChart = FrameLayout(this)
        cpuSpark = SparkView(this, 14)
        cpuChart.addView(cpuSpark, FrameLayout.LayoutParams(MATCH, MATCH))
        val cpuLabel = centered(tv("CPU", 15f, Theme.sub))
        val clp = FrameLayout.LayoutParams(MATCH, WRAP)
        clp.gravity = Gravity.CENTER
        cpuChart.addView(cpuLabel, clp)
        rc.addView(cpuChart, LinearLayout.LayoutParams(MATCH, dp(58)))
        tvSoc = centered(tv("", 15f, Theme.text, true))
        tvSoc.maxLines = 1
        rc.addView(tvSoc, lp(4))
        tvCpuLoad = centered(tv("", 12f, Theme.sub))
        rc.addView(tvCpuLoad, lp(2))
        cpuTop.addView(rc, LinearLayout.LayoutParams(0, WRAP, 1f))
        cpu.addView(cpuTop)
        val hr = View(this)
        hr.setBackgroundColor(Theme.track)
        val hlp = LinearLayout.LayoutParams(MATCH, dp(1))
        hlp.topMargin = dp(10)
        cpu.addView(hr, hlp)
        coreGrid = LinearLayout(this)
        coreGrid.orientation = LinearLayout.VERTICAL
        cpu.addView(coreGrid, lp(10))
        col.addView(cpu, lp(10))

        // ---- 底部两条薄卡（原版式：插头+电流 / Android 版本）----
        val bottom = LinearLayout(this)
        bottom.orientation = LinearLayout.HORIZONTAL
        fun thinCard(): LinearLayout {
            val c = LinearLayout(this)
            c.orientation = LinearLayout.HORIZONTAL
            c.gravity = Gravity.CENTER_VERTICAL
            c.background = Theme.rounded(Theme.card, dp(12))
            c.setPadding(dp(14), dp(10), dp(14), dp(10))
            return c
        }
        val pc = thinCard()
        val plug = ImageView(this)
        plug.setImageResource(R.drawable.ic_plug)
        plug.setColorFilter(Theme.sub)
        pc.addView(plug, LinearLayout.LayoutParams(dp(22), dp(22)))
        tvPower = tv("—", 15f, Theme.text)
        tvPower.maxLines = 1
        tvPower.setPadding(dp(10), 0, 0, 0)
        pc.addView(tvPower, LinearLayout.LayoutParams(0, WRAP, 1f))
        val pcl = LinearLayout.LayoutParams(0, dp(44), 1f)
        pcl.rightMargin = dp(5)
        bottom.addView(pc, pcl)
        val sc = thinCard()
        val andIv = ImageView(this)
        andIv.setImageResource(R.drawable.ic_android)
        andIv.setColorFilter(Theme.sub)
        sc.addView(andIv, LinearLayout.LayoutParams(dp(22), dp(22)))
        val tvAndroid = tv("Android " + Build.VERSION.RELEASE, 15f, Theme.text)
        tvAndroid.maxLines = 1
        tvAndroid.setPadding(dp(10), 0, 0, 0)
        sc.addView(tvAndroid, LinearLayout.LayoutParams(0, WRAP, 1f))
        val scl = LinearLayout.LayoutParams(0, dp(44), 1f)
        scl.leftMargin = dp(5)
        bottom.addView(sc, scl)
        col.addView(bottom, lp(10))

        // ---- 帧率（薄卡：当前 + 近 60 次曲线 + 平均/最低/最高）----
        val fps = plainCard()
        val fpsHead = LinearLayout(this)
        fpsHead.orientation = LinearLayout.HORIZONTAL
        fpsHead.gravity = Gravity.CENTER_VERTICAL
        fpsHead.addView(tv("前台应用帧率", 11.5f, Theme.sub), LinearLayout.LayoutParams(0, WRAP, 1f))
        tvFpsStats = tv("", 11.5f, Theme.sub)
        tvFpsStats.gravity = Gravity.END
        fpsHead.addView(tvFpsStats)
        fps.addView(fpsHead)
        val fpsRow = LinearLayout(this)
        fpsRow.orientation = LinearLayout.HORIZONTAL
        fpsRow.gravity = Gravity.BOTTOM
        tvFps = tv("--", 24f, Theme.text, true)
        fpsRow.addView(tvFps)
        val fpsUnit = tv(" FPS", 13f, Theme.sub, true)
        fpsUnit.setPadding(0, 0, 0, dp(5))
        fpsRow.addView(fpsUnit)
        tvFpsSub = tv("", 11.5f, Theme.sub)
        tvFpsSub.gravity = Gravity.END
        tvFpsSub.maxLines = 1
        tvFpsSub.ellipsize = android.text.TextUtils.TruncateAt.END
        tvFpsSub.setPadding(dp(10), 0, 0, dp(5))
        fpsRow.addView(tvFpsSub, LinearLayout.LayoutParams(0, WRAP, 1f))
        fps.addView(fpsRow, lp(2))
        fpsChart = FpsChartView(this)
        fps.addView(fpsChart, LinearLayout.LayoutParams(MATCH, dp(52)))
        col.addView(fps, lp(10))

        // ---- 温度 / 存储 / 网络 合并一张紧凑卡（点温度区看全部温区）----
        val misc = plainCard()
        val tempHead = LinearLayout(this)
        tempHead.orientation = LinearLayout.HORIZONTAL
        tempHead.gravity = Gravity.CENTER_VERTICAL
        tempHead.addView(tv("温度", 11.5f, Theme.sub), LinearLayout.LayoutParams(0, WRAP, 1f))
        tempHead.addView(tv("全部温区 ›", 12f, Theme.accent))
        misc.addView(tempHead)
        tempBox = LinearLayout(this)
        tempBox.orientation = LinearLayout.VERTICAL
        misc.addView(tempBox, lp(6))
        tempHead.setOnClickListener { showAllTemps() }
        tempBox.setOnClickListener { showAllTemps() }

        fun divider(): View {
            val v = View(this)
            v.setBackgroundColor(Theme.track)
            val p = LinearLayout.LayoutParams(MATCH, dp(1))
            p.topMargin = dp(10)
            p.bottomMargin = dp(10)
            v.layoutParams = p
            return v
        }
        misc.addView(divider())

        val stHead = LinearLayout(this)
        stHead.orientation = LinearLayout.HORIZONTAL
        stHead.gravity = Gravity.CENTER_VERTICAL
        stHead.addView(tv("存储", 11.5f, Theme.sub), LinearLayout.LayoutParams(0, WRAP, 1f))
        tvStorageSub = tv("", 11.5f, Theme.sub)
        stHead.addView(tvStorageSub)
        misc.addView(stHead)
        barStorage = bar()
        barStorage.fixedColor = Theme.accent
        misc.addView(barStorage, barLp(6))
        tvStorage = tv("—", 13f, Theme.text)
        misc.addView(tvStorage, lp(5))

        misc.addView(divider())

        val netRow = LinearLayout(this)
        netRow.orientation = LinearLayout.HORIZONTAL
        netRow.gravity = Gravity.CENTER_VERTICAL
        netRow.addView(tv("网络", 11.5f, Theme.sub), LinearLayout.LayoutParams(0, WRAP, 1f))
        tvNetDown = tv("↓ —", 13.5f, Theme.text, false, true)
        tvNetUp = tv("↑ —", 13.5f, Theme.text, false, true)
        netRow.addView(tvNetDown)
        tvNetUp.setPadding(dp(16), 0, 0, 0)
        netRow.addView(tvNetUp)
        misc.addView(netRow)
        misc.addView(divider())
        tvSysLine = tv("", 11.5f, Theme.sub)
        tvSysLine.maxLines = 1
        tvSysLine.ellipsize = android.text.TextUtils.TruncateAt.END
        misc.addView(tvSysLine)
        col.addView(misc, lp(10))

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
            cell.setPadding(dp(4), 0, dp(4), 0)
            val spark = CoreSparkView(this)
            val freq = centered(tv("", 15f, Theme.text, true))
            freq.maxLines = 1
            val range = centered(tv("", 10f, Theme.sub))
            range.maxLines = 1
            cell.addView(spark, LinearLayout.LayoutParams(MATCH, dp(38)))
            cell.addView(freq, LinearLayout.LayoutParams(MATCH, WRAP))
            cell.addView(range, LinearLayout.LayoutParams(MATCH, WRAP))
            rowBox?.addView(cell, LinearLayout.LayoutParams(0, WRAP, 1f))
            coreCells.add(CoreCell(spark, freq, range))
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
            memRing.value = phys
            barPhys.value = phys
            tvPhys.text = "物理内存   " + phys + "% (" + Fmt.f1(m.totalKb / 1048576f) + "GB)"
            val swapPct = if (m.swapTotalKb > 0) ((m.swapTotalKb - m.swapFreeKb) * 100 / m.swapTotalKb).toInt() else 0
            barSwap.value = swapPct
            tvSwap.text = "交换分区   " + swapPct + "% (" + Fmt.f1(m.swapTotalKb / 1048576f) + "GB)"
            tvMemTail.text = "SwapCached " + (m.swapCachedKb / 1024) + "MB"
            tvMemDirty.text = "Dirty " + (m.dirtyKb / 1024) + "MB"
        }

        // GPU
        gpuRing.value = if (s.gpuUsage < 0) 0 else s.gpuUsage
        tvGpuFreq.text = Fmt.mhz(s.gpuFreqMhz)
        tvGpuLoad.text = "负载： " + if (s.gpuUsage < 0) "--%" else s.gpuUsage.toString() + "%"
        tvGpuInfo.text = s.gpuInfo
        tvGpuInfo.visibility = if (s.gpuInfo.isEmpty()) View.GONE else View.VISIBLE

        // CPU
        val soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE
        tvSoc.text = soc + " (" + s.cores.size + " Cores)"
        tvCpuLoad.text = "负载： " + if (s.cpuTotal < 0) "--%" else s.cpuTotal.toString() + "%"
        cpuSpark.push(if (s.cpuTotal < 0) 0 else s.cpuTotal)
        ensureCoreCells(s.cores.size)
        for (i in s.cores.indices) {
            val c = s.cores[i]
            val cell = coreCells[i]
            cell.spark.push(c.usage)
            cell.freq.text = Fmt.mhz(c.freqMhz)
            cell.range.text = if (c.maxMhz > 0) c.minMhz.toString() + "~" + c.maxMhz + "Mhz" else ""
        }

        // 功耗 / 电池：薄卡显示电流+功率，其余并入合并卡尾行
        val maSigned = if (s.charging) kotlin.math.abs(s.currentMa) else -kotlin.math.abs(s.currentMa)
        tvPower.text = maSigned.toString() + "mA  " + Fmt.watts(s.charging, s.powerW)
        val up = SystemClock.elapsedRealtime() / 1000
        tvSysLine.text = "电池 " + s.battPct + "% · " + Fmt.f2(s.voltageMv / 1000f) + "v · " +
            Fmt.f1(s.battTemp) + "°C · 已开机 " +
            String.format(java.util.Locale.US, "%02d:%02d:%02d", up / 3600, (up % 3600) / 60, up % 60) +
            (if (s.loadAvg >= 0f) " · 负载 " + Fmt.f2(s.loadAvg) else "")

        // 温度分组：签名没变就不重建，避免每秒重排
        val sig = s.tempGroups.joinToString("|") { it.first + "=" + Fmt.f1(it.second) }
        if (sig != tempSig) {
            tempSig = sig
            tempBox.removeAllViews()
            if (s.tempGroups.isEmpty()) {
                tempBox.addView(tv(if (s.rootOk) "未读到温度传感器" else "需要 Root 才能读取温度", 13f, Theme.sub))
            } else {
                var rowBox: LinearLayout? = null
                for (i in s.tempGroups.indices) {
                    if (i % 3 == 0) {
                        val r = LinearLayout(this)
                        r.orientation = LinearLayout.HORIZONTAL
                        tempBox.addView(r, lp(if (i == 0) 0 else 8))
                        rowBox = r
                    }
                    val g = s.tempGroups[i]
                    val cell = LinearLayout(this)
                    cell.orientation = LinearLayout.VERTICAL
                    cell.gravity = Gravity.CENTER_HORIZONTAL
                    val v = centered(tv(Fmt.f1(g.second) + "°", 14f, tempColor(g.second)))
                    cell.addView(v, LinearLayout.LayoutParams(MATCH, WRAP))
                    cell.addView(centered(tv(g.first, 10.5f, Theme.sub)), LinearLayout.LayoutParams(MATCH, WRAP))
                    rowBox?.addView(cell, LinearLayout.LayoutParams(0, WRAP, 1f))
                }
            }
        }

        // 帧率 + 历史
        tvFps.text = if (s.fps < 0) "--" else s.fps.toString()
        if (s.fps >= 0) {
            fpsHist.add(s.fps)
            while (fpsHist.size > 60) fpsHist.removeAt(0)
            fpsChart.setData(ArrayList(fpsHist))
            val avg = fpsHist.sum() / fpsHist.size
            tvFpsStats.text = "平均 " + avg + "  最低 " + fpsHist.min() + "  最高 " + fpsHist.max()
        }
        tvFpsSub.text = (if (s.fgLabel.isEmpty()) "未识别前台应用" else s.fgLabel) + (if (s.fpsNote.isNotEmpty()) "  ·  " + s.fpsNote else "")

        // 存储
        if (s.storageTotal > 0) {
            val used = s.storageTotal - s.storageAvail
            val pct = (used * 100 / s.storageTotal).toInt()
            barStorage.value = pct
            tvStorage.text = "已用 " + Fmt.bytes(used) + " / " + Fmt.bytes(s.storageTotal) + "  (" + pct + "%)"
            tvStorageSub.text = "可用 " + Fmt.bytes(s.storageAvail)
        }

        // 网络速率
        tvNetDown.text = "↓ " + Fmt.rate(s.netRxBps)
        tvNetUp.text = "↑ " + Fmt.rate(s.netTxBps)
    }

    private fun tempColor(c: Float): Int = when {
        c >= 75f -> Theme.bad
        c >= 55f -> Theme.warn
        else -> Theme.text
    }

    /** 全部 thermal_zone 明细（复用 Snapshot 里已缓存的 tempRaw，不新增采样）。 */
    private fun showAllTemps() {
        val raw = Monitor.last?.tempRaw.orEmpty()
        val body = if (raw.isEmpty()) {
            "暂无数据：需要 Root，且温度每 3 次采样刷新一次，稍等几秒再点。"
        } else {
            raw.joinToString("\n") { it.first + "   " + Fmt.f1(it.second) + "°C" }
        }
        val t = TextView(this)
        t.text = body
        t.textSize = 12f
        t.typeface = Typeface.MONOSPACE
        t.setTextIsSelectable(true)
        t.setPadding(dp(18), dp(10), dp(18), dp(10))
        val sc = ScrollView(this)
        sc.addView(t)
        AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
            .setTitle("全部温区（" + raw.size + " 个）")
            .setView(sc)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun iconFor(p: Proc): android.graphics.drawable.Drawable = AppIcons.get(this, p.pkg)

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
            iv.scaleType = ImageView.ScaleType.FIT_CENTER
            row.addView(iv, LinearLayout.LayoutParams(dp(18), dp(18)))
            val name = tv(p.label, 12f, Theme.text)
            name.maxLines = 2
            name.ellipsize = android.text.TextUtils.TruncateAt.END
            val nlp = LinearLayout.LayoutParams(0, WRAP, 1f)
            nlp.leftMargin = dp(7)
            row.addView(name, nlp)
            val pctTv = tv(Fmt.f1(p.cpu) + "%", 11f, Theme.sub)
            pctTv.gravity = Gravity.END
            pctTv.maxLines = 1
            row.addView(pctTv, LinearLayout.LayoutParams(dp(42), WRAP))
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
                if (page == 2) usagePage.refresh() else if (page == 3) chargePage.refresh() else if (page == 4) refreshDevice()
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
        col.setPadding(dp(12), dp(8), dp(12), 0)
        col.addView(tv("后台进程", 19f, Theme.text, true))
        procHint = tv("读取中…", 12f, Theme.sub)
        col.addView(procHint)

        val searchRow = LinearLayout(this)
        searchRow.orientation = LinearLayout.HORIZONTAL
        searchRow.gravity = Gravity.CENTER_VERTICAL
        val search = EditText(this)
        search.hint = "搜索名称 / 包名"
        search.textSize = 13.5f
        search.setHintTextColor(Theme.sub)
        search.setTextColor(Theme.text)
        search.setSingleLine(true)
        search.background = Theme.rounded(Theme.card, dp(10))
        search.setPadding(dp(12), dp(8), dp(12), dp(8))
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, n: Int) {}
            override fun onTextChanged(c: CharSequence?, a: Int, b: Int, n: Int) {
                procQuery = c?.toString()?.trim()?.lowercase().orEmpty()
                applySort()
            }
            override fun afterTextChanged(e: Editable?) {}
        })
        val slp = LinearLayout.LayoutParams(0, WRAP, 1f)
        slp.rightMargin = dp(6)
        searchRow.addView(search, slp)
        searchRow.addView(button("已冻结") { showFrozen() })
        col.addView(searchRow, lp(8))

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
            if (list != null) AppIcons.preload(this, list.map { it.pkg }.toSet())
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
        val filtered = if (procQuery.isEmpty()) procs else procs.filter {
            it.label.lowercase().contains(procQuery) || it.name.lowercase().contains(procQuery) ||
                it.pkg.lowercase().contains(procQuery)
        }
        val sorted = if (sortMode == 0) filtered.sortedByDescending { it.rssKb } else filtered.sortedByDescending { it.cpu }
        adapter.data = sorted.take(150)
        adapter.notifyDataSetChanged()
        styleChip(btnSortMem, sortMode == 0)
        styleChip(btnSortCpu, sortMode == 1)
        if (procs.isNotEmpty()) {
            procHint.text = if (procQuery.isEmpty()) {
                "共 " + procs.size + " 个进程，点击一项可停止 / 冻结 / 查看"
            } else {
                "匹配 " + filtered.size + " / " + procs.size + " 个进程"
            }
        }
    }

    /** 已冻结（pm disable）应用列表，点击解冻。冻结的应用没有进程，只能从这里找回来。 */
    @Suppress("DEPRECATION")
    private fun showFrozen() {
        toast("读取已冻结应用…")
        exec.execute {
            val frozen = try {
                packageManager.getInstalledApplications(0)
                    .filter { !it.enabled }
                    .map { Pair(it.packageName, packageManager.getApplicationLabel(it).toString()) }
                    .sortedBy { it.second }
            } catch (_: Exception) {
                emptyList()
            }
            runOnUiThread {
                if (frozen.isEmpty()) {
                    toast("没有已冻结的应用")
                    return@runOnUiThread
                }
                val names = frozen.map { it.second + "\n" + it.first }.toTypedArray()
                AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
                    .setTitle("已冻结应用（" + frozen.size + "）点击解冻")
                    .setItems(names) { _, which ->
                        val pkg = frozen[which].first
                        runRoot("已解冻：" + frozen[which].second) { ProcActions.unfreeze(pkg) }
                    }
                    .setNegativeButton("关闭", null)
                    .show()
            }
        }
    }

    private class Holder(val iv: ImageView, val title: TextView, val sub: TextView, val right: TextView)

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
                row.setPadding(dp(12), dp(8), dp(12), dp(8))
                val iv = ImageView(this@MainActivity)
                iv.scaleType = ImageView.ScaleType.FIT_CENTER
                val ivLp = LinearLayout.LayoutParams(dp(36), dp(36))
                ivLp.rightMargin = dp(10)
                row.addView(iv, ivLp)
                val texts = LinearLayout(this@MainActivity)
                texts.orientation = LinearLayout.VERTICAL
                val t = tv("", 13.5f, Theme.text)
                t.maxLines = 1
                t.ellipsize = android.text.TextUtils.TruncateAt.END
                val s = tv("", 11f, Theme.sub)
                s.maxLines = 1
                s.ellipsize = android.text.TextUtils.TruncateAt.END
                texts.addView(t)
                texts.addView(s)
                val r = tv("", 11.5f, Theme.text, false, true)
                r.gravity = Gravity.END
                row.addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f))
                row.addView(r, LinearLayout.LayoutParams(WRAP, WRAP))
                val outer = LinearLayout(this@MainActivity)
                outer.setPadding(0, 0, 0, dp(5))
                outer.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
                outer.tag = Holder(iv, t, s, r)
                v = outer
                h = outer.tag as Holder
            } else {
                v = convertView
                h = convertView.tag as Holder
            }
            val p = data[position]
            h.iv.setImageDrawable(iconFor(p))
            h.title.text = p.label
            h.sub.text = (if (p.uid < 10000) "系统 · " else "") + (if (p.pkg.isNotEmpty() && p.pkg != p.label) p.name else "PID " + p.pid) + " · UID " + p.uid
            h.right.text = (p.rssKb / 1024).toString() + " MB\n" + Fmt.f1(p.cpu) + "%"
            return v
        }
    }

    // ---------- 进程详情（仿 Scene）----------

    private fun kv(label: String, value: String, mono: Boolean = false): View {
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
        box.addView(tv(p.label, 17f, Theme.text, true))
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

            val freeze = tv("冻结应用（pm disable）›", 13f, Theme.warn)
            freeze.setPadding(0, dp(6), 0, dp(10))
            freeze.setOnClickListener { freezeProc(p) }
            box.addView(freeze)
        }
    }

    /** 冻结：应用从桌面消失且不能自启；解冻在进程页「已冻结」里。系统关键进程禁止冻结。 */
    private fun freezeProc(p: Proc) {
        if (p.pkg.isEmpty()) { toast("非应用进程不能冻结"); return }
        val lvl = Guard.level(p, Monitor.last?.fgPkg.orEmpty())
        if (lvl == 2) { toast("系统关键进程不能冻结"); return }
        val msg = "冻结「" + p.label + "」后：图标从桌面消失、不能自启、收不到它的通知。\n" +
            "解冻：进程页右上角「已冻结」里点它。" +
            if (lvl == 1) "\n\n这是系统应用或当前前台应用，冻结后相关功能会消失，请确认。" else ""
        AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
            .setTitle("确认冻结")
            .setMessage(msg)
            .setPositiveButton("冻结") { _, _ ->
                runRoot("已冻结：" + p.label) { ProcActions.freeze(p.pkg) }
            }
            .setNegativeButton("取消", null)
            .show()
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


    // ================= 设备页 =================

    private fun infoRow(parent: LinearLayout, label: String, key: String) {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.setPadding(0, dp(4), 0, dp(4))
        row.addView(tv(label, 13f, Theme.sub), LinearLayout.LayoutParams(dp(92), WRAP))
        val v = tv("—", 13f, Theme.text)
        v.setTextIsSelectable(true)
        row.addView(v, LinearLayout.LayoutParams(0, WRAP, 1f))
        parent.addView(row)
        deviceVals[key] = v
    }

    private fun buildDevice(): View {
        val sv = ScrollView(this)
        sv.isVerticalScrollBarEnabled = false
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(12), dp(8), dp(12), dp(16))
        sv.addView(col, FrameLayout.LayoutParams(MATCH, WRAP))
        col.addView(tv("设备", 19f, Theme.text, true))

        val c1 = card("机型")
        infoRow(c1, "型号", "model")
        infoRow(c1, "厂商 / 品牌", "brand")
        infoRow(c1, "代号", "device")
        infoRow(c1, "SoC", "soc")
        infoRow(c1, "CPU 核心", "cores")
        col.addView(c1, lp(10))

        val c2 = card("系统")
        infoRow(c2, "Android", "android")
        infoRow(c2, "安全补丁", "patch")
        infoRow(c2, "内核", "kernel")
        infoRow(c2, "构建版本", "build")
        infoRow(c2, "已开机", "uptime")
        infoRow(c2, "Root", "root")
        infoRow(c2, "常驻监控", "service")
        col.addView(c2, lp(10))

        val c3 = card("屏幕")
        infoRow(c3, "分辨率", "res")
        infoRow(c3, "刷新率", "refresh")
        infoRow(c3, "密度", "density")
        col.addView(c3, lp(10))

        val c4 = card("内存 / 存储")
        infoRow(c4, "RAM 总量", "ramTotal")
        infoRow(c4, "RAM 可用", "ramAvail")
        infoRow(c4, "存储总量", "stTotal")
        infoRow(c4, "存储可用", "stAvail")
        col.addView(c4, lp(10))

        val c5 = card("电池")
        infoRow(c5, "电量", "battPct")
        infoRow(c5, "状态", "battState")
        infoRow(c5, "健康", "battHealth")
        infoRow(c5, "温度 / 电压", "battTempV")
        infoRow(c5, "功耗", "battPower")
        infoRow(c5, "容量估算", "battCap")
        infoRow(c5, "循环次数", "battCycle")
        infoRow(c5, "电池类型", "battTech")
        col.addView(c5, lp(10))

        col.addView(tv("拿不到的项目显示「—」。容量为电池计数器估算，循环次数部分机型需常驻监控运行一段时间后才有。", 11f, Theme.sub), lp(10))
        return sv
    }

    @Suppress("DEPRECATION")
    private fun refreshDevice() {
        fun set(key: String, v: String) { deviceVals[key]?.text = if (v.isEmpty()) "—" else v }
        set("model", Build.MANUFACTURER + " " + Build.MODEL)
        set("brand", Build.MANUFACTURER + " / " + Build.BRAND)
        set("device", Build.DEVICE + " (" + Build.BOARD + ")")
        set(
            "soc",
            if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL
            else Build.HARDWARE
        )
        val snap = Monitor.last
        val lay = if (snap != null) socLayout(snap.cores) else ""
        set("cores", Runtime.getRuntime().availableProcessors().toString() + " 核" + if (lay.isNotEmpty()) " (" + lay + ")" else "")
        set("android", Build.VERSION.RELEASE + "  (API " + Build.VERSION.SDK_INT + ")")
        set("patch", Build.VERSION.SECURITY_PATCH ?: "")
        set("kernel", System.getProperty("os.version") ?: "")
        set("build", Build.DISPLAY ?: "")
        val up = SystemClock.elapsedRealtime() / 1000
        set("uptime", String.format(java.util.Locale.US, "%d天 %02d:%02d:%02d", up / 86400, (up % 86400) / 3600, (up % 3600) / 60, up % 60))
        set("root", when (RootShell.ok) { true -> "已授权"; false -> "未授权 / 不可用"; null -> "尚未检测" })
        set("service", if (MonitorService.running) "运行中" else "未启动")

        val dm = resources.displayMetrics
        set("res", dm.widthPixels.toString() + " × " + dm.heightPixels)
        var curHz = 0f
        var maxHz = 0f
        try {
            val disp = if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay
            if (disp != null) {
                curHz = disp.refreshRate
                for (m in disp.supportedModes) if (m.refreshRate > maxHz) maxHz = m.refreshRate
            }
        } catch (_: Exception) {
        }
        set(
            "refresh",
            if (curHz > 0f) Fmt.f1(curHz) + "Hz" + if (maxHz > curHz + 0.5f) "（最高 " + Fmt.f1(maxHz) + "Hz）" else ""
            else ""
        )
        set("density", dm.densityDpi.toString() + " dpi")

        val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        set("ramTotal", Fmt.bytes(mi.totalMem))
        set("ramAvail", Fmt.bytes(mi.availMem))
        try {
            val sf = StatFs(Environment.getDataDirectory().path)
            set("stTotal", Fmt.bytes(sf.totalBytes))
            set("stAvail", Fmt.bytes(sf.availableBytes))
        } catch (_: Exception) {
            set("stTotal", "")
            set("stAvail", "")
        }

        val b = BatteryReader.read(this)
        set("battPct", b.level.toString() + "%")
        set("battState", if (b.charging) "充电中" else "未充电")
        val bi = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val health = bi?.getIntExtra(BatteryManager.EXTRA_HEALTH, 0) ?: 0
        set(
            "battHealth", when (health) {
                BatteryManager.BATTERY_HEALTH_GOOD -> "良好"
                BatteryManager.BATTERY_HEALTH_OVERHEAT -> "过热"
                BatteryManager.BATTERY_HEALTH_DEAD -> "损坏"
                BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "过压"
                BatteryManager.BATTERY_HEALTH_COLD -> "过冷"
                BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "异常"
                else -> ""
            }
        )
        set("battTempV", Fmt.f1(b.tempC) + "°C / " + Fmt.f2(b.mv / 1000f) + "V")
        set("battPower", Fmt.watts(b.charging, b.powerW) + "  (" + kotlin.math.abs(b.ma) + "mA)")
        val cap = if (BatteryLog.capMah > 0) BatteryLog.capMah else b.capMah
        set("battCap", if (cap > 0) cap.toString() + "mAh" else "")
        val cyc = if (BatteryLog.cycle >= 0) BatteryLog.cycle else b.cycle
        set("battCycle", if (cyc >= 0) cyc.toString() + " 次" else "")
        set("battTech", bi?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY) ?: "")
    }

    // ================= 设置页 =================

    private fun buildSettings(): View {
        val sv = ScrollView(this)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(12), dp(8), dp(12), dp(16))
        sv.addView(col, FrameLayout.LayoutParams(MATCH, WRAP))
        col.addView(tv("设置", 19f, Theme.text, true))

        val svc = card("常驻监控")
        svc.addView(tv("通知栏显示当前应用与功耗，点击通知弹出悬浮菜单；同时在后台记录耗电 / 充电统计。", 12f, Theme.sub), lp(6))
        btnService = button("") { toggleService() }
        svc.addView(btnService, lp(10))
        col.addView(svc, lp(10))

        val perm = card("权限")
        tvOverlay = tv("", 14f, Theme.text)
        perm.addView(tvOverlay, lp(8))
        perm.addView(button("悬浮窗权限") { openOverlaySettings() }, lp(6))
        tvNotif = tv("", 14f, Theme.text)
        perm.addView(tvNotif, lp(10))
        perm.addView(button("通知设置") {
            try {
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            } catch (_: Exception) { toast("无法打开") }
        }, lp(6))
        perm.addView(button("加入电池优化白名单") {
            try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) { toast("无法打开") }
        }, lp(10))
        col.addView(perm, lp(10))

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
        col.addView(rt, lp(10))

        val boot = card("启动")
        val sw = Switch(this)
        sw.text = "开机自动启动常驻监控"
        sw.textSize = 14f
        sw.setTextColor(Theme.text)
        sw.isChecked = Prefs.autoStart(this)
        sw.setOnCheckedChangeListener { _, checked -> Prefs.setAutoStart(this, checked) }
        boot.addView(sw, lp(8))
        col.addView(boot, lp(10))

        val hud = card("悬浮窗")
        hud.addView(tv("可同时开多个，可拖动。帧率 / 功耗小窗长按关闭，其余点 ✕ 关闭。常驻监控没启动时，这里改的是下次启动时恢复的开关。", 12f, Theme.sub), lp(6))
        hudSwitches.clear()
        for (i in OverlayManager.TITLES.indices) {
            val hsw = Switch(this)
            hsw.text = OverlayManager.TITLES[i]
            hsw.textSize = 14f
            hsw.setTextColor(Theme.text)
            hsw.isChecked = Prefs.hud(this, i)
            hsw.setOnCheckedChangeListener { _, _ ->
                if (!syncingSwitches) {
                    if (!MonitorService.toggleHud(i)) {
                        Prefs.setHud(this, i, !Prefs.hud(this, i))
                        toast("常驻监控启动后生效")
                    }
                    ui.postDelayed({ refreshStatus() }, 300)
                }
            }
            hud.addView(hsw, lp(8))
            hudSwitches.add(hsw)
        }
        col.addView(hud, lp(10))

        val interval = card("采样间隔")
        interval.addView(tv("概览页 / 悬浮窗可见时的刷新间隔。间隔越大越省电；只有常驻通知时至少 2 秒。", 12f, Theme.sub), lp(6))
        val iRow = LinearLayout(this)
        iRow.orientation = LinearLayout.HORIZONTAL
        intervalBtns.clear()
        for (sec in intArrayOf(1, 2, 3)) {
            val b = button(sec.toString() + " 秒") {
                Prefs.setSampleInterval(this, sec)
                refreshStatus()
            }
            val blp = LinearLayout.LayoutParams(0, WRAP, 1f)
            if (sec < 3) blp.rightMargin = dp(6)
            iRow.addView(b, blp)
            intervalBtns.add(b)
        }
        interval.addView(iRow, lp(10))
        col.addView(interval, lp(10))

        val diag = card("诊断")
        diag.addView(tv("在你的 K80 Pro 上读取各节点、前台应用和帧率图层的实际情况，用来排查某项显示为「—」的原因。", 12f, Theme.sub), lp(6))
        diag.addView(button("运行诊断并显示") { runDiag() }, lp(10))
        col.addView(diag, lp(10))

        val about = card("关于")
        about.addView(tv("Scene Lite v" + appVersion(), 15f, Theme.text, true), lp(8))
        about.addView(
            tv("Scene 风格的性能监控工具：只看数据，不做 CPU/GPU 调度、调频和充电控制。Kotlin 原生，零第三方依赖，不联网。", 12f, Theme.sub),
            lp(6)
        )
        col.addView(about, lp(10))

        return sv
    }

    @Suppress("DEPRECATION")
    private fun appVersion(): String = try {
        val pi = packageManager.getPackageInfo(packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
        (pi.versionName ?: "?") + " (" + code + ")"
    } catch (_: Exception) {
        "0.6.0"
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
        syncingSwitches = true
        for (i in hudSwitches.indices) hudSwitches[i].isChecked = Prefs.hud(this, i)
        syncingSwitches = false
        val cur = Prefs.sampleInterval(this)
        for (i in intervalBtns.indices) styleChip(intervalBtns[i], i + 1 == cur)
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

    // ================= 顶部导航（仿 Scene）=================

    private fun buildTopBar(): View {
        // 原版式稀疏顶栏：与灰底融为一体，无白底无分隔线；电源开关在设置页，顶栏只留导航 + 设置
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setPadding(dp(12), dp(8), dp(12), dp(6))
        val res = intArrayOf(
            R.drawable.ic_nav_home, R.drawable.ic_nav_list, R.drawable.ic_nav_battery,
            R.drawable.ic_nav_bolt, R.drawable.ic_nav_device
        )
        val names = listOf("概览", "进程", "耗电", "充电", "设备")
        val ivs = ArrayList<ImageView>()
        val tvs = ArrayList<TextView>()
        for (i in names.indices) {
            val cell = LinearLayout(this)
            cell.orientation = LinearLayout.VERTICAL
            cell.gravity = Gravity.CENTER_HORIZONTAL
            cell.setPadding(0, dp(2), 0, dp(2))
            val iv = ImageView(this)
            iv.setImageResource(res[i])
            cell.addView(iv, LinearLayout.LayoutParams(dp(24), dp(24)))
            val t = centered(tv(names[i], 11f, Theme.sub))
            t.setPadding(0, dp(2), 0, 0)
            cell.addView(t, LinearLayout.LayoutParams(MATCH, WRAP))
            cell.setOnClickListener { selectPage(i) }
            bar.addView(cell, LinearLayout.LayoutParams(0, WRAP, 1f))
            ivs.add(iv)
            tvs.add(t)
        }
        navIcons = ivs
        navLabels = tvs
        ivGear = ImageView(this)
        ivGear.setImageResource(R.drawable.ic_nav_tune)
        ivGear.setPadding(dp(7), dp(7), dp(7), dp(7))
        ivGear.setOnClickListener { selectPage(5) }
        bar.addView(ivGear, LinearLayout.LayoutParams(dp(38), dp(38)))
        return bar
    }

    private fun selectPage(i: Int) {
        page = i
        for (k in pages.indices) pages[k].visibility = if (k == i) View.VISIBLE else View.GONE
        for (k in navIcons.indices) {
            navIcons[k].setColorFilter(if (k == i) Theme.accent else Theme.navOff)
            navLabels[k].setTextColor(if (k == i) Theme.text else Theme.sub)
        }
        ivGear.setColorFilter(if (i == 5) Theme.accent else Theme.navOff)
        syncMonitorDemand()
        if (i == 0 || i == 1) refreshProcs()
        if (i == 2) usagePage.refresh()
        if (i == 3) chargePage.refresh()
        if (i == 4) refreshDevice()
        if (i == 5) refreshStatus()
    }
}
