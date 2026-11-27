package com.moneyremember.engine.parser

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.TransactionType
import kotlin.math.abs

enum class ChatBubbleSide {
    LEFT,   // Message sent by peer (avatar on left)
    RIGHT   // Message sent by self (avatar on right)
}

enum class TransferBubbleStatus {
    PENDING,              // "请收款" / "你发起了一笔转账" / "待对方收款"
    ACCEPTED,             // "已被接收" / "已被收款" / "已被领取"
    RECEIPT,              // "已收款" / "已收钱"
    REFUNDED_OR_EXPIRED   // "已退还" / "已被退还" / "已过期"
}

data class ChatTransferBubble(
    val side: ChatBubbleSide,
    val status: TransferBubbleStatus,
    val amountCents: Long,
    val topPx: Int,
    val bottomPx: Int,
    val timeDividerAbove: String? = null,
    val avatarName: String? = null
) {
    /**
     * Deterministic WeChat 1-on-1 transfer bubble direction semantics:
     * - LEFT + ACCEPTED ("已被接收" on peer's sent transfer)  => YOU received => INCOME
     * - RIGHT + RECEIPT ("已收款" receipt sent by YOU)         => YOU received => INCOME
     * - RIGHT + ACCEPTED ("已被接收" on YOUR sent transfer)    => Peer received => EXPENSE
     * - LEFT + RECEIPT ("已收款" receipt sent by PEER)         => Peer received => EXPENSE
     */
    fun resolvedCompletedType(): TransactionType? = when (status) {
        TransferBubbleStatus.ACCEPTED -> if (side == ChatBubbleSide.LEFT) TransactionType.INCOME else TransactionType.EXPENSE
        TransferBubbleStatus.RECEIPT -> if (side == ChatBubbleSide.RIGHT) TransactionType.INCOME else TransactionType.EXPENSE
        TransferBubbleStatus.PENDING, TransferBubbleStatus.REFUNDED_OR_EXPIRED -> null
    }

    fun resolvedPendingType(): TransactionType? = when (status) {
        TransferBubbleStatus.PENDING -> if (side == ChatBubbleSide.LEFT) TransactionType.INCOME else TransactionType.EXPENSE
        else -> null
    }
}

data class ChatRoomTransferSnapshot(
    val peerName: String,
    val bubbles: List<ChatTransferBubble>,
    val timestampMillis: Long,
    val screenHeightPx: Int,
    val justScrolled: Boolean = false
)

data class ChatTransferMatch(
    val transaction: ParsedTransaction,
    val reason: String
)

private data class PendingNotifTrigger(
    val peerName: String,
    val expectedType: TransactionType,
    val armedAtMillis: Long
)

/**
 * Pure-Accessibility (ZERO OCR) real-time state machine for WeChat 1-on-1 chat transfer bubbles (`ChattingMainUI`).
 *
 * Why this achieves high accuracy with zero false positives on old chat history:
 * 1. Each bubble is extracted geometrically with its exact screen side (LEFT vs RIGHT) and status.
 * 2. Opening a chat room or scrolling old history ONLY records a baseline snapshot and emits NOTHING.
 * 3. A transaction is emitted ONLY when:
 *    (A) A visible PENDING transfer bubble transitions to COMPLETED in real time (either you tapped 收款
 *        or your friend accepted your transfer), OR
 *    (B) A recent WeChat notification ("[转账] 已被接收" / "[转账] 请你确认收钱") armed a trigger for this peer
 *        and the bottom-most non-historical completed bubble matches it, OR
 *    (C) A brand-new RECEIPT bubble ("已收款") is appended at the bottom of an active chat without scrolling
 *        (e.g. friend accepted an earlier transfer whose PENDING bubble had scrolled off-screen, or you just
 *        returned from RemittanceDetailUI after tapping 收款).
 */
class WeChatChatTransferTracker {

    private val lastSnapshotByPeer = LinkedHashMap<String, ChatRoomTransferSnapshot>()
    private val pendingNotifTriggers = mutableListOf<PendingNotifTrigger>()
    private val recentEmittedAtByKey = LinkedHashMap<String, Long>()

    private var lastRemittanceVisitMillis: Long = 0L
    private var lastRemittanceClickMillis: Long = 0L

