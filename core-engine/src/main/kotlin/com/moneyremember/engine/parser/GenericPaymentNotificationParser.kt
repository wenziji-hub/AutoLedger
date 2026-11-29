package com.moneyremember.engine.parser

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.model.RawSmsEvent
import com.moneyremember.engine.model.TransactionType

object GenericPaymentNotificationParser {

    private val smsPackages = setOf(
        "com.android.mms",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "com.huawei.message",
        "com.hihonor.mms",
        "com.xiaomi.mms",
        "com.coloros.mms",
        "com.oplus.mms",
        "com.vivo.message",
        "com.meizu.mms"
    )

    private val bankAppPackages = mapOf(
        "com.unionpay" to Pair(PaymentPlatform.UNIONPAY, "云闪付"),
        "cmb.pb" to Pair(PaymentPlatform.BANK_CARD, "招商银行"),
        "com.cmbchina.ccd.pluto.cmbActivity" to Pair(PaymentPlatform.BANK_CARD, "掌上生活"),
        "com.icbc" to Pair(PaymentPlatform.BANK_CARD, "工商银行"),
        "com.icbc.elife" to Pair(PaymentPlatform.BANK_CARD, "工银e生活"),
        "com.chinamworld.main" to Pair(PaymentPlatform.BANK_CARD, "建设银行"),
        "com.android.bankabc" to Pair(PaymentPlatform.BANK_CARD, "农业银行"),
        "com.chinamworld.bocmbci" to Pair(PaymentPlatform.BANK_CARD, "中国银行"),
        "com.bankcomm.Bankcomm" to Pair(PaymentPlatform.BANK_CARD, "交通银行"),
        "com.yitong.mbank.psbc" to Pair(PaymentPlatform.BANK_CARD, "邮储银行"),
        "com.pingan.paces.ccms" to Pair(PaymentPlatform.BANK_CARD, "平安口袋银行"),
        "com.ecitic.bank.mobile" to Pair(PaymentPlatform.BANK_CARD, "中信银行"),
        "cn.com.spdb.mobilebank.per" to Pair(PaymentPlatform.BANK_CARD, "浦发银行"),
        "com.cib.cibmb" to Pair(PaymentPlatform.BANK_CARD, "兴业银行"),
        "com.cgbchina.xpt" to Pair(PaymentPlatform.BANK_CARD, "广发银行"),
        "com.cebbank.mobile.cemb" to Pair(PaymentPlatform.BANK_CARD, "光大银行"),
        "cn.com.cmbc.newmbank" to Pair(PaymentPlatform.BANK_CARD, "民生银行"),
        "com.hxb.mobile.client" to Pair(PaymentPlatform.BANK_CARD, "华夏银行"),
        "com.mipay.wallet" to Pair(PaymentPlatform.BANK_CARD, "小米钱包"),
        "com.huawei.wallet" to Pair(PaymentPlatform.BANK_CARD, "华为钱包"),
        "com.finshell.wallet" to Pair(PaymentPlatform.BANK_CARD, "欢太钱包"),
        "com.vivo.wallet" to Pair(PaymentPlatform.BANK_CARD, "vivo钱包"),
        "com.sankuai.meituan" to Pair(PaymentPlatform.MEITUAN, "美团"),
        "com.sankuai.meituan.takeoutnew" to Pair(PaymentPlatform.MEITUAN, "美团外卖"),
        "com.jingdong.app.mall" to Pair(PaymentPlatform.JD_PAY, "京东"),
        "com.jd.jrapp" to Pair(PaymentPlatform.JD_PAY, "京东金融"),
        "com.xunmeng.pinduoduo" to Pair(PaymentPlatform.OTHER, "拼多多")
    )

    private val ignoreKeywords = listOf(
        "验证码", "校验码", "动态密码", "确认码", "登录密码", "支付密码",
        "失败", "余额不足", "立减", "优惠券", "消费券", "领券", "抽奖",
        "提额", "借款", "贷款", "授信", "待激活",
        "最高可借", "最高可得", "积分兑换", "免费领", "返现", "满减",
        "消费满", "支付满", "领红包", "送红包", "红包雨", "百亿补贴", "拼团", "砍价", "助力",
        "待付款", "待支付", "取消订单", "账单已出", "本期账单", "账单金额",
        "待还款", "还款提醒", "到期提醒", "提醒您按时还款", "应还",
        "最后还款日", "最低还款", "即将到期", "回TD", "退订"
    )

