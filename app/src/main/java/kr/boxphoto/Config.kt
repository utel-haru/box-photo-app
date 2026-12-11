package kr.boxphoto

import android.content.Context

object Config {
    // 웹 앱 주소 자체가 비밀번호 역할(길고 무작위). 토큰은 비워 둠.
    const val TOKEN = ""
    private const val PREFS = "boxphoto"

    fun url(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("url", "") ?: ""

    val SIZES = floatArrayOf(0.4f, 0.6f, 0.9f)

    fun sizeIndex(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("size", 1).coerceIn(0, 2)

    fun setSizeIndex(ctx: Context, i: Int) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("size", i).apply()

    fun setUrl(ctx: Context, v: String) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("url", v.trim()).apply()
}
