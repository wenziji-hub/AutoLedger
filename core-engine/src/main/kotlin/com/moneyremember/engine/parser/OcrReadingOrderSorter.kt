package com.moneyremember.engine.parser

import kotlin.math.abs

data class OcrTextBox(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val height: Int get() = (bottom - top).coerceAtLeast(1)
    val centerY: Int get() = (top + bottom) / 2
}

data class PositionedOcrLine(
    val text: String,
    val yRatio: Float
)

/**
 * Pure-Kotlin reading-order sorter for ML Kit OCR lines.
 *
 * Unlike fixed-pixel bucketing (`top / 28`), which splits two text items on the same horizontal row
 * whenever they straddle a bucket boundary (causing right-column amounts like "-12.50" to sort BEFORE
 * left-column titles like "扫二维码付款-给美宜佳"), this clusters boxes by vertical center proximity
 * relative to line height, then sorts clusters top-to-bottom and items within each row left-to-right.
 */
object OcrReadingOrderSorter {

    fun sortBoxes(boxes: List<OcrTextBox>): List<OcrTextBox> {
        val valid = boxes
            .map { it.copy(text = it.text.trim()) }
            .filter { it.text.isNotEmpty() }
        if (valid.size <= 1) return valid

        val byCenterY = valid.sortedWith(compareBy<OcrTextBox> { it.centerY }.thenBy { it.left })
        val rows = ArrayList<MutableList<OcrTextBox>>()
        val rowCenterSum = ArrayList<Long>()
        val rowHeightSum = ArrayList<Long>()

        for (box in byCenterY) {
            var matchedRowIdx = -1
            var bestDist = Int.MAX_VALUE
            for (r in rows.indices) {
                val count = rows[r].size
                val avgCenterY = (rowCenterSum[r] / count).toInt()
                val avgHeight = (rowHeightSum[r] / count).toInt().coerceAtLeast(1)
                val tolerance = maxOf(18, (minOf(box.height, avgHeight) * 0.65f).toInt())
                val dist = abs(box.centerY - avgCenterY)
                if (dist <= tolerance && dist < bestDist) {
                    bestDist = dist
                    matchedRowIdx = r
                }
            }
            if (matchedRowIdx >= 0) {
                rows[matchedRowIdx].add(box)
                rowCenterSum[matchedRowIdx] += box.centerY.toLong()
                rowHeightSum[matchedRowIdx] += box.height.toLong()
            } else {
                rows.add(mutableListOf(box))
                rowCenterSum.add(box.centerY.toLong())
                rowHeightSum.add(box.height.toLong())
            }
        }

        val sortedRowIndices = rows.indices.sortedBy { r -> rowCenterSum[r].toDouble() / rows[r].size }
        val result = ArrayList<OcrTextBox>(valid.size)
        for (r in sortedRowIndices) {
            val row = rows[r]
            row.sortBy { it.left }
            result.addAll(row)
        }
        return result
    }

    fun sortToLines(boxes: List<OcrTextBox>): List<String> = sortBoxes(boxes).map { it.text }

    fun sortToPositionedLines(boxes: List<OcrTextBox>, imageHeight: Int): List<PositionedOcrLine> {
        val h = imageHeight.coerceAtLeast(1).toFloat()
        return sortBoxes(boxes).map { box ->
            PositionedOcrLine(
                text = box.text,
                yRatio = (box.centerY.toFloat() / h).coerceIn(0f, 1f)
            )
        }
    }

    /**
     * Removes bottom-half promotional/ad banners (`支付有礼`, `立减金`, `满减券`, `摇一摇免单`, `推荐商户`)
     * from WeChat Kinda payment-success screenshots (`UIPageFragmentActivity` / `WalletOrderInfo*` / `RemittanceBusiResultUI`),
     * while preserving full-screen lines for:
     *  - pre-payment password/fingerprint sheets (so blocker detection NEVER misses bottom sheets),
     *  - `RemittanceDetailUI` / `零钱明细` / `我的零钱` (where timestamps & details sit lower down).
     */
    fun filterTopPaymentZone(
        lines: List<PositionedOcrLine>,
        activityClass: String
    ): List<String> {
        if (lines.isEmpty()) return emptyList()
        val allTexts = lines.map { it.text }

        // Always keep full lines if this is a pre-payment sheet, wallet balance, wallet detail, or transfer detail
        val clsSimple = activityClass.substringAfterLast('.').lowercase()
        if (clsSimple.contains("remittancedetail") ||
            AccessibilityScreenParser.isPrePaymentBlockerScreen(allTexts) ||
            allTexts.any { it.contains("零钱明细") || it.contains("零钱通明细") || it == "我的零钱" || it.contains("退还时间") || it.contains("转账时间") }
        ) {
            return allTexts
        }

        val isPaymentResultCard = allTexts.any { raw ->
            val n = AccessibilityScreenParser.normalizeOcrTextNoise(raw)
            n.contains("支付成功") || n.contains("付款成功") || n.contains("转账成功") ||
                (n.startsWith("待") && (n.contains("收款") || n.contains("收钱")))
        }
        if (!isPaymentResultCard) return allTexts

        // Keep top payment result card (yRatio <= 0.60) + explicit structured key rows even if slightly lower
        val structuredKeys = listOf("支付方式", "付款方式", "收款方", "商户全称", "商户名称", "商品", "实付", "支付时间", "交易单号")
        val filtered = ArrayList<String>(lines.size)
        for (i in lines.indices) {
            val line = lines[i]
            val prevText = lines.getOrNull(i - 1)?.text.orEmpty()
            val isStructured = structuredKeys.any { line.text.contains(it) || prevText.contains(it) }
            if (line.yRatio <= 0.60f || isStructured || line.text == "完成") {
                filtered.add(line.text)
            }
        }
        return if (filtered.size >= 2) filtered else allTexts
    }
}
