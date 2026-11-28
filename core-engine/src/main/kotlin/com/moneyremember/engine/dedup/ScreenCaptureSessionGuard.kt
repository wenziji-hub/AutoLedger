package com.moneyremember.engine.dedup

import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.TransactionType

/**
 * Per-Activity-window capture latch for Accessibility & OCR payment-success screens.
 *
 * Prevents re-recording the exact same unchanged 「支付成功」 screen when a user keeps the screen
 * open for > 6 seconds (e.g., showing the receipt to a cashier, or right after FloatingConfirmOverlay
 * auto-dismisses after 5 seconds and triggers TYPE_WINDOW_CONTENT_CHANGED).
 *
 * Automatically resets whenever:
 * - The foreground Activity changes (`onWindowChanged`)
 * - An in-place pre-payment password/confirm sheet appears (`onPrePaymentSheetObserved`)
 * - The user deletes a bill (`reset`)
 *
 * Intentionally excludes live multi-customer QR collect screens (`CollectMainUI`), chat rooms,
 * service chat cards, and wallet detail lists.
 */
class ScreenCaptureSessionGuard {

    private data class CapturedInWindow(
        val packageName: String,
        val activityClass: String,
        val amountCents: Long,
        val type: TransactionType,
        val merchant: String,
        val tradeNo: String?,
        val capturedAtMillis: Long
    )

    private var activePackage: String = ""
    private var activeActivityClass: String = ""
    private val capturedInCurrentWindow = mutableListOf<CapturedInWindow>()

    @Synchronized
    fun onWindowChanged(packageName: String, activityClass: String) {
        if (packageName != activePackage || activityClass != activeActivityClass) {
            activePackage = packageName
            activeActivityClass = activityClass
            capturedInCurrentWindow.clear()
        }
    }

    @Synchronized
    fun onPrePaymentSheetObserved() {
        capturedInCurrentWindow.clear()
    }

    @Synchronized
    fun reset() {
        capturedInCurrentWindow.clear()
    }

    @Synchronized
    fun shouldSuppressDuplicateInSameWindow(
        packageName: String,
        activityClass: String,
        parsed: ParsedTransaction,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        if (isExcludedFromWindowLatch(activityClass, parsed)) return false
        prune(nowMillis)
        if (packageName != activePackage || activityClass != activeActivityClass) {
            return false
        }
        val candTradeNo = parsed.tradeNo?.trim()?.takeIf { it.isNotEmpty() }
        return capturedInCurrentWindow.any { prev ->
            if (prev.amountCents != parsed.amountCents || prev.type != parsed.type) return@any false
            if (prev.tradeNo != null && candTradeNo != null && prev.tradeNo != candTradeNo) return@any false
            if (nowMillis - prev.capturedAtMillis > SAME_WINDOW_LATCH_TTL_MS) return@any false
            TransactionDeduplicator.isSameOrGenericMerchant(prev.merchant, parsed.merchant, allowOcrFuzzy = true)
        }
    }

    @Synchronized
    fun recordCaptured(
        packageName: String,
        activityClass: String,
        parsed: ParsedTransaction,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        if (isExcludedFromWindowLatch(activityClass, parsed)) return
        if (packageName != activePackage || activityClass != activeActivityClass) {
            activePackage = packageName
            activeActivityClass = activityClass
            capturedInCurrentWindow.clear()
        }
        prune(nowMillis)
        capturedInCurrentWindow.add(
            CapturedInWindow(
                packageName = packageName,
                activityClass = activityClass,
                amountCents = parsed.amountCents,
                type = parsed.type,
                merchant = parsed.merchant,
                tradeNo = parsed.tradeNo?.trim()?.takeIf { it.isNotEmpty() },
                capturedAtMillis = nowMillis
            )
        )
        while (capturedInCurrentWindow.size > MAX_PER_WINDOW) {
            capturedInCurrentWindow.removeAt(0)
        }
    }

    private fun prune(nowMillis: Long) {
        capturedInCurrentWindow.removeAll { nowMillis - it.capturedAtMillis > SAME_WINDOW_LATCH_TTL_MS }
    }

    private fun isExcludedFromWindowLatch(activityClass: String, parsed: ParsedTransaction): Boolean {
        val ch = parsed.originChannel.trim()
        if (ch == OriginChannels.WECHAT_WALLET_DETAIL ||
            ch == OriginChannels.WECHAT_SERVICE_CARD ||
            ch.startsWith(OriginChannels.PREFIX_WALLET_CHAT)
        ) {
            return true
        }
        val simple = activityClass.substringAfterLast('.').lowercase()
        // Shopkeepers keep CollectMainUI (二维码收款) open for back-to-back customers
        if (simple == "collectmainui") return true
        return false
    }

    companion object {
        const val SAME_WINDOW_LATCH_TTL_MS = 120_000L
        private const val MAX_PER_WINDOW = 8
    }
}
