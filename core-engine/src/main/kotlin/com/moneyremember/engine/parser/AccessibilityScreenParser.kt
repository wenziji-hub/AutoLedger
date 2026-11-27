package com.moneyremember.engine.parser

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.TransactionType
import java.time.LocalDateTime
import java.time.ZoneId

object AccessibilityScreenParser {

    const val PACKAGE_WECHAT = "com.tencent.mm"
    const val PACKAGE_ALIPAY = "com.eg.android.AlipayGphone"
    const val PACKAGE_UNIONPAY = "com.unionpay"
    const val PACKAGE_MEITUAN = "com.sankuai.meituan"
    const val PACKAGE_JD = "com.jingdong.app.mall"
    const val PACKAGE_PDD = "com.xunmeng.pinduoduo"

    val SUPPORTED_PACKAGES = setOf(
        PACKAGE_WECHAT,
        PACKAGE_ALIPAY,
        PACKAGE_UNIONPAY,
        PACKAGE_MEITUAN,
        PACKAGE_JD,
        PACKAGE_PDD
    )

    private val prePaymentOrOverviewBlockers = listOf(
        "请输入支付密码", "验证指纹", "使用指纹支付", "面容支付", "确认支付", "确认付款",
        "立即支付", "立即付款", "去付款", "选择付款方式", "总资产",
        "余额宝总金额", "账单列表", "月账单", "收支分析", "预算设置", "忘记密码",
        "待确认收款", "确认收款", "待你收款", "1天内未确认，将退还给对方", "立即退还",
        "添加转账说明", "已自动入账", "撤销误记", "防漏守护", "未加锁", "已加锁"
    )

    private val uiNoiseTokens = setOf(
        "完成", "返回", "关闭", "支付成功", "付款成功", "交易成功", "转账成功",
        "收款成功", "已收款", "你已收款", "已支付", "已存入零钱", "查看账单", "查看详情",
        "账单详情", "微信支付", "支付宝", "支付方式", "付款方式", "当前状态",
        "收款方", "商户全称", "商户名称", "商品说明", "商品", "交易单号", "订单号", "商户单号",
        "支付时间", "创建时间", "转账时间", "收款时间", "收钱时间", "实付", "实付金额", "付款金额", "收款金额",
        "金额", "优惠", "立减", "摇一摇", "金币", "支付有礼", "推荐", "去看看", "联系商户",
        "对订单有疑惑", "开发票", "再来一单", "继续付款", "查看零钱", "立即查看", "查看余额",
        "￥", "¥", "元", "收起", "展开", "更多", "分享", "全部", "已存入零钱，可直接消费",
        "你已收款，资金已存入零钱", "资金已存入零钱", "收款到账通知", "收款到账", "微信收款助手",
        "二维码收款", "个人收钱", "保存收款码", "设置金额", "收款记录", "记账本",
        "扫一扫向我付钱", "无需加好友，扫二维码向我付钱", "微信收款", "收款小账本",
        "已送达", "淘", "账单详情青", "转账", "微信转账"
    )

    private val namedRecipientAcceptedRegex = Regex("""^([^\s:：,，|]{1,20}?)(?:已收钱|已收款)$""")
    private val pendingRecipientRegex = Regex("""^待([^\s:：,，|]{1,20}?)(?:确认)?(?:收款|收钱)$""")
    private val ocrPaySuccessRegex = Regex("""^[O0Q✓✔√○●\s|]*(?:支付成功|付款成功|已完成支付)$""")
    private val cnDateTimeRegex = Regex("""(\d{4})年(\d{1,2})月(\d{1,2})日\s*(\d{1,2}):(\d{2})(?::(\d{2}))?""")

