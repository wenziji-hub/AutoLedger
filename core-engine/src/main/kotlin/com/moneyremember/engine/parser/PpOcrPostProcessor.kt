package com.moneyremember.engine.parser

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class DetResizeSpec(
    val detWidth: Int,
    val detHeight: Int,
    val scaleX: Float,
    val scaleY: Float
)

data class DetectedTextRegion(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val score: Float
)

data class CtcDecodeResult(
    val text: String,
    val confidence: Float
)

/**
 * Pure-Kotlin PaddleOCR PP-OCRv4 pre-processing, DBNet text-box extraction, and CTC greedy decoder.
 *
 * Designed specifically for crisp horizontal mobile UI screenshots (WeChat Kinda payment/transfer screens):
 * - Zero OpenCV native dependency (~15 MB saved)
 * - Primitive IntArray/BooleanArray BFS connected-component extraction (zero boxed Pair allocations)
 * - Exact PaddleOCR v4 BGR channel ordering, DBNet unclip expansion, and CTC space-char mapping
 */
object PpOcrPostProcessor {

    const val DET_LIMIT_SIDE_LEN = 960
    const val REC_TARGET_HEIGHT = 48
    const val REC_MIN_WIDTH = 16
    const val REC_MAX_WIDTH = 960

    private const val DET_MEAN_0 = 0.485f
    private const val DET_MEAN_1 = 0.456f
    private const val DET_MEAN_2 = 0.406f
    private const val DET_STD_0 = 0.229f
    private const val DET_STD_1 = 0.224f
    private const val DET_STD_2 = 0.225f

    /**
     * Parses `ppocr_keys_v1.txt` or the ONNX `character` metadata string into the exact 6623-entry dictionary.
     * Trailing empty lines are removed while preserving internal lines and exact indices.
     */
    fun parseCharacterDictionary(rawContent: String): List<String> {
        val rawLines = rawContent.split("\r\n", "\n", "\r")
        var end = rawLines.size
        while (end > 0 && rawLines[end - 1].isEmpty()) {
            end--
        }
        return rawLines.subList(0, end)
    }

    /**
     * Computes DBNet detection input dimensions rounded to multiples of 32 (`>= 32`),
     * capping the longest side at [limitSideLen] without upscaling small images.
     */
    fun computeDetResizeSpec(
        origWidth: Int,
        origHeight: Int,
        limitSideLen: Int = DET_LIMIT_SIDE_LEN
    ): DetResizeSpec {
        require(origWidth > 0 && origHeight > 0) { "Invalid image dimensions: ${origWidth}x$origHeight" }
        val maxSide = max(origWidth, origHeight)
        val ratio = if (maxSide > limitSideLen) limitSideLen.toFloat() / maxSide.toFloat() else 1f
        val detW = max(32, ((origWidth * ratio) / 32f).roundToInt() * 32)
        val detH = max(32, ((origHeight * ratio) / 32f).roundToInt() * 32)
        return DetResizeSpec(
            detWidth = detW,
            detHeight = detH,
            scaleX = origWidth.toFloat() / detW.toFloat(),
            scaleY = origHeight.toFloat() / detH.toFloat()
        )
    }

    /**
     * Computes PP-OCRv4 recognition input width for fixed height `48`, preserving aspect ratio.
     */
    fun computeRecWidth(
        cropWidth: Int,
        cropHeight: Int,
        targetHeight: Int = REC_TARGET_HEIGHT,
        minWidth: Int = REC_MIN_WIDTH,
        maxWidth: Int = REC_MAX_WIDTH
    ): Int {
        if (cropWidth <= 0 || cropHeight <= 0) return minWidth
        val ratio = cropWidth.toDouble() / cropHeight.toDouble()
        return ceil(targetHeight * ratio).toInt().coerceIn(minWidth, maxWidth)
    }

    /**
     * Converts Android `ARGB_8888` pixels into a BGR NCHW `[1, 3, height, width]` float tensor
     * normalized with PaddleOCR DBNet mean/std (`[0.485, 0.456, 0.406] / [0.229, 0.224, 0.225]`).
     */
    fun normalizeDetPixelsToBgrChw(
        argbPixels: IntArray,
        width: Int,
        height: Int
    ): FloatArray {
        val planeSize = width * height
        require(argbPixels.size >= planeSize) { "Pixel buffer too small: ${argbPixels.size} < $planeSize" }
        val out = FloatArray(3 * planeSize)
        val gOffset = planeSize
        val rOffset = planeSize * 2
        val inv255 = 1f / 255f
        for (i in 0 until planeSize) {
            val px = argbPixels[i]
            val b = (px and 0xFF) * inv255
            val g = ((px ushr 8) and 0xFF) * inv255
            val r = ((px ushr 16) and 0xFF) * inv255
            out[i] = (b - DET_MEAN_0) / DET_STD_0
            out[gOffset + i] = (g - DET_MEAN_1) / DET_STD_1
            out[rOffset + i] = (r - DET_MEAN_2) / DET_STD_2
        }
        return out
    }

