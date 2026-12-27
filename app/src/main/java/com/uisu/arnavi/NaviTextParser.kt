package com.uisu.arnavi

/**
 * 내비 앱 알림 제목·본문에서 남은 거리와 방향 키워드를 뽑아내는 순수 Kotlin 파서.
 * (예: "300m 앞에서 우회전", "1.2km 후 좌회전", "남은 거리 12.3km", "지하차도 진입")
 */
object NaviTextParser {

    private val DISTANCE_PRIMARY = Regex(
        "(?:남은\\s*거리|잔여\\s*거리|남은거리)\\s*[:：]?\\s*(\\d{1,3}(?:,\\d{3})+|\\d+(?:\\.\\d+)?)\\s*(km|KM|Km|킬로미터|m|M|미터)"
    )

    private val DISTANCE_ANY = Regex(
        "(\\d{1,3}(?:,\\d{3})+|\\d+(?:\\.\\d+)?)\\s*(km|KM|Km|킬로미터|m|M|미터)(?![A-Za-z])"
    )

    private val RE_UTURN = Regex("유턴|유-?턴|U-?턴|U\\s*turn", RegexOption.IGNORE_CASE)
    private val RE_LEFT = Regex("좌회전|좌측|왼쪽|좌측면")
    private val RE_RIGHT = Regex("우회전|우측|오른쪽|우측면")
    private val RE_STRAIGHT = Regex("직진|지하차도|고가|출구|교량|터널|교차로|진입|직행")

    /**
     * 방향 키워드 파싱.
     * 우선순위: 유턴 > 좌회전/좌측 > 우회전/우측 > 직진/지하차도/고가/출구 등.
     * 방향 단서가 없으면 null.
     */
    fun parseDirection(text: String): NavDirection? {
        if (text.isBlank()) return null
        val t = text.replace('\n', ' ')
        if (RE_UTURN.containsMatchIn(t)) return NavDirection.UTURN
        if (RE_LEFT.containsMatchIn(t)) return NavDirection.LEFT
        if (RE_RIGHT.containsMatchIn(t)) return NavDirection.RIGHT
        if (RE_STRAIGHT.containsMatchIn(t)) return NavDirection.STRAIGHT
        return null
    }

    /** 남은 거리(m) 파싱. "남은 거리 N" 을 우선하고, 없으면 첫 번째 거리 표기를 쓴다. */
    fun parseDistanceMeters(text: String): Double? {
        if (text.isBlank()) return null
        val t = text.replace('\n', ' ')
        val m = DISTANCE_PRIMARY.find(t) ?: DISTANCE_ANY.find(t) ?: return null
        val num = m.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
        val unit = m.groupValues[2]
        return when {
            unit.equals("km", ignoreCase = true) || unit == "킬로미터" -> num * 1000.0
            else -> num
        }
    }

    private val RE_SPEED_LIMIT = Regex("(?:제한\\s*속도|속도\\s*제한)\\s*[:：]?\\s*(\\d{2,3})")
    private val RE_SCHOOL_LIMIT = Regex("어린이\\s*보호구역[^\\d]{0,12}(\\d{2,3})")
    private val RE_SCHOOL_ZONE = Regex("어린이\\s*보호구역")

    /**
     * 내비 안내 문구에서 제한속도(km/h)를 찾는다.
     * 예: "어린이 보호구역 제한속도 30", "제한속도 50" → 30 / 50. 없으면 null.
     */
    fun parseSpeedLimitKmh(text: String): Int? {
        if (text.isBlank()) return null
        val t = text.replace('\n', ' ')
        val m = RE_SPEED_LIMIT.find(t) ?: RE_SCHOOL_LIMIT.find(t) ?: return null
        val v = m.groupValues[1].toIntOrNull() ?: return null
        return if (v in 10..120) v else null
    }

    /** 어린이 보호구역 문구가 있는지. */
    fun mentionsSchoolZone(text: String): Boolean =
        text.isNotBlank() && RE_SCHOOL_ZONE.containsMatchIn(text.replace('\n', ' '))
}
