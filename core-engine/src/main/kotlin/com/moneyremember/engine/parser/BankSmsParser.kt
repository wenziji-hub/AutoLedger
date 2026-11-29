package com.moneyremember.engine.parser

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawSmsEvent
import com.moneyremember.engine.model.TransactionType

object BankSmsParser {

    private val bankHeaderRegex = Regex("""[【\[]([^】\]]{2,16})[】\]]""")

    private val knownBanks = listOf(
        "招商银行", "工商银行", "中国工商银行", "建设银行", "中国建设银行",
        "农业银行", "中国农业银行", "中国银行", "交通银行", "邮储银行", "中国邮政储蓄银行",
        "平安银行", "中信银行", "浦发银行", "兴业银行", "民生银行", "光大银行",
        "广发银行", "华夏银行", "北京银行", "上海银行", "宁波银行", "江苏银行",
        "网商银行", "微众银行", "浙商银行", "杭州银行", "南京银行", "成都银行",
        "银联", "云闪付", "招行信用卡", "建行龙卡", "交行信用卡", "工银"
    )

    private val ignoreKeywords = listOf(
        "验证码", "校验码", "动态密码", "确认码", "登录密码", "支付密码",
        "失败", "余额不足", "提额", "最低还款", "本期账单",
        "账单金额", "最后还款日", "提醒您按时还款", "贷款", "授信", "抽奖", "积分兑换",
        "即将到期", "回TD", "退订"
    )

    /**
     * Limit / installment / hold notices that are not money movements. A plain "可用额度…" tail on a credit-card
     * spending alert is NOT noise (it used to drop the whole alert), and "预授权完成" is a real charge.
     */
    private val creditNoticeRegex = Regex(
        """额度(?:已)?(?:提升|调整|待激活|生效|到账|将到期)|临时额度|最高可借|可借额度|分期(?:申请|办理|成功|账单|手续费)|账单分期|预授权(?!完成)"""
    )

    /** Shared with bank-app pushes so a 可用额度 tail no longer drops a real credit-card spending alert there either. */
    internal fun isCreditNotice(text: String): Boolean = creditNoticeRegex.containsMatchIn(text)
    private val creditLimitClauseRegex = Regex(
        """(?:可用|剩余|信用)?额度(?:为|约)?[:：\s]*(?:人民币|RMB|CNY)?[:：\s]*[¥￥]?\s*[\d,]+(?:\.\d{1,2})?\s*元?"""
    )

    private val refundKeywords = listOf("退款", "退货", "冲正", "退回", "撤销交易", "消费撤销", "交易撤销", "撤销消费")
    private val transferKeywords = listOf("还信用卡", "信用卡还款", "本行互转", "同名转账", "还款入账", "自动还款")
    private val incomeKeywords = listOf("收入", "入账", "存入", "工资", "代发", "转入", "收款", "结息", "分红", "到账", "汇入", "转存")
    private val expenseKeywords = listOf(
        "消费", "支出", "扣款", "扣费", "付款", "支付", "快捷支付", "网上支付",
        "POS", "取现", "取款", "代扣", "转出", "划款", "支取", "刷卡",
        "转账", "汇款", "汇出", "转支", "缴费", "手续费", "年费"
    )

    /** A wallet balance withdrawn to this card (零钱提现 / 支付宝提现): the user's own money moving, not income. */
    private val walletWithdrawalRegex = Regex(
        """(?:支付机构|第三方支付|财付通|微信|支付宝|零钱|余额宝)[^，。,；;]{0,10}提现|提现(?:存入|到账|入账|收入|转入)"""
    )

    /** Card -> wallet top-up (零钱充值 / 余额充值). Spending top-ups (话费/游戏/油卡充值) are deliberately NOT matched. */
    private val walletTopUpRegex = Regex("""零钱通?充值|余额宝?充值|充值(?:到|至)(?:微信)?(?:零钱|余额)""")

    /** "X向您(账户)…" always means money arriving for the user, whatever verb follows (转账/支付/存入). */
    private val towardUserRegex = Regex("""向您""")
    private val strongIncomeRegex = Regex("""收入|存入|入账|转入|汇入|转存|代发|工资|结息|分红|到账|收款""")
    private val transferVerbRegex = Regex("""转账|汇款|支付|付款|打款|转入|存入|汇入""")

