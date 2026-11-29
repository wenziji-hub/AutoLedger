package com.moneyremember.autoledger.capture

import android.content.Context
import com.moneyremember.autoledger.data.db.TransactionEntity
import com.moneyremember.autoledger.data.prefs.AppSettingsStore
import com.moneyremember.autoledger.data.repository.CapturePersistResult
import com.moneyremember.autoledger.data.repository.LedgerRepository
import com.moneyremember.autoledger.overlay.FloatingConfirmOverlay
import com.moneyremember.engine.CaptureEngine
import com.moneyremember.engine.dedup.HistoricalReentryPolicy
import com.moneyremember.engine.dedup.IncomingNotificationPacket
import com.moneyremember.engine.dedup.LiveCaptureSuppressionTracker
import com.moneyremember.engine.dedup.NotificationEventDeduplicator
import com.moneyremember.engine.dedup.ScreenCaptureSessionGuard
import com.moneyremember.engine.importer.BillZipExtractor
import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.CategoryRule
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.model.RawSmsEvent
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.parser.AccessibilityScreenParser
import com.moneyremember.engine.parser.AlipayNotificationParser
import com.moneyremember.engine.parser.ChatBubbleSide
import com.moneyremember.engine.parser.ChatRedPacketBubble
import com.moneyremember.engine.parser.ChatRoomTransferSnapshot
import com.moneyremember.engine.parser.ChatTransferBubble
import com.moneyremember.engine.parser.DeletedTransactionReentryTracker
import com.moneyremember.engine.parser.OcrReadingOrderSorter
import com.moneyremember.engine.parser.OcrValidationOutcome
import com.moneyremember.engine.parser.PositionedOcrLine
import com.moneyremember.engine.parser.RedPacketBubbleStatus
import com.moneyremember.engine.parser.TransferBubbleStatus
import com.moneyremember.engine.parser.WeChatBalanceParser
import com.moneyremember.engine.parser.WeChatChatTransferTracker
import com.moneyremember.engine.parser.WeChatNotificationParser
import com.moneyremember.engine.parser.WeChatOcrGuard
import com.moneyremember.engine.parser.WeChatPayServiceCardTracker
import com.moneyremember.engine.parser.WeChatPayServiceSnapshot
import com.moneyremember.engine.parser.WeChatPaymentDraftTracker
import com.moneyremember.engine.parser.WeChatPaymentEnricher
import com.moneyremember.engine.parser.WeChatWalletDetailParser
import com.moneyremember.engine.rules.AutoCategorizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

enum class SimulationScenario(val title: String, val subtitle: String) {
    WECHAT_PAY_SCREEN("模拟微信扫码付款", "捕获：瑞幸咖啡 ¥18.50 (微信零钱)"),
    WECHAT_INCOME_NOTIF("模拟微信收款通知", "通知捕获：微信支付收款 ¥128.00 (微信零钱)"),
    WECHAT_TRANSFER_INCOME("模拟好友转账点收款", "聊天窗状态机捕获：孙奇远 ¥66.00 (请收款→已收款)"),
    WECHAT_SEND_RED_PACKET("模拟微信发红包(零钱)", "发红包页草稿+聊天窗新红包气泡确认：孙奇远 -¥20.00"),
    WECHAT_TRANSFER_REFUND("模拟好友退还我的转账", "聊天窗状态跃迁捕获：孙奇远 退还 +¥50.00 (回微信零钱)"),
    ALIPAY_HUABEI_SCREEN("模拟支付宝花呗付款", "无障碍捕获：滴滴出行 ¥24.60 (花呗)"),
    BANK_SMS_DEDUP("模拟招行短信同笔补全", "测试跨源去重：同一笔 ¥18.50 招行短信补全余额"),
    BANK_SALARY_SMS("模拟工资到账短信", "短信捕获：工商银行代发工资 +¥12,500.00")
}

