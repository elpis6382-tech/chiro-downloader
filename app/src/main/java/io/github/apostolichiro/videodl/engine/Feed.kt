package io.github.apostolichiro.videodl.engine

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Pages with one short video after the other (shorts). The address often stays that of the first one while the
 * person swipes on, so it can't say which video is meant: every video has an identity of its own here.
 */
object Feed {
    /** One video of a feed, as the site's data describes it. */
    data class Item(val id: String, val title: String?, val urls: List<String>, val cover: String? = null, val seconds: Double? = null) {
        fun toJson(): JSONObject = JSONObject().put("id", id).put("title", title ?: "").put("urls", JSONArray(urls)).put("keyed", JSONArray(urls.filterNot { streamKey(it).startsWith("http") })).put("cover", cover ?: "").put("secs", seconds ?: 0.0)
    }

    private val address = Regex("""^(https?://)([^/?#]+)([^?#]*)(?:\?([^#]*))?""", RegexOption.IGNORE_CASE)
    private val hostName = Regex("""^(www\.|m\.)?(shorts?|reels?|clips?)\.""", RegexOption.IGNORE_CASE)
    private val pathName = Regex("""(^|/)(shorts?|reels?|clips?|foryou|fyp)(/|$)""", RegexOption.IGNORE_CASE)
    private val idName = Regex("""(^|_)(id|idx|no|seq|code)$""", RegexOption.IGNORE_CASE)
    /** Ids of other things around a video. */
    private val otherId = Regex("""author|user|member|channel|owner|music|song|categor|cate|tag|parent|creator|group|board|site|shop|menu|(^|_)ad(s|_|$)|prev|next|page""", RegexOption.IGNORE_CASE)

    /** Whether [page] shows shorts. Big sites with addresses for every video of their own (YouTube, Instagram) don't need this. */
    fun isFeed(page: String): Boolean {
        val m = address.find(page) ?: return false
        return !Web.isVideoSite(page) && (hostName.containsMatchIn(m.groupValues[2]) || pathName.containsMatchIn(m.groupValues[3]))
    }

    private fun query(q: String) = q.split('&').filter { it.isNotEmpty() }.map { it.substringBefore('=') to it.substringAfter('=', "") }

    /** The id in a feed's address ("?id=77", "/shorts/77"), or null. */
    fun idIn(page: String): String? {
        val m = address.find(page) ?: return null
        val q = query(m.groupValues[4])
        (q.firstOrNull { it.first.equals("id", true) } ?: q.firstOrNull { idName.containsMatchIn(it.first) && !otherId.containsMatchIn(it.first) })
            ?.second?.takeIf { it.isNotEmpty() && it != "0" }?.let { return it }
        return Regex("""(?:^|/)(?:shorts?|reels?|clips?)/([\w-]+)/?$""", RegexOption.IGNORE_CASE).find(m.groupValues[3])?.groupValues?.get(1)
    }

    /** The address of the video [id] in the feed at [page], or null when the page's address has no place for an id. */
    fun pageOf(page: String, id: String): String? {
        val now = idIn(page)
        if (now == id) return page
        val m = address.find(page) ?: return null
        val (scheme, host, path, q) = m.destructured
        val params = query(q)
        if (now != null && params.none { it.second == now }) return scheme + host + path.trimEnd('/').substringBeforeLast('/') + "/" + id + if (q.isEmpty()) "" else "?$q"
        // The page's own list ("ids=77,78,79") starts over with the new one.
        val changed = params.filterNot { it.first.equals("ids", true) }.map { if (now != null && it.second == now && idName.containsMatchIn(it.first)) it.first to id else it }
        val full = if (now == null) listOf("id" to id) + changed else changed
        if (now == null && path.trim('/').isNotEmpty() && !pathName.containsMatchIn(path)) return null
        return scheme + host + path + "?" + full.joinToString("&") { it.first + "=" + it.second }
    }

    private const val MANY = 4

    /** The videos in [text] (JSON a page at [page] was built from), each with its own id. */
    fun items(text: String, page: String): List<Item> {
        val root = try {
            JSONTokener(text.trimStart('\uFEFF')).nextValue()
        } catch (_: Exception) {
            return emptyList()
        }
        val out = LinkedHashMap<String, Item>()
        collect(root, page, out)
        if (out.isEmpty() && root is JSONObject) item(root, page)?.let { out[it.id] = it }
        return out.values.toList()
    }

