package com.moneyremember.autoledger.shizuku

import android.content.Context
import android.os.Process
import androidx.annotation.Keep
import com.moneyremember.engine.guard.ShizukuServiceDumpParser
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Official Shizuku UserService running inside the user-authorized Shizuku shell process (UID 2000 / 0).
 *
 * Responsibilities (strictly user-initiated & transparent):
 * 1. Grants `WRITE_SECURE_SETTINGS`, Doze whitelist, and `RUN_ANY_IN_BACKGROUND` AppOps via official Android shell tools.
 * 2. Restores `AutoLedgerAccessibilityService` and `PaymentNotificationListenerService` bindings cleanly.
 * 3. Optional lightweight daemon watchdog: runs outside MIUI/HyperOS Recents-clear process scope and automatically
 *    restarts `CaptureGuardService` + repairs Accessibility/Notification bindings if HyperOS killed the main app process.
 */
@Keep
class ShizukuGuardUserService : IShizukuGuardService.Stub {

    private val watchdogRunning = AtomicBoolean(false)

    @Volatile
    private var watchdogThread: Thread? = null

    @Volatile
    private var lastNotifCycleAtMillis: Long = 0L

    @Volatile
    private var lastA11yZombieRebindAtMillis: Long = 0L

    /** Consecutive watchdog polls that saw the service unbound; one bad sample is never enough to act. */
    @Volatile
    private var a11yDeadSamples: Int = 0

    @Volatile
    private var notifDeadSamples: Int = 0

    @Volatile
    private var lastDeadAppReviveAtMillis: Long = 0L

    @Keep
    constructor() : super()

    @Keep
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : super()

    override fun getServerUid(): Int = Process.myUid()

    override fun applyKeepAliveAndGrantPermissions(
        packageName: String,
        a11yComponent: String,
        notifComponent: String
    ): String {
        val pkg = sanitizeToken(packageName)
        val a11y = sanitizeToken(a11yComponent)
        val notif = sanitizeToken(notifComponent)
        if (pkg.isBlank()) return "ERR|invalid_package"

        val grantSec = execShell("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS")
        val doze = execShell("dumpsys deviceidle whitelist +$pkg")
        val appops1 = execShell("cmd appops set $pkg RUN_IN_BACKGROUND allow")
        val appops2 = execShell("cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow")
        // Non-destructive on purpose: `allow_listener` rebinds a dead listener without revoking access first, and the
        // accessibility entry is only (re-)added, never cycled, so tapping 授权 can't make the 防漏 badge flap.
        val notifOk = if (notif.isNotBlank()) ensureNotificationListenerBound(pkg, notif) else false
        val a11yOk = if (a11y.isNotBlank()) ensureAccessibilityServiceEnabled(a11y, forceRebind = false) else false

        return "OK|uid=${Process.myUid()}|sec=${grantSec.first}|doze=${doze.first}|ops=${appops1.first},${appops2.first}|notif=$notifOk|a11y=$a11yOk"
    }