    // Non-payment logistics / delivery / group-buy / redemption / marketing push updates from merchant apps (Meituan / JD / PDD)
    private val merchantOrderNoiseKeywords = listOf(
        "已接单", "已出餐", "备餐中", "正在备餐", "已取餐", "已发货", "等待发货", "待发货",
        "已出库", "已打包", "已揽收", "已揽件", "待揽件", "等待揽件", "分拣中心", "运输中",
        "已签收", "已送达", "已到达", "配送中", "正在配送", "派送中", "正在派送",
        "派件中", "正在派件", "骑手", "预计送达", "物流", "快递已", "快递员", "包裹已",
        "菜鸟驿站", "取件码", "确认收货", "待收货", "评价", "已核销", "核销", "验券",
        "拼单成功", "成团", "拼团", "砍价", "助力", "多多果园",
        "退款申请", "退货申请", "定金", "预售", "秒杀", "免费领", "红包", "返现", "满减"
    )

    fun isKnownPackage(packageName: String): Boolean {
        return packageName == WeChatNotificationParser.PACKAGE_WECHAT ||
            packageName == AlipayNotificationParser.PACKAGE_ALIPAY ||
            packageName in smsPackages ||
            packageName in bankAppPackages
    }

    fun parse(event: RawNotificationEvent): ParsedTransaction? {
        // 1. SMS app notification fallback (works even if RECEIVE_SMS permission isn't granted!)
        if (event.packageName in smsPackages) {
            val splitLines = event.content.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (splitLines.size > 1) {
                for (line in splitLines.asReversed()) {
                    BankSmsParser.parse(
                        RawSmsEvent(
                            sender = event.title,
                            body = "${event.title} $line".trim(),
                            timestampMillis = event.timestampMillis
                        ),
                        sourceOverride = CaptureSource.NOTIFICATION
                    )?.let { return it.copy(originChannel = OriginChannels.smsNotif(event.packageName)) }
                }
            }
            val smsBody = "${event.title} ${event.content}".trim()
            return BankSmsParser.parse(
                RawSmsEvent(
                    sender = event.title,
                    body = smsBody,
                    timestampMillis = event.timestampMillis
                ),
                sourceOverride = CaptureSource.NOTIFICATION
            )?.copy(originChannel = OriginChannels.smsNotif(event.packageName))
        }

        // 2. Bank / UnionPay / OEM Wallet / Meituan / JD / PDD app push notifications
        val bankMeta = bankAppPackages[event.packageName] ?: return null
        val splitLines = event.content.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (splitLines.size > 1) {
            for (line in splitLines.asReversed()) {
                val lineCombined = listOf(event.title.trim(), line).filter { it.isNotEmpty() }.joinToString(" ")
                parseSingleBankAppText(event.packageName, bankMeta, event.title.trim(), lineCombined, event.timestampMillis)
                    ?.let { return it }
            }
        }
        val combined = listOf(event.title.trim(), event.content.trim(), event.subText.trim())
            .filter { it.isNotEmpty() }
            .joinToString(" ")
        return parseSingleBankAppText(event.packageName, bankMeta, event.title.trim(), combined, event.timestampMillis)
    }