    /**
     * Converts Android `ARGB_8888` crop pixels into a BGR NCHW `[1, 3, height, width]` float tensor
     * normalized with PaddleOCR Rec scaling (`pixel / 127.5f - 1.0f`).
     */
    fun normalizeRecPixelsToBgrChw(
        argbPixels: IntArray,
        width: Int,
        height: Int
    ): FloatArray {
        val planeSize = width * height
        require(argbPixels.size >= planeSize) { "Pixel buffer too small: ${argbPixels.size} < $planeSize" }
        val out = FloatArray(3 * planeSize)
        val gOffset = planeSize
        val rOffset = planeSize * 2
        val inv1275 = 1f / 127.5f
        for (i in 0 until planeSize) {
            val px = argbPixels[i]
            val b = (px and 0xFF) * inv1275 - 1f
            val g = ((px ushr 8) and 0xFF) * inv1275 - 1f
            val r = ((px ushr 16) and 0xFF) * inv1275 - 1f
            out[i] = b
            out[gOffset + i] = g
            out[rOffset + i] = r
        }
        return out
    }

    /**
     * Extracts horizontal text bounding boxes from a DBNet probability map `[detHeight * detWidth]`
     * using iterative 4-connected BFS and exact DBNet unclip expansion `expand = Area * unclipRatio / Perimeter`.
     */
    fun extractBoxesFromDbMap(
        probMap: FloatArray,
        detWidth: Int,
        detHeight: Int,
        origWidth: Int,
        origHeight: Int,
        pixelThreshold: Float = 0.30f,
        boxScoreThreshold: Float = 0.50f,
        unclipRatio: Float = 1.6f,
        maxBoxes: Int = 48
    ): List<DetectedTextRegion> {
        val total = detWidth * detHeight
        if (detWidth <= 0 || detHeight <= 0 || probMap.size < total) return emptyList()

        val visited = BooleanArray(total)
        val stack = IntArray(min(total, 16_384))
        val regions = ArrayList<DetectedTextRegion>(24)
        val scaleX = origWidth.toFloat() / detWidth.toFloat()
        val scaleY = origHeight.toFloat() / detHeight.toFloat()

        for (startIdx in 0 until total) {
            if (visited[startIdx] || probMap[startIdx] <= pixelThreshold) continue

            var stackTop = 0
            var dynStack = stack
            dynStack[stackTop++] = startIdx
            visited[startIdx] = true

            var minX = startIdx % detWidth
            var maxX = minX
            var minY = startIdx / detWidth
            var maxY = minY

            while (stackTop > 0) {
                val cur = dynStack[--stackTop]
                val cx = cur % detWidth
                val cy = cur / detWidth
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy

                // Push up to 4 neighbors
                if (stackTop + 4 >= dynStack.size) {
                    dynStack = dynStack.copyOf(min(total, dynStack.size * 2))
                }
                if (cx > 0) {
                    val leftIdx = cur - 1
                    if (!visited[leftIdx] && probMap[leftIdx] > pixelThreshold) {
                        visited[leftIdx] = true
                        dynStack[stackTop++] = leftIdx
                    }
                }
                if (cx + 1 < detWidth) {
                    val rightIdx = cur + 1
                    if (!visited[rightIdx] && probMap[rightIdx] > pixelThreshold) {
                        visited[rightIdx] = true
                        dynStack[stackTop++] = rightIdx
                    }
                }
                if (cy > 0) {
                    val upIdx = cur - detWidth
                    if (!visited[upIdx] && probMap[upIdx] > pixelThreshold) {
                        visited[upIdx] = true
                        dynStack[stackTop++] = upIdx
                    }
                }
                if (cy + 1 < detHeight) {
                    val downIdx = cur + detWidth
                    if (!visited[downIdx] && probMap[downIdx] > pixelThreshold) {
                        visited[downIdx] = true
                        dynStack[stackTop++] = downIdx
                    }
                }
            }

            val bw = maxX - minX + 1
            val bh = maxY - minY + 1
            if (bw < 3 || bh < 3) continue

            // Compute box_score_fast: mean probability inside the tight bounding box
            var probSum = 0.0
            for (y in minY..maxY) {
                val rowOff = y * detWidth
                for (x in minX..maxX) {
                    probSum += probMap[rowOff + x].toDouble()
                }
            }
            val score = (probSum / (bw * bh).toDouble()).toFloat()
            if (score < boxScoreThreshold) continue

            // DBNet unclip expansion: distance = Area * unclipRatio / Perimeter
            val expand = (bw * bh * unclipRatio) / (2f * (bw + bh))
            val left = ((minX - expand) * scaleX).roundToInt().coerceIn(0, origWidth)
            val top = ((minY - expand) * scaleY).roundToInt().coerceIn(0, origHeight)
            val right = ((maxX + 1 + expand) * scaleX).roundToInt().coerceIn(0, origWidth)
            val bottom = ((maxY + 1 + expand) * scaleY).roundToInt().coerceIn(0, origHeight)

            if (right - left >= 4 && bottom - top >= 4) {
                regions.add(
                    DetectedTextRegion(
                        left = left,
                        top = top,
                        right = right,
                        bottom = bottom,
                        score = score
                    )
                )
            }
        }

        if (regions.isEmpty()) return emptyList()
        regions.sortWith(compareBy<DetectedTextRegion> { it.top / 24 }.thenBy { it.left })
        return if (regions.size > maxBoxes) regions.subList(0, maxBoxes) else regions
    }

