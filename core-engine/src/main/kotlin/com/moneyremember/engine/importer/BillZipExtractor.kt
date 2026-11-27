package com.moneyremember.engine.importer

import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.exception.ZipException
import java.io.File
import java.nio.charset.Charset

data class ExtractedBillCsv(
    val fileName: String,
    val bytes: ByteArray
)

class BillZipPasswordRequiredException(message: String = "该账单 ZIP 已加密，请输入微信/支付宝发送的 6 位解压密码") :
    Exception(message)

class BillZipWrongPasswordException(message: String = "解压密码不正确，请核对微信/支付宝发来的 6 位数字密码") :
    Exception(message)

/**
 * Extracts official WeChat / Alipay bill CSV files from plain CSV or password-protected ZIP archives.
 * Supports both ZipCrypto (WeChat official bill export) and AES-encrypted ZIPs with GB18030/UTF-8 Chinese filenames.
 */
object BillZipExtractor {

    private val billPasswordRegexes = listOf(
        Regex("""(?:账单解压码|解压密码|解压码|提取码|查看密码)\s*[:：为是]?\s*(\d{6})"""),
        Regex("""(\d{6})\s*(?:为解压密码|是解压码)""")
    )

    fun isZipBytes(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() && // 'P'
            bytes[1] == 0x4B.toByte() && // 'K'
            (bytes[2] == 0x03.toByte() || bytes[2] == 0x05.toByte() || bytes[2] == 0x07.toByte())
    }

    fun isEncryptedZip(bytes: ByteArray): Boolean {
        if (!isZipBytes(bytes)) return false
        val temp = File.createTempFile("autoledger_chk_", ".zip")
        return try {
            temp.writeBytes(bytes)
            ZipFile(temp).use { zip ->
                zip.isEncrypted || zip.fileHeaders.any { it.isEncrypted }
            }
        } catch (_: Exception) {
            false
        } finally {
            temp.delete()
        }
    }

    fun extractBillCsvFiles(
        rawBytes: ByteArray,
        fileNameHint: String = "bill.csv",
        password: String? = null
    ): List<ExtractedBillCsv> {
        if (!isZipBytes(rawBytes)) {
            return listOf(ExtractedBillCsv(fileName = fileNameHint, bytes = rawBytes))
        }

        val tempZip = File.createTempFile("autoledger_bill_", ".zip")
        try {
            tempZip.writeBytes(rawBytes)
            val zip = ZipFile(tempZip)
            // WeChat & Alipay Windows-generated zips often store Chinese filenames in GB18030/GBK
            runCatching { zip.charset = Charset.forName("GB18030") }

            zip.use { zf ->
                val headers = zf.fileHeaders.filter { !it.isDirectory }
                val needsPassword = zf.isEncrypted || headers.any { it.isEncrypted }
                val cleanPwd = password?.trim().orEmpty()

                if (needsPassword && cleanPwd.isEmpty()) {
                    throw BillZipPasswordRequiredException()
                }
                if (cleanPwd.isNotEmpty()) {
                    zf.setPassword(cleanPwd.toCharArray())
                }

                val csvHeaders = headers.filter {
                    val lower = it.fileName.lowercase()
                    lower.endsWith(".csv") || lower.endsWith(".txt")
                }.ifEmpty { headers }

                val results = mutableListOf<ExtractedBillCsv>()
                for (header in csvHeaders) {
                    try {
                        val content = zf.getInputStream(header).use { it.readBytes() }
                        if (content.isNotEmpty()) {
                            results.add(ExtractedBillCsv(fileName = header.fileName.substringAfterLast('/'), bytes = content))
                        }
                    } catch (ze: ZipException) {
                        if (ze.type == ZipException.Type.WRONG_PASSWORD ||
                            ze.message?.contains("password", ignoreCase = true) == true ||
                            ze.message?.contains("crc", ignoreCase = true) == true
                        ) {
                            throw BillZipWrongPasswordException()
                        }
                        throw ze
                    }
                }
                return results
            }
        } finally {
            tempZip.delete()
        }
    }

    /**
     * Automatically captures WeChat's 6-digit official bill archive password from notifications or clipboard text.
     */
    fun extractWeChatBillPasswordHint(text: String): String? {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return null
        for (regex in billPasswordRegexes) {
            regex.find(cleaned)?.groupValues?.getOrNull(1)?.let { return it }
        }
        // Bare 6-digit numeric string (e.g. user clicked WeChat's "复制解压码" button)
        if (cleaned.matches(Regex("""^\d{6}$"""))) {
            return cleaned
        }
        return null
    }
}
