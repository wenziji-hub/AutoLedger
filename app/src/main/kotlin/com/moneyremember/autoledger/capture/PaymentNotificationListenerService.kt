package com.moneyremember.autoledger.capture

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Parcelable
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.moneyremember.autoledger.AutoLedgerApp
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.parser.GenericPaymentNotificationParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class PaymentNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
        // Mutual keep-alive: ensure foreground guard stays alive even when process wakes silently in background
        CaptureGuardService.start(applicationContext)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        _isConnected.value = false
        requestRebindSafe(applicationContext)
        CaptureGuardService.refreshNotification(applicationContext)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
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
        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected

        fun requestRebindSafe(context: Context) {
            runCatching {
                val cn = ComponentName(context, PaymentNotificationListenerService::class.java)
                requestRebind(cn)
            }
        }
    }
}
