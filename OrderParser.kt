package com.warung.hint

import android.graphics.Rect
import com.google.mlkit.vision.text.Text
import kotlin.math.abs
import kotlin.math.max

// leftPanel = true untuk barang di panel kiri (DAPUR), false untuk panel kanan (MINUMAN & JAJAN).
class Product(val name: String, val leftPanel: Boolean) {
    val key: String = normalize(name)
}

// nx, ny = posisi lingkaran sebagai pecahan lebar/tinggi layar (0..1). count -1 = belum terbaca.
class Hint(val name: String, val nx: Float, val ny: Float, val count: Int)

// Satu baris pesanan yang belum selesai.
// rem = sisa jumlah (-1 = belum terbaca). watch = kotak angka "x/y" di layar penuh (piksel).
data class PendingRow(
    val name: String,
    val rem: Int,
    val hasSlot: Boolean,
    val nx: Float,
    val ny: Float,
    val watch: Rect?
)

// scanSide: sisi panel yang perlu dibaca ulang (0 kiri, 1 kanan, -1 tidak perlu).
class ParseResult(val pending: List<PendingRow>, val sawRows: Boolean, val scanSide: Int)

private class Ln(val raw: String, val box: Rect)
private class Frac(val ln: Ln, val done: Int, val total: Int)
private class Row(val p: Product, val rem: Int, val y: Float, val box: Rect?)

private const val UNKNOWN = Int.MIN_VALUE

fun normalize(s: String): String = s.lowercase().filter { it in 'a'..'z' }

// Posisi slot di panel (pecahan layar), diukur dari screenshot game (2576 x 1177).
// Isi tiap slot (produk apa di mana) DIBACA dari layar, karena susunannya diacak tiap pertandingan.
val LEFT_X = floatArrayOf(0.152f, 0.238f)
val RIGHT_X = floatArrayOf(0.759f, 0.844f)
val ROW_Y = floatArrayOf(0.319f, 0.460f, 0.602f, 0.743f, 0.885f)    // pusat lingkaran
val LABEL_Y = floatArrayOf(0.344f, 0.486f, 0.628f, 0.769f, 0.911f)  // posisi teks nama produk

// Daftar produk. Kalau ada barang baru di game, tambahkan di sini.
val CATALOG: List<Product> = listOf(
    Product("Kopi Sachet", true),
    Product("Beras", true),
    Product("Minyak Goreng", true),
    Product("Mie Rebus", true),
    Product("Deterjen", true),
    Product("Gula", true),
    Product("Telur", true),
    Product("Mie Goreng", true),
    Product("Sabun Mandi", true),
    Product("Teh Celup", true),
    Product("Es Krim", false),
    Product("Permen", false),
    Product("Susu Kotak", false),
    Product("Ciki", false),
    Product("Soda", false),
    Product("Roti", false),
    Product("Teh Botol", false),
    Product("Biskuit", false),
    Product("Kopi Susu", false),
    Product("Air Mineral", false)
)

private fun similarity(a: String, b: String): Double {
    if (a.isEmpty() || b.isEmpty()) return 0.0
    val dp = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
        var prev = dp[0]
        dp[0] = i
        for (j in 1..b.length) {
            val tmp = dp[j]
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + cost)
            prev = tmp
        }
    }
    return 1.0 - dp[b.length].toDouble() / max(a.length, b.length)
}

private fun toFull(b: Rect, offX: Int, offY: Int, scale: Float): Rect {
    val pad = 4
    return Rect(
        offX + (b.left / scale).toInt() - pad,
        offY + (b.top / scale).toInt() - pad,
        offX + (b.right / scale).toInt() + pad,
        offY + (b.bottom / scale).toInt() + pad
    )
}

class OrderParser {

    private val strictFrac = Regex("(\\d+)\\s*/\\s*(\\d+)")
    private val looseFrac = Regex("(\\d)\\s*[/|\\\\]\\s*(\\d)")
    private val priceRe = Regex("(?i)rp\\s*[\\d.,]+")

    // slot (id = sisi*10 + kolom*5 + baris; sisi 0 = kiri, 1 = kanan) -> kunci produk
    private val occupant = HashMap<Int, String>()
    private val known = HashMap<String, Int>()
    private var missCount = 0

    fun slotCount(): Int = occupant.size

    fun sideCount(side: Int): Int = occupant.keys.count { (it / 10) == side }

    fun resetSlots() {
        occupant.clear()
    }

    private fun findSlot(key: String): Int? {
        for ((id, k) in occupant) {
            if (k == key) return id
        }
        return null
    }

    private fun matchProduct(raw: String): Product? {
        val k = normalize(raw.replace(priceRe, ""))
        if (k.length < 3) return null
        var best: Product? = null
        var bestScore = 0.0
        for (p in CATALOG) {
            val s = similarity(k, p.key)
            if (s > bestScore) {
                bestScore = s
                best = p
            }
        }
        return if (bestScore >= 0.74) best else null
    }

