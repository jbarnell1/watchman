package app.watchman.android.core

/**
 * How long after its last screenshot a per-picture pass may take another (ADR-063). A clock, a
 * typing cursor or a progress bar reports changes many times a second without any picture changing.
 * On battery, when passes keep finding the pictures they already knew, the gap grows to
 * [MAX_GAP_MS]. A picture at a new place, or one that changed, puts it back to [MIN_GAP_MS]; so do
 * another app in front, a risky app and the charger.
 */
class PassPlan {
    private var quiet = 0

    /** A pass finished; [changed] when any picture was new or differed from its last look. */
    fun passed(changed: Boolean) { quiet = if (changed) 0 else quiet + 1 }

    fun restart() { quiet = 0 }

    fun gapMs(plugged: Boolean, risky: Boolean, newPicture: Boolean): Long =
        if (plugged || risky || newPicture) MIN_GAP_MS else (quiet * 1000L).coerceIn(MIN_GAP_MS, MAX_GAP_MS)

    companion object {
        const val MIN_GAP_MS = 1_000L
        const val MAX_GAP_MS = 2_000L
    }
}