    fun isPotentiallyPayScreen(event: RawAccessibilityEvent): Boolean {
        val cls = event.className.lowercase()
        if (cls.contains("chatting") || cls.contains("launcherui") || cls.endsWith(".remittanceui")) {
            return false
        }
        if (cls.contains("remittancedetail") || cls.contains("uipagefragment") ||
            cls.contains("luckymoney") || cls.contains("walletorder") || cls.contains("collectmain")
        ) {
            return true
        }
        val joined = event.screenTexts.joinToString(" ")
        return joined.contains("支付成功") ||
            joined.contains("付款成功") ||
            joined.contains("转账成功") ||
            joined.contains("已收款") ||
            joined.contains("己收款") ||
            joined.contains("已收钱") ||
            joined.contains("己收钱") ||
            joined.contains("收款到账") ||
            joined.contains("收款成功") ||
            joined.contains("存入零钱") ||
            joined.contains("收款金额") ||
            joined.contains("微信支付收款") ||
            joined.contains("支付宝到账") ||
            joined.contains("已转入余额") ||
            joined.contains("退款成功") ||
            joined.contains("账单详情")
    }

    fun parse(event: RawAccessibilityEvent): ParsedTransaction? {
        if (event.packageName !in SUPPORTED_PACKAGES) return null

        // Never parse chat room screens or transfer amount input screens
        val clsSimple = event.className.substringAfterLast('.').lowercase()
        if (clsSimple == "chattingmainui" || clsSimple == "chattingui" ||
            clsSimple == "launcherui" || clsSimple == "remittanceui"
        ) {
            return null
        }

        val rawTokens = event.screenTexts
            .map { normalizeOcrTextNoise(it) }
            .filter { it.isNotEmpty() }

        if (rawTokens.size < 2) return null

        // Safety net: reject chat-room dumps containing avatar descriptions (e.g. "孙奇远头像", "蚊头像")
        if (rawTokens.any { it.endsWith("头像") }) return null

        val tokens = mergeSplitCurrencyTokens(rawTokens)
        val joined = tokens.joinToString("\n")

        // Block WeChat Wallet balance overview page ONLY when it has both "我的零钱" and wallet action buttons ("充值"/"提现")
        val isWalletBalanceOverview = tokens.any { it == "我的零钱" } &&
            tokens.any { it == "充值" || it == "提现" }
        if (isWalletBalanceOverview) return null

        // Never capture pre-payment confirmation sheets, unaccepted transfer dialogs, or our own overlay
        if (prePaymentOrOverviewBlockers.any { blocker -> tokens.any { it.contains(blocker) } }) {
            return null
        }

        return when (event.packageName) {
            PACKAGE_WECHAT -> parseWeChatScreen(tokens, joined, event.timestampMillis)
            PACKAGE_ALIPAY -> parseAlipayScreen(tokens, joined, event.timestampMillis)
            PACKAGE_UNIONPAY -> parseGenericPayScreen(tokens, joined, PaymentPlatform.UNIONPAY, "云闪付", event.timestampMillis)
            PACKAGE_MEITUAN -> parseGenericPayScreen(tokens, joined, PaymentPlatform.MEITUAN, "美团支付", event.timestampMillis)
            PACKAGE_JD -> parseGenericPayScreen(tokens, joined, PaymentPlatform.JD_PAY, "京东支付", event.timestampMillis)
            PACKAGE_PDD -> parseGenericPayScreen(tokens, joined, PaymentPlatform.OTHER, "拼多多", event.timestampMillis)
            else -> null
        }
    }

    /**
     * Fixes real-world Chinese OCR confusions observed on WeChat 8.0.x:
     * - "己" misread for "已" ("孙奇远己收款" -> "孙奇远已收款", "己存入零钱" -> "已存入零钱")
     * - Leading/trailing stray vertical pipes "|转账时间" -> "转账时间"
     * - Letter "O" misread for digit "0" in currency ("YO.01" -> "¥0.01", "O.01" -> "0.01")
     */
    internal fun normalizeOcrTextNoise(raw: String): String {
        var s = raw.replace('\u00A0', ' ').trim()
        s = s.trimStart('|', '｜').trimEnd('|', '｜').trim()
        // Fix Chinese OCR 己/已 confusion in payment keywords
        s = s.replace("己收款", "已收款")
            .replace("己收钱", "已收钱")
            .replace("己存入", "已存入")
            .replace("己支付", "已支付")
            .replace("己被接收", "已被接收")
            .replace("己被领取", "已被领取")
            .replace("己到账", "已到账")
            .replace("己退款", "已退款")
        // Fix OCR O/0 confusion in decimal money tokens like "YO.01" or "O.01"
        s = Regex("""^([+-]?[¥￥Yy羊]?)\s*[Oo]\.(\d{1,2})$""").replace(s) { m ->
            "${m.groupValues[1]}0.${m.groupValues[2]}"
        }
        return s.trim()
    }

