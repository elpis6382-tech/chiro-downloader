package io.github.apostolichiro.videodl

import io.github.apostolichiro.videodl.engine.Sniff
import io.github.apostolichiro.videodl.engine.Streams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamsTest {
    private val master = """
        #EXTM3U
        #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=900000,BANDWIDTH=1000000,RESOLUTION=854x480
        480/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080
        https://cdn.example.com/v/1080/index.m3u8
    """.trimIndent()

    private fun media(vararg seconds: Double) = "#EXTM3U\n" + seconds.joinToString("\n") { "#EXTINF:$it,\nseg.ts" } + "\n#EXT-X-ENDLIST"

    @Test
    fun readsPlaylists() {
        val p = Streams.parse(master, "https://cdn.example.com/v/master.m3u8")
        assertEquals(2, p.variants.size)
        assertEquals("https://cdn.example.com/v/480/index.m3u8", p.variants[0].url)
        assertEquals(1000000L, p.variants[0].bandwidth)
        assertEquals(1080, Streams.best(p.variants)!!.height)
        assertEquals(30.5, Streams.parse(media(10.0, 10.0, 10.5), "https://x/a.m3u8").seconds!!, 0.01)
    }

    @Test
    fun picksTheLongestRealVideo() {
        val pages = mapOf(
            "https://ads.example.com/ad/vast/1.m3u8" to media(30.0, 30.0, 30.0),
            "https://cdn.example.com/preview/2.m3u8" to media(5.0, 5.0),
            "https://cdn.example.com/v/master.m3u8" to master,
            "https://cdn.example.com/v/1080/index.m3u8" to media(600.0, 600.0),
            "https://cdn.example.com/other/index.m3u8" to media(20.0),
        )
        val streams = listOf(
            "https://cdn.example.com/other/index.m3u8",
            "https://ads.example.com/ad/vast/1.m3u8",
            "https://cdn.example.com/preview/2.m3u8",
            "https://cdn.example.com/v/master.m3u8",
        )
        val pick = Streams.pick(streams) { pages[it] }!!
        assertEquals("https://cdn.example.com/v/master.m3u8", pick.url)
        assertEquals(1200.0, pick.seconds!!, 0.01)
        assertEquals(1080, pick.height)
        assertTrue(Streams.looksLikeExtra("https://cdn.example.com/preview/2.m3u8"))
        // Nothing readable: the newest one.
        assertEquals(streams[0], Streams.pick(streams) { null }!!.url)
    }

    @Test
    fun picksTheListOfQualitiesAndNotTheOneThatPlayed() {
        val pages = mapOf(
            "https://cdn.example.com/v/master.m3u8" to master,
            "https://cdn.example.com/v/480/index.m3u8" to media(600.0, 601.5),
            "https://cdn.example.com/v/1080/index.m3u8" to media(600.0, 600.0),
        )
        val played = "https://cdn.example.com/v/480/index.m3u8"
        val pick = Streams.pick(listOf(played, "https://cdn.example.com/v/master.m3u8")) { pages[it] }!!
        assertEquals("https://cdn.example.com/v/master.m3u8", pick.url)
        assertEquals(1080, pick.height)
        // Also when the player went through many others after it.
        val many = (1..8).map { "https://cdn.example.com/x/$it.m3u8" }
        val late = Streams.pick(many + played + "https://cdn.example.com/v/master.m3u8") { pages[it] ?: media(600.0, 600.0) }!!
        assertEquals("https://cdn.example.com/v/master.m3u8", late.url)
        // A list that doesn't say its sizes still wins over one of its entries.
        val plain = mapOf("https://c/m.m3u8" to "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=9\na.m3u8", "https://c/a.m3u8" to media(60.0), "https://c/b.m3u8" to media(60.0))
        assertEquals("https://c/m.m3u8", Streams.pick(listOf("https://c/b.m3u8", "https://c/m.m3u8")) { plain[it] }!!.url)
    }

    @Test
    fun findsSoundThatComesSeparately() {
        val p = Streams.parse(
            """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="hi",NAME="English",LANGUAGE="en",URI="en.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="hi",NAME="한국어, 원음",DEFAULT=YES,URI="ko.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="sub",NAME="자막",URI="sub.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2",AUDIO="hi",SUBTITLES="sub"
            1080.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360,AUDIO="inside"
            360.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=500000,RESOLUTION=320x180
            180.m3u8
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="inside",NAME="main",DEFAULT=YES
            """.trimIndent(),
            "https://cdn.example.com/v/master.m3u8",
        )
        assertEquals(listOf("https://cdn.example.com/v/ko.m3u8", null, null), p.variants.map { it.audio })
        assertEquals("https://cdn.example.com/v/ko.m3u8", Streams.best(p.variants)!!.audio)
    }
}

