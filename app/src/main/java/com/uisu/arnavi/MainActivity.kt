package com.uisu.arnavi

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import android.graphics.ImageFormat
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.Random
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * AR 내비 메인 화면 (가로 고정 · 화면 켜짐 유지 · 전체 화면 몰입 모드).
 *
 * 기본 타깃: 갤럭시 S25 울트라(최신 안드로이드)에서 이 앱을 전체 화면으로 띄우고,
 * PV5 안드로이드 오토 큰 화면에는 기존 티맵/카카오내비 지도를 동시에 띄우는 흐름.
 * minSdk 26 이라 노트8(Android 9, API 28)에도 그대로 설치해 추후 재활용할 수 있다.
 *
 * 내비 소스 우선순위 (카메라가 실제로 켜져 있는 라이브 모드):
 *   1) 수동 테스트 버튼(2분간)  2) 내비 앱 알림(티맵/카카오/네이버, 15초 이내)
 *   3) 경로 API(TMAP → Kakao 자동 폴백)  4) 대기
 * 카메라가 없거나 데모 모드이면 가상 주행 시뮬레이션(DEMO)으로 동작한다.
 */
class MainActivity : AppCompatActivity(), NaviStateBus.Listener, SettingsDialog.Listener {

    private enum class CameraState { IDLE, STARTING, LIVE, DENIED, UNAVAILABLE, ERROR }
    private enum class GpsState { IDLE, WAITING, LIVE, DENIED, UNAVAILABLE }
    private enum class PillStyle { NEUTRAL, OK, WARN, BAD }
    private enum class SignalBadgeStyle { GO, WAIT, STOP }
    private data class SpeedLimitInfo(val limitKmh: Int, val schoolZone: Boolean)

    private data class DisplayInstruction(
        val direction: NavDirection,
        val distanceMeters: Double?,
        val detail: String,
        val source: NaviSource,
        val provider: NaviSource?,
        val sourceLabel: String
    )

    // ---------------------------------------------------------------- 뷰

    private lateinit var prefs: AppPrefs
    private lateinit var previewView: PreviewView
    private lateinit var overlay: ArOverlayView
    private lateinit var pillCam: TextView
    private lateinit var pillTrack: TextView
    private lateinit var pillGps: TextView
    private lateinit var pillNavi: TextView
    private lateinit var btnModeAuto: TextView
    private lateinit var btnModeTmap: TextView
    private lateinit var btnModeKakao: TextView
    private lateinit var btnModeDemo: TextView
    private lateinit var btnSettings: TextView
    private lateinit var guideCard: LinearLayout
    private lateinit var guideIconWrap: FrameLayout
    private lateinit var guideGlow: View
    private lateinit var guideIcon: ImageView
    private lateinit var guideDir: TextView
    private lateinit var guideSource: TextView
    private lateinit var guideDist: TextView
    private lateinit var guideDetail: TextView
    private lateinit var speedValue: TextView
    private lateinit var speedSub: TextView
    private lateinit var gpsAcc: TextView
    private lateinit var btnDirStraight: TextView
    private lateinit var btnDirLeft: TextView
    private lateinit var btnDirRight: TextView
    private lateinit var btnDirUturn: TextView
    private lateinit var btnDirOff: TextView
    private lateinit var signalBadge: LinearLayout
    private lateinit var signalDot: View
    private lateinit var signalText: TextView
    private lateinit var sig4Hud: LinearLayout
    private lateinit var sig4Tag: TextView
    private lateinit var sig4Card: LinearLayout
    private lateinit var lensRed: TextView
    private lateinit var lensYellow: TextView
    private lateinit var lensLeft: TextView
    private lateinit var lensStraight: TextView
    private lateinit var sig4Main: TextView
    private lateinit var sig4Sub: TextView
    private lateinit var sig4Src: TextView
    private lateinit var speedSign: LinearLayout
    private lateinit var speedSignWrap: LinearLayout
    private lateinit var ssTop: TextView
    private lateinit var ssNum: TextView
    private lateinit var ssBottom: TextView
    private lateinit var ssDisc: FrameLayout
    private lateinit var settingsDialog: SettingsDialog

    // ---------------------------------------------------------------- 공용 · 카메라

    private val mainHandler = Handler(Looper.getMainLooper())
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val laneDetector = LaneDetector()
    private val trafficLightDetector = TrafficLightDetector()
    private val routeTracker = RouteTracker()
    private val routeLookahead = RouteLookahead()
    private val random = Random()

    private var cameraProvider: ProcessCameraProvider? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var camera: Camera? = null
    private var cameraState: CameraState = CameraState.IDLE
    private var cameraErrorMsg: String? = null

    // 분석 스레드와 공유하는 값
    @Volatile
    private var analysisEnabled: Boolean = false

    @Volatile
    private var analyzerSpeedKmh: Float? = null

    @Volatile
    private var overlayW: Int = 0

    @Volatile
    private var overlayH: Int = 0

    private var lastLaneAnalysisAt: Long = 0L
    private var lastSignalAnalysisAt: Long = 0L
    private var lastPublishedLane: LaneResult? = null

    // v2 상태 (분석 스레드 ↔ 메인 스레드 공유)
    @Volatile
    private var lastLaneTrack: LaneTrackResult = LaneTrackResult.search()

    @Volatile
    private var sig4Reading: Signal4Reading = Signal4Reading.none()

    private var lastRouteFrame: RouteLookahead.Frame? = null
    private var demoLaneTrack: LaneTrackResult? = null
    private var lastSig4Key: String = ""
    private var lastSig4State: Signal4State = Signal4State.NONE
    private var lastSig4CanGo: Boolean = false
    private var lastTrackPillKey: String = ""
    private var lastLimitKey: String = ""
    private var limitBlinkOver: Boolean? = null
    private var limitBlinkAnimator: ValueAnimator? = null
    private var lastGpsBearingDeg: Double? = null

    // ---------------------------------------------------------------- 모드 · 권한 · GPS

    private var mode: NaviMode = NaviMode.AUTO
    private var permissionRequestInFlight = false
    private var autoPermissionAttempted = false

