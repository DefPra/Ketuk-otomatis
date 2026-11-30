package com.warung.hint

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

class OverlayView(context: Context) : View(context) {

    private var hints: List<Hint> = emptyList()
    private var bw = 1
    private var bh = 1

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7f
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

    fun show(r: ParseResult, bmpW: Int, bmpH: Int) {
        hints = r.hints
        bw = if (bmpW > 0) bmpW else 1
        bh = if (bmpH > 0) bmpH else 1
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (hints.isEmpty()) return
        val sx = width.toFloat() / bw
        val sy = height.toFloat() / bh
        val radius = RING_RADIUS * height
        txt.textSize = radius * 0.6f
        for (h in hints) {
            val cx = h.cx * sx
            val cy = h.cy * sy
            canvas.drawCircle(cx, cy, radius, glow)
            canvas.drawCircle(cx, cy, radius, ring)
            val bx = cx + radius * 0.7f
            val by = cy - radius * 0.7f
            val br = radius * 0.36f
            canvas.drawCircle(bx, by, br, badge)
            canvas.drawText(h.count.toString(), bx, by + txt.textSize * 0.35f, txt)
        }
    }

    companion object {
        // Ukuran lingkaran sebagai pecahan tinggi layar. Ubah kalau terlalu besar/kecil.
        const val RING_RADIUS = 0.085f
    }
}