class CaptureCoordinator(
    private val context: Context,
    private val engine: CaptureEngine,
    private val repository: LedgerRepository,
    private val settingsStore: AppSettingsStore,
    private val overlay: FloatingConfirmOverlay
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val weChatChatTracker = WeChatChatTransferTracker()
    private val weChatPayServiceTracker = WeChatPayServiceCardTracker()
    private val paymentDraftTracker = WeChatPaymentDraftTracker()
    private val weChatOcrGuard = WeChatOcrGuard()
    private val deletedReentryTracker = DeletedTransactionReentryTracker()
    private val liveUndoSuppression = LiveCaptureSuppressionTracker()
    private val screenSessionGuard = ScreenCaptureSessionGuard()
    private val notificationDeduplicator = NotificationEventDeduplicator()
    private val reentryPrefs by lazy {
        context.applicationContext.getSharedPreferences("autoledger_deleted_reentry", Context.MODE_PRIVATE)
    }

    @Volatile
    private var cachedAutoCaptureEnabled: Boolean = true

    @Volatile
    private var cachedKindaFallbackOcrEnabled: Boolean = true

    @Volatile
    private var cachedWalletDetailSyncEnabled: Boolean = false

    @Volatile
    private var lastOcrErrorLoggedAtMillis: Long = 0L

    init {
        runCatching {
            val saved = reentryPrefs.getString("entries", null)
            deletedReentryTracker.restore(saved, System.currentTimeMillis())
        }
        scope.launch {
            settingsStore.settingsFlow.collectLatest { settings ->
                cachedAutoCaptureEnabled = settings.autoCaptureEnabled
                cachedKindaFallbackOcrEnabled = settings.kindaFallbackOcrEnabled
                cachedWalletDetailSyncEnabled = settings.walletDetailSyncEnabled
            }
        }
    }

    fun onTransactionsDeleted(deleted: List<TransactionEntity>) {
        if (deleted.isEmpty()) return
        val now = System.currentTimeMillis()
        for (tx in deleted) {
            val txType = tx.txType()
            deletedReentryTracker.recordDeleted(
                amountCents = tx.amountCents,
                type = txType,
                merchant = tx.merchant,
                occurredAtMillis = tx.occurredAtMillis,
                deletedAtMillis = now
            )
            weChatChatTracker.forgetDeletedTransaction(
                peer = tx.merchant,
                amountCents = tx.amountCents,
                type = txType
            )
        }
        runCatching {
            reentryPrefs.edit().putString("entries", deletedReentryTracker.serialize(now)).apply()
        }
        weChatOcrGuard.resetWindow()
        screenSessionGuard.reset()
        AutoLedgerAccessibilityService.clearDedupCache()
    }

    /**
     * Called when the user explicitly taps 「撤销误记」 on the live FloatingConfirmOverlay.
     * Suppresses trailing multi-platform notifications (Bank Push / SMS / UnionPay / WeChat Push)
     * for the exact transaction just undone so it never re-inserts and re-pops 2 seconds later.
     */
    fun onLiveCaptureUndone(deleted: TransactionEntity) {
        val now = System.currentTimeMillis()
        liveUndoSuppression.recordUndone(
            amountCents = deleted.amountCents,
            type = deleted.txType(),
            platform = deleted.txPlatform(),
            cardTail = deleted.cardTail,
            balanceAfterCents = deleted.balanceAfterCents,
            tradeNo = deleted.tradeNo,
            originChannels = deleted.originChannelSet(),
            occurredAtMillis = deleted.occurredAtMillis,
            undoneAtMillis = now
        )
        weChatChatTracker.forgetDeletedTransaction(
            peer = deleted.merchant,
            amountCents = deleted.amountCents,
            type = deleted.txType()
        )
        weChatOcrGuard.resetWindow()
        CaptureGuardService.refreshNotification(context)
    }

    fun isKindaFallbackOcrEnabledFast(): Boolean =
        cachedAutoCaptureEnabled && cachedKindaFallbackOcrEnabled

    fun isWalletDetailSyncEnabledFast(): Boolean =
        cachedAutoCaptureEnabled && cachedWalletDetailSyncEnabled

    fun onNotificationPacketReceived(packet: IncomingNotificationPacket) {
        val filteredEvent = notificationDeduplicator.filterAndExtract(packet) ?: return
        onNotificationReceived(filteredEvent)
    }

    fun onNotificationRemoved(notificationKey: String?, isUserDismissal: Boolean = true) {
        notificationDeduplicator.onNotificationRemoved(notificationKey, isUserDismissal = isUserDismissal)
    }

    fun onNotificationReceived(event: RawNotificationEvent) {
        scope.launch {
            val settings = settingsStore.current()
            if (!settings.autoCaptureEnabled) return@launch

            // 1. Auto-capture 6-digit WeChat official bill archive password if present in notification
            if (event.packageName == WeChatNotificationParser.PACKAGE_WECHAT) {
                val combinedText = "${event.title} ${event.content}"
                if (combinedText.contains("账单") || combinedText.contains("解压")) {
                    BillZipExtractor.extractWeChatBillPasswordHint(combinedText)?.let { pwd ->
                        settingsStore.setLastBillZipPassword(pwd)
                        repository.logSkippedCapture(
                            source = CaptureSource.NOTIFICATION,
                            packageOrSender = event.packageName,
                            rawText = "已自动提取微信账单 6 位解压密码（导入/邮箱同步将自动填充）",
                            reason = "密码自动捕获"
                        )
                    }
                }

                // 2. Arm real-time friend transfer tracker (`[转账] 已被接收` / `[转账] 请你确认收钱` / `[转账] 已退还`)
                val armed = weChatChatTracker.armFromNotification(event.title, event.content, event.timestampMillis)
                if (armed != null) {
                    val (peer, expectedType) = armed
                    // If peer returned our transfer (`[转账] 已退还`) and we have an unambiguous pending outgoing transfer, record immediately!
                    if (expectedType == TransactionType.REFUND) {
                        val immediateRefund = weChatChatTracker.tryResolveImmediateRefundFromNotification(peer, event.timestampMillis)
                        if (immediateRefund != null) {
                            val customRules = repository.getCustomEngineRules()
                            val categorized = immediateRefund.transaction.copy(
                                category = AutoCategorizer.categorize(immediateRefund.transaction, customRules)
                            )
                            handleParsedTransaction(
                                parsed = categorized,
                                packageOrSender = event.packageName,
                                rawText = "${event.title} | ${event.content}".replace("\n", " / "),
                                overlayEnabled = settings.overlayConfirmEnabled,
                                overlayTimeoutSeconds = settings.overlayTimeoutSeconds
                            )
                            return@launch
                        }
                    }

                    repository.logSkippedCapture(
                        source = CaptureSource.NOTIFICATION,
                        packageOrSender = event.packageName,
                        rawText = "${event.title} | ${event.content}".replace("\n", " / "),
                        reason = "已唤醒好友转账实时追踪(${peer.ifBlank { "好友" }} · ${expectedType.label})，打开聊天页即刻捕获"
                    )
                }
            }

            val customRules = repository.getCustomEngineRules()
            val parsed = engine.parseNotification(event, customRules)
            if (parsed == null) {
                // Only arm 「微信支付 / 微信收款助手」 undated service-card fallback when the notification
                // itself lacked amount/details (e.g. "微信支付: [微信支付凭证]"); if the notification already
                // parsed & recorded directly, don't arm undated card emission 8 minutes later!
                if (event.packageName == WeChatNotificationParser.PACKAGE_WECHAT) {
                    weChatPayServiceTracker.armFromServiceNotification(event.title, event.content, event.timestampMillis)
                }
                val shouldAudit = settings.debugVerboseCaptureLog ||
                    (event.packageName == WeChatNotificationParser.PACKAGE_WECHAT &&
                        WeChatNotificationParser.isPotentiallyPayRelated(event) &&
                        !event.content.contains("已被接收") &&
                        !event.content.contains("请你确认收钱") &&
                        !event.content.contains("已退还") &&
                        !event.content.contains("已被退还")) ||
                    event.packageName == AlipayNotificationParser.PACKAGE_ALIPAY
                if (shouldAudit) {
                    repository.logSkippedCapture(
                        source = CaptureSource.NOTIFICATION,
                        packageOrSender = event.packageName,
                        rawText = "${event.title} | ${event.content}".replace("\n", " / "),
                        reason = if (settings.debugVerboseCaptureLog) "诊断模式 · 未命中规则" else "支付相关通知未命中金额或关键词规则"
                    )
                }
                return@launch
            }

            handleParsedTransaction(
                parsed = parsed,
                packageOrSender = event.packageName,
                rawText = "${event.title} | ${event.content}".replace("\n", " / "),
                overlayEnabled = settings.overlayConfirmEnabled,
                overlayTimeoutSeconds = settings.overlayTimeoutSeconds
            )
        }
    }

    fun onWeChatRemittancePageVisited(clickedInside: Boolean) {
        weChatChatTracker.markRemittancePageVisited(System.currentTimeMillis(), clickedInside)
    }

    fun onWeChatReturnedToHomeTabs() {
        weChatChatTracker.onReturnedToHomeTabs()
        weChatOcrGuard.resetWindow()
        screenSessionGuard.reset()
    }

    fun onWeChatWindowChanged() {
        weChatOcrGuard.resetWindow()
    }

    fun onWindowActivityChanged(packageName: String, activityClass: String) {
        screenSessionGuard.onWindowChanged(packageName, activityClass)
    }

    fun onPrePaymentSheetObserved() {
        screenSessionGuard.onPrePaymentSheetObserved()
    }

    fun onWeChatRedPacketSubmitClicked() {
        paymentDraftTracker.markRedPacketSubmitClicked(System.currentTimeMillis())
    }

    fun hasFreshRedPacketDraftFast(): Boolean =
        paymentDraftTracker.hasFreshRedPacketDraft(System.currentTimeMillis())

    fun onWeChatDraftScreenObserved(
        activityClass: String,
        screenTexts: List<String>,
        activeChatPeer: String,
        timestampMillis: Long = System.currentTimeMillis()
    ) {
        if (!cachedAutoCaptureEnabled || screenTexts.isEmpty()) return
        val kind = paymentDraftTracker.observeScreen(
            activityClass = activityClass,
            rawTexts = screenTexts,
            activeChatPeer = activeChatPeer,
            timestampMillis = timestampMillis
        )
        if (kind != null) {
            scope.launch {
                val settings = settingsStore.current()
                if (settings.debugVerboseCaptureLog) {
                    val clsShort = activityClass.substringAfterLast('.').ifBlank { activityClass }
                    repository.logSkippedCapture(
                        source = CaptureSource.ACCESSIBILITY,
                        packageOrSender = clsShort,
                        rawText = screenTexts.take(12).joinToString(" | "),
                        reason = "诊断模式 · 已缓存预支付草稿/方式(${kind.name})"
                    )
                }
            }
        }
    }

    fun onWeChatChatSnapshotCaptured(snapshot: ChatRoomTransferSnapshot, rawDebugSummary: String) {
        scope.launch {
            val settings = settingsStore.current()
            if (!settings.autoCaptureEnabled) return@launch

            val matches = weChatChatTracker.evaluate(snapshot, paymentDraftTracker)
            if (matches.isEmpty()) {
                if (settings.debugVerboseCaptureLog && (snapshot.bubbles.isNotEmpty() || snapshot.redPacketBubbles.isNotEmpty())) {
                    repository.logSkippedCapture(
                        source = CaptureSource.ACCESSIBILITY,
                        packageOrSender = "WeChatChatRoom",
                        rawText = rawDebugSummary,
                        reason = "诊断模式 · 聊天气泡基线已记录（无新状态变化）"
                    )
                }
                return@launch
            }

            val customRules = repository.getCustomEngineRules()
            for (match in matches) {
                val categorized = match.transaction.copy(
                    category = AutoCategorizer.categorize(match.transaction, customRules)
                )
                handleParsedTransaction(
                    parsed = categorized,
                    packageOrSender = AccessibilityScreenParser.PACKAGE_WECHAT,
                    rawText = rawDebugSummary,
                    overlayEnabled = settings.overlayConfirmEnabled,
                    overlayTimeoutSeconds = settings.overlayTimeoutSeconds
                )
            }
        }
    }

    fun onWeChatPayServiceCardsCaptured(snapshot: WeChatPayServiceSnapshot, rawDebugSummary: String) {
        scope.launch {
            val settings = settingsStore.current()
            if (!settings.autoCaptureEnabled) return@launch

            val parsedList = weChatPayServiceTracker.evaluate(snapshot)
            if (parsedList.isEmpty()) {
                if (settings.debugVerboseCaptureLog && snapshot.cards.isNotEmpty()) {
                    repository.logSkippedCapture(
                        source = CaptureSource.ACCESSIBILITY,
                        packageOrSender = snapshot.serviceName,
                        rawText = rawDebugSummary,
                        reason = "诊断模式 · 微信支付服务卡片已扫描（历史或已记跳过）"
                    )
                }
                return@launch
            }

            val customRules = repository.getCustomEngineRules()
            for (tx in parsedList) {
                val categorized = tx.copy(category = AutoCategorizer.categorize(tx, customRules))
                handleParsedTransaction(
                    parsed = categorized,
                    packageOrSender = snapshot.serviceName,
                    rawText = tx.rawSummary,
                    overlayEnabled = settings.overlayConfirmEnabled,
                    overlayTimeoutSeconds = settings.overlayTimeoutSeconds
                )
            }
        }
    }

    fun onEmptyPaymentAccessibilityNodes(activityClass: String, texts: List<String>) {
        scope.launch {
            val settings = settingsStore.current()
            if (!settings.debugVerboseCaptureLog) return@launch
            val clsShort = activityClass.substringAfterLast('.').ifBlank { activityClass }
            repository.logSkippedCapture(
                source = CaptureSource.ACCESSIBILITY,
                packageOrSender = clsShort,
                rawText = if (texts.isEmpty()) "(无障碍节点为空: depth<=48, count=0)" else texts.joinToString(" | "),
                reason = "诊断模式 · 微信该页未暴露无障碍文本节点($clsShort)"
            )
        }
    }

    fun onAccessibilityScreenCaptured(event: RawAccessibilityEvent, activeChatPeer: String = "") {
        scope.launch {
            val settings = settingsStore.current()
            if (!settings.autoCaptureEnabled) return@launch

            if (event.packageName == AccessibilityScreenParser.PACKAGE_WECHAT) {
                paymentDraftTracker.observeScreen(
                    activityClass = event.className,
                    rawTexts = event.screenTexts,
                    activeChatPeer = activeChatPeer,
                    timestampMillis = event.timestampMillis
                )
            }

            // 1. Optional incremental sync on WeChat 「零钱明细」 / 「零钱通明细」 (OFF by default to prevent bulk history imports)
            val walletDetailBatch = WeChatWalletDetailParser.parse(event)
            if (walletDetailBatch != null) {
                if (settings.walletDetailSyncEnabled) {
                    val synced = repository.syncWeChatWalletDetailBatch(walletDetailBatch)
                    if (synced > 0) {
                        CaptureGuardService.refreshNotification(context)
                    }
                }
                return@launch
            }

            // 2. Auto-calibrate live WeChat / Alipay wallet balance whenever user views 钱包 / 我的零钱 / 余额
            val balanceSyncs = WeChatBalanceParser.parse(event)
            if (balanceSyncs.isNotEmpty()) {
                repository.syncLiveWalletBalances(balanceSyncs)
                return@launch
            }

            // 3. Parse payment result / red packet detail / QR receipt / bill detail pages via pure Accessibility
            val customRules = repository.getCustomEngineRules()
            val screenOutcome = parseScreenWithReentryFallback(
                event = event,
                activeChatPeer = activeChatPeer,
                customRules = customRules,
                captureSource = CaptureSource.ACCESSIBILITY
            )
            val rawParsed = screenOutcome.parsed
            if (rawParsed == null) {
                if (settings.debugVerboseCaptureLog || AccessibilityScreenParser.isPotentiallyPayScreen(event)) {
                    val clsShort = event.className.substringAfterLast('.').ifBlank { event.packageName }
                    repository.logSkippedCapture(
                        source = CaptureSource.ACCESSIBILITY,
                        packageOrSender = clsShort,
                        rawText = event.screenTexts.take(24).joinToString(" | "),
                        reason = screenOutcome.skipReason
                            ?: if (settings.debugVerboseCaptureLog) "诊断模式 · 无障碍节点($clsShort)" else "无障碍节点未命中完成态或金额"
                    )
                }
                return@launch
            }

            val parsed = enrichWeChatPaymentResult(
                parsed = rawParsed,
                screenTexts = event.screenTexts,
                activeChatPeer = activeChatPeer,
                timestampMillis = event.timestampMillis,
                customRules = customRules,
                recordToChatTracker = false
            )
            if (shouldSuppressAlreadyRecordedRemittanceDetail(event.className, parsed, event.screenTexts, event.timestampMillis)) {
                return@launch
            }
            if (screenSessionGuard.shouldSuppressDuplicateInSameWindow(event.packageName, event.className, parsed, event.timestampMillis)) {
                return@launch
            }
            WeChatPaymentEnricher.recordOutgoingTransferIfNeeded(parsed, event.screenTexts, weChatChatTracker)
            if (parsed.platform == PaymentPlatform.WECHAT && parsed.type == TransactionType.REFUND) {
                weChatChatTracker.markExternalRefundRecorded(parsed.merchant, parsed.amountCents, event.timestampMillis)
            }
            screenSessionGuard.recordCaptured(event.packageName, event.className, parsed, event.timestampMillis)
            handleParsedTransaction(
                parsed = parsed,
                packageOrSender = event.packageName,
                rawText = event.screenTexts.take(12).joinToString(" | "),
                overlayEnabled = settings.overlayConfirmEnabled,
                overlayTimeoutSeconds = settings.overlayTimeoutSeconds
            )
        }
    }

    /**
     * Surgical Kinda-only cropped OCR handler — ONLY invoked for whitelisted WeChat Kinda payment-result
     * Activities (`UIPageFragmentActivity`, `WalletOrderInfoNewUI`, `RemittanceDetailUI`, `RemittanceBusiResultUI`)
     * when Accessibility returned empty/incomplete text nodes.
     */
    fun onKindaOcrTextsCaptured(
        activityClass: String,
        positionedLines: List<PositionedOcrLine>,
        activeChatPeer: String,
        timestampMillis: Long,
        onCaptured: () -> Unit = {}
    ) {
        scope.launch {
            val settings = settingsStore.current()
            if (!settings.autoCaptureEnabled || !settings.kindaFallbackOcrEnabled) return@launch
            if (positionedLines.size < 2) return@launch

            val fullOcrLines = positionedLines.map { it.text }
            // Strip bottom promo/ad banners (`支付有礼 / 立减金 / 满减券`) on payment-success screens
            // while keeping full lines for password-sheet blockers, RemittanceDetailUI & wallet views!
            val ocrLines = OcrReadingOrderSorter.filterTopPaymentZone(positionedLines, activityClass)

            // 1. Observe pre-payment password/confirm sheets (uses full lines so bottom sheet is always detected!)
            if (AccessibilityScreenParser.isPrePaymentBlockerScreen(fullOcrLines)) {
                screenSessionGuard.onPrePaymentSheetObserved()
            }
            paymentDraftTracker.observeScreen(
                activityClass = activityClass,
                rawTexts = fullOcrLines,
                activeChatPeer = activeChatPeer,
                timestampMillis = timestampMillis
            )

            val ocrEvent = RawAccessibilityEvent(
                packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                className = activityClass,
                screenTexts = ocrLines,
                timestampMillis = timestampMillis
            )

            // 2. If Kinda UIPageFragmentActivity is actually showing 「零钱明细」, sync ONLY when opt-in switch is enabled!
            val walletDetailBatch = WeChatWalletDetailParser.parse(ocrEvent, captureSource = CaptureSource.OCR)
            if (walletDetailBatch != null) {
                onCaptured()
                if (settings.walletDetailSyncEnabled) {
                    val synced = repository.syncWeChatWalletDetailBatch(walletDetailBatch)
                    if (synced > 0) {
                        CaptureGuardService.refreshNotification(context)
                    }
                }
                return@launch
            }

            // 3. If Kinda UIPageFragmentActivity is showing 「我的零钱」 / 「钱包」, calibrate balance only!
            val balanceSyncs = WeChatBalanceParser.parse(ocrEvent)
            if (balanceSyncs.isNotEmpty()) {
                onCaptured()
                repository.syncLiveWalletBalances(balanceSyncs)
                return@launch
            }

            // 4. Parse strictly verified payment completion screen (with deleted/missing transfer reentry support)
            val customRules = repository.getCustomEngineRules()
            val screenOutcome = parseScreenWithReentryFallback(
                event = ocrEvent,
                activeChatPeer = activeChatPeer,
                customRules = customRules,
                captureSource = CaptureSource.OCR
            )
            val rawParsed = screenOutcome.parsed
            if (rawParsed == null) {
                if (settings.debugVerboseCaptureLog) {
                    val clsShort = activityClass.substringAfterLast('.').ifBlank { activityClass }
                    repository.logSkippedCapture(
                        source = CaptureSource.OCR,
                        packageOrSender = clsShort,
                        rawText = ocrLines.take(20).joinToString(" | "),
                        reason = screenOutcome.skipReason?.let { "$it($clsShort)" }
                            ?: "诊断模式 · Kinda加密页精准兜底未命中完成态($clsShort)"
                    )
                }
                return@launch
            }

            // 5. Anti-misrecognition gate: lock to native draft ground truth OR require 2-frame consensus on risky OCR amounts
            val validated = when (
                val outcome = weChatOcrGuard.validate(
                    activityClass = activityClass,
                    parsed = rawParsed,
                    ocrLines = ocrLines,
                    draftTracker = paymentDraftTracker,
                    activeChatPeer = activeChatPeer,
                    timestampMillis = timestampMillis
                )
            ) {
                is OcrValidationOutcome.Accepted -> outcome.transaction
                is OcrValidationOutcome.PendingSecondFrame -> {
                    if (settings.debugVerboseCaptureLog) {
                        val clsShort = activityClass.substringAfterLast('.').ifBlank { activityClass }
                        repository.logSkippedCapture(
                            source = CaptureSource.OCR,
                            packageOrSender = clsShort,
                            rawText = ocrLines.take(16).joinToString(" | "),
                            reason = outcome.reason
                        )
                    }
                    return@launch
                }
            }

            onCaptured()
            val parsed = enrichWeChatPaymentResult(
                parsed = validated,
                screenTexts = ocrLines,
                activeChatPeer = activeChatPeer,
                timestampMillis = timestampMillis,
                customRules = customRules,
                recordToChatTracker = false
            )
            if (shouldSuppressAlreadyRecordedRemittanceDetail(activityClass, parsed, ocrLines, timestampMillis)) {
                return@launch
            }
            if (screenSessionGuard.shouldSuppressDuplicateInSameWindow(
                    AccessibilityScreenParser.PACKAGE_WECHAT,
                    activityClass,
                    parsed,
                    timestampMillis
                )
            ) {
                return@launch
            }
            WeChatPaymentEnricher.recordOutgoingTransferIfNeeded(parsed, ocrLines, weChatChatTracker)
            if (parsed.platform == PaymentPlatform.WECHAT && parsed.type == TransactionType.REFUND) {
                weChatChatTracker.markExternalRefundRecorded(parsed.merchant, parsed.amountCents, timestampMillis)
            }
            screenSessionGuard.recordCaptured(AccessibilityScreenParser.PACKAGE_WECHAT, activityClass, parsed, timestampMillis)
            val clsShort = activityClass.substringAfterLast('.').ifBlank { activityClass }
            handleParsedTransaction(
                parsed = parsed,
                packageOrSender = clsShort,
                rawText = ocrLines.take(12).joinToString(" | "),
                overlayEnabled = settings.overlayConfirmEnabled,
                overlayTimeoutSeconds = settings.overlayTimeoutSeconds
            )
        }
    }

    fun onKindaOcrSkippedOrFailed(activityClass: String, reason: String) {
        val isHardError = reason.startsWith("takeScreenshot_failed") ||
            reason.startsWith("ppocr_error") ||
            reason.startsWith("ort_error") ||
            reason.startsWith("mlkit_error") ||
            reason.startsWith("exception") ||
            reason.startsWith("invoke_error")
        val now = System.currentTimeMillis()
        if (isHardError && (now - lastOcrErrorLoggedAtMillis) < 10_000L) return

        scope.launch {
            val settings = settingsStore.current()
            if (!isHardError && !settings.debugVerboseCaptureLog) return@launch
            if (isHardError) {
                lastOcrErrorLoggedAtMillis = now
            }
            val clsShort = activityClass.substringAfterLast('.').ifBlank { activityClass }
            val readable = when {
                reason == "takeScreenshot_failed:2" ->
                    "无障碍截屏能力未激活(code=2)：请在系统无障碍中关闭再重开本服务"
                reason.startsWith("takeScreenshot_failed") ->
                    "系统截屏受限($reason)"
                reason.startsWith("ppocr_error") || reason.startsWith("ort_error") ->
                    "PaddleOCR 离线引擎异常($reason)"
                else ->
                    "Kinda精准兜底未执行($reason)"
            }
            repository.logSkippedCapture(
                source = CaptureSource.OCR,
                packageOrSender = clsShort,
                rawText = "$clsShort | $reason",
                reason = readable
            )
        }
    }

    fun onBankSmsReceived(event: RawSmsEvent) {
        scope.launch {
            val settings = settingsStore.current()
            if (!settings.autoCaptureEnabled || !settings.smsCaptureEnabled) return@launch

            val customRules = repository.getCustomEngineRules()
            val parsed = engine.parseBankSms(event, customRules) ?: return@launch

            handleParsedTransaction(
                parsed = parsed,
                packageOrSender = event.sender,
                rawText = event.body,
                overlayEnabled = settings.overlayConfirmEnabled,
                overlayTimeoutSeconds = settings.overlayTimeoutSeconds
            )
        }
    }

    /** A screen parse plus, when a recognised detail page was deliberately not recorded, the reason for the log. */
    private data class ScreenParseOutcome(val parsed: ParsedTransaction?, val skipReason: String? = null)

    private suspend fun parseScreenWithReentryFallback(
        event: RawAccessibilityEvent,
        activeChatPeer: String,
        customRules: List<CategoryRule>,
        captureSource: CaptureSource
    ): ScreenParseOutcome {
        engine.parseAccessibility(event, customRules, captureSource, allowHistoricalReentry = false)?.let {
            return ScreenParseOutcome(it)
        }
        if (event.packageName != AccessibilityScreenParser.PACKAGE_WECHAT) return ScreenParseOutcome(null)
        val clsSimple = event.className.substringAfterLast('.').lowercase()
        val isTransferOrBillDetail = (clsSimple.contains("remittance") && clsSimple.contains("detail")) ||
            clsSimple == "uipagefragmentactivity" ||
            clsSimple.contains("walletorderinfo")
        if (!isTransferOrBillDetail) return ScreenParseOutcome(null)

        val reentryCandidate = engine.parseAccessibility(
            event = event,
            customRules = customRules,
            captureSource = captureSource,
            allowHistoricalReentry = true
        ) ?: return ScreenParseOutcome(null)

        val previewEnriched = enrichWeChatPaymentResult(
            parsed = reentryCandidate,
            screenTexts = event.screenTexts,
            activeChatPeer = activeChatPeer,
            timestampMillis = event.timestampMillis,
            customRules = customRules,
            recordToChatTracker = false
        )

        // A bill the user just deleted may always be recorded again; otherwise a detail page up to 7 days old is
        // back-filled only when SQLite has no matching bill (the old 12 h limit dropped refunds opened a day later).
        // Back-filled history never moves today's balances: BalanceFreshness treats such captures as history.
        val verdict = HistoricalReentryPolicy.decide(
            deletedByUser = deletedReentryTracker.matches(previewEnriched, event.timestampMillis),
            occurredAtMillis = previewEnriched.occurredAtMillis,
            nowMillis = event.timestampMillis
        ) {
            repository.hasMatchingTransaction(
                type = previewEnriched.type,
                amountCents = previewEnriched.amountCents,
                merchant = previewEnriched.merchant,
                occurredAtMillis = previewEnriched.occurredAtMillis,
                windowMillis = 120_000L
            )
        }
        return if (verdict.allowed) {
            ScreenParseOutcome(reentryCandidate)
        } else {
            ScreenParseOutcome(null, verdict.skipReason)
        }
    }

    private suspend fun shouldSuppressAlreadyRecordedRemittanceDetail(
        activityClass: String,
        parsed: ParsedTransaction,
        screenTexts: List<String>,
        timestampMillis: Long
    ): Boolean {
        if (parsed.platform != PaymentPlatform.WECHAT || parsed.type != TransactionType.EXPENSE) return false
        val clsSimple = activityClass.substringAfterLast('.').lowercase()
        val isRemittanceDetail = clsSimple.contains("remittance") && clsSimple.contains("detail")
        if (!isRemittanceDetail) return false
        val joined = screenTexts.joinToString(" ")
        val isPaySuccess = joined.contains("支付成功") || joined.contains("付款成功")
        if (isPaySuccess) return false

        // Never suppress a bill the user explicitly deleted to re-record!
        if (deletedReentryTracker.matches(parsed, timestampMillis)) {
            return false
        }

        // Check actual SQLite ground truth around the transfer's exact embedded timestamp
        if (repository.hasMatchingTransaction(
                type = TransactionType.EXPENSE,
                amountCents = parsed.amountCents,
                merchant = parsed.merchant,
                occurredAtMillis = parsed.occurredAtMillis,
                windowMillis = 120_000L
            )
        ) {
            weChatChatTracker.consumeExternalOutgoingTransferIfAlreadyRecorded(
                peer = parsed.merchant,
                amountCents = parsed.amountCents,
                timestampMillis = timestampMillis
            )
            return true
        }

        // Only suppress via in-memory pending queue if a matching EXPENSE still exists in SQLite within 24h
        val existsIn24h = repository.hasMatchingTransaction(
            type = TransactionType.EXPENSE,
            amountCents = parsed.amountCents,
            merchant = parsed.merchant,
            occurredAtMillis = timestampMillis,
            windowMillis = 24 * 60 * 60 * 1000L
        )
        if (!existsIn24h) return false

        return weChatChatTracker.consumeExternalOutgoingTransferIfAlreadyRecorded(
            peer = parsed.merchant,
            amountCents = parsed.amountCents,
            timestampMillis = timestampMillis
        )
    }

    private fun enrichWeChatPaymentResult(
        parsed: ParsedTransaction,
        screenTexts: List<String>,
        activeChatPeer: String,
        timestampMillis: Long,
        customRules: List<CategoryRule>,
        recordToChatTracker: Boolean = false
    ): ParsedTransaction {
        return WeChatPaymentEnricher.enrich(
            parsed = parsed,
            screenTexts = screenTexts,
            activeChatPeer = activeChatPeer,
            timestampMillis = timestampMillis,
            paymentDraftTracker = paymentDraftTracker,
            chatTracker = weChatChatTracker,
            customRules = customRules,
            recordToChatTracker = recordToChatTracker
        )
    }

    fun runSimulation(scenario: SimulationScenario) {
        val now = System.currentTimeMillis()
        when (scenario) {
            SimulationScenario.WECHAT_PAY_SCREEN -> onAccessibilityScreenCaptured(
                RawAccessibilityEvent(
                    packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                    className = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                    screenTexts = listOf("支付成功", "瑞幸咖啡", "￥", "18.50", "支付方式", "零钱", "完成"),
                    timestampMillis = now
                )
            )
            SimulationScenario.WECHAT_INCOME_NOTIF -> onNotificationReceived(
                RawNotificationEvent(
                    packageName = WeChatNotificationParser.PACKAGE_WECHAT,
                    title = "微信支付",
                    content = "微信支付收款128.00元(朋友到店)",
                    timestampMillis = now
                )
            )
            SimulationScenario.WECHAT_TRANSFER_INCOME -> {
                val simPeer = "孙奇远"
                onWeChatChatSnapshotCaptured(
                    snapshot = ChatRoomTransferSnapshot(
                        peerName = simPeer,
                        bubbles = listOf(
                            ChatTransferBubble(
                                side = ChatBubbleSide.LEFT,
                                status = TransferBubbleStatus.PENDING,
                                amountCents = 6600L,
                                topPx = 1200,
                                bottomPx = 1480,
                                timeDividerAbove = "下午6:30",
                                avatarName = simPeer
                            )
                        ),
                        timestampMillis = now,
                        screenHeightPx = 2400
                    ),
                    rawDebugSummary = "模拟基线: LEFT PENDING ¥66.00"
                )
                onWeChatRemittancePageVisited(clickedInside = true)
                onWeChatChatSnapshotCaptured(
                    snapshot = ChatRoomTransferSnapshot(
                        peerName = simPeer,
                        bubbles = listOf(
                            ChatTransferBubble(
                                side = ChatBubbleSide.LEFT,
                                status = TransferBubbleStatus.ACCEPTED,
                                amountCents = 6600L,
                                topPx = 900,
                                bottomPx = 1180,
                                timeDividerAbove = "下午6:30",
                                avatarName = simPeer
                            ),
                            ChatTransferBubble(
                                side = ChatBubbleSide.RIGHT,
                                status = TransferBubbleStatus.RECEIPT,
                                amountCents = 6600L,
                                topPx = 1240,
                                bottomPx = 1520,
                                timeDividerAbove = "下午6:30"
                            )
                        ),
                        timestampMillis = now + 2_000L,
                        screenHeightPx = 2400
                    ),
                    rawDebugSummary = "模拟跃迁: LEFT ACCEPTED ¥66.00 + RIGHT RECEIPT ¥66.00"
                )
            }
            SimulationScenario.WECHAT_SEND_RED_PACKET -> {
                val simPeer = "孙奇远"
                // 1. Baseline chat before sending red packet
                onWeChatChatSnapshotCaptured(
                    snapshot = ChatRoomTransferSnapshot(
                        peerName = simPeer,
                        bubbles = emptyList(),
                        timestampMillis = now,
                        screenHeightPx = 2400,
                        redPacketBubbles = emptyList()
                    ),
                    rawDebugSummary = "模拟基线: 发红包前聊天窗"
                )
                // 2. User enters ¥20.00 on LuckyMoneyPrepareUI + confirms with 零钱
                onWeChatDraftScreenObserved(
                    activityClass = "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyNewPrepareUI",
                    screenTexts = listOf("发红包", "金额", "20.00", "元", "恭喜发财，大吉大利", "￥", "20.00", "塞钱进红包"),
                    activeChatPeer = simPeer,
                    timestampMillis = now + 500L
                )
                onWeChatDraftScreenObserved(
                    activityClass = "com.tencent.kinda.framework.widget.base.UIPageFragmentActivity",
                    screenTexts = listOf("微信红包", "￥20.00", "付款方式", "零钱(剩余¥188.00)", "请输入支付密码"),
                    activeChatPeer = simPeer,
                    timestampMillis = now + 1_000L
                )
                // 3. Returns to chat with brand-new RIGHT red packet bubble
                onWeChatChatSnapshotCaptured(
                    snapshot = ChatRoomTransferSnapshot(
                        peerName = simPeer,
                        bubbles = emptyList(),
                        timestampMillis = now + 2_500L,
                        screenHeightPx = 2400,
                        redPacketBubbles = listOf(
                            ChatRedPacketBubble(
                                side = ChatBubbleSide.RIGHT,
                                status = RedPacketBubbleStatus.UNOPENED,
                                topPx = 1600,
                                bottomPx = 1860,
                                blessing = "恭喜发财，大吉大利",
                                timeDividerAbove = "下午6:35"
                            )
                        )
                    ),
                    rawDebugSummary = "模拟发红包确认: RIGHT RP(UNOPENED) ¥20.00"
                )
            }
            SimulationScenario.WECHAT_TRANSFER_REFUND -> {
                val simPeer = "孙奇远"
                onWeChatChatSnapshotCaptured(
                    snapshot = ChatRoomTransferSnapshot(
                        peerName = simPeer,
                        bubbles = listOf(
                            ChatTransferBubble(
                                side = ChatBubbleSide.RIGHT,
                                status = TransferBubbleStatus.PENDING,
                                amountCents = 5000L,
                                topPx = 1200,
                                bottomPx = 1480,
                                timeDividerAbove = "下午6:40"
                            )
                        ),
                        timestampMillis = now,
                        screenHeightPx = 2400
                    ),
                    rawDebugSummary = "模拟基线: RIGHT PENDING ¥50.00"
                )
                onWeChatChatSnapshotCaptured(
                    snapshot = ChatRoomTransferSnapshot(
                        peerName = simPeer,
                        bubbles = listOf(
                            ChatTransferBubble(
                                side = ChatBubbleSide.RIGHT,
                                status = TransferBubbleStatus.REFUNDED,
                                amountCents = 5000L,
                                topPx = 900,
                                bottomPx = 1180,
                                timeDividerAbove = "下午6:40"
                            ),
                            ChatTransferBubble(
                                side = ChatBubbleSide.LEFT,
                                status = TransferBubbleStatus.REFUNDED,
                                amountCents = 5000L,
                                topPx = 1240,
                                bottomPx = 1520,
                                timeDividerAbove = "下午6:40",
                                avatarName = simPeer
                            )
                        ),
                        timestampMillis = now + 2_000L,
                        screenHeightPx = 2400
                    ),
                    rawDebugSummary = "模拟退还跃迁: RIGHT REFUNDED + LEFT REFUNDED ¥50.00"
                )
            }
            SimulationScenario.ALIPAY_HUABEI_SCREEN -> onAccessibilityScreenCaptured(
                RawAccessibilityEvent(
                    packageName = AccessibilityScreenParser.PACKAGE_ALIPAY,
                    screenTexts = listOf("支付成功", "滴滴出行", "已优惠￥3.00", "实付", "￥24.60", "付款方式", "花呗", "完成"),
                    timestampMillis = now
                )
            )
            SimulationScenario.BANK_SMS_DEDUP -> onBankSmsReceived(
                RawSmsEvent(
                    sender = "95555",
                    body = "【招商银行】您尾号1234储蓄卡11月27日12:05财付通消费人民币18.50元，余额8,420.50元。",
                    timestampMillis = now
                )
            )
            SimulationScenario.BANK_SALARY_SMS -> onBankSmsReceived(
                RawSmsEvent(
                    sender = "95588",
                    body = "【工商银行】您尾号8899储蓄卡代发工资收入人民币12,500.00元，可用余额28,600.00元。",
                    timestampMillis = now
                )
            )
        }
    }

    private suspend fun handleParsedTransaction(
        parsed: ParsedTransaction,
        packageOrSender: String,
        rawText: String,
        overlayEnabled: Boolean,
        overlayTimeoutSeconds: Int
    ) {
        val now = System.currentTimeMillis()
        if (liveUndoSuppression.shouldSuppress(parsed, now)) {
            repository.logUndoSuppressed(
                source = parsed.captureSource,
                packageOrSender = packageOrSender,
                rawText = rawText,
                reason = "用户刚撤销该笔误记，已抑制关联平台后续通知"
            )
            return
        }
        when (val result = repository.persistCapturedTransaction(parsed, packageOrSender, rawText)) {
            is CapturePersistResult.Inserted -> {
                val insertedNow = System.currentTimeMillis()
                if (deletedReentryTracker.consumeMatch(parsed, insertedNow)) {
                    runCatching {
                        reentryPrefs.edit().putString("entries", deletedReentryTracker.serialize(insertedNow)).apply()
                    }
                }
                if (overlayEnabled) {
                    overlay.show(result.entity, overlayTimeoutSeconds)
                }
                CaptureGuardService.refreshNotification(context)
            }
            is CapturePersistResult.Enriched -> {
                overlay.updateIfShowing(result.entity)
                CaptureGuardService.refreshNotification(context)
            }
            is CapturePersistResult.DuplicateIgnored -> {
                // Silent to prevent duplicate popups
            }
        }
    }
}