    /**
     * Who-paid / who-received labels and company names describe a party, not the direction: "付款方：财付通支付科技
     * 有限公司", "收款人张三", "支付宝（中国）网络技术有限公司". Their 支付/付款/收款 words must not decide the type.
     */
    private val roleLabelRegex = Regex(
        """(?:付款人|付款方|付方|收款人|收款方|收方|对方户名|对方账户|转入账户|转出账户|备注|附言|摘要|用途)[:：]?[^，。,；;]*"""
    )
    private val companyNameRegex = Regex("""[\u4e00-\u9fa5（）()]{2,30}?(?:股份有限公司|有限责任公司|有限公司)""")
    private val expectedArrivalRegex = Regex("""预计[^，。,；;]{0,12}到账""")
    private val balanceCutRegex = Regex("""(?:可用|当前|活期|账户|卡内|账面|交易后)?余额(?!宝)""")

    private val smsMerchantRegexes = listOf(
        Regex("""(?:在|于)([^在于\s,，。；;]{2,20}?)(?:消费|支出|支付|刷卡|扣款)"""),
        Regex("""(?:对方户名|收款方|商户|附言|摘要)[:：\s]*([^\s,，。；;]+)""")
    )

    fun parse(event: RawSmsEvent, sourceOverride: CaptureSource = CaptureSource.BANK_SMS): ParsedTransaction? {
        val body = event.body.trim()
        if (body.length < 10) return null
        if (ignoreKeywords.any { body.contains(it) }) return null
        if (creditNoticeRegex.containsMatchIn(body)) return null

        val bankName = detectBankName(body) ?: return null

        val amountText = body.replace(creditLimitClauseRegex, " ")
        val amountCents = AmountExtractor.extractPrimaryAmountCents(amountText, excludeBalanceClause = true) ?: return null

        val type = classifyType(body) ?: return null
        val cardTail = AmountExtractor.extractCardTail(body)
        val balanceAfterCents = AmountExtractor.extractBalanceCents(body)
        val platform = detectUnderlyingPlatform(body)
        val accountHint = buildAccountHint(bankName, body, cardTail)
        val walletMove = if (type == TransactionType.TRANSFER) detectWalletMove(body) else null
        val merchant = walletMove?.merchant ?: extractMerchant(body, bankName, platform, type)
        val walletToCard = walletMove?.direction == WalletMoveDirection.WALLET_TO_CARD
        val legFrom = walletMove?.let { if (walletToCard) it.walletAccount else accountHint }.orEmpty()
        val legTo = walletMove?.let { if (walletToCard) accountHint else it.walletAccount }.orEmpty()

        return ParsedTransaction(
            amountCents = amountCents,
            type = type,
            platform = platform,
            captureSource = sourceOverride,
            merchant = merchant,
            accountHint = accountHint,
            cardTail = cardTail,
            balanceAfterCents = balanceAfterCents,
            occurredAtMillis = event.timestampMillis,
            confidence = 0.90f,
            rawSummary = body.take(160),
            originChannel = if (sourceOverride == CaptureSource.BANK_SMS) OriginChannels.BANK_SMS else "",
            transferFromAccount = legFrom,
            transferToAccount = legTo
        )
    }

    private fun detectBankName(body: String): String? {
        bankHeaderRegex.findAll(body).forEach { match ->
            val tag = match.groupValues[1].trim()
            if (knownBanks.any { tag.contains(it) } || tag.endsWith("银行") || tag.contains("信用卡")) {
                return normalizeBankName(tag)
            }
        }
        knownBanks.firstOrNull { body.contains(it) }?.let { return normalizeBankName(it) }
        return null
    }

    private fun normalizeBankName(raw: String): String {
        // "中国银行" (Bank of China) must keep its prefix; stripping it left a bare "银行" for every BOC alert
        val withoutCountry = if (raw.startsWith("中国银行")) raw else raw.removePrefix("中国")
        return withoutCountry
            .replace("邮政储蓄银行", "邮储银行")
            .replace("工银e生活", "工商银行")
            .replace("工银", "工商银行")
            .replace("招行信用卡", "招商银行信用卡")
            .replace("建行龙卡", "建设银行信用卡")
            .replace("交行信用卡", "交通银行信用卡")
    }

    /** Text used for direction words: the balance clause, expected-arrival notes and party labels removed. */
    private fun directionCore(body: String): String {
        val cut = balanceCutRegex.find(body)?.let { body.substring(0, it.range.first) } ?: body
        return cut
            .replace(expectedArrivalRegex, " ")
            .replace(roleLabelRegex, " ")
            .replace(companyNameRegex, " ")
    }

    internal fun classifyType(body: String): TransactionType? {
        val core = directionCore(body)
        return when {
            refundKeywords.any { core.contains(it) } -> TransactionType.REFUND
            // Wallet <-> card movements are recognised on the full text (the hint often sits in 备注 after the balance)
            walletWithdrawalRegex.containsMatchIn(body) || walletTopUpRegex.containsMatchIn(body) -> TransactionType.TRANSFER
            transferKeywords.any { core.contains(it) } -> TransactionType.TRANSFER
            towardUserRegex.containsMatchIn(core) &&
                (strongIncomeRegex.containsMatchIn(core) || transferVerbRegex.containsMatchIn(core)) -> TransactionType.INCOME
            expenseKeywords.any { core.contains(it) } && !strongIncomeRegex.containsMatchIn(core) -> TransactionType.EXPENSE
            incomeKeywords.any { core.contains(it) } -> TransactionType.INCOME
            expenseKeywords.any { core.contains(it) } -> TransactionType.EXPENSE
            else -> null
        }
    }

