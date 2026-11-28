package com.moneyremember.autoledger.data.repository

import com.moneyremember.autoledger.data.db.AccountEntity
import com.moneyremember.autoledger.data.db.AppDatabase
import com.moneyremember.autoledger.data.db.CategoryRuleEntity
import com.moneyremember.autoledger.data.db.CategorySumRow
import com.moneyremember.autoledger.data.db.RawCaptureLogEntity
import com.moneyremember.autoledger.data.db.TransactionEntity
import com.moneyremember.engine.CaptureEngine
import com.moneyremember.engine.dedup.TransactionDeduplicator
import com.moneyremember.engine.importer.BillCsvImporter
import com.moneyremember.engine.importer.BillZipExtractor
import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.CategoryRule
import com.moneyremember.engine.model.DeduplicationDecision
import com.moneyremember.engine.model.MoneyFormat
import com.moneyremember.engine.model.ParsedTransaction
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.ReconciliationReport
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.overlay.OverlayUserEdits
import com.moneyremember.engine.parser.AccountBalanceSync
import com.moneyremember.engine.parser.WalletDetailSyncBatch
import com.moneyremember.engine.rules.AutoCategorizer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate
import java.time.ZoneId

sealed class CapturePersistResult {
    data class Inserted(val entity: TransactionEntity) : CapturePersistResult()
    data class Enriched(val entity: TransactionEntity, val reason: String) : CapturePersistResult()
    data class DuplicateIgnored(val existingId: Long, val reason: String) : CapturePersistResult()
}

