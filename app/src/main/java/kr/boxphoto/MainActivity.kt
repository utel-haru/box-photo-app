package kr.boxphoto

import android.Manifest
import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object { const val EXTRA_SETTINGS = "settings" }

    private lateinit var urlBox: EditText
    private lateinit var state: TextView
    private lateinit var startBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 설정이 다 되어 있으면 설정 화면 없이 바로 카메라 창으로 시작.
        // 끝내지(finish) 않고 뒤로만 보내서 최근 앱 목록에 남게 함 → "모두 닫기" 하면 카메라 창도 같이 꺼짐
        if (quickStart(intent)) { quick = true; return }
        window.setBackgroundDrawable(ColorDrawable(Color.WHITE))
        val pad = dp(20)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun text(s: String, size: Float = 16f) = TextView(this).apply {
            this.text = s; textSize = size; setPadding(0, dp(6), 0, dp(6))
        }
        fun button(s: String, onClick: () -> Unit) = Button(this).apply {
            text = s; textSize = 17f; setOnClickListener { onClick() }
        }

        col.addView(text("박스 사진", 24f))
        col.addView(text("설정이 다 되면 앱 아이콘을 누를 때 바로 카메라 창이 떠요. 찍기를 누르면 드라이브 \"박스 사진\" 폴더에 올라가요. 두 손가락으로 확대, 한 번 누르면 초점. 창이나 파란 버튼을 꾹 누르면 이 설정 화면, 끌어서 아래 X에 놓으면 꺼져요.", 14f))

        col.addView(text("앱스 스크립트 주소", 15f))
        urlBox = EditText(this).apply {
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            hint = "https://script.google.com/macros/s/.../exec"
            setText(Config.url(this@MainActivity))
            textSize = 13f
        }
        col.addView(urlBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button("붙여넣기") {
            val cm = getSystemService(ClipboardManager::class.java)
            val t = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
            if (!t.isNullOrEmpty()) urlBox.setText(t)
            save()
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(button("저장") { save() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        col.addView(row)

        state = text("", 15f)
        col.addView(state)

        col.addView(button("1. 카메라·알림 권한 켜기") {
            val perms = mutableListOf(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
            requestPermissions(perms.toTypedArray(), 1)
        })
        col.addView(button("2. 다른 앱 위에 표시 켜기") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        })
        startBtn = button("3. 시작") { toggle() }
        col.addView(startBtn)
        col.addView(button("시험으로 한 장 찍기") {
            if (!ready()) return@button
            startForegroundService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_SHOOT))
            Toast.makeText(this, "알림창에서 결과를 볼 수 있어요", Toast.LENGTH_SHORT).show()
        })

        setContentView(ScrollView(this).apply { addView(col) })
    }

    private var quick = false

    private fun quickStart(i: Intent?): Boolean {
        if (i?.getBooleanExtra(EXTRA_SETTINGS, false) == true) return false
        if (!(urlOk() && camOk() && overlayOk())) return false
        startForegroundService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_OPEN))
        moveTaskToBack(true)
        overridePendingTransition(0, 0)
        return true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (quickStart(intent)) return
        // 카메라 창만 띄운 상태에서 설정 화면을 열라는 요청이면 화면을 새로 그림
        if (quick) { quick = false; recreate() }
    }

    // 뒤로 가기로 끝내지 않고 뒤로만 보냄(최근 앱 목록에 남게)
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { moveTaskToBack(true) }

    // 카메라 창만 띄운 상태(화면 없음)에서 최근 앱 목록으로 다시 열면 투명 창이 터치를 막지 않게 바로 뒤로 보냄
    override fun onResume() {
        super.onResume()
        if (quick) moveTaskToBack(true) else refresh()
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(rc, p, r)
        if (!quick) refresh()
    }

    private fun save() {
        Config.setUrl(this, urlBox.text.toString())
        Toast.makeText(this, "저장했어요", Toast.LENGTH_SHORT).show()
        refresh()
    }

    private fun camOk() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    private fun overlayOk() = Settings.canDrawOverlays(this)
    private fun urlOk() = Config.url(this).startsWith("https://script.google.com/")

    private fun ready(): Boolean {
        val miss = when {
            !urlOk() -> "주소를 먼저 넣어 주세요"
            !camOk() -> "카메라 권한을 켜 주세요"
            !overlayOk() -> "다른 앱 위에 표시를 켜 주세요"
            else -> null
        }
        if (miss != null) Toast.makeText(this, miss, Toast.LENGTH_SHORT).show()
        return miss == null
    }

    private fun toggle() {
        if (CaptureService.running) {
            startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
        } else {
            if (!ready()) return
            // 앱 화면이 보일 때 시작해야 클로드 앱이 앞에 있을 때도 카메라를 쓸 수 있음
            startForegroundService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_OPEN))
        }
        startBtn.postDelayed({ refresh() }, 400)
    }

    private fun refresh() {
        if (!::state.isInitialized) return
        fun mark(b: Boolean) = if (b) "켜짐" else "꺼짐"
        state.text = "주소: ${if (urlOk()) "있음" else "없음"}   카메라: ${mark(camOk())}   위에 표시: ${mark(overlayOk())}"
        startBtn.text = if (CaptureService.running) "3. 끄기 (버튼 숨기기)" else "3. 시작"
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
