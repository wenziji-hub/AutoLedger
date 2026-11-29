package com.moneyremember.engine.parser

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.TransactionType
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.abs

data class WeChatPayServiceCard(
    val cardTitle: String,
    val tokens: List<String>,
    val timeDividerAbove: String? = null
)

data class WeChatPayServiceSnapshot(
    val serviceName: String, // e.g. "微信支付" or "微信收款助手"
    val cards: List<WeChatPayServiceCard>,
    val timestampMillis: Long,
    val justScrolled: Boolean = false
)

/**
 * Pure-Accessibility (ZERO OCR) parser & anti-duplicate tracker for WeChat's official service chats:
 * 「微信支付」, 「微信收款助手」, 「微信收款商业版」 (`ChattingMainUI`).
 *
 * Covers ALL 微信零钱 non-friend-transfer transactions:
 * - 扫码付款 / 付款码 / 小程序付款 (`微信支付凭证`)
 * - 个人收款码 / 经营收款码收钱 (`收款到账通知` / `二维码收款到账通知`)
 * - 免密支付 / 自动扣费 / 乘车码 (`扣费凭证` / `扣款通知`)
 * - 微信退款 (`退款到账通知`)
 * - 零钱提现 / 零钱通划转 (`零钱提现到账`)
 */
class WeChatPayServiceCardTracker(
    private val zoneId: ZoneId = ZoneId.systemDefault()
) {
    private val seenCardKeys = LinkedHashMap<String, Long>()
    private var armedServiceNotifAtMillis: Long = 0L
    private var lastBottomCardKey: String? = null

    @Synchronized
    fun armFromServiceNotification(title: String, content: String, timestampMillis: Long): Boolean {
        val t = title.trim()
        val c = content.trim()
        val isServiceAccount = t.contains("微信支付") || t.contains("微信收款") || t.contains("收款助手") ||
            c.contains("微信支付凭证") || c.contains("收款到账") || c.contains("扣费凭证") ||
            c.contains("退款到账") || c.contains("退款通知") || c.contains("微信红包退款") ||
            c.contains("转账退还") || c.contains("过期退还")
        if (!isServiceAccount) return false
        armedServiceNotifAtMillis = timestampMillis
        return true
    }

    @Synchronized
    fun evaluate(snapshot: WeChatPayServiceSnapshot): List<ParsedTransaction> {
        val now = snapshot.timestampMillis
        pruneSeen(now)

        if (snapshot.justScrolled || snapshot.cards.isEmpty()) {
            snapshot.cards.lastOrNull()?.let { lastBottomCardKey = buildCardKey(it) }
            return emptyList()
        }

        // Only evaluate the bottom-most 2 visible cards so old history is never re-emitted
        val recentCards = snapshot.cards.takeLast(2)
        val latestKey = buildCardKey(recentCards.last())
        val brandNewBottomArrived = lastBottomCardKey != null && latestKey != lastBottomCardKey
        val notifArmedRecently = (now - armedServiceNotifAtMillis) <= ARMED_NOTIF_TTL_MS

        val emitted = mutableListOf<ParsedTransaction>()

        for (card in recentCards) {
            if (WeChatChatTransferTracker.isHistoricalTimeDivider(card.timeDividerAbove)) continue

            val parsed = parseSingleCard(card, now, zoneId) ?: continue
            val cardKey = buildCardKey(card, parsed.amountCents, parsed.merchant)
            if (cardKey in seenCardKeys) continue

            // Safety gate: only emit if card time divider is explicitly fresh (<= 20 min ago),
            // OR notification armed / card arrived live at the bottom (never blindly emit old undated scrolled cards!)
            val dividerMillis = parseTodayDividerMillis(card.timeDividerAbove, now, zoneId)
            val isFreshTime = dividerMillis != null && abs(now - dividerMillis) <= FRESH_CARD_WINDOW_MS
            val isBottomCard = (card === recentCards.last())

            if (isFreshTime || (isBottomCard && (brandNewBottomArrived || notifArmedRecently))) {
                seenCardKeys[cardKey] = now
                emitted.add(parsed.copy(occurredAtMillis = dividerMillis ?: now))
            }
        }

        lastBottomCardKey = latestKey
        if (emitted.isNotEmpty()) {
            armedServiceNotifAtMillis = 0L
        }
        return emitted
    }

    @Synchronized
    fun reset() {
        seenCardKeys.clear()
        armedServiceNotifAtMillis = 0L
        lastBottomCardKey = null
    }

    private fun pruneSeen(now: Long) {
        val iter = seenCardKeys.entries.iterator()
        while (iter.hasNext()) {
            if (now - iter.next().value > SEEN_CARD_TTL_MS) {
                iter.remove()
            }
        }
        while (seenCardKeys.size > 64) {
            val oldest = seenCardKeys.keys.firstOrNull() ?: break
            seenCardKeys.remove(oldest)
        }
    }

    private fun buildCardKey(card: WeChatPayServiceCard, amountCents: Long? = null, merchant: String? = null): String {
        return "${card.cardTitle}|${amountCents ?: card.tokens.take(4).joinToString(",")}|${merchant.orEmpty()}|${card.timeDividerAbove.orEmpty()}"
    }

    companion object {
        private const val FRESH_CARD_WINDOW_MS = 20 * 60 * 1000L
        private const val ARMED_NOTIF_TTL_MS = 10 * 60 * 1000L
        private const val SEEN_CARD_TTL_MS = 12 * 60 * 60 * 1000L

        val SERVICE_CHAT_TITLES = setOf(
            "微信支付", "微信收款助手", "微信收款商业版", "微信支付服务通知", "服务通知"
        )

        private val cardHeaderMarkers = listOf(
            "微信支付凭证",
            "支付成功通知",
            "付款成功通知",
            "收款到账通知",
            "二维码收款到账通知",
            "微信支付收款通知",
            "收款通知",
            "赞赏到账通知",
            "群收款到账通知",
            "扣费凭证",
            "扣款通知",
            "自动扣费通知",
            "免密支付通知",
            "委托代扣通知",
            "先享后付扣费通知",
            "乘车扣费通知",
            "亲属卡消费通知",
            "亲属卡交易提醒",
            "退款到账通知",
            "全额退款通知",
            "微信红包退款通知",
            "红包退款通知",
            "转账退还通知",
            "转账过期退还通知",
            "零钱退款通知",
            "退款通知",
            "零钱提现到账",
            "提现到账通知",
            "零钱通转入成功",
            "零钱通转出成功",
            "零钱通收益到账",
            "信用卡还款到账"
        )

        fun isServiceChatTitle(peerName: String): Boolean {
            val p = peerName.trim()
            return p in SERVICE_CHAT_TITLES || p.startsWith("微信支付") || p.startsWith("微信收款")
        }

        fun isCardHeaderToken(token: String): Boolean {
            val t = token.trim()
            return cardHeaderMarkers.any { t == it || t.startsWith(it) }
        }

        fun parseSingleCard(
            card: WeChatPayServiceCard,
            timestampMillis: Long,
            zoneId: ZoneId = ZoneId.systemDefault()
        ): ParsedTransaction? {
            val tokens = AccessibilityScreenParser.mergeSplitCurrencyTokens(
                card.tokens
                    .flatMap { it.replace('\u00A0', ' ').split('\n') }
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            )
            if (tokens.size < 2) return null

            val title = card.cardTitle.trim()
            val joined = tokens.joinToString("\n")

            // Skip non-completed or promotional notices
            if (joined.contains("扣款失败") || joined.contains("支付失败") || joined.contains("余额不足") ||
                joined.contains("账单已出") || joined.contains("待支付") || joined.contains("即将扣款") ||
                joined.contains("解压码") || joined.contains("账单流水文件")
            ) {
                return null
            }

            val type = when {
                title.contains("退款") || title.contains("退还") || joined.contains("退款金额") ||
                    joined.contains("退还金额") || joined.contains("退回零钱") || joined.contains("过期退还") ->
                    TransactionType.REFUND
                title.contains("收益") ->
                    TransactionType.INCOME
                title.contains("提现") || title.contains("零钱通转") || title.contains("信用卡还款") ->
                    TransactionType.TRANSFER
                title.contains("收款") || title.contains("赞赏") || joined.contains("收款金额") ->
                    TransactionType.INCOME
                title.contains("支付凭证") || title.contains("扣费") || title.contains("扣款") ||
                    title.contains("代扣") || title.contains("付款") || title.contains("支付成功") ||
                    title.contains("免密") || title.contains("亲属卡") || joined.contains("付款金额") ->
                    TransactionType.EXPENSE
                else -> return null
            }

            val amountCents = extractCardAmount(tokens) ?: return null
            val accountHint = findCardField(tokens, listOf("付款方式", "支付方式", "收款方式", "退回方式", "扣款方式"))
                ?: inferServiceAccount(joined, type)
            val cardTail = AmountExtractor.extractCardTail(accountHint) ?: AmountExtractor.extractCardTail(joined)

            val merchant = when (type) {
                TransactionType.INCOME -> findCardField(tokens, listOf("付款方", "付款人", "来自", "付款方备注", "顾客"))
                    ?: if (title.contains("收益")) "零钱通收益" else "微信收款码收款"
                TransactionType.REFUND -> findCardField(tokens, listOf("退款商家", "商户名称", "退款原因", "收款方", "商品", "商品详情"))
                    ?: if (title.contains("红包")) "微信红包退款" else if (title.contains("转账")) "微信转账退还" else "微信退款"
                TransactionType.TRANSFER -> findCardField(tokens, listOf("提现银行", "收款银行", "转入账户", "说明"))
                    ?: title
                TransactionType.EXPENSE -> findCardField(tokens, listOf("收款方", "商户名称", "商户全称", "扣费项目", "商品详情", "商品", "商家"))
                    ?: "微信支付"
            }

            val note = findCardField(tokens, listOf("商品详情", "商品", "退款原因", "收款方备注", "付款方备注", "备注"))
                ?.takeIf { it != merchant }
                .orEmpty()

            val occurredAt = parseTodayDividerMillis(card.timeDividerAbove, timestampMillis, zoneId) ?: timestampMillis
            val bankHint = AmountExtractor.extractBankAccountHint(joined).orEmpty()
            val (transferFrom, transferTo) = if (type == TransactionType.TRANSFER) {
                when {
                    title.contains("提现") -> {
                        val from = if (title.contains("零钱通") || joined.contains("零钱通")) "微信零钱通" else "微信零钱"
                        from to bankHint
                    }
                    title.contains("转入零钱通") || title.contains("零钱通转入") -> (bankHint.ifBlank { "微信零钱" }) to "微信零钱通"
                    title.contains("零钱通转出") -> "微信零钱通" to (bankHint.ifBlank { "微信零钱" })
                    else -> "" to ""
                }
            } else {
                "" to ""
            }

            return ParsedTransaction(
                amountCents = amountCents,
                type = type,
                platform = PaymentPlatform.WECHAT,
                captureSource = CaptureSource.ACCESSIBILITY,
                merchant = merchant.take(32),
                accountHint = accountHint,
                note = note.take(60),
                cardTail = cardTail,
                occurredAtMillis = occurredAt,
                confidence = 0.97f,
                rawSummary = "$title | $merchant | ¥${"%.2f".format(amountCents / 100.0)} ($accountHint)",
                originChannel = OriginChannels.WECHAT_SERVICE_CARD,
                transferFromAccount = transferFrom,
                transferToAccount = transferTo
            )
        }

        private fun extractCardAmount(tokens: List<String>): Long? {
            // Prefer exact labeled amount fields, NEVER grabbing the "汇总 今日第N笔共计￥XX" total!
            val labeled = findCardField(
                tokens,
                listOf("付款金额", "支付金额", "收款金额", "扣费金额", "扣款金额", "退款金额", "退还金额", "提现金额", "金额")
            )
            if (labeled != null) {
                AmountExtractor.extractStandaloneAmountCents(labeled)?.let { return it }
                AmountExtractor.extractPrimaryAmountCents(labeled)?.let { return it }
            }

            for (i in tokens.indices) {
                val t = tokens[i]
                val prev = tokens.getOrNull(i - 1).orEmpty()
                if (t.contains("共计") || t.contains("汇总") || t.contains("优惠") || t.contains("立减") ||
                    prev.contains("汇总") || prev.contains("共计") || prev.contains("优惠")
                ) {
                    continue
                }
                if (t.startsWith("¥") || t.startsWith("￥") || t.startsWith("-¥") || t.startsWith("+¥") ||
                    t.startsWith("-￥") || t.startsWith("+￥")
                ) {
                    AmountExtractor.extractStandaloneAmountCents(t)?.let { return it }
                }
            }
            return null
        }

        private fun findCardField(tokens: List<String>, keys: List<String>): String? {
            for (key in keys) {
                for (i in tokens.indices) {
                    val token = tokens[i].trim()
                    if (token == key || token == "$key:" || token == "$key：") {
                        val next = tokens.getOrNull(i + 1)?.trim()
                        if (!next.isNullOrBlank() && next !in cardNoiseTokens) {
                            return next
                        }
                    } else if (token.startsWith("$key:") || token.startsWith("$key：")) {
                        val inline = token.substringAfter(":").substringAfter("：").trim()
                        if (inline.isNotBlank() && inline !in cardNoiseTokens) return inline
                    } else if (token.startsWith("$key ")) {
                        val inline = token.removePrefix(key).trim()
                        if (inline.isNotBlank() && inline !in cardNoiseTokens) return inline
                    }
                }
            }
            return null
        }

        private fun inferServiceAccount(joined: String, type: TransactionType): String {
            Regex("""([^\s:：,，(（]{2,10}银行(?:储蓄卡|信用卡|借记卡)?\s*[（(]?\d{4}[)）]?)""").find(joined)?.let {
                return it.groupValues[1]
            }
            return when {
                joined.contains("零钱通") -> "微信零钱通"
                joined.contains("分付") -> "微信分付"
                joined.contains("亲属卡") -> "微信亲属卡"
                joined.contains("零钱") || type == TransactionType.INCOME || type == TransactionType.REFUND -> "微信零钱"
                else -> "微信零钱"
            }
        }

        internal fun parseTodayDividerMillis(divider: String?, referenceMillis: Long, zoneId: ZoneId): Long? {
            val d = divider?.trim().orEmpty()
            if (d.isEmpty() || WeChatChatTransferTracker.isHistoricalTimeDivider(d)) return null
            val m = Regex("""^(凌晨|早上|上午|中午|下午|晚上)?\s*(\d{1,2}):(\d{2})$""").matchEntire(d) ?: return null
            val period = m.groupValues[1]
            var hour = m.groupValues[2].toIntOrNull() ?: return null
            val minute = m.groupValues[3].toIntOrNull() ?: return null
            if (minute !in 0..59 || hour !in 0..23) return null

            if ((period == "下午" || period == "晚上") && hour in 1..11) {
                hour += 12
            } else if (period == "中午" && hour in 1..10) {
                hour += 12
            } else if (period == "凌晨" && hour == 12) {
                hour = 0
            }

            val refDate = Instant.ofEpochMilli(referenceMillis).atZone(zoneId).toLocalDate()
            return LocalDateTime.of(refDate, java.time.LocalTime.of(hour, minute))
                .atZone(zoneId)
                .toInstant()
                .toEpochMilli()
        }

        private val cardNoiseTokens = setOf(
            "查看账单详情", "查看详情", "账单详情", "查看零钱", "收款小账本", "点击查看", "详情", "更多"
        )
    }
}
