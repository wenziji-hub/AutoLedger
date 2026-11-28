package com.moneyremember.autoledger.overlay

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.moneyremember.autoledger.AutoLedgerApp
import com.moneyremember.autoledger.MainActivity
import com.moneyremember.autoledger.data.db.TransactionEntity
import com.moneyremember.autoledger.data.repository.LedgerRepository
import com.moneyremember.engine.model.MoneyFormat
import com.moneyremember.engine.model.TransactionType
import com.moneyremember.engine.overlay.OverlayDisplaySnapshot
import com.moneyremember.engine.overlay.OverlayUpdateReducer
import com.moneyremember.engine.overlay.OverlayUserEdits
import com.moneyremember.engine.rules.AutoCategorizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dynamic-Island inspired Obsidian Ink floating confirmation capsule.
 * Persisted immediately before showing; auto-dismisses after [timeoutSeconds] while preserving the record.
 */
class FloatingConfirmOverlay(
    private val context: Context,
    private val repository: LedgerRepository
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Strict FIFO serialization for overlay DB actions so rapid taps / persist-backs / confirm / undo never race
    private val dbActions = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    init {
        scope.launch {
            for (action in dbActions) {
                runCatching { action() }
            }
        }
    }

    private fun enqueueDbAction(action: suspend () -> Unit) {
        dbActions.trySend(action)
    }

    private var currentView: View? = null
    private var currentHolder: OverlayViewHolder? = null
    private var currentTx: TransactionEntity? = null
    private var countdownRunnable: Runnable? = null
    private var remainingMs: Long = 5000L
    private var totalMs: Long = 5000L

    @Volatile
    private var activeVisible: Boolean = false
    private val pendingShowCount = AtomicInteger(0)

    val isShowing: Boolean
        get() = activeVisible || pendingShowCount.get() > 0

    fun show(entity: TransactionEntity, timeoutSeconds: Int) {
        if (!Settings.canDrawOverlays(context)) {
            postFallbackNotification(entity)
            return
        }

        // Flip isShowing synchronously on caller thread (e.g. Dispatchers.IO) before mainHandler runs
        // so surgical Kinda OCR can never race and screenshot our own floating confirmation card.
        pendingShowCount.incrementAndGet()
        val posted = mainHandler.post {
            try {
                dismissInternal(keepVisibleFlag = true)
                currentTx = entity
                totalMs = (timeoutSeconds.coerceIn(3, 15)) * 1000L
                remainingMs = totalMs

                val holder = buildOverlayView(entity)
                val card = holder.rootView
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = dp(40)
                }

                try {
                    card.alpha = 0f
                    card.translationY = -dp(20).toFloat()
                    windowManager.addView(card, params)
                    currentView = card
                    currentHolder = holder
                    activeVisible = true
                    card.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(220L)
                        .start()
                    startCountdown(holder.progressBar)
                } catch (_: Exception) {
                    currentView = null
                    currentHolder = null
                    currentTx = null
                    activeVisible = false
                    postFallbackNotification(entity)
                }
            } finally {
                pendingShowCount.decrementAndGet()
            }
        }
        if (!posted) {
            pendingShowCount.decrementAndGet()
        }
    }

    /**
     * Updates the currently visible overlay IN-PLACE when a trailing multi-platform notification
     * enriches the same transaction record. Never removes/re-adds the overlay window, never replays
     * the top slide-in animation, never resets user interaction state, and preserves any field
     * the user already edited on the overlay.
     *
     * If the capture was surfaced as a fallback notification instead (overlay permission denied or
     * addView failed), that notification is refreshed in place so it mirrors the merged record too.
     */
    fun updateIfShowing(updated: TransactionEntity) {
        refreshFallbackNotificationIfActive(updated)
        mainHandler.post {
            val holder = currentHolder ?: return@post
            if (currentView == null || holder.tx.id != updated.id) return@post

            val plan = OverlayUpdateReducer.computeInPlaceUpdate(
                current = holder.tx.toOverlaySnapshot(),
                incoming = updated.toOverlaySnapshot(),
                userEdits = holder.userEdits
            ) ?: return@post

            val resolved = plan.resolved
            val mergedEntity = updated.copy(
                type = resolved.type.name,
                accountName = resolved.accountName,
                category = resolved.category
            )
            holder.tx = mergedEntity
            currentTx = mergedEntity

            if (plan.updateBadge) {
                holder.badgeView.text = formatBadgeText(mergedEntity)
            }
            if (plan.updateMerchant) {
                holder.merchantView.text = mergedEntity.merchant
            }
            if (plan.updateAccount) {
                holder.accountView.text = "${mergedEntity.accountName}  ›  切换账户"
            }
            if (plan.updateTypeAndAmount) {
                holder.refreshTypeAndAmountStyle()
            }
            if (plan.rebuildCategoryChips) {
                holder.rebuildCategoryChips()
            } else if (plan.updateCategorySelection) {
                holder.updateCategorySelectionInPlace()
            }

            // If a concurrent background merge overwrote a field the user already edited on this overlay,
            // re-apply the user's explicit selection in FIFO order so SQLite stays consistent with the overlay UI.
            if (plan.persistUserTypeBack) {
                enqueueDbAction { repository.updateTypeQuick(mergedEntity.id, resolved.type) }
            }
            if (plan.persistUserAccountBack) {
                enqueueDbAction { repository.updateAccountQuick(mergedEntity.id, resolved.accountName) }
            }
            if (plan.persistUserCategoryBack) {
                enqueueDbAction { repository.updateCategoryQuick(mergedEntity.id, resolved.category) }
            }
        }
    }

    fun dismiss() {
        mainHandler.post { dismissInternal() }
    }

    private fun dismissInternal(keepVisibleFlag: Boolean = false) {
        countdownRunnable?.let { mainHandler.removeCallbacks(it) }
        countdownRunnable = null
        currentView?.let { view ->
            runCatching { view.animate().cancel() }
            runCatching { windowManager.removeViewImmediate(view) }
        }
        currentView = null
        currentHolder = null
        currentTx = null
        if (!keepVisibleFlag) {
            activeVisible = false
        }
    }

    private fun startCountdown(progressBar: ProgressBar) {
        countdownRunnable?.let { mainHandler.removeCallbacks(it) }
        val stepMs = 50L
        val runnable = object : Runnable {
            override fun run() {
                remainingMs -= stepMs
                val pct = ((remainingMs.toFloat() / totalMs.toFloat()) * 1000f).toInt().coerceIn(0, 1000)
                progressBar.progress = pct
                if (remainingMs <= 0L) {
                    dismissInternal()
                } else {
                    mainHandler.postDelayed(this, stepMs)
                }
            }
        }
        countdownRunnable = runnable
        mainHandler.postDelayed(runnable, stepMs)
    }

    private fun resetCountdownOnInteraction() {
        remainingMs = maxOf(totalMs, 6000L)
        totalMs = remainingMs
    }

    private fun formatBadgeText(entity: TransactionEntity): String {
        val sourceLabels = entity.sourceSet().joinToString(" · ") { it.label }.ifBlank { "自动识别" }
        return "${entity.txPlatform().label} · $sourceLabels"
    }

    private fun TransactionEntity.toOverlaySnapshot(): OverlayDisplaySnapshot = OverlayDisplaySnapshot(
        id = id,
        amountCents = amountCents,
        type = txType(),
        platform = txPlatform(),
        sources = sourceSet(),
        merchant = merchant,
        accountName = accountName,
        category = category
    )

    private inner class OverlayViewHolder(
        val rootView: View,
        val badgeView: TextView,
        val typePill: TextView,
        val merchantView: TextView,
        val accountView: TextView,
        val amountView: TextView,
        val chipContainer: LinearLayout,
        val progressBar: ProgressBar,
        var tx: TransactionEntity,
        var userEdits: OverlayUserEdits = OverlayUserEdits()
    ) {
        fun refreshTypeAndAmountStyle() {
            val currentType = tx.txType()
            val (prefix, amountHex, pillTextHex, pillBgHex) = when (currentType) {
                TransactionType.EXPENSE -> Quad("-", "#162422", "#C94646", "#FDEFEF")
                TransactionType.INCOME -> Quad("+", "#059669", "#059669", "#E5F6EF")
                TransactionType.REFUND -> Quad("+", "#2E78A6", "#2E78A6", "#EBF4FA")
                TransactionType.TRANSFER -> Quad("", "#4A6FA5", "#4A6FA5", "#EDF2FA")
            }
            amountView.text = "$prefix${MoneyFormat.formatYuan(tx.amountCents)}"
            amountView.setTextColor(Color.parseColor(amountHex))
            typePill.text = "${currentType.label} ▾"
            typePill.setTextColor(Color.parseColor(pillTextHex))
            typePill.background = pillDrawable(pillBgHex, dp(12))
        }

        private val chipViews = mutableListOf<Pair<String, TextView>>()

        fun updateCategorySelectionInPlace() {
            val selectedCategory = tx.category
            for ((cat, chip) in chipViews) {
                val isSelected = cat == selectedCategory
                chip.setTextColor(Color.parseColor(if (isSelected) "#FFFFFF" else "#485956"))
                chip.setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                chip.background = pillDrawable(if (isSelected) "#0D9488" else "#EDF2F1", dp(16))
            }
        }

        fun rebuildCategoryChips() {
            chipContainer.removeAllViews()
            chipViews.clear()
            val selectedCategory = tx.category
            val currentType = tx.txType()
            val categories = when (currentType) {
                TransactionType.INCOME -> AutoCategorizer.DEFAULT_INCOME_CATEGORIES
                TransactionType.TRANSFER -> AutoCategorizer.DEFAULT_TRANSFER_CATEGORIES
                TransactionType.REFUND -> listOf("退款返现", "餐饮美食", "购物消费", "交通出行")
                TransactionType.EXPENSE -> AutoCategorizer.DEFAULT_EXPENSE_CATEGORIES
            }
            categories.forEach { cat ->
                val isSelected = cat == selectedCategory
                val chip = TextView(context).apply {
                    text = cat
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(Color.parseColor(if (isSelected) "#FFFFFF" else "#485956"))
                    setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                    background = pillDrawable(if (isSelected) "#0D9488" else "#EDF2F1", dp(16))
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(6) }
                    setOnClickListener {
                        resetCountdownOnInteraction()
                        userEdits = userEdits.copy(editedCategory = true)
                        tx = tx.copy(category = cat)
                        currentTx = tx
                        updateCategorySelectionInPlace()
                        enqueueDbAction { repository.updateCategoryQuick(tx.id, cat) }
                    }
                }
                chipViews.add(cat to chip)
                chipContainer.addView(chip)
            }
        }
    }

    private fun buildOverlayView(initialEntity: TransactionEntity): OverlayViewHolder {
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }

        val cardBg = GradientDrawable().apply {
            setColor(Color.parseColor("#FAFFFFFF"))
            cornerRadius = dp(22).toFloat()
            setStroke(dp(1), Color.parseColor("#DCE6E4"))
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            elevation = dp(10).toFloat()
            setPadding(dp(18), dp(14), dp(18), dp(12))
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    resetCountdownOnInteraction()
                }
                false
            }
        }

        // Row 1: Source dot + Platform/Source label + Type toggle capsule
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val liveDot = View(context).apply {
            background = pillDrawable("#0D9488", dp(4))
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(7) }
        }

        val badgeView = TextView(context).apply {
            text = formatBadgeText(initialEntity)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#0F766E"))
            background = pillDrawable("#E6F6F4", dp(10))
            setPadding(dp(8), dp(3), dp(8), dp(3))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val spacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        val typePill = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }

        headerRow.addView(liveDot)
        headerRow.addView(badgeView)
        headerRow.addView(spacer)
        headerRow.addView(typePill)
        card.addView(headerRow)

        // Row 2: Merchant & Account + Large Tabular Amount
        val mainRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }

        val leftCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val merchantView = TextView(context).apply {
            text = initialEntity.merchant
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#162422"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val accountView = TextView(context).apply {
            text = "${initialEntity.accountName}  ›  切换账户"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#5D6E6B"))
            setPadding(0, dp(3), 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        leftCol.addView(merchantView)
        leftCol.addView(accountView)

        val amountView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setTypeface(null, Typeface.BOLD)
        }

        mainRow.addView(leftCol)
        mainRow.addView(amountView)
        card.addView(mainRow)

        // Row 3: Horizontal Category Chips
        val chipScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val chipContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(10))
        }
        chipScroll.addView(chipContainer)
        card.addView(chipScroll)

        // Row 4: Actions
        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(10))
        }

        val undoBtn = TextView(context).apply {
            text = "撤销误记"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#C94646"))
            background = pillDrawable("#FDEFEF", dp(12))
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }

        val hintText = TextView(context).apply {
            text = "已自动入账 · 无需操作"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#8C9D9A"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val okBtn = TextView(context).apply {
            text = "完成"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFFFFF"))
            background = pillDrawable("#0D9488", dp(12))
            setPadding(dp(16), dp(6), dp(16), dp(6))
        }

        actionRow.addView(undoBtn)
        actionRow.addView(hintText)
        actionRow.addView(okBtn)
        card.addView(actionRow)

        // Row 5: Sleek Emerald-Teal Countdown Bar
        val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            tag = "countdown_bar"
            max = 1000
            progress = 1000
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(2))
            progressDrawable.setTint(Color.parseColor("#0D9488"))
        }
        card.addView(progressBar)
        outer.addView(card)

        val holder = OverlayViewHolder(
            rootView = outer,
            badgeView = badgeView,
            typePill = typePill,
            merchantView = merchantView,
            accountView = accountView,
            amountView = amountView,
            chipContainer = chipContainer,
            progressBar = progressBar,
            tx = initialEntity
        )
        holder.refreshTypeAndAmountStyle()
        holder.rebuildCategoryChips()

        // Interactive toggles bound to holder.tx
        val cycleOrder = listOf(TransactionType.EXPENSE, TransactionType.INCOME, TransactionType.TRANSFER)
        typePill.setOnClickListener {
            resetCountdownOnInteraction()
            holder.userEdits = holder.userEdits.copy(editedType = true)
            val nextIdx = (cycleOrder.indexOf(holder.tx.txType()) + 1) % cycleOrder.size
            val nextType = cycleOrder[nextIdx]
            holder.tx = holder.tx.copy(type = nextType.name)
            currentTx = holder.tx
            holder.refreshTypeAndAmountStyle()
            holder.rebuildCategoryChips()
            enqueueDbAction { repository.updateTypeQuick(holder.tx.id, nextType) }
        }

        val quickAccounts = listOf("微信零钱", "支付宝余额", "支付宝花呗", "余额宝", "银行储蓄卡", "信用卡")
        accountView.setOnClickListener {
            resetCountdownOnInteraction()
            holder.userEdits = holder.userEdits.copy(editedAccount = true)
            val nextIdx = (quickAccounts.indexOf(holder.tx.accountName) + 1) % quickAccounts.size
            val nextAccount = quickAccounts[nextIdx]
            holder.tx = holder.tx.copy(accountName = nextAccount)
            currentTx = holder.tx
            accountView.text = "$nextAccount  ›  切换账户"
            enqueueDbAction { repository.updateAccountQuick(holder.tx.id, nextAccount) }
        }

        undoBtn.setOnClickListener {
            val idToDelete = holder.tx.id
            dismissInternal()
            enqueueDbAction {
                val deleted = repository.deleteTransaction(idToDelete)
                if (deleted != null) {
                    AutoLedgerApp.instance.captureCoordinator.onLiveCaptureUndone(deleted)
                }
            }
        }

        okBtn.setOnClickListener {
            val idToConfirm = holder.tx.id
            dismissInternal()
            // Only flip confirmedByUser=1 so background enrichments (originChannels, cardTail,
            // tradeNo, balanceAfterCents) merged while the overlay was showing are NEVER overwritten!
            enqueueDbAction { repository.markConfirmed(idToConfirm) }
        }

        return holder
    }

    /**
     * Fallback-mode counterpart of the in-place overlay merge. Re-posts the capture notification under the
     * same id only while it is still active, so a notification the user already opened or swiped away is
     * never resurrected, and an id slot reused by another transaction (ids wrap every 500) is never overwritten.
     */
    private fun refreshFallbackNotificationIfActive(updated: TransactionEntity) {
        val notificationId = fallbackNotificationId(updated.id)
        val active = runCatching {
            context.getSystemService(NotificationManager::class.java)
                ?.activeNotifications
                ?.firstOrNull { sbn ->
                    sbn.id == notificationId &&
                        sbn.tag == null &&
                        sbn.notification.extras.getLong(EXTRA_FALLBACK_TX_ID, NO_TX_ID) == updated.id
                }
        }.getOrNull() ?: return
        // Keep the original timestamp so the refreshed entry neither jumps in the shade nor looks like a new capture
        postFallbackNotification(updated, postedAtMillis = active.notification.`when`)
    }

    private fun postFallbackNotification(
        entity: TransactionEntity,
        postedAtMillis: Long = System.currentTimeMillis()
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            entity.id.toInt(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val sign = when (entity.txType()) {
            TransactionType.EXPENSE -> "-"
            TransactionType.INCOME, TransactionType.REFUND -> "+"
            TransactionType.TRANSFER -> ""
        }

        val notif = NotificationCompat.Builder(context, AutoLedgerApp.CHANNEL_CAPTURE_ALERT)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("已自动记账：${entity.category} $sign${MoneyFormat.formatYuan(entity.amountCents)}")
            .setContentText("${entity.merchant} · ${entity.accountName}")
            // Same "platform · sources" badge as the overlay, so trailing multi-platform merges stay visible here
            .setSubText(formatBadgeText(entity))
            .setWhen(postedAtMillis)
            // In-place refreshes after a merge must not buzz/ring a second time for the same transaction
            .setOnlyAlertOnce(true)
            .addExtras(Bundle().apply { putLong(EXTRA_FALLBACK_TX_ID, entity.id) })
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        NotificationManagerCompat.from(context).notify(fallbackNotificationId(entity.id), notif)
    }

    private fun pillDrawable(colorHex: String, radiusPx: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = radiusPx.toFloat()
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
    }

    private companion object {
        /** Marks which transaction a fallback notification belongs to (notification ids wrap every 500 transactions). */
        const val EXTRA_FALLBACK_TX_ID = "com.moneyremember.autoledger.extra.FALLBACK_TX_ID"
        const val NO_TX_ID = -1L

        fun fallbackNotificationId(txId: Long): Int = 2000 + (txId % 500).toInt()
    }

    private data class Quad(val a: String, val b: String, val c: String, val d: String)
}
