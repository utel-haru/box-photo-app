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
            hint = "찾기 (이름·아이디·메모)"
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
        lv.setOnItemClickListener { _, _, pos, _ -> onRowClick(ad.getItem(pos)) }
        frame.addView(lv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val empty = text("아직 목록이 없어요.\n+ 로 현장을 만들거나, ⋮ 메뉴의 '엑셀 올리기'로 한꺼번에 넣어 주세요.", 15f, color = GRAY).apply {
            gravity = Gravity.CENTER; setPadding(px(30), px(60), px(30), 0)
        }
        frame.addView(empty, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        lv.emptyView = empty
        val add = text("+", 30f, true, Color.WHITE).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(BLUE) }
            elevation = 6 * dp
            setOnClickListener { showEdit(null, null) }
        }
        frame.addView(add, FrameLayout.LayoutParams(px(60), px(60), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, px(20), px(24)) })
        root.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        ad.refresh()
        askBlePermissions()
    }

    private val collator: Collator = Collator.getInstance(Locale.KOREAN)
    private val expanded = mutableSetOf<String>()

    /** 목록을 나무 모양으로 보는 도우미. 부모가 없어진 칸은 맨 위로 본다. */
    private inner class Tree {
        val byId = vault.items.associateBy { it.id }
        val kids: Map<String?, List<Entry>> = vault.items
            .groupBy { e -> e.parent?.takeIf { byId.containsKey(it) && it != e.id } }
            .mapValues { (_, v) -> v.sortedWith { a, b -> collator.compare(a.name, b.name) } }

        fun children(id: String?) = kids[id] ?: emptyList()

        fun chain(e: Entry): List<Entry> {
            val out = ArrayList<Entry>()
            var cur: Entry? = e
            val seen = HashSet<String>()
            while (cur != null && seen.add(cur.id)) {
                out.add(0, cur)
                val pid = cur.parent
                cur = if (pid == null) null else byId[pid]
            }
            return out
        }

        fun path(e: Entry) = chain(e).joinToString(" > ") { it.name }

        fun below(e: Entry): List<Entry> {
            val out = ArrayList<Entry>()
            val stack = ArrayDeque(children(e.id))
            while (stack.isNotEmpty() && out.size < 100_000) {
                val x = stack.removeFirst()
                out += x
                stack.addAll(children(x.id))
            }
            return out
        }

        /** 위에서부터 차례대로(엑셀 내보내기 순서). */
        fun all(): List<Entry> {
            val out = ArrayList<Entry>()
            fun walk(id: String?) {
                for (c in children(id)) { out += c; walk(c.id) }
            }
            walk(null)
            return out
        }
    }

    private data class Row(val e: Entry, val depth: Int, val hasKids: Boolean, val path: String?)

    private inner class EntryAdapter : BaseAdapter() {
        private var rows: List<Row> = emptyList()

        fun refresh() {
            val t = Tree()
            val q = query.trim().lowercase()
            val out = ArrayList<Row>()
            if (q.isEmpty()) {
                fun walk(id: String?, depth: Int) {
                    for (c in t.children(id)) {
                        val k = t.children(c.id).isNotEmpty()
                        out += Row(c, depth, k, null)
                        if (k && c.id in expanded) walk(c.id, depth + 1)
                    }
                }
                walk(null, 0)
            } else {
                for (e in t.all()) {
                    val p = t.path(e)
                    if (listOf(p, e.user, e.memo).any { it.lowercase().contains(q) }) {
                        out += Row(e, 0, false, t.chain(e).dropLast(1).joinToString(" > ") { it.name })
                    }
                }
            }
            rows = out
            notifyDataSetChanged()
        }

        override fun getCount() = rows.size
        override fun getItem(p: Int): Row = rows[p]
        override fun getItemId(p: Int) = p.toLong()

        override fun getView(p: Int, cv: View?, parent: ViewGroup): View {
            val r = rows[p]
            val e = r.e
            val holder = (cv as? FrameLayout) ?: FrameLayout(this@MainActivity).apply {
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply { cornerRadius = 10 * dp; setColor(Color.WHITE) }
                    addView(text("", 15f, true, GRAY).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(px(26), ViewGroup.LayoutParams.WRAP_CONTENT))
                    addView(LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(text("", 16f, true))
                        addView(text("", 12f, color = GRAY))
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(text("", 11f, true, 0xFFB45309.toInt()).apply { setPadding(px(6), 0, px(6), 0) })
                    addView(text("⋯", 22f, true, GRAY).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(px(48), px(44)))
                })
            }
            val card = holder.getChildAt(0) as LinearLayout
            holder.setPadding(px(10 + 18 * r.depth), px(3), px(10), px(3))
            card.setPadding(px(4), px(8), 0, px(8))
            val arrow = card.getChildAt(0) as TextView
            val col = card.getChildAt(1) as LinearLayout
            val tag = card.getChildAt(2) as TextView
            val more = card.getChildAt(3) as TextView
            arrow.text = if (r.hasKids) (if (e.id in expanded) "▾" else "▸") else ""
            val title = col.getChildAt(0) as TextView
            title.text = e.name
            title.textSize = if (r.depth == 0 && r.path == null) 17f else 15.5f
            val sub = col.getChildAt(1) as TextView
            val creds = e.user.isNotEmpty() || e.pw.isNotEmpty()
            val subText = listOfNotNull(r.path?.takeIf { it.isNotEmpty() }, if (creds) "🔑 아이디·비번 있음" else null).joinToString("  ·  ")
            sub.text = subText
            sub.visibility = if (subText.isEmpty()) View.GONE else View.VISIBLE
            tag.text = if (e.test) "시험" else ""
            more.setOnClickListener { showDetail(e) }
            return holder
        }
    }

    private fun onRowClick(r: Row) {
        if (r.hasKids && query.isBlank()) {
            if (!expanded.remove(r.e.id)) expanded += r.e.id
            listAdapter?.refresh()
        } else showDetail(r.e)
    }

    private fun showMenu(anchor: View) {
        val m = PopupMenu(this, anchor)
        m.menu.add(0, 1, 0, "엑셀로 내려받기 (백업)")
        m.menu.add(0, 2, 0, "엑셀 올리기 (목록 바꾸기)")
        m.menu.add(0, 3, 0, "마스터 비밀번호 바꾸기")
        if (bioAvailable()) m.menu.add(0, 4, 0, if (vault.hasBio) "지문으로 열기 끄기" else "지문으로 열기 켜기")
        m.menu.add(0, 6, 0, "시험용 가짜 데이터 넣기")
        if (vault.items.any { it.test }) m.menu.add(0, 7, 0, "시험용 가짜 데이터 지우기")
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
                6 -> askTestData()
                7 -> askRemoveTest()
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

    /** 가려 둔 값. 누르면 이 창을 닫을 때까지 보인다. */
    private fun secret(label: String, value: String): TextView {
        val t = text(if (value.isEmpty()) "(없음)" else "●●●●●●  (누르면 보여요)", 18f)
        if (value.isNotEmpty()) t.setOnClickListener { t.text = value; t.setTextIsSelectable(false) }
        return t
    }

    private fun showDetail(e: Entry) {
        val t = Tree()
        val up = t.chain(e).dropLast(1).joinToString(" > ") { it.name }
        val c = column(20)
        if (up.isNotEmpty()) c.add(text(up, 13f, color = BLUE), 0)
        c.add(text(e.name + if (e.test) "  (시험)" else "", 20f, true), 2)
        val creds = e.user.isNotEmpty() || e.pw.isNotEmpty()
        if (creds) {
            c.add(text("아이디", 13f, color = GRAY), 16)
            c.add(secret("아이디", e.user), 2)
            c.add(text("비밀번호", 13f, color = GRAY), 12)
            c.add(secret("비밀번호", e.pw), 2)
        }
        if (e.memo.isNotBlank()) {
            c.add(text("메모", 13f, color = GRAY), 12)
            c.add(text(e.memo, 15f), 2)
        }
        if (creds) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val idBtn = button("아이디 입력", true) { sendEntry(e.user, "tab", "아이디") }.apply { isEnabled = e.user.isNotEmpty(); alpha = if (isEnabled) 1f else .4f }
            val pwBtn = button("비번 입력", true) { sendEntry(e.pw, null, "비번") }.apply { isEnabled = e.pw.isNotEmpty(); alpha = if (isEnabled) 1f else .4f }
            row.addView(idBtn, LinearLayout.LayoutParams(0, px(56), 1f).apply { rightMargin = px(6) })
            row.addView(pwBtn, LinearLayout.LayoutParams(0, px(56), 1f).apply { leftMargin = px(6) })
            c.add(row, 22)
            c.add(text("아이디는 입력 뒤 Tab까지 눌러요. 엔터는 직접 눌러 주세요.", 13f, color = GRAY), 8)
        } else {
            c.add(text("아이디·비번이 없는 칸이에요. 고치기에서 넣을 수 있어요.", 13f, color = GRAY), 14)
        }
        val st = text("", 14f, color = GRAY)
        detailStatus = st
        c.add(st, 10)
        val stop = button("멈춤") { box.abort() }.apply { visibility = View.GONE }
        stopBtn = stop
        c.add(stop, 4)

        lateinit var d: AlertDialog
        val acts = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        acts.addView(button("하위 추가") { d.dismiss(); showEdit(null, e.id) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        acts.addView(button("고치기") { d.dismiss(); showEdit(e, e.parent) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        acts.addView(button("지우기") { d.dismiss(); confirmDelete(e) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        c.add(acts, 16)

        d = AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(c) })
            .setPositiveButton("닫기", null)
            .create()
        d.setOnDismissListener { detailStatus = null; stopBtn = null }
        d.show()
        dialog = d
        if (creds) setDetailStatus(if (box.ready) "" else "상자와 연결이 안 돼 있어요")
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
        val under = Tree().below(e)
        val msg = "'${e.name}' 을(를) 지울까요?" + if (under.isNotEmpty()) "\n아래 칸 ${under.size}개도 같이 지워져요." else ""
        dialog = AlertDialog.Builder(this).setMessage(msg)
            .setPositiveButton("지우기") { _, _ ->
                val gone = (under.map { it.id } + e.id).toHashSet()
                vault.items.removeAll { it.id in gone }; vault.save(); listAdapter?.refresh()
            }
            .setNegativeButton("취소", null).show()
    }

    /** e 가 null 이면 parent 아래에 새 칸(parent 도 null 이면 새 현장). */
    private fun showEdit(e: Entry?, parent: String?) {
        val t = Tree()
        val up = parent?.let { t.byId[it] }?.let { t.path(it) } ?: ""
        val c = column(20)
        if (up.isNotEmpty()) c.add(text("$up  아래", 13f, color = BLUE), 0)
        val name = field(if (parent == null) "현장 이름 (예: 양주)" else "이름 (예: 녹취 서버)").apply { setText(e?.name ?: "") }
        val user = field("아이디 (없어도 돼요)").apply {
            setText(e?.user ?: "")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val pw = field("비밀번호 (없어도 돼요)", true).apply { setText(e?.pw ?: "") }
        val show = CheckBox(this).apply {
            text = "비밀번호 보이기"
            setOnCheckedChangeListener { _, on ->
                pw.inputType = InputType.TYPE_CLASS_TEXT or
                    if (on) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD
                pw.setSelection(pw.text.length)
            }
        }
        val memo = field("메모 (선택)").apply { setText(e?.memo ?: "") }
        c.add(name); c.add(user); c.add(pw); c.add(show, 0); c.add(memo)
        val title = when {
            e != null -> "고치기"
            parent == null -> "새 현장"
            else -> "새 하위 칸"
        }
        val d = AlertDialog.Builder(this).setTitle(title).setView(ScrollView(this).apply { addView(c) })
            .setPositiveButton("저장", null).setNegativeButton("취소", null).create()
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val n = name.text.toString().trim()
                val u = user.text.toString()
                val p = pw.text.toString()
                val bad = Box.badChar(u) ?: Box.badChar(p)
                when {
                    n.isEmpty() -> toast("이름을 넣어 주세요")
                    bad != null -> toast("아이디·비밀번호에 '$bad' 글자는 넣을 수 없어요(영문·숫자·기호만)")
                    u.length > 512 || p.length > 512 -> toast("512자보다 길어요")
                    else -> {
                        if (e == null) {
                            vault.items += Entry(parent = parent, name = n, user = u, pw = p, memo = memo.text.toString().trim())
                            if (parent != null) expanded += parent
                        } else {
                            e.name = n; e.user = u; e.pw = p; e.memo = memo.text.toString().trim()
                        }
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

    // ================= 시험용 가짜 데이터 =================

    private fun askTestData() {
        val have = vault.items.count { it.test }
        val msg = "현장 5곳 × 하위 15개 × 그 아래 5개, 모두 455칸을 지어낸 값으로 넣어요. " +
            "'시험' 표시가 붙고, 메뉴의 '시험용 가짜 데이터 지우기'로 한 번에 지울 수 있어요." +
            if (have > 0) "\n\n지금 있는 가짜 데이터 ${have}칸은 지우고 새로 넣어요." else ""
        dialog = AlertDialog.Builder(this).setTitle("시험용 가짜 데이터 넣기").setMessage(msg)
            .setPositiveButton("넣기") { _, _ ->
                removeTest()
                vault.items.addAll(TestData.make())
                vault.save(); listAdapter?.refresh()
                toast("가짜 데이터 455칸을 넣었어요")
            }
            .setNegativeButton("취소", null).show()
    }

    private fun askRemoveTest() {
        val have = vault.items.count { it.test }
        if (have == 0) { toast("가짜 데이터가 없어요"); return }
        dialog = AlertDialog.Builder(this).setTitle("시험용 가짜 데이터 지우기")
            .setMessage("'시험' 표시가 붙은 ${have}칸(그 아래 칸 포함)을 지울까요? 진짜 목록은 그대로예요.")
            .setPositiveButton("지우기") { _, _ -> val n = removeTest(); vault.save(); listAdapter?.refresh(); toast("${n}칸을 지웠어요") }
            .setNegativeButton("취소", null).show()
    }

    private fun removeTest(): Int {
        val t = Tree()
        val gone = HashSet<String>()
        for (e in vault.items) if (e.test) { gone += e.id; t.below(e).forEach { gone += it.id } }
        vault.items.removeAll { it.id in gone }
        return gone.size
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

    private val header = arrayOf("경로", "아이디", "비번", "메모", "시험")

    private fun startExport() {
        askPassword("엑셀로 내려받기", "마스터 비밀번호를 넣어 주세요. 파일도 이 비밀번호로 잠겨요(엑셀에서 열 때 입력).") { pw ->
            work("파일 만드는 중…", {
                if (!vault.checkPw(pw)) throw OfficeCrypto.WrongPassword()
                val rows = mutableListOf(header)
                val t = Tree()
                t.all().forEach { rows.add(arrayOf(t.path(it), it.user, it.pw, it.memo, if (it.test) "Y" else "")) }
                OfficeCrypto.encrypt(Xlsx.write(rows, "비번", intArrayOf(44, 20, 20, 30, 6)), pw)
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
            r.onSuccess { toast("${list.size}칸을 복원했어요"); afterCreate() }
                .onFailure { toast("복원하지 못했어요: ${it.message}") }
        }
    }

    private fun confirmReplace(list: List<Entry>) {
        val bad = list.count { Box.badChar(it.user) != null || Box.badChar(it.pw) != null }
        val msg = "지금 목록 ${vault.items.size}칸을 파일의 ${list.size}칸으로 바꿀까요? 지금 목록은 지워져요." +
            if (bad > 0) "\n\n$bad 개는 한글 같은 칠 수 없는 글자가 있어 입력이 안 될 수 있어요." else ""
        dialog = AlertDialog.Builder(this).setTitle("엑셀 올리기").setMessage(msg)
            .setPositiveButton("바꾸기") { _, _ ->
                vault.items.clear(); vault.items.addAll(list); vault.save(); listAdapter?.refresh()
                expanded.clear(); toast("${list.size}칸으로 바꿨어요")
            }
            .setNegativeButton("취소", null).show()
    }

    /**
     * 엑셀 줄 → 나무 목록. 첫 줄 머리글을 알아본다.
     * 1.1 형식: 경로("양주 > 녹취 서버 > 녹취"), 아이디, 비번, 메모, 시험.
     * 1.0 형식: 현장, 항목, 아이디, 비번, 메모 → 경로 = 현장 > 항목.
     * 머리글이 없으면 A~E 를 1.1 형식 순서로 본다.
     */
    private fun parse(rows: List<Array<String>>): List<Entry> {
        if (rows.isEmpty()) return emptyList()
        val names = listOf(
            listOf("경로", "위치", "path"),
            listOf("현장", "사이트", "site"),
            listOf("항목", "이름", "서버", "name"),
            listOf("아이디", "id", "계정", "user", "사용자"),
            listOf("비번", "비밀번호", "암호", "pw", "password"),
            listOf("메모", "비고", "memo", "note"),
            listOf("시험", "test"),
        )
        val first = rows[0].map { it.trim().lowercase().replace(" ", "") }
        val idx = IntArray(names.size) { k -> first.indexOfFirst { h -> names[k].any { h == it } } }
        val hasHeader = idx.count { it >= 0 } >= 2
        if (!hasHeader) { idx.fill(-1); idx[0] = 0; idx[3] = 1; idx[4] = 2; idx[5] = 3; idx[6] = 4 }
        val out = ArrayList<Entry>()
        val find = HashMap<String, Entry>()   // "부모id/이름" → 칸
        fun node(parent: Entry?, name: String, test: Boolean): Entry {
            val key = (parent?.id ?: "") + "/" + name
            return find.getOrPut(key) { Entry(parent = parent?.id, name = name, test = test).also { out += it } }
        }
        for (r in rows.drop(if (hasHeader) 1 else 0)) {
            fun col(k: Int) = idx[k].let { if (it in r.indices) r[it] else "" }
            val parts = (if (idx[0] >= 0) col(0).split(">") else listOf(col(1), col(2)))
                .map { it.trim() }.filter { it.isNotEmpty() }
            val user = col(3); val pw = col(4); val memo = col(5).trim()
            val test = col(6).trim().lowercase().let { it == "y" || it == "o" || it == "1" || it == "예" }
            if (parts.isEmpty()) {
                if (user.isEmpty() && pw.isEmpty()) continue
            }
            val path = parts.ifEmpty { listOf(user.ifEmpty { "이름 없음" }) }
            var parent: Entry? = null
            for (n in path.dropLast(1)) parent = node(parent, n, test)
            var last = node(parent, path.last(), test)
            if ((last.user.isNotEmpty() || last.pw.isNotEmpty()) && (user.isNotEmpty() || pw.isNotEmpty())) {
                // 같은 경로가 또 나오면 이름이 같은 칸을 하나 더 만든다
                last = Entry(parent = parent?.id, name = path.last(), test = test).also { out += it }
            }
            if (user.isNotEmpty()) last.user = user
            if (pw.isNotEmpty()) last.pw = pw
            if (memo.isNotEmpty()) last.memo = memo
            if (test) last.test = true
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
