package com.uisu.arnavi

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * 실행 중인 내비 앱(티맵 / 카카오내비 / 보조: 네이버지도)의 알림을 읽어
 * [NaviStateBus] 로 실시간 전달하는 NotificationListenerService.
 *
 * 알림 제목·본문에서 정규식([NaviTextParser])으로 방향 키워드와 남은 거리를 파싱한다.
 * - 티맵 패키지:   com.skt.tmap.ku
 * - 카카오내비:    com.locnall.KimGiSa
 * - 네이버지도:    com.nhn.android.nmap (보조)
 *
 * 알림 접근 권한(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)이 켜져 있어야 시스템이 바인딩한다.
 */
class NaviNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        NaviStateBus.setNotificationListenerConnected(true)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        NaviStateBus.setNotificationListenerConnected(false)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val source = NaviSource.fromPackageName(sbn.packageName) ?: return
        if (source.packageName == null) return

        val notification = sbn.notification ?: return
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val summaryText = extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString().orEmpty()
        val infoText = extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.joinToString(" ") { it?.toString().orEmpty() }
            .orEmpty()

        val parts = listOf(title, text, bigText, lines, summaryText, infoText, subText)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (parts.isEmpty()) return
        val combined = parts.joinToString(" · ")

        val direction = NaviTextParser.parseDirection(combined)
        val distance = NaviTextParser.parseDistanceMeters(combined)
        // 방향도 거리도 없는 일반 알림("티맵이 실행 중입니다" 등)은 무시
        if (direction == null && distance == null) return

        val now = SystemClock.elapsedRealtime()

        // 같은 내용이 1초 안에 다시 올라오는 중복 알림 억제
        val key = sbn.packageName + "|" + combined
        if (key == lastPostedKey && now - lastPostedAtMs < DUPLICATE_WINDOW_MS) return
        lastPostedKey = key
        lastPostedAtMs = now

        val displayText = text.ifEmpty { bigText.ifEmpty { lines } }.trim()
        val alert = NaviAlert(
            source = source,
            packageName = sbn.packageName,
            title = title,
            body = combined,
            direction = direction,
            distanceMeters = distance,
            text = displayText.ifEmpty { combined },
            timestampMs = now,
            origin = NaviState.ORIGIN_LOCAL
        )
        NaviStateBus.setNotificationListenerConnected(true)
        NaviStateBus.publishAlert(alert)
    }

    private var lastPostedKey: String = ""
    private var lastPostedAtMs: Long = 0L

    companion object {
        private const val DUPLICATE_WINDOW_MS = 1000L

        /** 알림 접근 권한(알림 리스너)이 켜져 있는지 확인. */
        fun isPermissionGranted(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val component = ComponentName(context, NaviNotificationListener::class.java)
            val flat = component.flattenToString()
            val short = component.flattenToShortString()
            return enabled.split(':').any { it.equals(flat, ignoreCase = true) || it.equals(short, ignoreCase = true) }
        }

        /** 시스템의 "알림 접근 권한" 설정 화면을 연다. 실패하면 일반 설정으로 폴백. */
        fun openPermissionSettings(context: Context) {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (e: Exception) {
                try {
                    val fallback = Intent(Settings.ACTION_SETTINGS)
                    fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(fallback)
                } catch (_: Exception) {
                    // 설정 화면을 열 수 없으면 조용히 넘어간다
                }
            }
        }
    }
}
