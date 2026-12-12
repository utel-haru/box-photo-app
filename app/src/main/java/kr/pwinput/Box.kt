package kr.pwinput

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
 * 타이핑 상자(TypeBox) 블루투스 연결. 규약 v1(docs/PROTOCOL.md):
 * 노르딕 UART 서비스, 한 줄 JSON + "\n", 첫 hello 응답 전에는 20바이트씩 쪼개 보냄.
 * 상자는 연결되면 스스로 페어링(6자리 번호)을 요청하고, 페어링 안 된 폰에는 아무것도 보내지 않는다.
 */
@SuppressLint("MissingPermission")
class Box(private val ctx: Context, private val listener: Listener) {

    enum class Link { OFF, CONNECTING, ON }

    interface Listener {
        fun onState(phone: Link, pc: Link, info: String)
        fun onTyped(re: Int, count: Int)
        fun onAborted(re: Int, count: Int, why: String)
        fun onReply(re: Int, ok: Boolean, err: String?)
    }

    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private var gatt: BluetoothGatt? = null
    private var rx: BluetoothGattCharacteristic? = null
    private var mtu = 23
    private var helloOk = false
    private var wanted = false
    private var scanning = false
    private var nextId = 1
    private var buf = StringBuilder()
    private val ops = ArrayDeque<() -> Unit>()
    private var opBusy = false
    private var helloTries = 0

    var phone = Link.OFF; private set
    var pc = Link.OFF; private set
    var info = "상자 꺼짐"; private set
    var fw = ""; private set
    var delayMs = 20; private set
    var mode = "hid"; private set

    private fun usbInfo(usb: Boolean) = when {
        mode == "serial" -> "상자가 시리얼 모드예요(키보드 모드로 바꿔 주세요)"
        usb -> "준비됨"
        else -> "상자를 PC USB에 꽂아 주세요"
    }

    val ready get() = phone == Link.ON && helloOk

    private fun emit(p: Link = phone, c: Link = pc, i: String = info) {
        phone = p; pc = c; info = i
        listener.onState(p, c, i)
    }

    // ---------------- 연결 ----------------

    /** 연결 유지 시작. 끊기면 몇 초마다 다시 붙는다. */
    fun start() {
        wanted = true
        if (gatt == null && !scanning) connect()
    }

    /** 연결 끊고 다시 붙지 않음(다른 사람이 상자를 쓸 수 있게). */
    fun stop() {
        wanted = false
        main.removeCallbacksAndMessages(null)
        stopScan()
        close()
        emit(Link.OFF, Link.OFF, "끊음")
    }

    fun reconnect() {
        close()
        wanted = true
        connect()
    }

    private fun close() {
        helloOk = false
        rx = null
        ops.clear(); opBusy = false
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
    }

    private fun retryLater() {
        if (!wanted) return
        main.postDelayed({ if (wanted && gatt == null && !scanning) connect() }, 4000)
    }

    private fun connect() {
        val a = adapter
        if (a == null || !a.isEnabled) {
            emit(Link.OFF, Link.OFF, "폰 블루투스가 꺼져 있어요")
            retryLater(); return
        }
        val bonded = try { a.bondedDevices.firstOrNull { (it.name ?: "").startsWith("TypeBox") } } catch (e: SecurityException) { null }
        if (bonded != null) {
            open(bonded)
        } else {
            scan()
        }
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val n = result.scanRecord?.deviceName ?: result.device.name ?: return
            if (!n.startsWith("TypeBox")) return
            main.post {
                if (!scanning) return@post
                stopScan()
                open(result.device)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post { scanning = false; emit(Link.OFF, Link.OFF, "상자 찾기 실패($errorCode)"); retryLater() }
        }
    }