    @Synchronized
    fun armFromNotification(title: String, content: String, timestampMillis: Long): Pair<String, TransactionType>? {
        val combined = "$title $content".replace(Regex("""^\[\d+条]\s*"""), "").trim()
        if (!combined.contains("转账")) return null

        val expectedType = when {
            combined.contains("已被接收") ||
                combined.contains("已被收款") ||
                combined.contains("已收款") ||
                combined.contains("已收钱") -> TransactionType.EXPENSE
            combined.contains("请你确认收钱") ||
                combined.contains("请收款") ||
                combined.contains("向你转账") ||
                combined.contains("待你收款") -> TransactionType.INCOME
            else -> return null
        }

        val peer = extractPeerFromNotification(title, content)
        pruneExpired(timestampMillis)

        // Avoid stacking duplicate triggers for the exact same notification resend within 5s
        val alreadyArmedRecently = pendingNotifTriggers.any {
            it.peerName == peer && it.expectedType == expectedType && abs(timestampMillis - it.armedAtMillis) < 5_000L
        }
        if (!alreadyArmedRecently) {
            pendingNotifTriggers.add(PendingNotifTrigger(peer, expectedType, timestampMillis))
        }
        return Pair(peer, expectedType)
    }

    @Synchronized
    fun markRemittancePageVisited(timestampMillis: Long, clickedInside: Boolean = false) {
        lastRemittanceVisitMillis = timestampMillis
        if (clickedInside) {
            lastRemittanceClickMillis = timestampMillis
        }
    }

