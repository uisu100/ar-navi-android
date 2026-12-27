package com.uisu.arnavi

import android.content.Context
import android.content.SharedPreferences

/**
 * 앱 로컬 설정 저장소 (SharedPreferences, MODE_PRIVATE).
 * - 백업 비활성화(매니페스트 allowBackup=false) 로 API 키가 클라우드 백업으로 나가지 않게 한다.
 * - API 키는 코드에 하드코딩하지 않고 여기(사용자가 설정 화면에서 입력한 값)에서만 읽는다.
 * - v2: 유도선 색상 모드(SKY 기본 / NEON_BLUE / PINK / GREEN), 커브 자동 길이 조절(40~150%),
 *       4등식 신호등 HUD, 어린이 보호구역 제한속도 시뮬레이션 설정을 추가했다.
 * - 경로 API(TMAP/Kakao) 응답 데이터는 여기에 저장하지 않는다(메모리에만 유지).
 */
class AppPrefs(context: Context) {

    private val p: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ---------------------------------------------------------------- 유도선 표시 설정

    var vpHeight: Int
        get() = p.getInt(KEY_VP_HEIGHT, DEFAULT_VP_HEIGHT).coerceIn(MIN_VP_HEIGHT, MAX_VP_HEIGHT)
        set(value) = p.edit().putInt(KEY_VP_HEIGHT, value.coerceIn(MIN_VP_HEIGHT, MAX_VP_HEIGHT)).apply()

    var guideWidth: Int
        get() = p.getInt(KEY_GUIDE_WIDTH, DEFAULT_GUIDE_WIDTH).coerceIn(MIN_WIDTH, MAX_WIDTH)
        set(value) = p.edit().putInt(KEY_GUIDE_WIDTH, value.coerceIn(MIN_WIDTH, MAX_WIDTH)).apply()

    var guideTilt: Int
        get() = p.getInt(KEY_GUIDE_TILT, DEFAULT_GUIDE_TILT).coerceIn(MIN_TILT, MAX_TILT)
        set(value) = p.edit().putInt(KEY_GUIDE_TILT, value.coerceIn(MIN_TILT, MAX_TILT)).apply()

    var showGuide: Boolean
        get() = p.getBoolean(KEY_SHOW_GUIDE, true)
        set(value) = p.edit().putBoolean(KEY_SHOW_GUIDE, value).apply()

    var laneDetect: Boolean
        get() = p.getBoolean(KEY_LANE, true)
        set(value) = p.edit().putBoolean(KEY_LANE, value).apply()

    var autoDirDemo: Boolean
        get() = p.getBoolean(KEY_AUTO_DIR, true)
        set(value) = p.edit().putBoolean(KEY_AUTO_DIR, value).apply()

    /**
     * 성능 절약(30fps 제한 + 차선/신호 분석 주기 완화).
     * 기본값 OFF: 갤럭시 S25 울트라의 여유 성능을 그대로 쓴다. 켜면 노트8 같은 구형 기기에서 발열·배터리를 아낀다.
     */
    var powerSaver: Boolean
        get() = p.getBoolean(KEY_POWER_SAVER, false)
        set(value) = p.edit().putBoolean(KEY_POWER_SAVER, value).apply()

    /** v2 유도선 색상 모드. 기본 SKY = 2번째 영상 스타일(흰 차폭선 + 하늘색 리본 + 흰 ^ 셰브론). */
    var guideColorMode: GuideColorMode
        get() = GuideColorMode.fromNameOrNull(p.getString(KEY_GUIDE_COLOR_MODE, GuideColorMode.SKY.name))
            ?: GuideColorMode.SKY
        set(value) = p.edit().putString(KEY_GUIDE_COLOR_MODE, value.name).apply()

    /** v2 커브 자동 길이 조절 (직선 reach 1.00 → 급커브 0.42). */
    var adaptiveLength: Boolean
        get() = p.getBoolean(KEY_ADAPTIVE_LENGTH, true)
        set(value) = p.edit().putBoolean(KEY_ADAPTIVE_LENGTH, value).apply()

