package kr.dubutton

import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * 알림 읽기. 듀엣이 통화 중일 때 띄우는 알림이 있는지 보고,
 * 그 알림에 "통화 종료"·"음소거" 같은 버튼이 있으면 대신 눌러 줌.
 * 사용자가 설정 > 알림 접근 허용에서 직접 켜야 동작함.
 */
class DuetNoti : NotificationListenerService() {

    companion object {
        @Volatile var inst: DuetNoti? = null

        private fun list(): Array<StatusBarNotification> =
            runCatching { inst?.activeNotifications }.getOrNull() ?: emptyArray()

        /** 듀엣 통화 알림이 떠 있는지. 알림 읽기가 꺼져 있으면 null */
        fun active(c: Context): Boolean? {
            val pkg = Prefs.pkg(c)
            if (inst == null || pkg.isEmpty()) return null
            return list().any {
                it.packageName == pkg && (it.isOngoing ||
                    (it.notification.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0)
            }
        }

        /** 듀엣 알림의 버튼 중 글자가 맞는 것을 누름. 글자 목록 앞쪽이 우선 */
        fun fire(c: Context, words: List<String>): Boolean {
            val pkg = Prefs.pkg(c)
            if (inst == null || pkg.isEmpty()) return false
            val mine = list().filter { it.packageName == pkg }
            for (w in words) for (sbn in mine) {
                val actions = sbn.notification.actions ?: continue
                for (a in actions) {
                    val t = a.title?.toString() ?: continue
                    if (t.contains(w, ignoreCase = true)) {
                        return runCatching { send(c, a.actionIntent); true }.getOrDefault(false)
                    }
                }
            }
            return false
        }

        private fun send(c: Context, pi: PendingIntent) {
            if (Build.VERSION.SDK_INT >= 34) {
                val o = ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                pi.send(c, 0, null, null, null, null, o.toBundle())
            } else pi.send()
        }

        /** 설정 화면용: 듀엣 알림에 있는 버튼 글자들 */
        fun actionTitles(c: Context): List<String> {
            val pkg = Prefs.pkg(c)
            return list().filter { it.packageName == pkg }
                .flatMap { s -> (s.notification.actions ?: emptyArray()).mapNotNull { it.title?.toString() } }
                .distinct()
        }

        /** 앱 고르기 화면용: 지금 계속 떠 있는 알림을 가진 앱들 */
        fun ongoingPackages(): Set<String> =
            list().filter { it.isOngoing }.map { it.packageName }.toSet()
    }

    override fun onListenerConnected() { inst = this }
    override fun onListenerDisconnected() { if (inst === this) inst = null }
    override fun onDestroy() { if (inst === this) inst = null; super.onDestroy() }
}
