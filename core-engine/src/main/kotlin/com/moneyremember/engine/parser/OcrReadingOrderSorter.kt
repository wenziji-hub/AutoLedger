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
}
