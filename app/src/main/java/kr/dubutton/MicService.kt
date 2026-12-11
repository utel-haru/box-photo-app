package kr.dubutton

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlin.math.abs

/**
 * 떠 있는 "듀" 버튼.
 * - 듀엣 통화가 없을 때 누르면: 듀엣 앱 열기(접근성이 켜져 있으면 통화 시작 버튼도 눌러 봄)
 * - 통화 중일 때 누르면: 마이크 켜기/끄기
 * - 끌어서 아래 가운데 X에 놓으면: 마이크 되돌리고, 듀엣 통화 종료를 누르고, 이 앱도 꺼짐
 */
class MicService : Service() {

    companion object {
        const val ACTION_START = "kr.dubutton.START"
        const val ACTION_TAP = "kr.dubutton.TAP"
        const val ACTION_CLOSE = "kr.dubutton.CLOSE"      // 버튼만 닫기(듀엣은 그대로)
        const val ACTION_QUIT = "kr.dubutton.QUIT"        // 듀엣 종료 + 앱 끄기
        private const val CH = "du"
        private const val NID = 11
        private const val TICK_MS = 1500L
        @Volatile var running = false
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var am: AudioManager
    private var wm: WindowManager? = null
    private var bubble: DuView? = null
    private var trash: FrameLayout? = null
    private var trashBg: GradientDrawable? = null

    /** 이 앱이 마이크를 끈 상태인지(앱이 꺼질 때·통화가 끝날 때 되돌리려고 기억) */
    private var wantMute = false
    private var lastActive = false
    private var lastState = -1

    private val tick = object : Runnable {
        override fun run() { refresh(); main.postDelayed(this, TICK_MS) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        am = getSystemService(AudioManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TAP -> { startUp(); tap() }
            ACTION_CLOSE -> { quit(endCall = false); return START_NOT_STICKY }
            ACTION_QUIT -> { quit(endCall = true); return START_NOT_STICKY }
            else -> startUp()
        }
        return START_STICKY
    }

    private fun startUp() {
        if (running) return
        makeChannel()
        ServiceCompat.startForeground(
            this, NID, buildNotification("준비됨"),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        )
        running = true
        showBubble()
        main.post(tick)
    }

    /** 최근 앱 화면에서 "모두 닫기"나 밀어서 닫으면 버튼도 같이 끔(듀엣 통화는 건드리지 않음) */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (running) quit(endCall = false)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        main.removeCallbacks(tick)
        restoreMic()
        hideTrash(); removeBubble()
        running = false
        super.onDestroy()
    }

    // ---------- 상태 ----------
    private fun callActive(): Boolean {
        if (DuetNoti.active(this) == true) return true
        if (am.mode == AudioManager.MODE_IN_COMMUNICATION) return true
        return runCatching { am.activeRecordingConfigurations.isNotEmpty() }.getOrDefault(false)
    }

    private fun isMuted(): Boolean =
        if (Prefs.muteMode(this) == 0) am.isMicrophoneMute else wantMute

    private fun refresh() {
        val active = callActive()
        if (Prefs.muteMode(this) == 0 && wantMute) {
            if (active && !am.isMicrophoneMute) am.isMicrophoneMute = true   // 다른 곳에서 풀리면 다시 끔
            if (lastActive && !active) restoreMic()                           // 통화 끝나면 마이크 되돌림
        }
        if (Prefs.muteMode(this) == 1 && lastActive && !active) wantMute = false
        lastActive = active
        val s = if (!active) DuView.NO_CALL else if (isMuted()) DuView.MUTED else DuView.ON
        bubble?.state = s
        if (s != lastState) {
            lastState = s
            val text = when (s) {
                DuView.NO_CALL -> "듀엣 통화 없음 (누르면 듀엣 열기)"
                DuView.ON -> "마이크 켜짐"
                else -> "마이크 꺼짐"
            }
            getSystemService(NotificationManager::class.java).notify(NID, buildNotification(text))
        }
    }

    private fun restoreMic() {
        if (wantMute && Prefs.muteMode(this) == 0) runCatching { am.isMicrophoneMute = false }
        wantMute = false
    }

    // ---------- 누르기 ----------
    private fun tap() {
        vibrate(25)
        if (!callActive()) { openDuet(); return }
        if (Prefs.muteMode(this) == 0) {
            val target = !am.isMicrophoneMute
            am.isMicrophoneMute = target
            wantMute = target
            main.postDelayed({
                if (am.isMicrophoneMute != target)
                    toast("폰이 마이크 끄기를 막았어요. 설정에서 '듀엣 알림 버튼' 방식을 써 보세요")
            }, 300)
        } else {
            val ok = DuetNoti.fire(this, Prefs.split(Prefs.muteWords(this)))
            if (ok) wantMute = !wantMute else toast("듀엣 알림에서 음소거 버튼을 못 찾았어요")
        }
        refresh()
    }

    private fun openDuet() {
        val pkg = Prefs.pkg(this)
        if (pkg.isEmpty()) {
            toast("설정에서 듀엣 앱을 먼저 골라 주세요")
            startActivity(settingsIntent())
            return
        }
        val i = packageManager.getLaunchIntentForPackage(pkg)
        if (i == null) { toast("듀엣 앱을 열 수 없어요. 설정에서 다시 골라 주세요"); return }
        runCatching { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { toast("듀엣 앱을 열지 못했어요"); return }
        // 접근성이 켜져 있으면 통화 시작 버튼도 눌러 봄(글자가 맞을 때만)
        DuetAccess.inst?.schedule(pkg, Prefs.split(Prefs.startWords(this)), 8000)
    }

    private fun endDuetCall() {
        val pkg = Prefs.pkg(this)
        if (pkg.isEmpty() || !callActive()) return
        val words = Prefs.split(Prefs.endWords(this))
        if (DuetNoti.fire(this, words)) { toast("듀엣 통화 종료를 눌렀어요"); return }
        val a = DuetAccess.inst
        if (a != null) {
            if (a.clickNow(pkg, words)) { toast("듀엣 통화 종료를 눌렀어요"); return }
            val i = packageManager.getLaunchIntentForPackage(pkg)
            if (i != null) runCatching { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            a.schedule(pkg, words, 6000)
            toast("듀엣을 열어 종료 버튼을 찾는 중이에요")
            return
        }
        toast("듀엣 통화를 끝내지 못했어요. 듀엣에서 직접 끊어 주세요")
    }

    private fun quit(endCall: Boolean) {
        main.removeCallbacks(tick)
        hideTrash()
        restoreMic()                 // 마이크를 먼저 되돌림(폰 전체에 꺼진 채로 남지 않게)
        if (endCall) endDuetCall()
        removeBubble()
        running = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun settingsIntent() = Intent(this, MainActivity::class.java)
        .putExtra(MainActivity.EXTRA_SETTINGS, true)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    // ---------- 알림 ----------
    private fun makeChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null) {
            val ch = NotificationChannel(CH, "듀 버튼", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
    }

    private fun pi(action: String, code: Int): PendingIntent =
        PendingIntent.getService(
            this, code, Intent(this, MicService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 5, settingsIntent(), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("듀 버튼")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "마이크 켜기/끄기", pi(ACTION_TAP, 1))
            .addAction(0, "버튼 닫기", pi(ACTION_CLOSE, 2))
            .build()
    }

    // ---------- 떠 있는 버튼 ----------
    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        if (bubble != null || !Settings.canDrawOverlays(this)) return
        val wm = getSystemService(WindowManager::class.java).also { this.wm = it }
        val size = dp(60)
        val view = DuView(this).apply { elevation = dp(6).toFloat() }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // 포커스를 안 가져가서 듀엣 통화·다른 앱 입력이 그대로 유지됨
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 처음 뜰 때 화면 왼쪽 가장자리, 세로 가운데
            x = dp(4)
            y = (resources.displayMetrics.heightPixels - size) / 2
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        var longDone = false
        val longPress = Runnable {
            longDone = true; vibrate(40)
            runCatching { startActivity(settingsIntent()) }
        }
        view.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false
                    longDone = false; main.postDelayed(longPress, 700); true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!moved && (abs(dx) > dp(8) || abs(dy) > dp(8))) {
                        moved = true; main.removeCallbacks(longPress); showTrash()
                    }
                    if (moved) {
                        lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt()
                        runCatching { wm.updateViewLayout(view, lp) }
                        markTrash(overTrash(e.rawX, e.rawY))
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    if (longDone) { }
                    else if (!moved) tap()
                    else if (overTrash(e.rawX, e.rawY)) { vibrate(40); quit(endCall = true) }
                    else hideTrash()
                    true
                }
                MotionEvent.ACTION_CANCEL -> { main.removeCallbacks(longPress); hideTrash(); true }
                else -> false
            }
        }
        wm.addView(view, lp)
        bubble = view
    }

