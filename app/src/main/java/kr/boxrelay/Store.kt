package kr.boxrelay

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 설정 저장. 창구 암호는 안드로이드 키 저장소의 키로 암호화해서 둔다(앱 백업도 꺼 둠). */
object Store {
    private const val P = "relay"
    private const val KEY = "box_relay_token_key"

    private fun sp(c: Context) = c.getSharedPreferences(P, Context.MODE_PRIVATE)

    fun url(c: Context): String = sp(c).getString("url", "") ?: ""
    fun setUrl(c: Context, v: String) = sp(c).edit().putString("url", v.trim()).apply()

    fun enabled(c: Context) = sp(c).getBoolean("on", false)
    fun setEnabled(c: Context, v: Boolean) = sp(c).edit().putBoolean("on", v).apply()

    fun hasToken(c: Context) = sp(c).contains("tok")

    fun token(c: Context): String? {
        val s = sp(c).getString("tok", null) ?: return null
        return try {
            val raw = Base64.decode(s, Base64.NO_WRAP)
            val ci = Cipher.getInstance("AES/GCM/NoPadding")
            ci.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
            String(ci.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
        } catch (e: Exception) { null }
    }

    fun setToken(c: Context, v: String) {
        val ci = Cipher.getInstance("AES/GCM/NoPadding")
        ci.init(Cipher.ENCRYPT_MODE, key())
        val out = ci.iv + ci.doFinal(v.trim().toByteArray(Charsets.UTF_8))
        sp(c).edit().putString("tok", Base64.encodeToString(out, Base64.NO_WRAP)).apply()
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return g.generateKey()
    }

    /** 사용자가 넣은 주소 → wss://호스트/box/ws. 잘못됐으면 null. */
    fun wsUrl(input: String): String? {
        var s = input.trim().trimEnd('/')
        if (s.isEmpty()) return null
        if (!s.contains("://")) s = "https://$s"
        val u = try { java.net.URI(s) } catch (e: Exception) { return null }
        val host = u.host ?: return null
        if (u.scheme != "https" && u.scheme != "wss") return null
        return "wss://$host/box/ws"
    }
}
