package com.uisu.arnavi

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/**
 * 카메라 미리보기 위에 그리는 AR 오버레이 뷰 (v2).
 *
 * 기본값 [GuideColorMode.SKY] — 2번째 영상 레퍼런스 스타일:
 *  - 양쪽 흰색 차폭 라인 (α 0.95, 화면 폭 약 0.52%, 글로우 α 0.16)
 *  - 중앙 하늘색 리본 (rgb(112,196,244) α 0.86, 차로 폭의 42% — guideWidth 70% × 0.60)
 *  - 흰색 앞향 `^` 셰브론 (#FAFCFF) — 꼭짓점이 전방(위쪽)을 향하고 경로 접선 방향으로 회전
 *  - 커브 자동 길이 조절: 직선 reach=1.00(셰브론 6개) → 급커브 reach=0.42(셰브론 3개), 위쪽 5% 페이드아웃
 *  - 경로 미리보기(TMAP/Kakao 폴리라인 원근 투영)가 있으면 경로가 메인, 없으면 카메라 차선 추적이 메인
 *  - 신뢰도 저하 시 직전 커브 유지(HOLD ≤1.5s) → 숨김(SEARCH). 가짜 직선 삼각형 폴백 없음
 *
 * 설정에서 [GuideColorMode.NEON_BLUE](기존 v1 네온 파랑/청록), [GuideColorMode.PINK](분홍색),
 * [GuideColorMode.GREEN](초록색) 색상 모드로 전환하면 기존 발광 셰브론(>>>) + 원형 화살표 + 초록 차선 오버레이를
 * 팔레트 색으로 그린다.
 *
 *  - 성능 절약(powerSaver) ON 이면 약 30fps 프레임 제한 (기본 OFF)
 */
class ArOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    // ---------------------------------------------------------------- 외부 설정 (즉시 반영)

    /** v2 기본 소실점 60% (v1 46%) */
    var vpHeightPercent: Int = 60
    var guideWidthPercent: Int = 70
    var guideTiltDeg: Int = 0
    var showGuide: Boolean = true
    var showLane: Boolean = true
    var powerSaver: Boolean = false
    var guideColorMode: GuideColorMode = GuideColorMode.SKY
    var adaptiveLength: Boolean = true
    var guideLengthFactor: Int = 100

    // ---------------------------------------------------------------- 표시 상태

    private var direction: NavDirection = NavDirection.OFF
    private var laneResult: LaneResult? = null          // NEON 스타일 초록 차선 오버레이용
    private var laneTrack: LaneTrackResult? = null      // v2 차선 추적
    private var routeFrame: RouteLookahead.Frame? = null // v2 경로 미리보기 투영
    private var demoBackdrop: Boolean = false
    private var demoTravelMeters: Double = 0.0
    private var speedKmh: Float = 0f

    private val density: Float
        get() = resources.displayMetrics.density

    // ---------------------------------------------------------------- 애니메이션 루프

    private var attached = false
    private var animationRequested = true
    private var lastFrameAt: Long = 0L

    private val frameRunnable = object : Runnable {
        override fun run() {
            if (!shouldAnimate()) return
            val now = SystemClock.uptimeMillis()
            if (powerSaver) {
                val wait = FRAME_INTERVAL_POWER_SAVER_MS - (now - lastFrameAt)
                if (wait > 0L) {
                    postDelayed(this, wait)
                    return
                }
            }
            lastFrameAt = now
            invalidate()
            postOnAnimation(this)
        }
    }

    private fun shouldAnimate(): Boolean =
        attached && animationRequested && windowVisibility == View.VISIBLE

    private fun schedule() {
        removeCallbacks(frameRunnable)
        if (shouldAnimate()) {
            lastFrameAt = SystemClock.uptimeMillis()
            postOnAnimation(frameRunnable)
        }
    }

    fun startAnimation() {
        animationRequested = true
        schedule()
    }

    fun stopAnimation() {
        animationRequested = false
        removeCallbacks(frameRunnable)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        schedule()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        attached = false
        removeCallbacks(frameRunnable)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == View.VISIBLE) {
            schedule()
        } else {
            removeCallbacks(frameRunnable)
        }
    }

    // ---------------------------------------------------------------- 상태 설정

    fun setDirection(dir: NavDirection) {
        if (direction != dir) {
            direction = dir
            invalidate()
        }
    }

    fun getDirection(): NavDirection = direction

    fun setLaneResult(result: LaneResult?) {
        laneResult = result
    }

    /** v2: 차선 추적 결과 (TRACK / HOLD / SEARCH). */
    fun setLaneTrack(track: LaneTrackResult?) {
        laneTrack = track
        invalidate()
    }

    /** v2: 경로 미리보기 투영 프레임. null 이면 경로 연동 없음(차선 추적으로 폴백). */
    fun setRouteFrame(frame: RouteLookahead.Frame?) {
        routeFrame = frame
        invalidate()
    }

    fun currentLaneTrack(): LaneTrackResult? = laneTrack

    fun currentRouteFrame(): RouteLookahead.Frame? = routeFrame

    fun setDemoState(enabled: Boolean, travelMeters: Double, speedKmhValue: Float) {
        demoBackdrop = enabled
        demoTravelMeters = travelMeters
        speedKmh = speedKmhValue
    }

    fun setSpeedKmh(value: Float) {
        speedKmh = value
    }

    // ---------------------------------------------------------------- 그리기용 페인트 · 패스 (재사용)

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val chevronPath = Path()
    private val arrowPath = Path()
    private val ribbonPath = Path()
    private val leftLinePath = Path()
    private val rightLinePath = Path()
    private val lanePath = Path()
    private val roadPath = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val time = SystemClock.uptimeMillis() / 1000f

        if (demoBackdrop) drawDemoRoad(canvas, w, h)

        val dir = direction

        // ============ v2 기본값: 양쪽 차폭 라인 + 하늘색 리본 + 흰 ^ 셰브론 ============
        if (guideColorMode.isCleanStyle) {
            val guideOn = showGuide && dir != NavDirection.OFF
            val frame = routeFrame
            if (guideOn && frame != null && frame.hasPath) {
                drawRouteLookahead(canvas, w, h, frame)
                return
            }
            val tr = laneTrack
            if (tr != null && tr.state != TrackState.SEARCH) {
                if (guideOn) {
                    drawTrackedLaneStyle(canvas, w, h, tr)
                } else if (showLane) {
                    // 안내 꺼짐(또는 유도선 숨김)일 때도 추적 중인 차폭 라인만은 보여 준다
                    drawTrackedLaneLines(canvas, w, h, tr, paletteFor(guideColorMode))
                }
            }
            // SEARCH(또는 null)면 아무것도 그리지 않는다 — 가짜 직선 삼각형 폴백 금지
            return
        }

        // ============ NEON 계열(파랑/청록 · 분홍 · 초록): 기존 발광 셰브론 렌더링 ============
        if (showLane) {
            val l = laneResult
            if (l != null) drawLaneOverlay(canvas, w, h, l)
        }
        if (showGuide && dir != NavDirection.OFF) {
            drawGuideChevrons(canvas, w, h, time, dir)
            drawNavArrow(canvas, w, h, time, dir)
        }
    }

    // ================================================================ v2 기본 스타일 (차폭 라인 + 리본 + ^ 셰브론)

    private class Sample2(val x: Float, val y: Float, val hw: Float)

    private fun sampleAtY(samples: List<Sample2>, y: Float): Sample2 {
        val n = samples.size
        if (y <= samples[0].y) return samples[0]
        if (y >= samples[n - 1].y) return samples[n - 1]
        for (i in 1 until n) {
            if (samples[i].y >= y) {
                val a = samples[i - 1]
                val b = samples[i]
                val t = (y - a.y) / max(1e-4f, b.y - a.y)
                return Sample2(a.x + (b.x - a.x) * t, y, a.hw + (b.hw - a.hw) * t)
            }
        }
        return samples[n - 1]
    }

    /** 차선 추적 결과로 리본 + 흰 셰브론을 그린다(차폭 라인은 [drawTrackedLaneLines]). */
    private fun drawTrackedLaneStyle(canvas: Canvas, w: Float, h: Float, tr: LaneTrackResult) {
        val pal = paletteFor(guideColorMode)
        if (showLane) drawTrackedLaneLines(canvas, w, h, tr, pal)

        val lvl = if (adaptiveLength) tr.curveLvl else 0f
        val reach = RouteLookahead.adaptiveReachFromLvl(lvl, adaptiveLength, guideLengthFactor)
        val ratio = (guideWidthPercent / 100f * LANE_RIBBON_WIDTH_RATIO).coerceIn(0.10f, 0.90f)
        val sTop = 1f - reach
        val n = 44
        val samples = ArrayList<Sample2>(n + 1)
        for (i in 0..n) {
            val s = sTop + (1f - sTop) * (i.toFloat() / n)
            val v = tr.vTop + (tr.vBot - tr.vTop) * s
            val xl = tr.xLeft(v)
            val xr = tr.xRight(v)
            val hwPx = max(dp(density, 0.6f), (xr - xl) * 0.5f * w * ratio)
            samples.add(Sample2((xl + xr) * 0.5f * w, v * h, hwPx))
        }
        drawRibbonAndChevrons(canvas, w, h, samples, reach)
    }

    /** 추적된 좌·우 차선 x_L(v), x_R(v) 그대로 흰 차폭 라인을 그린다(화면 밖으로 나가면 끊음). */
    private fun drawTrackedLaneLines(canvas: Canvas, w: Float, h: Float, tr: LaneTrackResult, pal: Palette) {
        leftLinePath.reset()
        rightLinePath.reset()
        var startedL = false
        var startedR = false
        val n = 44
        for (i in 0..n) {
            val v = tr.vTop + (tr.vBot - tr.vTop) * (i.toFloat() / n)
            val y = v * h
            val xl = tr.xLeft(v) * w
            val xr = tr.xRight(v) * w
            if (xl > -6f && xl < w + 6f) {
                if (!startedL) {
                    leftLinePath.moveTo(xl, y)
                    startedL = true
                } else {
                    leftLinePath.lineTo(xl, y)
                }
            }
            if (xr > -6f && xr < w + 6f) {
                if (!startedR) {
                    rightLinePath.moveTo(xr, y)
                    startedR = true
                } else {
                    rightLinePath.lineTo(xr, y)
                }
            }
        }
        drawLaneLinePaths(canvas, w, leftLinePath, rightLinePath, pal)
    }

    private fun drawLaneLinePaths(canvas: Canvas, w: Float, left: Path, right: Path, pal: Palette) {
        val lw = max(dp(density, 2f), w * LANE_LINE_WIDTH_FRAC)
        val glowW = max(dp(density, 3f), w * LANE_LINE_GLOW_FRAC)
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeJoin = Paint.Join.ROUND

        strokePaint.color = withAlpha(pal.laneLine, LANE_GLOW_ALPHA)
        strokePaint.strokeWidth = lw + glowW
        canvas.drawPath(left, strokePaint)
        canvas.drawPath(right, strokePaint)

        strokePaint.color = withAlpha(pal.laneLine, LANE_LINE_ALPHA)
        strokePaint.strokeWidth = lw
        canvas.drawPath(left, strokePaint)
        canvas.drawPath(right, strokePaint)
    }

    /**
     * v2 핵심: 경로 미리보기(지도 연동) — 경로 폴리라인 원근 투영.
     * px = cx + f·Xv/Zv, py = yh + f·h/Zv (yh = 소실점, 기본 60%).
     */
    private fun drawRouteLookahead(canvas: Canvas, w: Float, h: Float, frame: RouteLookahead.Frame) {
        val pal = paletteFor(guideColorMode)
        val cx = w * 0.5f
        val yh = h * (vpHeightPercent / 100f).coerceIn(0.25f, 0.65f)
        val focal = h / (2f * tan(Math.toRadians(RouteLookahead.FOV_DEG / 2.0).toFloat()))
        val camH = RouteLookahead.CAM_H_M.toFloat()
        val ratio = (guideWidthPercent / 100f * LANE_RIBBON_WIDTH_RATIO).coerceIn(0.10f, 0.90f)

        if (showLane) {
            drawRouteLaneLines(canvas, w, frame, focal, cx, yh, camH, pal)
        }
        if (!showGuide) return

        val list = ArrayList<Sample2>(frame.samples.size)
        var lastY = -1f
        for (s in frame.samples) {
            if (s.zv < 1.1f) continue
            val px = cx + focal * s.xv / s.zv
            val py = yh + focal * camH / s.zv
            if (py <= lastY + 0.3f) continue
            lastY = py
            val hw = max(dp(density, 0.6f), focal * (frame.laneHalfWidthM * ratio) / s.zv)
            list.add(Sample2(px, py, hw))
        }
        if (list.size < 3) return
        drawRibbonAndChevrons(canvas, w, h, list, frame.reach)
    }

    private fun drawRouteLaneLines(
        canvas: Canvas,
        w: Float,
        frame: RouteLookahead.Frame,
        focal: Float,
        cx: Float,
        yh: Float,
        camH: Float,
        pal: Palette
    ) {
        leftLinePath.reset()
        rightLinePath.reset()
        projectPath(frame.laneLeft, leftLinePath, w, focal, cx, yh, camH)
        projectPath(frame.laneRight, rightLinePath, w, focal, cx, yh, camH)
        drawLaneLinePaths(canvas, w, leftLinePath, rightLinePath, pal)
    }

    private fun projectPath(
        list: List<RouteLookahead.Sample>,
        path: Path,
        w: Float,
        focal: Float,
        cx: Float,
        yh: Float,
        camH: Float
    ) {
        var started = false
        var lastY = -1f
        for (s in list) {
            if (s.zv < 1.1f) continue
            val px = cx + focal * s.xv / s.zv
            val py = yh + focal * camH / s.zv
            if (px < -w * 0.25f || px > w * 1.25f) continue
            if (py <= lastY + 0.3f) continue
            lastY = py
            if (!started) {
                path.moveTo(px, py)
                started = true
            } else {
                path.lineTo(px, py)
            }
        }
    }

    /**
     * samples(먼 곳 → 가까운 곳) 위에 리본과 앞향 ^ 셰브론을 그린다.
     *  - 리본: 위쪽 5% 부드러운 페이드아웃 → 22% 에서 최대 알파 0.86
     *  - 셰브론: 화면 높이 비율 8%~50% 구간에 개수(reach 비례 2~6개)만큼 배치, 꼭짓점은 경로 앞쪽(위) 샘플
     */
    private fun drawRibbonAndChevrons(canvas: Canvas, w: Float, h: Float, samples: List<Sample2>, reach: Float) {
        if (samples.size < 3) return
        val pal = paletteFor(guideColorMode)
        val top = samples[0]
        val bot = samples[samples.size - 1]
        val span = max(1f, bot.y - top.y)

        ribbonPath.reset()
        ribbonPath.moveTo(top.x - top.hw, top.y)
        for (i in 1 until samples.size) ribbonPath.lineTo(samples[i].x - samples[i].hw, samples[i].y)
        for (i in samples.size - 1 downTo 0) ribbonPath.lineTo(samples[i].x + samples[i].hw, samples[i].y)
        ribbonPath.close()

        fillPaint.shader = LinearGradient(
            0f, top.y, 0f, bot.y,
            intArrayOf(
                withAlpha(pal.ribbon, 0f),
                withAlpha(pal.ribbon, RIBBON_ALPHA * 0.90f),
                withAlpha(pal.ribbon, RIBBON_ALPHA),
                withAlpha(pal.ribbon, RIBBON_ALPHA)
            ),
            floatArrayOf(0f, 0.05f, 0.22f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(ribbonPath, fillPaint)
        fillPaint.shader = null

        val cnt = RouteLookahead.chevronCountForReach(reach)
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeJoin = Paint.Join.ROUND
        for (k in 0 until cnt) {
            val t = 0.08f + 0.42f * (if (cnt > 1) k.toFloat() / (cnt - 1) else 0f)
            val c = sampleAtY(samples, top.y + t * span)
            val half = c.hw * CHEV_HALF_RATIO
            val fwd = max(dp(density, 2f), half * CHEV_FWD_RATIO)
            val apex = sampleAtY(samples, c.y - fwd)
            chevronPath.reset()
            chevronPath.moveTo(c.x - half, c.y)
            chevronPath.lineTo(apex.x, apex.y)
            chevronPath.lineTo(c.x + half, c.y)
            val fade = ((c.y - top.y) / max(1f, 0.06f * span)).coerceIn(0.45f, 1f)
            strokePaint.color = withAlpha(pal.chevron, 0.96f * fade)
            strokePaint.strokeWidth = max(dp(density, 1.5f), half * CHEV_STROKE_RATIO)
            canvas.drawPath(chevronPath, strokePaint)
        }
    }

    // ================================================================ NEON 스타일 AR 유도선 (v1 계열 · 팔레트 색)

    private class GuideGeom(
        val vpX: Float,
        val vpY: Float,
        val bottomY: Float,
        val baseHalf: Float,
        val sinT: Float,
        val cosT: Float,
        val bend: Float
    )

    private fun makeGuideGeom(w: Float, h: Float, dir: NavDirection): GuideGeom {
        val widthFrac = guideWidthPercent / 100f
        val rad = Math.toRadians(guideTiltDeg.toDouble()).toFloat()
        return GuideGeom(
            vpX = w * 0.5f,
            vpY = h * (vpHeightPercent / 100f),
            bottomY = h * 1.08f,
            baseHalf = w * widthFrac * 0.30f,
            sinT = kotlin.math.sin(rad),
            cosT = kotlin.math.cos(rad),
            bend = dirBend(dir) * w * widthFrac * 0.5f
        )
    }

    private fun dirBend(dir: NavDirection): Float = when (dir) {
        NavDirection.LEFT -> -1.0f
        NavDirection.RIGHT -> 1.0f
        NavDirection.UTURN -> -1.7f
        else -> 0f
    }

    /** 유도선 곡선 위 d(0=소실점, 1=화면 아래) 지점의 X 좌표. */
    private fun guideX(g: GuideGeom, dIn: Float): Float {
        val d = dIn.coerceIn(0f, 1f)
        val y = g.vpY + (g.bottomY - g.vpY) * d.pow(2.0f)
        val x = g.vpX + g.bend * (1f - d).pow(2.1f)
        val dx = x - g.vpX
        val dy = y - g.vpY
        return g.vpX + dx * g.cosT - dy * g.sinT
    }

    /** 유도선 곡선 위 d 지점의 Y 좌표. */
    private fun guideY(g: GuideGeom, dIn: Float): Float {
        val d = dIn.coerceIn(0f, 1f)
        val y = g.vpY + (g.bottomY - g.vpY) * d.pow(2.0f)
        val x = g.vpX + g.bend * (1f - d).pow(2.1f)
        val dx = x - g.vpX
        val dy = y - g.vpY
        return g.vpY + dx * g.sinT + dy * g.cosT
    }

    /**
     * 방향별 색 · 두께 · 글로우 · 펄스 스타일.
     * STYLE_TURN(좌회전/우회전/유턴)은 STYLE_STRAIGHT 대비 푸른색 강조가 수치로 몇 배인지 주석에 적어 둔다.
     */
    private data class TurnStyle(
        val glowColor: Int,
        val outerColor: Int,
        val coreColor: Int,
        val accentColor: Int,
        val ringColor: Int,
        val ringGlowColor: Int,
        val glyphColor: Int,
        val glyphGlowColor: Int,
        val strokeScale: Float,        // 셰브론 스트로크 두께 배수 (직진 1.0 / 회전 1.5)
        val glowRadiusScale: Float,    // 셰브론 글로우 반경 배수 (직진 1.0 / 회전 1.55)
        val outerAlphaCoef: Float,     // 셰브론 본체 알파 배수 (직진 0.85 / 회전 1.0 → ×1.18)
        val haloAlphaCoef: Float,      // 글로우 패스 알파 배수 (직진 1.0 / 회전 1.4 → ×1.4, 본체 알파까지 곱해 실효 ×1.65)
        val coreWidthScale: Float,     // 밝은 코어 두께 비율 (직진 0.32 / 회전 0.42)
        val coreAlphaCoef: Float,      // 밝은 코어 알파 배수 (직진 0.75 / 회전 0.95 → ×1.27)
        val accentPass: Boolean,       // 회전: #00D8FF 외곽 링 패스 추가
        val discRadiusScale: Float,    // 화살표 뒤 원판 반경 (size 대비)
        val ringRadiusScale: Float,    // 원형 링 반경 (직진 0.86 / 회전 1.08 → ×1.26)
        val ringStrokeScale: Float,    // 원형 링 두께 (직진 0.075 / 회전 0.12 → ×1.6)
        val ringGlowScale: Float,      // 원형 링 글로우 (직진 0.16 / 회전 0.28 → ×1.75)
        val ringPulseAmp: Float,       // 링 맥동 진폭 (직진 0.045 / 회전 0.115 → ×2.56)
        val ringPulseSpeed: Float,     // 링 맥동 속도 (직진 5.0 / 회전 7.2 → ×1.44)
        val wave: Boolean,             // 회전: 바깥으로 퍼지는 펄스 웨이브
        val ringInnerGlow: Boolean,    // 회전: 링 내부 전기 블루 방사형 글로우
        val arrowSizeScale: Float,     // 화살표 크기 (직진 0.62 / 회전 0.82 → ×1.32)
        val arrowPulseAmp: Float,      // 화살표 맥동 진폭
        val glyphStrokeCoef: Float,    // 화살표 선 두께 (직진 0.24 / 회전 0.30 → ×1.25)
        val glyphGlowScale: Float      // 화살표 글로우 배수 (직진 1.0 / 회전 1.75)
    )

    private class Palette(
        val glow: Int,
        val outer: Int,
        val accent: Int,
        val core: Int,
        val laneLine: Int,
        val ribbon: Int,
        val chevron: Int,
        val isLegacyDefault: Boolean
    )

    private fun paletteFor(mode: GuideColorMode): Palette = when (mode) {
        GuideColorMode.SKY -> Palette(
            glow = 0xFF0094FF.toInt(), outer = 0xFF00B4FF.toInt(), accent = 0xFF00D8FF.toInt(), core = 0xFFE6F7FF.toInt(),
            laneLine = 0xFFFAFCFF.toInt(), ribbon = 0xFF70C4F4.toInt(), chevron = 0xFFFAFCFF.toInt(),
            isLegacyDefault = false
        )
        GuideColorMode.NEON_BLUE -> Palette(
            glow = 0xFF0094FF.toInt(), outer = 0xFF00B4FF.toInt(), accent = 0xFF00D8FF.toInt(), core = 0xFFE6F7FF.toInt(),
            laneLine = 0xFF00D8FF.toInt(), ribbon = 0xFF70C4F4.toInt(), chevron = 0xFFFAFCFF.toInt(),
            isLegacyDefault = true
        )
        GuideColorMode.PINK -> Palette(
            glow = 0xFFFF2E93.toInt(), outer = 0xFFFF4FA3.toInt(), accent = 0xFFFF78BA.toInt(), core = 0xFFFFE6F2.toInt(),
            laneLine = 0xFFFF78BA.toInt(), ribbon = 0xFFFF4FA3.toInt(), chevron = 0xFFFFE6F2.toInt(),
            isLegacyDefault = false
        )
        GuideColorMode.GREEN -> Palette(
            glow = 0xFF00C853.toInt(), outer = 0xFF22E57A.toInt(), accent = 0xFF5CFFA0.toInt(), core = 0xFFE6FFF0.toInt(),
            laneLine = 0xFF5CFFA0.toInt(), ribbon = 0xFF22E57A.toInt(), chevron = 0xFFE6FFF0.toInt(),
            isLegacyDefault = false
        )
    }

    private fun styleFor(dir: NavDirection): TurnStyle {
        val base = if (dir.isTurn) STYLE_TURN else STYLE_STRAIGHT
        val pal = paletteFor(guideColorMode)
        if (pal.isLegacyDefault) return base
        return base.copy(
            glowColor = pal.glow,
            outerColor = pal.outer,
            accentColor = pal.accent,
            coreColor = pal.core,
            ringColor = pal.accent,
            ringGlowColor = pal.glow,
            glyphColor = pal.core,
            glyphGlowColor = pal.outer
        )
    }

    private fun drawGuideChevrons(canvas: Canvas, w: Float, h: Float, time: Float, dir: NavDirection) {
        val st = styleFor(dir)
        val g = makeGuideGeom(w, h, dir)
        val d = density
        val speed = speedKmh.coerceAtLeast(0f)
        val speedFactor = 0.28f + min(1f, speed / 90f) * 0.55f
        val phase = (time * speedFactor) % 1f

        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeJoin = Paint.Join.ROUND

        for (i in 0 until CHEVRON_COUNT) {
            val d0 = (i + phase) / CHEVRON_COUNT
            if (d0 < 0.03f) continue
            val dd = 0.055f + 0.02f * d0
            val dTip = min(1.03f, d0 + dd)
            val dA = max(0f, d0 - 0.02f)
            val dB = min(1.04f, d0 + 0.02f)

            val wx = guideX(g, d0)
            val wy = guideY(g, d0)
            val tx = guideX(g, dTip)
            val ty = guideY(g, dTip)
            val ax = guideX(g, dA)
            val ay = guideY(g, dA)
            val bx = guideX(g, dB)
            val by = guideY(g, dB)

            var ux = bx - ax
            var uy = by - ay
            val ul = hypot(ux, uy)
            if (ul < 1e-4f) {
                ux = 0f
                uy = 0f
            } else {
                ux /= ul
                uy /= ul
            }
            val nx = -uy
            val ny = ux

            val half = g.baseHalf * d0.pow(1.15f) * 0.42f
            val fadeIn = min(1f, (d0 - 0.03f) * 5f)
            val baseAlpha = fadeIn * (0.30f + 0.70f * d0)
            val outerAlpha = (baseAlpha * st.outerAlphaCoef).coerceIn(0f, 1f)

            val lw = max(dp(d, 1.8f), dp(d, 13f) * d0.pow(1.25f)) * st.strokeScale
            val glowR = dp(d, 20f) * d0.pow(0.9f) * st.glowRadiusScale

            chevronPath.reset()
            chevronPath.moveTo(wx + nx * half, wy + ny * half)
            chevronPath.lineTo(tx, ty)
            chevronPath.lineTo(wx - nx * half, wy - ny * half)

            // 1) 넓은 외곽 글로우 패스
            strokePaint.color = withAlpha(st.glowColor, outerAlpha * 0.10f * st.haloAlphaCoef)
            strokePaint.strokeWidth = lw + glowR * 2.0f
            canvas.drawPath(chevronPath, strokePaint)

            // 2) 안쪽 글로우 패스
            strokePaint.color = withAlpha(st.glowColor, outerAlpha * 0.24f * st.haloAlphaCoef)
            strokePaint.strokeWidth = lw + glowR * 1.1f
            canvas.drawPath(chevronPath, strokePaint)

            // 3) 회전 강조: 밝은 외곽 링 패스 (#00D8FF)
            if (st.accentPass) {
                strokePaint.color = withAlpha(st.accentColor, outerAlpha * 0.55f)
                strokePaint.strokeWidth = lw * 1.5f
                canvas.drawPath(chevronPath, strokePaint)
            }

            // 4) 본체 스트로크
            strokePaint.color = withAlpha(st.outerColor, outerAlpha)
            strokePaint.strokeWidth = lw
            canvas.drawPath(chevronPath, strokePaint)

            // 5) 밝은 코어 스트로크
            strokePaint.color = withAlpha(st.coreColor, outerAlpha * st.coreAlphaCoef)
            strokePaint.strokeWidth = max(dp(d, 1f), lw * st.coreWidthScale)
            canvas.drawPath(chevronPath, strokePaint)
        }
    }

    // ================================================================ (NEON) 길안내 화살표 + 원형 링

    private fun drawNavArrow(canvas: Canvas, w: Float, h: Float, time: Float, dir: NavDirection) {
        val st = styleFor(dir)
        val g = makeGuideGeom(w, h, dir)
        val px = guideX(g, 0.5f)
        val py = guideY(g, 0.5f)
        val d = density
        val size = min(w, h * 1.5f) * 0.095f

        canvas.save()
        canvas.translate(px, py)

        // 배경 원판
        fillPaint.shader = null
        fillPaint.color = Color.argb(128, 3, 12, 20)
        canvas.drawCircle(0f, 0f, size * st.discRadiusScale, fillPaint)

        // 회전 강조: 내부 전기 블루 방사형 글로우
        if (st.ringInnerGlow) {
            val glowR = size * st.ringRadiusScale * 1.35f
            fillPaint.shader = RadialGradient(
                0f, 0f, glowR,
                intArrayOf(withAlpha(st.ringGlowColor, 0.50f), withAlpha(st.ringGlowColor, 0f)),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(0f, 0f, glowR, fillPaint)
            fillPaint.shader = null
        }

        // 회전 강조: 바깥으로 퍼지는 펄스 웨이브
        if (st.wave) {
            val wPhase = (time % WAVE_PERIOD_SEC) / WAVE_PERIOD_SEC
            val waveR = size * st.ringRadiusScale * (1f + 0.62f * wPhase)
            strokePaint.style = Paint.Style.STROKE
            strokePaint.color = withAlpha(st.accentColor, (1f - wPhase) * 0.55f)
            strokePaint.strokeWidth = size * 0.05f
            canvas.drawCircle(0f, 0f, waveR, strokePaint)
        }

        // 원형 링 (맥동)
        val pulse = 1f + st.ringPulseAmp * sin(time * st.ringPulseSpeed)
        val ringR = size * st.ringRadiusScale * pulse
        val ringW = size * st.ringStrokeScale
        strokePaint.style = Paint.Style.STROKE

        strokePaint.color = withAlpha(st.ringGlowColor, 0.16f * st.haloAlphaCoef)
        strokePaint.strokeWidth = ringW + size * st.ringGlowScale * 2.0f
        canvas.drawCircle(0f, 0f, ringR, strokePaint)

        strokePaint.color = withAlpha(st.ringGlowColor, 0.34f * st.haloAlphaCoef)
        strokePaint.strokeWidth = ringW + size * st.ringGlowScale
        canvas.drawCircle(0f, 0f, ringR, strokePaint)

        strokePaint.color = withAlpha(st.ringColor, 0.92f)
        strokePaint.strokeWidth = ringW
        canvas.drawCircle(0f, 0f, ringR, strokePaint)

        // 화살표 글리프
        val arrowPulse = 1f + st.arrowPulseAmp * sin(time * 5.2f)
        val s = size * st.arrowSizeScale * arrowPulse
        canvas.save()
        if (dir == NavDirection.RIGHT) canvas.scale(-1f, 1f)
        val glyphDir = if (dir == NavDirection.RIGHT) NavDirection.LEFT else dir
        drawArrowGlyph(canvas, s, glyphDir, st, d)
        canvas.restore()

        canvas.restore()
    }

    private fun drawArrowGlyph(
        canvas: Canvas,
        s: Float,
        dir: NavDirection,
        st: TurnStyle,
        density: Float
    ) {
        arrowPath.reset()
        when (dir) {
            NavDirection.STRAIGHT -> {
                arrowPath.moveTo(0f, 0.72f * s)
                arrowPath.lineTo(0f, -0.48f * s)
                arrowPath.moveTo(-0.46f * s, -0.04f * s)
                arrowPath.lineTo(0f, -0.56f * s)
                arrowPath.lineTo(0.46f * s, -0.04f * s)
            }
            NavDirection.LEFT -> {
                arrowPath.moveTo(0.22f * s, 0.72f * s)
                arrowPath.lineTo(0.22f * s, -0.08f * s)
                arrowPath.quadTo(0.22f * s, -0.44f * s, -0.14f * s, -0.44f * s)
                arrowPath.lineTo(-0.42f * s, -0.44f * s)
                arrowPath.moveTo(-0.14f * s, -0.80f * s)
                arrowPath.lineTo(-0.58f * s, -0.44f * s)
                arrowPath.lineTo(-0.14f * s, -0.08f * s)
            }
            NavDirection.UTURN -> {
                arrowPath.moveTo(0.36f * s, 0.72f * s)
                arrowPath.lineTo(0.36f * s, -0.12f * s)
                arrowPath.arcTo(-0.40f * s, -0.50f * s, 0.36f * s, 0.26f * s, 0f, -180f, false)
                arrowPath.lineTo(-0.40f * s, 0.16f * s)
                arrowPath.moveTo(-0.74f * s, -0.14f * s)
                arrowPath.lineTo(-0.40f * s, 0.26f * s)
                arrowPath.lineTo(-0.06f * s, -0.14f * s)
            }
            else -> {
                // OFF 는 drawNavArrow 자체가 호출되지 않지만, 안전하게 직진 모양 사용
                arrowPath.moveTo(0f, 0.72f * s)
                arrowPath.lineTo(0f, -0.48f * s)
            }
        }

        val gw = max(dp(density, 1.6f), s * st.glyphStrokeCoef)
        val glow = s * 0.34f * st.glyphGlowScale

        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeJoin = Paint.Join.ROUND

        // 화살표 글로우 패스
        strokePaint.color = withAlpha(st.glyphGlowColor, 0.16f * st.haloAlphaCoef)
        strokePaint.strokeWidth = gw + glow * 2.0f
        canvas.drawPath(arrowPath, strokePaint)

        strokePaint.color = withAlpha(st.glyphGlowColor, 0.34f * st.haloAlphaCoef)
        strokePaint.strokeWidth = gw + glow
        canvas.drawPath(arrowPath, strokePaint)

        // 회전 강조: 밝은 외곽 링 패스 (#00D8FF)
        if (st.accentPass) {
            strokePaint.color = withAlpha(st.accentColor, 0.55f)
            strokePaint.strokeWidth = gw * 1.5f
            canvas.drawPath(arrowPath, strokePaint)
        }

        // 본체
        strokePaint.color = st.glyphColor
        strokePaint.strokeWidth = gw
        canvas.drawPath(arrowPath, strokePaint)
    }

    // ================================================================ 차선 오버레이 (초록 · NEON 스타일)

    private fun drawLaneOverlay(canvas: Canvas, w: Float, h: Float, lane: LaneResult) {
        val d = density
        val lbx = lane.lb.x * w
        val lby = lane.lb.y * h
        val lfx = lane.lf.x * w
        val lfy = lane.lf.y * h
        val rbx = lane.rb.x * w
        val rby = lane.rb.y * h
        val rfx = lane.rf.x * w
        val rfy = lane.rf.y * h

        // 반투명 초록 면 (먼 쪽 alpha 0.02 → 가까운 쪽 0.15)
        lanePath.reset()
        lanePath.moveTo(lbx, lby)
        lanePath.lineTo(lfx, lfy)
        lanePath.lineTo(rfx, rfy)
        lanePath.lineTo(rbx, rby)
        lanePath.close()

        val topY = min(lfy, rfy)
        val bottomY = max(lby, rby)
        fillPaint.shader = LinearGradient(
            0f, topY, 0f, bottomY,
            Color.argb(6, 61, 255, 160),
            Color.argb(38, 61, 255, 160),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(lanePath, fillPaint)
        fillPaint.shader = null

        // 좌/우 차선 가이드 라인
        lanePath.reset()
        lanePath.moveTo(lbx, lby)
        lanePath.lineTo(lfx, lfy)
        lanePath.moveTo(rbx, rby)
        lanePath.lineTo(rfx, rfy)

        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeJoin = Paint.Join.ROUND
        val lw = max(dp(d, 2f), w * 0.0032f)
        val glow = max(dp(d, 6f), w * 0.007f)

        strokePaint.color = withAlpha(LANE_GLOW_COLOR, 0.16f)
        strokePaint.strokeWidth = lw + glow * 2.0f
        canvas.drawPath(lanePath, strokePaint)

        strokePaint.color = withAlpha(LANE_GLOW_COLOR, 0.32f)
        strokePaint.strokeWidth = lw + glow
        canvas.drawPath(lanePath, strokePaint)

        strokePaint.color = withAlpha(LANE_LINE_COLOR, 0.88f)
        strokePaint.strokeWidth = lw
        canvas.drawPath(lanePath, strokePaint)

        strokePaint.color = withAlpha(LANE_CORE_COLOR, 0.55f)
        strokePaint.strokeWidth = max(dp(d, 1f), w * 0.0009f)
        canvas.drawPath(lanePath, strokePaint)
    }

    // ================================================================ 데모 도로 배경

    private fun drawDemoRoad(canvas: Canvas, w: Float, h: Float) {
        val d = density
        val hz = h * (vpHeightPercent / 100f).coerceIn(0.25f, 0.65f)
        val cx = w * 0.5f
        val nearZ = 4f
        val farZ = 300f

        // 하늘
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, hz,
            intArrayOf(0xFF030814.toInt(), 0xFF08182E.toInt(), 0xFF143A5A.toInt()),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, hz + 1f, fillPaint)

        // 달
        val mx = w * 0.82f
        val my = h * 0.14f
        val mr = min(w, h) * 0.034f
        fillPaint.shader = RadialGradient(
            mx, my, mr * 5f,
            intArrayOf(0x52C8E1FF.toInt(), 0x00C8E1FF.toInt()),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(mx, my, mr * 5f, fillPaint)
        fillPaint.shader = null
        fillPaint.color = 0xFFE9F1FF.toInt()
        canvas.drawCircle(mx, my, mr, fillPaint)
        fillPaint.color = 0xFF08182E.toInt()
        canvas.drawCircle(mx + mr * 0.42f, my - mr * 0.18f, mr * 0.86f, fillPaint)

        // 지평선 안개
        fillPaint.shader = LinearGradient(
            0f, hz - h * 0.09f, 0f, hz + 2f,
            intArrayOf(0x00286E96, 0x614696BE),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, hz - h * 0.09f, w, hz + 2f, fillPaint)

        // 땅
        fillPaint.shader = LinearGradient(
            0f, hz, 0f, h,
            intArrayOf(0xFF0A1620.toInt(), 0xFF0A1118.toInt(), 0xFF04070A.toInt()),
            floatArrayOf(0f, 0.25f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, hz, w, h, fillPaint)
        fillPaint.shader = null

        // 도로
        val farHalf = w * 2.15f / farZ
        val nearHalf = w * 2.15f / nearZ
        val farY = hz + (h - hz) * (nearZ / farZ)
        roadPath.reset()
        roadPath.moveTo(cx - farHalf, farY)
        roadPath.lineTo(cx + farHalf, farY)
        roadPath.lineTo(cx + nearHalf, h)
        roadPath.lineTo(cx - nearHalf, h)
        roadPath.close()
        fillPaint.shader = LinearGradient(
            0f, hz, 0f, h,
            intArrayOf(0xFF151A20.toInt(), 0xFF1A1F26.toInt(), 0xFF20252C.toInt()),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(roadPath, fillPaint)
        fillPaint.shader = null

        // 가장자리 흰 선
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeCap = Paint.Cap.BUTT
        strokePaint.color = 0xFFDFE7EE.toInt()
        strokePaint.strokeWidth = max(dp(d, 1.5f), w * 0.0042f)
        canvas.drawLine(cx - nearHalf, h, cx - farHalf, farY, strokePaint)
        canvas.drawLine(cx + nearHalf, h, cx + farHalf, farY, strokePaint)

        // 중앙 노란 점선 (데모 주행 거리로 이동)
        strokePaint.color = 0xCCFFCE54.toInt()
        val dashPeriod = 9f
        val dashLen = 3.2f
        val travelMod = (((-demoTravelMeters) % dashPeriod) + dashPeriod) % dashPeriod
        if (travelMod.isFinite()) {
            var z = nearZ + travelMod.toFloat()
            while (z < 220f) {
                val z2 = z + dashLen
                val y1 = hz + (h - hz) * (nearZ / z)
                val y2 = hz + (h - hz) * (nearZ / z2)
                val w1 = max(dp(d, 1.2f), w * 0.0046f * (nearZ / z))
                val w2 = max(dp(d, 1.2f), w * 0.0046f * (nearZ / z2))
                strokePaint.strokeWidth = max(w1, w2)
                canvas.drawLine(cx, y1, cx, y2, strokePaint)
                z += dashPeriod
            }
        }

        // 비네트
        fillPaint.shader = RadialGradient(
            cx, h * 0.55f, max(w, h) * 0.75f,
            intArrayOf(0x00000000, 0x00000000, 0x80000000.toInt()),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, fillPaint)
        fillPaint.shader = null
    }

    // ================================================================ 유틸

    private fun dp(density: Float, value: Float): Float = value * density

    private fun withAlpha(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        return (color and 0x00FFFFFF) or (a shl 24)
    }

    companion object {
        private const val CHEVRON_COUNT = 11
        private const val FRAME_INTERVAL_POWER_SAVER_MS = 33L
        private const val WAVE_PERIOD_SEC = 1.1f

        private const val LANE_GLOW_COLOR = 0xFF3DFFA0.toInt()
        private const val LANE_LINE_COLOR = 0xFF5AFFAA.toInt()
        private const val LANE_CORE_COLOR = 0xFFDCFFEB.toInt()

        // v2 2번째 영상 레퍼런스 수치
        private const val RIBBON_ALPHA = 0.86f
        private const val LANE_LINE_WIDTH_FRAC = 0.0052f      // 화면 폭 약 0.52%
        private const val LANE_LINE_GLOW_FRAC = 0.0045f
        private const val LANE_LINE_ALPHA = 0.95f
        private const val LANE_GLOW_ALPHA = 0.16f
        private const val LANE_RIBBON_WIDTH_RATIO = 0.60f     // 차로 폭 42% = guideWidth 70% × 0.60
        private const val CHEV_HALF_RATIO = 0.58f
        private const val CHEV_FWD_RATIO = 0.50f
        private const val CHEV_STROKE_RATIO = 0.17f

        /**
         * 직진: 적당한 청록색 (#22E6FF) 유도선. (NEON 계열 색상 모드에서 사용)
         */
        private val STYLE_STRAIGHT = TurnStyle(
            glowColor = 0xFF19D8FF.toInt(),
            outerColor = 0xFF22E6FF.toInt(),
            coreColor = 0xFFE1FCFF.toInt(),
            accentColor = 0xFF00D8FF.toInt(),
            ringColor = 0xFF22E6FF.toInt(),
            ringGlowColor = 0xFF22E6FF.toInt(),
            glyphColor = 0xFFE8FDFF.toInt(),
            glyphGlowColor = 0xFF22E6FF.toInt(),
            strokeScale = 1.0f,
            glowRadiusScale = 1.0f,
            outerAlphaCoef = 0.85f,
            haloAlphaCoef = 1.0f,
            coreWidthScale = 0.32f,
            coreAlphaCoef = 0.75f,
            accentPass = false,
            discRadiusScale = 0.86f,
            ringRadiusScale = 0.86f,
            ringStrokeScale = 0.075f,
            ringGlowScale = 0.16f,
            ringPulseAmp = 0.045f,
            ringPulseSpeed = 5.0f,
            wave = false,
            ringInnerGlow = false,
            arrowSizeScale = 0.62f,
            arrowPulseAmp = 0.045f,
            glyphStrokeCoef = 0.24f,
            glyphGlowScale = 1.0f
        )

        /**
         * 좌회전 · 우회전(및 유턴): 전기 블루-시안 강조.
         * 글로우 #0094FF / 본체 #00B4FF / 외곽 링 #00D8FF / 밝은 코어 #E6F7FF.
         */
        private val STYLE_TURN = TurnStyle(
            glowColor = 0xFF0094FF.toInt(),
            outerColor = 0xFF00B4FF.toInt(),
            coreColor = 0xFFE6F7FF.toInt(),
            accentColor = 0xFF00D8FF.toInt(),
            ringColor = 0xFF00D8FF.toInt(),
            ringGlowColor = 0xFF0094FF.toInt(),
            glyphColor = 0xFFE6F7FF.toInt(),
            glyphGlowColor = 0xFF00B4FF.toInt(),
            strokeScale = 1.5f,
            glowRadiusScale = 1.55f,
            outerAlphaCoef = 1.0f,
            haloAlphaCoef = 1.4f,
            coreWidthScale = 0.42f,
            coreAlphaCoef = 0.95f,
            accentPass = true,
            discRadiusScale = 1.08f,
            ringRadiusScale = 1.08f,
            ringStrokeScale = 0.12f,
            ringGlowScale = 0.28f,
            ringPulseAmp = 0.115f,
            ringPulseSpeed = 7.2f,
            wave = true,
            ringInnerGlow = true,
            arrowSizeScale = 0.82f,
            arrowPulseAmp = 0.05f,
            glyphStrokeCoef = 0.30f,
            glyphGlowScale = 1.75f
        )
    }
}
