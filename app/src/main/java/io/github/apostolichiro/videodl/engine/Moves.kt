package io.github.apostolichiro.videodl.engine

/**
 * Where a page's player is moved to so that it loads a whole video, however long that is. A player only gets a little
 * ahead of where it plays (often half a minute) and then waits, so it is moved to where the next part is missing, again
 * and again until the end. When it can't get any further (addresses run out, the server had enough) the page can be
 * opened anew to go on from there ([reopens]): given up is only when that brought nothing several times in a row.
 * Times are in ms, places in the video in seconds.
 */
class Moves(began: Long, private val reopens: Boolean) {
    /** Up to where the video is there without a hole. */
    var edge = 0.0
        private set
    /** How often it was moved, and where to the last time. */
    var count = 0
        private set
    var last = 0.0
        private set
    /** How often the page was opened. */
    var visits = 1
        private set
    /** Visits in a row that brought nothing. */
    var fruitless = 0
        private set

    private var grew = began
    private var advanced = began
    private var moved = began
    private var from = 0.0
    private var tries = 0
    private var bad = 0
    private var refused = 0
    private var busy = false

    /**
     * Where to move the player now, or null to let it be. [got]: it loaded something since the last time; [at]: where it
     * is; [loading]: how many pieces are on their way (-1: can't be told); [bad]: how many were refused so far.
     */
    fun next(now: Long, got: Boolean, edge: Double, at: Double, length: Double, loading: Int, bad: Int): Double? {
        if (edge > this.edge + 0.01) advanced = now
        this.edge = edge
        if (got) grew = now
        if (got || bad < this.bad) this.bad = bad
        refused = bad - this.bad
        busy = loading > 0
        if (length <= 0) return null
        val ahead = edge - at
        val to = when {
            // Moved on before it finds that it has enough, so that it never pauses. What it has is still there for it.
            busy && got && ahead > 12 && now - moved > 500 -> edge - 4
            // It's at it: moving it would only make it start over.
            busy && now - grew < LOADING_MS -> return null
            // With a lot ahead of it already, a short silence says that it waits.
            now - grew > (if (ahead <= 8) 1_500 else if (loading == 0) 300 else 600) -> {
                grew = now
                edge + if (tries++ % 3 == 2) 0.4 else -0.05
            }
            else -> return null
        }
        count++
        moved = now
        last = to.coerceIn(0.0, length)
        return last
    }

    /** It doesn't get any further here. */
    fun stuck(now: Long) = now - advanced > when {
        !reopens || busy -> STUCK_MS
        refused >= 3 -> REFUSED_MS
        else -> QUIET_MS
    }

    /** Whether opening the page anew is still worth it. */
    fun again(): Boolean {
        fruitless = if (edge >= from + GAIN) 0 else fruitless + 1
        from = edge
        if (!reopens || fruitless >= 3 || visits >= MOST) return false
        visits++
        return true
    }

    /** Another player goes on with it (the page was opened anew, or its player started over). */
    fun opened(now: Long) {
        grew = now
        advanced = now
        moved = now
        tries = 0
        bad = 0
        refused = 0
    }

    private companion object {
        const val STUCK_MS = 45_000L
        const val QUIET_MS = 20_000L
        const val REFUSED_MS = 6_000L
        const val LOADING_MS = 15_000L
        /** A visit that got less than this many seconds of the video was for nothing. */
        const val GAIN = 10.0
        const val MOST = 60
    }
}
