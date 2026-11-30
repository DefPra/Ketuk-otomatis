package com.warung.hint

import android.graphics.Rect
import com.google.mlkit.vision.text.Text
import kotlin.math.abs
import kotlin.math.max

// col/row = posisi di grid panel (kolom 0-1, baris 0-4).
class Product(val name: String, val leftPanel: Boolean, val col: Int, val row: Int) {
    val key: String = normalize(name)
}

class Order(val name: String, val remaining: Int)

// nx, ny = posisi lingkaran sebagai pecahan lebar/tinggi layar (0..1).
class Hint(val name: String, val nx: Float, val ny: Float, val count: Int)

class ParseResult(val orders: List<Order>, val hint: Hint?, val sawFraction: Boolean)

private class Ln(val raw: String, val box: Rect)

fun normalize(s: String): String = s.lowercase().filter { it in 'a'..'z' }

// Posisi grid, diukur dari screenshot game (2576 x 1177).
// Kalau lingkaran terlalu ke kiri/kanan/atas/bawah, ubah angka di bawah ini.
val LEFT_X = floatArrayOf(0.152f, 0.238f)
val RIGHT_X = floatArrayOf(0.759f, 0.844f)
val ROW_Y = floatArrayOf(0.319f, 0.460f, 0.602f, 0.743f, 0.885f)

// Daftar produk. Kalau ada barang baru di game, tambahkan di sini.
val CATALOG: List<Product> = listOf(
    Product("Kopi Sachet", true, 0, 0),
    Product("Beras", true, 1, 0),
    Product("Minyak Goreng", true, 0, 1),
    Product("Mie Rebus", true, 1, 1),
    Product("Deterjen", true, 0, 2),
    Product("Gula", true, 1, 2),
    Product("Telur", true, 0, 3),
    Product("Mie Goreng", true, 1, 3),
    Product("Sabun Mandi", true, 0, 4),
    Product("Teh Celup", true, 1, 4),
    Product("Es Krim", false, 0, 0),
    Product("Permen", false, 1, 0),
    Product("Susu Kotak", false, 0, 1),
    Product("Ciki", false, 1, 1),
    Product("Soda", false, 0, 2),
    Product("Roti", false, 1, 2),
    Product("Teh Botol", false, 0, 3),
    Product("Biskuit", false, 1, 3),
    Product("Kopi Susu", false, 0, 4),
    Product("Air Mineral", false, 1, 4)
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

class OrderParser {

    private val frac = Regex("(\\d+)\\s*/\\s*(\\d+)")
    private val priceRe = Regex("(?i)rp\\s*[\\d.,]+")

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

    // text = hasil OCR dari potongan kartu PESANAN saja. refW = lebar layar penuh (piksel).
    fun parse(text: Text, refW: Int): ParseResult {
        val lines = ArrayList<Ln>()
        for (b in text.textBlocks) {
            for (l in b.lines) {
                val box = l.boundingBox ?: continue
                lines.add(Ln(l.text, box))
            }
        }

        val byKey = LinkedHashMap<String, Triple<Product, Int, Float>>()
        var sawFraction = false

        for (ln in lines) {
            val m = frac.find(ln.raw) ?: continue
            val done = m.groupValues[1].toIntOrNull() ?: continue
            val total = m.groupValues[2].toIntOrNull() ?: continue

            var p = matchProduct(ln.raw.substring(0, m.range.first))
            if (p == null) {
                val rowH = max(ln.box.height(), 1)
                p = lines.asSequence()
                    .filter {
                        it !== ln &&
                            abs(it.box.exactCenterY() - ln.box.exactCenterY()) <= rowH * 1.0f &&
                            it.box.right <= ln.box.left + rowH &&
                            ln.box.left - it.box.right <= refW * 0.15f
                    }
                    .sortedByDescending { it.box.right }
                    .mapNotNull { matchProduct(it.raw) }
                    .firstOrNull()
            }
            if (p == null) continue

            sawFraction = true
            val rem = total - done
            if (rem > 0) {
                val old = byKey[p.key]
                if (old == null || old.second < rem) {
                    byKey[p.key] = Triple(p, rem, ln.box.exactCenterY())
                }
            }
        }

        // Urutkan dari baris paling atas di kartu; yang paling atas ditunjuk dulu.
        val sorted = byKey.values.sortedBy { it.third }
        val orders = sorted.map { Order(it.first.name, it.second) }

        var hint: Hint? = null
        val first = sorted.firstOrNull()
        if (first != null) {
            val p = first.first
            val xs = if (p.leftPanel) LEFT_X else RIGHT_X
            hint = Hint(p.name, xs[p.col], ROW_Y[p.row], first.second)
        }
        return ParseResult(orders, hint, sawFraction)
    }
}
