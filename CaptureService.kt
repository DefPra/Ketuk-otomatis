package com.warung.hint

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.nio.ByteBuffer
import kotlin.math.abs

class CaptureService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.warung.hint.STOP"
        private const val CHANNEL_ID = "warung_hint"
        private const val NOTIF_ID = 7
        private const val POLL_MS = 30L

        // Area kartu PESANAN (pecahan dari lebar/tinggi layar). Hanya area ini yang dibaca OCR,
        // jadi jauh lebih cepat. Ubah kalau kartu pesanan terpotong.
        private const val CROP_L = 0.30f
        private const val CROP_R = 0.53f
        private const val CROP_T = 0.47f
        private const val CROP_B = 0.80f

        // Area dua panel produk (dibaca untuk tahu produk apa ada di slot mana).
        private const val PAN_T = 0.27f
        private const val PAN_B = 0.96f
        private const val PAN_L_L = 0.10f
        private const val PAN_L_R = 0.29f
        private const val PAN_R_L = 0.71f
        private const val PAN_R_R = 0.90f

        // Cincin overlay ikut tertangkap layar. Sebelum scan rak, cincin disembunyikan dan frame scan
        // baru diambil setelah jeda singkat ini supaya cincin sudah benar-benar hilang dari tangkapan.
        private const val RING_SETTLE_MS = 90L
        // Setelah cincin muncul/pindah/hilang, perubahan piksel di rak diabaikan sebentar
        // (kalau tidak, cincin sendiri terbaca sebagai "rak bergerak").
        private const val RING_MUTE_MS = 300L
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var frameBmp: Bitmap? = null
    private var curW = 0
    private var curH = 0

    private lateinit var wm: WindowManager
    private var overlay: OverlayView? = null
    private val ui = Handler(Looper.getMainLooper())
    // Dua recognizer: panel kiri dan kanan dibaca bersamaan. Pembacaan kartu pakai `recognizer`.
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val recognizerR = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val parser = OrderParser()
    private var busy = false
    private var running = false
    private var lastNotifText = ""
    private var lastGoodTime = 0L

    // Scan rak hanya jalan kalau diminta: pesanan baru, rak selesai bergerak, atau ukuran layar berubah.
    private var scanRequested = false
    private var scanNotBefore = 0L
    // Naik setiap posisi lama dibatalkan; hasil scan yang dimulai sebelumnya dibuang.
    private var scanEpoch = 0

    private val motion = RackMotion(
        listOf(
            floatArrayOf(PAN_L_L, PAN_T, PAN_L_R, PAN_B),
            floatArrayOf(PAN_R_L, PAN_T, PAN_R_R, PAN_B)
        )
    )
    private var ringPos: Pair<Float, Float>? = null

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                capture()
            } catch (e: Exception) {
                busy = false
            }
            ui.postDelayed(this, POLL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        createChannel()
        val notif = buildNotif("Memantau layar…")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        if (running) return START_NOT_STICKY

        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(code, data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, ui)

        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        addOverlay()
        running = true
        ui.post(tick)
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun realSize(): Triple<Int, Int, Int> {
        val m = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(m)
        return Triple(m.widthPixels, m.heightPixels, m.densityDpi)
    }

    private fun ensureDisplay(w: Int, h: Int, dpi: Int) {
        if (w == curW && h == curH && display != null) return
        val firstTime = display == null
        curW = w
        curH = h
        val old = reader
        val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = newReader
        if (display == null) {
            display = projection?.createVirtualDisplay(
                "warung-hint", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newReader.surface, null, null
            )
        } else {
            display?.resize(w, h, dpi)
            display?.surface = newReader.surface
        }
        old?.close()
        parser.resetSlots()
        scanEpoch++
        motion.reset()
        if (!firstTime) requestScan(System.currentTimeMillis())
    }

    private fun cropOf(fb: Bitmap, w: Int, h: Int, l: Float, t: Float, r: Float, b: Float): Bitmap {
        val x0 = (w * l).toInt()
        val y0 = (h * t).toInt()
        return Bitmap.createBitmap(fb, x0, y0, (w * (r - l)).toInt(), (h * (b - t)).toInt())
    }

    private fun capture() {
        val (w, h, dpi) = realSize()
        ensureDisplay(w, h, dpi)
        val now = System.currentTimeMillis()

        // Rak sudah diam ±150 ms sesudah animasi acak: baca ulang posisi, sekali saja.
        // (Dicek tiap tick, bukan per frame: layar yang diam tidak menghasilkan frame baru.)
        if (motion.settled(now)) {
            parser.resetSlots()
            requestScan(now)
        }

        val image = reader?.acquireLatestImage() ?: return

        var scan = false
        var cardCrop: Bitmap? = null
        var leftCrop: Bitmap? = null
        var rightCrop: Bitmap? = null
        try {
            val plane = image.planes[0]

            // Deteksi animasi acak selalu jalan, juga saat OCR sedang sibuk.
            if (motion.feed(plane.buffer, plane.rowStride, plane.pixelStride, image.width, image.height, now)) {
                // Rak mulai bergerak: semua posisi lama tidak berlaku, scan yang sedang jalan dibuang.
                scanEpoch++
                scanRequested = false
                parser.resetSlots()
                hideRing()
            }
            if (busy) return   // image ditutup di finally

            scan = scanRequested && now >= scanNotBefore && !motion.moving

            val rowPixels = plane.rowStride / plane.pixelStride
            val existing = frameBmp
            val fb: Bitmap =
                if (existing != null && existing.width == rowPixels && existing.height == image.height) {
                    existing
                } else {
                    existing?.recycle()
                    Bitmap.createBitmap(rowPixels, image.height, Bitmap.Config.ARGB_8888)
                        .also { frameBmp = it }
                }
            fb.copyPixelsFromBuffer(plane.buffer)
            if (scan) {
                leftCrop = cropOf(fb, image.width, image.height, PAN_L_L, PAN_T, PAN_L_R, PAN_B)
                rightCrop = cropOf(fb, image.width, image.height, PAN_R_L, PAN_T, PAN_R_R, PAN_B)
            } else {
                cardCrop = cropOf(fb, image.width, image.height, CROP_L, CROP_T, CROP_R, CROP_B)
            }
        } finally {
            image.close()
        }

        busy = true
        val lc = leftCrop
        val rc = rightCrop
        val cc = cardCrop
        if (scan && lc != null && rc != null) {
            scanRequested = false
            scanPanels(lc, rc, w, h)
        } else if (cc != null) {
            recognizer.process(InputImage.fromBitmap(cc, 0))
                .addOnSuccessListener { text ->
                    applyResult(parser.parse(text, w), w, h)
                }
                .addOnCompleteListener {
                    cc.recycle()
                    busy = false
                }
        } else {
            busy = false
        }
    }

    // Minta scan rak. Cincin disembunyikan dulu; frame scan diambil sesudah cincin hilang dari layar.
    private fun requestScan(now: Long) {
        scanRequested = true
        scanNotBefore = if (ringPos != null) now + RING_SETTLE_MS else now
        hideRing()
    }

    // Kiri dan kanan dibaca bersamaan. Begitu salah satu selesai dan posisi target ketemu,
    // lingkaran langsung muncul; panel satunya masih berjalan.
    private fun scanPanels(lc: Bitmap, rc: Bitmap, w: Int, h: Int) {
        val epoch = scanEpoch
        val offY = (h * PAN_T).toInt()
        val offL = (w * PAN_L_L).toInt()
        val offR = (w * PAN_R_L).toInt()
        var pending = 2

        fun ocr(client: TextRecognizer, bmp: Bitmap, offX: Int) {
            client.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { t ->
                    if (epoch != scanEpoch) return@addOnSuccessListener   // hasil basi
                    parser.scanPanel(t, offX, offY, w, h)
                    showTargetHint(w, h)
                }
                .addOnCompleteListener {
                    bmp.recycle()
                    pending--
                    if (pending == 0) busy = false
                }
        }

        // Panel tempat produk target berada diantrekan duluan.
        if (parser.targetIsLeft() != false) {
            ocr(recognizer, lc, offL)
            ocr(recognizerR, rc, offR)
        } else {
            ocr(recognizerR, rc, offR)
            ocr(recognizer, lc, offL)
        }
    }

    private fun showTargetHint(w: Int, h: Int) {
        val hint = parser.targetHint() ?: return
        lastGoodTime = System.currentTimeMillis()
        showRing(hint, w, h)
    }

    private fun applyResult(r: ParseResult, w: Int, h: Int) {
        val now = System.currentTimeMillis()
        if (r.newOrder) {
            // Posisi & known sudah dikosongkan parser. Scan rak sekarang, tanpa menunggu apa pun.
            scanEpoch++
            requestScan(now)
        }
        if (r.hint != null) {
            lastGoodTime = now
        } else if (!r.sawRows && now - lastGoodTime < 400) {
            // Bacaan gagal sesaat: pertahankan lingkaran terakhir agar tidak berkedip.
            return
        }
        showRing(r.hint, w, h)
        updateNotif(r)
    }

    private fun hideRing() = showRing(null, curW, curH)

    private fun showRing(hint: Hint?, w: Int, h: Int) {
        val pos = hint?.let { Pair(it.nx, it.ny) }
        if (pos != ringPos) {
            ringPos = pos
            // Cincin muncul/pindah/hilang mengubah piksel rak: jangan dihitung sebagai animasi acak.
            // Kalau rak memang sedang bergerak, tidak perlu di-mute.
            if (!motion.moving) motion.mute(System.currentTimeMillis() + RING_MUTE_MS)
        }
        overlay?.show(hint, w, h)
    }

    private fun addOverlay() {
        val v = OverlayView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 30) {
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        wm.addView(v, lp)
        overlay = v
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "Warung Hint", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(ch)
    }

    @Suppress("DEPRECATION")
    private fun buildNotif(text: String): Notification {
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Warung Hint aktif")
            .setContentText(text)
            .setOngoing(true)
            .addAction(0, "Berhenti", stop)
            .build()
    }

    private fun updateNotif(r: ParseResult) {
        val text = if (r.orders.isEmpty()) {
            "Menunggu pesanan…"
        } else {
            r.orders.joinToString(", ") { "${it.name} x${if (it.remaining < 0) "?" else it.remaining.toString()}" }
        }
        if (text == lastNotifText) return
        lastNotifText = text
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIF_ID, buildNotif(text))
    }

    override fun onDestroy() {
        running = false
        ui.removeCallbacksAndMessages(null)
        if (::wm.isInitialized) {
            overlay?.let {
                try {
                    wm.removeView(it)
                } catch (e: Exception) {
                }
            }
        }
        overlay = null
        display?.release()
        display = null
        reader?.close()
        reader = null
        frameBmp?.recycle()
        frameBmp = null
        projection?.stop()
        projection = null
        recognizer.close()
        recognizerR.close()
        super.onDestroy()
    }
}