class StreamsMediaTest {
    @Test
    fun readsPiecesKeysAndInitSegment() {
        val text = """
            #EXTM3U
            #EXT-X-MEDIA-SEQUENCE:7
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x000102030405060708090a0b0c0d0e0f
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:4.0,
            a.m4s
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:4.0,
            https://other.cdn/b.m4s?x=1
            #EXT-X-ENDLIST
        """.trimIndent()
        val m = Streams.media(text, "https://cdn.example.com/v/index.m3u8")
        assertEquals(null, m.unsupported)
        assertEquals(2, m.segments.size)
        assertEquals("https://cdn.example.com/v/a.m4s", m.segments[0].url)
        assertEquals(7L, m.segments[0].sequence)
        assertEquals("https://cdn.example.com/v/key.bin", m.segments[0].key!!.uri)
        assertEquals("https://cdn.example.com/v/init.mp4", m.segments[0].map)
        assertEquals(null, m.segments[1].key)
        assertEquals(8L, m.segments[1].sequence)
        assertEquals(15, Streams.iv(m.segments[0].key!!, 7)[15].toInt())
        assertEquals(7, Streams.iv(Streams.Key("AES-128", "k", null), 7)[15].toInt())
        assertEquals("encryption SAMPLE-AES", Streams.media("#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\"\n#EXTINF:1,\na.ts", "https://x/").unsupported)
    }
}

class PageStreamsTest {
    private val own = "https://site.tv/hls/0123456789ABCDEF0123456789ABCDEF.m3u8"
    private val other = "https://site.tv/hls/FEDCBA9876543210FEDCBA9876543210.m3u8"

    @Test
    fun streamsWrittenInAPageCountUntilOnePlays() {
        assertEquals(2, Sniff.kind(own))
        val file = "https://site.tv/intro.mp4"
        assertEquals(listOf(own, other, file), Sniff.merge(listOf(file), listOf(own, other, own, "https://site.tv/app.js")))
        // What the page really plays replaces what was only written in it.
        assertEquals(listOf(other, file), Sniff.merge(listOf(other, file), listOf(own)))
        val oneQuality = "https://site.tv/hls/480/index.m3u8"
        assertEquals(listOf(oneQuality, own), Sniff.merge(Sniff.add(listOf(own), oneQuality), listOf(own, other)))
    }

    @Test
    fun anAdPlayingFirstDoesNotHideThePagesVideo() {
        val ad = "https://site.tv/ads/preroll.m3u8"
        assertEquals(listOf(own, ad), Sniff.merge(listOf(ad), listOf(own)))
    }

    @Test
    fun aPageListingManyVideosDoesNotGuess() {
        val list = (1..8).map { "https://site.tv/hls/000000000000000$it.m3u8" }
        assertEquals(emptyList<String>(), Sniff.merge(emptyList(), list))
        assertEquals(listOf(list[3]), Sniff.merge(listOf(list[3]), list))
    }

    @Test
    fun aPlayerPageIsNotAVideo() {
        assertEquals(null, Sniff.kind("https://site.tv/player.shtml"))
        assertEquals(null, Sniff.kind("https://site.tv/player.shtml?file=https://cdn.tv/a.m3u8?t=1"))
        assertEquals(null, Sniff.kind("https://site.tv/s/hls.js?x=.m3u8?"))
        assertEquals(1, Sniff.kind("https://site.tv/a.mkv"))
        assertTrue(Sniff.isPage("https://site.tv/v/Player.SHTML?id=1"))
        assertTrue(!Sniff.isPage(own))
    }

    @Test
    fun onlyTheSameVideoStandsInForTheChosenStream() {
        fun media(s: Int) = "#EXTM3U\n#EXTINF:$s,\na.ts"
        val pages = mapOf("https://c/main.m3u8" to media(1200), "https://c/mirror.m3u8" to media(1201), "https://c/next.m3u8" to media(300))
        val ranked = Streams.rank(listOf("https://c/next.m3u8", "https://c/main.m3u8", "https://c/mirror.m3u8", "https://c/closed.m3u8", "https://c/promo.mp4")) { pages[it] }
        assertEquals(listOf("https://c/main.m3u8", "https://c/mirror.m3u8", "https://c/closed.m3u8"), ranked.map { it.url })
        assertEquals(emptyList<Streams.Pick>(), Streams.rank(emptyList()) { null })
    }
}
