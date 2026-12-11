package kr.boxphoto

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.view.Gravity
import android.view.ScaleGestureDetector
import android.view.View
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.camera.core.Camera
import androidx.camera.core.Preview
import androidx.camera.view.PreviewView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max

class CaptureService : LifecycleService() {

    companion object {
        const val ACTION_START = "kr.boxphoto.START"
        const val ACTION_SHOOT = "kr.boxphoto.SHOOT"
        const val ACTION_STOP = "kr.boxphoto.STOP"
        const val ACTION_OPEN = "kr.boxphoto.OPEN"     // 바로 카메라 창으로 시작
        private const val LONG_MS = 500L
        private const val CH = "box"
        private const val NID = 7
        private const val IDLE_MS = 120_000L   // 2분 안 찍으면 카메라 닫기
        private const val MAX_SIDE = 1920
        private const val SHOT_MS = 10_000L    // 찍은 사진 보여 주는 시간
        @Volatile var running = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var capture: ImageCapture? = null
    private var busy = false
    private var lastStatus = "대기 중"

    private var wm: WindowManager? = null
    private var bubble: FrameLayout? = null
    private var bubbleBg: GradientDrawable? = null

    private var camera: Camera? = null
    private var withPreview = false
    private var viewer: LinearLayout? = null
    private var viewerLp: WindowManager.LayoutParams? = null
    private var previewView: PreviewView? = null
    private var zoomLabel: TextView? = null
    private var shootBg: GradientDrawable? = null
    private var shotView: ImageView? = null

    private val hideShot = Runnable { hideShotNow() }

    // 끌 때 화면 아래 가운데에 나타나는 X(여기 놓으면 앱 끄기)
    private var trash: FrameLayout? = null
    private var trashBg: GradientDrawable? = null

    private val closeCamera = Runnable {
        if (viewer == null) { provider?.unbindAll(); capture = null; camera = null }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> { stopEverything(); return START_NOT_STICKY }
            ACTION_SHOOT -> { if (!running) startUp(); shoot() }
            ACTION_OPEN -> {
                if (!running) Config.setSizeIndex(this, 0)   // 처음 뜰 때는 작은 크기(40%)
                startUp(viewerFirst = true)
                if (viewer == null) openViewer()
            }
            else -> startUp()
        }
        return START_NOT_STICKY
    }

    private fun startUp(viewerFirst: Boolean = false) {
        if (running) return
        makeChannel()
        ServiceCompat.startForeground(
            this, NID, buildNotification(),
            if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0
        )
        running = true
        if (!viewerFirst) showBubble()
    }

    /** 움직이지 않고 꾹 누르면 설정 화면 열기 */
    private fun openSettings() {
        vibrate(30)
        hideTrash()
        startActivity(
            Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_SETTINGS, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        )
    }

    private fun stopEverything() {
        hideTrash()
        running = false
        main.removeCallbacks(closeCamera)
        provider?.unbindAll()
        removeViewer()
        removeBubble()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** 최근 앱 화면에서 "모두 닫기"나 밀어서 닫으면 카메라 창·알림까지 같이 끔 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        stopEverything()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        hideTrash()
        running = false
        removeViewer()
        removeBubble()
        provider?.unbindAll()
        worker.shutdown()
        super.onDestroy()
    }

