package com.moneyremember.engine.guard

/** What the 防漏 page shows for one service (无障碍 / 通知使用权). */
enum class GuardLinkState(val label: String) {
    RUNNING("运行中"),
    RECOVERING("恢复中"),
    DISCONNECTED("已断开"),
    OFF("未开启");

    /** RUNNING or RECOVERING: protection is (about to be) active, so no red alarm and no "去开启" button. */
    val isHealthy: Boolean
        get() = this == RUNNING || this == RECOVERING
}

/**
 * Turns noisy raw samples into a stable status for one service.
 *
 * Raw inputs flap for reasons that are not the user's fault: a fresh process starts with every "connected" flag
 * false, the system rebinds a listener in a few hundred milliseconds, and a self-heal write briefly removes and
 * re-adds our entry in the secure setting. Showing those instants as 未开启 made the badge jump 未开启 -> 运行中 by
 * itself. Rules:
 * - Improvements are shown immediately (alive -> [GuardLinkState.RUNNING]).
 * - [GuardLinkState.OFF] only after the system setting has said "not granted" for [offConfirmMillis]
 *   with no self-heal running.
 * - [GuardLinkState.DISCONNECTED] only after "granted but not bound" lasted [lostConfirmMillis] and the process
 *   is older than [coldStartGraceMillis] (binding after a cold start can legitimately take a while on HyperOS).
 * - Everything in between is [GuardLinkState.RECOVERING].
 */
class GuardStatusDebouncer(
    private val offConfirmMillis: Long = OFF_CONFIRM_MILLIS,
    private val lostConfirmMillis: Long = LOST_CONFIRM_MILLIS,
    private val coldStartGraceMillis: Long = COLD_START_GRACE_MILLIS
) {
    private var notGrantedSince = NEVER
    private var notAliveSince = NEVER

    var shown: GuardLinkState = GuardLinkState.RECOVERING
        private set

    /**
     * @param granted authoritative system permission (secure setting / NotificationManager), not an in-process flag
     * @param alive the service is currently bound (connected callback seen, or the system lists it as bound)
     * @param nowMillis monotonic clock (SystemClock.elapsedRealtime on Android)
     * @param processAgeMillis how long this process has been running
     * @param healing a self-heal write (re-adding our entry) is in progress or about to run
     */
    @Synchronized
    fun update(
        granted: Boolean,
        alive: Boolean,
        nowMillis: Long,
        processAgeMillis: Long,
        healing: Boolean
    ): GuardLinkState {
        if (alive) {
            notGrantedSince = NEVER
            notAliveSince = NEVER
            shown = GuardLinkState.RUNNING
            return shown
        }
        if (notAliveSince == NEVER) notAliveSince = nowMillis
        notGrantedSince = when {
            granted -> NEVER
            notGrantedSince == NEVER -> nowMillis
            else -> notGrantedSince
        }
        shown = when {
            !granted && !healing && nowMillis - notGrantedSince >= offConfirmMillis -> GuardLinkState.OFF
            granted && !healing && processAgeMillis >= coldStartGraceMillis &&
                nowMillis - notAliveSince >= lostConfirmMillis -> GuardLinkState.DISCONNECTED
            else -> GuardLinkState.RECOVERING
        }
        return shown
    }

    companion object {
        private const val NEVER = Long.MIN_VALUE
        const val OFF_CONFIRM_MILLIS = 4_000L
        const val LOST_CONFIRM_MILLIS = 15_000L
        const val COLD_START_GRACE_MILLIS = 20_000L
    }
}
