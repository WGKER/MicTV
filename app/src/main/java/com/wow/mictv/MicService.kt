package com.wow.mictv

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.wow.tv.local.LocalHttpServer
import com.wow.tv.mic.MicEngine

/** 服务和界面之间唯一的状态出口：界面不绑定服务，直接读这里。 */
object MicRuntime {
    @Volatile var server: PhoneMicServer? = null
    @Volatile var alive = false

    val engine: MicEngine? get() = server?.engine
    val httpPort: Int get() = server?.androidPort ?: 0
    val webPort: Int get() = server?.webPort ?: 0

    fun micsCount(): Int = engine?.mics()?.size ?: 0
}

/**
 * 常驻前台服务：开机后一直活着，手机随时连上来就能说话。
 *  - 前台通知（可打开大屏界面，也可停止）
 *  - PARTIAL_WAKE_LOCK + WIFI 高性能锁，电视待机不休眠、不断网
 *  - START_STICKY + 任务被划掉/进程被杀后由闹钟拉活
 */
class MicService : Service() {

    companion object {
        private const val TAG = "MicTV"
        const val ACTION_START = "com.wow.mictv.action.START"
        const val ACTION_STOP = "com.wow.mictv.action.STOP"
        private const val CHANNEL = "mictv_service"
        private const val NOTIF_ID = 1001
        private const val ALARM_ID = 1002

        fun start(ctx: Context) {
            val i = Intent(ctx, MicService::class.java).setAction(ACTION_START)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
                else ctx.startService(i)
            } catch (e: Exception) {
                Log.w(TAG, "启动服务失败：$e")
            }
        }
    }

    private var server: PhoneMicServer? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private var lastText = ""
    private var lastUpdate = 0L

    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (now - lastUpdate >= 5_000) {
                lastUpdate = now
                updateNotification()
            }
            handler.postDelayed(this, 1_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, buildNotification("正在启动…"))
        acquireLocks()

        val s = PhoneMicServer(this)
        val p = Prefs(this)
        s.start(p.volume, p.reverb)
        server = s
        MicRuntime.server = s
        MicRuntime.alive = true
        Log.i(TAG, "麦克风服务已启动 http=${s.androidPort} https=${s.webPort}")

        scheduleWatchdog()
        updateNotification()
        handler.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Prefs(this).userStopped = true
            stopSelf()
            return START_NOT_STICKY
        }
        Prefs(this).userStopped = false
        if (server == null) {
            // 系统把进程杀掉后以 null intent 重启：onCreate 一般已经启动过，这里只是兜底
            val s = PhoneMicServer(this)
            val p = Prefs(this)
            s.start(p.volume, p.reverb)
            server = s
            MicRuntime.server = s
            MicRuntime.alive = true
        }
        updateNotification()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "任务被移除，2 秒后拉活")
        try {
            getSystemService(AlarmManager::class.java)
                .set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 2_000, watchdogIntent())
        } catch (_: Exception) {
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        Log.i(TAG, "麦克风服务销毁")
        handler.removeCallbacksAndMessages(null)
        MicRuntime.alive = false
        MicRuntime.server = null
        runCatching { server?.release() }
        server = null
        cancelWatchdog()
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---- 通知 ----

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(CHANNEL, "电视话筒", NotificationManager.IMPORTANCE_LOW)
        ch.description = "手机麦服务常驻通知"
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 10,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 11,
            Intent(this, MicService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle("电视话筒运行中")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_pause, "停止", stop).build())
            .build()
    }

    private fun updateNotification() {
        val s = server ?: return
        val ip = LocalHttpServer.localLanIp()
        val webPort = s.webPort
        val httpPort = s.androidPort
        val mics = s.engine.mics()
        val text = buildString {
            if (ip == null) append("电视还没连上局域网")
            else if (webPort > 0) append("手机打开 https://$ip:$webPort")
            else if (httpPort > 0) append("手机连 http://$ip:$httpPort")
            else append("服务未就绪")
            if (mics.isNotEmpty()) append(" · 已连接 ${mics.size} 支麦")
        }
        if (text == lastText) return
        lastText = text
        getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification(text))
    }

    // ---- 保活 ----

    private fun acquireLocks() {
        try {
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mictv:mic")
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
        } catch (e: Exception) {
            Log.w(TAG, "拿不到 WakeLock：$e")
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifi = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "mictv:wifi")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "拿不到 WifiLock：$e")
        }
    }

    private fun releaseLocks() {
        runCatching { wake?.takeIf { it.isHeld }?.release() }
        runCatching { wifi?.takeIf { it.isHeld }?.release() }
        wake = null
        wifi = null
    }

    private fun watchdogIntent(): PendingIntent = PendingIntent.getBroadcast(
        this, ALARM_ID, Intent(this, WatchdogReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun scheduleWatchdog() {
        if (!Prefs(this).autoStart) return
        try {
            getSystemService(AlarmManager::class.java).setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + 15 * 60_000L,
                15 * 60_000L,
                watchdogIntent()
            )
        } catch (e: Exception) {
            Log.w(TAG, "设置保活闹钟失败：$e")
        }
    }

    private fun cancelWatchdog() {
        try {
            getSystemService(AlarmManager::class.java).cancel(watchdogIntent())
        } catch (_: Exception) {
        }
    }
}
