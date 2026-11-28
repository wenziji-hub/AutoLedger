package com.moneyremember.autoledger.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moneyremember.autoledger.data.db.AccountEntity
import com.moneyremember.autoledger.ui.components.MetallicCardTone
import com.moneyremember.autoledger.ui.components.MetallicHeroCard
import com.moneyremember.autoledger.ui.theme.ExpenseRed
import com.moneyremember.autoledger.ui.theme.IncomeGreen
import com.moneyremember.autoledger.ui.viewmodel.LedgerViewModel
import com.moneyremember.engine.model.MoneyFormat
import com.moneyremember.engine.model.PaymentPlatform
import kotlin.math.abs

@Composable
fun AccountsScreen(viewModel: LedgerViewModel) {
    val accounts by viewModel.accounts.collectAsState()

    var editingAccount by remember { mutableStateOf<AccountEntity?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }

    val positiveAssets = accounts.filter { !it.isCredit }.sumOf { it.balanceCents }
    val creditDebt = accounts.filter { it.isCredit }.sumOf { it.balanceCents }
    val netWorth = positiveAssets + creditDebt

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("资产账户", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                OutlinedButton(onClick = { showAddDialog = true }) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Text("添加账户")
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
                    text = "提示：银行短信动账自带精确余额时将自动校准；点击任意账户可手动校准余额。",
                    color = Color(0xFFCBD5E1).copy(alpha = 0.65f),
                    fontSize = 11.sp
                )
            }
        }

        items(accounts, key = { it.id }) { account ->
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { editingAccount = account },
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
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

    editingAccount?.let { acc ->
        var text by remember(acc) {
            mutableStateOf(
                (if (acc.balanceCents < 0) "-" else "") + MoneyFormat.formatYuan(abs(acc.balanceCents), withSymbol = false)
            )
        }
        AlertDialog(
            onDismissRequest = { editingAccount = null },
            title = { Text("校准余额 · ${acc.name}") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("当前余额 (元，信用欠款可填负数)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true
                )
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
                        label = { Text("初始余额 (元)") },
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
                            val cents = MoneyFormat.parseYuanToCents(balanceStr) ?: 0L
                            viewModel.addAccount(name.trim(), PaymentPlatform.BANK_CARD, cents, isCredit)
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
