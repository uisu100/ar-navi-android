package com.uisu.arnavi

import androidx.camera.core.ImageFormat
import androidx.camera.core.ImageProxy
import kotlin.math.max
import kotlin.math.min

/**
 * 정차 중 신호등 빨강 → 초록/파랑(청록) 변경 감지 (참고용 보조 기능, 순수 Kotlin · 외부 모델 없음).
 *
 * 동작 조건 (모두 만족할 때만 1회 트리거):
 *  1. 정차 중: GPS 속도 <= 3 km/h. 속도를 모르면 안전상 동작하지 않는다(설정의 테스트 모드에서만 동작).
 *  2. 카메라 프레임 상단 중앙 ROI(높이 8% ~ 42%, 너비 20% ~ 80%)에서 고채도 빨강 픽셀 클러스터가
 *     1.5초 이상 안정적으로 유지되어 "무장(armed)" 상태가 된다.
 *  3. 무장 상태에서 초록/청록(파랑 포함) 픽셀 클러스터가 0.7초(0.6~0.8초) 이상 연속 검출된다.
 *  4. 중복 알림 방지: 마지막 트리거 후 8초 쿨다운.
 *  5. 출발(속도 > 5 km/h) 시 빨강/무장 상태를 자동 초기화한다.
 *
 * 주행 중 빨간불 정차 경고는 하지 않는다(정차 중 빨강 → 초록 변경만 알림).
 * 한계: 역광·흰색 포화(빨간 LED 가 하얗게 날아감), 네온사인/전광판(빨강·초록), 신호등이 ROI 밖에 있는 경우,
 *       차량 전면 유리 반사 등에서는 오검출 또는 미검출이 생길 수 있다. 반드시 직접 신호를 확인해야 한다.
 */
class TrafficLightDetector(
    private val sampleW: Int = DEFAULT_SAMPLE_W,
    private val sampleH: Int = DEFAULT_SAMPLE_H
) {
    private val redMask = BooleanArray(sampleW * sampleH)
    private val greenMask = BooleanArray(sampleW * sampleH)

    private var redSinceMs = -1L
    private var greenSinceMs = -1L
    private var armed = false
    private var lastTriggerMs = -1L

    val isArmed: Boolean
        get() = armed

    val isActive: Boolean
        get() = redSinceMs >= 0L || greenSinceMs >= 0L || armed

    /** 모든 상태(쿨다운 포함) 초기화. */
    fun reset() {
        redSinceMs = -1L
        greenSinceMs = -1L
        armed = false
        lastTriggerMs = -1L
    }

    /** 기능이 꺼졌을 때 무장/추적 상태만 정리한다(쿨다운은 유지). */
    fun resetIfNeeded() {
        if (isActive) {
            redSinceMs = -1L
            greenSinceMs = -1L
            armed = false
        }
    }

    /**
     * 카메라 프레임 한 장을 분석한다.
     *
     * @param speedKmh 최신 GPS 속도(km/h). 아직 없으면 null
     * @param nowMs SystemClock.elapsedRealtime() 기준 현재 시각
     * @param testMode true 면 속도가 없어도 정차로 간주(책상 테스트용)
     * @return 정차 중 빨강 → 초록 변경이 확정된 바로 그 순간에만 true (1회)
     */
    fun analyze(image: ImageProxy, speedKmh: Float?, nowMs: Long, testMode: Boolean): Boolean {
        val stopped = when {
            speedKmh != null -> speedKmh <= STOPPED_SPEED_KMH
            testMode -> true
            else -> false
        }

        if (!stopped) {
            // 주행 중: 초록 누적을 끊고, 출발(> 5 km/h)이 확인되면 빨강/무장 상태를 자동 초기화
            greenSinceMs = -1L
            if (speedKmh != null && speedKmh > DEPART_SPEED_KMH) {
                redSinceMs = -1L
                armed = false
            }
            return false
        }

        val counts = analyzeColors(image) ?: return false
        val redNow = counts.redPixels >= MIN_RED_PIXELS && counts.redCluster >= MIN_CLUSTER_BLOCK
        val greenNow = counts.greenPixels >= MIN_GREEN_PIXELS && counts.greenCluster >= MIN_CLUSTER_BLOCK

        // 1단계: 빨강이 1.5초 이상 안정적으로 유지되면 무장
        if (redNow) {
            if (redSinceMs < 0L) redSinceMs = nowMs
            if (nowMs - redSinceMs >= RED_STABLE_MS) armed = true
        } else {
            redSinceMs = -1L
        }

        // 2단계: 무장 상태에서 초록/파랑이 0.7초 이상 연속 검출 → 1회 트리거
        if (armed && greenNow) {
            if (greenSinceMs < 0L) greenSinceMs = nowMs
            val greenStable = nowMs - greenSinceMs >= GREEN_STABLE_MS
            val cooldownOk = lastTriggerMs < 0L || nowMs - lastTriggerMs >= COOLDOWN_MS
            if (greenStable && cooldownOk) {
                lastTriggerMs = nowMs
                armed = false
                redSinceMs = -1L
                greenSinceMs = -1L
                return true
            }
        } else if (!greenNow) {
            greenSinceMs = -1L
        }
        return false
    }

    // ------------------------------------------------------------------ 색 분석

    private class ColorCounts(
        val redPixels: Int,
        val greenPixels: Int,
        val redCluster: Int,
        val greenCluster: Int
    )

    private fun analyzeColors(image: ImageProxy): ColorCounts? {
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
        greenMask.fill(false)
        var redCount = 0
        var greenCount = 0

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
                if (hue <= HUE_RED_HALF_WIDTH || hue >= 360f - HUE_RED_HALF_WIDTH) {
                    redMask[idx] = true
                    redCount++
                } else if (hue >= HUE_GREEN_MIN && hue <= HUE_GREEN_MAX) {
                    greenMask[idx] = true
                    greenCount++
                }
            }
        }

        if (redCount < MIN_RED_PIXELS && greenCount < MIN_GREEN_PIXELS) {
            return ColorCounts(redCount, greenCount, 0, 0)
        }
        return ColorCounts(
            redPixels = redCount,
            greenPixels = greenCount,
            redCluster = maxClusterBlock(redMask),
            greenCluster = maxClusterBlock(greenMask)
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

        // 색 · 클러스터 조건
        const val MIN_RED_PIXELS = 4
        const val MIN_GREEN_PIXELS = 4
        const val MIN_CLUSTER_BLOCK = 3
        const val MIN_SATURATION = 0.50f
        const val MIN_VALUE = 0.35f
        const val MIN_CHROMA = 60f

        private const val HUE_RED_HALF_WIDTH = 18f
        private const val HUE_GREEN_MIN = 135f
        private const val HUE_GREEN_MAX = 222f

        const val DEFAULT_SAMPLE_W = 96
        const val DEFAULT_SAMPLE_H = 54
    }
}
