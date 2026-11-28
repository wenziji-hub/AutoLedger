package com.moneyremember.engine.dedup

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.DeduplicationDecision
import com.moneyremember.engine.model.ExistingRecordSnapshot
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.TransactionType
import kotlin.math.abs

object TransactionDeduplicator {

    const val LIVE_WINDOW_MILLIS = 90_000L
    const val BILL_RECONCILE_WINDOW_MILLIS = 300_000L

    private val genericMerchants = setOf(
        "微信支付", "微信收款", "微信支付(财付通)", "微信转账", "微信转账收款", "微信转账退还",
        "微信二维码收款", "微信收款码收款", "微信红包", "微信红包退款", "微信退款",
        "微信零钱收款", "微信零钱支出", "微信零钱变动", "微信好友转账",
        "支付宝", "支付宝付款", "支付宝支付", "支付宝收款", "支付宝快捷支付", "支付宝退款",
        "银联/云闪付", "云闪付", "美团支付", "京东支付",
        "动账提醒", "交易提醒", "消费提醒", "动账通知", "账户变动提醒",
        "储蓄卡动账提醒", "信用卡动账提醒", "账户动账提醒", "资金变动提醒", "银行动账提醒",
        "银行消费", "银行入账"
    )

    private val genericAccounts = setOf(
        "微信支付", "支付宝", "其他", "银行卡", "默认账户"
    )

    private val defaultWalletAccounts = setOf(
        "微信零钱", "微信支付", "支付宝", "支付宝余额"
    )

    fun evaluate(
        candidate: ParsedTransaction,
        existingRecords: List<ExistingRecordSnapshot>,
        windowMillis: Long = LIVE_WINDOW_MILLIS,
        isReconciliation: Boolean = false
    ): DeduplicationDecision {
        // 1. Exact tradeNo match takes absolute priority
        val candidateTradeNo = candidate.tradeNo?.trim()?.takeIf { it.isNotBlank() }
        if (candidateTradeNo != null) {
            val exactTradeMatch = existingRecords.firstOrNull {
                !it.tradeNo.isNullOrBlank() && it.tradeNo.trim() == candidateTradeNo
            }
            if (exactTradeMatch != null) {
                return buildMergeOrIgnore(exactTradeMatch, candidate, "交易单号完全一致($candidateTradeNo)")
            }
        }

        // 2. Time-window + exact-amount + compatible-channel matching
        val bestMatch = existingRecords
            .filter { existing -> isDuplicateCandidate(existing, candidate, windowMillis, isReconciliation) }
            .minByOrNull { abs(it.occurredAtMillis - candidate.occurredAtMillis) }

        if (bestMatch != null) {
            val deltaSec = abs(bestMatch.occurredAtMillis - candidate.occurredAtMillis) / 1000
            return buildMergeOrIgnore(
                bestMatch,
                candidate,
                "同金额同方向跨源命中(时间差${deltaSec}s)"
            )
        }

        return DeduplicationDecision.InsertNew(candidate)
    }

