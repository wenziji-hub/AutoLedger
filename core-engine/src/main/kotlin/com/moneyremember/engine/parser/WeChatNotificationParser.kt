package com.moneyremember.engine.parser

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.model.TransactionType

object WeChatNotificationParser {

    const val PACKAGE_WECHAT = "com.tencent.mm"

    private val ignoreKeywords = listOf(
        "验证码", "待支付", "支付失败", "扣款失败", "余额不足", "取消订单",
        "立减金", "优惠券", "摇一摇", "免费领", "最高可得", "账单已出",
        "即将扣款", "提醒你", "好友请求", "语音通话", "视频通话", "拍了拍",
        "[图片]", "[语音]", "[视频]", "[表情]", "[文件]", "你收到了一条新消息"
    )

    private val transferKeywords = listOf(
        "零钱提现", "提现到账", "提现已到账", "零钱通转入", "零钱通转出",
        "转入零钱通", "转出零钱通", "信用卡还款", "零钱充值", "银行卡充值"
    )

    private val refundKeywords = listOf(
        "退款到账", "退款通知", "退款成功", "已退回", "退回零钱", "全额退款", "部分退款",
        "已退还", "已被退还", "转账退还", "过期退还", "红包退款", "退款金额"
    )

    // Checked BEFORE expenseKeywords so "微信支付: 微信支付收款0.01元" / "微信支付: 收款10.00元" ALWAYS classifies as INCOME!
    private val incomeKeywords = listOf(
        "微信支付收款", "收款到账", "收款成功", "已收款", "你已收款", "已收钱", "你已收钱",
        "已存入零钱", "存入零钱", "收到转账", "向你转账", "向你付款", "二维码收款",
        "收款助手", "收款商业版", "收到一笔收款", "零钱通收益", "赞赏到账", "群收款",
        "顾客付款", "收款金额", "收款", "到账", "入账"
    )

    private val expenseKeywords = listOf(
        "微信支付凭证", "微信支付扣款", "已支付", "付款成功", "支付成功",
        "扣款通知", "扣费通知", "自动扣费", "自动扣款", "免密支付",
        "乘车码", "向", "消费", "刷卡", "亲属卡", "付款金额", "付款", "支出", "微信支付"
    )

    private val merchantPatterns = listOf(
        Regex("""(?:付款方|付款人|来自)[:：\s]*([^\s,，。；;！!]+)"""),
        Regex("""(?:收款方|商户名称|商户全称|商户|商家)[:：\s]*([^\s,，。；;！!]+)"""),
        Regex("""向([^\s,，。；;]{1,24}?)(?:付款|支付|转账)"""),
        Regex("""([^\s:：,，]{1,20}?)(?:向你转账|向你付款)"""),
        Regex("""(?:在|于)([^在于\s,，。；;]{1,24}?)(?:消费|支付|付款|扣款)"""),
        Regex("""([^\s:：,，]{1,20})(?:自动扣费|免密支付|扣款|乘车码)""")
    )

    fun isPotentiallyPayRelated(event: RawNotificationEvent): Boolean {
        val combined = "${event.title} ${event.content} ${event.subText}"
        return combined.contains("微信支付") ||
            combined.contains("微信收款") ||
            combined.contains("收款助手") ||
            combined.contains("收款商业版") ||
            combined.contains("服务通知") ||
            combined.contains("收款") ||
            combined.contains("收钱") ||
            combined.contains("到账") ||
            combined.contains("已支付") ||
            combined.contains("扣款") ||
            combined.contains("扣费") ||
            combined.contains("零钱通") ||
            combined.contains("零钱提现") ||
            combined.contains("退款") ||
            combined.contains("退还") ||
            combined.contains("已存入零钱") ||
            combined.contains("转账")
    }

