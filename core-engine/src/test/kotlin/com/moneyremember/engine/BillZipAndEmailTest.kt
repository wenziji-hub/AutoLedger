package com.moneyremember.engine

import com.moneyremember.engine.importer.BillCsvImporter
import com.moneyremember.engine.importer.BillZipExtractor
import com.moneyremember.engine.importer.BillZipPasswordRequiredException
import com.moneyremember.engine.importer.BillZipWrongPasswordException
import com.moneyremember.engine.importer.EmailBillFetcher
import com.moneyremember.engine.importer.MimeBillParser
import com.moneyremember.engine.model.TransactionType
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.charset.Charset
import java.util.Base64

class BillZipAndEmailTest {

    private val sampleWeChatCsv = """
        微信支付账单明细,,,,,,,,
        微信昵称：[蚊],,,,,,,,
        ----------------------微信支付账单明细列表--------------------,,,,,,,,
        交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
        2026-11-27 18:14:16,转账,孙奇远,/,支出,¥0.01,零钱,对方已收钱,4200002418202611270000000001,/,/
        2026-11-27 18:20:05,转账,孙奇远,/,收入,¥66.00,零钱,已存入零钱,4200002418202611270000000002,/,/
    """.trimIndent()

    private fun createEncryptedWeChatZip(password: String): ByteArray {
        val tempCsv = File.createTempFile("wx_bill_", ".csv")
        val tempZip = File.createTempFile("wx_bill_", ".zip")
        tempZip.delete()
        return try {
            tempCsv.writeText(sampleWeChatCsv, Charsets.UTF_8)
            val params = ZipParameters().apply {
                isEncryptFiles = true
                encryptionMethod = EncryptionMethod.ZIP_STANDARD
                fileNameInZip = "微信支付账单(20261127-20261127).csv"
            }
            ZipFile(tempZip, password.toCharArray()).use { zip ->
                zip.addFile(tempCsv, params)
            }
            tempZip.readBytes()
        } finally {
            tempCsv.delete()
            tempZip.delete()
        }
    }

    @Test
    fun `extracts password-protected wechat official zip and rejects missing or wrong passwords`() {
        val zipBytes = createEncryptedWeChatZip("654321")
        assertTrue(BillZipExtractor.isZipBytes(zipBytes))
        assertTrue(BillZipExtractor.isEncryptedZip(zipBytes))

        assertThrows(BillZipPasswordRequiredException::class.java) {
            BillZipExtractor.extractBillCsvFiles(zipBytes, "wechat.zip", password = null)
        }
        assertThrows(BillZipWrongPasswordException::class.java) {
            BillZipExtractor.extractBillCsvFiles(zipBytes, "wechat.zip", password = "000000")
        }

        val entries = BillZipExtractor.extractBillCsvFiles(zipBytes, "wechat.zip", password = "654321")
        assertEquals(1, entries.size)
        val parsed = BillCsvImporter.parseCsv(BillCsvImporter.decodeBytesSmart(entries[0].bytes))
        assertEquals("微信支付官方账单", parsed.sourceLabel)
        assertEquals(2, parsed.parsedTransactions.size)
        assertEquals(1L, parsed.parsedTransactions[0].amountCents)
        assertEquals(TransactionType.EXPENSE, parsed.parsedTransactions[0].type)
        assertEquals(6600L, parsed.parsedTransactions[1].amountCents)
        assertEquals(TransactionType.INCOME, parsed.parsedTransactions[1].type)
    }

    @Test
    fun `extracts 6-digit bill password hint from wechat notification and clipboard`() {
        assertEquals("654321", BillZipExtractor.extractWeChatBillPasswordHint("微信支付 账单解压码：654321"))
        assertEquals("123456", BillZipExtractor.extractWeChatBillPasswordHint("您的账单解压密码为 123456，请妥善保管"))
        assertEquals("889900", BillZipExtractor.extractWeChatBillPasswordHint("889900"))
    }

    @Test
    fun `decodes rfc2047 subjects and extracts encrypted zip attachment from multipart email`() {
        val utf8Subject = "=?UTF-8?B?" + Base64.getEncoder().encodeToString("微信支付-账单流水文件".toByteArray(Charsets.UTF_8)) + "?="
        assertEquals("微信支付-账单流水文件", MimeBillParser.decodeRfc2047(utf8Subject))

        val gbkSubject = "=?GBK?B?" + Base64.getEncoder().encodeToString("支付宝交易流水证明".toByteArray(Charset.forName("GB18030"))) + "?="
        assertEquals("支付宝交易流水证明", MimeBillParser.decodeRfc2047(gbkSubject))

        assertTrue(MimeBillParser.isBillEmail("微信支付-账单流水文件", "wxpay@tenpay.com"))
        assertTrue(MimeBillParser.isBillEmail("支付宝交易记录明细", "service@mail.alipay.com"))
        assertFalse(MimeBillParser.isBillEmail("双十一促销广告", "promo@shop.com"))

        val zipBytes = createEncryptedWeChatZip("908172")
        val b64Zip = Base64.getMimeEncoder(76, "\r\n".toByteArray()).encodeToString(zipBytes)
        val encodedFileName = "=?UTF-8?B?" + Base64.getEncoder().encodeToString("微信支付账单.zip".toByteArray(Charsets.UTF_8)) + "?="

        val rawEmail = (
            "From: wxpay@tenpay.com\r\n" +
                "Subject: $utf8Subject\r\n" +
                "MIME-Version: 1.0\r\n" +
                "Content-Type: multipart/mixed; boundary=\"BOUND_AUTOLEDGER_123\"\r\n" +
                "\r\n" +
                "--BOUND_AUTOLEDGER_123\r\n" +
                "Content-Type: text/plain; charset=UTF-8\r\n" +
                "\r\n" +
                "您好，附件为您的微信支付账单流水文件。\r\n" +
                "--BOUND_AUTOLEDGER_123\r\n" +
                "Content-Type: application/zip; name=\"$encodedFileName\"\r\n" +
                "Content-Disposition: attachment; filename=\"$encodedFileName\"\r\n" +
                "Content-Transfer-Encoding: base64\r\n" +
                "\r\n" +
                b64Zip + "\r\n" +
                "--BOUND_AUTOLEDGER_123--\r\n"
            ).toByteArray(Charsets.ISO_8859_1)

        val attachments = MimeBillParser.extractBillAttachments(rawEmail)
        assertEquals(1, attachments.size)
        assertEquals("微信支付账单.zip", attachments[0].first)

        // End-to-end decrypt and parse!
        val csvEntries = BillZipExtractor.extractBillCsvFiles(attachments[0].second, attachments[0].first, "908172")
        assertEquals(1, csvEntries.size)
        val parsed = BillCsvImporter.parseCsv(BillCsvImporter.decodeBytesSmart(csvEntries[0].bytes))
        assertEquals(2, parsed.parsedTransactions.size)
    }

    @Test
    fun `infers imap provider preset from qq 163 126 and gmail addresses`() {
        assertEquals("imap.qq.com", EmailBillFetcher.inferPresetForEmail("12345@qq.com")?.imapHost)
        assertEquals("imap.163.com", EmailBillFetcher.inferPresetForEmail("user@163.com")?.imapHost)
        assertEquals("imap.126.com", EmailBillFetcher.inferPresetForEmail("user@126.com")?.imapHost)
        assertEquals("imap.gmail.com", EmailBillFetcher.inferPresetForEmail("user@gmail.com")?.imapHost)
    }
}
