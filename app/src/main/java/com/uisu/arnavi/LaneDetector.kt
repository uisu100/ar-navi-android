package com.uisu.arnavi

import android.graphics.PointF
import android.graphics.ImageFormat
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** 화면 좌표(0..1 정규화)로 표현한 좌/우 차선 결과. lb=좌 하단, lf=좌 상단, rb=우 하단, rf=우 상단. */
data class LaneResult(
    val lb: PointF,
    val lf: PointF,
    val rb: PointF,
    val rf: PointF
) {
    fun lerp(other: LaneResult, alpha: Float): LaneResult {
        val a = alpha.coerceIn(0f, 1f)
        return LaneResult(
            lb = lerpPoint(lb, other.lb, a),
            lf = lerpPoint(lf, other.lf, a),
            rb = lerpPoint(rb, other.rb, a),
            rf = lerpPoint(rf, other.rf, a)
        )
    }

    companion object {
        private fun lerpPoint(p: PointF, q: PointF, a: Float): PointF =
            PointF(p.x + (q.x - p.x) * a, p.y + (q.y - p.y) * a)
    }
}

/** v2 차선 추적 상태: 추적 중 / 직전 커브 보정 유지(≤1.5s) / 탐색 중. */
enum class TrackState { TRACK, HOLD, SEARCH }

/**
 * v2 차선 추적 결과. 좌/우 차선을 각각 x(v) = a·v + b (v = 화면 높이 정규화 0..1, x = 화면 폭 정규화 0..1)
 * 직선으로 유지한다. 신뢰도가 떨어지면 [TrackState.HOLD] 로 직전 모델을 최대 1.5초 유지하고,
 * 그 뒤에는 [TrackState.SEARCH] 로 숨긴다(가짜 직선 삼각형 폴백 금지).
 *
 *  - [curveLvl] 0(직선) ~ 1(급커브): 유도선 자동 길이 조절(reach 1.00 → 0.42)의 입력값.
 *  - [lateralOffsetM] 차로 중심선이 화면 중앙에서 좌우로 벗어난 양(m, + = 차로 중심이 화면 오른쪽).
 *    경로 미리보기 투영 시 차선 검출로 미세 좌우 오프셋 보정(±0.5m 클램프)에만 보조로 쓴다.
 */
data class LaneTrackResult(
    val state: TrackState,
    val confidence: Float,
    val leftA: Float,
    val leftB: Float,
    val rightA: Float,
    val rightB: Float,
    val vTop: Float,
    val vBot: Float,
    val curveLvl: Float,
    val holdMsRemaining: Long,
    val lateralOffsetM: Float
) {
    fun xLeft(v: Float): Float = leftA * v + leftB
    fun xRight(v: Float): Float = rightA * v + rightB
    fun xCenter(v: Float): Float = (xLeft(v) + xRight(v)) * 0.5f
    fun halfWidth(v: Float): Float = ((xRight(v) - xLeft(v)) * 0.5f).coerceAtLeast(0.002f)

    /** NEON 스타일 초록 차선 오버레이([LaneResult])용 변환. */
    fun toLaneResult(): LaneResult = LaneResult(
        lb = PointF(xLeft(vBot), vBot),
        lf = PointF(xLeft(vTop), vTop),
        rb = PointF(xRight(vBot), vBot),
        rf = PointF(xRight(vTop), vTop)
    )

    companion object {
        fun search(): LaneTrackResult = LaneTrackResult(
            state = TrackState.SEARCH,
            confidence = 0f,
            leftA = 0f, leftB = 0.5f,
            rightA = 0f, rightB = 0.5f,
            vTop = 0.62f, vBot = 0.96f,
            curveLvl = 0f, holdMsRemaining = 0L, lateralOffsetM = 0f
        )
    }
}

/** 카메라 회전값(0/90/180/270)을 정규화한다. */
internal fun normalizeRotationDegrees(deg: Int): Int {
    val m = ((deg % 360) + 360) % 360
    return when {
        m < 45 || m >= 315 -> 0
        m < 135 -> 90
        m < 225 -> 180
        else -> 270
    }
}

