package com.moneyremember.engine.importer

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.Charset
import java.util.Base64
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class EmailProviderPreset(
    val id: String,
    val label: String,
    val imapHost: String,
    val imapPort: Int,
    val guideHint: String
)

data class EmailBillConfig(
    val email: String,
    val authCode: String,
    val imapHost: String,
    val imapPort: Int = 993
)

data class FetchedEmailAttachment(
    val subject: String,
    val sender: String,
    val dateHeader: String,
    val fileName: String,
    val bytes: ByteArray
)

data class EmailBillFetchResult(
    val scannedCount: Int,
    val attachments: List<FetchedEmailAttachment>
)

/**
 * Pure-Kotlin MIME / RFC-2047 parser for official WeChat & Alipay bill emails.
 * Zero reflection, zero javax.mail bloat, 100% unit-testable.
 */
object MimeBillParser {

    private val encodedWordRegex = Regex("""=\?([^?]+)\?([bBqQ])\?([^?]+)\?=""")

    fun decodeRfc2047(raw: String): String {
        if (!raw.contains("=?")) return raw.trim()
        // Per RFC 2047, whitespace between adjacent encoded words is ignored
        val collapsed = raw.replace(Regex("""\?=\s+=\?"""), "?==?")
        return encodedWordRegex.replace(collapsed) { match ->
            val charsetName = match.groupValues[1].trim()
            val encoding = match.groupValues[2].uppercase()
            val payload = match.groupValues[3]
            val charset = resolveCharset(charsetName)
            try {
                val decodedBytes = when (encoding) {
                    "B" -> Base64.getMimeDecoder().decode(payload)
                    "Q" -> decodeQuotedPrintable(payload.replace('_', ' '))
                    else -> payload.toByteArray(Charsets.ISO_8859_1)
                }
                String(decodedBytes, charset)
            } catch (_: Exception) {
                match.value
            }
        }.trim()
    }

    fun isBillEmail(subject: String, sender: String): Boolean {
        val combined = "$subject $sender".lowercase()
        return combined.contains("微信支付") ||
            combined.contains("微信账单") ||
            combined.contains("支付账单") ||
            combined.contains("个人对账") ||
            combined.contains("账单流水") ||
            combined.contains("支付宝") ||
            combined.contains("交易流水") ||
            combined.contains("交易记录明细") ||
            combined.contains("tenpay.com") ||
            combined.contains("alipay.com")
    }

