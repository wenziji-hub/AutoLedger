package com.moneyremember.autoledger.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.moneyremember.autoledger.AutoLedgerApp
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.parser.AccessibilityScreenParser
import com.moneyremember.engine.parser.AmountExtractor
import com.moneyremember.engine.parser.ChatBubbleSide
import com.moneyremember.engine.parser.ChatRoomTransferSnapshot
import com.moneyremember.engine.parser.ChatTransferBubble
import com.moneyremember.engine.parser.WeChatChatTransferTracker
import com.moneyremember.engine.parser.WeChatPayServiceCard
import com.moneyremember.engine.parser.WeChatPayServiceCardTracker
import com.moneyremember.engine.parser.WeChatPayServiceSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

/**
 * Pure-Accessibility capture engine (ZERO OCR, ZERO screenshots) focused on complete 微信零钱 coverage:
 *
 * 1. WeChat 1-on-1 Chat Room (`ChattingMainUI`, peer != 微信支付):
 *    Extracts geometrically positioned transfer bubbles (LEFT/RIGHT via avatar & card coordinates + status)
 *    for real-time friend transfer INCOME & EXPENSE capture with zero false positives on old history.
 * 2. WeChat Pay Service Account Chat (`ChattingMainUI`, peer == 微信支付 / 微信收款助手):
 *    Extracts native voucher cards (`微信支付凭证`, `收款到账通知`, `扣费凭证`, `退款到账通知`, `零钱提现到账`)
 *    covering QR scan pay, barcode pay, QR receive, mini-programs, auto-debits, and refunds.
 * 3. Deep Traversal (`maxDepth = 48`, `maxNodes = 600`) for Payment Results, Red Packets, QR Receipt Pages,
 *    Wallet Balance Pages, and 「零钱明细」 Incremental Sync Pages.
 */
class AutoLedgerAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var trailingScanRunnable: Runnable? = null
    private var lastScanExecAtMillis: Long = 0L
    private var lastScreenHash: Int = 0
    private var lastHashAtMillis: Long = 0L
    private var lastChatScrollAtMillis: Long = 0L

    @Volatile
    private var currentActivityPackage: String = ""

    @Volatile
    private var currentActivityClass: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        _isConnected.value = true
        CaptureGuardService.start(applicationContext)
        PaymentNotificationListenerService.requestRebindSafe(applicationContext)
    }

    override fun onInterrupt() {
        clearPendingCallbacks()
    }

    override fun onDestroy() {
        super.onDestroy()
        _isConnected.value = false
        clearPendingCallbacks()
        CaptureGuardService.refreshNotification(applicationContext)
        CaptureGuardService.postServiceInterruptedAlert(applicationContext, "无障碍服务")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg !in AccessibilityScreenParser.SUPPORTED_PACKAGES) return

        val rawClass = event.className?.toString().orEmpty()
        val now = System.currentTimeMillis()

        // Track actual Activity class name whenever a new Activity window opens
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && isLikelyActivityClass(rawClass)) {
            currentActivityPackage = pkg
            currentActivityClass = rawClass

            if (pkg == AccessibilityScreenParser.PACKAGE_WECHAT && isWeChatRemittanceDetailActivity(rawClass)) {
                AutoLedgerApp.instance.captureCoordinator.onWeChatRemittancePageVisited(clickedInside = false)
            }
        }

        val effectiveClass = if (currentActivityPackage == pkg && currentActivityClass.isNotBlank()) {
            currentActivityClass
        } else {
            rawClass
        }

        // 1. Immediate capture of in-app Toast / notification banners
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val eventTexts = event.text?.mapNotNull { it?.toString()?.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            if (eventTexts.isNotEmpty()) {
                AutoLedgerApp.instance.captureCoordinator.onNotificationReceived(
                    RawNotificationEvent(
                        packageName = pkg,
                        title = "应用内通知",
                        content = eventTexts.joinToString(" "),
                        timestampMillis = now
                    )
                )
            }
            return
        }

        // 2. Track scrolling inside WeChat chat rooms so scrolling old history NEVER triggers false positives
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            if (pkg == AccessibilityScreenParser.PACKAGE_WECHAT && isWeChatChatRoomActivity(effectiveClass)) {
                lastChatScrollAtMillis = now
                scheduleThrottledScan(pkg, effectiveClass, null)
            }
            return
        }

        // 3. Track clicks inside WeChat RemittanceDetailUI (e.g. tapping "收款") so returning to chat captures immediately
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            if (pkg == AccessibilityScreenParser.PACKAGE_WECHAT && isWeChatRemittanceDetailActivity(effectiveClass)) {
                AutoLedgerApp.instance.captureCoordinator.onWeChatRemittancePageVisited(clickedInside = true)
            }
            return
        }

        // 4. Ignore unrelated Activities (chat list, transfer amount input, Moments, settings, mini-programs)
        if (isBlockedNonPaymentActivity(effectiveClass)) {
            return
        }

        // 5. Window opened -> multi-stage scan to catch async Kinda / WebView layouts (e.g. UIPageFragmentActivity, 零钱明细)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 240L)
            if (pkg == AccessibilityScreenParser.PACKAGE_WECHAT) {
                if (isWeChatChatRoomActivity(effectiveClass)) {
                    mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 750L)
                } else if (isWeChatAsyncPayOrWalletActivity(effectiveClass)) {
                    mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 800L)
                    mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 1600L)
                }
            }
            return
        }

        // 6. Leading + trailing throttle for live content updates
        val sourceCopy = runCatching { event.source }.getOrNull()
        scheduleThrottledScan(pkg, effectiveClass, sourceCopy)
    }

    private fun scheduleThrottledScan(
        pkg: String,
        effectiveClass: String,
        sourceCopy: AccessibilityNodeInfo?
    ) {
        val now = System.currentTimeMillis()
        if (now - lastScanExecAtMillis >= 350L) {
            lastScanExecAtMillis = now
            scanVisibleWindows(pkg, effectiveClass, sourceCopy)
        } else {
            sourceCopy?.let { recycleSafely(it) }
            trailingScanRunnable?.let { mainHandler.removeCallbacks(it) }
            val task = Runnable {
                lastScanExecAtMillis = System.currentTimeMillis()
                scanVisibleWindows(pkg, effectiveClass, null)
            }
            trailingScanRunnable = task
            mainHandler.postDelayed(task, 320L)
        }
    }

    private fun scanVisibleWindows(
        packageName: String,
        activityClass: String,
        eventSource: AccessibilityNodeInfo?
    ) {
        val activeClass = if (currentActivityPackage == packageName && currentActivityClass.isNotBlank()) {
            currentActivityClass
        } else {
            activityClass
        }

        if (isBlockedNonPaymentActivity(activeClass)) {
            eventSource?.let { recycleSafely(it) }
            return
        }

        val roots = collectTargetRoots(packageName, eventSource)
        if (roots.isEmpty()) return

        val now = System.currentTimeMillis()

        try {
            // Route A: WeChat Chat Room (`ChattingMainUI`)
            // Automatically distinguishes 「微信支付 / 微信收款助手」 voucher cards from 1-on-1 friend transfer bubbles!
            if (packageName == AccessibilityScreenParser.PACKAGE_WECHAT && isWeChatChatRoomActivity(activeClass)) {
                val dm = resources.displayMetrics
                val screenW = dm.widthPixels.coerceAtLeast(720)
                val screenH = dm.heightPixels.coerceAtLeast(1280)
                val justScrolled = (now - lastChatScrollAtMillis) < 1_500L

                val nodes = ArrayList<PositionedNode>(240)
                for (root in roots) {
                    if (nodes.size >= 420) break
                    collectPositionedNodes(root, nodes, screenW, screenH, depth = 0, maxDepth = 40, maxNodes = 420)
                }

                val peerName = extractChatPeerName(nodes, screenW, screenH)

                if (WeChatPayServiceCardTracker.isServiceChatTitle(peerName)) {
                    val (serviceSnapshot, rawDebug) = extractWeChatPayServiceCards(
                        serviceName = peerName,
                        nodes = nodes,
                        screenWidth = screenW,
                        screenHeight = screenH,
                        timestampMillis = now,
                        justScrolled = justScrolled
                    )
                    val cardHash = (
                        "SVC|" + serviceSnapshot.serviceName + "|" + serviceSnapshot.justScrolled + "|" +
                            serviceSnapshot.cards.joinToString(";") { "${it.cardTitle}:${it.tokens.take(5).joinToString(",")}:${it.timeDividerAbove}" }
                        ).hashCode()
                    if (cardHash != lastScreenHash || (now - lastHashAtMillis) >= 3_500L) {
                        lastScreenHash = cardHash
                        lastHashAtMillis = now
                        AutoLedgerApp.instance.captureCoordinator.onWeChatPayServiceCardsCaptured(serviceSnapshot, rawDebug)
                    }
                } else {
                    val (snapshot, rawDebug) = extractWeChatChatTransferSnapshot(
                        peerName = peerName,
                        nodes = nodes,
                        screenWidth = screenW,
                        screenHeight = screenH,
                        timestampMillis = now,
                        justScrolled = justScrolled
                    )
                    val chatFingerprint = (
                        "CHAT|" + snapshot.peerName + "|" + snapshot.justScrolled + "|" +
                            snapshot.bubbles.joinToString(";") { "${it.side}:${it.status}:${it.amountCents}:${it.topPx / 40}" }
                        ).hashCode()
                    if (chatFingerprint != lastScreenHash || (now - lastHashAtMillis) >= 3_500L) {
                        lastScreenHash = chatFingerprint
                        lastHashAtMillis = now
                        AutoLedgerApp.instance.captureCoordinator.onWeChatChatSnapshotCaptured(snapshot, rawDebug)
                    }
                }
                return
            }

            // Route B: Payment results, red packets, QR receipts, bill details, wallet balance & 「零钱明细」 pages
            val collectedTexts = ArrayList<String>(160)
            for (root in roots) {
                if (collectedTexts.size >= 600) break
                collectNodeTexts(root, collectedTexts, depth = 0, maxDepth = 48, maxNodes = 600)
            }

            if (collectedTexts.size >= 2) {
                val fingerprint = (packageName + "|" + activeClass + "|" + collectedTexts.joinToString("|")).hashCode()
                val recentlySeenSameTree = (fingerprint == lastScreenHash && (now - lastHashAtMillis) < 5_000L)
                if (!recentlySeenSameTree) {
                    lastScreenHash = fingerprint
                    lastHashAtMillis = now
                    AutoLedgerApp.instance.captureCoordinator.onAccessibilityScreenCaptured(
                        RawAccessibilityEvent(
                            packageName = packageName,
                            className = activeClass,
                            screenTexts = collectedTexts,
                            timestampMillis = now
                        )
                    )
                }
            } else if (packageName == AccessibilityScreenParser.PACKAGE_WECHAT && isWeChatAsyncPayOrWalletActivity(activeClass)) {
                val emptyHash = ("EMPTY|" + activeClass + "|" + collectedTexts.size).hashCode()
                if (emptyHash != lastScreenHash || (now - lastHashAtMillis) >= 4_000L) {
                    lastScreenHash = emptyHash
                    lastHashAtMillis = now
                    AutoLedgerApp.instance.captureCoordinator.onEmptyPaymentAccessibilityNodes(activeClass, collectedTexts)
                }
            }
        } finally {
            roots.forEach { recycleSafely(it) }
        }
    }

    private fun collectTargetRoots(
        packageName: String,
        eventSource: AccessibilityNodeInfo?
    ): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()

        rootInActiveWindow?.let { activeRoot ->
            if (activeRoot.packageName?.toString() == packageName) {
                roots.add(activeRoot)
            } else {
                recycleSafely(activeRoot)
            }
        }

        if (eventSource != null) {
            var cur: AccessibilityNodeInfo? = eventSource
            var guard = 0
            while (cur?.parent != null && guard < 36) {
                val p = cur.parent
                if (cur !== eventSource) recycleSafely(cur)
                cur = p
                guard++
            }
            if (cur != null && cur.packageName?.toString() == packageName && roots.none { it == cur }) {
                roots.add(cur)
            } else if (cur != null && cur !== eventSource) {
                recycleSafely(cur)
            }
        }

        runCatching {
            windows?.forEach { win ->
                val root = win.root ?: return@forEach
                val winPkg = root.packageName?.toString()
                if (winPkg == packageName && roots.none { it == root }) {
                    roots.add(root)
                } else if (roots.none { it == root }) {
                    recycleSafely(root)
                }
            }
        }

        return roots
    }

    private data class PositionedNode(
        val text: String,
        val rect: Rect,
        val isAvatar: Boolean,
        val cardCenterX: Int?
    )

    private fun extractChatPeerName(
        nodes: List<PositionedNode>,
        screenWidth: Int,
        screenHeight: Int
    ): String {
        val headerPeer = nodes
            .filter {
                !it.isAvatar &&
                    it.rect.top in (screenHeight * 0.025).toInt()..(screenHeight * 0.13).toInt() &&
                    it.rect.left > (screenWidth * 0.08).toInt() &&
                    it.rect.right < (screenWidth * 0.86).toInt() &&
                    it.text.length in 1..28 &&
                    !it.text.matches(Regex("""^\d+$""")) &&
                    it.text !in headerNoiseTokens
            }
            .minByOrNull { abs(it.rect.centerX() - screenWidth / 2) }
            ?.text

        val leftAvatarPeer = nodes
            .firstOrNull { it.isAvatar && it.rect.centerX() < (screenWidth * 0.35).toInt() }
            ?.text?.removeSuffix("头像")?.trim()

        return headerPeer?.takeIf { it.isNotBlank() } ?: leftAvatarPeer.orEmpty()
    }

    private fun extractWeChatPayServiceCards(
        serviceName: String,
        nodes: List<PositionedNode>,
        screenWidth: Int,
        screenHeight: Int,
        timestampMillis: Long,
        justScrolled: Boolean
    ): Pair<WeChatPayServiceSnapshot, String> {
        val chatTopMin = (screenHeight * 0.10).toInt()
        val chatBottomMax = (screenHeight * 0.90).toInt()

        val sortedChatNodes = nodes
            .filter { !it.isAvatar && it.rect.top >= chatTopMin && it.rect.bottom <= chatBottomMax }
            .sortedWith(compareBy<PositionedNode> { it.rect.top }.thenBy { it.rect.left })

        val cards = mutableListOf<WeChatPayServiceCard>()
        var currentDivider: String? = null
        var currentCardTitle: String? = null
        var currentCardDivider: String? = null
        var currentCardTokens = mutableListOf<String>()

        fun flushCurrentCard() {
            val title = currentCardTitle ?: return
            if (currentCardTokens.size >= 2) {
                cards.add(
                    WeChatPayServiceCard(
                        cardTitle = title,
                        tokens = currentCardTokens.toList(),
                        timeDividerAbove = currentCardDivider
                    )
                )
            }
            currentCardTitle = null
            currentCardTokens = mutableListOf()
        }

        for (node in sortedChatNodes) {
            val t = node.text.trim()
            if (abs(node.rect.centerX() - screenWidth / 2) < (screenWidth * 0.28).toInt() &&
                WeChatChatTransferTracker.isWeChatTimeDivider(t)
            ) {
                flushCurrentCard()
                currentDivider = t
                continue
            }

            if (WeChatPayServiceCardTracker.isCardHeaderToken(t)) {
                flushCurrentCard()
                currentCardTitle = t
                currentCardDivider = currentDivider
                currentCardTokens.add(t)
                continue
            }

            if (currentCardTitle != null) {
                currentCardTokens.add(t)
            }
        }
        flushCurrentCard()

        val snapshot = WeChatPayServiceSnapshot(
            serviceName = serviceName,
            cards = cards,
            timestampMillis = timestampMillis,
            justScrolled = justScrolled
        )

        val debugSummary = buildString {
            append("svc=").append(serviceName)
            if (justScrolled) append(" [SCROLLED]")
            append(" | cards=").append(cards.size)
            cards.lastOrNull()?.let { c ->
                append(" | last=[").append(c.timeDividerAbove.orEmpty()).append(" ")
                    .append(c.tokens.take(8).joinToString(" / ")).append("]")
            }
        }

        return Pair(snapshot, debugSummary)
    }

    private fun extractWeChatChatTransferSnapshot(
        peerName: String,
        nodes: List<PositionedNode>,
        screenWidth: Int,
        screenHeight: Int,
        timestampMillis: Long,
        justScrolled: Boolean
    ): Pair<ChatRoomTransferSnapshot, String> {
        val chatTopMin = (screenHeight * 0.10).toInt()
        val chatBottomMax = (screenHeight * 0.90).toInt()

        val timeDividers = nodes
            .filter {
                !it.isAvatar &&
                    it.rect.top >= chatTopMin &&
                    it.rect.bottom <= chatBottomMax &&
                    abs(it.rect.centerX() - screenWidth / 2) < (screenWidth * 0.28).toInt() &&
                    WeChatChatTransferTracker.isWeChatTimeDivider(it.text)
            }
            .sortedBy { it.rect.top }

        val avatars = nodes.filter {
            it.isAvatar && it.rect.top >= chatTopMin && it.rect.bottom <= chatBottomMax
        }

        val chatNodes = nodes.filter {
            !it.isAvatar && it.rect.top >= chatTopMin && it.rect.bottom <= chatBottomMax
        }

        val transferFooters = chatNodes.filter {
            (it.text == "转账" || it.text == "微信转账") && it.rect.width() < (screenWidth * 0.55).toInt()
        }.sortedBy { it.rect.top }

        val bubbles = mutableListOf<ChatTransferBubble>()
        val maxBubbleHeight = (screenHeight * 0.20).toInt()
        val maxHorizontalShift = (screenWidth * 0.48).toInt()

        for (footer in transferFooters) {
            val amountPair = chatNodes
                .filter { n ->
                    n.rect.bottom <= footer.rect.bottom + 20 &&
                        footer.rect.bottom - n.rect.top in 1..maxBubbleHeight &&
                        abs(n.rect.left - footer.rect.left) <= maxHorizontalShift &&
                        (n.text.contains("¥") || n.text.contains("￥"))
                }
                .mapNotNull { n ->
                    AmountExtractor.extractStandaloneAmountCents(n.text)?.let { cents -> Pair(n, cents) }
                }
                .minByOrNull { abs(footer.rect.top - it.first.rect.bottom) }
                ?: continue

            val (amountNode, amountCents) = amountPair
            val bubbleTop = minOf(amountNode.rect.top, footer.rect.top)
            val bubbleBottom = maxOf(amountNode.rect.bottom, footer.rect.bottom)

            val statusMatch = chatNodes
                .filter { n ->
                    n.rect.top >= bubbleTop - 36 &&
                        n.rect.bottom <= bubbleBottom + 36 &&
                        abs(n.rect.left - footer.rect.left) <= maxHorizontalShift
                }
                .mapNotNull { n ->
                    WeChatChatTransferTracker.classifyStatus(n.text)?.let { st -> Pair(n, st) }
                }
                .minByOrNull { abs(it.first.rect.centerY() - ((amountNode.rect.centerY() + footer.rect.centerY()) / 2)) }
                ?: continue

            val status = statusMatch.second

            val rowAvatar = avatars
                .filter { av -> av.rect.top <= bubbleBottom + 50 && av.rect.bottom >= bubbleTop - 50 }
                .minByOrNull { av -> abs(av.rect.centerY() - ((bubbleTop + bubbleBottom) / 2)) }

            val side = when {
                rowAvatar != null -> if (rowAvatar.rect.centerX() < screenWidth / 2) ChatBubbleSide.LEFT else ChatBubbleSide.RIGHT
                footer.cardCenterX != null -> if (footer.cardCenterX < screenWidth / 2) ChatBubbleSide.LEFT else ChatBubbleSide.RIGHT
                amountNode.cardCenterX != null -> if (amountNode.cardCenterX < screenWidth / 2) ChatBubbleSide.LEFT else ChatBubbleSide.RIGHT
                else -> if (footer.rect.left < (screenWidth * 0.25).toInt()) ChatBubbleSide.LEFT else ChatBubbleSide.RIGHT
            }

            val nearestDivider = timeDividers.lastOrNull { it.rect.bottom <= bubbleTop + 16 }?.text

            if (bubbles.none { abs(it.topPx - bubbleTop) < 50 && it.amountCents == amountCents && it.status == status }) {
                bubbles.add(
                    ChatTransferBubble(
                        side = side,
                        status = status,
                        amountCents = amountCents,
                        topPx = bubbleTop,
                        bottomPx = bubbleBottom,
                        timeDividerAbove = nearestDivider,
                        avatarName = rowAvatar?.text?.removeSuffix("头像")
                    )
                )
            }
        }

        val snapshot = ChatRoomTransferSnapshot(
            peerName = peerName,
            bubbles = bubbles.sortedBy { it.topPx },
            timestampMillis = timestampMillis,
            screenHeightPx = screenHeight,
            justScrolled = justScrolled
        )

        val debugSummary = buildString {
            append("peer=").append(peerName.ifBlank { "?" })
            if (justScrolled) append(" [SCROLLED]")
            append(" | ")
            if (bubbles.isEmpty()) {
                append("no-transfer-bubbles")
            } else {
                append(
                    bubbles.joinToString(" ; ") { b ->
                        val div = b.timeDividerAbove?.let { "@$it " }.orEmpty()
                        "${div}${b.side.name} ${b.status.name} ¥${"%.2f".format(b.amountCents / 100.0)}"
                    }
                )
            }
        }

        return Pair(snapshot, debugSummary)
    }

    private fun collectPositionedNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<PositionedNode>,
        screenWidth: Int,
        screenHeight: Int,
        depth: Int,
        maxDepth: Int,
        maxNodes: Int
    ) {
        if (node == null || depth > maxDepth || out.size >= maxNodes) return

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val label = when {
            text.isNotEmpty() -> text
            desc.isNotEmpty() && desc.length <= 160 -> desc
            else -> ""
        }

        if (label.isNotEmpty()) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0 && rect.bottom > 0 && rect.top < screenHeight) {
                val isAvatar = desc.endsWith("头像") || text.endsWith("头像")
                val cardCenterX = if (label == "转账" || label == "微信转账" || label.contains("¥") || label.contains("￥")) {
                    findEnclosingBubbleCardCenterX(node, screenWidth, screenHeight)
                } else {
                    null
                }
                out.add(PositionedNode(label, rect, isAvatar, cardCenterX))
            }
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (out.size >= maxNodes) break
            val child = node.getChild(i) ?: continue
            try {
                collectPositionedNodes(child, out, screenWidth, screenHeight, depth + 1, maxDepth, maxNodes)
            } finally {
                recycleSafely(child)
            }
        }
    }

    private fun findEnclosingBubbleCardCenterX(
        node: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int
    ): Int? {
        var cur: AccessibilityNodeInfo? = runCatching { node.parent }.getOrNull()
        var step = 0
        var bestCenterX: Int? = null
        val rect = Rect()
        while (cur != null && step < 5) {
            cur.getBoundsInScreen(rect)
            val wRatio = rect.width().toFloat() / screenWidth.toFloat()
            val hRatio = rect.height().toFloat() / screenHeight.toFloat()
            if (wRatio in 0.40f..0.78f && hRatio in 0.05f..0.24f) {
                bestCenterX = rect.centerX()
            }
            val next = runCatching { cur.parent }.getOrNull()
            recycleSafely(cur)
            cur = next
            step++
        }
        cur?.let { recycleSafely(it) }
        return bestCenterX
    }

    private fun isWeChatChatRoomActivity(className: String): Boolean {
        val simple = className.substringAfterLast('.').lowercase()
        return simple == "chattingmainui" || simple == "chattingui"
    }

    private fun isWeChatRemittanceDetailActivity(className: String): Boolean {
        val simple = className.substringAfterLast('.').lowercase()
        return simple == "remittancedetailui" ||
            simple == "remittanceresultui" ||
            simple == "remittanceresultnewui" ||
            simple == "uipagefragmentactivity"
    }

    private fun isWeChatAsyncPayOrWalletActivity(className: String): Boolean {
        val simple = className.substringAfterLast('.').lowercase()
        val full = className.lowercase()
        return simple == "uipagefragmentactivity" ||
            simple == "walletorderinfonewui" ||
            simple == "walletorderinfoui" ||
            simple == "walletpayui" ||
            simple == "collectmainui" ||
            simple == "luckymoneydetailui" ||
            simple == "remittancedetailui" ||
            full.contains("walletbalance") ||
            full.contains("walletindex") ||
            full.contains("mallindex") ||
            full.contains("webview")
    }

    private fun isBlockedNonPaymentActivity(className: String): Boolean {
        val simple = className.substringAfterLast('.').lowercase()
        val full = className.lowercase()
        return simple.isEmpty() ||
            simple == "launcherui" ||
            simple == "remittanceui" ||
            simple == "remittanceadapterui" ||
            simple == "remittancebaseui" ||
            simple == "remittanceosui" ||
            full.contains("snstimeline") ||
            full.contains("gallery") ||
            full.contains("album") ||
            full.contains("video") ||
            full.contains("voip") ||
            full.contains("contact") ||
            full.contains("setting") ||
            full.contains("search") ||
            full.contains("appbrand")
    }

    private fun isLikelyActivityClass(className: String): Boolean {
        if (className.isBlank()) return false
        if (className.startsWith("android.widget.") || className.startsWith("android.view.")) return false
        if (className.startsWith("androidx.") || className.startsWith("android.app.")) return false
        val simple = className.substringAfterLast('.')
        if (simple.length <= 3) return false
        return className.contains(".") && (
            simple.endsWith("UI") ||
                simple.endsWith("Activity") ||
                className.contains(".ui.")
            )
    }

    private fun collectNodeTexts(
        node: AccessibilityNodeInfo?,
        out: MutableList<String>,
        depth: Int,
        maxDepth: Int,
        maxNodes: Int
    ) {
        if (node == null || depth > maxDepth || out.size >= maxNodes) return

        val text = node.text?.toString()?.trim()
        if (!text.isNullOrEmpty()) {
            out.add(text)
        }
        val contentDesc = node.contentDescription?.toString()?.trim()
        if (!contentDesc.isNullOrEmpty() && contentDesc != text && contentDesc.length <= 400) {
            out.add(contentDesc)
        }
        if (text.isNullOrEmpty() && contentDesc.isNullOrEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val stateDesc = node.stateDescription?.toString()?.trim()
            if (!stateDesc.isNullOrEmpty() && stateDesc.length <= 200) {
                out.add(stateDesc)
            }
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (out.size >= maxNodes) break
            val child = node.getChild(i) ?: continue
            try {
                collectNodeTexts(child, out, depth + 1, maxDepth, maxNodes)
            } finally {
                recycleSafely(child)
            }
        }
    }

    private fun clearPendingCallbacks() {
        mainHandler.removeCallbacksAndMessages(null)
        trailingScanRunnable = null
    }

    @Suppress("DEPRECATION")
    private fun recycleSafely(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { node.recycle() }
        }
    }

    companion object {
        private val headerNoiseTokens = setOf(
            "返回", "聊天信息", "更多", "语音", "表情", "微信", "通讯录", "发现", "我", "发送", "切换到按住说话"
        )

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected
    }
}
