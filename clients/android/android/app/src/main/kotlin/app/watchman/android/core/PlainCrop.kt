package app.watchman.android.core

/**
 * What a crop's pixels say before any model runs (ADR-063). Most of what apps report as pictures are
 * toolbar and button glyphs or empty placeholders, and each new one cost a full classifier run.
 *  - BLANK: every pixel is nearly the same colour. A picture that has not loaded yet, or a spacer.
 *  - GLYPH: a small crop drawn in two clearly different flat colours ([CONTRAST]) with only their
 *    blend between them at the edges.
 * A photo or a drawing is neither: its colours vary by more than [FLAT] levels, or a third colour
 * takes up more than [STRAY] of it. Smooth skin has little contrast but is never flat. Anything in doubt is a PICTURE and goes to the models.
 * Pure Kotlin so it runs in JVM unit tests.
 */
object PlainCrop {
    enum class Kind { BLANK, GLYPH, PICTURE }

    /** Grey levels a blank crop may span in each colour channel. */
    const val BLANK_SPREAD = 12
    /** A glyph is at most this many pixels a side: buttons, not posters. */
    const val GLYPH_MAX_SIDE = 200
    /** A pixel belongs to a flat colour within this many levels in every channel. Photos have more noise. */
    const val FLAT = 2
    /** The two colours differ by at least this much in some channel. */
    const val CONTRAST = 32
    /** Share of a glyph's pixels that are one of its two flat colours. */
    const val GLYPH_SHARE = 0.85
    /** Share of everything that is not background that is exactly the ink colour. A small photo on a plain canvas fails this. */
    const val INK_SHARE = 0.6
    /** How far an edge pixel may lie from the line between the two colours. */
    const val EDGE = 28
    /** Share of pixels that may be neither flat colour nor a blend of the two. */
    const val STRAY = 0.01

    fun kindOf(argb: IntArray, width: Int, height: Int): Kind = when {
        isBlank(argb) -> Kind.BLANK
        maxOf(width, height) <= GLYPH_MAX_SIDE && isGlyph(argb) -> Kind.GLYPH
        else -> Kind.PICTURE
    }

    private fun isBlank(argb: IntArray): Boolean {
        var r0 = 255; var r1 = 0; var g0 = 255; var g1 = 0; var b0 = 255; var b1 = 0
        for (p in argb) {
            val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
            if (r < r0) r0 = r; if (r > r1) r1 = r
            if (g < g0) g0 = g; if (g > g1) g1 = g
            if (b < b0) b0 = b; if (b > b1) b1 = b
            if (r1 - r0 > BLANK_SPREAD || g1 - g0 > BLANK_SPREAD || b1 - b0 > BLANK_SPREAD) return false
        }
        return argb.isNotEmpty()
    }

    private fun isGlyph(argb: IntArray): Boolean {
        val a = commonest(argb, except = null) ?: return false
        val b = commonest(argb, except = a) ?: return false
        if (near(a, b, CONTRAST - 1)) return false
        var back = 0
        var ink = 0
        var stray = 0
        val allowed = (argb.size * STRAY).toInt()
        for (p in argb) {
            if (near(p, a, FLAT)) back++
            else if (near(p, b, FLAT)) ink++
            else if (!between(p, a, b) && ++stray > allowed) return false
        }
        return back + ink >= argb.size * GLYPH_SHARE && ink >= (argb.size - back) * INK_SHARE
    }

    /** The colour most pixels share, ignoring those close to [except]. Interfaces repeat exact colours. */
    private fun commonest(argb: IntArray, except: Int?): Int? {
        val counts = HashMap<Int, Int>()
        var best: Int? = null
        var bestN = 0
        for (p in argb) {
            val c = p and 0xFFFFFF
            if (except != null && near(c, except, 4 * FLAT)) continue
            val n = (counts[c] ?: 0) + 1
            counts[c] = n
            if (n > bestN) { bestN = n; best = c }
        }
        return best
    }

    private fun near(p: Int, q: Int, by: Int): Boolean =
        Math.abs(((p shr 16) and 0xFF) - ((q shr 16) and 0xFF)) <= by &&
            Math.abs(((p shr 8) and 0xFF) - ((q shr 8) and 0xFF)) <= by &&
            Math.abs((p and 0xFF) - (q and 0xFF)) <= by

    /** Is [p] within [EDGE] of the straight line from [a] to [b] in colour space? */
    private fun between(p: Int, a: Int, b: Int): Boolean {
        val ar = (a shr 16) and 0xFF; val ag = (a shr 8) and 0xFF; val ab = a and 0xFF
        val dr = ((b shr 16) and 0xFF) - ar; val dg = ((b shr 8) and 0xFF) - ag; val db = (b and 0xFF) - ab
        val pr = ((p shr 16) and 0xFF) - ar; val pg = ((p shr 8) and 0xFF) - ag; val pb = (p and 0xFF) - ab
        val len = (dr * dr + dg * dg + db * db).toDouble()
        val t = if (len > 0) ((pr * dr + pg * dg + pb * db) / len).coerceIn(0.0, 1.0) else 0.0
        return Math.abs(pr - t * dr) <= EDGE && Math.abs(pg - t * dg) <= EDGE && Math.abs(pb - t * db) <= EDGE
    }
}

/**
 * A 16 by 16 colour thumbnail of a flat crop. Its dHash is decided by noise, so it may only match
 * exactly (ADR-035), and the same picture drawn one pixel over was judged again. Two thumbnails match
 * only when they are the same picture to the eye: [MEAN] levels apart on average, [MAX] anywhere.
 */
class Thumb private constructor(private val width: Int, private val height: Int, private val cells: IntArray) {
    fun matches(o: Thumb): Boolean {
        if (Math.abs(width - o.width) > SIZE_SLACK || Math.abs(height - o.height) > SIZE_SLACK) return false
        var sum = 0
        for (i in cells.indices) {
            val d = Math.abs(cells[i] - o.cells[i])
            if (d > MAX) return false
            sum += d
        }
        return sum <= MEAN * cells.size
    }

    companion object {
        const val SIDE = 16
        const val MEAN = 2
        const val MAX = 12
        const val SIZE_SLACK = 2

        fun of(argb: IntArray, width: Int, height: Int): Thumb {
            val sum = IntArray(SIDE * SIDE * 3)
            val n = IntArray(SIDE * SIDE)
            for (y in 0 until height) {
                val cy = y * SIDE / height
                for (x in 0 until width) {
                    val p = argb[y * width + x]
                    val c = cy * SIDE + x * SIDE / width
                    sum[c * 3] += (p shr 16) and 0xFF
                    sum[c * 3 + 1] += (p shr 8) and 0xFF
                    sum[c * 3 + 2] += p and 0xFF
                    n[c]++
                }
            }
            return Thumb(width, height, IntArray(sum.size) { if (n[it / 3] == 0) 0 else sum[it] / n[it / 3] })
        }
    }
}
