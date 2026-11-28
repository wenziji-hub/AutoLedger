package com.moneyremember.autoledger.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moneyremember.autoledger.data.db.AccountEntity
import com.moneyremember.autoledger.data.db.TransactionEntity
import com.moneyremember.autoledger.ui.theme.ExpenseRed
import com.moneyremember.autoledger.ui.theme.IncomeGreen
import com.moneyremember.autoledger.ui.theme.RefundBlue
import com.moneyremember.autoledger.ui.theme.TealPrimary
import com.moneyremember.autoledger.ui.theme.TransferIndigo
import com.moneyremember.engine.model.MoneyFormat
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.rules.AutoCategorizer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm")

fun categoryColor(category: String): Color = when (category) {
    "餐饮美食" -> Color(0xFFF97316)
    "交通出行" -> Color(0xFF0EA5E9)
    "购物消费" -> Color(0xFFEC4899)
    "生活日用" -> Color(0xFF14B8A6)
    "休闲娱乐" -> Color(0xFF8B5CF6)
    "医疗健康" -> Color(0xFFEF4444)
    "居住房租" -> Color(0xFF6366F1)
    "教育学习" -> Color(0xFF3B82F6)
    "人情往来" -> Color(0xFFF59E0B)
    "通讯缴费" -> Color(0xFF06B6D4)
    "工资薪金" -> Color(0xFF10B981)
    "理财收益" -> Color(0xFF22C55E)
    "收款转账" -> Color(0xFF059669)
    "退款返现" -> Color(0xFF0284C7)
    "内部转账", "信用还款" -> Color(0xFF4F46E5)
    else -> Color(0xFF2A9D8F)
}

enum class MetallicCardTone {
    EMERALD_TITANIUM,
    OBSIDIAN_TITANIUM
}

/**
 * Brushed-metal hero card with diagonal specular sheen, micro-brushed titanium grain,
 * radial edge reflection, and chamfered metallic bevel border.
 */