    fun parse(event: RawNotificationEvent): ParsedTransaction? {
        if (event.packageName != PACKAGE_WECHAT) return null
        val title = event.title.trim()
        val content = event.content.trim()
        val subText = event.subText.trim()

        // When WeChat bundles multiple notifications into lines ("line1\nline2"), scan newest/matching lines first
        val splitLines = content.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (splitLines.size > 1) {
            for (line in splitLines.asReversed()) {
                parseSingleText(title, line, "$title $line", event.timestampMillis)?.let { return it }
            }
        }
        val fullCombined = listOf(title, content, subText).filter { it.isNotEmpty() }.joinToString(" ")
        return parseSingleText(title, content, fullCombined, event.timestampMillis)
    }

    private fun parseSingleText(
        title: String,
        rawLine: String,
        combined: String,
        timestampMillis: Long
    ): ParsedTransaction? {
        if (combined.isBlank()) return null
        if (ignoreKeywords.any { combined.contains(it) }) return null

        // Strip WeChat multi-message count prefix like "[2条]" before checking
        val normalized = combined.replace(Regex("""^\[\d+条]\s*"""), "").trim()
        val strippedLine = rawLine.replace(Regex("""^\[\d+条]\s*"""), "").trim()

        // Guard 0: Reject casual friend/group chat notifications talking about money
        // (e.g. "孙奇远: 我今天收款了50元", "同事群 | 张三: 我已支付25元")!
        // Real WeChat payment notifications come from official service accounts or in-app Toasts.
        val isOfficialTitle = title.contains("微信支付") ||
            title.contains("微信收款") ||
            title.contains("服务通知") ||
            title.contains("收款助手") ||
            title.contains("收款商业版") ||
            title == "无障碍播报"
        val isA11yFallbackTitle = title == "应用内通知" || title == "无障碍播报"
        // OEM heads-up banners sometimes prepend app name ("微信 服务通知: ...") before the official sender
        val strippedForOfficialCheck = if (isA11yFallbackTitle && strippedLine.startsWith("微信") &&
            !strippedLine.startsWith("微信支付") && !strippedLine.startsWith("微信收款")
        ) {
            strippedLine.removePrefix("微信").trimStart(':', '：', ' ', '\t')
        } else {
            strippedLine
        }
        val hasOfficialPrefix = strippedForOfficialCheck.startsWith("微信支付") ||
            strippedForOfficialCheck.startsWith("微信收款") ||
            strippedForOfficialCheck.startsWith("收款助手") ||
            strippedForOfficialCheck.startsWith("收款商业版") ||
            strippedForOfficialCheck.startsWith("服务通知")
        val isBundledGenericTitle = title.isBlank() || title == "微信" || title == "应用内通知"
        val isPersonalChatMessage = !isOfficialTitle && !hasOfficialPrefix && (
            !isBundledGenericTitle ||
                Regex("""^[^:：\n]{1,28}\s*[:：]""").containsMatchIn(strippedLine)
            )
        if (isPersonalChatMessage) return null

        val isPayRelated = isOfficialTitle ||
            hasOfficialPrefix ||
            normalized.contains("微信支付") ||
            normalized.contains("微信收款") ||
            normalized.contains("服务通知") ||
            normalized.contains("收款") ||
            normalized.contains("收钱") ||
            normalized.contains("入账") ||
            normalized.contains("已支付") ||
            normalized.contains("扣款") ||
            normalized.contains("扣费") ||
            normalized.contains("零钱通") ||
            normalized.contains("零钱提现") ||
            normalized.contains("退款") ||
            normalized.contains("退还") ||
            normalized.contains("已存入零钱") ||
            normalized.contains("向你转账") ||
            normalized.contains("收到转账") ||
            normalized.contains("向你付款")

        if (!isPayRelated) return null

        // Reject raw unaccepted transfer chat messages OR when YOU returned someone else's transfer
        if (normalized.contains("请你确认收钱") || normalized.contains("待确认收款") || normalized.contains("待你收款") ||
            normalized.contains("你已退还") || normalized.contains("已退还给")
        ) {
            return null
        }

        val amountCents = AmountExtractor.extractPrimaryAmountCents(normalized) ?: return null

        // Guard 1: Recipient accepted YOUR outgoing transfer/red packet (e.g. "孙奇远已收钱", "对方已收款", "已被接收") => ALWAYS EXPENSE!
        val namedOtherMatch = Regex("""([^\s:：,，\[\]]{1,20}?)(?:已收钱|已收款)""").find(normalized)
        val namedOtherPrefix = namedOtherMatch?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val isNamedOtherAccepted = namedOtherPrefix.isNotEmpty() &&
            namedOtherPrefix !in setOf("你", "我", "微信支付", "微信", "二维码", "收款码")
        val isRecipientAcceptedOutgoing = isNamedOtherAccepted ||
            normalized.contains("对方已收款") ||
            normalized.contains("对方已收钱") ||
            normalized.contains("朋友已收款") ||
            normalized.contains("朋友已收钱") ||
            normalized.contains("已被接收") ||
            normalized.contains("已被领取") ||
            normalized.contains("已领取你的")

        // Guard 2: "收款方：" inside an expense voucher ("付款金额￥18.50，收款方：瑞幸咖啡") is EXPENSE, NOT income!
        val isExpenseVoucher = isRecipientAcceptedOutgoing ||
            normalized.contains("付款金额") ||
            normalized.contains("微信支付凭证") ||
            normalized.contains("已支付") ||
            normalized.contains("扣款") ||
            normalized.contains("扣费") ||
            normalized.contains("自动扣") ||
            normalized.contains("免密支付") ||
            normalized.contains("乘车码") ||
            normalized.contains("付款成功") ||
            normalized.contains("支付成功") ||
            Regex("""向[^\s]{1,20}(?:付款|支付|转账)""").containsMatchIn(normalized)

        val isExplicitReceipt = !isRecipientAcceptedOutgoing && (
            normalized.contains("微信支付收款") ||
                normalized.contains("收款到账") ||
                normalized.contains("收款成功") ||
                normalized.contains("收款助手") ||
                normalized.contains("收款商业版") ||
                normalized.contains("二维码收款") ||
                normalized.contains("你已收款") ||
                normalized.contains("你已收钱") ||
                normalized.contains("已存入零钱") ||
                normalized.contains("收到转账") ||
                normalized.contains("向你转账") ||
                normalized.contains("向你付款") ||
                normalized.contains("零钱通收益") ||
                normalized.contains("赞赏到账") ||
                normalized.contains("收款金额")
            )

        val type = when {
            transferKeywords.any { normalized.contains(it) } -> TransactionType.TRANSFER
            refundKeywords.any { normalized.contains(it) } -> TransactionType.REFUND
            isRecipientAcceptedOutgoing -> TransactionType.EXPENSE
            isExplicitReceipt -> TransactionType.INCOME
            isExpenseVoucher -> TransactionType.EXPENSE
            incomeKeywords.any { normalized.contains(it) } && !normalized.contains("收款方") -> TransactionType.INCOME
            expenseKeywords.any { normalized.contains(it) } -> TransactionType.EXPENSE
            else -> return null
        }

        val merchant = extractMerchant(title, normalized, type)
        val accountHint = extractAccountHint(normalized, type)
        val cardTail = AmountExtractor.extractCardTail(normalized)
        val tradeNo = AmountExtractor.extractTradeNo(normalized)

        val isCollectAssistant = title.contains("收款助手") || title.contains("收款商业版") ||
            strippedForOfficialCheck.startsWith("收款助手") || strippedForOfficialCheck.startsWith("收款商业版")
        val isServiceNotice = title.contains("服务通知") || strippedForOfficialCheck.startsWith("服务通知")

        val originChannel = when {
            title == "应用内通知" -> if (isServiceNotice) {
                "${OriginChannels.a11yToast(PACKAGE_WECHAT)}:service_notice"
            } else {
                OriginChannels.a11yToast(PACKAGE_WECHAT)
            }
            title == "无障碍播报" -> if (isServiceNotice) {
                "${OriginChannels.a11yAnnounce(PACKAGE_WECHAT)}:service_notice"
            } else {
                OriginChannels.a11yAnnounce(PACKAGE_WECHAT)
            }
            isCollectAssistant -> OriginChannels.walletNotif(PACKAGE_WECHAT, "collect_assistant")
            isServiceNotice -> OriginChannels.walletNotif(PACKAGE_WECHAT, "service_notice")
            else -> OriginChannels.walletNotif(PACKAGE_WECHAT, "wechat_pay")
        }
        val (transferFrom, transferTo) = inferTransferLegs(normalized, type)

        return ParsedTransaction(
            amountCents = amountCents,
            type = type,
            platform = PaymentPlatform.WECHAT,
            captureSource = CaptureSource.NOTIFICATION,
            merchant = merchant,
            accountHint = accountHint,
            tradeNo = tradeNo,
            cardTail = cardTail,
            occurredAtMillis = timestampMillis,
            confidence = 0.93f,
            rawSummary = normalized.take(160),
            originChannel = originChannel,
            transferFromAccount = transferFrom,
            transferToAccount = transferTo
        )
    }

