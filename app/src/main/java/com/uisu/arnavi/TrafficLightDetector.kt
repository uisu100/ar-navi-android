package com.uisu.arnavi

import android.graphics.ImageFormat
import androidx.camera.core.ImageProxy
import kotlin.math.max
import kotlin.math.min

/** 4등식 신호등 HUD 에 넘기는 한 프레임 판정 결과. */
data class Signal4Reading(
    val state: Signal4State,
    val detected: Boolean,
    val confidence: Float,
    val centerX: Float,
    val centerY: Float,
    val widthFrac: Float
) {
    companion object {
        fun none(): Signal4Reading = Signal4Reading(Signal4State.NONE, false, 0f, 0.5f, 0.30f, 0.21f)
    }
}

data class Signal4AnalyzeResult(
    val reading: Signal4Reading,
    val stateChanged: Boolean,
    val chimeTriggered: Boolean
)

/**
 * 정차 중 한국형 4등식 신호등(`빨강 | 노랑 | ←좌회전 | ↑직진`) 상태 감지 (참고용 보조, 순수 Kotlin · 외부 모델 없음).
 *
 * 동작 조건:
 *  1. 정차 중: GPS 속도 <= 3 km/h. 속도를 모르면 안전상 동작하지 않는다(설정의 테스트 모드에서만 동작).
 *  2. 상단 중앙 ROI(높이 8%~42%, 너비 20%~80%)에서 고채도 빨강/노랑/초록(청록·파랑 포함) 픽셀 클러스터를 찾는다.
 *  3. 초록 계열이 켜졌으면 위치(좌회전 렌즈=3번째 / 직진 렌즈=4번째)로 LEFT · STRAIGHT · LEFT_STRAIGHT 를 구분한다.
 *     - 빨강(또는 노랑) 렌즈를 기준으로 4렌즈 하우징 간격을 추정하고, 초록 클러스터가 좌회전/직진 중 어느 쪽인지 판정.
 *     - 빨강·노랑이 없으면 ROI 상대 위치(0.62 기준)로 추정한다.
 *  4. 상태는 400ms 안정되면 표시 상태가 되고, 빨강 1.5초 무장 뒤 초록 0.7초 유지 시 1회 차임벨 트리거(쿨다운 8초).
 *  5. 출발(> 5 km/h) 시 상태를 자동 초기화한다.
 *
 * 한계(정직): 화살표 모양(←/↑)은 카메라 픽셀의 위치·색만으로 판별하므로 역광·원거리·흰색 포화·네온사인/전광판에서
 *       오탐/미탐이 생길 수 있다. 반드시 직접 신호를 확인해야 한다.
 */
