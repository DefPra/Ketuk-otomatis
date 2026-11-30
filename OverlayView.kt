package com.warung.hint

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

class OverlayView(context: Context) : View(context) {

    private var hint: Hint? = null
    private var bw = 1
    private var bh = 1

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 8f
        color = 0xFFFFEB3B.toInt()
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x40FFEB3B
    }
    private val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFE53935.toInt()
    }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val loc = IntArray(2)

    // h = null berarti tidak ada lingkaran. screenW/screenH = ukuran layar asli (piksel).
    fun show(h: Hint?, screenW: Int, screenH: Int) {
        hint = h
        bw = if (screenW > 0) screenW else 1
        bh = if (screenH > 0) screenH else 1
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val h = hint ?: return
        getLocationOnScreen(loc)
        val cx = h.nx * bw - loc[0]
        val cy = h.ny * bh - loc[1]
        val radius = RING_RADIUS * bh

        canvas.drawCircle(cx, cy, radius, glow)
        canvas.drawCircle(cx, cy, radius, ring)

        val br = radius * 0.6f
        val bx = cx + radius * 0.8f
        val by = cy - radius * 0.8f
        canvas.drawCircle(bx, by, br, badge)
        txt.textSize = br * 1.3f
        canvas.drawText(if (h.count < 0) "?" else h.count.toString(), bx, by + txt.textSize * 0.35f, txt)
    }

    companion object {
        // Ukuran lingkaran sebagai pecahan tinggi layar. Cukup kecil agar berhenti di atas label produk
        // (label tidak tertutup dan tidak ikut terbaca OCR). Ubah kalau terlalu besar/kecil.
        const val RING_RADIUS = 0.043f
    }
}