    private fun inferTransferLegs(text: String, type: TransactionType): Pair<String, String> {
        if (type != TransactionType.TRANSFER) return "" to ""
        val bankHint = AmountExtractor.extractBankAccountHint(text).orEmpty()
        return when {
            text.contains("提现") -> {
                val from = if (text.contains("零钱通")) "微信零钱通" else "微信零钱"
                from to bankHint
            }
            text.contains("转入零钱通") -> (bankHint.ifBlank { "微信零钱" }) to "微信零钱通"
            text.contains("零钱通转出") -> "微信零钱通" to (bankHint.ifBlank { "微信零钱" })
            text.contains("充值") && text.contains("零钱") -> bankHint to "微信零钱"
            else -> "" to ""
        }
    }

    private fun extractMerchant(title: String, combined: String, type: TransactionType): String {
        for (pattern in merchantPatterns) {
            for (match in pattern.findAll(combined)) {
                val candidate = match.groupValues.getOrNull(1)?.trim()
                if (!candidate.isNullOrBlank() &&
                    candidate !in listOf("微信支付", "微信", "服务通知", "零钱", "微信收款助手", "收款助手") &&
                    !AmountExtractor.isBankCardMerchantPlaceholder(candidate) &&
                    !AmountExtractor.isDateLikeMerchantCandidate(candidate)
                ) {
                    return candidate
                }
            }
        }
        return when (type) {
            TransactionType.INCOME -> {
                when {
                    combined.contains("零钱通收益") -> "零钱通收益"
                    combined.contains("赞赏") -> "微信赞赏"
                    combined.contains("二维码收款") || combined.contains("微信支付收款") || combined.contains("收款助手") -> "微信二维码收款"
                    title.isNotBlank() &&
                        !title.contains("微信支付") &&
                        !title.contains("服务通知") &&
                        !title.contains("微信收款") &&
                        title != "微信" -> title
                    else -> "微信收款"
                }
            }
            TransactionType.REFUND -> when {
                combined.contains("红包") -> "微信红包退款"
                combined.contains("转账") -> "微信转账退还"
                else -> "微信退款"
            }
            TransactionType.TRANSFER -> {
                when {
                    combined.contains("提现") -> "微信零钱提现"
                    combined.contains("零钱通") -> "零钱通划转"
                    combined.contains("信用卡还款") -> "微信信用卡还款"
                    else -> "微信内部转账"
                }
            }
            TransactionType.EXPENSE -> {
                if (combined.contains("乘车码")) "微信乘车码"
                else if (combined.contains("亲属卡")) "微信亲属卡"
                else "微信支付"
            }
        }
    }

    private fun extractAccountHint(text: String, type: TransactionType): String {
        AmountExtractor.extractBankAccountHint(text)?.let { return it }
        return when {
            text.contains("零钱通") -> "微信零钱通"
            text.contains("分付") -> "微信分付"
            text.contains("亲属卡") -> "微信亲属卡"
            text.contains("零钱") || type == TransactionType.INCOME || type == TransactionType.REFUND -> "微信零钱"
            else -> "微信支付"
        }
    }
}
