package com.moneyremember.engine.parser

import com.moneyremember.engine.model.MoneyFormat

object AmountExtractor {

    // "余额为人民币401.15元" / "余额：人民币401.15" are balance clauses too; "余额宝" is a product name, not a balance.
    private val balanceClauseRegex = Regex(
        """(?:当前|可用|活期|账户|卡内|账面|交易后)?余额(?!宝)(?:为|约)?[:：\s]*(?:人民币|RMB|CNY)?[:：\s]*[¥￥]?\s*\d[\d,]*(?:\.\d{1,2})?\s*元?"""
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
        """(?:收款|收钱|付款|支付|转账|到账|消费|扣款|支出|收入|退款|退还|金额|存入|转入|入账|汇入|取款|转出|提现)[:：\s]*(\d{1,3}(?:,\d{3})*\.\d{1,2}|\d+\.\d{1,2})"""
    )

    private val standaloneAmountRegex = Regex(
        """^\s*(?:([+-])\s*[¥￥]?|[¥￥]\s*([+-]?))?\s*(\d{1,3}(?:,\d{3})*(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)\s*元?\s*$"""
    )

    private val balanceValueRegex = Regex(
        """(?:当前|可用|活期|账户|卡内|账面|交易后)?余额(?!宝)(?:为|约)?[:：\s]*(?:人民币|RMB|CNY)?[:：\s]*[¥￥]?\s*(\d[\d,]*(?:\.\d{1,2})?)\s*元?"""
    )

    private val explicitKeywordTailRegex = Regex(
        """(?:尾号(?:为|是)?|卡号(?:尾号)?\**|账户(?:尾号)?\**)\s*(?:[（(](\d{4})[)）]|(?<![（(\d])(\d{4})(?!\d|[年\-/.元:号店层栋楼座室)）]))"""
    )

    private val maskedCardTailRegex = Regex("""\*{2,4}(\d{4})(?!\d)""")

    private val cardTypeParenTailRegex = Regex(
        """(?:储蓄卡|信用卡|借记卡|银行卡|龙卡|一卡通|金葵花卡|白金卡|普卡|卡)\s*[（(](\d{4})[)）]"""
    )

    private val bankParenTailRegex = Regex(
        """(?:银行|招行|工行|建行|农行|中行|交行|邮储|工银|农银|建银|中银|广发|浦发|中信|平安|民生|兴业|光大|华夏)\s*(?:储蓄卡|信用卡|借记卡|银行卡|卡)?\s*[（(](\d{4})[)）]"""
    )

    private val bankBareTailRegex = Regex(
        """(?:银行(?:储蓄卡|信用卡|借记卡|银行卡)?|储蓄卡|信用卡|借记卡|银行卡|龙卡|一卡通)\s*(?<![（(\d])(\d{4})(?!\d|[年\-/.元:号店层栋楼座室)）])"""
    )

    private val standaloneAccountTailRegex = Regex("""^[^\s(（]{2,12}[（(](\d{4})[)）]$""")

    private val tradeNoRegex = Regex(
        """(?:交易单号|商户单号|订单号|流水号|交易号)[:：\s]*([0-9A-Za-z_-]{16,40})"""
    )

    // Ordered longest-first so "中国工商银行" matches before "工商银行" at the same offset.
    private val knownBankNames = listOf(
        "中国邮政储蓄银行", "中国工商银行", "中国建设银行", "中国农业银行",
        "深圳农商银行", "上海农商银行", "北京农商银行", "广州农商银行", "成都农商银行",
        "农村商业银行", "招商银行", "工商银行", "建设银行", "农业银行", "中国银行",
        "交通银行", "邮储银行", "平安银行", "中信银行", "浦发银行", "兴业银行",
        "民生银行", "光大银行", "广发银行", "华夏银行", "北京银行", "上海银行",
        "宁波银行", "江苏银行", "网商银行", "微众银行", "浙商银行", "杭州银行",
        "南京银行", "成都银行", "重庆银行", "苏州银行", "徽商银行", "广州银行",
        "农商银行", "建行龙卡"
    )

    private val bankAbbreviationMap = linkedMapOf(
        "招行" to "招商银行",
        "工行" to "工商银行",
        "工银" to "工商银行",
        "建行" to "建设银行",
        "建银" to "建设银行",
        "农行" to "农业银行",
        "农银" to "农业银行",
        "中行" to "中国银行",
        "中银" to "中国银行",
        "交行" to "交通银行",
        "邮储" to "邮储银行",
        "广发" to "广发银行",
        "浦发" to "浦发银行",
        "中信" to "中信银行",
        "平安" to "平安银行",
        "民生" to "民生银行",
        "兴业" to "兴业银行",
        "光大" to "光大银行",
        "华夏" to "华夏银行"
    )