    internal fun mergeSplitCurrencyTokens(tokens: List<String>): List<String> {
        val result = mutableListOf<String>()
        var i = 0
        while (i < tokens.size) {
            val current = normalizeOcrCurrencyToken(tokens[i])
            val next = tokens.getOrNull(i + 1)?.trim()
            if ((current == "￥" || current == "¥" || current == "Y" || current == "y" ||
                    current == "-￥" || current == "+￥" || current == "-¥" || current == "+¥") &&
                next != null && next.matches(Regex("""^\d[\d,]*(?:\.\d{1,2})?$"""))
            ) {
                val prefix = if (current == "Y" || current == "y") "¥" else current
                result.add("$prefix$next")
                i += 2
            } else if (current.matches(Regex("""^[+-]?\d[\d,]*(?:\.\d{1,2})?$""")) && next == "元") {
                result.add("${current}元")
                i += 2
            } else {
                result.add(current)
                i += 1
            }
        }
        return result
    }

    private fun normalizeOcrCurrencyToken(raw: String): String {
        val cleaned = raw.trim()
        val ocrPrefixMatch = Regex("""^([+-]?)[Yy羊]\s*(\d[\d,]*\.\d{1,2})$""").matchEntire(cleaned)
        if (ocrPrefixMatch != null) {
            return "${ocrPrefixMatch.groupValues[1]}¥${ocrPrefixMatch.groupValues[2]}"
        }
        return cleaned
    }

    private fun isNamedOtherAccepted(token: String): Boolean {
        val m = namedRecipientAcceptedRegex.matchEntire(token.trim()) ?: return false
        val subject = m.groupValues[1].trim()
        return subject.isNotEmpty() &&
            subject !in setOf("你", "我", "微信支付", "微信", "二维码", "收款码")
    }

    private fun extractNamedRecipient(tokens: List<String>): String? {
        for (t in tokens) {
            namedRecipientAcceptedRegex.matchEntire(t.trim())?.let { m ->
                val subject = m.groupValues[1].trim()
                if (subject.isNotEmpty() &&
                    subject !in setOf("你", "我", "对方", "朋友", "微信支付", "微信", "二维码", "收款码")
                ) {
                    return subject
                }
            }
            pendingRecipientRegex.matchEntire(t.trim())?.let { m ->
                val subject = m.groupValues[1].trim()
                if (subject.isNotEmpty() && subject !in setOf("你", "对方", "朋友")) {
                    return subject
                }
            }
        }
        return null
    }

