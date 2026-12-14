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

    // 목록 화면일 때만 뒤로가기로 검색 지우기·한 단계씩 접기를 한다
    private var onMain = false
    private var mainList: ListView? = null
    private var searchBox: EditText? = null

    private val dp get() = resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()

    // ================= 생명 주기 =================

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        vault = Vault(this)
        vault.onSaved = { main.post { markDirty() } }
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
        if (syncUrl.isNotEmpty() && prefs.getBoolean("sync_dirty", false)) {
            main.removeCallbacks(syncRun); main.postDelayed(syncRun, 3_000)
        }
    }

    override fun onStop() {
        super.onStop()
        stoppedAt = SystemClock.elapsedRealtime()
        main.postDelayed(stopBox, 60_000)
        // 앱을 내리면 기다리지 않고 바로 올린다
        if (prefs.getBoolean("sync_dirty", false)) syncNow(false)
    }

    /**
     * 뒤로가기 = 한 단계 앞으로. 목록 화면에서는 검색 글자 지우기 → 펼친 칸을 안쪽부터 하나씩 접기,
     * 다 접힌 맨 위에서만 앱을 닫는다. 창(상세·고치기 등)은 창이 먼저 닫히고, 상세에서 연 창은 상세로 돌아간다.
     */
    @Deprecated("old api")
    override fun onBackPressed() {
        if (onMain && vault.unlocked) {
            if (query.isNotEmpty()) { searchBox?.setText(""); return }
            if (collapseOne()) return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    /** 펼쳐진 칸 중 가장 안쪽 하나를 접는다. 접을 게 없으면 false. */
    private fun collapseOne(): Boolean {
        if (expanded.isEmpty()) return false
        val t = Tree()
        val deepest = expanded.mapNotNull { t.byId[it] }.maxByOrNull { t.chain(it).size }
        if (deepest == null) { expanded.clear(); return false }
        expanded.remove(deepest.id)
        t.below(deepest).forEach { expanded.remove(it.id) }
        val ad = listAdapter ?: return true
        ad.refresh()
        val lv = mainList ?: return true
        val i = ad.indexOf(deepest.id)
        if (i >= 0 && (i < lv.firstVisiblePosition || i > lv.lastVisiblePosition)) lv.setSelection(i)
        return true
    }

    /** 상세 창에서 연 창을 취소·뒤로가기로 닫으면 그 상세 창으로 돌아간다. */
    private fun backToDetail(from: Entry?) {
        if (from == null) return
        main.post {
            if (vault.unlocked && onMain && dialog?.isShowing != true && vault.items.any { it.id == from.id }) showDetail(from)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacks(stopBox)
        box.stop()
    }

    private fun showStart() {
        closeDialog()
        onMain = false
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
        onMain = false
        val c = column(24)
        c.add(text("현장 메모", 26f, true), 24)
        c.add(text("처음 한 번, 이 앱을 여는 마스터 비밀번호를 정해 주세요. 엑셀 내려받기·백업 파일의 열기 암호도 이 비밀번호예요.", 15f, color = GRAY), 12)
        val p1 = field("마스터 비밀번호 (길게, 문장도 돼요)", true)
        val p2 = field("한 번 더", true)
        c.add(p1, 20); c.add(p2)
        c.add(button("새로 시작", true) {
            val a = p1.text.toString()
            when {
                a.length < 4 -> toast("4자 이상으로 정해 주세요")
                a.length > MAX_PW -> toast("${MAX_PW}자까지 돼요")
                a != p2.text.toString() -> toast("두 번 넣은 비밀번호가 달라요")
                else -> work("만드는 중…", { vault.create(a, emptyList()) }) { r ->
                    r.onSuccess { afterCreate() }.onFailure { toast("만들지 못했어요: ${it.message}") }
                }
            }
        }, 16)
        c.add(text("다른 폰에서 쓰던 백업이 있으면", 14f, color = GRAY), 32)
        c.add(button("드라이브 백업에서 복원") { setupFromDrive() }, 6)
        c.add(button("엑셀 파일에서 복원") { pick("restore") }, 6)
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
        onMain = false
        val c = column(24)
        c.add(text("현장 메모", 26f, true), 40)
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
        prompt("현장 메모 열기", c) { done ->
            if (vault.finishUnlock(done)) showMain() else toast("열지 못했어요. 마스터 비밀번호로 열어 주세요")
        }
    }

    // ================= 목록 화면 =================

    private fun showMain() {
        closeDialog()
        onMain = true
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFFF5F7FA.toInt()) }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(16), px(12), px(8), px(4))
        }
        bar.addView(text("현장 메모", 20f, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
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
        searchBox = search
        root.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(px(12), px(6), px(12), px(6))
        })

        val frame = FrameLayout(this)
        val lv = ListView(this).apply { divider = null; clipToPadding = false; setPadding(0, 0, 0, px(90)) }
        val ad = EntryAdapter()
        listAdapter = ad
        mainList = lv
        lv.adapter = ad
        lv.setOnItemClickListener { _, _, pos, _ -> onRowClick(ad.getItem(pos)) }
        // 길게 누르면 그 칸 창(하위 추가·고치기·지우기)
        lv.setOnItemLongClickListener { _, _, pos, _ -> showDetail(ad.getItem(pos).e); true }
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

    /**
     * 목록 한 줄. self 는 펼친 칸 바로 아래에 보이는 "그 칸 자신의 아이디·비번" 줄.
     * guides[i] 는 i 단계 세로줄을 이 줄에서도 이어 그릴지, last 는 형제 중 마지막인지(└ 모양).
     */
    private class Row(
        val e: Entry, val depth: Int, val hasKids: Boolean, val path: String?,
        val self: Boolean = false, val guides: BooleanArray = BooleanArray(0), val last: Boolean = true,
    )

    private inner class EntryAdapter : BaseAdapter() {
        private var rows: List<Row> = emptyList()

        fun refresh() {
            val t = Tree()
            val q = query.trim().lowercase()
            val out = ArrayList<Row>()
            if (q.isEmpty()) {
                fun walk(id: String?, depth: Int, guides: BooleanArray) {
                    val kids = t.children(id)
                    val owner = id?.let { t.byId[it] }
                    val selfRow = owner != null && (owner.user.isNotEmpty() || owner.pw.isNotEmpty())
                    if (selfRow) out += Row(owner!!, depth, false, null, true, guides, kids.isEmpty())
                    kids.forEachIndexed { i, c ->
                        val k = t.children(c.id).isNotEmpty()
                        val last = i == kids.lastIndex
                        out += Row(c, depth, k, null, false, guides, last)
                        if (k && c.id in expanded) walk(c.id, depth + 1, if (depth > 0) guides + !last else guides)
                    }
                }
                walk(null, 0, BooleanArray(0))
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

        fun indexOf(id: String) = rows.indexOfFirst { it.e.id == id && !it.self }

        override fun getCount() = rows.size
        override fun getItem(p: Int): Row = rows[p]
        override fun getItemId(p: Int) = p.toLong()

        override fun getView(p: Int, cv: View?, parent: ViewGroup): View {
            val r = rows[p]
            val e = r.e
            val holder = (cv as? TreeRow) ?: TreeRow().apply {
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
                })
            }
            holder.row = r
            holder.invalidate()
            val card = holder.getChildAt(0) as LinearLayout
            holder.setPadding(px(10 + INDENT * r.depth), px(3), px(10), px(3))
            card.setPadding(px(4), px(if (r.self) 8 else 12), px(10), px(if (r.self) 8 else 12))
            (card.background as GradientDrawable).setColor(Color.WHITE)
            val arrow = card.getChildAt(0) as TextView
            val col = card.getChildAt(1) as LinearLayout
            val tag = card.getChildAt(2) as TextView
            arrow.text = when {
                r.self -> "•"
                r.hasKids -> if (e.id in expanded) "▾" else "▸"
                else -> ""
            }
            val title = col.getChildAt(0) as TextView
            title.text = e.name
            title.textSize = when {
                r.self -> 14.5f
                r.depth == 0 && r.path == null -> 17f
                else -> 15.5f
            }
            title.typeface = if (r.self) Typeface.DEFAULT else Typeface.DEFAULT_BOLD
            val sub = col.getChildAt(1) as TextView
            val subText = r.path ?: ""
            sub.text = subText
            sub.visibility = if (subText.isEmpty()) View.GONE else View.VISIBLE
            tag.text = ""
            return holder
        }
    }

    /** 파일 탐색기처럼 위 칸에서 아래 칸으로 이어지는 선을 그리는 줄. */
    private inner class TreeRow : FrameLayout(this@MainActivity) {
        var row: Row? = null
        private val line = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFB8C2CF.toInt(); strokeWidth = 1.5f * dp; style = android.graphics.Paint.Style.STROKE
        }

        init { setWillNotDraw(false) }

        override fun onDraw(c: android.graphics.Canvas) {
            super.onDraw(c)
            val r = row ?: return
            if (r.depth == 0) return
            val h = height.toFloat()
            val mid = h / 2f
            fun colX(i: Int) = (10 + INDENT * i + 17) * dp
            for (i in 0 until r.depth - 1) {
                if (i < r.guides.size && r.guides[i]) c.drawLine(colX(i), 0f, colX(i), h, line)
            }
            val x = colX(r.depth - 1)
            c.drawLine(x, 0f, x, if (r.last) mid else h, line)
            c.drawLine(x, mid, (10 + INDENT * r.depth) * dp, mid, line)
        }
    }

    private fun onRowClick(r: Row) {
        if (!r.self && r.hasKids && query.isBlank()) {
            if (!expanded.remove(r.e.id)) {
                // 한 번에 하나만 펼침: 같은 단계에서 펼쳐져 있던 칸(과 그 아래)은 접는다
                val t = Tree()
                for (sib in t.children(r.e.parent?.takeIf { t.byId.containsKey(it) })) {
                    if (sib.id != r.e.id && expanded.remove(sib.id)) t.below(sib).forEach { expanded.remove(it.id) }
                }
                expanded += r.e.id
            } else {
                Tree().below(r.e).forEach { expanded.remove(it.id) }
            }
            listAdapter?.refresh()
        } else showDetail(r.e)
    }

    private fun showMenu(anchor: View) {
        val m = PopupMenu(this, anchor)
        m.menu.add(0, 1, 0, "엑셀로 내려받기 (백업)")
        m.menu.add(0, 2, 0, "엑셀 올리기 (목록 바꾸기)")
        m.menu.add(0, 8, 0, if (syncUrl.isEmpty()) "드라이브 자동 백업 켜기" else "드라이브 자동 백업 (켜짐)")
        if (syncUrl.isNotEmpty()) m.menu.add(0, 9, 0, "드라이브 백업에서 되돌리기")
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
                8 -> showSyncSettings()
                9 -> restoreFromDrive()
            }
            true
        }
        m.show()
    }

    private fun changeMaster() {
        val c = column(20)
        val o = field("지금 비밀번호", true)
        val n1 = field("새 비밀번호 (길게, 문장도 돼요)", true)
        val n2 = field("새 비밀번호 한 번 더", true)
        c.add(o, 0); c.add(n1); c.add(n2)
        c.add(text(if (syncUrl.isNotEmpty()) "드라이브 백업도 새 비밀번호로 바꿔요. 예전에 폰으로 내려받은 엑셀 파일은 예전 비밀번호로 열려요."
            else "예전에 내려받은 엑셀 파일은 예전 비밀번호로 열려요.", 13f, color = GRAY), 10)
        dialog = AlertDialog.Builder(this).setTitle("마스터 비밀번호 바꾸기").setView(c)
            .setPositiveButton("바꾸기") { _, _ ->
                val a = n1.text.toString()
                when {
                    a.length < 4 -> toast("4자 이상으로 정해 주세요")
                    a.length > MAX_PW -> toast("${MAX_PW}자까지 돼요")
                    a != n2.text.toString() -> toast("새 비밀번호 두 개가 달라요")
                    else -> {
                        val old = o.text.toString()
                        work("바꾸는 중…", { vault.changePw(old, a) }) { r ->
                            if (r.getOrNull() == true) {
                                toast("바꿨어요")
                                if (old != a) rekeyDrive(old, a)
                            } else toast("지금 비밀번호가 맞지 않아요")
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
        c.add(text(e.name, 20f, true), 2)
        val creds = e.user.isNotEmpty() || e.pw.isNotEmpty()
        if (creds) {
            c.add(text("아이디", 13f, color = GRAY), 16)
            c.add(text(e.user.ifEmpty { "(없음)" }, 18f), 2)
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
        acts.addView(button("하위 추가") { d.dismiss(); showEdit(null, e.id, e) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        acts.addView(button("고치기") { d.dismiss(); showEdit(e, e.parent, e) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        acts.addView(button("지우기") { d.dismiss(); confirmDelete(e, e) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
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

    private fun confirmDelete(e: Entry, from: Entry? = null) {
        val under = Tree().below(e)
        val msg = "'${e.name}' 을(를) 지울까요?" + if (under.isNotEmpty()) "\n아래 칸 ${under.size}개도 같이 지워져요." else ""
        var done = false
        val d = AlertDialog.Builder(this).setMessage(msg)
            .setPositiveButton("지우기") { _, _ ->
                done = true
                val gone = (under.map { it.id } + e.id).toHashSet()
                vault.items.removeAll { it.id in gone }; vault.save(); listAdapter?.refresh()
            }
            .setNegativeButton("취소", null).create()
        d.setOnDismissListener { if (!done) backToDetail(from) }
        d.show()
        dialog = d
    }

    /** e 가 null 이면 parent 아래에 새 칸(parent 도 null 이면 새 현장). */
    private fun showEdit(e: Entry?, parent: String?, from: Entry? = null) {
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
        var saved = false
        val d = AlertDialog.Builder(this).setTitle(title).setView(ScrollView(this).apply { addView(c) })
            .setPositiveButton("저장", null).setNegativeButton("취소", null).create()
        d.setOnDismissListener { if (!saved) backToDetail(from) }
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val n = name.text.toString().trim()
                val u = user.text.toString()
                val p = pw.text.toString()
                val bad = Box.badChar(u) ?: Box.badChar(p)
                when {
                    n.isEmpty() -> toast("이름을 넣어 주세요")
                    u.length > 512 || p.length > 512 -> toast("512자보다 길어요")
                    else -> {
                        saved = true
                        // 한글 등도 저장은 한다. 상자로 칠 때만 막힌다.
                        if (bad != null) toast("저장했어요. '$bad' 같은 글자는 상자로 칠 수 없어요(영문·숫자·기호만)")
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
            "메뉴의 '시험용 가짜 데이터 지우기'로 가짜 데이터만 한 번에 지울 수 있어요." +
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
            .setMessage("가짜 데이터 ${have}칸(그 아래 칸 포함)을 지울까요? 진짜 목록은 그대로예요.")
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

    // ================= 드라이브 자동 백업 =================
    // 바뀔 때마다 20초 뒤(앱을 내리면 바로) 드라이브 "현장 메모 백업" 폴더에 날짜 붙은 새 파일로 올린다.
    // 30일 지난 파일은 앱스 스크립트가 지운다. 파일은 마스터 비밀번호로 잠긴 금고 그대로다.

    private val syncUrl get() = prefs.getString("sync_url", "") ?: ""
    @Volatile private var syncing = false
    private var saveGen = 0
    private val syncRun = Runnable { syncNow(false) }

    private fun markDirty() {
        saveGen++
        prefs.edit().putBoolean("sync_dirty", true).apply()
        if (syncUrl.isEmpty()) return
        main.removeCallbacks(syncRun)
        main.postDelayed(syncRun, SYNC_DELAY_MS)
    }

    /** 바뀐 게 있으면(또는 force) 지금 올린다. 화면 스레드에서 부른다. */
    private fun syncNow(force: Boolean, done: ((String?) -> Unit)? = null) {
        main.removeCallbacks(syncRun)
        val url = syncUrl
        if (url.isEmpty() || syncing || (!force && !prefs.getBoolean("sync_dirty", false))) { done?.invoke(null); return }
        val blob = vault.exportBlob() ?: run { done?.invoke(null); return }
        val gen = saveGen
        val name = "현장메모_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.KOREA).format(Date()) + ".bak"
        syncing = true
        Thread {
            val err = try { Sync.save(url, name, blob); null } catch (e: Exception) { e.message ?: "실패" }
            main.post {
                syncing = false
                val ed = prefs.edit()
                if (err == null) {
                    ed.putLong("sync_last", System.currentTimeMillis()).putString("sync_err", "")
                    if (gen == saveGen) ed.putBoolean("sync_dirty", false)
                } else {
                    ed.putString("sync_err", err).putLong("sync_err_at", System.currentTimeMillis())
                    main.postDelayed(syncRun, SYNC_RETRY_MS)
                }
                ed.apply()
                if (err == null && gen != saveGen) main.postDelayed(syncRun, SYNC_DELAY_MS)
                done?.invoke(err)
            }
        }.start()
    }

    private fun fmtTime(t: Long) = SimpleDateFormat("M월 d일 a h:mm", Locale.KOREA).format(Date(t))

    private fun syncStatus(): String {
        if (syncUrl.isEmpty()) return "꺼져 있어요"
        val last = prefs.getLong("sync_last", 0)
        val err = prefs.getString("sync_err", "") ?: ""
        val sb = StringBuilder("켜져 있어요")
        sb.append(if (last > 0) "\n마지막 백업: ${fmtTime(last)}" else "\n아직 올린 백업이 없어요")
        if (err.isNotEmpty()) sb.append("\n최근 실패: $err (${fmtTime(prefs.getLong("sync_err_at", 0))}), 다시 시도해요")
        else if (prefs.getBoolean("sync_dirty", false)) sb.append("\n올릴 변경이 남아 있어요")
        return sb.toString()
    }

    private fun showSyncSettings() {
        val c = column(20)
        val st = text(syncStatus(), 14f, color = GRAY)
        c.add(st, 0)
        c.add(text("바뀔 때마다 드라이브 '현장 메모 백업' 폴더에 날짜별로 따로 저장하고, 30일 지난 것은 지워요. 파일은 마스터 비밀번호로 잠겨 있어요.", 13f, color = GRAY), 10)
        val f = field("앱스 스크립트 웹 앱 주소 (https://script.google.com/…/exec)")
        f.setText(syncUrl)
        c.add(f, 12)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        row.addView(button("지금 백업") {
            if (syncUrl.isEmpty()) { toast("먼저 주소를 넣고 저장해 주세요"); return@button }
            st.text = "올리는 중…"
            syncNow(true) { err -> st.text = syncStatus(); toast(if (err == null) "올렸어요" else "못 올렸어요: $err") }
        }, lp)
        if (syncUrl.isNotEmpty()) row.addView(button("끄기") {
            prefs.edit().remove("sync_url").remove("sync_err").apply()
            main.removeCallbacks(syncRun)
            closeDialog(); toast("드라이브 자동 백업을 껐어요. 드라이브에 있는 백업은 그대로 있어요")
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = px(8) })
        c.add(row, 12)
        val d = AlertDialog.Builder(this).setTitle("드라이브 자동 백업").setView(ScrollView(this).apply { addView(c) })
            .setPositiveButton("저장", null).setNegativeButton("닫기", null).create()
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val u = f.text.toString().trim()
                if (!Sync.validUrl(u)) { toast("https://script.google.com/ 으로 시작하는 웹 앱 주소를 넣어 주세요"); return@setOnClickListener }
                work("연결 확인 중…", { Sync.list(u) }) { r ->
                    r.onSuccess { files ->
                        prefs.edit().putString("sync_url", u).putString("sync_err", "").apply()
                        d.dismiss()
                        toast("연결됐어요 (드라이브 백업 ${files.size}개). 지금 목록을 바로 올려요")
                        syncNow(true)
                    }.onFailure { toast("연결하지 못했어요: ${it.message}") }
                }
            }
        }
        d.show()
        dialog = d
    }

    /** 드라이브 백업 목록을 받아 하나 고르게 한다. */
    private fun chooseBackup(url: String, title: String, picked: (Sync.Item) -> Unit) {
        work("백업 목록 받는 중…", { Sync.list(url) }) { r ->
            r.onSuccess { files ->
                if (files.isEmpty()) { toast("드라이브에 백업이 아직 없어요"); return@onSuccess }
                val labels = files.map { f ->
                    (if (f.time > 0) SimpleDateFormat("yyyy-MM-dd (E) HH:mm:ss", Locale.KOREA).format(Date(f.time)) else f.name) +
                        "   " + (f.size / 1024 + 1) + "KB"
                }.toTypedArray()
                dialog = AlertDialog.Builder(this).setTitle(title)
                    .setItems(labels) { _, i -> picked(files[i]) }
                    .setNegativeButton("취소", null).show()
            }.onFailure { toast("목록을 받지 못했어요: ${it.message}") }
        }
    }

    /** 고른 백업을 받아 그 백업의 비밀번호로 연다. */
    private fun openBackup(url: String, item: Sync.Item, msg: String, opened: (List<Entry>, String) -> Unit) {
        work("백업 받는 중…", { Sync.get(url, item.id) }) { r ->
            r.onSuccess { blob ->
                askPassword("백업 열기", msg) { pw ->
                    work("여는 중…", { vault.openBlob(blob, pw) }) { r2 ->
                        r2.onSuccess { opened(it, pw) }
                            .onFailure { toast(if (it is Vault.WrongBackupPw) "비밀번호가 맞지 않아요" else (it.message ?: "열지 못했어요")) }
                    }
                }
            }.onFailure { toast("받지 못했어요: ${it.message}") }
        }
    }

    private fun backupLabel(item: Sync.Item) =
        if (item.time > 0) SimpleDateFormat("M월 d일 a h:mm", Locale.KOREA).format(Date(item.time)) else item.name

    /** 목록 화면 메뉴: 드라이브의 예전 백업으로 되돌리기. 마스터 비밀번호는 지금 것 그대로. */
    private fun restoreFromDrive() {
        val url = syncUrl
        chooseBackup(url, "어느 때로 되돌릴까요?") { item ->
            openBackup(url, item, "그 백업을 만들 때의 마스터 비밀번호를 넣어 주세요.") { list, _ ->
                dialog = AlertDialog.Builder(this).setTitle("되돌리기")
                    .setMessage("${backupLabel(item)} 백업(${list.size}칸)으로 바꿀까요? 지금 목록 ${vault.items.size}칸은 바뀌기 전 모습으로 드라이브에 따로 남아 있어요.")
                    .setPositiveButton("되돌리기") { _, _ ->
                        // 지금 모습이 드라이브에 없을 수 있으니 먼저 올려 둔다
                        if (prefs.getBoolean("sync_dirty", false)) syncNow(false)
                        vault.replaceAll(list); expanded.clear(); listAdapter?.refresh()
                        toast("${backupLabel(item)} 백업으로 되돌렸어요")
                    }
                    .setNegativeButton("취소", null).show()
            }
        }
    }

    /** 처음 설정 화면: 드라이브 백업에서 복원. 그 백업의 비밀번호가 이 폰의 마스터 비밀번호가 된다. */
    private fun setupFromDrive() {
        val c = column(20)
        c.add(text("쓰던 앱스 스크립트 웹 앱 주소를 넣어 주세요.", 14f, color = GRAY), 0)
        val f = field("https://script.google.com/…/exec")
        f.setText(syncUrl)
        c.add(f)
        dialog = AlertDialog.Builder(this).setTitle("드라이브 백업에서 복원").setView(c)
            .setPositiveButton("다음") { _, _ ->
                val u = f.text.toString().trim()
                if (!Sync.validUrl(u)) { toast("https://script.google.com/ 으로 시작하는 주소를 넣어 주세요"); return@setPositiveButton }
                chooseBackup(u, "어느 백업으로 복원할까요?") { item ->
                    openBackup(u, item, "그 백업의 마스터 비밀번호를 넣어 주세요. 이 폰의 마스터 비밀번호도 이것으로 정해져요.") { list, pw ->
                        prefs.edit().putString("sync_url", u).apply()
                        restoreWith(list, pw)
                    }
                }
            }
            .setNegativeButton("취소", null).show()
    }

    /** 마스터 비밀번호를 바꾼 뒤: 드라이브의 예전 백업들도 새 비밀번호로 다시 잠근다. */
    private fun rekeyDrive(old: String, new: String) {
        val url = syncUrl
        if (url.isEmpty()) return
        Thread {
            var done = 0; var skip = 0
            val err = try {
                for (f in Sync.list(url)) {
                    val blob = try { Sync.get(url, f.id) } catch (e: Exception) { skip++; continue }
                    val nb = try { vault.rewrapBlob(blob, old, new) } catch (e: Exception) { null }
                    if (nb == null) { skip++; continue }   // 이미 새 비밀번호이거나 더 예전 비밀번호
                    try { Sync.replace(url, f.id, nb); done++ } catch (e: Exception) { skip++ }
                }
                null
            } catch (e: Exception) { e.message ?: "실패" }
            main.post {
                when {
                    err != null -> toast("드라이브 백업을 새 비밀번호로 바꾸지 못했어요: $err. 예전 백업은 예전 비밀번호로 열려요")
                    done > 0 -> toast("드라이브 백업 ${done}개도 새 비밀번호로 바꿨어요")
                }
                prefs.edit().putInt("rekey_skip", skip).apply()
            }
        }.start()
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
                    r.onSuccess { p -> if (restore) restoreWith(p.list, pw, p) else confirmReplace(p) }
                        .onFailure { toast(it.message ?: "파일을 열지 못했어요") }
                }
            }
            Xlsx.isZip(bytes) -> {
                val p = try { parse(Xlsx.read(bytes)) } catch (e: Exception) { toast("엑셀을 읽지 못했어요: ${e.message}"); return }
                if (restore) {
                    toast("암호 없는 파일이에요. 먼저 '새로 시작'으로 마스터 비밀번호를 정한 뒤 '엑셀 올리기'로 넣어 주세요")
                } else confirmReplace(p)
            }
            else -> toast("xlsx 엑셀 파일만 읽을 수 있어요")
        }
    }

    private fun restoreWith(list: List<Entry>, pw: String, report: Parsed? = null) {
        if (pw.length < 4) { toast("비밀번호가 4자보다 짧아요"); return }
        work("복원하는 중…", { vault.create(pw, list) }) { r ->
            r.onSuccess {
                toast("${list.size}칸을 복원했어요")
                if (report != null && (report.skipped.isNotEmpty() || report.odd.isNotEmpty() || report.extra.isNotEmpty())) {
                    showMain(); importReport(report)
                } else afterCreate()
            }
                .onFailure { toast("복원하지 못했어요: ${it.message}") }
        }
    }

    private fun confirmReplace(p: Parsed) {
        val list = p.list
        val msg = "지금 목록 ${vault.items.size}칸을 파일의 ${list.size}칸으로 바꿀까요? 지금 목록은 지워져요." +
            (if (vault.items.isNotEmpty() && syncUrl.isNotEmpty()) " (드라이브 백업에서 되돌릴 수 있어요)" else "") +
            (if (p.skipped.isNotEmpty()) "\n\n못 넣는 줄이 ${p.skipped.size}개 있어요. 바꾼 뒤 몇 번째 줄인지 보여 드려요." else "")
        dialog = AlertDialog.Builder(this).setTitle("엑셀 올리기").setMessage(msg)
            .setPositiveButton("바꾸기") { _, _ ->
                vault.items.clear(); vault.items.addAll(list); vault.save(); listAdapter?.refresh()
                expanded.clear(); toast("${list.size}칸으로 바꿨어요")
                importReport(p)
            }
            .setNegativeButton("취소", null).show()
    }

    /** 엑셀 읽은 결과. skipped = 못 넣은 줄(엑셀 줄 번호, 이유), odd = 상자로 칠 수 없는 글자가 있는 줄 번호. */
    private class Parsed(val list: List<Entry>, val skipped: List<Pair<Int, String>>, val odd: List<Int>, val extra: List<String>)

    /**
     * 엑셀 줄 → 나무 목록. 첫 줄 머리글을 알아본다.
     * 1.1 형식: 경로("양주 > 녹취 서버 > 녹취"), 아이디, 비번, 메모, 시험.
     * 1.0 형식: 현장, 항목, 아이디, 비번, 메모 → 경로 = 현장 > 항목.
     * 머리글이 없으면 A~E 를 1.1 형식 순서로 본다.
     * 모르는 머리글의 칸(IP 등)은 "머리글: 값" 으로 메모에 붙인다.
     * 한글 등 상자로 칠 수 없는 글자가 있어도 일단 넣고, odd 로 알려 준다.
     */
    private fun parse(rows: List<Array<String>>): Parsed {
        if (rows.isEmpty()) return Parsed(emptyList(), emptyList(), emptyList(), emptyList())
        val names = listOf(
            listOf("경로", "위치", "path"),
            listOf("현장", "사이트", "지점", "장소", "site"),
            listOf("항목", "이름", "서버", "장비", "시스템", "구분", "name"),
            listOf("아이디", "id", "계정", "로그인", "user", "사용자", "username", "login"),
            listOf("비번", "비밀번호", "암호", "패스워드", "pw", "password", "pass", "pwd"),
            listOf("메모", "비고", "설명", "memo", "note"),
            listOf("시험", "test"),
        )
        val head = rows[0].map { it.trim() }
        val first = head.map { it.lowercase().replace(" ", "") }
        val idx = IntArray(names.size) { k -> first.indexOfFirst { h -> names[k].any { h == it } } }
        // 똑같은 머리글이 없으면 들어 있는 것으로 찾는다(예: "접속 아이디", "서버명", "비밀번호(초기)")
        // 데이터 줄을 머리글로 잘못 보지 않게 한글 이름과 "password" 만 쓰고, 비번 → 아이디 순으로 먼저 찾는다
        for (k in intArrayOf(0, 4, 3, 1, 2, 5, 6)) if (idx[k] < 0) {
            idx[k] = first.indices.firstOrNull { i ->
                i !in idx && first[i].isNotEmpty() &&
                    names[k].any { n -> n.length >= 2 && (n == "password" || n.any { it.code > 0x7F }) && first[i].contains(n) }
            } ?: -1
        }
        val hasHeader = idx.count { it >= 0 } >= 2
        if (!hasHeader) { idx.fill(-1); idx[0] = 0; idx[3] = 1; idx[4] = 2; idx[5] = 3; idx[6] = 4 }
        // 모르는 머리글 칸
        val extraCols = if (hasHeader) head.indices.filter { it !in idx && head[it].isNotEmpty() } else emptyList()
        val out = ArrayList<Entry>()
        val skipped = ArrayList<Pair<Int, String>>()
        val odd = ArrayList<Int>()
        val find = HashMap<String, Entry>()   // "부모id/이름" → 칸
        fun node(parent: Entry?, name: String, test: Boolean): Entry {
            val key = (parent?.id ?: "") + "/" + name
            return find.getOrPut(key) { Entry(parent = parent?.id, name = name, test = test).also { out += it } }
        }
        val start = if (hasHeader) 1 else 0
        for (ri in start until rows.size) {
            val r = rows[ri]
            val line = ri + 1   // 엑셀 줄 번호
            fun col(k: Int) = idx[k].let { if (it in r.indices) r[it] else "" }
            if (r.all { it.isBlank() }) continue   // 빈 줄은 말없이 건너뜀
            try {
                val parts = (if (idx[0] >= 0) col(0).split(">") else listOf(col(1), col(2)))
                    .map { it.trim() }.filter { it.isNotEmpty() }
                // 앞뒤 공백·줄바꿈은 지운다(엑셀에서 복사해 붙일 때 자주 섞임). 한글 등 다른 글자는 그대로 넣는다.
                val user = col(3).trim(); val pw = col(4).trim('\r', '\n')
                var memo = col(5).trim()
                val extra = extraCols.mapNotNull { c -> r.getOrNull(c)?.trim()?.takeIf { it.isNotEmpty() }?.let { "${head[c]}: $it" } }
                if (extra.isNotEmpty()) memo = (listOf(memo).filter { it.isNotEmpty() } + extra).joinToString("\n")
                val test = col(6).trim().lowercase().let { it == "y" || it == "o" || it == "1" || it == "예" }
                if (parts.isEmpty() && user.isEmpty() && pw.isEmpty()) {
                    skipped += line to "이름(경로)·아이디·비번이 다 비어 있음"
                    continue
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
                if (memo.isNotEmpty()) last.memo = if (last.memo.isEmpty()) memo else last.memo + "\n" + memo
                if (test) last.test = true
                if (Box.badChar(user) != null || Box.badChar(pw) != null || user.length > 512 || pw.length > 512) odd += line
            } catch (e: Exception) {
                skipped += line to "읽는 중 오류(${e.message ?: e.javaClass.simpleName})"
            }
        }
        return Parsed(out, skipped, odd, extraCols.map { head[it] })
    }

    /** 가져오기 뒤 알림: 못 넣은 줄, 상자로 칠 수 없는 글자가 있는 줄, 메모로 붙인 칸. */
    private fun importReport(p: Parsed) {
        if (p.skipped.isEmpty() && p.odd.isEmpty() && p.extra.isEmpty()) return
        fun lines(l: List<Int>) = (if (l.size > 30) l.take(30).joinToString(", ") + " 외 ${l.size - 30}줄" else l.joinToString(", "))
        val sb = StringBuilder()
        if (p.skipped.isNotEmpty()) {
            sb.append("못 넣은 줄 ${p.skipped.size}개\n")
            p.skipped.take(30).forEach { (n, why) -> sb.append("• ${n}번째 줄: $why\n") }
            if (p.skipped.size > 30) sb.append("• 외 ${p.skipped.size - 30}줄\n")
        } else sb.append("못 넣은 줄은 없어요.\n")
        if (p.odd.isNotEmpty()) {
            sb.append("\n한글처럼 상자로 칠 수 없는 글자(또는 512자 넘음)가 있지만 넣은 줄 ${p.odd.size}개: ${lines(p.odd)}번째 줄. 보기는 되고 입력 버튼만 안 돼요.\n")
        }
        if (p.extra.isNotEmpty()) sb.append("\n'${p.extra.joinToString("', '")}' 칸은 메모에 붙여 넣었어요.")
        dialog = AlertDialog.Builder(this).setTitle("가져오기 결과").setMessage(sb.toString().trim())
            .setPositiveButton("확인", null).show()
    }

    companion object {
        const val BLUE = 0xFF2563EB.toInt()
        const val GRAY = 0xFF6B7280.toInt()
        const val LOCK_AFTER_MS = 5 * 60_000L
        const val SYNC_DELAY_MS = 20_000L
        const val SYNC_RETRY_MS = 5 * 60_000L
        const val MAX_PW = 200
        const val INDENT = 26
        const val REQ_SAVE = 11
        const val REQ_OPEN = 12
        const val XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    }
}
