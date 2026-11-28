package com.moneyremember.engine

import com.moneyremember.engine.dedup.TransactionDeduplicator
import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.CategoryRule
import com.moneyremember.engine.model.DeduplicationDecision
import com.moneyremember.engine.model.ExistingRecordSnapshot
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.AccessibilityScreenParser
import com.moneyremember.engine.parser.ChatBubbleSide
import com.moneyremember.engine.parser.ChatRedPacketBubble
import com.moneyremember.engine.parser.ChatRoomTransferSnapshot
import com.moneyremember.engine.parser.ChatTransferBubble
import com.moneyremember.engine.parser.DeletedTransactionReentryTracker
import com.moneyremember.engine.parser.LauncherScreenMode
import com.moneyremember.engine.parser.OcrReadingOrderSorter
import com.moneyremember.engine.parser.OcrTextBox
import com.moneyremember.engine.parser.RedPacketBubbleStatus
import com.moneyremember.engine.parser.ScreenNodeInfo
import com.moneyremember.engine.parser.TransferBubbleStatus
import com.moneyremember.engine.parser.WeChatChatTransferTracker
import com.moneyremember.engine.parser.WeChatNotificationParser
import com.moneyremember.engine.parser.WeChatPayServiceCard
import com.moneyremember.engine.parser.WeChatPayServiceCardTracker
import com.moneyremember.engine.parser.WeChatPayServiceSnapshot
import com.moneyremember.engine.parser.WeChatPaymentDraftTracker
import com.moneyremember.engine.parser.WeChatPaymentEnricher
import com.moneyremember.engine.parser.WeChatScreenLayoutExtractor
import com.moneyremember.engine.parser.WeChatWalletDetailParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.ZoneId

class WeChatZeroWalletFullFlowTest {

    private val engine = CaptureEngine()
    private val zone = ZoneId.of("Asia/Shanghai")
    private val baseMillis = LocalDateTime.of(2026, 11, 27, 18, 14, 50)
        .atZone(zone)
        .toInstant()
        .toEpochMilli()

    // =========================================================================
    // 1. LauncherUI Classification & Layout Extraction (Root Cause #1 Fix!)
    // =========================================================================

    @Test
    fun `LauncherUI main home tabs including WeChat Pay preview row is ignored as HOME_TABS`() {
        val nodes = listOf(
            ScreenNodeInfo("微信", 40, 120, 200, 190),
            // Chat list preview row containing "微信支付凭证" must NOT trick classifier into PAY_SERVICE_CHAT!
            ScreenNodeInfo("微信支付", 180, 320, 420, 380),
            ScreenNodeInfo("微信支付凭证", 180, 390, 500, 440),
            ScreenNodeInfo("孙奇远", 180, 520, 360, 580),
            ScreenNodeInfo("[转账] 已被接收", 180, 590, 520, 640),
            // Bottom 4 tabs
            ScreenNodeInfo("微信", 60, 2240, 210, 2340),
            ScreenNodeInfo("通讯录", 320, 2240, 480, 2340),
            ScreenNodeInfo("发现", 600, 2240, 740, 2340),
            ScreenNodeInfo("我", 870, 2240, 1000, 2340)
        )

        val classified = WeChatScreenLayoutExtractor.classifyWeChatChatOrLauncher(nodes, 1080, 2400)
        assertEquals(LauncherScreenMode.HOME_TABS, classified.mode)
    }

    @Test
    fun `LauncherUI hosting ChattingUIFragment detects friend chat, bottom bubble at 91 percent, and custom remark`() {
        val nodes = listOf(
            // Hidden background MainTabUI nodes (isVisibleToUser = false) must NOT block chat detection!
            ScreenNodeInfo("通讯录", 320, 2240, 480, 2340, isVisibleToUser = false),
            ScreenNodeInfo("发现", 600, 2240, 740, 2340, isVisibleToUser = false),
            ScreenNodeInfo("我", 870, 2240, 1000, 2340, isVisibleToUser = false),

            // Chat header
            ScreenNodeInfo("返回", 16, 120, 110, 210),
            ScreenNodeInfo("孙奇远", 140, 130, 320, 200),
            ScreenNodeInfo("聊天信息", 960, 120, 1060, 210),

            // Time divider
            ScreenNodeInfo("下午6:14", 440, 1860, 640, 1910),

            // Transfer bubble sitting at bottom 91.5% (bottom = 2195 > old buggy 0.90 * 2400 = 2160!)
            // with custom remark "午饭钱" instead of "请收款"!
            ScreenNodeInfo("孙奇远头像", 28, 1940, 148, 2060, isAvatar = true),
            ScreenNodeInfo("￥28.50", 290, 1960, 520, 2030, cardCenterX = 480),
            ScreenNodeInfo("午饭钱", 290, 2040, 460, 2095, cardCenterX = 480),
            ScreenNodeInfo("转账", 190, 2145, 290, 2195, cardCenterX = 480),

            // Chat input bar starting at y = 2215
            ScreenNodeInfo("切换到按住说话", 20, 2215, 120, 2330),
            ScreenNodeInfo("", 130, 2215, 820, 2330, className = "android.widget.EditText"),
            ScreenNodeInfo("表情", 830, 2215, 930, 2330),
            ScreenNodeInfo("更多功能按钮", 950, 2215, 1060, 2330)
        )

        val classified = WeChatScreenLayoutExtractor.classifyWeChatChatOrLauncher(nodes, 1080, 2400)
        assertEquals(LauncherScreenMode.FRIEND_OR_GROUP_CHAT, classified.mode)
        assertEquals("孙奇远", classified.peerName)

        val (snapshot, _) = WeChatScreenLayoutExtractor.extractChatRoomSnapshot(
            peerName = classified.peerName,
            nodes = classified.visibleNodes,
            screenWidth = 1080,
            screenHeight = 2400,
            timestampMillis = baseMillis,
            justScrolled = false
        )

        assertEquals(1, snapshot.bubbles.size)
        val b = snapshot.bubbles[0]
        assertEquals(ChatBubbleSide.LEFT, b.side)
        assertEquals(TransferBubbleStatus.PENDING, b.status)
        assertEquals(2850L, b.amountCents)
        assertEquals("午饭钱", b.remark)
        assertEquals("下午6:14", b.timeDividerAbove)
    }

    @Test
    fun `opening plus attachment tray in LauncherUI excludes tray 转账 button so no phantom bubble is created`() {
        val nodes = listOf(
            ScreenNodeInfo("返回", 16, 120, 110, 210),
            ScreenNodeInfo("孙奇远", 140, 130, 320, 200),
            ScreenNodeInfo("聊天信息", 960, 120, 1060, 210),
            // Real completed transfer bubble sitting just above the raised input bar (y = 1480)
            ScreenNodeInfo("孙奇远头像", 28, 1180, 148, 1300, isAvatar = true),
            ScreenNodeInfo("￥50.00", 290, 1200, 520, 1270, cardCenterX = 480),
            ScreenNodeInfo("已收款", 290, 1280, 460, 1335, cardCenterX = 480),
            ScreenNodeInfo("转账", 190, 1380, 290, 1430, cardCenterX = 480),
            // Raised input bar at y = 1480 (61% of screen) because "+" attachment tray is open below!
            ScreenNodeInfo("切换到按住说话", 20, 1480, 120, 1590),
            ScreenNodeInfo("", 130, 1480, 820, 1590, className = "android.widget.EditText"),
            ScreenNodeInfo("表情", 830, 1480, 930, 1590),
            ScreenNodeInfo("更多功能按钮，已展开", 950, 1480, 1060, 1590),
            // "+" attachment tray buttons below input bar (including "转账" and "红包")
            ScreenNodeInfo("相册", 80, 1680, 220, 1760),
            ScreenNodeInfo("拍摄", 340, 1680, 480, 1760),
            ScreenNodeInfo("红包", 80, 1940, 220, 2020),
            ScreenNodeInfo("转账", 340, 1940, 480, 2020)
        )

        val classified = WeChatScreenLayoutExtractor.classifyWeChatChatOrLauncher(nodes, 1080, 2400)
        assertEquals(LauncherScreenMode.FRIEND_OR_GROUP_CHAT, classified.mode)

        val (snapshot, _) = WeChatScreenLayoutExtractor.extractChatRoomSnapshot(
            peerName = classified.peerName,
            nodes = classified.visibleNodes,
            screenWidth = 1080,
            screenHeight = 2400,
            timestampMillis = baseMillis,
            justScrolled = false
        )

        // ONLY the real completed bubble above the input bar should exist — NEVER a phantom bubble from the tray's "转账"!
        assertEquals(1, snapshot.bubbles.size)
        assertEquals(TransferBubbleStatus.RECEIPT, snapshot.bubbles[0].status)
        assertEquals(5000L, snapshot.bubbles[0].amountCents)
    }

    @Test
    fun `LauncherUI hosting WeChat Pay service chat routes to PAY_SERVICE_CHAT and extracts card`() {
        val nodes = listOf(
            ScreenNodeInfo("返回", 16, 120, 110, 210),
            ScreenNodeInfo("微信支付", 140, 130, 340, 200),
            ScreenNodeInfo("设置", 960, 120, 1060, 210),
            ScreenNodeInfo("下午6:10", 440, 420, 640, 470),
            ScreenNodeInfo("微信支付凭证\n11月27日", 100, 520, 600, 610),
            ScreenNodeInfo("付款金额", 100, 640, 300, 690),
            ScreenNodeInfo("￥15.80", 360, 640, 600, 710),
            ScreenNodeInfo("付款方式", 100, 730, 300, 780),
            ScreenNodeInfo("零钱", 360, 730, 500, 780),
            ScreenNodeInfo("收款方", 100, 800, 300, 850),
            ScreenNodeInfo("全家便利店", 360, 800, 620, 850),
            ScreenNodeInfo("我的账单", 80, 2220, 340, 2340),
            ScreenNodeInfo("支付服务", 560, 2220, 840, 2340)
        )

        val classified = WeChatScreenLayoutExtractor.classifyWeChatChatOrLauncher(nodes, 1080, 2400)
        assertEquals(LauncherScreenMode.PAY_SERVICE_CHAT, classified.mode)
        assertEquals("微信支付", classified.peerName)

        val (svcSnapshot, _) = WeChatScreenLayoutExtractor.extractPayServiceSnapshot(
            serviceName = classified.peerName,
            nodes = classified.visibleNodes,
            screenWidth = 1080,
            screenHeight = 2400,
            timestampMillis = baseMillis,
            justScrolled = false
        )
        assertEquals(1, svcSnapshot.cards.size)

        val tracker = WeChatPayServiceCardTracker(zoneId = zone)
        val emitted = tracker.evaluate(svcSnapshot)
        assertEquals(1, emitted.size)
        assertEquals(1580L, emitted[0].amountCents)
        assertEquals(TransactionType.EXPENSE, emitted[0].type)
        assertEquals("全家便利店", emitted[0].merchant)
        assertEquals("零钱", emitted[0].accountHint)
    }

    // =========================================================================
    // 2. Sending & Receiving Red Packets + Red Packet Expiry Refund
    // =========================================================================