    private enum class WalletMoveDirection { WALLET_TO_CARD, CARD_TO_WALLET }

    private data class WalletMove(val direction: WalletMoveDirection, val walletAccount: String, val merchant: String)

    /**
     * Which wallet a 提现 / 充值 involves. A generic "支付机构提现" does not say whether it was WeChat or Alipay, so the
     * wallet side stays blank (unknown) instead of being guessed; the capture layer may fill it from recent context.
     */
    private fun detectWalletMove(body: String): WalletMove? {
        val wallet = when {
            body.contains("余额宝") -> "余额宝"
            body.contains("零钱通") -> "微信零钱通"
            body.contains("财付通") || body.contains("微信") || body.contains("零钱") -> "微信零钱"
            body.contains("支付宝") -> "支付宝余额"
            else -> ""
        }
        val walletLabel = when (wallet) {
            "" -> "第三方支付"
            else -> wallet
        }
        return when {
            walletWithdrawalRegex.containsMatchIn(body) ->
                WalletMove(WalletMoveDirection.WALLET_TO_CARD, wallet, "${walletLabel}提现")
            walletTopUpRegex.containsMatchIn(body) ->
                WalletMove(WalletMoveDirection.CARD_TO_WALLET, wallet, "${walletLabel}充值")
            else -> null
        }
    }

    private fun detectUnderlyingPlatform(body: String): PaymentPlatform {
        return when {
            body.contains("财付通") || body.contains("微信支付") || body.contains("微信零钱") -> PaymentPlatform.WECHAT
            body.contains("支付宝") || body.contains("蚂蚁") -> PaymentPlatform.ALIPAY
            body.contains("美团") -> PaymentPlatform.MEITUAN
            body.contains("京东") || body.contains("网银在线") -> PaymentPlatform.JD_PAY
            body.contains("云闪付") || body.contains("银联") -> PaymentPlatform.UNIONPAY
            else -> PaymentPlatform.BANK_CARD
        }
    }

    private fun buildAccountHint(bankName: String, body: String, cardTail: String?): String {
        val cardType = when {
            bankName.contains("信用卡") -> ""
            body.contains("信用卡") -> "信用卡"
            body.contains("储蓄卡") || body.contains("借记卡") -> "储蓄卡"
            else -> ""
        }
        val tailPart = if (cardTail != null) "($cardTail)" else ""
        return "$bankName$cardType$tailPart"
    }

    private fun extractMerchant(
        body: String,
        bankName: String,
        platform: PaymentPlatform,
        type: TransactionType
    ): String {
        for (regex in smsMerchantRegexes) {
            for (match in regex.findAll(body)) {
                val candidate = match.groupValues.getOrNull(1)?.trim()
                if (!candidate.isNullOrBlank() &&
                    candidate.length >= 2 &&
                    !AmountExtractor.isDateLikeMerchantCandidate(candidate) &&
                    !AmountExtractor.isBankCardMerchantPlaceholder(candidate) &&
                    !towardUserRegex.containsMatchIn(candidate)
                ) {
                    return candidate
                }
            }
        }
        if (type == TransactionType.INCOME && (body.contains("工资") || body.contains("代发"))) {
            return "${bankName}工资代发"
        }
        if (type == TransactionType.REFUND) {
            return when (platform) {
                PaymentPlatform.WECHAT -> "微信支付退款"
                PaymentPlatform.ALIPAY -> "支付宝退款"
                else -> "${bankName}退款"
            }
        }
        return when (platform) {
            PaymentPlatform.WECHAT -> if (type == TransactionType.INCOME) "微信提现/入账" else "微信支付(财付通)"
            PaymentPlatform.ALIPAY -> if (type == TransactionType.INCOME) "支付宝入账" else "支付宝快捷支付"
            PaymentPlatform.MEITUAN -> "美团支付"
            PaymentPlatform.JD_PAY -> "京东支付"
            PaymentPlatform.UNIONPAY -> "银联/云闪付"
            else -> when (type) {
                TransactionType.EXPENSE -> "${bankName}消费"
                TransactionType.INCOME -> "${bankName}入账"
                TransactionType.TRANSFER -> "${bankName}转账/还款"
                TransactionType.REFUND -> "${bankName}退款"
            }
        }
    }
}