class LedgerRepository(
    private val db: AppDatabase,
    private val engine: CaptureEngine = CaptureEngine()
) {
    private val transactionDao = db.transactionDao()
    private val accountDao = db.accountDao()
    private val ruleDao = db.categoryRuleDao()
    private val logDao = db.rawCaptureLogDao()

    // Serialize live capture inserts so simultaneous Accessibility + Notification + SMS events cannot race past deduplication
    private val captureMutex = Mutex()

    private data class TrackedUserEdit(
        val edits: OverlayUserEdits,
        val updatedAtMillis: Long
    )

    // Guarded exclusively by captureMutex: remembers explicit user edits on live transactions
    // so trailing multi-platform merges never clobber user-chosen type/account/category even after overlay dismissal.
    private val userEditsByTxId = LinkedHashMap<Long, TrackedUserEdit>()

    private fun recordUserEditLocked(
        txId: Long,
        editedType: Boolean = false,
        editedAccount: Boolean = false,
        editedCategory: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        pruneUserEditsLocked(now)
        val prev = userEditsByTxId[txId]?.edits ?: OverlayUserEdits()
        userEditsByTxId[txId] = TrackedUserEdit(
            edits = prev.copy(
                editedType = prev.editedType || editedType,
                editedAccount = prev.editedAccount || editedAccount,
                editedCategory = prev.editedCategory || editedCategory
            ),
            updatedAtMillis = now
        )
    }

    private fun pruneUserEditsLocked(nowMillis: Long) {
        val iter = userEditsByTxId.entries.iterator()
        while (iter.hasNext()) {
            if (nowMillis - iter.next().value.updatedAtMillis > 15 * 60 * 1000L) {
                iter.remove()
            }
        }
        while (userEditsByTxId.size > 64) {
            val oldest = userEditsByTxId.keys.firstOrNull() ?: break
            userEditsByTxId.remove(oldest)
        }
    }

    fun observeAllTransactions(): Flow<List<TransactionEntity>> = transactionDao.observeAll()

    fun observeTransactionsInRange(startMillis: Long, endMillis: Long): Flow<List<TransactionEntity>> =
        transactionDao.observeInRange(startMillis, endMillis)

    fun observeTotalByType(type: TransactionType, startMillis: Long, endMillis: Long): Flow<Long> =
        transactionDao.observeTotalByType(type.name, startMillis, endMillis)

    fun observeCategorySummary(type: TransactionType, startMillis: Long, endMillis: Long): Flow<List<CategorySumRow>> =
        transactionDao.observeCategorySummary(type.name, startMillis, endMillis)

    fun observeAccounts(): Flow<List<AccountEntity>> = accountDao.observeAll()

    fun observeCustomRules(): Flow<List<CategoryRuleEntity>> = ruleDao.observeAll()

    fun observeCaptureLogs(): Flow<List<RawCaptureLogEntity>> = logDao.observeRecent()

    suspend fun getCustomEngineRules(): List<CategoryRule> =
        ruleDao.getAllOnce().map { it.toEngineRule() }

    suspend fun getTodaySummary(): Pair<Int, Long> {
        val zone = ZoneId.systemDefault()
        val start = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = LocalDate.now(zone).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
        return Pair(transactionDao.countInRange(start, end), transactionDao.sumExpenseInRange(start, end))
    }

    suspend fun persistCapturedTransaction(
        parsed: ParsedTransaction,
        packageOrSender: String,
        rawText: String
    ): CapturePersistResult = captureMutex.withLock {
        val queryWindow = TransactionDeduplicator.queryWindowFor(parsed)
        val windowStart = parsed.occurredAtMillis - queryWindow
        val windowEnd = parsed.occurredAtMillis + queryWindow

        val recent = transactionDao.getInRange(windowStart, windowEnd).toMutableList()
        if (!parsed.tradeNo.isNullOrBlank()) {
            transactionDao.findByTradeNo(parsed.tradeNo!!)?.let { exact ->
                if (recent.none { it.id == exact.id }) {
                    recent.add(exact)
                }
            }
        }

        val snapshots = recent.map { it.toSnapshot() }
        val decision = engine.evaluateDeduplication(parsed, snapshots)

        when (decision) {
            is DeduplicationDecision.InsertNew -> {
                val tx = decision.transaction
                val normalizedAccount = ensureAccountForTransaction(
                    accountHint = tx.accountHint,
                    platform = tx.platform,
                    cardTail = tx.cardTail,
                    balanceAfterCents = tx.balanceAfterCents,
                    amountCents = tx.amountCents,
                    type = tx.type
                )
                val entityToInsert = TransactionEntity(
                    amountCents = tx.amountCents,
                    type = tx.type.name,
                    platform = tx.platform.name,
                    captureSources = tx.captureSource.name,
                    merchant = tx.merchant,
                    category = tx.category,
                    accountName = normalizedAccount,
                    note = tx.note,
                    tradeNo = tx.tradeNo,
                    cardTail = tx.cardTail,
                    balanceAfterCents = tx.balanceAfterCents,
                    occurredAtMillis = tx.occurredAtMillis,
                    confirmedByUser = tx.captureSource == CaptureSource.MANUAL,
                    rawSummary = tx.rawSummary,
                    originChannels = tx.originChannel.trim()
                )
                val insertedId = transactionDao.insert(entityToInsert)
                val saved = entityToInsert.copy(id = insertedId)

                logCapture(
                    source = tx.captureSource.name,
                    packageOrSender = packageOrSender,
                    rawText = rawText,
                    outcome = "INSERTED",
                    detail = "${tx.type.label} ¥${tx.amountCents / 100.0} ${tx.merchant} [${tx.category}]",
                    linkedTransactionId = insertedId
                )
                CapturePersistResult.Inserted(saved)
            }

            is DeduplicationDecision.MergeWithExisting -> {
                val existing = transactionDao.getById(decision.existingId)
                if (existing != null) {
                    pruneUserEditsLocked(System.currentTimeMillis())
                    val userEdits = userEditsByTxId[existing.id]?.edits ?: OverlayUserEdits()
                    val resolvedPlatform = decision.mergedPlatform ?: existing.txPlatform()
                    val resolvedType = if (userEdits.editedType) {
                        existing.txType()
                    } else {
                        decision.mergedType ?: existing.txType()
                    }
                    val normalizedMergedAccount = normalizeAccountName(decision.mergedAccountHint, resolvedPlatform)
                    val oldAccount = accountDao.findByName(existing.accountName)
                        ?: existing.cardTail?.let { accountDao.findByCardTail(it) }
                    val existingTargetAccount = accountDao.findByName(normalizedMergedAccount)
                        ?: decision.mergedCardTail?.let { accountDao.findByCardTail(it) }
                    val canonicalMergedAccount = if (userEdits.editedAccount) {
                        existing.accountName
                    } else {
                        existingTargetAccount?.name ?: normalizedMergedAccount
                    }
                    val mergedSources = (existing.sourceSet() + decision.addedSource)
                        .joinToString(",") { it.name }
                    val mergedChannels = (existing.originChannelSet() + decision.addedOriginChannel.trim())
                        .filter { it.isNotEmpty() }
                        .joinToString(",")
                    val resolvedCategory = if (!userEdits.editedCategory &&
                        !existing.confirmedByUser &&
                        (decision.mergedMerchant != existing.merchant || resolvedType != existing.txType())
                    ) {
                        val customRules = getCustomEngineRules()
                        AutoCategorizer.categorize(
                            ParsedTransaction(
                                amountCents = existing.amountCents,
                                type = resolvedType,
                                platform = resolvedPlatform,
                                captureSource = decision.addedSource,
                                merchant = decision.mergedMerchant,
                                accountHint = canonicalMergedAccount,
                                note = existing.note,
                                occurredAtMillis = existing.occurredAtMillis
                            ),
                            customRules
                        )
                    } else {
                        existing.category
                    }
                    var updated = existing.copy(
                        type = resolvedType.name,
                        platform = resolvedPlatform.name,
                        merchant = decision.mergedMerchant,
                        category = resolvedCategory,
                        accountName = canonicalMergedAccount,
                        tradeNo = decision.mergedTradeNo,
                        cardTail = decision.mergedCardTail,
                        balanceAfterCents = decision.mergedBalanceAfterCents,
                        captureSources = mergedSources,
                        originChannels = mergedChannels
                    )
                    transactionDao.update(updated)

                    val accountChanged = !userEdits.editedAccount && (
                        (oldAccount?.id != existingTargetAccount?.id) ||
                            (oldAccount == null && existing.accountName != updated.accountName)
                        )
                    val typeChanged = !userEdits.editedType && existing.txType() != updated.txType()

                    // Reconcile account balances safely:
                    // - If switching accounts (e.g., 微信零钱 -> 建设银行储蓄卡(3086)), reverse old account's delta
                    //   when the old row was adjusted by delta (not exact-balance synced).
                    // - Never corrupt an exact-balance account when Bank SMS merely upgrades account display text on the same card!
                    // - Never reverse/overwrite a user-edited account!
                    if (accountChanged || typeChanged) {
                        val shouldReverseOld = oldAccount != null && existing.balanceAfterCents == null &&
                            (accountChanged || typeChanged)
                        if (shouldReverseOld) {
                            val reverseDelta = when (existing.txType()) {
                                TransactionType.EXPENSE -> existing.amountCents
                                TransactionType.INCOME, TransactionType.REFUND -> -existing.amountCents
                                TransactionType.TRANSFER -> 0L
                            }
                            if (reverseDelta != 0L) {
                                accountDao.adjustBalance(oldAccount!!.id, reverseDelta)
                            }
                        }
                        if (decision.mergedBalanceAfterCents == null) {
                            val appliedAccount = ensureAccountForTransaction(
                                accountHint = updated.accountName,
                                platform = inferPlatformFromAccount(updated.accountName),
                                cardTail = updated.cardTail,
                                balanceAfterCents = null,
                                amountCents = updated.amountCents,
                                type = updated.txType()
                            )
                            if (appliedAccount != updated.accountName) {
                                updated = updated.copy(accountName = appliedAccount)
                                transactionDao.update(updated)
                            }
                        }
                    }

                    // If SMS/Bank push provided exact remaining balance on a bank card, sync the account balance
                    // without overwriting an account explicitly chosen by the user.
                    val exactBalance = decision.mergedBalanceAfterCents
                    if (exactBalance != null) {
                        val targetAccountForBalance = if (userEdits.editedAccount) normalizedMergedAccount else updated.accountName
                        val syncedName = syncExactBalanceIfAccountMatches(
                            accountName = targetAccountForBalance,
                            cardTail = updated.cardTail,
                            platform = inferPlatformFromAccount(targetAccountForBalance),
                            exactBalanceCents = exactBalance
                        )
                        if (!userEdits.editedAccount && syncedName != null && syncedName != updated.accountName) {
                            updated = updated.copy(accountName = syncedName)
                            transactionDao.update(updated)
                        }
                    }

                    logCapture(
                        source = parsed.captureSource.name,
                        packageOrSender = packageOrSender,
                        rawText = rawText,
                        outcome = "MERGED",
                        detail = decision.reason,
                        linkedTransactionId = updated.id
                    )
                    CapturePersistResult.Enriched(updated, decision.reason)
                } else {
                    CapturePersistResult.DuplicateIgnored(decision.existingId, decision.reason)
                }
            }

            is DeduplicationDecision.IgnoreDuplicate -> {
                logCapture(
                    source = parsed.captureSource.name,
                    packageOrSender = packageOrSender,
                    rawText = rawText,
                    outcome = "DUPLICATE_IGNORED",
                    detail = decision.reason,
                    linkedTransactionId = decision.existingId
                )
                CapturePersistResult.DuplicateIgnored(decision.existingId, decision.reason)
            }
        }
    }

    suspend fun addManualTransaction(
        amountCents: Long,
        type: TransactionType,
        merchant: String,
        category: String,
        accountName: String,
        note: String,
        occurredAtMillis: Long = System.currentTimeMillis()
    ): Long {
        val platform = inferPlatformFromAccount(accountName)
        val parsed = ParsedTransaction(
            amountCents = amountCents,
            type = type,
            platform = platform,
            captureSource = CaptureSource.MANUAL,
            merchant = merchant.ifBlank { category },
            accountHint = accountName,
            category = category,
            note = note,
            occurredAtMillis = occurredAtMillis,
            confidence = 1.0f,
            rawSummary = "手动记账"
        )
        val normalizedAccount = ensureAccountForTransaction(
            accountHint = accountName,
            platform = platform,
            cardTail = null,
            balanceAfterCents = null,
            amountCents = amountCents,
            type = type
        )
        return transactionDao.insert(
            TransactionEntity(
                amountCents = parsed.amountCents,
                type = parsed.type.name,
                platform = parsed.platform.name,
                captureSources = CaptureSource.MANUAL.name,
                merchant = parsed.merchant,
                category = parsed.category,
                accountName = normalizedAccount,
                note = parsed.note,
                occurredAtMillis = parsed.occurredAtMillis,
                confirmedByUser = true,
                rawSummary = "手动记账"
            )
        )
    }

    suspend fun updateTransaction(entity: TransactionEntity) = captureMutex.withLock {
        transactionDao.update(entity.copy(confirmedByUser = true))
        recordUserEditLocked(entity.id, editedType = true, editedAccount = true, editedCategory = true)
    }

    suspend fun updateCategoryQuick(id: Long, category: String) = captureMutex.withLock {
        transactionDao.updateCategory(id, category)
        recordUserEditLocked(id, editedCategory = true)
    }

    suspend fun updateAccountQuick(id: Long, accountName: String) = captureMutex.withLock {
        transactionDao.updateAccount(id, accountName)
        recordUserEditLocked(id, editedAccount = true)
    }

    suspend fun updateTypeQuick(id: Long, type: TransactionType) = captureMutex.withLock {
        transactionDao.updateType(id, type.name)
        recordUserEditLocked(id, editedType = true)
    }

    suspend fun updateNoteQuick(id: Long, note: String) = captureMutex.withLock {
        transactionDao.updateNote(id, note)
    }

    suspend fun markConfirmed(id: Long) = captureMutex.withLock {
        transactionDao.markConfirmed(id)
    }

    suspend fun logUndoSuppressed(source: CaptureSource, packageOrSender: String, rawText: String, reason: String) {
        logCapture(
            source = source.name,
            packageOrSender = packageOrSender,
            rawText = rawText,
            outcome = "UNDO_SUPPRESSED",
            detail = reason,
            linkedTransactionId = null
        )
    }

    suspend fun deleteTransaction(id: Long): TransactionEntity? = captureMutex.withLock {
        val existing = transactionDao.getById(id) ?: return@withLock null
        userEditsByTxId.remove(id)
        // Reverse account delta on delete
        val account = accountDao.findByName(existing.accountName)
        if (account != null) {
            val reverseDelta = when (existing.txType()) {
                TransactionType.EXPENSE -> existing.amountCents
                TransactionType.INCOME, TransactionType.REFUND -> -existing.amountCents
                TransactionType.TRANSFER -> 0L
            }
            if (reverseDelta != 0L) {
                accountDao.adjustBalance(account.id, reverseDelta)
            }
        }
        transactionDao.deleteById(id)
        existing
    }

    suspend fun deleteTransactionsBatch(ids: Set<Long>): List<TransactionEntity> = captureMutex.withLock {
        val deleted = mutableListOf<TransactionEntity>()
        for (id in ids) {
            val existing = transactionDao.getById(id) ?: continue
            userEditsByTxId.remove(id)
            val account = accountDao.findByName(existing.accountName)
            if (account != null) {
                val reverseDelta = when (existing.txType()) {
                    TransactionType.EXPENSE -> existing.amountCents
                    TransactionType.INCOME, TransactionType.REFUND -> -existing.amountCents
                    TransactionType.TRANSFER -> 0L
                }
                if (reverseDelta != 0L) {
                    accountDao.adjustBalance(account.id, reverseDelta)
                }
            }
            transactionDao.deleteById(id)
            deleted.add(existing)
        }
        deleted
    }

    /**
     * Checks actual SQLite ground truth before suppressing a revisited WeChat `RemittanceDetailUI`.
     * Guarantees we never drop a transfer whose bill was deleted or never recorded!
     */
    suspend fun hasMatchingTransaction(
        type: TransactionType,
        amountCents: Long,
        merchant: String,
        occurredAtMillis: Long,
        windowMillis: Long = 120_000L
    ): Boolean {
        val rows = transactionDao.getInRange(occurredAtMillis - windowMillis, occurredAtMillis + windowMillis)
        val cleanMerchant = merchant.trim()
        return rows.any { row ->
            if (row.amountCents != amountCents) return@any false
            val rowType = row.txType()
            val typeOk = rowType == type || setOf(rowType, type) == setOf(TransactionType.INCOME, TransactionType.REFUND)
            if (!typeOk) return@any false
            TransactionDeduplicator.isSameOrGenericMerchant(row.merchant, cleanMerchant, allowOcrFuzzy = true)
        }
    }

    suspend fun updateCategoryBatch(ids: Set<Long>, category: String): Int = captureMutex.withLock {
        var updated = 0
        for (id in ids) {
            transactionDao.updateCategory(id, category)
            updated++
        }
        updated
    }

    suspend fun updateAccountBalance(accountId: Long, newBalanceCents: Long) {
        accountDao.setBalance(accountId, newBalanceCents)
    }

    suspend fun addAccount(name: String, platform: PaymentPlatform, balanceCents: Long, isCredit: Boolean) {
        accountDao.insertIgnore(
            AccountEntity(
                name = name.trim(),
                platform = platform.name,
                balanceCents = balanceCents,
                isCredit = isCredit
            )
        )
    }

    suspend fun addCustomRule(keyword: String, category: String, type: TransactionType? = null) {
        if (keyword.isBlank()) return
        ruleDao.insert(
            CategoryRuleEntity(
                keyword = keyword.trim(),
                category = category,
                transactionType = type?.name,
                priority = 100
            )
        )
    }

    suspend fun deleteCustomRule(id: Long) {
        ruleDao.deleteById(id)
    }

    suspend fun logSkippedCapture(source: CaptureSource, packageOrSender: String, rawText: String, reason: String) {
        logCapture(
            source = source.name,
            packageOrSender = packageOrSender,
            rawText = rawText,
            outcome = "PARSE_SKIPPED",
            detail = reason,
            linkedTransactionId = null
        )
    }

    suspend fun clearCaptureLogs() {
        logDao.clearAll()
    }

    suspend fun syncWeChatWalletDetailBatch(batch: WalletDetailSyncBatch): Int = captureMutex.withLock {
        val customRules = getCustomEngineRules()
        var insertedCount = 0
        var mergedCount = 0
        var skippedCount = 0

        // Oldest-first so chronological balances remain clean if multiple rows are inserted
        val orderedRows = batch.transactions.sortedBy { it.occurredAtMillis }
        for (rawTx in orderedRows) {
            val categorized = rawTx.copy(category = AutoCategorizer.categorize(rawTx, customRules))
            val windowStart = categorized.occurredAtMillis - TransactionDeduplicator.BILL_RECONCILE_WINDOW_MILLIS
            val windowEnd = categorized.occurredAtMillis + TransactionDeduplicator.BILL_RECONCILE_WINDOW_MILLIS
            val snapshots = transactionDao.getInRange(windowStart, windowEnd).map { it.toSnapshot() }

            when (val decision = TransactionDeduplicator.evaluate(
                candidate = categorized,
                existingRecords = snapshots,
                windowMillis = TransactionDeduplicator.BILL_RECONCILE_WINDOW_MILLIS,
                isReconciliation = true
            )) {
                is DeduplicationDecision.InsertNew -> {
                    val tx = decision.transaction
                    val normalizedAccount = ensureAccountForTransaction(
                        accountHint = tx.accountHint,
                        platform = tx.platform,
                        cardTail = tx.cardTail,
                        balanceAfterCents = null, // Final exact balance calibrated below from newest row!
                        amountCents = tx.amountCents,
                        type = tx.type
                    )
                    transactionDao.insert(
                        TransactionEntity(
                            amountCents = tx.amountCents,
                            type = tx.type.name,
                            platform = tx.platform.name,
                            captureSources = tx.captureSource.name,
                            merchant = tx.merchant,
                            category = tx.category,
                            accountName = normalizedAccount,
                            note = tx.note,
                            tradeNo = tx.tradeNo,
                            cardTail = tx.cardTail,
                            balanceAfterCents = tx.balanceAfterCents,
                            occurredAtMillis = tx.occurredAtMillis,
                            confirmedByUser = true,
                            rawSummary = tx.rawSummary,
                            originChannels = tx.originChannel.trim()
                        )
                    )
                    insertedCount++
                }
                is DeduplicationDecision.MergeWithExisting -> {
                    val existing = transactionDao.getById(decision.existingId)
                    if (existing != null) {
                        val resolvedPlatform = decision.mergedPlatform ?: existing.txPlatform()
                        val resolvedType = decision.mergedType ?: existing.txType()
                        val normalizedMergedAccount = normalizeAccountName(decision.mergedAccountHint, resolvedPlatform)
                        val mergedSources = (existing.sourceSet() + decision.addedSource)
                            .joinToString(",") { it.name }
                        val mergedChannels = (existing.originChannelSet() + decision.addedOriginChannel.trim())
                            .filter { it.isNotEmpty() }
                            .joinToString(",")
                        transactionDao.update(
                            existing.copy(
                                type = resolvedType.name,
                                platform = resolvedPlatform.name,
                                merchant = decision.mergedMerchant,
                                accountName = normalizedMergedAccount,
                                balanceAfterCents = decision.mergedBalanceAfterCents ?: existing.balanceAfterCents,
                                captureSources = mergedSources,
                                originChannels = mergedChannels
                            )
                        )
                        mergedCount++
                    }
                }
                is DeduplicationDecision.IgnoreDuplicate -> {
                    skippedCount++
                }
            }
        }

        // Calibrate exact live wallet balance from the newest row on screen
        var balanceChanged = false
        val latestBalance = batch.latestBalanceCents
        if (latestBalance != null) {
            val normalizedName = normalizeAccountName(batch.accountName, PaymentPlatform.WECHAT)
            val existing = accountDao.findByName(normalizedName)
            if (existing == null) {
                accountDao.insertIgnore(
                    AccountEntity(
                        name = normalizedName,
                        platform = PaymentPlatform.WECHAT.name,
                        balanceCents = latestBalance,
                        isCredit = false
                    )
                )
                balanceChanged = true
            } else if (existing.balanceCents != latestBalance) {
                accountDao.setBalance(existing.id, latestBalance)
                balanceChanged = true
            }
        }

        if (insertedCount > 0 || mergedCount > 0 || balanceChanged) {
            val balPart = latestBalance?.let { "，${batch.accountName}余额校准为 ${MoneyFormat.formatYuan(it)}" }.orEmpty()
            val batchSource = batch.transactions.firstOrNull()?.captureSource ?: CaptureSource.ACCESSIBILITY
            logCapture(
                source = batchSource.name,
                packageOrSender = "零钱明细",
                rawText = "补录${insertedCount}笔，补全${mergedCount}笔，去重跳过${skippedCount}笔$balPart",
                outcome = "WALLET_SYNC",
                detail = "${batch.accountName}明细增量同步完成",
                linkedTransactionId = null
            )
        }

        insertedCount + mergedCount + if (balanceChanged) 1 else 0
    }

    suspend fun syncLiveWalletBalances(syncs: List<AccountBalanceSync>): Int = captureMutex.withLock {
        var updatedCount = 0
        for (sync in syncs) {
            val normalizedName = normalizeAccountName(sync.accountName, sync.platform)
            val existing = accountDao.findByName(normalizedName)
            if (existing == null) {
                accountDao.insertIgnore(
                    AccountEntity(
                        name = normalizedName,
                        platform = sync.platform.name,
                        balanceCents = sync.balanceCents,
                        isCredit = false
                    )
                )
                updatedCount++
                logCapture(
                    source = CaptureSource.ACCESSIBILITY.name,
                    packageOrSender = normalizedName,
                    rawText = "${sync.rawSummary} · ${MoneyFormat.formatYuan(sync.balanceCents)}",
                    outcome = "BALANCE_SYNCED",
                    detail = "已自动校准 $normalizedName 余额：${MoneyFormat.formatYuan(sync.balanceCents)}",
                    linkedTransactionId = null
                )
            } else if (existing.balanceCents != sync.balanceCents) {
                accountDao.setBalance(existing.id, sync.balanceCents)
                updatedCount++
                logCapture(
                    source = CaptureSource.ACCESSIBILITY.name,
                    packageOrSender = normalizedName,
                    rawText = "${sync.rawSummary} · ${MoneyFormat.formatYuan(existing.balanceCents)} → ${MoneyFormat.formatYuan(sync.balanceCents)}",
                    outcome = "BALANCE_SYNCED",
                    detail = "已自动校准 $normalizedName 余额：${MoneyFormat.formatYuan(sync.balanceCents)}",
                    linkedTransactionId = null
                )
            }
        }
        updatedCount
    }

    suspend fun importOfficialBillBytes(
        bytes: ByteArray,
        fileNameHint: String = "bill.csv",
        password: String? = null
    ): ReconciliationReport = captureMutex.withLock {
        val extractedEntries = BillZipExtractor.extractBillCsvFiles(
            rawBytes = bytes,
            fileNameHint = fileNameHint,
            password = password
        )
        if (extractedEntries.isEmpty()) {
            return@withLock ReconciliationReport(
                sourceLabel = "压缩包内未找到 CSV 账单文件",
                toInsert = emptyList(),
                toMerge = emptyList(),
                duplicatesSkipped = 0,
                ignoredRows = 0
            )
        }

        val customRules = getCustomEngineRules()
        val allInserted = mutableListOf<ParsedTransaction>()
        val allMerged = mutableListOf<DeduplicationDecision.MergeWithExisting>()
        var totalDuplicates = 0
        var totalIgnored = 0
        val labels = LinkedHashSet<String>()

        for (entry in extractedEntries) {
            val text = BillCsvImporter.decodeBytesSmart(entry.bytes)
            val parsed = BillCsvImporter.parseCsv(text, customRules = customRules)
            val existing = transactionDao.getAllOnce().map { it.toSnapshot() }
            val report = BillCsvImporter.reconcile(parsed, existing)

            if (report.sourceLabel != "未识别账单格式") {
                labels.add(report.sourceLabel)
            }

            for (tx in report.toInsert) {
                val accountName = ensureAccountForTransaction(
                    accountHint = tx.accountHint,
                    platform = tx.platform,
                    cardTail = tx.cardTail,
                    balanceAfterCents = null,
                    amountCents = tx.amountCents,
                    type = tx.type
                )
                transactionDao.insert(
                    TransactionEntity(
                        amountCents = tx.amountCents,
                        type = tx.type.name,
                        platform = tx.platform.name,
                        captureSources = CaptureSource.BILL_IMPORT.name,
                        merchant = tx.merchant,
                        category = tx.category,
                        accountName = accountName,
                        note = tx.note,
                        tradeNo = tx.tradeNo,
                        cardTail = tx.cardTail,
                        occurredAtMillis = tx.occurredAtMillis,
                        confirmedByUser = true,
                        rawSummary = tx.rawSummary,
                        originChannels = tx.originChannel.trim()
                    )
                )
            }

            for (merge in report.toMerge) {
                val existingEntity = transactionDao.getById(merge.existingId) ?: continue
                val resolvedPlatform = merge.mergedPlatform ?: existingEntity.txPlatform()
                val resolvedType = merge.mergedType ?: existingEntity.txType()
                val normalizedMergedAccount = normalizeAccountName(merge.mergedAccountHint, resolvedPlatform)
                val mergedSources = (existingEntity.sourceSet() + merge.addedSource)
                    .joinToString(",") { it.name }
                val mergedChannels = (existingEntity.originChannelSet() + merge.addedOriginChannel.trim())
                    .filter { it.isNotEmpty() }
                    .joinToString(",")
                transactionDao.update(
                    existingEntity.copy(
                        type = resolvedType.name,
                        platform = resolvedPlatform.name,
                        merchant = merge.mergedMerchant,
                        accountName = normalizedMergedAccount,
                        tradeNo = merge.mergedTradeNo,
                        cardTail = merge.mergedCardTail,
                        captureSources = mergedSources,
                        originChannels = mergedChannels
                    )
                )
            }

            allInserted.addAll(report.toInsert)
            allMerged.addAll(report.toMerge)
            totalDuplicates += report.duplicatesSkipped
            totalIgnored += report.ignoredRows
        }

        val combinedLabel = labels.joinToString(" + ").ifBlank { "官方账单" }
        logCapture(
            source = CaptureSource.BILL_IMPORT.name,
            packageOrSender = combinedLabel,
            rawText = "补录${allInserted.size}笔，补全对账${allMerged.size}笔，去重跳过${totalDuplicates}笔",
            outcome = "IMPORT_DONE",
            detail = "$combinedLabel ($fileNameHint)",
            linkedTransactionId = null
        )

        ReconciliationReport(
            sourceLabel = combinedLabel,
            toInsert = allInserted,
            toMerge = allMerged,
            duplicatesSkipped = totalDuplicates,
            ignoredRows = totalIgnored
        )
    }

    suspend fun importOfficialBillCsv(bytes: ByteArray): ReconciliationReport =
        importOfficialBillBytes(bytes = bytes, fileNameHint = "bill.csv", password = null)

    private suspend fun ensureAccountForTransaction(
        accountHint: String,
        platform: PaymentPlatform,
        cardTail: String?,
        balanceAfterCents: Long?,
        amountCents: Long,
        type: TransactionType
    ): String {
        val normalizedName = normalizeAccountName(accountHint, platform)
        var account = accountDao.findByName(normalizedName)
            ?: cardTail?.let { accountDao.findByCardTail(it) }

        if (account == null) {
            val isCredit = normalizedName.contains("信用卡") || normalizedName.contains("花呗") || normalizedName.contains("分付")
            val newId = accountDao.insertIgnore(
                AccountEntity(
                    name = normalizedName,
                    platform = platform.name,
                    balanceCents = balanceAfterCents ?: 0L,
                    cardTail = cardTail,
                    isCredit = isCredit
                )
            )
            account = if (newId > 0) accountDao.findByName(normalizedName) else accountDao.findByName(normalizedName)
        }

        if (account != null) {
            if (balanceAfterCents != null) {
                accountDao.setBalance(account.id, balanceAfterCents)
            } else {
                val delta = when (type) {
                    TransactionType.EXPENSE -> -amountCents
                    TransactionType.INCOME, TransactionType.REFUND -> amountCents
                    TransactionType.TRANSFER -> 0L
                }
                if (delta != 0L) {
                    accountDao.adjustBalance(account.id, delta)
                }
            }
            return account.name
        }
        return normalizedName
    }

    private suspend fun syncExactBalanceIfAccountMatches(
        accountName: String,
        cardTail: String?,
        platform: PaymentPlatform,
        exactBalanceCents: Long
    ): String? {
        val account = accountDao.findByName(accountName)
            ?: cardTail?.let { accountDao.findByCardTail(it) }
            ?: run {
                val isCredit = accountName.contains("信用卡")
                accountDao.insertIgnore(
                    AccountEntity(
                        name = accountName,
                        platform = platform.name,
                        balanceCents = exactBalanceCents,
                        cardTail = cardTail,
                        isCredit = isCredit
                    )
                )
                accountDao.findByName(accountName)
            }
        if (account != null) {
            accountDao.setBalance(account.id, exactBalanceCents)
            return account.name
        }
        return null
    }

    private fun normalizeAccountName(hint: String, platform: PaymentPlatform): String {
        val trimmed = hint.trim()
        return when {
            trimmed == "零钱" -> "微信零钱"
            trimmed == "零钱通" -> "微信零钱通"
            trimmed == "花呗" -> "支付宝花呗"
            trimmed == "账户余额" || trimmed == "余额" -> "支付宝余额"
            trimmed == "微信支付" -> "微信零钱"
            trimmed == "支付宝" -> "支付宝余额"
            trimmed.isNotEmpty() -> trimmed
            platform == PaymentPlatform.WECHAT -> "微信零钱"
            platform == PaymentPlatform.ALIPAY -> "支付宝余额"
            else -> "银行储蓄卡"
        }
    }

    private fun inferPlatformFromAccount(accountName: String): PaymentPlatform {
        return when {
            accountName.contains("微信") || accountName.contains("零钱") -> PaymentPlatform.WECHAT
            accountName.contains("支付宝") || accountName.contains("花呗") || accountName.contains("余额宝") -> PaymentPlatform.ALIPAY
            accountName.contains("云闪付") -> PaymentPlatform.UNIONPAY
            accountName.contains("银行") || accountName.contains("储蓄卡") || accountName.contains("信用卡") -> PaymentPlatform.BANK_CARD
            else -> PaymentPlatform.OTHER
        }
    }

    private suspend fun logCapture(
        source: String,
        packageOrSender: String,
        rawText: String,
        outcome: String,
        detail: String,
        linkedTransactionId: Long?
    ) {
        logDao.insert(
            RawCaptureLogEntity(
                source = source,
                packageOrSender = packageOrSender,
                rawText = rawText.take(240),
                outcome = outcome,
                detail = detail.take(160),
                linkedTransactionId = linkedTransactionId
            )
        )
        logDao.pruneOldLogs()
    }
}
