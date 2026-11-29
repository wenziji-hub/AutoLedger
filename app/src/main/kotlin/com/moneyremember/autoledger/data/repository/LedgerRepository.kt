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
import com.moneyremember.engine.ledger.BalanceEffects
import com.moneyremember.engine.ledger.BalanceFreshness
import com.moneyremember.engine.ledger.TransferLegs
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
                val nowMillis = System.currentTimeMillis()
                val isLive = BalanceFreshness.isLiveCapture(tx.captureSource, tx.occurredAtMillis, nowMillis)
                val primaryAccount = ensureAccountExists(
                    accountHint = tx.accountHint,
                    platform = tx.platform,
                    cardTail = tx.cardTail
                )
                val normalizedAccount = primaryAccount?.name ?: normalizeAccountName(tx.accountHint, tx.platform)
                val resolvedLegs = canonicalizeTransferLegs(
                    type = tx.type,
                    rawFrom = tx.transferFromAccount,
                    rawTo = tx.transferToAccount,
                    primaryHint = tx.accountHint,
                    canonicalPrimary = normalizedAccount,
                    cardTail = tx.cardTail
                )
                applyTransactionBalanceEffects(
                    type = tx.type,
                    amountCents = tx.amountCents,
                    accountName = normalizedAccount,
                    legs = resolvedLegs,
                    occurredAtMillis = tx.occurredAtMillis,
                    balanceAfterCents = tx.balanceAfterCents,
                    exactAccountName = normalizedAccount,
                    cardTail = tx.cardTail,
                    isLive = isLive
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
                    createdAtMillis = nowMillis,
                    confirmedByUser = tx.captureSource == CaptureSource.MANUAL,
                    rawSummary = tx.rawSummary,
                    originChannels = tx.originChannel.trim(),
                    transferFromAccount = resolvedLegs.from,
                    transferToAccount = resolvedLegs.to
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
                    val nowMillis = System.currentTimeMillis()
                    pruneUserEditsLocked(nowMillis)
                    val userEdits = userEditsByTxId[existing.id]?.edits ?: OverlayUserEdits()
                    val resolvedPlatform = decision.mergedPlatform ?: existing.txPlatform()
                    val resolvedType = if (userEdits.editedType) {
                        existing.txType()
                    } else {
                        decision.mergedType ?: existing.txType()
                    }
                    val normalizedMergedAccount = normalizeAccountName(decision.mergedAccountHint, resolvedPlatform)
                    val existingTargetAccount = accountDao.findByName(normalizedMergedAccount)
                        ?: decision.mergedCardTail?.let { accountDao.findByCardTail(it) }
                    val canonicalMergedAccount = if (userEdits.editedAccount) {
                        existing.accountName
                    } else {
                        existingTargetAccount?.name ?: normalizedMergedAccount
                    }
                    val resolvedLegs = if (resolvedType == TransactionType.TRANSFER) {
                        canonicalizeTransferLegs(
                            type = resolvedType,
                            rawFrom = decision.mergedTransferFromAccount.ifBlank { existing.transferFromAccount },
                            rawTo = decision.mergedTransferToAccount.ifBlank { existing.transferToAccount },
                            primaryHint = decision.mergedAccountHint,
                            canonicalPrimary = canonicalMergedAccount,
                            cardTail = decision.mergedCardTail
                        )
                    } else {
                        TransferLegs()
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
                        originChannels = mergedChannels,
                        transferFromAccount = resolvedLegs.from,
                        transferToAccount = resolvedLegs.to
                    )
                    transactionDao.update(updated)

                    val exactBalance = decision.mergedBalanceAfterCents
                    val targetAccountForBalance = if (userEdits.editedAccount) normalizedMergedAccount else updated.accountName
                    val existingWasLive = isExistingLiveRecord(existing)
                    if (existingWasLive) {
                        val oldDeltas = BalanceEffects.deltas(
                            type = existing.txType(),
                            amountCents = existing.amountCents,
                            accountName = existing.accountName,
                            legs = TransferLegs(existing.transferFromAccount, existing.transferToAccount)
                        )
                        val newDeltas = BalanceEffects.deltas(
                            type = updated.txType(),
                            amountCents = updated.amountCents,
                            accountName = updated.accountName,
                            legs = TransferLegs(updated.transferFromAccount, updated.transferToAccount)
                        )
                        val affectedAccounts = LinkedHashSet<String>().apply {
                            addAll(oldDeltas.keys)
                            addAll(newDeltas.keys)
                        }
                        for (accName in affectedAccounts) {
                            if (exactBalance != null && accName == targetAccountForBalance) continue
                            val oldDelta = if (existing.balanceAfterCents != null && accName == existing.accountName) {
                                0L
                            } else {
                                oldDeltas[accName] ?: 0L
                            }
                            val newDelta = newDeltas[accName] ?: 0L
                            val netDelta = newDelta - oldDelta
                            if (netDelta == 0L) continue
                            val tailForLeg = updated.cardTail?.takeIf { accName == updated.accountName || accName.contains(it) }
                            val account = ensureAccountExists(
                                accountHint = accName,
                                platform = inferPlatformFromAccount(accName),
                                cardTail = tailForLeg
                            ) ?: continue
                            if (BalanceFreshness.legApplies(updated.occurredAtMillis, account.balanceAsOfMillis)) {
                                accountDao.adjustBalance(account.id, netDelta)
                            }
                        }
                    }

                    // If SMS/Bank push provided exact remaining balance on a bank card, sync the account balance
                    // without overwriting an account explicitly chosen by the user or rolling back a newer snapshot.
                    if (exactBalance != null) {
                        val syncedName = syncExactBalanceIfAccountMatches(
                            accountName = targetAccountForBalance,
                            cardTail = updated.cardTail,
                            platform = inferPlatformFromAccount(targetAccountForBalance),
                            exactBalanceCents = exactBalance,
                            snapshotAtMillis = updated.occurredAtMillis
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
        val nowMillis = System.currentTimeMillis()
        val primaryAccount = ensureAccountExists(
            accountHint = accountName,
            platform = platform,
            cardTail = null
        )
        val normalizedAccount = primaryAccount?.name ?: normalizeAccountName(accountName, platform)
        applyTransactionBalanceEffects(
            type = type,
            amountCents = amountCents,
            accountName = normalizedAccount,
            legs = TransferLegs(),
            occurredAtMillis = occurredAtMillis,
            balanceAfterCents = null,
            exactAccountName = null,
            cardTail = null,
            isLive = BalanceFreshness.isLiveCapture(CaptureSource.MANUAL, occurredAtMillis, nowMillis)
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
                createdAtMillis = nowMillis,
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
        reverseDeletedTransactionBalance(existing)
        transactionDao.deleteById(id)
        existing
    }

    suspend fun deleteTransactionsBatch(ids: Set<Long>): List<TransactionEntity> = captureMutex.withLock {
        val deleted = mutableListOf<TransactionEntity>()
        for (id in ids) {
            val existing = transactionDao.getById(id) ?: continue
            userEditsByTxId.remove(id)
            reverseDeletedTransactionBalance(existing)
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

    suspend fun updateAccountBalance(accountId: Long, newBalanceCents: Long) = captureMutex.withLock {
        val now = System.currentTimeMillis()
        accountDao.setBalance(accountId, newBalanceCents, asOfMillis = now, now = now)
    }

    suspend fun addAccount(name: String, platform: PaymentPlatform, balanceCents: Long, isCredit: Boolean) =
        captureMutex.withLock {
            val now = System.currentTimeMillis()
            accountDao.insertIgnore(
                AccountEntity(
                    name = name.trim(),
                    platform = platform.name,
                    balanceCents = balanceCents,
                    isCredit = isCredit,
                    updatedAtMillis = now,
                    balanceAsOfMillis = if (balanceCents != 0L) now else 0L
                )
            )
        }

    suspend fun deleteAccountsBatch(ids: Set<Long>): Int = captureMutex.withLock {
        if (ids.isEmpty()) return@withLock 0
        accountDao.deleteByIds(ids.toList())
    }

    suspend fun zeroAccountBalancesBatch(ids: Set<Long>): Int = captureMutex.withLock {
        if (ids.isEmpty()) return@withLock 0
        val now = System.currentTimeMillis()
        accountDao.zeroBalancesByIds(ids.toList(), asOfMillis = now, now = now)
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
                    // Historical wallet-detail backfill: never add per-row deltas to today's balance;
                    // the authoritative balance is calibrated once below from the newest row on screen.
                    val account = ensureAccountExists(
                        accountHint = tx.accountHint,
                        platform = tx.platform,
                        cardTail = tx.cardTail
                    )
                    val normalizedAccount = account?.name ?: normalizeAccountName(tx.accountHint, tx.platform)
                    val resolvedLegs = canonicalizeTransferLegs(
                        type = tx.type,
                        rawFrom = tx.transferFromAccount,
                        rawTo = tx.transferToAccount,
                        primaryHint = tx.accountHint,
                        canonicalPrimary = normalizedAccount,
                        cardTail = tx.cardTail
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
                            originChannels = tx.originChannel.trim(),
                            transferFromAccount = resolvedLegs.from,
                            transferToAccount = resolvedLegs.to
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
                        val resolvedLegs = if (resolvedType == TransactionType.TRANSFER) {
                            canonicalizeTransferLegs(
                                type = resolvedType,
                                rawFrom = decision.mergedTransferFromAccount.ifBlank { existing.transferFromAccount },
                                rawTo = decision.mergedTransferToAccount.ifBlank { existing.transferToAccount },
                                primaryHint = decision.mergedAccountHint,
                                canonicalPrimary = normalizedMergedAccount,
                                cardTail = decision.mergedCardTail
                            )
                        } else {
                            TransferLegs()
                        }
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
                                originChannels = mergedChannels,
                                transferFromAccount = resolvedLegs.from,
                                transferToAccount = resolvedLegs.to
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

        // Calibrate exact live wallet balance only if the newest visible row is not older than our stored snapshot
        var balanceChanged = false
        val latestBalance = batch.latestBalanceCents
        if (latestBalance != null) {
            val snapshotAtMillis = batch.latestBalanceAtMillis ?: System.currentTimeMillis()
            val normalizedName = normalizeAccountName(batch.accountName, PaymentPlatform.WECHAT)
            val existing = ensureAccountExists(normalizedName, PaymentPlatform.WECHAT, cardTail = null)
            if (existing != null && BalanceFreshness.acceptsSnapshot(snapshotAtMillis, existing.balanceAsOfMillis)) {
                val changed = existing.balanceCents != latestBalance
                accountDao.setBalance(existing.id, latestBalance, asOfMillis = snapshotAtMillis)
                balanceChanged = changed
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
        val now = System.currentTimeMillis()
        for (sync in syncs) {
            val normalizedName = normalizeAccountName(sync.accountName, sync.platform)
            val existing = accountDao.findByName(normalizedName)
            if (existing == null) {
                accountDao.insertIgnore(
                    AccountEntity(
                        name = normalizedName,
                        platform = sync.platform.name,
                        balanceCents = sync.balanceCents,
                        isCredit = false,
                        updatedAtMillis = now,
                        balanceAsOfMillis = now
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
            } else if (BalanceFreshness.acceptsSnapshot(now, existing.balanceAsOfMillis)) {
                val changed = existing.balanceCents != sync.balanceCents
                accountDao.setBalance(existing.id, sync.balanceCents, asOfMillis = now, now = now)
                if (changed) {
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
                // Official bill import is historical reconciliation; never perturb today's live account balances
                val account = ensureAccountExists(
                    accountHint = tx.accountHint,
                    platform = tx.platform,
                    cardTail = tx.cardTail
                )
                val accountName = account?.name ?: normalizeAccountName(tx.accountHint, tx.platform)
                val resolvedLegs = canonicalizeTransferLegs(
                    type = tx.type,
                    rawFrom = tx.transferFromAccount,
                    rawTo = tx.transferToAccount,
                    primaryHint = tx.accountHint,
                    canonicalPrimary = accountName,
                    cardTail = tx.cardTail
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
                        originChannels = tx.originChannel.trim(),
                        transferFromAccount = resolvedLegs.from,
                        transferToAccount = resolvedLegs.to
                    )
                )
            }

            for (merge in report.toMerge) {
                val existingEntity = transactionDao.getById(merge.existingId) ?: continue
                val resolvedPlatform = merge.mergedPlatform ?: existingEntity.txPlatform()
                val resolvedType = merge.mergedType ?: existingEntity.txType()
                val normalizedMergedAccount = normalizeAccountName(merge.mergedAccountHint, resolvedPlatform)
                val resolvedLegs = if (resolvedType == TransactionType.TRANSFER) {
                    canonicalizeTransferLegs(
                        type = resolvedType,
                        rawFrom = merge.mergedTransferFromAccount.ifBlank { existingEntity.transferFromAccount },
                        rawTo = merge.mergedTransferToAccount.ifBlank { existingEntity.transferToAccount },
                        primaryHint = merge.mergedAccountHint,
                        canonicalPrimary = normalizedMergedAccount,
                        cardTail = merge.mergedCardTail
                    )
                } else {
                    TransferLegs()
                }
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
                        originChannels = mergedChannels,
                        transferFromAccount = resolvedLegs.from,
                        transferToAccount = resolvedLegs.to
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

    private suspend fun ensureAccountExists(
        accountHint: String,
        platform: PaymentPlatform,
        cardTail: String?
    ): AccountEntity? {
        val normalizedName = normalizeAccountName(accountHint, platform)
        var account = accountDao.findByName(normalizedName)
            ?: cardTail?.let { accountDao.findByCardTail(it) }
        if (account == null) {
            val isCredit = normalizedName.contains("信用卡") || normalizedName.contains("花呗") || normalizedName.contains("分付")
            accountDao.insertIgnore(
                AccountEntity(
                    name = normalizedName,
                    platform = platform.name,
                    balanceCents = 0L,
                    cardTail = cardTail,
                    isCredit = isCredit,
                    balanceAsOfMillis = 0L
                )
            )
            account = accountDao.findByName(normalizedName)
                ?: cardTail?.let { accountDao.findByCardTail(it) }
        }
        return account
    }

    private suspend fun canonicalizeTransferLegs(
        type: TransactionType,
        rawFrom: String,
        rawTo: String,
        primaryHint: String,
        canonicalPrimary: String,
        cardTail: String?
    ): TransferLegs {
        if (type != TransactionType.TRANSFER) return TransferLegs()
        val from = canonicalizeLegName(rawFrom, primaryHint, canonicalPrimary, cardTail)
        val to = canonicalizeLegName(rawTo, primaryHint, canonicalPrimary, cardTail)
        return if (from.isNotBlank() && from == to) TransferLegs(from = "", to = to) else TransferLegs(from, to)
    }

    private suspend fun canonicalizeLegName(
        rawLeg: String,
        primaryHint: String,
        canonicalPrimary: String,
        cardTail: String?
    ): String {
        val trimmed = rawLeg.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed == primaryHint.trim() || trimmed == canonicalPrimary) return canonicalPrimary
        val platform = inferPlatformFromAccount(trimmed)
        val normalized = normalizeAccountName(trimmed, platform)
        val legTail = cardTail?.takeIf { trimmed.contains(it) || normalized.contains(it) }
        val existing = accountDao.findByName(normalized) ?: legTail?.let { accountDao.findByCardTail(it) }
        return existing?.name ?: normalized
    }

    private suspend fun applyTransactionBalanceEffects(
        type: TransactionType,
        amountCents: Long,
        accountName: String,
        legs: TransferLegs,
        occurredAtMillis: Long,
        balanceAfterCents: Long?,
        exactAccountName: String?,
        cardTail: String?,
        isLive: Boolean
    ) {
        var exactApplied = false
        if (isLive) {
            val deltas = BalanceEffects.deltas(type, amountCents, accountName, legs)
            for ((legAccountName, delta) in deltas) {
                val tailForLeg = cardTail?.takeIf { legAccountName == accountName || legAccountName.contains(it) }
                val account = ensureAccountExists(
                    accountHint = legAccountName,
                    platform = inferPlatformFromAccount(legAccountName),
                    cardTail = tailForLeg
                ) ?: continue
                if (balanceAfterCents != null && exactAccountName != null && legAccountName == exactAccountName) {
                    if (BalanceFreshness.acceptsSnapshot(occurredAtMillis, account.balanceAsOfMillis)) {
                        accountDao.setBalance(account.id, balanceAfterCents, asOfMillis = occurredAtMillis)
                    }
                    exactApplied = true
                } else if (delta != 0L && BalanceFreshness.legApplies(occurredAtMillis, account.balanceAsOfMillis)) {
                    accountDao.adjustBalance(account.id, delta)
                }
            }
        }
        if (!exactApplied && balanceAfterCents != null && exactAccountName != null) {
            syncExactBalanceIfAccountMatches(
                accountName = exactAccountName,
                cardTail = cardTail,
                platform = inferPlatformFromAccount(exactAccountName),
                exactBalanceCents = balanceAfterCents,
                snapshotAtMillis = occurredAtMillis
            )
        }
    }

    private fun isExistingLiveRecord(existing: TransactionEntity): Boolean {
        val sources = existing.sourceSet()
        if (sources.isEmpty()) return true
        if (sources == setOf(CaptureSource.BILL_IMPORT)) return false
        return sources.any { source ->
            BalanceFreshness.isLiveCapture(source, existing.occurredAtMillis, existing.createdAtMillis)
        }
    }

    private suspend fun reverseDeletedTransactionBalance(existing: TransactionEntity) {
        if (!isExistingLiveRecord(existing)) return
        val deltas = BalanceEffects.deltas(
            type = existing.txType(),
            amountCents = existing.amountCents,
            accountName = existing.accountName,
            legs = TransferLegs(existing.transferFromAccount, existing.transferToAccount)
        )
        for ((accName, appliedDelta) in deltas) {
            if (appliedDelta == 0L) continue
            // If this account's balance came from an exact bank snapshot on this row, reversing by delta is unsafe
            if (existing.balanceAfterCents != null && accName == existing.accountName) continue
            val account = accountDao.findByName(accName) ?: continue
            if (BalanceFreshness.legApplies(existing.occurredAtMillis, account.balanceAsOfMillis)) {
                accountDao.adjustBalance(account.id, -appliedDelta)
            }
        }
    }

    private suspend fun syncExactBalanceIfAccountMatches(
        accountName: String,
        cardTail: String?,
        platform: PaymentPlatform,
        exactBalanceCents: Long,
        snapshotAtMillis: Long
    ): String? {
        val account = ensureAccountExists(
            accountHint = accountName,
            platform = platform,
            cardTail = cardTail
        ) ?: return null
        if (BalanceFreshness.acceptsSnapshot(snapshotAtMillis, account.balanceAsOfMillis)) {
            accountDao.setBalance(account.id, exactBalanceCents, asOfMillis = snapshotAtMillis)
        }
        return account.name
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