    private fun parseWeChatScreen(tokens: List<String>, joined: String, timestampMillis: Long): ParsedTransaction? {
        // Distinguish "对方已收款 / 孙奇远已收款 / 已被接收 / 已被领取 / 发出的红包" (YOU sent money => EXPENSE)
        // from "你已收款 / 已存入零钱 / 收款到账" (YOU received money => INCOME)
        val recipientAcceptedYourTransfer = tokens.any {
            it.contains("对方已收款") ||
                it.contains("对方已收钱") ||
                it.contains("朋友已收款") ||
                it.contains("朋友已收钱") ||
                it.contains("已被接收") ||
                it.contains("已被领取") ||
                it.contains("已领完") ||
                it.contains("已领取你的") ||
                it.contains("发出的红包") ||
                isNamedOtherAccepted(it)
        }

        val hasPaySuccess = tokens.any {
            ocrPaySuccessRegex.matches(it) || it.startsWith("已支付")
        }
        val hasTransferSent = recipientAcceptedYourTransfer || tokens.any {
            it == "转账成功" ||
                it == "待对方收款" ||
                it.contains("已发起转账") ||
                it.contains("待朋友确认收款") ||
                pendingRecipientRegex.matches(it)
        }
        val hasStoredToWallet = tokens.any {
            it.contains("已存入零钱") || it.contains("资金已存入零钱") || it.contains("存入零钱") || it.contains("可直接消费")
        }
        val hasIncomeMarker = !recipientAcceptedYourTransfer && !hasTransferSent && tokens.any {
            it.contains("你已收款") ||
                it.contains("你已收钱") ||
                it.contains("已存入零钱") ||
                it.contains("资金已存入零钱") ||
                it.contains("存入零钱") ||
                it.contains("收款到账") ||
                it.contains("收款金额") ||
                it.contains("微信支付收款") ||
                it.contains("二维码收款到账") ||
                it.contains("收到转账") ||
                it.contains("向你付款") ||
                it == "收款成功" ||
                ((it == "已收款" || it == "已收钱") &&
                    (hasStoredToWallet || tokens.any { t -> t.contains("二维码收款") || t.contains("收款助手") || t.contains("个人收钱") })) ||
                (it == "收款时间" && hasStoredToWallet)
        }
        val hasRefundMarker = tokens.any {
            it.contains("已全额退款") || it.contains("已退款") || it == "退款成功"
        }
        val isBillDetail = tokens.any { it == "微信支付凭证" || it == "账单详情" || it == "当前状态" }

        if (!hasPaySuccess && !hasTransferSent && !hasIncomeMarker && !hasRefundMarker && !isBillDetail) {
            return null
        }

        if (isBillDetail && !hasPaySuccess && !hasTransferSent && !hasIncomeMarker && !hasRefundMarker) {
            val statusVal = findValueAfterKeys(tokens, listOf("当前状态", "交易状态")) ?: return null
            if (!statusVal.contains("成功") && !statusVal.contains("已存入") && !statusVal.contains("已收钱") && !statusVal.contains("已收款") && !statusVal.contains("已退款")) {
                return null
            }
        }

        val amountCents = extractScreenAmount(tokens) ?: return null
        val isInternalTransfer = tokens.any {
            it.contains("零钱提现") || it.contains("零钱充值") || it.contains("零钱通转入") ||
                it.contains("零钱通转出") || it.contains("信用卡还款")
        }

        val type = when {
            isInternalTransfer -> TransactionType.TRANSFER
            hasRefundMarker -> TransactionType.REFUND
            hasIncomeMarker && !hasPaySuccess && !hasTransferSent -> TransactionType.INCOME
            hasTransferSent -> TransactionType.EXPENSE
            hasPaySuccess -> TransactionType.EXPENSE
            else -> {
                val signedToken = tokens.firstOrNull { it.startsWith("+") && AmountExtractor.extractStandaloneAmountCents(it) != null }
                if (signedToken != null) TransactionType.INCOME else TransactionType.EXPENSE
            }
        }

        // On RemittanceDetailUI, if an embedded transfer/receipt timestamp is clearly in the past (> 30 min ago),
        // avoid re-recording old historical transfers that the user only opened to view details.
        val remitKeyTimeStr = if (type == TransactionType.INCOME) {
            findValueAfterKeys(tokens, listOf("收款时间", "收钱时间", "转账时间"))
        } else if (recipientAcceptedYourTransfer) {
            findValueAfterKeys(tokens, listOf("转账时间", "收款时间", "收钱时间"))
        } else {
            null
        }
        val remitMillis = remitKeyTimeStr?.let { parseChineseDateTimeMillis(it) }
        if (remitMillis != null) {
            val pastAgeMs = timestampMillis - remitMillis
            if (pastAgeMs > 30 * 60 * 1000L) {
                return null
            }
        }

        val tradeNo = findValueAfterKeys(tokens, listOf("交易单号", "商户单号"))
            ?: AmountExtractor.extractTradeNo(joined)

        val accountHint = findValueAfterKeys(tokens, listOf("支付方式", "付款方式", "收款方式"))
            ?: inferWeChatAccount(tokens, type)

        val cardTail = AmountExtractor.extractCardTail(accountHint) ?: AmountExtractor.extractCardTail(joined)

        val merchant = extractNamedRecipient(tokens)?.takeIf { type == TransactionType.EXPENSE }
            ?: extractMerchantFromTokens(
                tokens = tokens,
                preferredKeys = if (type == TransactionType.INCOME) {
                    listOf("付款方", "付款人", "来自", "收款方备注", "对方", "备注")
                } else {
                    listOf("收款方", "商户全称", "商户名称", "商品", "对方")
                },
                fallback = when (type) {
                    TransactionType.INCOME -> when {
                        joined.contains("红包") -> "微信红包"
                        joined.contains("二维码收款") || joined.contains("收款到账") -> "微信二维码收款"
                        joined.contains("转账") -> "微信转账收款"
                        else -> "微信收款"
                    }
                    TransactionType.REFUND -> "微信退款"
                    TransactionType.TRANSFER -> "微信零钱划转"
                    TransactionType.EXPENSE -> if (hasTransferSent) "微信转账" else "微信支付"
                }
            )

        return ParsedTransaction(
            amountCents = amountCents,
            type = type,
            platform = PaymentPlatform.WECHAT,
            captureSource = CaptureSource.ACCESSIBILITY,
            merchant = merchant,
            accountHint = accountHint,
            tradeNo = tradeNo,
            cardTail = cardTail,
            occurredAtMillis = remitMillis ?: timestampMillis,
            confidence = if (tradeNo != null) 0.98f else 0.95f,
            rawSummary = tokens.take(10).joinToString(" | ").take(160)
        )
    }

