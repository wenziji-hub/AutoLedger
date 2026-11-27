package com.moneyremember.engine.parser

import kotlin.math.abs

data class ScreenNodeInfo(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val isAvatar: Boolean = false,
    val cardCenterX: Int? = null,
    val isVisibleToUser: Boolean = true,
    val className: String = ""
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

enum class LauncherScreenMode {
    HOME_TABS,
    FRIEND_OR_GROUP_CHAT,
    PAY_SERVICE_CHAT,
    OTHER_UNKNOWN
}

data class ClassifiedWeChatScreen(
    val mode: LauncherScreenMode,
    val peerName: String,
    val visibleNodes: List<ScreenNodeInfo>
)

/**
 * Pure-Kotlin (100% unit-testable) geometric screen classifier & bubble/card extractor
 * for WeChat 8.0.x `LauncherUI` (which hosts `ChattingUIFragment` for 90%+ of chats!)
 * and standalone `ChattingUI`.
 */
object WeChatScreenLayoutExtractor {

    private val headerNoiseTokens = setOf(
        "返回", "聊天信息", "群聊信息", "更多", "更多信息", "设置", "服务详情",
        "语音", "表情", "微信", "通讯录", "发现", "我", "发送", "切换到按住说话",
        "按住 说话", "按住说话", "更多功能按钮", "更多功能按钮，已折叠", "更多功能按钮，已展开",
        "切换到键盘", "对方正在输入...", "已送达", "淘", "静音", "扬声器"
    )

    private val strictChatInputMarkers = setOf(
        "切换到按住说话", "按住 说话", "按住说话", "切换到键盘",
        "更多功能按钮", "更多功能按钮，已折叠", "更多功能按钮，已展开"
    )

    private val bottomOnlyChatInputMarkers = setOf(
        "语音", "表情", "发送"
    )

    private val strictServiceFooterMarkers = setOf(
        "我的账单", "支付服务", "收款小账本", "常见问题", "支付管理", "服务中心"
    )

    private val mainTabLabels = setOf("通讯录", "发现", "我")
    private val weChatUnreadTitleRegex = Regex("""^微信[（(]\d+\+?[)）]$""")

    fun classifyWeChatChatOrLauncher(
        nodes: List<ScreenNodeInfo>,
        screenWidth: Int,
        screenHeight: Int,
        isExplicitChatActivity: Boolean = false
    ): ClassifiedWeChatScreen {
        val inBounds = nodes.filter {
            it.width > 0 && it.height > 0 && it.bottom > 0 && it.top < screenHeight
        }
        val visible = inBounds.filter { it.isVisibleToUser }.ifEmpty { inBounds }
        if (visible.isEmpty()) {
            return ClassifiedWeChatScreen(LauncherScreenMode.OTHER_UNKNOWN, "", emptyList())
        }

        val bottomZoneTop = (screenHeight * 0.84).toInt()
        val topZoneBottom = (screenHeight * 0.16).toInt()

        val bottomLabels = visible
            .filter { !it.isAvatar && it.top >= bottomZoneTop }
            .map { it.text.trim() }
            .toSet()

        val topLabels = visible
            .filter { !it.isAvatar && it.top < topZoneBottom }
            .map { it.text.trim() }
            .toSet()

        val hasMainTabs = bottomLabels.count { it in mainTabLabels } >= 2

        val hasChatInputBar = visible.any { n ->
            !n.isAvatar && (
                (n.top >= (screenHeight * 0.35).toInt() && (n.text.trim() in strictChatInputMarkers || n.className.endsWith("EditText"))) ||
                    (n.top >= bottomZoneTop && n.text.trim() in bottomOnlyChatInputMarkers)
                )
        }
        val hasServiceFooter = bottomLabels.any { it in strictServiceFooterMarkers }
        val hasBackButton = topLabels.any { it == "返回" || it.startsWith("返回") }
        val hasChatActionButton = topLabels.any {
            it == "聊天信息" || it == "群聊信息" || it == "更多" || it == "服务详情" || it == "设置"
        }
        val hasChatHeader = hasBackButton && hasChatActionButton

        // Home tab screen (`LauncherUI` main tabs: 微信/通讯录/发现/我): NEVER treat as a chat room!
        if (!isExplicitChatActivity && hasMainTabs && !hasChatInputBar && !hasChatHeader && !hasServiceFooter) {
            return ClassifiedWeChatScreen(LauncherScreenMode.HOME_TABS, "", visible)
        }

        val hasChatAvatars = visible.any { it.isAvatar }
        val hasServiceCardHeader = visible.any { n ->
            !n.isAvatar && n.top >= (screenHeight * 0.08).toInt() &&
                n.text.lines().any { line -> WeChatPayServiceCardTracker.isCardHeaderToken(line) }
        }

        val isChatRoom = isExplicitChatActivity ||
            hasChatInputBar ||
            hasChatHeader ||
            hasServiceFooter ||
            hasChatAvatars ||
            (!hasMainTabs && hasServiceCardHeader)

        if (!isChatRoom) {
            return ClassifiedWeChatScreen(LauncherScreenMode.OTHER_UNKNOWN, "", visible)
        }

        val peerName = extractChatPeerName(visible, screenWidth, screenHeight)
        val isServiceChat = WeChatPayServiceCardTracker.isServiceChatTitle(peerName) ||
            (!hasChatInputBar && !hasChatAvatars && (hasServiceFooter || hasServiceCardHeader))

        return if (isServiceChat) {
            ClassifiedWeChatScreen(
                mode = LauncherScreenMode.PAY_SERVICE_CHAT,
                peerName = peerName.ifBlank { "微信支付" },
                visibleNodes = visible
            )
        } else {
            ClassifiedWeChatScreen(
                mode = LauncherScreenMode.FRIEND_OR_GROUP_CHAT,
                peerName = peerName,
                visibleNodes = visible
            )
        }
    }

    fun extractChatPeerName(
        nodes: List<ScreenNodeInfo>,
        screenWidth: Int,
        screenHeight: Int
    ): String {
        // Anchor vertical band tightly to actual ActionBar buttons ("返回"/"聊天信息"/"群聊信息"/"更多"/"设置")
        // so background MainTabUI chat list rows (e.g. "微信支付" at y=260..330) or top chat messages NEVER pollute the title!
        val actionBarButtons = nodes.filter { n ->
            !n.isAvatar &&
                n.top >= (screenHeight * 0.02).toInt() &&
                n.top <= (screenHeight * 0.13).toInt() &&
                (n.text.trim() == "返回" || n.text.trim().startsWith("返回") ||
                    n.text.trim() == "聊天信息" || n.text.trim() == "群聊信息" ||
                    n.text.trim() == "更多" || n.text.trim() == "服务详情" || n.text.trim() == "设置")
        }
        val headerTopMin = actionBarButtons.minOfOrNull { (it.top - 24).coerceAtLeast(0) }
            ?: (screenHeight * 0.03).toInt()
        val headerBottomMax = actionBarButtons.maxOfOrNull { it.bottom + 24 }
            ?: (screenHeight * 0.115).toInt()

        val headerCandidates = nodes
            .filter { n ->
                val t = n.text.trim()
                !n.isAvatar &&
                    n.top >= headerTopMin &&
                    n.bottom <= headerBottomMax &&
                    n.left >= (screenWidth * 0.07).toInt() &&
                    n.right <= (screenWidth * 0.88).toInt() &&
                    t.length in 1..30 &&
                    t !in headerNoiseTokens &&
                    !weChatUnreadTitleRegex.matches(t) &&
                    !t.matches(Regex("""^\(?\d{1,4}\)?$""")) && // ignore unread badge "(3)" or "99"
                    !t.matches(Regex("""^\d{1,2}:\d{2}$""")) && // ignore status bar clock
                    !t.contains("KB/s") &&
                    !t.contains("MB/s") &&
                    !t.endsWith("%")
            }

        // Only prefer a service title if it sits inside the exact ActionBar band AND no chat-specific "聊天信息"/"群聊信息" button exists
        val hasFriendOrGroupAction = actionBarButtons.any { it.text.trim() == "聊天信息" || it.text.trim() == "群聊信息" }
        if (!hasFriendOrGroupAction) {
            val serviceMatch = headerCandidates.firstOrNull { WeChatPayServiceCardTracker.isServiceChatTitle(it.text) }
            if (serviceMatch != null) return serviceMatch.text.trim()
        }

        val headerPeer = headerCandidates
            .sortedWith(
                compareBy<ScreenNodeInfo> {
                    // Prefer nodes inside ActionBar band (top >= 4% of screen height) over status bar noise
                    if (it.top >= (screenHeight * 0.04).toInt()) 0 else 1
                }.thenBy {
                    // Prefer left-to-center ActionBar title
                    abs(it.left - (screenWidth * 0.14).toInt())
                }
            )
            .firstOrNull()
            ?.text
            ?.trim()

        val leftAvatarPeer = nodes
            .firstOrNull { it.isAvatar && it.centerX < (screenWidth * 0.35).toInt() }
            ?.text?.removeSuffix("头像")?.trim()

        return headerPeer?.takeIf { it.isNotBlank() } ?: leftAvatarPeer.orEmpty()
    }

    fun extractChatRoomSnapshot(
        peerName: String,
        nodes: List<ScreenNodeInfo>,
        screenWidth: Int,
        screenHeight: Int,
        timestampMillis: Long,
        justScrolled: Boolean
    ): Pair<ChatRoomTransferSnapshot, String> {
        val (chatTopMin, chatBottomMax) = resolveChatContentBounds(nodes, screenHeight, isServiceChat = false)

        val timeDividers = nodes
            .filter {
                !it.isAvatar &&
                    it.top >= chatTopMin &&
                    it.bottom <= chatBottomMax &&
                    abs(it.centerX - screenWidth / 2) < (screenWidth * 0.30).toInt() &&
                    WeChatChatTransferTracker.isWeChatTimeDivider(it.text)
            }
            .sortedBy { it.top }

        val avatars = nodes.filter {
            it.isAvatar && it.top >= chatTopMin - 20 && it.bottom <= chatBottomMax + 20
        }

        val chatNodes = nodes.filter {
            !it.isAvatar && it.top >= chatTopMin && it.bottom <= chatBottomMax
        }

        val maxBubbleHeight = (screenHeight * 0.22).toInt()
        val maxHorizontalShift = (screenWidth * 0.52).toInt()

        // ---- 1. Extract Transfer Bubbles (including custom-remark PENDING bubbles!) ----
        val transferFooters = chatNodes.filter {
            val t = it.text.trim()
            (t == "转账" || t == "微信转账") && it.width < (screenWidth * 0.55).toInt()
        }.sortedBy { it.top }

        val bubbles = mutableListOf<ChatTransferBubble>()
        val usedAmountNodes = HashSet<ScreenNodeInfo>()

        for (footer in transferFooters) {
            val amountPair = findBubbleAmountNode(chatNodes, footer, maxBubbleHeight, maxHorizontalShift, usedAmountNodes)
                ?: continue
            val (amountNode, amountCents) = amountPair
            usedAmountNodes.add(amountNode)

            val bubbleTop = minOf(amountNode.top, footer.top)
            val bubbleBottom = maxOf(amountNode.bottom, footer.bottom)
            val prevBubbleBottom = bubbles.lastOrNull()?.bottomPx ?: chatTopMin
            val interiorTopMin = maxOf(prevBubbleBottom, footer.bottom - maxBubbleHeight)

            val interiorNodes = chatNodes.filter { n ->
                n !== footer &&
                    n !== amountNode &&
                    n.top >= minOf(bubbleTop - 40, interiorTopMin) &&
                    n.top >= prevBubbleBottom - 10 &&
                    n.bottom <= bubbleBottom + 40 &&
                    abs(n.left - footer.left) <= maxHorizontalShift &&
                    n.text.trim() !in setOf("转账", "微信转账", "¥", "￥")
            }

            val explicitStatusMatch = interiorNodes
                .mapNotNull { n ->
                    WeChatChatTransferTracker.classifyStatus(n.text)?.let { st -> Pair(n, st) }
                }
                .minByOrNull { abs(it.first.centerY - ((amountNode.centerY + footer.centerY) / 2)) }

            val status: TransferBubbleStatus
            val remark: String
            val rawStatusText: String
            if (explicitStatusMatch != null) {
                status = explicitStatusMatch.second
                remark = ""
                rawStatusText = explicitStatusMatch.first.text.trim()
            } else {
                // In WeChat, when a sender attaches a custom note/remark (e.g. "午饭钱"),
                // the PENDING bubble shows the remark in place of "请收款" / "你发起了一笔转账"!
                // Completed/refunded bubbles ALWAYS show explicit status ("已被接收"/"已收款"/"已退还"/"已过期").
                status = TransferBubbleStatus.PENDING
                rawStatusText = ""
                remark = interiorNodes
                    .firstOrNull { n ->
                        val txt = n.text.trim()
                        txt.isNotEmpty() &&
                            !WeChatChatTransferTracker.isWeChatTimeDivider(txt) &&
                            AmountExtractor.extractStandaloneAmountCents(txt) == null
                    }
                    ?.text?.trim().orEmpty()
            }

            val rowAvatar = matchRowAvatar(avatars, bubbleTop, bubbleBottom)
            val side = resolveBubbleSide(rowAvatar, footer, amountNode, screenWidth)
            val nearestDivider = timeDividers.lastOrNull { it.bottom <= bubbleTop + 20 }?.text

            if (bubbles.none { abs(it.topPx - bubbleTop) < 50 && it.amountCents == amountCents && it.status == status }) {
                bubbles.add(
                    ChatTransferBubble(
                        side = side,
                        status = status,
                        amountCents = amountCents,
                        topPx = bubbleTop,
                        bottomPx = bubbleBottom,
                        timeDividerAbove = nearestDivider,
                        avatarName = rowAvatar?.text?.removeSuffix("头像"),
                        remark = remark,
                        rawStatusText = rawStatusText
                    )
                )
            }
        }

        // ---- 2. Extract Red Packet Bubbles (`微信红包` / `专属红包` / `拜年红包` / `拼手气红包`, including combined contentDescription) ----
        val redPacketFooters = chatNodes.filter {
            val t = it.text.trim()
            val isExplicitLabel = t == "微信红包" || t == "专属红包" || t == "拜年红包" ||
                t == "拼手气红包" || t == "普通红包" || t == "群红包" ||
                t == "微信红包·专属红包" || t.startsWith("微信红包")
            val isCombinedCardDesc = (t.contains("微信红包") || t.contains("拼手气红包") || t.contains("专属红包")) &&
                t.length <= 60 &&
                !t.contains("[微信红包]") &&
                !t.contains("领取了") &&
                !t.contains("领完了")
            (isExplicitLabel || isCombinedCardDesc) && it.width < (screenWidth * 0.78).toInt()
        }.sortedBy { it.top }

        val redPacketBubbles = mutableListOf<ChatRedPacketBubble>()

        for (footer in redPacketFooters) {
            val bubbleTopMin = footer.bottom - maxBubbleHeight
            val interior = chatNodes.filter { n ->
                n !== footer &&
                    n.bottom <= footer.bottom + 20 &&
                    n.top >= bubbleTopMin &&
                    abs(n.left - footer.left) <= maxHorizontalShift &&
                    !WeChatChatTransferTracker.isWeChatTimeDivider(n.text)
            }

            val topNode = interior.minByOrNull { it.top }
            val bubbleTop = minOf(topNode?.top ?: (footer.top - 120), footer.top)
            val bubbleBottom = footer.bottom

            val footerLines = footer.text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val rpStatus = interior
                .firstNotNullOfOrNull { WeChatChatTransferTracker.classifyRedPacketStatus(it.text) }
                ?: footerLines.firstNotNullOfOrNull { WeChatChatTransferTracker.classifyRedPacketStatus(it) }
                ?: RedPacketBubbleStatus.UNOPENED

            val blessing = interior
                .firstOrNull { WeChatChatTransferTracker.classifyRedPacketStatus(it.text) == null }
                ?.text?.trim()
                ?: footerLines.firstOrNull {
                    !it.contains("微信红包") && WeChatChatTransferTracker.classifyRedPacketStatus(it) == null
                }
                .orEmpty()

            val rowAvatar = matchRowAvatar(avatars, bubbleTop, bubbleBottom)
            val side = resolveBubbleSide(rowAvatar, footer, topNode, screenWidth)
            val nearestDivider = timeDividers.lastOrNull { it.bottom <= bubbleTop + 20 }?.text

            if (redPacketBubbles.none { abs(it.topPx - bubbleTop) < 50 && it.side == side }) {
                redPacketBubbles.add(
                    ChatRedPacketBubble(
                        side = side,
                        status = rpStatus,
                        topPx = bubbleTop,
                        bottomPx = bubbleBottom,
                        blessing = blessing,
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
            justScrolled = justScrolled,
            redPacketBubbles = redPacketBubbles.sortedBy { it.topPx }
        )

        val debugSummary = buildString {
            append("peer=").append(peerName.ifBlank { "?" })
            if (justScrolled) append(" [SCROLLED]")
            append(" | ")
            if (bubbles.isEmpty() && redPacketBubbles.isEmpty()) {
                append("no-transfer-or-redpacket-bubbles")
            } else {
                if (bubbles.isNotEmpty()) {
                    append(
                        bubbles.joinToString(" ; ") { b ->
                            val div = b.timeDividerAbove?.let { "@$it " }.orEmpty()
                            "${div}${b.side.name} ${b.status.name} ¥${"%.2f".format(b.amountCents / 100.0)}"
                        }
                    )
                }
                if (redPacketBubbles.isNotEmpty()) {
                    if (bubbles.isNotEmpty()) append(" || ")
                    append(
                        redPacketBubbles.joinToString(" ; ") { rp ->
                            "${rp.side.name} RP(${rp.status.name})"
                        }
                    )
                }
            }
        }

        return Pair(snapshot, debugSummary)
    }

    fun extractPayServiceSnapshot(
        serviceName: String,
        nodes: List<ScreenNodeInfo>,
        screenWidth: Int,
        screenHeight: Int,
        timestampMillis: Long,
        justScrolled: Boolean
    ): Pair<WeChatPayServiceSnapshot, String> {
        val (chatTopMin, chatBottomMax) = resolveChatContentBounds(nodes, screenHeight, isServiceChat = true)

        val sortedChatNodes = nodes
            .filter { !it.isAvatar && it.top >= chatTopMin && it.bottom <= chatBottomMax }
            .sortedWith(compareBy<ScreenNodeInfo> { it.top }.thenBy { it.left })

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
            val lines = node.text.replace('\u00A0', ' ').split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            for (t in lines) {
                if (abs(node.centerX - screenWidth / 2) < (screenWidth * 0.30).toInt() &&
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

    private fun resolveChatContentBounds(
        nodes: List<ScreenNodeInfo>,
        screenHeight: Int,
        isServiceChat: Boolean
    ): Pair<Int, Int> {
        val topHeaderNodes = nodes.filter { n ->
            !n.isAvatar && n.top < (screenHeight * 0.14).toInt() &&
                (n.text == "返回" || n.text.startsWith("返回") ||
                    n.text == "聊天信息" || n.text == "群聊信息" ||
                    n.text == "更多" || n.text == "服务详情" || n.text == "设置")
        }
        val chatTopMin = topHeaderNodes.maxOfOrNull { it.bottom }?.coerceIn(
            (screenHeight * 0.06).toInt(),
            (screenHeight * 0.16).toInt()
        ) ?: (screenHeight * 0.09).toInt()

        val bottomZoneTop = (screenHeight * 0.84).toInt()
        val bottomBarNodes = if (isServiceChat) {
            nodes.filter { n ->
                !n.isAvatar && n.top >= bottomZoneTop && n.text.trim() in strictServiceFooterMarkers
            }
        } else {
            nodes.filter { n ->
                !n.isAvatar && (
                    (n.top >= (screenHeight * 0.35).toInt() && (n.text.trim() in strictChatInputMarkers || n.className.endsWith("EditText"))) ||
                        (n.top >= bottomZoneTop && n.text.trim() in bottomOnlyChatInputMarkers)
                    )
            }
        }
        val chatBottomMax = bottomBarNodes.minOfOrNull { it.top }?.let { it + 10 }?.coerceIn(
            (screenHeight * 0.35).toInt(),
            (screenHeight * 0.98).toInt()
        ) ?: (screenHeight * 0.96).toInt()

        return Pair(chatTopMin, chatBottomMax)
    }

    private fun findBubbleAmountNode(
        chatNodes: List<ScreenNodeInfo>,
        footer: ScreenNodeInfo,
        maxBubbleHeight: Int,
        maxHorizontalShift: Int,
        usedAmountNodes: Set<ScreenNodeInfo>
    ): Pair<ScreenNodeInfo, Long>? {
        val candidates = chatNodes.filter { n ->
            n !== footer &&
                n !in usedAmountNodes &&
                n.bottom <= footer.bottom + 20 &&
                footer.bottom - n.top in 1..maxBubbleHeight &&
                abs(n.left - footer.left) <= maxHorizontalShift
        }

        // 1. Standard combined currency node ("￥0.01" / "¥100.00")
        candidates
            .filter { it.text.contains("¥") || it.text.contains("￥") }
            .mapNotNull { n ->
                AmountExtractor.extractStandaloneAmountCents(n.text)?.let { cents -> Pair(n, cents) }
            }
            .minByOrNull { abs(footer.top - it.first.bottom) }
            ?.let { return it }

        // 2. Fallback: split currency symbol node ("￥") + adjacent decimal node ("0.01") on the same row
        val symbolNodes = candidates.filter { it.text.trim() in setOf("¥", "￥") }
        for (sym in symbolNodes) {
            val numberNode = candidates.firstOrNull { n ->
                n !== sym &&
                    abs(n.centerY - sym.centerY) <= 45 &&
                    n.left >= sym.left &&
                    n.left - sym.right <= 80 &&
                    n.text.trim().matches(Regex("""^\d[\d,]*(?:\.\d{1,2})?$"""))
            }
            if (numberNode != null) {
                val cents = AmountExtractor.extractStandaloneAmountCents("¥${numberNode.text.trim()}")
                if (cents != null) return Pair(numberNode, cents)
            }
        }

        return null
    }

    private fun matchRowAvatar(
        avatars: List<ScreenNodeInfo>,
        bubbleTop: Int,
        bubbleBottom: Int
    ): ScreenNodeInfo? {
        return avatars
            .filter { av -> av.top <= bubbleBottom + 50 && av.bottom >= bubbleTop - 60 }
            .minByOrNull { av ->
                // Avatars in WeChat chat rooms are top-aligned with the bubble card!
                abs(av.top - bubbleTop)
            }
    }

    private fun resolveBubbleSide(
        rowAvatar: ScreenNodeInfo?,
        footer: ScreenNodeInfo,
        topNode: ScreenNodeInfo?,
        screenWidth: Int
    ): ChatBubbleSide {
        return when {
            rowAvatar != null -> if (rowAvatar.centerX < screenWidth / 2) ChatBubbleSide.LEFT else ChatBubbleSide.RIGHT
            footer.cardCenterX != null -> if (footer.cardCenterX < screenWidth / 2) ChatBubbleSide.LEFT else ChatBubbleSide.RIGHT
            topNode?.cardCenterX != null -> if (topNode.cardCenterX < screenWidth / 2) ChatBubbleSide.LEFT else ChatBubbleSide.RIGHT
            else -> if (footer.left < (screenWidth * 0.25).toInt()) ChatBubbleSide.LEFT else ChatBubbleSide.RIGHT
        }
    }
}
