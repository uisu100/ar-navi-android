package com.uisu.arnavi

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/**
 * TMAP · Kakao 자동차 길찾기 REST 클라이언트 (자동 폴백).
 *
 * - Kakao: GET  https://apis-navi.kakaomobility.com/v1/directions  (Authorization: KakaoAK {key})
 * - TMAP : POST https://apis.openapi.sk.com/tmap/routes?version=1     (appKey: {key})
 *
 * 자동(AUTO) 모드에서는 **TMAP 키가 있으면 TMAP 먼저 호출**하고,
 * HTTP 429(한도 초과) · 오류 · 타임아웃 · 키 없음 · 응답 해석 실패 시 **자동으로 Kakao 로 전환**한다.
 * KAKAO 모드는 Kakao 우선 → 실패 시 TMAP, TMAP 모드는 TMAP 우선 → 실패 시 Kakao 순으로 시도한다.
 *
 * API 키는 인자로만 받는다(코드에 하드코딩하지 않음, 설정 화면에서 SharedPreferences 로 전달).
 * 응답은 공통 [RoutePlan] (회전 안내 목록 + 폴리라인) 으로 변환되며,
 * 평소 남은 거리 계산은 [RouteTracker] 가 GPS 위치와 폴리라인으로 로컬 계산한다(과도한 API 호출 방지).
 */