    /** v2 유도선 길이 수동 배율 (%) — 40~150%. */
    var guideLengthFactor: Int
        get() = p.getInt(KEY_GUIDE_LENGTH_FACTOR, DEFAULT_GUIDE_LENGTH_FACTOR)
            .coerceIn(MIN_GUIDE_LENGTH_FACTOR, MAX_GUIDE_LENGTH_FACTOR)
        set(value) = p.edit()
            .putInt(KEY_GUIDE_LENGTH_FACTOR, value.coerceIn(MIN_GUIDE_LENGTH_FACTOR, MAX_GUIDE_LENGTH_FACTOR))
            .apply()

    // ---------------------------------------------------------------- 내비 모드

    var mode: NaviMode
        get() = NaviMode.fromNameOrNull(p.getString(KEY_MODE, NaviMode.AUTO.name)) ?: NaviMode.AUTO
        set(value) = p.edit().putString(KEY_MODE, value.name).apply()

    // ---------------------------------------------------------------- 정차 중 신호등 출발 알림 (참고용)

    var signalAlertEnabled: Boolean
        get() = p.getBoolean(KEY_SIGNAL_ALERT, true)
        set(value) = p.edit().putBoolean(KEY_SIGNAL_ALERT, value).apply()

    var signalAlertSound: Boolean
        get() = p.getBoolean(KEY_SIGNAL_SOUND, true)
        set(value) = p.edit().putBoolean(KEY_SIGNAL_SOUND, value).apply()

    var signalTestMode: Boolean
        get() = p.getBoolean(KEY_SIGNAL_TEST, false)
        set(value) = p.edit().putBoolean(KEY_SIGNAL_TEST, value).apply()

    /** v2 정차 중 4등식 신호등 HUD (빨강 | 노랑 | ←좌회전 | ↑직진). */
    var signal4Enabled: Boolean
        get() = p.getBoolean(KEY_SIGNAL4_ENABLED, true)
        set(value) = p.edit().putBoolean(KEY_SIGNAL4_ENABLED, value).apply()

    /** v2 어린이 보호구역 · 제한속도 30 이하 중앙 대형 깜빡임 표지판. */
    var schoolZoneAlertEnabled: Boolean
        get() = p.getBoolean(KEY_SCHOOL_ZONE_ALERT, true)
        set(value) = p.edit().putBoolean(KEY_SCHOOL_ZONE_ALERT, value).apply()

    /**
     * v2 제한속도 테스트 시뮬: 0 = 실제 내비(최근 안내 문구에서 파싱), 60 = 일반도로, 30 = 어린이보호구역, 20 = 생활도로.
     */
    var speedLimitTest: Int
        get() = p.getInt(KEY_SPEED_LIMIT_TEST, 0).let { if (it in SPEED_LIMIT_TEST_VALUES) it else 0 }
        set(value) = p.edit()
            .putInt(KEY_SPEED_LIMIT_TEST, if (value in SPEED_LIMIT_TEST_VALUES) value else 0)
            .apply()

    // ---------------------------------------------------------------- 안전 안내 확인

    var safetyAcknowledged: Boolean
        get() = p.getBoolean(KEY_SAFETY_ACK, false)
        set(value) = p.edit().putBoolean(KEY_SAFETY_ACK, value).apply()

    // ---------------------------------------------------------------- 경로 API (로컬 저장 전용)

    var tmapKey: String
        get() = p.getString(KEY_TMAP_KEY, "").orEmpty()
        set(value) = p.edit().putString(KEY_TMAP_KEY, value.trim()).apply()

    var kakaoKey: String
        get() = p.getString(KEY_KAKAO_KEY, "").orEmpty()
        set(value) = p.edit().putString(KEY_KAKAO_KEY, value.trim()).apply()

    var destName: String
        get() = p.getString(KEY_DEST_NAME, "").orEmpty()
        set(value) = p.edit().putString(KEY_DEST_NAME, value.trim()).apply()

    var destLat: String
        get() = p.getString(KEY_DEST_LAT, "").orEmpty()
        set(value) = p.edit().putString(KEY_DEST_LAT, value.trim()).apply()

