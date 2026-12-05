package com.blockblast.helper.vision

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import com.blockblast.helper.model.BlockShape
import com.blockblast.helper.model.BoardCalibration
import com.blockblast.helper.model.CellOffset
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import com.blockblast.helper.model.DetectedSlotBlock

/**
 * 단색 빈 필드(정사각형 격자, 내부 평탄)와 입체·무늬 블록(좌상단 빛 반사, 우하단 음영, 무늬)을
 * 밝은/어두운 모든 테마에서 정확히 분리하는 화면 인식기.
 */
class ScreenAnalyzer {

    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    fun autoCalibrateBoard(bitmap: Bitmap): BoardCalibration? {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 200 || h < 400) return null

        val bgRList = ArrayList<Int>()
        val bgGList = ArrayList<Int>()
        val bgBList = ArrayList<Int>()
        val leftMarginX = (w * 0.02f).toInt().coerceIn(0, w - 1)
        val rightMarginX = (w * 0.98f).toInt().coerceIn(0, w - 1)
        for (y in (h * 0.25f).toInt() until (h * 0.60f).toInt() step 6) {
            addRgb(bitmap.getPixel(leftMarginX, y), bgRList, bgGList, bgBList)
            addRgb(bitmap.getPixel(rightMarginX, y), bgRList, bgGList, bgBList)
        }
        val bgR = medianOf(bgRList)
        val bgG = medianOf(bgGList)
        val bgB = medianOf(bgBList)

        val yStart = (h * 0.17f).toInt()
        val yEnd = (h * 0.72f).toInt()
        val xLeftScan = (w * 0.18f).toInt()
        val xRightScan = (w * 0.82f).toInt()

        var bestRunStart = -1
        var bestRunEnd = -1
        var curStart = -1

        for (y in yStart until yEnd step 2) {
            var diffCount = 0
            var total = 0
            for (x in xLeftScan until xRightScan step 8) {
                val px = bitmap.getPixel(x, y)
                if (colorDist(px, bgR, bgG, bgB) > 18.0) {
                    diffCount++
                }
                total++
            }
            val isBoardRow = total > 0 && (diffCount.toFloat() / total) >= 0.60f
            if (isBoardRow) {
                if (curStart == -1) curStart = y
                if (y - curStart > bestRunEnd - bestRunStart) {
                    bestRunStart = curStart
                    bestRunEnd = y
                }
            } else {
                curStart = -1
            }
        }

        if (bestRunStart == -1 || bestRunEnd - bestRunStart < w * 0.65f) {
            return null
        }

        val probeYs = listOf(
            bestRunStart + ((bestRunEnd - bestRunStart) * 0.25f).toInt(),
            bestRunStart + ((bestRunEnd - bestRunStart) * 0.50f).toInt(),
            bestRunStart + ((bestRunEnd - bestRunStart) * 0.75f).toInt()
        )
        val leftCandidates = ArrayList<Int>(3)
        val rightCandidates = ArrayList<Int>(3)

        for (py in probeYs) {
            var lFound = -1
            var rFound = -1
            for (x in 0 until w / 2 step 2) {
                if (colorDist(bitmap.getPixel(x, py), bgR, bgG, bgB) > 18.0) {
                    lFound = x
                    break
                }
            }
            for (x in w - 1 downTo w / 2 step 2) {
                if (colorDist(bitmap.getPixel(x, py), bgR, bgG, bgB) > 18.0) {
                    rFound = x
                    break
                }
            }
            if (lFound != -1 && rFound != -1 && rFound > lFound) {
                leftCandidates.add(lFound)
                rightCandidates.add(rFound)
            }
        }

        if (leftCandidates.isEmpty()) return null

        val boardLeft = medianOf(leftCandidates).toFloat()
        val boardRight = medianOf(rightCandidates).toFloat()
        val boardWidth = boardRight - boardLeft
        val boardHeight = (bestRunEnd - bestRunStart).toFloat()

