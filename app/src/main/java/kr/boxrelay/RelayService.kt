package kr.boxrelay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 하루 커넥터의 상자 창구(/box/ws)에 "받는 곳"으로 붙어 있다가, 온 일을 블루투스로 상자에 넘긴다.
 * 창구 규칙(connector/src/box-hub.ts): 받은 즉시 {id,t:"got"}, 끝나면 {id,ok,code,msg}.
 * code 는 typebox.exe 결과 코드와 같다(0 성공, 3 글 거부, 4 상자 못 찾음, 5 통신 칸 없음,
 * 6 응답 없음, 7 상자가 거부, 8 끝 알림 없음, 9 중간에 멈춤, 10 그 밖의 오류).
 * exp 가 지난 일은 버린다. 5초마다 "ping" 을 보내 살아 있음을 알린다(창구는 20초 없으면 끊긴 것으로 본다).
 */
class RelayService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var box: BoxLink
    private val http = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()
    private var ws: WebSocket? = null
    private var wsOpen = false
    private var wanted = false
    private var backoff = 2000L
    private var offset = 0L // 창구 시각 - 폰 시각
    private var gen = 0
    private var netCb: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        box = BoxLink(this) { State.log(it) }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "박스 중계", NotificationManager.IMPORTANCE_LOW))
        State.sub(refreshNoti)
    }

    override fun onDestroy() {
        State.unsub(refreshNoti)
        val wasOn = wanted
        wanted = false
        main.removeCallbacksAndMessages(null)
        try { ws?.close(1000, "bye") } catch (_: Exception) {}
        ws = null
        box.close(null)
        netCb?.let { try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } catch (_: Exception) {} }
        State.set(hub = if (wasOn) "꺼짐" else null, box = "블루투스 쉬는 중(일이 올 때만 붙음)", on = false)
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        when (intent?.action) {
            STOP -> {
                Store.setEnabled(this, false)
                State.log("중계 끔")
                stopSelf()
                return START_NOT_STICKY
            }
            TEST -> {
                testBox()
                return if (wanted) START_STICKY else START_NOT_STICKY
            }
            else -> {
                if (!wanted) {
                    wanted = true
                    State.set(on = true)
                    watchNetwork()
                    connect()
                }
            }
        }
        return START_STICKY
    }

    private fun goForeground() {
        val n = noti()
        startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    private val refreshNoti: () -> Unit = {
        try { getSystemService(NotificationManager::class.java).notify(NID, noti()) } catch (_: Exception) {}
    }

    private fun noti(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, RelayService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("박스 중계 · ${State.hub}")
            .setContentText(State.box)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "끄기", stop).build())
            .build()
    }

    // ---------------- 창구 연결 ----------------

    private fun watchNetwork() {
        if (netCb != null) return
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post { if (wanted && !wsOpen) { main.removeCallbacks(reconnect); backoff = 2000L; connect() } }
            }
        }
        try { cm.registerDefaultNetworkCallback(cb); netCb = cb } catch (_: Exception) {}
    }

    private val reconnect = Runnable { if (wanted && !wsOpen) connect() }

    private fun later() {
        if (!wanted) return
        main.removeCallbacks(reconnect)
        main.postDelayed(reconnect, backoff)
        backoff = (backoff * 2).coerceAtMost(60_000L)
    }

    private fun connect() {
        val url = Store.wsUrl(Store.url(this))
        val tok = Store.token(this)
        if (url == null || tok.isNullOrEmpty()) {
            State.set(hub = "창구 주소·암호를 넣어 주세요")
            wanted = false
            stopSelf(); return
        }
        try { ws?.cancel() } catch (_: Exception) {}
        wsOpen = false
        val my = ++gen
        State.set(hub = "창구에 붙는 중")
        val req = Request.Builder().url(url).header("Authorization", "Bearer $tok").build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = main.post {
                if (my != gen) return@post
                wsOpen = true
                backoff = 2000L
                State.set(hub = "창구 연결됨, 일 기다리는 중")
                State.log("창구에 붙음")
                ping(my)
            }.let { }

            override fun onMessage(webSocket: WebSocket, text: String) = main.post {
                if (my != gen) return@post
                onHubText(text)
            }.let { }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                try { webSocket.close(code, null) } catch (_: Exception) {}
                main.post { if (my == gen) closed(code, reason) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = main.post {
                if (my == gen) closed(code, reason)
            }.let { }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = main.post {
                if (my != gen) return@post
                wsOpen = false
                if (response?.code == 403) {
                    State.set(hub = "창구 암호가 맞지 않아요")
                    State.log("창구가 거절함(암호 확인)")
                    wanted = false
                    stopSelf()
                    return@post
                }
                State.set(hub = "창구와 끊김, 다시 붙는 중")
                State.log("창구 연결 실패: ${t.message ?: t.javaClass.simpleName}")
                later()
            }.let { }
        })
    }

    private fun closed(code: Int, reason: String) {
        val was = wsOpen
        wsOpen = false
        gen++ // onClosing 과 onClosed 가 둘 다 와도 한 번만 처리
        if (code == 4000 || reason == "replaced") { replaced(); return }
        if (was) State.log("창구와 끊김($code)")
        State.set(hub = "창구와 끊김, 다시 붙는 중")
        later()
    }

    /** 다른 받는 곳(와이파이로 붙은 상자, 노트북 대기 프로그램)이 창구에 붙어 이쪽이 밀려남. 서로 밀어내지 않게 다시 붙지 않는다. */
    private fun replaced() {
        if (!wanted) return
        wanted = false
        gen++
        try { ws?.cancel() } catch (_: Exception) {}
        State.log("다른 받는 곳(상자 와이파이·노트북)이 창구에 붙어 중계를 멈춤")
        State.set(hub = "멈춤: 다른 받는 곳이 창구에 붙음")
        Store.setEnabled(this, false)
        stopSelf()
    }

    private fun ping(my: Int) {
        if (my != gen || !wsOpen) return
        ws?.send("ping")
        main.postDelayed({ ping(my) }, 5000)
    }

    private fun onHubText(text: String) {
        if (text == "pong") return
        val m = try { JSONObject(text) } catch (_: Exception) { return }
        when (m.optString("t")) {
            "time" -> { offset = m.optLong("now") - System.currentTimeMillis(); return }
            "replaced" -> { replaced(); return }
        }
        val id = m.optString("id")
        if (id.isEmpty() || !m.has("op")) return
        val exp = m.optLong("exp", 0)
        if (exp > 0 && System.currentTimeMillis() + offset > exp) { State.log("늦게 온 일은 버림"); return }
        ws?.send(JSONObject().put("id", id).put("t", "got").toString())
        handle(id, m)
    }

    // ---------------- 일 처리 ----------------

    private fun handle(id: String, m: JSONObject) {
        var sent = false
        val reply = { code: Int, msg: String ->
            if (!sent) {
                sent = true
                ws?.send(JSONObject().put("id", id).put("ok", code == 0).put("code", code).put("msg", msg).toString())
                State.log((if (code == 0) "" else "실패($code): ") + msg)
                State.set(box = if (box.ready) "${box.name} 블루투스 연결됨" else "블루투스 쉬는 중(일이 올 때만 붙음)")
            }
        }
        when (val op = m.optString("op")) {
            "type" -> doType(m.optString("text"), reply)
            "hello", "status" -> doHello(reply)
            "abort" -> doAbort(reply)
            "speed" -> doSpeed(m.optInt("ms", -1), reply)
            else -> reply(10, "모르는 일: $op")
        }
    }

    private fun connectThen(reply: (Int, String) -> Unit, then: () -> Unit) {
        State.set(box = "상자에 블루투스로 붙는 중")
        box.ensure { f ->
            if (f != null) reply(f.code, f.msg)
            else { State.set(box = "${box.name} 블루투스 연결됨"); then() }
        }
    }

    private fun doType(text: String, reply: (Int, String) -> Unit) {
        val bad = when {
            text.isEmpty() -> "칠 글이 비어 있음"
            text.length > 512 -> "너무 김(${text.length}자, 한도 512자)"
            text.any { it.code < 0x20 || it.code > 0x7E } -> "영문·숫자·기호만 칠 수 있음"
            else -> null
        }
        if (bad != null) { reply(3, "거부: $bad"); return }
        State.log("치기 받음(${text.length}자)")
        connectThen(reply) {
            val delay = box.delayMs
            val rid = box.request("type", 3000L, { put("text", text) }) { r ->
                when {
                    r == null -> reply(6, "오류: type 응답 없음 (쳐졌는지 화면으로 확인할 것)")
                    !r.optBoolean("ok") -> reply(7, "상자가 거부: ${errText(r)} — 아무것도 치지 않았음")
                }
            }
            box.waitEvent(rid, text.length * (delay + 15L) + 5000L) { ev ->
                when {
                    ev == null -> reply(8, "오류: 끝났다는 알림이 오지 않음. 화면으로 확인할 것.")
                    ev.optString("ev") == "typed" -> {
                        val n = ev.optInt("count", -1)
                        if (n == text.length) reply(0, "다 침: ${n}자 (엔터는 치지 않음)")
                        else reply(9, "주의: ${n}자만 쳤다고 함(보낸 것 ${text.length}자)")
                    }
                    else -> reply(9, "중간에 멈춤: ${ev.optInt("count")}자 후 (${ev.optString("why")})")
                }
            }
        }
    }

    private fun doHello(reply: (Int, String) -> Unit) {
        connectThen(reply) {
            box.refreshHello { r ->
                val h = r ?: box.hello
                if (h == null) { reply(6, "오류: 상자가 hello 에 답하지 않음"); return@refreshHello }
                val usb = h.optBoolean("usb", false)
                val leds = h.optJSONObject("leds")
                val led = if (leds == null) "Caps Lock=모름" else "Caps Lock=${leds.optBoolean("caps")}, Num Lock=${leds.optBoolean("num")}"
                val cfg = h.optJSONObject("cfg")
                val sb = StringBuilder("상자: ${box.name} / 서버 인식(usb)=$usb / $led")
                sb.append(" / 폰 블루투스 중계(펌웨어 ${h.optString("fw")}, 키 간격 ${cfg?.optInt("delay_ms", 20) ?: 20}ms, 폰 ${netKind()}, 폰 배터리 ${battery()}%)")
                if (!usb) sb.append(" — 서버가 상자를 아직 키보드로 인식하지 않음(상자 USB가 서버에 꽂혀 있는지 확인)")
                reply(0, sb.toString())
            }
        }
    }

    private fun doAbort(reply: (Int, String) -> Unit) {
        if (!box.ready) { reply(0, "멈춤: 이 폰은 지금 상자와 블루투스로 붙어 있지 않아 치던 글이 없음(상자 BOOT 버튼으로도 멈출 수 있음)"); return }
        box.request("abort", 2000L) { r -> reply(if (r != null) 0 else 6, if (r != null) "멈춤 요청 보냄" else "오류: abort 응답 없음") }
    }

    private fun doSpeed(ms: Int, reply: (Int, String) -> Unit) {
        if (ms !in 5..200) { reply(3, "거부: 키 간격은 5~200ms"); return }
        connectThen(reply) {
            box.request("config", 3000L, { put("set", JSONObject().put("delay_ms", ms)) }) { r ->
                when {
                    r == null -> reply(6, "오류: config 응답 없음")
                    !r.optBoolean("ok") -> reply(7, "상자가 거부: ${errText(r)}")
                    else -> reply(0, "키 간격(delay_ms) = ${r.optJSONObject("cfg")?.optInt("delay_ms") ?: ms}ms 로 저장됨")
                }
            }
        }
    }

    private fun errText(r: JSONObject): String {
        val e = r.optString("err")
        val at = if (r.has("at")) " (위치 ${r.optInt("at")})" else ""
        return when (e) {
            "busy" -> "다른 글을 치는 중(busy)"
            "not_ready" -> "서버가 상자를 키보드로 인식하지 않음(not_ready). 상자 USB가 서버에 꽂혀 있는지 확인할 것"
            else -> e + at
        }
    }

    /** 앱 화면의 "상자 연결 시험": 창구 없이 블루투스만 확인. */
    private fun testBox() {
        State.log("상자 연결 시험")
        doHello { code, msg ->
            State.log(if (code == 0) msg else "시험 실패($code): $msg")
            State.set(box = if (box.ready) "${box.name} 블루투스 연결됨" else "블루투스 쉬는 중(일이 올 때만 붙음)")
            if (!wanted) main.postDelayed({ if (!wanted) stopSelf() }, 1500)
        }
    }

    private fun netKind(): String {
        val cm = getSystemService(ConnectivityManager::class.java)
        val c = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "인터넷 없음"
        return when {
            c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "와이파이"
            c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "데이터(LTE·5G)"
            else -> "인터넷"
        }
    }

    private fun battery(): Int =
        getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

    companion object {
        const val CH = "relay"
        const val NID = 7
        const val STOP = "kr.boxrelay.STOP"
        const val TEST = "kr.boxrelay.TEST"

        fun start(c: Context) { c.startForegroundService(Intent(c, RelayService::class.java)) }
        fun stop(c: Context) { c.startService(Intent(c, RelayService::class.java).setAction(STOP)) }
        fun test(c: Context) { c.startForegroundService(Intent(c, RelayService::class.java).setAction(TEST)) }
    }
}
