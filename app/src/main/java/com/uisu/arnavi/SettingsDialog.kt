package com.uisu.arnavi

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat

/**
 * 우측 슬라이드 패널 형태의 설정 화면 (화면 오른쪽에 붙는 Dialog).
 *
 * 포함 항목:
 *  - 내비 모드(자동/티맵/카카오/데모), 알림 접근 권한 상태 · 설정 열기, S25 울트라 + 안드로이드 오토 안내
 *  - 유도선 표시 / 차선 감지 / 데모 자동 방향 / 성능 절약 토글, 소실점 높이 · 유도선 폭 · 기울기 슬라이더
 *  - 정차 중 신호등 출발 알림(참고용) · 알림 소리 · 테스트 모드 토글
 *  - TMAP / Kakao API 키 입력(로컬 저장), 목적지 좌표 입력
 *
 * 표시 관련 설정은 슬라이더/토글 조작 즉시 [AppPrefs] 에 저장되고 [Listener.onDisplaySettingsChanged] 로 반영된다.
 * API 키 · 목적지는 "저장하고 경로 요청" 버튼을 눌렀을 때만 저장한다.
 */
class SettingsDialog(
    private val activity: AppCompatActivity,
    private val prefs: AppPrefs,
    private val listener: Listener
) {

    interface Listener {
        fun onDisplaySettingsChanged()
        fun onModeSelected(mode: NaviMode)
        fun onSignalSettingsChanged()
        fun onApiSettingsSaved()
        fun onRequestRuntimePermissions()
        fun onRequestNotificationAccess()
        fun onDialogClosed()
    }

    private var dialog: Dialog? = null

    private var notifStatusText: TextView? = null
    private var modeGroup: RadioGroup? = null
    private var switchShowGuide: SwitchCompat? = null
    private var switchLane: SwitchCompat? = null
    private var switchAutoDir: SwitchCompat? = null
    private var switchPowerSaver: SwitchCompat? = null
    private var switchSignalAlert: SwitchCompat? = null
    private var switchSignalSound: SwitchCompat? = null
    private var switchSignalTest: SwitchCompat? = null
    private var seekVp: SeekBar? = null
    private var seekWidth: SeekBar? = null
    private var seekTilt: SeekBar? = null
    private var tvVpVal: TextView? = null
    private var tvWidthVal: TextView? = null
    private var tvTiltVal: TextView? = null
    private var guideColorGroup: RadioGroup? = null
    private var switchAdaptiveLength: SwitchCompat? = null
    private var seekLength: SeekBar? = null
    private var tvLengthVal: TextView? = null
    private var switchSignal4: SwitchCompat? = null
    private var switchSchoolZone: SwitchCompat? = null
    private var limitGroup: RadioGroup? = null
    private var editTmapKey: EditText? = null
    private var editKakaoKey: EditText? = null
    private var editDestName: EditText? = null
    private var editDestLat: EditText? = null
    private var editDestLon: EditText? = null

    val isShowing: Boolean
        get() = dialog?.isShowing == true

    fun show() {
        val existing = dialog
        if (existing != null && existing.isShowing) {
            refreshNotificationAccessStatus()
            return
        }
        val d = Dialog(activity)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setContentView(R.layout.dialog_settings)
        d.setCanceledOnTouchOutside(true)
        dialog = d
        bindViews(d)
        populate()
        d.setOnDismissListener {
            clearViewRefs()
            dialog = null
            listener.onDialogClosed()
        }
        d.show()
        val window = d.window
        if (window != null) {
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.setGravity(Gravity.END)
            val dm = activity.resources.displayMetrics
            val widthPx = minOf((dm.widthPixels * 0.88f).toInt(), (430f * dm.density).toInt())
            window.setLayout(widthPx, WindowManager.LayoutParams.MATCH_PARENT)
            val lp = window.attributes
            lp.dimAmount = 0.45f
            window.attributes = lp
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        refreshNotificationAccessStatus()
    }

    fun dismiss() {
        dialog?.dismiss()
    }

    /** 메인 화면에서 모드를 바꿨을 때 설정 패널의 라디오 버튼도 맞춘다. */
    fun syncModeSelection(mode: NaviMode) {
        val g = modeGroup ?: return
        val id = radioIdForMode(mode)
        if (g.checkedRadioButtonId != id) g.check(id)
    }

    /** 알림 접근 권한 설정 화면에서 돌아왔을 때 상태 문구 갱신. */
    fun refreshNotificationAccessStatus() {
        if (dialog?.isShowing != true) return
        val tv = notifStatusText ?: return
        val enabled = NaviNotificationListener.isPermissionGranted(activity)
        if (enabled) {
            tv.setText(R.string.notif_access_on)
            tv.setTextColor(ContextCompat.getColor(activity, R.color.green))
        } else {
            tv.setText(R.string.notif_access_off)
            tv.setTextColor(ContextCompat.getColor(activity, R.color.amber))
        }
    }

    // ------------------------------------------------------------------ 바인딩

    private fun bindViews(d: Dialog) {
        notifStatusText = d.findViewById(R.id.notifAccessStatus)
        modeGroup = d.findViewById(R.id.modeRadioGroup)
        switchShowGuide = d.findViewById(R.id.switchShowGuide)
        switchLane = d.findViewById(R.id.switchLane)
        switchAutoDir = d.findViewById(R.id.switchAutoDir)
        switchPowerSaver = d.findViewById(R.id.switchPowerSaver)
        switchSignalAlert = d.findViewById(R.id.switchSignalAlert)
        switchSignalSound = d.findViewById(R.id.switchSignalSound)
        switchSignalTest = d.findViewById(R.id.switchSignalTest)
        seekVp = d.findViewById(R.id.seekVpHeight)
        seekWidth = d.findViewById(R.id.seekWidth)
        seekTilt = d.findViewById(R.id.seekTilt)
        tvVpVal = d.findViewById(R.id.tvVpHeightVal)
        tvWidthVal = d.findViewById(R.id.tvWidthVal)
        tvTiltVal = d.findViewById(R.id.tvTiltVal)
        guideColorGroup = d.findViewById(R.id.guideColorRadioGroup)
        switchAdaptiveLength = d.findViewById(R.id.switchAdaptiveLength)
        seekLength = d.findViewById(R.id.seekGuideLength)
        tvLengthVal = d.findViewById(R.id.tvGuideLengthVal)
        switchSignal4 = d.findViewById(R.id.switchSignal4)
        switchSchoolZone = d.findViewById(R.id.switchSchoolZone)
        limitGroup = d.findViewById(R.id.limitRadioGroup)
        editTmapKey = d.findViewById(R.id.editTmapKey)
        editKakaoKey = d.findViewById(R.id.editKakaoKey)
        editDestName = d.findViewById(R.id.editDestName)
        editDestLat = d.findViewById(R.id.editDestLat)
        editDestLon = d.findViewById(R.id.editDestLon)

        d.findViewById<TextView>(R.id.btnSettingsClose).setOnClickListener { dialog?.dismiss() }
        d.findViewById<AppCompatButton>(R.id.btnOpenNotifAccess).setOnClickListener {
            listener.onRequestNotificationAccess()
        }
        d.findViewById<AppCompatButton>(R.id.btnRequestPerms).setOnClickListener {
            listener.onRequestRuntimePermissions()
        }
        d.findViewById<AppCompatButton>(R.id.btnResetDisplay).setOnClickListener {
            prefs.resetDisplayDefaults()
            syncDisplayControls()
            listener.onDisplaySettingsChanged()
        }
        d.findViewById<AppCompatButton>(R.id.btnSaveApi).setOnClickListener {
            saveApiFields()
            listener.onApiSettingsSaved()
            Toast.makeText(activity, R.string.api_saved_toast, Toast.LENGTH_SHORT).show()
        }
    }

    private fun clearViewRefs() {
        notifStatusText = null
        modeGroup = null
        switchShowGuide = null
        switchLane = null
        switchAutoDir = null
        switchPowerSaver = null
        switchSignalAlert = null
        switchSignalSound = null
        switchSignalTest = null
        seekVp = null
        seekWidth = null
        seekTilt = null
        tvVpVal = null
        tvWidthVal = null
        tvTiltVal = null
        guideColorGroup = null
        switchAdaptiveLength = null
        seekLength = null
        tvLengthVal = null
        switchSignal4 = null
        switchSchoolZone = null
        limitGroup = null
        editTmapKey = null
        editKakaoKey = null
        editDestName = null
        editDestLat = null
        editDestLon = null
    }

    private fun populate() {
        // 내비 모드
        modeGroup?.check(radioIdForMode(prefs.mode))
        modeGroup?.setOnCheckedChangeListener { _, checkedId ->
            val m = modeForRadioId(checkedId) ?: return@setOnCheckedChangeListener
            if (m != prefs.mode) {
                prefs.mode = m
                listener.onModeSelected(m)
            }
        }

        // 표시 토글
        switchShowGuide?.isChecked = prefs.showGuide
        switchShowGuide?.setOnCheckedChangeListener { _, checked ->
            prefs.showGuide = checked
            listener.onDisplaySettingsChanged()
        }
        switchLane?.isChecked = prefs.laneDetect
        switchLane?.setOnCheckedChangeListener { _, checked ->
            prefs.laneDetect = checked
            listener.onDisplaySettingsChanged()
        }
        switchAutoDir?.isChecked = prefs.autoDirDemo
        switchAutoDir?.setOnCheckedChangeListener { _, checked ->
            prefs.autoDirDemo = checked
            listener.onDisplaySettingsChanged()
        }
        switchPowerSaver?.isChecked = prefs.powerSaver
        switchPowerSaver?.setOnCheckedChangeListener { _, checked ->
            prefs.powerSaver = checked
            listener.onDisplaySettingsChanged()
        }

        // 슬라이더 3종
        seekVp?.max = AppPrefs.MAX_VP_HEIGHT - AppPrefs.MIN_VP_HEIGHT
        seekVp?.progress = prefs.vpHeight - AppPrefs.MIN_VP_HEIGHT
        tvVpVal?.text = "${prefs.vpHeight}%"
        seekVp?.setOnSeekBarChangeListener(simpleSeek { progress ->
            val v = progress + AppPrefs.MIN_VP_HEIGHT
            tvVpVal?.text = "$v%"
            prefs.vpHeight = v
            listener.onDisplaySettingsChanged()
        })

        // v2 유도선 색상 모드
        guideColorGroup?.check(radioIdForGuideMode(prefs.guideColorMode))
        guideColorGroup?.setOnCheckedChangeListener { _, checkedId ->
            val m = guideModeForRadioId(checkedId) ?: return@setOnCheckedChangeListener
            if (m != prefs.guideColorMode) {
                prefs.guideColorMode = m
                listener.onDisplaySettingsChanged()
            }
        }

        // v2 커브 자동 길이 · 길이 배율
        switchAdaptiveLength?.isChecked = prefs.adaptiveLength
        switchAdaptiveLength?.setOnCheckedChangeListener { _, checked ->
            prefs.adaptiveLength = checked
            listener.onDisplaySettingsChanged()
        }
        seekLength?.max = AppPrefs.MAX_GUIDE_LENGTH_FACTOR - AppPrefs.MIN_GUIDE_LENGTH_FACTOR
        seekLength?.progress = prefs.guideLengthFactor - AppPrefs.MIN_GUIDE_LENGTH_FACTOR
        tvLengthVal?.text = "${prefs.guideLengthFactor}%"
        seekLength?.setOnSeekBarChangeListener(simpleSeek { progress ->
            val v = progress + AppPrefs.MIN_GUIDE_LENGTH_FACTOR
            tvLengthVal?.text = "$v%"
            prefs.guideLengthFactor = v
            listener.onDisplaySettingsChanged()
        })

        seekWidth?.max = AppPrefs.MAX_WIDTH - AppPrefs.MIN_WIDTH
        seekWidth?.progress = prefs.guideWidth - AppPrefs.MIN_WIDTH
        tvWidthVal?.text = "${prefs.guideWidth}%"
        seekWidth?.setOnSeekBarChangeListener(simpleSeek { progress ->
            val v = progress + AppPrefs.MIN_WIDTH
            tvWidthVal?.text = "$v%"
            prefs.guideWidth = v
            listener.onDisplaySettingsChanged()
        })

        seekTilt?.max = AppPrefs.MAX_TILT - AppPrefs.MIN_TILT
        seekTilt?.progress = prefs.guideTilt - AppPrefs.MIN_TILT
        tvTiltVal?.text = formatTilt(prefs.guideTilt)
        seekTilt?.setOnSeekBarChangeListener(simpleSeek { progress ->
            val v = progress + AppPrefs.MIN_TILT
            tvTiltVal?.text = formatTilt(v)
            prefs.guideTilt = v
            listener.onDisplaySettingsChanged()
        })

        // 신호등 출발 알림
        switchSignalAlert?.isChecked = prefs.signalAlertEnabled
        switchSignalAlert?.setOnCheckedChangeListener { _, checked ->
            prefs.signalAlertEnabled = checked
            listener.onSignalSettingsChanged()
        }
        switchSignalSound?.isChecked = prefs.signalAlertSound
        switchSignalSound?.setOnCheckedChangeListener { _, checked ->
            prefs.signalAlertSound = checked
            listener.onSignalSettingsChanged()
        }
        switchSignalTest?.isChecked = prefs.signalTestMode
        switchSignalTest?.setOnCheckedChangeListener { _, checked ->
            prefs.signalTestMode = checked
            listener.onSignalSettingsChanged()
        }

        // v2 4등식 신호등 HUD · 어린이 보호구역 표지판 · 제한속도 시뮬
        switchSignal4?.isChecked = prefs.signal4Enabled
        switchSignal4?.setOnCheckedChangeListener { _, checked ->
            prefs.signal4Enabled = checked
            listener.onSignalSettingsChanged()
        }
        switchSchoolZone?.isChecked = prefs.schoolZoneAlertEnabled
        switchSchoolZone?.setOnCheckedChangeListener { _, checked ->
            prefs.schoolZoneAlertEnabled = checked
            listener.onSignalSettingsChanged()
        }
        limitGroup?.check(radioIdForLimit(prefs.speedLimitTest))
        limitGroup?.setOnCheckedChangeListener { _, checkedId ->
            val v = limitForRadioId(checkedId) ?: return@setOnCheckedChangeListener
            if (v != prefs.speedLimitTest) {
                prefs.speedLimitTest = v
                listener.onSignalSettingsChanged()
            }
        }

        // 경로 API · 목적지
        editTmapKey?.setText(prefs.tmapKey)
        editKakaoKey?.setText(prefs.kakaoKey)
        editDestName?.setText(prefs.destName)
        editDestLat?.setText(prefs.destLat)
        editDestLon?.setText(prefs.destLon)
    }

    private fun syncDisplayControls() {
        switchShowGuide?.isChecked = prefs.showGuide
        switchLane?.isChecked = prefs.laneDetect
        switchAutoDir?.isChecked = prefs.autoDirDemo
        switchPowerSaver?.isChecked = prefs.powerSaver

        seekVp?.progress = prefs.vpHeight - AppPrefs.MIN_VP_HEIGHT
        tvVpVal?.text = "${prefs.vpHeight}%"
        seekWidth?.progress = prefs.guideWidth - AppPrefs.MIN_WIDTH
        tvWidthVal?.text = "${prefs.guideWidth}%"
        seekTilt?.progress = prefs.guideTilt - AppPrefs.MIN_TILT
        tvTiltVal?.text = formatTilt(prefs.guideTilt)

        guideColorGroup?.check(radioIdForGuideMode(prefs.guideColorMode))
        switchAdaptiveLength?.isChecked = prefs.adaptiveLength
        seekLength?.progress = prefs.guideLengthFactor - AppPrefs.MIN_GUIDE_LENGTH_FACTOR
        tvLengthVal?.text = "${prefs.guideLengthFactor}%"
    }

    private fun saveApiFields() {
        prefs.tmapKey = editTmapKey?.text?.toString().orEmpty()
        prefs.kakaoKey = editKakaoKey?.text?.toString().orEmpty()
        prefs.destName = editDestName?.text?.toString().orEmpty()
        prefs.destLat = editDestLat?.text?.toString().orEmpty()
        prefs.destLon = editDestLon?.text?.toString().orEmpty()
    }

    private fun simpleSeek(onChanged: (Int) -> Unit): SeekBar.OnSeekBarChangeListener =
        object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onChanged(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }

    private fun formatTilt(v: Int): String = if (v > 0) "+$v°" else "$v°"

    private fun radioIdForMode(mode: NaviMode): Int = when (mode) {
        NaviMode.AUTO -> R.id.radioAuto
        NaviMode.TMAP -> R.id.radioTmap
        NaviMode.KAKAO -> R.id.radioKakao
        NaviMode.DEMO -> R.id.radioDemo
    }

    private fun modeForRadioId(id: Int): NaviMode? = when (id) {
        R.id.radioAuto -> NaviMode.AUTO
        R.id.radioTmap -> NaviMode.TMAP
        R.id.radioKakao -> NaviMode.KAKAO
        R.id.radioDemo -> NaviMode.DEMO
        else -> null
    }

    private fun radioIdForGuideMode(mode: GuideColorMode): Int = when (mode) {
        GuideColorMode.SKY -> R.id.radioGuideSky
        GuideColorMode.NEON_BLUE -> R.id.radioGuideNeon
        GuideColorMode.PINK -> R.id.radioGuidePink
        GuideColorMode.GREEN -> R.id.radioGuideGreen
    }

    private fun guideModeForRadioId(id: Int): GuideColorMode? = when (id) {
        R.id.radioGuideSky -> GuideColorMode.SKY
        R.id.radioGuideNeon -> GuideColorMode.NEON_BLUE
        R.id.radioGuidePink -> GuideColorMode.PINK
        R.id.radioGuideGreen -> GuideColorMode.GREEN
        else -> null
    }

    private fun radioIdForLimit(limit: Int): Int = when (limit) {
        60 -> R.id.radioLimit60
        30 -> R.id.radioLimit30
        20 -> R.id.radioLimit20
        else -> R.id.radioLimitReal
    }

    private fun limitForRadioId(id: Int): Int? = when (id) {
        R.id.radioLimitReal -> 0
        R.id.radioLimit60 -> 60
        R.id.radioLimit30 -> 30
        R.id.radioLimit20 -> 20
        else -> null
    }
}