    private fun collect(v: Any?, page: String, out: MutableMap<String, Item>) {
        when (v) {
            is JSONArray -> for (i in 0 until v.length()) entry(v.opt(i), page, out)
            // Also lists written as {"77": {...}, "78": {...}}, and one entry in {"data": {...}}.
            is JSONObject -> v.keys().asSequence().toList().map { v.opt(it) }.forEach { if (it is JSONObject) entry(it, page, out) else collect(it, page, out) }
        }
    }

    private fun entry(v: Any?, page: String, out: MutableMap<String, Item>) {
        val it = (v as? JSONObject)?.let { o -> item(o, page) }
        if (it != null) out.putIfAbsent(it.id, it) else collect(v, page, out)
    }

    private fun item(o: JSONObject, page: String): Item? {
        val urls = PageData.urlsOf(o, page)
        // Its number and its name are worth something without an address too.
        if (urls.isEmpty()) return if (!PageData.isTitled(o)) null else PageData.VIDEO_IDS.firstNotNullOfOrNull { k -> text(o.opt(k)) }?.let { id -> PageData.titleOf(o)?.let { Item(id, it, emptyList(), coverOf(o, 0), secondsOf(o, 0)) } }
        if (urls.size > MANY) return null
        // Without an id of its own it may hold one video that has one; more than that is a list.
        val id = idOf(o) ?: o.keys().asSequence().mapNotNull { o.opt(it) as? JSONObject }.filter { PageData.urlsOf(it, page).isNotEmpty() }.toList()
            .singleOrNull()?.let(::idOf) ?: return null
        return Item(id, PageData.titleOf(o), urls.toList(), coverOf(o, 0), secondsOf(o, 0))
    }

    /** "items_id" or "id" before names like "video_no". */
    private fun idOf(o: JSONObject): String? =
        o.keys().asSequence().filter { idName.containsMatchIn(it) && !otherId.containsMatchIn(it) }
            .sortedBy { k -> listOf("items_id", "id", "item_id", "video_id", "short_id").indexOf(k.lowercase()).let { if (it < 0) 99 else it } }
            .firstNotNullOfOrNull { k -> text(o.opt(k)) }

    private fun text(v: Any?): String? = (v as? String ?: (v as? Number)?.toString())?.trim()?.takeIf { it.isNotEmpty() && it != "0" && it.length <= 64 }

    private fun coverOf(o: JSONObject, depth: Int): String? {
        val keys = o.keys().asSequence().toList()
        keys.filter { Regex("cover|thumb|poster|image", RegexOption.IGNORE_CASE).containsMatchIn(it) }.forEach { k ->
            fun first(v: Any?): String? = when (v) {
                is String -> v.takeIf { s -> s.length < 1000 && (s.startsWith("http") || s.startsWith("/")) }
                is JSONArray -> (0 until v.length()).firstNotNullOfOrNull { first(v.opt(it)) }
                is JSONObject -> v.keys().asSequence().toList().firstNotNullOfOrNull { first(v.opt(it)) }
                else -> null
            }
            first(o.opt(k))?.let { return it }
        }
        return if (depth >= 2) null else keys.firstNotNullOfOrNull { k -> (o.opt(k) as? JSONObject)?.let { coverOf(it, depth + 1) } }
    }

    private fun secondsOf(o: JSONObject, depth: Int): Double? {
        val keys = o.keys().asSequence().toList()
        keys.filter { Regex("(^|_)(duration|seconds|playtime|play_time)$", RegexOption.IGNORE_CASE).containsMatchIn(it) }.forEach { k ->
            val n = (o.opt(k) as? Number)?.toDouble() ?: (o.opt(k) as? String)?.toDoubleOrNull()
            // Some sites count in milliseconds.
            if (n != null && n > 0) return if (n > 20_000) n / 1000 else n
        }
        return if (depth >= 2) null else keys.firstNotNullOfOrNull { k -> (o.opt(k) as? JSONObject)?.let { secondsOf(it, depth + 1) } }
    }

    private val secret = Regex("""^(.*(token|sign|hash|hmac|policy|auth|nonce|session|verify|expire).*|sig|e|st|exp|ts|t|time|s|md5|key-pair-id|uid|rand|r|cb|_|v)$""", RegexOption.IGNORE_CASE)