    private val genericBankNameRegex = Regex("""([\u4e00-\u9fa5]{2,8}银行)""")
    private val bankLeadingFillerRegex = Regex(
        """^(?:.*?(?:提现至|到账至|退回至|退回到|转入|转出|使用|通过|绑定|扣款|付款|支付|消费|您的|元至|至|向|给|为|从|由|在|于|您|的|元))(?=[\u4e00-\u9fa5]{2,}银行$)"""
    )
    private val merchantPrefixBeforeBankRegex = Regex(
        """(?:收款方|商户名称|商户全称|商户|商家|付款方|付款人)[:：\s]*$"""
    )
    private val sourceMarkerBeforeBankRegex = Regex(
        """(?:使用|通过|从|由|(?:付款方式|支付方式|扣款账户|支付账户)[:：\s]*)$"""
    )
    private val precedingTailRegex = Regex(
        """(?:尾号(?:为|是)?|卡号(?:尾号)?\**|账户(?:尾号)?\**|\*{2,4})\s*[（(]?(\d{4})[)）]?\s*(?:的)?\s*$"""
    )
    private val merchantOrgSuffixRegex = Regex(
        """^(?:信用卡)?(?:中心|食堂|物业|网点|营业厅|支行|分行|大厦|商城|超市|酒店|医院|学校)"""
    )
    private val immediateCardTypeRegex = Regex("""^(储蓄卡|信用卡|借记卡|银行卡)(?!中心)""")
    private val immediateCardTailRegex = Regex(
        """^(?:储蓄卡|信用卡|借记卡|银行卡|龙卡|一卡通|卡)?\s*(?:的)?\s*(?:尾号(?:为|是)?|卡号(?:尾号)?|账户(?:尾号)?|\*{2,4})?\s*(?:[（(](\d{4})[)）]|(?<![（(\d])(\d{4})(?!\d|[年\-/.元:号店层栋楼座室)）]))"""
    )
    private val bankClauseCardTypeRegex = Regex(
        """^(?:尾号(?:为|是)?\s*\d{4}|\*{2,4}\d{4}|[（(]\d{4}[)）]|的|\s){0,12}(储蓄卡|信用卡|借记卡|银行卡)(?!中心)"""
    )
    private val bankActionAfterRegex = Regex(
        """^(?:消费|支出|扣款|扣费|付款|支付|入账|到账|收入|退款|退回|动账|交易|账单|提醒|通知|快捷支付|网上支付|刷卡|POS|转账|转出|转入|提现|充值|您|于|在|通过|账户|卡|(?:\d{1,2}月\d{1,2}日)|[:：,，。；;！!）)】\]])"""
    )
    private val standaloneCardTypeRegex = Regex("""(储蓄卡|信用卡|借记卡)(?!中心)""")
    private val bankCardTail4Regex = Regex("""\d{4}""")
    private val dateLikeCandidateRegex = Regex(
        """^(?:\d{4}[年\-/]\d{1,2}|\d{1,2}月\d{1,2}日|\d{1,2}:\d{2}|(?:今日|今天|昨日|昨天)\d{1,2}:\d{2})"""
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
        return extractExplicitCardTail(text, allowStandaloneAccount = true)
    }