    private fun removeBubble() {
        bubble?.let { runCatching { wm?.removeView(it) } }
        bubble = null
    }

    // ---------- 끄기 X ----------
    private fun showTrash() {
        if (trash != null) return
        val wm = this.wm ?: return
        val size = dp(72)
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL; setColor(Color.parseColor("#B3222222"))
            setStroke(dp(2), Color.WHITE)
        }
        trashBg = bg
        val x = TextView(this).apply {
            text = "✕"; textSize = 30f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        }
        val v = FrameLayout(this).apply {
            background = bg
            addView(x, FrameLayout.LayoutParams(size, size))
        }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(48)
        }
        runCatching { wm.addView(v, lp); trash = v }
    }

    private fun hideTrash() {
        trash?.let { runCatching { wm?.removeView(it) } }
        trash = null; trashBg = null
    }

    /** 손가락이 X 근처에 있는지 */
    private fun overTrash(rx: Float, ry: Float): Boolean {
        val t = trash ?: return false
        if (t.width == 0) return false
        val loc = IntArray(2); t.getLocationOnScreen(loc)
        val cx = loc[0] + t.width / 2f; val cy = loc[1] + t.height / 2f
        val r = t.width * 0.9f
        return (rx - cx) * (rx - cx) + (ry - cy) * (ry - cy) <= r * r
    }

    private fun markTrash(on: Boolean) {
        trashBg?.setColor(if (on) DuView.RED else Color.parseColor("#B3222222"))
        trash?.scaleX = if (on) 1.2f else 1f; trash?.scaleY = if (on) 1.2f else 1f
    }

    // ---------- 기타 ----------
    private fun toast(s: String) = main.post { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }

    private fun vibrate(ms: Long) {
        runCatching {
            getSystemService(Vibrator::class.java)
                ?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
