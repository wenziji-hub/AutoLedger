package com.moneyremember.engine

import com.moneyremember.engine.guard.GuardLinkState
import com.moneyremember.engine.guard.GuardStatusDebouncer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class GuardStatusDebouncerTest {

    private val oldProcess = 10 * 60_000L

    @Test
    fun `a brief rebind gap never shows 未开启 and recovers to 运行中 immediately`() {
        val d = GuardStatusDebouncer()
        assertEquals(GuardLinkState.RUNNING, d.update(granted = true, alive = true, nowMillis = 0L, processAgeMillis = oldProcess, healing = false))
        // disallow/allow or remove/re-add cycle: setting briefly says "not granted" and the service unbinds
        assertEquals(GuardLinkState.RECOVERING, d.update(false, false, 1_000L, oldProcess, false))
        assertEquals(GuardLinkState.RECOVERING, d.update(false, false, 3_900L, oldProcess, false))
        // Re-granted and bound again within the confirm window -> straight back to RUNNING, OFF never shown
        assertEquals(GuardLinkState.RUNNING, d.update(true, true, 4_200L, oldProcess, false))
    }

    @Test
    fun `really switched off is shown as 未开启 after the confirm window`() {
        val d = GuardStatusDebouncer()
        assertEquals(GuardLinkState.RECOVERING, d.update(false, false, 0L, oldProcess, false))
        assertEquals(GuardLinkState.RECOVERING, d.update(false, false, 3_999L, oldProcess, false))
        assertEquals(GuardLinkState.OFF, d.update(false, false, 4_000L, oldProcess, false))
        assertEquals(GuardLinkState.OFF, d.update(false, false, 60_000L, oldProcess, false))
    }

    @Test
    fun `self-heal in progress keeps 恢复中 instead of 未开启`() {
        val d = GuardStatusDebouncer()
        assertEquals(GuardLinkState.RECOVERING, d.update(false, false, 0L, oldProcess, healing = true))
        assertEquals(GuardLinkState.RECOVERING, d.update(false, false, 30_000L, oldProcess, healing = true))
        // Heal finished but the setting is still missing -> the 4s window has long expired, so OFF now
        assertEquals(GuardLinkState.OFF, d.update(false, false, 31_000L, oldProcess, healing = false))
    }

    @Test
    fun `granted but unbound becomes 已断开 only after cold start grace and 15s`() {
        val d = GuardStatusDebouncer()
        // Fresh process: flags start false while the system is still binding us
        assertEquals(GuardLinkState.RECOVERING, d.update(true, false, 0L, processAgeMillis = 1_000L, healing = false))
        assertEquals(GuardLinkState.RECOVERING, d.update(true, false, 16_000L, processAgeMillis = 17_000L, healing = false))
        // Process is old enough and the service has been unbound for >= 15s -> real zombie
        assertEquals(GuardLinkState.DISCONNECTED, d.update(true, false, 20_000L, processAgeMillis = 21_000L, healing = false))
        assertEquals(GuardLinkState.RUNNING, d.update(true, true, 21_000L, processAgeMillis = 22_000L, healing = false))
    }

    @Test
    fun `health flag treats 恢复中 as protected and 已断开 or 未开启 as not`() {
        assertEquals(true, GuardLinkState.RUNNING.isHealthy)
        assertEquals(true, GuardLinkState.RECOVERING.isHealthy)
        assertEquals(false, GuardLinkState.DISCONNECTED.isHealthy)
        assertEquals(false, GuardLinkState.OFF.isHealthy)
    }
}
