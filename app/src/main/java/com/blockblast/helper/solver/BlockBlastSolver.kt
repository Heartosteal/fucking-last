package com.blockblast.helper.solver

import com.blockblast.helper.model.BlockShape
import com.blockblast.helper.model.PlacementStep
import com.blockblast.helper.model.SolveResult

/**
 * 8x8 비트마스크(Long 64bit) 기반 고성능 Block Blast AI 솔버.
 * - 6가지 순열 각각에 균등한 시간 예산(22ms)을 배분하여 첫 번째 순열이 전체 시간을 독점하는 현상 방지
 * - 3블록 전체 해가 불가능한 경우 2블록/1블록 최선 해로 자동 폴백해 멈춤 현상 제거
 * - 1순위: 올클리어(0칸) & 잔여 블록 최소화 / 2순위: 다중 줄 동시 제거 / 3순위: 연속 5칸 줄(1x5/5x1) 공간 보존
 */
class BlockBlastSolver(
    private val predictor: NextBlockPredictor = NextBlockPredictor()
) {

    companion object {
        private const val BOARD_SIZE = 8
        private const val CRISIS_OCCUPIED_THRESHOLD = 36
        private const val PER_ORDER_BUDGET_NS = 22_000_000L // 순열당 최대 22ms -> 6개 순열 모두 130ms 이내 탐색

        private val MASK_NOT_COL_0: Long = run {
            var m = 0L
            for (r in 0 until 8) for (c in 1 until 8) m = m or (1L shl (r * 8 + c))
            m
        }
        private val MASK_NOT_COL_7: Long = run {
            var m = 0L
            for (r in 0 until 8) for (c in 0 until 7) m = m or (1L shl (r * 8 + c))
            m
        }

        private val ROW_MASKS = LongArray(BOARD_SIZE) { r ->
            0xFFL shl (r * BOARD_SIZE)
        }

        private val COL_MASKS = LongArray(BOARD_SIZE) { c ->
            var mask = 0L
            for (r in 0 until BOARD_SIZE) {
                mask = mask or (1L shl (r * BOARD_SIZE + c))
            }
            mask
        }

        private val CENTER_4X4_MASK: Long = run {
            var m = 0L
            for (r in 2..5) for (c in 2..5) m = m or (1L shl (r * 8 + c))
            m
        }

        private val PERMUTATIONS_3 = arrayOf(
            intArrayOf(0, 1, 2),
            intArrayOf(0, 2, 1),
            intArrayOf(1, 0, 2),
            intArrayOf(1, 2, 0),
            intArrayOf(2, 0, 1),
            intArrayOf(2, 1, 0)
        )
    }

    private val dominatedStateCache = HashMap<Long, Long>(2048)
    private var orderDeadlineNs = 0L

    fun observeBlocks(blocks: Map<Int, BlockShape>) {
        predictor.observeTurnBlocks(blocks)
    }

    fun boardFromGrid(grid: Array<BooleanArray>): Long {
        var mask = 0L
        for (r in 0 until BOARD_SIZE) {
            for (c in 0 until BOARD_SIZE) {
                if (grid[r][c]) {
                    mask = mask or (1L shl (r * BOARD_SIZE + c))
                }
            }
        }
        return mask
    }

    fun solve(
        initialBoard: Long,
        availableBlocks: Map<Int, BlockShape>
    ): SolveResult? {
        if (availableBlocks.isEmpty()) return null

        val fullResult = solveExactCount(initialBoard, availableBlocks)
        if (fullResult != null) return fullResult

        // 3블록을 모두 놓는 해가 불가능할 때도 멈추지 않고 최대 개수를 놓는 최선 해 반환
        if (availableBlocks.size >= 2) {
            val keys = availableBlocks.keys.sorted()
            var bestPartial: SolveResult? = null
            for (skipKey in keys) {
                val subset = availableBlocks.filterKeys { it != skipKey }
                val candidate = solveExactCount(initialBoard, subset)
                if (candidate != null &&
                    (bestPartial == null || candidate.evaluationScore > bestPartial.evaluationScore)
                ) {
                    bestPartial = candidate
                }
            }
            if (bestPartial != null) return bestPartial

            for (onlyKey in keys) {
                val subset = mapOf(onlyKey to availableBlocks.getValue(onlyKey))
                val candidate = solveExactCount(initialBoard, subset)
                if (candidate != null &&
                    (bestPartial == null || candidate.evaluationScore > bestPartial.evaluationScore)
                ) {
                    bestPartial = candidate
                }
            }
            return bestPartial
        }

        return null
    }

    private fun solveExactCount(
        initialBoard: Long,
        targetBlocks: Map<Int, BlockShape>
    ): SolveResult? {
        val occupiedCount = java.lang.Long.bitCount(initialBoard)
        val isCrisisMode = occupiedCount >= CRISIS_OCCUPIED_THRESHOLD
        val isEasyPhase = predictor.isEasyPhase(initialBoard)

        val slots = targetBlocks.keys.sorted()
        val orders = generateOrders(slots)

        var bestResult: SolveResult? = null
        dominatedStateCache.clear()

        for (order in orders) {
            orderDeadlineNs = System.nanoTime() + PER_ORDER_BUDGET_NS
            val steps = mutableListOf<PlacementStep>()
            val candidate = searchRecursive(
                board = initialBoard,
                order = order,
                depth = 0,
                availableBlocks = targetBlocks,
                currentSteps = steps,
                accumulatedCleared = 0,
                maxSingleCleared = 0,
                consecutiveClears = 0,
                isCrisisMode = isCrisisMode,
                isEasyPhase = isEasyPhase,
                globalBestEval = bestResult?.evaluationScore ?: Double.NEGATIVE_INFINITY
            )
            if (candidate != null) {
                if (bestResult == null ||
                    candidate.steps.size > bestResult.steps.size ||
                    (candidate.steps.size == bestResult.steps.size &&
                        candidate.evaluationScore > bestResult.evaluationScore)
                ) {
                    bestResult = candidate
                }
            }
        }

        return bestResult
    }

    private fun generateOrders(slots: List<Int>): List<IntArray> {
        return when (slots.size) {
            1 -> listOf(intArrayOf(slots[0]))
            2 -> listOf(
                intArrayOf(slots[0], slots[1]),
                intArrayOf(slots[1], slots[0])
            )
            3 -> PERMUTATIONS_3.map { perm ->
                intArrayOf(slots[perm[0]], slots[perm[1]], slots[perm[2]])
            }
            else -> emptyList()
        }
    }

    private fun searchRecursive(
        board: Long,
        order: IntArray,
        depth: Int,
        availableBlocks: Map<Int, BlockShape>,
        currentSteps: MutableList<PlacementStep>,
        accumulatedCleared: Int,
        maxSingleCleared: Int,
        consecutiveClears: Int,
        isCrisisMode: Boolean,
        isEasyPhase: Boolean,
        globalBestEval: Double
    ): SolveResult? {
        if (depth == order.size) {
            val finalEval = evaluateBoard(
                board = board,
                totalCleared = accumulatedCleared,
                maxSingleCleared = maxSingleCleared,
                consecutiveClears = consecutiveClears,
                isCrisisMode = isCrisisMode,
                isEasyPhase = isEasyPhase
            )
            return SolveResult(
                steps = currentSteps.toList(),
                totalLinesCleared = accumulatedCleared,
                isCrisisMode = isCrisisMode,
                evaluationScore = finalEval
            )
        }

        if (depth > 0) {
            var remainingMask = 0L
            for (i in depth until order.size) {
                remainingMask = remainingMask or (1L shl order[i])
            }
            val stateKey = board xor (remainingMask * -7046029254386353131L)
            val packedProgress = (accumulatedCleared.toLong() shl 20) or
                (maxSingleCleared.toLong() shl 10) or
                consecutiveClears.toLong()

            val prevPacked = dominatedStateCache[stateKey]
            if (prevPacked != null) {
                val prevCleared = (prevPacked ushr 20).toInt()
                val prevMaxSingle = ((prevPacked ushr 10) and 0x3FFL).toInt()
                val prevConsec = (prevPacked and 0x3FFL).toInt()
                if (prevCleared >= accumulatedCleared &&
                    prevMaxSingle >= maxSingleCleared &&
                    prevConsec >= consecutiveClears
                ) {
                    return null
                }
            }
            dominatedStateCache[stateKey] = packedProgress
        }

        val slotIndex = order[depth]
        val block = availableBlocks[slotIndex] ?: return null

        val placements = findAllValidPlacements(board, block)
        if (placements.isEmpty()) {
            return null
        }

        val scoredPlacements = placements.map { (r, c) ->
            val placed = placeBlock(board, block, r, c)
            val (nextBoard, cleared) = clearLines(placed)
            val quickScore = quickHeuristic(nextBoard, cleared, isCrisisMode)
            Triple(r, c, quickScore)
        }.sortedByDescending { it.third }

        // 상위 22개(깊이 0), 18개(깊이 1) 후보를 순열당 22ms 예산 안에서 탐색 -> 모든 6가지 순열 균등 탐색 보장
        val limit = when (order.size - depth) {
            3 -> minOf(22, scoredPlacements.size)
            2 -> minOf(18, scoredPlacements.size)
            else -> scoredPlacements.size
        }

        var bestSubResult: SolveResult? = null
        var currentBestEval = globalBestEval

        for (i in 0 until limit) {
            if (bestSubResult != null && System.nanoTime() > orderDeadlineNs) break

            val (r, c, _) = scoredPlacements[i]
            val placed = placeBlock(board, block, r, c)
            val (nextBoard, cleared) = clearLines(placed)

            val nextAccumulated = accumulatedCleared + cleared
            val nextMaxSingle = maxOf(maxSingleCleared, cleared)
            val nextConsec = if (cleared > 0) consecutiveClears + 1 else consecutiveClears

            if (currentBestEval >= 100_000.0 && depth < order.size - 1) {
                val nextOccupied = java.lang.Long.bitCount(nextBoard)
                var remCells = 0
                for (k in (depth + 1) until order.size) {
                    remCells += availableBlocks[order[k]]?.cellCount ?: 0
                }
                if (nextOccupied > 0 && nextOccupied + remCells < 8) {
                    continue
                }
            }

            currentSteps.add(
                PlacementStep(
                    slotIndex = slotIndex,
                    order = depth + 1,
                    block = block,
                    boardRow = r,
                    boardCol = c,
                    clearedLines = cleared
                )
            )

            val subResult = searchRecursive(
                board = nextBoard,
                order = order,
                depth = depth + 1,
                availableBlocks = availableBlocks,
                currentSteps = currentSteps,
                accumulatedCleared = nextAccumulated,
                maxSingleCleared = nextMaxSingle,
                consecutiveClears = nextConsec,
                isCrisisMode = isCrisisMode,
                isEasyPhase = isEasyPhase,
                globalBestEval = currentBestEval
            )

            currentSteps.removeAt(currentSteps.lastIndex)

            if (subResult != null) {
                if (bestSubResult == null || subResult.evaluationScore > bestSubResult.evaluationScore) {
                    bestSubResult = subResult
                    if (subResult.evaluationScore > currentBestEval) {
                        currentBestEval = subResult.evaluationScore
                    }
                }
            }
        }

        return bestSubResult
    }

    fun findAllValidPlacements(board: Long, block: BlockShape): List<Pair<Int, Int>> {
        val result = ArrayList<Pair<Int, Int>>(32)
        val maxR = BOARD_SIZE - block.height
        val maxC = BOARD_SIZE - block.width
        for (r in 0..maxR) {
            for (c in 0..maxC) {
                if (canPlace(board, block, r, c)) {
                    result.add(r to c)
                }
            }
        }
        return result
    }

    fun canPlace(board: Long, block: BlockShape, startRow: Int, startCol: Int): Boolean {
        for (cell in block.cells) {
            val r = startRow + cell.dRow
            val c = startCol + cell.dCol
            if (r !in 0 until BOARD_SIZE || c !in 0 until BOARD_SIZE) return false
            val bit = 1L shl (r * BOARD_SIZE + c)
            if ((board and bit) != 0L) return false
        }
        return true
    }

    fun placeBlock(board: Long, block: BlockShape, startRow: Int, startCol: Int): Long {
        var next = board
        for (cell in block.cells) {
            val r = startRow + cell.dRow
            val c = startCol + cell.dCol
            next = next or (1L shl (r * BOARD_SIZE + c))
        }
        return next
    }

    fun clearLines(board: Long): Pair<Long, Int> {
        var clearMask = 0L
        var clearedCount = 0

        for (r in 0 until BOARD_SIZE) {
            if ((board and ROW_MASKS[r]) == ROW_MASKS[r]) {
                clearMask = clearMask or ROW_MASKS[r]
                clearedCount++
            }
        }
        for (c in 0 until BOARD_SIZE) {
            if ((board and COL_MASKS[c]) == COL_MASKS[c]) {
                clearMask = clearMask or COL_MASKS[c]
                clearedCount++
            }
        }

        val nextBoard = board and clearMask.inv()
        return nextBoard to clearedCount
    }

    private fun quickHeuristic(board: Long, cleared: Int, isCrisisMode: Boolean): Double {
        val occupied = java.lang.Long.bitCount(board)
        if (occupied == 0) return 50_000.0

        val emptyCells = 64 - occupied
        val holes = countIsolatedHoles(board)
        val nearlyFull = countNearlyFullLines(board)
        val multiClearBonus = if (cleared >= 2) (cleared * cleared * cleared) * 35.0 else cleared * 12.0
        return if (isCrisisMode) {
            emptyCells * 5.0 + multiClearBonus + nearlyFull * 6.0 - holes * 22.0
        } else {
            emptyCells * 3.5 + multiClearBonus + nearlyFull * 10.0 - holes * 14.0
        }
    }

    private fun evaluateBoard(
        board: Long,
        totalCleared: Int,
        maxSingleCleared: Int,
        consecutiveClears: Int,
        isCrisisMode: Boolean,
        isEasyPhase: Boolean
    ): Double {
        val occupied = java.lang.Long.bitCount(board)
        val emptyCells = 64 - occupied

        val allClearBonus = if (occupied == 0) 100_000.0 else 0.0
        val multiLineBonus = if (maxSingleCleared >= 2) {
            (maxSingleCleared * maxSingleCleared * maxSingleCleared) * 95.0
        } else {
            0.0
        }

        val isolatedHoles = countIsolatedHoles(board)
        val emptyIslands = countEmptyIslands(board)
        val transitions = countRowColTransitions(board)
        val bigBlockSpots = count3x3FitSpots(board)
        val line5Spots = count5LineFitSpots(board)
        val nearlyFullLines = countNearlyFullLines(board)
        val centerEmpty = 16 - java.lang.Long.bitCount(board and CENTER_4X4_MASK)

        val futurePotential = if (isEasyPhase && occupied > 0) {
            predictor.evaluateFutureClearPotential(board, this)
        } else {
            0.0
        }

        val islandPenalty = (emptyIslands - 1).coerceAtLeast(0) * 26.0

        val baseScore = if (isCrisisMode) {
            (emptyCells * 12.0) +
                (bigBlockSpots * 20.0) +
                (line5Spots * 10.0) +
                (totalCleared * 45.0) +
                (centerEmpty * 2.5) -
                (isolatedHoles * 35.0) -
                islandPenalty -
                (transitions * 2.8)
        } else {
            (emptyCells * 8.5) +
                (totalCleared * totalCleared * 30.0) +
                (consecutiveClears * 24.0) +
                (bigBlockSpots * 14.0) +
                (line5Spots * 8.0) +
                (nearlyFullLines * 16.0) +
                (centerEmpty * 3.0) -
                (isolatedHoles * 22.0) -
                islandPenalty -
                (transitions * 2.0)
        }

        return allClearBonus + multiLineBonus + baseScore + futurePotential
    }

    private fun count5LineFitSpots(board: Long): Int {
        var count = 0
        for (r in 0 until BOARD_SIZE) {
            var run = 0
            for (c in 0 until BOARD_SIZE) {
                if (!isOccupied(board, r, c)) {
                    run++
                    if (run >= 5) count++
                } else {
                    run = 0
                }
            }
        }
        for (c in 0 until BOARD_SIZE) {
            var run = 0
            for (r in 0 until BOARD_SIZE) {
                if (!isOccupied(board, r, c)) {
                    run++
                    if (run >= 5) count++
                } else {
                    run = 0
                }
            }
        }
        return count
    }

    private fun countEmptyIslands(board: Long): Int {
        var remainingEmpty = board.inv()
        var islands = 0
        while (remainingEmpty != 0L) {
            islands++
            val seed = java.lang.Long.lowestOneBit(remainingEmpty)
            var flood = seed
            while (true) {
                val expanded = flood or
                    ((flood shl 1) and MASK_NOT_COL_0) or
                    ((flood ushr 1) and MASK_NOT_COL_7) or
                    (flood shl 8) or
                    (flood ushr 8)
                val next = expanded and remainingEmpty
                if (next == flood) break
                flood = next
            }
            remainingEmpty = remainingEmpty and flood.inv()
        }
        return islands
    }

    private fun countNearlyFullLines(board: Long): Int {
        var count = 0
        for (r in 0 until BOARD_SIZE) {
            val bits = java.lang.Long.bitCount(board and ROW_MASKS[r])
            if (bits in 6..7) count++
        }
        for (c in 0 until BOARD_SIZE) {
            val bits = java.lang.Long.bitCount(board and COL_MASKS[c])
            if (bits in 6..7) count++
        }
        return count
    }

    private fun countIsolatedHoles(board: Long): Int {
        var holes = 0
        for (r in 0 until BOARD_SIZE) {
            for (c in 0 until BOARD_SIZE) {
                if (!isOccupied(board, r, c)) {
                    val up = r == 0 || isOccupied(board, r - 1, c)
                    val down = r == BOARD_SIZE - 1 || isOccupied(board, r + 1, c)
                    val left = c == 0 || isOccupied(board, r, c - 1)
                    val right = c == BOARD_SIZE - 1 || isOccupied(board, r, c + 1)
                    if (up && down && left && right) {
                        holes++
                    }
                }
            }
        }
        return holes
    }

    private fun countRowColTransitions(board: Long): Int {
        var transitions = 0
        for (r in 0 until BOARD_SIZE) {
            var prev = true
            for (c in 0 until BOARD_SIZE) {
                val curr = isOccupied(board, r, c)
                if (curr != prev) transitions++
                prev = curr
            }
            if (!prev) transitions++
        }
        for (c in 0 until BOARD_SIZE) {
            var prev = true
            for (r in 0 until BOARD_SIZE) {
                val curr = isOccupied(board, r, c)
                if (curr != prev) transitions++
                prev = curr
            }
            if (!prev) transitions++
        }
        return transitions
    }

    private fun count3x3FitSpots(board: Long): Int {
        var count = 0
        for (r in 0..5) {
            for (c in 0..5) {
                var fits = true
                loop@ for (dr in 0 until 3) {
                    for (dc in 0 until 3) {
                        if (isOccupied(board, r + dr, c + dc)) {
                            fits = false
                            break@loop
                        }
                    }
                }
                if (fits) count++
            }
        }
        return count
    }

    private fun isOccupied(board: Long, r: Int, c: Int): Boolean {
        return (board and (1L shl (r * BOARD_SIZE + c))) != 0L
    }
}
