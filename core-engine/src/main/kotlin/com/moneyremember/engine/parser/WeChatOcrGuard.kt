package com.moneyremember.engine.parser

import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.TransactionType
import kotlin.math.abs

sealed class OcrValidationOutcome {
    data class Accepted(val transaction: ParsedTransaction, val note: String) : OcrValidationOutcome()
    data class PendingSecondFrame(val reason: String) : OcrValidationOutcome()
}

/**
 * Pure-Kotlin anti-misrecognition guard for WeChat Kinda OCR (`UIPageFragmentActivity` / `RemittanceDetailUI`).
 *
 * Defends against the 3 most common ML Kit Chinese OCR failure modes on WeChat's custom `WeChatSans` font:
 * 1. Native Draft Ground-Truth Lock: when the user just typed the exact amount on a native Android screen
 *    (`RemittanceUI` friend transfer OR `RemittanceBusiUI` merchant QR scan pay), lock OCR's amount to
 *    that 100% exact native Accessibility value (so `￥12.50` misread as `412.50` / `712.50` / `1250`
 *    is auto-corrected to exact `12.50`!).
 * 2. Two-Frame Consensus Gate: when NO native draft exists AND the OCR amount either lacks an explicit
 *    currency symbol OR is >= ¥100.00 (the exact signature of `￥`-to-leading-digit corruption like
 *    `￥18.50 -> 418.50` or dropped decimal `18.50 -> 1850`), require 2 consecutive frames within 6s
 *    to agree on the exact same amount before accepting!
 * 3. Instant pass for unambiguous low-value currency-prefixed completions (`¥18.50` + `支付成功`) so
 *    fast users tapping 「完成」 within 0.8s still capture seamlessly.
 */
class WeChatOcrGuard {

    private data class PendingFrame(
        val activityClass: String,
        val amountCents: Long,
        val type: TransactionType,
        val seenAtMillis: Long
    )

    private var lastPending: PendingFrame? = null

    @Synchronized
    fun resetWindow() {
        lastPending = null
    }

    @Synchronized
    fun validate(
        activityClass: String,
        parsed: ParsedTransaction,
        ocrLines: List<String>,
        draftTracker: WeChatPaymentDraftTracker,
        activeChatPeer: String,
        timestampMillis: Long
    ): OcrValidationOutcome {
        if (parsed.platform != PaymentPlatform.WECHAT) {
            return OcrValidationOutcome.Accepted(parsed, "non_wechat")
        }

        val joined = ocrLines.joinToString(" ") { AccessibilityScreenParser.normalizeOcrTextNoise(it) }
        val isPendingOutgoingTransfer = parsed.type == TransactionType.EXPENSE &&
            (joined.contains("确认收款") || joined.contains("待对方收款") ||
                joined.contains("待朋友收款") || joined.contains("转账成功") ||
                joined.contains("已发起转账"))

        // 1A. Friend Transfer Native Draft Ground-Truth Lock (RemittanceUI -> 100% exact native text!)
        if (isPendingOutgoingTransfer) {
            val transferDraft = draftTracker.peekActiveTransferDraft(timestampMillis)
            if (transferDraft != null && (timestampMillis - transferDraft.armedAtMillis) <= DRAFT_LOCK_TTL_MS) {
                val peerCompatible = transferDraft.peerOrMerchant.isBlank() ||
                    parsed.merchant in setOf("微信转账", "微信支付") ||
                    peersMatch(transferDraft.peerOrMerchant, parsed.merchant) ||
                    (activeChatPeer.isNotBlank() && peersMatch(transferDraft.peerOrMerchant, activeChatPeer))
                if (peerCompatible && (transferDraft.amountCents == parsed.amountCents ||
                        isPlausibleOcrAmountCorruption(parsed.amountCents, transferDraft.amountCents))
                ) {
                    lastPending = null
                    val lockedMerchant = if (parsed.merchant in setOf("微信转账", "微信支付") && transferDraft.peerOrMerchant.isNotBlank()) {
                        transferDraft.peerOrMerchant
                    } else {
                        parsed.merchant
                    }
                    return OcrValidationOutcome.Accepted(
                        transaction = parsed.copy(
                            amountCents = transferDraft.amountCents,
                            merchant = lockedMerchant,
                            accountHint = transferDraft.accountHint ?: parsed.accountHint
                        ),
                        note = "native_transfer_draft_locked"
                    )
                }
            }
        }

        // 1B. Merchant QR Scan Native Draft Ground-Truth Lock (RemittanceBusiUI -> 100% exact native text!)
        if (!isPendingOutgoingTransfer && parsed.type == TransactionType.EXPENSE) {
            val qrDraft = draftTracker.peekActiveMerchantQrDraft(timestampMillis)
            if (qrDraft != null && (timestampMillis - qrDraft.armedAtMillis) <= DRAFT_LOCK_TTL_MS) {
                if (qrDraft.amountCents == parsed.amountCents ||
                    isPlausibleOcrAmountCorruption(parsed.amountCents, qrDraft.amountCents)
                ) {
                    draftTracker.consumeMerchantQrDraft(timestampMillis)
                    lastPending = null
                    val lockedMerchant = if (parsed.merchant in setOf("微信支付", "微信转账") && qrDraft.peerOrMerchant.isNotBlank()) {
                        qrDraft.peerOrMerchant
                    } else {
                        parsed.merchant
                    }
                    return OcrValidationOutcome.Accepted(
                        transaction = parsed.copy(
                            amountCents = qrDraft.amountCents,
                            merchant = lockedMerchant,
                            accountHint = qrDraft.accountHint ?: parsed.accountHint
                        ),
                        note = "native_merchant_qr_draft_locked"
                    )
                }
            }
        }

        // 2. Two-Frame Consensus Gate for risky OCR-only amounts (missing currency prefix or >= ¥100.00)
        val hasExplicitCurrency = AccessibilityScreenParser.hasExplicitCurrencyAmountToken(ocrLines)
        val isHighRiskSingleFrame = !hasExplicitCurrency || parsed.amountCents >= HIGH_RISK_AMOUNT_CENTS
        if (!isHighRiskSingleFrame) {
            lastPending = null
            return OcrValidationOutcome.Accepted(parsed, "clean_currency_single_frame")
        }

        val prev = lastPending
        if (prev != null &&
            prev.activityClass == activityClass &&
            prev.amountCents == parsed.amountCents &&
            prev.type == parsed.type &&
            abs(timestampMillis - prev.seenAtMillis) <= CONSENSUS_WINDOW_MS
        ) {
            lastPending = null
            return OcrValidationOutcome.Accepted(parsed, "two_frame_ocr_consensus")
        }

        lastPending = PendingFrame(
            activityClass = activityClass,
            amountCents = parsed.amountCents,
            type = parsed.type,
            seenAtMillis = timestampMillis
        )
        return OcrValidationOutcome.PendingSecondFrame(
            reason = if (!hasExplicitCurrency) {
                "OCR 金额缺少明确货币符号，等待第二帧一致校验防误识别"
            } else {
                "OCR 大额金额(>=100元)等待第二帧一致校验防￥误认数字"
            }
        )
    }

