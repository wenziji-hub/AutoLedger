package com.moneyremember.autoledger.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moneyremember.autoledger.data.db.AccountEntity
import com.moneyremember.autoledger.ui.components.MetallicCardTone
import com.moneyremember.autoledger.ui.components.MetallicHeroCard
import com.moneyremember.autoledger.ui.theme.ExpenseRed
import com.moneyremember.autoledger.ui.theme.IncomeGreen
import com.moneyremember.autoledger.ui.theme.TealPrimary
import com.moneyremember.autoledger.ui.viewmodel.LedgerViewModel
import com.moneyremember.engine.model.MoneyFormat
import com.moneyremember.engine.model.PaymentPlatform
import kotlin.math.abs

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AccountsScreen(viewModel: LedgerViewModel) {
    val accounts by viewModel.accounts.collectAsState()
    val haptics = LocalHapticFeedback.current

    var editingAccount by remember { mutableStateOf<AccountEntity?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }

    var selectionModeActive by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var showBatchZeroConfirm by remember { mutableStateOf(false) }
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }

    val visibleIdSet = remember(accounts) { accounts.map { it.id }.toSet() }
    LaunchedEffect(visibleIdSet) {
        if (selectedIds.isNotEmpty()) {
            val pruned = selectedIds.intersect(visibleIdSet)
            if (pruned != selectedIds) selectedIds = pruned
        }
        if (visibleIdSet.isEmpty() && selectionModeActive) {
            selectionModeActive = false
            selectedIds = emptySet()
        }
    }

    fun exitSelectionMode() {
        selectionModeActive = false
        selectedIds = emptySet()
    }

    fun toggleSelection(id: Long) {
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }

    BackHandler(enabled = selectionModeActive) {
        exitSelectionMode()
    }

    val allSelected = visibleIdSet.isNotEmpty() && selectedIds.size == visibleIdSet.size
    val selectedBalanceSum = remember(accounts, selectedIds) {
        accounts.filter { it.id in selectedIds }.sumOf { it.balanceCents }
    }

    val positiveAssets = accounts.filter { !it.isCredit }.sumOf { it.balanceCents }
    val creditDebt = accounts.filter { it.isCredit }.sumOf { it.balanceCents }
    val netWorth = positiveAssets + creditDebt

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 16.dp,
                bottom = if (selectionModeActive) 168.dp else 104.dp
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                if (selectionModeActive) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = TealPrimary.copy(alpha = 0.11f),
                        border = BorderStroke(1.dp, TealPrimary.copy(alpha = 0.35f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { exitSelectionMode() }) {
                                    Icon(Icons.Default.Close, contentDescription = "退出多选", tint = TealPrimary)
                                }
                                Column {
                                    Text(
                                        text = "已选 ${selectedIds.size} 个账户",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = TealPrimary
                                    )
                                    if (selectedIds.isNotEmpty()) {
                                        val sign = if (selectedBalanceSum < 0) "-" else ""
                                        Text(
                                            text = "选中合计 $sign${MoneyFormat.formatYuan(abs(selectedBalanceSum))}",
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                            TextButton(
                                onClick = {
                                    selectedIds = if (allSelected) emptySet() else visibleIdSet
                                }
                            ) {
                                Icon(Icons.Default.DoneAll, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(if (allSelected) "全不选" else "全选(${visibleIdSet.size})", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("资产账户", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        OutlinedButton(onClick = { showAddDialog = true }) {
                            Icon(Icons.Default.Add, contentDescription = null)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("添加账户")
                        }
                    }
                }
            }

            item {
                MetallicHeroCard(tone = MetallicCardTone.OBSIDIAN_TITANIUM) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "估算净资产",
                            color = Color(0xFFCBD5E1),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "TITANIUM · 资产总览",
                            color = Color(0xFFE2E8F0).copy(alpha = 0.78f),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.8.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color.White.copy(alpha = 0.08f))
                                .border(0.6.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(8.dp))
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = (if (netWorth < 0) "-" else "") + MoneyFormat.formatYuan(abs(netWorth)),
                        color = Color(0xFFF8FAFC),
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.headlineLarge.copy(fontFeatureSettings = "tnum")
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    HorizontalDivider(color = Color.White.copy(alpha = 0.14f), thickness = 0.7.dp)
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text("储蓄与钱包", color = Color(0xFFCBD5E1).copy(alpha = 0.82f), fontSize = 12.sp)
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = (if (positiveAssets < 0) "-" else "") + MoneyFormat.formatYuan(abs(positiveAssets)),
                                color = Color(0xFF6EE7B7),
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum")
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("信用账户变动", color = Color(0xFFCBD5E1).copy(alpha = 0.82f), fontSize = 12.sp)
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = (if (creditDebt < 0) "-" else "") + MoneyFormat.formatYuan(abs(creditDebt)),
                                color = Color(0xFFFDA4AF),
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum")
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "提示：点击账户可校准余额；长按任意账户可进入多选，支持一并清零或删除。",
                        color = Color(0xFFCBD5E1).copy(alpha = 0.65f),
                        fontSize = 11.sp
                    )
                }
            }

            if (accounts.isEmpty()) {
                item {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 36.dp, horizontal = 20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "暂无资产账户",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "点击右上角「添加账户」，或等待自动记账时自动建立对应账户。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(accounts, key = { it.id }) { account ->
                    val isSelected = account.id in selectedIds
                    val rowBg by animateColorAsState(
                        targetValue = if (selectionModeActive && isSelected) {
                            TealPrimary.copy(alpha = 0.08f)
                        } else {
                            MaterialTheme.colorScheme.surface
                        },
                        animationSpec = tween(160),
                        label = "account_row_bg"
                    )

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .combinedClickable(
                                onClick = {
                                    if (selectionModeActive) {
                                        toggleSelection(account.id)
                                    } else {
                                        editingAccount = account
                                    }
                                },
                                onLongClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    selectionModeActive = true
                                    selectedIds = selectedIds + account.id
                                }
                            ),
                        shape = RoundedCornerShape(16.dp),
                        color = rowBg,
                        border = if (selectionModeActive && isSelected) {
                            BorderStroke(1.2.dp, TealPrimary.copy(alpha = 0.7f))
                        } else {
                            null
                        },
                        tonalElevation = if (selectionModeActive && isSelected) 0.dp else 1.dp
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                AnimatedVisibility(visible = selectionModeActive) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box(
                                            modifier = Modifier
                                                .size(22.dp)
                                                .clip(CircleShape)
                                                .background(if (isSelected) TealPrimary else Color.Transparent)
                                                .border(
                                                    width = 1.6.dp,
                                                    color = if (isSelected) TealPrimary else MaterialTheme.colorScheme.outline,
                                                    shape = CircleShape
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (isSelected) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Check,
                                                    contentDescription = "已选中",
                                                    tint = Color.White,
                                                    modifier = Modifier.size(14.dp)
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.width(12.dp))
                                    }
                                }

                                Column {
                                    Text(
                                        text = account.name,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = buildString {
                                            append(if (account.isCredit) "信用账户" else "资产账户")
                                            if (!account.cardTail.isNullOrBlank()) append(" · 尾号 ${account.cardTail}")
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = (if (account.balanceCents < 0) "-" else "") + MoneyFormat.formatYuan(abs(account.balanceCents)),
                                style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                                fontWeight = FontWeight.Bold,
                                color = if (account.balanceCents < 0) ExpenseRed else IncomeGreen
                            )
                        }
                    }
                }
            }
        }

        // Floating Batch Action Pill perched cleanly above the FloatingPillDock
        AnimatedVisibility(
            visible = selectionModeActive,
            enter = slideInVertically(initialOffsetY = { it / 2 }) + fadeIn(),
            exit = slideOutVertically(targetOffsetY = { it / 2 }) + fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 84.dp)
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .shadow(
                        elevation = 12.dp,
                        shape = RoundedCornerShape(20.dp),
                        ambientColor = Color.Black.copy(alpha = 0.22f),
                        spotColor = Color.Black.copy(alpha = 0.22f)
                    ),
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, TealPrimary.copy(alpha = 0.28f))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { showBatchZeroConfirm = true },
                        enabled = selectedIds.isNotEmpty(),
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                    ) {
                        Icon(Icons.Default.RestartAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("一并清零", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Button(
                        onClick = { showBatchDeleteConfirm = true },
                        enabled = selectedIds.isNotEmpty(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ExpenseRed,
                            contentColor = Color.White
                        ),
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("删除 (${selectedIds.size})", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }

    if (showBatchZeroConfirm && selectedIds.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { showBatchZeroConfirm = false },
            title = { Text("确认将 ${selectedIds.size} 个账户余额清零？", fontWeight = FontWeight.Bold) },
            text = {
                Text("所选账户的余额将统一重置为 ¥0.00，不会删除历史账单记录。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.zeroAccountBalancesBatch(selectedIds)
                        showBatchZeroConfirm = false
                        exitSelectionMode()
                    }
                ) {
                    Text("确认清零")
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatchZeroConfirm = false }) {
                    Text("取消")
                }
            }
        )
    }

    if (showBatchDeleteConfirm && selectedIds.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { showBatchDeleteConfirm = false },
            title = { Text("确认删除 ${selectedIds.size} 个资产账户？", fontWeight = FontWeight.Bold) },
            text = {
                Text("仅从资产列表中移除所选账户，已记的历史账单不会被删除。若后续该账户产生新记账会自动重新出现。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteAccountsBatch(selectedIds)
                        showBatchDeleteConfirm = false
                        exitSelectionMode()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ExpenseRed, contentColor = Color.White)
                ) {
                    Text("确认删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatchDeleteConfirm = false }) {
                    Text("取消")
                }
            }
        )
    }

    editingAccount?.let { acc ->
        var text by remember(acc) {
            mutableStateOf(
                (if (acc.balanceCents < 0) "-" else "") + MoneyFormat.formatYuan(abs(acc.balanceCents), withSymbol = false)
            )
        }
        var confirmDeleteSingle by remember(acc) { mutableStateOf(false) }

        if (confirmDeleteSingle) {
            AlertDialog(
                onDismissRequest = { confirmDeleteSingle = false },
                title = { Text("确认删除「${acc.name}」？", fontWeight = FontWeight.Bold) },
                text = { Text("仅从资产列表移除该账户，已记的历史账单不会被删除。") },
                confirmButton = {
                    Button(
                        onClick = {
                            viewModel.deleteAccountsBatch(setOf(acc.id))
                            confirmDeleteSingle = false
                            editingAccount = null
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = ExpenseRed, contentColor = Color.White)
                    ) { Text("确认删除") }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDeleteSingle = false }) { Text("取消") }
                }
            )
        } else {
            AlertDialog(
                onDismissRequest = { editingAccount = null },
                title = { Text("校准余额 · ${acc.name}") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = text,
                            onValueChange = { text = it },
                            label = { Text("当前余额 (元，信用欠款可填负数)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            singleLine = true
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            TextButton(onClick = { text = "0" }) {
                                Text("设为 0 元")
                            }
                            TextButton(
                                onClick = { confirmDeleteSingle = true },
                                colors = ButtonDefaults.textButtonColors(contentColor = ExpenseRed)
                            ) {
                                Text("删除该账户")
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        val negative = text.trim().startsWith("-")
                        val absCents = if (text.trim() == "0" || text.trim() == "0.00") 0L
                        else MoneyFormat.parseYuanToCents(text) ?: 0L
                        viewModel.updateAccountBalance(acc.id, if (negative) -absCents else absCents)
                        editingAccount = null
                    }) { Text("保存") }
                },
                dismissButton = {
                    TextButton(onClick = { editingAccount = null }) { Text("取消") }
                }
            )
        }
    }

    if (showAddDialog) {
        var name by remember { mutableStateOf("") }
        var balanceStr by remember { mutableStateOf("0") }
        var isCredit by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("添加新账户") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("账户名称 (如：招商银行储蓄卡(1234))") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = balanceStr,
                        onValueChange = { balanceStr = it },
                        label = { Text("初始余额 (元，欠款可填负数)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = isCredit, onCheckedChange = { isCredit = it })
                        Text("信用/透支账户（如信用卡、白条）")
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (name.isNotBlank()) {
                            val trimmed = balanceStr.trim()
                            val negative = trimmed.startsWith("-")
                            val absCents = if (trimmed == "0" || trimmed == "0.00") 0L
                            else MoneyFormat.parseYuanToCents(trimmed) ?: 0L
                            viewModel.addAccount(
                                name.trim(),
                                PaymentPlatform.BANK_CARD,
                                if (negative) -absCents else absCents,
                                isCredit
                            )
                            showAddDialog = false
                        }
                    }
                ) { Text("添加") }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) { Text("取消") }
            }
        )
    }
}
