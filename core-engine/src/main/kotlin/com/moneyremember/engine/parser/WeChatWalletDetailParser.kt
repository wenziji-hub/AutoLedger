package com.moneyremember.engine.parser

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.MoneyFormat
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.TransactionType
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

data class WalletDetailSyncBatch(
    val accountName: String,
    val transactions: List<ParsedTransaction>,
    val latestBalanceCents: Long?
)

/**
 * Pure-Accessibility incremental sync parser for WeChat 「零钱明细」 & 「零钱通明细」 screens.
 *
 * Every single 微信零钱 movement — QR scan pay, barcode pay, QR receive, friend transfers (in/out),
 * red packets (sent/received), auto-debits, refunds, withdrawals — appears in 「零钱明细」 with:
 *   - Description (e.g. "扫二维码付款-给便利店", "二维码收款-来自孙奇远", "转账-转给孙奇远", "微信红包")
 *   - Signed amount ("-12.50" / "+0.01")
 *   - Exact timestamp ("2026-11-27 18:45:03" or "11月27日 18:45")
 *   - Exact post-transaction balance ("余额 128.56")
 *
 * When the user naturally glances at 「零钱明细」, this parser backfills any missed transactions
 * (zero duplicates thanks to exact timestamp + amount dedup) and calibrates the exact 微信零钱 balance!
 */
object WeChatWalletDetailParser {

    private val signedAmountRegex = Regex("""^([+-])\s*[¥￥]?\s*(\d{1,9}(?:,\d{3})*(?:\.\d{1,2})?)\s*元?$""")
    private val balanceTokenRegex = Regex("""^(?:余额|剩余|零钱余额)\s*[:：]?\s*[¥￥]?\s*(\d{1,9}(?:,\d{3})*(?:\.\d{1,2})?)$""")
    private val fullDateTimeRegex = Regex("""(\d{4})[-/年](\d{1,2})[-/月](\d{1,2})日?\s+(\d{1,2}):(\d{2})(?::(\d{2}))?""")
    private val monthDayTimeRegex = Regex("""(\d{1,2})[-/月](\d{1,2})日?\s+(\d{1,2}):(\d{2})(?::(\d{2}))?""")
    private val relativeTimeRegex = Regex("""^(今天|昨天)\s+(\d{1,2}):(\d{2})(?::(\d{2}))?$""")

    private val rowNoiseTokens = setOf(
        "零钱明细", "零钱通明细", "返回", "全部", "支出", "收入", "筛选", "按月查看",
        "余额", "元", "¥", "￥", "常见问题", "下载账单", "账单", "更多"
    )

    fun parse(
        event: RawAccessibilityEvent,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): WalletDetailSyncBatch? {
        if (event.packageName != AccessibilityScreenParser.PACKAGE_WECHAT) return null

        val rawTokens = event.screenTexts
            .map { it.replace('\u00A0', ' ').trim() }
            .filter { it.isNotEmpty() }
        if (rawTokens.size < 4) return null

        val isLqtDetail = rawTokens.any { it == "零钱通明细" || it.contains("零钱通收支明细") }
        val isWalletDetail = isLqtDetail || rawTokens.any { it == "零钱明细" }
        if (!isWalletDetail) return null

        val accountName = if (isLqtDetail) "微信零钱通" else "微信零钱"
        val tokens = mergeBalanceAndSignedTokens(rawTokens)

        val parsedRows = mutableListOf<ParsedTransaction>()
        var latestBalanceCents: Long? = null

        var i = 0
        while (i < tokens.size) {
            val signedMatch = signedAmountRegex.matchEntire(tokens[i])
            if (signedMatch == null) {
                i++
                continue
            }

            val sign = signedMatch.groupValues[1]
            val amountCents = MoneyFormat.parseYuanToCents(signedMatch.groupValues[2])
            if (amountCents == null || amountCents <= 0L) {
                i++
                continue
            }

            // Look in nearby window [i-2 .. i+3] for title, timestamp, and post-transaction balance
            val title = findTitleNear(tokens, i)
            val rowTimestamp = findTimestampNear(tokens, i, event.timestampMillis, zoneId)
            val rowBalance = findBalanceNear(tokens, i)

            // Require an actual timestamp in the row so we never mis-parse summary headers!
            if (rowTimestamp != null) {
                val txType = resolveType(sign, title)
                val merchant = cleanWalletDetailMerchant(title, txType)
                val note = if (title != merchant) title.take(60) else ""

                if (latestBalanceCents == null && rowBalance != null) {
                    latestBalanceCents = rowBalance
                }

                parsedRows.add(
                    ParsedTransaction(
                        amountCents = amountCents,
                        type = txType,
                        platform = PaymentPlatform.WECHAT,
                        captureSource = CaptureSource.ACCESSIBILITY,
                        merchant = merchant,
                        accountHint = accountName,
                        note = note,
                        balanceAfterCents = rowBalance,
                        occurredAtMillis = rowTimestamp,
                        confidence = 0.99f,
                        rawSummary = "零钱明细 | $title | $sign${MoneyFormat.formatYuan(amountCents, false)}"
                    )
                )
            }
            i++
        }

        if (parsedRows.isEmpty() && latestBalanceCents == null) return null
        return WalletDetailSyncBatch(
            accountName = accountName,
            transactions = parsedRows,
            latestBalanceCents = latestBalanceCents
        )
    }