    override fun startDaemonWatchdog(
        packageName: String,
        a11yComponent: String,
        notifComponent: String,
        guardServiceComponent: String,
        intervalSec: Int
    ): Boolean {
        val pkg = sanitizeToken(packageName)
        val a11y = sanitizeToken(a11yComponent)
        val notif = sanitizeToken(notifComponent)
        val guardSvc = sanitizeToken(guardServiceComponent)
        if (pkg.isBlank() || guardSvc.isBlank()) return false

        val sleepMs = intervalSec.coerceIn(10, 60) * 1000L
        if (!watchdogRunning.compareAndSet(false, true)) {
            return true
        }

        val worker = Thread {
            while (watchdogRunning.get()) {
                try {
                    checkAndReviveTarget(pkg, a11y, notif, guardSvc)
                } catch (_: Throwable) {
                    // Keep daemon resilient across transient system_server restarts
                }
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    if (!watchdogRunning.get()) break
                }
            }
        }.apply {
            name = "AutoLedger-Shizuku-Watchdog"
            isDaemon = true
            start()
        }
        watchdogThread = worker
        return true
    }

    override fun stopDaemonWatchdog() {
        watchdogRunning.set(false)
        watchdogThread?.interrupt()
        watchdogThread = null
    }

    override fun isDaemonWatchdogRunning(): Boolean = watchdogRunning.get()

    override fun destroy() {
        stopDaemonWatchdog()
        exitProcess(0)
    }

    override fun exit() {
        destroy()
    }

    private fun checkAndReviveTarget(
        pkg: String,
        a11y: String,
        notif: String,
        guardSvc: String
    ) {
        val (_, pidOut) = execShell("pidof $pkg")
        val appIsAlive = pidOut.trim().any { it.isDigit() }
        val now = System.currentTimeMillis()

        if (!appIsAlive) {
            a11yDeadSamples = 0
            notifDeadSamples = 0
            // Rate-limited: a user who force-stopped the app on purpose must not get both services cycled every poll
            if (now - lastDeadAppReviveAtMillis < DEAD_APP_REVIVE_INTERVAL_MS) return
            lastDeadAppReviveAtMillis = now
            execShell("dumpsys deviceidle whitelist +$pkg")
            val (fgCode, _) = execShell("am start-foreground-service -n $guardSvc")
            if (fgCode != 0) {
                execShell("am startservice -n $guardSvc")
            }
            if (a11y.isNotBlank()) {
                // Re-add only: binding the listed service restarts our process; cycling it here only adds churn
                ensureAccessibilityServiceEnabled(a11y, forceRebind = false)
            }
            if (notif.isNotBlank()) {
                ensureNotificationListenerBound(pkg, notif)
            }
            return
        }

        // Process is alive: verify BOTH services are actively bound. `null` (unreadable dump) is "unknown", never "dead".
        val (dumpCode, servicesDump) = execShell("dumpsys activity services $pkg")
        if (a11y.isNotBlank()) {
            val a11yBound = if (dumpCode == 0) {
                ShizukuServiceDumpParser.isServiceActivelyBound(servicesDump, "AutoLedgerAccessibilityService")
            } else {
                null
            }
            a11yDeadSamples = when (a11yBound) {
                false -> a11yDeadSamples + 1
                true -> 0
                null -> a11yDeadSamples
            }
            val needsZombieA11yRebind = a11yDeadSamples >= DEAD_SAMPLES_BEFORE_ACTION &&
                (now - lastA11yZombieRebindAtMillis >= ZOMBIE_ACTION_INTERVAL_MS)
            if (needsZombieA11yRebind) {
                lastA11yZombieRebindAtMillis = now
                a11yDeadSamples = 0
            }
            ensureAccessibilityServiceEnabled(a11y, forceRebind = needsZombieA11yRebind)
        }
        if (notif.isNotBlank() && dumpCode == 0) {
            val notifBound = ShizukuServiceDumpParser.isServiceActivelyBound(servicesDump, "PaymentNotificationListenerService")
            notifDeadSamples = when (notifBound) {
                false -> notifDeadSamples + 1
                true -> 0
                null -> notifDeadSamples
            }
            if (notifDeadSamples >= DEAD_SAMPLES_BEFORE_ACTION && (now - lastNotifCycleAtMillis >= ZOMBIE_ACTION_INTERVAL_MS)) {
                notifDeadSamples = 0
                ensureNotificationListenerBound(pkg, notif)
            }
        }
    }

    /**
     * Re-binds `PaymentNotificationListenerService` via NotificationManagerService shell with `allow_listener` ONLY.
     * NMS rebinds approved-but-unbound listeners and skips already-bound ones, so there is no revocation window.
     * (The old `disallow_listener` -> 350ms -> `allow_listener` cycle revoked access every time, which is exactly what
     * the 防漏 page showed as 未开启 for a moment.) Unlike `PackageManager.setComponentEnabledSetting`, this does NOT
     * broadcast `ACTION_PACKAGE_CHANGED` and therefore never disturbs the AccessibilityService.
     */
    private fun ensureNotificationListenerBound(pkg: String, notifComponent: String): Boolean {
        lastNotifCycleAtMillis = System.currentTimeMillis()
        val (allowCode, _) = execShell("cmd notification allow_listener $notifComponent")
        return allowCode == 0 || execShell("settings get secure enabled_notification_listeners").second.contains(pkg, ignoreCase = true)
    }

    private fun ensureAccessibilityServiceEnabled(a11yComponent: String, forceRebind: Boolean): Boolean {
        val (code, rawCurrent) = execShell("settings get secure enabled_accessibility_services")
        if (code != 0) return false
        val cleaned = rawCurrent.trim().let { if (it == "null") "" else it }
        val existing = cleaned.split(':').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        val shortComp = a11yComponent.replace(
            "com.moneyremember.autoledger/com.moneyremember.autoledger.",
            "com.moneyremember.autoledger/."
        )
        val alreadyEnabled = existing.any {
            it.equals(a11yComponent, ignoreCase = true) || it.equals(shortComp, ignoreCase = true)
        }
        if (!alreadyEnabled) {
            existing.add(a11yComponent)
            val joined = existing.joinToString(":")
            execShell("settings put secure enabled_accessibility_services '$joined'")
        } else if (forceRebind) {
            // Cycle out -> wait 1,000ms -> put back so HyperOS AccessibilityManagerService reliably observes both transitions
            val withoutSelf = existing.filterNot {
                it.equals(a11yComponent, ignoreCase = true) || it.equals(shortComp, ignoreCase = true)
            }
            execShell("settings put secure enabled_accessibility_services '${withoutSelf.joinToString(":")}'")
            try {
                Thread.sleep(1_000L)
            } catch (_: InterruptedException) {
                // ignore
            }
            // Re-read right before re-adding so another writer's edits made during the gap are not lost
            val (afterCode, afterRaw) = execShell("settings get secure enabled_accessibility_services")
            val afterGap = if (afterCode == 0) {
                afterRaw.trim().let { if (it == "null") "" else it }
                    .split(':').map { it.trim() }.filter { it.isNotEmpty() }
                    .filterNot { it.equals(a11yComponent, ignoreCase = true) || it.equals(shortComp, ignoreCase = true) }
            } else {
                withoutSelf
            }
            execShell("settings put secure enabled_accessibility_services '${(afterGap + a11yComponent).joinToString(":")}'")
        }
        execShell("settings put secure accessibility_enabled 1")
        return true
    }

    private fun execShell(cmd: String, timeoutSec: Long = 5L): Pair<Int, String> {
        var proc: java.lang.Process? = null
        return try {
            proc = ProcessBuilder("sh", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val outBuilder = StringBuilder()
            val readerThread = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        val buf = CharArray(1024)
                        var n: Int
                        while (reader.read(buf).also { n = it } >= 0) {
                            // dumpsys output for our FGS + both services easily exceeds 4 KB; a truncated dump used to
                            // hide a healthy service's block and get it "rebound" as a zombie every 30 s
                            if (outBuilder.length < MAX_SHELL_OUTPUT_CHARS) {
                                outBuilder.append(buf, 0, n)
                            }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                runCatching { proc.destroyForcibly() }
                readerThread.join(300L)
                return Pair(-2, "timeout_${timeoutSec}s")
            }
            readerThread.join(1_500L)
            Pair(proc.exitValue(), outBuilder.toString().trim())
        } catch (e: Throwable) {
            runCatching { proc?.destroyForcibly() }
            Pair(-1, e.message.orEmpty())
        }
    }

    private fun sanitizeToken(raw: String): String {
        return raw.trim().filter { ch ->
            ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '/' || ch == '$' || ch == '-'
        }
    }

    private companion object {
        /** A service must look unbound on this many consecutive polls (>= 15 s apart) before the watchdog acts. */
        const val DEAD_SAMPLES_BEFORE_ACTION = 2
        const val ZOMBIE_ACTION_INTERVAL_MS = 30_000L
        const val DEAD_APP_REVIVE_INTERVAL_MS = 60_000L
        /** Big enough for a complete `dumpsys activity services <pkg>` block list. */
        const val MAX_SHELL_OUTPUT_CHARS = 256 * 1024
    }
}