    private fun isDuplicateCandidate(
        existing: ExistingRecordSnapshot,
        candidate: ParsedTransaction,
        windowMillis: Long,
        isReconciliation: Boolean = false
    ): Boolean {
        // Exact integer cent equality
        if (existing.amountCents != candidate.amountCents) return false

        // Compatible transaction type (Bank SMS may report a WeChat/Alipay refund as INCOME)
        if (!areTypesCompatible(existing.type, candidate.type)) return false

        // Both have distinct explicit trade numbers => definitely two separate orders
        if (!existing.tradeNo.isNullOrBlank() &&
            !candidate.tradeNo.isNullOrBlank() &&
            existing.tradeNo.trim() != candidate.tradeNo.trim()
        ) {
            return false
        }

        // Both have explicit post-transaction balances on the same platform/account that disagree =>
        // definitely two distinct transactions (e.g., two ¥10.00 rows in the same minute of 「零钱明细」)!
        if (existing.balanceAfterCents != null &&
            candidate.balanceAfterCents != null &&
            existing.balanceAfterCents != candidate.balanceAfterCents &&
            existing.platform == candidate.platform &&
            (existing.cardTail.isNullOrBlank() || candidate.cardTail.isNullOrBlank() || existing.cardTail == candidate.cardTail)
        ) {
            return false
        }

        val timeDelta = abs(existing.occurredAtMillis - candidate.occurredAtMillis)
        if (timeDelta > windowMillis) return false

        // Reconciliation pass (e.g., WeChat 「零钱明细」 minute-precision rows reconciling against
        // live second-precision Accessibility captures whose delta can be 26-59s, or re-scanning the same detail rows)
        if (isReconciliation &&
            arePlatformsCompatible(existing, candidate) &&
            isSameOrGenericMerchant(existing.merchant, candidate.merchant)
        ) {
            return true
        }

        // Same-platform screen sources (Accessibility <-> Accessibility, OCR <-> OCR, Accessibility <-> OCR):
        // Both observe the exact same screen within a couple seconds (or share exact embedded timestamp -> delta == 0s).
        // NEVER fall through to the 90s cross-source Bank-SMS window, otherwise two distinct same-amount
        // WeChat refunds/transfers 15-80s apart would be wrongly collapsed into one!
        val isScreenSource = candidate.captureSource == CaptureSource.ACCESSIBILITY ||
            candidate.captureSource == CaptureSource.OCR
        val existingHasScreenSource = CaptureSource.ACCESSIBILITY in existing.sources ||
            CaptureSource.OCR in existing.sources
        val involvesOcr = candidate.captureSource == CaptureSource.OCR || CaptureSource.OCR in existing.sources
        if (isScreenSource && existingHasScreenSource && existing.platform == candidate.platform) {
            return timeDelta <= 6_000L && isSameOrGenericMerchant(existing.merchant, candidate.merchant, allowOcrFuzzy = involvesOcr)
        }

        // Different sources firing for the same payment (e.g. WeChat Accessibility + Bank SMS)
        val isCrossSource = candidate.captureSource !in existing.sources
        if (isCrossSource) {
            if (!arePlatformsCompatible(existing, candidate)) return false
            val involvesBankOrBill = existing.platform == PaymentPlatform.BANK_CARD ||
                candidate.platform == PaymentPlatform.BANK_CARD ||
                CaptureSource.BANK_SMS in existing.sources ||
                candidate.captureSource == CaptureSource.BANK_SMS ||
                CaptureSource.BILL_IMPORT in existing.sources ||
                candidate.captureSource == CaptureSource.BILL_IMPORT
            if (involvesBankOrBill) {
                return true
            }
            // Same-platform Notification <-> Screen (e.g. WeChat push + WeChat screen): arrive within <= 12s
            return timeDelta <= 12_000L && isSameOrGenericMerchant(existing.merchant, candidate.merchant)
        }

        // Cross-platform Bank App Push / SMS-App Notification + WeChat / Alipay / UnionPay Notification:
        // Both arrive via CaptureSource.NOTIFICATION (different platforms: BANK_CARD <-> WECHAT/ALIPAY/etc.)!
        if (existing.platform != candidate.platform && arePlatformsCompatible(existing, candidate)) {
            return true
        }

        // Duplicate Bank notifications for the same card payment (e.g., Bank App push + SMS-App notification,
        // both BANK_CARD + NOTIFICATION with the same 4-digit card tail within windowMillis)
        if (existing.platform == PaymentPlatform.BANK_CARD &&
            candidate.platform == PaymentPlatform.BANK_CARD &&
            !existing.cardTail.isNullOrBlank() &&
            existing.cardTail == candidate.cardTail
        ) {
            return true
        }

        // Same source within tight 6s window & identical merchant & platform => likely duplicate resend
        if (timeDelta <= 6_000L &&
            existing.platform == candidate.platform &&
            isSameOrGenericMerchant(existing.merchant, candidate.merchant)
        ) {
            return true
        }

        return false
    }

    private fun areTypesCompatible(a: TransactionType, b: TransactionType): Boolean {
        if (a == b) return true
        val pair = setOf(a, b)
        return pair == setOf(TransactionType.REFUND, TransactionType.INCOME)
    }

    private fun arePlatformsCompatible(existing: ExistingRecordSnapshot, candidate: ParsedTransaction): Boolean {
        if (existing.platform == candidate.platform) return true

        // Bank card SMS/notification often matches a WeChat/Alipay/UnionPay/Meituan/JD payment
        val hasBankSide = existing.platform == PaymentPlatform.BANK_CARD ||
            candidate.platform == PaymentPlatform.BANK_CARD ||
            CaptureSource.BANK_SMS in existing.sources ||
            candidate.captureSource == CaptureSource.BANK_SMS

        if (hasBankSide) {
            // If both specify card tails and they disagree, they are different cards => not duplicates!
            if (!existing.cardTail.isNullOrBlank() &&
                !candidate.cardTail.isNullOrBlank() &&
                existing.cardTail != candidate.cardTail
            ) {
                return false
            }
            return true
        }

        return false
    }