    companion object {
        private const val DRAFT_LOCK_TTL_MS = 60_000L
        private const val CONSENSUS_WINDOW_MS = 6_000L
        private const val HIGH_RISK_AMOUNT_CENTS = 10_000L // ¥100.00

        /**
         * Detects classic WeChatSans ML Kit OCR corruptions compared to an exact native Accessibility draft:
         * - Leading-digit hallucination of `￥`: `12.50` (1250) -> `412.50` (41250) / `712.50` / `112.50` / `912.50`
         * - Dropped decimal point: `12.50` (1250) -> `1250.00` (125000)
         * - Missing/extra trailing zero or decimal shift: `0.01` -> `0.10` / `1.00`, `18.50` -> `18.5`
         */
        fun isPlausibleOcrAmountCorruption(ocrCents: Long, exactDraftCents: Long): Boolean {
            if (ocrCents <= 0L || exactDraftCents <= 0L) return false
            if (ocrCents == exactDraftCents) return true
            val ocrStr = ocrCents.toString()
            val draftStr = exactDraftCents.toString()
            // 1. Exact suffix match with 1 prepended digit ("￥" misread as 1/4/7/9 etc.): e.g. "41250" ends with "1250"
            if (ocrStr.length == draftStr.length + 1 && ocrStr.endsWith(draftStr)) return true
            // 2. Dropped decimal point (100x exact draft): e.g. 12.50 (1250) -> 1250.00 (125000)
            if (ocrCents == exactDraftCents * 100L) return true
            // 3. Single-digit leading hallucination + dropped decimal: e.g. "4125000" ends with "125000"
            if (ocrStr.length == draftStr.length + 3 && ocrStr.endsWith("${draftStr}00")) return true
            return false
        }

        private fun peersMatch(a: String, b: String): Boolean {
            val ca = a.trim()
            val cb = b.trim()
            return ca.equals(cb, ignoreCase = true) ||
                ca.contains(cb, ignoreCase = true) ||
                cb.contains(ca, ignoreCase = true)
        }
    }
}