// Mendeteksi animasi acak: bandingkan sampel piksel kasar di dua panel rak antar-frame.
// feed() = true saat rak MULAI bergerak. settled() = true sekali saja setelah rak diam stillMs.
private class RackMotion(private val regions: List<FloatArray>) {

    private companion object {
        const val COLS = 12
        const val ROWS = 20
        const val PIX_DELTA = 30        // selisih kecerahan (0..255) yang dihitung "berubah"
        const val MOVE_RATIO = 0.02f    // minimal 2% titik sampel berubah = rak bergerak
        const val STILL_MS = 150L       // rak harus diam selama ini sebelum dianggap selesai
    }

    private val n = COLS * ROWS * regions.size
    private var prev = IntArray(n)
    private var cur = IntArray(n)
    private var hasPrev = false
    private var lastMoveAt = 0L
    private var muteUntil = 0L

    var moving = false
        private set

    fun reset() {
        hasPrev = false
    }

    fun mute(until: Long) {
        muteUntil = until
        hasPrev = false
    }

    fun feed(buf: ByteBuffer, rowStride: Int, pixStride: Int, w: Int, h: Int, now: Long): Boolean {
        var k = 0
        for (rg in regions) {
            for (j in 0 until ROWS) {
                val y = (h * (rg[1] + (rg[3] - rg[1]) * (j + 0.5f) / ROWS)).toInt()
                for (i in 0 until COLS) {
                    val x = (w * (rg[0] + (rg[2] - rg[0]) * (i + 0.5f) / COLS)).toInt()
                    val o = y * rowStride + x * pixStride
                    cur[k++] = ((buf.get(o).toInt() and 0xFF) +
                        (buf.get(o + 1).toInt() and 0xFF) +
                        (buf.get(o + 2).toInt() and 0xFF)) / 3
                }
            }
        }

        var changed = false
        if (hasPrev && now >= muteUntil) {
            var cnt = 0
            for (i in 0 until n) if (abs(cur[i] - prev[i]) > PIX_DELTA) cnt++
            changed = cnt >= (n * MOVE_RATIO).toInt().coerceAtLeast(1)
        }
        hasPrev = now >= muteUntil
        val t = prev
        prev = cur
        cur = t

        if (changed) {
            lastMoveAt = now
            if (!moving) {
                moving = true
                return true
            }
        }
        return false
    }

    fun settled(now: Long): Boolean {
        if (moving && now >= muteUntil && now - lastMoveAt >= STILL_MS) {
            moving = false
            return true
        }
        return false
    }
}
