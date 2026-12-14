package app.watchman.android.core

/**
 * When the next whole-screen look is worth taking on battery (ADR-063). Plugged in, nothing here
 * changes the household's interval.
 *  - A still screen: no app reported a change since the last look and that look matched the one
 *    before. The wait grows to twice, then [MAX_STRETCH] times the interval. The first reported change puts it
 *    back, and a video on screen never counts as still, because a video changes without saying so.
 *  - A video over most of the screen is already judged on its own each interval, at its own size, so
 *    the whole screen around it is looked at on every [VIDEO_EVERY]th tick only.
 * Thread-safe: changes are reported on the main thread, looks happen on the watcher's.
 */
class LookPlan {
    private var dirty = true
    private var same = 0
    private var lastHash: String? = null
    private var sinceWhole = 0

    /** An app reported a change. Returns true when the next look had been put off and should be moved up. */
    @Synchronized fun changed(): Boolean {
        val wasStretched = same > 0
        dirty = true
        same = 0
        return wasStretched
    }

    /** Another app came to the front: the next tick looks at the whole screen whatever is on it. */
    @Synchronized fun restart() {
        changed()
        sinceWhole = 0
    }

    /** Call right before the screenshot, so a change during it is not lost. */
    @Synchronized fun starting() { dirty = false }

    /** The look's whole-screen fingerprint. */
    @Synchronized fun looked(hash: String) {
        same = if (!dirty && hash == lastHash) same + 1 else 0
        lastHash = hash
    }

    /** Nothing on screen has changed for at least two looks. */
    @get:Synchronized val still: Boolean get() = same > 0 && !dirty

    @Synchronized fun stretch(plugged: Boolean, video: Boolean): Int =
        if (plugged || video || dirty) 1 else minOf(same + 1, MAX_STRETCH)

    /** Should this tick look at the whole screen, given the share of it the largest video covers? */
    @Synchronized fun wholeDue(plugged: Boolean, videoShare: Double): Boolean {
        if (plugged || videoShare < VIDEO_SHARE) { sinceWhole = 1; return true }
        val due = sinceWhole % VIDEO_EVERY == 0
        sinceWhole++
        return due
    }

    companion object {
        const val MAX_STRETCH = 3
        const val VIDEO_EVERY = 3
        const val VIDEO_SHARE = 0.5
    }
}