    /**
     * Extracts a normalized bank/card account hint from WeChat / Alipay / wallet notifications, supporting:
     * - Standard form: "招商银行储蓄卡(1234)", "招商银行(1234)"
     * - "尾号" bridge form: "招商银行尾号1234消费35.00元", "招商银行尾号为1234的储蓄卡", "招商银行储蓄卡尾号1234"
     * - Masked or bare 4-digit tail: "招商银行信用卡****1234", "招商银行信用卡1234"
     * - Tail-before-bank form: "您尾号1234的招商银行信用卡消费35.00元"
     * - Common bank abbreviations: "招行信用卡", "建行储蓄卡", "农行尾号1234", "邮储信用卡"
     * - Tail-less bank/card alerts: "招商银行信用卡消费35.00元", "招商银行 您在支付宝消费35.00元", "信用卡消费35.00元"
     * - Multi-bank disambiguation: prefers explicit source markers ("使用"/"从"/"通过") and left-to-right order
     *   without grafting another bank's card tail onto the source bank.
     * While rejecting bank-named merchants ("向中国银行食堂付款", "向招行信用卡中心付款", "向中国银行1008号网点付款")
     * and credit-card repayment targets ("向招商银行信用卡(1234)还款").
     */
    fun extractBankAccountHint(text: String): String? {
        val rawMentions = collectBankMentions(text)
        val hasMultipleBanks = rawMentions.size > 1

        val candidates = rawMentions.mapNotNull { mention ->
            tryBuildBankAccountHint(
                text = text,
                start = mention.start,
                end = mention.end,
                rawBankName = mention.rawName,
                isAbbreviation = mention.isAbbreviation,
                allowGlobalTailFallback = !hasMultipleBanks
            )
        }

        // Prefer explicit payment-source context ("使用"/"从"/"通过"/"付款方式") over neutral/destination mentions,
        // breaking ties left-to-right by text position.
        candidates.minWithOrNull(compareBy<BankAccountCandidate>({ it.priority }, { it.start }))?.let {
            return it.hint
        }

        // Fallback for bank-less card alerts (e.g. "服务通知 信用卡消费35.00元", "服务通知 您尾号1234储蓄卡支出35.00元"),
        // stripping repayment target clauses so "使用零钱向招商银行信用卡(1234)还款" never resurrects the target card.
        val textWithoutRepay = text
            .replace(Regex("""(?:向|给|为)[^\s,，。；;]{0,24}?还款"""), "")
            .replace("信用卡还款", "")
        val explicitTail = extractExplicitCardTail(textWithoutRepay, allowStandaloneAccount = false)
        val standaloneCardType = standaloneCardTypeRegex.find(textWithoutRepay)?.groupValues?.getOrNull(1)
        if (standaloneCardType != null) {
            return if (explicitTail != null) "$standaloneCardType($explicitTail)" else standaloneCardType
        }
        if (explicitTail != null && !textWithoutRepay.contains("亲属卡") && !textWithoutRepay.contains("亲情卡")) {
            return "银行卡($explicitTail)"
        }

        return null
    }

    private data class BankMention(
        val start: Int,
        val end: Int,
        val rawName: String,
        val isAbbreviation: Boolean
    )

    private data class BankAccountCandidate(
        val start: Int,
        val priority: Int,
        val hint: String
    )

    private fun collectBankMentions(text: String): List<BankMention> {
        val mentions = mutableListOf<BankMention>()
        val coveredRanges = mutableListOf<IntRange>()

        fun overlapsCovered(range: IntRange): Boolean =
            coveredRanges.any { it.first <= range.last && range.first <= it.last }

        // 1. Known full bank names (longest-first so "中国工商银行" beats "工商银行" at same span)
        for (bank in knownBankNames) {
            var searchFrom = 0
            while (searchFrom < text.length) {
                val start = text.indexOf(bank, searchFrom)
                if (start < 0) break
                val end = start + bank.length
                searchFrom = end
                val range = start until end
                if (overlapsCovered(range)) continue
                coveredRanges.add(range)
                mentions.add(BankMention(start, end, bank, isAbbreviation = false))
            }
        }

        // 2. Regional/unlisted banks matching "XX银行"
        for (match in genericBankNameRegex.findAll(text)) {
            val rawName = match.groupValues[1]
            val rawStart = match.range.first
            val rawEnd = match.range.last + 1
            val cleanedName = bankLeadingFillerRegex.replace(rawName, "")
            val adjustedStart = rawStart + (rawName.length - cleanedName.length)
            val range = adjustedStart until rawEnd
            if (cleanedName.length < 3) continue
            if (overlapsCovered(range)) continue
            coveredRanges.add(range)
            mentions.add(BankMention(adjustedStart, rawEnd, cleanedName, isAbbreviation = false))
        }

        // 3. Common 2-char bank abbreviations ("招行", "建行", "农行", "工行", "邮储", etc.)
        for (abbr in bankAbbreviationMap.keys) {
            var searchFrom = 0
            while (searchFrom < text.length) {
                val start = text.indexOf(abbr, searchFrom)
                if (start < 0) break
                val end = start + abbr.length
                searchFrom = end
                val range = start until end
                if (overlapsCovered(range)) continue
                coveredRanges.add(range)
                mentions.add(BankMention(start, end, abbr, isAbbreviation = true))
            }
        }

        return mentions.sortedBy { it.start }
    }