    var destLon: String
        get() = p.getString(KEY_DEST_LON, "").orEmpty()
        set(value) = p.edit().putString(KEY_DEST_LON, value.trim()).apply()

    /** 저장된 목적지 좌표. 없거나 형식이 틀리면 null. */
    fun destinationOrNull(): GeoPoint? {
        val lat = destLat.toDoubleOrNull() ?: return null
        val lon = destLon.toDoubleOrNull() ?: return null
        if (lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0) return null
        if (lat == 0.0 && lon == 0.0) return null
        return GeoPoint(lat, lon)
    }

    fun resetDisplayDefaults() {
        p.edit()
            .putInt(KEY_VP_HEIGHT, DEFAULT_VP_HEIGHT)
            .putInt(KEY_GUIDE_WIDTH, DEFAULT_GUIDE_WIDTH)
            .putInt(KEY_GUIDE_TILT, DEFAULT_GUIDE_TILT)
            .putBoolean(KEY_SHOW_GUIDE, true)
            .putBoolean(KEY_LANE, true)
            .putBoolean(KEY_AUTO_DIR, true)
            .putBoolean(KEY_POWER_SAVER, false)
            .putString(KEY_GUIDE_COLOR_MODE, GuideColorMode.SKY.name)
            .putBoolean(KEY_ADAPTIVE_LENGTH, true)
            .putInt(KEY_GUIDE_LENGTH_FACTOR, DEFAULT_GUIDE_LENGTH_FACTOR)
            .apply()
    }

    companion object {
        const val PREFS_NAME = "ar_navi_prefs"

        /** v2: 실측 소실점 60% (v1 46%) — 2번째 영상 레퍼런스 기준. */
        const val DEFAULT_VP_HEIGHT = 60
        const val DEFAULT_GUIDE_WIDTH = 70
        const val DEFAULT_GUIDE_TILT = 0
        const val DEFAULT_GUIDE_LENGTH_FACTOR = 100

        const val MIN_VP_HEIGHT = 25
        const val MAX_VP_HEIGHT = 65
        const val MIN_WIDTH = 25
        const val MAX_WIDTH = 120
        const val MIN_TILT = -25
        const val MAX_TILT = 25
        const val MIN_GUIDE_LENGTH_FACTOR = 40
        const val MAX_GUIDE_LENGTH_FACTOR = 150

        /** speedLimitTest 허용값: 0(실제 내비), 60(일반도로), 30(어린이보호구역), 20(생활도로). */
        val SPEED_LIMIT_TEST_VALUES = setOf(0, 60, 30, 20)

        private const val KEY_VP_HEIGHT = "vp_height"
        private const val KEY_GUIDE_WIDTH = "guide_width"
        private const val KEY_GUIDE_TILT = "guide_tilt"
        private const val KEY_SHOW_GUIDE = "show_guide"
        private const val KEY_LANE = "lane_detect"
        private const val KEY_AUTO_DIR = "auto_dir_demo"
        private const val KEY_POWER_SAVER = "power_saver"
        private const val KEY_GUIDE_COLOR_MODE = "guide_color_mode"
        private const val KEY_ADAPTIVE_LENGTH = "adaptive_length"
        private const val KEY_GUIDE_LENGTH_FACTOR = "guide_length_factor"
        private const val KEY_MODE = "navi_mode"
        private const val KEY_SIGNAL_ALERT = "signal_alert_enabled"
        private const val KEY_SIGNAL_SOUND = "signal_alert_sound"
        private const val KEY_SIGNAL_TEST = "signal_test_mode"
        private const val KEY_SIGNAL4_ENABLED = "signal4_enabled"
        private const val KEY_SCHOOL_ZONE_ALERT = "school_zone_alert"
        private const val KEY_SPEED_LIMIT_TEST = "speed_limit_test"
        private const val KEY_SAFETY_ACK = "safety_acknowledged"
        private const val KEY_TMAP_KEY = "tmap_key"
        private const val KEY_KAKAO_KEY = "kakao_key"
        private const val KEY_DEST_NAME = "dest_name"
        private const val KEY_DEST_LAT = "dest_lat"
        private const val KEY_DEST_LON = "dest_lon"
    }
}
