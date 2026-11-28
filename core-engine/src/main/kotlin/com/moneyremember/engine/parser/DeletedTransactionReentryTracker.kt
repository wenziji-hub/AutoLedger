package com.moneyremember.engine.parser

import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.TransactionType
import kotlin.math.abs

data class DeletedBillFingerprint(
    val amountCents: Long,
    val type: TransactionType,
    val merchant: String,
    val occurredAtMillis: Long,
    val deletedAtMillis: Long
)

/**
 * Tracks bills explicitly deleted by the user so that re-opening the corresponding WeChat
 * transfer / bill detail screen immediately allows re-recording it (even if the transfer
 * occurred > 12h ago or is still pending acceptance on `RemittanceDetailUI`).
 *
 * Serializable to compact lines for lightweight SharedPreferences persistence across app restarts.
 */
class DeletedTransactionReentryTracker {

    private val entries = mutableListOf<DeletedBillFingerprint>()

    @Synchronized
    fun recordDeleted(
        amountCents: Long,
        type: TransactionType,
        merchant: String,
        occurredAtMillis: Long,
        deletedAtMillis: Long
    ) {
        if (amountCents <= 0L) return
        prune(deletedAtMillis)
        entries.add(
            DeletedBillFingerprint(
                amountCents = amountCents,
                type = type,
                merchant = merchant.trim(),
                occurredAtMillis = occurredAtMillis,
                deletedAtMillis = deletedAtMillis
            )
        )
        while (entries.size > MAX_ENTRIES) {
            entries.removeAt(0)
        }
    }

    @Synchronized
    fun isEmpty(nowMillis: Long): Boolean {
        prune(nowMillis)
        return entries.isEmpty()
    }

    @Synchronized
    fun matches(candidate: ParsedTransaction, nowMillis: Long): Boolean {
        prune(nowMillis)
        return findMatchIndex(candidate) >= 0
    }

    @Synchronized
    fun consumeMatch(candidate: ParsedTransaction, nowMillis: Long): Boolean {
        prune(nowMillis)
        val idx = findMatchIndex(candidate)
        if (idx < 0) return false
        entries.removeAt(idx)
        return true
    }

    @Synchronized
    fun serialize(nowMillis: Long): String {
        prune(nowMillis)
        return entries.joinToString("\n") { e ->
            val safeMerchant = e.merchant.replace('\t', ' ').replace('\n', ' ')
            "${e.amountCents}\t${e.type.name}\t${e.occurredAtMillis}\t${e.deletedAtMillis}\t$safeMerchant"
        }
    }

    @Synchronized
    fun restore(raw: String?, nowMillis: Long) {
        entries.clear()
        if (raw.isNullOrBlank()) return
        for (line in raw.lineSequence()) {
            val parts = line.split('\t')
            if (parts.size < 4) continue
            val amount = parts[0].toLongOrNull() ?: continue
            val type = runCatching { TransactionType.valueOf(parts[1]) }.getOrNull() ?: continue
            val occurredAt = parts[2].toLongOrNull() ?: continue
            val deletedAt = parts[3].toLongOrNull() ?: continue
            val merchant = parts.getOrNull(4).orEmpty().trim()
            if (amount > 0L && (nowMillis - deletedAt) <= REENTRY_TTL_MS) {
                entries.add(DeletedBillFingerprint(amount, type, merchant, occurredAt, deletedAt))
            }
        }
        while (entries.size > MAX_ENTRIES) {
            entries.removeAt(0)
        }
    }

    private fun findMatchIndex(candidate: ParsedTransaction): Int {
        return entries.indexOfLast { e ->
            if (e.amountCents != candidate.amountCents) return@indexOfLast false
            if (!areTypesCompatible(e.type, candidate.type)) return@indexOfLast false
            val timeClose = abs(e.occurredAtMillis - candidate.occurredAtMillis) <= 15 * 60 * 1000L
            val merchantCompatible = isMerchantCompatible(e.merchant, candidate.merchant)
            timeClose || merchantCompatible
        }
    }

    private fun prune(nowMillis: Long) {
        entries.removeAll { nowMillis - it.deletedAtMillis > REENTRY_TTL_MS }
    }

    companion object {
        const val REENTRY_TTL_MS = 24 * 60 * 60 * 1000L
        private const val MAX_ENTRIES = 40

        private val genericNames = setOf(
            "", "微信转账", "微信支付", "微信收款", "微信转账收款", "微信转账退还",
            "微信好友转账", "微信红包", "微信退款", "对方", "朋友"
        )

        private fun areTypesCompatible(a: TransactionType, b: TransactionType): Boolean {
            if (a == b) return true
            return setOf(a, b) == setOf(TransactionType.INCOME, TransactionType.REFUND)
        }

        private fun isMerchantCompatible(a: String, b: String): Boolean {
            val ca = a.trim()
            val cb = b.trim()
            if (ca in genericNames || cb in genericNames) return true
            return ca.equals(cb, ignoreCase = true) ||
                ca.contains(cb, ignoreCase = true) ||
                cb.contains(ca, ignoreCase = true)
        }
    }
}
