package com.blockblast.helper.overlay

import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.text.InputType
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.blockblast.helper.R
import com.blockblast.helper.accessibility.AutoDragAccessibilityService
import com.blockblast.helper.controller.AutomationController
import com.blockblast.helper.model.BoardCalibration
import com.blockblast.helper.model.HelperMode
import com.blockblast.helper.solver.BlockBlastSolver
import com.blockblast.helper.vision.ScreenAnalyzer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 하이브리드 실시간 추적(30fps MediaProjection + AccessibilityService 폴백) 및
 * 이동 중 매 95ms마다 남은 거리를 피드백해 궤적을 수정하는 서보잉 자동 배치 서비스.
 */
class FloatingOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var floatingView: View
    private lateinit var hintOverlayView: HintOverlayView
    private lateinit var calibration: BoardCalibration

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var workerJob: Job? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private val frameLock = Any()
    private var latestFrameBitmap: Bitmap? = null

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var screenDensity = 420
    private var foregroundStarted = false
    private var lastAutoCalibrateMs = 0L
    private var lockedPlan: com.blockblast.helper.model.SolveResult? = null
    private var latestSlotCenters: Map<Int, Pair<Float, Float>> = emptyMap()
    private var lastRecommendSlotSignature: String? = null
    private var expectedNextBoardMask: Long? = null

    private val solver = BlockBlastSolver()
    private val analyzer = ScreenAnalyzer()
    private val controller = AutomationController()

    private lateinit var tvStatusBanner: TextView
    private lateinit var tvMiniBadge: TextView
    private lateinit var menuDropdown: LinearLayout

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            super.onStop()
            releaseCaptureResources()
            mediaProjection = null
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        captureThread = HandlerThread("BlockBlastLiveCapture").apply { start() }
        captureHandler = Handler(captureThread!!.looper)

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi
        calibration = BoardCalibration.defaultForScreen(screenWidth, screenHeight)

        setupHintOverlay()
        setupFloatingButtonAndMenu()
        observeState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (!foregroundStarted) {
            startForegroundNotification(hasProjection = resultCode != -1 && resultData != null)
            foregroundStarted = true
        }

        if (resultCode != -1 && resultData != null) {
            try {
                releaseCaptureResources()
                mediaProjection?.unregisterCallback(projectionCallback)
                mediaProjection?.stop()

                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                mediaProjection = mpm.getMediaProjection(resultCode, resultData)?.apply {
                    registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
                }
                setupVirtualDisplay()
            } catch (e: Exception) {
                setUiStatus("실시간 캡처 오류(폴백 대기): ${e.message}", "폴백모드", "#FFD180")
            }
        }
        return START_STICKY
    }

    private fun setupHintOverlay() {
        hintOverlayView = HintOverlayView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        windowManager.addView(hintOverlayView, params)
    }

    private fun setupFloatingButtonAndMenu() {
        floatingView = LayoutInflater.from(this).inflate(R.layout.layout_floating_menu, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 220
        }

        val btnToggle = floatingView.findViewById<View>(R.id.btnFloatingToggle)
        menuDropdown = floatingView.findViewById(R.id.menuDropdown)
        tvStatusBanner = floatingView.findViewById(R.id.tvStatusBanner)
        tvMiniBadge = floatingView.findViewById(R.id.tvMiniBadge)

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        btnToggle.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (kotlin.math.abs(dx) > 8 || kotlin.math.abs(dy) > 8) moved = true
                    params.x = initX + dx
                    params.y = initY + dy
                    windowManager.updateViewLayout(floatingView, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        view.performClick()
                        menuDropdown.visibility =
                            if (menuDropdown.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    }
                    true
                }
                else -> false
            }
        }

        floatingView.findViewById<Button>(R.id.btnRecommendMode).setOnClickListener {
            val nextMode = if (controller.state.value.mode == HelperMode.RECOMMEND) {
                HelperMode.IDLE
            } else {
                HelperMode.RECOMMEND
            }
            lockedPlan = null
            lastRecommendSlotSignature = null
            expectedNextBoardMask = null
            controller.setMode(nextMode)
            restartWorkerLoop()
        }

        floatingView.findViewById<Button>(R.id.btnAutoPlayMode).setOnClickListener {
            if (AutoDragAccessibilityService.instance == null) {
                Toast.makeText(this, "접근성 서비스를 먼저 활성화해 주세요.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val nextMode = if (controller.state.value.mode == HelperMode.AUTO_PLAY) {
                HelperMode.IDLE
            } else {
                HelperMode.AUTO_PLAY
            }
            lockedPlan = null
            lastRecommendSlotSignature = null
            expectedNextBoardMask = null
            controller.setMode(nextMode)
            restartWorkerLoop()
        }

        floatingView.findViewById<Button>(R.id.btnTargetScore).setOnClickListener {
            showNumericInputDialog("목표 점수 입력", "도달 시 자동 정지할 점수 (예: 15000)") { value ->
                controller.setTargetScore(value)
            }
        }

        floatingView.findViewById<Button>(R.id.btnTargetTime).setOnClickListener {
            showNumericInputDialog("실행 시간 입력 (초)", "자동 실행 유지 시간(초) (예: 180)") { value ->
                controller.setTargetDurationSeconds(value)
            }
        }

        floatingView.findViewById<Button>(R.id.btnStopService).setOnClickListener {
            stopSelf()
        }

        windowManager.addView(floatingView, params)
    }

    private fun setUiStatus(fullMessage: String, miniText: String, miniColorHex: String = "#FFF176") {
        tvStatusBanner.text = fullMessage
        tvMiniBadge.text = miniText
        tvMiniBadge.setTextColor(Color.parseColor(miniColorHex))
    }

    private fun showNumericInputDialog(title: String, hint: String, onConfirm: (Int?) -> Unit) {
        try {
            val input = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                this.hint = hint
            }
            val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title)
                .setView(input)
                .setPositiveButton("적용") { _, _ ->
                    onConfirm(input.text.toString().toIntOrNull())
                }
                .setNegativeButton("해제") { _, _ ->
                    onConfirm(null)
                }
                .create()
            dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            dialog.show()
        } catch (e: Exception) {
            Toast.makeText(this, "입력 창 열기 오류: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun observeState() {
        serviceScope.launch {
            controller.state.collect { state ->
                val scoreInfo = state.targetScore?.let { " | 목표:${it}" } ?: ""
                val timeInfo = state.remainingTimeMs?.let { " | ${it / 1000}s" } ?: ""
                val fullMsg = "${state.statusMessage}$scoreInfo$timeInfo"

                val (miniText, miniColor) = when (state.mode) {
                    HelperMode.IDLE -> "대기" to "#B0BEC5"
                    HelperMode.RECOMMEND -> {
                        val steps = state.lastResult?.steps?.size
                        (if (steps != null) "추천 ${steps}수" else "인식중...") to "#FFF176"
                    }
                    HelperMode.AUTO_PLAY -> {
                        val steps = state.lastResult?.steps?.size
                        (if (steps != null) "자동 ${steps}수" else "자동중...") to "#80D8FF"
                    }
                }
                setUiStatus(fullMsg, miniText, miniColor)

                if (state.mode == HelperMode.RECOMMEND) {
                    hintOverlayView.updateHint(state.lastResult, calibration)
                } else {
                    hintOverlayView.clearHint()
                }
            }
        }
    }

    private fun copyLiveMediaFrame(): Bitmap? {
        synchronized(frameLock) {
            val src = latestFrameBitmap ?: return null
            if (src.isRecycled) return null
            return src.copy(Bitmap.Config.ARGB_8888, false)
        }
    }

    private suspend fun captureLatestFrame(hideRecommendOverlay: Boolean): Bitmap? {
        val wasVisible = hideRecommendOverlay &&
            controller.state.value.mode == HelperMode.RECOMMEND &&
            hintOverlayView.visibility == View.VISIBLE

        if (wasVisible) {
            hintOverlayView.visibility = View.INVISIBLE
            delay(45L)
        }

        // 1순위: 30fps MediaProjection 실시간 스트림 사용 (쿨다운 0ms)
        var frame = copyLiveMediaFrame()
        // 2순위: MediaProjection 미연결/만료 시 AccessibilityService 폴백
        if (frame == null) {
            frame = AutoDragAccessibilityService.instance?.captureScreenBitmap()?.first
        }

        if (wasVisible && controller.state.value.mode == HelperMode.RECOMMEND) {
            hintOverlayView.visibility = View.VISIBLE
        }
        return frame
    }

    private fun restartWorkerLoop() {
        workerJob?.cancel()
        val mode = controller.state.value.mode
        if (mode == HelperMode.IDLE) return

        workerJob = serviceScope.launch {
            while (isActive && controller.state.value.mode != HelperMode.IDLE) {
                if (controller.tickTimerAndCheckStop()) break

                // 추천 모드이고 오버레이가 떠 있다면 먼저 슬롯 변화만 감시해 깜빡임(점멸) 차단
                if (controller.state.value.mode == HelperMode.RECOMMEND && lockedPlan != null) {
                    val peekFrame = captureLatestFrame(hideRecommendOverlay = false)
                    if (peekFrame != null) {
                        val peekBlocks = withContext(Dispatchers.Default) {
                            analyzer.extractAvailableBlocks(peekFrame, calibration)
                        }
                        peekFrame.recycle()
                        val sig = peekBlocks.keys.sorted().joinToString(",") + ":" +
                            peekBlocks.entries.sortedBy { it.key }.joinToString("|") { "${it.value.width}x${it.value.height}:${it.value.cellCount}" }
                        if (sig == lastRecommendSlotSignature) {
                            delay(400L)
                            continue
                        }
                    }
                    if (copyLiveMediaFrame() == null) {
                        // 폴백 takeScreenshot 사용 시에만 1초 쿨다운 대기
                        delay(1050L)
                    }
                }

                val frame = captureLatestFrame(hideRecommendOverlay = true)
                if (frame == null) {
                    setUiStatus("실시간 화면 수신 대기 중...", "수신대기", "#FFD180")
                    delay(500L)
                    continue
                }

                try {
                    val now = System.currentTimeMillis()
                    if (!controller.state.value.isAutoCalibrated || now - lastAutoCalibrateMs > 5000L) {
                        val detectedCal = withContext(Dispatchers.Default) {
                            analyzer.autoCalibrateBoard(frame)
                                ?: analyzer.refineBoardRectByGridLines(frame, calibration)
                        }
                        calibration = detectedCal
                        controller.markAutoCalibrated(true)
                        lastAutoCalibrateMs = now
                    }

                    val currentScore = withContext(Dispatchers.Default) {
                        analyzer.extractScore(frame, calibration)
                    }
                    controller.updateCurrentScore(currentScore)
                    if (controller.state.value.mode == HelperMode.IDLE) {
                        frame.recycle()
                        break
                    }

                    var capturedGrid: Array<BooleanArray>? = null
                    val analysis = withContext(Dispatchers.Default) {
                        val grid = analyzer.extractBoardGrid(frame, calibration)
                        capturedGrid = grid
                        val boardMask = solver.boardFromGrid(grid)
                        val detected = analyzer.extractDetectedBlocks(frame, calibration)
                        latestSlotCenters = detected.mapValues { it.value.centerX to it.value.centerY }
                        val blocks = detected.mapValues { it.value.shape }
                        solver.observeBlocks(blocks)
                        val occupied = java.lang.Long.bitCount(boardMask)
                        val solved = resolveWithTurnLock(boardMask, blocks)
                        Triple(occupied, blocks.size, solved)
                    }

                    val (occupied, blockCount, solveResult) = analysis
                    if (controller.state.value.mode == HelperMode.RECOMMEND && solveResult != null) {
                        val curBlocks = solveResult.steps.map { it.slotIndex to it.block }
                        lastRecommendSlotSignature = curBlocks.map { it.first }.sorted().joinToString(",") + ":" +
                            curBlocks.sortedBy { it.first }.joinToString("|") { "${it.second.width}x${it.second.height}:${it.second.cellCount}" }
                    }
                    controller.updateSolveResult(solveResult)
                    if (solveResult == null) {
                        setUiStatus(
                            "인식: 보드 ${occupied}칸, 블록 ${blockCount}개 (해 탐색 실패)",
                            "인식 ${occupied}/${blockCount}",
                            "#FFD180"
                        )
                    }

                    if (controller.state.value.mode == HelperMode.AUTO_PLAY && solveResult != null && capturedGrid != null) {
                        executeLiveServoAutoPlay(solveResult, frame, capturedGrid!!)
                    } else {
                        frame.recycle()
                    }
                } catch (e: Exception) {
                    if (!frame.isRecycled) frame.recycle()
                    setUiStatus("분석 오류: ${e.message}", "오류", "#FF8A80")
                }

                val hasLiveStream = copyLiveMediaFrame()?.also { it.recycle() } != null
                delay(if (hasLiveStream) 250L else 1050L)
            }
        }
    }

    private fun resolveWithTurnLock(
        boardMask: Long,
        blocks: Map<Int, com.blockblast.helper.model.BlockShape>
    ): com.blockblast.helper.model.SolveResult? {
        val currentLocked = lockedPlan
        if (blocks.size in 1..2 && currentLocked != null) {
            val placedStep = currentLocked.steps.firstOrNull { !blocks.containsKey(it.slotIndex) }
            val expectedMask = expectedNextBoardMask
            val followedPlan = expectedMask == null || boardMask == expectedMask
            val matchingSteps = currentLocked.steps.filter { blocks.containsKey(it.slotIndex) }

            if (followedPlan &&
                placedStep != null &&
                matchingSteps.size == blocks.size &&
                matchingSteps.all { solver.canPlace(boardMask, it.block, it.boardRow, it.boardCol) }
            ) {
                val nextFirst = matchingSteps.firstOrNull()
                expectedNextBoardMask = if (nextFirst != null) {
                    val placed = solver.placeBlock(boardMask, nextFirst.block, nextFirst.boardRow, nextFirst.boardCol)
                    solver.clearLines(placed).first
                } else null
                return currentLocked.copy(steps = matchingSteps)
            }
        }

        val fresh = solver.solve(boardMask, blocks)
        lockedPlan = fresh
        val firstStep = fresh?.steps?.firstOrNull()
        expectedNextBoardMask = if (firstStep != null) {
            val placed = solver.placeBlock(boardMask, firstStep.block, firstStep.boardRow, firstStep.boardCol)
            solver.clearLines(placed).first
        } else null
        return fresh
    }

    /**
     * 실시간 30fps 폐루프 시각 서보잉(Closed-loop Visual Servoing):
     * 이동 중 매 ~95ms마다 실시간 화면 프레임으로 목표 칸과의 남은 거리를 측정하고,
     * 손가락을 떼지 않은 채 즉시 궤적을 꺾어 거리 (0, 0)에 도달했을 때만 내려놓는다.
     */
    private suspend fun executeLiveServoAutoPlay(
        result: com.blockblast.helper.model.SolveResult,
        initialBeforeFrame: Bitmap,
        initialBeforeGrid: Array<BooleanArray>
    ) {
        val service = AutoDragAccessibilityService.instance
        if (service == null) {
            initialBeforeFrame.recycle()
            return
        }

        var currentBeforeFrame = initialBeforeFrame
        var currentBeforeGrid = initialBeforeGrid
        val dragScale = 1.46f

        try {
            for ((idx, step) in result.steps.withIndex()) {
                if (controller.state.value.mode != HelperMode.AUTO_PLAY) break
                if (controller.tickTimerAndCheckStop()) break

                val baseLift = controller.state.value.dragOffsetMultiplier
                val initialLiftY = baseLift * calibration.boardCellSize

                val (startX, startY) = latestSlotCenters[step.slotIndex] ?: calibration.slotCenter(step.slotIndex)
                val centerRow = step.boardRow + (step.block.height - 1) / 2f
                val centerCol = step.boardCol + (step.block.width - 1) / 2f
                val blockCenterX = calibration.boardRect.left + (centerCol + 0.5f) * calibration.boardCellSize
                val blockCenterY = calibration.boardRect.top + (centerRow + 0.5f) * calibration.boardCellSize

                val targetX = (startX + (blockCenterX - startX) / dragScale).coerceIn(40f, screenWidth - 40f)
                val targetY = (startY + (blockCenterY - (startY - initialLiftY)) / dragScale).coerceIn(40f, screenHeight - 60f)

                var handle = service.beginServoDrag(startX, startY, targetX, targetY, settleHoldMs = 75L)
                    ?: run {
                        setUiStatus("자동 드래그 제스처가 취소되었습니다.", "드래그취소", "#FF8A80")
                        lockedPlan = null
                        return
                    }

                var alignedAndDropped = false
                // 최대 4회 연속 실시간 피드백 추적 (~95ms 간격)
                for (attempt in 0 until 4) {
                    val liveFrame = copyLiveMediaFrame()
                        ?: if (attempt == 0) {
                            delay(950L)
                            service.captureScreenBitmap().first
                        } else null

                    if (liveFrame == null) {
                        // 프레임 미수신 시 안전하게 현재 위치에서 종료하지 않고 1회 더 시도
                        val nextHandle = service.stepServoDrag(handle, handle.currentX, handle.currentY, 80L)
                        if (nextHandle == null) break
                        handle = nextHandle
                        continue
                    }

                    val correction = withContext(Dispatchers.Default) {
                        analyzer.detectPreviewCorrection(
                            beforeBitmap = currentBeforeFrame,
                            previewBitmap = liveFrame,
                            beforeGrid = currentBeforeGrid,
                            block = step.block,
                            targetRow = step.boardRow,
                            targetCol = step.boardCol,
                            calibration = calibration
                        )
                    }
                    liveFrame.recycle()

                    if (correction == null) {
                        // 유효 미리보기 없음 -> 안전하게 슬롯으로 되돌려 게임 보호
                        service.cancelHoldDrag(handle)
                        setUiStatus("미리보기 이탈 → 안전 취소(제자리 복귀)", "안전취소", "#FFD180")
                        lockedPlan = null
                        return
                    }

                    val (deltaRow, deltaCol) = correction
                    if (deltaRow == 0 && deltaCol == 0) {
                        // 목표 칸과 오차 0 도달 -> 즉시 드롭
                        alignedAndDropped = service.finishHoldDrag(handle, handle.currentX, handle.currentY)
                        break
                    }

                    // 남은 거리(deltaRow, deltaCol)만큼 손가락을 떼지 않은 채 실시간 이동
                    controller.reportPreviewCorrection(deltaRow, deltaCol)
                    val nextX = (handle.currentX + (deltaCol * calibration.boardCellSize) / dragScale)
                        .coerceIn(40f, screenWidth - 40f)
                    val nextY = (handle.currentY + (deltaRow * calibration.boardCellSize) / dragScale)
                        .coerceIn(40f, screenHeight - 60f)

                    val movedHandle = service.stepServoDrag(handle, nextX, nextY, durationMs = 95L)
                    if (movedHandle == null) {
                        lockedPlan = null
                        return
                    }
                    handle = movedHandle
                }

                if (!alignedAndDropped) {
                    // 마지막까지 0거리 미도달 시 안전 취소
                    service.cancelHoldDrag(handle)
                    lockedPlan = null
                    return
                }

                if (idx < result.steps.lastIndex) {
                    delay(280L)
                    val nextFrame = copyLiveMediaFrame() ?: service.captureScreenBitmap().first
                    if (nextFrame != null) {
                        val afterBlocks = withContext(Dispatchers.Default) {
                            analyzer.extractAvailableBlocks(nextFrame, calibration)
                        }
                        if (afterBlocks.containsKey(step.slotIndex)) {
                            nextFrame.recycle()
                            setUiStatus("배치 미완료 감지 → 1순위 재시도", "1순위재시도", "#FFD180")
                            lockedPlan = null
                            return
                        }
                        currentBeforeFrame.recycle()
                        currentBeforeFrame = nextFrame
                        currentBeforeGrid = withContext(Dispatchers.Default) {
                            analyzer.extractBoardGrid(nextFrame, calibration)
                        }
                    }
                }
            }
            lockedPlan = null
        } finally {
            if (!currentBeforeFrame.isRecycled) currentBeforeFrame.recycle()
        }
    }

    private fun setupVirtualDisplay() {
        releaseCaptureResources()
        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ reader ->
                val image = try {
                    reader.acquireLatestImage()
                } catch (_: Exception) {
                    null
                } ?: return@setOnImageAvailableListener

                try {
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * screenWidth
                    val rawBitmap = Bitmap.createBitmap(
                        screenWidth + rowPadding / pixelStride,
                        screenHeight,
                        Bitmap.Config.ARGB_8888
                    )
                    rawBitmap.copyPixelsFromBuffer(buffer)
                    val cropped = Bitmap.createBitmap(rawBitmap, 0, 0, screenWidth, screenHeight)
                    if (cropped !== rawBitmap) rawBitmap.recycle()

                    synchronized(frameLock) {
                        latestFrameBitmap?.recycle()
                        latestFrameBitmap = cropped
                    }
                } catch (_: Exception) {
                } finally {
                    image.close()
                }
            }, captureHandler)
        }

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "BlockBlastLiveCapture",
            screenWidth,
            screenHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            null
        )
    }

    private fun releaseCaptureResources() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null
        synchronized(frameLock) {
            latestFrameBitmap?.recycle()
            latestFrameBitmap = null
        }
    }

    private fun startForegroundNotification(hasProjection: Boolean) {
        val channelId = "blockblast_helper_channel"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            channelId,
            "BlockBlast 플로팅 도우미",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)

        val notification = Notification.Builder(this, channelId)
            .setContentTitle("BlockBlast 실시간 추적 실행 중")
            .setContentText("실시간 피드백으로 블록을 정확히 배치합니다.")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val type = if (hasProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            startForeground(1001, notification, type)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1001, notification)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        workerJob?.cancel()
        serviceScope.cancel()
        releaseCaptureResources()
        captureThread?.quitSafely()
        captureThread = null
        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection?.stop()
        if (::floatingView.isInitialized) windowManager.removeView(floatingView)
        if (::hintOverlayView.isInitialized) windowManager.removeView(hintOverlayView)
    }

    companion object {
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
    }
}