    private fun parseChineseDateTimeMillis(raw: String): Long? {
        val m = cnDateTimeRegex.find(raw) ?: return null
        return try {
            val ldt = LocalDateTime.of(
                m.groupValues[1].toInt(),
                m.groupValues[2].toInt(),
                m.groupValues[3].toInt(),
                m.groupValues[4].toInt(),
                m.groupValues[5].toInt(),
                m.groupValues[6].toIntOrNull() ?: 0
            )
            ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        } catch (_: Exception) {
            null
        }
    }

    private fun parseAlipayScreen(tokens: List<String>, joined: String, timestampMillis: Long): ParsedTransaction? {
        val recipientAcceptedYourTransfer = tokens.any {
            it.contains("对方已收款") || it.contains("对方已收钱") || it.contains("已被领取") || it.contains("已被接收")
        }
        val hasPaySuccess = tokens.any {
            ocrPaySuccessRegex.matches(it) || it == "交易成功" || it.startsWith("付款成功")
        }
        val hasTransferSent = recipientAcceptedYourTransfer || tokens.any { it == "转账成功" || it.startsWith("已向") }
        val hasIncomeMarker = !recipientAcceptedYourTransfer && tokens.any {
            it == "收款成功" ||
                it.contains("你已收款") ||
                it.contains("已转入余额") ||
                it.contains("已存入余额") ||
                it.contains("收款到账") ||
                it.contains("支付宝到账") ||
                it == "对方已付款"
        }
        val hasRefundMarker = tokens.any { it == "退款成功" || it.contains("已全额退款") }
        val isBillDetail = tokens.any { it == "账单详情" || it == "订单号" }

        if (!hasPaySuccess && !hasTransferSent && !hasIncomeMarker && !hasRefundMarker) {
            return null
        }

        val amountCents = extractScreenAmount(tokens) ?: return null

        val isInternalTransfer = tokens.any {
            it.contains("花呗还款") || it.contains("信用卡还款") || it.contains("提现到银行卡") ||
                it.contains("转入余额宝") || it.contains("余额宝转出") || it.contains("余额充值")
        }

        val signedIncome = tokens.any { it.startsWith("+") && AmountExtractor.extractStandaloneAmountCents(it) != null }
        val signedExpense = tokens.any { it.startsWith("-") && AmountExtractor.extractStandaloneAmountCents(it) != null }

        val type = when {
            isInternalTransfer -> TransactionType.TRANSFER
            hasRefundMarker -> TransactionType.REFUND
            hasIncomeMarker || (isBillDetail && signedIncome && !signedExpense) -> TransactionType.INCOME
            else -> TransactionType.EXPENSE
        }

        val tradeNo = findValueAfterKeys(tokens, listOf("订单号", "交易订单号", "商户订单号"))
            ?: AmountExtractor.extractTradeNo(joined)

        val accountHint = findValueAfterKeys(tokens, listOf("付款方式", "支付方式", "收款方式"))
            ?: inferAlipayAccount(tokens)

        val cardTail = AmountExtractor.extractCardTail(accountHint) ?: AmountExtractor.extractCardTail(joined)

        val merchant = extractMerchantFromTokens(
            tokens = tokens,
            preferredKeys = listOf("付款方", "收款方", "商户全称", "对方账户", "商品说明", "商家"),
            fallback = when (type) {
                TransactionType.INCOME -> "支付宝收款"
                TransactionType.REFUND -> "支付宝退款"
                TransactionType.TRANSFER -> "支付宝内部转账"
                TransactionType.EXPENSE -> if (hasTransferSent) "支付宝转账" else "支付宝支付"
            }
        )

        return ParsedTransaction(
            amountCents = amountCents,
            type = type,
            platform = PaymentPlatform.ALIPAY,
            captureSource = CaptureSource.ACCESSIBILITY,
            merchant = merchant,
            accountHint = accountHint,
            tradeNo = tradeNo,
            cardTail = cardTail,
            occurredAtMillis = timestampMillis,
            confidence = if (tradeNo != null) 0.98f else 0.95f,
            rawSummary = tokens.take(10).joinToString(" | ").take(160)
        )
    }

