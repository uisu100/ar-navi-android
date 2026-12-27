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

/**
 * 카메라 미리보기 위에 그리는 AR 오버레이 뷰.
 *
 *  - 도로 원근 기반 청록색 발광 셰브론(>>>) AR 유도선 (직진 / 좌회전 / 우회전 / 유턴 / 안내 꺼짐)
 *  - 좌회전 · 우회전(및 유턴)일 때는 전기 블루-시안 계열로 더 선명하고 강한 푸른색 강조:
 *      · 셰브론 스트로크 두께 ×1.5, 글로우 반경 ×1.55, 글로우/본체 알파 상향, 외곽 링 패스(#00D8FF) 추가
 *      · 원형 링 · 화살표 확대 + 맥동(펄스) 강조 + 바깥으로 퍼지는 펄스 웨이브
 *  - 경량 차선 감지 오버레이(반투명 초록 면 + 초록 가이드 라인)
 *  - 소실점 높이 / 유도선 폭 / 기울기 설정 즉시 반영
 *  - 성능 절약(powerSaver) ON 이면 약 30fps 프레임 제한 (기본 OFF)
 */
class ArOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    // ---------------------------------------------------------------- 외부 설정 (즉시 반영)

    var vpHeightPercent: Int = 46
    var guideWidthPercent: Int = 70
    var guideTiltDeg: Int = 0
    var showGuide: Boolean = true
    var showLane: Boolean = true
    var powerSaver: Boolean = false

    // ---------------------------------------------------------------- 표시 상태

    private var direction: NavDirection = NavDirection.OFF
    private var lane: LaneResult? = null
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
        lane = result
    }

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
    private val lanePath = Path()
    private val roadPath = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val time = SystemClock.uptimeMillis() / 1000f

        if (demoBackdrop) drawDemoRoad(canvas, w, h)

        if (showLane) {
            val l = lane
            if (l != null) drawLaneOverlay(canvas, w, h, l)
        }

        val dir = direction
        if (showGuide && dir != NavDirection.OFF) {
            drawGuideChevrons(canvas, w, h, time, dir)
            drawNavArrow(canvas, w, h, time, dir)
        }
    }

    // ================================================================ AR 유도선 (셰브론)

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
    private class TurnStyle(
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

    private fun styleFor(dir: NavDirection): TurnStyle =
        if (dir.isTurn) STYLE_TURN else STYLE_STRAIGHT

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

            // 3) 회전 강조: 밝은 청록 외곽 링 패스 (#00D8FF)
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

    // ================================================================ 길안내 화살표 + 원형 링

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

    // ================================================================ 차선 오버레이 (초록)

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

        /** 직진: 적당한 청록색 (#22E6FF) 유도선. */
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
