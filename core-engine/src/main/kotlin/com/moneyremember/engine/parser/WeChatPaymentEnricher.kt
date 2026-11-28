package com.moneyremember.engine.parser

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.CategoryRule
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.rules.AutoCategorizer
import kotlin.math.abs

/**
 * Pure-engine post-parse enrichment for WeChat payment result screens (both Accessibility & Kinda OCR).
 *
 * Responsibilities:
 * 1. Upgrade generic WeChat transfer placeholders (outgoing pending/accepted, incoming transfer receipt,
 *    and peer transfer refund) to the active chat peer name when available, while never contaminating
 *    QR collect or red packet screens.
 * 2. Re-run AutoCategorizer if the merchant was upgraded so custom peer rules take effect immediately.
 * 3. Resolve generic "微信支付" accountHint from pre-payment draft/pay-code observation (defaulting to "微信零钱").
 * 4. Inform WeChatChatTransferTracker when an outgoing transfer is recorded externally so returning to
 *    chat neither duplicates it nor loses refund tracking.
 */
object WeChatPaymentEnricher {

    fun enrich(
        parsed: ParsedTransaction,
        screenTexts: List<String>,
        activeChatPeer: String,
        timestampMillis: Long,
        paymentDraftTracker: WeChatPaymentDraftTracker,
        chatTracker: WeChatChatTransferTracker,
        customRules: List<CategoryRule> = emptyList(),
        recordToChatTracker: Boolean = true
    ): ParsedTransaction {
        if (parsed.platform != PaymentPlatform.WECHAT) return parsed

        var enriched = parsed
        val normalizedJoined = screenTexts.joinToString(" ") { AccessibilityScreenParser.normalizeOcrTextNoise(it) }

        val isPendingOutgoingTransfer = isPendingOutgoingTransferText(enriched.type, normalizedJoined)
        val isAlreadyAcceptedOutgoingTransfer = isAlreadyAcceptedOutgoingTransferText(enriched.type, normalizedJoined, isPendingOutgoingTransfer)

        val isIncomingTransfer = enriched.type == TransactionType.INCOME &&
            enriched.merchant in setOf("微信转账收款", "微信收款") &&
            !normalizedJoined.contains("二维码收款") &&
            !normalizedJoined.contains("收款助手") &&
            !normalizedJoined.contains("扫一扫向我付钱") &&
            !normalizedJoined.contains("红包")

        val isPeerTransferRefund = enriched.type == TransactionType.REFUND &&
            enriched.merchant == "微信转账退还"

        val cleanPeer = activeChatPeer.trim()
        val isOcrGarbledPeerName = enriched.captureSource == CaptureSource.OCR &&
            cleanPeer.isNotBlank() &&
            isLikelyOcrNameTypo(enriched.merchant, cleanPeer)
        if (cleanPeer.isNotBlank() && (
                (((isPendingOutgoingTransfer || isAlreadyAcceptedOutgoingTransfer) &&
                    enriched.merchant in setOf("微信转账", "微信支付")) ||
                    isIncomingTransfer ||
                    isPeerTransferRefund) ||
                    isOcrGarbledPeerName
                )
        ) {
            enriched = enriched.copy(merchant = cleanPeer)
        }

        if (enriched.accountHint == "微信支付") {
            val isPeerTransfer = isPendingOutgoingTransfer || isAlreadyAcceptedOutgoingTransfer
            val recentMethod = if (isPeerTransfer) {
                paymentDraftTracker.resolveRecentPeerPaymentAccountHint(enriched.amountCents, timestampMillis)
            } else {
                paymentDraftTracker.resolveRecentAccountHint(enriched.amountCents, timestampMillis)
            }
            val recentTail = if (isPeerTransfer) {
                paymentDraftTracker.resolveRecentPeerPaymentCardTail(enriched.amountCents, timestampMillis)
            } else {
                paymentDraftTracker.resolveRecentCardTail(enriched.amountCents, timestampMillis)
            }
            enriched = enriched.copy(
                accountHint = recentMethod ?: "微信零钱",
                cardTail = enriched.cardTail ?: recentTail
            )
        }

        if (enriched.merchant != parsed.merchant || enriched.category.isBlank()) {
            enriched = enriched.copy(category = AutoCategorizer.categorize(enriched, customRules))
        }

        if (recordToChatTracker) {
            recordOutgoingTransferIfNeeded(enriched, screenTexts, chatTracker)
        }

        return enriched
    }

    fun recordOutgoingTransferIfNeeded(
        enriched: ParsedTransaction,
        screenTexts: List<String>,
        chatTracker: WeChatChatTransferTracker
    ) {
        if (enriched.platform != PaymentPlatform.WECHAT) return
        val normalizedJoined = screenTexts.joinToString(" ") { AccessibilityScreenParser.normalizeOcrTextNoise(it) }
        val isPendingOutgoingTransfer = isPendingOutgoingTransferText(enriched.type, normalizedJoined)
        val isAlreadyAcceptedOutgoingTransfer = isAlreadyAcceptedOutgoingTransferText(enriched.type, normalizedJoined, isPendingOutgoingTransfer)
        if (isPendingOutgoingTransfer || isAlreadyAcceptedOutgoingTransfer) {
            chatTracker.markExternalOutgoingTransferRecorded(
                peer = enriched.merchant,
                amountCents = enriched.amountCents,
                timestampMillis = enriched.occurredAtMillis,
                isPending = isPendingOutgoingTransfer
            )
        }
    }

    private fun isPendingOutgoingTransferText(type: TransactionType, normalizedJoined: String): Boolean {
        return type == TransactionType.EXPENSE &&
            (normalizedJoined.contains("确认收款") || normalizedJoined.contains("待对方收款") ||
                normalizedJoined.contains("待朋友收款") || normalizedJoined.contains("转账成功") ||
                normalizedJoined.contains("已发起转账")) &&
            !normalizedJoined.contains("已收款") &&
            !normalizedJoined.contains("已收钱") &&
            !normalizedJoined.contains("已被接收")
    }

    private fun isAlreadyAcceptedOutgoingTransferText(
        type: TransactionType,
        normalizedJoined: String,
        isPendingOutgoingTransfer: Boolean
    ): Boolean {
        return type == TransactionType.EXPENSE &&
            !isPendingOutgoingTransfer &&
            (normalizedJoined.contains("转账时间") || normalizedJoined.contains("已收款") ||
                normalizedJoined.contains("已收钱") || normalizedJoined.contains("已被接收"))
    }

    /**
     * Detects 1-2 char ML Kit Chinese OCR misreads against the exact Accessibility chat peer title
     * (e.g. "机槭张奕塘" vs "机械张奕塘" or "机械张交塘" vs "机械张奕塘").
     */
    fun isLikelyOcrNameTypo(ocrName: String, exactPeer: String): Boolean {
        val a = ocrName.trim()
        val b = exactPeer.trim()
        if (a.length < 2 || b.length < 2 || a.equals(b, ignoreCase = true)) return false
        if (abs(a.length - b.length) > 1) return false
        val dist = levenshteinDistance(a, b)
        val maxAllowed = if (maxOf(a.length, b.length) >= 4) 2 else 1
        return dist in 1..maxAllowed && dist * 2 <= maxOf(a.length, b.length)
    }

    internal fun levenshteinDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(
                    prev[j] + 1,
                    cur[j - 1] + 1,
                    prev[j - 1] + cost
                )
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return prev[b.length]
    }
}
