package com.moneyremember.autoledger.capture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Notification
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.moneyremember.autoledger.AutoLedgerApp
import com.moneyremember.engine.dedup.IncomingNotificationPacket
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.parser.AccessibilityScreenParser
import com.moneyremember.engine.parser.LauncherScreenMode
import com.moneyremember.engine.parser.ScreenNodeInfo
import com.moneyremember.engine.parser.WeChatBalanceParser
import com.moneyremember.engine.parser.WeChatScreenLayoutExtractor
import com.moneyremember.engine.parser.WeChatWalletDetailParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * `AccessibilityEvent.TYPE_ANNOUNCEMENT` is deprecated in the API 36 SDK (apps are told to use live regions /
 * pane titles instead of `announceForAccessibility`), but payment apps built against older SDKs still emit it
 * for in-app payment results, so capture keeps listening. Referencing it through this single suppressed
 * constant keeps the build free of deprecation warnings without dropping that capture path.
 */
@Suppress("DEPRECATION")
private const val EVENT_TYPE_ANNOUNCEMENT: Int = AccessibilityEvent.TYPE_ANNOUNCEMENT

/**
 * Full-coverage WeChat 零钱 & multi-platform Accessibility capture engine:
 *
 * 1. WeChat `LauncherUI` (`ChattingUIFragment`) & `ChattingUI`:
 *    - Automatically filters out WeChat's main Home tabs (`微信`/`通讯录`/`发现`/`我`).
 *    - Routes friend & group chats to `WeChatChatTransferTracker` (handles incoming/outgoing transfers,
 *      custom-remark transfers, friend-returned transfer REFUNDs, and sent Red Packet confirmations).
 *    - Routes 「微信支付」 / 「微信收款助手」 chats to `WeChatPayServiceCardTracker` (QR pay/receive,
 *      auto-debits, merchant refunds, red-packet/transfer expiry refunds, withdrawals).
 * 2. Pre-payment Draft Observation (`LuckyMoneyPrepareUI`, `RemittanceUI`, `WalletOfflineCoinPurseUI`,
 *    password confirmation sheets):
 *    - Read-only cache of exact red-packet/transfer amount and payment account (`零钱` vs `银行卡`),
 *      NEVER emits transactions prematurely.
 * 3. Accessibility-First Payment Result Capture + Surgical Kinda-Only Cropped OCR Fallback:
 *    - ALWAYS runs deep Accessibility traversal first (`maxDepth = 48`, `maxNodes = 600`).
 *    - ONLY on whitelisted WeChat Kinda payment-result Activities (`UIPageFragmentActivity`,
 *      `WalletOrderInfoNewUI`, `WalletOrderInfoUI`, `RemittanceDetailUI`, `RemittanceBusiResultUI`)
 *      when WeChat's custom Kinda canvas exposes zero/unparseable Accessibility text nodes, falls back
 *      to cropped offline Chinese OCR (cropping out top 10.5% HyperOS Dynamic Island & status bar and bottom 7% nav bar).
 *    - ZERO OCR ever runs on `LauncherUI`, chat rooms, or non-payment screens!
 */
class AutoLedgerAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val kindaOcrHelper = WeChatKindaOcrHelper()
    private var trailingScanRunnable: Runnable? = null
    private var pendingOcrRunnable: Runnable? = null
    private var lastScanExecAtMillis: Long = 0L
    private var lastScreenHash: Int = 0
    private var lastHashAtMillis: Long = 0L
    private var lastChatScrollAtMillis: Long = 0L
    private var lastOcrExecAtMillis: Long = 0L
    private var observedDedupResetGeneration: Long = 0L
    @Volatile
    private var lastWindowCapturedAtMillis: Long = 0L
    private var lastTransferAcceptPendingAtMillis: Long = 0L

    @Volatile
    private var currentActivityPackage: String = ""

    @Volatile
    private var currentActivityClass: String = ""

    @Volatile
    private var lastActiveChatPeer: String = ""

    @Volatile
    private var lastActiveChatPeerAtMillis: Long = 0L

    @Volatile
    private var lastNotifHealthCheckAtMillis: Long = 0L

    @Volatile
    private var lastRedPacketPrepareAtMillis: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        _isConnected.value = true
        _canTakeScreenshot.value = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val caps = runCatching { serviceInfo?.capabilities ?: 0 }.getOrDefault(0)
            (caps and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0
        } else {
            false
        }
        // Respect user's foregroundGuardEnabled setting instead of unconditionally launching FGS from background rebind
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching {
                val s = AutoLedgerApp.instance.settingsStore.current()
                if (s.autoCaptureEnabled && s.foregroundGuardEnabled) {
                    CaptureGuardService.start(applicationContext)
                }
            }
        }
        GuardWatchdogJobService.schedule(applicationContext)
        PaymentNotificationListenerService.ensureBoundOrRevive(applicationContext, forceToggle = false)
    }

    override fun onInterrupt() {
        clearPendingCallbacks()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        _isConnected.value = false
        _canTakeScreenshot.value = false
        clearPendingCallbacks()
        CaptureGuardService.updateNotificationIfRunning(applicationContext)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        _isConnected.value = false
        _canTakeScreenshot.value = false
        clearPendingCallbacks()
        kindaOcrHelper.close()
        GuardWatchdogJobService.schedule(applicationContext)
        CaptureGuardService.updateNotificationIfRunning(applicationContext)
        CaptureGuardService.postServiceInterruptedAlert(applicationContext, "无障碍服务")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg !in AccessibilityScreenParser.SUPPORTED_PACKAGES) return

        val rawClass = event.className?.toString().orEmpty()
        val now = System.currentTimeMillis()

        // Piggyback mutual keep-alive: if NotificationListener became zombie while Accessibility is alive,
        // silently jolt it back online (at most once every 45s, zero overhead)
        if (!PaymentNotificationListenerService.isConnected.value &&
            (now - lastNotifHealthCheckAtMillis) >= 45_000L
        ) {
            lastNotifHealthCheckAtMillis = now
            PaymentNotificationListenerService.ensureBoundOrRevive(applicationContext, forceToggle = false)
        }

        // Track actual Activity class name whenever a new Activity window opens
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && isLikelyActivityClass(rawClass)) {
            val prevClass = currentActivityClass
            if (rawClass != currentActivityClass || pkg != currentActivityPackage) {
                lastWindowCapturedAtMillis = 0L
                lastTransferAcceptPendingAtMillis = 0L
                cancelPendingOcr()
                AutoLedgerApp.instance.captureCoordinator.onWeChatWindowChanged()
                AutoLedgerApp.instance.captureCoordinator.onWindowActivityChanged(pkg, rawClass)
            }
            currentActivityPackage = pkg
            currentActivityClass = rawClass

            if (pkg == AccessibilityScreenParser.PACKAGE_WECHAT) {
                if (isRedPacketPrepareActivity(rawClass)) {
                    lastRedPacketPrepareAtMillis = now
                } else if (isRedPacketPrepareActivity(prevClass) && isKindaOcrWhitelistedActivity(rawClass)) {
                    // Opening Kinda payment sheet directly from LuckyMoneyPrepareUI proves 100% the user clicked 塞钱进红包!
                    lastRedPacketPrepareAtMillis = now
                    AutoLedgerApp.instance.captureCoordinator.onWeChatRedPacketSubmitClicked()
                }
                if (isStrictRemittanceDetailActivity(rawClass)) {
                    AutoLedgerApp.instance.captureCoordinator.onWeChatRemittancePageVisited(clickedInside = false)
                }
            }
        }

        val effectiveClass = if (currentActivityPackage == pkg && currentActivityClass.isNotBlank()) {
            currentActivityClass
        } else {
            rawClass
        }

        // 1. Immediate capture of in-app Toast / notification banners & screen-reader spoken announcements (TYPE_ANNOUNCEMENT),
        //    routed through the shared NotificationEventDeduplicator so repeated OEM banners/announcements or re-posted
        //    notifications are deduplicated before ever reaching parsers or SQLite.
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED ||
            event.eventType == EVENT_TYPE_ANNOUNCEMENT
        ) {
            val parcelableNotif = if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
                event.parcelableData as? Notification
            } else {
                null
            }
            // Avoid double-capturing status-bar Notifications that NotificationListenerService already receives cleanly
            if (parcelableNotif != null && PaymentNotificationListenerService.isConnected.value) {
                return
            }
            if (parcelableNotif != null && (parcelableNotif.flags and Notification.FLAG_ONGOING_EVENT) != 0) {
                return
            }
            val eventTexts = buildList {
                event.text?.forEach { t ->
                    val s = t?.toString()?.trim()
                    if (!s.isNullOrEmpty()) add(s)
                }
                val desc = event.contentDescription?.toString()?.trim()
                if (!desc.isNullOrEmpty() && desc !in this) add(desc)
            }
            val packet = if (parcelableNotif != null) {
                val notifTitle = parcelableNotif.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
                val isSummary = (parcelableNotif.flags and Notification.FLAG_GROUP_SUMMARY) != 0
                PaymentNotificationListenerService.buildPacketFromNotification(
                    packageName = pkg,
                    notification = parcelableNotif,
                    notificationKey = "a11y_notif:$pkg:${if (isSummary) "summary" else "item"}:$notifTitle",
                    groupKey = parcelableNotif.group.orEmpty(),
                    postTimeMillis = now,
                    fallbackTitle = "应用内通知",
                    fallbackText = eventTexts.joinToString(" "),
                    postTimeIsSynthetic = true
                )
            } else if (eventTexts.isNotEmpty()) {
                val isAnnouncement = event.eventType == EVENT_TYPE_ANNOUNCEMENT
                IncomingNotificationPacket(
                    packageName = pkg,
                    notificationKey = if (isAnnouncement) "a11y_announce:$pkg" else "a11y_toast:$pkg",
                    postTimeMillis = now,
                    whenMillis = 0L,
                    title = if (isAnnouncement) "无障碍播报" else "应用内通知",
                    primaryText = eventTexts.joinToString(" "),
                    isEphemeralBanner = true
                )
            } else {
                null
            }
            if (packet != null) {
                AutoLedgerApp.instance.captureCoordinator.onNotificationPacketReceived(packet)
            }
            return
        }

        // 2. Track scrolling inside WeChat chat rooms (`LauncherUI` & `ChattingUI`) so scrolling old history NEVER triggers false positives,
        //    and also trigger throttled Accessibility sync when scrolling WeChat 「零钱明细」 pages!
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            if (pkg == AccessibilityScreenParser.PACKAGE_WECHAT) {
                if (isWeChatLauncherOrChatActivity(effectiveClass)) {
                    lastChatScrollAtMillis = now
                    scheduleThrottledScan(pkg, effectiveClass, null)
                } else if (isWeChatAsyncPayOrWalletActivity(effectiveClass)) {
                    if (AutoLedgerApp.instance.captureCoordinator.isWalletDetailSyncEnabledFast()) {
                        lastWindowCapturedAtMillis = 0L
                    }
                    scheduleThrottledScan(pkg, effectiveClass, null)
                }
            }
            return
        }

        // 3. Handle clicks on RemittanceDetailUI (tapping "收款"/"退还"), Kinda payment pages, and Draft Prepare screens
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            if (pkg == AccessibilityScreenParser.PACKAGE_WECHAT) {
                val clickedLabel = buildString {
                    event.text?.forEach { append(it) }
                    event.contentDescription?.let { append(it) }
                }.trim()
                val isStrictRemittance = isStrictRemittanceDetailActivity(effectiveClass)
                val isKinda = isKindaOcrWhitelistedActivity(effectiveClass)
                if (isStrictRemittance || isKinda) {
                    val isNavOrExitClick = clickedLabel == "返回" ||
                        clickedLabel == "关闭" ||
                        clickedLabel == "完成" ||
                        clickedLabel.equals("Navigate up", ignoreCase = true) ||
                        clickedLabel.contains("返回") ||
                        clickedLabel == "详情" ||
                        clickedLabel == "查看详情" ||
                        clickedLabel == "账单详情" ||
                        clickedLabel == "零钱余额" ||
                        clickedLabel == "查看零钱" ||
                        clickedLabel == "零钱明细" ||
                        clickedLabel.contains("转入零钱通")
                    if (isNavOrExitClick) {
                        // Never reset capture cooldown or fire OCR while exiting RemittanceDetailUI (prevents mid-swipe-back duplicates!)
                        cancelPendingOcr()
                        return
                    }
                    val isPendingTransferAccept = (now - lastTransferAcceptPendingAtMillis) <= 25_000L
                    // Only arm Remittance fast-tap fallback (Rule D) on real RemittanceDetailUI or confirmed transfer-accept screens!
                    if (isStrictRemittance || isPendingTransferAccept) {
                        AutoLedgerApp.instance.captureCoordinator.onWeChatRemittancePageVisited(clickedInside = true)
                    }
                    // Only reset capture cooldown & re-OCR if page hasn't been captured yet OR user just tapped 收款 / password confirm!
                    val shouldReocrOnClick = lastWindowCapturedAtMillis == 0L || !isStrictRemittance || isPendingTransferAccept
                    if (shouldReocrOnClick) {
                        lastWindowCapturedAtMillis = 0L
                        mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 400L)
                        mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 1000L)
                        if (isKinda) {
                            mainHandler.postDelayed({ requestSurgicalKindaOcr(effectiveClass) }, 650L)
                            mainHandler.postDelayed({ requestSurgicalKindaOcr(effectiveClass) }, 1900L)
                        }
                    }
                } else if (isWeChatDraftObserveActivity(effectiveClass)) {
                    // Immediately capture final typed amount on LuckyMoneyPrepareUI / RemittanceUI
                    val isRedPacketPrepare = isRedPacketPrepareActivity(effectiveClass)
                    if (isRedPacketPrepare) {
                        lastRedPacketPrepareAtMillis = now
                    }
                    // Scan BEFORE checking/marking submit so activeRedPacketDraft is populated first!
                    scanVisibleWindows(pkg, effectiveClass, null)
                    val isExplicitRedPacketSubmitClick = clickedLabel.contains("塞钱进红包") ||
                        clickedLabel.contains("发红包") ||
                        clickedLabel == "确定"
                    if (isRedPacketPrepare && isExplicitRedPacketSubmitClick) {
                        AutoLedgerApp.instance.captureCoordinator.onWeChatRedPacketSubmitClicked()
                        if (!AutoLedgerApp.instance.captureCoordinator.hasFreshRedPacketDraftFast()) {
                            requestRedPacketDraftOcrIfMissing(effectiveClass)
                        }
                    }
                }
            }
            return
        }

        // 4. Text changes ONLY matter on pre-payment draft prepare pages (red packet / transfer amount typing)
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            if (pkg == AccessibilityScreenParser.PACKAGE_WECHAT && isWeChatDraftObserveActivity(effectiveClass)) {
                scheduleThrottledScan(pkg, effectiveClass, null)
            }
            return
        }

        // 5. Ignore unrelated non-payment Activities (Moments, Gallery, Video, VoIP, Contacts, Settings, Search, Mini-programs)
        if (isBlockedNonPaymentActivity(effectiveClass)) {
            return
        }

        // 6. Window opened -> multi-stage scan tailored per Activity type
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (pkg == AccessibilityScreenParser.PACKAGE_WECHAT) {
                when {
                    isWeChatLauncherOrChatActivity(effectiveClass) -> {
                        // Multi-stage scan including 1650ms (after WeChat's new-bubble animation & auto-scroll settle!)
                        mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 100L)
                        mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 450L)
                        mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 950L)
                        mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 1650L)
                    }
                    isWeChatDraftObserveActivity(effectiveClass) -> {
                        mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 150L)
                        mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 600L)
                    }
                    isKindaOcrWhitelistedActivity(effectiveClass) -> {
                        mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 180L)
                        mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 520L)
                        mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 1350L)
                        mainHandler.postDelayed({ requestSurgicalKindaOcr(effectiveClass) }, 580L)
                        mainHandler.postDelayed({ requestSurgicalKindaOcr(effectiveClass) }, 1300L)
                    }
                    isWeChatAsyncPayOrWalletActivity(effectiveClass) -> {
                        mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 220L)
                        mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 800L)
                        mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 1600L)
                    }
                    else -> {
                        mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 240L)
                    }
                }
            } else {
                mainHandler.postDelayed({ scanVisibleWindows(pkg, effectiveClass, null) }, 240L)
            }
            return
        }

        // 7. Leading + trailing throttle for live content updates
        val sourceCopy = runCatching { event.source }.getOrNull()
        scheduleThrottledScan(pkg, effectiveClass, sourceCopy)
    }

    private fun scheduleThrottledScan(
        pkg: String,
        effectiveClass: String,
        sourceCopy: AccessibilityNodeInfo?
    ) {
        val now = System.currentTimeMillis()
        if (now - lastScanExecAtMillis >= 320L) {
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
            mainHandler.postDelayed(task, 300L)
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

        syncDedupResetIfNeeded()
        val now = System.currentTimeMillis()
        val activePeerIfFresh = if (now - lastActiveChatPeerAtMillis <= 120_000L) lastActiveChatPeer else ""

        try {
            // Route A: WeChat `LauncherUI` (which hosts `ChattingUIFragment`!) & `ChattingUI`
            if (packageName == AccessibilityScreenParser.PACKAGE_WECHAT && isWeChatLauncherOrChatActivity(activeClass)) {
                val dm = resources.displayMetrics
                val screenW = dm.widthPixels.coerceAtLeast(720)
                val screenH = dm.heightPixels.coerceAtLeast(1280)
                val justScrolled = (now - lastChatScrollAtMillis) < 1_500L

                val nodes = ArrayList<ScreenNodeInfo>(260)
                for (root in roots) {
                    if (nodes.size >= 800) break
                    collectPositionedNodes(root, nodes, screenW, screenH, depth = 0, maxDepth = 48, maxNodes = 800)
                }

                val isExplicitChat = isExplicitWeChatChatActivity(activeClass)
                val classified = WeChatScreenLayoutExtractor.classifyWeChatChatOrLauncher(
                    nodes = nodes,
                    screenWidth = screenW,
                    screenHeight = screenH,
                    isExplicitChatActivity = isExplicitChat
                )

                when (classified.mode) {
                    LauncherScreenMode.HOME_TABS -> {
                        // Main WeChat home screen (微信/通讯录/发现/我) -> mark chat exit & clear stale peer context
                        lastActiveChatPeer = ""
                        lastActiveChatPeerAtMillis = 0L
                        AutoLedgerApp.instance.captureCoordinator.onWeChatReturnedToHomeTabs()
                        return
                    }
                    LauncherScreenMode.PAY_SERVICE_CHAT -> {
                        lastActiveChatPeer = ""
                        lastActiveChatPeerAtMillis = 0L
                        val (serviceSnapshot, rawDebug) = WeChatScreenLayoutExtractor.extractPayServiceSnapshot(
                            serviceName = classified.peerName,
                            nodes = classified.visibleNodes,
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
                        return
                    }
                    LauncherScreenMode.FRIEND_OR_GROUP_CHAT -> {
                        if (classified.peerName.isNotBlank()) {
                            lastActiveChatPeer = classified.peerName
                            lastActiveChatPeerAtMillis = now
                        }
                        val (snapshot, rawDebug) = WeChatScreenLayoutExtractor.extractChatRoomSnapshot(
                            peerName = classified.peerName,
                            nodes = classified.visibleNodes,
                            screenWidth = screenW,
                            screenHeight = screenH,
                            timestampMillis = now,
                            justScrolled = justScrolled
                        )
                        val chatFingerprint = (
                            "CHAT|" + snapshot.peerName + "|" + snapshot.justScrolled + "|" +
                                snapshot.bubbles.joinToString(";") { "${it.side}:${it.status}:${it.amountCents}:${it.topPx / 40}" } + "|" +
                                snapshot.redPacketBubbles.joinToString(";") { "${it.side}:${it.status}:${it.topPx / 40}" }
                            ).hashCode()
                        if (chatFingerprint != lastScreenHash || (now - lastHashAtMillis) >= 3_500L) {
                            lastScreenHash = chatFingerprint
                            lastHashAtMillis = now
                            AutoLedgerApp.instance.captureCoordinator.onWeChatChatSnapshotCaptured(snapshot, rawDebug)
                        }
                        return
                    }
                    LauncherScreenMode.OTHER_UNKNOWN -> {
                        // Fall through to Route B ONLY for wallet balance / 零钱明细 overlays inside LauncherUI
                    }
                }
            }

            // Route Draft: Read-only pre-payment draft & payment method observation (LuckyMoneyPrepareUI / RemittanceUI / WalletOfflineCoinPurseUI)
            if (packageName == AccessibilityScreenParser.PACKAGE_WECHAT && isWeChatDraftObserveActivity(activeClass)) {
                val draftTexts = ArrayList<String>(80)
                for (root in roots) {
                    if (draftTexts.size >= 400) break
                    collectNodeTexts(root, draftTexts, depth = 0, maxDepth = 48, maxNodes = 400)
                }
                if (draftTexts.isNotEmpty()) {
                    AutoLedgerApp.instance.captureCoordinator.onWeChatDraftScreenObserved(
                        activityClass = activeClass,
                        screenTexts = draftTexts,
                        activeChatPeer = activePeerIfFresh,
                        timestampMillis = now
                    )
                }
                val isInlinePaySuccessOnPayCode = activeClass.lowercase().contains("offlinecoinpurse") &&
                    draftTexts.any { it.contains("支付成功") || it.contains("付款成功") }
                if (!isInlinePaySuccessOnPayCode) {
                    return
                }
            }

            // Route B: Payment results, red packet details, QR receipts, bill details, wallet balance & 「零钱明细」 pages
            val collectedTexts = ArrayList<String>(160)
            for (root in roots) {
                if (collectedTexts.size >= 600) break
                collectNodeTexts(root, collectedTexts, depth = 0, maxDepth = 48, maxNodes = 600)
            }

            if (collectedTexts.size >= 2) {
                val rawEvent = RawAccessibilityEvent(
                    packageName = packageName,
                    className = activeClass,
                    screenTexts = collectedTexts,
                    timestampMillis = now
                )

                // Check whether Accessibility ALREADY captured/synced this Kinda screen.
                // IMPORTANT: Do NOT set lastWindowCapturedAtMillis on a pre-payment password sheet,
                // because WeChat Kinda swaps password sheet -> "支付成功" inside the SAME UIPageFragmentActivity!
                var isCurrentlyPrePaymentSheet = false
                if (AccessibilityScreenParser.isPrePaymentBlockerScreen(collectedTexts)) {
                    isCurrentlyPrePaymentSheet = true
                    lastWindowCapturedAtMillis = 0L
                    AutoLedgerApp.instance.captureCoordinator.onPrePaymentSheetObserved()
                }
                if (packageName == AccessibilityScreenParser.PACKAGE_WECHAT && isKindaOcrWhitelistedActivity(activeClass)) {
                    if (AccessibilityScreenParser.isTransferAcceptPendingScreen(collectedTexts)) {
                        lastTransferAcceptPendingAtMillis = now
                        AutoLedgerApp.instance.captureCoordinator.onWeChatRemittancePageVisited(clickedInside = false)
                    }
                    val capturedByA11y = !isCurrentlyPrePaymentSheet && (
                        WeChatWalletDetailParser.parse(rawEvent) != null ||
                            WeChatBalanceParser.parse(rawEvent).isNotEmpty() ||
                            AccessibilityScreenParser.parse(rawEvent) != null
                        )
                    if (capturedByA11y) {
                        lastWindowCapturedAtMillis = now
                    }
                }

                val fingerprint = (packageName + "|" + activeClass + "|" + collectedTexts.joinToString("|")).hashCode()
                val recentlySeenSameTree = (fingerprint == lastScreenHash && (now - lastHashAtMillis) < 4_500L)
                if (!recentlySeenSameTree) {
                    lastScreenHash = fingerprint
                    lastHashAtMillis = now
                    AutoLedgerApp.instance.captureCoordinator.onAccessibilityScreenCaptured(rawEvent, activePeerIfFresh)
                }

                // If Kinda whitelisted Activity exposed only partial/unparseable nodes (e.g. just "完成" or back button)
                // and is NOT currently showing a pre-payment password sheet — OR if we JUST came from LuckyMoneyPrepareUI
                // and still need read-only draft amount/method off the Kinda confirmation sheet — trigger surgical cropped OCR!
                val isDisabledWalletDetailScreen = !AutoLedgerApp.instance.captureCoordinator.isWalletDetailSyncEnabledFast() &&
                    collectedTexts.any { it == "零钱明细" || it == "零钱通明细" }
                val needsRedPacketSheetOcr = isCurrentlyPrePaymentSheet &&
                    (now - lastRedPacketPrepareAtMillis) <= 20_000L &&
                    !AutoLedgerApp.instance.captureCoordinator.hasFreshRedPacketDraftFast()
                if (packageName == AccessibilityScreenParser.PACKAGE_WECHAT &&
                    isKindaOcrWhitelistedActivity(activeClass) &&
                    !isDisabledWalletDetailScreen &&
                    (!isCurrentlyPrePaymentSheet || needsRedPacketSheetOcr) &&
                    (now - lastWindowCapturedAtMillis) > WINDOW_CAPTURED_COOLDOWN_MS
                ) {
                    requestSurgicalKindaOcr(activeClass)
                }
            } else if (packageName == AccessibilityScreenParser.PACKAGE_WECHAT && isWeChatAsyncPayOrWalletActivity(activeClass)) {
                val emptyHash = ("EMPTY|" + activeClass + "|" + collectedTexts.size).hashCode()
                if (emptyHash != lastScreenHash || (now - lastHashAtMillis) >= 4_000L) {
                    lastScreenHash = emptyHash
                    lastHashAtMillis = now
                    AutoLedgerApp.instance.captureCoordinator.onEmptyPaymentAccessibilityNodes(activeClass, collectedTexts)
                }
                if (isKindaOcrWhitelistedActivity(activeClass)) {
                    requestSurgicalKindaOcr(activeClass)
                }
            }
        } finally {
            roots.forEach { recycleSafely(it) }
        }
    }

    private fun requestSurgicalKindaOcr(expectedActivityClass: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (currentActivityPackage != AccessibilityScreenParser.PACKAGE_WECHAT) return
        if (currentActivityClass != expectedActivityClass) return
        if (!isKindaOcrWhitelistedActivity(expectedActivityClass)) return

        val app = AutoLedgerApp.instance
        if (app.floatingOverlay.isShowing) return
        val coordinator = app.captureCoordinator
        if (!coordinator.isKindaFallbackOcrEnabledFast()) return

        syncDedupResetIfNeeded()
        val now = System.currentTimeMillis()
        // If Accessibility or OCR already captured this Kinda window, skip redundant screenshots!
        if (now - lastWindowCapturedAtMillis <= WINDOW_CAPTURED_COOLDOWN_MS) return

        val elapsedSinceLastOcr = now - lastOcrExecAtMillis
        if (elapsedSinceLastOcr < OCR_MIN_INTERVAL_MS) {
            // Do NOT silently drop! Schedule a single trailing OCR so in-place fingerprint/password -> "支付成功" transitions are never missed!
            cancelPendingOcr()
            val delayMs = (OCR_MIN_INTERVAL_MS - elapsedSinceLastOcr + 80L).coerceAtLeast(150L)
            val task = Runnable {
                pendingOcrRunnable = null
                requestSurgicalKindaOcr(expectedActivityClass)
            }
            pendingOcrRunnable = task
            mainHandler.postDelayed(task, delayMs)
            return
        }

        lastOcrExecAtMillis = now
        val activePeerIfFresh = if (now - lastActiveChatPeerAtMillis <= 120_000L) lastActiveChatPeer else ""

        kindaOcrHelper.captureAndRecognizeCropped(
            service = this,
            shouldContinueAfterShutter = {
                currentActivityPackage == AccessibilityScreenParser.PACKAGE_WECHAT &&
                    currentActivityClass == expectedActivityClass &&
                    !app.floatingOverlay.isShowing
            },
            onResult = { positionedLines ->
                // Once screenshot was taken on the whitelisted Kinda Activity, deliver recognized lines even if
                // user already tapped "完成" during PaddleOCR PP-OCRv4 inference (~200-350ms)!
                if (positionedLines.size >= 2) {
                    coordinator.onKindaOcrTextsCaptured(
                        activityClass = expectedActivityClass,
                        positionedLines = positionedLines,
                        activeChatPeer = activePeerIfFresh,
                        timestampMillis = System.currentTimeMillis(),
                        onCaptured = {
                            lastWindowCapturedAtMillis = System.currentTimeMillis()
                        }
                    )
                }
            },
            onSkippedOrFailed = { reason ->
                if (reason == "takeScreenshot_failed:2") {
                    _canTakeScreenshot.value = false
                }
                coordinator.onKindaOcrSkippedOrFailed(expectedActivityClass, reason)
            }
        )
    }

    private fun requestRedPacketDraftOcrIfMissing(expectedActivityClass: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (currentActivityPackage != AccessibilityScreenParser.PACKAGE_WECHAT) return
        if (currentActivityClass != expectedActivityClass) return
        val app = AutoLedgerApp.instance
        if (app.floatingOverlay.isShowing) return
        val coordinator = app.captureCoordinator
        if (!coordinator.isKindaFallbackOcrEnabledFast()) return
        if (coordinator.hasFreshRedPacketDraftFast()) return

        val now = System.currentTimeMillis()
        if (now - lastOcrExecAtMillis < 700L) return
        lastOcrExecAtMillis = now
        val activePeerIfFresh = if (now - lastActiveChatPeerAtMillis <= 120_000L) lastActiveChatPeer else ""

        kindaOcrHelper.captureAndRecognizeCropped(
            service = this,
            shouldContinueAfterShutter = {
                currentActivityPackage == AccessibilityScreenParser.PACKAGE_WECHAT &&
                    currentActivityClass == expectedActivityClass &&
                    !app.floatingOverlay.isShowing
            },
            onResult = { positionedLines ->
                val lines = positionedLines.map { it.text }
                if (lines.size >= 2) {
                    coordinator.onWeChatDraftScreenObserved(
                        activityClass = expectedActivityClass,
                        screenTexts = lines,
                        activeChatPeer = activePeerIfFresh,
                        timestampMillis = System.currentTimeMillis()
                    )
                    coordinator.onWeChatRedPacketSubmitClicked()
                }
            },
            onSkippedOrFailed = { reason ->
                if (reason == "takeScreenshot_failed:2") {
                    _canTakeScreenshot.value = false
                }
                coordinator.onKindaOcrSkippedOrFailed(expectedActivityClass, reason)
            }
        )
    }

    private fun cancelPendingOcr() {
        pendingOcrRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingOcrRunnable = null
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
            val addedCur = cur != null && cur.packageName?.toString() == packageName && roots.none { it == cur }
            if (addedCur) {
                roots.add(cur!!)
                if (cur !== eventSource) recycleSafely(eventSource)
            } else {
                if (cur != null && cur !== eventSource) recycleSafely(cur)
                recycleSafely(eventSource)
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

    private fun collectPositionedNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<ScreenNodeInfo>,
        screenWidth: Int,
        screenHeight: Int,
        depth: Int,
        maxDepth: Int,
        maxNodes: Int
    ) {
        if (node == null || depth > maxDepth || out.size >= maxNodes) return

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val cls = node.className?.toString().orEmpty()
        val label = when {
            text.isNotEmpty() -> text
            desc.isNotEmpty() && desc.length <= 180 -> desc
            else -> ""
        }

        if (label.isNotEmpty() || cls.endsWith("EditText")) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0 && rect.bottom > 0 && rect.top < screenHeight) {
                val isAvatar = desc.endsWith("头像") || text.endsWith("头像")
                val cardCenterX = if (label == "转账" || label == "微信转账" || label == "微信红包" ||
                    label == "专属红包" || label == "拜年红包" || label == "拼手气红包" || label == "普通红包" ||
                    label == "群红包" || label == "微信红包·专属红包" ||
                    label.contains("¥") || label.contains("￥")
                ) {
                    findEnclosingBubbleCardCenterX(node, screenWidth, screenHeight)
                } else {
                    null
                }
                out.add(
                    ScreenNodeInfo(
                        text = label,
                        left = rect.left,
                        top = rect.top,
                        right = rect.right,
                        bottom = rect.bottom,
                        isAvatar = isAvatar,
                        cardCenterX = cardCenterX,
                        isVisibleToUser = node.isVisibleToUser,
                        className = cls
                    )
                )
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

    private fun isWeChatLauncherOrChatActivity(className: String): Boolean {
        val simple = className.substringAfterLast('.').lowercase()
        return simple == "launcherui" || simple == "chattingmainui" || simple == "chattingui"
    }

    private fun isExplicitWeChatChatActivity(className: String): Boolean {
        val simple = className.substringAfterLast('.').lowercase()
        return simple == "chattingmainui" || simple == "chattingui"
    }

    private fun isRedPacketPrepareActivity(className: String): Boolean {
        val simple = className.substringAfterLast('.').lowercase()
        return simple.contains("luckymoney") && (simple.contains("prepare") || simple.contains("send"))
    }

    private fun isWeChatDraftObserveActivity(className: String): Boolean {
        val simple = className.substringAfterLast('.').lowercase()
        return (simple.startsWith("remittance") && !simple.contains("detail") && !simple.contains("result")) ||
            isRedPacketPrepareActivity(className) ||
            simple.contains("offlinecoinpurse")
    }

    private fun isStrictRemittanceDetailActivity(className: String): Boolean {
        val simple = className.substringAfterLast('.').lowercase()
        return (simple.contains("remittance") && simple.contains("detail")) ||
            simple == "remittanceresultui" ||
            simple == "remittanceresultnewui"
    }

    private fun isKindaOcrWhitelistedActivity(className: String): Boolean {
        val simple = className.substringAfterLast('.').lowercase()
        // NOTE: LuckyMoneyDetailUI* are native Android views handled 100% by pure Accessibility (zero OCR!).
        return simple == "uipagefragmentactivity" ||
            simple == "walletorderinfonewui" ||
            simple == "walletorderinfoui" ||
            (simple.contains("remittance") && simple.contains("detail")) ||
            simple == "remittanceresultnewui" ||
            simple == "remittanceresultui" ||
            simple == "remittancebusiresultui" ||
            simple == "remittancef2fresultui"
    }

    private fun isWeChatAsyncPayOrWalletActivity(className: String): Boolean {
        val simple = className.substringAfterLast('.').lowercase()
        val full = className.lowercase()
        return isKindaOcrWhitelistedActivity(className) ||
            simple == "walletpayui" ||
            simple == "collectmainui" ||
            simple == "luckymoneydetailui" ||
            simple == "luckymoneybeforedetailui" ||
            full.contains("walletbalance") ||
            full.contains("walletindex") ||
            full.contains("mallindex") ||
            full.contains("webview")
    }

    private fun isBlockedNonPaymentActivity(className: String): Boolean {
        val simple = className.substringAfterLast('.').lowercase()
        val full = className.lowercase()
        return simple.isEmpty() ||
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
        val lowerFull = className.lowercase()
        if (lowerFull.contains(".dialog.") || lowerFull.contains(".widget.") || lowerFull.contains(".popup")) {
            return false
        }
        val simple = className.substringAfterLast('.')
        if (simple.length <= 3) return false
        val lowerSimple = simple.lowercase()
        if (lowerSimple.contains("dialog") || lowerSimple.contains("popup") ||
            lowerSimple.contains("window") || lowerSimple.contains("menu") ||
            lowerSimple.contains("toast") || lowerSimple.contains("sheet") ||
            lowerSimple.contains("picker") || lowerSimple.endsWith("layout") ||
            lowerSimple.endsWith("view") || lowerSimple.endsWith("button")
        ) {
            return false
        }
        return className.contains(".") && (
            simple.endsWith("UI") ||
                simple.endsWith("Activity") ||
                Regex(""".*UI\d+$""").matches(simple)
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

    private fun syncDedupResetIfNeeded() {
        val currentGen = dedupResetGeneration.get()
        if (observedDedupResetGeneration != currentGen) {
            observedDedupResetGeneration = currentGen
            lastScreenHash = 0
            lastHashAtMillis = 0L
            lastWindowCapturedAtMillis = 0L
        }
    }

    private fun clearPendingCallbacks() {
        mainHandler.removeCallbacksAndMessages(null)
        trailingScanRunnable = null
        pendingOcrRunnable = null
    }

    @Suppress("DEPRECATION")
    private fun recycleSafely(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { node.recycle() }
        }
    }

    companion object {
        private const val OCR_MIN_INTERVAL_MS = 650L
        private const val WINDOW_CAPTURED_COOLDOWN_MS = 60_000L

        private val dedupResetGeneration = java.util.concurrent.atomic.AtomicLong(0L)

        fun clearDedupCache() {
            dedupResetGeneration.incrementAndGet()
        }

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected

        private val _canTakeScreenshot = MutableStateFlow(false)
        val canTakeScreenshot: StateFlow<Boolean> = _canTakeScreenshot
    }
}