    @Synchronized
    fun evaluate(snapshot: ChatRoomTransferSnapshot): List<ChatTransferMatch> {
        val now = snapshot.timestampMillis
        pruneExpired(now)

        val resolvedPeer = snapshot.peerName.trim().ifBlank { inferPeerFromBubbles(snapshot.bubbles) }
        val peerKey = resolvedPeer.ifBlank { UNKNOWN_PEER }
        val prev = lastSnapshotByPeer[peerKey]?.takeIf { now - it.timestampMillis <= SNAPSHOT_STALE_MS }

        val emitted = mutableListOf<ChatTransferMatch>()
        val sortedBubbles = snapshot.bubbles.sortedBy { it.topPx }
        val normalizedSnapshot = snapshot.copy(peerName = resolvedPeer, bubbles = sortedBubbles)

        // Rule A (Gold Standard): Real-time PENDING -> COMPLETED transition in the same chat!
        if (prev != null && sortedBubbles.isNotEmpty()) {
            val prevPendingCounts = countPendingByKey(prev.bubbles)
            val curPendingCounts = countPendingByKey(sortedBubbles)
            val prevCompletedCounts = countCompletedByKey(prev.bubbles)
            val curCompletedCounts = countCompletedByKey(sortedBubbles)

            for ((key, prevPendingCount) in prevPendingCounts) {
                val curPendingCount = curPendingCounts[key] ?: 0
                val prevDone = prevCompletedCounts[key] ?: 0
                val curDone = curCompletedCounts[key] ?: 0
                if (curPendingCount < prevPendingCount && curDone > prevDone) {
                    val (amountCents, txType) = key
                    tryBuildMatch(
                        peer = resolvedPeer,
                        amountCents = amountCents,
                        type = txType,
                        now = now,
                        reason = "微信聊天窗无障碍状态跃迁(请收款→已完成)"
                    )?.let { match ->
                        emitted.add(match)
                        consumeMatchingTrigger(resolvedPeer, txType)
                    }
                }
            }
        }

        // Rule B: Notification-armed real-time capture (e.g., friend accepted your transfer -> "[转账] 已被接收")
        if (emitted.isEmpty() && !snapshot.justScrolled && sortedBubbles.isNotEmpty()) {
            val matchedTrigger = findMatchingTrigger(resolvedPeer)
            if (matchedTrigger != null) {
                // Only match a completed bubble near the bottom of the chat whose time divider is NOT from a prior day
                val candidateBubble = sortedBubbles
                    .takeLast(2)
                    .lastOrNull { bubble ->
                        bubble.resolvedCompletedType() == matchedTrigger.expectedType &&
                            !isHistoricalTimeDivider(bubble.timeDividerAbove) &&
                            isNearBottom(bubble, sortedBubbles, snapshot.screenHeightPx)
                    }

                if (candidateBubble != null) {
                    // For INCOME notification ("[转账] 请你确认收钱"), require that the user actually completed it
                    // (either we saw a RemittanceDetailUI return OR a brand-new RECEIPT bubble appeared)
                    val isSafeForTrigger = if (matchedTrigger.expectedType == TransactionType.EXPENSE) {
                        true
                    } else {
                        val returnedFromRemittance = (now - lastRemittanceVisitMillis) <= REMITTANCE_RETURN_WINDOW_MS
                        val curReceiptCount = countReceiptsByKey(sortedBubbles)[Pair(candidateBubble.amountCents, TransactionType.INCOME)] ?: 0
                        val prevReceiptCount = prev?.let { countReceiptsByKey(it.bubbles)[Pair(candidateBubble.amountCents, TransactionType.INCOME)] ?: 0 } ?: 0
                        returnedFromRemittance || (prev != null && curReceiptCount > prevReceiptCount)
                    }

                    if (isSafeForTrigger) {
                        val merchantPeer = resolvedPeer.ifBlank { matchedTrigger.peerName }
                        tryBuildMatch(
                            peer = merchantPeer,
                            amountCents = candidateBubble.amountCents,
                            type = matchedTrigger.expectedType,
                            now = now,
                            reason = "通知唤醒+聊天窗无障碍实时捕获(${matchedTrigger.expectedType.label})"
                        )?.let { match ->
                            emitted.add(match)
                            pendingNotifTriggers.remove(matchedTrigger)
                        }
                    }
                }
            }
        }

        // Rule C: New bottom RECEIPT bubble ("已收款") appended in active chat without scrolling
        // Covers: (1) friend accepted an old transfer while you are inside chat;
        //         (2) you tapped 收款 on RemittanceDetailUI and returned to chat.
        if (emitted.isEmpty() && !snapshot.justScrolled && prev != null && sortedBubbles.isNotEmpty()) {
            val lastBubble = sortedBubbles.last()
            val txType = lastBubble.resolvedCompletedType()
            if (lastBubble.status == TransferBubbleStatus.RECEIPT &&
                txType != null &&
                !isHistoricalTimeDivider(lastBubble.timeDividerAbove) &&
                isNearBottom(lastBubble, sortedBubbles, snapshot.screenHeightPx)
            ) {
                val key = Pair(lastBubble.amountCents, txType)
                val prevReceiptCount = countReceiptsByKey(prev.bubbles)[key] ?: 0
                val curReceiptCount = countReceiptsByKey(sortedBubbles)[key] ?: 0
                val prevFirstTop = prev.bubbles.firstOrNull()?.topPx
                val curFirstTop = sortedBubbles.first().topPx
                // Scrolling UP pulls older bubbles down (topPx increases); a new message at bottom keeps or shifts bubbles UP
                val didNotPullDownHistory = prevFirstTop == null || curFirstTop <= prevFirstTop + 40

                val prevLast = prev.bubbles.lastOrNull()
                val appendedAtBottomWhileFull = prevLast != null &&
                    sortedBubbles.size >= 2 &&
                    curReceiptCount == prevReceiptCount &&
                    (now - lastRemittanceVisitMillis) <= REMITTANCE_RETURN_WINDOW_MS &&
                    sortedBubbles[sortedBubbles.size - 2].amountCents == prevLast.amountCents &&
                    sortedBubbles[sortedBubbles.size - 2].status == prevLast.status &&
                    sortedBubbles[sortedBubbles.size - 2].topPx < prevLast.topPx - 40

                if (didNotPullDownHistory && (curReceiptCount > prevReceiptCount || appendedAtBottomWhileFull)) {
                    tryBuildMatch(
                        peer = resolvedPeer,
                        amountCents = lastBubble.amountCents,
                        type = txType,
                        now = now,
                        reason = "微信聊天窗底部新增已收款回执(${txType.label})"
                    )?.let { match ->
                        emitted.add(match)
                        consumeMatchingTrigger(resolvedPeer, txType)
                    }
                }
            }
        }

        // Rule D: Fast-tap fallback when user opened chat and tapped 收款 so fast that baseline was missed before RemittanceDetailUI
        if (emitted.isEmpty() && !snapshot.justScrolled && prev == null && sortedBubbles.isNotEmpty()) {
            val clickedInsideRemittanceRecently = (now - lastRemittanceClickMillis) <= 20_000L
            val lastBubble = sortedBubbles.last()
            if (clickedInsideRemittanceRecently &&
                lastBubble.side == ChatBubbleSide.RIGHT &&
                lastBubble.status == TransferBubbleStatus.RECEIPT &&
                !isHistoricalTimeDivider(lastBubble.timeDividerAbove) &&
                isNearBottom(lastBubble, sortedBubbles, snapshot.screenHeightPx)
            ) {
                tryBuildMatch(
                    peer = resolvedPeer,
                    amountCents = lastBubble.amountCents,
                    type = TransactionType.INCOME,
                    now = now,
                    reason = "收款详情页返回+底部已收款回执(收入)"
                )?.let { match ->
                    emitted.add(match)
                    consumeMatchingTrigger(resolvedPeer, TransactionType.INCOME)
                }
            }
        }

        // Always update baseline snapshot for this peer
        lastSnapshotByPeer[peerKey] = normalizedSnapshot
        if (lastSnapshotByPeer.size > 16) {
            val oldestKey = lastSnapshotByPeer.keys.firstOrNull()
            if (oldestKey != null) lastSnapshotByPeer.remove(oldestKey)
        }

        return emitted
    }

