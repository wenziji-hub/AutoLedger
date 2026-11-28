package com.moneyremember.autoledger.capture

import android.Manifest
import android.annotation.SuppressLint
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
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class CaptureGuardService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val silentAudio = SilentBackgroundAudio()
    private lateinit var approxLocation: ApproximateBackgroundLocation

    private var wakeLock: PowerManager.WakeLock? = null
    private var receiverRegistered = false
    private var locationForegroundActive = false
    private var silentAudioRequested = false
    private var locationGuardRequested = false
    private var silentAudioFailed = false
    private var locationGuardFailed = false

    @Volatile
    private var lastTodayCount: Int = 0

    @Volatile
    private var lastTodayExpenseCents: Long = 0L

    private val systemEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_USER_PRESENT -> {
                    scheduleSelfHealCheck()
                    mainHandler.post { applyEnhancedProtectionOnMain() }
                }
                LocationManager.MODE_CHANGED_ACTION -> {
                    mainHandler.post { applyEnhancedProtectionOnMain() }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        isRunning = true
        approxLocation = ApproximateBackgroundLocation(
            appContext = applicationContext,
            setLocationForegroundType = { enable -> promoteForegroundOnMain(withLocation = enable) },
            onStateInvalidated = { mainHandler.post { applyEnhancedProtectionOnMain() } }
        )
        registerSystemReceiver()
        GuardWatchdogJobService.schedule(applicationContext)
        observeProtectionSettings()
        startSelfHealWatchdog()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeInstance = this
        isRunning = true

        // Always satisfy startForeground immediately with safe SPECIAL_USE base type first;
        // if the OS refuses foreground promotion (e.g. Android 14+ background restriction),
        // stop cleanly instead of crashing the whole process (and killing Accessibility!) 5s later.
        val promoted = promoteForegroundOnMain(withLocation = locationForegroundActive)
        if (!promoted) {
            AccessibilityBlackboxLogger.log(
                applicationContext,
                "GUARD_FGS_PROMOTE_FAILED",
                "action=${intent?.action ?: "null"} -> stopping cleanly to protect Accessibility"
            )
            isRunning = false
            stopSelf(startId)
            return START_NOT_STICKY
        }
        AccessibilityBlackboxLogger.log(
            applicationContext,
            "GUARD_FGS_STARTED",
            "action=${intent?.action ?: "recreated"} locFgs=$locationForegroundActive"
        )
        // Match dsh-Go's DshService & CompanionAlwaysOnService: hold PARTIAL_WAKE_LOCK while
        // the foreground guard service is running so HyperOS does not freeze binder IPC on sleep.
        acquireWakeLock()

        when (intent?.action) {
            ACTION_REFRESH_PROTECTION -> {
                refreshSettingsAndApplyProtection()
            }
            else -> {
                refreshSettingsAndApplyProtection()
                updateLiveStats()
                scheduleSelfHealCheck()
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Record the exact moment Recents card was swiped away into blackbox (do NOT spawn Alarm/toggle churn!)
        AccessibilityBlackboxLogger.log(
            applicationContext,
            "GUARD_ON_TASK_REMOVED",
            "a11yLive=${AutoLedgerAccessibilityService.isConnected.value} " +
                "a11yListed=${AccessibilityBlackboxLogger.isA11ySettingListed(applicationContext)} " +
                "silentAudio=${silentAudio.isPlaying} locGuard=${::approxLocation.isInitialized && approxLocation.isRegistered}"
        )
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        AccessibilityBlackboxLogger.log(
            applicationContext,
            "GUARD_DESTROY",
            "explicitStop=$userExplicitlyStopped a11yLive=${AutoLedgerAccessibilityService.isConnected.value} " +
                "a11yListed=${AccessibilityBlackboxLogger.isA11ySettingListed(applicationContext)}"
        )
        isRunning = false
        if (activeInstance === this) {
            activeInstance = null
        }
        unregisterSystemReceiver()
        silentAudio.stop()
        if (::approxLocation.isInitialized) {
            approxLocation.stop(resetForegroundType = false)
        }
        releaseWakeLock()
        locationForegroundActive = false
        publishProtectionStatus()
        super.onDestroy()
        scope.cancel()
        if (!userExplicitlyStopped) {
            scheduleResurrection(applicationContext, delayMs = 1800L, requestCode = 4001)
            GuardWatchdogJobService.schedule(applicationContext)
        }
    }

    private fun observeProtectionSettings() {
        scope.launch {
            AutoLedgerApp.instance.settingsStore.settingsFlow.collect { s ->
                mainHandler.post {
                    val audioChanged = silentAudioRequested != s.silentAudioGuardEnabled
                    val locChanged = locationGuardRequested != s.locationGuardEnabled
                    silentAudioRequested = s.silentAudioGuardEnabled
                    locationGuardRequested = s.locationGuardEnabled
                    if (audioChanged) silentAudioFailed = false
                    if (locChanged) locationGuardFailed = false
                    applyEnhancedProtectionOnMain()
                }
            }
        }
    }

    private fun refreshSettingsAndApplyProtection() {
        scope.launch {
            runCatching {
                val s = AutoLedgerApp.instance.settingsStore.current()
                mainHandler.post {
                    silentAudioRequested = s.silentAudioGuardEnabled
                    locationGuardRequested = s.locationGuardEnabled
                    silentAudioFailed = false
                    locationGuardFailed = false
                    applyEnhancedProtectionOnMain()
                }
            }
        }
    }

    private fun applyEnhancedProtectionOnMain() {
        if (!isRunning || activeInstance !== this) return

        // 1. Silent Background Audio Protection (dsh-Go SilentBackgroundAudio pattern)
        if (silentAudioRequested) {
            if (!silentAudio.isPlaying) {
                silentAudioFailed = !silentAudio.start()
            } else {
                silentAudioFailed = false
            }
        } else {
            silentAudio.stop()
            silentAudioFailed = false
        }

        // 2. Coarse Background Location FGS Protection (dsh-Go ApproximateBackgroundLocation pattern)
        val canUseLocation = locationGuardRequested &&
            approxLocation.hasBackgroundLocation() &&
            approxLocation.isSystemLocationEnabled
        if (canUseLocation) {
            if (!approxLocation.isRegistered) {
                locationGuardFailed = !approxLocation.start()
            } else {
                locationGuardFailed = false
            }
        } else {
            approxLocation.stop(resetForegroundType = true)
            locationGuardFailed = false
        }

        // 3. Keep PARTIAL_WAKE_LOCK held while foreground guard is running (matching dsh-Go DshService)
        acquireWakeLock()

        publishProtectionStatus()
        postGuardNotificationNow()
    }

    private fun promoteForegroundOnMain(withLocation: Boolean): Boolean {
        val notification = buildGuardNotification(lastTodayCount, lastTodayExpenseCents)
        val allowLocation = withLocation && ApproximateBackgroundLocation.hasBackgroundLocation(applicationContext)
        return try {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                    val baseType = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    val locType = if (allowLocation) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
                    ServiceCompat.startForeground(this, GUARD_NOTIFICATION_ID, notification, baseType or locType)
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                    val locType = if (allowLocation) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
                    }
                    ServiceCompat.startForeground(this, GUARD_NOTIFICATION_ID, notification, locType)
                }
                else -> {
                    startForeground(GUARD_NOTIFICATION_ID, notification)
                }
            }
            locationForegroundActive = allowLocation
            true
        } catch (err: Throwable) {
            AccessibilityBlackboxLogger.log(
                applicationContext,
                "GUARD_START_FG_ERR",
                "withLocation=$allowLocation err=${err.javaClass.simpleName}:${err.message}"
            )
            if (allowLocation) {
                // Fallback safely to SPECIAL_USE if OS rejects LOCATION promotion
                val fallbackOk = runCatching {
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
                locationForegroundActive = false
                return fallbackOk
            }
            false
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:guard").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
        wakeLock = null
    }

    private fun publishProtectionStatus() {
        val hasCoarse = ApproximateBackgroundLocation.hasCoarseLocation(applicationContext)
        val hasBg = ApproximateBackgroundLocation.hasBackgroundLocation(applicationContext)
        val locSysOn = ApproximateBackgroundLocation.isSystemLocationEnabled(applicationContext)
        val audioRunning = isRunning && silentAudio.isPlaying
        val locRunning = isRunning && ::approxLocation.isInitialized && approxLocation.isRegistered && hasBg && locSysOn
        _protectionStatus.value = BackgroundProtectionStatus(
            silentAudioEnabled = silentAudioRequested,
            silentAudioActive = audioRunning,
            silentAudioFailed = silentAudioRequested && silentAudioFailed,
            locationGuardEnabled = locationGuardRequested,
            locationGuardActive = locRunning,
            locationGuardFailed = locationGuardRequested && locationGuardFailed,
            hasCoarseLocation = hasCoarse,
            hasBackgroundLocation = hasBg,
            systemLocationEnabled = locSysOn,
            wakeLockHeld = wakeLock?.isHeld == true
        )
    }

    private fun registerSystemReceiver() {
        if (receiverRegistered) return
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(LocationManager.MODE_CHANGED_ACTION)
            }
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

        val a11yOk = AutoLedgerAccessibilityService.isConnected.value
        val notifOk = PaymentNotificationListenerService.isConnected.value
        val guardBadge = when {
            a11yOk && notifOk -> "双引擎防漏守护中"
            a11yOk -> "无障碍守护中（等待通知监听）"
            notifOk -> "通知守护中（无障碍未连接）"
            else -> "待开启核心权限（点此配置）"
        }

        val audioOn = silentAudio.isPlaying
        val locOn = ::approxLocation.isInitialized && approxLocation.isRegistered
        val shieldSuffix = when {
            audioOn && locOn -> " · 静音+定位防杀"
            locOn -> " · 定位防杀"
            audioOn -> " · 静音防杀"
            else -> ""
        }

        return NotificationCompat.Builder(this, AutoLedgerApp.CHANNEL_GUARD)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("自动记账 · $guardBadge$shieldSuffix")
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
        private const val ACTION_REFRESH_PROTECTION = "com.moneyremember.autoledger.ACTION_REFRESH_PROTECTION"

        @Volatile
        private var activeInstance: CaptureGuardService? = null

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var userExplicitlyStopped: Boolean = false

        private val _protectionStatus = MutableStateFlow(BackgroundProtectionStatus())
        val protectionStatus: StateFlow<BackgroundProtectionStatus> = _protectionStatus

        fun start(context: Context) {
            userExplicitlyStopped = false
            val intent = Intent(context.applicationContext, CaptureGuardService::class.java)
            runCatching {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            }.onFailure { err ->
                AccessibilityBlackboxLogger.log(
                    context,
                    "GUARD_START_CALL_FAILED",
                    "${err.javaClass.simpleName}: ${err.message}"
                )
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

        fun refreshProtection(context: Context, silentAudioEnabled: Boolean? = null, locationGuardEnabled: Boolean? = null) {
            val appCtx = context.applicationContext
            val runningService = activeInstance
            if (runningService != null && isRunning) {
                runningService.mainHandler.post {
                    silentAudioEnabled?.let {
                        runningService.silentAudioRequested = it
                        runningService.silentAudioFailed = false
                    }
                    locationGuardEnabled?.let {
                        runningService.locationGuardRequested = it
                        runningService.locationGuardFailed = false
                    }
                    runningService.applyEnhancedProtectionOnMain()
                }
            } else {
                val cur = _protectionStatus.value
                _protectionStatus.value = cur.copy(
                    silentAudioEnabled = silentAudioEnabled ?: cur.silentAudioEnabled,
                    silentAudioActive = false,
                    silentAudioFailed = false,
                    locationGuardEnabled = locationGuardEnabled ?: cur.locationGuardEnabled,
                    locationGuardActive = false,
                    locationGuardFailed = false,
                    hasCoarseLocation = ApproximateBackgroundLocation.hasCoarseLocation(appCtx),
                    hasBackgroundLocation = ApproximateBackgroundLocation.hasBackgroundLocation(appCtx),
                    systemLocationEnabled = ApproximateBackgroundLocation.isSystemLocationEnabled(appCtx),
                    wakeLockHeld = false
                )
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
                .setContentText("建议开启「防漏 → 防清后台增强保护（静音音频/低功耗定位）」并在多任务页加锁。")
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            runCatching {
                NotificationManagerCompat.from(context).notify(SERVICE_DROP_ALERT_ID, notif)
            }
        }
    }
}
