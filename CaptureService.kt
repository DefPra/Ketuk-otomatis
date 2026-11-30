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
        private const val POLL_MS = 16L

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

        // Scan rak membaca potongan kecil tiap label (bukan seluruh panel): jauh lebih sedikit piksel.
        private const val STRIP_W = 0.080f   // lebar strip, pecahan lebar layar
        private const val STRIP_H = 0.027f   // tinggi strip, pecahan tinggi layar (di atas label harga)
        private const val STRIP_GAP = 12     // jarak antar-strip pada gambar gabungan (piksel)
        // Label target belum terbaca: ulangi scan panel itu dengan gambar diperbesar 2x, lalu 3x.
        private const val MAX_SCAN_ATTEMPT = 2

        // Setelah cincin muncul/pindah/hilang, perubahan piksel di rak diabaikan sebentar
        // (kalau tidak, cincin sendiri terbaca sebagai "rak bergerak").
        private const val RING_MUTE_MS = 300L
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var cardBmp: Bitmap? = null      // dipakai ulang tiap frame (OCR kartu satu per satu)
    private var cardBytes: ByteArray? = null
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
    private var scanAttempt = 0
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
        if (!firstTime) requestScan()
    }

    // Salin hanya area yang dibutuhkan langsung dari buffer layar (bukan seluruh frame ±12 MB).
    private fun copyRows(
        buf: ByteBuffer, rowStride: Int, pixStride: Int,
        x0: Int, y0: Int, cw: Int, ch: Int, dst: ByteArray, dstOff: Int = 0
    ) {
        val src = buf.duplicate()
        val rb = cw * pixStride
        for (row in 0 until ch) {
            src.position((y0 + row) * rowStride + x0 * pixStride)
            src.get(dst, dstOff + row * rb, rb)
        }
    }

    // Gambar gabungan 10 strip label dari satu panel (kolom*5 + baris), dipakai sekali lalu di-recycle.
    private fun cropStrips(
        buf: ByteBuffer, rowStride: Int, pixStride: Int, iw: Int, ih: Int,
        left: Boolean, scale: Int
    ): Bitmap {
        val xs = if (left) LEFT_X else RIGHT_X
        val sw = (iw * STRIP_W).toInt()
        val sh = (ih * STRIP_H).toInt()
        val total = 10 * sh + 9 * STRIP_GAP
        val arr = ByteArray(sw * total * pixStride)
        var i = 3
        while (i < arr.size) { arr[i] = 0xFF.toByte(); i += pixStride }   // alpha penuh, celah hitam
        for (k in 0 until 10) {
            val cx = (iw * xs[k / 5]).toInt()
            val cy = (ih * LABEL_Y[k % 5]).toInt()
            val x0 = (cx - sw / 2).coerceIn(0, iw - sw)
            val y0 = (cy - sh / 2).coerceIn(0, ih - sh)
            copyRows(buf, rowStride, pixStride, x0, y0, sw, sh, arr, k * (sh + STRIP_GAP) * sw * pixStride)
        }
        val bmp = Bitmap.createBitmap(sw, total, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(arr))
        if (scale <= 1) return bmp
        val big = Bitmap.createScaledBitmap(bmp, sw * scale, total * scale, true)
        bmp.recycle()
        return big
    }

    // Potongan kartu pesanan: bitmap dan array dipakai ulang, tanpa alokasi per frame.
    private fun cropCard(buf: ByteBuffer, rowStride: Int, pixStride: Int, iw: Int, ih: Int): Bitmap {
        val x0 = (iw * CROP_L).toInt()
        val y0 = (ih * CROP_T).toInt()
        val cw = (iw * (CROP_R - CROP_L)).toInt()
        val ch = (ih * (CROP_B - CROP_T)).toInt()
        val bmp = cardBmp?.takeIf { it.width == cw && it.height == ch }
            ?: Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888).also {
                cardBmp?.recycle()
                cardBmp = it
            }
        val need = cw * ch * pixStride
        val arr = cardBytes?.takeIf { it.size == need } ?: ByteArray(need).also { cardBytes = it }
        copyRows(buf, rowStride, pixStride, x0, y0, cw, ch, arr)
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(arr))
        return bmp
    }

    private fun capture() {
        val (w, h, dpi) = realSize()
        ensureDisplay(w, h, dpi)
        val now = System.currentTimeMillis()

        // Rak sudah diam sesudah animasi acak: baca ulang posisi, sekali saja.
        // (Dicek tiap tick, bukan per frame: layar yang diam tidak menghasilkan frame baru.)
        if (motion.settled(now)) {
            parser.resetSlots()
            requestScan()
        }

        val image = reader?.acquireLatestImage() ?: return

        var scan = false
        var cardCrop: Bitmap? = null
        var firstCrop: Bitmap? = null
        var secondCrop: Bitmap? = null
        var firstLeft = true
        val attempt = scanAttempt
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

            scan = scanRequested && !motion.moving

            val buf = plane.buffer
            if (scan) {
                // Panel tempat produk target berada dulu. Panel satunya hanya di percobaan pertama.
                firstLeft = parser.targetIsLeft() != false
                firstCrop = cropStrips(buf, plane.rowStride, plane.pixelStride, image.width, image.height,
                    firstLeft, attempt + 1)
                if (attempt == 0) {
                    secondCrop = cropStrips(buf, plane.rowStride, plane.pixelStride, image.width,
                        image.height, !firstLeft, 1)
                }
            } else {
                cardCrop = cropCard(buf, plane.rowStride, plane.pixelStride, image.width, image.height)
            }
        } finally {
            image.close()
        }

        busy = true
        val fc = firstCrop
        val sc = secondCrop
        val cc = cardCrop
        if (scan && fc != null) {
            scanRequested = false
            scanPanels(fc, sc, firstLeft, attempt)
        } else if (cc != null) {
            recognizer.process(InputImage.fromBitmap(cc, 0))
                .addOnSuccessListener { text ->
                    applyResult(parser.parse(text, w), w, h)
                }
                .addOnCompleteListener {
                    busy = false   // cardBmp dipakai ulang, jangan di-recycle
                }
        } else {
            busy = false
        }
    }

    // Minta scan rak. Hasil scan yang sedang berjalan dibuang; cincin lama disembunyikan.
    private fun requestScan() {
        scanEpoch++
        scanRequested = true
        scanAttempt = 0
        hideRing()
    }

    // Panel target dibaca duluan (gambar kecil = cepat). Begitu selesai, `busy` dilepas supaya pembacaan
    // kartu jalan lagi; panel satunya menyusul di recognizerR sambil jalan. Kalau label target belum
    // terbaca, panel itu diulang dengan gambar lebih besar (hasil OCR yang sama tidak akan berubah
    // kalau gambarnya sama).
    private fun scanPanels(first: Bitmap, second: Bitmap?, firstLeft: Boolean, attempt: Int) {
        val epoch = scanEpoch
        val scale = attempt + 1
        val sh = (curH * STRIP_H).toInt()

        recognizer.process(InputImage.fromBitmap(first, 0))
            .addOnSuccessListener { t ->
                if (epoch != scanEpoch) return@addOnSuccessListener   // hasil basi
                parser.scanStrips(t, firstLeft, sh, STRIP_GAP, scale)
                showTargetHint(curW, curH)
            }
            .addOnCompleteListener {
                first.recycle()
                busy = false
                if (epoch != scanEpoch) {
                    second?.recycle()
                    return@addOnCompleteListener
                }
                if (parser.hasTarget() && parser.targetHint() == null && attempt < MAX_SCAN_ATTEMPT) {
                    scanAttempt = attempt + 1
                    scanRequested = true
                }
                if (second != null) {
                    recognizerR.process(InputImage.fromBitmap(second, 0))
                        .addOnSuccessListener { t ->
                            if (epoch != scanEpoch) return@addOnSuccessListener
                            parser.scanStrips(t, !firstLeft, sh, STRIP_GAP, 1)
                            showTargetHint(curW, curH)
                        }
                        .addOnCompleteListener { second.recycle() }
                }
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
            requestScan()
        } else if (r.completed) {
            // Produk selesai -> rak diacak. Cincin langsung hilang; scan menunggu rak diam.
            scanEpoch++
            scanRequested = false
            motion.expect(now)
            hideRing()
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
        cardBmp?.recycle()
        cardBmp = null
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
        const val START_RATIO = 0.15f   // rak diacak = banyak ikon pindah. Ketukan produk (animasi tekan)
                                        // hanya mengubah satu slot, jadi tidak boleh memicu ini.
        const val CONT_RATIO = 0.02f    // saat sudah bergerak: perubahan kecil pun masih dihitung bergerak
        const val MAX_MOVE_MS = 1500L   // batas aman: gerakan terus-menerus tidak boleh memblokir scan selamanya
        const val STILL_MS = 100L       // rak harus diam selama ini sebelum dianggap selesai
        const val EXPECT_GRACE_MS = 120L // sesudah produk selesai: tunggu animasi acak mulai sebelum menilai "diam"
    }

    private val n = COLS * ROWS * regions.size
    private var prev = IntArray(n)
    private var cur = IntArray(n)
    private var hasPrev = false
    private var lastMoveAt = 0L
    private var moveStartedAt = 0L
    private var muteUntil = 0L

    var moving = false
        private set

    fun reset() {
        hasPrev = false
    }

    // Produk baru selesai: rak PASTI akan diacak. Anggap sedang bergerak; kalau animasi tidak terlihat,
    // scan tetap jalan setelah masa tunggu singkat.
    fun expect(now: Long) {
        if (!moving) moveStartedAt = now
        moving = true
        lastMoveAt = now + EXPECT_GRACE_MS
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
            val ratio = if (moving) CONT_RATIO else START_RATIO
            changed = cnt >= (n * ratio).toInt().coerceAtLeast(1)
        }
        hasPrev = now >= muteUntil
        val t = prev
        prev = cur
        cur = t

        if (changed) {
            lastMoveAt = now
            if (!moving) {
                moving = true
                moveStartedAt = now
                return true
            }
        }
        return false
    }

    fun settled(now: Long): Boolean {
        if (moving && now >= muteUntil &&
            (now - lastMoveAt >= STILL_MS || now - moveStartedAt >= MAX_MOVE_MS)
        ) {
            moving = false
            return true
        }
        return false
    }
}