    private fun parseSingleBankAppText(
        packageName: String,
        bankMeta: Pair<PaymentPlatform, String>,
        cleanTitle: String,
        combined: String,
        timestampMillis: Long
    ): ParsedTransaction? {
        if (combined.isBlank()) return null
        if (ignoreKeywords.any { combined.contains(it) }) return null
        // A "可用额度…" tail on a real credit-card spending push is not marketing; only limit/installment notices are
        if (BankSmsParser.isCreditNotice(combined)) return null
        val isMerchantApp = bankMeta.first == PaymentPlatform.MEITUAN ||
            bankMeta.first == PaymentPlatform.JD_PAY ||
            bankMeta.first == PaymentPlatform.OTHER
        if (isMerchantApp && merchantOrderNoiseKeywords.any { combined.contains(it) }) return null
        // Merchant-app credit products (月付/白条额度, 分期) are marketing there, never a spending alert
        if (isMerchantApp && (combined.contains("额度") || combined.contains("分期"))) return null

        val originChannel = resolveOriginChannel(packageName, bankMeta.first, cleanTitle)

        // First try BankSmsParser logic if the bank app push mirrors SMS text
        BankSmsParser.parse(
            RawSmsEvent(
                sender = bankMeta.second,
                body = "【${bankMeta.second}】$combined",
                timestampMillis = timestampMillis
            ),
            sourceOverride = CaptureSource.NOTIFICATION
        )?.let { parsed ->
            return parsed.copy(
                platform = if (bankMeta.first != PaymentPlatform.BANK_CARD && parsed.platform == PaymentPlatform.BANK_CARD) {
                    bankMeta.first
                } else {
                    parsed.platform
                },
                originChannel = originChannel
            )
        }

        val amountCents = AmountExtractor.extractPrimaryAmountCents(combined) ?: return null
        val type = when {
            combined.contains("退款") || combined.contains("退回") -> TransactionType.REFUND
            combined.contains("还款") -> TransactionType.TRANSFER
            combined.contains("收入") || combined.contains("入账") || combined.contains("收款") || combined.contains("到账") ->
                TransactionType.INCOME
            combined.contains("消费") || combined.contains("支付") || combined.contains("付款") || combined.contains("扣款") || combined.contains("支出") || combined.contains("刷卡") ->
                TransactionType.EXPENSE
            else -> return null
        }

        val cardTail = AmountExtractor.extractCardTail(combined)
        val extractedBankHint = AmountExtractor.extractBankAccountHint(combined)
            ?.takeIf { it.contains("银行") && !it.startsWith("银行卡") }
        val accountHint = extractedBankHint ?: if (cardTail != null) "${bankMeta.second}($cardTail)" else bankMeta.second
        val isGenericBankTitle = cleanTitle.isBlank() ||
            cleanTitle.length > 18 ||
            cleanTitle.endsWith("提醒") ||
            cleanTitle.endsWith("通知") ||
            cleanTitle.endsWith("钱包") ||
            cleanTitle.endsWith("成功") ||
            cleanTitle.endsWith("消息") ||
            cleanTitle.endsWith("支付") ||
            cleanTitle.endsWith("付款") ||
            cleanTitle.endsWith("收款") ||
            cleanTitle.endsWith("退款") ||
            cleanTitle.endsWith("Pay", ignoreCase = true) ||
            cleanTitle.contains("动账") ||
            cleanTitle.contains("交易") ||
            cleanTitle == "应用内通知" ||
            cleanTitle == "无障碍播报" ||
            cleanTitle == bankMeta.second
        val resolvedMerchant = if (!isGenericBankTitle) {
            cleanTitle
        } else {
            val suffix = when (type) {
                TransactionType.INCOME -> "入账"
                TransactionType.REFUND -> "退款"
                TransactionType.TRANSFER -> "转账"
                TransactionType.EXPENSE -> "消费"
            }
            "${bankMeta.second}$suffix"
        }

        return ParsedTransaction(
            amountCents = amountCents,
            type = type,
            platform = bankMeta.first,
            captureSource = CaptureSource.NOTIFICATION,
            merchant = resolvedMerchant,
            accountHint = accountHint,
            cardTail = cardTail,
            balanceAfterCents = AmountExtractor.extractBalanceCents(combined),
            occurredAtMillis = timestampMillis,
            confidence = 0.88f,
            rawSummary = combined.take(160),
            originChannel = originChannel
        )
    }

    private fun resolveOriginChannel(packageName: String, platform: PaymentPlatform, title: String): String {
        if (title == "应用内通知") return OriginChannels.a11yToast(packageName)
        if (title == "无障碍播报") return OriginChannels.a11yAnnounce(packageName)
        return when (platform) {
            PaymentPlatform.BANK_CARD -> OriginChannels.bankNotif(packageName)
            PaymentPlatform.UNIONPAY -> OriginChannels.cardRailNotif(packageName)
            PaymentPlatform.MEITUAN, PaymentPlatform.JD_PAY, PaymentPlatform.OTHER -> OriginChannels.merchantNotif(packageName)
            PaymentPlatform.WECHAT, PaymentPlatform.ALIPAY -> OriginChannels.walletNotif(packageName)
        }
    }
}