    fun parseHeaders(headerBlock: String): Map<String, String> {
        val unfolded = headerBlock
            .replace("\r\n", "\n")
            .replace(Regex("""\n[ \t]+"""), " ")
        val result = LinkedHashMap<String, String>()
        for (line in unfolded.lineSequence()) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            result[name] = value
        }
        return result
    }

    fun extractBillAttachments(rawRfc822: ByteArray): List<Pair<String, ByteArray>> {
        val out = mutableListOf<Pair<String, ByteArray>>()
        parseMimeEntity(rawRfc822, out, depth = 0)
        return out
    }

    private fun parseMimeEntity(entityBytes: ByteArray, out: MutableList<Pair<String, ByteArray>>, depth: Int) {
        if (depth > 6) return
        val splitIdx = findHeaderBodySeparator(entityBytes)
        if (splitIdx < 0) return

        val headerText = String(entityBytes, 0, splitIdx, Charsets.ISO_8859_1)
        val bodyStart = if (splitIdx + 3 < entityBytes.size &&
            entityBytes[splitIdx] == '\r'.code.toByte() &&
            entityBytes[splitIdx + 1] == '\n'.code.toByte() &&
            entityBytes[splitIdx + 2] == '\r'.code.toByte() &&
            entityBytes[splitIdx + 3] == '\n'.code.toByte()
        ) {
            splitIdx + 4
        } else {
            splitIdx + 2
        }
        if (bodyStart >= entityBytes.size) return

        val headers = parseHeaders(headerText)
        val contentType = headers["content-type"].orEmpty()
        val contentDisposition = headers["content-disposition"].orEmpty()
        val transferEncoding = headers["content-transfer-encoding"].orEmpty().lowercase()

        val boundary = extractParam(contentType, "boundary")
        if (boundary != null && contentType.lowercase().contains("multipart/")) {
            val bodyStr = String(entityBytes, bodyStart, entityBytes.size - bodyStart, Charsets.ISO_8859_1)
            val marker = "--$boundary"
            val parts = bodyStr.split(marker)
            for (i in 1 until parts.size) {
                var part = parts[i]
                if (part.startsWith("--")) break // closing boundary
                part = part.removePrefix("\r\n").removePrefix("\n")
                part = part.removeSuffix("\r\n").removeSuffix("\n")
                if (part.isNotBlank()) {
                    parseMimeEntity(part.toByteArray(Charsets.ISO_8859_1), out, depth + 1)
                }
            }
            return
        }

        val rawName = extractFilename(contentDisposition) ?: extractFilename(contentType)
        val decodedName = rawName?.let { decodeRfc2047(it) }?.trim().orEmpty()
        val isTargetAttachment = decodedName.lowercase().endsWith(".zip") ||
            decodedName.lowercase().endsWith(".csv") ||
            contentType.lowercase().contains("application/zip") ||
            contentType.lowercase().contains("application/x-zip") ||
            contentType.lowercase().contains("text/csv")

        if (isTargetAttachment) {
            val rawBody = entityBytes.copyOfRange(bodyStart, entityBytes.size)
            val decodedBytes = when {
                transferEncoding.contains("base64") -> {
                    val cleanB64 = String(rawBody, Charsets.ISO_8859_1).replace(Regex("""\s+"""), "")
                    runCatching { Base64.getDecoder().decode(cleanB64) }
                        .getOrElse { Base64.getMimeDecoder().decode(rawBody) }
                }
                transferEncoding.contains("quoted-printable") -> {
                    decodeQuotedPrintable(String(rawBody, Charsets.ISO_8859_1))
                }
                else -> rawBody
            }
            if (decodedBytes.isNotEmpty()) {
                val safeName = decodedName.ifBlank {
                    if (BillZipExtractor.isZipBytes(decodedBytes)) "bill.zip" else "bill.csv"
                }
                out.add(Pair(safeName, decodedBytes))
            }
        }
    }

    private fun extractFilename(headerVal: String): String? {
        if (headerVal.isBlank()) return null
        // RFC 2231 extended parameter: filename*=utf-8''...
        Regex("""(?:file)?name\*\s*=\s*([^;\s]+)""", RegexOption.IGNORE_CASE).find(headerVal)?.let { m ->
            val v = m.groupValues[1].trim().trim('"')
            val parts = v.split("''", limit = 2)
            if (parts.size == 2) {
                val cs = parts[0].ifBlank { "UTF-8" }
                return runCatching { URLDecoder.decode(parts[1], resolveCharset(cs).name()) }.getOrDefault(parts[1])
            }
        }
        // Standard filename="..." or name="..."
        return extractParam(headerVal, "filename") ?: extractParam(headerVal, "name")
    }

    private fun extractParam(headerVal: String, paramName: String): String? {
        val quoted = Regex("""\b$paramName\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE).find(headerVal)
        if (quoted != null) return quoted.groupValues[1]
        val bare = Regex("""\b$paramName\s*=\s*([^;\s]+)""", RegexOption.IGNORE_CASE).find(headerVal)
        return bare?.groupValues?.get(1)
    }

    private fun findHeaderBodySeparator(bytes: ByteArray): Int {
        for (i in 0 until bytes.size - 1) {
            if (i + 3 < bytes.size &&
                bytes[i] == '\r'.code.toByte() &&
                bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() &&
                bytes[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
            if (bytes[i] == '\n'.code.toByte() && bytes[i + 1] == '\n'.code.toByte()) {
                return i
            }
        }
        return -1
    }

    private fun decodeQuotedPrintable(input: String): ByteArray {
        val softRemoved = input.replace("=\r\n", "").replace("=\n", "")
        val out = ByteArrayOutputStream(softRemoved.length)
        var i = 0
        while (i < softRemoved.length) {
            val ch = softRemoved[i]
            if (ch == '=' && i + 2 < softRemoved.length) {
                val hex = softRemoved.substring(i + 1, i + 3)
                val parsed = hex.toIntOrNull(16)
                if (parsed != null) {
                    out.write(parsed)
                    i += 3
                    continue
                }
            }
            out.write(ch.code and 0xFF)
            i++
        }
        return out.toByteArray()
    }

    private fun resolveCharset(name: String): Charset {
        return try {
            when (name.uppercase()) {
                "GB2312", "GBK" -> Charset.forName("GB18030")
                else -> Charset.forName(name)
            }
        } catch (_: Exception) {
            Charsets.UTF_8
        }
    }
}

/**
 * Lightweight, zero-dependency IMAPS (TLS 993) client tailored for fetching WeChat & Alipay official bill attachments
 * from QQ Mail, 163/126 NetEase Mail (with mandatory RFC 2971 ID handshake), Gmail, or custom IMAP servers.
 */
object EmailBillFetcher {

    val PROVIDER_PRESETS = listOf(
        EmailProviderPreset(
            id = "qq",
            label = "QQ 邮箱",
            imapHost = "imap.qq.com",
            imapPort = 993,
            guideHint = "打开 QQ 邮箱网页版 → 设置 → 账号 → 开启 IMAP/SMTP 服务 → 获取 16 位授权码"
        ),
        EmailProviderPreset(
            id = "163",
            label = "163 邮箱",
            imapHost = "imap.163.com",
            imapPort = 993,
            guideHint = "打开网易 163 邮箱 → 设置 → POP3/SMTP/IMAP → 开启 IMAP/SMTP 服务 → 新增授权密码"
        ),
        EmailProviderPreset(
            id = "126",
            label = "126 邮箱",
            imapHost = "imap.126.com",
            imapPort = 993,
            guideHint = "打开网易 126 邮箱 → 设置 → POP3/SMTP/IMAP → 开启 IMAP/SMTP 服务 → 新增授权密码"
        ),
        EmailProviderPreset(
            id = "gmail",
            label = "Gmail",
            imapHost = "imap.gmail.com",
            imapPort = 993,
            guideHint = "开启 Google 两步验证后，在账号安全中生成 16 位「应用专用密码」"
        )
    )

    fun inferPresetForEmail(email: String): EmailProviderPreset? {
        val domain = email.substringAfter('@', "").lowercase().trim()
        return when {
            domain == "qq.com" || domain == "foxmail.com" -> PROVIDER_PRESETS[0]
            domain == "163.com" -> PROVIDER_PRESETS[1]
            domain == "126.com" -> PROVIDER_PRESETS[2]
            domain == "gmail.com" -> PROVIDER_PRESETS[3]
            else -> null
        }
    }

    fun fetchLatestBillAttachments(
        config: EmailBillConfig,
        maxRecentMessages: Int = 30,
        maxMatchedEmails: Int = 3
    ): EmailBillFetchResult {
        val email = config.email.trim()
        val authCode = config.authCode.trim()
        val host = config.imapHost.trim()
        val port = config.imapPort

        require(email.contains("@")) { "请输入正确的邮箱地址" }
        require(authCode.isNotBlank()) { "请输入邮箱 IMAP 授权码（非登录密码）" }
        require(host.isNotBlank()) { "请输入 IMAP 服务器地址" }

        val factory = SSLSocketFactory.getDefault()
        val socket = (factory.createSocket() as SSLSocket)
        socket.soTimeout = 25_000

        try {
            socket.connect(InetSocketAddress(host, port), 15_000)
            socket.startHandshake()

            val input = BufferedInputStream(socket.inputStream, 64 * 1024)
            val writer = OutputStreamWriter(socket.outputStream, Charsets.UTF_8)
            var tagCounter = 1

            fun nextTag(): String = "A${(tagCounter++).toString().padStart(3, '0')}"

            fun readLineAscii(): String? {
                val buf = ByteArrayOutputStream(128)
                var gotAny = false
                while (true) {
                    val b = input.read()
                    if (b == -1) return if (gotAny) buf.toString("ISO-8859-1") else null
                    gotAny = true
                    if (b == '\n'.code) break
                    if (b != '\r'.code) buf.write(b)
                }
                return buf.toString("ISO-8859-1")
            }

            fun readExactBytes(count: Int): ByteArray {
                val data = ByteArray(count)
                var offset = 0
                while (offset < count) {
                    val read = input.read(data, offset, count - offset)
                    if (read <= 0) break
                    offset += read
                }
                return if (offset == count) data else data.copyOf(offset)
            }

            fun sendCommand(command: String): Pair<List<String>, List<ByteArray>> {
                val tag = nextTag()
                writer.write("$tag $command\r\n")
                writer.flush()

                val lines = mutableListOf<String>()
                val literals = mutableListOf<ByteArray>()
                val literalRegex = Regex("""\{(\d+)}$""")

                while (true) {
                    val line = readLineAscii() ?: break
                    lines.add(line)

                    val litMatch = literalRegex.find(line)
                    if (litMatch != null) {
                        val size = litMatch.groupValues[1].toIntOrNull() ?: 0
                        if (size > 0 && size <= 35 * 1024 * 1024) {
                            literals.add(readExactBytes(size))
                        }
                    }

                    if (line.startsWith("$tag ")) {
                        break
                    }
                }
                return Pair(lines, literals)
            }

            fun assertOk(lines: List<String>, actionLabel: String) {
                val statusLine = lines.lastOrNull().orEmpty()
                if (!statusLine.contains(" OK", ignoreCase = true)) {
                    throw IllegalStateException("$actionLabel 失败：$statusLine")
                }
            }

            // 1. Server greeting
            val greeting = readLineAscii().orEmpty()
            if (!greeting.contains("OK", ignoreCase = true)) {
                throw IllegalStateException("邮箱服务器连接异常：$greeting")
            }

            // 2. LOGIN
            val (loginLines, _) = sendCommand("LOGIN ${imapQuote(email)} ${imapQuote(authCode)}")
            if (loginLines.lastOrNull()?.contains(" OK", ignoreCase = true) != true) {
                throw IllegalStateException("邮箱登录失败，请检查邮箱地址与 IMAP 授权码是否正确（注意不是邮箱登录密码）")
            }

            // 3. RFC 2971 ID command (MANDATORY for NetEase 163 / 126 Mail to avoid "Unsafe Login"!)
            sendCommand("""ID ("name" "AutoLedger" "version" "1.3.0" "vendor" "AutoLedger")""")

            // 4. SELECT INBOX
            val (selectLines, _) = sendCommand("SELECT INBOX")
            assertOk(selectLines, "打开收件箱")

            val totalMessages = selectLines
                .firstNotNullOfOrNull { Regex("""^\*\s+(\d+)\s+EXISTS""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.toIntOrNull() }
                ?: 0

            if (totalMessages <= 0) {
                sendCommand("LOGOUT")
                return EmailBillFetchResult(scannedCount = 0, attachments = emptyList())
            }

            val startSeq = maxOf(1, totalMessages - maxRecentMessages + 1)
            val matchedSeqs = mutableListOf<Triple<Int, String, Pair<String, String>>>()

            // 5. Scan recent message headers newest-first without marking unread emails as read (BODY.PEEK)
            for (seq in totalMessages downTo startSeq) {
                val (_, hdrLiterals) = sendCommand("FETCH $seq (BODY.PEEK[HEADER.FIELDS (SUBJECT FROM DATE)])")
                val hdrBytes = hdrLiterals.firstOrNull() ?: continue
                val headers = MimeBillParser.parseHeaders(String(hdrBytes, Charsets.ISO_8859_1))
                val subject = MimeBillParser.decodeRfc2047(headers["subject"].orEmpty())
                val from = MimeBillParser.decodeRfc2047(headers["from"].orEmpty())
                val date = headers["date"].orEmpty()

                if (MimeBillParser.isBillEmail(subject, from)) {
                    matchedSeqs.add(Triple(seq, subject, Pair(from, date)))
                    if (matchedSeqs.size >= maxMatchedEmails) break
                }
            }

            // 6. Download full RFC822 bodies for matched bill emails and extract ZIP/CSV attachments
            val fetchedAttachments = mutableListOf<FetchedEmailAttachment>()
            for ((seq, subject, fromDate) in matchedSeqs) {
                val (_, bodyLiterals) = sendCommand("FETCH $seq (BODY.PEEK[])")
                val rawMessage = bodyLiterals.maxByOrNull { it.size } ?: continue
                val parts = MimeBillParser.extractBillAttachments(rawMessage)
                for ((fileName, bytes) in parts) {
                    fetchedAttachments.add(
                        FetchedEmailAttachment(
                            subject = subject,
                            sender = fromDate.first,
                            dateHeader = fromDate.second,
                            fileName = fileName,
                            bytes = bytes
                        )
                    )
                }
            }

            runCatching { sendCommand("LOGOUT") }
            return EmailBillFetchResult(
                scannedCount = totalMessages - startSeq + 1,
                attachments = fetchedAttachments
            )
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun imapQuote(value: String): String {
        val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
        return "\"$escaped\""
    }
}
