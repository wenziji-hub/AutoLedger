package com.moneyremember.engine.overlay

import com.moneyremember.engine.model.CaptureSource
import com.moneyremember.engine.model.PaymentPlatform
import com.moneyremember.engine.model.TransactionType

data class OverlayDisplaySnapshot(
    val id: Long,
    val amountCents: Long,
    val type: TransactionType,
    val platform: PaymentPlatform,
    val sources: Set<CaptureSource>,
    val merchant: String,
    val accountName: String,
    val category: String
)

data class OverlayUserEdits(
    val editedType: Boolean = false,
    val editedAccount: Boolean = false,
    val editedCategory: Boolean = false
)

data class OverlayInPlaceUpdatePlan(
    val resolved: OverlayDisplaySnapshot,
    val updateBadge: Boolean,
    val updateMerchant: Boolean,
    val updateAccount: Boolean,
    val updateTypeAndAmount: Boolean,
    val updateCategorySelection: Boolean,
    val rebuildCategoryChips: Boolean,
    val persistUserTypeBack: Boolean,
    val persistUserAccountBack: Boolean,
    val persistUserCategoryBack: Boolean
) {
    val hasAnyVisualChange: Boolean
        get() = updateBadge ||
            updateMerchant ||
            updateAccount ||
            updateTypeAndAmount ||
            updateCategorySelection ||
            rebuildCategoryChips
}

/**
 * Pure state-merge reducer for in-place updates on the floating confirmation overlay.
 *
 * When a trailing multi-platform notification merges into the currently displayed transaction,
 * computes the exact minimal view updates to apply in-place (without destroying/re-adding the
 * overlay window or replaying animations) while preserving every field the user already edited.
 */
object OverlayUpdateReducer {

    fun computeInPlaceUpdate(
        current: OverlayDisplaySnapshot,
        incoming: OverlayDisplaySnapshot,
        userEdits: OverlayUserEdits
    ): OverlayInPlaceUpdatePlan? {
        if (current.id != incoming.id) return null

        val effectiveType = if (userEdits.editedType) current.type else incoming.type
        val effectiveAccount = if (userEdits.editedAccount) current.accountName else incoming.accountName
        val effectiveCategory = if (userEdits.editedCategory) current.category else incoming.category

        val resolved = incoming.copy(
            type = effectiveType,
            accountName = effectiveAccount,
            category = effectiveCategory
        )

        val typeChanged = current.type != resolved.type
        val categoryChanged = current.category != resolved.category

        return OverlayInPlaceUpdatePlan(
            resolved = resolved,
            updateBadge = current.platform != resolved.platform || current.sources != resolved.sources,
            updateMerchant = current.merchant != resolved.merchant,
            updateAccount = current.accountName != resolved.accountName,
            updateTypeAndAmount = typeChanged || current.amountCents != resolved.amountCents,
            updateCategorySelection = !typeChanged && categoryChanged,
            rebuildCategoryChips = typeChanged,
            persistUserTypeBack = userEdits.editedType && incoming.type != effectiveType,
            persistUserAccountBack = userEdits.editedAccount && incoming.accountName != effectiveAccount,
            persistUserCategoryBack = userEdits.editedCategory && incoming.category != effectiveCategory
        )
    }
}