    private fun scan() {
        val sc = adapter?.bluetoothLeScanner ?: run { retryLater(); return }
        scanning = true
        emit(Link.CONNECTING, Link.OFF, "상자 찾는 중")
        try {
            sc.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCb)
        } catch (e: Exception) {
            scanning = false; emit(Link.OFF, Link.OFF, "블루투스 권한이 필요해요"); return
        }
        main.postDelayed({
            if (scanning) {
                stopScan()
                emit(Link.OFF, Link.OFF, "상자를 못 찾았어요")
                retryLater()
            }
        }, 10000)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try { adapter?.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Exception) {}
    }

    private fun open(d: BluetoothDevice) {
        emit(Link.CONNECTING, Link.OFF, "상자에 연결 중")
        mtu = 23; helloOk = false; helloTries = 0; buf.setLength(0)
        gatt = d.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
    }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g != gatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    emit(Link.CONNECTING, Link.OFF, "상자 연결됨, 준비 중")
                    if (!g.requestMtu(247)) g.discoverServices()
                } else {
                    close()
                    emit(Link.OFF, Link.OFF, if (status == 0) "상자와 끊김" else "상자와 끊김($status)")
                    retryLater()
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
                if (r == null || t == null) {
                    close(); emit(Link.OFF, Link.OFF, "타이핑 상자가 아니에요"); retryLater(); return@post
                }
                rx = r
                g.setCharacteristicNotification(t, true)
                val d = t.getDescriptor(CCCD)
                if (d != null) enqueue { writeDesc(g, d) } else sendHello()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            main.post {
                if (g != gatt) return@post
                opDone()
                sendHello()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            main.post {
                if (g != gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS && !helloOk) {
                    // 페어링이 아직 안 됐을 때 흔함. 조금 뒤 hello 다시.
                    ops.clear()
                    opBusy = false
                    emit(Link.CONNECTING, Link.OFF, "페어링 기다리는 중")
                    if (helloTries < 8) main.postDelayed({ if (gatt == g && !helloOk) sendHello() }, 2500)
                    return@post
                }
                opDone()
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

    // ---------------- 쓰기 대기열 ----------------

    private fun enqueue(op: () -> Unit) {
        ops.add(op)
        if (!opBusy) next()
    }

    private fun next() {
        val op = ops.poll() ?: run { opBusy = false; return }
        opBusy = true
        op()
    }

    private fun opDone() {
        opBusy = false
        next()
    }

    @Suppress("DEPRECATION")
    private fun writeDesc(g: BluetoothGatt, d: BluetoothGattDescriptor) {
        val v = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, v)
        } else {
            d.value = v; g.writeDescriptor(d)
        }
    }

    @Suppress("DEPRECATION")
    private fun writeChunk(bytes: ByteArray) {
        val g = gatt ?: return opDone()
        val c = rx ?: return opDone()
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0
        } else {
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            c.value = bytes
            g.writeCharacteristic(c)
        }
        if (!ok) main.postDelayed({ opDone() }, 50)
    }

    private fun sendLine(o: JSONObject) {
        val bytes = (o.toString() + "\n").toByteArray(Charsets.UTF_8)
        val size = if (helloOk) minOf(mtu - 3, 180).coerceAtLeast(20) else 20
        var i = 0
        while (i < bytes.size) {
            val chunk = bytes.copyOfRange(i, minOf(bytes.size, i + size))
            enqueue { writeChunk(chunk) }
            i += size
        }
    }

    private fun request(op: String, fill: JSONObject.() -> Unit = {}): Int {
        val id = nextId++
        if (nextId > 1_000_000) nextId = 1
        val o = JSONObject().put("v", 1).put("id", id).put("op", op)
        o.fill()
        sendLine(o)
        return id
    }

    private var helloId = -1

    private fun sendHello() {
        helloTries++
        helloId = request("hello")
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
        if (o.has("re") && !o.has("ev")) {
            val re = o.optInt("re")
            val ok = o.optBoolean("ok")
            if (re == helloId) {
                if (ok) {
                    helloOk = true
                    fw = o.optString("fw")
                    o.optJSONObject("cfg")?.let { delayMs = it.optInt("delay_ms", delayMs) }
                    val m = o.optInt("mtu", 0)
                    if (m >= 23) mtu = m
                    mode = o.optString("mode", "hid")
                    val usb = o.optBoolean("usb", false)
                    emit(Link.ON, if (usb) Link.ON else Link.OFF, usbInfo(usb))
                } else {
                    emit(Link.CONNECTING, Link.OFF, "상자가 연결을 거절했어요(${o.optString("err")})")
                }
                return
            }
            listener.onReply(re, ok, if (ok) null else o.optString("err", "error"))
            return
        }
        when (o.optString("ev")) {
            "usb" -> {
                val m = o.optBoolean("mounted")
                emit(phone, if (m) Link.ON else Link.OFF, usbInfo(m))
            }
            "typed" -> listener.onTyped(o.optInt("re"), o.optInt("count"))
            "aborted" -> listener.onAborted(o.optInt("re"), o.optInt("count"), o.optString("why"))
        }
    }

    // ---------------- 명령 ----------------

    /** 글자 입력. 영문·숫자·기호(ASCII 0x20~0x7E)만, 512자까지. */
    fun type(text: String): Int = request("type") { put("text", text) }

    fun key(name: String): Int = request("key") { put("key", name) }

    fun abort(): Int = request("abort")

    companion object {
        val SVC: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val RX: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val TX: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        fun badChar(s: String): Char? = s.firstOrNull { it.code < 0x20 || it.code > 0x7E }
    }
}
