package com.moneyremember.engine.dedup

/** Outcome of re-opening a WeChat transfer / bill detail page long after the transaction happened. */
enum class HistoricalReentryVerdict(val allowed: Boolean, val skipReason: String) {
    /** The user deleted this bill a moment ago and reopened its page to record it again. */
    DELETED_REENTRY(true, ""),

    /** Within the back-fill window and SQLite has no matching bill: it was missed live, record it now. */
    MISSING_BACKFILL(true, ""),
    ALREADY_RECORDED(false, "历史详情页 · 数据库已有同笔记录，跳过重复补录"),
    OUT_OF_WINDOW(false, "历史详情页 · 交易时间超出 7 天补录窗口，跳过"),
    FUTURE_TIMESTAMP(false, "历史详情页 · 交易时间晚于当前时间，疑似识别错误，跳过")
}

/**
 * Whether a detail page older than the parser's 30-minute live cutoff may still be recorded.
 *
 * The stateless parser drops old detail pages so browsing history never duplicates bills; the capture layer then
 * re-parses with history allowed and asks this policy. The back-fill window used to be 12 h, which silently dropped
 * e.g. a transfer refund opened 41 h later. Duplicates stay impossible because back-fill requires that SQLite has
 * no matching bill, and back-filled rows never move today's balances (BalanceFreshness treats them as history).
 */
object HistoricalReentryPolicy {
    const val BACKFILL_WINDOW_MILLIS = 7L * 24 * 60 * 60 * 1000
    const val CLOCK_SKEW_TOLERANCE_MILLIS = 60_000L

    /** [isAlreadyRecorded] is only evaluated (a DB query) when the page is inside the window and not a deleted bill. */
    inline fun decide(
        deletedByUser: Boolean,
        occurredAtMillis: Long,
        nowMillis: Long,
        isAlreadyRecorded: () -> Boolean
    ): HistoricalReentryVerdict {
        if (deletedByUser) return HistoricalReentryVerdict.DELETED_REENTRY
        val ageMillis = nowMillis - occurredAtMillis
        if (ageMillis < -CLOCK_SKEW_TOLERANCE_MILLIS) return HistoricalReentryVerdict.FUTURE_TIMESTAMP
        if (ageMillis > BACKFILL_WINDOW_MILLIS) return HistoricalReentryVerdict.OUT_OF_WINDOW
        return if (isAlreadyRecorded()) {
            HistoricalReentryVerdict.ALREADY_RECORDED
        } else {
            HistoricalReentryVerdict.MISSING_BACKFILL
        }
    }
}
