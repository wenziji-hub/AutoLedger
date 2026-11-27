package com.moneyremember.engine.parser

import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawAccessibilityEvent
import java.math.BigDecimal
import java.math.RoundingMode

data class AccountBalanceSync(
    val accountName: String,
    val platform: PaymentPlatform,
    val balanceCents: Long,
    val rawSummary: String
)

/**
 * Pure-Accessibility automatic wallet balance calibrator (ZERO OCR).
 *
 * When the user naturally opens WeChat "钱包" / "我的零钱" or Alipay "余额",
 * extracts the live balance to keep the local account balance 100% accurate
 * without creating any fake income/expense transactions.
 */
object WeChatBalanceParser {

    private val balanceAmountRegex = Regex("""^[¥￥]?\s*(\d{1,9}(?:,\d{3})*(?:\.\d{1,2})?)\s*元?$""")

    fun parse(event: RawAccessibilityEvent): List<AccountBalanceSync> {
        val rawTokens = event.screenTexts
            .flatMap { it.replace('\u00A0', ' ').split('\n') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (rawTokens.size < 2) return emptyList()

        val tokens = AccessibilityScreenParser.mergeSplitCurrencyTokens(rawTokens)
        return when (event.packageName) {
            AccessibilityScreenParser.PACKAGE_WECHAT -> parseWeChatBalances(tokens)
            AccessibilityScreenParser.PACKAGE_ALIPAY -> parseAlipayBalances(tokens)
            else -> emptyList()
        }
    }

    private fun parseWeChatBalances(tokens: List<String>): List<AccountBalanceSync> {
        val results = mutableListOf<AccountBalanceSync>()

        // Page 1: "我的零钱" detail page (has "我的零钱" + "充值"/"提现")
        val isWalletBalanceDetail = tokens.any { it == "我的零钱" } &&
            tokens.any { it == "充值" || it == "提现" }
        if (isWalletBalanceDetail) {
            val idx = tokens.indexOfFirst { it == "我的零钱" }
            val cents = findAmountNear(tokens, idx + 1, window = 4)
                ?: tokens.firstNotNullOfOrNull { parseCurrencyWithSymbolAllowZero(it) }
            if (cents != null) {
                results.add(
                    AccountBalanceSync(
                        accountName = "微信零钱",
                        platform = PaymentPlatform.WECHAT,
                        balanceCents = cents,
                        rawSummary = "我的零钱页自动校准"
                    )
                )
            }
            return results
        }

        // Page 2: WeChat "钱包" overview page (has "零钱" + "银行卡" / "支付分" / "亲属卡")
        val isWalletOverview = tokens.any { it == "零钱" } &&
            tokens.any { it == "银行卡" || it == "支付分" || it == "亲属卡" || it == "零钱通" }
        if (isWalletOverview) {
            val walletIdx = tokens.indexOfFirst { it == "零钱" }
            if (walletIdx >= 0) {
                findAmountNear(tokens, walletIdx + 1, window = 2)?.let { cents ->
                    results.add(
                        AccountBalanceSync(
                            accountName = "微信零钱",
                            platform = PaymentPlatform.WECHAT,
                            balanceCents = cents,
                            rawSummary = "微信钱包页自动校准"
                        )
                    )
                }
            }
            val lqtIdx = tokens.indexOfFirst { it == "零钱通" }
            if (lqtIdx >= 0) {
                findAmountNear(tokens, lqtIdx + 1, window = 2)?.let { cents ->
                    results.add(
                        AccountBalanceSync(
                            accountName = "微信零钱通",
                            platform = PaymentPlatform.WECHAT,
                            balanceCents = cents,
                            rawSummary = "微信钱包页自动校准"
                        )
                    )
                }
            }
        }

        return results
    }

    private fun parseAlipayBalances(tokens: List<String>): List<AccountBalanceSync> {
        val isBalanceDetail = tokens.any { it == "账户余额" || it == "可用余额" || it == "余额" } &&
            tokens.any { it == "充值" } &&
            tokens.any { it == "提现" }
        if (!isBalanceDetail) return emptyList()

        val idx = tokens.indexOfFirst { it == "账户余额" || it == "可用余额" || it == "余额" }
        val cents = findAmountNear(tokens, idx + 1, window = 4)
            ?: tokens.firstNotNullOfOrNull { parseCurrencyWithSymbolAllowZero(it) }
        return if (cents != null) {
            listOf(
                AccountBalanceSync(
                    accountName = "支付宝余额",
                    platform = PaymentPlatform.ALIPAY,
                    balanceCents = cents,
                    rawSummary = "支付宝余额页自动校准"
                )
            )
        } else {
            emptyList()
        }
    }

    private fun findAmountNear(tokens: List<String>, startIdx: Int, window: Int): Long? {
        val end = minOf(tokens.size, startIdx + window)
        for (i in startIdx until end) {
            val t = tokens[i]
            if (t.contains("****") || t.contains("••")) continue
            parseBalanceAllowZeroCents(t)?.let { return it }
        }
        return null
    }

    private fun parseCurrencyWithSymbolAllowZero(token: String): Long? {
        if (!token.contains("¥") && !token.contains("￥")) return null
        return parseBalanceAllowZeroCents(token)
    }

    internal fun parseBalanceAllowZeroCents(raw: String): Long? {
        val trimmed = raw.trim()
        val m = balanceAmountRegex.matchEntire(trimmed) ?: return null
        val numeric = m.groupValues[1].replace(",", "")
        // Require either a currency symbol/suffix OR a decimal point so bare integers like "10" aren't mistaken for balances
        val hasCurrencyHint = trimmed.startsWith("¥") || trimmed.startsWith("￥") || trimmed.endsWith("元") || numeric.contains(".")
        if (!hasCurrencyHint) return null
        return try {
            val bd = BigDecimal(numeric)
            val cents = bd.multiply(BigDecimal.valueOf(100)).setScale(0, RoundingMode.HALF_UP).longValueExact()
            if (cents >= 0L) cents else null
        } catch (_: Exception) {
            null
        }
    }
}
