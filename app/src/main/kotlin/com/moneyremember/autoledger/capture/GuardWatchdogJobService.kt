package com.moneyremember.autoledger.capture

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.moneyremember.autoledger.AutoLedgerApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Official Android JobScheduler periodic watchdog (persisted across reboots).
 * Wakes the process if Xiaomi HyperOS / OEM memory cleaners freeze or kill it,
 * restores CaptureGuardService, and automatically jolts zombie NotificationListenerService binders back online.
 */
class GuardWatchdogJobService : JobService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters?): Boolean {
        scope.launch {
            try {
                val settings = AutoLedgerApp.instance.settingsStore.current()
                if (settings.autoCaptureEnabled) {
                    if (settings.foregroundGuardEnabled && !CaptureGuardService.isRunning) {
                        CaptureGuardService.start(applicationContext)
                    }
                    PaymentNotificationListenerService.ensureBoundOrRevive(applicationContext, forceToggle = false)
                    PermissionGuardHelper.tryAutoRestoreAccessibilityIfPermitted(applicationContext)
                }
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        return true
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    companion object {
        private const val WATCHDOG_JOB_ID = 7401
        private const val INTERVAL_MS = 15L * 60L * 1000L

        fun schedule(context: Context) {
            runCatching {
                val appCtx = context.applicationContext
                val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
                if (scheduler.getPendingJob(WATCHDOG_JOB_ID) != null) return

                val cn = ComponentName(appCtx, GuardWatchdogJobService::class.java)
                val info = JobInfo.Builder(WATCHDOG_JOB_ID, cn)
                    .setPeriodic(INTERVAL_MS)
                    .setPersisted(true)
                    .build()
                scheduler.schedule(info)
            }
        }

        fun cancel(context: Context) {
            runCatching {
                val scheduler = context.applicationContext
                    .getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
                scheduler.cancel(WATCHDOG_JOB_ID)
            }
        }
    }
}
