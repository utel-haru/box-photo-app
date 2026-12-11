package kr.boxphoto

import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object Uploader {
    /** 앱스 스크립트 웹앱으로 JPEG를 보냄. 성공 시 null, 실패 시 짧은 이유. */
    fun upload(scriptUrl: String, name: String, jpeg: ByteArray): String? {
        if (!scriptUrl.startsWith("https://script.google.com/")) return "주소 없음"
        return try {
            val body = JSONObject()
                .put("token", Config.TOKEN)
                .put("name", name)
                .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))
                .toString().toByteArray()
            var conn = URL(scriptUrl).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body) }
            var code = conn.responseCode
            // 앱스 스크립트는 실행 후 결과 주소로 302를 돌려줌 → GET으로 결과 읽기
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                conn = URL(loc).openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                code = conn.responseCode
            }
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            conn.disconnect()
            if (code !in 200..299) return "오류 $code"
            val ok = runCatching { JSONObject(text).optBoolean("ok") }.getOrDefault(false)
            if (ok) null else runCatching { JSONObject(text).optString("error", "실패") }.getOrDefault("응답 이상")
        } catch (e: Exception) {
            "전송 실패"
        }
    }
}
