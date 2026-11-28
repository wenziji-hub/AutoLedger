package com.moneyremember.autoledger.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moneyremember.autoledger.ui.components.categoryColor
import com.moneyremember.autoledger.ui.theme.TealBright
import com.moneyremember.autoledger.ui.theme.TealPrimary
import com.moneyremember.autoledger.ui.viewmodel.LedgerViewModel
import com.moneyremember.engine.model.MoneyFormat
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StatsScreen(viewModel: LedgerViewModel) {
    val selectedMonth by viewModel.selectedMonth.collectAsState()
    val monthTransactions by viewModel.monthTransactions.collectAsState()
    val expenseSummary by viewModel.expenseCategorySummary.collectAsState()
    val incomeSummary by viewModel.incomeCategorySummary.collectAsState()
    val monthExpense by viewModel.monthExpenseCents.collectAsState()
    val monthIncome by viewModel.monthIncomeCents.collectAsState()

    val isDark = isSystemInDarkTheme()
    var showExpense by remember { mutableStateOf(true) }
    var selectedCategory by remember(showExpense, selectedMonth) { mutableStateOf<String?>(null) }

    val activeSummary = if (showExpense) expenseSummary else incomeSummary
    val activeTotal = if (showExpense) monthExpense else monthIncome
    val activeCount = remember(activeSummary) { activeSummary.sumOf { it.count } }
    val selectedRow = remember(activeSummary, selectedCategory) {
        activeSummary.firstOrNull { it.category == selectedCategory }
    }
    val dailyExpenses = remember(monthTransactions) { viewModel.dailyExpenseMap(monthTransactions) }

    // Smooth ease-out entrance sweep animation
    val sweepProgress = remember { Animatable(0f) }
    LaunchedEffect(showExpense, selectedMonth, activeTotal) {
        sweepProgress.snapTo(0f)
        sweepProgress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 620, easing = FastOutSlowInEasing)
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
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
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = showExpense, onClick = { showExpense = true }, label = { Text("支出") })
                    FilterChip(selected = !showExpense, onClick = { showExpense = false }, label = { Text("收入") })
                }
            }
        }

        // Crafted Interactive Sculpted Donut Chart Card
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (showExpense) "分类支出占比" else "分类收入占比",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        if (activeSummary.isNotEmpty()) {
                            Text(
                                text = if (selectedRow != null) "点中心查看总计" else "点击扇区查看明细",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    val trackColor = if (isDark) Color(0xFF1E293B) else Color(0xFFF1F5F9)
                    val dialSurface = if (isDark) Color(0xFF111827) else Color(0xFFFFFFFF)
                    val dialBorder = if (isDark) Color(0xFF283548) else Color(0xFFE2E8F0)

                    Box(
                        modifier = Modifier.size(220.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(
                            modifier = Modifier
                                .size(214.dp)
                                .pointerInput(activeSummary, activeTotal) {
                                    detectTapGestures { tap ->
                                        if (activeTotal <= 0L || activeSummary.isEmpty()) return@detectTapGestures
                                        val cx = size.width / 2f
                                        val cy = size.height / 2f
                                        val dx = tap.x - cx
                                        val dy = tap.y - cy
                                        val dist = hypot(dx, dy)
                                        val innerR = size.width * 0.27f
                                        val outerR = size.width * 0.50f
                                        if (dist < innerR) {
                                            selectedCategory = null
                                            return@detectTapGestures
                                        }
                                        if (dist <= outerR) {
                                            var deg = (atan2(dy.toDouble(), dx.toDouble()) * 180.0 / PI).toFloat() + 90f
                                            if (deg < 0f) deg += 360f
                                            var cursor = 0f
                                            for (row in activeSummary) {
                                                val sliceSweep = (row.totalCents.toFloat() / activeTotal.toFloat()) * 360f
                                                if (deg >= cursor && deg <= cursor + sliceSweep) {
                                                    selectedCategory = if (selectedCategory == row.category) null else row.category
                                                    break
                                                }
                                                cursor += sliceSweep
                                            }
                                        }
                                    }
                                }
                        ) {
                            val baseStroke = 26.dp.toPx()
                            val selectedStroke = 32.dp.toPx()
                            val outerInset = selectedStroke / 2f + 5.dp.toPx()
                            val diameter = size.minDimension - outerInset * 2f
                            val topLeft = Offset(outerInset, outerInset)
                            val arcSize = Size(diameter, diameter)

                            // Soft architectural base track ring
                            drawArc(
                                color = trackColor,
                                startAngle = 0f,
                                sweepAngle = 360f,
                                useCenter = false,
                                topLeft = topLeft,
                                size = arcSize,
                                style = Stroke(width = baseStroke)
                            )

                            if (activeTotal > 0L && activeSummary.isNotEmpty()) {
                                val progress = sweepProgress.value
                                val gapDeg = if (activeSummary.size > 1) 2.6f else 0f
                                var startAngle = -90f

                                activeSummary.forEach { row ->
                                    val rawSweep = (row.totalCents.toFloat() / activeTotal.toFloat()) * 360f
                                    val animatedSweep = rawSweep * progress
                                    val drawSweep = (animatedSweep - gapDeg).coerceAtLeast(if (animatedSweep > 0.5f) 1.2f else 0f)
                                    val sliceColor = categoryColor(row.category)
                                    val isSelected = selectedCategory == row.category
                                    val hasAnySelection = selectedCategory != null
                                    val sliceAlpha = when {
                                        isSelected -> 1f
                                        hasAnySelection -> 0.34f
                                        else -> 0.96f
                                    }

                                    if (drawSweep > 0f) {
                                        // Ambient halo glow behind focused slice
                                        if (isSelected) {
                                            drawArc(
                                                color = sliceColor.copy(alpha = 0.22f),
                                                startAngle = startAngle + gapDeg / 2f,
                                                sweepAngle = drawSweep,
                                                useCenter = false,
                                                topLeft = topLeft,
                                                size = arcSize,
                                                style = Stroke(width = selectedStroke + 10.dp.toPx(), cap = StrokeCap.Butt)
                                            )
                                        }

                                        val currentStroke = if (isSelected) selectedStroke else baseStroke
                                        drawArc(
                                            color = sliceColor.copy(alpha = sliceAlpha),
                                            startAngle = startAngle + gapDeg / 2f,
                                            sweepAngle = drawSweep,
                                            useCenter = false,
                                            topLeft = topLeft,
                                            size = arcSize,
                                            style = Stroke(width = currentStroke, cap = StrokeCap.Butt)
                                        )

                                        // Subtle metallic highlight rim along the outer edge of each arc
                                        val rimInset = outerInset - currentStroke / 2f + 2.dp.toPx()
                                        val rimDiameter = size.minDimension - rimInset * 2f
                                        if (rimDiameter > 20f) {
                                            drawArc(
                                                color = Color.White.copy(alpha = if (isSelected) 0.32f else 0.16f),
                                                startAngle = startAngle + gapDeg / 2f,
                                                sweepAngle = drawSweep,
                                                useCenter = false,
                                                topLeft = Offset(rimInset, rimInset),
                                                size = Size(rimDiameter, rimDiameter),
                                                style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Butt)
                                            )
                                        }
                                    }
                                    startAngle += rawSweep
                                }
                            }
                        }

                        // Sculpted inner floating dial
                        Box(
                            modifier = Modifier
                                .size(124.dp)
                                .shadow(
                                    elevation = 4.dp,
                                    shape = CircleShape,
                                    ambientColor = Color(0xFF0F766E).copy(alpha = 0.12f),
                                    spotColor = Color(0xFF0F766E).copy(alpha = 0.12f)
                                )
                                .clip(CircleShape)
                                .background(dialSurface)
                                .border(1.dp, dialBorder, CircleShape)
                                .clickable { selectedCategory = null },
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(horizontal = 8.dp)
                            ) {
                                if (selectedRow != null) {
                                    val ratioPct = if (activeTotal > 0) (selectedRow.totalCents * 100.0 / activeTotal) else 0.0
                                    val accent = categoryColor(selectedRow.category)
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(7.dp)
                                                .clip(CircleShape)
                                                .background(accent)
                                        )
                                        Text(
                                            text = selectedRow.category,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = accent,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(3.dp))
                                    Text(
                                        text = MoneyFormat.formatYuan(selectedRow.totalCents),
                                        fontSize = 18.sp,
                                        fontWeight = FontWeight.Bold,
                                        style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
                                        maxLines = 1
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = "${"%.1f".format(ratioPct)}% · ${selectedRow.count}笔",
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontWeight = FontWeight.Medium
                                    )
                                } else {
                                    Text(
                                        text = if (showExpense) "本月总支出" else "本月总收入",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(modifier = Modifier.height(3.dp))
                                    Text(
                                        text = MoneyFormat.formatYuan(activeTotal),
                                        fontSize = 19.sp,
                                        fontWeight = FontWeight.Bold,
                                        style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
                                        maxLines = 1
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = "共 ${activeCount} 笔",
                                        fontSize = 10.sp,
                                        color = TealPrimary,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                    }

                    // Interactive Category Legend Pills
                    if (activeSummary.isNotEmpty() && activeTotal > 0L) {
                        Spacer(modifier = Modifier.height(14.dp))
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            activeSummary.take(8).forEach { row ->
                                val pct = ((row.totalCents * 100.0) / activeTotal).toInt()
                                val color = categoryColor(row.category)
                                val isSelected = selectedCategory == row.category
                                Surface(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(20.dp))
                                        .clickable {
                                            selectedCategory = if (isSelected) null else row.category
                                        },
                                    shape = RoundedCornerShape(20.dp),
                                    color = if (isSelected) color.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                                    border = if (isSelected) BorderStroke(1.dp, color.copy(alpha = 0.7f)) else null
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(color)
                                        )
                                        Text(
                                            text = "${row.category} ${pct}%",
                                            fontSize = 11.sp,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                            color = if (isSelected) color else MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (showExpense) {
            item {
                val daysInMonth = selectedMonth.lengthOfMonth()
                val maxDayCents = (dailyExpenses.values.maxOrNull() ?: 1L).coerceAtLeast(1L)

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "每日消费趋势",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "单日最高 ${MoneyFormat.formatYuan(dailyExpenses.values.maxOrNull() ?: 0L)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TealPrimary,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        Spacer(modifier = Modifier.height(14.dp))
                        val guideColor = if (isDark) Color(0xFF1E293B) else Color(0xFFE2E8F0)
                        Canvas(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(114.dp)
                        ) {
                            val dashEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)
                            drawLine(
                                color = guideColor,
                                start = Offset(0f, size.height * 0.5f),
                                end = Offset(size.width, size.height * 0.5f),
                                strokeWidth = 1.dp.toPx(),
                                pathEffect = dashEffect
                            )

                            val slotWidth = size.width / daysInMonth
                            val barWidth = (slotWidth * 0.60f).coerceAtLeast(3.5.dp.toPx())
                            for (day in 1..daysInMonth) {
                                val cents = dailyExpenses[day] ?: 0L
                                val ratio = (cents.toFloat() / maxDayCents.toFloat()).coerceIn(0f, 1f)
                                val barHeight = if (cents > 0) {
                                    (size.height * ratio).coerceAtLeast(6.dp.toPx())
                                } else {
                                    2.5.dp.toPx()
                                }
                                val left = (day - 1) * slotWidth + (slotWidth - barWidth) / 2f
                                if (cents > 0) {
                                    drawRoundRect(
                                        brush = Brush.verticalGradient(
                                            colors = listOf(TealBright, TealPrimary),
                                            startY = size.height - barHeight,
                                            endY = size.height
                                        ),
                                        topLeft = Offset(left, size.height - barHeight),
                                        size = Size(barWidth, barHeight),
                                        cornerRadius = CornerRadius(6f, 6f)
                                    )
                                } else {
                                    drawRoundRect(
                                        color = guideColor,
                                        topLeft = Offset(left, size.height - barHeight),
                                        size = Size(barWidth, barHeight),
                                        cornerRadius = CornerRadius(4f, 4f)
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("1日", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("15日", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("${daysInMonth}日", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }

        item {
            Text(
                text = "分类明细排行",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }

        if (activeSummary.isEmpty()) {
            item {
                Text(
                    text = "本月暂无统计数据",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            items(activeSummary, key = { it.category }) { row ->
                val ratio = if (activeTotal > 0) row.totalCents.toFloat() / activeTotal.toFloat() else 0f
                val color = categoryColor(row.category)
                val isSelected = selectedCategory == row.category
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .clickable {
                            selectedCategory = if (isSelected) null else row.category
                        },
                    shape = RoundedCornerShape(14.dp),
                    border = if (isSelected) BorderStroke(1.2.dp, color.copy(alpha = 0.7f)) else null,
                    colors = CardDefaults.cardColors(
                        containerColor = if (isSelected) color.copy(alpha = 0.06f) else MaterialTheme.colorScheme.surface
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(color)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = row.category,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = "${row.count}笔 · ${(ratio * 100).toInt()}%",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = MoneyFormat.formatYuan(row.totalCents),
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum")
                            )
                        }
                        LinearProgressIndicator(
                            progress = { ratio },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                            color = color,
                            trackColor = color.copy(alpha = 0.14f)
                        )
                    }
                }
            }
        }
    }
}