    private fun isSameOrGenericMerchant(m1: String, m2: String, allowOcrFuzzy: Boolean = false): Boolean {
        if (m1.equals(m2, ignoreCase = true)) return true
        if (m1 in genericMerchants || m2 in genericMerchants) return true
        if (m1.contains(m2) || m2.contains(m1)) return true
        if (allowOcrFuzzy && com.moneyremember.engine.parser.WeChatPaymentEnricher.isLikelyOcrNameTypo(m1, m2)) {
            return true
        }
        return false
    }

    private fun buildMergeOrIgnore(
        existing: ExistingRecordSnapshot,
        candidate: ParsedTransaction,
        reason: String
    ): DeduplicationDecision {
        val mergedMerchant = chooseBetterMerchant(existing.merchant, candidate.merchant)
        val mergedAccount = chooseBetterAccount(existing.accountHint, candidate.accountHint)
        val mergedTradeNo = existing.tradeNo?.takeIf { it.isNotBlank() } ?: candidate.tradeNo?.takeIf { it.isNotBlank() }
        val mergedCardTail = existing.cardTail?.takeIf { it.isNotBlank() } ?: candidate.cardTail?.takeIf { it.isNotBlank() }
        val mergedBalance = existing.balanceAfterCents ?: candidate.balanceAfterCents
        val addsNewSource = candidate.captureSource !in existing.sources

        val hasEnrichment = mergedMerchant != existing.merchant ||
            mergedAccount != existing.accountHint ||
            mergedTradeNo != existing.tradeNo ||
            mergedCardTail != existing.cardTail ||
            mergedBalance != existing.balanceAfterCents ||
            addsNewSource

        return if (hasEnrichment) {
            DeduplicationDecision.MergeWithExisting(
                existingId = existing.id,
                mergedMerchant = mergedMerchant,
                mergedAccountHint = mergedAccount,
                mergedTradeNo = mergedTradeNo,
                mergedCardTail = mergedCardTail,
                mergedBalanceAfterCents = mergedBalance,
                addedSource = candidate.captureSource,
                reason = reason
            )
        } else {
            DeduplicationDecision.IgnoreDuplicate(existingId = existing.id, reason = reason)
        }
    }

    private fun isGenericMerchantName(name: String): Boolean {
        val trimmed = name.trim()
        return trimmed in genericMerchants ||
            trimmed.endsWith("消费") ||
            trimmed.endsWith("入账") ||
            trimmed.endsWith("提醒") ||
            trimmed.endsWith("通知") ||
            trimmed.endsWith("银行")
    }

    private fun chooseBetterMerchant(existing: String, incoming: String): String {
        val existingGeneric = isGenericMerchantName(existing)
        val incomingGeneric = isGenericMerchantName(incoming)
        return when {
            existingGeneric && !incomingGeneric -> incoming
            !existingGeneric && incomingGeneric -> existing
            incoming.length > existing.length && existingGeneric -> incoming
            else -> existing
        }
    }

    private fun chooseBetterAccount(existing: String, incoming: String): String {
        val existingHasCardTail = existing.contains(Regex("""\d{4}"""))
        val incomingHasCardTail = incoming.contains(Regex("""\d{4}"""))
        if (!existingHasCardTail && incomingHasCardTail) return incoming
        if (existingHasCardTail && !incomingHasCardTail) return existing

        val existingIsBank = existing.contains("银行") || existing.contains("储蓄卡") || existing.contains("信用卡") || existing.contains("借记卡")
        val incomingIsBank = incoming.contains("银行") || incoming.contains("储蓄卡") || incoming.contains("信用卡") || incoming.contains("借记卡")
        if (!existingIsBank && incomingIsBank && existing in defaultWalletAccounts) return incoming
        if (existingIsBank && !incomingIsBank && incoming in defaultWalletAccounts) return existing

        val existingGeneric = existing in genericAccounts
        val incomingGeneric = incoming in genericAccounts
        return when {
            existingGeneric && !incomingGeneric -> incoming
            else -> existing
        }
    }
}
