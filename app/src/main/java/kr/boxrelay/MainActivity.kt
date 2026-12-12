package kr.boxrelay

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** 설정 한 화면: 창구 주소·암호, 켜기/끄기, 상자 연결 시험, 배터리 최적화 끄기, 최근 기록. */
class MainActivity : Activity() {

    private lateinit var hubTv: TextView
    private lateinit var boxTv: TextView
    private lateinit var urlEt: EditText
    private lateinit var tokEt: EditText
    private lateinit var onBtn: Button
    private lateinit var batBtn: Button
    private lateinit var logTv: TextView

    private val refresh: () -> Unit = { show() }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(24), dp(20), dp(24)) }
        fun text(s: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
            this.text = s; textSize = size; setTextColor(0xFF111111.toInt())
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(4), 0, dp(4))
        }
        fun button(s: String, f: () -> Unit) = Button(this).apply {
            text = s; isAllCaps = false; textSize = 16f
            setOnClickListener { f() }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }

        col.addView(text("박스 중계", 24f, true))
        col.addView(text("클로드가 하루 커넥터로 보낸 명령을 이 폰이 인터넷으로 받아 블루투스로 상자에 넘겨요. 상자는 핫스팟이 없어도 돼요. 블루투스는 일이 올 때만 붙고 45초 뒤 끊어서, 현장 메모 앱도 같이 쓸 수 있어요.", 14f).apply { setTextColor(0xFF555555.toInt()) })

        hubTv = text("", 16f, true).apply { setPadding(0, dp(16), 0, dp(2)) }
        boxTv = text("", 15f)
        col.addView(hubTv); col.addView(boxTv)

        col.addView(text("창구 주소", 14f, true).apply { setPadding(0, dp(16), 0, 0) })
        urlEt = EditText(this).apply {
            hint = "https://….workers.dev"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(Store.url(this@MainActivity)); isSingleLine = true
        }
        col.addView(urlEt)
        col.addView(text("창구 암호 (BOX_TOKEN)", 14f, true))
        tokEt = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }
        col.addView(tokEt)

        onBtn = button("저장하고 켜기") { toggle() }
        col.addView(onBtn)
        col.addView(button("상자 연결 시험(블루투스만)") { needPerms { RelayService.test(this) } })
        batBtn = button("배터리 최적화 끄기(화면 꺼져도 계속 받게)") { askBattery() }
        col.addView(batBtn)

        col.addView(text("최근 기록", 14f, true).apply { setPadding(0, dp(20), 0, 0) })
        logTv = text("", 13f).apply { setTextColor(0xFF333333.toInt()); typeface = Typeface.MONOSPACE }
        col.addView(logTv)

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        State.sub(refresh)
        show()
    }

    override fun onPause() {
        State.unsub(refresh)
        super.onPause()
    }

    private fun show() {
        val on = State.on
        hubTv.text = "창구: ${if (on || State.hub != "꺼짐") State.hub else "꺼짐"}"
        boxTv.text = "상자: ${State.box}"
        tokEt.hint = if (Store.hasToken(this)) "저장됨 (바꿀 때만 입력)" else "노트북 .typebox\\box_token.txt 의 값"
        onBtn.text = if (on) "끄기" else "저장하고 켜기"
        val pm = getSystemService(PowerManager::class.java)
        batBtn.visibility = if (pm.isIgnoringBatteryOptimizations(packageName)) View.GONE else View.VISIBLE
        logTv.text = if (State.lines.isEmpty()) "(아직 없음)" else State.lines.joinToString("\n")
        logTv.gravity = Gravity.START
    }

    private fun toggle() {
        if (State.on) { RelayService.stop(this); return }
        val u = urlEt.text.toString().trim()
        if (Store.wsUrl(u) == null) { toast("창구 주소를 https://…workers.dev 모양으로 넣어 주세요"); return }
        val t = tokEt.text.toString().trim()
        if (t.isNotEmpty()) {
            if (t.length < 32) { toast("암호가 너무 짧아요(32자 이상)"); return }
            Store.setToken(this, t)
            tokEt.setText("")
        }
        if (!Store.hasToken(this)) { toast("창구 암호를 넣어 주세요"); return }
        Store.setUrl(this, u)
        needPerms {
            Store.setEnabled(this, true)
            RelayService.start(this)
        }
    }

    private var afterPerms: (() -> Unit)? = null

    private fun needPerms(then: () -> Unit) {
        val want = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) { want.add(Manifest.permission.BLUETOOTH_CONNECT); want.add(Manifest.permission.BLUETOOTH_SCAN) }
        else want.add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) want.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = want.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) { then(); return }
        afterPerms = then
        requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val btOk = permissions.indices.all { i ->
            permissions[i] == Manifest.permission.POST_NOTIFICATIONS || grantResults[i] == PackageManager.PERMISSION_GRANTED
        }
        val f = afterPerms; afterPerms = null
        if (btOk) f?.invoke() else toast("블루투스 권한이 있어야 상자에 넘길 수 있어요")
    }

    private fun askBattery() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
