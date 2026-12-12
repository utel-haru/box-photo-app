package kr.boxrelay

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.UUID

/**
 * 타이핑 상자 블루투스 연결(규약 v1, 노르딕 UART, 한 줄 JSON + "\n").
 * 일이 올 때만 붙고, 마지막 일 뒤 [IDLE_MS] 가 지나면 끊는다.
 * 상자는 한 번에 폰 한 대(앱 하나)만 받으므로, 현장 메모 앱이 상자를 쓸 수 있게 늘 붙어 있지 않는다.
 * 모든 함수는 메인 스레드에서 부른다.
 */
@SuppressLint("MissingPermission")
class BoxLink(private val ctx: Context, private val log: (String) -> Unit) {

    class Fail(val code: Int, val msg: String)

    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private var gatt: BluetoothGatt? = null
    private var rx: BluetoothGattCharacteristic? = null
    private var mtu = 23
    private var scanning = false
    private var connecting = false
    private var helloOk = false
    private var helloTries = 0
    private var helloId = -1
    private var nextId = 1
    private val buf = StringBuilder()
    private val writes = ArrayDeque<ByteArray>()
    private var writeBusy = false

    /** 연결되면(또는 실패하면) 부를 것들 */
    private val waiters = ArrayList<(Fail?) -> Unit>()
    /** 요청 id → 응답 받을 곳 */
    private val replies = HashMap<Int, (JSONObject?) -> Unit>()
    /** 요청 id → typed/aborted 알림 받을 곳 */
    private val events = HashMap<Int, (JSONObject?) -> Unit>()

    var name = ""; private set
    var hello: JSONObject? = null; private set
    val ready get() = gatt != null && helloOk
    val delayMs get() = hello?.optJSONObject("cfg")?.optInt("delay_ms", 20) ?: 20

    private val idle = Runnable { if (gatt != null && replies.isEmpty() && events.isEmpty()) { log("한동안 일이 없어 상자 블루투스를 끊음"); close(null) } }
    private val connectTimeout = Runnable {
        if (!helloOk) {
            val why = if (helloTries > 0) Fail(6, "상자가 hello 에 답하지 않음. 이 폰과 페어링됐는지 확인할 것(상자 BOOT 누르고 1분 안에 페어링).")
            else Fail(4, "상자에 블루투스로 붙지 못함. 상자 전원(USB), 폰과의 거리, 현장 메모 앱이 상자를 쓰고 있지 않은지 확인할 것.")
            close(why)
        }
    }

    // ---------------- 연결 ----------------

    /** 붙어 있으면 바로, 아니면 붙인 뒤 [then] 을 부른다(실패면 Fail). */
    fun ensure(then: (Fail?) -> Unit) {
        main.removeCallbacks(idle)
        if (ready) { then(null); return }
        waiters.add(then)
        if (connecting) return
        val a = adapter
        if (a == null || !a.isEnabled) { finishWaiters(Fail(4, "폰 블루투스가 꺼져 있음. 사용자에게 폰 블루투스를 켜 달라고 할 것.")); return }
        connecting = true
        helloTries = 0
        main.postDelayed(connectTimeout, CONNECT_MS)
        val bonded = try { a.bondedDevices.firstOrNull { (it.name ?: "").startsWith("TypeBox") } } catch (e: SecurityException) { null }
        if (bonded != null) open(bonded) else scan()
    }

    private fun finishWaiters(f: Fail?) {
        connecting = false
        main.removeCallbacks(connectTimeout)
        val w = ArrayList(waiters); waiters.clear()
        w.forEach { it(f) }
    }

    /** 끊는다. 기다리던 것들에는 [why] 로 알린다. */
    fun close(why: Fail?) {
        main.removeCallbacks(idle)
        stopScan()
        helloOk = false
        rx = null
        writes.clear(); writeBusy = false
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
        val f = why ?: Fail(6, "상자와 블루투스가 끊김")
        if (waiters.isNotEmpty()) finishWaiters(f) else { connecting = false; main.removeCallbacks(connectTimeout) }
        val r = HashMap(replies); replies.clear(); r.values.forEach { it(null) }
        val e = HashMap(events); events.clear(); e.values.forEach { it(null) }
    }

