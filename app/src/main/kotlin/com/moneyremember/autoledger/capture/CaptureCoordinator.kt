package com.moneyremember.autoledger.capture

import android.content.Context
import com.moneyremember.autoledger.data.prefs.AppSettingsStore
import com.moneyremember.autoledger.data.repository.CapturePersistResult
import com.moneyremember.autoledger.data.repository.LedgerRepository
import com.moneyremember.autoledger.overlay.FloatingConfirmOverlay
import com.moneyremember.engine.CaptureEngine
import com.moneyremember.engine.importer.BillZipExtractor
import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.RawAccessibilityEvent
import com.moneyremember.engine.model.RawNotificationEvent
import com.moneyremember.engine.model.RawSmsEvent
import com.moneyremember.engine.parser.AccessibilityScreenParser
import com.moneyremember.engine.parser.AlipayNotificationParser
import com.moneyremember.engine.parser.ChatBubbleSide
import com.moneyremember.engine.parser.ChatRoomTransferSnapshot
import com.moneyremember.engine.parser.ChatTransferBubble
import com.moneyremember.engine.parser.TransferBubbleStatus
import com.moneyremember.engine.parser.WeChatBalanceParser
import com.moneyremember.engine.parser.WeChatChatTransferTracker
import com.moneyremember.engine.parser.WeChatNotificationParser
import com.moneyremember.engine.parser.WeChatPayServiceCardTracker
import com.moneyremember.engine.parser.WeChatPayServiceSnapshot
import com.moneyremember.engine.parser.WeChatWalletDetailParser
import com.moneyremember.engine.rules.AutoCategorizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

enum class SimulationScenario(val title: String, val subtitle: String) {
    WECHAT_PAY_SCREEN("模拟微信扫码付款", "无障碍捕获：瑞幸咖啡 ¥18.50 (招商银行1234)"),
    WECHAT_INCOME_NOTIF("模拟微信收款通知", "通知捕获：微信支付收款 ¥128.00"),
    WECHAT_TRANSFER_INCOME("模拟好友转账点收款(纯无障碍)", "聊天窗状态机捕获：孙奇远 ¥66.00 (请收款→已收款，零OCR)"),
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

                // 2. Arm real-time friend transfer tracker when WeChat sends "[转账] 已被接收" or "[转账] 请你确认收钱"
                val armed = weChatChatTracker.armFromNotification(event.title, event.content, event.timestampMillis)
                if (armed != null) {
                    val (peer, expectedType) = armed
                    repository.logSkippedCapture(
                        source = CaptureSource.NOTIFICATION,
                        packageOrSender = event.packageName,
                        rawText = "${event.title} | ${event.content}".replace("\n", " / "),
                        reason = "已唤醒好友转账实时追踪(${peer.ifBlank { "好友" }} · ${expectedType.label})，打开聊天页即刻捕获"
                    )
                }

                // 3. Arm 「微信支付 / 微信收款助手」 voucher card tracker for QR pay/receive notifications
                weChatPayServiceTracker.armFromServiceNotification(event.title, event.content, event.timestampMillis)
            }

            val customRules = repository.getCustomEngineRules()
            val parsed = engine.parseNotification(event, customRules)
            if (parsed == null) {
                val shouldAudit = settings.debugVerboseCaptureLog ||
                    (event.packageName == WeChatNotificationParser.PACKAGE_WECHAT &&
                        WeChatNotificationParser.isPotentiallyPayRelated(event) &&
                        !event.content.contains("已被接收") &&
                        !event.content.contains("请你确认收钱")) ||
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

    fun onWeChatChatSnapshotCaptured(snapshot: ChatRoomTransferSnapshot, rawDebugSummary: String) {
        scope.launch {
            val settings = settingsStore.current()
            if (!settings.autoCaptureEnabled) return@launch

            val matches = weChatChatTracker.evaluate(snapshot)
            if (matches.isEmpty()) {
                if (settings.debugVerboseCaptureLog && snapshot.bubbles.isNotEmpty()) {
                    repository.logSkippedCapture(
                        source = CaptureSource.ACCESSIBILITY,
                        packageOrSender = "ChattingMainUI",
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

    fun onAccessibilityScreenCaptured(event: RawAccessibilityEvent) {
        scope.launch {
            val settings = settingsStore.current()
            if (!settings.autoCaptureEnabled) return@launch

            // 1. Incremental sync on WeChat 「零钱明细」 / 「零钱通明细」 (backfills missed QR/red-packet/transfers + exact balance!)
            val walletDetailBatch = WeChatWalletDetailParser.parse(event)
            if (walletDetailBatch != null) {
                val synced = repository.syncWeChatWalletDetailBatch(walletDetailBatch)
                if (synced > 0) {
                    CaptureGuardService.refreshNotification(context)
                }
                return@launch
            }

            // 2. Auto-calibrate live WeChat / Alipay wallet balance whenever user views 钱包 / 我的零钱 / 余额
            val balanceSyncs = WeChatBalanceParser.parse(event)
            if (balanceSyncs.isNotEmpty()) {
                repository.syncLiveWalletBalances(balanceSyncs)
                return@launch
            }

            // 3. Parse payment result / red packet / QR receipt / bill detail pages via pure Accessibility
            val customRules = repository.getCustomEngineRules()
            val parsed = engine.parseAccessibility(event, customRules)
            if (parsed == null) {
                if (settings.debugVerboseCaptureLog || AccessibilityScreenParser.isPotentiallyPayScreen(event)) {
                    val clsShort = event.className.substringAfterLast('.').ifBlank { event.packageName }
                    repository.logSkippedCapture(
                        source = CaptureSource.ACCESSIBILITY,
                        packageOrSender = clsShort,
                        rawText = event.screenTexts.take(24).joinToString(" | "),
                        reason = if (settings.debugVerboseCaptureLog) "诊断模式 · 无障碍节点($clsShort)" else "无障碍节点未命中完成态或金额"
                    )
                }
                return@launch
            }

            handleParsedTransaction(
                parsed = parsed,
                packageOrSender = event.packageName,
                rawText = event.screenTexts.take(12).joinToString(" | "),
                overlayEnabled = settings.overlayConfirmEnabled,
                overlayTimeoutSeconds = settings.overlayTimeoutSeconds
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

    fun runSimulation(scenario: SimulationScenario) {
        val now = System.currentTimeMillis()
        when (scenario) {
            SimulationScenario.WECHAT_PAY_SCREEN -> onAccessibilityScreenCaptured(
                RawAccessibilityEvent(
                    packageName = AccessibilityScreenParser.PACKAGE_WECHAT,
                    screenTexts = listOf("支付成功", "瑞幸咖啡", "￥", "18.50", "支付方式", "招商银行储蓄卡(1234)", "完成"),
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
                // Simulate pure-Accessibility ChattingMainUI state transition: LEFT PENDING -> LEFT ACCEPTED + RIGHT RECEIPT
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
        parsed: com.moneyremember.engine.model.ParsedTransaction,
        packageOrSender: String,
        rawText: String,
        overlayEnabled: Boolean,
        overlayTimeoutSeconds: Int
    ) {
        when (val result = repository.persistCapturedTransaction(parsed, packageOrSender, rawText)) {
            is CapturePersistResult.Inserted -> {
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
