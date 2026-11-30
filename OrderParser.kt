package com.warung.hint

import android.graphics.Rect
import com.google.mlkit.vision.text.Text
import kotlin.math.abs
import kotlin.math.max

// leftPanel = true untuk barang di panel kiri (DAPUR), false untuk panel kanan (MINUMAN & JAJAN).
class Product(val name: String, val leftPanel: Boolean) {
    val key: String = normalize(name)
}

class Order(val name: String, val remaining: Int)

// nx, ny = posisi lingkaran sebagai pecahan lebar/tinggi layar (0..1). count -1 = belum terbaca.
class Hint(val name: String, val nx: Float, val ny: Float, val count: Int)

class ParseResult(
    val orders: List<Order>,
    val hint: Hint?,
    val sawRows: Boolean,
    val newOrder: Boolean,   // true = pesanan baru terdeteksi; posisi & known sudah dikosongkan
    val completed: Boolean   // true = target sebelumnya baru selesai; rak akan diacak, posisi sudah dikosongkan
)

private class Ln(val raw: String, val box: Rect)
private class Frac(val ln: Ln, val done: Int, val total: Int)
private class Row(val p: Product, val rem: Int, val y: Float)

private const val UNKNOWN = Int.MIN_VALUE

fun normalize(s: String): String = s.lowercase().filter { it in 'a'..'z' }

// Posisi slot di panel (pecahan layar), diukur dari screenshot game (2576 x 1177).
// Isi tiap slot (produk apa di mana) DIBACA dari layar, karena susunannya diacak tiap pertandingan.
val LEFT_X = floatArrayOf(0.152f, 0.238f)
val RIGHT_X = floatArrayOf(0.759f, 0.844f)
val ROW_Y = floatArrayOf(0.287f, 0.428f, 0.570f, 0.712f, 0.852f)    // pusat lingkaran = pusat ikon, di atas label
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

class OrderParser {

    private val strictFrac = Regex("(\\d+)\\s*/\\s*(\\d+)")
    private val looseFrac = Regex("(\\d)\\s*[/|\\\\]\\s*(\\d)")
    private val priceRe = Regex("(?i)rp\\s*[\\d.,]+")

    // slot (0-9 kiri, 10-19 kanan; id = sisi*10 + kolom*5 + baris) -> kunci produk
    private val occupant = HashMap<Int, String>()
    private val known = HashMap<String, Int>()

    // Deteksi pesanan baru
    private var prevKeys = HashSet<String>()   // produk pada kartu pesanan saat ini
    private var emptyFrames = 0
    private var cardGone = true                // true = kartu belum terlihat / baru hilang
    private val goneFrames = 2                 // berapa bacaan kosong berturut-turut = kartu hilang

    // Target = baris pertama yang belum selesai pada bacaan kartu terakhir
    private var targetProduct: Product? = null
    private var targetRem = -1
    private var lastTargetKey: String? = null
    private var targetMissing = 0   // bacaan berturut-turut di mana baris target tidak terlihat

    fun slotCount(): Int = occupant.size

    fun resetSlots() {
        occupant.clear()
    }

    // Panel tempat produk target berada (null = belum ada target).
    fun targetIsLeft(): Boolean? = targetProduct?.leftPanel

    // Lingkaran untuk target saat ini, dari posisi slot yang sudah terbaca. null kalau belum ketemu.
    fun targetHint(): Hint? {
        val p = targetProduct ?: return null
        val slot = findSlot(p.key) ?: return null
        return hintFor(p, slot, targetRem)
    }

    private fun hintFor(p: Product, slot: Int, rem: Int): Hint {
        val left = slot < 10
        val col = (slot % 10) / 5
        val row = slot % 5
        val xs = if (left) LEFT_X else RIGHT_X
        return Hint(p.name, xs[col], ROW_Y[row], rem)
    }

