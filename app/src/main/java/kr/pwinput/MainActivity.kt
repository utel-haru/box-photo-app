package kr.pwinput

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kr.pwinput.core.Cfb
import kr.pwinput.core.OfficeCrypto
import kr.pwinput.core.Xlsx
import java.text.Collator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor

class MainActivity : Activity(), Box.Listener {

    private lateinit var vault: Vault
    private lateinit var box: Box
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executor { r -> main.post(r) }
    private val prefs by lazy { getSharedPreferences("app", MODE_PRIVATE) }

    private var statusView: StatusView? = null
    private var infoText: TextView? = null
    private var listAdapter: EntryAdapter? = null
    private var query = ""
    private var dialog: Dialog? = null
    private var stoppedAt = 0L
    private var pendingExport: ByteArray? = null
    private var pickPurpose = ""

    private val stopBox = Runnable { box.stop() }

    private val dp get() = resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()

    // ================= 생명 주기 =================

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        vault = Vault(this)
        box = Box(this, this)
        showStart()
    }

    override fun onStart() {
        super.onStart()
        main.removeCallbacks(stopBox)
        if (vault.unlocked && stoppedAt > 0 && SystemClock.elapsedRealtime() - stoppedAt > LOCK_AFTER_MS) {
            lockNow()
        } else if (vault.unlocked) {
            startBox()
        }
        stoppedAt = 0
    }

    override fun onStop() {
        super.onStop()
        stoppedAt = SystemClock.elapsedRealtime()
        main.postDelayed(stopBox, 60_000)
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacks(stopBox)
        box.stop()
    }

    private fun showStart() {
        closeDialog()
        when {
            !vault.exists -> showSetup()
            !vault.unlocked -> showLock()
            else -> showMain()
        }
    }

    private fun lockNow() {
        closeDialog()
        main.removeCallbacks(stopBox)
        box.stop()
        vault.lock()
        showLock()
    }

    // ================= 공통 부품 =================

    private fun closeDialog() {
        try { dialog?.dismiss() } catch (_: Exception) {}
        dialog = null
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun text(s: String, size: Float = 16f, bold: Boolean = false, color: Int = 0xFF1F2937.toInt()) =
        TextView(this).apply {
            this.text = s; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun field(hint: String, password: Boolean = false) = EditText(this).apply {
        this.hint = hint
        isSingleLine = true
        inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT
    }

    private fun button(s: String, primary: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        text = s
        isAllCaps = false
        textSize = 16f
        if (primary) {
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply { cornerRadius = 10 * dp; setColor(BLUE) }
        }
        setOnClickListener { onClick() }
    }

    private fun column(pad: Int = 20) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(px(pad), px(pad), px(pad), px(pad))
    }

    private fun LinearLayout.add(v: View, top: Int = 8, w: Int = ViewGroup.LayoutParams.MATCH_PARENT) {
        addView(v, LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(top) })
    }

    private fun setScreen(v: View) {
        setContentView(ScrollView(this).apply { isFillViewport = true; addView(v) })
    }

    private fun busy(msg: String): Dialog {
        val d = AlertDialog.Builder(this).setMessage(msg).setCancelable(false).create()
        d.show()
        return d
    }

    /** 무거운 일(암호 계산 등)을 뒤에서 돌리고 결과를 화면 쪽에서 받는다. */
    private fun <T> work(msg: String, job: () -> T, done: (Result<T>) -> Unit) {
        val d = busy(msg)
        Thread {
            val r = runCatching(job)
            main.post {
                try { d.dismiss() } catch (_: Exception) {}
                done(r)
            }
        }.start()
    }

    private fun askPassword(title: String, msg: String?, ok: (String) -> Unit) {
        val c = column(20)
        if (msg != null) c.add(text(msg, 14f, color = GRAY), 0)
        val f = field("비밀번호", true)
        c.add(f)
        val d = AlertDialog.Builder(this).setTitle(title).setView(c)
            .setPositiveButton("확인") { _, _ -> ok(f.text.toString()) }
            .setNegativeButton("취소", null).create()
        f.setOnEditorActionListener { _, a, _ ->
            if (a == EditorInfo.IME_ACTION_DONE) { d.dismiss(); ok(f.text.toString()); true } else false
        }
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        d.show()
        dialog = d
    }

    // ================= 처음 설정 =================

    private fun showSetup() {
        val c = column(24)
        c.add(text("비번 입력", 26f, true), 24)
        c.add(text("처음 한 번, 이 앱을 여는 마스터 비밀번호를 정해 주세요. 엑셀 내려받기·백업 파일의 열기 암호도 이 비밀번호예요.", 15f, color = GRAY), 12)
        val p1 = field("마스터 비밀번호(4자 이상)", true)
        val p2 = field("한 번 더", true)
        c.add(p1, 20); c.add(p2)
        c.add(button("새로 시작", true) {
            val a = p1.text.toString()
            when {
                a.length < 4 -> toast("4자 이상으로 정해 주세요")
                a != p2.text.toString() -> toast("두 번 넣은 비밀번호가 달라요")
                else -> work("만드는 중…", { vault.create(a, emptyList()) }) { r ->
                    r.onSuccess { afterCreate() }.onFailure { toast("만들지 못했어요: ${it.message}") }
                }
            }
        }, 16)
        c.add(text("다른 폰에서 쓰던 백업이 있으면", 14f, color = GRAY), 32)
        c.add(button("백업 파일에서 복원") { pick("restore") }, 6)
        setScreen(c)
    }

    private fun afterCreate() {
        showMain()
        if (bioAvailable()) {
            AlertDialog.Builder(this).setTitle("지문으로 열기")
                .setMessage("다음부터 지문으로 열까요? 지문이 안 되면 마스터 비밀번호로 열 수 있어요.")
                .setPositiveButton("켜기") { _, _ -> enrollBio() }
                .setNegativeButton("나중에") { _, _ -> prefs.edit().putBoolean("bio_declined", true).apply() }
                .show().also { dialog = it }
        }
    }

    // ================= 잠금 화면 =================

    private fun showLock() {
        val c = column(24)
        c.add(text("비번 입력", 26f, true), 40)
        c.add(text("잠겨 있어요", 15f, color = GRAY), 6)
        if (vault.hasBio) {
            c.add(button("지문으로 열기", true) { unlockBio() }, 24)
        }
        val p = field("마스터 비밀번호", true)
        c.add(p, 24)
        val open = {
            val s = p.text.toString()
            work("여는 중…", { vault.unlockPw(s) }) { r ->
                if (r.getOrNull() == true) afterPwUnlock() else toast("비밀번호가 맞지 않아요")
            }
        }
        p.imeOptions = EditorInfo.IME_ACTION_DONE
        p.setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_DONE) { open(); true } else false }
        c.add(button(if (vault.hasBio) "비밀번호로 열기" else "열기", !vault.hasBio) { open() })
        setScreen(c)
        if (vault.hasBio) main.post { unlockBio() }
    }

    private fun afterPwUnlock() {
        showMain()
        if (!vault.hasBio && bioAvailable() && !prefs.getBoolean("bio_declined", false)) {
            AlertDialog.Builder(this).setTitle("지문으로 열기")
                .setMessage("지문으로 여는 기능이 꺼져 있어요. 다시 켤까요?")
                .setPositiveButton("켜기") { _, _ -> enrollBio() }
                .setNegativeButton("아니요") { _, _ -> prefs.edit().putBoolean("bio_declined", true).apply() }
                .show().also { dialog = it }
        }
    }

    // ================= 지문 =================

    private fun bioAvailable(): Boolean {
        val bm = getSystemService(BiometricManager::class.java) ?: return false
        return bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
    }

    private fun prompt(title: String, cipher: javax.crypto.Cipher, ok: (javax.crypto.Cipher) -> Unit) {
        val p = BiometricPrompt.Builder(this)
            .setTitle(title)
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButton("취소", exec) { _, _ -> }
            .build()
        p.authenticate(BiometricPrompt.CryptoObject(cipher), CancellationSignal(), exec,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) {
                    val c = r.cryptoObject?.cipher
                    if (c != null) ok(c) else toast("지문 확인에 실패했어요")
                }

                override fun onAuthenticationError(code: Int, msg: CharSequence) {
                    if (code != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED && code != BiometricPrompt.BIOMETRIC_ERROR_CANCELED)
                        toast(msg.toString())
                }
            })
    }

    private fun enrollBio() {
        val c = try { vault.bioCipherForEnroll() } catch (e: Exception) {
            toast("지문을 켤 수 없어요. 폰에 화면 잠금과 지문이 등록돼 있는지 봐 주세요."); return
        }
        prompt("지문 등록", c) { done ->
            try {
                vault.finishEnroll(done)
                prefs.edit().putBoolean("bio_declined", false).apply()
                toast("다음부터 지문으로 열 수 있어요")
            } catch (e: Exception) {
                toast("지문을 켜지 못했어요")
            }
        }
    }

    private fun unlockBio() {
        val c = vault.bioCipherForUnlock()
        if (c == null) {
            toast("지문 정보가 바뀌어서 이번엔 마스터 비밀번호로 열어 주세요")
            showLock(); return
        }
        prompt("비번 입력 열기", c) { done ->
            if (vault.finishUnlock(done)) showMain() else toast("열지 못했어요. 마스터 비밀번호로 열어 주세요")
        }
    }

    // ================= 목록 화면 =================

    private fun showMain() {
        closeDialog()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFFF5F7FA.toInt()) }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(16), px(12), px(8), px(4))
        }
        bar.addView(text("비번 입력", 20f, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sv = StatusView(this).apply { set(box.phone, box.pc); setOnClickListener { showConnDialog() } }
        statusView = sv
        bar.addView(sv)
        val more = text("⋮", 24f, true).apply {
            setPadding(px(14), px(2), px(10), px(2))
            setOnClickListener { showMenu(this) }
        }
        bar.addView(more)
        root.addView(bar)

        val info = text(box.info, 13f, color = GRAY).apply {
            setPadding(px(16), 0, px(16), px(2)); gravity = Gravity.END
            setOnClickListener { showConnDialog() }
        }
        infoText = info
        root.addView(info)

        val search = EditText(this).apply {
            hint = "찾기 (현장·항목·아이디·메모)"
            isSingleLine = true
            setText(query)
            background = GradientDrawable().apply { cornerRadius = 10 * dp; setColor(Color.WHITE); setStroke(px(1), 0xFFD5DBE3.toInt()) }
            setPadding(px(14), px(10), px(14), px(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { query = s.toString(); listAdapter?.refresh() }
            })
        }
        root.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(px(12), px(6), px(12), px(6))
        })

        val frame = FrameLayout(this)
        val lv = ListView(this).apply { divider = null; clipToPadding = false; setPadding(0, 0, 0, px(90)) }
        val ad = EntryAdapter()
        listAdapter = ad
        lv.adapter = ad
        lv.setOnItemClickListener { _, _, pos, _ -> (ad.getItem(pos) as? Entry)?.let { showDetail(it) } }
        frame.addView(lv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val empty = text("아직 목록이 없어요.\n+ 로 하나씩 넣거나, ⋮ 메뉴의 '엑셀 올리기'로 한꺼번에 넣어 주세요.", 15f, color = GRAY).apply {
            gravity = Gravity.CENTER; setPadding(px(30), px(60), px(30), 0)
        }
        frame.addView(empty, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        lv.emptyView = empty
        val add = text("+", 30f, true, Color.WHITE).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(BLUE) }
            elevation = 6 * dp
            setOnClickListener { showEdit(null) }
        }
        frame.addView(add, FrameLayout.LayoutParams(px(60), px(60), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, px(20), px(24)) })
        root.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        ad.refresh()
        askBlePermissions()
    }

    private val collator: Collator = Collator.getInstance(Locale.KOREAN)

    private inner class EntryAdapter : BaseAdapter() {
        private var rows: List<Any> = emptyList()

        fun refresh() {
            val q = query.trim().lowercase()
            val list = vault.items.filter {
                q.isEmpty() || listOf(it.site, it.name, it.user, it.memo).any { f -> f.lowercase().contains(q) }
            }
            val out = mutableListOf<Any>()
            list.groupBy { it.site.ifBlank { "기타" } }.toSortedMap(collator).forEach { (site, es) ->
                out.add(site)
                out.addAll(es.sortedWith { a, b -> collator.compare(a.name, b.name) })
            }
            rows = out
            notifyDataSetChanged()
        }

        override fun getCount() = rows.size
        override fun getItem(p: Int) = rows[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(p: Int) = if (rows[p] is String) 0 else 1
        override fun isEnabled(p: Int) = rows[p] is Entry

        override fun getView(p: Int, cv: View?, parent: ViewGroup): View {
            val r = rows[p]
            if (r is String) {
                val t = (cv as? TextView) ?: text("", 14f, true, BLUE).apply { setPadding(px(18), px(16), px(18), px(4)) }
                t.text = r
                return t
            }
            val e = r as Entry
            val f = (cv as? FrameLayout) ?: FrameLayout(this@MainActivity).apply {
                setPadding(px(12), px(3), px(12), px(3))
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(px(16), px(12), px(16), px(12))
                    background = GradientDrawable().apply { cornerRadius = 10 * dp; setColor(Color.WHITE) }
                    addView(text("", 16f, true))
                    addView(text("", 13f, color = GRAY))
                })
            }
            val v = f.getChildAt(0) as LinearLayout
            (v.getChildAt(0) as TextView).text = e.name
            (v.getChildAt(1) as TextView).text = e.user.ifBlank { "(아이디 없음)" }
            return f
        }
    }

    private fun showMenu(anchor: View) {
        val m = PopupMenu(this, anchor)
        m.menu.add(0, 1, 0, "엑셀로 내려받기 (백업)")
        m.menu.add(0, 2, 0, "엑셀 올리기 (목록 바꾸기)")
        m.menu.add(0, 3, 0, "마스터 비밀번호 바꾸기")
        if (bioAvailable()) m.menu.add(0, 4, 0, if (vault.hasBio) "지문으로 열기 끄기" else "지문으로 열기 켜기")
        m.menu.add(0, 5, 0, "지금 잠그기")
        m.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> startExport()
                2 -> pick("import")
                3 -> changeMaster()
                4 -> if (vault.hasBio) {
                    vault.clearBio(); prefs.edit().putBoolean("bio_declined", true).apply(); toast("지문으로 열기를 껐어요")
                } else enrollBio()
                5 -> lockNow()
            }
            true
        }
        m.show()
    }

    private fun changeMaster() {
        val c = column(20)
        val o = field("지금 비밀번호", true)
        val n1 = field("새 비밀번호(4자 이상)", true)
        val n2 = field("새 비밀번호 한 번 더", true)
        c.add(o, 0); c.add(n1); c.add(n2)
        c.add(text("예전에 내려받은 엑셀·백업 파일은 예전 비밀번호로 열려요.", 13f, color = GRAY), 10)
        dialog = AlertDialog.Builder(this).setTitle("마스터 비밀번호 바꾸기").setView(c)
            .setPositiveButton("바꾸기") { _, _ ->
                val a = n1.text.toString()
                when {
                    a.length < 4 -> toast("4자 이상으로 정해 주세요")
                    a != n2.text.toString() -> toast("새 비밀번호 두 개가 달라요")
                    else -> {
                        val old = o.text.toString()
                        work("바꾸는 중…", { vault.changePw(old, a) }) { r ->
                            toast(if (r.getOrNull() == true) "바꿨어요" else "지금 비밀번호가 맞지 않아요")
                        }
                    }
                }
            }
            .setNegativeButton("취소", null).show()
    }

    // ================= 항목 보기·입력 =================

    private data class Pending(val re: Int, val then: String?, val label: String)

    private var pending: Pending? = null
    private var detailStatus: TextView? = null
    private var stopBtn: Button? = null
    private val typeTimeout = Runnable {
        if (pending != null) {
            pending = null
            setDetailStatus("상자에서 답이 없어요. 연결을 확인해 주세요", true)
        }
    }

    private fun setDetailStatus(s: String, err: Boolean = false) {
        detailStatus?.text = s
        detailStatus?.setTextColor(if (err) 0xFFD93025.toInt() else GRAY)
        stopBtn?.visibility = if (pending != null) View.VISIBLE else View.GONE
    }

    private fun showDetail(e: Entry) {
        val c = column(20)
        c.add(text(e.site.ifBlank { "기타" }, 13f, color = BLUE), 0)
        c.add(text(e.name, 20f, true), 2)
        c.add(text("아이디", 13f, color = GRAY), 16)
        c.add(text(e.user.ifBlank { "(없음)" }, 18f).apply { setTextIsSelectable(false) }, 2)
        c.add(text("비밀번호", 13f, color = GRAY), 12)
        c.add(text(if (e.pw.isEmpty()) "(없음)" else "••••••••", 18f), 2)
        if (e.memo.isNotBlank()) {
            c.add(text("메모", 13f, color = GRAY), 12)
            c.add(text(e.memo, 15f), 2)
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val idBtn = button("아이디 입력", true) { sendEntry(e.user, "tab", "아이디") }.apply { isEnabled = e.user.isNotEmpty(); alpha = if (isEnabled) 1f else .4f }
        val pwBtn = button("비번 입력", true) { sendEntry(e.pw, null, "비번") }.apply { isEnabled = e.pw.isNotEmpty(); alpha = if (isEnabled) 1f else .4f }
        row.addView(idBtn, LinearLayout.LayoutParams(0, px(56), 1f).apply { rightMargin = px(6) })
        row.addView(pwBtn, LinearLayout.LayoutParams(0, px(56), 1f).apply { leftMargin = px(6) })
        c.add(row, 22)
        c.add(text("아이디는 입력 뒤 Tab까지 눌러요. 엔터는 직접 눌러 주세요.", 13f, color = GRAY), 8)
        val st = text("", 14f, color = GRAY)
        detailStatus = st
        c.add(st, 10)
        val stop = button("멈춤") { box.abort() }.apply { visibility = View.GONE }
        stopBtn = stop
        c.add(stop, 4)

        val d = AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(c) })
            .setPositiveButton("닫기", null)
            .setNeutralButton("고치기") { _, _ -> showEdit(e) }
            .setNegativeButton("지우기") { _, _ -> confirmDelete(e) }
            .create()
        d.setOnDismissListener { detailStatus = null; stopBtn = null }
        d.show()
        dialog = d
        setDetailStatus(if (box.ready) "" else "상자와 연결이 안 돼 있어요")
    }

    private fun sendEntry(s: String, then: String?, label: String) {
        if (pending != null) return
        val bad = Box.badChar(s)
        when {
            bad != null -> { setDetailStatus("'$bad' 글자는 상자가 칠 수 없어요(영문·숫자·기호만)", true); return }
            s.length > 512 -> { setDetailStatus("512자보다 길어요", true); return }
            !box.ready -> { setDetailStatus("상자와 연결이 안 돼 있어요. 위의 연결 표시를 눌러 보세요", true); return }
        }
        val re = box.type(s)
        pending = Pending(re, then, label)
        setDetailStatus("$label 입력 중…")
        main.removeCallbacks(typeTimeout)
        main.postDelayed(typeTimeout, s.length.toLong() * box.delayMs * 3 + 4000)
    }

    override fun onReply(re: Int, ok: Boolean, err: String?) {
        val p = pending ?: return
        if (re != p.re || ok) return
        pending = null
        main.removeCallbacks(typeTimeout)
        setDetailStatus(errText(err), true)
    }

    override fun onTyped(re: Int, count: Int) {
        val p = pending ?: return
        if (re != p.re) return
        main.removeCallbacks(typeTimeout)
        if (p.then != null) {
            val r = box.key(p.then)
            pending = Pending(r, null, p.label)
            main.postDelayed(typeTimeout, 4000)
        } else {
            pending = null
            setDetailStatus("${p.label} 입력 끝")
        }
    }

    override fun onAborted(re: Int, count: Int, why: String) {
        val p = pending ?: return
        if (re != p.re) return
        pending = null
        main.removeCallbacks(typeTimeout)
        setDetailStatus(if (why == "usb_lost") "PC USB가 빠져서 멈췄어요" else "멈췄어요($count 글자 침)", true)
    }

    private fun errText(e: String?) = when (e) {
        "not_ready" -> "PC가 상자를 키보드로 아직 못 알아봤어요. USB를 확인해 주세요"
        "busy" -> "상자가 다른 입력을 하는 중이에요"
        "bad_char" -> "상자가 칠 수 없는 글자가 있어요"
        "too_long" -> "너무 길어요"
        else -> "상자 오류: $e"
    }

    private fun confirmDelete(e: Entry) {
        dialog = AlertDialog.Builder(this).setMessage("'${e.name}' 을(를) 지울까요?")
            .setPositiveButton("지우기") { _, _ ->
                vault.items.removeAll { it.id == e.id }; vault.save(); listAdapter?.refresh()
            }
            .setNegativeButton("취소", null).show()
    }

    private fun showEdit(e: Entry?) {
        val c = column(20)
        val sites = vault.items.map { it.site }.filter { it.isNotBlank() }.distinct().sortedWith(collator)
        val site = AutoCompleteTextView(this).apply {
            hint = "현장 (예: 양주)"; isSingleLine = true; threshold = 1
            setAdapter(ArrayAdapter(this@MainActivity, android.R.layout.simple_dropdown_item_1line, sites))
            setText(e?.site ?: "")
        }
        val name = field("항목 (예: 녹취 서버 웹페이지)").apply { setText(e?.name ?: "") }
        val user = field("아이디").apply {
            setText(e?.user ?: "")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val pw = field("비밀번호", true).apply { setText(e?.pw ?: "") }
        val show = CheckBox(this).apply {
            text = "비밀번호 보이기"
            setOnCheckedChangeListener { _, on ->
                pw.inputType = InputType.TYPE_CLASS_TEXT or
                    if (on) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD
                pw.setSelection(pw.text.length)
            }
        }
        val memo = field("메모 (선택)").apply { setText(e?.memo ?: "") }
        c.add(site, 0); c.add(name); c.add(user); c.add(pw); c.add(show, 0); c.add(memo)
        val d = AlertDialog.Builder(this).setTitle(if (e == null) "새 항목" else "고치기").setView(ScrollView(this).apply { addView(c) })
            .setPositiveButton("저장", null).setNegativeButton("취소", null).create()
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val n = name.text.toString().trim()
                val u = user.text.toString()
                val p = pw.text.toString()
                val bad = Box.badChar(u) ?: Box.badChar(p)
                when {
                    n.isEmpty() -> toast("항목 이름을 넣어 주세요")
                    bad != null -> toast("아이디·비밀번호에 '$bad' 글자는 넣을 수 없어요(영문·숫자·기호만)")
                    u.length > 512 || p.length > 512 -> toast("512자보다 길어요")
                    else -> {
                        if (e == null) vault.items += Entry(site = site.text.toString().trim(), name = n, user = u, pw = p, memo = memo.text.toString().trim())
                        else { e.site = site.text.toString().trim(); e.name = n; e.user = u; e.pw = p; e.memo = memo.text.toString().trim() }
                        vault.save()
                        listAdapter?.refresh()
                        d.dismiss()
                    }
                }
            }
        }
        d.show()
        dialog = d
    }

    // ================= 연결 =================

    private fun blePerms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasBlePerms() = blePerms().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun askBlePermissions() {
        if (hasBlePerms()) startBox() else requestPermissions(blePerms(), 7)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == 7) {
            if (hasBlePerms()) startBox() else onState(Box.Link.OFF, Box.Link.OFF, "블루투스 권한이 필요해요")
        }
    }

    private fun startBox() {
        if (hasBlePerms()) box.start()
    }

    override fun onState(phone: Box.Link, pc: Box.Link, info: String) {
        statusView?.set(phone, pc)
        infoText?.text = info
        if (phone != Box.Link.ON && pending != null) {
            pending = null
            main.removeCallbacks(typeTimeout)
            setDetailStatus("상자와 연결이 끊겼어요", true)
        }
    }

    private fun showConnDialog() {
        val c = column(20)
        fun line(label: String, l: Box.Link, known: Boolean) = text(
            "$label: " + when {
                !known -> "모름"
                l == Box.Link.ON -> "연결됨"
                l == Box.Link.CONNECTING -> "연결 중"
                else -> "끊김"
            }, 16f
        )
        c.add(line("폰 ↔ 상자", box.phone, true), 0)
        c.add(line("상자 ↔ PC(USB 키보드)", box.pc, box.phone == Box.Link.ON), 4)
        c.add(text(box.info + if (box.fw.isNotEmpty()) "  (상자 ${box.fw})" else "", 14f, color = GRAY), 8)
        c.add(text("처음 한 번 짝 맞추기: 상자의 BOOT 버튼을 누르고 1분 안에 '다시 연결'을 누르세요. 폰에 페어링 창이 뜨면 상자 번호 6자리를 넣으면 돼요.", 14f, color = GRAY), 14)
        dialog = AlertDialog.Builder(this).setTitle("연결 상태").setView(c)
            .setPositiveButton("다시 연결") { _, _ -> if (hasBlePerms()) box.reconnect() else askBlePermissions() }
            .setNegativeButton("닫기", null).show()
    }

    // ================= 엑셀 =================

    private val header = arrayOf("현장", "항목", "아이디", "비번", "메모")

    private fun startExport() {
        askPassword("엑셀로 내려받기", "마스터 비밀번호를 넣어 주세요. 파일도 이 비밀번호로 잠겨요(엑셀에서 열 때 입력).") { pw ->
            work("파일 만드는 중…", {
                if (!vault.checkPw(pw)) throw OfficeCrypto.WrongPassword()
                val rows = mutableListOf(header)
                vault.items.sortedWith { a, b ->
                    val s = collator.compare(a.site, b.site); if (s != 0) s else collator.compare(a.name, b.name)
                }.forEach { rows.add(arrayOf(it.site, it.name, it.user, it.pw, it.memo)) }
                OfficeCrypto.encrypt(Xlsx.write(rows, "비번", intArrayOf(12, 28, 20, 20, 30)), pw)
            }) { r ->
                r.onSuccess { bytes ->
                    pendingExport = bytes
                    val name = "비번목록_" + SimpleDateFormat("yyyyMMdd_HHmm", Locale.KOREA).format(Date()) + ".xlsx"
                    @Suppress("DEPRECATION")
                    startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = XLSX
                        putExtra(Intent.EXTRA_TITLE, name)
                    }, REQ_SAVE)
                }.onFailure {
                    toast(if (it is OfficeCrypto.WrongPassword) "비밀번호가 맞지 않아요" else "파일을 못 만들었어요: ${it.message}")
                }
            }
        }
    }

    private fun pick(purpose: String) {
        pickPurpose = purpose
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(XLSX, "application/octet-stream", "application/vnd.ms-excel"))
        }, REQ_OPEN)
    }

    @Deprecated("old api")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(req, res, data)
        val uri = data?.data
        // 파일 고르는 동안 잠기지 않게(고르기 화면도 onStop 을 부른다)
        stoppedAt = 0
        if (req == REQ_SAVE) {
            val bytes = pendingExport
            pendingExport = null
            if (res != RESULT_OK || uri == null || bytes == null) return
            try {
                contentResolver.openOutputStream(uri, "wt")!!.use { it.write(bytes) }
                toast("저장했어요. 엑셀에서 열 때 마스터 비밀번호를 넣으면 돼요")
            } catch (e: Exception) {
                toast("저장하지 못했어요: ${e.message}")
            }
        } else if (req == REQ_OPEN) {
            if (res != RESULT_OK || uri == null) return
            val bytes = try {
                contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            } catch (e: Exception) {
                toast("파일을 읽지 못했어요: ${e.message}"); return
            }
            openFile(bytes, pickPurpose == "restore")
        }
    }

    private fun openFile(bytes: ByteArray, restore: Boolean) {
        when {
            Cfb.isCfb(bytes) -> askPassword("파일 열기 암호", if (restore) "백업할 때 쓴 마스터 비밀번호를 넣어 주세요. 이 비밀번호가 이 폰의 마스터 비밀번호가 돼요." else "엑셀 파일의 열기 암호를 넣어 주세요.") { pw ->
                work("파일 여는 중…", { parse(Xlsx.read(OfficeCrypto.decrypt(bytes, pw))) }) { r ->
                    r.onSuccess { list -> if (restore) restoreWith(list, pw) else confirmReplace(list) }
                        .onFailure { toast(it.message ?: "파일을 열지 못했어요") }
                }
            }
            Xlsx.isZip(bytes) -> {
                val list = try { parse(Xlsx.read(bytes)) } catch (e: Exception) { toast("엑셀을 읽지 못했어요: ${e.message}"); return }
                if (restore) {
                    toast("암호 없는 파일이에요. 먼저 '새로 시작'으로 마스터 비밀번호를 정한 뒤 '엑셀 올리기'로 넣어 주세요")
                } else confirmReplace(list)
            }
            else -> toast("xlsx 엑셀 파일만 읽을 수 있어요")
        }
    }

    private fun restoreWith(list: List<Entry>, pw: String) {
        if (pw.length < 4) { toast("비밀번호가 4자보다 짧아요"); return }
        work("복원하는 중…", { vault.create(pw, list) }) { r ->
            r.onSuccess { toast("${list.size}개를 복원했어요"); afterCreate() }
                .onFailure { toast("복원하지 못했어요: ${it.message}") }
        }
    }

    private fun confirmReplace(list: List<Entry>) {
        val bad = list.count { Box.badChar(it.user) != null || Box.badChar(it.pw) != null }
        val msg = "지금 목록 ${vault.items.size}개를 파일의 ${list.size}개로 바꿀까요? 지금 목록은 지워져요." +
            if (bad > 0) "\n\n$bad 개는 한글 같은 칠 수 없는 글자가 있어 입력이 안 될 수 있어요." else ""
        dialog = AlertDialog.Builder(this).setTitle("엑셀 올리기").setMessage(msg)
            .setPositiveButton("바꾸기") { _, _ ->
                vault.items.clear(); vault.items.addAll(list); vault.save(); listAdapter?.refresh()
                toast("${list.size}개로 바꿨어요")
            }
            .setNegativeButton("취소", null).show()
    }

    /** 엑셀 줄 → 항목. 첫 줄 머리글을 알아보면 그 순서로, 아니면 A~E 순서(현장, 항목, 아이디, 비번, 메모). */
    private fun parse(rows: List<Array<String>>): List<Entry> {
        if (rows.isEmpty()) return emptyList()
        val names = listOf(
            listOf("현장", "사이트", "site"),
            listOf("항목", "이름", "서버", "name"),
            listOf("아이디", "id", "계정", "user", "사용자"),
            listOf("비번", "비밀번호", "암호", "pw", "password"),
            listOf("메모", "비고", "memo", "note"),
        )
        val first = rows[0].map { it.trim().lowercase().replace(" ", "") }
        val idx = IntArray(5) { -1 }
        for (k in 0 until 5) idx[k] = first.indexOfFirst { h -> names[k].any { h == it } }
        val hasHeader = idx.count { it >= 0 } >= 2
        if (!hasHeader) for (k in 0 until 5) idx[k] = k
        val out = mutableListOf<Entry>()
        for (r in rows.drop(if (hasHeader) 1 else 0)) {
            fun col(k: Int) = idx[k].let { if (it in r.indices) r[it] else "" }
            val e = Entry(site = col(0).trim(), name = col(1).trim(), user = col(2), pw = col(3), memo = col(4).trim())
            if (e.name.isEmpty() && e.user.isEmpty() && e.pw.isEmpty()) continue
            if (e.name.isEmpty()) e.name = e.user.ifEmpty { "이름 없음" }
            out += e
        }
        return out
    }

    companion object {
        const val BLUE = 0xFF2563EB.toInt()
        const val GRAY = 0xFF6B7280.toInt()
        const val LOCK_AFTER_MS = 5 * 60_000L
        const val REQ_SAVE = 11
        const val REQ_OPEN = 12
        const val XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    }
}