    private var gpsState: GpsState = GpsState.IDLE
    private var gpsSpeedKmh: Float? = null
    private var gpsSpeedAtElapsed: Long = 0L
    private var gpsAccuracyM: Float? = null
    private var lastGpsLocation: Location? = null
    private var gpsUpdatesRegistered = false
    private var locationManager: LocationManager? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        onPermissionsResult(result)
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            onGpsLocation(location)
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
        }

        override fun onProviderEnabled(provider: String) {
        }

        override fun onProviderDisabled(provider: String) {
            if (gpsState != GpsState.LIVE) {
                gpsState = GpsState.UNAVAILABLE
                refreshHud(force = true)
            }
        }
    }

    // ---------------------------------------------------------------- 데모 시뮬레이션 · 수동 테스트

    private var demoDir: NavDirection = NavDirection.STRAIGHT
    private var demoDist: Double = 300.0
    private var demoCycleIndex = 0
    private var demoSimSpeed: Float = 46f
    private var demoTargetSpeed: Float = 52f
    private var demoNextSpeedChangeAtSec: Double = 0.0
    private var demoTravelMeters: Double = 0.0
    private var demoStartElapsed: Long = 0L

    private var manualOverrideDir: NavDirection? = null
    private var manualOverrideDist: Double = 0.0
    private var manualOverrideUntil: Long = 0L

    // ---------------------------------------------------------------- 내비 알림 상태

    private val alertsBySource = HashMap<NaviSource, NaviAlert>()
    private var chosenAlertTimestamp: Long = -1L
    private var liveDirection: NavDirection = NavDirection.OFF
    private var liveDistRemaining: Double? = null
    private var liveAlertText: String = ""

    // ---------------------------------------------------------------- 경로 API 상태

    private var routeProgress: RouteTracker.Progress? = null
    private var apiProvider: NaviSource? = null
    private var apiFailureNote: String? = null
    private var lastRouteRequestAt: Long = 0L
    private var rerouteBackoffUntil: Long = 0L
    private var routeRequestInFlight: Boolean = false
    private var routeRequestSeq: Int = 0
    private var routeFinished: Boolean = false

    // ---------------------------------------------------------------- UI 상태 · 애니메이션

    private var styledDir: NavDirection? = null
    private var styledTurn: Boolean = false
    private var pulseAnimator: ValueAnimator? = null
    private var signalHideRunnable: Runnable? = null
    private var toneGenerator: ToneGenerator? = null
    private var toneReleaseRunnable: Runnable? = null

    private var tickerRunning: Boolean = false
    private var lastTickAt: Long = 0L
    private var lastHudRefreshAt: Long = 0L

    private val simulationActive: Boolean
        get() = mode == NaviMode.DEMO || cameraState != CameraState.LIVE

    // ================================================================ 생명주기

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AppPrefs(this)
        mode = prefs.mode

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContentView(R.layout.activity_main)
        bindViews()
        settingsDialog = SettingsDialog(this, prefs, this)

        applyDisplaySettings()
        setupClickListeners()
        updateModeButtons()
        hideSystemBars()

        if (!prefs.safetyAcknowledged) {
            showSafetyDialog()
        }
    }

    override fun onResume() {
        super.onResume()
        NaviStateBus.register(this)
        overlay.startAnimation()
        demoStartElapsed = SystemClock.elapsedRealtime()
        lastTickAt = SystemClock.uptimeMillis()
        tickerRunning = true
        mainHandler.removeCallbacks(tickerRunnable)
        mainHandler.post(tickerRunnable)
        settingsDialog.refreshNotificationAccessStatus()

        // 카메라·GPS·알림 리스너 재연결
        resumeCameraAndGps()
        styledDir = null // 길안내 카드 스타일(회전 펄스 포함) 다시 적용
        refreshHud(force = true)
    }

    override fun onPause() {
        super.onPause()
        tickerRunning = false
        mainHandler.removeCallbacks(tickerRunnable)
        NaviStateBus.unregister(this)
        overlay.stopAnimation()
        stopGpsUpdates()
        cancelPulseAnimator()
        releaseTone()
        hideSignalBadgeImmediately()
        stopLimitBlink()
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        overlay.stopAnimation()
        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }
        analysisExecutor.shutdown()
        releaseTone()
        pulseAnimator?.cancel()
        stopLimitBlink()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun bindViews() {
        previewView = findViewById(R.id.previewView)
        overlay = findViewById(R.id.arOverlay)
        pillCam = findViewById(R.id.pillCam)
        pillTrack = findViewById(R.id.pillTrack)
        pillGps = findViewById(R.id.pillGps)
        pillNavi = findViewById(R.id.pillNavi)
        btnModeAuto = findViewById(R.id.btnModeAuto)
        btnModeTmap = findViewById(R.id.btnModeTmap)
        btnModeKakao = findViewById(R.id.btnModeKakao)
        btnModeDemo = findViewById(R.id.btnModeDemo)
        btnSettings = findViewById(R.id.btnSettings)
        guideCard = findViewById(R.id.guideCard)
        guideIconWrap = findViewById(R.id.guideIconWrap)
        guideGlow = findViewById(R.id.guideGlow)
        guideIcon = findViewById(R.id.guideIcon)
        guideDir = findViewById(R.id.guideDir)
        guideSource = findViewById(R.id.guideSource)
        guideDist = findViewById(R.id.guideDist)
        guideDetail = findViewById(R.id.guideDetail)
        speedValue = findViewById(R.id.speedValue)
        speedSub = findViewById(R.id.speedSub)
        gpsAcc = findViewById(R.id.gpsAcc)
        btnDirStraight = findViewById(R.id.btnDirStraight)
        btnDirLeft = findViewById(R.id.btnDirLeft)
        btnDirRight = findViewById(R.id.btnDirRight)
        btnDirUturn = findViewById(R.id.btnDirUturn)
        btnDirOff = findViewById(R.id.btnDirOff)
        signalBadge = findViewById(R.id.signalBadge)
        signalDot = findViewById(R.id.signalDot)
        signalText = findViewById(R.id.signalText)
        sig4Hud = findViewById(R.id.sig4Hud)
        sig4Tag = findViewById(R.id.sig4Tag)
        sig4Card = findViewById(R.id.sig4Card)
        lensRed = findViewById(R.id.lensRed)
        lensYellow = findViewById(R.id.lensYellow)
        lensLeft = findViewById(R.id.lensLeft)
        lensStraight = findViewById(R.id.lensStraight)
        sig4Main = findViewById(R.id.sig4Main)
        sig4Sub = findViewById(R.id.sig4Sub)
        sig4Src = findViewById(R.id.sig4Src)
        speedSign = findViewById(R.id.speedSign)
        speedSignWrap = findViewById(R.id.speedSignWrap)
        ssTop = findViewById(R.id.ssTop)
        ssNum = findViewById(R.id.ssNum)
        ssBottom = findViewById(R.id.ssBottom)
        ssDisc = findViewById(R.id.ssDisc)
    }

    private fun setupClickListeners() {
        btnModeAuto.setOnClickListener { setMode(NaviMode.AUTO) }
        btnModeTmap.setOnClickListener { setMode(NaviMode.TMAP) }
        btnModeKakao.setOnClickListener { setMode(NaviMode.KAKAO) }
        btnModeDemo.setOnClickListener { setMode(NaviMode.DEMO) }

        btnSettings.setOnClickListener {
            if (settingsDialog.isShowing) {
                settingsDialog.dismiss()
            } else {
                btnSettings.isSelected = true
                settingsDialog.show()
            }
        }

        btnDirStraight.setOnClickListener { onManualDirClicked(NavDirection.STRAIGHT) }
        btnDirLeft.setOnClickListener { onManualDirClicked(NavDirection.LEFT) }
        btnDirRight.setOnClickListener { onManualDirClicked(NavDirection.RIGHT) }
        btnDirUturn.setOnClickListener { onManualDirClicked(NavDirection.UTURN) }
        btnDirOff.setOnClickListener { onManualDirClicked(NavDirection.OFF) }
    }

    private fun showSafetyDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.safety_title)
            .setMessage(R.string.safety_message)
            .setCancelable(false)
            .setPositiveButton(R.string.safety_confirm) { _, _ ->
                prefs.safetyAcknowledged = true
                autoPermissionAttempted = true
                requestRuntimePermissions()
            }
            .show()
    }

    // ================================================================ 권한 · 카메라 · GPS 재연결

    private fun requiredPermissions(): Array<String> = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION
    )

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun hasLocationPermission(): Boolean =
        hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
            hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)

    private fun missingPermissions(): List<String> =
        requiredPermissions().filter { !hasPermission(it) }

    private fun requestRuntimePermissions() {
        val missing = missingPermissions()
        if (missing.isEmpty()) {
            if (hasPermission(Manifest.permission.CAMERA)) startCameraIfPossible()
            if (hasLocationPermission()) startGps()
            refreshHud(force = true)
            return
        }
        if (permissionRequestInFlight) return
        permissionRequestInFlight = true
        permissionLauncher.launch(missing.toTypedArray())
    }

    private fun onPermissionsResult(result: Map<String, Boolean>) {
        permissionRequestInFlight = false
        if (hasPermission(Manifest.permission.CAMERA)) {
            startCameraIfPossible()
        } else {
            cameraState = CameraState.DENIED
        }
        if (hasLocationPermission()) {
            startGps()
        } else {
            gpsState = GpsState.DENIED
        }
        refreshHud(force = true)
    }

    private fun resumeCameraAndGps() {
        // 안전 안내를 아직 확인하지 않았으면 권한 요청·카메라 시작을 하지 않는다
        if (!prefs.safetyAcknowledged) return

        // 권한이 회수되었으면 카메라를 정리
        if (!hasPermission(Manifest.permission.CAMERA)) {
            if (cameraState != CameraState.DENIED) {
                try {
                    cameraProvider?.unbindAll()
                } catch (_: Exception) {
                }
                camera = null
                imageAnalysis = null
                cameraState = CameraState.DENIED
            }
        }

        if (missingPermissions().isNotEmpty() && !autoPermissionAttempted) {
            autoPermissionAttempted = true
            requestRuntimePermissions()
        }

        if (hasPermission(Manifest.permission.CAMERA)) startCameraIfPossible()
        if (hasLocationPermission()) startGps() else gpsState = GpsState.DENIED
    }

    private fun startCameraIfPossible() {
        if (cameraState == CameraState.LIVE || cameraState == CameraState.STARTING) return
        if (!hasPermission(Manifest.permission.CAMERA)) {
            cameraState = CameraState.DENIED
            return
        }
        cameraState = CameraState.STARTING
        cameraErrorMsg = null
        refreshHud(force = true)

        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                if (isDestroyed) return@addListener
                val provider = future.get()
                cameraProvider = provider

                val preview = Preview.Builder().build()
                preview.setSurfaceProvider(previewView.surfaceProvider)

                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .build()
                val rotation = previewView.display?.rotation ?: Surface.ROTATION_0
                preview.targetRotation = rotation
                analysis.targetRotation = rotation
                analysis.setAnalyzer(analysisExecutor) { image -> analyzeFrame(image) }
                imageAnalysis = analysis

                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis
                )
                cameraState = CameraState.LIVE
                cameraErrorMsg = null
            } catch (e: Exception) {
                cameraState = if (packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
                    CameraState.ERROR
                } else {
                    CameraState.UNAVAILABLE
                }
                cameraErrorMsg = e.message
            }
            refreshHud(force = true)
        }, ContextCompat.getMainExecutor(this))
    }

    /** CameraX ImageAnalysis 콜백 (analysisExecutor 단일 스레드에서 실행). */
    private fun analyzeFrame(image: ImageProxy) {
        try {
            if (!analysisEnabled) return
            if (image.format != ImageFormat.YUV_420_888) return
            val now = SystemClock.elapsedRealtime()
            val w = overlayW
            val h = overlayH

            // 1) 차선 추적 (성능 절약 ON 이면 200ms ≈ 5fps, OFF 이면 90ms ≈ 11fps)
            if (prefs.laneDetect) {
                val interval = if (prefs.powerSaver) LANE_INTERVAL_POWER_MS else LANE_INTERVAL_NORMAL_MS
                if (now - lastLaneAnalysisAt >= interval) {
                    lastLaneAnalysisAt = now
                    val track = laneDetector.detectTrack(image, w, h, now)
                    lastLaneTrack = track
                    val legacy = if (track.state != TrackState.SEARCH) track.toLaneResult() else null
                    lastPublishedLane = legacy
                    runOnUiThread {
                        if (!isDestroyed) {
                            overlay.setLaneTrack(track)
                            overlay.setLaneResult(legacy)
                        }
                    }
                }
            } else {
                laneDetector.reset()
                lastLaneTrack = LaneTrackResult.search()
                if (lastPublishedLane != null) {
                    lastPublishedLane = null
                    runOnUiThread {
                        if (!isDestroyed) {
                            overlay.setLaneTrack(null)
                            overlay.setLaneResult(null)
                        }
                    }
                }
            }

            // 2) 정차 중 4등식 신호등 상태 + 출발 알림 (참고용)
            if (prefs.signalAlertEnabled || prefs.signal4Enabled) {
                val interval = if (prefs.powerSaver) SIGNAL_INTERVAL_POWER_MS else SIGNAL_INTERVAL_NORMAL_MS
                if (now - lastSignalAnalysisAt >= interval) {
                    lastSignalAnalysisAt = now
                    val res = trafficLightDetector.analyzeFrame(
                        image,
                        analyzerSpeedKmh,
                        now,
                        prefs.signalTestMode
                    )
                    sig4Reading = res.reading
                    if (res.chimeTriggered) {
                        runOnUiThread {
                            if (!isDestroyed) onSignal4Chime()
                        }
                    }
                }
            } else {
                trafficLightDetector.resetIfNeeded()
                sig4Reading = Signal4Reading.none()
            }
        } catch (_: Exception) {
            // 한 프레임 처리 오류로 앱이 죽지 않게 한다
        } finally {
            image.close()
        }
    }

    // ================================================================ GPS

    private fun startGps() {
        if (!hasLocationPermission()) {
            gpsState = GpsState.DENIED
            return
        }
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: run {
            gpsState = GpsState.UNAVAILABLE
            return
        }
        locationManager = lm
        if (gpsUpdatesRegistered) return
        try {
            val gpsOn = lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
            val networkOn = lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            if (!gpsOn && !networkOn) {
                gpsState = GpsState.UNAVAILABLE
                refreshHud(force = true)
                return
            }
            if (gpsState != GpsState.LIVE) gpsState = GpsState.WAITING
            if (gpsOn) {
                lm.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 1000L, 0f, locationListener, Looper.getMainLooper()
                )
            }
            if (networkOn) {
                lm.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER, 2000L, 0f, locationListener, Looper.getMainLooper()
                )
            }
            gpsUpdatesRegistered = true

            // 최근 마지막 위치가 있으면 즉시 초기값으로 사용
            var last: Location? = null
            try {
                if (gpsOn) last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            } catch (_: SecurityException) {
            }
            if (last == null) {
                try {
                    last = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                } catch (_: SecurityException) {
                }
            }
            if (last != null && SystemClock.elapsedRealtimeNanos() - last.elapsedRealtimeNanos <= LAST_KNOWN_MAX_AGE_NS) {
                onGpsLocation(last)
            }
        } catch (_: SecurityException) {
            gpsState = GpsState.DENIED
            gpsUpdatesRegistered = false
        } catch (_: Exception) {
            gpsState = GpsState.UNAVAILABLE
            gpsUpdatesRegistered = false
        }
        refreshHud(force = true)
    }

    private fun stopGpsUpdates() {
        if (!gpsUpdatesRegistered) return
        try {
            locationManager?.removeUpdates(locationListener)
        } catch (_: Exception) {
        }
        gpsUpdatesRegistered = false
    }

    private fun onGpsLocation(location: Location) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val accuracy = if (location.hasAccuracy()) location.accuracy else null
        var speedMps: Float? = if (location.hasSpeed() && location.speed >= 0f) location.speed else null
        val prev = lastGpsLocation
        if (speedMps == null && prev != null) {
            val dt = (location.time - prev.time) / 1000.0
            if (dt in 0.5..30.0) {
                val dist = GeoUtils.haversineMeters(
                    prev.latitude, prev.longitude, location.latitude, location.longitude
                )
                val v = dist / dt
                if (v < 75.0) speedMps = v.toFloat()
            }
        }
        lastGpsLocation = location
        gpsAccuracyM = accuracy
        // v2: GPS 헤딩(도) — 없으면 3m 이상 이동 시 이동 방향으로 추정
        if (location.hasBearing() && location.bearing >= 0f && location.speed > 1.5f) {
            lastGpsBearingDeg = location.bearing.toDouble()
        } else if (prev != null) {
            val moved = GeoUtils.haversineMeters(prev.latitude, prev.longitude, location.latitude, location.longitude)
            if (moved >= 3.0) {
                lastGpsBearingDeg = RouteLookahead.bearingDegBetween(
                    GeoPoint(prev.latitude, prev.longitude),
                    GeoPoint(location.latitude, location.longitude)
                ).toDouble()
            }
        }
        if (speedMps != null) {
            gpsSpeedKmh = speedMps * 3.6f
            gpsSpeedAtElapsed = nowElapsed
        } else {
            gpsSpeedKmh = null
        }
        gpsState = GpsState.LIVE

        onGpsForRoute(location, nowElapsed)
        refreshHud(force = true)
    }

    private fun freshGpsSpeedKmh(nowElapsed: Long): Float? {
        val sp = gpsSpeedKmh ?: return null
        return if (nowElapsed - gpsSpeedAtElapsed <= GPS_SPEED_FRESH_MS) sp else null
    }

    // ================================================================ 메인 티커 (시뮬레이션 · HUD)

    private val tickerRunnable = object : Runnable {
        override fun run() {
            if (!tickerRunning) return
            val nowUp = SystemClock.uptimeMillis()
            val dt = ((nowUp - lastTickAt).coerceIn(10L, 250L)) / 1000f
            lastTickAt = nowUp
            val nowElapsed = SystemClock.elapsedRealtime()

            overlayW = overlay.width
            overlayH = overlay.height
            analysisEnabled = !simulationActive

            if (simulationActive) {
                updateSimulation(dt, nowElapsed)
                analyzerSpeedKmh = null
                val spDemo = demoSimSpeed
                overlay.setSpeedKmh(spDemo)
                overlay.setDemoState(true, demoTravelMeters, spDemo)
                overlay.setRouteFrame(null)
                lastRouteFrame = null
                if (prefs.laneDetect) {
                    val demoTrack = LaneDetector.demoTrack(overlay.vpHeightPercent / 100f)
                    demoLaneTrack = demoTrack
                    overlay.setLaneTrack(demoTrack)
                    overlay.setLaneResult(demoTrack.toLaneResult())
                } else {
                    demoLaneTrack = null
                    overlay.setLaneTrack(null)
                    overlay.setLaneResult(null)
                }
            } else {
                updateLiveAlertCountdown(dt, nowElapsed)
                val sp = freshGpsSpeedKmh(nowElapsed)
                analyzerSpeedKmh = sp
                overlay.setSpeedKmh(sp ?: 0f)
                overlay.setDemoState(false, 0.0, sp ?: 0f)
                demoLaneTrack = null
                overlay.setLaneTrack(if (prefs.laneDetect) lastLaneTrack else null)
                overlay.setLaneResult(if (prefs.laneDetect) lastPublishedLane else null)
                updateRouteLookahead(nowElapsed)
            }

            if (nowUp - lastHudRefreshAt >= HUD_REFRESH_INTERVAL_MS) {
                lastHudRefreshAt = nowUp
                refreshHud(force = false)
            }
            mainHandler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    private fun updateSimulation(dt: Float, nowElapsed: Long) {
        val nowSec = (nowElapsed - demoStartElapsed) / 1000.0
        if (nowSec >= demoNextSpeedChangeAtSec) {
            demoTargetSpeed = 30f + random.nextFloat() * 48f // 30 ~ 78 km/h
            demoNextSpeedChangeAtSec = nowSec + 2.5 + random.nextDouble() * 3.5
        }
        val diff = demoTargetSpeed - demoSimSpeed
        val rate = if (diff > 0f) 9f else 14f
        if (abs(diff) < 0.25f) {
            demoSimSpeed = demoTargetSpeed
        } else {
            demoSimSpeed += (if (diff > 0f) 1f else -1f) * min(abs(diff), rate * dt)
        }
        demoSimSpeed = demoSimSpeed.coerceIn(0f, 115f)
        demoTravelMeters += (demoSimSpeed / 3.6f) * dt

        if (demoDir != NavDirection.OFF) {
            val k = if (prefs.autoDirDemo) 2.4 else 1.0
            demoDist -= (demoSimSpeed / 3.6) * dt * k
            if (demoDist <= 0.0) {
                if (prefs.autoDirDemo) {
                    advanceDemoDirection()
                } else {
                    demoDist = 0.0
                }
            }
        }
    }

    private fun advanceDemoDirection() {
        demoCycleIndex = (demoCycleIndex + 1) % DIR_CYCLE.size
        demoDir = DIR_CYCLE[demoCycleIndex]
        demoDist = defaultDistFor(demoDir)
    }

    private fun defaultDistFor(dir: NavDirection): Double = when (dir) {
        NavDirection.STRAIGHT -> 300.0
        NavDirection.LEFT -> 200.0
        NavDirection.RIGHT -> 200.0
        NavDirection.UTURN -> 120.0
        NavDirection.OFF -> 0.0
    }

    private fun updateLiveAlertCountdown(dt: Float, nowElapsed: Long) {
        val chosen = pickFreshAlert(nowElapsed)
        if (chosen == null) {
            chosenAlertTimestamp = -1L
            return
        }
        if (chosen.timestampMs != chosenAlertTimestamp) {
            chosenAlertTimestamp = chosen.timestampMs
            liveDirection = chosen.direction
                ?: liveDirection.takeIf { it != NavDirection.OFF }
                ?: NavDirection.STRAIGHT
            liveDistRemaining = chosen.distanceMeters
            liveAlertText = chosen.text
        }
        val sp = freshGpsSpeedKmh(nowElapsed)
        val dist = liveDistRemaining
        if (dist != null && sp != null && sp > 3f) {
            liveDistRemaining = (dist - (sp / 3.6f) * dt).coerceAtLeast(0.0)
        }
    }

    private fun allowedAlertSources(): List<NaviSource> = when (mode) {
        NaviMode.AUTO -> listOf(NaviSource.TMAP, NaviSource.KAKAO, NaviSource.NAVER)
        NaviMode.TMAP -> listOf(NaviSource.TMAP)
        NaviMode.KAKAO -> listOf(NaviSource.KAKAO)
        NaviMode.DEMO -> emptyList()
    }

    private fun pickFreshAlert(nowElapsed: Long): NaviAlert? {
        val allowed = allowedAlertSources()
        if (allowed.isEmpty()) return null
        var best: NaviAlert? = null
        for (src in allowed) {
            val a = alertsBySource[src] ?: continue
            val age = nowElapsed - a.timestampMs
            if (age in 0 until ALERT_FRESH_MS) {
                if (best == null || a.timestampMs > best.timestampMs) best = a
            }
        }
        return best
    }

    // ================================================================ 길안내 표시 · HUD

    private fun resolveDisplayInstruction(nowElapsed: Long): DisplayInstruction {
        if (simulationActive) {
            return DisplayInstruction(
                direction = demoDir,
                distanceMeters = demoDist,
                detail = getString(R.string.detail_demo),
                source = NaviSource.DEMO,
                provider = null,
                sourceLabel = "데모"
            )
        }

        val manual = manualOverrideDir
        if (manual != null) {
            if (nowElapsed <= manualOverrideUntil) {
                return DisplayInstruction(
                    direction = manual,
                    distanceMeters = manualOverrideDist,
                    detail = "수동 테스트 · 2분 후 자동 해제",
                    source = NaviSource.TEST,
                    provider = null,
                    sourceLabel = "수동 테스트"
                )
            } else {
                manualOverrideDir = null
            }
        }

        val alert = pickFreshAlert(nowElapsed)
        if (alert != null) {
            return DisplayInstruction(
                direction = liveDirection,
                distanceMeters = liveDistRemaining,
                detail = liveAlertText.ifBlank { "내비 알림" },
                source = alert.source,
                provider = null,
                sourceLabel = alertSourceLabel(alert.source)
            )
        }

        val plan = routeTracker.routePlan
        val progress = routeProgress
        if (plan != null && progress != null) {
            val provider = apiProvider ?: plan.provider
            val providerLabel = "경로 API · ${provider.label}"
            if (routeFinished || progress.finished) {
                val parts = ArrayList<String>(2)
                if (plan.note.isNotBlank()) parts.add(plan.note)
                parts.add("목적지 도착")
                return DisplayInstruction(
                    direction = NavDirection.OFF,
                    distanceMeters = 0.0,
                    detail = parts.joinToString(" · "),
                    source = NaviSource.API,
                    provider = provider,
                    sourceLabel = providerLabel
                )
            }
            val parts = ArrayList<String>(3)
            if (plan.note.isNotBlank()) parts.add(plan.note)
            parts.add(progress.text)
            parts.add("남은 ${formatDistance(progress.remainingMeters)}")
            return DisplayInstruction(
                direction = progress.direction,
                distanceMeters = progress.distanceToManeuverMeters,
                detail = parts.joinToString(" · "),
                source = NaviSource.API,
                provider = provider,
                sourceLabel = providerLabel
            )
        }

        return DisplayInstruction(
            direction = NavDirection.OFF,
            distanceMeters = null,
            detail = standbyDetail(),
            source = NaviSource.NONE,
            provider = null,
            sourceLabel = "대기"
        )
    }

    private fun standbyDetail(): String {
        val hasKey = prefs.tmapKey.isNotBlank() || prefs.kakaoKey.isNotBlank()
        val noNotifAccess = !NaviNotificationListener.isPermissionGranted(this)
        val note = apiFailureNote
        return when {
            !hasKey && noNotifAccess -> "알림 접근 권한 꺼짐 · 설정에서 켜거나 API 키 입력"
            !hasKey -> "경로 API 키 없음 · 내비 앱 알림 대기 중"
            prefs.destinationOrNull() == null -> "경로 API 목적지 미설정 · 내비 앱 알림 대기 중"
            gpsState != GpsState.LIVE -> "GPS 위치 확인 중 · 내비 앱 알림 대기 중"
            note != null -> "API 실패: $note"
            else -> "내비 앱 알림 대기 중"
        }
    }

    private fun alertSourceLabel(src: NaviSource): String = when (src) {
        NaviSource.TMAP -> "TMAP 알림"
        NaviSource.KAKAO -> "KAKAO 알림"
        NaviSource.NAVER -> "NAVER 알림"
        else -> src.label
    }

    private fun formatDistance(d: Double?): String {
        if (d == null) return getString(R.string.dist_none)
        if (d <= 0.0) return "0 m"
        if (d >= 1000.0) return String.format(Locale.US, "%.1f km", d / 1000.0)
        if (d < 10.0) return "${max(1, d.roundToInt())} m"
        return "${(d / 5.0).roundToInt() * 5} m"
    }

    private fun refreshHud(force: Boolean) {
        if (!::overlay.isInitialized) return
        val nowElapsed = SystemClock.elapsedRealtime()
        val display = resolveDisplayInstruction(nowElapsed)

        val dirText = display.direction.label
        if (force || guideDir.text.toString() != dirText) guideDir.text = dirText
        val distText = formatDistance(display.distanceMeters)
        if (force || guideDist.text.toString() != distText) guideDist.text = distText
        if (force || guideDetail.text.toString() != display.detail) guideDetail.text = display.detail
        if (force || guideSource.text.toString() != display.sourceLabel) guideSource.text = display.sourceLabel

        applyGuideCardStyle(display.direction)
        overlay.setDirection(display.direction)
        updateDirButtonSelection(display.direction)
        updateSpeedHud(nowElapsed)
        updateStatusPills(display)
        updateTrackPill(display)
        updateSig4Hud(display, nowElapsed)
        updateSchoolZoneHud(nowElapsed)
    }

    /**
     * 길안내 카드 스타일.
     * - 직진: 청록(#22E6FF) 아이콘 + 기본 어두운 카드
     * - 좌회전 · 우회전(및 유턴): 전기 블루 강조 — 파란 글로우 테두리·그라데이션 배경(bg_guide_card_turn),
     *   밝은 코어(#E6F7FF) 아이콘 + 청록 링(#00D8FF) + 방사형 글로우(guideGlow) + 아이콘 맥동(펄스),
     *   거리 숫자에 파란 발광 그림자(#00B4FF, 22dp)
     */
    private fun applyGuideCardStyle(dir: NavDirection) {
        val isTurn = dir.isTurn
        if (styledDir == dir && styledTurn == isTurn) return
        styledDir = dir
        styledTurn = isTurn

        val dim = ContextCompat.getColor(this, R.color.sub)
        val cyan = ContextCompat.getColor(this, R.color.cyan)
        val blueCore = ContextCompat.getColor(this, R.color.blue_core)
        val blueSoft = ContextCompat.getColor(this, R.color.cyan_soft)
        val d = resources.displayMetrics.density

        guideIcon.setImageResource(iconResFor(dir))

        pulseAnimator?.cancel()
        pulseAnimator = null
        guideIcon.animate().cancel()
        guideIcon.scaleX = 1f
        guideIcon.scaleY = 1f

        when {
            dir == NavDirection.OFF -> {
                guideCard.setBackgroundResource(R.drawable.bg_guide_card_off)
                guideIconWrap.setBackgroundResource(R.drawable.bg_guide_icon)
                guideGlow.alpha = 0f
                guideIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#FF7D99AD"))
                guideDir.setTextColor(dim)
                guideSource.setTextColor(dim)
                guideDist.setTextColor(Color.parseColor("#FFC4D6E4"))
                guideDist.setShadowLayer(0f, 0f, 0f, 0)
            }
            isTurn -> {
                guideCard.setBackgroundResource(R.drawable.bg_guide_card_turn)
                guideIconWrap.setBackgroundResource(R.drawable.bg_guide_icon_turn)
                guideIcon.imageTintList = ColorStateList.valueOf(blueCore)
                guideDir.setTextColor(blueSoft)
                guideSource.setTextColor(Color.parseColor("#FF00D8FF"))
                guideDist.setTextColor(Color.WHITE)
                guideDist.setShadowLayer(22f * d, 0f, 0f, Color.parseColor("#FF00B4FF"))
                guideGlow.alpha = 0.55f
                startTurnPulse()
            }
            else -> {
                guideCard.setBackgroundResource(R.drawable.bg_guide_card)
                guideIconWrap.setBackgroundResource(R.drawable.bg_guide_icon)
                guideGlow.alpha = 0f
                guideIcon.imageTintList = ColorStateList.valueOf(cyan)
                guideDir.setTextColor(dim)
                guideSource.setTextColor(dim)
                guideDist.setTextColor(Color.WHITE)
                guideDist.setShadowLayer(10f * d, 0f, 0f, Color.parseColor("#6622E6FF"))
            }
        }
    }

    private fun startTurnPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = ValueAnimator.ofFloat(0.35f, 1.0f).apply {
            duration = 560L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                guideGlow.alpha = v
                val scale = 0.94f + 0.10f * v
                guideIcon.scaleX = scale
                guideIcon.scaleY = scale
            }
            start()
        }
    }

    private fun cancelPulseAnimator() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        guideGlow.alpha = 0f
    }

    private fun iconResFor(dir: NavDirection): Int = when (dir) {
        NavDirection.STRAIGHT -> R.drawable.ic_turn_straight
        NavDirection.LEFT -> R.drawable.ic_turn_left
        NavDirection.RIGHT -> R.drawable.ic_turn_right
        NavDirection.UTURN -> R.drawable.ic_turn_uturn
        NavDirection.OFF -> R.drawable.ic_turn_off
    }

    private fun updateDirButtonSelection(dir: NavDirection) {
        if (btnDirStraight.isSelected != (dir == NavDirection.STRAIGHT)) btnDirStraight.isSelected = dir == NavDirection.STRAIGHT
        if (btnDirLeft.isSelected != (dir == NavDirection.LEFT)) btnDirLeft.isSelected = dir == NavDirection.LEFT
        if (btnDirRight.isSelected != (dir == NavDirection.RIGHT)) btnDirRight.isSelected = dir == NavDirection.RIGHT
        if (btnDirUturn.isSelected != (dir == NavDirection.UTURN)) btnDirUturn.isSelected = dir == NavDirection.UTURN
        if (btnDirOff.isSelected != (dir == NavDirection.OFF)) btnDirOff.isSelected = dir == NavDirection.OFF
    }

    private fun updateSpeedHud(nowElapsed: Long) {
        val sp: Float?
        val sub: String
        val acc: String
        if (simulationActive) {
            sp = demoSimSpeed
            sub = "데모 가상 속도"
            acc = "카메라·GPS 없이 시뮬레이션"
        } else if (gpsState == GpsState.LIVE) {
            val fresh = gpsSpeedKmh != null && nowElapsed - gpsSpeedAtElapsed < GPS_SPEED_FRESH_MS
            sp = if (fresh) gpsSpeedKmh else null
            sub = if (fresh) "GPS 실시간" else "GPS 연결됨 · 속도 측정 중"
            val a = gpsAccuracyM
            acc = if (a != null) "위치 정확도 ±${a.roundToInt()} m" else ""
        } else {
            sp = null
            sub = when (gpsState) {
                GpsState.DENIED -> "GPS 권한 거부됨"
                GpsState.UNAVAILABLE -> "GPS 신호 없음"
                GpsState.WAITING -> "GPS 위치 확인 중…"
                else -> "GPS 대기"
            }
            acc = ""
        }
        val sTxt = if (sp == null) getString(R.string.speed_placeholder) else sp.roundToInt().toString()
        if (speedValue.text.toString() != sTxt) speedValue.text = sTxt
        if (speedSub.text.toString() != sub) speedSub.text = sub
        if (gpsAcc.text.toString() != acc) gpsAcc.text = acc
    }

    private fun updateStatusPills(display: DisplayInstruction) {
        when (cameraState) {
            CameraState.IDLE -> setPill(pillCam, "카메라 대기", PillStyle.NEUTRAL)
            CameraState.STARTING -> setPill(pillCam, "카메라 여는 중", PillStyle.WARN)
            CameraState.LIVE -> setPill(pillCam, "카메라 연결됨", PillStyle.OK)
            CameraState.DENIED -> setPill(pillCam, "카메라 권한 거부", PillStyle.BAD)
            CameraState.UNAVAILABLE -> setPill(pillCam, "카메라 없음", PillStyle.BAD)
            CameraState.ERROR -> setPill(pillCam, "카메라 오류", PillStyle.BAD)
        }
        when (gpsState) {
            GpsState.IDLE -> setPill(pillGps, "GPS 대기", PillStyle.NEUTRAL)
            GpsState.WAITING -> setPill(pillGps, "GPS 위치 확인 중", PillStyle.WARN)
            GpsState.LIVE -> setPill(pillGps, "GPS 연결됨", PillStyle.OK)
            GpsState.DENIED -> setPill(pillGps, "GPS 권한 거부", PillStyle.BAD)
            GpsState.UNAVAILABLE -> setPill(pillGps, "GPS 신호 없음", PillStyle.BAD)
        }
        val naviText: String
        val naviStyle: PillStyle
        when (display.source) {
            NaviSource.TMAP -> {
                naviText = "내비 · TMAP 알림"
                naviStyle = PillStyle.OK
            }
            NaviSource.KAKAO -> {
                naviText = "내비 · KAKAO 알림"
                naviStyle = PillStyle.OK
            }
            NaviSource.NAVER -> {
                naviText = "내비 · NAVER 알림"
                naviStyle = PillStyle.OK
            }
            NaviSource.API -> {
                naviText = ("내비 · API ${display.provider?.label ?: ""}").trim()
                naviStyle = PillStyle.OK
            }
            NaviSource.DEMO -> {
                naviText = "내비 · DEMO"
                naviStyle = PillStyle.WARN
            }
            NaviSource.TEST -> {
                naviText = "내비 · TEST"
                naviStyle = PillStyle.WARN
            }
            NaviSource.NONE -> {
                naviText = "내비 · 대기"
                naviStyle = PillStyle.NEUTRAL
            }
        }
        setPill(pillNavi, naviText, naviStyle)
    }

    private fun setPill(view: TextView, text: String, style: PillStyle) {
        val full = "● $text"
        if (view.text.toString() != full) view.text = full
        applyPillStyle(view, style)
    }

    private fun applyPillStyle(view: TextView, style: PillStyle) {
        if (view.tag == style) return
        view.tag = style
        val bgRes = when (style) {
            PillStyle.NEUTRAL -> R.drawable.bg_pill
            PillStyle.OK -> R.drawable.bg_pill_ok
            PillStyle.WARN -> R.drawable.bg_pill_warn
            PillStyle.BAD -> R.drawable.bg_pill_bad
        }
        val colorRes = when (style) {
            PillStyle.NEUTRAL -> R.color.pill_text
            PillStyle.OK -> R.color.pill_text_ok
            PillStyle.WARN -> R.color.pill_text_warn
            PillStyle.BAD -> R.color.pill_text_bad
        }
        view.setBackgroundResource(bgRes)
        view.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    // ================================================================ 모드 전환 · 수동 방향 버튼

    private fun updateModeButtons() {
        btnModeAuto.isSelected = mode == NaviMode.AUTO
        btnModeTmap.isSelected = mode == NaviMode.TMAP
        btnModeKakao.isSelected = mode == NaviMode.KAKAO
        btnModeDemo.isSelected = mode == NaviMode.DEMO
    }

    private fun setMode(newMode: NaviMode) {
        if (mode == newMode) return
        mode = newMode
        prefs.mode = newMode
        updateModeButtons()
        settingsDialog.syncModeSelection(newMode)
        manualOverrideDir = null
        resetRouteState()
        if (newMode != NaviMode.DEMO) {
            maybeRequestRoute(force = true)
        }
        refreshHud(force = true)
    }

    private fun onManualDirClicked(dir: NavDirection) {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (simulationActive) {
            demoDir = dir
            demoDist = defaultDistFor(dir)
            if (dir != NavDirection.OFF) {
                val idx = DIR_CYCLE.indexOf(dir)
                if (idx >= 0) demoCycleIndex = idx
            }
        } else {
            manualOverrideDir = dir
            manualOverrideDist = defaultDistFor(dir)
            manualOverrideUntil = nowElapsed + MANUAL_OVERRIDE_DURATION_MS
        }
        refreshHud(force = true)
    }

    // ================================================================ NaviStateBus (알림 리스너 → UI)

    override fun onNaviAlert(alert: NaviAlert) {
        alertsBySource[alert.source] = alert
        manualOverrideDir = null
        updateLiveAlertCountdown(0f, SystemClock.elapsedRealtime())
        refreshHud(force = true)
    }

    override fun onNaviState(state: NaviState) {
        // 알림 단위(onNaviAlert)로 처리하므로 여기서는 별도 동작 없음. 향후 노트8 중계 확장 지점.
    }

    override fun onListenerConnectionChanged(connected: Boolean) {
        settingsDialog.refreshNotificationAccessStatus()
        refreshHud(force = true)
    }

    // ================================================================ 정차 중 신호등 출발 알림 (참고용)

    private fun onSignalChangeDetected() {
        if (!prefs.signalAlertEnabled) return
        showSignalBadgeText(getString(R.string.signal_change_badge), "", SignalBadgeStyle.GO)
        if (prefs.signalAlertSound) {
            playSignalChimeUnlessInCall()
        }
    }

    /** v2: 정차 중 4등식 신호등이 초록 계열로 바뀐 순간(감지기 무장 후 0.7초 유지) 차임벨 + 배지. */
    private fun onSignal4Chime() {
        if (!prefs.signalAlertEnabled) return
        val dir = resolveDisplayInstruction(SystemClock.elapsedRealtime()).direction
        val st = sig4Reading.state
        if (!st.isGoLens) return
        val eval = Signal4Evaluator.evaluate(st, dir)
        showSignalBadgeText(eval.main, eval.sub, if (eval.canGo) SignalBadgeStyle.GO else SignalBadgeStyle.WAIT)
        if (prefs.signalAlertSound) {
            playSignalChimeUnlessInCall()
        }
    }

    private fun showSignalBadgeText(main: String, sub: String, style: SignalBadgeStyle) {
        val text = if (sub.isBlank()) main else "$main · $sub"
        if (signalText.text.toString() != text) signalText.text = text
        val dotColor = when (style) {
            SignalBadgeStyle.GO -> Color.parseColor("#FF3DFFA0")
            SignalBadgeStyle.WAIT -> Color.parseColor("#FFFFD98A")
            SignalBadgeStyle.STOP -> Color.parseColor("#FFFF6B6B")
        }
        signalDot.backgroundTintList = ColorStateList.valueOf(dotColor)

        signalHideRunnable?.let { mainHandler.removeCallbacks(it) }
        signalBadge.animate().cancel()
        signalBadge.visibility = View.VISIBLE
        signalBadge.alpha = 0f
        signalBadge.scaleX = 0.92f
        signalBadge.scaleY = 0.92f
        signalBadge.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .start()

        val hide = Runnable {
            signalBadge.animate()
                .alpha(0f)
                .setDuration(300L)
                .withEndAction { signalBadge.visibility = View.GONE }
                .start()
        }
        signalHideRunnable = hide
        mainHandler.postDelayed(hide, SIGNAL_BADGE_SHOW_MS)
    }

    private fun hideSignalBadgeImmediately() {
        signalHideRunnable?.let { mainHandler.removeCallbacks(it) }
        signalHideRunnable = null
        signalBadge.animate().cancel()
        signalBadge.visibility = View.GONE
        signalBadge.alpha = 0f
    }

    /**
     * 신호등 출발 차임벨을 울린다.
     * 단, AudioManager.mode 가 통화/벨소리 상태(MODE_IN_CALL · MODE_IN_COMMUNICATION · MODE_RINGTONE)이면
     * 소리를 내지 않고 화면 배지만 표시한다. (READ_PHONE_STATE 같은 위험 권한 없이 AudioManager 만 사용)
     */
    private fun playSignalChimeUnlessInCall() {
        if (isInCall()) return
        releaseTone()
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, SIGNAL_TONE_VOLUME)
            toneGenerator = tg
            tg.startTone(ToneGenerator.TONE_PROP_ACK, SIGNAL_TONE_DURATION_MS)
            val release = Runnable { releaseTone() }
            toneReleaseRunnable = release
            mainHandler.postDelayed(release, SIGNAL_TONE_RELEASE_DELAY_MS)
        } catch (_: RuntimeException) {
            releaseTone()
        }
    }

    /** 통화/벨소리 상태면 소리를 내지 않는다(배지만 표시). 위험 권한 없이 AudioManager.mode 만 사용. */
    private fun isInCall(): Boolean {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val audioMode = audioManager.mode
        return audioMode == AudioManager.MODE_IN_CALL ||
            audioMode == AudioManager.MODE_IN_COMMUNICATION ||
            audioMode == AudioManager.MODE_RINGTONE
    }

    private fun releaseTone() {
        toneReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
        toneReleaseRunnable = null
        try {
            toneGenerator?.release()
        } catch (_: Exception) {
        }
        toneGenerator = null
    }

    // ================================================================ 경로 API (TMAP → Kakao 자동 폴백)

    private fun resetRouteState() {
        routeRequestSeq++
        routeRequestInFlight = false
        routeTracker.clear()
        routeProgress = null
        apiProvider = null
        apiFailureNote = null
        lastRouteRequestAt = 0L
        rerouteBackoffUntil = 0L
        routeFinished = false
        routeLookahead.reset()
        lastRouteFrame = null
        if (::overlay.isInitialized) overlay.setRouteFrame(null)
    }

    private fun onGpsForRoute(location: Location, nowElapsed: Long) {
        if (simulationActive) return
        val pos = GeoPoint(location.latitude, location.longitude)
        val plan = routeTracker.routePlan
        if (plan == null) {
            maybeRequestRoute(force = false)
            return
        }
        val progress = routeTracker.update(pos)
        routeProgress = progress
        if (progress == null) return
        if (progress.finished && !routeFinished) {
            routeFinished = true
            refreshHud(force = true)
        }
        // 경로 이탈 시 재탐색 (최소 20초 간격, 실패 시 60초 백오프)
        if (!progress.finished && progress.offPathMeters > OFF_PATH_THRESHOLD_M && !routeRequestInFlight) {
            maybeRequestRoute(force = false)
        }
    }

    private fun maybeRequestRoute(force: Boolean) {
        if (mode == NaviMode.DEMO) return
        if (simulationActive) return
        val loc = lastGpsLocation ?: return
        val dest = prefs.destinationOrNull() ?: return
        val tmapKey = prefs.tmapKey
        val kakaoKey = prefs.kakaoKey
        if (tmapKey.isBlank() && kakaoKey.isBlank()) return
        if (routeRequestInFlight) return

        val now = SystemClock.elapsedRealtime()
        if (!force) {
            if (now < rerouteBackoffUntil) return
            if (now - lastRouteRequestAt < MIN_ROUTE_REQUEST_INTERVAL_MS) return
        }

        val prefer: NaviSource? = when (mode) {
            NaviMode.TMAP -> NaviSource.TMAP
            NaviMode.KAKAO -> NaviSource.KAKAO
            else -> null
        }
        val origin = GeoPoint(loc.latitude, loc.longitude)

        routeRequestInFlight = true
        lastRouteRequestAt = now
        routeRequestSeq++
        val seq = routeRequestSeq

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                RoutingApiClient(tmapKey, kakaoKey).requestRoute(origin, dest, prefer)
            }
            if (seq != routeRequestSeq) return@launch // 모드/설정 변경으로 무효화된 요청
            routeRequestInFlight = false
            when (result) {
                is RoutingApiClient.Result.Success -> {
                    val plan = result.plan
                    routeTracker.setPlan(plan)
                    apiProvider = plan.provider
                    apiFailureNote = null
                    routeFinished = false
                    rerouteBackoffUntil = 0L
                    routeProgress = routeTracker.update(origin)
                }
                is RoutingApiClient.Result.Failure -> {
                    apiFailureNote = result.message
                    rerouteBackoffUntil = SystemClock.elapsedRealtime() + ROUTE_FAILURE_BACKOFF_MS
                    if (routeTracker.routePlan == null) routeProgress = null
                }
            }
            refreshHud(force = true)
        }
    }

    // ================================================================ SettingsDialog.Listener

    override fun onDisplaySettingsChanged() {
        applyDisplaySettings()
        refreshHud(force = true)
    }

    private fun applyDisplaySettings() {
        overlay.vpHeightPercent = prefs.vpHeight
        overlay.guideWidthPercent = prefs.guideWidth
        overlay.guideTiltDeg = prefs.guideTilt
        overlay.showGuide = prefs.showGuide
        overlay.showLane = prefs.laneDetect
        overlay.powerSaver = prefs.powerSaver
        overlay.guideColorMode = prefs.guideColorMode
        overlay.adaptiveLength = prefs.adaptiveLength
        overlay.guideLengthFactor = prefs.guideLengthFactor
        overlay.invalidate()
    }

    override fun onModeSelected(mode: NaviMode) {
        setMode(mode)
    }

    override fun onSignalSettingsChanged() {
        lastSig4Key = ""
        lastLimitKey = ""
        if (!prefs.signalAlertEnabled && !prefs.signal4Enabled) {
            sig4Reading = Signal4Reading.none()
            sig4Hud.visibility = View.GONE
        }
        if (!prefs.schoolZoneAlertEnabled) {
            speedSign.visibility = View.GONE
            stopLimitBlink()
        }
        refreshHud(force = true)
    }

    override fun onApiSettingsSaved() {
        resetRouteState()
        maybeRequestRoute(force = true)
        refreshHud(force = true)
    }

    override fun onRequestRuntimePermissions() {
        requestRuntimePermissions()
    }

    override fun onRequestNotificationAccess() {
        NaviNotificationListener.openPermissionSettings(this)
    }

    override fun onDialogClosed() {
        btnSettings.isSelected = false
        hideSystemBars()
    }

    // ================================================================ v2: 차선 추적/경로 연동 배지

    private fun updateTrackPill(display: DisplayInstruction) {
        val routeActive = lastRouteFrame?.hasPath == true &&
            prefs.showGuide && display.direction != NavDirection.OFF
        val text: String
        val style: PillStyle
        if (routeActive) {
            text = "● 경로 연동"
            style = PillStyle.OK
        } else {
            val tr = if (simulationActive) demoLaneTrack else lastLaneTrack
            if (tr != null && tr.state == TrackState.TRACK) {
                val pct = (tr.confidence * 100f).roundToInt().coerceIn(0, 100)
                text = "● 차선 추적 $pct%"
                style = if (pct >= 55) PillStyle.OK else PillStyle.WARN
            } else if (tr != null && tr.state == TrackState.HOLD) {
                text = "● 보정 유지"
                style = PillStyle.WARN
            } else {
                text = "○ 탐색 중"
                style = PillStyle.NEUTRAL
            }
        }
        val key = "$text|$style"
        if (key != lastTrackPillKey) {
            lastTrackPillKey = key
            pillTrack.text = text
            applyPillStyle(pillTrack, style)
        }
    }

    // ================================================================ v2: 경로 미리보기(경로 API 폴리라인 → 카메라 원근 투영)

    private fun updateRouteLookahead(nowElapsed: Long) {
        val plan = routeTracker.routePlan
        val loc = lastGpsLocation
        if (plan == null || loc == null || routeFinished) {
            lastRouteFrame = null
            overlay.setRouteFrame(null)
            return
        }
        val pos = GeoPoint(loc.latitude, loc.longitude)
        val nearest = routeProgress?.nearestPathIndex ?: 0
        val bearing = currentBearingDeg(loc, plan, nearest)
        val assist = if (prefs.laneDetect) {
            lastLaneTrack.takeIf { it.state == TrackState.TRACK }?.lateralOffsetM
        } else {
            null
        }
        val frame = routeLookahead.update(
            plan, pos, bearing, nearest, nowElapsed,
            prefs.adaptiveLength, prefs.guideLengthFactor, assist
        )
        lastRouteFrame = frame
        overlay.setRouteFrame(frame)
    }

    /** 경로 투영에 쓸 차량 헤딩(도). GPS bearing → 최근 추정 → 경로 접선 순으로 대체. */
    private fun currentBearingDeg(loc: Location, plan: RoutePlan, nearest: Int): Float {
        if (loc.hasBearing() && loc.bearing >= 0f && loc.speed > 1.5f) return loc.bearing
        lastGpsBearingDeg?.let { return it.toFloat() }
        val path = plan.path
        val n = nearest.coerceIn(0, path.size - 1)
        var j = n + 1
        while (j < path.size && j <= n + 5) {
            if (GeoUtils.haversineMeters(path[n], path[j]) >= 3.0) break
            j++
        }
        if (j < path.size && j > n) return RouteLookahead.bearingDegBetween(path[n], path[j])
        if (n > 0) return RouteLookahead.bearingDegBetween(path[n - 1], path[n])
        return 0f
    }

    // ================================================================ v2: 정차 중 4등식 신호등 HUD

    private fun updateSig4Hud(display: DisplayInstruction, nowElapsed: Long) {
        val speed = if (simulationActive) demoSimSpeed else freshGpsSpeedKmh(nowElapsed)
        val stopped = (speed != null && speed <= TrafficLightDetector.STOPPED_SPEED_KMH) || prefs.signalTestMode
        if (!prefs.signal4Enabled || !stopped) {
            if (sig4Hud.visibility != View.GONE) sig4Hud.visibility = View.GONE
            return
        }
        if (sig4Hud.visibility != View.VISIBLE) sig4Hud.visibility = View.VISIBLE

        val reading = sig4Reading
        val st = if (reading.detected) reading.state else Signal4State.NONE
        val eval = Signal4Evaluator.evaluate(st, display.direction)
        val inCall = isInCall()
        val key = "${st.name}|${display.direction.name}|${reading.detected}|$inCall"
        if (key != lastSig4Key) {
            lastSig4Key = key
            applyLensStates(st)
            sig4Main.text = eval.main
            sig4Sub.text = eval.sub
            val src = StringBuilder()
            src.append(getString(if (reading.detected) R.string.sig4_src_detected else R.string.sig4_src_search))
            if (reading.detected) {
                src.append(" · ").append((reading.confidence * 100f).roundToInt().coerceIn(0, 100)).append("%")
            }
            if (inCall) src.append(" · ").append(getString(R.string.sig4_call_muted))
            sig4Src.text = src.toString()

            val prevState = lastSig4State
            lastSig4State = st
            if (st != prevState && st != Signal4State.NONE) {
                when {
                    st == Signal4State.RED -> {
                        // 빨간불은 HUD 만 표시(배지 없음)
                    }
                    st == Signal4State.YELLOW -> showSignalBadgeText(eval.main, eval.sub, SignalBadgeStyle.STOP)
                    else -> showSignalBadgeText(
                        eval.main, eval.sub,
                        if (eval.canGo) SignalBadgeStyle.GO else SignalBadgeStyle.WAIT
                    )
                }
            }
            if (eval.canGo && !lastSig4CanGo) {
                showSignalBadgeText(eval.main, eval.sub, SignalBadgeStyle.GO)
            }
        }
        lastSig4CanGo = eval.canGo
    }

    private fun applyLensStates(st: Signal4State) {
        val offColor = Color.parseColor("#47FFFFFF")
        val red = st == Signal4State.RED
        val yellow = st == Signal4State.YELLOW
        val left = st == Signal4State.LEFT || st == Signal4State.LEFT_STRAIGHT
        val straight = st == Signal4State.STRAIGHT || st == Signal4State.LEFT_STRAIGHT

        lensRed.setBackgroundResource(if (red) R.drawable.bg_lens_red_on else R.drawable.bg_lens_off)
        lensRed.setTextColor(if (red) Color.WHITE else offColor)
        lensYellow.setBackgroundResource(if (yellow) R.drawable.bg_lens_yellow_on else R.drawable.bg_lens_off)
        lensYellow.setTextColor(if (yellow) Color.parseColor("#FF221600") else offColor)
        lensLeft.setBackgroundResource(if (left) R.drawable.bg_lens_left_on else R.drawable.bg_lens_off)
        lensLeft.setTextColor(if (left) Color.parseColor("#FF062414") else offColor)
        lensStraight.setBackgroundResource(if (straight) R.drawable.bg_lens_straight_on else R.drawable.bg_lens_off)
        lensStraight.setTextColor(if (straight) Color.parseColor("#FF03203A") else offColor)
    }

    // ================================================================ v2: 어린이 보호구역 · 제한속도 표지판

    private fun resolveSpeedLimit(nowElapsed: Long): SpeedLimitInfo? {
        when (prefs.speedLimitTest) {
            60 -> return SpeedLimitInfo(60, false)
            30 -> return SpeedLimitInfo(30, true)
            20 -> return SpeedLimitInfo(20, true)
            0 -> { /* 실제 내비: 아래에서 최근 알림 문구를 파싱 */ }
            else -> return null
        }
        val alert = pickFreshAlert(nowElapsed) ?: return null
        val text = "${alert.title} ${alert.body} ${alert.text}"
        if (text.isBlank()) return null
        val school = NaviTextParser.mentionsSchoolZone(text)
        val parsed = NaviTextParser.parseSpeedLimitKmh(text)
        if (parsed != null) return SpeedLimitInfo(parsed, school || parsed <= 30)
        if (school) return SpeedLimitInfo(30, true)
        return null
    }

    private fun updateSchoolZoneHud(nowElapsed: Long) {
        val info = resolveSpeedLimit(nowElapsed)
        if (!prefs.schoolZoneAlertEnabled || info == null || info.limitKmh > 30) {
            if (speedSign.visibility != View.GONE) {
                speedSign.visibility = View.GONE
                stopLimitBlink()
            }
            return
        }
        if (speedSign.visibility != View.VISIBLE) speedSign.visibility = View.VISIBLE
        val speed = if (simulationActive) demoSimSpeed else freshGpsSpeedKmh(nowElapsed)
        val over = speed != null && speed > info.limitKmh + 0.5f
        val key = "${info.limitKmh}|${info.schoolZone}|$over"
        if (key != lastLimitKey) {
            lastLimitKey = key
            ssNum.text = info.limitKmh.toString()
            ssTop.text = if (info.schoolZone) getString(R.string.school_zone_top) else getString(R.string.school_limit_top)
            ssBottom.text = if (over) getString(R.string.school_over) else getString(R.string.school_slow)
            ssDisc.setBackgroundResource(if (over) R.drawable.bg_school_disc_over else R.drawable.bg_school_disc)
            ssBottom.setBackgroundResource(if (over) R.drawable.bg_school_bottom_over else R.drawable.bg_school_bottom)
            ssBottom.setTextColor(if (over) Color.WHITE else Color.parseColor("#FFFFE14D"))
            startLimitBlink(over)
        }
    }

    private fun startLimitBlink(over: Boolean) {
        if (limitBlinkOver == over && limitBlinkAnimator?.isRunning == true) return
        limitBlinkOver = over
        limitBlinkAnimator?.cancel()
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (over) 260L else 550L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { a ->
                val v = a.animatedValue as Float
                speedSignWrap.alpha = 1f - (if (over) 0.55f else 0.58f) * v
                val s = if (over) 1.03f - 0.08f * v else 1f - 0.035f * v
                speedSignWrap.scaleX = s
                speedSignWrap.scaleY = s
            }
            start()
        }
        limitBlinkAnimator = anim
    }

    private fun stopLimitBlink() {
        limitBlinkAnimator?.cancel()
        limitBlinkAnimator = null
        limitBlinkOver = null
        lastLimitKey = ""
        if (::speedSignWrap.isInitialized) {
            speedSignWrap.alpha = 1f
            speedSignWrap.scaleX = 1f
            speedSignWrap.scaleY = 1f
        }
    }

    companion object {
        private const val TICK_INTERVAL_MS = 50L
        private const val HUD_REFRESH_INTERVAL_MS = 120L
        private const val ALERT_FRESH_MS = 15_000L
        private const val GPS_SPEED_FRESH_MS = 6_000L
        private const val LAST_KNOWN_MAX_AGE_NS = 120_000_000_000L
        private const val MANUAL_OVERRIDE_DURATION_MS = 120_000L
        private const val MIN_ROUTE_REQUEST_INTERVAL_MS = 20_000L
        private const val ROUTE_FAILURE_BACKOFF_MS = 60_000L
        private const val OFF_PATH_THRESHOLD_M = 80.0
        private const val LANE_INTERVAL_NORMAL_MS = 90L
        private const val LANE_INTERVAL_POWER_MS = 200L
        private const val SIGNAL_INTERVAL_NORMAL_MS = 120L
        private const val SIGNAL_INTERVAL_POWER_MS = 200L
        private const val SIGNAL_BADGE_SHOW_MS = 2800L
        private const val SIGNAL_TONE_VOLUME = 85
        private const val SIGNAL_TONE_DURATION_MS = 300
        private const val SIGNAL_TONE_RELEASE_DELAY_MS = 700L

        private val DIR_CYCLE = arrayOf(
            NavDirection.STRAIGHT, NavDirection.LEFT, NavDirection.STRAIGHT, NavDirection.RIGHT,
            NavDirection.STRAIGHT, NavDirection.UTURN, NavDirection.STRAIGHT, NavDirection.RIGHT,
            NavDirection.LEFT, NavDirection.STRAIGHT
        )
    }
}
