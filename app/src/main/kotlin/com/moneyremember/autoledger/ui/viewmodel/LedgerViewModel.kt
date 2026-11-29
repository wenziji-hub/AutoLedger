package com.moneyremember.autoledger.ui.viewmodel

import android.app.Application
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.moneyremember.autoledger.AutoLedgerApp
import com.moneyremember.autoledger.capture.AutoLedgerAccessibilityService
import com.moneyremember.autoledger.capture.CaptureGuardService
import com.moneyremember.autoledger.capture.CaptureHealthStatus
import com.moneyremember.autoledger.capture.PaymentNotificationListenerService
import com.moneyremember.autoledger.capture.PermissionGuardHelper
import com.moneyremember.autoledger.capture.SimulationScenario
import com.moneyremember.autoledger.data.db.AccountEntity
import com.moneyremember.autoledger.data.db.CategoryRuleEntity
import com.moneyremember.autoledger.data.db.CategorySumRow
import com.moneyremember.autoledger.data.db.RawCaptureLogEntity
import com.moneyremember.autoledger.data.db.TransactionEntity
import com.moneyremember.autoledger.data.prefs.AppSettings
import com.moneyremember.autoledger.shizuku.ShizukuGuardManager
import com.moneyremember.autoledger.shizuku.ShizukuGuardUiState
import com.moneyremember.autoledger.update.UpdateUiState
import com.moneyremember.engine.importer.BillZipPasswordRequiredException
import com.moneyremember.engine.importer.BillZipWrongPasswordException
import com.moneyremember.engine.importer.EmailBillConfig
import com.moneyremember.engine.importer.EmailBillFetcher
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.update.RemoteReleaseInfo
import com.moneyremember.engine.update.UpdateReleaseParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

enum class LedgerFilter(val label: String) {
    ALL("全部"),
    WECHAT("微信"),
    ALIPAY("支付宝"),
    BANK("银行"),
    UNCONFIRMED("待核")
}

data class PendingZipImport(
    val fileName: String,
    val bytes: ByteArray,
    val errorHint: String? = null
)

sealed class EmailSyncUiState {
    data object Idle : EmailSyncUiState()
    data class Syncing(val message: String) : EmailSyncUiState()
    data class Success(val message: String) : EmailSyncUiState()
    data class Error(val message: String) : EmailSyncUiState()
}

/** Health re-check cadence while a screen observes it; cheap binder reads, and it lets debounce windows expire. */
private const val HEALTH_TICK_MILLIS = 1_500L

