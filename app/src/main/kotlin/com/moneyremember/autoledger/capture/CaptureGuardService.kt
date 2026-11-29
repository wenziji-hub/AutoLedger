package com.moneyremember.autoledger.capture

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.moneyremember.autoledger.AutoLedgerApp
import com.moneyremember.autoledger.MainActivity
import com.moneyremember.engine.model.MoneyFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class CaptureGuardService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var receiverRegistered = false

    @Volatile
    private var lastTodayCount: Int = 0

    @Volatile
    private var lastTodayExpenseCents: Long = 0L

    private val systemEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT) {
                scheduleSelfHealCheck()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        isRunning = true
        registerSystemReceiver()
        GuardWatchdogJobService.schedule(applicationContext)
        startSelfHealWatchdog()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeInstance = this
        isRunning = true

        // Always satisfy startForeground immediately; if the OS refuses foreground promotion,
        // stop cleanly instead of crashing the whole process (and killing Accessibility!) 5s later.
        if (!promoteForegroundOnMain()) {
            isRunning = false
            stopSelf(startId)
            return START_NOT_STICKY
        }

        updateLiveStats()
        scheduleSelfHealCheck()
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        if (activeInstance === this) {
            activeInstance = null
        }
        unregisterSystemReceiver()
        super.onDestroy()
        scope.cancel()
        if (!userExplicitlyStopped) {
            scheduleResurrection(applicationContext, delayMs = 1800L, requestCode = 4001)
            GuardWatchdogJobService.schedule(applicationContext)
        }
    }

    private fun promoteForegroundOnMain(): Boolean {
        val notification = buildGuardNotification(lastTodayCount, lastTodayExpenseCents)
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(
                    this,
                    GUARD_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(GUARD_NOTIFICATION_ID, notification)
            }
        }.isSuccess
    }

    private fun registerSystemReceiver() {
        if (receiverRegistered) return
        runCatching {
            val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
            ContextCompat.registerReceiver(
                this,
                systemEventReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }
    }

    private fun unregisterSystemReceiver() {
        if (!receiverRegistered) return
        runCatching { unregisterReceiver(systemEventReceiver) }
        receiverRegistered = false
    }

    private fun startSelfHealWatchdog() {
        scope.launch {
            while (isActive) {
                delay(WATCHDOG_INTERVAL_MS)
                runSelfHealCheckSuspend()
            }
        }
    }

    private fun scheduleSelfHealCheck() {
        scope.launch {
            runSelfHealCheckSuspend()
        }
    }

    private suspend fun runSelfHealCheckSuspend() {
        if (userExplicitlyStopped) return
        if (!PaymentNotificationListenerService.isConnected.value) {
            PaymentNotificationListenerService.ensureBoundOrRevive(applicationContext, forceToggle = false)
        }
        if (!AutoLedgerAccessibilityService.isConnected.value) {
            PermissionGuardHelper.tryAutoRestoreAccessibilityIfPermitted(applicationContext)
        }
        updateLiveStats()
    }

    private fun updateLiveStats() {
        scope.launch {
            runCatching {
                val (count, expenseCents) = AutoLedgerApp.instance.repository.getTodaySummary()
                lastTodayCount = count
                lastTodayExpenseCents = expenseCents
                postGuardNotificationNow()
            }
        }
    }

    private fun postGuardNotificationNow() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val notif = buildGuardNotification(lastTodayCount, lastTodayExpenseCents)
            NotificationManagerCompat.from(this).notify(GUARD_NOTIFICATION_ID, notif)
        }
    }

    private fun buildGuardNotification(todayCount: Int, todayExpenseCents: Long): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Same debounced states as the 防漏 page, so a sub-second rebind no longer flips this ongoing notification
        val health = PermissionGuardHelper.checkHealth(this)
        val a11yOk = health.accessibilityState.isHealthy
        val notifOk = health.notificationState.isHealthy
        val guardBadge = when {
            a11yOk && notifOk -> "双引擎防漏守护中"
            a11yOk -> "无障碍守护中（等待通知监听）"
            notifOk -> "通知守护中（无障碍未连接）"
            else -> "待开启核心权限（点此配置）"
        }

        return NotificationCompat.Builder(this, AutoLedgerApp.CHANNEL_GUARD)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("自动记账 · $guardBadge")
            .setContentText("今日已自动记录 $todayCount 笔 · 支出 ${MoneyFormat.formatYuan(todayExpenseCents)}")
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        private const val GUARD_NOTIFICATION_ID = 1001
        private const val SERVICE_DROP_ALERT_ID = 1002
        private const val WATCHDOG_INTERVAL_MS = 45_000L
        const val ACTION_RESURRECT_GUARD = "com.moneyremember.autoledger.ACTION_RESURRECT_GUARD"

        @Volatile
        private var activeInstance: CaptureGuardService? = null

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var userExplicitlyStopped: Boolean = false

        fun start(context: Context) {
            userExplicitlyStopped = false
            val intent = Intent(context.applicationContext, CaptureGuardService::class.java)
            runCatching {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            }
        }

        fun stop(context: Context) {
            userExplicitlyStopped = true
            isRunning = false
            GuardWatchdogJobService.cancel(context)
            context.applicationContext.stopService(Intent(context.applicationContext, CaptureGuardService::class.java))
        }

        fun refreshNotification(context: Context) {
            if (userExplicitlyStopped) return
            val runningService = activeInstance
            if (runningService != null && isRunning) {
                runningService.updateLiveStats()
                return
            }
            val intent = Intent(context.applicationContext, CaptureGuardService::class.java)
            runCatching {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            }
        }

        /** Safe from background onDestroy paths: updates notification ONLY if service is already running. */
        fun updateNotificationIfRunning(context: Context) {
            val runningService = activeInstance
            if (runningService != null && isRunning) {
                runningService.updateLiveStats()
            }
        }

        fun scheduleResurrection(context: Context, delayMs: Long = 1500L, requestCode: Int = 4001) {
            if (userExplicitlyStopped) return
            runCatching {
                val appCtx = context.applicationContext
                val intent = Intent(appCtx, BootCompletedReceiver::class.java).apply {
                    action = ACTION_RESURRECT_GUARD
                }
                val pi = PendingIntent.getBroadcast(
                    appCtx,
                    requestCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val triggerAt = SystemClock.elapsedRealtime() + delayMs
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }

        fun postServiceInterruptedAlert(context: Context, serviceName: String) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                context,
                SERVICE_DROP_ALERT_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, AutoLedgerApp.CHANNEL_CAPTURE_ALERT)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("自动记账「$serviceName」已被系统清理")
                .setContentText("建议开启「防漏 → Shizuku 永久防掉守护」并打开「隐藏最近任务卡片」。")
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            runCatching {
                NotificationManagerCompat.from(context).notify(SERVICE_DROP_ALERT_ID, notif)
            }
        }
    }
}