    // Beda = ada produk baru DAN ada produk lama yang hilang. Kalau cuma bertambah (OCR awal belum
    // membaca semua baris) atau cuma berkurang (baris selesai dihapus dari kartu), itu pesanan yang sama.
    private fun isDifferentOrder(keys: Set<String>): Boolean =
        keys.any { it !in prevKeys } && prevKeys.any { it !in keys }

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

    // text = hasil OCR potongan kartu PESANAN saja. refW = lebar layar penuh (piksel).
    fun parse(text: Text, refW: Int): ParseResult {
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

        fun addRow(p: Product, rem: Int, y: Float) {
            val old = rows[p.key]
            if (old == null || (old.rem == UNKNOWN && rem != UNKNOWN)) {
                rows[p.key] = Row(p, rem, y)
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
                        addRow(p, total - done, ln.box.exactCenterY())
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
            addRow(p, if (b != null) b.total - b.done else UNKNOWN, ln.box.exactCenterY())
        }

        // Urutkan dari baris paling atas di kartu; yang paling atas ditunjuk dulu.
        val sorted = rows.values.sortedBy { it.y }

        // Pesanan baru: kartu muncul lagi setelah hilang, atau daftar produknya beda.
        // Posisi rak dan known dikosongkan SEBELUM baris dibaca, supaya tidak ada sisa pesanan lama.
        var newOrder = false
        if (sorted.isEmpty()) {
            emptyFrames++
            if (emptyFrames >= goneFrames) cardGone = true
        } else {
            emptyFrames = 0
            val keys = rows.keys
            if (cardGone || isDifferentOrder(keys)) {
                newOrder = true
                resetSlots()
                known.clear()
                prevKeys = HashSet(keys)
            } else {
                prevKeys.addAll(keys)
            }
            cardGone = false
        }

        // Target sebelumnya selesai (pecahan terbaca penuh, atau barisnya hilang dari kartu):
        // rak akan diacak, jadi semua posisi tidak berlaku lagi.
        var completed = false
        var suppressHint = false
        if (newOrder) {
            targetMissing = 0
        } else if (sorted.isNotEmpty()) {
            val pk = lastTargetKey
            if (pk != null) {
                val cur = rows[pk]
                if (cur != null && cur.rem != UNKNOWN && cur.rem <= 0) {
                    completed = true
                } else if (cur == null) {
                    targetMissing++
                    // Bacaan pertama yang hilang: sembunyikan cincin dulu (bisa jadi cuma OCR meleset),
                    // jangan lompat ke baris berikutnya dengan susunan rak lama.
                    if (targetMissing >= 2) completed = true else suppressHint = true
                } else {
                    targetMissing = 0
                }
            }
            if (completed) {
                targetMissing = 0
                resetSlots()
            }
        }

        val orders = ArrayList<Order>()
        var hint: Hint? = null
        var targetHandled = false
        targetProduct = null
        targetRem = -1

        for (r in sorted) {
            var rem = r.rem
            if (rem != UNKNOWN) {
                known[r.p.key] = rem
                if (rem <= 0) continue   // baru dibaca dari layar: baris ini memang sudah selesai
            } else {
                // Pecahan tidak terbaca: pakai nilai terakhir, tapi 0 dari cache bukan "selesai".
                val k = known[r.p.key]
                rem = if (k != null && k > 0) k else UNKNOWN
            }

            val shown = if (rem == UNKNOWN) -1 else rem
            orders.add(Order(r.p.name, shown))
            if (!targetHandled) {
                targetHandled = true
                targetProduct = r.p
                targetRem = shown
                val slot = findSlot(r.p.key)
                if (slot != null && !suppressHint) hint = hintFor(r.p, slot, shown)
            }
        }
        if (sorted.isNotEmpty() || cardGone) lastTargetKey = targetProduct?.key
        return ParseResult(orders, hint, sorted.isNotEmpty(), newOrder, completed)
    }
}
