package io.github.apostolichiro.videodl

import io.github.apostolichiro.videodl.engine.Feed
import io.github.apostolichiro.videodl.engine.ShortTracker
import io.github.apostolichiro.videodl.engine.ShortTracker.Seen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortTrackerTest {
    private fun url(id: Int) = "https://shorts.site.tv/?id=$id&ids=77,78,79"
    private fun at(id: Int) = Feed.identity(url(1), "$id")
    private fun list(n: Int, t: Int = 1) = "https://cdn.tv/v/3866$n/master.m3u8?token=$t"
    private fun open(id: Int = 77) = ShortTracker().apply { loaded(url(id)) }
    private fun item(id: Int, title: String? = "제목 $id") = Feed.Item("$id", title, listOf(list(id)))

    /** Asks as often as the app does, and gives how often that was. */
    private fun ShortTracker.watch(s: Seen): Int {
        var n = 0
        while (seen(s, n)) n++
        return n
    }

    @Test
    fun theAddressCountsAtOnce() {
        val t = open()
        assertEquals(0, t.watch(Seen("blob:a")))
        assertEquals("blob:a", t.now!!.cur)
        assertTrue(t.moved(url(78)))
        // Before anything of the new video was seen: already the new one, and not tied to what still plays.
        assertEquals(at(78), t.now!!.video)
        assertEquals(url(78), t.now!!.page)
        assertEquals("", t.now!!.cur)
        assertFalse(t.moved(url(78) + "&x=1"))
    }

    @Test
    fun theOldVideoStillOnScreenIsNotTheNewOne() {
        val t = open()
        t.watch(Seen("blob:a"))
        t.moved(url(78))
        assertTrue(t.seen(Seen("blob:a"), 0))
        assertEquals(at(78), t.now!!.video)
        assertEquals("", t.now!!.cur)
        t.watch(Seen("blob:b"))
        assertEquals(at(78), t.now!!.video)
        assertEquals("blob:b", t.now!!.cur)
        // It never goes away: still 78, but its data isn't taken for 78's.
        t.moved(url(79))
        t.watch(Seen("blob:b"))
        assertEquals(at(79), t.now!!.video)
        assertEquals("", t.now!!.cur)
    }

    @Test
    fun theVideoCanBeAheadOfTheAddress() {
        val t = open()
        t.watch(Seen("blob:a"))
        t.moved(url(78))
        t.watch(Seen("blob:b"))
        // Swiped on, the address is still 78.
        assertTrue(t.seen(Seen("blob:c"), 0))
        assertNull(t.now!!.id)
        assertNotEquals(at(78), t.now!!.video)
        t.moved(url(79))
        assertEquals(at(79), t.now!!.video)
        t.watch(Seen("blob:c"))
        assertEquals(at(79), t.now!!.video)
        assertEquals("blob:c", t.now!!.cur)
    }

    @Test
    fun swipingFastWhereTheAddressComesLate() {
        val t = open()
        t.started("blob:a"); t.watch(Seen("blob:a"))
        // 78 starts, its address comes, 79 starts: nobody looked in between.
        t.started("blob:b"); t.moved(url(78)); t.started("blob:c")
        repeat(4) {
            assertTrue(t.seen(Seen("blob:c"), it))
            assertNotEquals("blob:c", t.now!!.cur.takeIf { t.now!!.id == "78" })
        }
        t.moved(url(79))
        assertEquals(at(79), t.now!!.video)
        t.watch(Seen("blob:c"))
        assertEquals("blob:c", t.now!!.cur)
        // The one that was skipped over is still known.
        t.moved(url(78)); t.started("blob:b"); t.watch(Seen("blob:b"))
        assertEquals(at(78), t.now!!.video)
        assertEquals("blob:b", t.now!!.cur)
    }

    @Test
    fun aPlayerThatStartsOverDoesNotLoseTheVideo() {
        // This is what went wrong in 1.2.18: a new source at the same address was "nobody", and so got no title and the
        // identity of whatever stream had been played.
        val t = open()
        t.watch(Seen("blob:a"))
        t.moved(url(78))
        t.watch(Seen("blob:b"))
        t.watch(Seen("blob:b2"))
        assertEquals(at(78), t.now!!.video)
        t.moved(url(79))
        assertEquals(at(79), t.now!!.video)
        t.watch(Seen("blob:c"))
        assertEquals("blob:c", t.now!!.cur)
        // And back.
        t.moved(url(78))
        t.watch(Seen("blob:b"))
        assertEquals(at(78), t.now!!.video)
        assertEquals("blob:b", t.now!!.cur)
    }

    @Test
    fun anAddressThatFallsBehindIsNotBelieved() {
        val t = open()
        listOf(77, 78, 79).forEach { t.learn(item(it)) }
        t.watch(Seen("blob:a", list = list(77)))
        t.moved(url(78))
        t.watch(Seen("blob:b", list = list(78, 2)))
        assertEquals("blob:b", t.now!!.cur)
        // The site forgot to change the address: the stream says it is 79.
        t.watch(Seen("blob:c", dom = "79", sure = true, list = list(79)))
        assertEquals(at(79), t.now!!.video)
        // One the site's data didn't have: not 78 for sure.
        t.watch(Seen("blob:d", list = list(5)))
        assertNull(t.now!!.id)
        assertEquals(Feed.identity(list(5, 9)), t.now!!.video)
        // Something in the page that only looks like a number doesn't beat the address.
        t.watch(Seen("blob:b3", dom = "77", list = null))
        assertEquals(at(78), t.now!!.video)
    }

    @Test
    fun anotherPlaceOrLengthIsAnotherVideo() {
        val t = open()
        t.watch(Seen("blob:a", slot = "1,9|200|"))
        t.moved(url(78)); t.watch(Seen("blob:b", slot = "2,9|150|"))
        assertEquals("blob:b", t.now!!.cur)
        // The address stays behind once. A layer over all of them (9) says nothing, the length does.
        t.watch(Seen("blob:c", slot = "3,9|300|"))
        assertNull(t.now!!.id)
        t.watch(Seen("blob:b2", slot = "2|151|글자"))
        assertEquals(at(78), t.now!!.video)
        t.watch(Seen("blob:d", slot = "4|150|"))
        assertNull(t.now!!.id)
        // One source for all, seen on another slide.
        val u = open()
        u.watch(Seen("blob:x", slot = "1|200|"))
        u.watch(Seen("blob:x", slot = "2|200|"))
        assertNull(u.now!!.id)
        assertNotEquals(at(77), u.now!!.video)
    }

    @Test
    fun anAddressThatNeverChanges() {
        val t = open()
        t.watch(Seen("blob:a", list = list(77)))
        assertEquals(at(77), t.now!!.video)
        // Nothing says which one it is: unknown, never the first.
        t.watch(Seen("blob:b"))
        assertNull(t.now!!.id)
        assertEquals(Feed.unknown("blob:b"), t.now!!.video)
        // Its list tells it from others.
        t.watch(Seen("blob:c", list = list(9)))
        assertEquals(Feed.identity(list(9, 2)), t.now!!.video)
        // What the page has written around the video says it, and it is remembered.
        t.watch(Seen("blob:d", dom = "80"))
        assertEquals(at(80), t.now!!.video)
        assertTrue(t.now!!.page.contains("id=80"))
        t.watch(Seen("blob:d"))
        assertEquals(at(80), t.now!!.video)
        // The first one again, with a new source: its list says so.
        t.watch(Seen("blob:a2", list = list(77, 2)))
        assertEquals(at(77), t.now!!.video)
        // One source for all of them: the list counts, not the source.
        t.watch(Seen("blob:a2", list = list(6)))
        assertNull(t.now!!.id)
    }

    @Test
    fun aFirstVideoThatStartsOverIsStillTheFirst() {
        val t = open()
        t.watch(Seen("blob:a", slot = "5|200|제목"))
        t.watch(Seen("blob:a2", slot = "5|200|제목"))
        assertEquals(at(77), t.now!!.video)
        assertEquals("blob:a2", t.now!!.cur)
        // Another place, another length or other words: another video.
        for (other in listOf("6|200|제목", "5|150|제목", "5|200|다른")) {
            t.watch(Seen("blob:$other", slot = other))
            assertNull(other, t.now!!.id)
            t.watch(Seen("blob:a2", slot = "5|200|제목"))
            assertEquals(at(77), t.now!!.video)
        }
        // The same place, but a list that is another video's.
        t.watch(Seen("blob:a2", list = list(77), slot = "5|200|제목"))
        t.watch(Seen("blob:b", list = list(8), slot = "5|200|제목"))
        assertNull(t.now!!.id)
        // The address went on: the place doesn't count against it.
        t.moved(url(78))
        t.watch(Seen("blob:c", slot = "5|200|제목"))
        assertEquals(at(78), t.now!!.video)
    }

    @Test
    fun streamsAndTitlesBelongToOneVideo() {
        val t = open()
        t.learn(item(77))
        t.learn(item(78, null))
        t.learn(item(78))
        t.moved(url(78))
        val s = t.now!!
        assertEquals("제목 78", t.item(s.id)!!.title)
        assertEquals(listOf(list(78)), t.streams(s))
        assertTrue(t.isOthers(list(77, 5), s.video))
        assertFalse(t.isOthers(list(78, 5), s.video))
        assertFalse(t.isOthers(list(4), s.video))
        // New addresses without a title don't lose it.
        t.learn(Feed.Item("78", null, listOf(list(78, 2))))
        assertEquals("제목 78", t.item("78")!!.title)
        assertEquals(listOf(list(78, 2)), t.streams(s))
    }

    @Test
    fun aNewPageStartsOver() {
        val t = open()
        t.watch(Seen("blob:a"))
        t.loaded(url(5))
        assertEquals(at(5), t.now!!.video)
        assertEquals("5", t.first)
        t.watch(Seen("blob:x"))
        assertEquals("blob:x", t.now!!.cur)
        t.loaded("https://site.tv/watch?id=5")
        assertNull(t.now)
        t.loaded("https://site.tv/shorts/")
        assertEquals(Feed.NOBODY, t.now!!.video)
        assertTrue(t.moved("https://site.tv/shorts/12"))
        assertEquals("12", t.now!!.id)
    }
}
