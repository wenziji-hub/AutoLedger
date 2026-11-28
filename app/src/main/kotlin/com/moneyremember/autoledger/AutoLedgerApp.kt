package com.moneyremember.autoledger

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.moneyremember.autoledger.capture.AccessibilityBlackboxLogger
import com.moneyremember.autoledger.capture.CaptureCoordinator
import com.moneyremember.autoledger.capture.CaptureGuardService
import com.moneyremember.autoledger.capture.GuardWatchdogJobService
import com.moneyremember.autoledger.capture.PaymentNotificationListenerService
import com.moneyremember.autoledger.capture.PermissionGuardHelper
import com.moneyremember.autoledger.data.db.AppDatabase
import com.moneyremember.autoledger.data.prefs.AppSettingsStore
import com.moneyremember.autoledger.data.repository.LedgerRepository
import com.moneyremember.autoledger.overlay.FloatingConfirmOverlay
import com.moneyremember.autoledger.shizuku.ShizukuGuardManager
import com.moneyremember.autoledger.update.GitHubUpdateManager
import com.moneyremember.engine.CaptureEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AutoLedgerApp : Application() {

    lateinit var database: AppDatabase
        private set
    lateinit var settingsStore: AppSettingsStore
        private set
    lateinit var repository: LedgerRepository
        private set
    lateinit var captureEngine: CaptureEngine
        private set
    lateinit var floatingOverlay: FloatingConfirmOverlay
        private set
    lateinit var captureCoordinator: CaptureCoordinator
        private set
    lateinit var updateManager: GitHubUpdateManager
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        AccessibilityBlackboxLogger.init(this)

        createNotificationChannels()

        database = AppDatabase.getInstance(this)
        settingsStore = AppSettingsStore(this)
        captureEngine = CaptureEngine()
        repository = LedgerRepository(database, captureEngine)
        floatingOverlay = FloatingConfirmOverlay(this, repository)
        captureCoordinator = CaptureCoordinator(
            context = this,
            engine = captureEngine,
            repository = repository,
            settingsStore = settingsStore,
            overlay = floatingOverlay
        )
        updateManager = GitHubUpdateManager(this)

        // Immediately restore component state, initialize Shizuku bridge, schedule watchdog, and revive listener
        PaymentNotificationListenerService.ensureComponentEnabled(this)
        ShizukuGuardManager.init(this)
        GuardWatchdogJobService.schedule(this)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching {
                val settings = settingsStore.current()
                if (settings.autoCaptureEnabled) {
                    if (settings.foregroundGuardEnabled) {
                        CaptureGuardService.start(this@AutoLedgerApp)
                    }
                    PaymentNotificationListenerService.ensureBoundOrRevive(this@AutoLedgerApp, forceToggle = false)
                    PermissionGuardHelper.tryAutoRestoreAccessibilityIfPermitted(this@AutoLedgerApp)
                }
            }
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return

            val guardChannel = NotificationChannel(
                CHANNEL_GUARD,
                "自动记账守护常驻通知",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持后台运行以防漏记微信、支付宝和银行动账"
                setShowBadge(false)
            }

            val captureChannel = NotificationChannel(
                CHANNEL_CAPTURE_ALERT,
                "自动记账入账提醒",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "未开启悬浮窗权限时，通过系统通知告知刚自动记录的账单"
            }

            nm.createNotificationChannel(guardChannel)
            nm.createNotificationChannel(captureChannel)
        }
    }

    companion object {
        const val CHANNEL_GUARD = "auto_ledger_guard"
        const val CHANNEL_CAPTURE_ALERT = "auto_ledger_capture_alert"

        @Volatile
        lateinit var instance: AutoLedgerApp
            private set
    }
}
