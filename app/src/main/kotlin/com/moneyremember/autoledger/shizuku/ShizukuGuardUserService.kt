package com.moneyremember.autoledger.shizuku

import android.content.Context
import android.os.Process
import androidx.annotation.Keep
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
        val notifAllow = if (notif.isNotBlank()) execShell("cmd notification allow_listener $notif") else Pair(0, "")
        val a11yOk = if (a11y.isNotBlank()) ensureAccessibilityServiceEnabled(a11y, forceRebind = true) else false

        return "OK|uid=${Process.myUid()}|sec=${grantSec.first}|doze=${doze.first}|ops=${appops1.first},${appops2.first}|notif=${notifAllow.first}|a11y=$a11yOk"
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

        if (!appIsAlive) {
            // App process was cleared by HyperOS / OEM cleaner -> restart guard service & force-rebind Accessibility
            execShell("dumpsys deviceidle whitelist +$pkg")
            if (notif.isNotBlank()) {
                execShell("cmd notification allow_listener $notif")
            }
            val (fgCode, _) = execShell("am start-foreground-service -n $guardSvc")
            if (fgCode != 0) {
                execShell("am startservice -n $guardSvc")
            }
            if (a11y.isNotBlank()) {
                ensureAccessibilityServiceEnabled(a11y, forceRebind = true)
            }
        } else {
            // Process is alive: verify Accessibility was not silently stripped from Settings.Secure
            if (a11y.isNotBlank()) {
                ensureAccessibilityServiceEnabled(a11y, forceRebind = false)
            }
        }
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
            execShell("settings put secure enabled_accessibility_services '${(withoutSelf + a11yComponent).joinToString(":")}'")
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
                            if (outBuilder.length < 4096) {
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
            readerThread.join(500L)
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
}