    @Test
    fun `sending 1-on-1 red packet captures exact amount on new RIGHT red packet bubble and never fires on cancel`() {
        val draftTracker = WeChatPaymentDraftTracker()
        val chatTracker = WeChatChatTransferTracker()

        // 1. Baseline chat before tapping + -> 红包
        assertTrue(
            chatTracker.evaluate(
                ChatRoomTransferSnapshot("孙奇远", emptyList(), baseMillis, 2400, redPacketBubbles = emptyList()),
                draftTracker
            ).isEmpty()
        )

        // 2. User opens LuckyMoneyNewPrepareUI and types ¥10.00
        draftTracker.observeScreen(
            activityClass = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyNewPrepareUI",
            rawTexts = listOf("发红包", "金额", "10.00", "元", "恭喜发财，大吉大利", "￥", "10.00", "塞钱进红包"),
            activeChatPeer = "孙奇远",
            timestampMillis = baseMillis + 1_000L
        )

        // 3. Password sheet shows 零钱(剩余¥188.50) — must NOT misread 188.50 as red packet amount!
        draftTracker.observeScreen(
            activityClass = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
            rawTexts = listOf("微信红包", "￥10.00", "付款方式", "零钱(剩余¥188.50)", "请输入支付密码"),
            activeChatPeer = "孙奇远",
            timestampMillis = baseMillis + 2_000L
        )

        // 4a. If user CANCELLED and returned to chat with NO new red packet bubble -> emits NOTHING!
        assertTrue(
            chatTracker.evaluate(
                ChatRoomTransferSnapshot("孙奇远", emptyList(), baseMillis + 3_000L, 2400, redPacketBubbles = emptyList()),
                draftTracker
            ).isEmpty()
        )

        // 4b. When user ACTUALLY pays -> new RIGHT red packet bubble appears in chat -> emits EXPENSE ¥10.00!
        val confirmed = chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = emptyList(),
                timestampMillis = baseMillis + 4_000L,
                screenHeightPx = 2400,
                redPacketBubbles = listOf(
                    ChatRedPacketBubble(
                        side = ChatBubbleSide.RIGHT,
                        status = RedPacketBubbleStatus.UNOPENED,
                        topPx = 1700,
                        bottomPx = 1960,
                        blessing = "恭喜发财，大吉大利",
                        timeDividerAbove = "下午6:15"
                    )
                )
            ),
            draftTracker
        )

        assertEquals(1, confirmed.size)
        assertEquals(1000L, confirmed[0].transaction.amountCents)
        assertEquals(TransactionType.EXPENSE, confirmed[0].transaction.type)
        assertEquals("孙奇远", confirmed[0].transaction.merchant)
        assertEquals("微信零钱", confirmed[0].transaction.accountHint)

        // 5. Repeat scan does NOT double-emit!
        val repeat = chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = emptyList(),
                timestampMillis = baseMillis + 6_000L,
                screenHeightPx = 2400,
                redPacketBubbles = listOf(
                    ChatRedPacketBubble(ChatBubbleSide.RIGHT, RedPacketBubbleStatus.UNOPENED, 1700, 1960, "恭喜发财，大吉大利", "下午6:15")
                )
            ),
            draftTracker
        )
        assertTrue(repeat.isEmpty())
    }

    @Test
    fun `group normal red packet extracts total preview 15 yuan instead of single 5 yuan`() {
        val draftTracker = WeChatPaymentDraftTracker()
        draftTracker.observeScreen(
            activityClass = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyNewPrepareUI",
            rawTexts = listOf("发红包", "普通红包", "红包个数", "3", "个", "单个金额", "5.00", "元", "恭喜发财", "￥", "15.00", "塞钱进红包"),
            activeChatPeer = "家人群(5)",
            timestampMillis = baseMillis
        )
        val draft = draftTracker.peekActiveRedPacketDraft(baseMillis + 500L)
        assertNotNull(draft)
        assertEquals(1500L, draft!!.amountCents)
    }

    @Test
    fun `claiming LAST red packet in a group with 已领完 parses as INCOME of user share not EXPENSE or group total`() {
        val tx = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyDetailUI",
                screenTexts = listOf(
                    "老王的红包",
                    "恭喜发财，大吉大利",
                    "1.88",
                    "元",
                    "已存入零钱，可直接消费",
                    "5个红包共10.00元，12秒被抢光，已领完",
                    "张三",
                    "3.12元",
                    "李四",
                    "5.00元"
                ),
                timestampMillis = baseMillis
            )
        )
        assertNotNull(tx)
        assertEquals(TransactionType.INCOME, tx!!.type)
        assertEquals(188L, tx.amountCents)
        assertEquals("老王的红包", tx.merchant)
        assertEquals("微信零钱", tx.accountHint)
    }

    @Test
    fun `viewing historical opened red packet from yesterday emits null`() {
        val tx = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyDetailUI",
                screenTexts = listOf(
                    "老王的红包",
                    "6.66",
                    "元",
                    "已存入零钱，可直接消费",
                    "昨天 18:00"
                ),
                timestampMillis = baseMillis
            )
        )
        assertNull(tx)
    }

    // =========================================================================
    // 3. Outgoing Transfer + Friend Return (REFUND) + User Return (NO-OP)
    // =========================================================================

    @Test
    fun `outgoing transfer recorded immediately on RIGHT PENDING does NOT double-record when friend accepts later`() {
        val draftTracker = WeChatPaymentDraftTracker()
        val chatTracker = WeChatChatTransferTracker()

        // 1. Baseline chat (empty)
        assertTrue(chatTracker.evaluate(ChatRoomTransferSnapshot("孙奇远", emptyList(), baseMillis, 2400), draftTracker).isEmpty())

        // 2. User sends ¥50.00 transfer -> returns to chat with brand-new RIGHT PENDING bubble
        draftTracker.observeScreen(
            activityClass = "com.tencent.mm.plugin.remittance.ui.RemittanceUI",
            rawTexts = listOf("转账给孙奇远", "转账金额", "￥", "50.00", "转账"),
            activeChatPeer = "孙奇远",
            timestampMillis = baseMillis + 1_000L
        )
        val onSend = chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.PENDING, 5000L, 1500, 1740, "下午6:15", "蚊")
                ),
                timestampMillis = baseMillis + 3_000L,
                screenHeightPx = 2400
            ),
            draftTracker
        )
        assertEquals(1, onSend.size)
        assertEquals(TransactionType.EXPENSE, onSend[0].transaction.type)
        assertEquals(5000L, onSend[0].transaction.amountCents)
        assertEquals("孙奇远", onSend[0].transaction.merchant)

        // 3. Friend accepts 2 minutes later across TWO separate frames (Frame 1: ACCEPTED, Frame 2: LEFT RECEIPT 200ms later) -> ZERO duplicate!
        chatTracker.armFromNotification("孙奇远", "孙奇远: [转账] 已被接收", baseMillis + 120_000L)
        val onAcceptFrame1 = chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.ACCEPTED, 5000L, 1200, 1440, "下午6:15", "蚊")
                ),
                timestampMillis = baseMillis + 122_000L,
                screenHeightPx = 2400
            ),
            draftTracker
        )
        assertTrue(onAcceptFrame1.isEmpty(), "Frame 1 (ACCEPTED) must NOT double-count outgoing transfer!")

        val onAcceptFrame2 = chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.ACCEPTED, 5000L, 1200, 1440, "下午6:15", "蚊"),
                    ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.RECEIPT, 5000L, 1500, 1740, "下午6:17", "孙奇远")
                ),
                timestampMillis = baseMillis + 122_200L,
                screenHeightPx = 2400
            ),
            draftTracker
        )
        assertTrue(onAcceptFrame2.isEmpty(), "Frame 2 (LEFT RECEIPT) must NOT double-count outgoing transfer!")
    }

    @Test
    fun `friend returning YOUR transfer in chat emits REFUND while YOU returning friend transfer emits NOTHING`() {
        val chatTracker = WeChatChatTransferTracker()

        // --- Case A: Friend returns YOUR ¥50.00 outgoing transfer -> REFUND ---
        chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.PENDING, 5000L, 1200, 1440, "下午6:15", "蚊")
                ),
                timestampMillis = baseMillis,
                screenHeightPx = 2400
            )
        )
        val friendReturned = chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.REFUNDED, 5000L, 900, 1140, "下午6:15", "蚊"),
                    ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.REFUNDED, 5000L, 1200, 1440, "下午6:16", "孙奇远")
                ),
                timestampMillis = baseMillis + 5_000L,
                screenHeightPx = 2400
            )
        )
        assertEquals(1, friendReturned.size)
        assertEquals(TransactionType.REFUND, friendReturned[0].transaction.type)
        assertEquals(5000L, friendReturned[0].transaction.amountCents)
        assertEquals("孙奇远", friendReturned[0].transaction.merchant)

        // --- Case B: Friend sends YOU ¥88.00 and YOU tap 立即退还 -> MUST EMIT NOTHING! ---
        chatTracker.reset()
        chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.PENDING, 8800L, 1200, 1440, "下午6:20", "孙奇远")
                ),
                timestampMillis = baseMillis + 10_000L,
                screenHeightPx = 2400
            )
        )
        val youReturned = chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.REFUNDED, 8800L, 900, 1140, "下午6:20", "孙奇远"),
                    ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.REFUNDED, 8800L, 1200, 1440, "下午6:21", "蚊")
                ),
                timestampMillis = baseMillis + 15_000L,
                screenHeightPx = 2400
            )
        )
        assertTrue(youReturned.isEmpty(), "Returning someone else's transfer never touched your wallet and must emit nothing!")
    }

    @Test
    fun `peer transfer return notification resolves immediate REFUND from pending outgoing memory without opening chat`() {
        val chatTracker = WeChatChatTransferTracker()

        // Suppose UIPageFragmentActivity already recorded outgoing ¥30.00 to 孙奇远
        chatTracker.markExternalOutgoingTransferRecorded("孙奇远", 3000L, baseMillis)

        // Friend taps 退还 while user is outside WeChat -> notification arrives!
        val armed = chatTracker.armFromNotification("孙奇远", "[转账] 已退还\n孙奇远: [转账] 已退还", baseMillis + 60_000L)
        assertNotNull(armed)
        assertEquals(TransactionType.REFUND, armed!!.second)

        val immediate = chatTracker.tryResolveImmediateRefundFromNotification(armed.first, baseMillis + 60_000L)
        assertNotNull(immediate)
        assertEquals(TransactionType.REFUND, immediate!!.transaction.type)
        assertEquals(3000L, immediate.transaction.amountCents)
        assertEquals("孙奇远", immediate.transaction.merchant)
    }

    @Test
    fun `bundled multi-line notification extracts peer name accurately`() {
        val chatTracker = WeChatChatTransferTracker()
        val armed = chatTracker.armFromNotification(
            title = "微信",
            content = "2条新消息\n[2条]孙奇远: [转账] 已被接收",
            timestampMillis = baseMillis
        )
        assertNotNull(armed)
        assertEquals("孙奇远", armed!!.first)
        assertEquals(TransactionType.EXPENSE, armed.second)
    }

    // =========================================================================
    // 4. Exact Real-World Logs from User's Xiaomi HyperOS + WeChat 8.0.x Device
    // =========================================================================

    @Test
    fun `real-world UIPageFragmentActivity outgoing transfer OCR log parses EXPENSE without being blocked by 确认收款`() {
        // Exact real-world text from user's device after cropping top HyperOS Dynamic Island:
        val tx = engine.parseAccessibility(
            event = RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("O支付成功", "待孙奇远确认收款", "0.01", "完成"),
                timestampMillis = baseMillis
            ),
            captureSource = CaptureSource.OCR
        )
        assertNotNull(tx, "Must NOT be blocked by '确认收款' pre-payment blocker!")
        assertEquals(1L, tx!!.amountCents)
        assertEquals(TransactionType.EXPENSE, tx.type)
        assertEquals("孙奇远", tx.merchant)
        assertEquals(CaptureSource.OCR, tx.captureSource)
    }

    @Test
    fun `real-world RemittanceDetailUI OCR log with 己收款 parses fresh transfer and rejects stale next-day view`() {
        val realTokens = listOf(
            "孙奇远己收款",
            "0.01",
            "|转账时间",
            "2026年11月27日18:14:16",
            "|收款时间",
            "2026年11月27日 18:14:31",
            "账单详情青"
        )

        val fresh = engine.parseAccessibility(
            event = RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                screenTexts = realTokens,
                timestampMillis = baseMillis
            ),
            captureSource = CaptureSource.OCR
        )
        assertNotNull(fresh)
        assertEquals(1L, fresh!!.amountCents)
        assertEquals(TransactionType.EXPENSE, fresh.type)
        assertEquals("孙奇远", fresh.merchant)

        // Viewing the exact same screen 24 hours later -> MUST return null!
        val nextDayMillis = baseMillis + 24 * 60 * 60 * 1000L
        val stale = engine.parseAccessibility(
            event = RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                screenTexts = realTokens,
                timestampMillis = nextDayMillis
            ),
            captureSource = CaptureSource.OCR
        )
        assertNull(stale, "Viewing an old transfer detail (>30 min old) must never create a duplicate!")
    }

    @Test
    fun `RemittanceDetailUI refund vs user-initiated return and QR pay with promo banner parse cleanly`() {
        // Peer returned YOUR transfer -> REFUND
        val peerRefunded = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                screenTexts = listOf("孙奇远已退还", "￥50.00", "已退回零钱", "退还时间", "2026年11月27日 18:14:00"),
                timestampMillis = baseMillis
            )
        )
        assertNotNull(peerRefunded)
        assertEquals(TransactionType.REFUND, peerRefunded!!.type)
        assertEquals(5000L, peerRefunded.amountCents)
        assertEquals("孙奇远", peerRefunded.merchant)
        assertEquals("微信零钱", peerRefunded.accountHint)

        // YOU returned Peer's transfer -> null
        val userReturned = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                screenTexts = listOf("你已退还", "￥50.00", "已退还给对方", "退还时间", "2026年11月27日 18:14:00"),
                timestampMillis = baseMillis
            )
        )
        assertNull(userReturned)

        // QR / Barcode pay success with bottom promotional banner "最高免单200元" -> picks ¥12.50 NOT ¥200!
        val qrPay = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("O支付成功", "美宜佳便利店", "￥12.50", "付款方式", "零钱", "摇一摇最高免单200元", "完成"),
                timestampMillis = baseMillis
            ),
            captureSource = CaptureSource.OCR
        )
        assertNotNull(qrPay)
        assertEquals(1250L, qrPay!!.amountCents)
        assertEquals(TransactionType.EXPENSE, qrPay.type)
        assertEquals("美宜佳便利店", qrPay.merchant)
        assertEquals("零钱", qrPay.accountHint)

        // Historical 账单详情 (7 days ago) -> MUST return null!
        val oldBill = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("账单详情", "美团外卖", "-36.80", "当前状态", "支付成功", "支付时间", "2026-11-20 12:00:00"),
                timestampMillis = baseMillis
            )
        )
        assertNull(oldBill, "Opening an old bill detail from last week must never record a duplicate!")
    }

    // =========================================================================
    // 5. Service Card Undated Guard + Wallet Detail Refund + Cross-Path Dedup
    // =========================================================================

    @Test
    fun `undated service card on passive entry emits nothing unless live notification armed`() {
        val tracker = WeChatPayServiceCardTracker(zoneId = zone)
        val undatedCard = WeChatPayServiceCard(
            cardTitle = "微信支付凭证",
            tokens = listOf("微信支付凭证", "付款金额", "￥99.00", "收款方", "老商户", "付款方式", "零钱"),
            timeDividerAbove = null
        )

        val passive = tracker.evaluate(WeChatPayServiceSnapshot("微信支付", listOf(undatedCard), baseMillis, false))
        assertTrue(passive.isEmpty(), "Undated card without armed notification must NOT emit on passive entry!")

        tracker.armFromServiceNotification("微信支付", "微信支付凭证", baseMillis + 1_000L)
        val armed = tracker.evaluate(WeChatPayServiceSnapshot("微信支付", listOf(undatedCard), baseMillis + 2_000L, false))
        assertEquals(1, armed.size)
        assertEquals(9900L, armed[0].amountCents)
    }

    @Test
    fun `wallet detail parser handles transfer refund, barcode pay, and notification red packet refund`() {
        val batch = WeChatWalletDetailParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                screenTexts = listOf(
                    "零钱明细",
                    "转账-退还\n+50.00\n18:10\n余额 200.00",
                    "付款码支付-便利店",
                    "-12.50",
                    "18:05",
                    "余额 150.00"
                ),
                timestampMillis = baseMillis
            ),
            zoneId = zone
        )
        assertNotNull(batch)
        assertEquals(2, batch!!.transactions.size)
        assertEquals(TransactionType.REFUND, batch.transactions[0].type)
        assertEquals(5000L, batch.transactions[0].amountCents)
        assertEquals(TransactionType.EXPENSE, batch.transactions[1].type)
        assertEquals("便利店", batch.transactions[1].merchant)

        // Notification: red packet refund & transfer expiry refund
        val rpRefund = engine.parseNotification(
            RawNotificationEvent(
                packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                title = "微信支付",
                content = "微信红包退款通知：你发出的红包过期退还10.00元至零钱",
                timestampMillis = baseMillis
            )
        )
        assertNotNull(rpRefund)
        assertEquals(TransactionType.REFUND, rpRefund!!.type)
        assertEquals(1000L, rpRefund.amountCents)
        assertEquals("微信零钱", rpRefund.accountHint)
    }

    @Test
    fun `cross-path dedup merges RemittanceDetailUI generic merchant with ChatRoom peer name`() {
        val existingFromDetailOcr = ExistingRecordSnapshot(
            id = 10L,
            amountCents = 6600L,
            type = TransactionType.INCOME,
            platform = PaymentPlatform.WECHAT,
            merchant = "微信转账收款",
            accountHint = "微信零钱",
            occurredAtMillis = baseMillis,
            sources = setOf(CaptureSource.OCR)
        )
        val incomingFromChatA11y = com.moneyremember.engine.model.ParsedTransaction(
            amountCents = 6600L,
            type = TransactionType.INCOME,
            platform = PaymentPlatform.WECHAT,
            captureSource = CaptureSource.ACCESSIBILITY,
            merchant = "孙奇远",
            accountHint = "微信零钱",
            occurredAtMillis = baseMillis + 2_500L
        )

        val decision = TransactionDeduplicator.evaluate(incomingFromChatA11y, listOf(existingFromDetailOcr))
        assertTrue(decision is DeduplicationDecision.MergeWithExisting)
        val merged = decision as DeduplicationDecision.MergeWithExisting
        assertEquals("孙奇远", merged.mergedMerchant)
        assertEquals(10L, merged.existingId)
    }

    // =========================================================================
    // 6. Adversarial Regression Suite (Review Round Fixes)
    // =========================================================================

    @Test
    fun `AmountExtractor and service card handle sign-before-currency like -￥12_50 and +￥50_00`() {
        assertEquals(1250L, com.moneyremember.engine.parser.AmountExtractor.extractStandaloneAmountCents("-￥12.50"))
        assertEquals(5000L, com.moneyremember.engine.parser.AmountExtractor.extractStandaloneAmountCents("+￥50.00"))
        assertEquals(1L, com.moneyremember.engine.parser.AmountExtractor.extractStandaloneAmountCents("-¥0.01"))
        assertEquals(1250L, com.moneyremember.engine.parser.AmountExtractor.extractPrimaryAmountCents("实付 -￥12.50"))
        assertNull(com.moneyremember.engine.parser.AmountExtractor.extractStandaloneAmountCents("+-12.50"))

        val card = WeChatPayServiceCard(
            cardTitle = "微信支付凭证",
            tokens = listOf("微信支付凭证", "-￥", "12.50", "收款方", "便利店", "付款方式", "零钱"),
            timeDividerAbove = "下午6:10"
        )
        val parsed = WeChatPayServiceCardTracker.parseSingleCard(card, baseMillis, zone)
        assertNotNull(parsed)
        assertEquals(1250L, parsed!!.amountCents)
        assertEquals(TransactionType.EXPENSE, parsed.type)

        val signedBillIncome = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("账单详情", "微信好友", "+￥50.00", "当前状态", "已收款"),
                timestampMillis = baseMillis
            )
        )
        assertNotNull(signedBillIncome)
        assertEquals(5000L, signedBillIncome!!.amountCents)
        assertEquals(TransactionType.INCOME, signedBillIncome.type)
    }

    @Test
    fun `LuckyMoneyDetailUI rejects finished group packet you missed and your own sent packet and same-day stale reopen`() {
        // 1. Someone else's finished group red packet you did NOT win (no 已存入零钱) -> MUST be null (not fake EXPENSE!)
        val missedGroupPacket = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyDetailUI",
                screenTexts = listOf(
                    "老王的红包",
                    "恭喜发财，大吉大利",
                    "3个红包共10.00元，12秒被抢光，已领完",
                    "张三",
                    "3.12元",
                    "18:14",
                    "李四",
                    "4.20元",
                    "18:14"
                ),
                timestampMillis = baseMillis
            )
        )
        assertNull(missedGroupPacket, "Viewing someone else's finished red packet must NEVER create a fake EXPENSE!")

        // 2. Viewing your own sent red packet (发出的红包 / 已领完) -> MUST be null (not duplicate/wrong EXPENSE!)
        val ownSentPacket = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyDetailUI",
                screenTexts = listOf(
                    "我的红包",
                    "发出的红包",
                    "已领取2/3个，共6.00/10.00元",
                    "张三",
                    "2.80元",
                    "18:14",
                    "李四",
                    "3.20元",
                    "18:14"
                ),
                timestampMillis = baseMillis
            )
        )
        assertNull(ownSentPacket, "Viewing your own sent red packet detail must NEVER create a fake EXPENSE!")

        // 3. Reopening a red packet claimed 4 hours ago TODAY (14:20 at 18:14) -> MUST be null!
        val staleSameDay = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyDetailUI",
                screenTexts = listOf("老王的红包", "6.66", "元", "已存入零钱，可直接消费", "14:20"),
                timestampMillis = baseMillis
            )
        )
        assertNull(staleSameDay, "Reopening a red packet claimed hours ago today must not duplicate!")

        // 4. Claiming leftover piece TODAY (18:14) of a group red packet started YESTERDAY -> MUST be INCOME!
        val leftoverClaim = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyDetailUI",
                screenTexts = listOf(
                    "老王的红包",
                    "1.88",
                    "元",
                    "已存入零钱，可直接消费",
                    "张三",
                    "3.12元",
                    "昨天 20:05",
                    "我",
                    "1.88元",
                    "18:14"
                ),
                timestampMillis = baseMillis
            )
        )
        assertNotNull(leftoverClaim, "Claiming a leftover piece today from yesterday's group red packet must record INCOME!")
        assertEquals(TransactionType.INCOME, leftoverClaim!!.type)
        assertEquals(188L, leftoverClaim.amountCents)
    }

    @Test
    fun `OCR icon noise, O-for-0 digits, leaked status bar, masked real name, and CollectMainUI live pay parse cleanly`() {
        val ocrPay = engine.parseAccessibility(
            event = RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("6:14 M", "5G", "◎支付成功", "星巴克", "￥1O.5O", "完成"),
                timestampMillis = baseMillis
            ),
            captureSource = CaptureSource.OCR
        )
        assertNotNull(ocrPay)
        assertEquals(1050L, ocrPay!!.amountCents)
        assertEquals("星巴克", ocrPay.merchant)

        val maskedTransfer = engine.parseAccessibility(
            event = RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("©支付成功", "待孙奇远(*奇远)确认收款", "0.01", "完成"),
                timestampMillis = baseMillis
            ),
            captureSource = CaptureSource.OCR
        )
        assertNotNull(maskedTransfer)
        assertEquals("孙奇远", maskedTransfer!!.merchant)

        val collectLive = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.collect.ui.CollectMainUI",
                screenTexts = listOf("二维码收款", "扫一扫向我付钱", "张三", "已付款", "￥15.00"),
                timestampMillis = baseMillis
            )
        )
        assertNotNull(collectLive)
        assertEquals(TransactionType.INCOME, collectLive!!.type)
        assertEquals(1500L, collectLive.amountCents)
        assertEquals("张三", collectLive.merchant)

        // isTransferAcceptPendingScreen distinguishes incoming transfer confirmation from outgoing pay success / wallet
        assertTrue(AccessibilityScreenParser.isTransferAcceptPendingScreen(listOf("待你确认收款", "￥50.00", "确认收款")))
        assertTrue(!AccessibilityScreenParser.isTransferAcceptPendingScreen(listOf("O支付成功", "待孙奇远确认收款", "0.01", "完成")))
        assertTrue(!AccessibilityScreenParser.isTransferAcceptPendingScreen(listOf("我的零钱", "¥128.00", "充值", "提现")))
    }

    @Test
    fun `LauncherUI background MainTabUI WeChat Pay row and chat messages saying 账单 or 发送 never hijack or crop chat`() {
        val nodes = listOf(
            // Background MainTabUI nodes that STILL report isVisibleToUser = true on some HyperOS/WeChat builds!
            ScreenNodeInfo("微信(12)", 100, 125, 290, 195, isVisibleToUser = true),
            ScreenNodeInfo("微信支付", 180, 270, 420, 325, isVisibleToUser = true),
            ScreenNodeInfo("通讯录", 320, 2240, 480, 2340, isVisibleToUser = true),
            ScreenNodeInfo("发现", 600, 2240, 740, 2340, isVisibleToUser = true),
            ScreenNodeInfo("我", 870, 2240, 1000, 2340, isVisibleToUser = true),

            // Foreground ChattingUIFragment ActionBar
            ScreenNodeInfo("返回", 16, 120, 110, 210),
            ScreenNodeInfo("孙奇远", 140, 130, 320, 200),
            ScreenNodeInfo("聊天信息", 960, 120, 1060, 210),

            // Chat messages containing tricky words "账单" & "发送" at y=900 (must NOT chop off bubbles below!)
            ScreenNodeInfo("孙奇远头像", 28, 880, 148, 1000, isAvatar = true),
            ScreenNodeInfo("账单", 190, 900, 310, 960),
            ScreenNodeInfo("发送", 190, 1020, 310, 1080),

            // Real transfer bubble BELOW those messages at y=1600
            ScreenNodeInfo("下午6:14", 440, 1520, 640, 1570),
            ScreenNodeInfo("孙奇远头像", 28, 1600, 148, 1720, isAvatar = true),
            ScreenNodeInfo("￥66.00", 290, 1620, 520, 1690, cardCenterX = 480),
            ScreenNodeInfo("已收款", 290, 1700, 460, 1755, cardCenterX = 480),
            ScreenNodeInfo("转账", 190, 1800, 290, 1850, cardCenterX = 480),

            // Actual bottom input bar at y=2215
            ScreenNodeInfo("切换到按住说话", 20, 2215, 120, 2330),
            ScreenNodeInfo("", 130, 2215, 820, 2330, className = "android.widget.EditText"),
            ScreenNodeInfo("更多功能按钮", 950, 2215, 1060, 2330)
        )

        val classified = WeChatScreenLayoutExtractor.classifyWeChatChatOrLauncher(nodes, 1080, 2400)
        assertEquals(LauncherScreenMode.FRIEND_OR_GROUP_CHAT, classified.mode)
        assertEquals("孙奇远", classified.peerName)

        val (snapshot, _) = WeChatScreenLayoutExtractor.extractChatRoomSnapshot(
            peerName = classified.peerName,
            nodes = classified.visibleNodes,
            screenWidth = 1080,
            screenHeight = 2400,
            timestampMillis = baseMillis,
            justScrolled = false
        )
        assertEquals(1, snapshot.bubbles.size, "Chat messages '账单'/'发送' must NOT crop off transfer bubble below!")
        assertEquals(6600L, snapshot.bubbles[0].amountCents)
    }

    @Test
    fun `scrolling up, exiting to home tabs, and re-entering chat with old same-day receipt emits zero false positives`() {
        val tracker = WeChatChatTransferTracker(zoneId = zone)

        // 1. User scrolled up in 孙奇远's chat (0 bubbles visible in scrolled-up history)
        assertTrue(
            tracker.evaluate(
                ChatRoomTransferSnapshot("孙奇远", emptyList(), baseMillis, 2400, justScrolled = true)
            ).isEmpty()
        )
        // 2. User backed out to LauncherUI HOME_TABS
        tracker.onReturnedToHomeTabs()

        // 3. 10 seconds later user re-enters 孙奇远's chat (at bottom, showing 4-hour-old 下午2:00 receipt!)
        val reentered = tracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.RECEIPT, 50000L, 1500, 1750, "下午2:00", "孙奇远")
                ),
                timestampMillis = baseMillis + 10_000L,
                screenHeightPx = 2400,
                justScrolled = false
            )
        )
        assertTrue(reentered.isEmpty(), "Re-entering chat with a 4-hour-old same-day receipt must NOT emit a false positive!")
    }

    @Test
    fun `wildcard external transfer dedups acceptance and non-pending RemittanceDetailUI does not poison pending queue`() {
        val tracker = WeChatChatTransferTracker(zoneId = zone)

        // 1. UIPageFragmentActivity recorded outgoing transfer with generic merchant "微信转账" (isPending = true)
        tracker.markExternalOutgoingTransferRecorded("微信转账", 1L, baseMillis, isPending = true)
        // 10 minutes later (outside 90s DB dedup window!), friend accepts -> notification + chat Rule B
        tracker.armFromNotification("孙奇远", "孙奇远: [转账] 已被接收", baseMillis + 600_000L)
        val afterAccept = tracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.ACCEPTED, 1L, 1000, 1240, "下午6:24", "蚊"),
                    ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.RECEIPT, 1L, 1300, 1540, "下午6:24", "孙奇远")
                ),
                timestampMillis = baseMillis + 602_000L,
                screenHeightPx = 2400
            )
        )
        assertTrue(afterAccept.isEmpty(), "Generic '微信转账' external record must match peer '孙奇远' and suppress duplicate!")

        // 2. Already-accepted RemittanceDetailUI (isPending = false) must NOT trigger fake immediate refund later!
        tracker.markExternalOutgoingTransferRecorded("孙奇远", 2000L, baseMillis + 700_000L, isPending = false)
        assertNull(tracker.tryResolveImmediateRefundFromNotification("孙奇远", baseMillis + 710_000L))
    }

    @Test
    fun `draft tracker isolates credit card from red packets and supports group titles ending in member count`() {
        val draftTracker = WeChatPaymentDraftTracker()
        val chatTracker = WeChatChatTransferTracker(zoneId = zone)

        // 1. User paid at supermarket with barcode pay using CREDIT CARD
        draftTracker.observeScreen(
            activityClass = "com.tencent.mm.plugin.offline.ui.WalletOfflineCoinPurseUI",
            rawTexts = listOf("向商家付款", "优先使用此支付方式", "招商银行信用卡(1234)"),
            activeChatPeer = "",
            timestampMillis = baseMillis
        )
        // 2. 20s later user sends exclusive red packet in group "一家人(5)" (no character "群"!)
        chatTracker.evaluate(ChatRoomTransferSnapshot("一家人(5)", emptyList(), baseMillis + 15_000L, 2400), draftTracker)
        draftTracker.observeScreen(
            activityClass = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyExclusivePrepareUI",
            rawTexts = listOf("发红包", "发给谁", "孙奇远", "金额", "20.00", "元", "￥20.00", "塞钱进红包"),
            activeChatPeer = "一家人(5)",
            timestampMillis = baseMillis + 20_000L
        )
        val emitted = chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "一家人(5)",
                bubbles = emptyList(),
                timestampMillis = baseMillis + 24_000L,
                screenHeightPx = 2400,
                redPacketBubbles = listOf(
                    ChatRedPacketBubble(ChatBubbleSide.RIGHT, RedPacketBubbleStatus.UNOPENED, 1700, 1960, "恭喜发财", "下午6:15")
                )
            ),
            draftTracker
        )
        assertEquals(1, emitted.size)
        assertEquals(2000L, emitted[0].transaction.amountCents)
        assertEquals("微信零钱", emitted[0].transaction.accountHint, "Red packet must NEVER inherit barcode credit card!")

        // 3. RemittanceBusiUI (merchant QR scan) must NOT create a friend transfer draft
        draftTracker.observeScreen(
            activityClass = "com.tencent.mm.plugin.remittance.ui.RemittanceBusiUI",
            rawTexts = listOf("付款给 张三早餐店", "金额", "￥15.00", "付款"),
            activeChatPeer = "",
            timestampMillis = baseMillis + 30_000L
        )
        assertNull(draftTracker.peekActiveTransferDraft(baseMillis + 31_000L))

        // 4. Single earlier RIGHT red packet near top pushed off-screen by brand-new UNOPENED RIGHT red packet at bottom
        chatTracker.reset()
        chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = emptyList(),
                timestampMillis = baseMillis + 40_000L,
                screenHeightPx = 2400,
                redPacketBubbles = listOf(
                    ChatRedPacketBubble(ChatBubbleSide.RIGHT, RedPacketBubbleStatus.CLAIMED, 320, 560, "早上的红包", "下午6:10")
                )
            ),
            draftTracker
        )
        draftTracker.observeScreen(
            activityClass = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyNewPrepareUI",
            rawTexts = listOf("发红包", "金额", "8.88", "元", "￥8.88", "塞钱进红包"),
            activeChatPeer = "孙奇远",
            timestampMillis = baseMillis + 42_000L
        )
        val pushedOutConfirmed = chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = emptyList(),
                timestampMillis = baseMillis + 45_000L,
                screenHeightPx = 2400,
                redPacketBubbles = listOf(
                    ChatRedPacketBubble(ChatBubbleSide.RIGHT, RedPacketBubbleStatus.UNOPENED, 1720, 1980, "恭喜发财", "下午6:15")
                )
            ),
            draftTracker
        )
        assertEquals(1, pushedOutConfirmed.size, "New UNOPENED red packet at bottom must still confirm when single older packet scrolled off top!")
        assertEquals(888L, pushedOutConfirmed[0].transaction.amountCents)
    }

    @Test
    fun `off-screen user-returned transfer RIGHT 已退还 emits nothing while casual friend chat notifications are ignored`() {
        val tracker = WeChatChatTransferTracker(zoneId = zone)
        // Even if a refund trigger were armed, an active RIGHT "已退还" (without "被") is YOU returning peer's transfer!
        tracker.armFromNotification("孙奇远", "[转账] 已退还", baseMillis)
        val offscreenUserReturn = tracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(
                        side = ChatBubbleSide.RIGHT,
                        status = TransferBubbleStatus.REFUNDED,
                        amountCents = 8800L,
                        topPx = 1500,
                        bottomPx = 1750,
                        timeDividerAbove = "下午6:14",
                        avatarName = "蚊",
                        rawStatusText = "已退还"
                    )
                ),
                timestampMillis = baseMillis + 2_000L,
                screenHeightPx = 2400
            )
        )
        assertTrue(offscreenUserReturn.isEmpty(), "Active RIGHT '已退还' means YOU returned peer's transfer -> must emit nothing!")

        // Casual friend/group chat notifications talking about money must NEVER create transactions!
        assertNull(
            engine.parseNotification(
                RawNotificationEvent(WeChatNotificationParser.PACKAGE_WECHAT, "孙奇远", "孙奇远: 我今天收款了50元", timestampMillis = baseMillis)
            )
        )
        assertNull(
            engine.parseNotification(
                RawNotificationEvent(WeChatNotificationParser.PACKAGE_WECHAT, "同事群", "张三: 我已支付25.00元", timestampMillis = baseMillis)
            )
        )
        assertNull(
            engine.parseNotification(
                RawNotificationEvent(WeChatNotificationParser.PACKAGE_WECHAT, "微信", "[2条]孙奇远: 淘宝已退回30元给我", timestampMillis = baseMillis)
            )
        )
    }

    @Test
    fun `wallet detail parser keeps row timestamps isolated without balance tokens and parses 元 suffix`() {
        val batch = WeChatWalletDetailParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                screenTexts = listOf(
                    "零钱明细",
                    "扫码付款-给早餐店",
                    "2026-11-27 08:15:00",
                    "-8.50",
                    "扫码付款-给便利店",
                    "2026-11-27 18:10:00",
                    "-12.00",
                    "余额 128.56元"
                ),
                timestampMillis = baseMillis
            ),
            zoneId = zone
        )
        assertNotNull(batch)
        assertEquals(2, batch!!.transactions.size)
        val expectedMorning = LocalDateTime.of(2026, 11, 27, 8, 15, 0).atZone(zone).toInstant().toEpochMilli()
        val expectedEvening = LocalDateTime.of(2026, 11, 27, 18, 10, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals(expectedMorning, batch.transactions[0].occurredAtMillis, "Row 1 must use its own 08:15 timestamp, not Row 2's!")
        assertEquals(expectedEvening, batch.transactions[1].occurredAtMillis)
        assertEquals(12856L, batch.latestBalanceCents)
    }

    @Test
    fun `wallet detail parser recognizes cropped-header Kinda OCR rows with explicit 余额 while rejecting non-detail screens`() {
        // 1. Cropped top 10.5% removes "零钱明细" header; OCR returns rows with explicit "余额 <amount>"
        //    plus minor OCR O/0 noise and a bottom row whose balance was clipped by bottom 7% crop
        val croppedKindaOcr = WeChatWalletDetailParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf(
                    "2026年11月",
                    "扫二维码付款-给美宜佳",
                    "-1O.5O",
                    "11月27日 18:10",
                    "余额 18O.50",
                    "二维码收款-来自孙奇远",
                    "+66.00",
                    "11月27日 18:05",
                    "余额",
                    "191.00",
                    "转账-退还",
                    "+50.00",
                    "11月27日 17:40"
                ),
                timestampMillis = baseMillis
            ),
            zoneId = zone
        )
        assertNotNull(croppedKindaOcr, "Headerless Kinda 零钱明细 OCR with explicit per-row 余额 must be recognized!")
        assertEquals("微信零钱", croppedKindaOcr!!.accountName)
        assertEquals(18050L, croppedKindaOcr.latestBalanceCents)
        assertEquals(3, croppedKindaOcr.transactions.size)
        assertEquals(TransactionType.EXPENSE, croppedKindaOcr.transactions[0].type)
        assertEquals(1050L, croppedKindaOcr.transactions[0].amountCents)
        assertEquals("美宜佳", croppedKindaOcr.transactions[0].merchant)
        assertEquals(TransactionType.INCOME, croppedKindaOcr.transactions[1].type)
        assertEquals(6600L, croppedKindaOcr.transactions[1].amountCents)
        assertEquals("孙奇远", croppedKindaOcr.transactions[1].merchant)
        assertEquals(19100L, croppedKindaOcr.transactions[1].balanceAfterCents)
        assertEquals(TransactionType.REFUND, croppedKindaOcr.transactions[2].type)
        assertEquals(5000L, croppedKindaOcr.transactions[2].amountCents)

        // 2. Non-detail screen: All Bills list (scrolled, no header, NO per-row 余额) -> MUST return null!
        val allBillsNoBalance = WeChatWalletDetailParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf(
                    "扫二维码付款-给美宜佳",
                    "-12.50",
                    "11月27日 18:10",
                    "星巴克",
                    "-35.00",
                    "11月27日 15:20"
                ),
                timestampMillis = baseMillis
            ),
            zoneId = zone
        )
        assertNull(allBillsNoBalance, "Headerless list without per-row 余额 must NOT be treated as 微信零钱明细!")

        // 3. Bank official account WebView showing bank card history with 余额 -> MUST return null!
        val bankWebView = WeChatWalletDetailParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI",
                screenTexts = listOf(
                    "财付通消费",
                    "-50.00",
                    "2026-11-27 18:10:00",
                    "余额 10000.00"
                ),
                timestampMillis = baseMillis
            ),
            zoneId = zone
        )
        assertNull(bankWebView, "Bank WebView inside WeChat must NEVER overwrite 微信零钱 balance!")

        // 4. Non-detail screen with "剩余" (not explicit "余额") or bare integer balance -> MUST return null!
        val nonWalletRemaining = WeChatWalletDetailParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf(
                    "立减金活动",
                    "-5.00",
                    "11月27日 18:10",
                    "剩余 10.00"
                ),
                timestampMillis = baseMillis
            ),
            zoneId = zone
        )
        assertNull(nonWalletRemaining, "Headerless screen with 剩余 instead of 余额 must return null!")

        // 5. Bill detail page -> MUST return null!
        val billDetail = WeChatWalletDetailParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf(
                    "账单详情",
                    "美宜佳",
                    "-12.50",
                    "2026-11-27 18:10:00",
                    "余额 187.50"
                ),
                timestampMillis = baseMillis
            ),
            zoneId = zone
        )
        assertNull(billDetail, "账单详情 must never be parsed by WeChatWalletDetailParser!")
    }

    @Test
    fun `WeChatPaymentEnricher and AccessibilityScreenParser handle RemittanceDetailUI noise, space-separated OCR lines, and custom peer rules`() {
        val draftTracker = WeChatPaymentDraftTracker()
        val chatTracker = WeChatChatTransferTracker(zoneId = zone)
        val customRules = listOf(CategoryRule(keyword = "孙奇远", category = "家人往来", priority = 100))

        // 1. Incoming transfer RemittanceDetailUI sent 2h ago but accepted NOW, with 转账说明/午饭钱 + space-separated OCR timestamps
        val incomingTexts = listOf(
            "你已收款",
            "￥66.00",
            "已存入零钱，可直接消费",
            "查看零钱",
            "转账说明",
            "午饭钱",
            "转账时间 2026年11月27日 16:00:02",
            "收钱时间 2026年11月27日 18:14:40",
            "常见问题"
        )
        val rawIncoming = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                screenTexts = incomingTexts,
                timestampMillis = baseMillis
            ),
            customRules = customRules,
            captureSource = CaptureSource.OCR
        )
        assertNotNull(rawIncoming)
        assertEquals(TransactionType.INCOME, rawIncoming!!.type)
        assertEquals("微信转账收款", rawIncoming.merchant, "Must NOT leak 转账说明 or 午饭钱 as merchant!")
        val enrichedIncoming = WeChatPaymentEnricher.enrich(
            parsed = rawIncoming,
            screenTexts = incomingTexts,
            activeChatPeer = "孙奇远",
            timestampMillis = baseMillis,
            paymentDraftTracker = draftTracker,
            chatTracker = chatTracker,
            customRules = customRules
        )
        assertEquals("孙奇远", enrichedIncoming.merchant)
        assertEquals("家人往来", enrichedIncoming.category)
        assertEquals("微信零钱", enrichedIncoming.accountHint)

        // 2. Outgoing pending transfer with "1天内对方未收款，将退还给你" -> enriched to activeChatPeer & registered as pending
        val outgoingTexts = listOf(
            "支付成功",
            "待朋友确认收款",
            "￥100.00",
            "1天内对方未收款，将退还给你",
            "重发转账消息",
            "完成"
        )
        val rawOutgoing = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = outgoingTexts,
                timestampMillis = baseMillis
            ),
            customRules = customRules,
            captureSource = CaptureSource.OCR
        )
        assertNotNull(rawOutgoing)
        assertEquals("微信转账", rawOutgoing!!.merchant)
        val enrichedOutgoing = WeChatPaymentEnricher.enrich(
            parsed = rawOutgoing,
            screenTexts = outgoingTexts,
            activeChatPeer = "孙奇远",
            timestampMillis = baseMillis,
            paymentDraftTracker = draftTracker,
            chatTracker = chatTracker,
            customRules = customRules
        )
        assertEquals("孙奇远", enrichedOutgoing.merchant)
        assertEquals("微信零钱", enrichedOutgoing.accountHint)

        // 3. Friend-returned transfer RemittanceDetailUI with "已退回原支付方式" & space-separated 退还时间
        val refundTexts = listOf(
            "已退还",
            "￥50.00",
            "已退回原支付方式",
            "转账时间 2026年11月27日 16:00:00",
            "退还时间 2026年11月27日 18:14:30",
            "联系客服"
        )
        val rawRefund = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                screenTexts = refundTexts,
                timestampMillis = baseMillis
            ),
            customRules = customRules,
            captureSource = CaptureSource.OCR
        )
        assertNotNull(rawRefund)
        assertEquals(TransactionType.REFUND, rawRefund!!.type)
        assertEquals("微信转账退还", rawRefund.merchant)
        val enrichedRefund = WeChatPaymentEnricher.enrich(
            parsed = rawRefund,
            screenTexts = refundTexts,
            activeChatPeer = "孙奇远",
            timestampMillis = baseMillis,
            paymentDraftTracker = draftTracker,
            chatTracker = chatTracker,
            customRules = customRules
        )
        assertEquals("孙奇远", enrichedRefund.merchant)

        // 4. Historical space-separated OCR timestamp (>30 min old) MUST be rejected!
        val historicalOcr = AccessibilityScreenParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                screenTexts = listOf(
                    "你已收款",
                    "￥66.00",
                    "已存入零钱",
                    "收钱时间 2026年11月27日 15:00:00"
                ),
                timestampMillis = baseMillis
            ),
            captureSource = CaptureSource.OCR
        )
        assertNull(historicalOcr, "Historical space-separated OCR timestamp must be rejected!")

        // 5. Space-separated OCR QR payment ("收款方 瑞幸咖啡" + "支付方式 零钱") & single-node CollectMainUI receipt
        val qrPayOcr = AccessibilityScreenParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("支付成功", "收款方 瑞幸咖啡", "￥18.50", "支付方式 零钱", "完成"),
                timestampMillis = baseMillis
            ),
            captureSource = CaptureSource.OCR
        )
        assertNotNull(qrPayOcr)
        assertEquals("瑞幸咖啡", qrPayOcr!!.merchant)
        assertEquals("零钱", qrPayOcr.accountHint)

        val qrCollectTexts = listOf("二维码收款", "扫一扫向我付钱", "张三 已付款 ￥15.00")
        val rawQrCollect = AccessibilityScreenParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.collect.ui.CollectMainUI",
                screenTexts = qrCollectTexts,
                timestampMillis = baseMillis
            )
        )
        assertNotNull(rawQrCollect)
        assertEquals(TransactionType.INCOME, rawQrCollect!!.type)
        assertEquals(1500L, rawQrCollect.amountCents)
        assertEquals("张三", rawQrCollect.merchant)
        val enrichedQrCollect = WeChatPaymentEnricher.enrich(
            parsed = rawQrCollect,
            screenTexts = qrCollectTexts,
            activeChatPeer = "孙奇远",
            timestampMillis = baseMillis,
            paymentDraftTracker = draftTracker,
            chatTracker = chatTracker
        )
        assertEquals("张三", enrichedQrCollect.merchant, "QR collect must NOT be contaminated by activeChatPeer!")
    }

    @Test
    fun `OcrReadingOrderSorter and WeChatWalletDetailParser handle 28px boundary straddle, merged inline OCR rows, Unicode minus, and out-of-order tokens`() {
        // 1. Boxes straddling a 28px boundary (top=278 vs top=282): naive top/28 put "-12.50" BEFORE title!
        val boxes = listOf(
            OcrTextBox("扫二维码付款-给美宜佳", left = 40, top = 282, right = 540, bottom = 330),
            OcrTextBox("-12.50", left = 960, top = 278, right = 1140, bottom = 328),
            OcrTextBox("11月27日 18:10", left = 40, top = 342, right = 360, bottom = 380),
            OcrTextBox("余额 180.50", left = 920, top = 338, right = 1140, bottom = 378),
            OcrTextBox("二维码收款-来自孙奇远", left = 40, top = 462, right = 540, bottom = 510),
            OcrTextBox("+66.00", left = 960, top = 458, right = 1140, bottom = 508),
            OcrTextBox("11月27日 18:05", left = 40, top = 522, right = 360, bottom = 560),
            OcrTextBox("余额 193.00", left = 920, top = 518, right = 1140, bottom = 558)
        )
        val sortedLines = OcrReadingOrderSorter.sortToLines(boxes)
        assertEquals(
            listOf(
                "扫二维码付款-给美宜佳", "-12.50",
                "11月27日 18:10", "余额 180.50",
                "二维码收款-来自孙奇远", "+66.00",
                "11月27日 18:05", "余额 193.00"
            ),
            sortedLines
        )

        // 2. Inline merged OCR rows + Unicode minus "−12.50" in headerless mode
        val mergedBatch = WeChatWalletDetailParser.parse(
            event = RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf(
                    "扫二维码付款-给美宜佳 −12.50",
                    "11月27日 18:10 余额 180.50",
                    "二维码收款-来自孙奇远 +66.00",
                    "11月27日 18:05 余额 193.00"
                ),
                timestampMillis = baseMillis
            ),
            zoneId = zone,
            captureSource = CaptureSource.OCR
        )
        assertNotNull(mergedBatch)
        assertEquals(2, mergedBatch!!.transactions.size)
        assertEquals("美宜佳", mergedBatch.transactions[0].merchant)
        assertEquals(1250L, mergedBatch.transactions[0].amountCents)
        assertEquals(CaptureSource.OCR, mergedBatch.transactions[0].captureSource)
        assertEquals("孙奇远", mergedBatch.transactions[1].merchant)
        assertEquals(6600L, mergedBatch.transactions[1].amountCents)
        assertEquals(19300L, mergedBatch.transactions[1].balanceAfterCents)

        // 3. Even if tokens arrive amount-first, Row 2 must NEVER steal Row 1's title or timestamp!
        val outOfOrderBatch = WeChatWalletDetailParser.parse(
            event = RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf(
                    "-12.50", "扫二维码付款-给美宜佳", "余额 180.50", "11月27日 18:10",
                    "+66.00", "二维码收款-来自孙奇远", "余额 193.00", "11月27日 18:05"
                ),
                timestampMillis = baseMillis
            ),
            zoneId = zone,
            captureSource = CaptureSource.OCR
        )
        assertNotNull(outOfOrderBatch)
        assertEquals(2, outOfOrderBatch!!.transactions.size)
        assertEquals("美宜佳", outOfOrderBatch.transactions[0].merchant)
        assertEquals("孙奇远", outOfOrderBatch.transactions[1].merchant)
        assertTrue(outOfOrderBatch.transactions[0].occurredAtMillis != outOfOrderBatch.transactions[1].occurredAtMillis)
    }

    @Test
    fun `chat tracker, draft tracker, and layout extractor handle status variants, post-scroll red packets, exclusive group red packets, and above-amount status layout`() {
        // 1. Additional WeChat transfer status variants
        assertEquals(TransferBubbleStatus.ACCEPTED, WeChatChatTransferTracker.classifyStatus("对方已收款"))
        assertEquals(TransferBubbleStatus.ACCEPTED, WeChatChatTransferTracker.classifyStatus("已被对方收款"))
        assertEquals(TransferBubbleStatus.ACCEPTED, WeChatChatTransferTracker.classifyStatus("已被你接收"))
        assertEquals(TransferBubbleStatus.ACCEPTED, WeChatChatTransferTracker.classifyStatus("已接收"))
        assertEquals(TransferBubbleStatus.REFUNDED, WeChatChatTransferTracker.classifyStatus("已被对方退还"))

        // 2. Exclusive red packet in a group chat whose title has NO "群" or "(N)" + sent right after scrolling
        val draftTracker = WeChatPaymentDraftTracker()
        val chatTracker = WeChatChatTransferTracker(zoneId = zone)
        // User scrolled right before tapping + -> 红包 (prev.justScrolled == true)
        chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "快乐一家人",
                bubbles = emptyList(),
                timestampMillis = baseMillis,
                screenHeightPx = 2400,
                justScrolled = true,
                redPacketBubbles = emptyList()
            ),
            draftTracker
        )
        draftTracker.observeScreen(
            activityClass = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyExclusivePrepareUI",
            rawTexts = listOf("发专属红包", "发给谁", "小王", "金额", "88.00", "元", "￥88.00", "塞钱进红包"),
            activeChatPeer = "快乐一家人",
            timestampMillis = baseMillis + 1_000L
        )
        draftTracker.observeScreen(
            activityClass = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
            rawTexts = listOf("请输入支付密码", "微信红包", "￥88.00", "付款方式 微信零钱 (剩余¥500.00)"),
            activeChatPeer = "快乐一家人",
            timestampMillis = baseMillis + 2_000L
        )
        val rpMatches = chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "快乐一家人",
                bubbles = emptyList(),
                timestampMillis = baseMillis + 3_500L,
                screenHeightPx = 2400,
                justScrolled = false,
                redPacketBubbles = listOf(
                    ChatRedPacketBubble(
                        side = ChatBubbleSide.RIGHT,
                        status = RedPacketBubbleStatus.UNOPENED,
                        topPx = 1500,
                        bottomPx = 1760,
                        blessing = "生日快乐",
                        timeDividerAbove = "下午6:14"
                    )
                )
            ),
            draftTracker
        )
        assertEquals(1, rpMatches.size, "Password-confirmed exclusive red packet in unnamed group after scroll must be captured!")
        assertEquals(8800L, rpMatches[0].transaction.amountCents)
        assertEquals("微信零钱", rpMatches[0].transaction.accountHint)

        // 3. Transfer bubble where status node sits 70px ABOVE amountNode
        val nodes = listOf(
            ScreenNodeInfo("返回", 20, 100, 120, 180),
            ScreenNodeInfo("孙奇远", 180, 110, 420, 170),
            ScreenNodeInfo("聊天信息", 950, 100, 1060, 180),
            ScreenNodeInfo("孙奇远头像", 30, 880, 140, 990, isAvatar = true),
            ScreenNodeInfo("已被接收", 220, 880, 420, 930),
            ScreenNodeInfo("￥66.00", 220, 955, 460, 1015),
            ScreenNodeInfo("微信转账", 220, 1070, 400, 1110),
            ScreenNodeInfo("按住 说话", 180, 2240, 860, 2340)
        )
        val (snap, _) = WeChatScreenLayoutExtractor.extractChatRoomSnapshot(
            peerName = "孙奇远",
            nodes = nodes,
            screenWidth = 1080,
            screenHeight = 2400,
            timestampMillis = baseMillis,
            justScrolled = false
        )
        assertEquals(1, snap.bubbles.size)
        assertEquals(TransferBubbleStatus.ACCEPTED, snap.bubbles[0].status)
        assertEquals(6600L, snap.bubbles[0].amountCents)
    }

    @Test
    fun `receiving red packet on LuckyMoneyDetailUI with avatar nodes and sending red packet via OS fingerprint both capture cleanly`() {
        // 1. Real LuckyMoneyDetailUI ALWAYS contains claimant avatar contentDescriptions ("孙奇远头像", "蚊头像")!
        val claimedRedPacket = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyDetailUI",
                screenTexts = listOf(
                    "孙奇远头像",
                    "孙奇远的红包",
                    "恭喜发财，大吉大利",
                    "0.01",
                    "已存入零钱，可直接消费",
                    "已领取1/1个，共0.01元",
                    "蚊头像",
                    "蚊",
                    "18:14",
                    "0.01元"
                ),
                timestampMillis = baseMillis
            )
        )
        assertNotNull(claimedRedPacket, "LuckyMoneyDetailUI containing avatar descriptions must NOT be rejected as chat room!")
        assertEquals(1L, claimedRedPacket!!.amountCents)
        assertEquals(TransactionType.INCOME, claimedRedPacket.type)
        assertEquals("孙奇远的红包", claimedRedPacket.merchant)
        assertEquals("微信零钱", claimedRedPacket.accountHint)

        // 2. Sending red packet via OS Biometric/Fingerprint prompt (submitClicked=true, passwordSheetSeen=false)
        //    + combined contentDescription bubble ("恭喜发财，大吉大利\n微信红包")
        val draftTracker = WeChatPaymentDraftTracker()
        val chatTracker = WeChatChatTransferTracker(zoneId = zone)

        // Baseline chat was scrolled just before opening LuckyMoneyNewPrepareUI
        chatTracker.evaluate(
            ChatRoomTransferSnapshot("孙奇远", emptyList(), baseMillis, 2400, justScrolled = true),
            draftTracker
        )
        // User enters 5.20 on LuckyMoneyNewPrepareUI (amount after submit button in tree!) and clicks 塞钱进红包
        draftTracker.observeScreen(
            activityClass = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyNewPrepareUI",
            rawTexts = listOf("发红包", "金额", "塞钱进红包", "￥5.20"),
            activeChatPeer = "孙奇远",
            timestampMillis = baseMillis + 1_000L
        )
        draftTracker.markRedPacketSubmitClicked(baseMillis + 1_200L)

        // Back in chat: combined red-packet bubble node extracted via WeChatScreenLayoutExtractor
        val rpNodes = listOf(
            ScreenNodeInfo("返回", 20, 100, 120, 180),
            ScreenNodeInfo("孙奇远", 180, 110, 420, 170),
            ScreenNodeInfo("聊天信息", 950, 100, 1060, 180),
            ScreenNodeInfo("下午6:14", 420, 1400, 660, 1450),
            ScreenNodeInfo("恭喜发财，大吉大利\n微信红包", 310, 1520, 910, 1780, cardCenterX = 610),
            ScreenNodeInfo("蚊头像", 930, 1520, 1040, 1630, isAvatar = true),
            ScreenNodeInfo("按住 说话", 180, 2240, 860, 2340)
        )
        val (rpSnap, _) = WeChatScreenLayoutExtractor.extractChatRoomSnapshot(
            peerName = "孙奇远",
            nodes = rpNodes,
            screenWidth = 1080,
            screenHeight = 2400,
            timestampMillis = baseMillis + 3_000L,
            justScrolled = false
        )
        assertEquals(1, rpSnap.redPacketBubbles.size, "Combined contentDescription red packet bubble must be extracted!")
        assertEquals(ChatBubbleSide.RIGHT, rpSnap.redPacketBubbles[0].side)

        val rpEmitted = chatTracker.evaluate(rpSnap, draftTracker)
        assertEquals(1, rpEmitted.size, "Red packet sent via OS biometric prompt (submitClicked=true) must be recorded!")
        assertEquals(520L, rpEmitted[0].transaction.amountCents)
        assertEquals(TransactionType.EXPENSE, rpEmitted[0].transaction.type)
        assertEquals("孙奇远", rpEmitted[0].transaction.merchant)
        assertEquals("微信零钱", rpEmitted[0].transaction.accountHint)
    }

    @Test
    fun `sending red packet captures reliably despite RecyclerView auto-scroll, integer input, HyperOS fingerprint sheet, and prior red packet`() {
        val draftTracker = WeChatPaymentDraftTracker()
        val chatTracker = WeChatChatTransferTracker(zoneId = zone)

        // 1. Baseline chat ALREADY has an old CLAIMED red packet at the bottom (y=1520)
        chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = emptyList(),
                timestampMillis = baseMillis,
                screenHeightPx = 2400,
                redPacketBubbles = listOf(
                    ChatRedPacketBubble(
                        side = ChatBubbleSide.RIGHT,
                        status = RedPacketBubbleStatus.CLAIMED,
                        topPx = 1520,
                        bottomPx = 1780,
                        blessing = "恭喜发财，大吉大利",
                        timeDividerAbove = "下午6:10"
                    )
                )
            ),
            draftTracker
        )

        // 2. User types integer "10" with placeholder between label and value -> MUST extract ¥10.00!
        draftTracker.observeScreen(
            activityClass = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyNewPrepareUI",
            rawTexts = listOf("发红包", "金额", "填写金额", "10", "元", "塞钱进红包"),
            activeChatPeer = "孙奇远",
            timestampMillis = baseMillis + 1_000L
        )
        assertEquals(1000L, draftTracker.peekActiveRedPacketDraft(baseMillis + 1_100L)?.amountCents)

        // 3. HyperOS BiometricPrompt overlays the fingerprint button, leaving only ["微信红包", "￥10.00", "支付方式", "零钱", "使用密码"]
        draftTracker.observeScreen(
            activityClass = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
            rawTexts = listOf("微信红包", "￥10.00", "支付方式", "零钱", "使用密码"),
            activeChatPeer = "孙奇远",
            timestampMillis = baseMillis + 1_500L
        )
        assertEquals(true, draftTracker.peekActiveRedPacketDraft(baseMillis + 1_600L)?.passwordSheetSeen)

        // 4. Returning to chat triggers WeChat RecyclerView programmatic auto-scroll (justScrolled = true!)
        //    AND old red packet scrolled off top so curRightRpCount == prevRightRpCount == 1 at same topPx=1520!
        val emittedOnAutoScroll = chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = emptyList(),
                timestampMillis = baseMillis + 2_500L,
                screenHeightPx = 2400,
                justScrolled = true,
                redPacketBubbles = listOf(
                    ChatRedPacketBubble(
                        side = ChatBubbleSide.RIGHT,
                        status = RedPacketBubbleStatus.UNOPENED,
                        topPx = 1520,
                        bottomPx = 1780,
                        blessing = "恭喜发财，大吉大利",
                        timeDividerAbove = "下午6:15"
                    )
                )
            ),
            draftTracker
        )
        assertEquals(1, emittedOnAutoScroll.size, "Programmatic auto-scroll on new red packet bubble must NOT suppress Rule G!")
        assertEquals(1000L, emittedOnAutoScroll[0].transaction.amountCents)
        assertEquals(TransactionType.EXPENSE, emittedOnAutoScroll[0].transaction.type)
        assertEquals("孙奇远", emittedOnAutoScroll[0].transaction.merchant)
        assertEquals("微信零钱", emittedOnAutoScroll[0].transaction.accountHint)

        // 5. Missed LuckyMoneyPrepareUI completely -> Kinda OCR on sheet with "O" noise ("YO.01") still builds draft!
        draftTracker.reset()
        draftTracker.observeScreen(
            activityClass = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
            rawTexts = listOf("使用密码", "微信红包", "YO.01", "付款方式", "零钱"),
            activeChatPeer = "孙奇远",
            timestampMillis = baseMillis + 10_000L
        )
        val ocrDraft = draftTracker.peekActiveRedPacketDraft(baseMillis + 10_100L)
        assertNotNull(ocrDraft, "Kinda OCR sheet with '使用密码' + '微信红包' + 'YO.01' must build red-packet draft!")
        assertEquals(1L, ocrDraft!!.amountCents)
        assertEquals("微信零钱", ocrDraft.accountHint)
    }

    @Test
    fun `real-world Kinda OCR misreading currency symbol as asterisk (*0_01) parses transfer and red-packet draft`() {
        // Exact real-phone OCR log captured on 2026-11-28 01:43:35:
        // "待孙奇远确认收款 | *0.01 | 完成" (top "支付成功" clipped & "￥" OCR'd as "*")
        val transferTx = engine.parseAccessibility(
            event = RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                screenTexts = listOf("待孙奇远确认收款", "*0.01", "完成"),
                timestampMillis = baseMillis
            ),
            captureSource = CaptureSource.OCR
        )
        assertNotNull(transferTx, "OCR '*0.01' on '待孙奇远确认收款 | *0.01 | 完成' must parse cleanly!")
        assertEquals(1L, transferTx!!.amountCents)
        assertEquals(TransactionType.EXPENSE, transferTx.type)
        assertEquals("孙奇远", transferTx.merchant)
        assertEquals(CaptureSource.OCR, transferTx.captureSource)

        // Same ML Kit "*" misread on Kinda red-packet confirmation sheet ("微信红包 | *0.01 | 零钱 | 使用密码")
        val draftTracker = WeChatPaymentDraftTracker()
        draftTracker.observeScreen(
            activityClass = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
            rawTexts = listOf("微信红包", "*0.01", "付款方式", "零钱", "使用密码"),
            activeChatPeer = "孙奇远",
            timestampMillis = baseMillis + 500L
        )
        val rpDraft = draftTracker.peekActiveRedPacketDraft(baseMillis + 600L)
        assertNotNull(rpDraft, "Kinda OCR sheet with '*0.01' must cache red-packet draft!")
        assertEquals(1L, rpDraft!!.amountCents)
        assertEquals("微信零钱", rpDraft.accountHint)
    }

    @Test
    fun `first-tap RemittanceDetailUI refund with 已退还给你 or 已退还至零钱 captures immediately, Rule F4 captures in chat without tap, and revisiting detail never duplicates expense`() {
        // 1. First-tap RemittanceDetailUI with "已退还给你" + "已退还至零钱" (WITHOUT tapping 账单详情!)
        val firstTapRefund1 = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                screenTexts = listOf("已退还", "*0.01", "已退还给你，资金已退还至零钱", "转账时间", "2026年11月27日 18:14:00", "退还时间", "2026年11月27日 18:14:20", "查看详情"),
                timestampMillis = baseMillis
            ),
            captureSource = CaptureSource.OCR
        )
        assertNotNull(firstTapRefund1, "First-tap RemittanceDetailUI saying '已退还给你' must NOT be blocked as user-return!")
        assertEquals(TransactionType.REFUND, firstTapRefund1!!.type)
        assertEquals(1L, firstTapRefund1.amountCents)

        // 2. User returning someone else's transfer ("已退还给对方") MUST still be blocked!
        val userReturnBlocked = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                screenTexts = listOf("已退还", "￥50.00", "已退还给对方", "退还时间", "2026年11月27日 18:14:20"),
                timestampMillis = baseMillis
            )
        )
        assertNull(userReturnBlocked, "'已退还给对方' must still be ignored!")

        // 3. Revisiting your own pending transfer on RemittanceDetailUI ("待孙奇远确认收款 | 重发转账消息") MUST NOT emit duplicate EXPENSE!
        val pendingRevisit = engine.parseAccessibility(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
                screenTexts = listOf("待孙奇远确认收款", "￥0.01", "1天内对方未收款，将退还给你", "重发转账消息"),
                timestampMillis = baseMillis + 60_000L
            )
        )
        assertNull(pendingRevisit, "Viewing pending transfer on RemittanceDetailUI must NOT duplicate outgoing EXPENSE!")

        // 4. Rule F4: User sent ¥0.01 (recorded via UIPageFragmentActivity), left chat, came back later with NO notification ->
        //    opening chat room with bottom refunded bubble immediately emits REFUND without even tapping the bubble!
        val chatTracker = WeChatChatTransferTracker(zoneId = zone)
        chatTracker.markExternalOutgoingTransferRecorded("孙奇远", 1L, baseMillis, isPending = true)
        val f4Matches = chatTracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.REFUNDED, 1L, 1200, 1440, "下午6:15", "蚊", rawStatusText = "已被退还"),
                    ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.REFUNDED, 1L, 1500, 1740, "下午6:15", "孙奇远", rawStatusText = "已退还")
                ),
                timestampMillis = baseMillis + 120_000L,
                screenHeightPx = 2400
            )
        )
        assertEquals(1, f4Matches.size, "Rule F4 must immediately emit REFUND when opening chat room for a known outgoing transfer!")
        assertEquals(TransactionType.REFUND, f4Matches[0].transaction.type)
        assertEquals(1L, f4Matches[0].transaction.amountCents)
        assertEquals("孙奇远", f4Matches[0].transaction.merchant)

        // 5. Visiting RemittanceDetailUI "孙奇远已收款" after sending is suppressed by consumeExternalOutgoingTransferIfAlreadyRecorded!
        chatTracker.markExternalOutgoingTransferRecorded("孙奇远", 8800L, baseMillis + 200_000L, isPending = true)
        assertTrue(
            chatTracker.consumeExternalOutgoingTransferIfAlreadyRecorded("孙奇远", 8800L, baseMillis + 260_000L),
            "Re-opening RemittanceDetailUI for an already-recorded outgoing transfer must suppress duplicate EXPENSE!"
        )
    }

    @Test
    fun `re-opening RemittanceDetailUI after deleting bill captures outgoing accepted, pending, incoming, and stale transfers without self-sabotage`() {
        val chatTracker = WeChatChatTransferTracker(zoneId = zone)
        val draftTracker = WeChatPaymentDraftTracker()
        val deletedTracker = DeletedTransactionReentryTracker()

        // 1. Self-sabotage regression: enriching RemittanceDetailUI with recordToChatTracker = false
        //    must NOT write into chatTracker before suppression check!
        val acceptedEvent = RawAccessibilityEvent(
            packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
            className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
            screenTexts = listOf(
                "孙奇远 (*远) 已收款",
                "¥25.00",
                "转账时间",
                "2026年11月27日 18:14:00",
                "收款时间",
                "2026年11月27日 18:14:20"
            ),
            timestampMillis = baseMillis
        )
        val parsedAccepted = engine.parseAccessibility(acceptedEvent)
        assertNotNull(parsedAccepted, "Nickname with space & masked real name must parse cleanly!")
        assertEquals("孙奇远", parsedAccepted!!.merchant)
        assertEquals(2500L, parsedAccepted.amountCents)
        assertEquals(TransactionType.EXPENSE, parsedAccepted.type)

        val enrichedAccepted = WeChatPaymentEnricher.enrich(
            parsed = parsedAccepted,
            screenTexts = acceptedEvent.screenTexts,
            activeChatPeer = "孙奇远",
            timestampMillis = baseMillis,
            paymentDraftTracker = draftTracker,
            chatTracker = chatTracker,
            recordToChatTracker = false
        )
        assertFalse(
            chatTracker.consumeExternalOutgoingTransferIfAlreadyRecorded(
                peer = enrichedAccepted.merchant,
                amountCents = enrichedAccepted.amountCents,
                timestampMillis = baseMillis
            ),
            "Enriching with recordToChatTracker=false must NEVER self-suppress the very transfer it just parsed!"
        )

        // 2. After recording and then DELETING the bill, forgetDeletedTransaction clears tracker &
        //    DeletedTransactionReentryTracker persists across restart and allows re-recording even > 24h old!
        WeChatPaymentEnricher.recordOutgoingTransferIfNeeded(enrichedAccepted, acceptedEvent.screenTexts, chatTracker)
        chatTracker.forgetDeletedTransaction("孙奇远", 2500L, TransactionType.EXPENSE)
        deletedTracker.recordDeleted(
            amountCents = 2500L,
            type = TransactionType.EXPENSE,
            merchant = "孙奇远",
            occurredAtMillis = enrichedAccepted.occurredAtMillis,
            deletedAtMillis = baseMillis + 60_000L
        )
        val restoredTracker = DeletedTransactionReentryTracker()
        restoredTracker.restore(deletedTracker.serialize(baseMillis + 60_000L), baseMillis + 120_000L)

        // Even 24 hours later, allowHistoricalReentry parses the deleted transfer and matches restoredTracker!
        val staleEvent = acceptedEvent.copy(timestampMillis = baseMillis + 24 * 60 * 60 * 1000L)
        assertNull(engine.parseAccessibility(staleEvent, allowHistoricalReentry = false))
        val reentryParsed = engine.parseAccessibility(staleEvent, allowHistoricalReentry = true)
        assertNotNull(reentryParsed)
        assertTrue(restoredTracker.matches(reentryParsed!!, baseMillis + 24 * 60 * 60 * 1000L))
        assertFalse(
            chatTracker.consumeExternalOutgoingTransferIfAlreadyRecorded("孙奇远", 2500L, baseMillis + 120_000L),
            "forgetDeletedTransaction must clear in-memory suppression immediately!"
        )

        // 3. Pending outgoing transfer on RemittanceDetailUI parses when allowHistoricalReentry = true (deleted/missing bill)
        val pendingEvent = RawAccessibilityEvent(
            packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
            className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
            screenTexts = listOf(
                "待孙奇远确认收款",
                "￥18.80",
                "1天内对方未收款，将退还给你",
                "重发转账消息",
                "转账时间",
                "2026年11月27日 18:10:00"
            ),
            timestampMillis = baseMillis
        )
        assertNull(engine.parseAccessibility(pendingEvent, allowHistoricalReentry = false))
        val pendingReentry = engine.parseAccessibility(pendingEvent, allowHistoricalReentry = true)
        assertNotNull(pendingReentry)
        assertEquals(1880L, pendingReentry!!.amountCents)
        assertEquals(TransactionType.EXPENSE, pendingReentry.type)
        assertEquals("孙奇远", pendingReentry.merchant)

        // 4. WeChat 8.0.5x+ incoming RemittanceDetailUI with bare "已收款" + "查看零钱" (no "已存入零钱") parses as INCOME!
        val incomingEvent = RawAccessibilityEvent(
            packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
            className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
            screenTexts = listOf(
                "已收款",
                "￥66.00",
                "查看零钱",
                "转账时间",
                "2026年11月27日 18:10:00",
                "收款时间",
                "2026年11月27日 18:11:00"
            ),
            timestampMillis = baseMillis
        )
        val parsedIncoming = engine.parseAccessibility(incomingEvent)
        assertNotNull(parsedIncoming, "Incoming RemittanceDetailUI with 已收款 + 查看零钱 must parse as INCOME!")
        assertEquals(6600L, parsedIncoming!!.amountCents)
        assertEquals(TransactionType.INCOME, parsedIncoming.type)
    }

    @Test
    fun `real-world RemittanceDetailUI OCR refund fixes garbled timestamp, corrects OCR peer typo, rejects half-swipe composite frames, and fuzzy-dedups`() {
        val transferMillis = LocalDateTime.of(2026, 11, 28, 15, 52, 14)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        val refundMillis = LocalDateTime.of(2026, 11, 28, 15, 52, 26)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        val capturedMillis = LocalDateTime.of(2026, 11, 28, 15, 52, 57)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        val swipeBackMillis = LocalDateTime.of(2026, 11, 28, 15, 53, 21)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()

        // 1. Verbatim real-world 15:52:57 OCR log ("机槭张奕塘己退还", "退軟时间")
        val realRefundTokens = listOf(
            "●.",
            "机槭张奕塘己退还",
            "0.01",
            "已退款到零钱 详情",
            "转账时间",
            "2026年11月28日 15:52:14",
            "退軟时间",
            "2026年11月28日 15:52:26"
        )
        val refundEvent = RawAccessibilityEvent(
            packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
            className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
            screenTexts = realRefundTokens,
            timestampMillis = capturedMillis
        )
        val parsedRefund = engine.parseAccessibility(refundEvent, captureSource = CaptureSource.OCR)
        assertNotNull(parsedRefund, "Valid RemittanceDetailUI OCR refund must parse!")
        assertEquals(TransactionType.REFUND, parsedRefund!!.type)
        assertEquals(1L, parsedRefund.amountCents)
        assertEquals(
            refundMillis,
            parsedRefund.occurredAtMillis,
            "Must normalize 退軟时间 -> 退款时间 and extract exact refund timestamp 15:52:26 (not transfer time 15:52:14)!"
        )
        assertTrue(parsedRefund.occurredAtMillis != transferMillis)

        // Even if OCR severely garbles the refund label ("退X时问"), bottom-most full timestamp 15:52:26 still wins over 转账时间!
        val garbledLabelEvent = refundEvent.copy(
            screenTexts = realRefundTokens.map { if (it == "退軟时间") "退X时问" else it }
        )
        val parsedGarbled = engine.parseAccessibility(garbledLabelEvent, captureSource = CaptureSource.OCR)
        assertNotNull(parsedGarbled)
        assertEquals(refundMillis, parsedGarbled!!.occurredAtMillis)

        // Enricher auto-corrects 1-char OCR typo "机槭张奕塘" -> exact native Accessibility peer "机械张奕塘"
        val draftTracker = WeChatPaymentDraftTracker()
        val chatTracker = WeChatChatTransferTracker()
        val enrichedRefund = WeChatPaymentEnricher.enrich(
            parsed = parsedRefund,
            screenTexts = realRefundTokens,
            activeChatPeer = "机械张奕塘",
            timestampMillis = capturedMillis,
            paymentDraftTracker = draftTracker,
            chatTracker = chatTracker,
            recordToChatTracker = false
        )
        assertEquals("机械张奕塘", enrichedRefund.merchant)

        // Unrelated merchant ("瑞幸咖啡") must NOT be overwritten by activeChatPeer ("机械张奕塘")!
        val coffeePay = parsedRefund.copy(
            type = TransactionType.EXPENSE,
            amountCents = 1850L,
            merchant = "瑞幸咖啡",
            captureSource = CaptureSource.OCR
        )
        val enrichedCoffee = WeChatPaymentEnricher.enrich(
            parsed = coffeePay,
            screenTexts = listOf("支付成功", "瑞幸咖啡", "￥18.50", "完成"),
            activeChatPeer = "机械张奕塘",
            timestampMillis = capturedMillis,
            paymentDraftTracker = draftTracker,
            chatTracker = chatTracker,
            recordToChatTracker = false
        )
        assertEquals("瑞幸咖啡", enrichedCoffee.merchant)

        // 2. Verbatim real-world 15:53:21 mid-swipe-back half-screen composite frame MUST be rejected!
        val halfSwipeEvent = RawAccessibilityEvent(
            packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
            className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
            screenTexts = listOf(
                "609",
                "机械张交塘",
                "●•.",
                "2点半来实验室",
                "我到哪里稍微复习一下",
                "机械张奕塘 己退还",
                "或者我在宿舍复习ー下",
                "¥0.01",
                "OK",
                "已退款到零钱 详情",
                "下午2:29",
                "转账时间"
            ),
            timestampMillis = swipeBackMillis
        )
        assertNull(
            engine.parseAccessibility(halfSwipeEvent, captureSource = CaptureSource.OCR, allowHistoricalReentry = false),
            "Mid-swipe-back composite frame leaking chat time divider '下午2:29' must be rejected!"
        )
        assertNull(
            engine.parseAccessibility(halfSwipeEvent, captureSource = CaptureSource.OCR, allowHistoricalReentry = true),
            "Mid-swipe-back composite frame must stay rejected even with allowHistoricalReentry = true!"
        )

        // 3. Clipped RemittanceDetailUI OCR frame without chat divider AND without full YYYY年MM月DD日 timestamp MUST be rejected!
        val clippedNoTimestampEvent = RawAccessibilityEvent(
            packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
            className = "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
            screenTexts = listOf("机械张奕塘 己退还", "¥0.01", "已退款到零钱 详情", "转账时间"),
            timestampMillis = swipeBackMillis
        )
        assertNull(
            engine.parseAccessibility(clippedNoTimestampEvent, captureSource = CaptureSource.OCR, allowHistoricalReentry = false),
            "Clipped RemittanceDetailUI OCR frame missing full timestamp must be rejected!"
        )

        // 4. OCR fuzzy deduplication: "机槭张奕塘" vs "机械张奕塘" within 6s deduplicates instead of double-inserting!
        val existingSnapshot = ExistingRecordSnapshot(
            id = 101L,
            amountCents = 1L,
            type = TransactionType.REFUND,
            platform = PaymentPlatform.WECHAT,
            merchant = "机槭张奕塘",
            accountHint = "微信零钱",
            tradeNo = null,
            cardTail = null,
            balanceAfterCents = null,
            occurredAtMillis = refundMillis,
            sources = setOf(CaptureSource.OCR)
        )
        val fuzzyCandidate = enrichedRefund.copy(occurredAtMillis = refundMillis + 2_000L)
        val dedupDecision = TransactionDeduplicator.evaluate(fuzzyCandidate, listOf(existingSnapshot))
        assertTrue(
            dedupDecision is DeduplicationDecision.IgnoreDuplicate || dedupDecision is DeduplicationDecision.MergeWithExisting,
            "1-char OCR typo ('机槭张奕塘' vs '机械张奕塘') within 6s must deduplicate, got $dedupDecision"
        )

        // Unrelated merchants within 6s must still insert as distinct transactions
        val distinctCandidate = fuzzyCandidate.copy(merchant = "瑞幸咖啡")
        val distinctDecision = TransactionDeduplicator.evaluate(distinctCandidate, listOf(existingSnapshot))
        assertTrue(distinctDecision is DeduplicationDecision.InsertNew)
    }

    @Test
    fun `real-world UIPageFragmentActivity swipe-back composite OCR frame with chat bleed and contradictory income+refund is rejected`() {
        val capturedMillis = LocalDateTime.of(2026, 11, 28, 17, 17, 13)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()

        // Verbatim real-device PP-OCRv4 log at 17:17:13: UIPageFragmentActivity mid-swipe-back
        // leaking underlying chat ("下午2:29", "通话时", "长00:24", "已退还") into ¥12.00 income detail!
        val swipeBackCompositeOnUiPage = RawAccessibilityEvent(
            packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
            className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
            screenTexts = listOf(
                "609",
                "机械张奕塘",
                "下午2:29",
                "通话时",
                "长00:24",
                "你已收款，资金已存入零钱",
                "¥12.00",
                "转账",
                "零钱余额",
                "￥0.01",
                "转账时间",
                "已退还2026年11月28日16:00:13"
            ),
            timestampMillis = capturedMillis
        )
        assertNull(
            engine.parseAccessibility(swipeBackCompositeOnUiPage, captureSource = CaptureSource.OCR, allowHistoricalReentry = false),
            "UIPageFragmentActivity swipe-back frame leaking chat time divider/call duration must be rejected!"
        )
        assertNull(
            engine.parseAccessibility(swipeBackCompositeOnUiPage, captureSource = CaptureSource.OCR, allowHistoricalReentry = true),
            "UIPageFragmentActivity swipe-back frame must stay rejected even with allowHistoricalReentry = true!"
        )

        // Even WITHOUT "下午2:29" or "通话时", contradictory "你已收款，资金已存入零钱" + "已退还" in one OCR frame must be rejected!
        val contradictoryIncomeRefund = swipeBackCompositeOnUiPage.copy(
            screenTexts = listOf(
                "你已收款，资金已存入零钱",
                "¥12.00",
                "零钱余额",
                "转账时间",
                "已退还2026年11月28日16:00:13"
            )
        )
        assertNull(
            engine.parseAccessibility(contradictoryIncomeRefund, captureSource = CaptureSource.OCR, allowHistoricalReentry = true),
            "Contradictory INCOME ('你已收款，资金已存入零钱') + REFUND ('已退还') OCR composite frame must be rejected!"
        )

        // Meanwhile, a clean normal UIPageFragmentActivity payment success screen STILL parses accurately!
        val cleanKindaPaySuccess = RawAccessibilityEvent(
            packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
            className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
            screenTexts = listOf("支付成功", "瑞幸咖啡", "¥18.50", "完成"),
            timestampMillis = capturedMillis
        )
        val parsedClean = engine.parseAccessibility(cleanKindaPaySuccess, captureSource = CaptureSource.OCR)
        assertNotNull(parsedClean)
        assertEquals(TransactionType.EXPENSE, parsedClean!!.type)
        assertEquals(1850L, parsedClean.amountCents)
        assertEquals("瑞幸咖啡", parsedClean.merchant)
    }
}
