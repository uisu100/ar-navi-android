package com.uisu.arnavi

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/** 길안내 방향 종류. */
enum class NavDirection(val label: String) {
    STRAIGHT("직진"),
    LEFT("좌회전"),
    RIGHT("우회전"),
    UTURN("유턴"),
    OFF("안내 꺼짐");

    /** 좌/우회전(및 유턴) — 유도선·길안내 카드에서 푸른색을 강하게 강조하는 회전 안내. */
    val isTurn: Boolean
        get() = this == LEFT || this == RIGHT || this == UTURN

    /** 좌회전 · 우회전 — 푸른색 강조 대상. */
    val isBlueTurn: Boolean
        get() = this == LEFT || this == RIGHT

    companion object {
        fun fromNameOrNull(name: String?): NavDirection? {
            if (name == null) return null
            for (d in values()) {
                if (d.name == name) return d
            }
            return null
        }
    }
}

/** 길안내 정보의 출처. */
enum class NaviSource(val label: String, val packageName: String?) {
    TMAP("티맵", "com.skt.tmap.ku"),
    KAKAO("카카오내비", "com.locnall.KimGiSa"),
    NAVER("네이버지도", "com.nhn.android.nmap"),
    API("경로 API", null),
    DEMO("데모", null),
    TEST("수동 테스트", null),
    NONE("대기", null);

    companion object {
        fun fromPackageName(pkg: String?): NaviSource? {
            if (pkg == null) return null
            for (s in values()) {
                if (s.packageName != null && s.packageName == pkg) return s
            }
            return null
        }
    }
}

/** 앱 상단 [자동 / 티맵 / 카카오 / 데모] 모드. */
enum class NaviMode(val label: String) {
    AUTO("자동"),
    TMAP("티맵"),
    KAKAO("카카오"),
    DEMO("데모");

    companion object {
        fun fromNameOrNull(name: String?): NaviMode? {
            if (name == null) return null
            for (m in values()) {
                if (m.name == name) return m
            }
            return null
        }
    }
}

/** 알림 리스너가 파싱한 한 건의 내비 알림. (timestampMs 는 SystemClock.elapsedRealtime 기준) */
data class NaviAlert(
    val source: NaviSource,
    val packageName: String,
    val title: String,
    val body: String,
    val direction: NavDirection?,
    val distanceMeters: Double?,
    val text: String,
    val timestampMs: Long,
    val origin: String = NaviState.ORIGIN_LOCAL
)

/**
 * 정규화된 길안내 상태.
 * 지금은 로컬 NotificationListenerService 가 만들지만, 나중에 노트8 중계(Wi-Fi/Bluetooth)가
 * 같은 구조를 NaviStateBus 에 주입하면 UI 쪽은 수정 없이 그대로 동작한다.
 */
data class NaviState(
    val direction: NavDirection = NavDirection.OFF,
    val distanceMeters: Double? = null,
    val text: String = "",
    val source: NaviSource = NaviSource.NONE,
    val timestampMs: Long = 0L,
    val origin: String = ORIGIN_LOCAL
) {
    companion object {
        const val ORIGIN_LOCAL = "local"
        const val ORIGIN_NOTE8_RELAY = "note8-relay"
    }
}

/**
 * v2 유도선 색상 모드.
 *  - [SKY]  기본값 = 2번째 영상 레퍼런스: 양쪽 흰색 차폭 라인 + 중앙 하늘색 리본 + 흰색 앞향 ^ 셰브론
 *  - [NEON_BLUE] 기존 v1 네온(파랑/청록) 셰브론
 *  - [PINK] 분홍색 유도선
 *  - [GREEN] 초록색 유도선
 */
enum class GuideColorMode(val label: String) {
    SKY("기본 (흰 차폭선 · 하늘색 리본)"),
    NEON_BLUE("네온 (파랑/청록)"),
    PINK("분홍색 유도선"),
    GREEN("초록색 유도선");

    /** v2 클린 렌더링(양쪽 차폭 라인 + 리본 + 앞향 ^ 셰브론)을 쓰는 모드인지. */
    val isCleanStyle: Boolean
        get() = this == SKY

    companion object {
        fun fromNameOrNull(name: String?): GuideColorMode? {
            if (name == null) return null
            for (m in values()) {
                if (m.name == name) return m
            }
            return null
        }
    }
}

/**
 * 한국형 4등식 정차 신호등 상태: 빨강 | 노랑 | ←좌회전 | ↑직진.
 * [NONE] 은 탐색 중/미검출.
 */
enum class Signal4State(val label: String) {
    NONE("탐색 중"),
    RED("빨간불"),
    YELLOW("노란불"),
    LEFT("좌회전 신호"),
    STRAIGHT("직진 신호"),
    LEFT_STRAIGHT("좌회전+직진 신호");

    val isGoLens: Boolean
        get() = this == LEFT || this == STRAIGHT || this == LEFT_STRAIGHT
}

