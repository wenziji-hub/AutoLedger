package com.moneyremember.engine.guard

/**
 * Pure-Kotlin Accessibility self-healing state machine (ported from dsh-Go's KeeperPlan pattern).
 *
 * When WRITE_SECURE_SETTINGS is granted (e.g. one-time ADB or Shizuku grant that persists across reboots),
 * decides whether to:
 *  - [Step.ADD]: put our AccessibilityService back into ENABLED_ACCESSIBILITY_SERVICES when removed.
 *  - [Step.REBIND]: remove -> wait 1s -> re-add when listed but unbound ("zombie") for >= [UNBOUND_MS].
 *  - [Step.NONE]: do nothing (disabled, already connected, waiting grace period, or in exponential backoff).
 *
 * Edits touch ONLY our own component entry and preserve every other AccessibilityService verbatim.
 */
class AccessibilityKeeperPlan(
    private val pkg: String,
    private val cls: String
) {
    enum class Step { NONE, ADD, REBIND }

    private val me = "$pkg/$cls"
    private var unboundSince: Long = NEVER
    private var heldSince: Long = NEVER
    private var writes: Int = 0
    private var nextAt: Long = 0L

    /**
     * @param boundBySystem AccessibilityManager already lists our service as bound (our in-process flag may lag)
     * @param processAgeMillis age of this process; a fresh process must not REBIND while the system is still binding
     */
    fun next(
        enabled: Boolean,
        granted: Boolean,
        currentList: String?,
        connected: Boolean,
        nowMillis: Long,
        boundBySystem: Boolean = false,
        processAgeMillis: Long = Long.MAX_VALUE
    ): Step {
        if (!enabled) {
            unboundSince = NEVER
            heldSince = NEVER
            writes = 0
            nextAt = 0L
            return Step.NONE
        }
        if (connected || boundBySystem) {
            unboundSince = NEVER
            if (heldSince == NEVER) heldSince = nowMillis
            if (nowMillis - heldSince >= STABLE_MS) {
                writes = 0
                nextAt = 0L
            }
            return Step.NONE
        }
        heldSince = NEVER
        if (!granted) {
            unboundSince = NEVER
            return Step.NONE
        }
        val step = if (!isListed(currentList)) {
            Step.ADD
        } else {
            // Removing a still-binding service is exactly what made the 防漏 badge flap 未开启 -> 运行中 after a cold start
            if (processAgeMillis < COLD_START_GRACE_MS) {
                unboundSince = NEVER
                return Step.NONE
            }
            if (unboundSince == NEVER) unboundSince = nowMillis
            if (nowMillis - unboundSince < UNBOUND_MS) return Step.NONE
            Step.REBIND
        }
        if (nowMillis < nextAt) return Step.NONE
        writes = (writes + 1).coerceAtMost(8)
        nextAt = nowMillis + backoffMillis(writes)
        unboundSince = NEVER
        return step
    }

    fun isListed(currentList: String?): Boolean =
        currentList.orEmpty().split(':').any(::isOurs)

    fun withMe(currentList: String?): String = when {
        isListed(currentList) -> currentList.orEmpty()
        currentList.isNullOrBlank() -> me
        else -> "$currentList:$me"
    }

    fun withoutMe(currentList: String?): String =
        currentList.orEmpty()
            .split(':')
            .filter { it.isNotBlank() && !isOurs(it) }
            .joinToString(":")

    private fun isOurs(entry: String): Boolean {
        val trimmed = entry.trim()
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || trimmed.substring(0, slash) != pkg) return false
        val serviceName = trimmed.substring(slash + 1)
        return serviceName.equals(cls, ignoreCase = true) ||
            (serviceName.startsWith('.') && (pkg + serviceName).equals(cls, ignoreCase = true))
    }

    companion object {
        private const val NEVER = Long.MIN_VALUE

        /** Listed in settings but unbound for this long -> system stopped trying to bind; do REBIND. */
        const val UNBOUND_MS = 30_000L

        /** A freshly started process never REBINDs during this window (the system may still be binding us). */
        const val COLD_START_GRACE_MS = 20_000L

        /** Connected continuously for this long -> reset exponential backoff counter. */
        const val STABLE_MS = 60_000L

        /** Pause between remove and re-add during REBIND so AccessibilityManagerService sees both transitions. */
        const val REBIND_GAP_MS = 1_000L

        private const val FIRST_WAIT_MS = 5_000L
        private const val MAX_WAIT_MS = 10 * 60_000L

        fun backoffMillis(attempt: Int): Long =
            minOf(FIRST_WAIT_MS shl (attempt - 1).coerceIn(0, 7), MAX_WAIT_MS)
    }
}