/**
 * 외부 OpenCV 없이 순수 Kotlin 으로 동작하는 초경량 차선 감지기 (v2: 추적 상태머신 + 커브 강도 + 좌우 오프셋).
 *
 * 처리 흐름:
 *  1. CameraX ImageAnalysis 의 YUV_420_888 Y(루마) 채널을 160x90 저해상도로 샘플링 (회전 보정 포함)
 *  2. 화면 하단 ROI(48% ~ 100% 높이)를 행 단위로 훑어 흰색/밝은 에지 런(run) 검출
 *  3. 화면 중앙 기준 좌/우 런의 중심을 모아 최소제곱으로 직선 x = a*y + b 추정
 *  4. 좌선은 위로 갈수록 오른쪽으로, 우선은 위로 갈수록 왼쪽으로 모이는지(소실점 방향) 검증
 *  5. 프리뷰(center-crop, fill) 좌표 → 오버레이 화면 정규화 좌표로 변환 후 EMA 평활(alpha 0.35)
 *  6. v2: 검출 실패 시 직전 모델 HOLD(≤1500ms) → SEARCH(숨김). 곡률 강도 lvlEma(τ≈0.35s)와
 *     차로 중심 좌우 오프셋(m)을 함께 계산한다.
 *
 * 성능 절약(powerSaver) ON 이면 MainActivity 가 200ms 주기(약 5fps)로만 호출한다.
 */
