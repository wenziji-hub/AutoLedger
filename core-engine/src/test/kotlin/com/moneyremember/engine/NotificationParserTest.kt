package com.moneyremember.engine

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.AlipayNotificationParser
import com.moneyremember.engine.parser.GenericPaymentNotificationParser
import com.moneyremember.engine.parser.WeChatNotificationParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NotificationParserTest {

    private val engine = CaptureEngine()
    private val now = 1_764_216_000_000L

    @Test
    fun `wechat receipt notification parses as income`() {
        val tx = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付收款128.50元(朋友到店)",
                timestampMillis = now
            )
        )
        assertNotNull(tx)
        assertEquals(12850L, tx!!.amountCents)
        assertEquals(TransactionType.INCOME, tx.type)
        assertEquals(PaymentPlatform.WECHAT, tx.platform)
        assertEquals(CaptureSource.NOTIFICATION, tx.captureSource)
        assertEquals("收款转账", tx.category)
    }

    @Test
    fun `wechat bundled multi-line and short receipt notifications parse as income`() {
        val bundled = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信",
                content = "2条新消息\n[2条]微信支付: 微信支付收款12.80元",
                timestampMillis = now
            )
        )
        assertNotNull(bundled)
        assertEquals(1280L, bundled!!.amountCents)
        assertEquals(TransactionType.INCOME, bundled.type)

        val shortReceipt = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "收款0.01元",
                timestampMillis = now
            )
        )
        assertNotNull(shortReceipt)
        assertEquals(1L, shortReceipt!!.amountCents)
        assertEquals(TransactionType.INCOME, shortReceipt.type)

        val assistant = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信收款助手",
                content = "收款到账50.00元，付款方：张三",
                timestampMillis = now
            )
        )
        assertNotNull(assistant)
        assertEquals(5000L, assistant!!.amountCents)
        assertEquals(TransactionType.INCOME, assistant.type)
        assertEquals("张三", assistant.merchant)

        // Recipient accepting YOUR transfer in notification must be EXPENSE, NEVER INCOME!
        val friendAcceptedNotif = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "孙奇远已收钱50.00元",
                timestampMillis = now
            )
        )
        assertNotNull(friendAcceptedNotif)
        assertEquals(5000L, friendAcceptedNotif!!.amountCents)
        assertEquals(TransactionType.EXPENSE, friendAcceptedNotif.type)
    }

    @Test
    fun `wechat auto debit and voucher notification parses merchant and category`() {
        val tx = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向瑞幸咖啡付款￥18.50，使用零钱支付",
                timestampMillis = now
            )
        )
        assertNotNull(tx)
        assertEquals(1850L, tx!!.amountCents)
        assertEquals(TransactionType.EXPENSE, tx.type)
        assertEquals("瑞幸咖啡", tx.merchant)
        assertEquals("微信零钱", tx.accountHint)
        assertEquals("餐饮美食", tx.category)
    }

    @Test
    fun `wechat transit code and refund and transfer notifications`() {
        val transit = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "深圳地铁乘车码扣费3.00元",
                timestampMillis = now
            )
        )
        assertNotNull(transit)
        assertEquals(300L, transit!!.amountCents)
        assertEquals(TransactionType.EXPENSE, transit.type)
        assertEquals("交通出行", transit.category)

        val refund = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付退款通知：已退回零钱￥29.90",
                timestampMillis = now
            )
        )
        assertNotNull(refund)
        assertEquals(2990L, refund!!.amountCents)
        assertEquals(TransactionType.REFUND, refund.type)
        assertEquals("退款返现", refund.category)

        val withdraw = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "零钱提现已到账500.00元至招商银行(1234)",
                timestampMillis = now
            )
        )
        assertNotNull(withdraw)
        assertEquals(50000L, withdraw!!.amountCents)
        assertEquals(TransactionType.TRANSFER, withdraw.type)
        assertEquals("1234", withdraw.cardTail)
    }

    @Test
    fun `wechat non-payment chat and unconfirmed transfer are ignored`() {
        val chat = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "小明",
                content = "今天午饭花了35元",
                timestampMillis = now
            )
        )
        assertNull(chat)

        val unconfirmedTransfer = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "小明",
                content = "[转账]请你确认收钱 200.00元",
                timestampMillis = now
            )
        )
        assertNull(unconfirmedTransfer)

        val failedPay = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "支付失败：余额不足，未能扣除￥99.00",
                timestampMillis = now
            )
        )
        assertNull(failedPay)
    }

    @Test
    fun `alipay expense income yuebao and transfer notifications`() {
        val expense = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "支付宝交易提醒",
                content = "你已成功向星巴克付款36.00元，使用花呗",
                timestampMillis = now
            )
        )
        assertNotNull(expense)
        assertEquals(3600L, expense!!.amountCents)
        assertEquals(TransactionType.EXPENSE, expense.type)
        assertEquals("星巴克", expense.merchant)
        assertEquals("支付宝花呗", expense.accountHint)
        assertEquals("餐饮美食", expense.category)

        val income = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "支付宝通知",
                content = "支付宝到账88.88元",
                timestampMillis = now
            )
        )
        assertNotNull(income)
        assertEquals(8888L, income!!.amountCents)
        assertEquals(TransactionType.INCOME, income.type)

        val yuebao = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "余额宝",
                content = "余额宝昨日收益0.63元已到账",
                timestampMillis = now
            )
        )
        assertNotNull(yuebao)
        assertEquals(63L, yuebao!!.amountCents)
        assertEquals(TransactionType.INCOME, yuebao.type)
        assertEquals("理财收益", yuebao.category)

        val huabeiRepay = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "花呗",
                content = "花呗还款成功1,250.00元",
                timestampMillis = now
            )
        )
        assertNotNull(huabeiRepay)
        assertEquals(125000L, huabeiRepay!!.amountCents)
        assertEquals(TransactionType.TRANSFER, huabeiRepay.type)
        assertEquals("信用还款", huabeiRepay.category)
    }

    @Test
    fun `alipay marketing and bill-ready notices are ignored`() {
        val billNotice = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "花呗",
                content = "您11月花呗账单已出，账单金额2345.00元",
                timestampMillis = now
            )
        )
        assertNull(billNotice)

        val forest = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "蚂蚁森林",
                content = "好友偷取了你的能量，领红包最高可得88元",
                timestampMillis = now
            )
        )
        assertNull(forest)
    }

    @Test
    fun `sms app notification fallback captures bank sms without sms permission`() {
        val tx = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.xiaomi.mms",
                title = "95555",
                content = "【招商银行】您尾号1234的储蓄卡11月27日12:05财付通消费人民币38.50元，余额12,345.67元。",
                timestampMillis = now
            )
        )
        assertNotNull(tx)
        assertEquals(3850L, tx!!.amountCents)
        assertEquals(TransactionType.EXPENSE, tx.type)
        assertEquals(PaymentPlatform.WECHAT, tx.platform)
        assertEquals("1234", tx.cardTail)
        assertEquals(1234567L, tx.balanceAfterCents)
    }

    @Test
    fun `wechat and alipay extractAccountHint handle 尾号 bridge, tail-less bank alerts, and resist bank-named merchants`() {
        // 1. WeChat 服务通知 with "尾号" between bank name and digits
        val wechatTailBridge = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "招商银行尾号1234消费35.00元",
                timestampMillis = now
            )
        )
        assertNotNull(wechatTailBridge)
        assertEquals("招商银行(1234)", wechatTailBridge!!.accountHint)
        assertEquals("1234", wechatTailBridge.cardTail)
        assertEquals(OriginChannels.walletNotif(WeChatNotificationParser.PACKAGE_WECHAT, "service_notice"), wechatTailBridge.originChannel)

        // 2. WeChat 服务通知 with "尾号为1234的储蓄卡" and tail-before-bank order
        val wechatTailBeforeBank = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "您尾号1234的招商银行信用卡消费35.00元",
                timestampMillis = now
            )
        )
        assertNotNull(wechatTailBeforeBank)
        assertEquals("招商银行信用卡(1234)", wechatTailBeforeBank!!.accountHint)
        assertEquals("1234", wechatTailBeforeBank.cardTail)

        // 3. WeChat 服务通知 tail-less bank card alert (previously fell back to "微信支付"!)
        val wechatTailLess = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "招商银行信用卡消费35.00元",
                timestampMillis = now
            )
        )
        assertNotNull(wechatTailLess)
        assertEquals("招商银行信用卡", wechatTailLess!!.accountHint)
        assertNull(wechatTailLess.cardTail)

        // 4. WeChat 服务通知 using "扣款" must NOT pollute merchant with bank card name
        val wechatDebitCard = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "招商银行信用卡扣款35.00元",
                timestampMillis = now
            )
        )
        assertNotNull(wechatDebitCard)
        assertEquals("招商银行信用卡", wechatDebitCard!!.accountHint)
        assertEquals("微信支付", wechatDebitCard.merchant)

        // 5. Regional bank not in built-in known bank list
        val regionalBank = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "齐鲁银行尾号5678消费35.00元",
                timestampMillis = now
            )
        )
        assertNotNull(regionalBank)
        assertEquals("齐鲁银行(5678)", regionalBank!!.accountHint)
        assertEquals("5678", regionalBank.cardTail)

        // 6. Alipay with "尾号" bridge and tail-less bank card
        val alipayTailBridge = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "支付宝交易提醒",
                content = "你已成功向星巴克付款35.00元，使用招商银行尾号1234储蓄卡",
                timestampMillis = now
            )
        )
        assertNotNull(alipayTailBridge)
        assertEquals("招商银行储蓄卡(1234)", alipayTailBridge!!.accountHint)
        assertEquals("1234", alipayTailBridge.cardTail)

        val alipayTailLess = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "支付宝交易提醒",
                content = "你已成功向星巴克付款35.00元，使用招商银行信用卡",
                timestampMillis = now
            )
        )
        assertNotNull(alipayTailLess)
        assertEquals("招商银行信用卡", alipayTailLess!!.accountHint)
        assertNull(alipayTailLess.cardTail)

        // 7. Clean withdrawal account hint without grabbing "500.00元至"
        val withdraw = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "零钱提现已到账500.00元至招商银行(1234)",
                timestampMillis = now
            )
        )
        assertNotNull(withdraw)
        assertEquals("招商银行(1234)", withdraw!!.accountHint)

        // 8. Negative precision guards: bank-named merchant & store number in parens & credit-card repayment via wallet
        val bankCanteen = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向中国银行食堂付款￥18.50，使用零钱支付",
                timestampMillis = now
            )
        )
        assertNotNull(bankCanteen)
        assertEquals("微信零钱", bankCanteen!!.accountHint)
        assertEquals("中国银行食堂", bankCanteen.merchant)

        val icbcMerchant = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向中国工商银行付款￥18.50，使用零钱支付",
                timestampMillis = now
            )
        )
        assertNotNull(icbcMerchant)
        assertEquals("微信零钱", icbcMerchant!!.accountHint)

        val storeCodeParens = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向瑞幸咖啡(1008店)付款￥18.50，使用零钱支付",
                timestampMillis = now
            )
        )
        assertNotNull(storeCodeParens)
        assertEquals("微信零钱", storeCodeParens!!.accountHint)
        assertNull(storeCodeParens.cardTail, "Store code (1008店) must NEVER be extracted as a bank cardTail!")

        val bankStoreCodeParens = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向中国银行(1008店)付款￥18.50，使用零钱支付",
                timestampMillis = now
            )
        )
        assertNotNull(bankStoreCodeParens)
        assertEquals("微信零钱", bankStoreCodeParens!!.accountHint)
        assertNull(bankStoreCodeParens.cardTail)

        val bankBranchNumber = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向中国银行1008号网点付款￥18.50，使用零钱支付",
                timestampMillis = now
            )
        )
        assertNotNull(bankBranchNumber)
        assertEquals("微信零钱", bankBranchNumber!!.accountHint)
        assertNull(bankBranchNumber.cardTail)

        val bankBareBranchParens = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向中国银行(1008)付款￥18.50，使用零钱支付",
                timestampMillis = now
            )
        )
        assertNotNull(bankBareBranchParens)
        assertEquals("微信零钱", bankBareBranchParens!!.accountHint)
        assertNull(bankBareBranchParens.cardTail)

        val abbrCreditCardCenter = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向招行信用卡中心付款￥18.50，使用零钱支付",
                timestampMillis = now
            )
        )
        assertNotNull(abbrCreditCardCenter)
        assertEquals("微信零钱", abbrCreditCardCenter!!.accountHint)

        val repayTargetViaWallet = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "使用零钱向招商银行信用卡(1234)还款500.00元",
                timestampMillis = now
            )
        )
        assertNotNull(repayTargetViaWallet)
        assertEquals("微信零钱", repayTargetViaWallet!!.accountHint)

        // Multi-bank disambiguation: source card must win AND must NOT steal the target bank's tail!
        val multiBankRepay = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "使用工商银行储蓄卡向招商银行信用卡(1234)还款500.00元",
                timestampMillis = now
            )
        )
        assertNotNull(multiBankRepay)
        assertEquals("工商银行储蓄卡", multiBankRepay!!.accountHint)

        assertEquals(
            "招商银行(1234)",
            com.moneyremember.engine.parser.AmountExtractor.extractBankAccountHint("从招商银行(1234)转入中国工商银行(5678)")
        )

        // Bank abbreviations & space-separated WeChat 服务通知 wordings
        val abbrCases = listOf(
            "招行储蓄卡消费35.00元" to "招商银行储蓄卡",
            "建行信用卡消费35.00元" to "建设银行信用卡",
            "农行储蓄卡消费35.00元" to "农业银行储蓄卡",
            "邮储信用卡消费35.00元" to "邮储银行信用卡",
            "招行尾号1234消费35.00元" to "招商银行(1234)",
            "招商银行 您在支付宝消费35.00元" to "招商银行",
            "招商银行 11月28日消费35.00元" to "招商银行"
        )
        for ((content, expectedHint) in abbrCases) {
            val parsed = engine.parseNotification(
                RawNotificationEvent(
                    packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                    title = "服务通知",
                    content = content,
                    timestampMillis = now
                )
            )
            assertNotNull(parsed, "Expected parsed transaction for '$content'")
            assertEquals(expectedHint, parsed!!.accountHint, "Wrong accountHint for '$content'")
        }

        // Date clause after "于" must NOT pollute merchant, and real merchant after "在" must still be captured
        val datedBankAlert = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "招商银行尾号1234于11月28日12:05消费35.00元",
                timestampMillis = now
            )
        )
        assertNotNull(datedBankAlert)
        assertEquals("微信支付", datedBankAlert!!.merchant)
        assertEquals("招商银行(1234)", datedBankAlert.accountHint)

        val datedWithMerchant = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "招商银行借记卡尾号1234于11月28日在星巴克消费35.00元",
                timestampMillis = now
            )
        )
        assertNotNull(datedWithMerchant)
        assertEquals("星巴克", datedWithMerchant!!.merchant)
        assertEquals("招商银行借记卡(1234)", datedWithMerchant.accountHint)

        // WeChat 服务通知 bank income alert ("入账")
        val bankIncomeAlert = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "招商银行储蓄卡入账500.00元",
                timestampMillis = now
            )
        )
        assertNotNull(bankIncomeAlert)
        assertEquals(TransactionType.INCOME, bankIncomeAlert!!.type)
        assertEquals("招商银行储蓄卡", bankIncomeAlert.accountHint)

        // Ordinary word starting with bank abbreviation ("平安夜") must NOT false-positive as 平安银行
        val pinganEve = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：平安夜消费35.00元",
                timestampMillis = now
            )
        )
        assertNotNull(pinganEve)
        assertEquals("微信支付", pinganEve!!.accountHint)

        val alipayBankProperty = engine.parseNotification(
            RawNotificationEvent(
                packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
                title = "支付宝交易提醒",
                content = "你已成功向招商银行物业付款50.00元，使用花呗",
                timestampMillis = now
            )
        )
        assertNotNull(alipayBankProperty)
        assertEquals("支付宝花呗", alipayBankProperty!!.accountHint)

        val creditCardCenterMerchant = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信支付凭证：向中国银行信用卡中心付款￥18.50，使用零钱支付",
                timestampMillis = now
            )
        )
        assertNotNull(creditCardCenterMerchant)
        assertEquals("微信零钱", creditCardCenterMerchant!!.accountHint)

        val maskedCardDebit = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "服务通知",
                content = "您尾号1234卡扣款35.00元",
                timestampMillis = now
            )
        )
        assertNotNull(maskedCardDebit)
        assertEquals("银行卡(1234)", maskedCardDebit!!.accountHint)
        assertEquals("微信支付", maskedCardDebit.merchant)
    }

    @Test
    fun `GenericPaymentNotificationParser covers PDD, MiPay, Meituan Takeout and filters logistics and promo spam`() {
        assertTrue(GenericPaymentNotificationParser.isKnownPackage("com.xunmeng.pinduoduo"))
        assertTrue(GenericPaymentNotificationParser.isKnownPackage("com.mipay.wallet"))
        assertTrue(GenericPaymentNotificationParser.isKnownPackage("com.huawei.wallet"))
        assertTrue(GenericPaymentNotificationParser.isKnownPackage("com.sankuai.meituan.takeoutnew"))
        assertTrue(GenericPaymentNotificationParser.isKnownPackage("com.jd.jrapp"))

        // PDD genuine payment parses cleanly
        val pddPay = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.xunmeng.pinduoduo",
                title = "拼多多",
                content = "支付成功：您已成功支付19.90元",
                timestampMillis = now
            )
        )
        assertNotNull(pddPay)
        assertEquals(1990L, pddPay!!.amountCents)
        assertEquals(TransactionType.EXPENSE, pddPay.type)
        assertEquals(OriginChannels.merchantNotif("com.xunmeng.pinduoduo"), pddPay.originChannel)

        // PDD logistics / group-buy / promo notifications are ALL filtered out
        val pddNoises = listOf(
            "拼单成功：您支付的19.90元商品即将发货",
            "商品已发货：您支付的19.90元快递已揽收",
            "您的快递已到达菜鸟驿站，您支付的19.90元包裹请凭取件码领取",
            "多多果园：支付0.01元领水果",
            "确认收货提醒：您支付的19.90元商品已签收"
        )
        for (noise in pddNoises) {
            assertNull(
                engine.parseNotification(
                    RawNotificationEvent(
                        packageName = "com.xunmeng.pinduoduo",
                        title = "拼多多",
                        content = noise,
                        timestampMillis = now
                    )
                ),
                "PDD noise must be ignored: $noise"
            )
        }

        // Meituan Takeout delivery/kitchen updates filtered out, genuine payment parsed
        assertNull(
            engine.parseNotification(
                RawNotificationEvent(
                    packageName = "com.sankuai.meituan.takeoutnew",
                    title = "美团外卖",
                    content = "商家已出餐，您支付的35.00元外卖骑手已取餐",
                    timestampMillis = now
                )
            )
        )
        val takeoutPay = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.sankuai.meituan.takeoutnew",
                title = "美团外卖",
                content = "您已成功支付35.00元",
                timestampMillis = now
            )
        )
        assertNotNull(takeoutPay)
        assertEquals(3500L, takeoutPay!!.amountCents)

        // MiPay genuine bank card tap parses cleanly, while loan/coupon spam is ignored
        val miPay = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.mipay.wallet",
                title = "小米Pay",
                content = "招商银行尾号1234消费35.00元",
                timestampMillis = now
            )
        )
        assertNotNull(miPay)
        assertEquals(3500L, miPay!!.amountCents)
        assertEquals("1234", miPay.cardTail)
        assertEquals(OriginChannels.bankNotif("com.mipay.wallet"), miPay.originChannel)

        assertNull(
            engine.parseNotification(
                RawNotificationEvent(
                    packageName = "com.mipay.wallet",
                    title = "小米钱包",
                    content = "天星金融借款最高可借200000元，消费无忧",
                    timestampMillis = now
                )
            )
        )
        assertNull(
            engine.parseNotification(
                RawNotificationEvent(
                    packageName = "com.mipay.wallet",
                    title = "小米钱包",
                    content = "领券享消费券10.00元",
                    timestampMillis = now
                )
            )
        )
        assertNull(
            engine.parseNotification(
                RawNotificationEvent(
                    packageName = "cmb.pb",
                    title = "招商银行",
                    content = "招商银行信用卡还款提醒：本期最低还款450.00元，最后还款日12月15日",
                    timestampMillis = now
                )
            )
        )

        // Regression guards: credit-limit, statement-amount, promo, and coupon-redemption notices must NOT fall through!
        val falsePositiveCases = listOf(
            Triple("cmb.pb", "招商银行", "您11月信用卡账单金额4500.00元，请按时还款"),
            Triple("com.jd.jrapp", "京东金融", "您有50000元消费额度待激活"),
            Triple("com.mipay.wallet", "小米钱包", "免费领10元红包，消费立享"),
            Triple("com.unionpay", "云闪付", "周末消费满100元返现20元"),
            Triple("com.sankuai.meituan", "美团", "您支付的88.00元团购券已核销"),
            Triple("com.sankuai.meituan.takeoutnew", "美团外卖", "您的35.00元付款订单商家正在备餐"),
            Triple("com.jingdong.app.mall", "京东", "您的88.00元付款订单已由商家打包，等待揽件"),
            Triple("com.xunmeng.pinduoduo", "拼多多", "邀请好友拼团，只需支付0.01元拿大奖"),
            Triple("com.xunmeng.pinduoduo", "拼多多", "百亿补贴：今日消费满100元送20元")
        )
        for ((pkg, title, content) in falsePositiveCases) {
            assertNull(
                engine.parseNotification(
                    RawNotificationEvent(packageName = pkg, title = title, content = content, timestampMillis = now)
                ),
                "False positive must be ignored for $pkg: $content"
            )
        }

        // Multi-line bundled commerce notification with old logistics line + new payment line must parse cleanly!
        val multiLinePdd = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.xunmeng.pinduoduo",
                title = "拼多多",
                content = "您的19.90元商品已发货\n支付成功：您已成功支付35.00元",
                timestampMillis = now
            )
        )
        assertNotNull(multiLinePdd)
        assertEquals(3500L, multiLinePdd!!.amountCents)

        // Status title ("支付成功") must map to generic merchant placeholder, NOT literal "支付成功"
        val pddStatusTitle = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.xunmeng.pinduoduo",
                title = "支付成功",
                content = "您已成功支付19.90元",
                timestampMillis = now
            )
        )
        assertNotNull(pddStatusTitle)
        assertEquals("拼多多消费", pddStatusTitle!!.merchant)

        // Regional bank on MiPay and 工银e生活 normalization
        val miPayRegional = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.mipay.wallet",
                title = "小米Pay",
                content = "齐鲁银行尾号5678消费35.00元",
                timestampMillis = now
            )
        )
        assertNotNull(miPayRegional)
        assertEquals("齐鲁银行(5678)", miPayRegional!!.accountHint)

        val icbcElife = engine.parseNotification(
            RawNotificationEvent(
                packageName = "com.icbc.elife",
                title = "工银e生活",
                content = "您尾号8899信用卡消费35.00元",
                timestampMillis = now
            )
        )
        assertNotNull(icbcElife)
        assertEquals("工商银行信用卡(8899)", icbcElife!!.accountHint)
    }
}