class RoutingApiClient(
    private val tmapKey: String,
    private val kakaoKey: String,
    private val timeoutMs: Int = DEFAULT_TIMEOUT_MS
) {

    sealed class Result {
        data class Success(val plan: RoutePlan) : Result()
        data class Failure(
            val provider: NaviSource?,
            val httpCode: Int?,
            val message: String,
            val rateLimited: Boolean = false
        ) : Result()
    }

    /**
     * @param prefer TMAP / KAKAO 면 해당 API 우선(실패 시 다른 API 폴백), 그 외(AUTO)는 TMAP 우선 → Kakao 폴백
     */
    fun requestRoute(origin: GeoPoint, destination: GeoPoint, prefer: NaviSource? = null): Result {
        val canTmap = tmapKey.isNotBlank()
        val canKakao = kakaoKey.isNotBlank()
        if (!canTmap && !canKakao) return Result.Failure(null, null, "API 키 없음")

        val order: List<NaviSource> = when (prefer) {
            NaviSource.KAKAO -> listOf(NaviSource.KAKAO, NaviSource.TMAP)
            else -> listOf(NaviSource.TMAP, NaviSource.KAKAO)
        }

        val failures = ArrayList<String>()
        var lastFailure: Result.Failure? = null

        for (provider in order) {
            if (provider == NaviSource.TMAP && !canTmap) {
                failures.add("티맵 키 없음")
                continue
            }
            if (provider == NaviSource.KAKAO && !canKakao) {
                failures.add("카카오 키 없음")
                continue
            }

            val attempt: Result = try {
                if (provider == NaviSource.TMAP) requestTmap(origin, destination)
                else requestKakao(origin, destination)
            } catch (e: Exception) {
                Result.Failure(provider, null, shortError(e))
            }

            when (attempt) {
                is Result.Success -> {
                    if (failures.isEmpty()) return attempt
                    val note = failures.joinToString(" · ") + " → ${provider.label} 폴백"
                    val p = attempt.plan
                    return Result.Success(
                        RoutePlan(
                            provider = p.provider,
                            steps = p.steps,
                            path = p.path,
                            pathCumMeters = p.pathCumMeters,
                            totalDistanceMeters = p.totalDistanceMeters,
                            totalDurationSeconds = p.totalDurationSeconds,
                            note = note
                        )
                    )
                }
                is Result.Failure -> {
                    lastFailure = attempt
                    failures.add("${provider.label}: ${attempt.message}")
                }
            }
        }

        return Result.Failure(
            provider = lastFailure?.provider,
            httpCode = lastFailure?.httpCode,
            message = failures.joinToString(" / ").ifEmpty { "경로 요청 실패" },
            rateLimited = lastFailure?.rateLimited == true
        )
    }

    // ------------------------------------------------------------------ TMAP

    private fun requestTmap(origin: GeoPoint, destination: GeoPoint): Result {
        val url = "https://apis.openapi.sk.com/tmap/routes?version=1&format=json"
        val body = JSONObject().apply {
            put("startX", origin.lon.toString())
            put("startY", origin.lat.toString())
            put("endX", destination.lon.toString())
            put("endY", destination.lat.toString())
            put("reqCoordType", "WGS84GEO")
            put("resCoordType", "WGS84GEO")
            put("startName", "출발지")
            put("endName", "도착지")
            put("searchOption", "0")
            put("trafficInfo", "Y")
        }.toString()
        val headers = mapOf(
            "appKey" to tmapKey,
            "Content-Type" to "application/json",
            "Accept" to "application/json"
        )
        val http = httpRequest(url, "POST", body, headers)
        if (http.error != null) return Result.Failure(NaviSource.TMAP, null, http.error)
        if (http.code !in 200..299) {
            val rate = http.code == 429
            val msg = if (rate) "호출 한도 초과(429)" else "HTTP ${http.code}" + errorDetail(http.body)
            return Result.Failure(NaviSource.TMAP, http.code, msg, rate)
        }
        return try {
            Result.Success(parseTmapResponse(http.body))
        } catch (e: Exception) {
            Result.Failure(NaviSource.TMAP, http.code, "응답 해석 실패: ${shortError(e)}")
        }
    }

    private fun parseTmapResponse(json: String): RoutePlan {
        val root = JSONObject(json)
        val features = root.optJSONArray("features") ?: throw IllegalStateException("features 없음")
        val path = ArrayList<GeoPoint>()
        val rawSteps = ArrayList<RawStep>()
        var running = 0.0
        var totalDistance = -1.0
        var totalTime = -1.0

        for (i in 0 until features.length()) {
            val feature = features.optJSONObject(i) ?: continue
            val geometry = feature.optJSONObject("geometry") ?: continue
            val geometryType = geometry.optString("type")
            val props = feature.optJSONObject("properties") ?: JSONObject()

            if (i == 0) {
                val td = props.optDouble("totalDistance", -1.0)
                if (!td.isNaN() && td > 0.0) totalDistance = td
                val tt = props.optDouble("totalTime", -1.0)
                if (!tt.isNaN() && tt > 0.0) totalTime = tt
            }

            when (geometryType) {
                "LineString" -> {
                    appendPoints(path, readCoords(geometry.optJSONArray("coordinates")))
                    val d = props.optDouble("distance", 0.0)
                    if (!d.isNaN() && d > 0.0) running += d
                }
                "Point" -> {
                    val point = readCoords(geometry.optJSONArray("coordinates")).firstOrNull() ?: continue
                    val turnType = props.optInt("turnType", -1)
                    val direction = tmapTurnTypeToDirection(turnType) ?: continue
                    val desc = props.optString("description").trim()
                    val name = props.optString("name").trim()
                    val label = desc.ifEmpty { name }.ifEmpty { direction.label }
                    rawSteps.add(RawStep(direction, label, point, turnType))
                }
            }
        }
        return finalizePlan(NaviSource.TMAP, path, rawSteps, totalDistance, totalTime, "")
    }

    // ------------------------------------------------------------------ Kakao

    private fun requestKakao(origin: GeoPoint, destination: GeoPoint): Result {
        val url = "https://apis-navi.kakaomobility.com/v1/directions" +
            "?origin=${origin.lon},${origin.lat}" +
            "&destination=${destination.lon},${destination.lat}" +
            "&priority=RECOMMEND&car_fuel=GASOLINE&car_hipass=false" +
            "&alternatives=false&road_details=false&summary=false"
        val headers = mapOf(
            "Authorization" to "KakaoAK $kakaoKey",
            "Accept" to "application/json"
        )
        val http = httpRequest(url, "GET", null, headers)
        if (http.error != null) return Result.Failure(NaviSource.KAKAO, null, http.error)
        if (http.code !in 200..299) {
            val rate = http.code == 429
            val msg = if (rate) "호출 한도 초과(429)" else "HTTP ${http.code}" + errorDetail(http.body)
            return Result.Failure(NaviSource.KAKAO, http.code, msg, rate)
        }
        return try {
            Result.Success(parseKakaoResponse(http.body))
        } catch (e: Exception) {
            Result.Failure(NaviSource.KAKAO, http.code, "응답 해석 실패: ${shortError(e)}")
        }
    }

    private fun parseKakaoResponse(json: String): RoutePlan {
        val root = JSONObject(json)
        val routes = root.optJSONArray("routes") ?: throw IllegalStateException("routes 없음")
        if (routes.length() == 0) throw IllegalStateException("경로 없음")
        val route = routes.getJSONObject(0)
        val resultCode = route.optInt("result_code", -1)
        if (resultCode != 0) {
            val msg = route.optString("result_msg")
            throw IllegalStateException("결과 코드 $resultCode${if (msg.isNotEmpty()) " ($msg)" else ""}")
        }
        val summary = route.optJSONObject("summary")
        var totalDistance = summary?.optDouble("distance", 0.0) ?: 0.0
        var totalTime = summary?.optDouble("duration", 0.0) ?: 0.0
        if (totalDistance.isNaN()) totalDistance = 0.0
        if (totalTime.isNaN()) totalTime = 0.0

        val path = ArrayList<GeoPoint>()
        val rawSteps = ArrayList<RawStep>()
        val sections = route.optJSONArray("sections")
        if (sections != null) {
            for (s in 0 until sections.length()) {
                val section = sections.optJSONObject(s) ?: continue
                val roads = section.optJSONArray("roads")
                if (roads != null) {
                    for (r in 0 until roads.length()) {
                        val road = roads.optJSONObject(r) ?: continue
                        appendPoints(path, readCoords(road.optJSONArray("vertexes")))
                    }
                }
                val guides = section.optJSONArray("guides")
                if (guides != null) {
                    for (g in 0 until guides.length()) {
                        val guide = guides.optJSONObject(g) ?: continue
                        val type = guide.optInt("type", -1)
                        val direction = kakaoGuideTypeToDirection(type) ?: continue
                        val x = guide.optDouble("x")
                        val y = guide.optDouble("y")
                        if (x.isNaN() || y.isNaN()) continue
                        val name = guide.optString("name").trim()
                        val guidance = guide.optString("guidance").trim()
                        val label = guidance.ifEmpty { name }.ifEmpty { direction.label }
                        rawSteps.add(RawStep(direction, label, GeoPoint(y, x), type))
                    }
                }
            }
        }
        return finalizePlan(NaviSource.KAKAO, path, rawSteps, totalDistance, totalTime, "")
    }

    // ------------------------------------------------------------------ 공통 파싱

    private class RawStep(
        val direction: NavDirection,
        val text: String,
        val point: GeoPoint,
        val typeCode: Int
    )

    /** JSON 좌표 배열을 GeoPoint(lat, lon) 목록으로 변환. [[lon,lat],...] 와 [lon,lat,lon,lat,...] 모두 지원. */
    private fun readCoords(coords: JSONArray?): List<GeoPoint> {
        val out = ArrayList<GeoPoint>()
        if (coords == null || coords.length() == 0) return out
        val first = coords.opt(0)
        if (first is JSONArray) {
            for (i in 0 until coords.length()) {
                val pair = coords.optJSONArray(i) ?: continue
                if (pair.length() >= 2) {
                    val lon = pair.optDouble(0)
                    val lat = pair.optDouble(1)
                    if (!lon.isNaN() && !lat.isNaN()) out.add(GeoPoint(lat, lon))
                }
            }
        } else if (coords.length() >= 2) {
            var i = 0
            while (i + 1 < coords.length()) {
                val lon = coords.optDouble(i)
                val lat = coords.optDouble(i + 1)
                if (!lon.isNaN() && !lat.isNaN()) out.add(GeoPoint(lat, lon))
                i += 2
            }
        }
        return out
    }

    private fun appendPoints(target: MutableList<GeoPoint>, points: List<GeoPoint>) {
        for (p in points) {
            if (target.isEmpty()) {
                target.add(p)
                continue
            }
            val last = target[target.size - 1]
            if (last.lat != p.lat || last.lon != p.lon) target.add(p)
        }
    }

    private fun finalizePlan(
        provider: NaviSource,
        pathIn: List<GeoPoint>,
        rawSteps: List<RawStep>,
        totalDist: Double,
        totalDur: Double,
        note: String
    ): RoutePlan {
        if (rawSteps.isEmpty()) throw IllegalStateException("회전 안내가 없습니다")
        val path = if (pathIn.size >= 2) pathIn else rawSteps.map { it.point }

        val cum = DoubleArray(path.size)
        var acc = 0.0
        for (i in 1 until path.size) {
            acc += GeoUtils.haversineMeters(path[i - 1], path[i])
            cum[i] = acc
        }

        val steps = ArrayList<RouteStep>(rawSteps.size)
        var cursor = 0
        for (rs in rawSteps) {
            var best = cursor
            var bestD = Double.MAX_VALUE
            for (k in cursor until path.size) {
                val d = GeoUtils.distanceSqDeg(rs.point, path[k])
                if (d < bestD) {
                    bestD = d
                    best = k
                }
            }
            cursor = best
            val text = rs.text.ifBlank { rs.direction.label }
            steps.add(RouteStep(rs.direction, text, rs.point, best, rs.typeCode))
        }

        val total = if (totalDist > 0.0) totalDist else acc
        return RoutePlan(provider, steps, path, cum, total, totalDur, note)
    }

    private fun errorDetail(body: String): String {
        if (body.isBlank()) return ""
        return try {
            val obj = JSONObject(body)
            val err = obj.optJSONObject("error")
            val msg = err?.optString("message").orEmpty().ifEmpty { obj.optString("message") }
            if (msg.isNotBlank()) " · " + msg.take(80) else ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun shortError(e: Exception): String = when (e) {
        is SocketTimeoutException -> "타임아웃"
        else -> e.message ?: e.javaClass.simpleName
    }

    // ------------------------------------------------------------------ HTTP

    private class HttpResult(val code: Int, val body: String, val error: String?)

    private fun httpRequest(
        url: String,
        method: String,
        body: String?,
        headers: Map<String, String>
    ): HttpResult {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                instanceFollowRedirects = false
                for ((k, v) in headers) setRequestProperty(k, v)
            }
            if (body != null) {
                conn.doOutput = true
                conn.outputStream.use { out -> out.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = if (stream != null) {
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            } else {
                ""
            }
            return HttpResult(code, text, null)
        } catch (e: SocketTimeoutException) {
            return HttpResult(0, "", "타임아웃(${timeoutMs / 1000}초)")
        } catch (e: Exception) {
            return HttpResult(0, "", "네트워크 오류: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 6000

        /** TMAP 자동차 경로안내 turnType → 공통 방향. 0~7 은 "안내 없음" 이라 null. */
        fun tmapTurnTypeToDirection(turnType: Int): NavDirection? = when (turnType) {
            11 -> NavDirection.STRAIGHT
            12, 16, 17, 44, 102, 105, 112, 115, 118 -> NavDirection.LEFT
            13, 18, 19, 43, 101, 104, 111, 114, 117 -> NavDirection.RIGHT
            14, 15, 136 -> NavDirection.UTURN
            51, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63 -> NavDirection.STRAIGHT
            52 -> NavDirection.LEFT
            53 -> NavDirection.RIGHT
            71, 72 -> NavDirection.STRAIGHT
            73, 74 -> NavDirection.RIGHT
            75, 76 -> NavDirection.LEFT
            103, 106, 113, 116 -> NavDirection.STRAIGHT
            119, 120, 121, 122, 123, 124, 130 -> NavDirection.STRAIGHT
            131, 132, 133, 134, 135 -> NavDirection.RIGHT
            137, 138, 139, 140, 141 -> NavDirection.LEFT
            142 -> NavDirection.STRAIGHT
            150, 151 -> NavDirection.STRAIGHT
            182, 183 -> NavDirection.STRAIGHT
            184, 185, 186, 187, 188, 189 -> NavDirection.STRAIGHT
            191, 192, 193, 194 -> NavDirection.STRAIGHT
            201, 203 -> NavDirection.STRAIGHT
            233 -> NavDirection.STRAIGHT
            else -> null
        }

        /** Kakao Mobility Directions 가이드 type → 공통 방향. 100(출발지)은 null. */
        fun kakaoGuideTypeToDirection(type: Int): NavDirection? = when (type) {
            0, 7, 10, 14, 15, 16, 17, 29, 41 -> NavDirection.STRAIGHT
            1, 5, 8, 11 -> NavDirection.LEFT
            2, 6, 9, 12 -> NavDirection.RIGHT
            3, 23, 35, 75 -> NavDirection.UTURN
            in 18..22 -> NavDirection.RIGHT
            in 24..28 -> NavDirection.LEFT
            in 30..34 -> NavDirection.RIGHT
            in 36..40 -> NavDirection.LEFT
            42, 45 -> NavDirection.STRAIGHT
            43, 46 -> NavDirection.LEFT
            44, 47 -> NavDirection.RIGHT
            48 -> NavDirection.LEFT
            49 -> NavDirection.RIGHT
            61, 62 -> NavDirection.STRAIGHT
            in 70..74 -> NavDirection.RIGHT
            in 76..80 -> NavDirection.LEFT
            81, 82, 83, 84, 85, 86 -> NavDirection.STRAIGHT
            101 -> NavDirection.STRAIGHT
            1000 -> NavDirection.STRAIGHT
            300, 301 -> NavDirection.STRAIGHT
            else -> null
        }
    }
}

/**
 * 경로([RoutePlan])를 따라 현재 GPS 위치에서 "다음 회전 안내"와 남은 거리를 로컬 계산한다.
 * 평소에는 API 를 다시 호출하지 않고, 경로 이탈(offPathMeters) 여부만 판단한다.
 */
class RouteTracker {
    data class Progress(
        val direction: NavDirection,
        val distanceToManeuverMeters: Double,
        val remainingMeters: Double,
        val text: String,
        val stepIndex: Int,
        val nearestPathIndex: Int,
        val offPathMeters: Double,
        val finished: Boolean
    )

    private var plan: RoutePlan? = null
    private var stepIndex: Int = 0
    private var nearestIdx: Int = 0

    val routePlan: RoutePlan?
        get() = plan

    fun setPlan(p: RoutePlan) {
        plan = p
        stepIndex = 0
        nearestIdx = 0
    }

    fun clear() {
        plan = null
        stepIndex = 0
        nearestIdx = 0
    }

    fun update(position: GeoPoint): Progress? {
        val p = plan ?: return null
        if (p.path.isEmpty() || p.steps.isEmpty()) return null

        // 현재 위치 근처(뒤 10개 ~ 앞 60개 점)에서 가장 가까운 경로 점 찾기
        val from = (nearestIdx - 10).coerceAtLeast(0)
        val to = (nearestIdx + 60).coerceAtMost(p.path.size - 1)
        var best = nearestIdx
        var bestD = Double.MAX_VALUE
        for (k in from..to) {
            val d = GeoUtils.distanceSqDeg(position, p.path[k])
            if (d < bestD) {
                bestD = d
                best = k
            }
        }
        nearestIdx = best

        // 안내 지점을 8m 이상 지나면 다음 회전 안내로 넘어간다
        while (stepIndex < p.steps.size - 1) {
            val cur = p.steps[stepIndex]
            val passedMeters = p.pathCumMeters[nearestIdx] - p.pathCumMeters[cur.pathIndex]
            if (passedMeters > STEP_PASS_HYSTERESIS_M) stepIndex++ else break
        }

        val step = p.steps[stepIndex]
        val distToStep = (p.pathCumMeters[step.pathIndex] - p.pathCumMeters[nearestIdx]).coerceAtLeast(0.0)
        val remaining = (p.pathCumMeters[p.pathCumMeters.size - 1] - p.pathCumMeters[nearestIdx]).coerceAtLeast(0.0)
        val offPath = GeoUtils.approxMetersFromSqDeg(bestD)

        return Progress(
            direction = step.direction,
            distanceToManeuverMeters = distToStep,
            remainingMeters = remaining,
            text = step.text,
            stepIndex = stepIndex,
            nearestPathIndex = nearestIdx,
            offPathMeters = offPath,
            finished = remaining <= ARRIVED_METERS
        )
    }

    companion object {
        const val STEP_PASS_HYSTERESIS_M = 8.0
        const val ARRIVED_METERS = 15.0
    }
}
