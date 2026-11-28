package com.moneyremember.engine

import com.moneyremember.engine.dedup.IncomingNotificationPacket
import com.moneyremember.engine.dedup.MessagingNotificationLine
import com.moneyremember.engine.dedup.NotificationEventDeduplicator
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.AlipayNotificationParser
import com.moneyremember.engine.parser.WeChatNotificationParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NotificationEventDeduplicatorTest {

    private val engine = CaptureEngine()
    private val baseTime = 1_764_216_000_000L

    @Test
    fun `drops exact re-post and HyperOS icon refresh of same notification key`() {
        val dedup = NotificationEventDeduplicator()
        val packet = IncomingNotificationPacket(
            packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
            notificationKey = "0|com.eg.android.AlipayGphone|1001|null|10200",
            groupKey = "0|com.eg.android.AlipayGphone|g:alipay",
            isGroupSummary = false,
            postTimeMillis = baseTime,
            whenMillis = baseTime,
            title = "支付宝交易提醒",
            primaryText = "你已成功向星巴克付款36.00元，使用花呗"
        )

        val first = dedup.filterAndExtract(packet, nowMillis = baseTime)
        assertNotNull(first)
        val parsed = engine.parseNotification(first!!)
        assertNotNull(parsed)
        assertEquals(3600L, parsed!!.amountCents)

        // 2s later: OS refreshes the same notification with identical content & whenMillis -> MUST drop!
        val refreshSameWhen = dedup.filterAndExtract(
            packet.copy(postTimeMillis = baseTime + 2_000L),
            nowMillis = baseTime + 2_000L
        )
        assertNull(refreshSameWhen, "Identical notification refresh must be dropped!")

        // 45s later: OS re-posts same notification with identical whenMillis (e.g. Dynamic Island update) -> MUST drop!
        val refreshLateSameWhen = dedup.filterAndExtract(
            packet.copy(postTimeMillis = baseTime + 45_000L, whenMillis = baseTime),
            nowMillis = baseTime + 45_000L
        )
        assertNull(refreshLateSameWhen, "Re-post with identical whenMillis and identical text must be dropped!")
    }

    @Test
    fun `deduplicates FLAG_GROUP_SUMMARY against child notification in either arrival order and keeps standalone summary`() {
        val dedup = NotificationEventDeduplicator()

        // Order A: Child arrives first, then FLAG_GROUP_SUMMARY 50ms later
        val childA = IncomingNotificationPacket(
            packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
            notificationKey = "0|alipay|101",
            groupKey = "g_alipay",
            isGroupSummary = false,
            postTimeMillis = baseTime,
            whenMillis = baseTime,
            title = "支付宝交易提醒",
            primaryText = "你已成功向瑞幸咖啡付款18.50元"
        )
        val summaryA = IncomingNotificationPacket(
            packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
            notificationKey = "0|alipay|0",
            groupKey = "g_alipay",
            isGroupSummary = true,
            postTimeMillis = baseTime + 50L,
            whenMillis = baseTime,
            title = "支付宝",
            inboxLines = listOf("支付宝交易提醒: 你已成功向瑞幸咖啡付款18.50元")
        )
        assertNotNull(dedup.filterAndExtract(childA, nowMillis = baseTime))
        assertNull(dedup.filterAndExtract(summaryA, nowMillis = baseTime + 50L), "Group summary mirroring child must be dropped!")

        // Order B: FLAG_GROUP_SUMMARY arrives first, then child arrives 40ms later
        val tB = baseTime + 30_000L
        val summaryB = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = "0|wechat|0",
            groupKey = "g_wechat",
            isGroupSummary = true,
            postTimeMillis = tB,
            whenMillis = tB,
            title = "微信",
            inboxLines = listOf("[1条]微信支付: 微信支付收款12.80元")
        )
        val childB = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = "0|wechat|202",
            groupKey = "g_wechat",
            isGroupSummary = false,
            postTimeMillis = tB + 40L,
            whenMillis = tB,
            title = "微信支付",
            primaryText = "微信支付收款12.80元"
        )
        assertNotNull(dedup.filterAndExtract(summaryB, nowMillis = tB))
        assertNull(dedup.filterAndExtract(childB, nowMillis = tB + 40L), "Child mirroring already-delivered summary must be dropped!")

        // Order C: Standalone FLAG_GROUP_SUMMARY with NO child -> MUST pass!
        val tC = baseTime + 60_000L
        val standaloneSummary = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = "0|wechat|summary_only",
            groupKey = "g_wechat_only",
            isGroupSummary = true,
            postTimeMillis = tC,
            whenMillis = tC,
            title = "微信",
            inboxLines = listOf("[1条]微信支付: 微信支付收款66.00元")
        )
        val extractedC = dedup.filterAndExtract(standaloneSummary, nowMillis = tC)
        assertNotNull(extractedC, "Standalone summary notification must not be dropped!")
        assertEquals(6600L, engine.parseNotification(extractedC!!)!!.amountCents)
    }

    @Test
    fun `MessagingStyle bundle never replays old payment when new non-payment arrives, yet captures genuine 2nd identical payment`() {
        val dedup = NotificationEventDeduplicator()
        val key = "0|com.tencent.mm|4097"

        // 1. First payment message arrives at T=0
        val pkt1 = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = key,
            postTimeMillis = baseTime,
            whenMillis = baseTime,
            title = "微信支付",
            primaryText = "微信支付收款12.80元",
            messagingLines = listOf(
                MessagingNotificationLine("微信支付", "微信支付收款12.80元", baseTime)
            )
        )
        val ev1 = dedup.filterAndExtract(pkt1, nowMillis = baseTime)
        assertNotNull(ev1)
        val tx1 = engine.parseNotification(ev1!!)
        assertNotNull(tx1)
        assertEquals(1280L, tx1!!.amountCents)
        assertEquals(TransactionType.INCOME, tx1.type)

        // 2. 45 seconds later: a non-payment promo arrives in the SAME WeChat MessagingStyle bundle!
        //    Old payment message is STILL present in EXTRA_MESSAGES!
        val t2 = baseTime + 45_000L
        val pkt2 = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = key,
            postTimeMillis = t2,
            whenMillis = t2,
            title = "微信支付",
            primaryText = "摇一摇领立减金",
            messagingLines = listOf(
                MessagingNotificationLine("微信支付", "微信支付收款12.80元", baseTime),
                MessagingNotificationLine("微信支付", "摇一摇领立减金", t2)
            )
        )
        val ev2 = dedup.filterAndExtract(pkt2, nowMillis = t2)
        // Only the new promo line is forwarded -> WeChatNotificationParser returns null (ZERO replay of old ¥12.80!)
        assertNotNull(ev2)
        assertTrue(!ev2!!.content.contains("12.80"), "Old payment line must be stripped out of MessagingStyle update!")
        assertNull(engine.parseNotification(ev2), "Unrelated promo in MessagingStyle bundle must NOT re-trigger old payment!")

        // 3. 90 seconds later: a GENUINE second identical ¥12.80 payment arrives with a NEW per-message timestamp!
        val t3 = baseTime + 90_000L
        val pkt3 = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = key,
            postTimeMillis = t3,
            whenMillis = t3,
            title = "微信支付",
            primaryText = "微信支付收款12.80元",
            messagingLines = listOf(
                MessagingNotificationLine("微信支付", "微信支付收款12.80元", baseTime),
                MessagingNotificationLine("微信支付", "摇一摇领立减金", t2),
                MessagingNotificationLine("微信支付", "微信支付收款12.80元", t3)
            )
        )
        val ev3 = dedup.filterAndExtract(pkt3, nowMillis = t3)
        assertNotNull(ev3)
        val tx3 = engine.parseNotification(ev3!!)
        assertNotNull(tx3, "Genuine second identical payment with new timestamp must still be captured!")
        assertEquals(1280L, tx3!!.amountCents)
    }

    @Test
    fun `InboxStyle bundle skips old payment when friend chats arrive, captures count-prefix growth and post-dismissal payment`() {
        val dedup = NotificationEventDeduplicator()
        val key = "0|com.tencent.mm|inbox_summary"

        // 1. Payment arrives in bundled WeChat InboxStyle notification
        val pkt1 = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = key,
            postTimeMillis = baseTime,
            whenMillis = baseTime,
            title = "微信",
            primaryText = "微信支付: 微信支付收款25.00元",
            inboxLines = listOf("[1条]微信支付: 微信支付收款25.00元")
        )
        val ev1 = dedup.filterAndExtract(pkt1, nowMillis = baseTime)
        assertNotNull(ev1)
        assertEquals(2500L, engine.parseNotification(ev1!!)!!.amountCents)

        // 2. 40s later: friend sends "你好" -> InboxStyle still carries old "[1条]微信支付..." line!
        val t2 = baseTime + 40_000L
        val pkt2 = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = key,
            postTimeMillis = t2,
            whenMillis = t2,
            title = "微信",
            primaryText = "2条新消息",
            inboxLines = listOf(
                "[1条]微信支付: 微信支付收款25.00元",
                "小明: 你好"
            )
        )
        val ev2 = dedup.filterAndExtract(pkt2, nowMillis = t2)
        assertNotNull(ev2)
        assertTrue(!ev2!!.content.contains("25.00"), "Old payment line must not be re-emitted when friend texts!")
        assertNull(engine.parseNotification(ev2))

        // 3. 75s later: a genuine 2nd ¥25.00 receipt increments WeChat's unread count prefix [1条] -> [2条]!
        val t3 = baseTime + 75_000L
        val pkt3 = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = key,
            postTimeMillis = t3,
            whenMillis = t3,
            title = "微信",
            primaryText = "3条新消息",
            inboxLines = listOf(
                "[2条]微信支付: 微信支付收款25.00元",
                "小明: 你好"
            )
        )
        val ev3 = dedup.filterAndExtract(pkt3, nowMillis = t3)
        assertNotNull(ev3)
        assertEquals(2500L, engine.parseNotification(ev3!!)!!.amountCents)

        // 4. User dismisses the notification, then receives another ¥25.00 receipt -> MUST be captured!
        dedup.onNotificationRemoved(key)
        val t4 = baseTime + 120_000L
        val pkt4 = pkt1.copy(postTimeMillis = t4, whenMillis = t4)
        val ev4 = dedup.filterAndExtract(pkt4, nowMillis = t4)
        assertNotNull(ev4, "Fresh identical notification after dismissal must pass!")
        assertEquals(2500L, engine.parseNotification(ev4!!)!!.amountCents)
    }

    @Test
    fun `drops stale status-bar notifications older than 10 minutes upon listener reconnect`() {
        val dedup = NotificationEventDeduplicator()
        val stalePostTime = baseTime - 15 * 60 * 1000L
        val stalePacket = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = "0|com.tencent.mm|stale",
            postTimeMillis = stalePostTime,
            whenMillis = stalePostTime,
            title = "微信支付",
            primaryText = "微信支付收款88.00元"
        )

        val result = dedup.filterAndExtract(stalePacket, nowMillis = baseTime)
        assertNull(result, "Stale >10min notification lingering in status bar must be ignored on reconnect!")
    }

    @Test
    fun `programmatic app cancel preserves InboxStyle dedup counts and prevents old payment replay`() {
        val dedup = NotificationEventDeduplicator()
        val key = "0|com.tencent.mm|inbox_app_cancel"

        val pkt1 = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = key,
            postTimeMillis = baseTime,
            whenMillis = baseTime,
            title = "微信",
            inboxLines = listOf("[1条]微信支付: 微信支付收款25.00元")
        )
        assertNotNull(dedup.filterAndExtract(pkt1, nowMillis = baseTime))

        // App programmatically cancels & re-posts the bundle 40s later with a friend chat appended (REASON_APP_CANCEL!)
        dedup.onNotificationRemoved(key, isUserDismissal = false)
        val t2 = baseTime + 40_000L
        val pkt2 = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = key,
            postTimeMillis = t2,
            whenMillis = t2,
            title = "微信",
            inboxLines = listOf(
                "[1条]微信支付: 微信支付收款25.00元",
                "小明: 你好"
            )
        )
        val ev2 = dedup.filterAndExtract(pkt2, nowMillis = t2)
        assertNotNull(ev2)
        assertTrue(!ev2!!.content.contains("25.00"), "Old payment must NOT replay after programmatic app cancel!")
        assertNull(engine.parseNotification(ev2))
    }

    @Test
    fun `cold-start MessagingStyle bundle drops historical backlog and preserves exact message timestamp`() {
        val dedup = NotificationEventDeduplicator()
        val key = "0|com.tencent.mm|cold_start_msg"

        // Simulate process restart: dedup cache is empty when promo arrives 90s after an old payment
        val tPromo = baseTime + 90_000L
        val pktAfterRestart = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = key,
            postTimeMillis = tPromo,
            whenMillis = tPromo,
            title = "微信支付",
            primaryText = "摇一摇领立减金",
            messagingLines = listOf(
                MessagingNotificationLine("微信支付", "微信支付收款12.80元", baseTime),
                MessagingNotificationLine("微信支付", "摇一摇领立减金", tPromo)
            )
        )
        val ev = dedup.filterAndExtract(pktAfterRestart, nowMillis = tPromo)
        assertNotNull(ev)
        assertTrue(!ev!!.content.contains("12.80"), "Cold-start MessagingStyle must drop >15s older backlog lines!")
        assertNull(engine.parseNotification(ev))

        // Fresh payment message with its own exact msgTime preserves msgTime instead of lagging postTime
        val tPay = baseTime + 120_000L
        val pktNewPay = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = key,
            postTimeMillis = tPay + 4_000L,
            whenMillis = tPay,
            title = "微信支付",
            primaryText = "微信支付收款18.00元",
            messagingLines = listOf(
                MessagingNotificationLine("微信支付", "微信支付收款12.80元", baseTime),
                MessagingNotificationLine("微信支付", "摇一摇领立减金", tPromo),
                MessagingNotificationLine("微信支付", "微信支付收款18.00元", tPay)
            )
        )
        val evPay = dedup.filterAndExtract(pktNewPay, nowMillis = tPay + 4_000L)
        assertNotNull(evPay)
        assertEquals(tPay, evPay!!.timestampMillis, "Emitted event must carry exact per-message timestamp!")
        assertEquals(1800L, engine.parseNotification(evPay)!!.amountCents)
    }

    @Test
    fun `bigText takes precedence over shorter text and tickerText so full merchant and cardTail survive`() {
        val dedup = NotificationEventDeduplicator()
        val pkt = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = "0|com.tencent.mm|bigtext",
            postTimeMillis = baseTime,
            whenMillis = baseTime,
            title = "微信支付",
            primaryText = "微信支付凭证：向瑞幸咖啡付款￥18.50，使用招商银行储蓄卡(1234)",
            secondaryText = "微信支付凭证：付款￥18.50",
            tickerText = "微信支付: 付款￥18.50"
        )
        val ev = dedup.filterAndExtract(pkt, nowMillis = baseTime)
        assertNotNull(ev)
        val parsed = engine.parseNotification(ev!!)
        assertNotNull(parsed)
        assertEquals("瑞幸咖啡", parsed!!.merchant)
        assertEquals("1234", parsed.cardTail)
    }

    @Test
    fun `cross-key same-package dual push and truncated ellipsis summary and single-count prefix toggle are deduplicated`() {
        val dedup = NotificationEventDeduplicator()

        // 1. Dual-key push from same package (e.g. MIPush + in-app notification with different sbn.key)
        val push1 = IncomingNotificationPacket(
            packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
            notificationKey = "0|alipay|mipush_1",
            isGroupSummary = false,
            postTimeMillis = baseTime,
            whenMillis = baseTime,
            title = "支付宝交易提醒",
            primaryText = "你已成功向星巴克付款36.00元"
        )
        val push2DifferentKey = push1.copy(
            notificationKey = "0|alipay|inapp_2",
            postTimeMillis = baseTime + 2_500L,
            whenMillis = baseTime
        )
        assertNotNull(dedup.filterAndExtract(push1, nowMillis = baseTime))
        assertNull(dedup.filterAndExtract(push2DifferentKey, nowMillis = baseTime + 2_500L), "Dual-key duplicate push from same package must be dropped!")

        // 2. Truncated ellipsis summary ("...") mirrors full child
        val tTrunc = baseTime + 20_000L
        val childFull = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = "0|wechat|child_trunc",
            groupKey = "g_trunc",
            isGroupSummary = false,
            postTimeMillis = tTrunc,
            whenMillis = tTrunc,
            title = "微信支付",
            primaryText = "微信支付凭证：向百胜餐饮(广东)有限公司付款￥35.00"
        )
        val summaryEllipsis = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = "0|wechat|sum_trunc",
            groupKey = "g_trunc",
            isGroupSummary = true,
            postTimeMillis = tTrunc + 100L,
            whenMillis = tTrunc,
            title = "微信",
            inboxLines = listOf("微信支付: 微信支付凭证：向百胜餐饮(广东)...")
        )
        assertNotNull(dedup.filterAndExtract(childFull, nowMillis = tTrunc))
        assertNull(dedup.filterAndExtract(summaryEllipsis, nowMillis = tTrunc + 100L), "Truncated ellipsis summary mirroring child must be dropped!")

        // 3. InboxStyle toggling between bare line and [1条] prefix never replays old payment
        val tToggle = baseTime + 50_000L
        val inboxKey = "0|wechat|toggle_1"
        val barePkt = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = inboxKey,
            postTimeMillis = tToggle,
            whenMillis = tToggle,
            title = "微信",
            inboxLines = listOf("微信支付: 微信支付收款25.00元")
        )
        assertNotNull(dedup.filterAndExtract(barePkt, nowMillis = tToggle))

        val prefixedPkt = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = inboxKey,
            postTimeMillis = tToggle + 30_000L,
            whenMillis = tToggle + 30_000L,
            title = "微信",
            inboxLines = listOf(
                "[1条]微信支付: 微信支付收款25.00元",
                "小明: 在吗"
            )
        )
        val evToggle = dedup.filterAndExtract(prefixedPkt, nowMillis = tToggle + 30_000L)
        assertNotNull(evToggle)
        assertTrue(!evToggle!!.content.contains("25.00"), "Adding [1条] prefix to already-seen line must NOT replay old payment!")
        assertNull(engine.parseNotification(evToggle))
    }

    @Test
    fun `ephemeral OEM heads-up banners and TYPE_ANNOUNCEMENT bursts are deduplicated without blocking full StatusBarNotifications`() {
        val dedup = NotificationEventDeduplicator()

        // 1. Repeated OEM heads-up/Toast burst (parcelableData == null) drops immediate repeats
        //    AND still drops repeats even if an unrelated toast intervened within 6s
        val toast1 = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = "a11y_toast:com.tencent.mm",
            postTimeMillis = baseTime,
            title = "应用内通知",
            primaryText = "微信支付: 微信支付收款12.80元",
            isEphemeralBanner = true
        )
        assertNotNull(dedup.filterAndExtract(toast1, nowMillis = baseTime))
        assertNull(
            dedup.filterAndExtract(toast1.copy(postTimeMillis = baseTime + 800L), nowMillis = baseTime + 800L),
            "Immediate identical OEM heads-up burst must be dropped!"
        )
        // Intervening unrelated toast overwrites key state, yet recentDelivered still catches re-fired payment burst at +2s!
        val unrelatedToast = toast1.copy(postTimeMillis = baseTime + 1_200L, primaryText = "已复制到剪贴板")
        assertNotNull(dedup.filterAndExtract(unrelatedToast, nowMillis = baseTime + 1_200L))
        assertNull(
            dedup.filterAndExtract(toast1.copy(postTimeMillis = baseTime + 2_000L), nowMillis = baseTime + 2_000L),
            "OEM banner re-fire within 6s after an intervening toast must still be dropped!"
        )
        // Companion TYPE_ANNOUNCEMENT for the same payment 3s later -> dropped!
        val announce1 = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = "a11y_announce:com.tencent.mm",
            postTimeMillis = baseTime + 3_000L,
            title = "无障碍播报",
            primaryText = "微信支付收款12.80元",
            isEphemeralBanner = true
        )
        assertNull(
            dedup.filterAndExtract(announce1, nowMillis = baseTime + 3_000L),
            "TYPE_ANNOUNCEMENT echoing recent Toast banner must be dropped!"
        )

        // Genuine new identical toast 8s later (past 6s EPHEMERAL_BANNER_DEDUP_WINDOW_MS) passes cleanly
        val laterGenuine = toast1.copy(postTimeMillis = baseTime + 10_000L)
        assertNotNull(dedup.filterAndExtract(laterGenuine, nowMillis = baseTime + 10_000L))

        // 2. Full StatusBarNotification arrives first -> trailing OEM banner with space-separated title + truncated body is DROPPED!
        val tRealFirst = baseTime + 40_000L
        val realAlipayNotif = IncomingNotificationPacket(
            packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
            notificationKey = "0|alipay|5001",
            postTimeMillis = tRealFirst,
            whenMillis = tRealFirst,
            title = "支付宝交易提醒",
            primaryText = "你已成功向星巴克付款36.00元，使用花呗",
            isEphemeralBanner = false
        )
        assertNotNull(dedup.filterAndExtract(realAlipayNotif, nowMillis = tRealFirst))

        val oemBannerAfterReal = IncomingNotificationPacket(
            packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
            notificationKey = "a11y_toast:com.eg.android.AlipayGphone",
            postTimeMillis = tRealFirst + 300L,
            title = "应用内通知",
            primaryText = "支付宝交易提醒 你已成功向星巴克付款36.00元",
            isEphemeralBanner = true
        )
        assertNull(
            dedup.filterAndExtract(oemBannerAfterReal, nowMillis = tRealFirst + 300L),
            "Trailing OEM heads-up banner duplicating an already-delivered StatusBarNotification must be dropped!"
        )

        // Nested app+title prefix + ellipsis truncation on OEM banner -> DROPPED!
        val nestedPrefixBanner = IncomingNotificationPacket(
            packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
            notificationKey = "a11y_toast:com.eg.android.AlipayGphone",
            postTimeMillis = tRealFirst + 500L,
            title = "应用内通知",
            primaryText = "支付宝: 支付宝交易提醒 你已成功向星巴克付款36.00元...",
            isEphemeralBanner = true
        )
        assertNull(
            dedup.filterAndExtract(nestedPrefixBanner, nowMillis = tRealFirst + 500L),
            "Nested-prefix truncated OEM banner must be dropped!"
        )

        // Short Chinese receipt (< 8 chars after prefix: "收款0.01元"): StatusBarNotification vs space-separated OEM banner -> DROPPED!
        val tShort = baseTime + 55_000L
        val shortMsgNotif = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = "0|com.tencent.mm|short_1",
            postTimeMillis = tShort,
            whenMillis = tShort,
            title = "微信支付",
            messagingLines = listOf(MessagingNotificationLine("微信支付", "收款0.01元", tShort))
        )
        assertNotNull(dedup.filterAndExtract(shortMsgNotif, nowMillis = tShort))
        val shortOemBanner = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = "a11y_toast:com.tencent.mm",
            postTimeMillis = tShort + 250L,
            title = "应用内通知",
            primaryText = "微信支付 收款0.01元",
            isEphemeralBanner = true
        )
        assertNull(
            dedup.filterAndExtract(shortOemBanner, nowMillis = tShort + 250L),
            "Short Chinese payment OEM banner ('微信支付 收款0.01元') must deduplicate against MessagingStyle notification!"
        )
        // Distinct short receipt ("收款0.02元") 1s later MUST still pass!
        val distinctShortBanner = shortOemBanner.copy(
            postTimeMillis = tShort + 1_000L,
            primaryText = "微信支付 收款0.02元"
        )
        assertNotNull(dedup.filterAndExtract(distinctShortBanner, nowMillis = tShort + 1_000L))

        // 3. Reverse order: low-fidelity OEM banner arrives 100ms BEFORE full StatusBarNotification (e.g. 服务通知)
        //    -> Full StatusBarNotification must NOT be suppressed so official title / bigText / cardTail survive!
        val tBannerFirst = baseTime + 70_000L
        val bannerFirst = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = "a11y_toast:com.tencent.mm",
            postTimeMillis = tBannerFirst,
            title = "应用内通知",
            primaryText = "招商银行储蓄卡(1234)支出36.00元",
            isEphemeralBanner = true
        )
        assertNotNull(dedup.filterAndExtract(bannerFirst, nowMillis = tBannerFirst))

        val fullServiceNotice = IncomingNotificationPacket(
            packageName = WeChatNotificationParser.PACKAGE_WECHAT,
            notificationKey = "0|com.tencent.mm|service_5002",
            postTimeMillis = tBannerFirst + 100L,
            whenMillis = tBannerFirst,
            title = "服务通知",
            primaryText = "招商银行储蓄卡(1234)支出36.00元",
            isEphemeralBanner = false
        )
        val extractedFull = dedup.filterAndExtract(fullServiceNotice, nowMillis = tBannerFirst + 100L)
        assertNotNull(extractedFull, "Ephemeral a11y banner must NEVER suppress a full StatusBarNotification!")
        assertEquals("服务通知", extractedFull!!.title)

        // 4. Stale Accessibility Notification fallback (synthetic postTime, stale Notification.when > 10 min) -> DROPPED!
        val tStaleCheck = baseTime + 90_000L
        val staleA11yNotif = IncomingNotificationPacket(
            packageName = AlipayNotificationParser.PACKAGE_ALIPAY,
            notificationKey = "a11y_notif:com.eg.android.AlipayGphone:item:支付宝交易提醒",
            postTimeMillis = tStaleCheck,
            whenMillis = tStaleCheck - 15 * 60 * 1000L,
            title = "支付宝交易提醒",
            primaryText = "你已成功向星巴克付款36.00元",
            postTimeIsSynthetic = true
        )
        assertNull(
            dedup.filterAndExtract(staleA11yNotif, nowMillis = tStaleCheck),
            "Stale OS-replayed Notification via Accessibility fallback must be dropped via Notification.when!"
        )
    }
}
