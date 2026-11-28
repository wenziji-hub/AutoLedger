package com.moneyremember.autoledger.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moneyremember.autoledger.capture.SimulationScenario
import com.moneyremember.autoledger.data.db.TransactionEntity
import com.moneyremember.autoledger.ui.components.MetallicCardTone
import com.moneyremember.autoledger.ui.components.MetallicHeroCard
import com.moneyremember.autoledger.ui.components.TransactionEditorSheet
import com.moneyremember.autoledger.ui.components.TransactionRowItem
import com.moneyremember.autoledger.ui.theme.ExpenseRed
import com.moneyremember.autoledger.ui.theme.TealBright
import com.moneyremember.autoledger.ui.theme.TealPrimary
import com.moneyremember.autoledger.ui.theme.WarningAmber
import com.moneyremember.autoledger.ui.viewmodel.LedgerFilter
import com.moneyremember.autoledger.ui.viewmodel.LedgerViewModel
import com.moneyremember.autoledger.update.UpdateUiState
import com.moneyremember.engine.model.MoneyFormat
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.rules.AutoCategorizer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs

private val dayHeaderFormatter = DateTimeFormatter.ofPattern("MM月dd日 E")

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LedgerScreen(
    viewModel: LedgerViewModel,
    onOpenGuardCenter: () -> Unit
) {
    val selectedMonth by viewModel.selectedMonth.collectAsState()
    val transactions by viewModel.filteredTransactions.collectAsState()
    val monthExpense by viewModel.monthExpenseCents.collectAsState()
    val monthIncome by viewModel.monthIncomeCents.collectAsState()
    val activeFilter by viewModel.filter.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val accounts by viewModel.accounts.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val health by viewModel.healthStatus.collectAsState()
    val updateState by viewModel.updateState.collectAsState()

    var editingEntity by remember { mutableStateOf<TransactionEntity?>(null) }
    var selectionModeActive by remember(selectedMonth) { mutableStateOf(false) }
    var selectedIds by remember(selectedMonth) { mutableStateOf<Set<Long>>(emptySet()) }
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }
    var showBatchCategorySheet by remember { mutableStateOf(false) }

    // Keep selectedIds pruned to currently visible items if deletions/filters occur
    val visibleIdSet = remember(transactions) { transactions.map { it.id }.toSet() }
    LaunchedEffect(visibleIdSet) {
        if (selectedIds.isNotEmpty()) {
            val pruned = selectedIds.intersect(visibleIdSet)
            if (pruned != selectedIds) selectedIds = pruned
        }
    }

    val groupedByDay = remember(transactions) {
        val zone = ZoneId.systemDefault()
        transactions.groupBy { Instant.ofEpochMilli(it.occurredAtMillis).atZone(zone).toLocalDate() }
            .toSortedMap(compareByDescending { it })
    }

    val allSelected = visibleIdSet.isNotEmpty() && selectedIds.size == visibleIdSet.size
    val selectedTotalCents = remember(transactions, selectedIds) {
        transactions.filter { it.id in selectedIds }.sumOf { tx ->
            when (tx.txType()) {
                TransactionType.EXPENSE -> -tx.amountCents
                TransactionType.INCOME, TransactionType.REFUND -> tx.amountCents
                TransactionType.TRANSFER -> 0L
            }
        }
    }

    fun exitSelectionMode() {
        selectionModeActive = false
        selectedIds = emptySet()
    }

    fun toggleItemSelection(id: Long) {
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }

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
                top = 12.dp,
                bottom = if (selectionModeActive) 168.dp else 104.dp
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Top Header: Multi-Select Action Header OR Month Selector + Guard Pill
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
                                        text = "已选 ${selectedIds.size} 笔",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = TealPrimary
                                    )
                                    if (selectedIds.isNotEmpty()) {
                                        val sign = if (selectedTotalCents < 0) "-" else if (selectedTotalCents > 0) "+" else ""
                                        Text(
                                            text = "净变动 $sign${MoneyFormat.formatYuan(abs(selectedTotalCents))}",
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
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { viewModel.previousMonth() }) {
                                Icon(Icons.Default.ChevronLeft, contentDescription = "上个月")
                            }
                            Text(
                                text = "${selectedMonth.year}年${selectedMonth.monthValue}月",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            IconButton(onClick = { viewModel.nextMonth() }) {
                                Icon(Icons.Default.ChevronRight, contentDescription = "下个月")
                            }
                        }

                        Surface(
                            modifier = Modifier.clickable(onClick = onOpenGuardCenter),
                            shape = RoundedCornerShape(20.dp),
                            color = if (health.isFullProtectionActive) {
                                Color(0xFFCCFBF1)
                            } else {
                                Color(0xFFFEF3C7)
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Shield,
                                    contentDescription = null,
                                    tint = if (health.isFullProtectionActive) TealPrimary else WarningAmber,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = if (health.isFullProtectionActive) {
                                        "防漏守护 ${health.coreScorePercent}%"
                                    } else {
                                        "去开启全自动"
                                    },
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (health.isFullProtectionActive) TealPrimary else WarningAmber
                                )
                            }
                        }
                    }
                }
            }

            // Optional New Version Update Banner
            val availRelease = when (val st = updateState) {
                is UpdateUiState.UpdateAvailable -> st.release
                is UpdateUiState.ReadyToInstall -> st.release
                else -> null
            }
            if (availRelease != null && !selectionModeActive) {
                item {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenGuardCenter),
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0xFFCCFBF1)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.SystemUpdate, contentDescription = null, tint = TealPrimary, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "发现新版本 v${availRelease.versionName}，前往「防漏」页一键更新",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = TealPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(Icons.Default.ChevronRight, contentDescription = null, tint = TealPrimary)
                        }
                    }
                }
            }

            // Upgraded Emerald Titanium Brushed Metallic Summary Card
            item {
                val netCents = monthIncome - monthExpense
                val budget = settings.monthlyBudgetCents.coerceAtLeast(1L)
                val budgetRatio = (monthExpense.toFloat() / budget.toFloat()).coerceIn(0f, 1f)

                MetallicHeroCard(tone = MetallicCardTone.EMERALD_TITANIUM) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "本月总支出",
                            color = Color(0xFFCCFBF1).copy(alpha = 0.88f),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "EMERALD · 月度账单",
                            color = Color(0xFFE6FFFA).copy(alpha = 0.78f),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.8.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color.White.copy(alpha = 0.10f))
                                .border(0.6.dp, Color.White.copy(alpha = 0.24f), RoundedCornerShape(8.dp))
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = MoneyFormat.formatYuan(monthExpense),
                        color = Color.White,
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
                            Text("本月收入", color = Color(0xFFCCFBF1).copy(alpha = 0.78f), fontSize = 12.sp)
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = MoneyFormat.formatYuan(monthIncome),
                                color = Color(0xFFA7F3D0),
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 16.sp,
                                style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum")
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("本月结余", color = Color(0xFFCCFBF1).copy(alpha = 0.78f), fontSize = 12.sp)
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = (if (netCents < 0) "-" else "") + MoneyFormat.formatYuan(abs(netCents)),
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 16.sp,
                                style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum")
                            )
                        }
                    }

                    if (settings.monthlyBudgetCents > 0L) {
                        Spacer(modifier = Modifier.height(14.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "月度预算 ${MoneyFormat.formatYuan(settings.monthlyBudgetCents)}",
                                color = Color.White.copy(alpha = 0.82f),
                                fontSize = 11.sp
                            )
                            Text(
                                text = "已用 ${(budgetRatio * 100).toInt()}%",
                                color = if (budgetRatio >= 0.9f) Color(0xFFFDE68A) else Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { budgetRatio },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                            color = if (budgetRatio >= 0.9f) Color(0xFFFBBF24) else TealBright,
                            trackColor = Color.White.copy(alpha = 0.22f)
                        )
                    }
                }
            }

            // Search + Filter Chips + Multi-Select Quick Entry
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { viewModel.setSearchQuery(it) },
                        placeholder = { Text("搜索商户、分类、账户或备注") },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        LedgerFilter.entries.forEach { f ->
                            FilterChip(
                                selected = activeFilter == f,
                                onClick = { viewModel.setFilter(f) },
                                label = { Text(f.label) }
                            )
                        }
                        if (transactions.isNotEmpty()) {
                            FilterChip(
                                selected = selectionModeActive,
                                onClick = {
                                    if (selectionModeActive) {
                                        exitSelectionMode()
                                    } else {
                                        selectionModeActive = true
                                    }
                                },
                                label = { Text(if (selectionModeActive) "退出多选" else "多选") }
                            )
                        }
                    }
                }
            }

            // Empty State or Daily Transactions
            if (groupedByDay.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "本月暂无账单记录",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "开启「无障碍 + 通知监听」后，你在微信、支付宝的每一笔支出和收款都会自动弹出轻卡片入账。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(onClick = onOpenGuardCenter) {
                                    Text("配置防漏权限")
                                }
                                OutlinedButton(onClick = { viewModel.runSimulation(SimulationScenario.WECHAT_PAY_SCREEN) }) {
                                    Text("模拟微信消费")
                                }
                            }
                        }
                    }
                }
            } else {
                groupedByDay.forEach { (date, dayItems) ->
                    val dayExpense = dayItems.filter { it.txType() == TransactionType.EXPENSE }.sumOf { it.amountCents }
                    val dayIncome = dayItems.filter { it.txType() == TransactionType.INCOME }.sumOf { it.amountCents }
                    val dateLabel = when (date) {
                        LocalDate.now() -> "今天 · ${date.format(dayHeaderFormatter)}"
                        LocalDate.now().minusDays(1) -> "昨天 · ${date.format(dayHeaderFormatter)}"
                        else -> date.format(dayHeaderFormatter)
                    }

                    item(key = "header_$date") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp, bottom = 2.dp, start = 4.dp, end = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = dateLabel,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = buildString {
                                    if (dayExpense > 0) append("支 ${MoneyFormat.formatYuan(dayExpense)}")
                                    if (dayExpense > 0 && dayIncome > 0) append("  ")
                                    if (dayIncome > 0) append("收 ${MoneyFormat.formatYuan(dayIncome)}")
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    items(items = dayItems, key = { it.id }) { tx ->
                        val isSelected = tx.id in selectedIds
                        TransactionRowItem(
                            tx = tx,
                            selectionMode = selectionModeActive,
                            selected = isSelected,
                            onClick = {
                                if (selectionModeActive) {
                                    toggleItemSelection(tx.id)
                                } else {
                                    editingEntity = tx
                                }
                            },
                            onLongClick = {
                                selectionModeActive = true
                                selectedIds = selectedIds + tx.id
                            }
                        )
                    }
                }
            }
        }

        // Floating Batch Operations Pill perched cleanly above the FloatingPillDock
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
                        onClick = { showBatchCategorySheet = true },
                        enabled = selectedIds.isNotEmpty(),
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Label, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("批量改分类", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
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

    if (showBatchDeleteConfirm && selectedIds.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { showBatchDeleteConfirm = false },
            title = { Text("确认批量删除 ${selectedIds.size} 笔账单？", fontWeight = FontWeight.Bold) },
            text = {
                Text("删除后将同步回退对应账户的余额变动，此操作不可撤销。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteTransactionsBatch(selectedIds)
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

    if (showBatchCategorySheet && selectedIds.isNotEmpty()) {
        val allCategories = remember {
            (AutoCategorizer.DEFAULT_EXPENSE_CATEGORIES +
                AutoCategorizer.DEFAULT_INCOME_CATEGORIES +
                listOf("退款返现") +
                AutoCategorizer.DEFAULT_TRANSFER_CATEGORIES).distinct()
        }
        ModalBottomSheet(onDismissRequest = { showBatchCategorySheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "批量修改分类（已选 ${selectedIds.size} 笔）",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    allCategories.forEach { cat ->
                        FilterChip(
                            selected = false,
                            onClick = {
                                viewModel.updateCategoryBatch(selectedIds, cat)
                                showBatchCategorySheet = false
                                exitSelectionMode()
                            },
                            label = { Text(cat) }
                        )
                    }
                }
            }
        }
    }

    editingEntity?.let { current ->
        TransactionEditorSheet(
            initialEntity = current,
            accounts = accounts,
            onDismiss = { editingEntity = null },
            onSave = { cents, type, merchant, category, accountName, note ->
                viewModel.updateTransaction(
                    current.copy(
                        amountCents = cents,
                        type = type.name,
                        merchant = merchant,
                        category = category,
                        accountName = accountName,
                        note = note
                    )
                )
            },
            onDelete = { id -> viewModel.deleteTransaction(id) }
        )
    }
}