    @Synchronized
    fun reset() {
        lastSnapshotByPeer.clear()
        pendingNotifTriggers.clear()
        recentEmittedAtByKey.clear()
        lastRemittanceVisitMillis = 0L
        lastRemittanceClickMillis = 0L
    }

    private fun tryBuildMatch(
        peer: String,
        amountCents: Long,
        type: TransactionType,
        now: Long,
        reason: String
    ): ChatTransferMatch? {
        if (amountCents <= 0L) return null
        val dedupKey = "${peer.ifBlank { UNKNOWN_PEER }}|$amountCents|${type.name}"
        val lastEmit = recentEmittedAtByKey[dedupKey]
        if (lastEmit != null && (now - lastEmit) < DUPLICATE_EMIT_COOLDOWN_MS) {
            return null
        }
        recentEmittedAtByKey[dedupKey] = now

        val cleanPeer = peer.trim().removeSuffix("头像")
        val merchant = when {
            cleanPeer.isNotBlank() && cleanPeer != UNKNOWN_PEER -> cleanPeer
            type == TransactionType.INCOME -> "微信转账收款"
            else -> "微信转账"
        }

        val tx = ParsedTransaction(
            amountCents = amountCents,
            type = type,
            platform = PaymentPlatform.WECHAT,
            captureSource = CaptureSource.ACCESSIBILITY,
            merchant = merchant,
            accountHint = "微信零钱",
            note = if (type == TransactionType.INCOME) "微信好友转账收款" else "微信好友转账支出",
            tradeNo = null, // Keep null so official WeChat bill CSV merges and enriches real 28-digit tradeNo!
            occurredAtMillis = now,
            confidence = 0.96f,
            rawSummary = "$reason | $merchant | ¥${"%.2f".format(amountCents / 100.0)}"
        )
        return ChatTransferMatch(tx, reason)
    }

    private fun findMatchingTrigger(peer: String): PendingNotifTrigger? {
        val cleanPeer = peer.trim()
        return pendingNotifTriggers.lastOrNull { trigger ->
            trigger.peerName.isBlank() ||
                cleanPeer.isBlank() ||
                trigger.peerName.equals(cleanPeer, ignoreCase = true) ||
                cleanPeer.contains(trigger.peerName, ignoreCase = true) ||
                trigger.peerName.contains(cleanPeer, ignoreCase = true)
        }
    }

    private fun consumeMatchingTrigger(peer: String, type: TransactionType) {
        val cleanPeer = peer.trim()
        val idx = pendingNotifTriggers.indexOfLast { trigger ->
            trigger.expectedType == type && (
                trigger.peerName.isBlank() ||
                    cleanPeer.isBlank() ||
                    trigger.peerName.equals(cleanPeer, ignoreCase = true) ||
                    cleanPeer.contains(trigger.peerName, ignoreCase = true) ||
                    trigger.peerName.contains(cleanPeer, ignoreCase = true)
                )
        }
        if (idx >= 0) {
            pendingNotifTriggers.removeAt(idx)
        }
    }

    private fun pruneExpired(now: Long) {
        pendingNotifTriggers.removeAll { now - it.armedAtMillis > NOTIF_TRIGGER_TTL_MS }
        val iter = recentEmittedAtByKey.entries.iterator()
        while (iter.hasNext()) {
            if (now - iter.next().value > DUPLICATE_EMIT_COOLDOWN_MS) {
                iter.remove()
            }
        }
    }

    private fun countPendingByKey(bubbles: List<ChatTransferBubble>): Map<Pair<Long, TransactionType>, Int> {
        val counts = LinkedHashMap<Pair<Long, TransactionType>, Int>()
        for (b in bubbles) {
            val t = b.resolvedPendingType() ?: continue
            val k = Pair(b.amountCents, t)
            counts[k] = (counts[k] ?: 0) + 1
        }
        return counts
    }