    private fun extractExplicitCardTail(text: String, allowStandaloneAccount: Boolean = false): String? {
        explicitKeywordTailRegex.find(text)?.let { match ->
            val tail = match.groupValues[1].ifEmpty { match.groupValues[2] }
            if (isValidCardTail(text, tail)) return tail
        }
        maskedCardTailRegex.find(text)?.let { match ->
            val tail = match.groupValues[1]
            if (isValidCardTail(text, tail)) return tail
        }
        cardTypeParenTailRegex.find(text)?.let { match ->
            val tail = match.groupValues[1]
            if (isValidCardTail(text, tail)) return tail
        }
        bankParenTailRegex.findAll(text).forEach { match ->
            val tail = match.groupValues[1]
            val before = text.substring(0, match.range.first).trimEnd()
            val hasExplicitCardType = match.value.contains("储蓄卡") ||
                match.value.contains("信用卡") ||
                match.value.contains("借记卡") ||
                match.value.contains("银行卡") ||
                match.value.contains("卡")
            // Reject merchant branch codes like "向中国银行(1008)付款" when no card type keyword is present
            if (!hasExplicitCardType && isPrecededByMerchantOnlyMarker(before)) return@forEach
            if (isValidCardTail(text, tail)) return tail
        }
        bankBareTailRegex.findAll(text).forEach { match ->
            val tail = match.groupValues[1]
            val before = text.substring(0, match.range.first).trimEnd()
            val hasExplicitCardType = match.value.contains("储蓄卡") ||
                match.value.contains("信用卡") ||
                match.value.contains("借记卡") ||
                match.value.contains("银行卡") ||
                match.value.contains("龙卡") ||
                match.value.contains("一卡通")
            if (!hasExplicitCardType && isPrecededByMerchantOnlyMarker(before)) return@forEach
            if (isValidCardTail(text, tail)) return tail
        }
        if (allowStandaloneAccount) {
            val trimmed = text.trim()
            standaloneAccountTailRegex.matchEntire(trimmed)?.let { match ->
                val tail = match.groupValues[1]
                if (!trimmed.contains("店") && !trimmed.contains("号") && isValidCardTail(trimmed, tail)) {
                    return tail
                }
            }
        }
        return null
    }

    private fun isValidCardTail(text: String, tail: String): Boolean {
        if (tail.length != 4) return false
        return !text.contains("${tail}年") && !text.contains("$tail-") && !text.contains("$tail/")
    }

    private fun isPrecededByMerchantOnlyMarker(before: String): Boolean {
        val cleanBefore = before.trimEnd()
        val match = Regex("""(?:向|在|于|(?:收款方|商户名称|商户全称|商户|商家|付款方|付款人)[:：\s]*)([\u4e00-\u9fa5]{0,6})$""")
            .find(cleanBefore) ?: return false
        val bankPrefix = match.groupValues[1]
        return !bankPrefix.contains("使用") &&
            !bankPrefix.contains("通过") &&
            !bankPrefix.contains("从") &&
            !bankPrefix.contains("由") &&
            !bankPrefix.contains("至") &&
            !bankPrefix.contains("卡")
    }

    fun isBankCardMerchantPlaceholder(candidate: String): Boolean {
        val trimmed = candidate.trim()
        if (trimmed.isEmpty()) return false
        return trimmed.endsWith("银行") ||
            trimmed.endsWith("储蓄卡") ||
            trimmed.endsWith("信用卡") ||
            trimmed.endsWith("借记卡") ||
            trimmed.endsWith("银行卡") ||
            trimmed.contains("尾号") ||
            ((trimmed.contains("银行") || trimmed.contains("储蓄卡") || trimmed.contains("信用卡") || trimmed.contains("借记卡")) &&
                bankCardTail4Regex.containsMatchIn(trimmed))
    }

    fun isDateLikeMerchantCandidate(candidate: String): Boolean {
        val trimmed = candidate.trim()
        if (trimmed.isEmpty()) return false
        return dateLikeCandidateRegex.containsMatchIn(trimmed)
    }

