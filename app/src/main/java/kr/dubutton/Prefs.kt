package kr.dubutton

import android.content.Context

/** 설정값. 듀엣 앱 이름(패키지)은 짐작하지 않고 사용자가 설정 화면에서 고름. */
object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("du_button", Context.MODE_PRIVATE)

    fun pkg(c: Context): String = p(c).getString("pkg", "") ?: ""
    fun setPkg(c: Context, v: String) = p(c).edit().putString("pkg", v).apply()

    /** 0 = 폰 마이크 전체 끄기, 1 = 듀엣 알림의 음소거 버튼 누르기 */
    fun muteMode(c: Context): Int = p(c).getInt("mode", 0)
    fun setMuteMode(c: Context, v: Int) = p(c).edit().putInt("mode", v).apply()

    // 버튼 글자는 듀엣 화면을 직접 못 봐서 짐작한 기본값. 설정 화면에서 고칠 수 있음.
    const val DEF_START = "음성 대화,통화 시작,음성,Voice,Start call"
    const val DEF_END = "통화 종료,끊기,종료,End call,Hang up,Leave"
    const val DEF_MUTE = "음소거,마이크,Mute,Unmute"

    fun startWords(c: Context) = p(c).getString("start", DEF_START) ?: DEF_START
    fun endWords(c: Context) = p(c).getString("end", DEF_END) ?: DEF_END
    fun muteWords(c: Context) = p(c).getString("mute", DEF_MUTE) ?: DEF_MUTE
    fun setWords(c: Context, start: String, end: String, mute: String) =
        p(c).edit().putString("start", start).putString("end", end).putString("mute", mute).apply()

    /** 접근성으로 최근 본 듀엣 화면 버튼 글자 (설정 화면에서 보여 줌) */
    fun seenLabels(c: Context): String = p(c).getString("seen", "") ?: ""
    fun setSeenLabels(c: Context, v: String) = p(c).edit().putString("seen", v).apply()

    fun split(s: String): List<String> = s.split(',').map { it.trim() }.filter { it.isNotEmpty() }
}
