package io.github.apostolichiro.videodl

import io.github.apostolichiro.videodl.engine.Direct
import io.github.apostolichiro.videodl.engine.Errors
import io.github.apostolichiro.videodl.engine.LineMessage
import io.github.apostolichiro.videodl.engine.Feed
import io.github.apostolichiro.videodl.engine.PageData
import io.github.apostolichiro.videodl.engine.PageStreams
import io.github.apostolichiro.videodl.engine.Sniff
import io.github.apostolichiro.videodl.engine.Streams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageDataTest {
    private val page = "https://shorts.site.tv/?id=77"
    private val api = PageData.shortsApi(page)!!

    private fun entry(id: Int, name: String = "id") =
        """{"$name":$id,"title":"영상 $id","items_serial":"https:\/\/cdn.tv\/$id\/items1.m3u8","video":{"play_addr":{"url_list":["https:\/\/cdn.tv\/$id\/items1.m3u8"]},"cover":"https://cdn.tv/$id.jpg"}}"""

    @Test
    fun knowsTheRequestBehindAShortPage() {
        assertEquals("https://shorts.site.tv/__api/?_Action=short&_Method=collection&page=1&limit=10&id=77&ids=77&media_sdk=1&ads=1", api)
        assertEquals("https://shorts.site.tv/__api/?_Action=short&_Method=collection&page=1&limit=10&id=7&ids=7,8&media_sdk=1&ads=1", PageData.shortsApi("https://shorts.site.tv/?ids=7,8&id=7#x"))
        assertNull(PageData.shortsApi("https://shorts.site.tv/"))
        assertNull(PageData.shortsApi("https://shorts.site.tv/about?id=7"))
        assertNull(PageData.shortsApi("https://site.tv/?_Action=items&items_id=7"))
    }

    @Test
    fun findsThePagesOwnVideoInAList() {
        val list = "{\"code\":200,\"data\":[" + listOf(75, 76, 77, 78, 79, 80, 81).joinToString(",") { entry(it) } + "]}"
        val f = PageData.streams(list, page, api)
        assertEquals(listOf("https://cdn.tv/77/items1.m3u8"), f.own)
        assertEquals(emptyList<String>(), f.others)
        // The site's own answer for the next videos: nothing about this page.
        val next = "[" + (90..99).joinToString(",") { entry(it) } + "]"
        val g = PageData.streams(next, page, "https://shorts.site.tv/__api/?page=2&id=90")
        assertEquals(emptyList<String>(), g.own)
        assertEquals(10, g.others.size)
    }

    @Test
    fun theFirstEntryIsTheOneAskedFor() {
        val f = PageData.streams("{\"id\":\"77\",\"list\":[" + (1..6).joinToString(",") { entry(it, "no_name") } + "]}", page, api)
        assertEquals(listOf("https://cdn.tv/1/items1.m3u8"), f.own)
    }

    @Test
    fun readsIdsWrittenAsTextAndIgnoresOtherAnswers() {
        val p = "https://site.tv/?_Action=items&items_id=38662"
        val f = PageData.streams("""{"items":[{"items_id":"38661","u":"/hls/AAAAAAAAAAAAAAAA.m3u8"},{"items_id":"38662","u":"/hls/BBBBBBBBBBBBBBBB.m3u8"}]}""", p, "https://site.tv/api")
        assertEquals(listOf("https://site.tv/hls/BBBBBBBBBBBBBBBB.m3u8"), f.own)
        assertEquals(0, PageData.streams("<html>.m3u8</html>", p, null).others.size)
        assertEquals(0, PageData.streams("""{"player":"https://site.tv/player.shtml?f=.m3u8?"}""", p, null).others.size)
    }

    @Test
    fun theOwnVideoCountsNextToOnesLoadedAhead() {
        val own = "https://cdn.tv/77/items1.m3u8"
        val next = "https://cdn.tv/78/items1.m3u8"
        val found = Sniff.merge(listOf(next), emptyList(), listOf(own))
        assertEquals(listOf(own, next), found)
        fun media(s: Double) = "#EXTM3U\n#EXTINF:$s,\na.ts"
        val pages = mapOf(own to media(14.0), next to media(41.0))
        fun best(h: Streams.Hints) = Streams.rank(found, h) { pages[it] }.map { it.url }
        // The next video, loaded ahead, is longer: it still isn't the page's.
        assertEquals(listOf(own), best(Streams.Hints(setOf(own))))
        assertEquals(listOf(own), best(Streams.Hints(setOf(own), seconds = 14.02)))
        // Swiped on without the address changing.
        assertEquals(listOf(next), best(Streams.Hints(setOf(own), seconds = 41.0)))
        // Refused while looking: still the page's own first.
        assertEquals(own, Streams.rank(found, Streams.Hints(setOf(own))) { null }.first().url)
    }

    @Test
    fun aLongVideoIsNotReplacedByTheAdBeforeIt() {
        fun media(s: Int) = "#EXTM3U\n#EXTINF:$s,\na.ts"
        val pages = mapOf("https://c/ad1.m3u8" to media(15), "https://c/film.m3u8" to media(1500), "https://site.tv/hls/A.m3u8" to media(1500), "https://site.tv/hls/B.m3u8" to media(90))
        val r = Streams.rank(listOf("https://c/ad1.m3u8", "https://c/film.m3u8"), Streams.Hints(seconds = 15.0, spare = listOf("https://site.tv/hls/A.m3u8", "https://site.tv/hls/B.m3u8"))) { pages[it] }
        assertEquals(listOf("https://c/film.m3u8", "https://site.tv/hls/A.m3u8"), r.map { it.url })
    }

    @Test
    fun aListReachedThroughARedirectNamesItsPiecesFromThere() {
        val t = Streams.absolute(
            "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k.bin\"\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",URI=\"/s/a.m3u8\"\n#EXTINF:2,\nseg1.ts?x=1\nhttps://o.tv/2.ts\n",
            "https://cdn.tv/v/9/index.m3u8?sig=1",
        )
        assertEquals(
            listOf("#EXTM3U", "#EXT-X-KEY:METHOD=AES-128,URI=\"https://cdn.tv/v/9/k.bin\"", "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",URI=\"https://cdn.tv/s/a.m3u8\"", "#EXTINF:2,", "https://cdn.tv/v/9/seg1.ts?x=1", "https://o.tv/2.ts", ""),
            t.lines(),
        )
    }

    @Test
    fun refererAndCookiesLikeABrowser() {
        val h = Direct.Headers("x", "UA", "https://site.tv/?items_id=1", { null })
        assertEquals("https://site.tv/?items_id=1", h.refererFor("https://site.tv/hls/A.m3u8"))
        assertEquals("https://site.tv/", h.refererFor("https://cdn.tv/a.ts"))
        assertEquals("https://site.tv/", h.refererFor("https://site.tv.cdn.net/a.ts"))
        assertNull(h.refererFor("http://cdn.tv/a.ts"))
        assertEquals("https://site.tv/?items_id=1", Direct.Headers("x", "UA", "https://site.tv/?items_id=1", { null }, wholeReferer = true).refererFor("https://cdn.tv/a.ts"))
        assertEquals("a=1; b=3; c=4", Direct.mergeCookies("a=1; b=2", null, "b=3;c=4"))
        assertNull(Direct.mergeCookies(null, " "))
        assertEquals("/hls/A.m3u8", Direct.pathOf("https://site.tv/hls/A.m3u8?token=secret"))
    }

    @Test
    fun readsWhatThePageFetchedForTheApp() {
        val head = """{"id":7,"status":200,"url":"https://cdn.tv/가.ts"}""".toByteArray()
        val body = byteArrayOf(0x47, 0, -1, 0x47)
        val r = LineMessage.read(byteArrayOf(0, 0, 0, head.size.toByte()) + head + body)!!
        assertEquals(7, r.id)
        assertEquals(200, r.status)
        assertEquals("https://cdn.tv/가.ts", r.url)
        assertEquals(body.toList(), r.data.toList())
        assertNull(LineMessage.read(byteArrayOf(0, 0)))
        assertNull(LineMessage.read(byteArrayOf(127, 0, 0, 0, 1)))
        assertNull(LineMessage.read("not from the hook".toByteArray()))
        assertEquals(false, r.kept)
        val kept = LineMessage.of(org.json.JSONObject("""{"id":8,"status":200,"kept":1}"""), body)
        assertEquals(true, kept.kept)
        assertEquals("script", LineMessage.of(org.json.JSONObject("""{"id":9,"status":200,"kind":"script"}"""), body).info.optString("kind"))
    }

    @Test
    fun aPageOutOfSightKeepsMoreAndOnlyTheBest() {
        assertTrue("alone = true" in PageStreams.HOOK_ALONE)
        assertTrue("alone = false" in PageStreams.HOOK && "alone = true" !in PageStreams.HOOK)
    }

    @Test
    fun saysWhenEveryWayWasRefused() {
        val refused = Errors.korean("페이지: browser: TypeError: Failed to fetch / 영상 서버 주소: HTTP Error 403")
        assertTrue("403" in refused)
        assertEquals("그대로 보여 줘요.", Errors.korean(Errors.PLAIN + "그대로 보여 줘요."))
        assertEquals("DRM으로 보호된 영상이라 받을 수 없어요.", Errors.korean(io.github.apostolichiro.videodl.engine.Recording.Protected().message))
        assertTrue("[복사]" in Errors.korean("페이지: browser: TypeError: Failed to fetch / 영상 서버 주소: browser: 답을 읽지 못함"))
    }

    @Test
    fun aNameWithoutAStream() {
        val page = "https://site.tv/premium/?_Action=items&items_id=1378"
        val data = """{"code":0,"user":{"id":1378,"nickname":"남의 이름","name":"남의 이름"},"rows":[{"items_id":"1377","items_name":"앞 영상"},{"items_id":"1378","items_name":"여름밤 산책 1부","author":{"name":"작성자"}}]}"""
        assertEquals("여름밤 산책 1부", PageData.titleById(data, page))
        assertEquals("제목", PageData.titleById("""{"data":{"id":1378,"title":"제목"}}""", page))
        // A number that happens to be the same is something else's.
        assertEquals(null, PageData.titleById("""{"comments":[{"id":1378,"name":"댓글 쓴 사람"}]}""", page))
        assertEquals(null, PageData.titleById("""{"rows":[{"items_id":1377,"items_name":"앞 영상"}]}""", page))
        assertEquals(null, PageData.titleById(data, "https://site.tv/premium/"))
    }

    @Test
    fun anIdInTheAddressIsAnItemsIdInTheData() {
        val page = "https://shorts.site.tv/?id=38"
        val data = """{"data":[{"id":9001,"items_id":38,"items_name":"골목길 고양이","author":{"id":5,"name":"작성자"},"video":{"play_addr":{"url_list":["https://cdn.tv/v/1/play"]}}},{"id":9002,"items_id":39,"items_name":"옥상 정원"}],"comments":[{"id":1,"video_id":38,"name":"댓글 쓴 사람"}]}"""
        assertEquals("골목길 고양이", PageData.titleById(data, page))
        assertEquals(listOf("38" to "골목길 고양이", "39" to "옥상 정원"), Feed.items(data, page).map { it.id to it.title })
        assertEquals(null, PageData.titleById("""{"comments":[{"video_id":38,"name":"댓글 쓴 사람"}]}""", page))
        assertEquals("https://shorts.site.tv/__api/?_Action=short&_Method=collection&page=2&limit=10&id=38&ids=38&media_sdk=1&ads=1", PageData.shortsApi(page, 2))
    }
}
