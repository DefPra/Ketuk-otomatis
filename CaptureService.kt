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
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.Rect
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
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class CaptureService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.warung.hint.STOP"
        const val ACTION_TOGGLE = "com.warung.hint.TOGGLE_AUTO"
        private const val CHANNEL_ID = "warung_hint"
        private const val NOTIF_ID = 7
        private const val POLL_MS = 15L

        // Area kartu PESANAN (pecahan dari lebar/tinggi layar). Bagian bawah sengaja panjang
        // supaya pesanan dengan banyak baris tetap terbaca. Ubah kalau kartu terpotong.
        private const val CROP_L = 0.325f
        private const val CROP_R = 0.525f
        private const val CROP_T = 0.49f
        private const val CROP_B = 0.95f
        private const val CARD_SCALE = 0.8f   // perkecil sebelum OCR supaya lebih cepat

        // Area dua panel produk (dibaca untuk tahu produk apa ada di slot mana).
        private const val PAN_T = 0.27f
        private const val PAN_B = 0.96f
        private const val PAN_L_L = 0.10f
        private const val PAN_L_R = 0.29f
        private const val PAN_R_L = 0.71f
        private const val PAN_R_R = 0.90f
        private const val SCAN_MIN_GAP_MS = 400L
        private const val SCAN_EVERY_MS = 8000L

        private const val IGNORE_MS = 450L
        private const val IGNORE_AUTO_MS = 120L

        // Ketuk otomatis
        private const val TAP_DY = -0.026f       // geser titik ketuk ke tengah ikon (pecahan tinggi layar)
        private const val TAP_GAP_MS = 100L      // jeda minimum antar ketukan
        private const val TAP_TIMEOUT_MS = 800L  // tunggu angka berubah sebelum mengetuk ulang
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
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val parser = OrderParser()
    private var busy = false
    private var running = false
    private var lastNotifText = ""
    private var lastGoodTime = 0L

    // Penjadwalan baca panel
    private var lastScan = 0L
    private var lastPeriodic = 0L
    private var needScanSide = -1
    private var nextSide = 0

    // Status pesanan saat ini + pemantau perubahan angka (jalur cepat tanpa OCR)
    private var cur: List<PendingRow> = emptyList()
    private var watch: Rect? = null
    private var prevPatch: IntArray? = null
    private var ignoreUntil = 0L
    private var predictNs = 0L

    // Status ketuk otomatis
    private var awaiting = false
    private var awaitName = ""
    private var awaitRem = 0
    private var lastTapMs = 0L
    private var failCount = 0
    private var blockedName = ""
    private var blockedRem = -2

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                capture()
            } catch (e: Exception) {
                busy = false
            }
            try {
                autoStep()
            } catch (e: Exception) {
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
        if (intent?.action == ACTION_TOGGLE) {
            AutoPrefs.set(this, !AutoPrefs.enabled)
            resetAuto()
            lastNotifText = ""
            updateNotif(cur)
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
        AutoPrefs.load(this)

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
        cur = emptyList()
        watch = null
        prevPatch = null
    }

    private fun cardCrop(fb: Bitmap, w: Int, h: Int): Bitmap {
        val x0 = (w * CROP_L).toInt()
        val y0 = (h * CROP_T).toInt()
        val cw = (w * (CROP_R - CROP_L)).toInt()
        val ch = (h * (CROP_B - CROP_T)).toInt()
        val m = Matrix()
        m.setScale(CARD_SCALE, CARD_SCALE)
        return Bitmap.createBitmap(fb, x0, y0, cw, ch, m, true)
    }

    private fun panelCrop(fb: Bitmap, w: Int, h: Int, side: Int): Bitmap {
        val l = if (side == 0) PAN_L_L else PAN_R_L
        val r = if (side == 0) PAN_L_R else PAN_R_R
        val x0 = (w * l).toInt()
        val y0 = (h * PAN_T).toInt()
        return Bitmap.createBitmap(fb, x0, y0, (w * (r - l)).toInt(), (h * (PAN_B - PAN_T)).toInt())
    }

    private fun pickScanSide(now: Long): Int {
        if (now - lastScan < SCAN_MIN_GAP_MS) return -1
        if (needScanSide >= 0) return needScanSide
        if (parser.sideCount(0) == 0) return 0
        if (parser.sideCount(1) == 0) return 1
        if (now - lastPeriodic > SCAN_EVERY_MS) {
            lastPeriodic = now
            nextSide = 1 - nextSide
            return nextSide
        }
        return -1
    }

    private fun capture() {
        val (w, h, dpi) = realSize()
        ensureDisplay(w, h, dpi)

        val image = reader?.acquireLatestImage() ?: return
        val iw = image.width
        val ih = image.height
        val nowMs = System.currentTimeMillis()

        var card: Bitmap? = null
        var panel: Bitmap? = null
        var scanSide = -1
        var capNs = 0L
        try {
            val plane = image.planes[0]
            val buf = plane.buffer

            // Jalur cepat: cek apakah angka "x/y" pesanan teratas berubah (tanpa OCR).
            val wr = watch
            if (wr != null) checkWatch(buf, plane.rowStride, plane.pixelStride, iw, ih, wr, nowMs)

            if (!busy) {
                scanSide = pickScanSide(nowMs)
                val rowPixels = plane.rowStride / plane.pixelStride
                val existing = frameBmp
                val fb: Bitmap =
                    if (existing != null && existing.width == rowPixels && existing.height == ih) {
                        existing
                    } else {
                        existing?.recycle()
                        Bitmap.createBitmap(rowPixels, ih, Bitmap.Config.ARGB_8888)
                            .also { frameBmp = it }
                    }
                buf.rewind()
                fb.copyPixelsFromBuffer(buf)
                capNs = System.nanoTime()
                if (scanSide >= 0) {
                    panel = panelCrop(fb, iw, ih, scanSide)
                } else {
                    card = cardCrop(fb, iw, ih)
                }
            }
        } finally {
            image.close()
        }

        val cc = card
        val pc = panel
        if (cc != null) {
            busy = true
            val cNs = capNs
            recognizer.process(InputImage.fromBitmap(cc, 0))
                .addOnSuccessListener { text ->
                    // Abaikan hasil dari frame yang diambil sebelum perubahan angka terdeteksi.
                    if (cNs >= predictNs) {
                        val res = parser.parse(
                            text,
                            (iw * CARD_SCALE).toInt(),
                            (iw * CROP_L).toInt(),
                            (ih * CROP_T).toInt(),
                            CARD_SCALE
                        )
                        applyOcr(res)
                    }
                }
                .addOnCompleteListener {
                    cc.recycle()
                    busy = false
                }
        } else if (pc != null) {
            busy = true
            lastScan = nowMs
            val side = scanSide
            val offX = if (side == 0) (iw * PAN_L_L).toInt() else (iw * PAN_R_L).toInt()
            val offY = (ih * PAN_T).toInt()
            recognizer.process(InputImage.fromBitmap(pc, 0))
                .addOnSuccessListener { t -> parser.scanPanel(t, offX, offY, iw, ih) }
                .addOnCompleteListener {
                    pc.recycle()
                    if (needScanSide == side) needScanSide = -1
                    busy = false
                }
        }
    }

    // Bandingkan piksel kotak angka dengan frame sebelumnya. Kalau berubah banyak, anggap
    // kamu baru mengetuk: kurangi sisa langsung, tanpa menunggu OCR.
    private fun checkWatch(
        buf: ByteBuffer, rowStride: Int, pixStride: Int, iw: Int, ih: Int, r: Rect, nowMs: Long
    ) {
        val x0 = max(r.left, 0)
        val y0 = max(r.top, 0)
        val x1 = min(r.right, iw)
        val y1 = min(r.bottom, ih)
        if (x1 - x0 < 4 || y1 - y0 < 4) return
        val cols = (x1 - x0 + 1) / 2
        val rowsN = (y1 - y0 + 1) / 2
        val patch = IntArray(cols * rowsN)
        var k = 0
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val idx = y * rowStride + x * pixStride
                val rr = buf.get(idx).toInt() and 0xFF
                val gg = buf.get(idx + 1).toInt() and 0xFF
                val bb = buf.get(idx + 2).toInt() and 0xFF
                patch[k++] = (rr * 30 + gg * 59 + bb * 11) / 100
                x += 2
            }
            y += 2
        }
        val prev = prevPatch
        prevPatch = patch
        if (prev == null || prev.size != patch.size) return
        if (nowMs < ignoreUntil) return
        var diff = 0
        for (i in patch.indices) {
            if (abs(patch[i] - prev[i]) > 40) diff++
        }
        if (diff >= max(8, patch.size / 40)) onTap(nowMs)
    }

    private fun onTap(nowMs: Long) {
        val first = cur.firstOrNull() ?: return
        predictNs = System.nanoTime()
        ignoreUntil = nowMs + (if (autoOn()) IGNORE_AUTO_MS else IGNORE_MS)
        val rest = cur.drop(1)
        if (first.rem > 1) {
            cur = listOf(first.copy(rem = first.rem - 1)) + rest
            publish(true)
        } else {
            cur = rest
            publish(false)
        }
    }

    // Tampilkan lingkaran untuk pesanan teratas di `cur`.
    private fun publish(keepWatch: Boolean) {
        val first = cur.firstOrNull()
        val hint = if (first != null && first.hasSlot) {
            Hint(first.name, first.nx, first.ny, first.rem)
        } else {
            null
        }
        overlay?.show(hint, curW, curH)
        if (!keepWatch) {
            watch = null
            prevPatch = null
        }
        updateNotif(cur)
    }

    private fun nearRect(a: Rect, b: Rect): Boolean {
        return abs(a.left - b.left) <= 8 && abs(a.top - b.top) <= 8 &&
            abs(a.right - b.right) <= 8 && abs(a.bottom - b.bottom) <= 8
    }

    private fun applyOcr(r: ParseResult) {
        val now = System.currentTimeMillis()
        val first = r.pending.firstOrNull()
        if (first != null) {
            lastGoodTime = now
        } else if (!r.sawRows && now - lastGoodTime < 400) {
            // Bacaan gagal sesaat: pertahankan lingkaran terakhir agar tidak berkedip.
            return
        }
        if (r.scanSide >= 0) needScanSide = r.scanSide
        cur = r.pending

        val nw = first?.watch
        val old = watch
        if (nw == null || old == null || !nearRect(nw, old)) {
            watch = nw
            prevPatch = null
        }
        publish(true)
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

    private fun autoOn(): Boolean = AutoPrefs.enabled

    private fun resetAuto() {
        awaiting = false
        failCount = 0
        blockedName = ""
        blockedRem = -2
    }

    // Ketuk otomatis: ketuk produk yang sedang disorot, tunggu angkanya berkurang, ulangi.
    private fun autoStep() {
        if (!autoOn()) {
            awaiting = false
            return
        }
        val svc = AutoTapService.instance ?: return
        val first = cur.firstOrNull()
        if (first == null) {
            awaiting = false
            failCount = 0
            return
        }
        if (!first.hasSlot || first.rem < 1) return
        if (first.name == blockedName && first.rem == blockedRem) return

        val now = System.currentTimeMillis()
        // Hanya mengetuk kalau kartu pesanan baru saja terbaca (supaya tidak mengetuk aplikasi lain).
        if (now - lastGoodTime > 1000) return
        if (awaiting) {
            if (first.name != awaitName || first.rem != awaitRem) {
                // Angka berubah: ketukan sebelumnya berhasil.
                awaiting = false
                failCount = 0
            } else if (now - lastTapMs > TAP_TIMEOUT_MS) {
                awaiting = false
                failCount++
                if (failCount >= 3) {
                    // 3 ketukan tanpa efek: berhenti di kondisi ini supaya tidak mengetuk sembarangan.
                    blockedName = first.name
                    blockedRem = first.rem
                    failCount = 0
                    return
                }
            } else {
                return
            }
        }
        if (now - lastTapMs < TAP_GAP_MS) return

        val x = first.nx * curW
        val y = (first.ny + TAP_DY) * curH
        svc.tapAt(x, y)
        awaiting = true
        awaitName = first.name
        awaitRem = first.rem
        lastTapMs = now
    }

    @Suppress("DEPRECATION")
    private fun buildNotif(text: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, CaptureService::class.java).setAction(ACTION_STOP), flags
        )
        val toggle = PendingIntent.getService(
            this, 1,
            Intent(this, CaptureService::class.java).setAction(ACTION_TOGGLE), flags
        )
        val auto = autoOn()
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(if (auto) "Warung Hint aktif (AUTO KLIK)" else "Warung Hint aktif")
            .setContentText(text)
            .setOngoing(true)
            .addAction(0, if (auto) "Matikan auto" else "Nyalakan auto", toggle)
            .addAction(0, "Berhenti", stop)
            .build()
    }

    private fun updateNotif(rows: List<PendingRow>) {
        var text = if (rows.isEmpty()) {
            "Menunggu pesanan…"
        } else {
            rows.joinToString(", ") {
                "${it.name} x${if (it.rem < 0) "?" else it.rem.toString()}"
            }
        }
        if (autoOn() && AutoTapService.instance == null) text += " · aksesibilitas belum aktif"
        val key = text + autoOn()
        if (key == lastNotifText) return
        lastNotifText = key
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
        super.onDestroy()
    }
}
