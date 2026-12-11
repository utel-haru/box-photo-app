package kr.dubutton

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 접근성 서비스. 고른 듀엣 앱 화면에서 글자가 맞는 버튼(통화 시작·종료)을 찾아 대신 누름.
 * 듀엣 창이 화면에 보일 때만 찾을 수 있음. 사용자가 설정 > 접근성에서 직접 켜야 동작함.
 */
class DuetAccess : AccessibilityService() {

    companion object {
        @Volatile var inst: DuetAccess? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private var pendPkg = ""
    private var pendWords: List<String> = emptyList()
    private var deadline = 0L
    private var lastCollect = 0L

    private val retry = object : Runnable {
        override fun run() {
            if (pendWords.isEmpty()) return
            if (SystemClock.uptimeMillis() > deadline) { clearPending(); return }
            if (clickNow(pendPkg, pendWords)) clearPending() else main.postDelayed(this, 400)
        }
    }

    override fun onServiceConnected() { inst = this }
    override fun onUnbind(intent: Intent?): Boolean { if (inst === this) inst = null; return super.onUnbind(intent) }
    override fun onDestroy() { if (inst === this) inst = null; super.onDestroy() }
    override fun onInterrupt() {}

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        val pkg = Prefs.pkg(this)
        if (pkg.isEmpty() || e?.packageName?.toString() != pkg) return
        collectLabels(pkg)
    }

    /** 듀엣 화면이 뜰 때까지 기다렸다가(최대 ms) 글자가 맞는 버튼을 누름 */
    fun schedule(pkg: String, words: List<String>, ms: Long) {
        if (words.isEmpty()) return
        pendPkg = pkg; pendWords = words
        deadline = SystemClock.uptimeMillis() + ms
        main.removeCallbacks(retry)
        main.postDelayed(retry, 600)
    }

    private fun clearPending() {
        pendWords = emptyList(); main.removeCallbacks(retry)
    }

    /** 지금 보이는 듀엣 화면에서 바로 누르기. 글자 목록 앞쪽이 우선 */
    fun clickNow(pkg: String, words: List<String>): Boolean {
        val roots = roots(pkg)
        for (w in words) for (r in roots) {
            val n = find(r, w) ?: continue
            if (clickUp(n)) return true
        }
        return false
    }

    private fun roots(pkg: String): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        runCatching { windows }.getOrNull()?.forEach { w ->
            val r = runCatching { w.root }.getOrNull()
            if (r != null && r.packageName?.toString() == pkg) out += r
        }
        val a = runCatching { rootInActiveWindow }.getOrNull()
        if (a != null && a.packageName?.toString() == pkg && out.none { it == a }) out += a
        return out
    }

    private fun label(n: AccessibilityNodeInfo): String =
        (n.text?.toString() ?: n.contentDescription?.toString() ?: "").trim()

    private fun find(root: AccessibilityNodeInfo, w: String): AccessibilityNodeInfo? {
        val q = ArrayDeque<AccessibilityNodeInfo>(); q.add(root)
        var seen = 0
        while (q.isNotEmpty() && seen < 2000) {
            val n = q.removeFirst(); seen++
            if (n.isVisibleToUser && label(n).contains(w, ignoreCase = true)) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return null
    }

    private fun clickUp(n: AccessibilityNodeInfo): Boolean {
        var x: AccessibilityNodeInfo? = n
        var depth = 0
        while (x != null && !x.isClickable && depth < 6) { x = x.parent; depth++ }
        return x?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    /** 듀엣 화면의 누를 수 있는 버튼 글자를 모아 설정 화면에서 보여 줌(2초에 한 번) */
    private fun collectLabels(pkg: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastCollect < 2000) return
        lastCollect = now
        val found = LinkedHashSet<String>()
        for (r in roots(pkg)) {
            val q = ArrayDeque<AccessibilityNodeInfo>(); q.add(r)
            var seen = 0
            while (q.isNotEmpty() && seen < 1500 && found.size < 40) {
                val n = q.removeFirst(); seen++
                if (n.isClickable) {
                    var t = label(n)
                    if (t.isEmpty()) for (i in 0 until n.childCount) {
                        val c = n.getChild(i) ?: continue
                        t = label(c); if (t.isNotEmpty()) break
                    }
                    if (t.isNotEmpty() && t.length <= 30) found += t
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
        }
        if (found.isNotEmpty()) Prefs.setSeenLabels(this, found.joinToString(" · "))
    }
}
