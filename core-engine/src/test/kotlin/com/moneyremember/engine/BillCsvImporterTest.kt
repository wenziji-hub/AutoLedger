package com.moneyremember.engine

import com.moneyremember.engine.importer.BillCsvImporter
import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.ExistingRecordSnapshot
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.TransactionType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.charset.Charset
import java.time.LocalDateTime
import java.time.ZoneId

class BillCsvImporterTest {

    private val shanghai = ZoneId.of("Asia/Shanghai")

    @Test
    fun `parses wechat official csv and reconciles against live-captured records`() {
        val wechatCsv = """
            微信支付账单明细,,,,,,,,
            微信昵称：[测试用户],,,,,,,,
            ----------------------微信支付账单明细列表--------------------,,,,,,,,
            交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
            2026-11-27 08:30:10,商户消费,瑞幸咖啡,生椰拿铁,支出,¥18.50,零钱,支付成功,4200002418000000000000000001,M001,/
            2026-11-27 12:15:00,商户消费,腾讯视频,自动续费VIP,支出,¥25.00,招商银行储蓄卡(1234),支付成功,4200002418000000000000000002,M002,/
            2026-11-27 14:00:00,微信红包,老王,恭喜发财,收入,¥66.66,零钱,已存入零钱,4200002418000000000000000003,M003,/
            2026-11-27 15:00:00,零钱提现,招商银行,/,不计收支,¥500.00,零钱,提现已到账,4200002418000000000000000004,M004,/
            2026-11-27 16:00:00,商户消费,某网店,测试商品,支出,¥99.00,零钱,交易关闭,4200002418000000000000000005,M005,/
        """.trimIndent()

        val parsed = BillCsvImporter.parseCsv(wechatCsv, zoneId = shanghai)
        assertEquals("微信支付官方账单", parsed.sourceLabel)
        assertEquals(4, parsed.parsedTransactions.size) // 5th row closed => skipped

        val coffeeTime = LocalDateTime.of(2026, 11, 27, 8, 30, 15).atZone(shanghai).toInstant().toEpochMilli()
        val alreadyAutoCaptured = ExistingRecordSnapshot(
            id = 1L,
            amountCents = 1850L,
            type = TransactionType.EXPENSE,
            platform = PaymentPlatform.WECHAT,
            merchant = "瑞幸咖啡",
            accountHint = "微信零钱",
            occurredAtMillis = coffeeTime,
            sources = setOf(CaptureSource.ACCESSIBILITY)
        )

        val report = BillCsvImporter.reconcile(parsed, listOf(alreadyAutoCaptured))
        // Coffee was already live-captured => merged (enriched with official tradeNo), NOT duplicated!
        assertEquals(1, report.toMerge.size)
        assertEquals("4200002418000000000000000001", report.toMerge.first().mergedTradeNo)
        // Missed Tencent Video auto-debit + Red Packet + Withdraw => 3 inserted
        assertEquals(3, report.toInsert.size)
        assertEquals("腾讯视频", report.toInsert[0].merchant)
        assertEquals("休闲娱乐", report.toInsert[0].category)
        assertEquals(TransactionType.INCOME, report.toInsert[1].type)
        assertEquals(TransactionType.TRANSFER, report.toInsert[2].type)
    }

    @Test
    fun `parses gbk encoded alipay official csv seamlessly`() {
        val alipayCsv = """
            ------------------------------------------------------------------------------------
            支付宝交易记录明细查询
            ------------------------------------------------------------------------------------
            交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注
            2026-11-27 09:10:00,交通出行,滴滴出行,didi@example.com,快车订单,支出,24.60,花呗,交易成功,2026112722001400000000000001,S001,
            2026-11-27 18:20:00,投资理财,天弘基金,tianhong@example.com,余额宝收益,收入,1.25,余额宝,交易成功,2026112722001400000000000002,S002,
        """.trimIndent()

        val gbkBytes = alipayCsv.toByteArray(Charset.forName("GB18030"))
        val decoded = BillCsvImporter.decodeBytesSmart(gbkBytes)
        val parsed = BillCsvImporter.parseCsv(decoded, zoneId = shanghai)

        assertEquals("支付宝官方账单", parsed.sourceLabel)
        assertEquals(2, parsed.parsedTransactions.size)
        assertEquals(2460L, parsed.parsedTransactions[0].amountCents)
        assertEquals("交通出行", parsed.parsedTransactions[0].category)
        assertEquals("花呗", parsed.parsedTransactions[0].accountHint)
        assertEquals(125L, parsed.parsedTransactions[1].amountCents)
        assertEquals(TransactionType.INCOME, parsed.parsedTransactions[1].type)
        assertEquals("理财收益", parsed.parsedTransactions[1].category)
    }
}
