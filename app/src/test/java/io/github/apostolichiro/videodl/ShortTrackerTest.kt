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
        assertEquals(0, t.watch(Seen("blob:a", title = "제목 77")))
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
        // The number isn't given up meanwhile, but what plays isn't taken for its video.
        assertEquals(at(78), t.now!!.video)
        assertEquals("", t.now!!.cur)
        assertTrue(t.unsure)
        t.moved(url(79))
        assertFalse(t.unsure)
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
    fun theNumberInTheAddressIsNeverGivenUp() {
        // The real site: every start of a player is a new blob, the lists are blobs too, and nothing else says anything.
        val t = open()
        val seen = mutableListOf<String?>()
        fun look(s: Seen) { var n = 0; do { val again = t.seen(s, n++); seen += t.now!!.id } while (again) }
        look(Seen("blob:1", slot = "1|415|")); look(Seen("blob:2")); look(Seen("blob:3", slot = "1|415|")); look(Seen("blob:4", slot = "9|50|광고"))
        assertEquals(setOf<String?>("77"), seen.filterIndexed { i, _ -> i < 3 }.toSet())
        seen.clear()
        t.moved(url(78)); seen += t.now!!.id
        look(Seen("blob:5", slot = "2|300|")); look(Seen("blob:6", slot = "7|300|다시 그림")); look(Seen("blob:7", dom = "12", slot = "7|300|"))
        assertEquals(setOf<String?>("78"), seen.toSet())
        // Swiped back.
        seen.clear()
        t.moved(url(77)); seen += t.now!!.id
        look(Seen("blob:8", slot = "1|415|"))
        assertEquals(setOf<String?>("77"), seen.toSet())
        assertEquals("blob:8", t.now!!.cur)
        assertEquals("", t.why)
    }

    @Test
    fun aSiteThatNumbersItsDataDifferently() {
        // The address says 77, the data calls the same video 5512.
        val t = open()
        t.learn(Feed.Item("5512", "제목", listOf(list(77))))
        t.watch(Seen("blob:a", dom = "5512", sure = true, list = list(77)))
        assertEquals(at(77), t.now!!.video)
        assertEquals("blob:a", t.now!!.cur)
        t.watch(Seen("blob:a", dom = "5512", sure = true, list = list(77)))
        assertEquals(at(77), t.now!!.video)
        t.learn(Feed.Item("5513", "제목", listOf(list(78))))
        t.moved(url(78))
        t.watch(Seen("blob:b", dom = "5513", sure = true, list = list(78)))
        assertEquals(at(78), t.now!!.video)
        assertEquals("blob:b", t.now!!.cur)
    }

    /** What the page tells about slide [n], with the title [title] written on it. */
    private fun slide(cur: String, n: Int, title: String?, known: Set<Int> = setOf(77, 78, 79)) = known.filter { "제목 $it" == title }.map { "$it" }.let { ids ->
        Seen(cur, dom = ids.singleOrNull(), byTitle = ids.isNotEmpty(), shown = ids.toSet(), title = title, slot = "$n|200|", away = (1..9).filter { it != n }.map { "$it" })
    }

    @Test
    fun theReportedOne() {
        // The address stays "?id=77" while people swipe on, and every player is a new blob.
        val t = open()
        t.learn(item(77)); t.learn(item(78))
        t.watch(slide("blob:a", 1, "제목 77"))
        assertEquals(at(77), t.now!!.video)
        // The name on the screen is the one the site gives 78.
        t.watch(slide("blob:b", 2, "제목 78"))
        assertEquals(at(78), t.now!!.video)
        assertTrue(t.now!!.page.contains("id=78"))
        assertEquals("blob:b", t.now!!.cur)
        // One the site's data didn't have yet: certainly not 77, and known by its name, never by its blob.
        t.watch(slide("blob:c", 3, "처음 보는 쇼츠"))
        assertEquals("name:shorts.site.tv:처음보는쇼츠", t.now!!.video)
        assertTrue("77번" in t.why)
        t.watch(slide("blob:c2", 3, "처음 보는  쇼츠!"))
        assertEquals("name:shorts.site.tv:처음보는쇼츠", t.now!!.video)
        // Then its data comes.
        t.learn(Feed.Item("80", "처음 보는 쇼츠", listOf(list(80))))
        t.watch(slide("blob:c2", 3, "처음 보는 쇼츠").copy(dom = "80", byTitle = true, shown = setOf("80")))
        assertEquals(at(80), t.now!!.video)
        // And back.
        t.watch(slide("blob:a9", 1, "제목 77"))
        assertEquals(at(77), t.now!!.video)
        assertEquals("", t.why)
    }

    @Test
    fun withoutProofTheAddressCounts() {
        val t = open()
        // The site said nothing about 77: whatever the slides do, the address's number stays.
        val seen = mutableSetOf<String?>()
        for ((n, title) in listOf(1 to null, 2 to "무엇인가 다른 제목", 3 to null)) {
            var w = 0
            do { val again = t.seen(slide("blob:$n", n, title, emptySet()), w++); seen += t.now!!.video } while (again)
        }
        // (The first one had no name to compare with.)
        assertEquals(setOf<String?>(at(77)), seen)
        assertTrue(t.why.isNotEmpty())
        // What plays isn't taken for 77's, so 77 itself is fetched by its number.
        assertEquals("", t.now!!.cur)
        // The site's name for 77 comes, and it isn't what is written there.
        t.learn(item(77))
        t.watch(slide("blob:2", 2, "무엇인가 다른 제목", emptySet()))
        assertEquals("name:shorts.site.tv:무엇인가다른제목", t.now!!.video)
    }

    @Test
    fun theNameOnTheFirstOneIsProofToo() {
        // The site's data is of no use at all, but the names can be read.
        val t = open()
        assertTrue(t.seen(slide("blob:a", 1, null, emptySet()), 0))
        t.watch(slide("blob:a", 1, "골목길 고양이", emptySet()))
        assertEquals(at(77), t.now!!.video)
        t.watch(slide("blob:b", 2, "옥상 정원", emptySet()))
        assertEquals("name:shorts.site.tv:옥상정원", t.now!!.video)
        t.watch(slide("blob:a5", 1, "골목길 고양이", emptySet()))
        assertEquals(at(77), t.now!!.video)
        assertEquals("blob:a5", t.now!!.cur)
    }

    @Test
    fun aSiteWhoseAddressFollowsKeepsToIt() {
        val t = open()
        listOf(77, 78, 79).forEach { t.learn(item(it)) }
        t.watch(slide("blob:a", 1, "제목 77"))
        t.moved(url(78))
        // The slide before is still there for a moment.
        assertTrue(t.seen(slide("blob:a", 1, "제목 77"), 0))
        assertEquals(at(78), t.now!!.video)
        t.watch(slide("blob:b", 2, "제목 78"))
        assertEquals("blob:b", t.now!!.cur)
        // A text on the video that isn't its name changes nothing.
        t.watch(slide("blob:b2", 2, "이어서 재생할까요"))
        assertEquals(at(78), t.now!!.video)
        // Once the site forgets to change its address.
        t.watch(slide("blob:c", 3, "제목 79"))
        assertEquals(at(79), t.now!!.video)
    }

    @Test
    fun anAddressWithoutANumber() {
        val t = ShortTracker().apply { loaded("https://shorts.site.tv/") }
        t.watch(slide("blob:a", 1, "이름만 있는 쇼츠", emptySet()))
        assertEquals("name:shorts.site.tv:이름만있는쇼츠", t.now!!.video)
        t.watch(Seen("blob:b"))
        assertEquals(Feed.unknown("blob:b"), t.now!!.video)
        // A number that turns up counts at once.
        t.moved(url(38))
        assertEquals(at(38), t.now!!.video)
    }

    @Test
    fun aFirstVideoThatStartsOverIsStillTheFirst() {
        val t = open()
        t.watch(Seen("blob:a", slot = "5|200|제목"))
        // New words, a page that is drawn anew: the first wasn't swiped away.
        for ((n, other) in listOf("5|200|제목", "5|200|다른", "6|201|제목").withIndex()) {
            t.watch(Seen("blob:a$n", slot = other))
            assertEquals(other, at(77), t.now!!.video)
        }
        // Its data can only be taken when the place is the same too.
        t.watch(Seen("blob:z", slot = "5|200|제목"))
        assertEquals("blob:z", t.now!!.cur)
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
