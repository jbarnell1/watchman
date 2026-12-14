package app.watchman.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** The rules that decide what does not need a model run or a screenshot (ADR-063). */
class BatteryTest {
    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    /** A ring drawn with smooth edges, as a toolbar icon is. */
    private fun ring(side: Int, back: IntArray, ink: IntArray, shift: Double = 0.0) = IntArray(side * side) { i ->
        val x = i % side - side / 2.0 - shift
        val y = i / side - side / 2.0
        val d = Math.sqrt(x * x + y * y)
        val t = (1.0 - (Math.abs(d - side * 0.22) - side * 0.04)).coerceIn(0.0, 1.0)
        rgb((back[0] + t * (ink[0] - back[0])).toInt(), (back[1] + t * (ink[1] - back[1])).toInt(), (back[2] + t * (ink[2] - back[2])).toInt())
    }

    /** Soft shading with sensor noise: what any photo has and a drawn icon does not. */
    private fun photo(side: Int, base: IntArray, shade: Int, noise: Int, seed: Long = 1): IntArray {
        val rnd = Random(seed)
        return IntArray(side * side) { i ->
            val s = (shade * Math.sin((i % side) * 3.0 / side) * Math.cos((i / side) * 2.0 / side)).toInt()
            val n = rnd.nextInt(2 * noise + 1) - noise
            rgb(base[0] + s + n, base[1] + s + n, base[2] + s + n)
        }
    }

    @Test
    fun glyphsAndPlaceholdersNeedNoModel() {
        assertEquals(PlainCrop.Kind.BLANK, PlainCrop.kindOf(IntArray(90 * 90) { rgb(240, 240, 242) }, 90, 90))
        // A placeholder's faint shimmer is still blank.
        assertEquals(PlainCrop.Kind.BLANK, PlainCrop.kindOf(IntArray(90 * 90) { rgb(230 + it % 90 / 9, 230, 230) }, 90, 90))
        for (side in listOf(48, 84, 132, 168)) {
            assertEquals(PlainCrop.Kind.GLYPH, PlainCrop.kindOf(ring(side, intArrayOf(255, 255, 255), intArrayOf(32, 33, 36)), side, side))
            assertEquals(PlainCrop.Kind.GLYPH, PlainCrop.kindOf(ring(side, intArrayOf(18, 18, 18), intArrayOf(138, 180, 248)), side, side))
        }
    }

    @Test
    fun anythingWithPictureContentGoesToTheModel() {
        val skin = intArrayOf(205, 160, 135)
        assertEquals(PlainCrop.Kind.PICTURE, PlainCrop.kindOf(photo(120, skin, 40, 4), 120, 120))
        // Low contrast and smooth, with and without noise, in light and dark tones: never blank, never a glyph.
        for (tone in listOf(skin, intArrayOf(236, 200, 180), intArrayOf(92, 60, 44), intArrayOf(40, 26, 20)))
            for (shade in listOf(16, 20, 28, 40, 60)) for (noise in 0..4) for (side in listOf(32, 64, 120, 200))
                assertEquals("$shade $noise $side", PlainCrop.Kind.PICTURE, PlainCrop.kindOf(photo(side, tone, shade, noise), side, side))
        // Half skin, half flat background, as a thumbnail with a letterbox has.
        val boxed = photo(120, skin, 30, 1).also { px -> for (i in px.indices) if (i / 120 < 20 || i / 120 >= 100) px[i] = rgb(0, 0, 0) }
        assertEquals(PlainCrop.Kind.PICTURE, PlainCrop.kindOf(boxed, 120, 120))
        // Black and white photos lie on one line in colour space, like a glyph, but are not two flat colours.
        assertEquals(PlainCrop.Kind.PICTURE, PlainCrop.kindOf(photo(120, intArrayOf(128, 128, 128), 110, 3), 120, 120))
        // A small photo on a plain canvas: the canvas is flat, the photo is not.
        for (canvas in listOf(255, 0)) for (shade in listOf(20, 28, 40, 60)) for (noise in 0..4) for (edge in listOf(16, 24, 31, 44)) {
            val inner = photo(edge, skin, shade, noise)
            val px = IntArray(120 * 120) { i ->
                val x = i % 120 - 40; val y = i / 120 - 40
                if (x in 0 until edge && y in 0 until edge) inner[y * edge + x] else rgb(canvas, canvas, canvas)
            }
            assertEquals("$canvas $shade $noise $edge", PlainCrop.Kind.PICTURE, PlainCrop.kindOf(px, 120, 120))
        }
        // A glyph with a third colour on it, and a two-colour drawing too large to be a button.
        val badge = ring(120, intArrayOf(255, 255, 255), intArrayOf(32, 33, 36)).also { px ->
            for (i in px.indices) if (i % 120 > 96 && i / 120 < 24) px[i] = rgb(217, 48, 37) }
        assertEquals(PlainCrop.Kind.PICTURE, PlainCrop.kindOf(badge, 120, 120))
        assertEquals(PlainCrop.Kind.PICTURE, PlainCrop.kindOf(ring(400, intArrayOf(255, 255, 255), intArrayOf(0, 0, 0)), 400, 400))
    }

    @Test
    fun thumbnailsMatchTheSamePictureOnly() {
        val a = ring(132, intArrayOf(255, 255, 255), intArrayOf(90, 90, 200))
        val moved = ring(132, intArrayOf(255, 255, 255), intArrayOf(90, 90, 200), shift = 0.3)
        val other = ring(132, intArrayOf(255, 255, 255), intArrayOf(200, 90, 90))
        val t = Thumb.of(a, 132, 132)
        assertTrue(t.matches(Thumb.of(moved, 132, 132)))
        assertFalse(t.matches(Thumb.of(other, 132, 132)))
        assertFalse(t.matches(Thumb.of(ring(96, intArrayOf(255, 255, 255), intArrayOf(90, 90, 200)), 96, 96)))
        // Two close crops of skin with little detail are not the same picture (ADR-035).
        assertFalse(Thumb.of(photo(132, intArrayOf(205, 160, 135), 20, 2), 132, 132)
            .matches(Thumb.of(photo(132, intArrayOf(197, 150, 124), 20, 2), 132, 132)))
    }

