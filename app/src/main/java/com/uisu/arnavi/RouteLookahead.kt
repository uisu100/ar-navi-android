package com.uisu.arnavi

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/**
 * v2 핵심 — TMAP / Kakao 경로 폴리라인(위경도 좌표열) 미리보기(Look-ahead 투영).
 *
 * 현재 GPS 위치·헤딩(bearing) 기준으로 전방 0~180m 경로를 차량 좌표(Xv 오른쪽 +m, Zv 전방 +m)로 변환한 뒤,
 * 카메라 원근 투영식 `px = cx + f·Xv/Zv`, `py = yh + f·h/Zv` (f = H / (2·tan(FOV/2)), FOV 55°, h = 1.35m)
 * 으로 화면에 그릴 샘플을 만든다. 소실점 높이 yh 는 설정(vpHeightPercent, 기본 60%)을 쓴다.
 *
 *  - 곡률(κ)로 급커브를 판단해 도달 길이 reach 를 직선 1.00 → 급커브 0.42 로 자동 조절한다(τ≈0.35s EMA).
 *  - 시야각(FOV) 좌우 한계와 헤딩 편차(≈54°)를 벗어나는 지점 앞에서 자동으로 자른다.
 *  - 카메라 차선 검출([LaneDetector])은 경로가 없을 때만 단독 차선 추적으로 쓰고,
 *    경로가 있을 때는 차로 중심 좌우 오프셋 보정(±0.5m 클램프) 보조로만 사용한다.
 *
 * 약관 준수: [RoutePlan] (TMAP/Kakao 응답 데이터)은 RouteTracker 가 메모리에만 보관하며,
 * 이 클래스는 디스크·SharedPreferences 어디에도 저장하지 않는다(24시간 이상 저장 금지).
 */
