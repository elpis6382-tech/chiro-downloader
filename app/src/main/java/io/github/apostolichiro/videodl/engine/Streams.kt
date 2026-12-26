package io.github.apostolichiro.videodl.engine

import java.net.URL

/**
 * Choosing which of the video streams a page played is "the" video: pages also load ads, previews of other
 * videos and trailers. The real one is nearly always the longest, so each stream's length is read from its
 * playlist (a few small downloads, well under a second).
 */
object Streams {
    /** [audio]: the playlist its sound comes from, when the sound is a stream of its own. */
    data class Variant(val url: String, val bandwidth: Long, val height: Int?, val audio: String? = null)

    /** What a playlist says: the variants of a master playlist, or the length of a media playlist. */
    data class Playlist(val variants: List<Variant>, val seconds: Double?)

    data class Pick(val url: String, val seconds: Double?, val height: Int?)

    private val shortClip = Regex("""(preview|trailer|teaser|thumb|sprite|promo|advert|[/_.-]ads?[/_.-]|vast|preroll)""", RegexOption.IGNORE_CASE)

    /** Streams whose address says they're previews or ads. */
    fun looksLikeExtra(url: String): Boolean = shortClip.containsMatchIn(url.substringBefore('?'))

    fun parse(text: String, base: String): Playlist {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val variants = mutableListOf<Variant>()
        // Sound that comes separately: each group's tracks (the attributes of their lines), in order.
        val sounds = lines.filter { it.startsWith("#EXT-X-MEDIA:", ignoreCase = true) }.map(::attrs)
            .filter { it["TYPE"].equals("AUDIO", ignoreCase = true) }.groupBy { it["GROUP-ID"] }
        // The group's own choice, or its first track. One without an address is already inside the video.
        fun soundOf(group: String?): String? = sounds[group]?.takeIf { group != null }
            ?.let { g -> g.firstOrNull { it["DEFAULT"].equals("YES", ignoreCase = true) } ?: g.first() }
            ?.get("URI")?.let { resolve(base, it) }
        var seconds = 0.0
        var segments = 0
        var i = 0
        while (i < lines.size) {
            val l = lines[i]
            when {
                l.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) -> {
                    val bw = Regex("""(?<![-A-Z])BANDWIDTH=(\d+)""").find(l)?.groupValues?.get(1)?.toLongOrNull() ?: 0
                    val h = Regex("""RESOLUTION=\d+x(\d+)""").find(l)?.groupValues?.get(1)?.toIntOrNull()
                    val next = lines.getOrNull(i + 1)
                    if (next != null && !next.startsWith("#")) {
                        variants += Variant(resolve(base, next), bw, h, soundOf(attrs(l)["AUDIO"]))
                        i++
                    }
                }
                l.startsWith("#EXTINF:", ignoreCase = true) -> {
                    l.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull()?.let { seconds += it; segments++ }
                }
            }
            i++
        }
        return Playlist(variants, if (segments > 0) seconds else null)
    }

    fun resolve(base: String, ref: String): String = try {
        URL(URL(base), ref).toString()
    } catch (_: Exception) {
        ref
    }

    /** [text] with every address in it written out whole, as seen from [base]. */
    fun absolute(text: String, base: String): String = text.lines().joinToString("\n") { line ->
        val l = line.trim()
        when {
            l.isEmpty() -> l
            l.startsWith("#") -> uriAttr.replace(l) { "URI=\"" + resolve(base, it.groupValues[1]) + "\"" }
            else -> resolve(base, l)
        }
    }

    private val uriAttr = Regex("""(?<![A-Z-])URI="([^"]*)"""")

    /** How one segment is encrypted (AES-128 with the key at [uri]), if it is. */
    data class Key(val method: String, val uri: String?, val iv: String?)

    data class Segment(val url: String, val sequence: Long, val key: Key?, val map: String?)

    /** A media playlist's pieces in order; [unsupported] says why it can't be downloaded piece by piece. */
    data class Media(val segments: List<Segment>, val unsupported: String?)

    private val attr = Regex("""([A-Z0-9-]+)=("([^"]*)"|[^,]*)""")

    private fun attrs(line: String): Map<String, String> =
        attr.findAll(line.substringAfter(':')).associate { m -> m.groupValues[1] to (m.groups[3]?.value ?: m.groupValues[2]) }

    fun media(text: String, base: String): Media {
        val segments = mutableListOf<Segment>()
        var sequence = 0L
        var key: Key? = null
        var map: String? = null
        var unsupported: String? = null
        var expectSegment = false
        for (raw in text.lineSequence()) {
            val l = raw.trim()
            if (l.isEmpty()) continue
            when {
                l.startsWith("#EXT-X-MEDIA-SEQUENCE:", true) -> sequence = l.substringAfter(':').trim().toLongOrNull() ?: 0
                l.startsWith("#EXT-X-KEY:", true) -> {
                    val a = attrs(l)
                    val method = a["METHOD"]?.uppercase() ?: "NONE"
                    key = when (method) {
                        "NONE" -> null
                        "AES-128" -> Key(method, a["URI"]?.let { resolve(base, it) }, a["IV"])
                        else -> {
                            unsupported = "encryption $method"
                            Key(method, null, null)
                        }
                    }
                }
                l.startsWith("#EXT-X-MAP:", true) -> map = attrs(l)["URI"]?.let { resolve(base, it) }
                l.startsWith("#EXT-X-BYTERANGE", true) -> unsupported = "byte ranges"
                l.startsWith("#EXTINF", true) -> expectSegment = true
                l.startsWith("#") -> Unit
                else -> {
                    // A line that isn't a tag is a piece (normally right after its #EXTINF).
                    segments += Segment(resolve(base, l), sequence + segments.size, key, map)
                    expectSegment = false
                }
            }
        }
        return Media(segments, unsupported)
    }

    /** The IV for AES-128: given in the playlist, or the segment's sequence number. */
    fun iv(key: Key, sequence: Long): ByteArray {
        val hex = key.iv?.removePrefix("0x")?.removePrefix("0X")
        if (hex != null && hex.length == 32) return ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        return ByteArray(16).also { b -> for (i in 0 until 8) b[15 - i] = (sequence shr (8 * i)).toByte() }
    }

    /** The best variant of a master playlist (highest resolution, then bandwidth). */
    fun best(variants: List<Variant>): Variant? = variants.maxWithOrNull(compareBy<Variant>({ it.height ?: 0 }, { it.bandwidth }))

    /**
     * The stream that is most likely the page's own video: the longest one that doesn't look like an ad or
     * preview. A player loads the list of qualities and then the one it plays, which are equally long: the list
     * wins, so the best quality is downloaded and not the one that happened to play.
     * [get] fetches a playlist's text (null when it can't be read). Falls back to the first stream.
     */
    fun pick(streams: List<String>, get: (String) -> String?): Pick? = rank(streams, get = get).firstOrNull()

    /**
     * What a page's streams are to it. [own]: known to be the page's own video, by its id. [seconds]: how long the
     * video is that started last. [spare]: also written in the page, for when the others are refused.
     */
    data class Hints(val own: Set<String> = emptySet(), val seconds: Double? = null, val spare: List<String> = emptyList())

    /**
     * [pick]'s choice first, then what may stand in for it: streams just as long (the same video's other
     * addresses) or whose length can't be read. Others are different videos and are left out.
     * Pages with short videos load the next ones ahead, so there the longest says nothing: with [hints] it is the
     * one on screen, or the page's own.
     */
    fun rank(streams: List<String>, hints: Hints = Hints(), get: (String) -> String?): List<Pick> {
        if (streams.isEmpty()) return emptyList()
        // Newest first; the list of qualities is loaded before anything it lists, so the oldest are looked at too.
        val lists = mutableSetOf<String>()
        val spare = hints.spare.filterNot { it in streams }
        val measured = (streams.take(6) + streams.filter { Sniff.kind(it) == 2 }.takeLast(2) + spare.take(4)).distinct().map { s ->
            if (Sniff.kind(s) != 2) return@map Pick(s, null, null)
            val text = get(s) ?: return@map Pick(s, null, null)
            val p = parse(text, s)
            if (p.variants.isEmpty()) return@map Pick(s, p.seconds, null)
            lists += s
            val v = best(p.variants)!!
            val inner = get(v.url)?.let { parse(it, v.url) }
            Pick(s, inner?.seconds, v.height)
        }
        val main = measured.filterNot { it.url in spare }
        val real = main.filterNot { looksLikeExtra(it.url) }.ifEmpty { main }
        fun List<Pick>.near(t: Double, by: Double) = filter { it.seconds != null && kotlin.math.abs(it.seconds - t) <= by }
        val own = real.filter { it.url in hints.own }
        val onScreen = if (real.all { (it.seconds ?: 0.0) <= SHORT }) hints.seconds?.let { real.near(it, 0.5) }.orEmpty() else emptyList()
        // Someone who went on to the next short video on the same page wants that one, not the page's first.
        val lead = if (own.isNotEmpty() && (onScreen.isEmpty() || onScreen.any { it in own })) own else onScreen.ifEmpty { real }
        val length = lead.maxOfOrNull { it.seconds ?: 0.0 } ?: 0.0
        val spares = measured.filter { it.url in spare && !looksLikeExtra(it.url) }
            .filter { it.seconds == null || length == 0.0 || kotlin.math.abs(it.seconds - length) <= SAME_LENGTH }
        if (length == 0.0) return lead + spares
        // Many short videos are equally long by chance: there only what is known to be this one counts.
        val pool = if (length <= SHORT && lead !== real) lead else real
        return (
            pool.near(length, SAME_LENGTH).sortedWith(compareByDescending<Pick> { it.height ?: 0 }.thenByDescending { it.url in lists }) +
                pool.filter { it.seconds == null && Sniff.kind(it.url) == 2 } + spares
            ).distinct()
    }

    /** Up to this long (seconds) a page's videos count as short ones. */
    private const val SHORT = 300.0

    /** Qualities of one video can differ this much in length (seconds). */
    private const val SAME_LENGTH = 3.0
}
