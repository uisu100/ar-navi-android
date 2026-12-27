package com.uisu.arnavi

import android.graphics.PointF
import androidx.camera.core.ImageFormat
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max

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
 * 외부 OpenCV 없이 순수 Kotlin 으로 동작하는 초경량 차선 감지기.
 *
 * 처리 흐름:
 *  1. CameraX ImageAnalysis 의 YUV_420_888 Y(루마) 채널을 160x90 저해상도로 샘플링 (회전 보정 포함)
 *  2. 화면 하단 ROI(48% ~ 100% 높이)를 행 단위로 훑어 흰색/밝은 에지 런(run) 검출
 *  3. 화면 중앙 기준 좌/우 런의 중심을 모아 최소제곱으로 직선 x = a*y + b 추정
 *  4. 좌선은 위로 갈수록 오른쪽으로, 우선은 위로 갈수록 왼쪽으로 모이는지(소실점 방향) 검증
 *  5. 프리뷰(center-crop, fill) 좌표 → 오버레이 화면 정규화 좌표로 변환 후 EMA 평활(alpha 0.35)
 *
 * 성능 절약(powerSaver) ON 이면 MainActivity 가 200ms 주기(약 5fps)로만 호출한다.
 */
class LaneDetector(
    private val sampleW: Int = DEFAULT_SAMPLE_W,
    private val sampleH: Int = DEFAULT_SAMPLE_H
) {
    private var smoothed: LaneResult? = null
    private var missCount = 0
    private val luma = IntArray(sampleW * sampleH)

    val current: LaneResult?
        get() = smoothed

    fun reset() {
        smoothed = null
        missCount = 0
    }

    /**
     * @param image YUV_420_888 ImageAnalysis 프레임 (호출자가 close() 책임)
     * @param viewWidth / viewHeight 오버레이 뷰 크기(px)
     * @param smoothing EMA 평활 계수
     * @return 평활된 차선 결과. 감지 실패가 계속되면 null
     */
    fun detect(
        image: ImageProxy,
        viewWidth: Int,
        viewHeight: Int,
        smoothing: Float = DEFAULT_SMOOTHING
    ): LaneResult? {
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

        val result = detectFromLuma(upW, upH, viewWidth, viewHeight)
        if (result != null) {
            smoothed = smoothed?.lerp(result, smoothing) ?: result
            missCount = 0
        } else {
            missCount++
            if (missCount > MAX_MISS_FRAMES) smoothed = null
        }
        return smoothed
    }

    // ------------------------------------------------------------------ 샘플링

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

    // ------------------------------------------------------------------ 검출

    private fun detectFromLuma(upW: Int, upH: Int, viewWidth: Int, viewHeight: Int): LaneResult? {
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
            }
            if (bestRx >= 0f) {
                rightXs[rightN] = bestRx / w
                rightYs[rightN] = y.toFloat() / h
                rightN++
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

        return LaneResult(
            lb = PointF(mapX(xlB), mapY(yBot)),
            lf = PointF(mapX(xlF), mapY(yFar)),
            rb = PointF(mapX(xrB), mapY(yBot)),
            rf = PointF(mapX(xrF), mapY(yFar))
        )
    }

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
        fun demoLane(vpFraction: Float = 0.46f): LaneResult {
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
    }
}
