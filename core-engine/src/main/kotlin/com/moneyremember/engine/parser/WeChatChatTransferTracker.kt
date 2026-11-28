package com.moneyremember.engine.parser

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.OriginChannels
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.TransactionType
import java.time.ZoneId
import kotlin.math.abs

enum class ChatBubbleSide {
    LEFT,   // Message sent by peer (avatar on left)
    RIGHT   // Message sent by self (avatar on right)
}

enum class TransferBubbleStatus {
    PENDING,              // "请收款" / "你发起了一笔转账" / "待对方收款" / custom remark
    ACCEPTED,             // "已被接收" / "已被收款" / "已被领取"
    RECEIPT,              // "已收款" / "已收钱"
    REFUNDED,             // "已退还" / "已被退还" / "已退款" / "对方已退还"
    EXPIRED               // "已过期" / "已过期退还"
}

enum class RedPacketBubbleStatus {
    UNOPENED,             // Active orange red packet
    CLAIMED,              // "已领取" / "已被领完" / "已领完"
    EXPIRED               // "已过期"
}

data class ChatRedPacketBubble(
    val side: ChatBubbleSide,
    val status: RedPacketBubbleStatus,
    val topPx: Int,
    val bottomPx: Int,
    val blessing: String = "",
    val timeDividerAbove: String? = null,
    val avatarName: String? = null
)

data class ChatTransferBubble(
    val side: ChatBubbleSide,
    val status: TransferBubbleStatus,
    val amountCents: Long,
    val topPx: Int,
    val bottomPx: Int,
    val timeDividerAbove: String? = null,
    val avatarName: String? = null,
    val remark: String = "",
    val rawStatusText: String = ""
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
        TransferBubbleStatus.PENDING, TransferBubbleStatus.REFUNDED, TransferBubbleStatus.EXPIRED -> null
    }

    fun resolvedPendingType(): TransactionType? = when (status) {
        TransferBubbleStatus.PENDING -> if (side == ChatBubbleSide.LEFT) TransactionType.INCOME else TransactionType.EXPENSE
        else -> null
    }

    fun isRefundedOrExpired(): Boolean =
        status == TransferBubbleStatus.REFUNDED || status == TransferBubbleStatus.EXPIRED
}