    private fun idleLater() {
        main.removeCallbacks(idle)
        main.postDelayed(idle, IDLE_MS)
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val n = result.scanRecord?.deviceName ?: result.device.name ?: return
            if (!n.startsWith("TypeBox")) return
            main.post { if (scanning) { stopScan(); open(result.device) } }
        }
        override fun onScanFailed(errorCode: Int) {
            main.post { scanning = false; close(Fail(4, "블루투스로 상자 찾기 실패($errorCode)")) }
        }
    }

    private fun scan() {
        val sc = adapter?.bluetoothLeScanner ?: run { close(Fail(4, "블루투스 검색을 못 함")); return }
        log("페어링된 상자가 없어 주변에서 찾는 중")
        scanning = true
        try {
            sc.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCb)
        } catch (e: Exception) {
            scanning = false; close(Fail(4, "박스 중계 앱에 블루투스 권한이 없음. 사용자에게 앱을 열어 권한을 허용해 달라고 할 것.")); return
        }
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try { adapter?.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Exception) {}
    }

    private fun open(d: BluetoothDevice) {
        name = try { d.name ?: "TypeBox" } catch (_: SecurityException) { "TypeBox" }
        log("$name 에 블루투스 연결 중")
        mtu = 23; helloOk = false; buf.setLength(0)
        gatt = try { d.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE) } catch (e: SecurityException) {
            close(Fail(4, "박스 중계 앱에 블루투스 권한이 없음. 사용자에게 앱을 열어 권한을 허용해 달라고 할 것.")); null
        }
    }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g != gatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (!g.requestMtu(247)) g.discoverServices()
                } else {
                    log("상자와 블루투스 끊김($status)")
                    close(Fail(if (helloOk) 6 else 4, if (helloOk) "상자와 블루투스가 끊김" else "상자에 블루투스로 붙지 못함($status). 상자 전원, 거리, 현장 메모 앱이 상자를 쓰고 있지 않은지 확인할 것."))
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, m: Int, status: Int) {
            main.post {
                if (g != gatt) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) mtu = m
                g.discoverServices()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (g != gatt) return@post
                val s = g.getService(SVC)
                val r = s?.getCharacteristic(RX)
                val t = s?.getCharacteristic(TX)
                if (r == null || t == null) { close(Fail(5, "상자의 통신 칸(노르딕 UART)을 못 찾음")); return@post }
                rx = r
                g.setCharacteristicNotification(t, true)
                val d = t.getDescriptor(CCCD)
                if (d != null) writeDesc(g, d) else sendHello()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            main.post { if (g == gatt) sendHello() }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            main.post {
                if (g != gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS && !helloOk) {
                    // 페어링 전에는 쓰기가 거절된다. 조금 뒤 hello 다시.
                    writes.clear(); writeBusy = false
                    if (helloTries < 6) main.postDelayed({ if (gatt == g && !helloOk) sendHello() }, 2000)
                    return@post
                }
                writeBusy = false
                pump()
            }
        }

        @Deprecated("old api")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION") val v = c.value ?: return
            main.post { if (g == gatt) onBytes(v) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            main.post { if (g == gatt) onBytes(value) }
        }
    }

    // ---------------- 쓰기 ----------------

    @Suppress("DEPRECATION")
    private fun writeDesc(g: BluetoothGatt, d: BluetoothGattDescriptor) {
        val v = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, v) else { d.value = v; g.writeDescriptor(d) }
    }

    private fun pump() {
        if (writeBusy) return
        val bytes = writes.poll() ?: return
        val g = gatt ?: return
        val c = rx ?: return
        writeBusy = true
        @Suppress("DEPRECATION")
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0
        } else {
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            c.value = bytes
            g.writeCharacteristic(c)
        }
        if (!ok) {
            // 블루투스가 바쁠 때 잠깐 뒤 같은 조각을 다시
            writeBusy = false
            writes.addFirst(bytes)
            main.postDelayed({ pump() }, 40)
        }
    }

    private fun sendLine(o: JSONObject) {
        val bytes = (o.toString() + "\n").toByteArray(Charsets.UTF_8)
        val size = if (helloOk) minOf(mtu - 3, 180).coerceAtLeast(20) else 20
        var i = 0
        while (i < bytes.size) {
            writes.add(bytes.copyOfRange(i, minOf(bytes.size, i + size)))
            i += size
        }
        pump()
    }

    private fun newId(): Int { val id = nextId++; if (nextId > 1_000_000) nextId = 1; return id }

    private fun sendHello() {
        helloTries++
        helloId = newId()
        sendLine(JSONObject().put("v", 1).put("id", helloId).put("op", "hello"))
    }

    // ---------------- 받기 ----------------

    private fun onBytes(v: ByteArray) {
        buf.append(String(v, Charsets.UTF_8))
        while (true) {
            val nl = buf.indexOf("\n")
            if (nl < 0) break
            val line = buf.substring(0, nl).trim()
            buf.delete(0, nl + 1)
            if (line.isNotEmpty()) try { onLine(JSONObject(line)) } catch (_: Exception) {}
        }
        if (buf.length > 4096) buf.setLength(0)
    }

    private fun onLine(o: JSONObject) {
        if (o.has("ev")) {
            when (o.optString("ev")) {
                "typed", "aborted" -> events.remove(o.optInt("re"))?.invoke(o)
                "usb" -> hello?.put("usb", o.optBoolean("mounted"))
                "leds" -> hello?.put("leds", JSONObject().put("caps", o.optBoolean("caps")).put("num", o.optBoolean("num")))
            }
            return
        }
        if (!o.has("re")) return
        val re = o.optInt("re", -1)
        if (re == helloId && !helloOk) {
            if (o.optBoolean("ok")) {
                helloOk = true
                hello = o
                val m = o.optInt("mtu", 0)
                if (m >= 23) mtu = m
                log("$name 준비됨(펌웨어 ${o.optString("fw")})")
                finishWaiters(null)
            } else {
                close(Fail(7, "상자가 연결을 거절함(${o.optString("err")})"))
            }
            return
        }
        replies.remove(re)?.invoke(o)
    }

    // ---------------- 요청 ----------------

    /** 요청 하나 보내고 응답(못 받으면 null)을 [timeoutMs] 안에 받는다. 붙어 있어야 한다. */
    fun request(op: String, timeoutMs: Long, fill: JSONObject.() -> Unit = {}, done: (JSONObject?) -> Unit): Int {
        val id = newId()
        val o = JSONObject().put("v", 1).put("id", id).put("op", op)
        o.fill()
        var called = false
        val finish: (JSONObject?) -> Unit = { r -> if (!called) { called = true; replies.remove(id); idleLater(); done(r) } }
        replies[id] = finish
        main.postDelayed({ if (replies.containsKey(id)) finish(null) }, timeoutMs)
        main.removeCallbacks(idle)
        sendLine(o)
        return id
    }

    /** [re] 요청의 typed/aborted 알림을 [timeoutMs] 안에 기다린다(못 받으면 null). */
    fun waitEvent(re: Int, timeoutMs: Long, done: (JSONObject?) -> Unit) {
        var called = false
        val finish: (JSONObject?) -> Unit = { r -> if (!called) { called = true; events.remove(re); idleLater(); done(r) } }
        events[re] = finish
        main.removeCallbacks(idle)
        main.postDelayed({ if (events.containsKey(re)) finish(null) }, timeoutMs)
    }

    /** hello 를 다시 보내 지금 상태(usb, Caps Lock)를 새로 받는다. */
    fun refreshHello(done: (JSONObject?) -> Unit) {
        request("hello", 3000L) { r -> if (r != null && r.optBoolean("ok")) hello = r; done(r) }
    }

    companion object {
        const val IDLE_MS = 45_000L
        const val CONNECT_MS = 15_000L
        val SVC: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val RX: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val TX: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