        if (boardWidth < w * 0.80f || boardWidth > w * 0.96f) return null
        if (abs(boardWidth - boardHeight) / boardWidth > 0.08f) return null

        val boardSize = boardWidth
        val centeredLeft = ((boardLeft + boardRight) / 2f) - boardSize / 2f
        val boardTop = bestRunStart.toFloat()

        if (abs(boardTop - h * 0.231f) > h * 0.05f) return null

        val boardRect = RectF(centeredLeft, boardTop, centeredLeft + boardSize, boardTop + boardSize)

        val slotTop = boardRect.bottom + h * 0.050f
        val slotBottom = (slotTop + h * 0.165f).coerceAtMost(h * 0.92f)
        val slotMargin = centeredLeft.coerceAtLeast(w * 0.03f)
        val slotAreaW = (w - slotMargin * 2f).coerceAtLeast(w * 0.6f)
        val eachSlotW = slotAreaW / 3f
        val slots = (0 until 3).map { i ->
            RectF(
                slotMargin + i * eachSlotW,
                slotTop,
                slotMargin + (i + 1) * eachSlotW,
                slotBottom
            )
        }

        val scoreTop = (boardRect.top - h * 0.13f).coerceAtLeast(0f)
        val scoreBottom = (boardRect.top - h * 0.02f).coerceAtLeast(scoreTop + 10f)
        val scoreRect = RectF(w * 0.20f, scoreTop, w * 0.80f, scoreBottom)

