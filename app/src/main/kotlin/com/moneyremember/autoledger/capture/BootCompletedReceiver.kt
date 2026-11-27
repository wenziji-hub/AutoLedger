package com.moneyremember.autoledger.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.moneyremember.autoledger.AutoLedgerApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val shouldRestore = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == CaptureGuardService.ACTION_RESURRECT_GUARD

        if (shouldRestore) {
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val settings = AutoLedgerApp.instance.settingsStore.current()
                    if (settings.autoCaptureEnabled) {
                        if (settings.foregroundGuardEnabled) {
                            CaptureGuardService.start(context)
                        }
                        GuardWatchdogJobService.schedule(context)
                        PaymentNotificationListenerService.ensureBoundOrRevive(context, forceToggle = false)
                        PermissionGuardHelper.tryAutoRestoreAccessibilityIfPermitted(context)
                    }
                } finally {
                    pending.finish()
                }
            }
        }
    }
}