class LaneDetector(
    private val sampleW: Int = DEFAULT_SAMPLE_W,
    private val sampleH: Int = DEFAULT_SAMPLE_H
) {
    private data class Fit(
        val leftA: Float,
        val leftB: Float,
        val rightA: Float,
        val rightB: Float,
        val vTop: Float,
        val nLeft: Int,
        val nRight: Int,
        val quality: Float
    )

    private var model: Fit? = null
    private var smoothed: LaneResult? = null
    private var missCount = 0
    private var lvlEma = 0f
    private var offsetEmaM = 0f
    private var confidence = 0f
    private var lastDetectAtMs = 0L
    private var lastGoodAtMs = -1L
    private val luma = IntArray(sampleW * sampleH)

    val current: LaneResult?
        get() = smoothed

    /** 마지막으로 계산한 v2 차선 추적 결과. */
    var lastTrack: LaneTrackResult = LaneTrackResult.search()
        private set

    fun reset() {
        model = null
        smoothed = null
        missCount = 0
        lvlEma = 0f
        offsetEmaM = 0f
        confidence = 0f
        lastGoodAtMs = -1L
        lastTrack = LaneTrackResult.search()
    }

    /**
     * v1 호환 API. 평활된 [LaneResult] 를 반환한다(네온 스타일의 초록 차선 오버레이용).
     */
    fun detect(
        image: ImageProxy,
        viewWidth: Int,
        viewHeight: Int,
        smoothing: Float = DEFAULT_SMOOTHING
    ): LaneResult? {
        val track = detectTrack(image, viewWidth, viewHeight)
        if (track.state == TrackState.SEARCH) {
            missCount++
            if (missCount > MAX_MISS_FRAMES) smoothed = null
            return smoothed
        }
        val r = LaneResult(
            lb = PointF(track.xLeft(track.vBot), track.vBot),
            lf = PointF(track.xLeft(track.vTop), track.vTop),
            rb = PointF(track.xRight(track.vBot), track.vBot),
            rf = PointF(track.xRight(track.vTop), track.vTop)
        )
        smoothed = smoothed?.lerp(r, smoothing) ?: r
        missCount = 0
        return smoothed
    }

    /**
     * v2 차선 추적 — CameraX ImageAnalysis 콜백 스레드에서 호출.
     * @param nowMs SystemClock.elapsedRealtime() 기준 시각
     */
    fun detectTrack(
        image: ImageProxy,
        viewWidth: Int,
        viewHeight: Int,
        nowMs: Long = SystemClock.elapsedRealtime()
    ): LaneTrackResult {
        val dtMs = if (lastDetectAtMs > 0L) (nowMs - lastDetectAtMs).coerceIn(1L, 1000L) else 100L
        lastDetectAtMs = nowMs

        val fit: Fit? = try {
            computeFit(image, viewWidth, viewHeight)
        } catch (_: Exception) {
            null
        }

        if (fit != null) {
            val prev = model
            val m: Fit = if (prev != null) {
                Fit(
                    leftA = prev.leftA + (fit.leftA - prev.leftA) * SMOOTH_ALPHA,
                    leftB = prev.leftB + (fit.leftB - prev.leftB) * SMOOTH_ALPHA,
                    rightA = prev.rightA + (fit.rightA - prev.rightA) * SMOOTH_ALPHA,
                    rightB = prev.rightB + (fit.rightB - prev.rightB) * SMOOTH_ALPHA,
                    vTop = prev.vTop + (fit.vTop - prev.vTop) * 0.25f,
                    nLeft = fit.nLeft,
                    nRight = fit.nRight,
                    quality = prev.quality + (fit.quality - prev.quality) * 0.5f
                )
            } else {
                fit
            }
            model = m
            lastGoodAtMs = nowMs
            confidence = m.quality.coerceIn(0f, 1f)

            // 곡률 강도: 먼 곳(vF)과 아래(vB)의 차로 중심 x 차이
            val vF = (m.vTop + 0.35f * (BOTTOM_Y - m.vTop)).coerceIn(m.vTop, BOTTOM_Y - 0.01f)
            val vB = BOTTOM_Y
            val dev = xCenter(m, vF) - xCenter(m, vB)
            val lvlRaw = ((abs(dev) - 0.015f) / 0.14f).coerceIn(0f, 1f)
            val alphaT = (1f - exp(-dtMs.toFloat() / 350f)).coerceIn(0f, 1f)
            lvlEma += (lvlRaw - lvlEma) * alphaT

            // 차로 중심이 화면 중앙에서 벗어난 양(m) — 차로 폭 3.5m 기준 근사
            val laneW = xRight(m, vB) - xLeft(m, vB)
            val offM = if (laneW > 0.02f) {
                ((xCenter(m, vB) - 0.5f) / laneW * LANE_WIDTH_M).coerceIn(-1.5f, 1.5f)
            } else {
                0f
            }
            offsetEmaM += (offM - offsetEmaM) * 0.25f

            val result = LaneTrackResult(
                state = TrackState.TRACK,
                confidence = confidence,
                leftA = m.leftA, leftB = m.leftB,
                rightA = m.rightA, rightB = m.rightB,
                vTop = m.vTop.coerceIn(0.30f, 0.90f),
                vBot = vB,
                curveLvl = lvlEma,
                holdMsRemaining = 0L,
                lateralOffsetM = offsetEmaM
            )
            lastTrack = result
            return result
        }

        // 검출 실패: 직전 모델 HOLD(≤1.5초) → SEARCH(숨김)
        val m = model
        if (m != null && lastGoodAtMs > 0L && nowMs - lastGoodAtMs <= HOLD_MS) {
            val remain = HOLD_MS - (nowMs - lastGoodAtMs)
            val hold = LaneTrackResult(
                state = TrackState.HOLD,
                confidence = (confidence * 0.6f).coerceIn(0f, 1f),
                leftA = m.leftA, leftB = m.leftB,
                rightA = m.rightA, rightB = m.rightB,
                vTop = m.vTop.coerceIn(0.30f, 0.90f),
                vBot = BOTTOM_Y,
                curveLvl = lvlEma,
                holdMsRemaining = remain,
                lateralOffsetM = offsetEmaM
            )
            lastTrack = hold
            return hold
        }

        model = null
        confidence = 0f
        lvlEma = 0f
        offsetEmaM = 0f
        lastGoodAtMs = -1L
        val search = LaneTrackResult.search()
        lastTrack = search
        return search
    }

    // ------------------------------------------------------------------ 검출

    private fun computeFit(image: ImageProxy, viewWidth: Int, viewHeight: Int): Fit? {
        if (image.format != ImageFormat.YUV_420_888) return null
        val planes = image.planes
        if (planes.size < 1) return null
        val srcW = image.width
        val srcH = image.height
        if (srcW <= 0 || srcH <= 0) return null

        val rotation = normalizeRotationDegrees(image.imageInfo.rotationDegrees)
        val rotated = rotation == 90 || rotation == 270
        val upW = if (rotated) srcH else srcW
        val upH = if (rotated) srcW else srcH

        val yPlane = planes[0]
        sampleLuma(
            buffer = yPlane.buffer,
            rowStride = yPlane.rowStride,
            pixelStride = yPlane.pixelStride,
            srcW = srcW,
            srcH = srcH,
            upW = upW,
            upH = upH,
            rotation = rotation
        )
        return detectFromLuma(upW, upH, viewWidth, viewHeight)
    }

    private fun sampleLuma(
        buffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        srcW: Int,
        srcH: Int,
        upW: Int,
        upH: Int,
        rotation: Int
    ) {
        val limit = buffer.limit()
        var idx = 0
        for (sy in 0 until sampleH) {
            val uy = (((sy + 0.5f) * upH) / sampleH).toInt().coerceIn(0, upH - 1)
            for (sx in 0 until sampleW) {
                val ux = (((sx + 0.5f) * upW) / sampleW).toInt().coerceIn(0, upW - 1)
                // 화면 방향(upright) 좌표 → 원본 버퍼 좌표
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
                val bi = by * rowStride + bx * pixelStride
                luma[idx++] = if (bi in 0 until limit) buffer.get(bi).toInt() and 0xFF else 0
            }
        }
    }

    private fun detectFromLuma(upW: Int, upH: Int, viewWidth: Int, viewHeight: Int): Fit? {
        val w = sampleW
        val h = sampleH
        val roiTop = (h * ROI_TOP_FRACTION).toInt()
        val roiH = h - roiTop - 2
        if (roiH < 8) return null
        val cx = w / 2f

        val leftXs = FloatArray(roiH)
        val leftYs = FloatArray(roiH)
        val rightXs = FloatArray(roiH)
        val rightYs = FloatArray(roiH)
        var leftN = 0
        var rightN = 0
        var minRow = Int.MAX_VALUE
        var maxRow = -1

        for (row in 0 until roiH) {
            val y = roiTop + row
            val base = y * w

            var bestLx = -1f
            var bestLw = 0
            var bestRx = -1f
            var bestRw = 0

            fun considerRun(s: Int, e: Int) {
                val rw = e - s + 1
                if (rw > MAX_RUN_WIDTH) return // 너무 넓으면 차선이 아니라 밝은 배경 면
                val rc = (s + e) / 2f
                if (rc < cx - CENTER_MARGIN) {
                    if (rw > bestLw) {
                        bestLw = rw
                        bestLx = rc
                    }
                } else if (rc > cx + CENTER_MARGIN) {
                    if (rw > bestRw) {
                        bestRw = rw
                        bestRx = rc
                    }
                }
            }

            var runStart = -1
            var runPrev = -1
            for (x in 0 until w) {
                val i = base + x
                val lum = luma[i]
                val prev = if (x > 0) luma[i - 1] else lum
                val isWhite = lum >= WHITE_LUMA
                val isBrightEdge = lum >= EDGE_LUMA && (lum - prev) >= EDGE_DELTA
                val hit = isWhite || isBrightEdge

                if (hit) {
                    if (runStart < 0) {
                        runStart = x
                        runPrev = x
                    } else if (x - runPrev > MAX_RUN_GAP) {
                        considerRun(runStart, runPrev)
                        runStart = x
                        runPrev = x
                    } else {
                        runPrev = x
                    }
                } else if (runStart >= 0 && x - runPrev > MAX_RUN_GAP) {
                    considerRun(runStart, runPrev)
                    runStart = -1
                    runPrev = -1
                }
            }
            if (runStart >= 0) considerRun(runStart, runPrev)

            if (bestLx >= 0f) {
                leftXs[leftN] = bestLx / w
                leftYs[leftN] = y.toFloat() / h
                leftN++
                if (y < minRow) minRow = y
                if (y > maxRow) maxRow = y
            }
            if (bestRx >= 0f) {
                rightXs[rightN] = bestRx / w
                rightYs[rightN] = y.toFloat() / h
                rightN++
                if (y < minRow) minRow = y
                if (y > maxRow) maxRow = y
            }
        }

        val left = fitLineXofY(leftXs, leftYs, leftN) ?: return null
        val right = fitLineXofY(rightXs, rightYs, rightN) ?: return null

        val yBot = BOTTOM_Y
        val yFar = (roiTop.toFloat() / h) + 0.12f * (roiH.toFloat() / h)
        val xlB = left.a * yBot + left.b
        val xlF = left.a * yFar + left.b
        val xrB = right.a * yBot + right.b
        val xrF = right.a * yFar + right.b

        // 좌선은 위로 갈수록 오른쪽으로, 우선은 위로 갈수록 왼쪽으로 모여야 한다
        if (!(xlB < 0.52f && xrB > 0.48f && xlF < xrF && xlB < xlF - 0.01f && xrB > xrF + 0.01f)) return null
        if (abs(xlB) > 1.6f || abs(xrB) > 1.6f) return null
        if (xrF - xlF < 0.02f || xrB - xlB < 0.04f) return null

        // 프리뷰(center-crop, fill) → 화면 정규화 좌표
        val vw = max(1, viewWidth).toFloat()
        val vh = max(1, viewHeight).toFloat()
        val scale = max(vw / upW, vh / upH)
        val dw = upW * scale
        val dh = upH * scale
        val ox = (vw - dw) / 2f
        val oy = (vh - dh) / 2f

        fun mapX(nx: Float): Float = (ox + nx * dw) / vw
        fun mapY(ny: Float): Float = (oy + ny * dh) / vh

        // 직선 x = a*y + b 를 화면 정규화 좌표계(y=화면 높이 비율)로 변환
        val sxScale = (dw / vw) / (dh / vh)
        val aLs = left.a * sxScale
        val bLs = (ox + ((-oy / dh) * left.a + left.b) * dw) / vw
        val aRs = right.a * sxScale
        val bRs = (ox + ((-oy / dh) * right.a + right.b) * dw) / vw

        val topRowNorm = if (maxRow >= minRow) mapY(minRow.toFloat() / h) else mapY(yFar)
        // 검출이 아래쪽에만 몰리면 상단을 약간 내려 안정화
        val vTop = topRowNorm.coerceIn(0.30f, 0.88f)

        val rowsDetected = (leftN + rightN) * 0.5f
        val qRows = (rowsDetected / 20f).coerceIn(0f, 1f)
        val spanNorm = if (maxRow >= minRow) (maxRow - minRow).toFloat() / h else 0f
        val qSpan = (spanNorm / 0.35f).coerceIn(0f, 1f)
        val quality = (0.55f * qRows + 0.45f * qSpan).coerceIn(0f, 1f)

        return Fit(
            leftA = aLs,
            leftB = bLs,
            rightA = aRs,
            rightB = bRs,
            vTop = vTop,
            nLeft = leftN,
            nRight = rightN,
            quality = quality
        )
    }

    private fun xLeft(m: Fit, v: Float): Float = m.leftA * v + m.leftB
    private fun xRight(m: Fit, v: Float): Float = m.rightA * v + m.rightB
    private fun xCenter(m: Fit, v: Float): Float = (xLeft(m, v) + xRight(m, v)) * 0.5f

    private class LineFit(val a: Float, val b: Float)

    private fun fitLineXofY(xs: FloatArray, ys: FloatArray, n: Int): LineFit? {
        if (n < MIN_POINTS) return null
        var sy = 0f
        var sx = 0f
        var syy = 0f
        var sxy = 0f
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (i in 0 until n) {
            val x = xs[i]
            val y = ys[i]
            sy += y
            sx += x
            syy += y * y
            sxy += x * y
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        if (maxY - minY < MIN_Y_SPAN) return null
        val den = n * syy - sy * sy
        if (abs(den) < 1e-6f) return null
        val a = (n * sxy - sx * sy) / den
        val b = (sx - a * sy) / n
        return LineFit(a, b)
    }

    companion object {
        const val DEFAULT_SAMPLE_W = 160
        const val DEFAULT_SAMPLE_H = 90
        const val DEFAULT_SMOOTHING = 0.35f
        const val SMOOTH_ALPHA = 0.35f
        const val HOLD_MS = 1500L
        const val LANE_WIDTH_M = 3.5f

        private const val ROI_TOP_FRACTION = 0.48f
        private const val BOTTOM_Y = 0.96f
        private const val MAX_RUN_WIDTH = 12
        private const val MAX_RUN_GAP = 2
        private const val CENTER_MARGIN = 2f
        private const val MIN_POINTS = 4
        private const val MIN_Y_SPAN = 0.05f
        private const val MAX_MISS_FRAMES = 6

        private const val WHITE_LUMA = 160
        private const val EDGE_LUMA = 125
        private const val EDGE_DELTA = 26

        /** 데모 모드에서 그리는 정면 2차선 도로 차선 (vpFraction = 소실점 높이 비율). */
        fun demoLane(vpFraction: Float = 0.60f): LaneResult {
            val hz = vpFraction.coerceIn(0.25f, 0.65f)
            val nearZ = 4f
            val zB = 4.6f
            val zF = 28f
            val yB = hz + (1f - hz) * nearZ / zB
            val yF = hz + (1f - hz) * nearZ / zF
            val hB = 2.15f / zB
            val hF = 2.15f / zF
            return LaneResult(
                lb = PointF(0.5f - hB, yB),
                lf = PointF(0.5f - hF, yF),
                rb = PointF(0.5f + hB, yB),
                rf = PointF(0.5f + hF, yF)
            )
        }

        /**
         * 데모용(내장 도로) 차선 추적 결과 — 데모 도로의 가장자리 선과 정확히 같은 원근 직선.
         * 실제 카메라 검출이 아니므로 데모 모드에서만 사용한다.
         */
        fun demoTrack(vpFraction: Float = 0.60f): LaneTrackResult {
            val hz = vpFraction.coerceIn(0.25f, 0.65f)
            val nearZ = 4f
            val farZ = 300f
            val vf = hz + (1f - hz) * (nearZ / farZ)
            val xfHalf = 2.15f / farZ
            val xnHalf = 2.15f / nearZ
            val vBot = 1.0f
            // 왼쪽 가장자리: (0.5 - xfHalf, vf) → (0.5 - xnHalf, vBot)
            val leftA = ((0.5f - xnHalf) - (0.5f - xfHalf)) / (vBot - vf)
            val leftB = (0.5f - xnHalf) - leftA * vBot
            val rightA = ((0.5f + xnHalf) - (0.5f + xfHalf)) / (vBot - vf)
            val rightB = (0.5f + xnHalf) - rightA * vBot
            return LaneTrackResult(
                state = TrackState.TRACK,
                confidence = 0.95f,
                leftA = leftA, leftB = leftB,
                rightA = rightA, rightB = rightB,
                vTop = (vf + 0.02f).coerceIn(0.25f, hz + 0.10f),
                vBot = vBot,
                curveLvl = 0f,
                holdMsRemaining = 0L,
                lateralOffsetM = 0f
            )
        }

        /** 테스트/검증용: 두 직선에서 [LaneTrackResult] 를 만든다. */
        fun syntheticTrack(
            leftA: Float, leftB: Float, rightA: Float, rightB: Float,
            vTop: Float = 0.60f, vBot: Float = 0.96f,
            curveLvl: Float = 0f, state: TrackState = TrackState.TRACK,
            confidence: Float = 0.9f
        ): LaneTrackResult = LaneTrackResult(
            state = state, confidence = confidence,
            leftA = leftA, leftB = leftB, rightA = rightA, rightB = rightB,
            vTop = vTop, vBot = vBot, curveLvl = curveLvl, holdMsRemaining = 0L, lateralOffsetM = 0f
        )

        fun clampOffsetM(value: Float): Float = value.coerceIn(-MAX_OFFSET_ASSIST_M, MAX_OFFSET_ASSIST_M)

        const val MAX_OFFSET_ASSIST_M = 0.5f
    }
}
