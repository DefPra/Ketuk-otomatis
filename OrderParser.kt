package com.warung.hint

import android.graphics.Rect
import com.google.mlkit.vision.text.Text
import kotlin.math.abs
import kotlin.math.max

class Product(val name: String, val leftPanel: Boolean) {
    val key: String = normalize(name)
}

class Order(val name: String, val remaining: Int)
class Hint(val name: String, val cx: Float, val cy: Float, val count: Int)
class ParseResult(val orders: List<Order>, val hints: List<Hint>)

private class Ln(val raw: String, val box: Rect)

fun normalize(s: String): String = s.lowercase().filter { it in 'a'..'z' }

// Daftar produk. Kalau ada barang baru di game, tambahkan di sini.
// leftPanel = true untuk panel kiri (DAPUR), false untuk panel kanan (MINUMAN & JAJAN).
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

class OrderParser {

    private val labelPos = HashMap<String, Pair<Float, Float>>()
    private val frac = Regex("(\\d+)\\s*/\\s*(\\d+)")
    private val priceRe = Regex("(?i)rp\\s*[\\d.,]+")

    fun reset() {
        labelPos.clear()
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

    fun parse(text: Text, w: Int, h: Int): ParseResult {
        val lines = ArrayList<Ln>()
        for (b in text.textBlocks) {
            for (l in b.lines) {
                val box = l.boundingBox ?: continue
                lines.add(Ln(l.text, box))
            }
        }

        // 1) Catat posisi label produk di panel kiri/kanan (posisinya tetap, jadi disimpan).
        for (ln in lines) {
            if (ln.raw.any { it.isDigit() }) continue
            val p = matchProduct(ln.raw) ?: continue
            val cx = ln.box.exactCenterX()
            val ok = if (p.leftPanel) cx < w * 0.40f else cx > w * 0.60f
            if (ok) labelPos[p.key] = Pair(cx, ln.box.exactCenterY())
        }

        // 2) Baca kartu PESANAN: nama produk + pecahan "sudah/total" (mis. 0/2).
        val orders = LinkedHashMap<String, Int>()
        for (ln in lines) {
            val m = frac.find(ln.raw) ?: continue
            val cx = ln.box.exactCenterX()
            if (cx < w * 0.28f || cx > w * 0.68f) continue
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
                            ln.box.left - it.box.right <= w * 0.15f
                    }
                    .sortedByDescending { it.box.right }
                    .mapNotNull { matchProduct(it.raw) }
                    .firstOrNull()
            }
            if (p == null) continue

            val rem = total - done
            if (rem > 0) orders[p.key] = max(orders[p.key] ?: 0, rem)
        }

        // 3) Gabungkan: pesanan yang masih kurang -> lingkaran di produknya.
        val result = ArrayList<Order>()
        val hints = ArrayList<Hint>()
        for ((key, rem) in orders) {
            val p = CATALOG.first { it.key == key }
            result.add(Order(p.name, rem))
            val pos = labelPos[key] ?: continue
            hints.add(Hint(p.name, pos.first, pos.second - 0.035f * h, rem))
        }
        return ParseResult(result, hints)
    }
}
