package kr.dubutton

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat

class MainActivity : Activity() {

    companion object {
        /** 이 값이 있으면 준비가 다 돼 있어도 설정 화면을 보여 줌(버튼 길게 누르기·알림에서) */
        const val EXTRA_SETTINGS = "settings"
    }

    private lateinit var state: TextView
    private lateinit var pkgBtn: Button
    private lateinit var startBtn: Button
    private lateinit var seen: TextView
    private lateinit var startBox: EditText
    private lateinit var endBox: EditText
    private lateinit var muteBox: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 준비가 다 돼 있으면 화면 없이 떠 있는 버튼만 켜고 뒤로 보냄.
        // 끝내지(finish) 않고 뒤로만 보내서 최근 앱 목록에 남게 함 → "모두 닫기" 하면 버튼도 같이 꺼짐
        if (quickStart(intent)) { quick = true; return }
        window.setBackgroundDrawable(ColorDrawable(Color.WHITE))
        val pad = dp(18)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun text(s: String, size: Float = 15f) = TextView(this).apply {
            this.text = s; textSize = size; setPadding(0, dp(6), 0, dp(6))
        }
        fun button(s: String, onClick: () -> Unit) = Button(this).apply {
            text = s; textSize = 16f; isAllCaps = false; setOnClickListener { onClick() }
        }
        fun box(v: String) = EditText(this).apply { setText(v); textSize = 14f }

        col.addView(text("듀 버튼", 24f))
        col.addView(text(
            "화면에 \"듀\" 버튼이 떠 있어요.\n" +
                "• 듀엣 통화가 없을 때 누르면 듀엣 앱을 열어요.\n" +
                "• 통화 중에 누르면 마이크를 켜고 꺼요(주황=켜짐, 회색+빨간 사선=꺼짐).\n" +
                "• 끌어서 아래 가운데 X에 놓으면 마이크를 되돌리고 듀엣 통화를 끊고 이 앱도 꺼져요.\n" +
                "• 준비가 다 되면 다음부터는 앱 아이콘을 눌러도 이 화면 없이 버튼만 바로 떠요. 이 화면은 버튼을 길게 누르거나 알림을 누르면 다시 열려요.", 14f
        ))

        state = text("", 14f)
        col.addView(state)

