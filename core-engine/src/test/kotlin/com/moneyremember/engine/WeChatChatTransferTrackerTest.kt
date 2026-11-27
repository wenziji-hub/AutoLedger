package com.moneyremember.engine

import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.AccessibilityScreenParser
import com.moneyremember.engine.parser.ChatBubbleSide
import com.moneyremember.engine.parser.ChatRoomTransferSnapshot
import com.moneyremember.engine.parser.ChatTransferBubble
import com.moneyremember.engine.parser.TransferBubbleStatus
import com.moneyremember.engine.parser.WeChatBalanceParser
import com.moneyremember.engine.parser.WeChatChatTransferTracker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WeChatChatTransferTrackerTest {

    private val baseTime = 1_795_774_400_000L

    @Test
    fun `opening chat room with historical transfer bubbles emits zero false positives`() {
        val tracker = WeChatChatTransferTracker()
        val snapshot = ChatRoomTransferSnapshot(
            peerName = "孙奇远",
            bubbles = listOf(
                ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.RECEIPT, 1L, 400, 620, "下午5:36", "蚊"),
                ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.ACCEPTED, 1L, 700, 920, "下午5:44", "蚊"),
                ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.RECEIPT, 1L, 1000, 1220, "下午5:44", "孙奇远")
            ),
            timestampMillis = baseTime,
            screenHeightPx = 2400
        )

        val first = tracker.evaluate(snapshot)
        assertTrue(first.isEmpty(), "First enter into chat room must record baseline only and emit nothing")

        val repeat = tracker.evaluate(snapshot.copy(timestampMillis = baseTime + 2_000L))
        assertTrue(repeat.isEmpty(), "Staying in chat without state change must emit nothing")
    }

    @Test
    fun `scrolling chat history emits zero false positives`() {
        val tracker = WeChatChatTransferTracker()
        tracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.RECEIPT, 100L, 1200, 1450, "下午5:00", "孙奇远")
                ),
                timestampMillis = baseTime,
                screenHeightPx = 2400
            )
        )

        val whileScrolling = tracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.RECEIPT, 500L, 400, 650, "下午4:00", "孙奇远"),
                    ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.RECEIPT, 100L, 1500, 1750, "下午5:00", "孙奇远")
                ),
                timestampMillis = baseTime + 600L,
                screenHeightPx = 2400,
                justScrolled = true
            )
        )
        assertTrue(whileScrolling.isEmpty())
    }

    @Test
    fun `accepting incoming friend transfer transitions LEFT PENDING to INCOME accurately`() {
        val tracker = WeChatChatTransferTracker()

        // 1. User sees orange "请收款" bubble sent by 孙奇远 on LEFT
        val baseline = tracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.PENDING, 1L, 1200, 1450, "下午6:14", "孙奇远")
                ),
                timestampMillis = baseTime,
                screenHeightPx = 2400
            )
        )
        assertTrue(baseline.isEmpty())

        // 2. User taps into RemittanceDetailUI, taps 收款, and returns to ChattingMainUI
        tracker.markRemittancePageVisited(baseTime + 1_500L, clickedInside = true)

        val afterAccept = tracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.ACCEPTED, 1L, 900, 1150, "下午6:14", "孙奇远"),
                    ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.RECEIPT, 1L, 1220, 1470, "下午6:14", "蚊")
                ),
                timestampMillis = baseTime + 3_500L,
                screenHeightPx = 2400
            )
        )

        assertEquals(1, afterAccept.size)
        assertEquals(1L, afterAccept[0].transaction.amountCents)
        assertEquals(TransactionType.INCOME, afterAccept[0].transaction.type)
        assertEquals("孙奇远", afterAccept[0].transaction.merchant)
        assertEquals("微信零钱", afterAccept[0].transaction.accountHint)
    }

    @Test
    fun `friend accepting YOUR outgoing transfer while in chat transitions RIGHT PENDING to EXPENSE`() {
        val tracker = WeChatChatTransferTracker()

        // 1. User sent ¥0.01 on RIGHT (status = PENDING)
        assertTrue(
            tracker.evaluate(
                ChatRoomTransferSnapshot(
                    peerName = "孙奇远",
                    bubbles = listOf(
                        ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.PENDING, 1L, 1200, 1450, "下午6:14", "蚊")
                    ),
                    timestampMillis = baseTime,
                    screenHeightPx = 2400
                )
            ).isEmpty()
        )

        // 2. Friend taps 收款 -> RIGHT flips to ACCEPTED + LEFT gets RECEIPT
        val afterFriendAccepted = tracker.evaluate(
            ChatRoomTransferSnapshot(
                peerName = "孙奇远",
                bubbles = listOf(
                    ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.ACCEPTED, 1L, 900, 1150, "下午6:14", "蚊"),
                    ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.RECEIPT, 1L, 1220, 1470, "下午6:14", "孙奇远")
                ),
                timestampMillis = baseTime + 4_000L,
                screenHeightPx = 2400
            )
        )

        assertEquals(1, afterFriendAccepted.size)
        assertEquals(1L, afterFriendAccepted[0].transaction.amountCents)
        assertEquals(TransactionType.EXPENSE, afterFriendAccepted[0].transaction.type)
        assertEquals("孙奇远", afterFriendAccepted[0].transaction.merchant)
    }

    @Test
    fun `notification armed EXPENSE captures friend acceptance once upon entering chat`() {
        val tracker = WeChatChatTransferTracker()

        // 1. WeChat sends "[转账] 已被接收" notification (no amount in notification!)
        val armed = tracker.armFromNotification("孙奇远", "孙奇远: [转账] 已被接收", baseTime)
        assertNotNull(armed)
        assertEquals("孙奇远", armed!!.first)
        assertEquals(TransactionType.EXPENSE, armed.second)

        // 2. User opens 孙奇远's chat room 3 seconds later -> bottom bubble is LEFT RECEIPT ¥0.01
        val chatSnapshot = ChatRoomTransferSnapshot(
            peerName = "孙奇远",
            bubbles = listOf(
                ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.RECEIPT, 500L, 400, 620, "昨天 18:00", "蚊"),
                ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.ACCEPTED, 1L, 900, 1120, "下午6:14", "蚊"),
                ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.RECEIPT, 1L, 1200, 1420, "下午6:14", "孙奇远")
            ),
            timestampMillis = baseTime + 3_000L,
            screenHeightPx = 2400
        )

        val matched = tracker.evaluate(chatSnapshot)
        assertEquals(1, matched.size)
        assertEquals(1L, matched[0].transaction.amountCents)
        assertEquals(TransactionType.EXPENSE, matched[0].transaction.type)
        assertEquals("孙奇远", matched[0].transaction.merchant)

        // 3. Subsequent refreshes in same chat do NOT re-emit!
        val second = tracker.evaluate(chatSnapshot.copy(timestampMillis = baseTime + 5_000L))
        assertTrue(second.isEmpty())
    }

    @Test
    fun `tapping an old completed transfer to view details and returning does not re-record`() {
        val tracker = WeChatChatTransferTracker()
        val oldSnapshot = ChatRoomTransferSnapshot(
            peerName = "孙奇远",
            bubbles = listOf(
                ChatTransferBubble(ChatBubbleSide.RIGHT, TransferBubbleStatus.RECEIPT, 2000L, 1100, 1340, "下午3:00", "蚊")
            ),
            timestampMillis = baseTime,
            screenHeightPx = 2400
        )
        assertTrue(tracker.evaluate(oldSnapshot).isEmpty())

        // User taps the old bubble to view RemittanceDetailUI and backs out
        tracker.markRemittancePageVisited(baseTime + 2_000L, clickedInside = false)
        val afterBack = tracker.evaluate(oldSnapshot.copy(timestampMillis = baseTime + 4_000L))
        assertTrue(afterBack.isEmpty(), "Viewing an already-completed transfer must never create a duplicate record")
    }

    @Test
    fun `historical date divider prevents armed trigger from mis-firing on yesterday transfer`() {
        val tracker = WeChatChatTransferTracker()
        tracker.armFromNotification("孙奇远", "[转账] 已被接收", baseTime)

        val yesterdayOnly = ChatRoomTransferSnapshot(
            peerName = "孙奇远",
            bubbles = listOf(
                ChatTransferBubble(ChatBubbleSide.LEFT, TransferBubbleStatus.RECEIPT, 8800L, 1200, 1440, "昨天 20:15", "孙奇远")
            ),
            timestampMillis = baseTime + 2_000L,
            screenHeightPx = 2400
        )
        assertTrue(tracker.evaluate(yesterdayOnly).isEmpty())
    }

    @Test
    fun `wechat wallet and alipay balance pages sync live account balances accurately including zero`() {
        val walletDetail = WeChatBalanceParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                screenTexts = listOf("我的零钱", "¥", "128.56", "充值", "提现"),
                timestampMillis = baseTime
            )
        )
        assertEquals(1, walletDetail.size)
        assertEquals("微信零钱", walletDetail[0].accountName)
        assertEquals(12856L, walletDetail[0].balanceCents)

        val zeroWallet = WeChatBalanceParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                screenTexts = listOf("我的零钱", "¥0.00", "充值", "提现"),
                timestampMillis = baseTime
            )
        )
        assertEquals(1, zeroWallet.size)
        assertEquals(0L, zeroWallet[0].balanceCents)

        val walletOverview = WeChatBalanceParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                screenTexts = listOf("钱包", "零钱", "¥88.12", "零钱通", "¥1,200.00", "银行卡", "亲属卡"),
                timestampMillis = baseTime
            )
        )
        assertEquals(2, walletOverview.size)
        assertEquals("微信零钱", walletOverview[0].accountName)
        assertEquals(8812L, walletOverview[0].balanceCents)
        assertEquals("微信零钱通", walletOverview[1].accountName)
        assertEquals(120000L, walletOverview[1].balanceCents)

        val alipayBalance = WeChatBalanceParser.parse(
            RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_ALIPAY,
                screenTexts = listOf("余额", "¥350.20", "充值", "提现"),
                timestampMillis = baseTime
            )
        )
        assertEquals(1, alipayBalance.size)
        assertEquals("支付宝余额", alipayBalance[0].accountName)
        assertEquals(PaymentPlatform.ALIPAY, alipayBalance[0].platform)
        assertEquals(35020L, alipayBalance[0].balanceCents)
    }
}
