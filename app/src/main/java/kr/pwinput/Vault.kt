package kr.pwinput

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** 목록의 한 칸. parent 가 null 이면 맨 위(현장). 어느 단계든 아이디·비번을 가질 수 있다. test 는 시험용 가짜 데이터 표시. */
data class Entry(
    val id: String = UUID.randomUUID().toString(),
    var parent: String? = null,
    var name: String,
    var user: String = "",
    var pw: String = "",
    var memo: String = "",
    var test: Boolean = false,
)

/**
 * 폰 안 암호 금고.
 * - 목록(JSON)은 무작위 데이터 키로 AES-GCM 암호화해 앱 전용 폴더에 둔다.
 * - 데이터 키는 두 번 감싼다: 마스터 비밀번호(PBKDF2)로 한 번, 안드로이드 키스토어의 지문 키로 한 번.
 * - 지문 키는 지문을 새로 등록·추가해도 지워지지 않게 만든다(setInvalidatedByBiometricEnrollment(false)).
 */
class Vault(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("vault", Context.MODE_PRIVATE)
    private val file = File(ctx.filesDir, "vault.bin")
    private val rnd = SecureRandom()
    private var key: ByteArray? = null
    val items = mutableListOf<Entry>()

    val exists get() = prefs.contains("pw_ct") && file.exists()
    val unlocked get() = key != null
    val hasBio get() = prefs.contains("bio_ct")

    // ---- 만들기·열기 ----

    fun create(master: String, list: List<Entry>) {
        val k = ByteArray(32).also { rnd.nextBytes(it) }
        wrapPw(k, master)
        prefs.edit().remove("bio_iv").remove("bio_ct").apply()
        key = k
        items.clear(); items.addAll(list)
        save()
    }

    fun unlockPw(master: String): Boolean {
        val k = unwrapPw(master) ?: return false
        key = k
        load()
        return true
    }

    fun checkPw(master: String) = unwrapPw(master)?.also { it.fill(0) } != null

    fun changePw(old: String, new: String): Boolean {
        val k = key ?: return false
        if (!checkPw(old)) return false
        wrapPw(k, new)
        return true
    }

    fun lock() {
        key?.fill(0)
        key = null
        items.clear()
    }

    fun save() {
        val k = key ?: return
        val arr = JSONArray()
        for (e in items) arr.put(JSONObject().apply {
            put("id", e.id); put("parent", e.parent ?: JSONObject.NULL); put("name", e.name)
            put("user", e.user); put("pw", e.pw); put("memo", e.memo)
            if (e.test) put("test", true)
        })
        val plain = JSONObject().put("v", 2).put("items", arr).toString().toByteArray(Charsets.UTF_8)
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv))
        val ct = c.doFinal(plain)
        plain.fill(0)
        val tmp = File(file.parentFile, "vault.tmp")
        tmp.writeBytes(iv + ct)
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    private fun load() {
        val k = key ?: return
        val all = file.readBytes()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, all, 0, 12))
        val plain = c.doFinal(all, 12, all.size - 12)
        val root = JSONObject(String(plain, Charsets.UTF_8))
        plain.fill(0)
        val arr = root.optJSONArray("items") ?: JSONArray()
        items.clear()
        if (root.optInt("v", 1) < 2) {
            // 1.0 목록(현장 + 항목) → 현장을 맨 위 칸으로 만들고 항목을 그 아래로
            val sites = LinkedHashMap<String, Entry>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val site = o.optString("site").trim().ifEmpty { "기타" }
                val top = sites.getOrPut(site) { Entry(name = site).also { items += it } }
                items += Entry(
                    o.optString("id", UUID.randomUUID().toString()), top.id, o.optString("name"),
                    o.optString("user"), o.optString("pw"), o.optString("memo"),
                )
            }
            save()
            return
        }
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            items += Entry(
                o.optString("id", UUID.randomUUID().toString()),
                if (o.isNull("parent")) null else o.optString("parent"),
                o.optString("name"), o.optString("user"), o.optString("pw"), o.optString("memo"),
                o.optBoolean("test", false),
            )
        }
    }

    // ---- 마스터 비밀번호 ----

    private fun kek(master: String, salt: ByteArray, iter: Int): ByteArray {
        val spec = PBEKeySpec(master.toCharArray(), salt, iter, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded.also { spec.clearPassword() }
    }

    private fun wrapPw(k: ByteArray, master: String) {
        val salt = ByteArray(16).also { rnd.nextBytes(it) }
        val iter = ITER
        val kk = kek(master, salt, iter)
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kk, "AES"), GCMParameterSpec(128, iv))
        val ct = c.doFinal(k)
        kk.fill(0)
        prefs.edit().putString("pw_salt", b64(salt)).putInt("pw_iter", iter)
            .putString("pw_iv", b64(iv)).putString("pw_ct", b64(ct)).commit()
    }

    private fun unwrapPw(master: String): ByteArray? {
        val salt = unb64(prefs.getString("pw_salt", null) ?: return null)
        val iv = unb64(prefs.getString("pw_iv", null) ?: return null)
        val ct = unb64(prefs.getString("pw_ct", null) ?: return null)
        val kk = kek(master, salt, prefs.getInt("pw_iter", ITER))
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(kk, "AES"), GCMParameterSpec(128, iv))
            c.doFinal(ct)
        } catch (e: Exception) {
            null
        } finally {
            kk.fill(0)
        }
    }

    // ---- 지문 ----

    /** 지문 등록용 암호기. 지문 확인 뒤 finishEnroll 로 넘긴다. */
    fun bioCipherForEnroll(): Cipher {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                .setInvalidatedByBiometricEnrollment(false)
                .build()
        )
        val sk = kg.generateKey()
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, sk) }
    }

    fun finishEnroll(c: Cipher) {
        val k = key ?: return
        val ct = c.doFinal(k)
        prefs.edit().putString("bio_iv", b64(c.iv)).putString("bio_ct", b64(ct)).apply()
    }

    /** 지문으로 열기용 암호기. 키가 망가졌으면(화면 잠금을 없앤 경우 등) 지문 정보를 지우고 null. */
    fun bioCipherForUnlock(): Cipher? {
        val iv = unb64(prefs.getString("bio_iv", null) ?: return null)
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val sk = ks.getKey(ALIAS, null) as? SecretKey ?: throw KeyPermanentlyInvalidatedException()
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, sk, GCMParameterSpec(128, iv)) }
        } catch (e: Exception) {
            // 화면 잠금을 없앴거나 지문을 모두 지운 경우 등. 비밀번호로 열고 다시 켜면 된다.
            clearBio(); null
        }
    }

    fun finishUnlock(c: Cipher): Boolean {
        val ct = unb64(prefs.getString("bio_ct", null) ?: return false)
        return try {
            key = c.doFinal(ct)
            load()
            true
        } catch (e: Exception) {
            key = null
            false
        }
    }

    fun clearBio() {
        prefs.edit().remove("bio_iv").remove("bio_ct").apply()
        try {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS)
        } catch (_: Exception) {
        }
    }

    companion object {
        const val ALIAS = "pwinput_bio"
        const val ITER = 210_000
        fun b64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)
        fun unb64(s: String): ByteArray = Base64.decode(s, Base64.NO_WRAP)
    }
}
