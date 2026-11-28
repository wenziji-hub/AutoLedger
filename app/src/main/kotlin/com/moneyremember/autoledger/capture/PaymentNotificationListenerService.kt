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
import com.moneyremember.engine.dedup.IncomingNotificationPacket
import com.moneyremember.engine.dedup.MessagingNotificationLine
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

        val packet = buildPacketFromNotification(
            packageName = pkg,
            notification = notification,
            notificationKey = sbn.key.orEmpty(),
            groupKey = sbn.groupKey.orEmpty(),
            postTimeMillis = sbn.postTime
        )
        AutoLedgerApp.instance.captureCoordinator.onNotificationPacketReceived(packet)
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification?,
        rankingMap: RankingMap?,
        reason: Int
    ) {
        super.onNotificationRemoved(sbn, rankingMap, reason)
        if (sbn != null) {
            val isUserDismissal = reason == REASON_CLICK ||
                reason == REASON_CANCEL ||
                reason == REASON_CANCEL_ALL ||
                reason == REASON_USER_STOPPED ||
                reason == REASON_CLEAR_DATA
            AutoLedgerApp.instance.captureCoordinator.onNotificationRemoved(
                notificationKey = sbn.key,
                isUserDismissal = isUserDismissal
            )
        }
    }

    companion object {
        private const val TOGGLE_COOLDOWN_MS = 5 * 60 * 1000L

        private val mainHandler = Handler(Looper.getMainLooper())
        private val isSelfToggling = AtomicBoolean(false)

        fun buildPacketFromNotification(
            packageName: String,
            notification: Notification,
            notificationKey: String,
            groupKey: String,
            postTimeMillis: Long,
            fallbackTitle: String = "",
            fallbackText: String = "",
            postTimeIsSynthetic: Boolean = false
        ): IncomingNotificationPacket {
            val extras = notification.extras ?: Bundle.EMPTY
            val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val title = rawTitle.ifBlank { fallbackTitle }
            val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
            val ticker = notification.tickerText?.toString().orEmpty()

            // Extract InboxStyle text lines (WeChat frequently bundles multiple messages/receipts here!)
            val textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                ?.mapNotNull { it?.toString()?.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()

            // Extract Android MessagingStyle messages (used by WeChat 8.x & SMS apps on Android 11-16!)
            val messagingLines = extractMessagingStyleLines(extras)

            var primaryText = if (bigText.isNotBlank()) bigText.trim() else text.trim()
            val secondaryText = if (bigText.isNotBlank() && text.isNotBlank() && text.trim() != bigText.trim()) {
                text.trim()
            } else {
                ""
            }
            if (primaryText.isBlank() && secondaryText.isBlank() && ticker.isBlank() &&
                textLines.isEmpty() && messagingLines.isEmpty() && fallbackText.isNotBlank()
            ) {
                primaryText = fallbackText.trim()
            }

            return IncomingNotificationPacket(
                packageName = packageName,
                notificationKey = notificationKey,
                groupKey = groupKey,
                isGroupSummary = (notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0,
                postTimeMillis = postTimeMillis,
                whenMillis = notification.`when`,
                title = title,
                primaryText = primaryText,
                secondaryText = secondaryText,
                subText = subText,
                tickerText = ticker,
                inboxLines = textLines,
                messagingLines = messagingLines,
                postTimeIsSynthetic = postTimeIsSynthetic
            )
        }

        @Suppress("DEPRECATION")
        private fun extractMessagingStyleLines(extras: Bundle): List<MessagingNotificationLine> {
            val raw = extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return emptyList()
            val result = ArrayList<MessagingNotificationLine>(raw.size)
            for (item: Parcelable in raw) {
                val bundle = item as? Bundle ?: continue
                var sender = bundle.getCharSequence("sender")?.toString()?.trim().orEmpty()
                if (sender.isEmpty() && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    val person = bundle.getParcelable<android.app.Person>("sender_person")
                    sender = person?.name?.toString()?.trim().orEmpty()
                }
                val msgText = bundle.getCharSequence("text")?.toString()?.trim().orEmpty()
                val msgTime = bundle.getLong("time", 0L)
                if (msgText.isNotEmpty()) {
                    result.add(MessagingNotificationLine(sender = sender, text = msgText, timestampMillis = msgTime))
                }
            }
            return result
        }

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
         * Self-heals disconnected NotificationListenerService states cleanly:
         *
         * 1. Automatic background checks (`forceToggle = false`): ONLY calls official
         *    `NotificationListenerService.requestRebind()` — matching dsh-Go's `CompanionNotices`.
         *    Crucially, we do NOT call `PackageManager.setComponentEnabledSetting(DISABLED -> ENABLED)`
         *    automatically in the background, because toggling any component state broadcasts
         *    `ACTION_PACKAGE_CHANGED` to `system_server`, which can cause Xiaomi HyperOS's
         *    `AccessibilityManagerService` to drop or unbind `AutoLedgerAccessibilityService`!
         * 2. Explicit user-initiated tap on 「一键重连」 (`forceToggle = true`): performs the
         *    `DISABLED -> ENABLED` cycle + `requestRebind()` to jolt a zombie binder back online.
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
