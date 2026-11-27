package com.moneyremember.autoledger.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.moneyremember.autoledger.AutoLedgerApp
import com.moneyremember.engine.model.RawSmsEvent

class BankSmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isNullOrEmpty()) return

        // Concatenate multi-part Chinese bank SMS chunks per sender
        val groupedBySender = LinkedHashMap<String, StringBuilder>()
        var latestTimestamp = System.currentTimeMillis()

        for (sms in messages) {
            val sender = sms.displayOriginatingAddress ?: sms.originatingAddress ?: "UNKNOWN"
            val body = sms.displayMessageBody ?: sms.messageBody ?: continue
            groupedBySender.getOrPut(sender) { StringBuilder() }.append(body)
            if (sms.timestampMillis > 0) {
                latestTimestamp = sms.timestampMillis
            }
        }

        val coordinator = AutoLedgerApp.instance.captureCoordinator
        groupedBySender.forEach { (sender, fullBody) ->
            coordinator.onBankSmsReceived(
                RawSmsEvent(
                    sender = sender,
                    body = fullBody.toString(),
                    timestampMillis = latestTimestamp
                )
            )
        }
    }
}