    /** What stays the same in a stream's address when the site hands it out again: without tokens and times. */
    fun mediaKey(url: String): String {
        val m = address.find(url) ?: return url
        val kept = query(m.groupValues[4]).filterNot { secret.matches(it.first) }.sortedBy { it.first }
        return m.groupValues[2].lowercase() + m.groupValues[3] + if (kept.isEmpty()) "" else "?" + kept.joinToString("&") { "${it.first}=${it.second}" }
    }

    /** The identity of the video [id] of the feed at [page]. */
    fun identity(page: String, id: String): String = "id:" + Links.host(page).lowercase() + ":" + id

    /** The identity of a video whose id isn't known: the list its player uses. */
    fun identity(stream: String): String = "list:" + streamKey(stream)

    /** One whose number isn't known, but the name that is written on it is. */
    fun named(page: String, title: String): String? = title.lowercase().filter { it.isLetterOrDigit() }.takeIf { it.length > 3 }?.let { "name:" + Direct.hostOf(page) + ":" + it.take(80) }

    fun isNamed(video: String?): Boolean = video?.startsWith("name:") == true

    /** One about which nothing is known at all: its source in the page. It is the same only there and then. */
    fun unknown(cur: String): String = "cur:$cur"

    /** Not seen at all yet: the same as nothing. */
    const val NOBODY = "cur:"

    /** One whose number isn't known: which page shows it can't be told. */
    fun isUnnumbered(video: String?): Boolean = video != null && !video.startsWith("id:")

    /** The number in an identity. */
    fun numberOf(video: String?): String? = video?.takeIf { it.startsWith("id:") }?.substringAfterLast(':')

    /** Whether a part of an address looks like it belongs to one video only: no words, sizes, bitrates or dates. */
    private fun tells(part: String): Boolean = when {
        part.isEmpty() -> false
        part.all { it.isDigit() } -> part.length >= 4 && part !in setOf("1080", "1440", "2160", "4320") && !Regex("(19|20)\\d{2}(\\d{2}){0,2}|\\d+000").matches(part)
        Regex("[a-z]{1,3}\\d+(p|k|0{3})?", RegexOption.IGNORE_CASE).matches(part) -> part.length >= 12
        else -> part.length >= 8 && part.any { it.isDigit() } && part.any { it.isLetter() } || part.length >= 20
    }

    /**
     * What tells a stream from others: its address without tokens. Some sites give all their videos the same address
     * with another token; there it is the whole address.
     */
    fun streamKey(url: String): String {
        val u = Sniff.clean(url)
        val key = mediaKey(u)
        val path = key.substringBefore('?').substringAfter('/', "").replace(Regex("""\.\w{2,4}$"""), "")
        return if ('?' in key || path.split('/', '-', '_', '.', ',').any(::tells)) key else u
    }

    /** Whether two addresses are the same stream for sure. */
    fun sameStream(a: String, b: String): Boolean = a == b || streamKey(a) == streamKey(b)

    /** Whether two addresses are different videos for sure (qualities of one video lie side by side or below each other). */
    fun differs(a: String, b: String): Boolean {
        val (x, y) = streamKey(a) to streamKey(b)
        if (x == y || x.startsWith("http") || y.startsWith("http")) return false
        fun dir(k: String) = k.substringBefore('?').substringAfter('/', "").substringBeforeLast('/', "")
        val (p, q) = dir(x) to dir(y)
        return if (p == q) '?' in x && '?' in y else !(p + "/").startsWith("$q/") && !(q + "/").startsWith("$p/")
    }

    /**
     * Why the download of [url] (known as [its], from [page]) is the video [video] with the streams [streams]; null
     * when it isn't, or when that isn't certain: a video twice is better than one that can't be had.
     */
    fun sameAs(its: String?, url: String, page: String?, video: String, streams: List<String>): String? {
        if (video == NOBODY) return null
        if (its == video) return if (isNamed(video)) "같은 제목" else if (isUnnumbered(video)) "같은 영상 주소" else "같은 번호"
        if (its != null && !isUnnumbered(its) && !isUnnumbered(video)) return null
        val same = streams.any { sameStream(it, url) }
        // Before videos had identities what was downloaded after swiping could be another video than its address says.
        if (its == null) {
            val opened = page?.let { p -> idIn(p)?.let { identity(p, it) } }
            return if (same && opened == video) "같은 영상 주소와 페이지" else null
        }
        return if (same) "같은 영상 주소" else null
    }
}