    private fun tryBuildBankAccountHint(
        text: String,
        start: Int,
        end: Int,
        rawBankName: String,
        isAbbreviation: Boolean,
        allowGlobalTailFallback: Boolean
    ): BankAccountCandidate? {
        val before = text.substring(0, start).trimEnd()
        val rawAfter = text.substring(end)
        val isBracketedHeader = (before.endsWith("【") || before.endsWith("[")) &&
            (rawAfter.startsWith("】") || rawAfter.startsWith("]"))
        val after = rawAfter.trimStart('】', ']', ' ', '\t', '的')

        // Reject bank-named organizations/branches ("招商银行信用卡中心", "中国银行食堂", "中国银行网点")
        if (merchantOrgSuffixRegex.containsMatchIn(after)) {
            return null
        }

        val precededByMerchantMarker = before.endsWith("向") ||
            before.endsWith("给") ||
            before.endsWith("为") ||
            before.endsWith("在") ||
            before.endsWith("于") ||
            merchantPrefixBeforeBankRegex.containsMatchIn(before)

        val precededBySourceMarker = sourceMarkerBeforeBankRegex.containsMatchIn(before)

        val bankAlreadyImpliesCreditCard = rawBankName.endsWith("信用卡") || rawBankName.endsWith("龙卡")
        val immediateCardType = immediateCardTypeRegex.find(after)?.groupValues?.getOrNull(1)
        val immediateTailMatch = immediateCardTailRegex.find(after)
        val immediateTail = immediateTailMatch?.let { m ->
            m.groupValues[1].ifEmpty { m.groupValues[2] }
        }?.takeIf { isValidCardTail(text, it) }
        val precedingTail = precedingTailRegex.find(before)?.groupValues?.getOrNull(1)
            ?.takeIf { isValidCardTail(text, it) }

        // Reject credit-card repayment targets ("向招商银行信用卡还款500元", "为招商银行信用卡(1234)还款500元")
        val afterWindow = after.take(18)
        val isRepaymentTarget = precededByMerchantMarker && afterWindow.contains("还款")
        if (isRepaymentTarget) {
            return null
        }

        // For 2-char abbreviations ("平安", "招行", "建行", "农行"), require explicit card type or adjacent tail
        // so normal words like "平安夜" or "民生路" never false-positive.
        if (isAbbreviation && immediateCardType == null && immediateTail == null && precedingTail == null) {
            return null
        }

        val hasExplicitCardOrTailKeyword = bankAlreadyImpliesCreditCard ||
            immediateCardType != null ||
            (immediateTailMatch != null && (
                immediateTailMatch.value.contains("尾号") ||
                    immediateTailMatch.value.contains("卡号") ||
                    immediateTailMatch.value.contains("账户") ||
                    immediateTailMatch.value.contains("**") ||
                    immediateTailMatch.value.contains("卡")
                ))
        val hasImmediateCardOrTail = if (precededByMerchantMarker) {
            hasExplicitCardOrTailKeyword
        } else {
            bankAlreadyImpliesCreditCard || immediateCardType != null || immediateTail != null
        }
        val hasBankActionAfter = after.isEmpty() || bankActionAfterRegex.containsMatchIn(after)

        val isAccountContext = when {
            hasImmediateCardOrTail -> true
            precedingTail != null && (!precededByMerchantMarker || hasBankActionAfter) -> true
            !precededByMerchantMarker && (hasBankActionAfter || isBracketedHeader) -> true
            else -> false
        }
        if (!isAccountContext) return null

        val normalizedBank = normalizeBankName(rawBankName)
        val cardType = if (normalizedBank.contains("信用卡")) {
            ""
        } else {
            val detected = immediateCardType
                ?: bankClauseCardTypeRegex.find(after)?.groupValues?.getOrNull(1)
                ?: standaloneCardTypeRegex.find(after.take(24).replace("信用卡还款", ""))?.groupValues?.getOrNull(1)
            if (detected == "银行卡" && normalizedBank.endsWith("银行")) "" else detected.orEmpty()
        }

        val tail = immediateTail
            ?: precedingTail
            ?: if (allowGlobalTailFallback) extractExplicitCardTail(text, allowStandaloneAccount = false) else null
        val hint = if (tail != null) "$normalizedBank$cardType($tail)" else "$normalizedBank$cardType"
        val priority = when {
            precededBySourceMarker -> 0
            !precededByMerchantMarker -> 1
            else -> 2
        }
        return BankAccountCandidate(start = start, priority = priority, hint = hint)
    }

    private fun normalizeBankName(raw: String): String {
        bankAbbreviationMap[raw]?.let { return it }
        return when (raw) {
            "中国工商银行" -> "工商银行"
            "中国建设银行" -> "建设银行"
            "中国农业银行" -> "农业银行"
            "中国邮政储蓄银行" -> "邮储银行"
            "建行龙卡" -> "建设银行信用卡"
            else -> raw
        }
    }

    fun extractTradeNo(text: String): String? {
        return tradeNoRegex.find(text)?.groupValues?.getOrNull(1)
    }
}
