# ProGuard rules for AR 내비.
# Release 빌드는 현재 난독화를 사용하지 않지만(minifyEnabled = false),
# 이후 켤 때를 대비해 기본 규칙만 둡니다.

# org.json (Android 플랫폼 내장) 은 난독화 대상이 아닙니다.
# NotificationListenerService 는 매니페스트에 등록된 이름으로 시스템이 바인딩합니다.
-keep class com.uisu.arnavi.NaviNotificationListener { *; }