    private fun countCompletedByKey(bubbles: List<ChatTransferBubble>): Map<Pair<Long, TransactionType>, Int> {
        val counts = LinkedHashMap<Pair<Long, TransactionType>, Int>()
        for (b in bubbles) {
            val t = b.resolvedCompletedType() ?: continue
            val k = Pair(b.amountCents, t)
            counts[k] = (counts[k] ?: 0) + 1
        }
        return counts
    }

    private fun countReceiptsByKey(bubbles: List<ChatTransferBubble>): Map<Pair<Long, TransactionType>, Int> {
        val counts = LinkedHashMap<Pair<Long, TransactionType>, Int>()
        for (b in bubbles) {
            if (b.status != TransferBubbleStatus.RECEIPT) continue
            val t = b.resolvedCompletedType() ?: continue
            val k = Pair(b.amountCents, t)
            counts[k] = (counts[k] ?: 0) + 1
        }
        return counts
    }

    private fun inferPeerFromBubbles(bubbles: List<ChatTransferBubble>): String {
        return bubbles.firstOrNull { it.side == ChatBubbleSide.LEFT && !it.avatarName.isNullOrBlank() }
            ?.avatarName?.trim()?.removeSuffix("头像")
            .orEmpty()
    }

    private fun isNearBottom(
        bubble: ChatTransferBubble,
        allBubbles: List<ChatTransferBubble>,
        screenHeightPx: Int
    ): Boolean {
        if (allBubbles.size <= 2) return true
        val idx = allBubbles.indexOf(bubble)
        return idx >= allBubbles.size - 2 && (screenHeightPx <= 0 || bubble.bottomPx >= (screenHeightPx * 0.35).toInt())
    }

    companion object {
        private const val UNKNOWN_PEER = "__WECHAT_PEER__"
        private const val NOTIF_TRIGGER_TTL_MS = 30 * 60 * 1000L
        private const val REMITTANCE_RETURN_WINDOW_MS = 30_000L
        private const val SNAPSHOT_STALE_MS = 120_000L
        private const val DUPLICATE_EMIT_COOLDOWN_MS = 20_000L

        fun classifyStatus(token: String): TransferBubbleStatus? {
            val t = token.trim()
            if (t.isEmpty()) return null
            return when {
                t.contains("已退还") || t.contains("已被退还") || t.contains("已过期") || t.contains("已退款") ->
                    TransferBubbleStatus.REFUNDED_OR_EXPIRED
                t.contains("已被接收") || t.contains("已被收款") || t.contains("已被领取") ->
                    TransferBubbleStatus.ACCEPTED
                t == "已收款" || t == "已收钱" || t.startsWith("已收款") || t.startsWith("已收钱") ||
                    t.contains("你已收款") || t.contains("你已收钱") ->
                    TransferBubbleStatus.RECEIPT
                t == "请收款" || t.contains("请你确认收钱") || t.contains("你发起了一笔转账") ||
                    t.contains("待对方收款") || t.contains("待你收款") || t.contains("待确认收款") ||
                    t.contains("等待收款") ->
                    TransferBubbleStatus.PENDING
                else -> null
            }
        }

        fun isHistoricalTimeDivider(divider: String?): Boolean {
            val d = divider?.trim().orEmpty()
            if (d.isEmpty()) return false
            return d.contains("昨天") ||
                d.contains("前天") ||
                d.contains("星期") ||
                d.contains("周") ||
                d.contains("年") ||
                d.contains("月")
        }

        fun isWeChatTimeDivider(text: String): Boolean {
            val t = text.trim()
            if (t.length !in 4..26) return false
            return Regex("""^(?:昨天|前天|星期[一二三四五六日天]|周[一二三四五六日天]|\d{4}年\d{1,2}月\d{1,2}日|\d{1,2}月\d{1,2}日)?\s*(?:凌晨|早上|上午|中午|下午|晚上)?\s*\d{1,2}:\d{2}$""")
                .matches(t)
        }

        private fun extractPeerFromNotification(title: String, content: String): String {
            val cleanTitle = title.trim()
            if (cleanTitle.isNotBlank() &&
                cleanTitle !in setOf("微信", "微信支付", "服务通知", "应用内通知")
            ) {
                return cleanTitle
            }
            val cleanedContent = content.replace(Regex("""^\[\d+条]\s*"""), "").trim()
            Regex("""^([^\s:：]{1,24})\s*[:：]\s*\[转账]""").find(cleanedContent)?.let { m ->
                return m.groupValues[1].trim()
            }
            return ""
        }
    }
}