    /**
     * Decodes a PP-OCRv4 CTC softmax output `[timeSteps][numClasses]` into text + mean confidence.
     * Index `0` is CTC blank, `1..dictionary.size` map to `dictionary[idx - 1]`,
     * and `dictionary.size + 1` maps to `' '` (matching PaddleOCR `use_space_char = true`).
     */
    fun decodeCtcGreedy(
        logits: Array<FloatArray>,
        dictionary: List<String>
    ): CtcDecodeResult {
        if (logits.isEmpty()) return CtcDecodeResult("", 0f)
        val sb = StringBuilder(logits.size)
        var confSum = 0f
        var charCount = 0
        var prevIdx = -1
        val spaceIdx = dictionary.size + 1

        for (step in logits) {
            if (step.isEmpty()) continue
            var bestIdx = 0
            var bestProb = step[0]
            for (c in 1 until step.size) {
                val p = step[c]
                if (p > bestProb) {
                    bestProb = p
                    bestIdx = c
                }
            }
            if (bestIdx != 0 && bestIdx != prevIdx) {
                when {
                    bestIdx in 1..dictionary.size -> {
                        sb.append(dictionary[bestIdx - 1])
                        confSum += bestProb
                        charCount++
                    }
                    bestIdx == spaceIdx -> {
                        sb.append(' ')
                        confSum += bestProb
                        charCount++
                    }
                }
            }
            prevIdx = bestIdx
        }

        val text = sb.toString().trim()
        val meanConf = if (charCount > 0) confSum / charCount else 0f
        return CtcDecodeResult(text = text, confidence = meanConf)
    }

    /**
     * Flat-array overload for direct FloatBuffer / 1D tensor decoding `[timeSteps * numClasses]`.
     */
    fun decodeCtcGreedy(
        flatLogits: FloatArray,
        timeSteps: Int,
        numClasses: Int,
        dictionary: List<String>
    ): CtcDecodeResult {
        if (timeSteps <= 0 || numClasses <= 0 || flatLogits.size < timeSteps * numClasses) {
            return CtcDecodeResult("", 0f)
        }
        val sb = StringBuilder(timeSteps)
        var confSum = 0f
        var charCount = 0
        var prevIdx = -1
        val spaceIdx = dictionary.size + 1

        for (t in 0 until timeSteps) {
            val base = t * numClasses
            var bestIdx = 0
            var bestProb = flatLogits[base]
            for (c in 1 until numClasses) {
                val p = flatLogits[base + c]
                if (p > bestProb) {
                    bestProb = p
                    bestIdx = c
                }
            }
            if (bestIdx != 0 && bestIdx != prevIdx) {
                when {
                    bestIdx in 1..dictionary.size -> {
                        sb.append(dictionary[bestIdx - 1])
                        confSum += bestProb
                        charCount++
                    }
                    bestIdx == spaceIdx -> {
                        sb.append(' ')
                        confSum += bestProb
                        charCount++
                    }
                }
            }
            prevIdx = bestIdx
        }

        val text = sb.toString().trim()
        val meanConf = if (charCount > 0) confSum / charCount else 0f
        return CtcDecodeResult(text = text, confidence = meanConf)
    }
}
