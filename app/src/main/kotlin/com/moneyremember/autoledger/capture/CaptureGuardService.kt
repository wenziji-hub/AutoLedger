package com.moneyremember.autoledger.capture

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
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
import kotlinx.coroutines.launch

class CaptureGuardService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isRunning = true
        val notification = buildGuardNotification(todayCount = 0, todayExpenseCents = 0L)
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

        updateLiveStats()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // User swiped the app from Recent Tasks: immediately schedule resurrection + rebind notification listener
        scheduleResurrection(applicationContext, delayMs = 1200L)
        PaymentNotificationListenerService.requestRebindSafe(applicationContext)
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
        scope.cancel()
        if (!userExplicitlyStopped) {
            scheduleResurrection(applicationContext, delayMs = 2000L)
        }
    }

    private fun updateLiveStats() {
        scope.launch {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        this@CaptureGuardService,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    return@launch
                }
                val (count, expenseCents) = AutoLedgerApp.instance.repository.getTodaySummary()
                val notif = buildGuardNotification(count, expenseCents)
                NotificationManagerCompat.from(this@CaptureGuardService)
                    .notify(GUARD_NOTIFICATION_ID, notif)
            }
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

        val a11yOk = AutoLedgerAccessibilityService.isConnected.value
        val notifOk = PaymentNotificationListenerService.isConnected.value
        val guardBadge = when {
            a11yOk && notifOk -> "双引擎防漏守护中"
            a11yOk -> "无障碍守护中（建议开启通知监听）"
            notifOk -> "通知守护中（无障碍未连接，点此检查）"
            else -> "待开启核心权限（点此一键配置）"
        }

        return NotificationCompat.Builder(this, AutoLedgerApp.CHANNEL_GUARD)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("自动记账 · $guardBadge")
            .setContentText("今日已自动记录 $todayCount 笔 · 支出 ${MoneyFormat.formatYuan(todayExpenseCents)}")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        private const val GUARD_NOTIFICATION_ID = 1001
        private const val SERVICE_DROP_ALERT_ID = 1002
        const val ACTION_RESURRECT_GUARD = "com.moneyremember.autoledger.ACTION_RESURRECT_GUARD"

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
            context.applicationContext.stopService(Intent(context.applicationContext, CaptureGuardService::class.java))
        }

        fun refreshNotification(context: Context) {
            if (userExplicitlyStopped) return
            val intent = Intent(context.applicationContext, CaptureGuardService::class.java)
            runCatching {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            }
        }

        fun scheduleResurrection(context: Context, delayMs: Long = 1500L) {
            if (userExplicitlyStopped) return
            runCatching {
                val appCtx = context.applicationContext
                val intent = Intent(appCtx, BootCompletedReceiver::class.java).apply {
                    action = ACTION_RESURRECT_GUARD
                }
                val pi = PendingIntent.getBroadcast(
                    appCtx,
                    4001,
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
                .setContentText("请点击恢复，并在手机设置中开启「自启动」与「忽略电池优化」以防清后台中断。")
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            runCatching {
                NotificationManagerCompat.from(context).notify(SERVICE_DROP_ALERT_ID, notif)
            }
        }
    }
}