class TrafficLightDetector(
    private val sampleW: Int = DEFAULT_SAMPLE_W,
    private val sampleH: Int = DEFAULT_SAMPLE_H
) {
    private val redMask = BooleanArray(sampleW * sampleH)
    private val yellowMask = BooleanArray(sampleW * sampleH)
    private val greenMask = BooleanArray(sampleW * sampleH)

    private var redSinceMs = -1L
    private var greenSinceMs = -1L
    private var armed = false
    private var lastTriggerMs = -1L

    private var currentState: Signal4State = Signal4State.NONE
    private var candidateState: Signal4State = Signal4State.NONE
    private var candidateSinceMs = -1L

    private var lastCenterX = 0.5f
    private var lastCenterY = 0.30f
    private var lastWidthFrac = 0.21f
    private var lastConfidence = 0f

    val isArmed: Boolean
        get() = armed

    val isActive: Boolean
        get() = redSinceMs >= 0L || greenSinceMs >= 0L || armed || currentState != Signal4State.NONE

    /** 현재 표시 상태(4등식). */
    val state: Signal4State
        get() = currentState

    /** 마지막 판정 결과. */
    var lastReading: Signal4Reading = Signal4Reading.none()
        private set

    /** 모든 상태(쿨다운 포함) 초기화. */
    fun reset() {
        redSinceMs = -1L
        greenSinceMs = -1L
        armed = false
        lastTriggerMs = -1L
        currentState = Signal4State.NONE
        candidateState = Signal4State.NONE
        candidateSinceMs = -1L
        lastCenterX = 0.5f
        lastCenterY = 0.30f
        lastWidthFrac = 0.21f
        lastConfidence = 0f
        lastReading = Signal4Reading.none()
    }

    /** 기능이 꺼졌을 때 무장/추적 상태만 정리한다(쿨다운은 유지). */
    fun resetIfNeeded() {
        if (isActive) {
            redSinceMs = -1L
            greenSinceMs = -1L
            armed = false
            currentState = Signal4State.NONE
            candidateState = Signal4State.NONE
            candidateSinceMs = -1L
            lastReading = Signal4Reading.none()
        }
    }

    /**
     * v1 호환: 정차 중 빨강/노랑 → 초록 계열 변경이 확정된 순간 1회 true.
     */
    fun analyze(image: ImageProxy, speedKmh: Float?, nowMs: Long, testMode: Boolean): Boolean {
        return analyzeFrame(image, speedKmh, nowMs, testMode).chimeTriggered
    }

    /**
     * 카메라 프레임 한 장을 분석한다 (CameraX ImageAnalysis 스레드).
     *
     * @param speedKmh 최신 GPS 속도(km/h). 아직 없으면 null
     * @param nowMs SystemClock.elapsedRealtime() 기준 현재 시각
     * @param testMode true 면 속도가 없어도 정차로 간주(책상 테스트용)
     */
    fun analyzeFrame(image: ImageProxy, speedKmh: Float?, nowMs: Long, testMode: Boolean): Signal4AnalyzeResult {
        val stopped = when {
            speedKmh != null -> speedKmh <= STOPPED_SPEED_KMH
            testMode -> true
            else -> false
        }

        if (!stopped) {
            greenSinceMs = -1L
            candidateState = Signal4State.NONE
            candidateSinceMs = -1L
            if (speedKmh != null && speedKmh > DEPART_SPEED_KMH) {
                redSinceMs = -1L
                armed = false
            }
            val changed = currentState != Signal4State.NONE
            currentState = Signal4State.NONE
            lastConfidence = 0f
            lastReading = Signal4Reading.none()
            return Signal4AnalyzeResult(lastReading, changed, false)
        }

        val stats = analyzeColors(image) ?: run {
            // 색 분석 불가(형식 오류 등) — 기존 상태 유지, 트리거 없음
            return Signal4AnalyzeResult(lastReading, false, false)
        }

        val redLit = stats.redPixels >= MIN_RED_PIXELS && stats.redCluster >= MIN_CLUSTER_BLOCK
        val yellowLit = stats.yellowPixels >= MIN_YELLOW_PIXELS && stats.yellowCluster >= MIN_CLUSTER_BLOCK
        val greenLit = stats.greenPixels >= MIN_GREEN_PIXELS && stats.greenCluster >= MIN_CLUSTER_BLOCK

        val raw: Signal4State = decideState(stats, redLit, yellowLit, greenLit)

        // 400ms 안정화
        if (raw != candidateState) {
            candidateState = raw
            candidateSinceMs = nowMs
        }
        var stateChanged = false
        if (raw != currentState && candidateSinceMs >= 0L && nowMs - candidateSinceMs >= STATE_STABLE_MS) {
            currentState = raw
            stateChanged = true
        }

        // 빨강 1.5초 안정 → 무장
        if (redLit) {
            if (redSinceMs < 0L) redSinceMs = nowMs
            if (nowMs - redSinceMs >= RED_STABLE_MS) armed = true
        } else {
            redSinceMs = -1L
        }

        // 초록 계열 0.7초 안정 추적
        if (greenLit) {
            if (greenSinceMs < 0L) greenSinceMs = nowMs
        } else {
            greenSinceMs = -1L
        }

        // 무장 상태에서 초록 계열이 0.7초 이상 유지되면 1회 차임벨 트리거 (쿨다운 8초)
        var chimeTriggered = false
        if (currentState.isGoLens && armed && greenSinceMs >= 0L) {
            val greenStable = nowMs - greenSinceMs >= GREEN_STABLE_MS
            val cooldownOk = lastTriggerMs < 0L || nowMs - lastTriggerMs >= COOLDOWN_MS
            if (greenStable && cooldownOk) {
                lastTriggerMs = nowMs
                armed = false
                chimeTriggered = true
            }
        }

        // 표시용 신뢰도 · 위치(점등 픽셀 바운딩 박스)
        val litPixels = (if (redLit) stats.redPixels else 0) +
            (if (yellowLit) stats.yellowPixels else 0) +
            (if (greenLit) stats.greenPixels else 0)
        val hasBox = stats.litCount > 0
        if (hasBox) {
            val cxS = (stats.litMinX + stats.litMaxX) * 0.5f
            val cyS = (stats.litMinY + stats.litMaxY) * 0.5f
            val u = cxS / sampleW
            val vv = cyS / sampleH
            lastCenterX = ROI_LEFT + u * (ROI_RIGHT - ROI_LEFT)
            lastCenterY = ROI_TOP + vv * (ROI_BOTTOM - ROI_TOP)
            lastWidthFrac = (((stats.litMaxX - stats.litMinX + 1).toFloat() / sampleW) * (ROI_RIGHT - ROI_LEFT))
                .coerceIn(0.10f, 0.42f)
        }
        lastConfidence = if (currentState != Signal4State.NONE) {
            (litPixels / 18f).coerceIn(0f, 1f)
        } else {
            0f
        }
        val detected = currentState != Signal4State.NONE
        val reading = Signal4Reading(
            state = currentState,
            detected = detected,
            confidence = lastConfidence,
            centerX = lastCenterX,
            centerY = lastCenterY,
            widthFrac = lastWidthFrac
        )
        lastReading = reading
        return Signal4AnalyzeResult(reading, stateChanged, chimeTriggered)
    }

    // ------------------------------------------------------------------ 4등식 상태 판정

    private fun decideState(stats: ColorStats, redLit: Boolean, yellowLit: Boolean, greenLit: Boolean): Signal4State {
        if (greenLit) {
            // 초록 픽셀이 가로로 떨어진 두 덩어리(좌회전 + 직진)인지
            val runs = greenColumnRuns()
            if (runs.size >= 2) {
                val c0 = (runs[0][0] + runs[0][1]) * 0.5f
                val c1 = (runs[runs.size - 1][0] + runs[runs.size - 1][1]) * 0.5f
                if (c1 - c0 >= 4f) return Signal4State.LEFT_STRAIGHT
            }
            val gcx = (stats.greenMinX + stats.greenMaxX) * 0.5f
            val lensW: Float = when {
                redLit -> (stats.redMaxX - stats.redMinX + 1).coerceAtLeast(3).toFloat()
                yellowLit -> (stats.yellowMaxX - stats.yellowMinX + 1).coerceAtLeast(3).toFloat()
                else -> 0f
            }
            val straight: Boolean = when {
                redLit -> {
                    // 빨강 렌즈(1번째) 중심 = housingLeft + 0.5·lensW → 좌회전(3번째) 중심 2.5·lensW, 직진(4번째) 3.5·lensW
                    val boundary = stats.redMinX + 3.0f * lensW
                    gcx > boundary
                }
                yellowLit -> {
                    // 노랑 렌즈(2번째) 중심 = housingLeft + 1.5·lensW → 경계 = 노랑 중심 + 1.5·lensW
                    val boundary = (stats.yellowMinX + stats.yellowMaxX) * 0.5f + 1.5f * lensW
                    gcx > boundary
                }
                else -> (gcx / (sampleW - 1).toFloat()) >= 0.62f
            }
            return if (straight) Signal4State.STRAIGHT else Signal4State.LEFT
        }
        if (redLit) return Signal4State.RED
        if (yellowLit) return Signal4State.YELLOW
        return Signal4State.NONE
    }

    /** greenMask 열(column)에서 픽셀이 있는 열을 모아, 2열 이하 간격은 합친 런 목록을 만든다. */
    private fun greenColumnRuns(): List<IntArray> {
        val runs = ArrayList<IntArray>()
        var start = -1
        var prev = -1
        for (x in 0 until sampleW) {
            var has = false
            for (y in 0 until sampleH) {
                if (greenMask[y * sampleW + x]) {
                    has = true
                    break
                }
            }
            if (has) {
                if (start < 0) {
                    start = x
                    prev = x
                } else if (x - prev > 2) {
                    if (prev - start + 1 >= 2) runs.add(intArrayOf(start, prev))
                    start = x
                    prev = x
                } else {
                    prev = x
                }
            }
        }
        if (start >= 0 && prev - start + 1 >= 2) runs.add(intArrayOf(start, prev))
        return runs
    }

    // ------------------------------------------------------------------ 색 분석

    private class ColorStats(
        val redPixels: Int,
        val yellowPixels: Int,
        val greenPixels: Int,
        val redCluster: Int,
        val yellowCluster: Int,
        val greenCluster: Int,
        val redMinX: Int,
        val redMaxX: Int,
        val yellowMinX: Int,
        val yellowMaxX: Int,
        val greenMinX: Int,
        val greenMaxX: Int,
        val litCount: Int,
        val litMinX: Int,
        val litMaxX: Int,
        val litMinY: Int,
        val litMaxY: Int
    )

    private fun analyzeColors(image: ImageProxy): ColorStats? {
        if (image.format != ImageFormat.YUV_420_888) return null
        val planes = image.planes
        if (planes.size < 3) return null
        val srcW = image.width
        val srcH = image.height
        if (srcW <= 0 || srcH <= 0) return null

        val rotation = normalizeRotationDegrees(image.imageInfo.rotationDegrees)
        val rotated = rotation == 90 || rotation == 270
        val upW = if (rotated) srcH else srcW
        val upH = if (rotated) srcW else srcH

        val yBuf = planes[0].buffer
        val uBuf = planes[1].buffer
        val vBuf = planes[2].buffer
        val yRow = planes[0].rowStride
        val yPix = planes[0].pixelStride
        val uRow = planes[1].rowStride
        val uPix = planes[1].pixelStride
        val vRow = planes[2].rowStride
        val vPix = planes[2].pixelStride
        val yLim = yBuf.limit()
        val uLim = uBuf.limit()
        val vLim = vBuf.limit()

        // 상단 중앙 ROI: 높이 8%~42%, 너비 20%~80%
        val x0 = (ROI_LEFT * upW).toInt().coerceIn(0, upW - 1)
        val x1 = (ROI_RIGHT * upW).toInt().coerceIn(x0 + 1, upW)
        val y0 = (ROI_TOP * upH).toInt().coerceIn(0, upH - 1)
        val y1 = (ROI_BOTTOM * upH).toInt().coerceIn(y0 + 1, upH)
        val roiW = x1 - x0
        val roiH = y1 - y0

        redMask.fill(false)
        yellowMask.fill(false)
        greenMask.fill(false)
        var redCount = 0
        var yellowCount = 0
        var greenCount = 0
        var redMinX = Int.MAX_VALUE
        var redMaxX = -1
        var yellowMinX = Int.MAX_VALUE
        var yellowMaxX = -1
        var greenMinX = Int.MAX_VALUE
        var greenMaxX = -1
        var litMinX = Int.MAX_VALUE
        var litMaxX = -1
        var litMinY = Int.MAX_VALUE
        var litMaxY = -1
        var litCount = 0

        for (sy in 0 until sampleH) {
            val uy = y0 + (((sy + 0.5f) * roiH) / sampleH).toInt().coerceIn(0, roiH - 1)
            for (sx in 0 until sampleW) {
                val ux = x0 + (((sx + 0.5f) * roiW) / sampleW).toInt().coerceIn(0, roiW - 1)

                val bx: Int
                val by: Int
                when (rotation) {
                    90 -> {
                        bx = uy
                        by = srcH - 1 - ux
                    }
                    180 -> {
                        bx = srcW - 1 - ux
                        by = srcH - 1 - uy
                    }
                    270 -> {
                        bx = srcW - 1 - uy
                        by = ux
                    }
                    else -> {
                        bx = ux
                        by = uy
                    }
                }

                val yi = by * yRow + bx * yPix
                if (yi < 0 || yi >= yLim) continue
                val cx = bx shr 1
                val cy = by shr 1
                val ui = cy * uRow + cx * uPix
                val vi = cy * vRow + cx * vPix
                if (ui < 0 || ui >= uLim || vi < 0 || vi >= vLim) continue

                // YUV(제한 범위) → RGB 근사
                val yRaw = (yBuf.get(yi).toInt() and 0xFF) - 16
                val uf = (uBuf.get(ui).toInt() and 0xFF) - 128f
                val vf = (vBuf.get(vi).toInt() and 0xFF) - 128f
                val yf = if (yRaw < 0) 0f else yRaw * 1.164f
                val r = (yf + 1.596f * vf).coerceIn(0f, 255f)
                val g = (yf - 0.392f * uf - 0.813f * vf).coerceIn(0f, 255f)
                val b = (yf + 2.017f * uf).coerceIn(0f, 255f)

                val maxc = max(r, max(g, b))
                val minc = min(r, min(g, b))
                val chroma = maxc - minc

                // 고채도 · 밝은 픽셀만 후보로
                if (maxc < MIN_VALUE * 255f || chroma < MIN_CHROMA) continue
                if (chroma / maxc < MIN_SATURATION) continue

                val hue = hueDegrees(r, g, b, maxc, chroma)
                val idx = sy * sampleW + sx
                val isRed = hue <= HUE_RED_HALF_WIDTH || hue >= 360f - HUE_RED_HALF_WIDTH
                val isYellow = hue >= HUE_YELLOW_MIN && hue <= HUE_YELLOW_MAX
                val isGreen = hue >= HUE_GREEN_MIN && hue <= HUE_GREEN_MAX
                if (!isRed && !isYellow && !isGreen) continue

                litCount++
                if (sx < litMinX) litMinX = sx
                if (sx > litMaxX) litMaxX = sx
                if (sy < litMinY) litMinY = sy
                if (sy > litMaxY) litMaxY = sy

                if (isRed) {
                    redMask[idx] = true
                    redCount++
                    if (sx < redMinX) redMinX = sx
                    if (sx > redMaxX) redMaxX = sx
                } else if (isYellow) {
                    yellowMask[idx] = true
                    yellowCount++
                    if (sx < yellowMinX) yellowMinX = sx
                    if (sx > yellowMaxX) yellowMaxX = sx
                } else {
                    greenMask[idx] = true
                    greenCount++
                    if (sx < greenMinX) greenMinX = sx
                    if (sx > greenMaxX) greenMaxX = sx
                }
            }
        }

        val redCluster = if (redCount >= MIN_RED_PIXELS) maxClusterBlock(redMask) else 0
        val yellowCluster = if (yellowCount >= MIN_YELLOW_PIXELS) maxClusterBlock(yellowMask) else 0
        val greenCluster = if (greenCount >= MIN_GREEN_PIXELS) maxClusterBlock(greenMask) else 0

        return ColorStats(
            redPixels = redCount,
            yellowPixels = yellowCount,
            greenPixels = greenCount,
            redCluster = redCluster,
            yellowCluster = yellowCluster,
            greenCluster = greenCluster,
            redMinX = if (redMaxX >= 0) redMinX else 0,
            redMaxX = if (redMaxX >= 0) redMaxX else 0,
            yellowMinX = if (yellowMaxX >= 0) yellowMinX else 0,
            yellowMaxX = if (yellowMaxX >= 0) yellowMaxX else 0,
            greenMinX = if (greenMaxX >= 0) greenMinX else 0,
            greenMaxX = if (greenMaxX >= 0) greenMaxX else 0,
            litCount = litCount,
            litMinX = if (litMaxX >= 0) litMinX else 0,
            litMaxX = if (litMaxX >= 0) litMaxX else 0,
            litMinY = if (litMaxY >= 0) litMinY else 0,
            litMaxY = if (litMaxY >= 0) litMaxY else 0
        )
    }

    private fun hueDegrees(r: Float, g: Float, b: Float, maxc: Float, chroma: Float): Float {
        if (chroma <= 0f) return 0f
        val h = when {
            maxc == r -> 60f * (((g - b) / chroma) % 6f)
            maxc == g -> 60f * (((b - r) / chroma) + 2f)
            else -> 60f * (((r - g) / chroma) + 4f)
        }
        return if (h < 0f) h + 360f else h
    }

    /** 3x3 이웃 창 안의 최대 픽셀 수 — 흩어진 잡음 1~2픽셀 대신 작은 클러스터를 요구한다. */
    private fun maxClusterBlock(mask: BooleanArray): Int {
        var best = 0
        for (y in 1 until sampleH - 1) {
            for (x in 1 until sampleW - 1) {
                if (!mask[y * sampleW + x]) continue
                var s = 0
                for (dy in -1..1) {
                    val row = (y + dy) * sampleW
                    for (dx in -1..1) {
                        if (mask[row + x + dx]) s++
                    }
                }
                if (s > best) best = s
            }
        }
        return best
    }

    companion object {
        // 상단 중앙 ROI (화면 기준 정규화 좌표)
        const val ROI_LEFT = 0.20f
        const val ROI_RIGHT = 0.80f
        const val ROI_TOP = 0.08f
        const val ROI_BOTTOM = 0.42f

        // 속도 · 시간 조건
        const val STOPPED_SPEED_KMH = 3.0f
        const val DEPART_SPEED_KMH = 5.0f
        const val RED_STABLE_MS = 1500L
        const val GREEN_STABLE_MS = 700L
        const val COOLDOWN_MS = 8000L
        const val STATE_STABLE_MS = 400L

        // 색 · 클러스터 조건
        const val MIN_RED_PIXELS = 4
        const val MIN_GREEN_PIXELS = 4
        const val MIN_YELLOW_PIXELS = 4
        const val MIN_CLUSTER_BLOCK = 3
        const val MIN_SATURATION = 0.50f
        const val MIN_VALUE = 0.35f
        const val MIN_CHROMA = 60f

        private const val HUE_RED_HALF_WIDTH = 18f
        private const val HUE_YELLOW_MIN = 22f
        private const val HUE_YELLOW_MAX = 62f
        private const val HUE_GREEN_MIN = 80f
        private const val HUE_GREEN_MAX = 250f

        const val DEFAULT_SAMPLE_W = 96
        const val DEFAULT_SAMPLE_H = 54
    }
}
