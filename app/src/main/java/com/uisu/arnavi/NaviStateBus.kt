package com.uisu.arnavi

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 내비 상태 전달 버스 (프로세스 전역 싱글턴).
 *
 * 생산자(지금: 로컬 NaviNotificationListenerService, 나중: 노트8 중계 수신부)가
 * [publishAlert] / [publishState] 로 상태를 넣으면,
 * 소비자(MainActivity)가 메인 스레드에서 콜백을 받는다.
 *
 * 향후 노트8 중계(Wi-Fi/Bluetooth)를 붙일 때도 같은 [NaviState] / [NaviAlert] 구조를
 * 그대로 publish 하면 되므로 UI·표시 로직은 바꿀 필요가 없다.
 */
object NaviStateBus {

    interface Listener {
        fun onNaviAlert(alert: NaviAlert) {}
        fun onNaviState(state: NaviState) {}
        fun onListenerConnectionChanged(connected: Boolean) {}
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile
    private var lastState: NaviState = NaviState()

    @Volatile
    private var lastAlert: NaviAlert? = null

    @Volatile
    private var notificationListenerConnected: Boolean = false

    val currentState: NaviState
        get() = lastState

    val currentAlert: NaviAlert?
        get() = lastAlert

    val isNotificationListenerConnected: Boolean
        get() = notificationListenerConnected

    fun register(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun unregister(listener: Listener) {
        listeners.remove(listener)
    }

    /** 로컬 알림 리스너(또는 향후 노트8 중계)가 파싱한 알림 한 건을 발행한다. */
    fun publishAlert(alert: NaviAlert) {
        lastAlert = alert
        val prev = lastState
        val state = NaviState(
            direction = alert.direction ?: prev.direction,
            distanceMeters = alert.distanceMeters ?: prev.distanceMeters,
            text = alert.text,
            source = alert.source,
            timestampMs = alert.timestampMs,
            origin = alert.origin
        )
        lastState = state
        mainHandler.post {
            for (l in listeners) {
                l.onNaviAlert(alert)
                l.onNaviState(state)
            }
        }
    }

    /** 정규화된 상태를 직접 발행한다 (예: 향후 노트8 중계 수신부). */
    fun publishState(state: NaviState) {
        lastState = state
        mainHandler.post {
            for (l in listeners) {
                l.onNaviState(state)
            }
        }
    }

    fun setNotificationListenerConnected(connected: Boolean) {
        if (notificationListenerConnected == connected) return
        notificationListenerConnected = connected
        mainHandler.post {
            for (l in listeners) {
                l.onListenerConnectionChanged(connected)
            }
        }
    }

    fun reset() {
        lastState = NaviState()
        lastAlert = null
        mainHandler.post {
            for (l in listeners) {
                l.onNaviState(lastState)
            }
        }
    }
}
