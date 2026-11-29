package com.moneyremember.engine.parser

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.MoneyFormat
import com.moneyremember.engine.model.OriginChannels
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
    val latestBalanceCents: Long?,
    val latestBalanceAtMillis: Long? = null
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
    private val inlineTitleAndSignedAmountRegex = Regex("""^(.+?)\s+([+-−–—]\s*[¥￥]?\s*[\d,Oo]+(?:\.[\dOo]{1,2})?\s*元?)$""")
    private val inlineTimeAndBalanceRegex = Regex("""^(.+?)\s+((?:余额|剩余|零钱余额)\s*[:：]?\s*[¥￥]?\s*[\d,Oo]+(?:\.[\dOo]{1,2})?\s*元?)$""")
    private val unicodeLeadingMinusRegex = Regex("""^[−–—](\s*[¥￥]?\s*[\d,Oo])""")
    private val balanceTokenRegex = Regex("""^(?:余额|剩余|零钱余额)\s*[:：]?\s*[¥￥]?\s*(\d{1,9}(?:,\d{3})*(?:\.\d{1,2})?)\s*元?$""")
    private val explicitWalletBalanceTokenRegex = Regex("""^(?:余额|零钱余额)\s*[:：]?\s*([¥￥]?\s*\d{1,9}(?:,\d{3})*(?:\.\d{1,2})?\s*元?)$""")
    private val ocrBalanceWithORegex = Regex("""^((?:余额|剩余|零钱余额)\s*[:：]?\s*[¥￥]?\s*)([\d,Oo]+\.[\dOo]{1,2})(\s*元?)$""")
    private val fullDateTimeRegex = Regex("""(\d{4})[-/年](\d{1,2})[-/月](\d{1,2})日?\s+(\d{1,2}):(\d{2})(?::(\d{2}))?""")
    private val monthDayTimeRegex = Regex("""(\d{1,2})[-/月](\d{1,2})日?\s+(\d{1,2}):(\d{2})(?::(\d{2}))?""")
    private val relativeTimeRegex = Regex("""^(今天|昨天)\s+(\d{1,2}):(\d{2})(?::(\d{2}))?$""")

    private val rawTokensSplitHelperRegex = Regex("""\r?\n""")
    private val timeOnlyTodayRegex = Regex("""^(凌晨|早上|上午|中午|下午|晚上)?\s*(\d{1,2}):(\d{2})(?::(\d{2}))?$""")

    private val rowNoiseTokens = setOf(
        "零钱明细", "零钱通明细", "返回", "全部", "支出", "收入", "筛选", "按月查看",
        "余额", "元", "¥", "￥", "常见问题", "下载账单", "账单", "更多"
    )

    private val headerlessBlockedTokens = listOf(
        "账单详情", "当前状态", "交易单号", "商户单号", "微信支付凭证",
        "付款方式", "支付方式", "全部账单", "我的账单", "月账单", "账单列表",
        "收支统计", "收支分析", "支付成功", "付款成功", "转账成功", "收款成功",
        "请输入支付密码", "验证指纹", "待你确认收款", "待确认收款", "确认收款",
        "银行卡余额", "可用余额", "账户明细", "活期交易明细", "交易明细",
        "已自动入账", "撤销误记"
    )

    fun parse(
        event: RawAccessibilityEvent,
        zoneId: ZoneId = ZoneId.systemDefault(),
        captureSource: CaptureSource = CaptureSource.ACCESSIBILITY
    ): WalletDetailSyncBatch? {
        if (event.packageName != AccessibilityScreenParser.PACKAGE_WECHAT) return null

        val rawTokens = event.screenTexts
            .flatMap { it.replace('\u00A0', ' ').split(rawTokensSplitHelperRegex) }
            .flatMap { splitMergedDetailLine(it) }
            .map { normalizeDetailToken(it) }
            .filter { it.isNotEmpty() }
        if (rawTokens.size < 4) return null

        val isLqtDetail = rawTokens.any {
            it == "零钱通明细" || it.contains("零钱通收支明细") || it.contains("零钱通收益")
        }
        val hasExplicitHeader = isLqtDetail || rawTokens.any { it == "零钱明细" }
        if (!hasExplicitHeader && isBlockedForHeaderlessDetection(event.className, rawTokens)) {
            return null
        }

        val accountName = if (isLqtDetail) "微信零钱通" else "微信零钱"
        val tokens = mergeBalanceAndSignedTokens(rawTokens)

        val parsedRows = mutableListOf<ParsedTransaction>()
        var latestBalanceCents: Long? = null
        var latestBalanceAtMillis: Long? = null
        var rowsWithExplicitBalance = 0
        val usedIndices = HashSet<Int>()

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

            // Look in nearby window [i-3 .. i+3] for title, timestamp, and post-transaction balance,
            // never stealing tokens already claimed by a prior row!
            val titleMatch = findTitleNear(tokens, i, event.timestampMillis, zoneId, usedIndices)
            val timeMatch = findTimestampNear(tokens, i, event.timestampMillis, zoneId, usedIndices)
            val balanceMatch = findBalanceNear(
                tokens = tokens,
                amountIdx = i,
                requireExplicitWalletBalance = !hasExplicitHeader,
                usedIndices = usedIndices
            )

            // Require an actual timestamp in the row so we never mis-parse summary headers!
            if (timeMatch != null) {
                val title = titleMatch?.second ?: "微信零钱变动"
                val rowTimestamp = timeMatch.second
                val rowBalance = balanceMatch?.second

                usedIndices.add(i)
                titleMatch?.first?.let { usedIndices.add(it) }
                usedIndices.add(timeMatch.first)
                balanceMatch?.first?.let { usedIndices.add(it) }

                if (rowBalance != null) {
                    rowsWithExplicitBalance++
                }
                val txType = resolveType(sign, title)
                val merchant = cleanWalletDetailMerchant(title, txType)
                val note = if (title != merchant) title.take(60) else ""

                if (rowBalance != null && (latestBalanceAtMillis == null || rowTimestamp > latestBalanceAtMillis)) {
                    latestBalanceCents = rowBalance
                    latestBalanceAtMillis = rowTimestamp
                }
                val (transferFrom, transferTo) = resolveTransferLegs(sign, title, txType, accountName)

                parsedRows.add(
                    ParsedTransaction(
                        amountCents = amountCents,
                        type = txType,
                        platform = PaymentPlatform.WECHAT,
                        captureSource = captureSource,
                        merchant = merchant,
                        accountHint = accountName,
                        note = note,
                        balanceAfterCents = rowBalance,
                        occurredAtMillis = rowTimestamp,
                        confidence = 0.99f,
                        rawSummary = "零钱明细 | $title | $sign${MoneyFormat.formatYuan(amountCents, false)}",
                        originChannel = OriginChannels.WECHAT_WALLET_DETAIL,
                        transferFromAccount = transferFrom,
                        transferToAccount = transferTo
                    )
                )
            }
            i++
        }

        // When top 10.5% crop clipped the "零钱明细" ActionBar header (e.g., Kinda UIPageFragmentActivity OCR),
        // only accept the screen if at least one row explicitly pairs signed amount (+/-) + timestamp + "余额 <amount>".
        if (!hasExplicitHeader && rowsWithExplicitBalance == 0) return null

        if (parsedRows.isEmpty() && latestBalanceCents == null) return null
        return WalletDetailSyncBatch(
            accountName = accountName,
            transactions = parsedRows,
            latestBalanceCents = latestBalanceCents,
            latestBalanceAtMillis = latestBalanceAtMillis
        )
    }

    private fun splitMergedDetailLine(raw: String): List<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        // ML Kit OCR can occasionally merge a row's left & right columns into one horizontal line:
        // e.g. "11月27日 18:10 余额 180.50" or "扫二维码付款-给美宜佳 -12.50"
        inlineTimeAndBalanceRegex.matchEntire(trimmed)?.let { m ->
            val left = m.groupValues[1].trim()
            val right = m.groupValues[2].trim()
            if (left.isNotEmpty() && right.isNotEmpty()) {
                return listOf(left, right)
            }
        }
        inlineTitleAndSignedAmountRegex.matchEntire(trimmed)?.let { m ->
            val left = m.groupValues[1].trim()
            val right = m.groupValues[2].trim()
            // Never split a summary header like "支出 ¥100.00" or date strings
            if (left.isNotEmpty() && right.isNotEmpty() && !left.startsWith("支出") && !left.startsWith("收入")) {
                return listOf(left, right)
            }
        }
        return listOf(trimmed)
    }

    private fun normalizeDetailToken(raw: String): String {
        val unifiedMinus = unicodeLeadingMinusRegex.replace(raw.trim()) { "-${it.groupValues[1]}" }
        var s = AccessibilityScreenParser.normalizeOcrTextNoise(unifiedMinus)
        ocrBalanceWithORegex.matchEntire(s)?.let { m ->
            val num = m.groupValues[2]
            if (num.any { it.isDigit() } && (num.contains('O') || num.contains('o'))) {
                s = "${m.groupValues[1]}${num.replace('O', '0').replace('o', '0')}${m.groupValues[3]}"
            }
        }
        return s
    }

    private fun isBlockedForHeaderlessDetection(className: String, rawTokens: List<String>): Boolean {
        val clsLower = className.lowercase()
        if (clsLower.contains("webview") ||
            clsLower.contains("chatting") ||
            clsLower.contains("launcherui") ||
            clsLower.contains("luckymoney") ||
            clsLower.contains("remittance") ||
            clsLower.contains("collectmain") ||
            clsLower.contains("appbrand")
        ) {
            return true
        }
        if (rawTokens.any { it.endsWith("头像") }) return true
        if (rawTokens.any { it == "我的零钱" } && rawTokens.any { it == "充值" || it == "提现" }) {
            return true
        }
        if (headerlessBlockedTokens.any { blocker -> rawTokens.any { it.contains(blocker) } }) {
            return true
        }
        return false
    }

    private fun mergeBalanceAndSignedTokens(raw: List<String>): List<String> {
        val out = ArrayList<String>(raw.size)
        var i = 0
        while (i < raw.size) {
            val cur = raw[i]
            val next = raw.getOrNull(i + 1)
            if ((cur == "余额" || cur == "余额:" || cur == "余额：" || cur == "零钱余额") &&
                next != null && WeChatBalanceParser.parseBalanceAllowZeroCents(next) != null
            ) {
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

    private fun findTitleNear(
        tokens: List<String>,
        amountIdx: Int,
        referenceMillis: Long,
        zoneId: ZoneId,
        usedIndices: Set<Int>
    ): Pair<Int, String>? {
        val backwardMin = findRowBoundaryBackward(tokens, amountIdx, maxSteps = 3, usedIndices = usedIndices)
        val forwardMax = findRowBoundaryForward(tokens, amountIdx, maxSteps = 1, usedIndices = usedIndices)
        val candidates = listOf(amountIdx - 1, amountIdx - 2, amountIdx - 3, amountIdx + 1)
            .filter { it in backwardMin..forwardMax && it !in usedIndices }
        for (idx in candidates) {
            val t = tokens.getOrNull(idx)?.trim() ?: continue
            if (t.isEmpty() || t in rowNoiseTokens) continue
            if (signedAmountRegex.matches(t) || balanceTokenRegex.matches(t)) continue
            if (parseRowTimestamp(t, referenceMillis, zoneId) != null) continue
            if (t.matches(Regex("""^\d{4}年\d{1,2}月$"""))) continue
            if (t.startsWith("支出") || t.startsWith("收入")) continue
            return Pair(idx, t)
        }
        return null
    }

    private fun findTimestampNear(
        tokens: List<String>,
        amountIdx: Int,
        referenceMillis: Long,
        zoneId: ZoneId,
        usedIndices: Set<Int>
    ): Pair<Int, Long>? {
        // Check distance-1 neighbors first (handles both [Title, Amount, Time] and [Title, Time, Amount]),
        // and NEVER cross another row's signed amount or already-consumed tokens!
        val forwardMax = findRowBoundaryForward(tokens, amountIdx, maxSteps = 3, usedIndices = usedIndices)
        val backwardMin = findRowBoundaryBackward(tokens, amountIdx, maxSteps = 2, usedIndices = usedIndices)
        val searchOrder = listOf(amountIdx + 1, amountIdx - 1, amountIdx + 2, amountIdx - 2, amountIdx + 3)
            .filter { it in backwardMin..forwardMax && it !in usedIndices }
        for (idx in searchOrder) {
            val t = tokens.getOrNull(idx) ?: continue
            parseRowTimestamp(t, referenceMillis, zoneId)?.let { return Pair(idx, it) }
        }
        return null
    }

    private fun findBalanceNear(
        tokens: List<String>,
        amountIdx: Int,
        requireExplicitWalletBalance: Boolean = false,
        usedIndices: Set<Int> = emptySet()
    ): Pair<Int, Long>? {
        val forwardMax = findRowBoundaryForward(tokens, amountIdx, maxSteps = 3, usedIndices = usedIndices)
        val backwardMin = findRowBoundaryBackward(tokens, amountIdx, maxSteps = 1, usedIndices = usedIndices)
        val searchOrder = listOf(amountIdx + 2, amountIdx + 1, amountIdx + 3, amountIdx - 1)
            .filter { it in backwardMin..forwardMax && it !in usedIndices }
        for (idx in searchOrder) {
            val t = tokens.getOrNull(idx) ?: continue
            if (requireExplicitWalletBalance) {
                explicitWalletBalanceTokenRegex.matchEntire(t)?.let { m ->
                    WeChatBalanceParser.parseBalanceAllowZeroCents(m.groupValues[1])?.let { return Pair(idx, it) }
                }
            } else {
                balanceTokenRegex.matchEntire(t)?.let { m ->
                    WeChatBalanceParser.parseBalanceAllowZeroCents("¥${m.groupValues[1]}")?.let { return Pair(idx, it) }
                }
            }
        }
        return null
    }

    private fun findRowBoundaryForward(
        tokens: List<String>,
        amountIdx: Int,
        maxSteps: Int,
        usedIndices: Set<Int>
    ): Int {
        var bound = amountIdx
        val limit = minOf(tokens.lastIndex, amountIdx + maxSteps)
        for (idx in (amountIdx + 1)..limit) {
            if (idx in usedIndices || signedAmountRegex.matches(tokens[idx])) break
            bound = idx
        }
        return bound
    }

    private fun findRowBoundaryBackward(
        tokens: List<String>,
        amountIdx: Int,
        maxSteps: Int,
        usedIndices: Set<Int>
    ): Int {
        var bound = amountIdx
        val limit = maxOf(0, amountIdx - maxSteps)
        for (idx in (amountIdx - 1) downTo limit) {
            if (idx in usedIndices || signedAmountRegex.matches(tokens[idx])) break
            bound = idx
        }
        return bound
    }

    private fun resolveType(sign: String, title: String): TransactionType {
        if (sign == "+" && (title.contains("退款") || title.contains("退回") || title.contains("退还"))) {
            return TransactionType.REFUND
        }
        if (title.contains("提现") || title.contains("充值") || title.contains("零钱通转") || title.contains("转入零钱通") || title.contains("零钱通转出")) {
            return TransactionType.TRANSFER
        }
        return if (sign == "+") TransactionType.INCOME else TransactionType.EXPENSE
    }

    private fun resolveTransferLegs(
        sign: String,
        title: String,
        type: TransactionType,
        accountName: String
    ): Pair<String, String> {
        if (type != TransactionType.TRANSFER) return "" to ""
        val isLqtMove = title.contains("零钱通")
        val peer = when {
            isLqtMove && accountName == "微信零钱" -> "微信零钱通"
            isLqtMove && accountName == "微信零钱通" -> "微信零钱"
            else -> ""
        }
        return if (sign == "-") accountName to peer else peer to accountName
    }

    private fun cleanWalletDetailMerchant(title: String, type: TransactionType): String {
        val cleaned = title
            .removePrefix("扫二维码付款-给")
            .removePrefix("扫二维码付款-")
            .removePrefix("扫码付款-给")
            .removePrefix("付款码支付-")
            .removePrefix("付款码-")
            .removePrefix("二维码收款-来自")
            .removePrefix("二维码收款-")
            .removePrefix("转账-转给")
            .removePrefix("转账-来自")
            .removePrefix("转账退还-")
            .removePrefix("转账-退还")
            .removePrefix("微信转账-")
            .removePrefix("微信红包-来自")
            .removePrefix("微信红包-发给")
            .removePrefix("微信红包-")
            .removePrefix("商户消费-")
            .trim()
        return cleaned.ifBlank {
            when (type) {
                TransactionType.INCOME -> "微信零钱收款"
                TransactionType.REFUND -> if (title.contains("红包")) "微信红包退款" else if (title.contains("转账")) "微信转账退还" else "微信退款"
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

        timeOnlyTodayRegex.matchEntire(t)?.let { m ->
            return runCatching {
                val period = m.groupValues[1]
                var hour = m.groupValues[2].toInt()
                val minute = m.groupValues[3].toInt()
                val second = m.groupValues[4].toIntOrNull() ?: 0
                if ((period == "下午" || period == "晚上") && hour in 1..11) hour += 12
                else if (period == "中午" && hour in 1..10) hour += 12
                else if (period == "凌晨" && hour == 12) hour = 0
                LocalDateTime.of(refDate.year, refDate.monthValue, refDate.dayOfMonth, hour, minute, second)
                    .atZone(zoneId).toInstant().toEpochMilli()
            }.getOrNull()
        }

        return null
    }
}