        return refineBoardRectByGridLines(bitmap, BoardCalibration(boardRect, slots, scoreRect))
    }

    /**
     * 빈 필드는 반드시 단색(내부 명암 편차·베벨 대비가 거의 0)이고,
     * 블록은 좌상단 빛 반사와 우하단 음영(3D 베벨) 및 무늬를 가진다는 점을 이용해
     * 밝은 보드/어두운 보드 모두에서 빈 칸과 블록을 정확히 구분한다.
     */
    fun extractBoardGrid(bitmap: Bitmap, calibration: BoardCalibration): Array<BooleanArray> {
        val grid = Array(8) { BooleanArray(8) }
        val rect = calibration.boardRect
        val cellW = rect.width() / 8f
        val cellH = rect.height() / 8f

        val cellMedianRgb = Array(64) { IntArray(3) }
        val cellRanges = FloatArray(64)
        val cellBevels = FloatArray(64)
        val cellFlatnessScore = FloatArray(64)

        val rs = ArrayList<Int>(64)
        val gs = ArrayList<Int>(64)
        val bs = ArrayList<Int>(64)
        val lums = ArrayList<Float>(64)

        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val idx = r * 8 + c
                val x0 = (rect.left + (c + 0.10f) * cellW).toInt().coerceIn(0, bitmap.width - 1)
                val x1 = (rect.left + (c + 0.90f) * cellW).toInt().coerceIn(x0 + 1, bitmap.width)
                val y0 = (rect.top + (r + 0.10f) * cellH).toInt().coerceIn(0, bitmap.height - 1)
                val y1 = (rect.top + (r + 0.90f) * cellH).toInt().coerceIn(y0 + 1, bitmap.height)

                val stepX = maxOf(1, (x1 - x0) / 6)
                val stepY = maxOf(1, (y1 - y0) / 6)

                rs.clear()
                gs.clear()
                bs.clear()
                lums.clear()

                // 중앙(24%~76%)만 따로 모아 순수 단색 여부와 색상 측정
                var y = y0
                while (y < y1) {
                    var x = x0
                    while (x < x1) {
                        val px = bitmap.getPixel(x, y)
                        val rr = Color.red(px)
                        val gg = Color.green(px)
                        val bb = Color.blue(px)
                        rs.add(rr)
                        gs.add(gg)
                        bs.add(bb)
                        lums.add((rr + gg + bb) / 3f)
                        x += stepX
                    }
                    y += stepY
                }

                // 좌상단 베벨(12%~22%) vs 우하단 그림자(78%~88%) 밝기 차이
                val tlX = (rect.left + (c + 0.16f) * cellW).toInt().coerceIn(0, bitmap.width - 1)
                val tlY = (rect.top + (r + 0.16f) * cellH).toInt().coerceIn(0, bitmap.height - 1)
                val brX = (rect.left + (c + 0.84f) * cellW).toInt().coerceIn(0, bitmap.width - 1)
                val brY = (rect.top + (r + 0.84f) * cellH).toInt().coerceIn(0, bitmap.height - 1)
                val tlLum = pixelLum(bitmap.getPixel(tlX, tlY))
                val brLum = pixelLum(bitmap.getPixel(brX, brY))
                val bevel = abs(tlLum - brLum)

                cellMedianRgb[idx][0] = medianOf(rs)
                cellMedianRgb[idx][1] = medianOf(gs)
                cellMedianRgb[idx][2] = medianOf(bs)

                lums.sort()
                val p10Idx = ((lums.size - 1) * 0.10f).toInt()
                val p90Idx = ((lums.size - 1) * 0.90f).toInt()
                val range = if (lums.isNotEmpty()) lums[p90Idx] - lums[p10Idx] else 0f

                cellRanges[idx] = range
                cellBevels[idx] = bevel
                cellFlatnessScore[idx] = range + bevel * 0.7f
            }
        }

        // 가장 완벽한 단색(평탄도 점수 최저) 10개 셀을 빈 필드 기준색으로 채택
        val flattestIndices = (0 until 64).sortedBy { cellFlatnessScore[it] }
        val emptySampleCount = 10
        val refR = medianOf(flattestIndices.take(emptySampleCount).map { cellMedianRgb[it][0] })
        val refG = medianOf(flattestIndices.take(emptySampleCount).map { cellMedianRgb[it][1] })
        val refB = medianOf(flattestIndices.take(emptySampleCount).map { cellMedianRgb[it][2] })

        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val idx = r * 8 + c
                val dr = cellMedianRgb[idx][0] - refR
                val dg = cellMedianRgb[idx][1] - refG
                val db = cellMedianRgb[idx][2] - refB
                val dist = sqrt((dr * dr + dg * dg + db * db).toDouble())
                grid[r][c] = dist > 26.0 || cellRanges[idx] > 34.0 || cellBevels[idx] > 20.0
            }
        }
        return grid
    }

    fun extractAvailableBlocks(
        bitmap: Bitmap,
        calibration: BoardCalibration
    ): Map<Int, BlockShape> {
        return extractDetectedBlocks(bitmap, calibration).mapValues { it.value.shape }
    }

    fun extractDetectedBlocks(
        bitmap: Bitmap,
        calibration: BoardCalibration
    ): Map<Int, DetectedSlotBlock> {
        val result = mutableMapOf<Int, DetectedSlotBlock>()
        val miniCellSize = calibration.boardCellSize * 0.435f
        calibration.slotRects.forEachIndexed { slotIndex, slotRect ->
            val detected = detectBlockInSlot(bitmap, slotRect, miniCellSize)
            if (detected != null && detected.shape.cells.isNotEmpty()) {
                result[slotIndex] = detected
            }
        }
        return result
    }

    private fun detectBlockInSlot(
        bitmap: Bitmap,
        slotRect: RectF,
        miniCellSize: Float
    ): DetectedSlotBlock? {
        val left = slotRect.left.toInt().coerceIn(0, bitmap.width - 1)
        val top = slotRect.top.toInt().coerceIn(0, bitmap.height - 1)
        val right = slotRect.right.toInt().coerceIn(left + 1, bitmap.width)
        val bottom = slotRect.bottom.toInt().coerceIn(top + 1, bitmap.height)

        val w = right - left
        val h = bottom - top
        if (w <= 4 || h <= 4) return null

        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, left, top, w, h)

        val edgeR = ArrayList<Int>(w * 2 + h * 2)
        val edgeG = ArrayList<Int>(w * 2 + h * 2)
        val edgeB = ArrayList<Int>(w * 2 + h * 2)

        for (x in 0 until w) {
            addRgb(pixels[x], edgeR, edgeG, edgeB)
            addRgb(pixels[(h - 1) * w + x], edgeR, edgeG, edgeB)
        }
        for (y in 0 until h) {
            addRgb(pixels[y * w], edgeR, edgeG, edgeB)
            addRgb(pixels[y * w + (w - 1)], edgeR, edgeG, edgeB)
        }

        val bgR = medianOf(edgeR)
        val bgG = medianOf(edgeG)
        val bgB = medianOf(edgeB)

        val mask = BooleanArray(w * h)
        var minX = w
        var maxX = -1
        var minY = h
        var maxY = -1
        var fgCount = 0

        for (y in 0 until h) {
            for (x in 0 until w) {
                val px = pixels[y * w + x]
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)

                val dr = r - bgR
                val dg = g - bgG
                val db = b - bgB
                val dist = sqrt((dr * dr + dg * dg + db * db).toDouble())

                val isShadow = (r < bgR - 8) && (g < bgG - 8) && (b < bgB - 8) && (dist < 55.0)
                if (dist > 21.0 && !isShadow) {
                    mask[y * w + x] = true
                    fgCount++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }

        if (fgCount < 20 || maxX < minX || maxY < minY) return null

        val bw = (maxX - minX + 1).toFloat()
        val bh = (maxY - minY + 1).toFloat()
        val cols = (bw / miniCellSize).roundToInt().coerceIn(1, 5)
        val rows = (bh / miniCellSize).roundToInt().coerceIn(1, 5)

        val cellW = bw / cols
        val cellH = bh / rows
        val cells = mutableListOf<CellOffset>()

        for (rr in 0 until rows) {
            for (cc in 0 until cols) {
                val cy = (minY + (rr + 0.5f) * cellH).toInt().coerceIn(0, h - 1)
                val cx = (minX + (cc + 0.5f) * cellW).toInt().coerceIn(0, w - 1)

                var hit = 0
                var total = 0
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val ny = (cy + dy).coerceIn(0, h - 1)
                        val nx = (cx + dx).coerceIn(0, w - 1)
                        total++
                        if (mask[ny * w + nx]) hit++
                    }
                }
                if (hit.toFloat() / total >= 0.28f) {
                    cells.add(CellOffset(rr, cc))
                }
            }
        }

        if (cells.isEmpty()) return null
        val centerX = left + (minX + maxX) / 2f
        val centerY = top + (minY + maxY) / 2f
        return DetectedSlotBlock(BlockShape(cells).normalized(), centerX, centerY)
    }

    suspend fun extractScore(bitmap: Bitmap, calibration: BoardCalibration): Int? {
        val sRect = calibration.scoreRect
        val cropRect = Rect(
            sRect.left.toInt().coerceAtLeast(0),
            sRect.top.toInt().coerceAtLeast(0),
            sRect.right.toInt().coerceAtMost(bitmap.width),
            sRect.bottom.toInt().coerceAtMost(bitmap.height)
        )
        if (cropRect.width() <= 0 || cropRect.height() <= 0) return null

        val cropped = Bitmap.createBitmap(
            bitmap,
            cropRect.left,
            cropRect.top,
            cropRect.width(),
            cropRect.height()
        )
        val inputImage = InputImage.fromBitmap(cropped, 0)

        return suspendCoroutine { cont ->
            textRecognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    val digits = visionText.text
                        .replace(",", "")
                        .replace(" ", "")
                        .filter { it.isDigit() }
                    cont.resume(digits.toIntOrNull())
                }
                .addOnFailureListener {
                    cont.resume(null)
                }
                .addOnCompleteListener {
                    cropped.recycle()
                }
        }
    }


    /**
     * 손가락을 떼기 전, 보드 위 빈 칸 중 미리보기 그림자/블록이 덮인 실제 좌표를 역추적해
     * 목표 (targetRow, targetCol)과의 차이 (deltaRow, deltaCol)를 반환한다.
     */
    fun detectPreviewCorrection(
        beforeBitmap: Bitmap,
        previewBitmap: Bitmap,
        beforeGrid: Array<BooleanArray>,
        block: BlockShape,
        targetRow: Int,
        targetCol: Int,
        calibration: BoardCalibration
    ): Pair<Int, Int>? {
        val rect = calibration.boardRect
        val cellW = rect.width() / 8f
        val cellH = rect.height() / 8f
        val changedScore = Array(8) { DoubleArray(8) }

        for (r in 0 until 8) {
            for (c in 0 until 8) {
                if (beforeGrid[r][c]) continue
                val cx = (rect.left + (c + 0.5f) * cellW).toInt().coerceIn(0, beforeBitmap.width - 1)
                val cy = (rect.top + (r + 0.5f) * cellH).toInt().coerceIn(0, beforeBitmap.height - 1)
                val pxBefore = beforeBitmap.getPixel(cx, cy)
                val pxAfter = previewBitmap.getPixel(cx, cy)
                val dist = colorDist(
                    pxAfter,
                    Color.red(pxBefore),
                    Color.green(pxBefore),
                    Color.blue(pxBefore)
                )
                if (dist > 14.0) {
                    changedScore[r][c] = dist
                }
            }
        }

        // 목표 위치(targetRow, targetCol) 반경 ±2칸 이내에서 블록 형태와 가장 잘 일치하는 실제 위치 탐색
        var bestRow = -1
        var bestCol = -1
        var bestMatchScore = -1.0

        val maxR = 8 - block.height
        val maxC = 8 - block.width
        for (r in maxOf(0, targetRow - 2)..minOf(maxR, targetRow + 2)) {
            for (c in maxOf(0, targetCol - 2)..minOf(maxC, targetCol + 2)) {
                var validEmpty = true
                var hitCount = 0
                var sumDist = 0.0
                for (cell in block.cells) {
                    val rr = r + cell.dRow
                    val cc = c + cell.dCol
                    if (beforeGrid[rr][cc]) {
                        validEmpty = false
                        break
                    }
                    if (changedScore[rr][cc] > 0.0) {
                        hitCount++
                        sumDist += changedScore[rr][cc]
                    }
                }
                if (validEmpty && hitCount == block.cellCount) {
                    // 목표 위치와 가까울수록 동점 시 우선
                    val distPenalty = (abs(r - targetRow) + abs(c - targetCol)) * 2.0
                    val score = sumDist - distPenalty
                    if (score > bestMatchScore) {
                        bestMatchScore = score
                        bestRow = r
                        bestCol = c
                    }
                }
            }
        }

        if (bestRow == -1) return null
        return (targetRow - bestRow) to (targetCol - bestCol)
    }


    /**
     * 8x8 보드 내부의 7개 가로/세로 격자선(어두운 이음새)을 1D 밝기 투영으로 피드백 탐색하여
     * 보드 외곽 테두리 그림자 때문에 추천 오버레이가 빗겨 그려지는 오차를 1~2px 이내로 정밀 정렬한다.
     */
    fun refineBoardRectByGridLines(
        bitmap: Bitmap,
        base: BoardCalibration
    ): BoardCalibration {
        val w = bitmap.width
        val h = bitmap.height
        val r = base.boardRect
        val pad = 18

        val xMin = (r.left.toInt() - pad).coerceAtLeast(0)
        val xMax = (r.right.toInt() + pad).coerceAtMost(w - 1)
        val yMin = (r.top.toInt() - pad).coerceAtLeast(0)
        val yMax = (r.bottom.toInt() + pad).coerceAtMost(h - 1)
        if (xMax - xMin < 100 || yMax - yMin < 100) return base

        // 1. X축 1D 밝기 프로파일 (세로 격자선 탐색)
        val colLum = FloatArray(xMax - xMin + 1)
        val yProbeStart = (r.top + r.height() * 0.12f).toInt().coerceIn(0, h - 1)
        val yProbeEnd = (r.bottom - r.height() * 0.12f).toInt().coerceIn(yProbeStart + 1, h)
        for (x in xMin..xMax) {
            var sum = 0f
            var cnt = 0
            var y = yProbeStart
            while (y < yProbeEnd) {
                sum += pixelLum(bitmap.getPixel(x, y))
                cnt++
                y += 6
            }
            colLum[x - xMin] = if (cnt > 0) sum / cnt else 0f
        }

        // 2. Y축 1D 밝기 프로파일 (가로 격자선 탐색)
        val rowLum = FloatArray(yMax - yMin + 1)
        val xProbeStart = (r.left + r.width() * 0.12f).toInt().coerceIn(0, w - 1)
        val xProbeEnd = (r.right - r.width() * 0.12f).toInt().coerceIn(xProbeStart + 1, w)
        for (y in yMin..yMax) {
            var sum = 0f
            var cnt = 0
            var x = xProbeStart
            while (x < xProbeEnd) {
                sum += pixelLum(bitmap.getPixel(x, y))
                cnt++
                x += 6
            }
            rowLum[y - yMin] = if (cnt > 0) sum / cnt else 0f
        }

        var bestLeft = r.left
        var bestWidth = r.width()
        var bestXScore = Float.NEGATIVE_INFINITY
        for (dL in -14..14 step 2) {
            val candL = r.left + dL
            for (dW in -16..16 step 2) {
                val candW = r.width() + dW
                if (candW < w * 0.75f) continue
                val step = candW / 8f
                var score = 0f
                for (k in 1..7) {
                    val sx = (candL + k * step).toInt()
                    val idx = (sx - xMin).coerceIn(4, colLum.size - 5)
                    val seam = colLum[idx]
                    val neighbor = (colLum[idx - 4] + colLum[idx + 4]) * 0.5f
                    score += (neighbor - seam)
                }
                if (score > bestXScore) {
                    bestXScore = score
                    bestLeft = candL
                    bestWidth = candW
                }
            }
        }

        var bestTop = r.top
        var bestHeight = r.height()
        var bestYScore = Float.NEGATIVE_INFINITY
        for (dT in -14..14 step 2) {
            val candT = r.top + dT
            for (dH in -16..16 step 2) {
                val candH = r.height() + dH
                if (candH < w * 0.75f) continue
                val step = candH / 8f
                var score = 0f
                for (k in 1..7) {
                    val sy = (candT + k * step).toInt()
                    val idx = (sy - yMin).coerceIn(4, rowLum.size - 5)
                    val seam = rowLum[idx]
                    val neighbor = (rowLum[idx - 4] + rowLum[idx + 4]) * 0.5f
                    score += (neighbor - seam)
                }
                if (score > bestYScore) {
                    bestYScore = score
                    bestTop = candT
                    bestHeight = candH
                }
            }
        }

        // 격자선 대비가 뚜렷할 때만 정밀 좌표 반영 (실패 시 기존 유지)
        if (bestXScore <= 5f || bestYScore <= 5f) return base

        val refinedRect = RectF(bestLeft, bestTop, bestLeft + bestWidth, bestTop + bestHeight)
        return BoardCalibration(refinedRect, base.slotRects, base.scoreRect)
    }

    private fun pixelLum(px: Int): Float {
        return (Color.red(px) + Color.green(px) + Color.blue(px)) / 3f
    }

    private fun colorDist(px: Int, refR: Int, refG: Int, refB: Int): Double {
        val dr = Color.red(px) - refR
        val dg = Color.green(px) - refG
        val db = Color.blue(px) - refB
        return sqrt((dr * dr + dg * dg + db * db).toDouble())
    }

    private fun addRgb(px: Int, rList: MutableList<Int>, gList: MutableList<Int>, bList: MutableList<Int>) {
        rList.add(Color.red(px))
        gList.add(Color.green(px))
        bList.add(Color.blue(px))
    }

    private fun medianOf(values: List<Int>): Int {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }
}