/** 4등식 신호등 상태 + 내비 예정 방향 → 배지 문구/출발 가능/차임벨 판정. */
data class Signal4Eval(
    val main: String,
    val sub: String,
    val canGo: Boolean,
    val chime: Boolean
)

object Signal4Evaluator {

    /**
     * 4등식 신호등 상태와 다음 안내 방향을 비교해 출발 가능 여부를 판정한다.
     *  - 좌회전/유턴 안내 → 좌회전 신호(또는 좌회전+직진)에서 출발 가능
     *  - 직진/우회전 안내 → 직진 신호(또는 좌회전+직진)에서 출발 가능
     */
    fun evaluate(sig: Signal4State, dir: NavDirection): Signal4Eval {
        val left = sig == Signal4State.LEFT || sig == Signal4State.LEFT_STRAIGHT
        val straight = sig == Signal4State.STRAIGHT || sig == Signal4State.LEFT_STRAIGHT
        val wantsLeft = dir == NavDirection.LEFT || dir == NavDirection.UTURN
        val wantsStraight = dir == NavDirection.STRAIGHT || dir == NavDirection.RIGHT
        if (sig == Signal4State.NONE) return Signal4Eval("신호 탐색 중", "정차 중 · 신호등을 찾는 중", false, false)
        if (sig == Signal4State.RED || sig == Signal4State.YELLOW) {
            return Signal4Eval(if (sig == Signal4State.RED) "빨간불" else "노란불", "정지 대기", false, false)
        }
        if (left && straight) {
            return if (wantsLeft && !wantsStraight) {
                Signal4Eval("좌회전 신호 켜짐", "출발 가능 · 전방 확인", true, true)
            } else {
                Signal4Eval("직진 신호 켜짐", "출발 가능 · 전방 확인", true, true)
            }
        }
        if (left) {
            return when {
                wantsLeft -> Signal4Eval("좌회전 신호 켜짐", "출발 가능 · 전방 확인", true, true)
                wantsStraight -> Signal4Eval("좌회전 신호 켜짐", "좌회전 신호만 켜짐 · 정지 대기", false, false)
                else -> Signal4Eval("좌회전 신호 켜짐", "안내 꺼짐 · 전방 확인", false, false)
            }
        }
        // straight only
        return when {
            wantsStraight -> Signal4Eval("직진 신호 켜짐", "출발 가능 · 전방 확인", true, true)
            wantsLeft -> Signal4Eval("직진 신호 켜짐", "직진 신호만 켜짐 · 정지 대기", false, false)
            else -> Signal4Eval("직진 신호 켜짐", "안내 꺼짐 · 전방 확인", false, false)
        }
    }
}

/** 위도/경도 (도 단위). */
data class GeoPoint(val lat: Double, val lon: Double)

/** 경로 위의 한 회전 안내 지점. */
data class RouteStep(
    val direction: NavDirection,
    val text: String,
    val point: GeoPoint,
    val pathIndex: Int,
    val typeCode: Int
)

/**
 * 경로 API(TMAP / Kakao) 응답을 공통 모델로 변환한 결과.
 * path 와 pathCumMeters 는 현재 위치에서 남은 거리를 로컬에서 계산하기 위한 폴리라인이다.
 */
class RoutePlan(
    val provider: NaviSource,
    val steps: List<RouteStep>,
    val path: List<GeoPoint>,
    val pathCumMeters: DoubleArray,
    val totalDistanceMeters: Double,
    val totalDurationSeconds: Double,
    val note: String = ""
) {
    val totalPathMeters: Double
        get() = if (pathCumMeters.isEmpty()) 0.0 else pathCumMeters[pathCumMeters.size - 1]
}

/** 거리 계산 유틸. */
object GeoUtils {
    private const val EARTH_RADIUS_M = 6371000.0

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val toRad = Math.PI / 180.0
        val dLat = (lat2 - lat1) * toRad
        val dLon = (lon2 - lon1) * toRad
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(lat1 * toRad) * cos(lat2 * toRad) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * EARTH_RADIUS_M * Math.asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    fun haversineMeters(a: GeoPoint, b: GeoPoint): Double =
        haversineMeters(a.lat, a.lon, b.lat, b.lon)

    /** 가까운 경로 점을 찾기 위한 근사 제곱 거리(도 단위, 경도는 위도에 맞춰 보정). */
    fun distanceSqDeg(a: GeoPoint, b: GeoPoint): Double {
        val dLat = a.lat - b.lat
        val dLon = (a.lon - b.lon) * cos(Math.toRadians((a.lat + b.lat) / 2.0))
        return dLat * dLat + dLon * dLon
    }

    /** 도 단위 제곱 거리를 대략 미터로 환산 (위도 1도 ≈ 111,195 m). */
    fun approxMetersFromSqDeg(sqDeg: Double): Double = sqrt(sqDeg) * 111195.0

    /** 두 점 사이 대략 미터 (짧은 거리용). */
    fun approxMeters(a: GeoPoint, b: GeoPoint): Double = hypot(a.lat - b.lat, a.lon - b.lon) * 111195.0
}