    private fun parseGenericPayScreen(
        tokens: List<String>,
        joined: String,
        platform: PaymentPlatform,
        defaultName: String,
        timestampMillis: Long
    ): ParsedTransaction? {
        val hasSuccess = tokens.any { ocrPaySuccessRegex.matches(it) || it == "下单并支付成功" }
        if (!hasSuccess) return null

        val amountCents = extractScreenAmount(tokens) ?: return null
        val accountHint = findValueAfterKeys(tokens, listOf("支付方式", "付款方式")) ?: defaultName
        val cardTail = AmountExtractor.extractCardTail(accountHint) ?: AmountExtractor.extractCardTail(joined)
        val merchant = extractMerchantFromTokens(
            tokens = tokens,
            preferredKeys = listOf("收款方", "商户", "商家", "店铺", "商品"),
            fallback = defaultName
        )

        return ParsedTransaction(
            amountCents = amountCents,
            type = TransactionType.EXPENSE,
            platform = platform,
            captureSource = CaptureSource.ACCESSIBILITY,
            merchant = merchant,
            accountHint = accountHint,
            cardTail = cardTail,
            occurredAtMillis = timestampMillis,
            confidence = 0.90f,
            rawSummary = tokens.take(10).joinToString(" | ").take(160)
        )
    }

    private fun extractScreenAmount(tokens: List<String>): Long? {
        val labeled = findValueAfterKeys(tokens, listOf("实付金额", "实付", "付款金额", "支付金额", "收款金额"))
        if (labeled != null) {
            AmountExtractor.extractStandaloneAmountCents(labeled)?.let { return it }
            AmountExtractor.extractPrimaryAmountCents(labeled)?.let { return it }
        }

        for (i in tokens.indices) {
            val token = tokens[i]
            val prev = tokens.getOrNull(i - 1) ?: ""
            if (token.contains("优惠") || token.contains("立减") || token.contains("原价") || token.contains("共计") ||
                prev.contains("优惠") || prev.contains("立减") || prev.contains("原价") ||
                prev.contains("余额") || prev.contains("汇总") || prev.contains("共计")
            ) {
                continue
            }
            AmountExtractor.extractStandaloneAmountCents(token)?.let { return it }
        }

        for (token in tokens) {
            if (token.contains("优惠") || token.contains("立减") || token.contains("余额") || token.contains("共计")) continue
            AmountExtractor.extractPrimaryAmountCents(token)?.let { return it }
        }
        return null
    }

