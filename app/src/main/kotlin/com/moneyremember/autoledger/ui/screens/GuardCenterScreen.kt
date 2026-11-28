package com.moneyremember.autoledger.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moneyremember.autoledger.BuildConfig
import com.moneyremember.autoledger.capture.AccessibilityBlackboxLogger
import com.moneyremember.autoledger.capture.PermissionGuardHelper
import com.moneyremember.autoledger.capture.SimulationScenario
import com.moneyremember.autoledger.shizuku.ShizukuAvailability
import com.moneyremember.autoledger.shizuku.ShizukuGuardManager
import com.moneyremember.autoledger.ui.theme.ExpenseRed
import com.moneyremember.autoledger.ui.theme.IncomeGreen
import com.moneyremember.autoledger.ui.theme.TealPrimary
import com.moneyremember.autoledger.ui.theme.WarningAmber
import com.moneyremember.autoledger.ui.viewmodel.EmailSyncUiState
import com.moneyremember.autoledger.ui.viewmodel.LedgerViewModel
import com.moneyremember.autoledger.update.UpdateUiState
import com.moneyremember.engine.importer.BillZipExtractor
import com.moneyremember.engine.importer.EmailBillFetcher
import com.moneyremember.engine.model.MoneyFormat
import com.moneyremember.engine.rules.AutoCategorizer
import com.moneyremember.engine.update.UpdateReleaseParser
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val logTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GuardCenterScreen(
    viewModel: LedgerViewModel,
    onRequestSmsPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestLocationGuardPermission: () -> Unit,
    onPickOfficialBillCsv: () -> Unit
) {
    val context = LocalContext.current
    val health by viewModel.healthStatus.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val customRules by viewModel.customRules.collectAsState()
    val captureLogs by viewModel.captureLogs.collectAsState()
    val updateState by viewModel.updateState.collectAsState()
    val shizukuState by viewModel.shizukuState.collectAsState()
    val bgProtection by viewModel.backgroundProtectionStatus.collectAsState()
    val pendingZipImport by viewModel.pendingZipImport.collectAsState()
    val emailSyncState by viewModel.emailSyncState.collectAsState()

    var newRuleKeyword by remember { mutableStateOf("") }
    var newRuleCategory by remember { mutableStateOf("餐饮美食") }
    var budgetInput by remember(settings.monthlyBudgetCents) {
        mutableStateOf(MoneyFormat.formatYuan(settings.monthlyBudgetCents, withSymbol = false))
    }
    var repoInput by remember(settings.githubRepo) { mutableStateOf(settings.githubRepo) }
    var mirrorInput by remember(settings.mirrorProxyPrefix) { mutableStateOf(settings.mirrorProxyPrefix) }
    var showAdvancedUpdateConfig by remember { mutableStateOf(false) }
    var blackboxReport by remember { mutableStateOf(AccessibilityBlackboxLogger.buildFullDiagnosticReport(context)) }
    var showBlackboxPreview by remember { mutableStateOf(false) }
    var showShizukuCard by remember(shizukuState.daemonWatchdogRunning) {
        mutableStateOf(shizukuState.daemonWatchdogRunning || shizukuState.availability == ShizukuAvailability.READY)
    }

    var showEmailSyncPanel by remember { mutableStateOf(settings.emailAddress.isNotBlank()) }
    var emailInput by remember(settings.emailAddress) { mutableStateOf(settings.emailAddress) }
    var emailAuthInput by remember(settings.emailAuthCode) { mutableStateOf(settings.emailAuthCode) }
    var emailHostInput by remember(settings.emailImapHost) { mutableStateOf(settings.emailImapHost) }
    var emailPortInput by remember(settings.emailImapPort) { mutableStateOf(settings.emailImapPort.toString()) }
    var zipPwdInput by remember(settings.lastBillZipPassword) { mutableStateOf(settings.lastBillZipPassword) }
    var showAuthCodePlain by remember { mutableStateOf(false) }

    fun readClipboardPasswordHint(): String? {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        val text = clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
        return BillZipExtractor.extractWeChatBillPasswordHint(text)
    }

    // Password Dialog for encrypted WeChat / Alipay official bill ZIP archives
    pendingZipImport?.let { pending ->
        var dialogPwd by remember(pending.fileName, settings.lastBillZipPassword) {
            mutableStateOf(settings.lastBillZipPassword.ifBlank { readClipboardPasswordHint().orEmpty() })
        }
        AlertDialog(
            onDismissRequest = { viewModel.dismissPendingZipDialog() },
            icon = { Icon(Icons.Default.Lock, contentDescription = null, tint = TealPrimary) },
            title = { Text("输入账单 ZIP 解压密码", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "文件：${pending.fileName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = TealPrimary,
                        fontWeight = FontWeight.Medium
                    )
                    if (!pending.errorHint.isNullOrBlank()) {
                        Text(
                            text = pending.errorHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (pending.errorHint.contains("不正确")) ExpenseRed else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedTextField(
                        value = dialogPwd,
                        onValueChange = { dialogPwd = it.filter { ch -> !ch.isWhitespace() } },
                        label = { Text("6 位解压密码（在微信「微信支付」消息里）") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    TextButton(
                        onClick = {
                            val fromClip = readClipboardPasswordHint()
                            if (fromClip != null) {
                                dialogPwd = fromClip
                            } else {
                                viewModel.showToastMessage("剪贴板中未检测到 6 位数字密码")
                            }
                        }
                    ) {
                        Text("一键从剪贴板提取 6 位解压码")
                    }
                }
            },
            confirmButton = {
                Button(onClick = { viewModel.submitPendingZipPassword(dialogPwd) }) {
                    Text("解密并自动对账")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissPendingZipDialog() }) {
                    Text("取消")
                }
            }
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Health Score Header
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("全自动防漏记账中心", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            Text(
                                text = "无障碍优先（转账/发收红包/退还/收付款/微信支付服务号）+ 加密支付页精准兜底 + 通知/短信去重",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = "${health.coreScorePercent}%",
                            fontSize = 26.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (health.coreScorePercent >= 80) IncomeGreen else WarningAmber
                        )
                    }
                    LinearProgressIndicator(
                        progress = { health.coreScorePercent / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = if (health.coreScorePercent >= 80) TealPrimary else WarningAmber
                    )
                }
            }
        }

        // 2. Permission Checklist
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("核心权限一键检测", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

                    PermissionRow(
                        title = "1. 无障碍服务（最关键）",
                        subtitle = if (health.isAccessibilityZombie) {
                            "系统开关虽开，但进程已被清理断开！请点右侧关闭再重新开启"
                        } else {
                            "捕获微信/支付宝/云闪付/美团付款成功页、收款页、红包和转账详情"
                        },
                        granted = health.accessibilityLiveConnected,
                        statusOverride = if (health.isAccessibilityZombie) "已断开" else null,
                        actionLabel = if (health.isAccessibilityZombie) "去重开" else "去开启",
                        onAction = { PermissionGuardHelper.openAccessibilitySettings(context) }
                    )
                    HorizontalDivider()
                    PermissionRow(
                        title = "2. 通知使用权（最关键）",
                        subtitle = if (health.isNotificationZombie) {
                            "系统开关虽开，但后台清理导致监听假死！点右侧「一键重连」自动唤醒，无需手动重开关"
                        } else {
                            "捕获微信收款、支付宝到账、免密自动扣费与银行App动账"
                        },
                        granted = health.notificationLiveConnected,
                        statusOverride = if (health.isNotificationZombie) "已断开" else null,
                        actionLabel = if (health.isNotificationZombie) "一键重连" else "去开启",
                        onAction = {
                            if (health.isNotificationZombie) {
                                viewModel.reviveNotificationListenerNow()
                            } else {
                                PermissionGuardHelper.openNotificationListenerSettings(context)
                            }
                        }
                    )
                    if (health.isNotificationZombie) {
                        TextButton(
                            onClick = { PermissionGuardHelper.openNotificationListenerSettings(context) },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                        ) {
                            Text("若仍未恢复，点此去系统设置手动重开 →", fontSize = 12.sp)
                        }
                    }
                    HorizontalDivider()
                    PermissionRow(
                        title = "3. 悬浮窗权限",
                        subtitle = "支付后顶部弹出轻量卡片快速改分类/账户，倒计时结束自动入账",
                        granted = health.overlayPermissionGranted,
                        actionLabel = "去授权",
                        onAction = { PermissionGuardHelper.openOverlaySettings(context) }
                    )
                    HorizontalDivider()
                    PermissionRow(
                        title = "4. 银行短信监听（防漏增强）",
                        subtitle = "锁屏免密扣款或网页支付时通过银行短信实时捕获并同步余额",
                        granted = health.smsPermissionGranted,
                        actionLabel = "去授权",
                        onAction = onRequestSmsPermission
                    )
                    HorizontalDivider()
                    PermissionRow(
                        title = "5. 忽略电池优化（后台保活）",
                        subtitle = "避免系统休眠杀后台导致无障碍和通知服务中断",
                        granted = health.batteryOptimizationIgnored,
                        actionLabel = "去设置",
                        onAction = { PermissionGuardHelper.requestIgnoreBatteryOptimizations(context) }
                    )
                    HorizontalDivider()
                    PermissionRow(
                        title = "6. 通知栏权限",
                        subtitle = "展示常驻守护状态条与今日自动记账统计",
                        granted = health.postNotificationGranted,
                        actionLabel = "去开启",
                        onAction = onRequestNotificationPermission
                    )

                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = health.oemTip,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(10.dp)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { PermissionGuardHelper.openOemAutoStartSettings(context) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
                        ) {
                            Text("① 开启自启动", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = { PermissionGuardHelper.openXiaomiBatterySaverSettings(context) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
                        ) {
                            Text("② 设省电无限制", fontSize = 12.sp)
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { PermissionGuardHelper.openXiaomiSecurityCenterSettings(context) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
                        ) {
                            Text("③ 手机管家加锁", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = { PermissionGuardHelper.openXiaomiOtherPermissionsSettings(context) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
                        ) {
                            Text("④ 后台弹出权限", fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // 2.2 Enhanced Non-Root / Zero-Wi-Fi Background Protection Card (Ported from dsh-Go)
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val shieldBadgeText = when {
                        bgProtection.silentAudioActive && bgProtection.locationGuardActive -> "双保护运行中"
                        bgProtection.locationGuardActive -> "定位保护运行中"
                        bgProtection.silentAudioActive -> "静音保护运行中"
                        settings.silentAudioGuardEnabled || settings.locationGuardEnabled -> "待完成授权"
                        else -> "推荐开启"
                    }
                    val shieldBadgeColor = when {
                        bgProtection.isAnyEnhancedProtectionActive -> IncomeGreen
                        settings.silentAudioGuardEnabled || settings.locationGuardEnabled -> WarningAmber
                        else -> TealPrimary
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "防清后台增强保护（免 Wi-Fi）",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "防止小米/HyperOS 清理后台或息屏杀掉进程导致无障碍自动关闭（免 Root、免 Shizuku）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = shieldBadgeText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = shieldBadgeColor,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(shieldBadgeColor.copy(alpha = 0.13f))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }

                    HorizontalDivider()

                    // Toggle 1: Silent Background Audio (Zero permissions)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "静音音频防杀保护",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                val audioTagText = when {
                                    bgProtection.silentAudioActive -> "运行中"
                                    bgProtection.silentAudioFailed -> "设备受限"
                                    settings.silentAudioGuardEnabled -> "启动中"
                                    else -> "免权限"
                                }
                                val audioTagColor = when {
                                    bgProtection.silentAudioActive -> IncomeGreen
                                    bgProtection.silentAudioFailed -> ExpenseRed
                                    else -> TealPrimary
                                }
                                Text(
                                    text = audioTagText,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = audioTagColor,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(audioTagColor.copy(alpha = 0.12f))
                                        .padding(horizontal = 6.dp, vertical = 1.dp)
                                )
                            }
                            Text(
                                text = "循环无声空音轨（不占音频焦点，绝不打断音乐、视频与微信语音），系统清后台时自动跳过本应用",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.silentAudioGuardEnabled,
                            onCheckedChange = { viewModel.toggleSilentAudioGuard(it) }
                        )
                    }

                    HorizontalDivider()

                    // Toggle 2: Coarse Background Location FGS Protection
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "后台低功耗定位保护",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                val locTagText = when {
                                    bgProtection.locationGuardActive -> "运行中"
                                    !settings.locationGuardEnabled -> "最强防杀"
                                    !bgProtection.hasCoarseLocation -> "待授权位置"
                                    !bgProtection.hasBackgroundLocation -> "需始终允许"
                                    !bgProtection.systemLocationEnabled -> "系统定位已关"
                                    bgProtection.locationGuardFailed -> "暂不可用"
                                    else -> "启动中"
                                }
                                val locTagColor = when {
                                    bgProtection.locationGuardActive -> IncomeGreen
                                    !settings.locationGuardEnabled -> TealPrimary
                                    bgProtection.locationGuardFailed -> ExpenseRed
                                    else -> WarningAmber
                                }
                                Text(
                                    text = locTagText,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = locTagColor,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(locTagColor.copy(alpha = 0.12f))
                                        .padding(horizontal = 6.dp, vertical = 1.dp)
                                )
                            }
                            Text(
                                text = "升级为低功耗定位前台服务（60 秒网络粗略心跳、不开 GPS、绝不读取/保存或上传坐标），清后台与锁屏最难被杀",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.locationGuardEnabled,
                            onCheckedChange = { enabled ->
                                viewModel.toggleLocationGuard(enabled)
                                if (enabled && (!bgProtection.hasBackgroundLocation || !bgProtection.systemLocationEnabled)) {
                                    onRequestLocationGuardPermission()
                                }
                            }
                        )
                    }

                    if (settings.locationGuardEnabled && !bgProtection.locationGuardActive) {
                        val actionText = when {
                            !bgProtection.hasCoarseLocation -> "去授予「大致位置」权限"
                            !bgProtection.hasBackgroundLocation -> "去将位置权限设为「始终允许」（关键）"
                            !bgProtection.systemLocationEnabled -> "去开启手机「位置信息」开关"
                            else -> "重新检查定位保护状态"
                        }
                        OutlinedButton(
                            onClick = onRequestLocationGuardPermission,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(actionText, fontSize = 12.sp)
                        }
                        if (bgProtection.hasCoarseLocation && !bgProtection.hasBackgroundLocation) {
                            TextButton(
                                onClick = { PermissionGuardHelper.openAppDetailsSettings(context) },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                            ) {
                                Text("若未弹出选项，点此进应用详情 → 权限管理 → 位置信息 → 始终允许 →", fontSize = 11.sp)
                            }
                        }
                    }

                    Text(
                        text = buildString {
                            append("说明：开启任意一项后将自动持有轻量 CPU 唤醒锁防息屏冻结")
                            if (bgProtection.wakeLockHeld) append("（唤醒锁运行中）")
                            append("；可能略微增加极少量耗电，关闭开关后立即彻底释放全部资源。")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(10.dp)
                    )
                }
            }
        }

        // 2.3 Accessibility Drop Blackbox Diagnostics (Kernel ExitReasons + Live Lifecycle Timeline)
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "无障碍掉线黑匣子诊断（排查被关原因）",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "记录系统内核真实杀进程原因（ExitReasons）与无障碍断开时间线，划掉后台再打开即可复制发我精准定位",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                val report = AccessibilityBlackboxLogger.buildFullDiagnosticReport(context)
                                blackboxReport = report
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("autoledger_a11y_blackbox", report))
                                viewModel.showToastMessage("已复制完整无障碍掉线黑匣子诊断报告")
                            },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("一键复制诊断报告", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                blackboxReport = AccessibilityBlackboxLogger.buildFullDiagnosticReport(context)
                                showBlackboxPreview = !showBlackboxPreview
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                        ) {
                            Text(if (showBlackboxPreview) "收起预览" else "查看详情", fontSize = 12.sp)
                        }
                    }

                    if (showBlackboxPreview) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(
                                onClick = {
                                    blackboxReport = AccessibilityBlackboxLogger.buildFullDiagnosticReport(context)
                                    viewModel.showToastMessage("已刷新黑匣子诊断报告")
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) {
                                Text("刷新", fontSize = 12.sp)
                            }
                            TextButton(
                                onClick = {
                                    AccessibilityBlackboxLogger.clear(context)
                                    blackboxReport = AccessibilityBlackboxLogger.buildFullDiagnosticReport(context)
                                    viewModel.showToastMessage("已清空黑匣子历史轨迹")
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) {
                                Text("清空轨迹", fontSize = 12.sp, color = ExpenseRed)
                            }
                        }
                        SelectionContainer {
                            Text(
                                text = blackboxReport,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .padding(10.dp)
                            )
                        }
                    }
                }
            }
        }

        // 2.5 Shizuku Non-Root Super Keep-Alive & Daemon Watchdog Card
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val badgeText = when {
                        shizukuState.daemonWatchdogRunning -> "守护运行中"
                        shizukuState.availability == ShizukuAvailability.READY -> "已授权"
                        shizukuState.availability == ShizukuAvailability.PERMISSION_REQUIRED -> "待授权"
                        shizukuState.availability == ShizukuAvailability.NOT_RUNNING -> "未启动"
                        else -> "未安装"
                    }
                    val badgeColor = when {
                        shizukuState.daemonWatchdogRunning || shizukuState.availability == ShizukuAvailability.READY -> IncomeGreen
                        shizukuState.availability == ShizukuAvailability.PERMISSION_REQUIRED -> WarningAmber
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showShizukuCard = !showShizukuCard },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("进阶：Shizuku 守护（需 Wi-Fi，可选）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = badgeText,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = badgeColor,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(badgeColor.copy(alpha = 0.12f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                            if (!showShizukuCard) {
                                Text(
                                    text = "日常不连 Wi-Fi 无需开启，使用上方「多任务加锁 + 自启动 + 省电无限制」即可；点此展开",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        TextButton(onClick = { showShizukuCard = !showShizukuCard }) {
                            Text(if (showShizukuCard) "收起" else "展开", fontSize = 12.sp)
                        }
                    }

                    if (showShizukuCard) {
                        Text(
                            text = "手机无线调试启动 Shizuku 后，一键授予永久无障碍自愈权限 + 启动独立进程看门狗；哪怕误清后台也能 15 秒内自动拉活！",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        if (shizukuState.writeSecureSettingsGranted) {
                            Text(
                                text = "✓ 已获得 WRITE_SECURE_SETTINGS 永久自愈权限（重启手机依然生效，可自动拉起被杀的无障碍服务）",
                                style = MaterialTheme.typography.bodySmall,
                                color = IncomeGreen,
                                fontWeight = FontWeight.Medium
                            )
                        }

                        if (shizukuState.statusDetail.isNotBlank()) {
                            Text(
                                text = shizukuState.statusDetail,
                                style = MaterialTheme.typography.bodySmall,
                                color = TealPrimary
                            )
                        }

                        when (shizukuState.availability) {
                            ShizukuAvailability.NOT_INSTALLED -> {
                                Text(
                                    text = "免电脑 3 步开启：① 安装 Shizuku → ② 系统开发者选项开「无线调试」并在 Shizuku 内配对启动 → ③ 回到本页点一键授权。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                        .padding(10.dp)
                                )
                                OutlinedButton(
                                    onClick = { ShizukuGuardManager.openShizukuDownloadPage(context) },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("前往下载 Shizuku（官方开源）")
                                }
                            }
                            ShizukuAvailability.NOT_RUNNING -> {
                                Button(
                                    onClick = {
                                        if (!ShizukuGuardManager.openShizukuApp(context)) {
                                            ShizukuGuardManager.openShizukuDownloadPage(context)
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("打开 Shizuku（通过无线调试启动）")
                                }
                            }
                            ShizukuAvailability.PERMISSION_REQUIRED -> {
                                Button(
                                    onClick = { viewModel.requestShizukuPermission() },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("一键授权 Shizuku 并开启防掉线守护")
                                }
                            }
                            ShizukuAvailability.READY -> {
                                Button(
                                    onClick = { viewModel.activateShizukuSuperGuard(enableDaemon = true) },
                                    enabled = !shizukuState.isBusy,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    if (shizukuState.isBusy) {
                                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("正在注入保活白名单...")
                                    } else {
                                        Text(
                                            if (shizukuState.daemonWatchdogRunning) "重新校准白名单与无障碍/通知连接"
                                            else "一键注入永久保活 + 开启 15 秒独立守护"
                                        )
                                    }
                                }
                                if (shizukuState.daemonWatchdogRunning) {
                                    OutlinedButton(
                                        onClick = { viewModel.stopShizukuDaemon() },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("停止 Shizuku 独立看门狗")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. GitHub Releases Auto-Update & Mirror Acceleration Card (Pre-bound to wenziji/AutoLedger)
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("应用自动更新", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                text = "当前 v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE}) · 自动指向 ${settings.githubRepo}",
                                style = MaterialTheme.typography.bodySmall,
                                color = TealPrimary
                            )
                        }
                        TextButton(onClick = { showAdvancedUpdateConfig = !showAdvancedUpdateConfig }) {
                            Text(if (showAdvancedUpdateConfig) "收起" else "高级", fontSize = 12.sp)
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        UpdateReleaseParser.DEFAULT_MIRROR_PRESETS.forEach { preset ->
                            FilterChip(
                                selected = mirrorInput.trim() == preset.prefix,
                                onClick = {
                                    mirrorInput = preset.prefix
                                    viewModel.setMirrorProxyPrefix(preset.prefix)
                                },
                                label = { Text(preset.label) }
                            )
                        }
                    }

                    if (showAdvancedUpdateConfig) {
                        OutlinedTextField(
                            value = repoInput,
                            onValueChange = { repoInput = it },
                            label = { Text("自定义 GitHub 仓库（默认 wenziji-hub/AutoLedger）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = mirrorInput,
                            onValueChange = { mirrorInput = it },
                            label = { Text("国内加速镜像前缀（留空直连 GitHub）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedButton(
                            onClick = { viewModel.saveUpdateConfig(repoInput, mirrorInput) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("保存自定义更新源")
                        }
                    }

                    SettingToggleRow(
                        title = "启动 App 自动静默检查更新",
                        subtitle = "每 6 小时自动检测 ${settings.githubRepo} 最新版本",
                        checked = settings.autoCheckUpdateEnabled,
                        onCheckedChange = { viewModel.toggleAutoCheckUpdate(it) }
                    )

                    Button(
                        onClick = { viewModel.checkUpdatesNow() },
                        enabled = updateState !is UpdateUiState.Checking && updateState !is UpdateUiState.Downloading,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (updateState is UpdateUiState.Checking) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("正在检测新版本...")
                        } else {
                            Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("立即检查更新")
                        }
                    }

                    when (val st = updateState) {
                        is UpdateUiState.UpToDate -> {
                            Text("当前已是最新版本（${st.currentVersion}）", style = MaterialTheme.typography.bodySmall, color = IncomeGreen)
                        }
                        is UpdateUiState.UpdateAvailable -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color(0xFFCCFBF1))
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text("发现新版本 v${st.release.versionName}", fontWeight = FontWeight.Bold, color = TealPrimary)
                                if (st.release.changelog.isNotBlank()) {
                                    Text(st.release.changelog, style = MaterialTheme.typography.bodySmall)
                                }
                                Button(
                                    onClick = { viewModel.downloadRelease(st.release) },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("下载并覆盖安装")
                                }
                            }
                        }
                        is UpdateUiState.Downloading -> {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("正在下载 v${st.release.versionName} (${st.progressPercent}%)", style = MaterialTheme.typography.bodySmall)
                                LinearProgressIndicator(
                                    progress = { (st.progressPercent / 100f).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
                                )
                            }
                        }
                        is UpdateUiState.ReadyToInstall -> {
                            Button(
                                onClick = { viewModel.installDownloadedApk(st.apkFile) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("v${st.release.versionName} 已就绪 · 立即覆盖安装")
                            }
                        }
                        is UpdateUiState.Error -> {
                            Text(st.message, style = MaterialTheme.typography.bodySmall, color = ExpenseRed)
                        }
                        else -> {}
                    }
                }
            }
        }

        // 4. Auto-Capture & Overlay Settings
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("自动入账与悬浮窗设置", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

                    SettingToggleRow(
                        title = "开启全自动记账总开关",
                        subtitle = "自动解析所有支付通知、界面与银行短信",
                        checked = settings.autoCaptureEnabled,
                        onCheckedChange = { viewModel.toggleAutoCapture(it) }
                    )
                    SettingToggleRow(
                        title = "入账弹出轻量悬浮确认条",
                        subtitle = "关闭后将完全静默入账不弹窗",
                        checked = settings.overlayConfirmEnabled,
                        onCheckedChange = { viewModel.toggleOverlayConfirm(it) }
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "悬浮窗自动入账倒计时：${settings.overlayTimeoutSeconds} 秒",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(3, 5, 8, 12).forEach { sec ->
                                FilterChip(
                                    selected = settings.overlayTimeoutSeconds == sec,
                                    onClick = { viewModel.setOverlayTimeout(sec) },
                                    label = { Text("${sec}秒") }
                                )
                            }
                        }
                    }

                    SettingToggleRow(
                        title = "微信加密支付页精准兜底（扫码/付款码零钱必开）",
                        subtitle = if (health.needsAccessibilityReenableForScreenshot) {
                            "升级后需在系统无障碍中关闭再重开一次本服务，以激活加密页精准截屏兜底"
                        } else {
                            "仅在微信支付结果页无障碍节点为空时启用，自动裁剪顶部灵动岛，绝不扫描聊天窗"
                        },
                        checked = settings.kindaFallbackOcrEnabled,
                        onCheckedChange = { viewModel.toggleKindaFallbackOcr(it) }
                    )
                    if (settings.kindaFallbackOcrEnabled && health.needsAccessibilityReenableForScreenshot) {
                        TextButton(onClick = { PermissionGuardHelper.openAccessibilitySettings(context) }) {
                            Text("去重开无障碍服务以激活加密页兜底 →", color = WarningAmber, fontWeight = FontWeight.Medium)
                        }
                    }
                    SettingToggleRow(
                        title = "浏览零钱明细时自动补录（默认关闭）",
                        subtitle = "关闭后绝不自动扫描微信零钱明细历史流水，只记录实时发生的交易",
                        checked = settings.walletDetailSyncEnabled,
                        onCheckedChange = { viewModel.toggleWalletDetailSync(it) }
                    )
                    SettingToggleRow(
                        title = "银行短信兜底捕获",
                        subtitle = "与微信/支付宝跨源自动去重合并，并实时同步银行卡余额",
                        checked = settings.smsCaptureEnabled,
                        onCheckedChange = { viewModel.toggleSmsCapture(it) }
                    )
                    SettingToggleRow(
                        title = "隐藏最近任务卡片（强力防清后台）",
                        subtitle = "开启后本应用不在多任务列表显示，一键清理后台不会误杀自动记账",
                        checked = settings.excludeFromRecents,
                        onCheckedChange = { viewModel.toggleExcludeFromRecents(it) }
                    )
                    SettingToggleRow(
                        title = "前台守护保活服务",
                        subtitle = "在通知栏常驻显示今日记账，并支持清后台自动拉活",
                        checked = settings.foregroundGuardEnabled,
                        onCheckedChange = { viewModel.toggleForegroundGuard(it) }
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = budgetInput,
                            onValueChange = { budgetInput = it },
                            label = { Text("月度预算 (元)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(onClick = {
                            val cents = MoneyFormat.parseYuanToCents(budgetInput) ?: 0L
                            viewModel.setMonthlyBudget(cents)
                        }) {
                            Text("保存")
                        }
                    }
                }
            }
        }

        // 5. Official Bill Import (Encrypted ZIP / CSV) & QQ/163 Email Auto-Sync
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("官方账单导入与邮箱一键对账", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                text = "支持微信加密 ZIP（自动捕获/填写 6 位解压码）及 CSV，智能去重不重复记账",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = { showEmailSyncPanel = !showEmailSyncPanel }) {
                            Text(if (showEmailSyncPanel) "收起邮箱" else "配置邮箱", fontSize = 12.sp)
                        }
                    }

                    Button(
                        onClick = onPickOfficialBillCsv,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("选择本地微信 / 支付宝账单 (ZIP / CSV) 对账")
                    }

                    HorizontalDivider()

                    if (showEmailSyncPanel) {
                        Text(
                            text = "QQ / 163 / 126 / Gmail 邮箱直连一键拉取（仅存本机，TLS 加密直连）",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = TealPrimary
                        )

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            EmailBillFetcher.PROVIDER_PRESETS.forEach { preset ->
                                FilterChip(
                                    selected = emailHostInput.equals(preset.imapHost, ignoreCase = true),
                                    onClick = {
                                        emailHostInput = preset.imapHost
                                        emailPortInput = preset.imapPort.toString()
                                    },
                                    label = { Text(preset.label) }
                                )
                            }
                        }

                        val activePreset = EmailBillFetcher.PROVIDER_PRESETS.firstOrNull {
                            it.imapHost.equals(emailHostInput.trim(), ignoreCase = true)
                        }
                        if (activePreset != null) {
                            Text(
                                text = activePreset.guideHint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f))
                                    .padding(10.dp)
                            )
                        }

                        OutlinedTextField(
                            value = emailInput,
                            onValueChange = { next ->
                                emailInput = next
                                EmailBillFetcher.inferPresetForEmail(next)?.let { inferred ->
                                    emailHostInput = inferred.imapHost
                                    emailPortInput = inferred.imapPort.toString()
                                }
                            },
                            label = { Text("接收账单的邮箱地址（如 123456@qq.com）") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        OutlinedTextField(
                            value = emailAuthInput,
                            onValueChange = { emailAuthInput = it },
                            label = { Text("IMAP 授权码（非邮箱登录密码）") },
                            visualTransformation = if (showAuthCodePlain) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                TextButton(onClick = { showAuthCodePlain = !showAuthCodePlain }) {
                                    Text(if (showAuthCodePlain) "隐藏" else "显示", fontSize = 11.sp)
                                }
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = emailHostInput,
                                onValueChange = { emailHostInput = it },
                                label = { Text("IMAP 服务器") },
                                singleLine = true,
                                modifier = Modifier.weight(2f)
                            )
                            OutlinedTextField(
                                value = emailPortInput,
                                onValueChange = { emailPortInput = it.filter { ch -> ch.isDigit() } },
                                label = { Text("端口") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = zipPwdInput,
                                onValueChange = { zipPwdInput = it.filter { ch -> !ch.isWhitespace() } },
                                label = { Text("微信 6 位解压密码（可选，可自动捕获）") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedButton(
                                onClick = {
                                    val fromClip = readClipboardPasswordHint()
                                    if (fromClip != null) {
                                        zipPwdInput = fromClip
                                        viewModel.saveBillZipPassword(fromClip)
                                        viewModel.showToastMessage("已从剪贴板填入 6 位解压码")
                                    } else {
                                        viewModel.showToastMessage("剪贴板中未检测到 6 位数字密码")
                                    }
                                }
                            ) {
                                Text("粘贴", fontSize = 12.sp)
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    val port = emailPortInput.toIntOrNull() ?: 993
                                    viewModel.saveEmailBillConfig(emailInput, emailAuthInput, emailHostInput, port)
                                    if (zipPwdInput.isNotBlank()) viewModel.saveBillZipPassword(zipPwdInput)
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("保存配置")
                            }
                            Button(
                                onClick = {
                                    val port = emailPortInput.toIntOrNull() ?: 993
                                    viewModel.syncBillFromEmailNow(
                                        email = emailInput,
                                        authCode = emailAuthInput,
                                        imapHost = emailHostInput,
                                        imapPort = port,
                                        zipPasswordInput = zipPwdInput
                                    )
                                },
                                enabled = emailSyncState !is EmailSyncUiState.Syncing,
                                modifier = Modifier.weight(1.4f)
                            ) {
                                if (emailSyncState is EmailSyncUiState.Syncing) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("拉取中...")
                                } else {
                                    Icon(Icons.Default.Email, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("一键拉取对账")
                                }
                            }
                        }
                    } else {
                        OutlinedButton(
                            onClick = {
                                if (emailInput.isNotBlank() && emailAuthInput.isNotBlank()) {
                                    val port = emailPortInput.toIntOrNull() ?: 993
                                    viewModel.syncBillFromEmailNow(
                                        email = emailInput,
                                        authCode = emailAuthInput,
                                        imapHost = emailHostInput,
                                        imapPort = port,
                                        zipPasswordInput = zipPwdInput
                                    )
                                } else {
                                    showEmailSyncPanel = true
                                }
                            },
                            enabled = emailSyncState !is EmailSyncUiState.Syncing,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Email, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                if (emailInput.isNotBlank()) "一键从 $emailInput 拉取最新微信/支付宝账单"
                                else "配置 QQ / 163 邮箱一键自动拉取微信官方账单"
                            )
                        }
                    }

                    when (val es = emailSyncState) {
                        is EmailSyncUiState.Syncing -> {
                            Text(es.message, style = MaterialTheme.typography.bodySmall, color = TealPrimary)
                        }
                        is EmailSyncUiState.Success -> {
                            Text(es.message, style = MaterialTheme.typography.bodySmall, color = IncomeGreen)
                        }
                        is EmailSyncUiState.Error -> {
                            Text(es.message, style = MaterialTheme.typography.bodySmall, color = ExpenseRed)
                        }
                        else -> {}
                    }
                }
            }
        }

        // 6. Interactive Capture Simulator
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("自动捕获与去重实时测试台", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        text = "无需真实花钱！点击下方按钮模拟微信/支付宝/银行短信事件，直接验证自动解析、悬浮确认窗和跨源去重合并效果。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    SimulationScenario.entries.forEach { scenario ->
                        OutlinedButton(
                            onClick = { viewModel.runSimulation(scenario) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(scenario.title, fontWeight = FontWeight.SemiBold)
                                Text(
                                    scenario.subtitle,
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }

        // 7. Custom Smart Categorization Rules
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("自定义智能分类规则", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = newRuleKeyword,
                        onValueChange = { newRuleKeyword = it },
                        label = { Text("商户或备注关键词（如：公司食堂 / 山姆）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        AutoCategorizer.DEFAULT_EXPENSE_CATEGORIES.take(8).forEach { cat ->
                            FilterChip(
                                selected = newRuleCategory == cat,
                                onClick = { newRuleCategory = cat },
                                label = { Text(cat) }
                            )
                        }
                    }
                    Button(
                        onClick = {
                            if (newRuleKeyword.isNotBlank()) {
                                viewModel.addCustomRule(newRuleKeyword, newRuleCategory)
                                newRuleKeyword = ""
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("添加自动分类规则")
                    }

                    if (customRules.isNotEmpty()) {
                        HorizontalDivider()
                        customRules.forEach { rule ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("「${rule.keyword}」 → ${rule.category}", style = MaterialTheme.typography.bodyMedium)
                                IconButton(onClick = { viewModel.deleteCustomRule(rule.id) }) {
                                    Icon(Icons.Default.Delete, contentDescription = "删除规则", tint = ExpenseRed)
                                }
                            }
                        }
                    }
                }
            }
        }

        // 8. Raw Capture Audit Log (Copyable + Diagnostic Mode)
        item {
            fun copyTextToClipboard(label: String, text: String, toast: String) {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
                cm.setPrimaryClip(ClipData.newPlainText(label, text))
                viewModel.showToastMessage(toast)
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("捕获审计日志 (最近${captureLogs.size}条)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (captureLogs.isNotEmpty()) {
                                TextButton(onClick = {
                                    val fullDump = captureLogs.take(20).joinToString("\n---\n") { log ->
                                        val time = Instant.ofEpochMilli(log.createdAtMillis)
                                            .atZone(ZoneId.systemDefault())
                                            .format(logTimeFormatter)
                                        "[$time] ${log.source} | ${log.outcome} | ${log.packageOrSender}\n${log.detail}\n${log.rawText}"
                                    }
                                    copyTextToClipboard("AutoLedgerLogs", fullDump, "已复制全部捕获日志到剪贴板")
                                }) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("复制全部")
                                }
                                TextButton(onClick = { viewModel.clearCaptureLogs() }) {
                                    Text("清空")
                                }
                            }
                        }
                    }

                    SettingToggleRow(
                        title = "抓包诊断模式（排查漏记时开启）",
                        subtitle = "临时记录微信/支付宝页面与通知原始文本，点击日志即可一键复制",
                        checked = settings.debugVerboseCaptureLog,
                        onCheckedChange = { viewModel.toggleDebugVerboseCaptureLog(it) }
                    )

                    if (captureLogs.isEmpty()) {
                        Text(
                            text = "暂无捕获日志。产生自动记账或点击上方模拟按钮后可在此核验每笔解析与去重过程。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                captureLogs.take(15).forEach { log ->
                                    val time = Instant.ofEpochMilli(log.createdAtMillis)
                                        .atZone(ZoneId.systemDefault())
                                        .format(logTimeFormatter)
                                    val badgeColor = when (log.outcome) {
                                        "INSERTED" -> IncomeGreen
                                        "MERGED" -> TealPrimary
                                        "DUPLICATE_IGNORED" -> WarningAmber
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                                            .clickable {
                                                val single = "[$time] ${log.source} | ${log.outcome} | ${log.packageOrSender}\n${log.detail}\n${log.rawText}"
                                                copyTextToClipboard("AutoLedgerLog", single, "已复制该条日志")
                                            }
                                            .padding(10.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "${log.source} · ${log.outcome}",
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = badgeColor
                                            )
                                            Text("$time · 点此复制", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        if (log.detail.isNotBlank()) {
                                            Text(log.detail, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                        }
                                        Text(
                                            text = log.rawText,
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 4
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    statusOverride: String? = null,
    actionLabel: String,
    onAction: () -> Unit
) {
    val badgeText = statusOverride ?: if (granted) "运行中" else "未开启"
    val badgeColor = when {
        statusOverride != null -> WarningAmber
        granted -> IncomeGreen
        else -> ExpenseRed
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = badgeText,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = badgeColor,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(badgeColor.copy(alpha = 0.12f))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        if (!granted) {
            Button(
                onClick = onAction,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(actionLabel, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