    // Baca nama produk di salah satu panel. offX/offY = posisi potongan di layar penuh.
    fun scanPanel(text: Text, offX: Int, offY: Int, fullW: Int, fullH: Int) {
        for (b in text.textBlocks) {
            for (l in b.lines) {
                val box = l.boundingBox ?: continue
                if (l.text.any { it.isDigit() }) continue
                val p = matchProduct(l.text) ?: continue
                val nx = (offX + box.exactCenterX()) / fullW
                val ny = (offY + box.exactCenterY()) / fullH
                val left = nx < 0.5f
                if (p.leftPanel != left) continue
                val xs = if (left) LEFT_X else RIGHT_X
                val col = if (abs(nx - xs[0]) <= abs(nx - xs[1])) 0 else 1
                if (abs(nx - xs[col]) > 0.045f) continue
                var row = 0
                var bd = 9f
                for (r in 0..4) {
                    val d = abs(ny - LABEL_Y[r])
                    if (d < bd) {
                        bd = d
                        row = r
                    }
                }
                if (bd > 0.045f) continue
                val id = (if (left) 0 else 10) + col * 5 + row
                occupant.entries.removeAll { it.value == p.key && it.key != id }
                occupant[id] = p.key
            }
        }
    }

    // text = hasil OCR potongan kartu PESANAN (sudah diperkecil dengan faktor `scale`).
    // refW = lebar potongan (piksel, sudah diskala). offX/offY = posisi potongan di layar penuh.
    fun parse(text: Text, refW: Int, offX: Int, offY: Int, scale: Float): ParseResult {
        val lines = ArrayList<Ln>()
        for (b in text.textBlocks) {
            for (l in b.lines) {
                val box = l.boundingBox ?: continue
                lines.add(Ln(l.text, box))
            }
        }

        val rows = LinkedHashMap<String, Row>()
        val fracs = ArrayList<Frac>()
        val names = ArrayList<Pair<Ln, Product>>()

        fun addRow(p: Product, rem: Int, y: Float, box: Rect?) {
            val old = rows[p.key]
            if (old == null || (old.rem == UNKNOWN && rem != UNKNOWN)) {
                rows[p.key] = Row(p, rem, y, box)
            }
        }

        for (ln in lines) {
            val t = ln.raw.trim()
            val strict = strictFrac.find(t)
            if (strict != null) {
                val done = strict.groupValues[1].toIntOrNull()
                val total = strict.groupValues[2].toIntOrNull()
                if (done != null && total != null) {
                    val p = matchProduct(t.substring(0, strict.range.first))
                    if (p != null) {
                        addRow(p, total - done, ln.box.exactCenterY(), ln.box)
                    } else {
                        fracs.add(Frac(ln, done, total))
                    }
                }
                continue
            }
            if (t.length <= 7) {
                val mapped = t.map {
                    if (it == 'O' || it == 'o' || it == 'D' || it == 'Q') '0' else it
                }.joinToString("")
                val loose = looseFrac.find(mapped)
                if (loose != null) {
                    fracs.add(
                        Frac(ln, loose.groupValues[1].toInt(), loose.groupValues[2].toInt())
                    )
                    continue
                }
            }
            if (t.none { it.isDigit() }) {
                val p = matchProduct(t)
                if (p != null) names.add(Pair(ln, p))
            }
        }

        // Nama produk yang belum punya pecahan: cari pecahan di baris yang sama (sebelah kanan).
        for ((ln, p) in names) {
            val existing = rows[p.key]
            if (existing != null && existing.rem != UNKNOWN) continue
            val rowH = max(ln.box.height(), 1)
            var best: Frac? = null
            var bestGap = Int.MAX_VALUE
            for (f in fracs) {
                if (abs(f.ln.box.exactCenterY() - ln.box.exactCenterY()) > rowH * 1.2f) continue
                val gap = f.ln.box.left - ln.box.right
                if (gap < -rowH || gap > refW * 0.2f) continue
                if (gap < bestGap) {
                    bestGap = gap
                    best = f
                }
            }
            val b = best
            addRow(
                p,
                if (b != null) b.total - b.done else UNKNOWN,
                ln.box.exactCenterY(),
                b?.ln?.box
            )
        }

        // Urutkan dari baris paling atas di kartu; yang paling atas ditunjuk dulu.
        val sorted = rows.values.sortedBy { it.y }
        if (sorted.isEmpty()) {
            missCount++
            if (missCount > 10) known.clear()
        } else {
            missCount = 0
        }

        val pending = ArrayList<PendingRow>()
        var scanSide = -1
        for (r in sorted) {
            var rem = r.rem
            if (rem != UNKNOWN) {
                known[r.p.key] = rem
            } else {
                rem = known[r.p.key] ?: UNKNOWN
            }
            if (rem != UNKNOWN && rem <= 0) continue   // baris ini sudah selesai

            val slot = findSlot(r.p.key)
            var nx = 0f
            var ny = 0f
            if (slot != null) {
                val left = slot < 10
                val col = (slot % 10) / 5
                val row = slot % 5
                nx = (if (left) LEFT_X else RIGHT_X)[col]
                ny = ROW_Y[row]
            } else if (pending.isEmpty()) {
                scanSide = if (r.p.leftPanel) 0 else 1
            }
            val bx = r.box
            val watch = if (r.rem != UNKNOWN && bx != null) toFull(bx, offX, offY, scale) else null
            pending.add(
                PendingRow(r.p.name, if (rem == UNKNOWN) -1 else rem, slot != null, nx, ny, watch)
            )
        }
        return ParseResult(pending, sorted.isNotEmpty(), scanSide)
    }
}
