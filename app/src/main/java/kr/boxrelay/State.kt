package kr.boxrelay

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 화면·알림에 보일 상태와 최근 기록. 메인 스레드에서만 고친다. */
object State {
    var hub = "꺼짐"
    var box = "블루투스 쉬는 중(일이 올 때만 붙음)"
    var on = false
    val lines = ArrayDeque<String>()
    private val subs = LinkedHashSet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.KOREA)

    fun sub(f: () -> Unit) { subs.add(f) }
    fun unsub(f: () -> Unit) { subs.remove(f) }

    fun set(hub: String? = null, box: String? = null, on: Boolean? = null) = main.post {
        hub?.let { this.hub = it }; box?.let { this.box = it }; on?.let { this.on = it }
        subs.toList().forEach { it() }
    }

    fun log(s: String) = main.post {
        lines.addFirst("${fmt.format(Date())}  $s")
        while (lines.size > 40) lines.removeLast()
        subs.toList().forEach { it() }
    }
}
