package com.moneyremember.autoledger.capture

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.moneyremember.autoledger.AutoLedgerApp
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.parser.GenericPaymentNotificationParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicBoolean

class PaymentNotificationListenerService : NotificationListenerService() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
        // Mutual keep-alive: ensure foreground guard & periodic watchdog stay alive whenever listener connects
        CaptureGuardService.start(applicationContext)
        GuardWatchdogJobService.schedule(applicationContext)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        _isConnected.value = false
        if (!isSelfToggling.get()) {
            ensureBoundOrRevive(applicationContext, forceToggle = false)
            CaptureGuardService.refreshNotification(applicationContext)
        }
    }

    override fun onDestroy() {
        _isConnected.value = false
        super.onDestroy()
        if (!isSelfToggling.get()) {
            CaptureGuardService.scheduleResurrection(applicationContext, delayMs = 1500L)
            GuardWatchdogJobService.schedule(applicationContext)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        // If we are receiving notifications, the binder is definitely alive
        if (!_isConnected.value) {
            _isConnected.value = true
        }
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return

        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        if (!GenericPaymentNotificationParser.isKnownPackage(pkg)) return

        val extras = notification.extras ?: Bundle.EMPTY
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
        val ticker = notification.tickerText?.toString().orEmpty()

        // Extract InboxStyle text lines (WeChat frequently bundles multiple messages/receipts here!)
        val textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()

        // Extract Android MessagingStyle messages (used by WeChat 8.x on Android 11-16!)
        val messagingTexts = extractMessagingStyleLines(extras)

        val candidateParts = LinkedHashSet<String>()
        if (bigText.isNotBlank()) candidateParts.add(bigText.trim())
        if (text.isNotBlank()) candidateParts.add(text.trim())
        textLines.forEach { candidateParts.add(it) }
        messagingTexts.forEach { candidateParts.add(it) }
        if (ticker.isNotBlank()) candidateParts.add(ticker.trim())

        val combinedBody = candidateParts.joinToString("\n")
        if (title.isBlank() && combinedBody.isBlank()) return

        AutoLedgerApp.instance.captureCoordinator.onNotificationReceived(
            RawNotificationEvent(
                packageName = pkg,
                title = title,
                content = combinedBody,
                subText = subText,
                timestampMillis = sbn.postTime.takeIf { it > 0 } ?: System.currentTimeMillis()
            )
        )
    }

    @Suppress("DEPRECATION")
    private fun extractMessagingStyleLines(extras: Bundle): List<String> {
        val raw = extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return emptyList()
        val result = ArrayList<String>(raw.size)
        for (item: Parcelable in raw) {
            val bundle = item as? Bundle ?: continue
            val sender = bundle.getCharSequence("sender")?.toString()?.trim().orEmpty()
            val msgText = bundle.getCharSequence("text")?.toString()?.trim().orEmpty()
            if (msgText.isNotEmpty()) {
                result.add(if (sender.isNotEmpty()) "$sender: $msgText" else msgText)
            }
        }
        return result
    }

    companion object {
        private const val TOGGLE_COOLDOWN_MS = 5 * 60 * 1000L

        private val mainHandler = Handler(Looper.getMainLooper())
        private val isSelfToggling = AtomicBoolean(false)

        @Volatile
        private var lastComponentToggleMillis: Long = 0L

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected

        fun requestRebindSafe(context: Context) {
            runCatching {
                val cn = ComponentName(context.applicationContext, PaymentNotificationListenerService::class.java)
                requestRebind(cn)
            }
        }

        /**
         * Crash-safety guard: if the OS ever killed our process mid-toggle during the 140ms
         * DISABLED -> ENABLED cycle, immediately restore COMPONENT_ENABLED_STATE_ENABLED.
         */
        fun ensureComponentEnabled(context: Context) {
            if (isSelfToggling.get()) return
            runCatching {
                val appCtx = context.applicationContext
                val pm = appCtx.packageManager
                val cn = ComponentName(appCtx, PaymentNotificationListenerService::class.java)
                if (pm.getComponentEnabledSetting(cn) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                    pm.setComponentEnabledSetting(
                        cn,
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP
                    )
                }
            }
        }

        /**
         * Self-heals Xiaomi HyperOS / MIUI "zombie" NotificationListenerService states where the system
         * permission toggle is ON, yet `NotificationManagerService` dropped the binder and ignores plain `requestRebind()`.
         *
         * 1. First attempts official `NotificationListenerService.requestRebind()`.
         * 2. If still disconnected after 750ms (or immediately when `forceToggle = true`), cycles this app's own
         *    component state (`DISABLED -> ENABLED` via `PackageManager.setComponentEnabledSetting` with `DONT_KILL_APP`)
         *    and calls `requestRebind()`, forcing `system_server` to drop the dead binder and cleanly rebind automatically
         *    without requiring the user to toggle the permission switch in System Settings.
         */
        fun ensureBoundOrRevive(context: Context, forceToggle: Boolean = false): Boolean {
            val appCtx = context.applicationContext
            ensureComponentEnabled(appCtx)
            val permissionGranted = runCatching {
                NotificationManagerCompat.getEnabledListenerPackages(appCtx).contains(appCtx.packageName)
            }.getOrDefault(false)
            if (!permissionGranted) return false

            if (_isConnected.value && !forceToggle) return true

            requestRebindSafe(appCtx)

            if (forceToggle) {
                toggleComponentToForceSystemRebind(appCtx, bypassCooldown = true)
            } else {
                mainHandler.postDelayed({
                    if (!_isConnected.value) {
                        toggleComponentToForceSystemRebind(appCtx, bypassCooldown = false)
                    }
                }, 750L)
            }
            return true
        }

        private fun toggleComponentToForceSystemRebind(context: Context, bypassCooldown: Boolean) {
            val now = System.currentTimeMillis()
            if (!bypassCooldown && (now - lastComponentToggleMillis) < TOGGLE_COOLDOWN_MS) return
            if (!isSelfToggling.compareAndSet(false, true)) return

            lastComponentToggleMillis = now
            val appCtx = context.applicationContext
            val pm = appCtx.packageManager
            val cn = ComponentName(appCtx, PaymentNotificationListenerService::class.java)

            runCatching {
                pm.setComponentEnabledSetting(
                    cn,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            }

            mainHandler.postDelayed({
                try {
                    runCatching {
                        pm.setComponentEnabledSetting(
                            cn,
                            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                            PackageManager.DONT_KILL_APP
                        )
                    }
                    requestRebindSafe(appCtx)
                } finally {
                    mainHandler.postDelayed({
                        isSelfToggling.set(false)
                        CaptureGuardService.refreshNotification(appCtx)
                    }, 400L)
                }
            }, 140L)
        }
    }
}
