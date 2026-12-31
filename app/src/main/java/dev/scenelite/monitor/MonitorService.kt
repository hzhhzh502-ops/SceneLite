package dev.scenelite.monitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import kotlin.math.abs

/**
 * 常驻前台服务：
 *  - 通知实时显示「当前应用 · 功耗」；
 *  - 点击通知 → 弹出悬浮菜单（芯片/温度、帧率、CPU/GPU、综合、功耗）。
 */
class MonitorService : Service(), Monitor.Listener {
    companion object {
        const val ACTION_MENU = "dev.scenelite.monitor.MENU"
        const val ACTION_STOP = "dev.scenelite.monitor.STOP"
        private const val CH = "scene_lite_monitor"
        private const val NID = 14

        @Volatile var running = false
            private set

        fun start(ctx: Context, action: String? = null) {
            val i = Intent(ctx, MonitorService::class.java)
            if (action != null) i.action = action
            ctx.startForegroundService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, MonitorService::class.java))
        }

        @Volatile private var instance: MonitorService? = null

        /** 设置页开关悬浮窗时调用；服务没运行时返回 false，由调用方只改偏好。 */
        fun toggleHud(id: Int): Boolean {
            val i = instance ?: return false
            i.overlay.toggle(id)
            return true
        }
    }

    private lateinit var nm: NotificationManager
    private var lastKey = ""
    private val piFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    private val menuPi: PendingIntent by lazy {
        PendingIntent.getService(this, 1, Intent(this, MonitorService::class.java).setAction(ACTION_MENU), piFlags)
    }
    private val openPi: PendingIntent by lazy {
        PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), piFlags)
    }
    private val stopPi: PendingIntent by lazy {
        PendingIntent.getService(this, 3, Intent(this, MonitorService::class.java).setAction(ACTION_STOP), piFlags)
    }
    private lateinit var overlay: OverlayManager

    override fun onCreate() {
        super.onCreate()
        running = true
        instance = this
        nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CH, "性能监控", NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
        val n = build(null)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NID, n)
        }
        BatteryRecorder.start(this)
        overlay = OverlayManager(this)
        overlay.restore()
        Monitor.addListener(this, this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_MENU -> overlay.showMenu()
            ACTION_STOP -> stopSelf()
        }
        return START_STICKY
    }

    override fun onSnapshot(s: Snapshot) {
        if (!running) return
        val key = s.fgPkg + "|" + Fmt.f2(s.powerW) + "|" + s.cpuTotal + "|" + s.gpuUsage + "|" + s.fps + "|" + s.battPct + "|" + Fmt.f1(s.battTemp)
        if (key != lastKey) {
            lastKey = key
            try { nm.notify(NID, build(s)) } catch (_: Exception) {}
        }
        overlay.update(s)
    }

    override fun onDestroy() {
        running = false
        if (instance === this) instance = null
        Monitor.removeListener(this)
        Monitor.setFpsWanted("hud", false)
        Monitor.setFastWanted("hud", false)
        BatteryRecorder.stop()
        overlay.destroy()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    private fun build(s: Snapshot?): Notification {
        val canOverlay = Settings.canDrawOverlays(this)
        val tap = if (canOverlay) menuPi else openPi

        val title: String
        val l1: String
        var l2 = ""
        if (s == null) {
            title = "Scene Lite"
            l1 = "正在启动监控…"
        } else {
            title = (if (s.fgLabel.isNotEmpty()) s.fgLabel else "Scene Lite") + "  ·  " + Fmt.watts(s.charging, s.powerW)
            l1 = (if (s.charging) "充电 " else "放电 ") + abs(s.currentMa) + " mA · " +
                Fmt.f2(s.voltageMv / 1000f) + " V · 电池 " + Fmt.f1(s.battTemp) + "°C"
            val sb = StringBuilder()
            sb.append("CPU ").append(Fmt.pct(s.cpuTotal)).append(" · GPU ").append(Fmt.pct(s.gpuUsage))
            if (s.fps >= 0) sb.append(" · FPS ").append(s.fps)
            sb.append(" · 电量 ").append(s.battPct).append('%')
            val cpuT = s.tempGroups.firstOrNull { it.first == "CPU" }
            if (cpuT != null) sb.append(" · CPU ").append(Fmt.f1(cpuT.second)).append("°C")
            l2 = sb.toString()
        }

        val b = Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(l1)
            .setStyle(Notification.BigTextStyle().bigText(if (l2.isEmpty()) l1 else l1 + "\n" + l2))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(tap)
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        if (canOverlay) b.addAction(0, "悬浮菜单", menuPi)
        b.addAction(0, "停止", stopPi)
        return b.build()
    }
}