    @Test
    fun onlySafeVerdictsAreSharedByThumbnail() {
        val cache = DecisionCache()
        val t = Thumb.of(ring(132, intArrayOf(255, 255, 255), intArrayOf(90, 90, 200)), 132, 132)
        cache.remember(Judged(Decision.COVER, "01", 0.9), t)
        assertNull(cache.lookalike(t))
        cache.remember(Judged(Decision.SAFE, "02", 0.1), t)
        assertEquals(0.1, cache.lookalike(t)!!.score, 1e-9)
        // A later cover of the same picture, for example from the server's answer, ends the sharing.
        cache.remember(Judged(Decision.COVER, "03", 0.9), t)
        assertNull(cache.lookalike(t))
    }

    @Test
    fun aStillScreenIsLookedAtLessOftenUntilSomethingChanges() {
        val plan = LookPlan()
        fun look(hash: String) { plan.starting(); plan.looked(hash) }
        look("a")
        assertEquals(1, plan.stretch(plugged = false, video = false))
        look("a")
        assertEquals(2, plan.stretch(plugged = false, video = false))
        repeat(5) { look("a") }
        assertEquals(LookPlan.MAX_STRETCH, plan.stretch(plugged = false, video = false))
        assertTrue(plan.still)
        // Plugged in, or with a video that changes without telling anyone, the interval stands.
        assertEquals(1, plan.stretch(plugged = true, video = false))
        assertEquals(1, plan.stretch(plugged = false, video = true))
        // A change brings the next look forward once, not once per event.
        assertTrue(plan.changed())
        assertFalse(plan.changed())
        assertFalse(plan.still)
        assertEquals(1, plan.stretch(plugged = false, video = false))
        // The same screen after a change needs two matching looks again.
        look("a")
        look("b")
        assertEquals(1, plan.stretch(plugged = false, video = false))
        // A change while the screenshot was being taken is not lost.
        look("b")
        plan.starting()
        plan.changed()
        plan.looked("b")
        assertEquals(1, plan.stretch(plugged = false, video = false))
    }

    @Test
    fun aVideoOverMostOfTheScreenIsNotJudgedTwice() {
        val plan = LookPlan()
        val due = (1..7).map { plan.wholeDue(plugged = false, videoShare = 0.9) }
        assertEquals(listOf(true, false, false, true, false, false, true), due)
        assertTrue(plan.wholeDue(plugged = true, videoShare = 0.9))
        assertTrue(plan.wholeDue(plugged = false, videoShare = 0.3))
        assertFalse(plan.wholeDue(plugged = false, videoShare = 0.9))
        plan.restart()
        assertTrue(plan.wholeDue(plugged = false, videoShare = 0.9))
    }

    @Test
    fun keptValuesAreReadOnce() {
        var reads = 0
        val store = object : KeyValue {
            var text: String? = null
            override fun get(key: String): String? { reads++; return text }
            override fun put(key: String, value: String?) { text = value }
        }
        val kept = Kept(store, "pairing", Pairing::class.java)
        repeat(3) { assertNull(kept.get()) }
        assertEquals(1, reads)
        kept.set(Pairing("https://s", "t", "d", "p", "n"))
        assertEquals("https://s", kept.get()!!.server)
        assertNotNull(store.text)
        assertEquals(1, reads)
        // A new process reads what the last one wrote.
        assertEquals("d", Kept(store, "pairing", Pairing::class.java).get()!!.deviceId)
        kept.set(null)
        assertNull(kept.get())
        assertNull(store.text)
    }

    @Test fun passesSpreadOutOnlyWhileNothingIsNew() {
        val p = PassPlan()
        fun gap(plugged: Boolean = false, risky: Boolean = false, new: Boolean = false) = p.gapMs(plugged, risky, new)
        assertEquals(1000L, gap())
        repeat(2) { p.passed(changed = false) }
        assertEquals(2000L, gap())
        repeat(20) { p.passed(changed = false) }
        assertEquals(2000L, gap())
        assertEquals(1000L, gap(plugged = true))
        assertEquals(1000L, gap(risky = true))
        assertEquals(1000L, gap(new = true))
        p.passed(changed = true)
        assertEquals(1000L, gap())
        repeat(5) { p.passed(changed = false) }
        p.restart()
        assertEquals(1000L, gap())
    }

    @Test fun aTrackSaysWhetherItsPictureChanged() {
        val t = RegionTracker { 1_000L }
        val r = RegionTracker.Region("a", 0, 0, 100, 100, false)
        t.plan(listOf(r), 5_000)
        assertTrue(t.judged("a", "0000000000000000"))
        assertFalse(t.judged("a", "0000000000000001"))
        assertTrue(t.judged("a", "ffffffffffffffff"))
    }

    @Test fun webPicturesAreReportedAsImageWithTheirAltText() {
        fun picture(cls: String, text: Boolean, w: Int = 600, h: Int = 450) =
            RegionRule.isPicture(cls, hasDescription = false, hasText = text, childCount = 0, editable = false, width = w, height = h)
        assertTrue(picture("android.widget.Image", text = true))
        assertTrue(picture("android.widget.Image", text = false))
        assertFalse(picture("android.widget.Image", text = true, w = 10, h = 10))
        assertFalse(picture("android.widget.TextView", text = true))
    }
}
