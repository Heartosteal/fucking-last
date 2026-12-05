package com.blockblast.helper.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

data class ActiveDragHandle(
    val stroke: GestureDescription.StrokeDescription,
    val startX: Float,
    val startY: Float,
    val currentX: Float,
    val currentY: Float
)

/**
 * AccessibilityService 기반 실시간 시각 피드백 서보잉(Closed-loop Visual Servoing) 드래그 실행기.
 * - beginServoDrag: 블록 픽업 후 목표 부근으로 빠르게 이동
 * - stepServoDrag: 손가락을 떼지 않은 채 실시간 피드백(deltaRow, deltaCol)에 맞춰 95ms 단위로 궤적 수정
 * - finishHoldDrag / cancelHoldDrag: 목표 일치 시 즉시 드롭, 불일치 시 안전 취소
 */
class AutoDragAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 제스처 및 폴백 스크린샷 전용
    }

    override fun onInterrupt() {
        // 서비스 중단 시 호출
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) {
            instance = null
        }
    }

    suspend fun captureScreenBitmap(): Pair<Bitmap?, Int> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return null to -1
        }
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    ContextCompat.getMainExecutor(this),
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            try {
                                val hwBuffer = screenshot.hardwareBuffer
                                val colorSpace = screenshot.colorSpace
                                val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                                hwBuffer.close()
                                val softBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                                hwBitmap?.recycle()
                                if (cont.isActive) cont.resume(softBitmap to 0)
                            } catch (e: Exception) {
                                if (cont.isActive) cont.resume(null to -2)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null to errorCode)
                        }
                    }
                )
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(null to -3)
            }
        }
    }

    /**
     * 실시간 추적 시작: 60ms 픽업 홀드 후 180ms 만에 초기 목표 위치로 이동하고 손가락을 유지한다.
     */
    suspend fun beginServoDrag(
        startX: Float,
        startY: Float,
        targetX: Float,
        targetY: Float,
        settleHoldMs: Long = 75L
    ): ActiveDragHandle? = suspendCancellableCoroutine { cont ->
        val downPath = Path().apply {
            moveTo(startX, startY)
            lineTo(startX, startY - 1f)
        }
        val stroke1 = GestureDescription.StrokeDescription(downPath, 0L, 60L, true)
        val gesture1 = GestureDescription.Builder().addStroke(stroke1).build()

        val ok1 = dispatchGesture(
            gesture1,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (!cont.isActive) return
                    val movePath = Path().apply {
                        moveTo(startX, startY - 1f)
                        lineTo(targetX, targetY)
                    }
                    val stroke2 = stroke1.continueStroke(movePath, 0L, 180L, true)
                    val gesture2 = GestureDescription.Builder().addStroke(stroke2).build()

                    val ok2 = dispatchGesture(
                        gesture2,
                        object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                if (!cont.isActive) return
                                val holdPath = Path().apply {
                                    moveTo(targetX, targetY)
                                    lineTo(targetX, targetY)
                                }
                                val stroke3 = stroke2.continueStroke(holdPath, 0L, settleHoldMs, true)
                                val gesture3 = GestureDescription.Builder().addStroke(stroke3).build()

                                val ok3 = dispatchGesture(
                                    gesture3,
                                    object : GestureResultCallback() {
                                        override fun onCompleted(gestureDescription: GestureDescription?) {
                                            if (cont.isActive) {
                                                cont.resume(ActiveDragHandle(stroke3, startX, startY, targetX, targetY))
                                            }
                                        }

                                        override fun onCancelled(gestureDescription: GestureDescription?) {
                                            if (cont.isActive) cont.resume(null)
                                        }
                                    },
                                    null
                                )
                                if (!ok3 && cont.isActive) cont.resume(null)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(null)
                            }
                        },
                        null
                    )
                    if (!ok2 && cont.isActive) cont.resume(null)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(null)
                }
            },
            null
        )

        if (!ok1 && cont.isActive) cont.resume(null)
    }

    /**
     * 실시간 피드백 1스텝: 손가락을 떼지 않은 채 nextX, nextY로 이동 후 durationMs 동안 유지.
     */
    suspend fun stepServoDrag(
        handle: ActiveDragHandle,
        nextX: Float,
        nextY: Float,
        durationMs: Long = 95L
    ): ActiveDragHandle? = suspendCancellableCoroutine { cont ->
        val path = Path().apply {
            moveTo(handle.currentX, handle.currentY)
            lineTo(nextX, nextY)
        }
        val nextStroke = handle.stroke.continueStroke(path, 0L, durationMs, true)
        val gesture = GestureDescription.Builder().addStroke(nextStroke).build()

        val ok = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) {
                        cont.resume(handle.copy(stroke = nextStroke, currentX = nextX, currentY = nextY))
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(null)
                }
            },
            null
        )
        if (!ok && cont.isActive) cont.resume(null)
    }

    suspend fun finishHoldDrag(
        handle: ActiveDragHandle,
        finalX: Float,
        finalY: Float
    ): Boolean = suspendCancellableCoroutine { cont ->
        val path = Path().apply {
            moveTo(handle.currentX, handle.currentY)
            lineTo(finalX, finalY)
        }
        val dropStroke = handle.stroke.continueStroke(path, 0L, 50L, false)
        val gesture = GestureDescription.Builder().addStroke(dropStroke).build()
        val ok = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            },
            null
        )
        if (!ok && cont.isActive) cont.resume(false)
    }

    suspend fun cancelHoldDrag(handle: ActiveDragHandle): Boolean = suspendCancellableCoroutine { cont ->
        val returnPath = Path().apply {
            moveTo(handle.currentX, handle.currentY)
            lineTo(handle.startX, handle.startY)
        }
        val returnStroke = handle.stroke.continueStroke(returnPath, 0L, 150L, false)
        val gesture = GestureDescription.Builder().addStroke(returnStroke).build()
        val ok = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            },
            null
        )
        if (!ok && cont.isActive) cont.resume(false)
    }

    companion object {
        @Volatile
        var instance: AutoDragAccessibilityService? = null
            private set
    }
}
