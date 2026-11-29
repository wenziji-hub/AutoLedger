package com.moneyremember.engine.ledger

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.TransactionType

/**
 * The two sides of an own-account money movement (提现 / 充值), e.g. 微信零钱 -> 建设银行储蓄卡(1234).
 * A blank side is unknown: only the known side's balance moves, and the record still stays out of income/expense.
 */
data class TransferLegs(val from: String = "", val to: String = "") {
    val isEmpty: Boolean
        get() = from.isBlank() && to.isBlank()

    companion object {
        /** What one capture tells us about the sides: an INCOME push names the destination, an EXPENSE the source. */
        fun of(type: TransactionType, accountName: String, transferFrom: String?, transferTo: String?): TransferLegs =
            when (type) {
                TransactionType.TRANSFER -> TransferLegs(transferFrom.orEmpty().trim(), transferTo.orEmpty().trim())
                TransactionType.INCOME, TransactionType.REFUND -> TransferLegs(to = accountName.trim())
                TransactionType.EXPENSE -> TransferLegs(from = accountName.trim())
            }

        fun of(tx: ParsedTransaction): TransferLegs =
            of(tx.type, tx.accountHint, tx.transferFromAccount, tx.transferToAccount)

        /**
         * Two captures of the SAME movement (bank SMS + bank app push + wallet page) each know part of it.
         * The first known name for a side wins; a side that would equal the other side is dropped as contradictory.
         */
        fun merge(existing: TransferLegs, incoming: TransferLegs): TransferLegs {
            val from = existing.from.ifBlank { incoming.from }
            val to = existing.to.ifBlank { incoming.to }
            return if (from.isNotBlank() && from == to) TransferLegs(from = "", to = to) else TransferLegs(from, to)
        }
    }
}

/**
 * Which accounts a transaction moves and by how much (signed cents).
 * EXPENSE takes from its account, INCOME/REFUND add to it, and a TRANSFER moves money between its legs only.
 * A TRANSFER without known legs (legacy rows, credit-card repayments) moves nothing, exactly as before.
 */
object BalanceEffects {
    fun deltas(type: TransactionType, amountCents: Long, accountName: String, legs: TransferLegs): Map<String, Long> {
        val account = accountName.trim()
        return when (type) {
            TransactionType.EXPENSE -> if (account.isEmpty()) emptyMap() else mapOf(account to -amountCents)
            TransactionType.INCOME, TransactionType.REFUND -> if (account.isEmpty()) emptyMap() else mapOf(account to amountCents)
            TransactionType.TRANSFER -> {
                val out = LinkedHashMap<String, Long>()
                if (legs.from.isNotBlank()) out[legs.from] = (out[legs.from] ?: 0L) - amountCents
                if (legs.to.isNotBlank()) out[legs.to] = (out[legs.to] ?: 0L) + amountCents
                out.filterValues { it != 0L }
            }
        }
    }
}

/**
 * "Only the newest information may move a balance" (只按最新消息加减余额).
 *
 * Every account remembers [asOf]: the time of the last authoritative absolute balance (a balance page, a bank SMS
 * "余额…", the newest 零钱明细 row). A transaction that happened before that moment is already inside that balance,
 * so adding it again would double count; a transaction seen long after it happened (opening an old 退还 / 收款
 * detail page, importing a bill, scrolling 零钱明细) is history, not news, and must not move today's balance either.
 */
object BalanceFreshness {
    /** A capture this long after the transaction happened is treated as a historical view. */
    const val LIVE_WINDOW_MILLIS = 30 * 60_000L

    /** Whether this capture may move balances at all (fixed for the life of the record). */
    fun isLiveCapture(source: CaptureSource, occurredAtMillis: Long, capturedAtMillis: Long): Boolean = when (source) {
        CaptureSource.BILL_IMPORT -> false
        CaptureSource.MANUAL -> true
        else -> capturedAtMillis - occurredAtMillis <= LIVE_WINDOW_MILLIS
    }

    /** A live transaction moves one account only if it happened after that account's last absolute balance. */
    fun legApplies(occurredAtMillis: Long, accountAsOfMillis: Long): Boolean = occurredAtMillis > accountAsOfMillis

    /** An absolute balance observed at [snapshotAtMillis] replaces the stored one only if it is not older. */
    fun acceptsSnapshot(snapshotAtMillis: Long, accountAsOfMillis: Long): Boolean = snapshotAtMillis >= accountAsOfMillis
}
