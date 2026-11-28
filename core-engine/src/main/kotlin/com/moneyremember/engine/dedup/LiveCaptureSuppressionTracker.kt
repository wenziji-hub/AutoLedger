package com.moneyremember.engine.dedup

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.TransactionType
import kotlin.math.abs

/**
 * Short-lived suppression tracker for live captures explicitly undone via FloatingConfirmOverlay's
 * 「撤销误记」 action.
 *
 * Prevents trailing multi-platform cascades (e.g., Bank Push, Bank SMS, UnionPay, WeChat Push)
 * arriving 1-180s after the user tapped 「撤销误记」 from re-inserting the exact transaction the user
 * just dismissed, while still allowing a genuine new payment from the same channel > 6s later
 * and never blocking manual entries or official bill imports.
 */
class LiveCaptureSuppressionTracker {

    private data class UndoneCapture(
        val amountCents: Long,
        val type: TransactionType,
        val platform: PaymentPlatform,
        val cardTail: String?,
        val balanceAfterCents: Long?,
        val tradeNo: String?,
        val originChannels: Set<String>,
        val occurredAtMillis: Long,
        val undoneAtMillis: Long
    )

    private val entries = mutableListOf<UndoneCapture>()

    @Synchronized
    fun recordUndone(
        amountCents: Long,
        type: TransactionType,
        platform: PaymentPlatform,
        cardTail: String? = null,
        balanceAfterCents: Long? = null,
        tradeNo: String? = null,
        originChannels: Set<String> = emptySet(),
        occurredAtMillis: Long,
        undoneAtMillis: Long = System.currentTimeMillis()
    ) {
        if (amountCents <= 0L) return
        prune(undoneAtMillis)
        entries.add(
            UndoneCapture(
                amountCents = amountCents,
                type = type,
                platform = platform,
                cardTail = cardTail?.trim()?.takeIf { it.isNotEmpty() },
                balanceAfterCents = balanceAfterCents,
                tradeNo = tradeNo?.trim()?.takeIf { it.isNotEmpty() },
                originChannels = originChannels.map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
                occurredAtMillis = occurredAtMillis,
                undoneAtMillis = undoneAtMillis
            )
        )
        while (entries.size > MAX_ENTRIES) {
            entries.removeAt(0)
        }
    }

    @Synchronized
    fun shouldSuppress(candidate: ParsedTransaction, nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (candidate.captureSource == CaptureSource.MANUAL || candidate.captureSource == CaptureSource.BILL_IMPORT) {
            return false
        }
        prune(nowMillis)
        val candTradeNo = candidate.tradeNo?.trim()?.takeIf { it.isNotEmpty() }
        val candTail = candidate.cardTail?.trim()?.takeIf { it.isNotEmpty() }
        val candChannel = candidate.originChannel.trim()

        return entries.any { entry ->
            if (entry.amountCents != candidate.amountCents) return@any false
            if (!areDirectionsCompatible(entry.type, candidate.type)) return@any false

            // Distinct explicit tradeNo / cardTail / balance on same card proves it's a different tx
            if (entry.tradeNo != null && candTradeNo != null && entry.tradeNo != candTradeNo) return@any false
            if (entry.cardTail != null && candTail != null && entry.cardTail != candTail) return@any false
            if (entry.balanceAfterCents != null &&
                candidate.balanceAfterCents != null &&
                entry.balanceAfterCents != candidate.balanceAfterCents &&
                (entry.cardTail == null || candTail == null || entry.cardTail == candTail)
            ) {
                return@any false
            }

            // Exact tradeNo or exact (cardTail, balanceAfterCents) always suppresses within TTL
            if (entry.tradeNo != null && candTradeNo != null && entry.tradeNo == candTradeNo) {
                return@any true
            }
            if (entry.balanceAfterCents != null &&
                candidate.balanceAfterCents != null &&
                entry.balanceAfterCents == candidate.balanceAfterCents &&
                entry.cardTail != null &&
                entry.cardTail == candTail
            ) {
                return@any true
            }

            // Explicit WeChat <-> Alipay wallet conflict (unless WeChat service_notice bank alert)
            val isWeChatBankNotice = candChannel.endsWith(":service_notice") ||
                entry.originChannels.any { it.endsWith(":service_notice") }
            if (setOf(entry.platform, candidate.platform) == setOf(PaymentPlatform.WECHAT, PaymentPlatform.ALIPAY) &&
                !isWeChatBankNotice
            ) {
                return@any false
            }

            val timeDelta = abs(candidate.occurredAtMillis - entry.occurredAtMillis)
            if (timeDelta > SUPPRESSION_WINDOW_MS) return@any false

            // If the exact same originChannel fires again > 6s later, treat as a genuine new transaction
            if (candChannel.isNotEmpty() && candChannel in entry.originChannels &&
                timeDelta > TransactionDeduplicator.SAME_CHANNEL_RESEND_WINDOW_MILLIS
            ) {
                return@any false
            }

            true
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    private fun prune(nowMillis: Long) {
        entries.removeAll { nowMillis - it.undoneAtMillis > SUPPRESSION_WINDOW_MS }
    }

    companion object {
        const val SUPPRESSION_WINDOW_MS = 180_000L
        private const val MAX_ENTRIES = 32

        private fun areDirectionsCompatible(a: TransactionType, b: TransactionType): Boolean {
            if (a == b) return true
            val pair = setOf(a, b)
            return pair == setOf(TransactionType.INCOME, TransactionType.REFUND) ||
                TransactionType.TRANSFER in pair
        }
    }
}
