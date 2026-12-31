package io.github.apostolichiro.videodl

import io.github.apostolichiro.videodl.engine.Moves
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MovesTest {
    /** A player that loads [lead] seconds ahead of where it is, two seconds of video every 100 ms. */
    private class Player(val length: Double, val lead: Double, val upTo: Double = length) {
        var at = 0.0
        var end = 0.0
        fun load(): Boolean {
            if (end >= minOf(upTo, at + lead)) return false
            end = minOf(length, end + 2)
            return true
        }
    }

    private fun run(m: Moves, p: Player, from: Long, loading: Boolean): Long {
        var now = from
        while (p.end < p.length && !m.stuck(now)) {
            now += 100
            val got = p.load()
            m.next(now, got, p.end, p.at, p.length, if (!loading) -1 else if (p.end < minOf(p.upTo, p.at + p.lead)) 1 else 0, 0)?.let { p.at = it }
        }
        return now
    }

    @Test
    fun aLongVideoIsMovedThroughToTheEnd() {
        for (loading in listOf(true, false)) {
            val p = Player(1841.0, 36.0)
            val m = Moves(0, reopens = true)
            val took = run(m, p, 0, loading)
            assertEquals(1841.0, p.end, 0.1)
            // Never waiting long between two parts: loading alone takes 92 s.
            assertTrue("$took ms", took < 150_000)
        }
    }

    @Test
    fun goesOnWithANewPageWhereTheLastGotStuck() {
        val m = Moves(0, reopens = true)
        val first = Player(1841.0, 36.0, upTo = 400.0)
        val stuck = run(m, first, 0, true)
        assertEquals(400.0, m.edge, 2.0)
        assertTrue(stuck < 60_000)
        assertTrue(m.again())
        m.opened(stuck)
        assertFalse(m.stuck(stuck + 100))
        run(m, Player(1841.0, 36.0).apply { end = m.edge }, stuck, true)
        assertEquals(2, m.visits)
        assertEquals(1841.0, m.edge, 3.0)
    }

    @Test
    fun givesUpWhenNewPagesBringNothing() {
        val m = Moves(0, reopens = true)
        m.next(100, true, 36.0, 0.0, 1841.0, 0, 0)
        assertTrue(m.again())
        assertTrue(m.again())
        assertTrue(m.again())
        assertFalse(m.again())
        assertFalse(Moves(0, reopens = false).again())
    }

    @Test
    fun waitsForASlowServerButNotForOneThatRefuses() {
        val m = Moves(0, reopens = true)
        m.next(1_000, true, 36.0, 0.0, 1841.0, 0, 0)
        // On its way: it is left alone, and nobody gives up yet.
        assertNull(m.next(9_000, false, 36.0, 32.0, 1841.0, 1, 0))
        assertFalse(m.stuck(30_000))
        // Refused three times, with nothing on its way.
        m.next(9_100, false, 36.0, 32.0, 1841.0, 0, 3)
        assertTrue(m.stuck(9_100))
    }
}
