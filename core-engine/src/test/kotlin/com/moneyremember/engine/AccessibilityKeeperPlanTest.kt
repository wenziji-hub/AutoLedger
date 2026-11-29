package com.moneyremember.engine

import com.moneyremember.engine.guard.AccessibilityKeeperPlan
import com.moneyremember.engine.guard.ShizukuServiceDumpParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AccessibilityKeeperPlanTest {

    private val pkg = "com.moneyremember.autoledger"
    private val cls = "com.moneyremember.autoledger.capture.AutoLedgerAccessibilityService"

    @Test
    fun `adds service when removed and preserves other accessibility services`() {
        val plan = AccessibilityKeeperPlan(pkg, cls)
        val other = "com.example.other/com.example.other.MyService"

        val step = plan.next(
            enabled = true,
            granted = true,
            currentList = other,
            connected = false,
            nowMillis = 1_000L
        )
        assertEquals(AccessibilityKeeperPlan.Step.ADD, step)
        assertEquals("$other:$pkg/$cls", plan.withMe(other))
        assertEquals(other, plan.withoutMe("$other:$pkg/.capture.AutoLedgerAccessibilityService"))
    }

    @Test
    fun `waits grace period before rebinding zombie service and backs off exponentially`() {
        val plan = AccessibilityKeeperPlan(pkg, cls)
        val listedShort = "$pkg/.capture.AutoLedgerAccessibilityService"
        assertTrue(plan.isListed(listedShort))
        assertFalse(plan.isListed("com.other.pkg/.Service"))

        // First seen listed-but-unbound at t=10_000 -> wait UNBOUND_MS (30s)
        assertEquals(
            AccessibilityKeeperPlan.Step.NONE,
            plan.next(true, true, listedShort, connected = false, nowMillis = 10_000L)
        )
        // Still within 30s grace window
        assertEquals(
            AccessibilityKeeperPlan.Step.NONE,
            plan.next(true, true, listedShort, connected = false, nowMillis = 39_500L)
        )
        // After 30s -> REBIND, backoff becomes 5s (nextAt = 45_000)
        assertEquals(
            AccessibilityKeeperPlan.Step.REBIND,
            plan.next(true, true, listedShort, connected = false, nowMillis = 40_000L)
        )
        // Even if removed immediately during backoff window -> NONE
        assertEquals(
            AccessibilityKeeperPlan.Step.NONE,
            plan.next(true, true, "", connected = false, nowMillis = 43_000L)
        )
        // After 5s backoff expires -> ADD, next backoff is 10s (nextAt = 55_000)
        assertEquals(
            AccessibilityKeeperPlan.Step.ADD,
            plan.next(true, true, "", connected = false, nowMillis = 45_000L)
        )
        assertEquals(
            AccessibilityKeeperPlan.Step.NONE,
            plan.next(true, true, "", connected = false, nowMillis = 54_999L)
        )
        assertEquals(
            AccessibilityKeeperPlan.Step.ADD,
            plan.next(true, true, "", connected = false, nowMillis = 55_000L)
        )
    }

    @Test
    fun `never rebinds a service the system already bound or while a fresh process is still binding`() {
        val plan = AccessibilityKeeperPlan(pkg, cls)
        val listed = "$pkg/$cls"
        // System lists us as bound although our in-process flag is still false -> no REBIND even after 60s
        assertEquals(AccessibilityKeeperPlan.Step.NONE, plan.next(true, true, listed, false, 0L, boundBySystem = true))
        assertEquals(AccessibilityKeeperPlan.Step.NONE, plan.next(true, true, listed, false, 60_000L, boundBySystem = true))

        // Fresh process (age < 20s): listed-but-unbound never starts the REBIND timer
        val fresh = AccessibilityKeeperPlan(pkg, cls)
        assertEquals(AccessibilityKeeperPlan.Step.NONE, fresh.next(true, true, listed, false, 1_000L, processAgeMillis = 1_000L))
        assertEquals(AccessibilityKeeperPlan.Step.NONE, fresh.next(true, true, listed, false, 19_000L, processAgeMillis = 19_000L))
        // Timer only starts once the process is 20s old, then still needs the full 30s
        assertEquals(AccessibilityKeeperPlan.Step.NONE, fresh.next(true, true, listed, false, 20_000L, processAgeMillis = 20_000L))
        assertEquals(AccessibilityKeeperPlan.Step.NONE, fresh.next(true, true, listed, false, 49_999L, processAgeMillis = 49_999L))
        assertEquals(AccessibilityKeeperPlan.Step.REBIND, fresh.next(true, true, listed, false, 50_000L, processAgeMillis = 50_000L))
        // A force-stop that removed us from the setting is still re-added immediately, even in a fresh process
        val afterForceStop = AccessibilityKeeperPlan(pkg, cls)
        assertEquals(AccessibilityKeeperPlan.Step.ADD, afterForceStop.next(true, true, "", false, 500L, processAgeMillis = 500L))
    }

    @Test
    fun `resets backoff after continuous stable connection`() {
        val plan = AccessibilityKeeperPlan(pkg, cls)
        // Trigger 2 attempts so backoff grows to 10s
        assertEquals(AccessibilityKeeperPlan.Step.ADD, plan.next(true, true, "", false, 1_000L))
        assertEquals(AccessibilityKeeperPlan.Step.ADD, plan.next(true, true, "", false, 6_000L))

        // Connected for 60 seconds
        assertEquals(AccessibilityKeeperPlan.Step.NONE, plan.next(true, true, "$pkg/$cls", true, 10_000L))
        assertEquals(AccessibilityKeeperPlan.Step.NONE, plan.next(true, true, "$pkg/$cls", true, 70_000L))

        // Next drop triggers immediately with reset 5s backoff
        assertEquals(AccessibilityKeeperPlan.Step.ADD, plan.next(true, true, "", false, 71_000L))
        assertEquals(AccessibilityKeeperPlan.Step.NONE, plan.next(true, true, "", false, 75_000L))
        assertEquals(AccessibilityKeeperPlan.Step.ADD, plan.next(true, true, "", false, 76_000L))
    }

    @Test
    fun `ShizukuServiceDumpParser distinguishes bound, zombie-missing, and unreadable dumpsys output`() {
        val activeDump = """
            ACTIVITY MANAGER SERVICES (dumpsys activity services)
              User 0 active services:
              * ServiceRecord{a1b2c3 u0 com.moneyremember.autoledger/.capture.CaptureGuardService}
                app=ProcessRecord{1111 29618:com.moneyremember.autoledger/u0a350}
                isForeground=true
              * ServiceRecord{d4e5f6 u0 com.moneyremember.autoledger/.capture.PaymentNotificationListenerService}
                app=ProcessRecord{1111 29618:com.moneyremember.autoledger/u0a350}
                Bindings:
                * IntentBindRecord{999}:
                  hasBound=true
                  * Client AppBindRecord{888}:
                    * ConnectionRecord{777 u0 CR FGS com.moneyremember.autoledger/.capture.PaymentNotificationListenerService}
        """.trimIndent()

        assertEquals(true, ShizukuServiceDumpParser.isServiceActivelyBound(activeDump, "PaymentNotificationListenerService"))
        assertEquals(false, ShizukuServiceDumpParser.isServiceActivelyBound(activeDump, "AutoLedgerAccessibilityService"))

        val nothingDump = "ACTIVITY MANAGER SERVICES (dumpsys activity services)\n  (nothing)\n"
        assertEquals(false, ShizukuServiceDumpParser.isServiceActivelyBound(nothingDump, "PaymentNotificationListenerService"))

        val emptyDump = ""
        assertNull(ShizukuServiceDumpParser.isServiceActivelyBound(emptyDump, "PaymentNotificationListenerService"))
    }
}