class RouteLookahead(
    val lookaheadMeters: Double = LOOKAHEAD_M,
    val camHeightM: Double = CAM_H_M,
    val laneWidthM: Double = LANE_W_M,
    val fovDeg: Double = FOV_DEG
) {

    /** 차량 좌표 샘플 (Xv: 오른쪽 +m, Zv: 전방 +m). */
    data class Sample(val xv: Float, val zv: Float)

    /**
     * 한 프레임의 투영 입력. [samples], [laneLeft], [laneRight] 는 모두 **먼 곳(큰 Zv) → 가까운 곳** 순서다.
     */
    data class Frame(
        val samples: List<Sample>,
        val laneLeft: List<Sample>,
        val laneRight: List<Sample>,
        val drawnMeters: Float,
        val reach: Float,
        val curveLvl: Float,
        val laneHalfWidthM: Float,
        val usedOffsetAssistM: Float,
        val bearingDeg: Float,
        val nearestIndex: Int
    ) {
        val hasPath: Boolean
            get() = samples.size >= 2
    }

    private var lvlEma = 0f
    private var offsetEmaM = 0f
    private var lastUpdateMs = 0L

    /** 마지막으로 계산한 프레임(없으면 null). */
    var lastFrame: Frame? = null
        private set

    fun reset() {
        lvlEma = 0f
        offsetEmaM = 0f
        lastUpdateMs = 0L
        lastFrame = null
    }

    /**
     * @param plan 경로(메모리). null 이면 null 반환 + 초기화
     * @param position 현재 GPS 위치
     * @param bearingDegIn GPS 헤딩(도, 0=북, 시계방향 +). null 이면 경로 접선으로 대체
     * @param nearestIndex [RouteTracker] 가 찾은 현재 위치 근처 경로 점 인덱스
     * @param lateralOffsetAssistM 차선 검출 오프셋 보정값(m, + = 차로 중심이 차량 오른쪽). null 이면 보정 없음
     */
    fun update(
        plan: RoutePlan?,
        position: GeoPoint,
        bearingDegIn: Float?,
        nearestIndex: Int,
        nowMs: Long,
        adaptiveLength: Boolean,
        lengthFactorPercent: Int,
        lateralOffsetAssistM: Float?
    ): Frame? {
        val dtMs = if (lastUpdateMs > 0L) (nowMs - lastUpdateMs).coerceIn(1L, 500L) else 20L
        lastUpdateMs = nowMs

        val path = plan?.path
        val cum = plan?.pathCumMeters
        if (plan == null || path == null || cum == null || path.size < 2 || cum.size != path.size) {
            reset()
            return null
        }

        val nIdx = nearestIndex.coerceIn(0, path.size - 1)
        val bearingDeg = bearingDegIn ?: bearingFromPath(path, nIdx)
        val bRad = Math.toRadians(bearingDeg.toDouble())
        val cosLat = cos(Math.toRadians(position.lat))
        val metersPerDegLat = METERS_PER_DEG_LAT
        val metersPerDegLon = METERS_PER_DEG_LAT * cosLat
        val sinB = sin(bRad)
        val cosB = cos(bRad)

        fun toVehicleXv(p: GeoPoint): Double {
            val dNorth = (p.lat - position.lat) * metersPerDegLat
            val dEast = (p.lon - position.lon) * metersPerDegLon
            return dEast * cosB - dNorth * sinB
        }

        fun toVehicleZv(p: GeoPoint): Double {
            val dNorth = (p.lat - position.lat) * metersPerDegLat
            val dEast = (p.lon - position.lon) * metersPerDegLon
            return dEast * sinB + dNorth * cosB
        }

        // 경로 진행 방향(앞 점 → 뒤 점)으로 전방 경로점을 모은다: [xv, zv, ahead, headingRad]
        val cumStart = cum[nIdx]
        val rawPts = ArrayList<DoubleArray>()
        var k = nIdx
        while (k < path.size) {
            val ahead = cum[k] - cumStart
            if (ahead > lookaheadMeters + 10.0) break
            if (ahead > 0.05) {
                val xv = toVehicleXv(path[k])
                val zv = toVehicleZv(path[k])
                val hdg = if (k >= 1) bearingRad(path[k - 1], path[k]) else bRad
                rawPts.add(doubleArrayOf(xv, zv, ahead, hdg))
            }
            k++
        }

        // 현재 위치(0,0,0) + 경로 점 앵커
        val anchors = ArrayList<DoubleArray>()
        anchors.add(doubleArrayOf(0.0, 0.0, 0.0, bRad))
        for (rp in rawPts) {
            val last = anchors[anchors.size - 1]
            if (rp[2] <= last[2] + 0.05) continue
            anchors.add(rp)
        }
        if (anchors.size < 2) {
            lastFrame = null
            return null
        }

        // 1.5m 간격으로 보간 (앞 거리 순, 1.8m → lookahead)
        val dense = ArrayList<DoubleArray>() // [xv, zv, ahead]
        var seg = 0
        var a = 1.8
        while (a <= lookaheadMeters) {
            while (seg < anchors.size - 2 && anchors[seg + 1][2] < a) seg++
            val a0 = anchors[seg]
            val a1 = anchors[seg + 1]
            val denom = (a1[2] - a0[2]).coerceAtLeast(1e-6)
            val t = ((a - a0[2]) / denom).coerceIn(0.0, 1.0)
            dense.add(doubleArrayOf(a0[0] + (a1[0] - a0[0]) * t, a0[1] + (a1[1] - a0[1]) * t, a))
            a += SAMPLE_STEP_M
        }
        if (dense.size < 2) {
            lastFrame = null
            return null
        }

        // 곡률: 전방 22m 이내 최대 |κ| (kNear), 60m 이내 최대 |κ| (kFar)
        var kNear = 0.0
        var kFar = 0.0
        var prevHdg = Double.NaN
        var prevA = 0.0
        for (i in 0 until dense.size - 1) {
            val dx = dense[i + 1][0] - dense[i][0]
            val dz = dense[i + 1][1] - dense[i][1]
            val dist = hypot(dx, dz)
            if (dist < 0.2) continue
            val hdg = atan2(dx, dz)
            val midA = (dense[i][2] + dense[i + 1][2]) * 0.5
            if (!prevHdg.isNaN()) {
                var dh = hdg - prevHdg
                while (dh > Math.PI) dh -= 2.0 * Math.PI
                while (dh < -Math.PI) dh += 2.0 * Math.PI
                val ds = (midA - prevA).coerceAtLeast(0.1)
                val kappa = abs(dh) / ds
                if (midA <= 22.0 && kappa > kNear) kNear = kappa
                if (midA <= 60.0 && kappa > kFar) kFar = kappa
            }
            prevHdg = hdg
            prevA = midA
        }
        // 곡률 0.002(1/m, R=500m) → lvl 0 · 0.030(1/m, R=33m) → lvl 1
        val lvlRaw = ((max(kNear, kFar * 0.80) - 0.002) / 0.028).coerceIn(0.0, 1.0).toFloat()
        val alphaT = (1.0 - exp(-dtMs.toDouble() / 350.0)).toFloat()
        lvlEma += (lvlRaw - lvlEma) * alphaT
        lvlEma = lvlEma.coerceIn(0f, 1f)

        // 시야(FOV) 좌우 한계(|Xv|/Zv > 0.46·2·tan(FOV/2)) · 헤딩 편차(>0.95rad ≈ 54°)에서 자르기
        val lateralLimitSlope = 0.92 * tan(Math.toRadians(fovDeg / 2.0))
        var sight = lookaheadMeters
        for (i in 0 until dense.size - 1) {
            val dz = dense[i + 1][1] - dense[i][1]
            val dx = dense[i + 1][0] - dense[i][0]
            if (dz < 0.5) {
                sight = dense[i][2]
                break
            }
            val hdg = atan2(dx, dz)
            val xv = dense[i + 1][0]
            val zv = dense[i + 1][1]
            if (abs(hdg) > 0.95 || abs(xv) > zv * lateralLimitSlope) {
                sight = dense[i + 1][2]
                break
            }
        }

        val reach = adaptiveReachFromLvl(lvlEma, adaptiveLength, lengthFactorPercent)
        val dMax = lookaheadMeters * reach.toDouble()
        val drawn = min(max(min(dMax, sight), 4.0), lookaheadMeters)

        // 차선 검출 오프셋 보정(±0.5m 클램프) — 경로 폴리라인은 차로 중심에 두고 미세 좌우만 맞춘다
        val assist = if (lateralOffsetAssistM != null && !lateralOffsetAssistM.isNaN()) {
            lateralOffsetAssistM.coerceIn(-LaneDetector.MAX_OFFSET_ASSIST_M, LaneDetector.MAX_OFFSET_ASSIST_M)
        } else {
            0f
        }
        offsetEmaM += (assist - offsetEmaM) * 0.25f
        offsetEmaM = offsetEmaM.coerceIn(-LaneDetector.MAX_OFFSET_ASSIST_M, LaneDetector.MAX_OFFSET_ASSIST_M)

        // 먼 곳 → 가까운 곳 순서로 샘플 생성 + 좌우 차폭선(경로 접선의 수직 ±1.75m)
        val farToNear = ArrayList<DoubleArray>()
        for (i in dense.size - 1 downTo 0) {
            if (dense[i][2] <= drawn + 0.01) farToNear.add(dense[i])
        }
        if (farToNear.size < 2) {
            lastFrame = null
            return null
        }
        val samples = ArrayList<Sample>(farToNear.size)
        val laneLeft = ArrayList<Sample>(farToNear.size)
        val laneRight = ArrayList<Sample>(farToNear.size)
        val halfW = (laneWidthM * 0.5).toFloat()
        for (i in 0 until farToNear.size) {
            val p = farToNear[i]
            val near = farToNear[min(i + 1, farToNear.size - 1)]
            val far = farToNear[max(i - 1, 0)]
            var tx = far[0] - near[0]
            var tz = far[1] - near[1]
            val len = hypot(tx, tz)
            if (len < 1e-6) {
                tx = 0.0
                tz = 1.0
            } else {
                tx /= len
                tz /= len
            }
            // 진행 접선(tx, tz)의 오른쪽 수직 벡터 = (tz, -tx)
            val rx = tz
            val rz = -tx
            val cx = p[0] + offsetEmaM
            val cz = p[1]
            samples.add(Sample(cx.toFloat(), cz.toFloat()))
            laneLeft.add(Sample((cx - rx * halfW).toFloat(), (cz - rz * halfW).toFloat()))
            laneRight.add(Sample((cx + rx * halfW).toFloat(), (cz + rz * halfW).toFloat()))
        }

        val frame = Frame(
            samples = samples,
            laneLeft = laneLeft,
            laneRight = laneRight,
            drawnMeters = drawn.toFloat(),
            reach = reach,
            curveLvl = lvlEma,
            laneHalfWidthM = halfW,
            usedOffsetAssistM = offsetEmaM,
            bearingDeg = bearingDeg,
            nearestIndex = nIdx
        )
        lastFrame = frame
        return frame
    }

    companion object {
        const val LOOKAHEAD_M = 180.0
        const val CAM_H_M = 1.35
        const val LANE_W_M = 3.5
        const val FOV_DEG = 55.0

        /** 곡선 자동 길이: 직선 1.00 → 급커브 0.42 */
        const val REACH_STRAIGHT = 1.00f
        const val REACH_SHARP = 0.42f
        const val CHEV_MAX = 6
        const val REACH_EMA_TAU_S = 0.35f

        private const val METERS_PER_DEG_LAT = 111195.0
        private const val SAMPLE_STEP_M = 1.5

        /** 0..1 부드러운 보간. */
        fun smooth01(tIn: Float): Float {
            val t = tIn.coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        /**
         * 곡률 강도 lvl(0 직선 ~ 1 급커브) → 도달 길이 reach.
         * 자동 길이 ON: 1.00 → 0.42 (smoothstep). OFF: 1.00 고정. 길이 배율(40~150%)을 곱한 뒤 0.16..1.0 클램프.
         */
        fun adaptiveReachFromLvl(lvl: Float, adaptiveLength: Boolean, factorPercent: Int): Float {
            val s = smooth01(lvl)
            val base = if (adaptiveLength) REACH_STRAIGHT + (REACH_SHARP - REACH_STRAIGHT) * s else REACH_STRAIGHT
            val factor = (factorPercent / 100f).coerceIn(0.2f, 2.0f)
            return (base * factor).coerceIn(0.16f, 1.0f)
        }

        /** 셰브론 개수 = max(2, round(6 × reach)) → 직선 6개, 급커브 3개. */
        fun chevronCountForReach(reach: Float): Int =
            max(2, (CHEV_MAX * reach.coerceIn(0.2f, 1.0f)).roundToInt())

        /** 두 점 사이 방위각(rad, 0=북, 시계방향 +). */
        fun bearingRad(a: GeoPoint, b: GeoPoint): Double {
            val dNorth = (b.lat - a.lat) * METERS_PER_DEG_LAT
            val dEast = (b.lon - a.lon) * METERS_PER_DEG_LAT * cos(Math.toRadians((a.lat + b.lat) / 2.0))
            return atan2(dEast, dNorth)
        }

        /** 두 점 사이 방위각(도, 0..360). */
        fun bearingDegBetween(a: GeoPoint, b: GeoPoint): Float {
            val deg = Math.toDegrees(bearingRad(a, b)).toFloat()
            return ((deg % 360f) + 360f) % 360f
        }

        private fun bearingFromPath(path: List<GeoPoint>, idx: Int): Float {
            var j = idx + 1
            while (j < path.size) {
                if (GeoUtils.haversineMeters(path[idx], path[j]) >= 3.0) {
                    return bearingDegBetween(path[idx], path[j])
                }
                j++
            }
            if (idx > 0) return bearingDegBetween(path[idx - 1], path[idx])
            return 0f
        }
    }
}
