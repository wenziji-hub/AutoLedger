package com.moneyremember.engine.importer

import com.moneyremember.engine.dedup.TransactionDeduplicator
import com.moneyremember.engine.model.BillImportParseResult
import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.CategoryRule
import com.moneyremember.engine.model.DeduplicationDecision
import com.moneyremember.engine.model.ExistingRecordSnapshot
import com.moneyremember.engine.model.MoneyFormat
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.ReconciliationReport
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.AmountExtractor
import com.moneyremember.engine.rules.AutoCategorizer
import java.nio.charset.Charset
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object BillCsvImporter {

    private val dateFormatters = listOf(
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
        DateTimeFormatter.ofPattern("yyyy/M/d H:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy/M/d H:mm")
    )

    fun decodeBytesSmart(bytes: ByteArray): String {
        // UTF-8 BOM check
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        val utf8Text = String(bytes, Charsets.UTF_8)
        // Alipay official CSV exports are typically GBK/GB18030 encoded; if UTF-8 yields replacement chars or lacks Chinese headers, fall back to GB18030
        val hasReplacementChar = utf8Text.contains('\uFFFD')
        val looksLikeChineseBill = utf8Text.contains("交易时间") || utf8Text.contains("微信支付") || utf8Text.contains("支付宝")
        if (!hasReplacementChar && looksLikeChineseBill) {
            return utf8Text
        }
        return try {
            String(bytes, Charset.forName("GB18030"))
        } catch (_: Exception) {
            utf8Text
        }
    }

    fun parseCsv(
        csvContent: String,
        customRules: List<CategoryRule> = emptyList(),
        zoneId: ZoneId = ZoneId.of("Asia/Shanghai")
    ): BillImportParseResult {
        val lines = csvContent
            .removePrefix("\uFEFF")
            .lineSequence()
            .map { it.trimEnd('\r') }
            .toList()

        val headerIndex = lines.indexOfFirst { line ->
            line.contains("交易时间") && (line.contains("金额") || line.contains("收/支"))
        }
        if (headerIndex < 0) {
            return BillImportParseResult(
                sourceLabel = "未识别账单格式",
                parsedTransactions = emptyList(),
                skippedRows = lines.size,
                failedRows = 0
            )
        }

        val headers = splitCsvRow(lines[headerIndex]).map { it.trim() }
        val isWeChat = lines.take(headerIndex + 1).any { it.contains("微信支付") } ||
            (headers.any { it.contains("交易类型") } && headers.any { it.contains("支付方式") })
        val isAlipay = !isWeChat && (
            lines.take(headerIndex + 1).any { it.contains("支付宝") } ||
                headers.any { it.contains("收/付款方式") || it.contains("交易分类") || it.contains("交易订单号") }
            )

        val platform = when {
            isWeChat -> PaymentPlatform.WECHAT
            isAlipay -> PaymentPlatform.ALIPAY
            else -> PaymentPlatform.OTHER
        }
        val sourceLabel = when (platform) {
            PaymentPlatform.WECHAT -> "微信支付官方账单"
            PaymentPlatform.ALIPAY -> "支付宝官方账单"
            else -> "通用CSV账单"
        }

        val colTime = findColumn(headers, "交易时间")
        val colTypeDesc = findColumn(headers, "交易类型", "交易分类")
        val colCounterparty = findColumn(headers, "交易对方")
        val colGoods = findColumn(headers, "商品", "商品说明")
        val colDirection = findColumn(headers, "收/支")
        val colAmount = findColumn(headers, "金额(元)", "金额")
        val colPayMethod = findColumn(headers, "支付方式", "收/付款方式")
        val colStatus = findColumn(headers, "当前状态", "交易状态")
        val colTradeNo = findColumn(headers, "交易单号", "交易订单号", "交易号")

        val parsed = mutableListOf<ParsedTransaction>()
        var skipped = 0
        var failed = 0

        for (i in (headerIndex + 1) until lines.size) {
            val rawLine = lines[i].trim()
            if (rawLine.isEmpty() || rawLine.startsWith("---")) {
                skipped++
                continue
            }

            val cols = splitCsvRow(rawLine).map { it.trim().trim('\t') }
            val timeStr = cols.getOrNull(colTime).orEmpty()
            val amountStr = cols.getOrNull(colAmount).orEmpty()
            val directionStr = cols.getOrNull(colDirection).orEmpty()
            val statusStr = cols.getOrNull(colStatus).orEmpty()

            if (timeStr.isBlank() || amountStr.isBlank()) {
                skipped++
                continue
            }

            // Skip closed / failed orders
            if (statusStr.contains("关闭") || statusStr.contains("失败") || statusStr.contains("已撤销")) {
                skipped++
                continue
            }

            val timestamp = parseTimestamp(timeStr, zoneId)
            val amountCents = MoneyFormat.parseYuanToCents(amountStr)
            if (timestamp == null || amountCents == null) {
                failed++
                continue
            }

            val typeDesc = cols.getOrNull(colTypeDesc).orEmpty()
            val counterparty = cols.getOrNull(colCounterparty).orEmpty()
            val goods = cols.getOrNull(colGoods).orEmpty()
            val payMethod = cols.getOrNull(colPayMethod).orEmpty()
            val tradeNo = cols.getOrNull(colTradeNo)?.trim()?.takeIf { it.isNotBlank() && it != "/" }

            val txType = resolveDirection(directionStr, statusStr, typeDesc, goods)
            if (txType == null) {
                skipped++
                continue
            }

            val merchant = when {
                counterparty.isNotBlank() && counterparty != "/" -> counterparty
                goods.isNotBlank() && goods != "/" -> goods
                typeDesc.isNotBlank() -> typeDesc
                else -> sourceLabel
            }.take(36)

            val accountHint = payMethod
                .takeIf { it.isNotBlank() && it != "/" }
                ?: if (platform == PaymentPlatform.WECHAT) "微信零钱" else "支付宝"

            val rawTx = ParsedTransaction(
                amountCents = amountCents,
                type = txType,
                platform = platform,
                captureSource = CaptureSource.BILL_IMPORT,
                merchant = merchant,
                accountHint = accountHint,
                note = if (goods.isNotBlank() && goods != "/" && goods != merchant) goods.take(60) else "",
                tradeNo = tradeNo,
                cardTail = AmountExtractor.extractCardTail(accountHint),
                occurredAtMillis = timestamp,
                confidence = 1.0f,
                rawSummary = "$timeStr | $merchant | $amountStr".take(160),
                originChannel = OriginChannels.billImport(platform)
            )
            val category = AutoCategorizer.categorize(rawTx, customRules)
            parsed.add(rawTx.copy(category = category))
        }

        return BillImportParseResult(
            sourceLabel = sourceLabel,
            parsedTransactions = parsed,
            skippedRows = skipped,
            failedRows = failed
        )
    }

    fun reconcile(
        parseResult: BillImportParseResult,
        existingRecords: List<ExistingRecordSnapshot>
    ): ReconciliationReport {
        val workingSnapshots = existingRecords.toMutableList()
        val toInsert = mutableListOf<ParsedTransaction>()
        val toMerge = mutableListOf<DeduplicationDecision.MergeWithExisting>()
        var duplicatesSkipped = 0

        for (tx in parseResult.parsedTransactions) {
            when (val decision = TransactionDeduplicator.evaluate(
                candidate = tx,
                existingRecords = workingSnapshots,
                windowMillis = TransactionDeduplicator.BILL_RECONCILE_WINDOW_MILLIS
            )) {
                is DeduplicationDecision.InsertNew -> {
                    toInsert.add(decision.transaction)
                    // Add virtual snapshot so duplicate rows inside the same CSV won't double-insert
                    workingSnapshots.add(
                        ExistingRecordSnapshot(
                            id = -(toInsert.size.toLong()),
                            amountCents = tx.amountCents,
                            type = tx.type,
                            platform = tx.platform,
                            merchant = tx.merchant,
                            accountHint = tx.accountHint,
                            tradeNo = tx.tradeNo,
                            cardTail = tx.cardTail,
                            occurredAtMillis = tx.occurredAtMillis,
                            sources = setOf(CaptureSource.BILL_IMPORT),
                            originChannels = setOf(tx.originChannel).filter { it.isNotBlank() }.toSet()
                        )
                    )
                }
                is DeduplicationDecision.MergeWithExisting -> {
                    val existingIdx = workingSnapshots.indexOfFirst { it.id == decision.existingId }
                    if (existingIdx >= 0) {
                        val old = workingSnapshots[existingIdx]
                        workingSnapshots[existingIdx] = old.copy(
                            type = decision.mergedType ?: old.type,
                            platform = decision.mergedPlatform ?: old.platform,
                            merchant = decision.mergedMerchant,
                            accountHint = decision.mergedAccountHint,
                            tradeNo = decision.mergedTradeNo,
                            cardTail = decision.mergedCardTail,
                            balanceAfterCents = decision.mergedBalanceAfterCents,
                            sources = old.sources + decision.addedSource,
                            originChannels = old.originChannels + setOf(decision.addedOriginChannel).filter { it.isNotBlank() }
                        )
                    }
                    if (decision.existingId > 0) {
                        toMerge.add(decision)
                    } else {
                        duplicatesSkipped++
                    }
                }
                is DeduplicationDecision.IgnoreDuplicate -> {
                    duplicatesSkipped++
                }
            }
        }

        return ReconciliationReport(
            sourceLabel = parseResult.sourceLabel,
            toInsert = toInsert,
            toMerge = toMerge,
            duplicatesSkipped = duplicatesSkipped,
            ignoredRows = parseResult.skippedRows + parseResult.failedRows
        )
    }

    private fun resolveDirection(
        direction: String,
        status: String,
        typeDesc: String,
        goods: String
    ): TransactionType? {
        val combined = "$direction $status $typeDesc $goods"
        if (combined.contains("退款") || status.contains("已全额退款")) {
            return TransactionType.REFUND
        }
        return when {
            direction.contains("支出") -> TransactionType.EXPENSE
            direction.contains("收入") -> TransactionType.INCOME
            direction.contains("不计收支") || direction == "/" || direction.isBlank() -> {
                if (combined.contains("提现") || combined.contains("充值") ||
                    combined.contains("零钱通") || combined.contains("余额宝") ||
                    combined.contains("还款") || combined.contains("转入") || combined.contains("转出")
                ) {
                    TransactionType.TRANSFER
                } else {
                    null
                }
            }
            else -> null
        }
    }

    private fun findColumn(headers: List<String>, vararg names: String): Int {
        for (name in names) {
            val exact = headers.indexOfFirst { it == name }
            if (exact >= 0) return exact
        }
        for (name in names) {
            val partial = headers.indexOfFirst { it.contains(name) }
            if (partial >= 0) return partial
        }
        return -1
    }

    private fun parseTimestamp(raw: String, zoneId: ZoneId): Long? {
        val cleaned = raw.trim()
        for (formatter in dateFormatters) {
            try {
                return LocalDateTime.parse(cleaned, formatter).atZone(zoneId).toInstant().toEpochMilli()
            } catch (_: Exception) {
                // try next pattern
            }
        }
        return null
    }

    internal fun splitCsvRow(line: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' -> {
                    if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                        current.append('"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                c == ',' && !inQuotes -> {
                    result.add(current.toString())
                    current.clear()
                }
                else -> current.append(c)
            }
            i++
        }
        result.add(current.toString())
        return result
    }
}
