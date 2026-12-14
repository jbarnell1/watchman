package app.watchman.android.core

enum class Decision { SAFE, FLAG, COVER }

/** Scores become decisions here, and the same picture is not scored twice. */
object Decide {
    const val MIN_SIDE = 20
    const val SMALL_CROP = 160 // under this the crop classifier alone judges; above, the detector too

    fun fromScore(score: Double, t: Thresholds): Decision = when {
        score >= t.cover -> Decision.COVER
        score >= t.flag -> Decision.FLAG
        else -> Decision.SAFE
    }

    fun isTiny(w: Int, h: Int): Boolean = w < MIN_SIDE || h < MIN_SIDE

    /** A flat crop's hash is unreliable, so it matches the known-bad list only exactly (ADR-035). */
    fun isKnownBad(hash: String, knownBad: List<String>, reliable: Boolean = true): Boolean =
        if (reliable) knownBad.any { DHash.matches(it, hash) } else hash in knownBad

    /** From ask up to sure the device covers first and asks the server (ADR-022, ADR-033). */
    fun shouldAsk(score: Double, t: Thresholds, askServer: Boolean): Boolean {
        if (!askServer) return false
        val ask = t.ask ?: return false
        return score >= ask && score < (t.sure ?: t.cover)
    }

    /** Report only (cover_on_device off): nothing is covered, what would have been is flagged. */
    fun settle(d: Decision, coverOnDevice: Boolean): Decision =
        if (!coverOnDevice && d == Decision.COVER) Decision.FLAG else d

    /** Combine the crop classifier and the detector: the detector only ever raises the answer. */
    fun combine(classifier: Double, detector: Double?, t: Thresholds): Decision {
        val base = fromScore(classifier, t)
        if (detector != null && detector >= t.detectorCover) return Decision.COVER
        return base
    }
}

data class Judged(val decision: Decision, val hash: String, val score: Double)

/** A bounded map that forgets the oldest entries. */
class Lru<K, V>(private val limit: Int) {
    private val map = object : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > limit
    }

    @Synchronized operator fun get(key: K): V? = map[key]
    @Synchronized operator fun set(key: K, value: V) { map[key] = value }
    @Synchronized fun nearby(predicate: (K) -> Boolean): V? = map.entries.firstOrNull { predicate(it.key) }?.value
    @Synchronized fun removeAll(predicate: (K) -> Boolean) { map.keys.removeAll { predicate(it) } }
    val size: Int get() = map.size
}

class DecisionCache {
    private val byHash = Lru<String, Judged>(4000)

    /** Near matches only for reliable hashes: a flat crop must not inherit another's verdict (ADR-035). */
    fun lookup(hash: String, reliable: Boolean = true): Judged? =
        byHash[hash] ?: if (reliable) byHash.nearby { DHash.matches(it, hash) } else null

    private val byThumb = Lru<Thumb, Judged>(500)

    /** A safe verdict on the same flat picture drawn a pixel over or with another edge (ADR-063). */
    fun lookalike(thumb: Thumb): Judged? = byThumb.nearby { it.matches(thumb) }

    /** [thumb] is given for flat crops. Only safe verdicts are shared that way; any other ends the sharing. */
    fun remember(j: Judged, thumb: Thumb? = null) {
        byHash[j.hash] = j
        if (thumb == null) return
        if (j.decision == Decision.SAFE) byThumb[thumb] = j else byThumb.removeAll { it.matches(thumb) }
    }
}