@Composable
fun MetallicHeroCard(
    tone: MetallicCardTone,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val cardShape = RoundedCornerShape(22.dp)
    val baseStops = when (tone) {
        MetallicCardTone.EMERALD_TITANIUM -> arrayOf(
            0.00f to Color(0xFF073A35),
            0.26f to Color(0xFF0E6158),
            0.50f to Color(0xFF1A9283),
            0.74f to Color(0xFF0C564E),
            1.00f to Color(0xFF062E2A)
        )
        MetallicCardTone.OBSIDIAN_TITANIUM -> arrayOf(
            0.00f to Color(0xFF0E131B),
            0.25f to Color(0xFF212B3B),
            0.49f to Color(0xFF3D4B61),
            0.73f to Color(0xFF1B2330),
            1.00f to Color(0xFF0B0F17)
        )
    }
    val borderBrush = when (tone) {
        MetallicCardTone.EMERALD_TITANIUM -> Brush.linearGradient(
            colors = listOf(
                Color(0x99CCFBF1),
                Color(0x24FFFFFF),
                Color(0x555EEAD4)
            )
        )
        MetallicCardTone.OBSIDIAN_TITANIUM -> Brush.linearGradient(
            colors = listOf(
                Color(0xB3E2E8F0),
                Color(0x22FFFFFF),
                Color(0x6694A3B8)
            )
        )
    }
    val shadowColor = when (tone) {
        MetallicCardTone.EMERALD_TITANIUM -> Color(0xFF0D6E64).copy(alpha = 0.28f)
        MetallicCardTone.OBSIDIAN_TITANIUM -> Color(0xFF0F172A).copy(alpha = 0.36f)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .shadow(
                elevation = 10.dp,
                shape = cardShape,
                ambientColor = shadowColor,
                spotColor = shadowColor
            )
            .clip(cardShape)
            .background(Brush.linearGradient(colorStops = baseStops))
            .border(width = 1.2.dp, brush = borderBrush, shape = cardShape)
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height

            // 1. Primary diagonal metallic specular reflection band
            val sheenAlphaPeak = if (tone == MetallicCardTone.OBSIDIAN_TITANIUM) 0.22f else 0.16f
            val sheenTint = if (tone == MetallicCardTone.OBSIDIAN_TITANIUM) Color(0xFFE2E8F0) else Color(0xFFCCFBF1)
            drawRect(
                brush = Brush.linearGradient(
                    colorStops = arrayOf(
                        0.00f to Color.Transparent,
                        0.32f to Color.Transparent,
                        0.48f to sheenTint.copy(alpha = sheenAlphaPeak),
                        0.55f to Color.White.copy(alpha = sheenAlphaPeak * 0.72f),
                        0.70f to Color.Transparent,
                        1.00f to Color.Transparent
                    ),
                    start = Offset(0f, 0f),
                    end = Offset(w, h)
                )
            )

            // 2. Top-right cool metallic catch-light & bottom-left subtle counter-reflection
            val topRightGlow = if (tone == MetallicCardTone.OBSIDIAN_TITANIUM) {
                Color(0x30CBD5E1)
            } else {
                Color(0x2EA7F3D0)
            }
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(topRightGlow, Color.Transparent),
                    center = Offset(w * 0.86f, h * 0.12f),
                    radius = w * 0.56f
                ),
                radius = w * 0.56f,
                center = Offset(w * 0.86f, h * 0.12f)
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(sheenTint.copy(alpha = 0.11f), Color.Transparent),
                    center = Offset(w * 0.12f, h * 0.92f),
                    radius = w * 0.48f
                ),
                radius = w * 0.48f,
                center = Offset(w * 0.12f, h * 0.92f)
            )

            // 3. Ultra-fine horizontal micro-brushed titanium hairline texture
            val stepPx = 2.6.dp.toPx().coerceAtLeast(3f)
            val strokePx = 0.6.dp.toPx()
            val lightLine = Color.White.copy(alpha = if (tone == MetallicCardTone.OBSIDIAN_TITANIUM) 0.036f else 0.028f)
            val darkLine = Color.Black.copy(alpha = 0.045f)
            var y = 0f
            var rowIdx = 0
            while (y < h) {
                drawLine(
                    color = if (rowIdx % 2 == 0) lightLine else darkLine,
                    start = Offset(0f, y),
                    end = Offset(w, y),
                    strokeWidth = strokePx
                )
                y += stepPx
                rowIdx++
            }

            // 4. Crisp machined top inner hairline gleam
            drawLine(
                brush = Brush.horizontalGradient(
                    colors = listOf(
                        Color.Transparent,
                        Color.White.copy(alpha = if (tone == MetallicCardTone.OBSIDIAN_TITANIUM) 0.40f else 0.32f),
                        Color.Transparent
                    )
                ),
                start = Offset(w * 0.08f, 1.5.dp.toPx()),
                end = Offset(w * 0.92f, 1.5.dp.toPx()),
                strokeWidth = 1.dp.toPx()
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            content = content
        )
    }
}

data class DockDestination(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
)

/**
 * Eye-friendly soft frosted-white floating pill dock paired with a height-matched calm teal quick-add circle.
 */