        col.addView(text("필수", 17f))
        col.addView(button("1. 다른 앱 위에 표시 켜기") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })
        if (Build.VERSION.SDK_INT >= 33) col.addView(button("2. 알림 권한 켜기") {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        })
        pkgBtn = button("3. 듀엣 앱 고르기") { pickApp() }
        col.addView(pkgBtn)

        col.addView(text("있으면 좋음 (통화 확인·통화 끊기·통화 시작 버튼 누르기)", 17f))
        col.addView(button("4. 알림 접근 허용 켜기 (듀엣 알림 읽기)") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        col.addView(button("5. 접근성 켜기 (듀엣 버튼 누르기)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        col.addView(text("4·5번이 회색으로 막혀 있으면: 아래 버튼 → 오른쪽 위 ⋮ → '제한된 설정 허용'을 누른 뒤 다시 켜 주세요.", 13f))
        col.addView(button("앱 정보 열기 (제한된 설정 허용)") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })

        col.addView(text("마이크 끄는 방법", 17f))
        val group = RadioGroup(this)
        val r0 = RadioButton(this).apply { id = 100; text = "폰 마이크 전체 끄기 (기본)" }
        val r1 = RadioButton(this).apply { id = 101; text = "듀엣 알림의 음소거 버튼 누르기" }
        group.addView(r0); group.addView(r1)
        group.check(if (Prefs.muteMode(this) == 0) 100 else 101)
        group.setOnCheckedChangeListener { _, id -> Prefs.setMuteMode(this, if (id == 100) 0 else 1) }
        col.addView(group)
        col.addView(button("마이크 끄기 시험 (지금 상태 바꿔 보기)") { testMute() })

        col.addView(text("듀엣 버튼 글자 (쉼표로 구분, 앞쪽부터 찾음)", 17f))
        col.addView(text("통화 시작", 13f)); startBox = box(Prefs.startWords(this)); col.addView(startBox)
        col.addView(text("통화 종료", 13f)); endBox = box(Prefs.endWords(this)); col.addView(endBox)
        col.addView(text("음소거 (알림 버튼 방식일 때)", 13f)); muteBox = box(Prefs.muteWords(this)); col.addView(muteBox)
        col.addView(button("글자 저장") {
            Prefs.setWords(this, startBox.text.toString(), endBox.text.toString(), muteBox.text.toString())
            Toast.makeText(this, "저장했어요", Toast.LENGTH_SHORT).show()
        })
        seen = text("", 13f)
        col.addView(seen)

        startBtn = button("시작 (버튼 띄우기)") { toggle() }
        col.addView(startBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        col.addView(text("글꼴: 송명(Song Myung, SIL 오픈 폰트 라이선스)", 11f))

        setContentView(ScrollView(this).apply { addView(col) })
    }

    private var quick = false

    private fun quickStart(i: Intent?): Boolean {
        if (i?.getBooleanExtra(EXTRA_SETTINGS, false) == true) return false
        if (!overlayOk() || Prefs.pkg(this).isEmpty()) return false
        if (!MicService.running)
            startForegroundService(Intent(this, MicService::class.java).setAction(MicService.ACTION_START))
        moveTaskToBack(true)
        overridePendingTransition(0, 0)
        return true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (quickStart(intent)) return
        // 버튼만 띄운 상태에서 설정 화면을 열라는 요청이면 화면을 새로 그림
        if (quick) { quick = false; recreate() }
    }

    // 뒤로 가기로 끝내지 않고 뒤로만 보냄(최근 앱 목록에 남게)
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { moveTaskToBack(true) }

    // 버튼만 띄운 상태(화면 없음)에서 최근 앱 목록으로 다시 열면 투명 창이 터치를 막지 않게 바로 뒤로 보냄
    override fun onResume() { super.onResume(); if (quick) moveTaskToBack(true) else refresh() }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(rc, p, r); if (!quick) refresh()
    }

    private fun overlayOk() = Settings.canDrawOverlays(this)
    private fun notiOk() = NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
    private fun accessOk(): Boolean {
        val s = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        return s.contains("$packageName/")
    }

    private fun appLabel(pkg: String): String = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    private fun refresh() {
        fun mark(b: Boolean) = if (b) "켜짐" else "꺼짐"
        val pkg = Prefs.pkg(this)
        state.text = "위에 표시: ${mark(overlayOk())}   알림 읽기: ${mark(notiOk())}   접근성: ${mark(accessOk())}\n" +
            "듀엣 앱: ${if (pkg.isEmpty()) "안 고름" else "${appLabel(pkg)} ($pkg)"}"
        pkgBtn.text = if (pkg.isEmpty()) "3. 듀엣 앱 고르기" else "3. 듀엣 앱 바꾸기 (지금: ${appLabel(pkg)})"
        startBtn.text = if (MicService.running) "끄기 (버튼 숨기기, 듀엣은 그대로)" else "시작 (버튼 띄우기)"
        val noti = if (pkg.isEmpty()) emptyList() else DuetNoti.actionTitles(this)
        val labels = Prefs.seenLabels(this)
        seen.text = "듀엣 알림에 지금 있는 버튼: ${if (noti.isEmpty()) "(없음 또는 알림 읽기 꺼짐)" else noti.joinToString(" · ")}\n" +
            "접근성으로 최근 본 듀엣 화면 버튼: ${labels.ifEmpty { "(아직 없음)" }}"
    }

    /** 홈 화면 앱 중에서 듀엣 고르기. 이름에 Claude·듀엣이 들어간 앱과 지금 알림이 떠 있는 앱을 위에 보여 줌 */
    private fun pickApp() {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val ongoing = DuetNoti.ongoingPackages()
        val keys = listOf("claude", "클로드", "duet", "듀엣", "anthropic")
        val apps = packageManager.queryIntentActivities(i, 0)
            .map { it.activityInfo.packageName to it.loadLabel(packageManager).toString() }
            .filter { it.first != packageName }
            .distinctBy { it.first }
            .sortedWith(compareBy<Pair<String, String>>(
                { p -> if (keys.any { k -> p.second.contains(k, true) || p.first.contains(k, true) }) 0 else 1 },
                { p -> if (p.first in ongoing) 0 else 1 },
                { p -> p.second }
            ))
        val names = apps.map { (p, l) -> if (p in ongoing) "$l  (지금 알림 있음)\n$p" else "$l\n$p" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Claude 듀엣 앱을 골라 주세요")
            .setItems(names) { _, which -> Prefs.setPkg(this, apps[which].first); refresh() }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun testMute() {
        val am = getSystemService(AudioManager::class.java)
        val before = am.isMicrophoneMute
        am.isMicrophoneMute = !before
        val after = am.isMicrophoneMute
        val msg = if (after != before)
            "폰 마이크를 ${if (after) "껐어요" else "켰어요"}. 듀엣에서 실제로 소리가 안 들어가는지 확인해 보세요. 한 번 더 누르면 되돌려요."
        else "폰이 마이크 끄기를 막았어요. '듀엣 알림의 음소거 버튼' 방식을 써 보세요."
        AlertDialog.Builder(this).setMessage(msg).setPositiveButton("확인", null).show()
    }

    private fun toggle() {
        if (MicService.running) {
            startService(Intent(this, MicService::class.java).setAction(MicService.ACTION_CLOSE))
        } else {
            if (!overlayOk()) { Toast.makeText(this, "다른 앱 위에 표시를 먼저 켜 주세요", Toast.LENGTH_SHORT).show(); return }
            startForegroundService(Intent(this, MicService::class.java).setAction(MicService.ACTION_START))
        }
        startBtn.postDelayed({ refresh() }, 400)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