data class ChatRoomTransferSnapshot(
    val peerName: String,
    val bubbles: List<ChatTransferBubble>,
    val timestampMillis: Long,
    val screenHeightPx: Int,
    val justScrolled: Boolean = false,
    val redPacketBubbles: List<ChatRedPacketBubble> = emptyList()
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

private data class RecordedOutgoingTransfer(
    val peerName: String,
    val amountCents: Long,
    val recordedAtMillis: Long
)

/**
 * Pure-Accessibility real-time state machine for WeChat 1-on-1 & Group Chat Rooms
 * (works inside BOTH `LauncherUI` ChattingUIFragment AND standalone `ChattingUI`).
 *
 * Covers ALL chat-based WeChat 零钱 flows with zero false positives on old chat history:
 * - Rule A: PENDING -> COMPLETED real-time transition (incoming accept = INCOME; outgoing accept = EXPENSE fallback)
 * - Rule B: Notification-armed real-time capture (`[转账] 已被接收` / `[转账] 请你确认收钱` / `[转账] 已退还`)
 * - Rule C: Brand-new bottom RECEIPT bubble (`已收款`) appended without scrolling
 * - Rule D: Fast-tap fallback after clicking 收款 on `RemittanceDetailUI`
 * - Rule E: Immediate outgoing transfer capture when a brand-new `RIGHT PENDING` bubble appears (deduped against later acceptance!)
 * - Rule F: Friend returned / expired YOUR outgoing transfer -> `REFUND` (while strictly ignoring YOU returning friend's transfer!)
 * - Rule G: Sending Red Packet (`LuckyMoneyPrepareUI` draft + new bottom `RIGHT` `微信红包` bubble -> `EXPENSE`)
 */
class WeChatChatTransferTracker(
    private val zoneId: ZoneId = ZoneId.systemDefault()
) {

    private val lastSnapshotByPeer = LinkedHashMap<String, ChatRoomTransferSnapshot>()
    private val reenteredFromHomePeers = HashSet<String>()
    private val pendingNotifTriggers = mutableListOf<PendingNotifTrigger>()
    private val recentEmittedAtByKey = LinkedHashMap<String, Long>()
    private val recentRecordedOutgoingTransfers = mutableListOf<RecordedOutgoingTransfer>()

    private var lastRemittanceVisitMillis: Long = 0L
    private var lastRemittanceClickMillis: Long = 0L

    @Synchronized
    fun onReturnedToHomeTabs() {
        reenteredFromHomePeers.addAll(lastSnapshotByPeer.keys)
    }

    @Synchronized
    fun armFromNotification(title: String, content: String, timestampMillis: Long): Pair<String, TransactionType>? {
        val cleaned = content.replace(Regex("""^\[\d+条]\s*"""), "").trim()
        val combined = "$title $cleaned"
        if (!combined.contains("转账")) return null

        // Never arm if notification explicitly indicates YOU returned someone else's transfer
        // IMPORTANT: "已退还给你" means PEER returned YOUR transfer -> MUST NOT be blocked!
        if (combined.contains("你已退还") ||
            combined.contains("已退还给对方") ||
            combined.contains("已退还给朋友") ||
            combined.contains("退还给对方")
        ) {
            return null
        }

        val expectedType = when {
            combined.contains("已退还") ||
                combined.contains("已被退还") ||
                combined.contains("退还了你的转账") ||
                combined.contains("转账过期") ||
                combined.contains("已过期") -> TransactionType.REFUND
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

        val alreadyArmedRecently = pendingNotifTriggers.any {
            it.peerName == peer && it.expectedType == expectedType && abs(timestampMillis - it.armedAtMillis) < 5_000L
        }
        if (!alreadyArmedRecently) {
            pendingNotifTriggers.add(PendingNotifTrigger(peer, expectedType, timestampMillis))
        }
        return Pair(peer, expectedType)
    }

    /**
     * When WeChat notifies `孙奇远: [转账] 已退还`, if we have an unambiguous pending outgoing transfer
     * recorded for 孙奇远 (all matching entries share the same amount), immediately emit a REFUND even
     * if the user never opens the chat room!
     */
    @Synchronized
    fun tryResolveImmediateRefundFromNotification(
        peer: String,
        timestampMillis: Long
    ): ChatTransferMatch? {
        pruneExpired(timestampMillis)
        val cleanPeer = peer.trim()
        if (cleanPeer.isBlank()) return null

        val matchingOutgoing = recentRecordedOutgoingTransfers.filter {
            peersCompatible(it.peerName, cleanPeer)
        }
        if (matchingOutgoing.isEmpty()) return null

        val distinctAmounts = matchingOutgoing.map { it.amountCents }.toSet()
        if (distinctAmounts.size != 1) return null // Ambiguous: wait until chat opens to read exact bubble amount!

        val amountCents = distinctAmounts.first()
        val match = tryBuildMatch(
            peer = cleanPeer,
            amountCents = amountCents,
            type = TransactionType.REFUND,
            now = timestampMillis,
            reason = "好友退还转账通知+待收记录即时匹配(退款)",
            accountHint = "微信零钱",
            customNote = "微信好友转账退还",
            source = CaptureSource.NOTIFICATION
        ) ?: return null

        // Consume one matching outgoing entry and the armed REFUND trigger
        val idx = recentRecordedOutgoingTransfers.indexOfLast {
            peersCompatible(it.peerName, cleanPeer) && it.amountCents == amountCents
        }
        if (idx >= 0) recentRecordedOutgoingTransfers.removeAt(idx)
        consumeMatchingTrigger(cleanPeer, TransactionType.REFUND)
        return match
    }

    /**
     * Called when an external source (e.g. `UIPageFragmentActivity` "支付成功 | 待XXX确认收款 | 0.01")
     * already recorded an outgoing transfer, so returning to the chat room won't duplicate it and
     * later acceptance won't double-count it — while still tracking it in case the friend returns it!
     *
     * @param isPending true ONLY when the transfer is still awaiting friend acceptance (e.g. "待XXX确认收款");
     *                  false if already accepted (e.g. RemittanceDetailUI "孙奇远已收款") so we don't pollute pending queue!
     */
    @Synchronized
    fun markExternalOutgoingTransferRecorded(
        peer: String,
        amountCents: Long,
        timestampMillis: Long,
        isPending: Boolean = true
    ) {
        if (amountCents <= 0L) return
        pruneExpired(timestampMillis)
        val rawClean = peer.trim().removeSuffix("头像")
        val normalizedPeer = if (rawClean in GENERIC_PEER_NAMES) "" else rawClean
        if (isPending) {
            val alreadyTracked = recentRecordedOutgoingTransfers.any {
                it.amountCents == amountCents &&
                    (it.peerName.isBlank() || normalizedPeer.isBlank() || peersCompatible(it.peerName, normalizedPeer)) &&
                    abs(timestampMillis - it.recordedAtMillis) <= 6_000L
            }
            if (!alreadyTracked) {
                recentRecordedOutgoingTransfers.add(
                    RecordedOutgoingTransfer(
                        peerName = normalizedPeer,
                        amountCents = amountCents,
                        recordedAtMillis = timestampMillis
                    )
                )
            }
        }
        val dedupKey = "${normalizedPeer.ifBlank { UNKNOWN_PEER }}|$amountCents|${TransactionType.EXPENSE.name}"
        recentEmittedAtByKey[dedupKey] = timestampMillis
    }

    /**
     * Checks whether a RemittanceDetailUI "孙奇远已收款" EXPENSE was ALREADY recorded when the user
     * originally sent the transfer (via UIPageFragmentActivity or chat Rule E), preventing duplicate
     * identical outgoing expenses when tapping the transfer bubble later.
     */
    @Synchronized
    fun consumeExternalOutgoingTransferIfAlreadyRecorded(
        peer: String,
        amountCents: Long,
        timestampMillis: Long
    ): Boolean {
        if (amountCents <= 0L) return false
        pruneExpired(timestampMillis)
        val cleanPeer = peer.trim().removeSuffix("头像")
        val normalizedPeer = if (cleanPeer in GENERIC_PEER_NAMES) "" else cleanPeer
        val consumedPending = consumeRecordedOutgoingTransfer(normalizedPeer, amountCents)
        if (consumedPending) {
            markCooldownSuppressed(normalizedPeer, amountCents, TransactionType.EXPENSE, timestampMillis)
            return true
        }
        val key = "${normalizedPeer.ifBlank { UNKNOWN_PEER }}|$amountCents|${TransactionType.EXPENSE.name}"
        val lastAt = recentEmittedAtByKey[key]
        if (lastAt != null && abs(timestampMillis - lastAt) <= EXTERNAL_DETAIL_DEDUP_MS) {
            return true
        }
        return false
    }

    /**
     * Called when an external screen (e.g., first-tap RemittanceDetailUI "已退还") already captured a
     * peer transfer REFUND so returning to the chat room won't emit a duplicate REFUND.
     */
    @Synchronized
    fun markExternalRefundRecorded(peer: String, amountCents: Long, timestampMillis: Long) {
        if (amountCents <= 0L) return
        pruneExpired(timestampMillis)
        val cleanPeer = peer.trim().removeSuffix("头像")
        val normalizedPeer = if (cleanPeer in GENERIC_PEER_NAMES) "" else cleanPeer
        consumeRecordedOutgoingTransfer(normalizedPeer, amountCents)
        consumeMatchingTrigger(normalizedPeer, TransactionType.REFUND)
        markCooldownSuppressed(normalizedPeer, amountCents, TransactionType.REFUND, timestampMillis)
    }

    /**
     * Called when the user deletes a bill in AutoLedger so opening that same transfer in WeChat
     * immediately re-records it instead of being suppressed by in-memory caches.
     */
    @Synchronized
    fun forgetDeletedTransaction(peer: String, amountCents: Long, type: TransactionType) {
        if (amountCents <= 0L) return
        val cleanPeer = peer.trim().removeSuffix("头像")
        val normalizedPeer = if (cleanPeer in GENERIC_PEER_NAMES) "" else cleanPeer
        if (type == TransactionType.EXPENSE) {
            recentRecordedOutgoingTransfers.removeAll {
                it.amountCents == amountCents &&
                    (it.peerName.isBlank() || normalizedPeer.isBlank() || peersCompatible(it.peerName, normalizedPeer))
            }
        }
        val iter = recentEmittedAtByKey.entries.iterator()
        while (iter.hasNext()) {
            val parts = iter.next().key.split('|')
            if (parts.size == 3 && parts[1].toLongOrNull() == amountCents && parts[2] == type.name) {
                val entryPeer = parts[0]
                if (entryPeer == UNKNOWN_PEER || normalizedPeer.isBlank() || peersCompatible(entryPeer, normalizedPeer)) {
                    iter.remove()
                }
            }
        }
    }

    @Synchronized
    fun markRemittancePageVisited(timestampMillis: Long, clickedInside: Boolean = false) {
        lastRemittanceVisitMillis = timestampMillis
        if (clickedInside) {
            lastRemittanceClickMillis = timestampMillis
        }
    }

    @Synchronized
    fun evaluate(
        snapshot: ChatRoomTransferSnapshot,
        draftTracker: WeChatPaymentDraftTracker? = null
    ): List<ChatTransferMatch> {
        val now = snapshot.timestampMillis
        pruneExpired(now)

        val resolvedPeer = snapshot.peerName.trim().ifBlank { inferPeerFromBubbles(snapshot.bubbles, snapshot.redPacketBubbles) }
        val peerKey = resolvedPeer.ifBlank { UNKNOWN_PEER }
        val prev = lastSnapshotByPeer[peerKey]?.takeIf { now - it.timestampMillis <= SNAPSHOT_STALE_MS }
        val reenteredFromHome = reenteredFromHomePeers.remove(peerKey)
        val canTrustLiveAppend = prev != null && !prev.justScrolled && !reenteredFromHome

        val emitted = mutableListOf<ChatTransferMatch>()
        val suppressedKeysThisPass = mutableSetOf<Pair<Long, TransactionType>>()
        val sortedBubbles = snapshot.bubbles.sortedBy { it.topPx }
        val sortedRedPackets = snapshot.redPacketBubbles.sortedBy { it.topPx }
        val normalizedSnapshot = snapshot.copy(
            peerName = resolvedPeer,
            bubbles = sortedBubbles,
            redPacketBubbles = sortedRedPackets
        )

        val prevFirstTop = prev?.bubbles?.firstOrNull()?.topPx
        val curFirstTop = sortedBubbles.firstOrNull()?.topPx
        val didNotPullDownHistory = prevFirstTop == null || curFirstTop == null || curFirstTop <= prevFirstTop + 40

        // Rule E: Brand-new outgoing transfer sent (`RIGHT PENDING` appended at bottom of active chat OR matched from RemittanceUI draft)
        // Note: When WeChat appends a brand-new bubble after payment, ListView auto-scrolls down (TYPE_VIEW_SCROLLED),
        // so allow draft-backed confirmation as long as we did NOT pull down historical messages (`didNotPullDownHistory`)!
        if (sortedBubbles.isNotEmpty() && (!snapshot.justScrolled || (draftTracker?.peekActiveTransferDraft(now) != null && didNotPullDownHistory))) {
            val lastBubble = sortedBubbles.last()
            if (lastBubble.side == ChatBubbleSide.RIGHT &&
                lastBubble.status == TransferBubbleStatus.PENDING &&
                !isStaleTimeDivider(lastBubble.timeDividerAbove, now, LIVE_DIVIDER_MAX_AGE_MS) &&
                isNearBottom(lastBubble, sortedBubbles, snapshot.screenHeightPx)
            ) {
                val prevRightPending = prev?.let { countPendingByKey(it.bubbles)[Pair(lastBubble.amountCents, TransactionType.EXPENSE)] ?: 0 } ?: 0
                val curRightPending = countPendingByKey(sortedBubbles)[Pair(lastBubble.amountCents, TransactionType.EXPENSE)] ?: 0
                val newRightPendingInActiveChat = !snapshot.justScrolled && canTrustLiveAppend && didNotPullDownHistory && curRightPending > prevRightPending
                val matchingDraft = draftTracker?.consumeTransferDraft(resolvedPeer, lastBubble.amountCents, now)

                if (newRightPendingInActiveChat || matchingDraft != null) {
                    val alreadyRecordedJustNow = recentRecordedOutgoingTransfers.any {
                        it.amountCents == lastBubble.amountCents &&
                            (it.peerName.isBlank() || resolvedPeer.isBlank() || peersCompatible(it.peerName, resolvedPeer)) &&
                            abs(now - it.recordedAtMillis) <= 12_000L
                    }
                    if (!alreadyRecordedJustNow) {
                        val accountHint = matchingDraft?.accountHint
                            ?: draftTracker?.resolveRecentPeerPaymentAccountHint(lastBubble.amountCents, now)
                            ?: "微信零钱"
                        val cardTail = draftTracker?.resolveRecentPeerPaymentCardTail(lastBubble.amountCents, now)
                        val note = if (lastBubble.remark.isNotBlank()) "微信好友转账 · ${lastBubble.remark}" else "微信好友转账支出"
                        tryBuildMatch(
                            peer = resolvedPeer,
                            amountCents = lastBubble.amountCents,
                            type = TransactionType.EXPENSE,
                            now = now,
                            reason = if (matchingDraft != null) "转账页草稿+聊天窗新增待收转账(支出)" else "微信聊天窗新增发出转账(支出)",
                            accountHint = accountHint,
                            cardTail = cardTail,
                            customNote = note
                        )?.let { match ->
                            emitted.add(match)
                            recentRecordedOutgoingTransfers.add(
                                RecordedOutgoingTransfer(
                                    peerName = resolvedPeer,
                                    amountCents = lastBubble.amountCents,
                                    recordedAtMillis = now
                                )
                            )
                        }
                    }
                }
            }
        }

        // Rule A (Gold Standard): Real-time PENDING -> COMPLETED transition in the same chat!
        if (emitted.isEmpty() && prev != null && sortedBubbles.isNotEmpty()) {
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
                    // If this outgoing transfer was ALREADY recorded when sent (Rule E / UIPageFragmentActivity), consume & skip duplicate!
                    if (txType == TransactionType.EXPENSE && consumeRecordedOutgoingTransfer(resolvedPeer, amountCents)) {
                        suppressedKeysThisPass.add(Pair(amountCents, txType))
                        markCooldownSuppressed(resolvedPeer, amountCents, txType, now)
                        consumeMatchingTrigger(resolvedPeer, txType)
                        continue
                    }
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

        // Rule F (Transfer Refunded / Returned by Peer):
        // ONLY when YOUR outgoing transfer (RIGHT) is returned/expired by peer -> REFUND!
        // Strictly ignores YOU returning peer's transfer (LEFT PENDING -> LEFT REFUNDED + RIGHT REFUNDED).
        if (emitted.isEmpty() && !snapshot.justScrolled && sortedBubbles.isNotEmpty()) {
            val prevPendingCounts = prev?.let { countPendingByKey(it.bubbles) }.orEmpty()
            val curPendingCounts = countPendingByKey(sortedBubbles)
            val prevRightPending = prevPendingCounts.filterKeys { it.second == TransactionType.EXPENSE }
            val prevLeftPending = prevPendingCounts.filterKeys { it.second == TransactionType.INCOME }

            // F1: Real-time RIGHT PENDING -> RIGHT REFUNDED/EXPIRED (or + LEFT REFUNDED reply)
            if (prev != null) {
                val prevRightRefunded = countRefundedBySide(prev.bubbles, ChatBubbleSide.RIGHT)
                val curRightRefunded = countRefundedBySide(sortedBubbles, ChatBubbleSide.RIGHT)
                val prevLeftRefunded = countRefundedBySide(prev.bubbles, ChatBubbleSide.LEFT)
                val curLeftRefunded = countRefundedBySide(sortedBubbles, ChatBubbleSide.LEFT)

                for ((key, prevOutCount) in prevRightPending) {
                    val amountCents = key.first
                    val curOutCount = curPendingCounts[key] ?: 0
                    val rightRefGrew = (curRightRefunded[amountCents] ?: 0) > (prevRightRefunded[amountCents] ?: 0)
                    val leftRefGrew = (curLeftRefunded[amountCents] ?: 0) > (prevLeftRefunded[amountCents] ?: 0)
                    if (curOutCount < prevOutCount && (rightRefGrew || leftRefGrew)) {
                        tryBuildMatch(
                            peer = resolvedPeer,
                            amountCents = amountCents,
                            type = TransactionType.REFUND,
                            now = now,
                            reason = "微信聊天窗无障碍状态跃迁(发出转账→对方已退还)",
                            customNote = "微信好友转账退还"
                        )?.let { match ->
                            emitted.add(match)
                            consumeRecordedOutgoingTransfer(resolvedPeer, amountCents)
                            consumeMatchingTrigger(resolvedPeer, TransactionType.REFUND)
                        }
                    }
                }

                // F3: New bottom LEFT REFUNDED reply bubble appended (friend returned an earlier transfer scrolled off-screen!)
                if (emitted.isEmpty() && canTrustLiveAppend) {
                    val lastBubble = sortedBubbles.last()
                    val amt = lastBubble.amountCents
                    val userReturnedPeerTransfer =
                        (prevLeftPending[Pair(amt, TransactionType.INCOME)] ?: 0) >
                            (curPendingCounts[Pair(amt, TransactionType.INCOME)] ?: 0)
                    if (!userReturnedPeerTransfer &&
                        lastBubble.side == ChatBubbleSide.LEFT &&
                        lastBubble.status == TransferBubbleStatus.REFUNDED &&
                        !isStaleTimeDivider(lastBubble.timeDividerAbove, now, LIVE_DIVIDER_MAX_AGE_MS) &&
                        isNearBottom(lastBubble, sortedBubbles, snapshot.screenHeightPx) &&
                        didNotPullDownHistory &&
                        (curLeftRefunded[amt] ?: 0) > (prevLeftRefunded[amt] ?: 0)
                    ) {
                        tryBuildMatch(
                            peer = resolvedPeer,
                            amountCents = amt,
                            type = TransactionType.REFUND,
                            now = now,
                            reason = "微信聊天窗底部新增对方退还回执(退款)",
                            customNote = "微信好友转账退还"
                        )?.let { match ->
                            emitted.add(match)
                            consumeRecordedOutgoingTransfer(resolvedPeer, amt)
                            consumeMatchingTrigger(resolvedPeer, TransactionType.REFUND)
                        }
                    }
                }
            }

            // F4: Re-entering chat room (even with prev == null or no notification!) where a known pending
            // outgoing transfer we recorded earlier is now refunded at the bottom of the chat -> instant REFUND!
            if (emitted.isEmpty() && recentRecordedOutgoingTransfers.isNotEmpty()) {
                val candidateRefund = sortedBubbles
                    .takeLast(2)
                    .lastOrNull { bubble ->
                        bubble.isRefundedOrExpired() &&
                            !isStaleTimeDivider(bubble.timeDividerAbove, now, NOTIF_DIVIDER_MAX_AGE_MS) &&
                            isNearBottom(bubble, sortedBubbles, snapshot.screenHeightPx) &&
                            isPeerReturnedYourTransferBubble(bubble, sortedBubbles) &&
                            hasMatchingRecordedOutgoingTransfer(resolvedPeer, bubble.amountCents)
                    }
                if (candidateRefund != null) {
                    tryBuildMatch(
                        peer = resolvedPeer,
                        amountCents = candidateRefund.amountCents,
                        type = TransactionType.REFUND,
                        now = now,
                        reason = "已知发出转账+聊天窗底部已退还气泡即时捕获(退款)",
                        customNote = "微信好友转账退还"
                    )?.let { match ->
                        emitted.add(match)
                        consumeRecordedOutgoingTransfer(resolvedPeer, candidateRefund.amountCents)
                        consumeMatchingTrigger(resolvedPeer, TransactionType.REFUND)
                    }
                }
            }
        }

        // Rule B: Notification-armed real-time capture (`[转账] 已被接收` / `[转账] 请你确认收钱` / `[转账] 已退还`)
        if (emitted.isEmpty() && !snapshot.justScrolled && sortedBubbles.isNotEmpty()) {
            val matchedTrigger = findMatchingTrigger(resolvedPeer)
            if (matchedTrigger != null) {
                if (matchedTrigger.expectedType == TransactionType.REFUND) {
                    val candidateRefund = sortedBubbles
                        .takeLast(2)
                        .lastOrNull { bubble ->
                            bubble.isRefundedOrExpired() &&
                                !isStaleTimeDivider(bubble.timeDividerAbove, now, NOTIF_DIVIDER_MAX_AGE_MS) &&
                                isNearBottom(bubble, sortedBubbles, snapshot.screenHeightPx) &&
                                isPeerReturnedYourTransferBubble(bubble, sortedBubbles)
                        }
                    if (candidateRefund != null) {
                        val merchantPeer = resolvedPeer.ifBlank { matchedTrigger.peerName }
                        tryBuildMatch(
                            peer = merchantPeer,
                            amountCents = candidateRefund.amountCents,
                            type = TransactionType.REFUND,
                            now = now,
                            reason = "退还通知唤醒+聊天窗无障碍实时捕获(退款)",
                            customNote = "微信好友转账退还"
                        )?.let { match ->
                            emitted.add(match)
                            consumeRecordedOutgoingTransfer(merchantPeer, candidateRefund.amountCents)
                            pendingNotifTriggers.remove(matchedTrigger)
                        }
                    }
                } else {
                    val candidateBubble = sortedBubbles
                        .takeLast(2)
                        .lastOrNull { bubble ->
                            bubble.resolvedCompletedType() == matchedTrigger.expectedType &&
                                !isStaleTimeDivider(bubble.timeDividerAbove, now, NOTIF_DIVIDER_MAX_AGE_MS) &&
                                isNearBottom(bubble, sortedBubbles, snapshot.screenHeightPx)
                        }

                    if (candidateBubble != null) {
                        val candidateKey = Pair(candidateBubble.amountCents, matchedTrigger.expectedType)
                        if (candidateKey in suppressedKeysThisPass) {
                            pendingNotifTriggers.remove(matchedTrigger)
                        } else if (matchedTrigger.expectedType == TransactionType.EXPENSE &&
                            consumeRecordedOutgoingTransfer(resolvedPeer.ifBlank { matchedTrigger.peerName }, candidateBubble.amountCents)
                        ) {
                            // Already recorded when user sent the transfer! Suppress duplicate!
                            suppressedKeysThisPass.add(candidateKey)
                            markCooldownSuppressed(resolvedPeer.ifBlank { matchedTrigger.peerName }, candidateBubble.amountCents, TransactionType.EXPENSE, now)
                            pendingNotifTriggers.remove(matchedTrigger)
                        } else {
                            val isSafeForTrigger = if (matchedTrigger.expectedType == TransactionType.EXPENSE) {
                                true
                            } else {
                                val returnedFromRemittance = (now - lastRemittanceVisitMillis) <= REMITTANCE_RETURN_WINDOW_MS
                                val curReceiptCount = countReceiptsByKey(sortedBubbles)[Pair(candidateBubble.amountCents, TransactionType.INCOME)] ?: 0
                                val prevReceiptCount = prev?.let { countReceiptsByKey(it.bubbles)[Pair(candidateBubble.amountCents, TransactionType.INCOME)] ?: 0 } ?: 0
                                returnedFromRemittance || (canTrustLiveAppend && curReceiptCount > prevReceiptCount)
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
            }
        }

        // Rule C: New bottom RECEIPT bubble ("已收款") appended in active chat without scrolling
        if (emitted.isEmpty() && !snapshot.justScrolled && canTrustLiveAppend && sortedBubbles.isNotEmpty()) {
            val prevSnapshot = prev!!
            val lastBubble = sortedBubbles.last()
            val txType = lastBubble.resolvedCompletedType()
            if (lastBubble.status == TransferBubbleStatus.RECEIPT &&
                txType != null &&
                !isStaleTimeDivider(lastBubble.timeDividerAbove, now, LIVE_DIVIDER_MAX_AGE_MS) &&
                isNearBottom(lastBubble, sortedBubbles, snapshot.screenHeightPx)
            ) {
                val key = Pair(lastBubble.amountCents, txType)
                val prevReceiptCount = countReceiptsByKey(prevSnapshot.bubbles)[key] ?: 0
                val curReceiptCount = countReceiptsByKey(sortedBubbles)[key] ?: 0

                val prevLast = prevSnapshot.bubbles.lastOrNull()
                val appendedAtBottomWhileFull = prevLast != null &&
                    sortedBubbles.size >= 2 &&
                    curReceiptCount == prevReceiptCount &&
                    (now - lastRemittanceVisitMillis) <= REMITTANCE_RETURN_WINDOW_MS &&
                    sortedBubbles[sortedBubbles.size - 2].amountCents == prevLast.amountCents &&
                    sortedBubbles[sortedBubbles.size - 2].status == prevLast.status &&
                    sortedBubbles[sortedBubbles.size - 2].topPx < prevLast.topPx - 40

                if (didNotPullDownHistory && (curReceiptCount > prevReceiptCount || appendedAtBottomWhileFull)) {
                    if (key in suppressedKeysThisPass) {
                        consumeMatchingTrigger(resolvedPeer, txType)
                    } else if (txType == TransactionType.EXPENSE && consumeRecordedOutgoingTransfer(resolvedPeer, lastBubble.amountCents)) {
                        suppressedKeysThisPass.add(key)
                        consumeMatchingTrigger(resolvedPeer, txType)
                    } else {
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
        }

        // Rule D: Fast-tap fallback when user opened chat and tapped 收款 so fast that baseline was missed before RemittanceDetailUI
        if (emitted.isEmpty() && !snapshot.justScrolled && prev == null && sortedBubbles.isNotEmpty()) {
            val clickedInsideRemittanceRecently = (now - lastRemittanceClickMillis) <= 20_000L
            val lastBubble = sortedBubbles.last()
            if (clickedInsideRemittanceRecently &&
                lastBubble.side == ChatBubbleSide.RIGHT &&
                lastBubble.status == TransferBubbleStatus.RECEIPT &&
                !isStaleTimeDivider(lastBubble.timeDividerAbove, now, LIVE_DIVIDER_MAX_AGE_MS) &&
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

        // Rule G: Send Red Packet Confirmation (`LuckyMoneyPrepareUI` / Kinda sheet draft + brand-new RIGHT red packet bubble in chat!)
        // CRITICAL: When WeChat returns from Kinda payment sheet and appends the new red packet bubble,
        // the chat RecyclerView programmatically auto-scrolls down (firing TYPE_VIEW_SCROLLED -> justScrolled=true)!
        // We MUST NOT let programmatic auto-scroll block Rule G (or overwrite `prev` before Rule G runs).
        // Instead, `rpNotPulledDown` (curRpFirstTop <= prevRpFirstTop + 40) geometrically distinguishes
        // auto-scroll-DOWN on new bottom message from manual scroll-UP into old chat history!
        if (draftTracker != null && sortedRedPackets.isNotEmpty()) {
            val activeRpDraft = draftTracker.peekActiveRedPacketDraft(now)
            if (activeRpDraft != null) {
                val lastRp = sortedRedPackets.last()
                if (lastRp.side == ChatBubbleSide.RIGHT &&
                    !isStaleTimeDivider(lastRp.timeDividerAbove, now, LIVE_DIVIDER_MAX_AGE_MS)
                ) {
                    val prevRightRpCount = prev?.redPacketBubbles?.count { it.side == ChatBubbleSide.RIGHT } ?: 0
                    val curRightRpCount = sortedRedPackets.count { it.side == ChatBubbleSide.RIGHT }
                    val prevRpFirstTop = prev?.redPacketBubbles?.firstOrNull()?.topPx
                    val curRpFirstTop = sortedRedPackets.first().topPx
                    val rpNotPulledDown = prevRpFirstTop == null || curRpFirstTop <= prevRpFirstTop + 40

                    val prevLastRp = prev?.redPacketBubbles?.lastOrNull()
                    val rpAppendedWhileFull = prev != null &&
                        prevLastRp != null &&
                        curRightRpCount == prevRightRpCount &&
                        sortedRedPackets.size >= 2 &&
                        sortedRedPackets[sortedRedPackets.size - 2].side == prevLastRp.side &&
                        sortedRedPackets[sortedRedPackets.size - 2].topPx < prevLastRp.topPx - 40
                    val rpReplacedTopWithNewBottom = prev != null &&
                        prevLastRp != null &&
                        curRightRpCount == prevRightRpCount &&
                        lastRp.status == RedPacketBubbleStatus.UNOPENED &&
                        lastRp.topPx > prevLastRp.topPx + 150 &&
                        (snapshot.screenHeightPx <= 0 || lastRp.bottomPx >= (snapshot.screenHeightPx * 0.45).toInt())
                    val rpBottomSwitchedFromOldToUnopened = prevLastRp != null &&
                        prevLastRp.status != RedPacketBubbleStatus.UNOPENED &&
                        lastRp.status == RedPacketBubbleStatus.UNOPENED
                    val rpBottomBlessingChanged = prevLastRp != null &&
                        prevLastRp.blessing.isNotBlank() &&
                        lastRp.blessing.isNotBlank() &&
                        prevLastRp.blessing != lastRp.blessing &&
                        lastRp.status == RedPacketBubbleStatus.UNOPENED

                    val confirmedByDraftAction = activeRpDraft.passwordSheetSeen || activeRpDraft.submitClicked
                    val freshPasswordSheetBackedBottom = activeRpDraft.passwordSheetSeen &&
                        lastRp.status == RedPacketBubbleStatus.UNOPENED &&
                        (now - activeRpDraft.armedAtMillis) <= 30_000L &&
                        rpNotPulledDown
                    val liveGrowthConfirmed = rpReplacedTopWithNewBottom ||
                        (rpNotPulledDown && (
                            curRightRpCount > prevRightRpCount ||
                                rpAppendedWhileFull ||
                                rpBottomSwitchedFromOldToUnopened ||
                                rpBottomBlessingChanged
                            ))
                    val newRightRedPacketConfirmed = (canTrustLiveAppend && liveGrowthConfirmed) ||
                        (confirmedByDraftAction && (
                            liveGrowthConfirmed ||
                                freshPasswordSheetBackedBottom ||
                                (rpNotPulledDown && lastRp.status == RedPacketBubbleStatus.UNOPENED && (prev == null || prev.justScrolled || reenteredFromHome || snapshot.justScrolled))
                            ))

                    if (newRightRedPacketConfirmed) {
                        val consumed = draftTracker.consumeRedPacketDraft(resolvedPeer, now)
                        if (consumed != null) {
                            val merchantPeer = resolvedPeer.ifBlank { consumed.peerOrMerchant }.ifBlank { "微信红包" }
                            val noteText = if (lastRp.blessing.isNotBlank()) "微信发红包 · ${lastRp.blessing.take(20)}" else "微信发红包"
                            tryBuildMatch(
                                peer = merchantPeer,
                                amountCents = consumed.amountCents,
                                type = TransactionType.EXPENSE,
                                now = now,
                                reason = "发红包草稿+聊天窗新增微信红包气泡(支出)",
                                accountHint = consumed.accountHint ?: "微信零钱",
                                cardTail = draftTracker.resolveRecentPeerPaymentCardTail(consumed.amountCents, now),
                                customNote = noteText
                            )?.let { match ->
                                emitted.add(match)
                            }
                        }
                    }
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
        reenteredFromHomePeers.clear()
        pendingNotifTriggers.clear()
        recentEmittedAtByKey.clear()
        recentRecordedOutgoingTransfers.clear()
        lastRemittanceVisitMillis = 0L
        lastRemittanceClickMillis = 0L
    }

    private fun isStaleTimeDivider(divider: String?, nowMillis: Long, maxAgeMillis: Long): Boolean {
        if (isHistoricalTimeDivider(divider)) return true
        val dividerMillis = WeChatPayServiceCardTracker.parseTodayDividerMillis(divider, nowMillis, zoneId)
            ?: return false
        return (nowMillis - dividerMillis) > maxAgeMillis
    }

    /**
     * Distinguishes "Peer returned YOUR transfer" (RIGHT original + LEFT reply, or RIGHT EXPIRED/已被退还)
     * from "YOU returned Peer's transfer" (LEFT original + RIGHT reply saying active "已退还").
     */
    private fun isPeerReturnedYourTransferBubble(
        candidate: ChatTransferBubble,
        sortedBubbles: List<ChatTransferBubble>
    ): Boolean {
        val last = sortedBubbles.lastOrNull() ?: return false
        // If bottom-most bubble is RIGHT + REFUNDED (with a LEFT bubble of same amount above it OR active "已退还" text), YOU returned Peer's transfer!
        if (last.side == ChatBubbleSide.RIGHT && last.status == TransferBubbleStatus.REFUNDED) {
            val hasLeftAbove = sortedBubbles.dropLast(1).any {
                it.side == ChatBubbleSide.LEFT && it.amountCents == last.amountCents && it.isRefundedOrExpired()
            }
            if (hasLeftAbove) return false
            // On a RIGHT bubble, active "已退还" (without "被") means YOU sent a return receipt for peer's transfer!
            if (last.rawStatusText.isNotEmpty() && !last.rawStatusText.contains("被")) {
                return false
            }
        }
        // Bottom-most bubble is LEFT + REFUNDED (peer's return reply to your RIGHT transfer) => YES!
        if (candidate.side == ChatBubbleSide.LEFT && candidate.status == TransferBubbleStatus.REFUNDED) {
            return true
        }
        // Your own RIGHT bubble expired or marked passively refunded ("已被退还") => YES!
        if (candidate.side == ChatBubbleSide.RIGHT && candidate.status == TransferBubbleStatus.EXPIRED) {
            return true
        }
        if (candidate.side == ChatBubbleSide.RIGHT && candidate.status == TransferBubbleStatus.REFUNDED) {
            if (candidate.rawStatusText.contains("被")) return true
            val hasLeftReplyBelow = sortedBubbles.any {
                it.topPx > candidate.topPx && it.side == ChatBubbleSide.LEFT && it.amountCents == candidate.amountCents && it.status == TransferBubbleStatus.REFUNDED
            }
            return hasLeftReplyBelow || candidate.rawStatusText.isEmpty()
        }
        return false
    }

    private fun markCooldownSuppressed(peer: String, amountCents: Long, type: TransactionType, now: Long) {
        val dedupKey = "${peer.ifBlank { UNKNOWN_PEER }}|$amountCents|${type.name}"
        recentEmittedAtByKey[dedupKey] = now
    }

    private fun hasMatchingRecordedOutgoingTransfer(peer: String, amountCents: Long): Boolean {
        return recentRecordedOutgoingTransfers.any {
            it.amountCents == amountCents &&
                (it.peerName.isBlank() || peer.isBlank() || peersCompatible(it.peerName, peer))
        }
    }

    private fun consumeRecordedOutgoingTransfer(peer: String, amountCents: Long): Boolean {
        val idx = recentRecordedOutgoingTransfers.indexOfLast {
            it.amountCents == amountCents &&
                (it.peerName.isBlank() || peer.isBlank() || peersCompatible(it.peerName, peer))
        }
        return if (idx >= 0) {
            recentRecordedOutgoingTransfers.removeAt(idx)
            true
        } else {
            false
        }
    }

    private fun tryBuildMatch(
        peer: String,
        amountCents: Long,
        type: TransactionType,
        now: Long,
        reason: String,
        accountHint: String = "微信零钱",
        cardTail: String? = null,
        customNote: String? = null,
        source: CaptureSource = CaptureSource.ACCESSIBILITY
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
            type == TransactionType.REFUND -> "微信转账退还"
            else -> "微信转账"
        }

        val defaultNote = when (type) {
            TransactionType.INCOME -> "微信好友转账收款"
            TransactionType.REFUND -> "微信好友转账退还"
            TransactionType.EXPENSE -> "微信好友转账支出"
            TransactionType.TRANSFER -> "微信转账"
        }

        val originChannel = if (source == CaptureSource.NOTIFICATION) {
            OriginChannels.walletNotif(AccessibilityScreenParser.PACKAGE_WECHAT, "chat_transfer_notif")
        } else {
            OriginChannels.walletChat(AccessibilityScreenParser.PACKAGE_WECHAT)
        }

        val tx = ParsedTransaction(
            amountCents = amountCents,
            type = type,
            platform = PaymentPlatform.WECHAT,
            captureSource = source,
            merchant = merchant,
            accountHint = accountHint,
            note = customNote ?: defaultNote,
            tradeNo = null, // Keep null so official WeChat bill CSV merges and enriches real 28-digit tradeNo!
            cardTail = cardTail,
            occurredAtMillis = now,
            confidence = 0.96f,
            rawSummary = "$reason | $merchant | ¥${"%.2f".format(amountCents / 100.0)}",
            originChannel = originChannel
        )
        return ChatTransferMatch(tx, reason)
    }

    private fun findMatchingTrigger(peer: String): PendingNotifTrigger? {
        val cleanPeer = peer.trim()
        return pendingNotifTriggers.lastOrNull { trigger ->
            trigger.peerName.isBlank() ||
                cleanPeer.isBlank() ||
                peersCompatible(trigger.peerName, cleanPeer)
        }
    }

    private fun consumeMatchingTrigger(peer: String, type: TransactionType) {
        val cleanPeer = peer.trim()
        val idx = pendingNotifTriggers.indexOfLast { trigger ->
            trigger.expectedType == type && (
                trigger.peerName.isBlank() ||
                    cleanPeer.isBlank() ||
                    peersCompatible(trigger.peerName, cleanPeer)
                )
        }
        if (idx >= 0) {
            pendingNotifTriggers.removeAt(idx)
        }
    }

    private fun pruneExpired(now: Long) {
        pendingNotifTriggers.removeAll { now - it.armedAtMillis > NOTIF_TRIGGER_TTL_MS }
        recentRecordedOutgoingTransfers.removeAll { now - it.recordedAtMillis > OUTGOING_PENDING_TTL_MS }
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

    private fun countRefundedBySide(bubbles: List<ChatTransferBubble>, side: ChatBubbleSide): Map<Long, Int> {
        val counts = LinkedHashMap<Long, Int>()
        for (b in bubbles) {
            if (b.side == side && b.isRefundedOrExpired()) {
                counts[b.amountCents] = (counts[b.amountCents] ?: 0) + 1
            }
        }
        return counts
    }

    private fun inferPeerFromBubbles(
        bubbles: List<ChatTransferBubble>,
        redPackets: List<ChatRedPacketBubble>
    ): String {
        bubbles.firstOrNull { it.side == ChatBubbleSide.LEFT && !it.avatarName.isNullOrBlank() }
            ?.avatarName?.trim()?.removeSuffix("头像")
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        redPackets.firstOrNull { it.side == ChatBubbleSide.LEFT && !it.avatarName.isNullOrBlank() }
            ?.avatarName?.trim()?.removeSuffix("头像")
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        return ""
    }

    private fun isNearBottom(
        bubble: ChatTransferBubble,
        allBubbles: List<ChatTransferBubble>,
        screenHeightPx: Int
    ): Boolean {
        if (allBubbles.size <= 2) return true
        val idx = allBubbles.indexOf(bubble)
        // Always trust the bottom-most 2 bubbles in the chat (even in a short chat near top of screen)
        return idx >= allBubbles.size - 2 && (screenHeightPx <= 0 || bubble.bottomPx > 0)
    }

    companion object {
        private const val UNKNOWN_PEER = "__WECHAT_PEER__"
        private const val NOTIF_TRIGGER_TTL_MS = 30 * 60 * 1000L
        private const val OUTGOING_PENDING_TTL_MS = 24 * 60 * 60 * 1000L
        private const val REMITTANCE_RETURN_WINDOW_MS = 35_000L
        private const val SNAPSHOT_STALE_MS = 30 * 60 * 1000L
        private const val LIVE_DIVIDER_MAX_AGE_MS = 30 * 60 * 1000L
        private const val NOTIF_DIVIDER_MAX_AGE_MS = 45 * 60 * 1000L
        private const val DUPLICATE_EMIT_COOLDOWN_MS = 8_000L
        private const val EXTERNAL_DETAIL_DEDUP_MS = 12_000L

        private val GENERIC_PEER_NAMES = setOf(
            "微信转账", "微信支付", "微信收款", "微信转账收款", "微信转账退还", "微信好友转账", "对方", "朋友"
        )

        private fun peersCompatible(a: String, b: String): Boolean {
            val ca = a.trim()
            val cb = b.trim()
            return ca.equals(cb, ignoreCase = true) ||
                ca.contains(cb, ignoreCase = true) ||
                cb.contains(ca, ignoreCase = true)
        }

        fun classifyStatus(token: String): TransferBubbleStatus? {
            val t = token.trim()
            if (t.isEmpty()) return null
            return when {
                t.contains("已过期") || t.contains("过期退还") ->
                    TransferBubbleStatus.EXPIRED
                t.contains("已退还") || t.contains("已被退还") || t.contains("已被对方退还") ||
                    t.contains("对方已退还") || t.contains("朋友已退还") ||
                    t.contains("已退款") || t.contains("退回") ->
                    TransferBubbleStatus.REFUNDED
                t.contains("已被接收") || t.contains("已被收款") || t.contains("已被领取") ||
                    t.contains("已被对方收款") || t.contains("已被对方接收") || t.contains("已被你接收") ||
                    t.contains("对方已收款") || t.contains("对方已收钱") ||
                    t.contains("朋友已收款") || t.contains("朋友已收钱") ||
                    t == "已接收" ->
                    TransferBubbleStatus.ACCEPTED
                t == "已收款" || t == "已收钱" || t.startsWith("已收款") || t.startsWith("已收钱") ||
                    t.contains("你已收款") || t.contains("你已收钱") ->
                    TransferBubbleStatus.RECEIPT
                t == "请收款" || t.contains("请你确认收钱") || t.contains("你发起了一笔转账") ||
                    t.contains("待对方收款") || t.contains("待你收款") || t.contains("待确认收款") ||
                    t.contains("等待收款") || t == "待收款" ->
                    TransferBubbleStatus.PENDING
                else -> null
            }
        }

        fun classifyRedPacketStatus(token: String): RedPacketBubbleStatus? {
            val t = token.trim()
            if (t.isEmpty()) return null
            return when {
                t.contains("已过期") -> RedPacketBubbleStatus.EXPIRED
                t.contains("已领取") || t.contains("已被领完") || t.contains("已领完") -> RedPacketBubbleStatus.CLAIMED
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
            for (rawLine in content.lines().asReversed()) {
                val cleanedLine = rawLine.trim().replace(Regex("""^\[\d+条]\s*"""), "").trim()
                Regex("""^([^:：\n]{1,28}?)\s*[:：]\s*\[转账]""").find(cleanedLine)?.let { m ->
                    val candidate = m.groupValues[1].trim()
                    if (candidate.isNotBlank()) return candidate
                }
            }
            return ""
        }
    }
}