    private fun findValueAfterKeys(tokens: List<String>, keys: List<String>): String? {
        for (i in tokens.indices) {
            val token = tokens[i].trim()
            for (key in keys) {
                if (token == key || token == "$key:" || token == "$key：") {
                    val next = tokens.getOrNull(i + 1)?.trim()
                    if (!next.isNullOrBlank() && next !in uiNoiseTokens) {
                        return next
                    }
                } else if (token.startsWith("$key:") || token.startsWith("$key：")) {
                    val inlineVal = token.substringAfter(":").substringAfter("：").trim()
                    if (inlineVal.isNotBlank()) return inlineVal
                }
            }
        }
        return null
    }

    private fun extractMerchantFromTokens(
        tokens: List<String>,
        preferredKeys: List<String>,
        fallback: String
    ): String {
        findValueAfterKeys(tokens, preferredKeys)?.let { candidate ->
            val cleaned = cleanMerchantName(candidate)
            if (cleaned.isNotBlank()) return cleaned
        }

        for (token in tokens) {
            if (token in uiNoiseTokens || token.contains("向我")) continue
            Regex("""(?:向|付款给|转账给)([^\s,，。]{1,24}?)(?:付款|支付|转账)""").find(token)?.let { m ->
                val c = cleanMerchantName(m.groupValues[1])
                if (c.isNotBlank() && c !in uiNoiseTokens) return c
            }
        }

        val candidate = tokens.firstOrNull { token ->
            token.length in 2..28 &&
                token !in uiNoiseTokens &&
                AmountExtractor.extractStandaloneAmountCents(token) == null &&
                !token.matches(Regex("""^\d{4}[-/年]\d{1,2}.*""")) &&
                !token.matches(Regex("""^[0-9A-Za-z_-]{16,}$""")) &&
                !token.contains("储蓄卡") &&
                !token.contains("信用卡") &&
                !token.contains("借记卡") &&
                !token.contains("优惠") &&
                !token.contains("立减") &&
                !token.contains("零钱") &&
                !token.contains("花呗") &&
                !token.contains("余额宝") &&
                !token.contains("银行(") &&
                !token.contains("银行（") &&
                !token.contains("成功") &&
                !token.contains("已收") &&
                !token.contains("共计") &&
                !token.contains("汇总") &&
                !token.contains("收款到账") &&
                !token.contains("确认收款") &&
                !token.contains("账单详情") &&
                !token.endsWith("头像")
        }
        return candidate?.let { cleanMerchantName(it) }?.takeIf { it.isNotBlank() } ?: fallback
    }

    private fun cleanMerchantName(raw: String): String {
        return raw
            .removePrefix("付款给")
            .removePrefix("收款方：")
            .removePrefix("收款方:")
            .removePrefix("付款方：")
            .removePrefix("付款方:")
            .trim()
            .take(32)
    }

    private fun inferWeChatAccount(tokens: List<String>, type: TransactionType): String {
        tokens.firstOrNull { it.contains("银行") && (it.contains("卡") || it.contains("(") || it.contains("（")) }
            ?.let { return it }
        return when {
            tokens.any { it.contains("零钱通") } -> "微信零钱通"
            tokens.any { it.contains("分付") } -> "微信分付"
            tokens.any { it.contains("亲属卡") } -> "微信亲属卡"
            tokens.any { it.contains("零钱") } || type == TransactionType.INCOME -> "微信零钱"
            else -> "微信支付"
        }
    }

    private fun inferAlipayAccount(tokens: List<String>): String {
        tokens.firstOrNull { it.contains("银行") && (it.contains("卡") || it.contains("(") || it.contains("（")) }
            ?.let { return it }
        return when {
            tokens.any { it.contains("花呗") } -> "支付宝花呗"
            tokens.any { it.contains("余额宝") } -> "余额宝"
            tokens.any { it.contains("亲情卡") } -> "支付宝亲情卡"
            tokens.any { it.contains("账户余额") || it == "余额" } -> "支付宝余额"
            else -> "支付宝"
        }
    }
}