@Composable
fun FloatingPillDock(
    destinations: List<DockDestination>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    onQuickAdd: () -> Unit,
    hasUpdateDot: Boolean = false,
    modifier: Modifier = Modifier
) {
    val isDark = isSystemInDarkTheme()
    val dockSurface = if (isDark) Color(0xF5152028) else Color(0xFAFFFFFF)
    val dockBorder = if (isDark) Color(0xFF263540) else Color(0xFFDCE7E5)
    val activeBg = if (isDark) Color(0xFF163C39) else Color(0xFFE6F6F4)
    val activeInk = if (isDark) Color(0xFF4EE4D0) else Color(0xFF0B7A70)
    val inactiveInk = if (isDark) Color(0xFF8899A6) else Color(0xFF7B8E8B)
    val shadowTint = if (isDark) Color.Black.copy(alpha = 0.45f) else Color(0xFF0F766E).copy(alpha = 0.16f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                modifier = Modifier
                    .height(56.dp)
                    .shadow(
                        elevation = 14.dp,
                        shape = RoundedCornerShape(28.dp),
                        ambientColor = shadowTint,
                        spotColor = shadowTint
                    ),
                shape = RoundedCornerShape(28.dp),
                color = dockSurface,
                border = BorderStroke(1.dp, dockBorder),
                tonalElevation = 0.dp
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    destinations.forEachIndexed { index, dest ->
                        val selected = index == selectedIndex
                        val showDot = hasUpdateDot && index == destinations.lastIndex
                        val pillBg by animateColorAsState(
                            targetValue = if (selected) activeBg else Color.Transparent,
                            animationSpec = tween(durationMillis = 200),
                            label = "dock_pill_bg"
                        )
                        val iconTint by animateColorAsState(
                            targetValue = if (selected) activeInk else inactiveInk,
                            animationSpec = tween(durationMillis = 200),
                            label = "dock_icon_tint"
                        )

                        Row(
                            modifier = Modifier
                                .height(44.dp)
                                .clip(RoundedCornerShape(22.dp))
                                .background(pillBg)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) { onSelect(index) }
                                .padding(horizontal = if (selected) 15.dp else 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Box {
                                Icon(
                                    imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                    contentDescription = dest.label,
                                    tint = iconTint,
                                    modifier = Modifier.size(21.dp)
                                )
                                if (showDot) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .align(Alignment.TopEnd)
                                            .clip(CircleShape)
                                            .background(ExpenseRed)
                                    )
                                }
                            }
                            if (selected) {
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = dest.label,
                                    color = activeInk,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .size(56.dp)
                    .shadow(
                        elevation = 12.dp,
                        shape = CircleShape,
                        ambientColor = shadowTint,
                        spotColor = shadowTint
                    )
                    .clip(CircleShape)
                    .background(
                        Brush.verticalGradient(
                            colors = if (isDark) {
                                listOf(Color(0xFF2DD4BF), Color(0xFF0D9488))
                            } else {
                                listOf(Color(0xFF14A89B), Color(0xFF0D867C))
                            }
                        )
                    )
                    .border(1.dp, Color.White.copy(alpha = 0.28f), CircleShape)
                    .clickable(onClick = onQuickAdd),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = "手动记一笔",
                    tint = if (isDark) Color(0xFF042F2E) else Color.White,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TransactionRowItem(
    tx: TransactionEntity,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    selectionMode: Boolean = false,
    selected: Boolean = false
) {
    val haptics = LocalHapticFeedback.current
    val txType = tx.txType()
    val accent = categoryColor(tx.category)
    val amountColor = when (txType) {
        TransactionType.EXPENSE -> ExpenseRed
        TransactionType.INCOME -> IncomeGreen
        TransactionType.REFUND -> RefundBlue
        TransactionType.TRANSFER -> TransferIndigo
    }
    val prefix = when (txType) {
        TransactionType.EXPENSE -> "-"
        TransactionType.INCOME, TransactionType.REFUND -> "+"
        TransactionType.TRANSFER -> ""
    }
    val timeStr = Instant.ofEpochMilli(tx.occurredAtMillis)
        .atZone(ZoneId.systemDefault())
        .format(timeFormatter)

    val sourceTag = tx.sourceSet().joinToString("+") { it.label }
    val rowBg by animateColorAsState(
        targetValue = if (selectionMode && selected) {
            TealPrimary.copy(alpha = 0.08f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        animationSpec = tween(160),
        label = "tx_row_bg"
    )

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    if (onLongClick != null) {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onLongClick()
                    }
                }
            ),
        color = rowBg,
        shape = RoundedCornerShape(14.dp),
        border = if (selectionMode && selected) BorderStroke(1.2.dp, TealPrimary.copy(alpha = 0.7f)) else null,
        tonalElevation = if (selectionMode && selected) 0.dp else 1.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AnimatedVisibility(visible = selectionMode) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(if (selected) TealPrimary else Color.Transparent)
                            .border(
                                width = 1.6.dp,
                                color = if (selected) TealPrimary else MaterialTheme.colorScheme.outline,
                                shape = CircleShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        if (selected) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "已选中",
                                tint = Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                }
            }

            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = tx.category.take(1).ifBlank { "记" },
                    color = accent,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = tx.merchant,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (!tx.confirmedByUser) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "自动",
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer)
                                .padding(horizontal = 5.dp, vertical = 1.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "$timeStr · ${tx.category} · ${tx.accountName}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (sourceTag.isNotBlank() || tx.note.isNotBlank()) {
                    Text(
                        text = listOf(sourceTag, tx.note).filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.width(10.dp))

            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = "$prefix${MoneyFormat.formatYuan(tx.amountCents)}",
                    style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                    fontWeight = FontWeight.Bold,
                    color = amountColor
                )
                Text(
                    text = tx.txPlatform().label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TransactionEditorSheet(
    initialEntity: TransactionEntity?,
    accounts: List<AccountEntity>,
    onDismiss: () -> Unit,
    onSave: (
        amountCents: Long,
        type: TransactionType,
        merchant: String,
        category: String,
        accountName: String,
        note: String
    ) -> Unit,
    onDelete: ((Long) -> Unit)? = null
) {
    var selectedType by remember { mutableStateOf(initialEntity?.txType() ?: TransactionType.EXPENSE) }
    var amountText by remember {
        mutableStateOf(initialEntity?.let { MoneyFormat.formatYuan(it.amountCents, withSymbol = false) } ?: "")
    }
    var merchant by remember { mutableStateOf(initialEntity?.merchant ?: "") }
    var selectedCategory by remember { mutableStateOf(initialEntity?.category ?: "餐饮美食") }
    var selectedAccount by remember {
        mutableStateOf(initialEntity?.accountName ?: accounts.firstOrNull()?.name ?: "微信零钱")
    }
    var note by remember { mutableStateOf(initialEntity?.note ?: "") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val categories = when (selectedType) {
        TransactionType.EXPENSE -> AutoCategorizer.DEFAULT_EXPENSE_CATEGORIES
        TransactionType.INCOME -> AutoCategorizer.DEFAULT_INCOME_CATEGORIES
        TransactionType.TRANSFER -> AutoCategorizer.DEFAULT_TRANSFER_CATEGORIES
        TransactionType.REFUND -> listOf("退款返现", "餐饮美食", "购物消费", "交通出行")
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = if (initialEntity == null) "手动记一笔" else "编辑账单详情",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(TransactionType.EXPENSE, TransactionType.INCOME, TransactionType.TRANSFER, TransactionType.REFUND)
                    .forEach { t ->
                        FilterChip(
                            selected = selectedType == t,
                            onClick = {
                                selectedType = t
                                val defaults = when (t) {
                                    TransactionType.EXPENSE -> AutoCategorizer.DEFAULT_EXPENSE_CATEGORIES
                                    TransactionType.INCOME -> AutoCategorizer.DEFAULT_INCOME_CATEGORIES
                                    TransactionType.TRANSFER -> AutoCategorizer.DEFAULT_TRANSFER_CATEGORIES
                                    TransactionType.REFUND -> listOf("退款返现")
                                }
                                if (selectedCategory !in defaults) {
                                    selectedCategory = defaults.first()
                                }
                            },
                            label = { Text(t.label) }
                        )
                    }
            }

            OutlinedTextField(
                value = amountText,
                onValueChange = { amountText = it; errorMsg = null },
                label = { Text("金额 (元)") },
                prefix = { Text("¥") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = merchant,
                onValueChange = { merchant = it },
                label = { Text("商户 / 交易对象") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Text("分类", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                categories.forEach { cat ->
                    FilterChip(
                        selected = selectedCategory == cat,
                        onClick = { selectedCategory = cat },
                        label = { Text(cat) }
                    )
                }
            }

            Text("账户", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            val accountNames = remember(accounts, selectedAccount) {
                (accounts.map { it.name } + selectedAccount).distinct()
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                accountNames.forEach { acc ->
                    FilterChip(
                        selected = selectedAccount == acc,
                        onClick = { selectedAccount = acc },
                        label = { Text(acc) }
                    )
                }
            }

            OutlinedTextField(
                value = note,
                onValueChange = { note = it },
                label = { Text("备注 (可选)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            if (initialEntity != null && initialEntity.rawSummary.isNotBlank()) {
                Text(
                    text = "原始捕获摘要：${initialEntity.rawSummary}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            errorMsg?.let {
                Text(text = it, color = ExpenseRed, style = MaterialTheme.typography.bodySmall)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (initialEntity != null && onDelete != null) {
                    OutlinedButton(
                        onClick = {
                            onDelete(initialEntity.id)
                            onDismiss()
                        },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = ExpenseRed),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("删除记录")
                    }
                }
                Button(
                    onClick = {
                        val cents = MoneyFormat.parseYuanToCents(amountText)
                        if (cents == null) {
                            errorMsg = "请输入大于 0 的有效金额"
                        } else {
                            onSave(
                                cents,
                                selectedType,
                                merchant.ifBlank { selectedCategory },
                                selectedCategory,
                                selectedAccount,
                                note.trim()
                            )
                            onDismiss()
                        }
                    },
                    modifier = Modifier.weight(1.5f)
                ) {
                    Text(if (initialEntity == null) "保存入账" else "保存并确认")
                }
            }
        }
    }
}
