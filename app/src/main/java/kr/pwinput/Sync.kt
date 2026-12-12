package kr.pwinput

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 드라이브 자동 백업. 사용자 구글 계정에 배포한 앱스 스크립트 웹앱(주소가 곧 비밀 열쇠)으로 보낸다.
 * 보내는 파일은 마스터 비밀번호로 잠긴 금고 그대로라 드라이브나 스크립트에서는 내용을 읽을 수 없다.
 */
object Sync {
    class Fail(msg: String) : Exception(msg)

    fun validUrl(u: String) = u.startsWith("https://script.google.com/") && u.length < 400

    /** 요청 하나. 성공하면 응답 JSON, 실패하면 Fail(짧은 이유). 네트워크 일이라 화면 스레드에서 부르지 말 것. */
    fun call(url: String, body: JSONObject): JSONObject {
        if (!validUrl(url)) throw Fail("주소가 맞지 않음")
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        var conn: HttpURLConnection? = null
        try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(bytes) }
            var code = conn.responseCode
            // 앱스 스크립트는 실행 뒤 결과 주소로 302를 돌려준다 → GET 으로 결과 읽기
            var hops = 0
            while (code in 300..399 && hops < 3) {
                val loc = conn!!.getHeaderField("Location") ?: break
                if (!loc.startsWith("https://")) throw Fail("응답 주소 이상")
                conn.disconnect()
                conn = URL(loc).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 15000
                conn.readTimeout = 60000
                code = conn.responseCode
                hops++
            }
            val text = (if (code in 200..299) conn!!.inputStream else conn!!.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw Fail(if (code == 404) "주소를 찾을 수 없음" else "오류 $code")
            val j = try { JSONObject(text) } catch (e: Exception) { throw Fail("응답 이상(배포 설정 확인)") }
            if (!j.optBoolean("ok")) throw Fail(j.optString("error", "실패").take(80))
            return j
        } catch (e: Fail) {
            throw e
        } catch (e: java.net.UnknownHostException) {
            throw Fail("인터넷 연결 없음")
        } catch (e: java.io.IOException) {
            throw Fail("전송 실패")
        } finally {
            conn?.disconnect()
        }
    }

    fun save(url: String, name: String, blob: String) {
        call(url, JSONObject().put("action", "save").put("name", name)
            .put("data", Vault.b64(blob.toByteArray(Charsets.UTF_8))))
    }

    data class Item(val id: String, val name: String, val size: Long, val time: Long)

    fun list(url: String): List<Item> {
        val arr = call(url, JSONObject().put("action", "list")).optJSONArray("files") ?: return emptyList()
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Item(o.optString("id"), o.optString("name"), o.optLong("size"), o.optLong("time"))
        }.filter { it.id.isNotEmpty() }
    }

    fun get(url: String, id: String): String {
        val d = call(url, JSONObject().put("action", "get").put("id", id)).optString("data")
        return String(Vault.unb64(d), Charsets.UTF_8)
    }

    fun replace(url: String, id: String, blob: String) {
        call(url, JSONObject().put("action", "replace").put("id", id)
            .put("data", Vault.b64(blob.toByteArray(Charsets.UTF_8))))
    }
}
