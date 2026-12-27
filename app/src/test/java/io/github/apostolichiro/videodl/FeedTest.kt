package io.github.apostolichiro.videodl

import io.github.apostolichiro.videodl.engine.Feed
import io.github.apostolichiro.videodl.engine.Links
import io.github.apostolichiro.videodl.engine.PageData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedTest {
    private val page = "https://shorts.site.tv/?id=77&ids=77,78,79"

    private fun entry(id: Int) =
        """{"items_id":"$id","items_name":"영상 $id","author":{"id":5,"name":"작성자"},"category_id":3,"duration":${id - 50},"items_serial":"https:\/\/cdn.tv\/$id\/items1.m3u8?token=x","video":{"play_addr":{"url_list":["https://cdn.tv/$id/items1.m3u8?token=x"]},"cover":{"url_list":["https://cdn.tv/$id.jpg"]}}}"""

    @Test
    fun knowsFeeds() {
        for (u in listOf(page, "https://site.tv/shorts?id=7", "https://site.tv/shorts/7", "https://m.shorts.site.tv/", "https://site.tv/reels/abc")) assertTrue(u, Feed.isFeed(u))
        for (u in listOf("https://site.tv/watch?id=7", "https://www.youtube.com/shorts/abcdefghijk", "https://site.tv/shortstories/7", "https://site.tv/")) assertFalse(u, Feed.isFeed(u))
    }

    @Test
    fun everyShortHasItsOwnAddress() {
        assertEquals("77", Feed.idIn(page))
        assertEquals("https://shorts.site.tv/?id=78", Feed.pageOf(page, "78"))
        assertEquals(page, Feed.pageOf(page, "77"))
        assertEquals("https://site.tv/shorts/78", Feed.pageOf("https://site.tv/shorts/77", "78"))
        assertEquals("https://site.tv/shorts?id=78&lang=ko", Feed.pageOf("https://site.tv/shorts?id=77&lang=ko", "78"))
        assertEquals("https://shorts.site.tv/?id=78", Feed.pageOf("https://shorts.site.tv/", "78"))
        assertNotEquals(Links.normalize(page), Links.normalize(Feed.pageOf(page, "78")!!))
        // The app can ask the site for the new one's data at that address.
        assertTrue("id=78&ids=78" in PageData.shortsApi(Feed.pageOf(page, "78")!!)!!)
    }

    @Test
    fun readsEveryVideoOfAList() {
        val list = Feed.items("""{"code":0,"id":"page","data":{"list":[${(77..80).joinToString(",") { entry(it) }}]}}""", page)
        assertEquals(listOf("77", "78", "79", "80"), list.map { it.id })
        assertEquals("영상 78", list[1].title)
        assertEquals(listOf("https://cdn.tv/78/items1.m3u8?token=x"), list[1].urls)
        assertEquals("https://cdn.tv/78.jpg", list[1].cover)
        assertEquals(28.0, list[1].seconds!!, 0.0)
        // By id instead of in a row, one alone, and with the id only further in.
        assertEquals(listOf("77", "78"), Feed.items("""{"items":{"77":${entry(77)},"78":${entry(78)}}}""", page).map { it.id })
        assertEquals(listOf("77"), Feed.items(entry(77), page).map { it.id })
        assertEquals(listOf("9"), Feed.items("""[{"title":"바깥","media":{"video_id":9,"src":"https://cdn.tv/9/a.m3u8"}}]""", page).map { it.id })
        assertEquals("바깥", Feed.items("""[{"title":"바깥","media":{"video_id":9,"src":"https://cdn.tv/9/a.m3u8"}}]""", page)[0].title)
        assertEquals(0, Feed.items("<html>", page).size)
    }

    @Test
    fun theSameStreamWithAnotherTokenIsTheSameVideo() {
        val a = Feed.identity("https://cdn.tv/78/items1.m3u8?token=abc&expires=1")
        assertEquals(a, Feed.identity("https://CDN.tv/78/items1.m3u8?expires=2&token=def"))
        assertNotEquals(a, Feed.identity("https://cdn.tv/79/items1.m3u8?token=abc&expires=1"))
        assertNotEquals(Feed.identity("https://cdn.tv/play.m3u8?id=1&sig=a"), Feed.identity("https://cdn.tv/play.m3u8?id=2&sig=a"))
        assertTrue(Feed.onlyStream(a))
        assertFalse(Feed.onlyStream(Feed.identity(page, "78")))
        assertFalse(Feed.onlyStream(null))
        assertNull(Feed.idIn("https://shorts.site.tv/"))
    }
}