@OptIn(ExperimentalCoroutinesApi::class)
class LedgerViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as AutoLedgerApp
    private val repository = app.repository
    private val settingsStore = app.settingsStore
    private val updateManager = app.updateManager

    private val _selectedMonth = MutableStateFlow(YearMonth.now())
    val selectedMonth: StateFlow<YearMonth> = _selectedMonth

    private val _filter = MutableStateFlow(LedgerFilter.ALL)
    val filter: StateFlow<LedgerFilter> = _filter

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery

    private val _healthRefreshTick = MutableStateFlow(0L)

    /**
     * Re-evaluated on explicit refreshes, on every service connect/disconnect, whenever either secure setting changes
     * (ContentObserver, so a background re-add repaints at once), and on a light 1.5 s tick while a screen is
     * subscribed (lets the debounce windows in [PermissionGuardHelper] expire without waiting for another event).
     */
    val healthStatus: StateFlow<CaptureHealthStatus> = merge(
        _healthRefreshTick.map { },
        secureSettingsChanges(application),
        flow {
            while (true) {
                emit(Unit)
                delay(HEALTH_TICK_MILLIS)
            }
        },
        AutoLedgerAccessibilityService.isConnected.map { },
        AutoLedgerAccessibilityService.canTakeScreenshot.map { },
        PaymentNotificationListenerService.isConnected.map { }
    ).map { PermissionGuardHelper.checkHealth(application) }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PermissionGuardHelper.checkHealth(application))

    private fun secureSettingsChanges(app: Application): Flow<Unit> = callbackFlow {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                trySend(Unit)
            }
        }
        val resolver = app.contentResolver
        runCatching {
            resolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false,
                observer
            )
            resolver.registerContentObserver(Settings.Secure.getUriFor("enabled_notification_listeners"), false, observer)
        }
        trySend(Unit)
        awaitClose { runCatching { resolver.unregisterContentObserver(observer) } }
    }

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner

    private val _pendingZipImport = MutableStateFlow<PendingZipImport?>(null)
    val pendingZipImport: StateFlow<PendingZipImport?> = _pendingZipImport

    private val _emailSyncState = MutableStateFlow<EmailSyncUiState>(EmailSyncUiState.Idle)
    val emailSyncState: StateFlow<EmailSyncUiState> = _emailSyncState

    val updateState: StateFlow<UpdateUiState> = updateManager.state
    val shizukuState: StateFlow<ShizukuGuardUiState> = ShizukuGuardManager.state

    val settings: StateFlow<AppSettings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())

    private val monthRangeFlow = _selectedMonth.flatMapLatest { ym ->
        val (start, end) = monthBounds(ym)
        repository.observeTransactionsInRange(start, end)
    }

    val monthTransactions: StateFlow<List<TransactionEntity>> = monthRangeFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val filteredTransactions: StateFlow<List<TransactionEntity>> = combine(
        monthRangeFlow,
        _filter,
        _searchQuery
    ) { list, filter, query ->
        list.filter { tx ->
            val matchFilter = when (filter) {
                LedgerFilter.ALL -> true
                LedgerFilter.WECHAT -> tx.txPlatform() == PaymentPlatform.WECHAT
                LedgerFilter.ALIPAY -> tx.txPlatform() == PaymentPlatform.ALIPAY
                LedgerFilter.BANK -> tx.txPlatform() == PaymentPlatform.BANK_CARD || tx.txPlatform() == PaymentPlatform.UNIONPAY
                LedgerFilter.UNCONFIRMED -> !tx.confirmedByUser
            }
            val q = query.trim()
            val matchQuery = q.isEmpty() ||
                tx.merchant.contains(q, ignoreCase = true) ||
                tx.category.contains(q, ignoreCase = true) ||
                tx.accountName.contains(q, ignoreCase = true) ||
                tx.note.contains(q, ignoreCase = true)
            matchFilter && matchQuery
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val monthExpenseCents: StateFlow<Long> = _selectedMonth.flatMapLatest { ym ->
        val (start, end) = monthBounds(ym)
        repository.observeTotalByType(TransactionType.EXPENSE, start, end)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    val monthIncomeCents: StateFlow<Long> = _selectedMonth.flatMapLatest { ym ->
        val (start, end) = monthBounds(ym)
        repository.observeTotalByType(TransactionType.INCOME, start, end)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    val expenseCategorySummary: StateFlow<List<CategorySumRow>> = _selectedMonth.flatMapLatest { ym ->
        val (start, end) = monthBounds(ym)
        repository.observeCategorySummary(TransactionType.EXPENSE, start, end)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val incomeCategorySummary: StateFlow<List<CategorySumRow>> = _selectedMonth.flatMapLatest { ym ->
        val (start, end) = monthBounds(ym)
        repository.observeCategorySummary(TransactionType.INCOME, start, end)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val accounts: StateFlow<List<AccountEntity>> = repository.observeAccounts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val customRules: StateFlow<List<CategoryRuleEntity>> = repository.observeCustomRules()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val captureLogs: StateFlow<List<RawCaptureLogEntity>> = repository.observeCaptureLogs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun refreshHealthStatus() {
        ShizukuGuardManager.refreshState(app)
        _healthRefreshTick.value += 1L
    }

    fun requestShizukuPermission() {
        val ok = ShizukuGuardManager.requestShizukuPermission()
        if (!ok) {
            _statusBanner.value = "请先打开 Shizuku App 并通过无线调试启动服务"
        }
    }

    fun activateShizukuSuperGuard(enableDaemon: Boolean = true) {
        viewModelScope.launch {
            val res = ShizukuGuardManager.applySuperKeepAliveAndStartDaemon(app, enableDaemon = enableDaemon)
            _healthRefreshTick.value += 1L
            res.onSuccess { msg ->
                _statusBanner.value = msg.substringBefore(" (OK|")
            }.onFailure { err ->
                _statusBanner.value = err.message ?: "Shizuku 保活执行失败"
            }
        }
    }

    fun stopShizukuDaemon() {
        viewModelScope.launch {
            ShizukuGuardManager.stopDaemonWatchdog(app)
            _healthRefreshTick.value += 1L
            _statusBanner.value = "已停止 Shizuku 独立看门狗守护"
        }
    }

    fun reviveNotificationListenerNow() {
        val started = PaymentNotificationListenerService.ensureBoundOrRevive(app, forceToggle = true)
        if (!started) {
            _statusBanner.value = "请先在系统设置中勾选开启「自动记账」通知使用权"
            return
        }
        _statusBanner.value = "正在强制自愈重连通知使用权..."
        viewModelScope.launch {
            delay(950L)
            _healthRefreshTick.value += 1L
            if (PaymentNotificationListenerService.isConnected.value) {
                _statusBanner.value = "通知使用权已自动恢复连接"
            } else {
                _statusBanner.value = "系统仍未响应，可点击下方按钮去系统设置手动关闭再重开一次"
            }
        }
    }

    fun previousMonth() {
        _selectedMonth.value = _selectedMonth.value.minusMonths(1)
    }

    fun nextMonth() {
        _selectedMonth.value = _selectedMonth.value.plusMonths(1)
    }

    fun setFilter(filter: LedgerFilter) {
        _filter.value = filter
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun clearBanner() {
        _statusBanner.value = null
    }

    // ---- Auto-Update (GitHub Releases + Mirror Acceleration) ----

    fun saveUpdateConfig(repoInput: String, mirrorPrefix: String) {
        viewModelScope.launch {
            val normalized = UpdateReleaseParser.normalizeRepoSlug(repoInput)
            if (repoInput.isNotBlank() && normalized == null) {
                _statusBanner.value = "仓库格式有误，请输入 owner/repo（如 yourname/auto-ledger）"
                return@launch
            }
            settingsStore.setGitHubRepo(normalized ?: "")
            settingsStore.setMirrorProxyPrefix(mirrorPrefix.trim())
            _statusBanner.value = "更新源配置已保存"
        }
    }

    fun setMirrorProxyPrefix(prefix: String) {
        viewModelScope.launch {
            settingsStore.setMirrorProxyPrefix(prefix.trim())
        }
    }

    fun toggleAutoCheckUpdate(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.setAutoCheckUpdateEnabled(enabled)
        }
    }

    fun checkUpdatesNow() {
        viewModelScope.launch {
            val currentSettings = settingsStore.current()
            settingsStore.setLastUpdateCheckMillis(System.currentTimeMillis())
            updateManager.checkForUpdates(
                repoInput = currentSettings.githubRepo,
                mirrorPrefix = currentSettings.mirrorProxyPrefix,
                silentIfUpToDate = false
            )
        }
    }

    fun autoCheckUpdateOnLaunchIfDue() {
        viewModelScope.launch {
            val currentSettings = settingsStore.current()
            if (!currentSettings.autoCheckUpdateEnabled || currentSettings.githubRepo.isBlank()) return@launch
            val sixHoursMs = 6L * 60L * 60L * 1000L
            if (System.currentTimeMillis() - currentSettings.lastUpdateCheckMillis < sixHoursMs) return@launch

            settingsStore.setLastUpdateCheckMillis(System.currentTimeMillis())
            updateManager.checkForUpdates(
                repoInput = currentSettings.githubRepo,
                mirrorPrefix = currentSettings.mirrorProxyPrefix,
                silentIfUpToDate = true
            )
        }
    }

    fun downloadRelease(release: RemoteReleaseInfo) {
        viewModelScope.launch {
            val currentSettings = settingsStore.current()
            val result = updateManager.downloadUpdate(release, currentSettings.mirrorProxyPrefix)
            if (result is UpdateUiState.ReadyToInstall) {
                installDownloadedApk(result.apkFile)
            }
        }
    }

    fun installDownloadedApk(apkFile: File) {
        val launched = updateManager.launchApkInstaller(apkFile)
        if (!launched) {
            _statusBanner.value = "请先允许「自动记账」安装更新包，授权后再次点击「立即安装」"
        }
    }

    // ---- Ledger CRUD ----

    fun addManualTransaction(
        amountCents: Long,
        type: TransactionType,
        merchant: String,
        category: String,
        accountName: String,
        note: String
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.addManualTransaction(amountCents, type, merchant, category, accountName, note)
            CaptureGuardService.refreshNotification(getApplication())
            _statusBanner.value = "已记录一笔${type.label}"
        }
    }

    fun updateTransaction(entity: TransactionEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.updateTransaction(entity)
            _statusBanner.value = "已更新账单记录"
        }
    }

    fun deleteTransaction(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val deleted = repository.deleteTransaction(id)
            if (deleted != null) {
                app.captureCoordinator.onTransactionsDeleted(listOf(deleted))
            }
            CaptureGuardService.refreshNotification(getApplication())
            _statusBanner.value = "已删除该条记录"
        }
    }

    fun deleteTransactionsBatch(ids: Set<Long>) {
        if (ids.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val deleted = repository.deleteTransactionsBatch(ids)
            if (deleted.isNotEmpty()) {
                app.captureCoordinator.onTransactionsDeleted(deleted)
            }
            CaptureGuardService.refreshNotification(getApplication())
            _statusBanner.value = "已批量删除 ${deleted.size} 笔账单"
        }
    }

    fun updateCategoryBatch(ids: Set<Long>, category: String) {
        if (ids.isEmpty() || category.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val count = repository.updateCategoryBatch(ids, category)
            _statusBanner.value = "已将 $count 笔账单归类为「$category」"
        }
    }

    fun updateAccountBalance(accountId: Long, balanceCents: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.updateAccountBalance(accountId, balanceCents)
            _statusBanner.value = "账户余额已校准"
        }
    }

    fun addAccount(name: String, platform: PaymentPlatform, balanceCents: Long, isCredit: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.addAccount(name, platform, balanceCents, isCredit)
            _statusBanner.value = "已添加账户：$name"
        }
    }

    fun deleteAccountsBatch(ids: Set<Long>) {
        if (ids.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val count = repository.deleteAccountsBatch(ids)
            _statusBanner.value = "已删除 $count 个资产账户"
        }
    }

    fun zeroAccountBalancesBatch(ids: Set<Long>) {
        if (ids.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val count = repository.zeroAccountBalancesBatch(ids)
            _statusBanner.value = "已将 $count 个账户余额清零"
        }
    }
    fun addCustomRule(keyword: String, category: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.addCustomRule(keyword, category)
            _statusBanner.value = "已添加规则：「$keyword」→ $category"
        }
    }

    fun deleteCustomRule(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.deleteCustomRule(id)
        }
    }

    fun clearCaptureLogs() {
        viewModelScope.launch(Dispatchers.IO) {
            repository.clearCaptureLogs()
            _statusBanner.value = "已清空捕获日志"
        }
    }

    fun toggleAutoCapture(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.setAutoCaptureEnabled(enabled)
            if (enabled && settings.value.foregroundGuardEnabled) {
                CaptureGuardService.start(getApplication())
            } else if (!enabled) {
                CaptureGuardService.stop(getApplication())
            }
        }
    }

    fun toggleOverlayConfirm(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setOverlayConfirmEnabled(enabled) }
    }

    fun setOverlayTimeout(seconds: Int) {
        viewModelScope.launch { settingsStore.setOverlayTimeoutSeconds(seconds) }
    }

    fun toggleSmsCapture(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setSmsCaptureEnabled(enabled) }
    }

    fun toggleKindaFallbackOcr(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setKindaFallbackOcrEnabled(enabled) }
    }

    fun toggleWalletDetailSync(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.setWalletDetailSyncEnabled(enabled)
            _statusBanner.value = if (enabled) {
                "已开启：查看微信零钱明细时自动补录漏记账单"
            } else {
                "已关闭：不再扫描微信零钱明细历史流水，仅实时记录新交易"
            }
        }
    }

    fun toggleForegroundGuard(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.setForegroundGuardEnabled(enabled)
            if (enabled) CaptureGuardService.start(getApplication()) else CaptureGuardService.stop(getApplication())
        }
    }

    fun toggleExcludeFromRecents(excluded: Boolean) {
        viewModelScope.launch {
            settingsStore.setExcludeFromRecents(excluded)
            _statusBanner.value = if (excluded) {
                "已开启隐藏最近任务卡片，一键清理后台将不再误杀自动记账"
            } else {
                "已恢复显示最近任务卡片（建议在多任务页手动加锁防清理）"
            }
        }
    }

    fun toggleDebugVerboseCaptureLog(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.setDebugVerboseCaptureLog(enabled)
            _statusBanner.value = if (enabled) {
                "已开启抓包诊断模式：请回微信操作一次收款后回来复制日志"
            } else {
                "已关闭抓包诊断模式"
            }
        }
    }

    fun showToastMessage(msg: String) {
        _statusBanner.value = msg
    }

    fun setMonthlyBudget(cents: Long) {
        viewModelScope.launch {
            settingsStore.setMonthlyBudgetCents(cents)
            _statusBanner.value = "月度预算已更新"
        }
    }

    fun runSimulation(scenario: SimulationScenario) {
        app.captureCoordinator.runSimulation(scenario)
        _statusBanner.value = "已触发模拟事件：${scenario.title}"
    }

    // ---- Official Bill Import (Encrypted ZIP / CSV) & QQ/163 Email Sync ----

    fun saveEmailBillConfig(email: String, authCode: String, imapHost: String, imapPort: Int) {
        viewModelScope.launch {
            settingsStore.saveEmailBillConfig(email, authCode, imapHost, imapPort)
            _statusBanner.value = "邮箱拉取配置已保存到本机"
        }
    }

    fun saveBillZipPassword(password: String) {
        viewModelScope.launch {
            settingsStore.setLastBillZipPassword(password)
        }
    }

    fun importBillFileFromUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val resolver = getApplication<Application>().contentResolver
                val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes == null || bytes.isEmpty()) {
                    _statusBanner.value = "无法读取所选账单文件"
                    return@launch
                }
                val fileName = uri.lastPathSegment?.substringAfterLast('/') ?: "official_bill"
                val savedPwd = settingsStore.current().lastBillZipPassword.ifBlank { null }
                tryImportBillBytes(bytes, fileName, savedPwd)
            } catch (e: Exception) {
                _statusBanner.value = "导入账单失败：${e.message}"
            }
        }
    }

    fun submitPendingZipPassword(password: String) {
        val pending = _pendingZipImport.value ?: return
        val cleanPwd = password.trim()
        if (cleanPwd.isEmpty()) {
            _pendingZipImport.value = pending.copy(errorHint = "请输入微信/支付宝发送的 6 位数字解压密码")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            settingsStore.setLastBillZipPassword(cleanPwd)
            tryImportBillBytes(pending.bytes, pending.fileName, cleanPwd)
        }
    }

    fun dismissPendingZipDialog() {
        _pendingZipImport.value = null
    }

    fun syncBillFromEmailNow(
        email: String,
        authCode: String,
        imapHost: String,
        imapPort: Int,
        zipPasswordInput: String
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val cleanEmail = email.trim()
            val cleanAuth = authCode.trim()
            val cleanHost = imapHost.trim().ifBlank {
                EmailBillFetcher.inferPresetForEmail(cleanEmail)?.imapHost ?: "imap.qq.com"
            }
            val cleanPwd = zipPasswordInput.trim()

            if (cleanEmail.isBlank() || cleanAuth.isBlank()) {
                _emailSyncState.value = EmailSyncUiState.Error("请先填写邮箱地址和 IMAP 授权码")
                return@launch
            }

            settingsStore.saveEmailBillConfig(cleanEmail, cleanAuth, cleanHost, imapPort)
            if (cleanPwd.isNotBlank()) {
                settingsStore.setLastBillZipPassword(cleanPwd)
            }

            _emailSyncState.value = EmailSyncUiState.Syncing("正在安全连接 $cleanHost 并检索最近微信/支付宝账单邮件...")
            try {
                val fetched = EmailBillFetcher.fetchLatestBillAttachments(
                    config = EmailBillConfig(
                        email = cleanEmail,
                        authCode = cleanAuth,
                        imapHost = cleanHost,
                        imapPort = imapPort
                    ),
                    maxRecentMessages = 30,
                    maxMatchedEmails = 2
                )

                if (fetched.attachments.isEmpty()) {
                    val msg = "已扫描最近 ${fetched.scannedCount} 封邮件，未找到微信/支付宝账单 ZIP 或 CSV 附件。请先在微信「钱包→账单→下载账单」发送到此邮箱。"
                    _emailSyncState.value = EmailSyncUiState.Error(msg)
                    return@launch
                }

                val latest = fetched.attachments.first()
                _emailSyncState.value = EmailSyncUiState.Syncing("已下载「${latest.fileName}」，正在解密并智能去重对账...")
                val resolvedPwd = cleanPwd.ifBlank { settingsStore.current().lastBillZipPassword }.ifBlank { null }

                try {
                    val report = repository.importOfficialBillBytes(
                        bytes = latest.bytes,
                        fileNameHint = latest.fileName,
                        password = resolvedPwd
                    )
                    CaptureGuardService.refreshNotification(getApplication())
                    val summary = "${report.sourceLabel}同步成功（${latest.fileName}）：补录 ${report.toInsert.size} 笔，补全 ${report.toMerge.size} 笔，去重跳过 ${report.duplicatesSkipped} 笔"
                    _emailSyncState.value = EmailSyncUiState.Success(summary)
                    _statusBanner.value = summary
                } catch (_: BillZipPasswordRequiredException) {
                    _emailSyncState.value = EmailSyncUiState.Idle
                    _pendingZipImport.value = PendingZipImport(
                        fileName = latest.fileName,
                        bytes = latest.bytes,
                        errorHint = "已从邮箱下载加密账单，请输入微信「微信支付」发来的 6 位解压密码"
                    )
                } catch (wp: BillZipWrongPasswordException) {
                    _emailSyncState.value = EmailSyncUiState.Idle
                    _pendingZipImport.value = PendingZipImport(
                        fileName = latest.fileName,
                        bytes = latest.bytes,
                        errorHint = wp.message
                    )
                }
            } catch (e: Exception) {
                val msg = e.message ?: "邮箱连接失败，请检查网络和 IMAP 授权码"
                _emailSyncState.value = EmailSyncUiState.Error(msg)
            }
        }
    }

    private suspend fun tryImportBillBytes(bytes: ByteArray, fileName: String, password: String?) {
        try {
            val report = repository.importOfficialBillBytes(bytes, fileNameHint = fileName, password = password)
            _pendingZipImport.value = null
            CaptureGuardService.refreshNotification(getApplication())
            val summary = "${report.sourceLabel}对账完成：补录 ${report.toInsert.size} 笔，补全 ${report.toMerge.size} 笔，跳过重复 ${report.duplicatesSkipped} 笔"
            _statusBanner.value = summary
            _emailSyncState.value = EmailSyncUiState.Success(summary)
        } catch (_: BillZipPasswordRequiredException) {
            _pendingZipImport.value = PendingZipImport(
                fileName = fileName,
                bytes = bytes,
                errorHint = "请输入微信/支付宝发送的 6 位数字解压密码"
            )
        } catch (wp: BillZipWrongPasswordException) {
            _pendingZipImport.value = PendingZipImport(
                fileName = fileName,
                bytes = bytes,
                errorHint = wp.message
            )
        } catch (e: Exception) {
            _pendingZipImport.value = null
            _statusBanner.value = "导入账单失败：${e.message}"
        }
    }

    fun dailyExpenseMap(transactions: List<TransactionEntity>): Map<Int, Long> {
        val zone = ZoneId.systemDefault()
        return transactions
            .filter { it.txType() == TransactionType.EXPENSE }
            .groupBy { Instant.ofEpochMilli(it.occurredAtMillis).atZone(zone).dayOfMonth }
            .mapValues { (_, list) -> list.sumOf { it.amountCents } }
    }

    private fun monthBounds(ym: YearMonth): Pair<Long, Long> {
        val zone = ZoneId.systemDefault()
        val start = ym.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = ym.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L
        return Pair(start, end)
    }
}
