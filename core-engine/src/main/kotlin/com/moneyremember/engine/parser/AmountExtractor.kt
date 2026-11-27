package com.moneyremember.engine.parser

import com.moneyremember.engine.model.MoneyFormat

object AmountExtractor {

    private val balanceClauseRegex = Regex(
        """(?:当前|可用|活期|账户|卡内|账面)?余额(?:为|约|人民币|RMB|CNY)?[:：\s]*[¥￥]?\s*\d[\d,]*(?:\.\d{1,2})?\s*元?"""
    )

    private val explicitCurrencyRegex = Regex(
        """(?:[+-]\s*(?:[¥￥]|人民币|RMB|CNY)\s*(\d{1,3}(?:,\d{3})*(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)|(?:[¥￥]|人民币|RMB|CNY)\s*([+-]?\d{1,3}(?:,\d{3})*(?:\.\d{1,2})?|[+-]?\d+(?:\.\d{1,2})?))"""
    )

    private val yuanSuffixRegex = Regex(
        """([+-]?\d{1,3}(?:,\d{3})*(?:\.\d{1,2})?|[+-]?\d+(?:\.\d{1,2})?)\s*元"""
    )

    private val signedDecimalRegex = Regex(
        """(?<![0-9A-Za-z])([+-]\d{1,3}(?:,\d{3})*\.\d{2}|[+-]\d+\.\d{2})(?![0-9A-Za-z])"""
    )

    private val keywordFollowedDecimalRegex = Regex(
        """(?:收款|收钱|付款|支付|转账|到账|消费|扣款|支出|收入|退款|退还|金额)[:：\s]*(\d{1,3}(?:,\d{3})*\.\d{1,2}|\d+\.\d{1,2})"""
    )

    private val standaloneAmountRegex = Regex(
        """^\s*(?:([+-])\s*[¥￥]?|[¥￥]\s*([+-]?))?\s*(\d{1,3}(?:,\d{3})*(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)\s*元?\s*$"""
    )

    private val balanceValueRegex = Regex(
        """(?:当前|可用|活期|账户|卡内|账面)?余额(?:为|约|人民币|RMB|CNY)?[:：\s]*[¥￥]?\s*(\d[\d,]*(?:\.\d{1,2})?)\s*元?"""
    )

    private val cardTailRegex = Regex(
        """(?:尾号(?:为)?|卡号(?:尾号)?\**|账户(?:尾号)?\**|\*{2,4}|[(（])(\d{4})(?:[)）]|的|卡|账户|储蓄卡|信用卡|借记卡|于)?"""
    )

    private val tradeNoRegex = Regex(
        """(?:交易单号|商户单号|订单号|流水号|交易号)[:：\s]*([0-9A-Za-z_-]{16,40})"""
    )

    fun extractPrimaryAmountCents(text: String, excludeBalanceClause: Boolean = true): Long? {
        val sanitized = if (excludeBalanceClause) {
            balanceClauseRegex.replace(text, " ")
        } else {
            text
        }

        explicitCurrencyRegex.find(sanitized)?.let { match ->
            val rawNum = match.groupValues[1].ifEmpty { match.groupValues[2] }
            MoneyFormat.parseYuanToCents(rawNum)?.let { return it }
        }

        yuanSuffixRegex.find(sanitized)?.let { match ->
            MoneyFormat.parseYuanToCents(match.groupValues[1])?.let { return it }
        }

        signedDecimalRegex.find(sanitized)?.let { match ->
            MoneyFormat.parseYuanToCents(match.groupValues[1])?.let { return it }
        }

        keywordFollowedDecimalRegex.find(sanitized)?.let { match ->
            MoneyFormat.parseYuanToCents(match.groupValues[1])?.let { return it }
        }

        return null
    }

    fun extractStandaloneAmountCents(token: String): Long? {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) return null
        val match = standaloneAmountRegex.matchEntire(trimmed) ?: return null
        val rawNumber = match.groupValues[3]
        // Require either explicit currency symbol/yuan OR decimal digits to avoid mistaking counts/codes/years for money
        val hasCurrencyHint = trimmed.contains("¥") || trimmed.contains("￥") || trimmed.contains("元")
        val hasDecimal = rawNumber.contains(".")
        if (!hasCurrencyHint && !hasDecimal) return null
        return MoneyFormat.parseYuanToCents(rawNumber)
    }

    fun extractBalanceCents(text: String): Long? {
        val match = balanceValueRegex.find(text) ?: return null
        return MoneyFormat.parseYuanToCents(match.groupValues[1])
    }

    fun extractCardTail(text: String): String? {
        // Explicit "尾号XXXX" / "账户XXXX" / "卡号XXXX" take highest priority
        Regex("""(?:尾号(?:为)?|账户(?:尾号)?\**|卡号(?:尾号)?\**)\s*(\d{4})""").find(text)?.let { return it.groupValues[1] }
        Regex("""(?:储蓄卡|信用卡|借记卡|银行卡|卡)\s*[（(](\d{4})[)）]""").find(text)?.let { return it.groupValues[1] }
        Regex("""\*{2,4}(\d{4})""").find(text)?.let { return it.groupValues[1] }
        return cardTailRegex.find(text)?.groupValues?.getOrNull(1)?.takeIf { tail ->
            // Avoid mistaking years like 2025/2026 inside timestamps
            !text.contains("${tail}年") && !text.contains("$tail-") && !text.contains("$tail/")
        }
    }

    fun extractTradeNo(text: String): String? {
        return tradeNoRegex.find(text)?.groupValues?.getOrNull(1)
    }
}