    private fun mergeBalanceAndSignedTokens(raw: List<String>): List<String> {
        val out = ArrayList<String>(raw.size)
        var i = 0
        while (i < raw.size) {
            val cur = raw[i]
            val next = raw.getOrNull(i + 1)
            if ((cur == "余额" || cur == "零钱余额") && next != null && WeChatBalanceParser.parseBalanceAllowZeroCents(next) != null) {
                out.add("余额 $next")
                i += 2
            } else if ((cur == "+" || cur == "-" || cur == "+¥" || cur == "-¥" || cur == "+￥" || cur == "-￥") &&
                next != null && next.matches(Regex("""^\d[\d,]*(?:\.\d{1,2})?$"""))
            ) {
                out.add("$cur$next")
                i += 2
            } else {
                out.add(cur)
                i++
            }
        }
        return out
    }

    private fun findTitleNear(tokens: List<String>, amountIdx: Int): String {
        val candidates = listOf(amountIdx - 1, amountIdx - 2, amountIdx + 1)
        for (idx in candidates) {
            val t = tokens.getOrNull(idx)?.trim() ?: continue
            if (t.isEmpty() || t in rowNoiseTokens) continue
            if (signedAmountRegex.matches(t) || balanceTokenRegex.matches(t)) continue
            if (parseRowTimestamp(t, 0L, ZoneId.systemDefault()) != null) continue
            if (t.matches(Regex("""^\d{4}年\d{1,2}月$"""))) continue
            if (t.startsWith("支出") || t.startsWith("收入")) continue
            return t
        }
        return "微信零钱变动"
    }

    private fun findTimestampNear(
        tokens: List<String>,
        amountIdx: Int,
        referenceMillis: Long,
        zoneId: ZoneId
    ): Long? {
        val searchOrder = listOf(amountIdx + 1, amountIdx + 2, amountIdx - 1, amountIdx + 3)
        for (idx in searchOrder) {
            val t = tokens.getOrNull(idx) ?: continue
            parseRowTimestamp(t, referenceMillis, zoneId)?.let { return it }
        }
        return null
    }

    private fun findBalanceNear(tokens: List<String>, amountIdx: Int): Long? {
        val searchOrder = listOf(amountIdx + 2, amountIdx + 1, amountIdx + 3)
        for (idx in searchOrder) {
            val t = tokens.getOrNull(idx) ?: continue
            balanceTokenRegex.matchEntire(t)?.let { m ->
                return WeChatBalanceParser.parseBalanceAllowZeroCents("¥${m.groupValues[1]}")
            }
        }
        return null
    }

    private fun resolveType(sign: String, title: String): TransactionType {
        if (title.contains("退款") || title.contains("退回")) return TransactionType.REFUND
        if (title.contains("提现") || title.contains("充值") || title.contains("零钱通转") || title.contains("转入零钱通") || title.contains("零钱通转出")) {
            return TransactionType.TRANSFER
        }
        return if (sign == "+") TransactionType.INCOME else TransactionType.EXPENSE
    }

    private fun cleanWalletDetailMerchant(title: String, type: TransactionType): String {
        val cleaned = title
            .removePrefix("扫二维码付款-给")
            .removePrefix("扫码付款-给")
            .removePrefix("二维码收款-来自")
            .removePrefix("二维码收款-")
            .removePrefix("转账-转给")
            .removePrefix("转账-来自")
            .removePrefix("微信转账-")
            .removePrefix("微信红包-来自")
            .removePrefix("微信红包-发给")
            .removePrefix("商户消费-")
            .trim()
        return cleaned.ifBlank {
            when (type) {
                TransactionType.INCOME -> "微信零钱收款"
                TransactionType.REFUND -> "微信退款"
                TransactionType.TRANSFER -> "微信零钱划转"
                TransactionType.EXPENSE -> "微信零钱支出"
            }
        }.take(32)
    }

    internal fun parseRowTimestamp(raw: String, referenceMillis: Long, zoneId: ZoneId): Long? {
        val t = raw.trim()
        fullDateTimeRegex.find(t)?.let { m ->
            return runCatching {
                LocalDateTime.of(
                    m.groupValues[1].toInt(),
                    m.groupValues[2].toInt(),
                    m.groupValues[3].toInt(),
                    m.groupValues[4].toInt(),
                    m.groupValues[5].toInt(),
                    m.groupValues[6].toIntOrNull() ?: 0
                ).atZone(zoneId).toInstant().toEpochMilli()
            }.getOrNull()
        }

        val refDate = Instant.ofEpochMilli(if (referenceMillis > 0L) referenceMillis else System.currentTimeMillis())
            .atZone(zoneId)
            .toLocalDate()

        monthDayTimeRegex.find(t)?.let { m ->
            return runCatching {
                val month = m.groupValues[1].toInt()
                val day = m.groupValues[2].toInt()
                val year = if (month > refDate.monthValue + 1) refDate.year - 1 else refDate.year
                LocalDateTime.of(
                    year, month, day,
                    m.groupValues[3].toInt(),
                    m.groupValues[4].toInt(),
                    m.groupValues[5].toIntOrNull() ?: 0
                ).atZone(zoneId).toInstant().toEpochMilli()
            }.getOrNull()
        }

        relativeTimeRegex.matchEntire(t)?.let { m ->
            return runCatching {
                val date = if (m.groupValues[1] == "昨天") refDate.minusDays(1) else refDate
                LocalDateTime.of(
                    date.year, date.monthValue, date.dayOfMonth,
                    m.groupValues[2].toInt(),
                    m.groupValues[3].toInt(),
                    m.groupValues[4].toIntOrNull() ?: 0
                ).atZone(zoneId).toInstant().toEpochMilli()
            }.getOrNull()
        }

        return null
    }
}