    // ---------- 알림 ----------
    private fun makeChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null) {
            val ch = NotificationChannel(CH, "박스 사진", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
    }

    private fun pi(action: String, code: Int): PendingIntent =
        PendingIntent.getService(
            this, code, Intent(this, CaptureService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 3, Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_SETTINGS, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("박스 사진")
            .setContentText(lastStatus)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "찍기", pi(ACTION_SHOOT, 1))
            .addAction(0, "끄기", pi(ACTION_STOP, 2))
            .build()
    }

    private fun setStatus(s: String) {
        lastStatus = s
        if (running) getSystemService(NotificationManager::class.java).notify(NID, buildNotification())
    }

    // ---------- 떠 있는 버튼 ----------
    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        if (bubble != null || !Settings.canDrawOverlays(this)) return
        val wm = getSystemService(WindowManager::class.java).also { this.wm = it }
        val size = dp(64)
        val bg = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(COLOR_IDLE) }
        bubbleBg = bg
        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_stat)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val view = FrameLayout(this).apply {
            background = bg
            elevation = dp(6).toFloat()
            alpha = 0.9f
            addView(icon, FrameLayout.LayoutParams(size, size))
        }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // 포커스를 안 가져가서 클로드 음성 대화가 앞에 그대로 있음
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = resources.displayMetrics.widthPixels - size - dp(12)
            y = resources.displayMetrics.heightPixels / 3
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false; var longed = false
        val longPress = Runnable { if (!moved) { longed = true; openSettings() } }
        view.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false; longed = false
                    main.postDelayed(longPress, LONG_MS); true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!moved && !longed && (abs(dx) > dp(8) || abs(dy) > dp(8))) {
                        moved = true; main.removeCallbacks(longPress); showTrash()
                    }
                    if (moved) {
                        lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt()
                        wm.updateViewLayout(view, lp)
                        markTrash(overTrash(e.rawX, e.rawY))
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    if (longed) Unit
                    else if (!moved) openViewer()
                    else if (overTrash(e.rawX, e.rawY)) { vibrate(40); stopEverything() }
                    else hideTrash()
                    true
                }
                MotionEvent.ACTION_CANCEL -> { main.removeCallbacks(longPress); hideTrash(); true }
                else -> false
            }
        }
        wm.addView(view, lp)
        bubble = view
    }

    private fun removeBubble() {
        bubble?.let { runCatching { wm?.removeView(it) } }
        bubble = null
    }

    private fun bubbleColor(c: Int) = main.post { bubbleBg?.setColor(c); shootBg?.setColor(c) }

    // ---------- 찍기 ----------
    private fun shoot() {
        if (busy) return
        if (Config.url(this).isBlank()) { setStatus("앱에서 주소를 먼저 넣어 주세요"); flash(COLOR_FAIL); return }
        busy = true
        bubbleColor(COLOR_BUSY)
        setStatus("찍는 중")
        main.removeCallbacks(closeCamera)
        withCamera { ic ->
            ic.takePicture(worker, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val (jpeg, bmp) = try { toJpeg(image) } finally { image.close() }
                    main.post { setStatus("올리는 중"); showShot(bmp) }
                    val name = "box_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.KOREA).format(Date()) + ".jpg"
                    val err = Uploader.upload(Config.url(this@CaptureService), name, jpeg)
                    main.post { done(err, name) }
                }
                override fun onError(e: ImageCaptureException) {
                    main.post { done("카메라 오류", "") }
                }
            })
        }
    }

    private fun done(err: String?, name: String) {
        busy = false
        main.postDelayed(closeCamera, IDLE_MS)
        val t = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())
        if (err == null) {
            setStatus("$t 보냄 ($name)")
            vibrate(60)
            flash(COLOR_OK)
        } else {
            setStatus("$t 실패: $err")
            vibrate(300)
            flash(COLOR_FAIL)
        }
    }

    private fun flash(c: Int) {
        bubbleColor(c)
        main.postDelayed({ if (!busy) { bubbleBg?.setColor(COLOR_IDLE); shootBg?.setColor(COLOR_IDLE) } }, 1500)
    }

    /** 카메라 연결. preview=true면 미리보기 창에도 화면을 보냄 */
    private fun withCamera(preview: Boolean = withPreview, block: (ImageCapture) -> Unit) {
        val cur = capture
        if (cur != null && preview == withPreview) { block(cur); return }
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            try {
                val p = f.get().also { provider = it }
                val ic = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                p.unbindAll()
                val pv = previewView
                camera = if (preview && pv != null) {
                    val pre = Preview.Builder().build().also { it.setSurfaceProvider(pv.surfaceProvider) }
                    p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pre, ic)
                } else {
                    p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, ic)
                }
                withPreview = preview && pv != null
                capture = ic
                block(ic)
            } catch (e: Exception) {
                done("카메라를 열 수 없음", "")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // ---------- 미리보기 창 ----------
    @SuppressLint("ClickableViewAccessibility")
    private fun openViewer(keepX: Int? = null, keepY: Int? = null) {
        if (viewer != null) return
        val wm = this.wm ?: getSystemService(WindowManager::class.java).also { this.wm = it }
        val dm = resources.displayMetrics
        val w = (minOf(dm.widthPixels, dm.heightPixels) * Config.SIZES[Config.sizeIndex(this)]).toInt()
        val h = w * 4 / 3

        val handle = TextView(this).apply {
            text = "≡ 끌어서 옮기기"
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#CC222222"))
            setPadding(0, dp(6), 0, dp(6))
        }
        val pv = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
        }
        previewView = pv
        // 방금 찍은 사진을 카메라 화면 위에 잠깐 보여 줌. 누르면 바로 카메라로.
        val shot = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            setOnClickListener { hideShotNow() }
        }
        shotView = shot
        val camBox = FrameLayout(this).apply {
            addView(pv, FrameLayout.LayoutParams(w, h))
            addView(shot, FrameLayout.LayoutParams(w, h))
        }
        val zoom = TextView(this).apply {
            text = "1.0x"; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            // 누르면 확대 풀고 1배로
            setOnClickListener {
                val cam = camera ?: return@setOnClickListener
                val st = cam.cameraInfo.zoomState.value
                val r = if (st != null) 1f.coerceIn(st.minZoomRatio, st.maxZoomRatio) else 1f
                cam.cameraControl.setZoomRatio(r)
                text = String.format(Locale.US, "%.1fx", r)
            }
        }
        zoomLabel = zoom
        fun barButton(label: String, color: Int, onClick: () -> Unit) = TextView(this).apply {
            text = label; textSize = 14f; maxLines = 1; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(color) }
                .also { if (label == "찍기") shootBg = it }
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { onClick() }
        }
        val shootBtn = barButton("찍기", COLOR_IDLE) { shoot() }
        val closeBtn = barButton("접기", Color.parseColor("#555555")) { closeViewer() }
        val sizeBtn = barButton("크기", Color.parseColor("#555555")) {
            Config.setSizeIndex(this, (Config.sizeIndex(this) + 1) % Config.SIZES.size)
            val x = viewerLp?.x; val y = viewerLp?.y
            removeViewer()
            provider?.unbindAll(); capture = null; camera = null; withPreview = false
            openViewer(x, y)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#CC222222"))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            // 찍기는 왼쪽 끝, 나머지 버튼과 간격 넓게
            addView(shootBtn, LinearLayout.LayoutParams(0, dp(44), 2f).apply { marginEnd = dp(16) })
            addView(closeBtn, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) })
            addView(sizeBtn, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) })
            addView(zoom, LinearLayout.LayoutParams(0, dp(44), 1f))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            elevation = dp(8).toFloat()
            addView(camBox, LinearLayout.LayoutParams(w, h))
            addView(bar, LinearLayout.LayoutParams(w, WRAP))
            addView(handle, LinearLayout.LayoutParams(w, WRAP))
        }
        val lp = WindowManager.LayoutParams(
            WRAP, WRAP,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 처음 뜰 때는 화면 왼쪽 위 모서리(상태 표시줄 바로 아래)에 붙임
            x = (keepX ?: 0).coerceIn(0, maxOf(0, dm.widthPixels - w))
            y = keepY ?: statusBarHeight()
        }
        viewerLp = lp

        // 손잡이를 끌어 창 옮기기
        var downX = 0f; var downY = 0f; var sx = 0; var sy = 0; var hMoved = false; var hLonged = false
        val hLong = Runnable { if (!hMoved) { hLonged = true; openSettings() } }
        handle.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; sx = lp.x; sy = lp.y; hMoved = false; hLonged = false
                    main.postDelayed(hLong, LONG_MS); true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!hMoved && !hLonged && (abs(dx) > dp(8) || abs(dy) > dp(8))) {
                        hMoved = true; main.removeCallbacks(hLong); showTrash()
                    }
                    if (hMoved) {
                        lp.x = sx + dx.toInt(); lp.y = sy + dy.toInt()
                        wm.updateViewLayout(root, lp)
                        markTrash(overTrash(e.rawX, e.rawY))
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(hLong)
                    if (hMoved && overTrash(e.rawX, e.rawY)) { vibrate(40); stopEverything() } else hideTrash()
                    true
                }
                MotionEvent.ACTION_CANCEL -> { main.removeCallbacks(hLong); hideTrash(); true }
                else -> true
            }
        }
        // 두 손가락으로 확대, 한 번 누르면 초점 맞추기
        val scaler = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val cam = camera ?: return true
                val st = cam.cameraInfo.zoomState.value ?: return true
                val r = (st.zoomRatio * d.scaleFactor).coerceIn(st.minZoomRatio, st.maxZoomRatio)
                cam.cameraControl.setZoomRatio(r)
                zoom.text = String.format(Locale.US, "%.1fx", r)
                return true
            }
        })
        var pDownX = 0f; var pDownY = 0f; var pLonged = false; var pMulti = false
        val pLong = Runnable { if (!pMulti) { pLonged = true; openSettings() } }
        pv.setOnTouchListener { v, e ->
            scaler.onTouchEvent(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pDownX = e.rawX; pDownY = e.rawY; pLonged = false; pMulti = false
                    main.postDelayed(pLong, LONG_MS)
                }
                MotionEvent.ACTION_POINTER_DOWN -> { pMulti = true; main.removeCallbacks(pLong) }
                MotionEvent.ACTION_MOVE -> if (abs(e.rawX - pDownX) > dp(8) || abs(e.rawY - pDownY) > dp(8)) {
                    pMulti = true; main.removeCallbacks(pLong)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> main.removeCallbacks(pLong)
            }
            if (e.action == MotionEvent.ACTION_UP && !pLonged && !pMulti && !scaler.isInProgress && e.pointerCount == 1) {
                val pt = pv.meteringPointFactory.createPoint(e.x, e.y)
                camera?.cameraControl?.startFocusAndMetering(
                    androidx.camera.core.FocusMeteringAction.Builder(pt).build()
                )
                v.performClick()
            }
            true
        }

        removeBubble()
        wm.addView(root, lp)
        viewer = root
        main.removeCallbacks(closeCamera)
        withCamera(preview = true) { }
    }

    private fun closeViewer() {
        removeViewer()
        provider?.unbindAll(); capture = null; camera = null; withPreview = false
        if (running) showBubble()
    }

    private fun removeViewer() {
        main.removeCallbacks(hideShot)
        viewer?.let { runCatching { wm?.removeView(it) } }
        viewer = null; previewView = null; zoomLabel = null; viewerLp = null; shootBg = null; shotView = null
    }

    // ---------- 끄기 X ----------
    private fun showTrash() {
        if (trash != null) return
        val wm = this.wm ?: return
        val size = dp(72)
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL; setColor(Color.parseColor("#B3222222"))
            setStroke(dp(2), Color.WHITE)
        }
        trashBg = bg
        val x = TextView(this).apply {
            text = "✕"; textSize = 30f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        }
        val v = FrameLayout(this).apply {
            background = bg
            addView(x, FrameLayout.LayoutParams(size, size))
        }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(48)
        }
        runCatching { wm.addView(v, lp); trash = v }
    }

    private fun hideTrash() {
        trash?.let { runCatching { wm?.removeView(it) } }
        trash = null; trashBg = null
    }

    /** 손가락이 X 근처(지름의 1.5배 안)에 있는지 */
    private fun overTrash(rx: Float, ry: Float): Boolean {
        val t = trash ?: return false
        if (t.width == 0) return false
        val loc = IntArray(2); t.getLocationOnScreen(loc)
        val cx = loc[0] + t.width / 2f; val cy = loc[1] + t.height / 2f
        val r = t.width * 0.9f
        return (rx - cx) * (rx - cx) + (ry - cy) * (ry - cy) <= r * r
    }

    private fun markTrash(on: Boolean) {
        trashBg?.setColor(if (on) COLOR_FAIL else Color.parseColor("#B3222222"))
        trash?.scaleX = if (on) 1.2f else 1f; trash?.scaleY = if (on) 1.2f else 1f
    }

    private fun showShot(bmp: Bitmap) {
        val v = shotView ?: return
        v.setImageBitmap(bmp)
        v.visibility = View.VISIBLE
        main.removeCallbacks(hideShot)
        main.postDelayed(hideShot, SHOT_MS)
    }

    private fun hideShotNow() {
        main.removeCallbacks(hideShot)
        shotView?.let { it.visibility = View.GONE; it.setImageDrawable(null) }
    }

    private fun toJpeg(image: ImageProxy): Pair<ByteArray, Bitmap> {
        var bmp = image.toBitmap()
        val rot = image.imageInfo.rotationDegrees
        val scale = MAX_SIDE.toFloat() / max(bmp.width, bmp.height)
        val m = Matrix()
        if (scale < 1f) m.postScale(scale, scale)
        if (rot != 0) m.postRotate(rot.toFloat())
        if (!m.isIdentity) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        return out.toByteArray() to bmp
    }

    private fun vibrate(ms: Long) {
        val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
        v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @SuppressLint("InternalInsetResource", "DiscouragedApi")
    private fun statusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(24)
    }
}

private const val WRAP = -2 // WRAP_CONTENT
private val COLOR_IDLE = Color.parseColor("#1E6FD9")
private val COLOR_BUSY = Color.parseColor("#F59E0B")
private val COLOR_OK = Color.parseColor("#16A34A")
private val COLOR_FAIL = Color.parseColor("#DC2626")
