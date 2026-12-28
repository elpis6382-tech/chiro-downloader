package io.github.apostolichiro.videodl.engine

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Video addresses in the data (JSON) a page is built from. A list there holds many videos; the page's own is the
 * entry with the id from the page's address.
 */
object PageData {
    /**
     * [own]: the streams of the video the page is about, and [title] its name there. [others]: when that can't be
     * told, everything found. [named]: the entry has the page's id in it (it isn't just the first of a list asked for with it).
     */
    class Found(val own: List<String>, val others: List<String>, val title: String? = null, val named: Boolean = false)

    private val address = Regex("""^(https?://[^/?#]+)([^?#]*)(?:\?([^#]*))?""", RegexOption.IGNORE_CASE)
    private val idName = Regex("""(^|_)(id|idx|no|seq|code)$""", RegexOption.IGNORE_CASE)
    private val inText = Regex("""https?://[^\s"'<>\\]+?\.m3u8[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)

    private fun query(url: String): Map<String, String> =
        (address.find(url)?.groupValues?.get(3) ?: "").split('&').filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }

    /**
     * Short-form pages (shorts.site/?id=...) hold no video address at all: it comes with the list their script asks
     * for. This is that request, or null for other pages.
     */
    fun shortsApi(page: String, number: Int = 1): String? {
        val m = address.find(page) ?: return null
        val site = m.groupValues[1]
        if (!site.substringAfter("://").startsWith("shorts.", ignoreCase = true) || m.groupValues[2].trim('/').isNotEmpty()) return null
        val q = query(page)
        val id = q["id"]?.ifEmpty { null } ?: return null
        val ids = q["ids"]?.ifEmpty { null } ?: id
        return "$site/__api/?_Action=short&_Method=collection&page=$number&limit=10&id=$id&ids=$ids&media_sdk=1&ads=1"
    }

    /** The .m3u8 addresses in [text], the answer to [from], for the page at [page] (or in a frame of the page at [top]). */
    fun streams(text: String, page: String, from: String?, top: String = page): Found {
        val root = try {
            JSONTokener(text.trimStart('\uFEFF')).nextValue()
        } catch (_: Exception) {
            return Found(emptyList(), emptyList())
        }
        val ids = (query(top) + query(page)).filterKeys { idName.containsMatchIn(it) }.values.filter { it.isNotEmpty() && it != "0" }.toSet()
        val all = walk(root, page, ids)
        val named = all.own?.takeIf { it.size <= MANY }
        // Asked for by the page's id, but its entries don't say theirs: the one asked for comes first.
        val first = if (named == null && ids.isNotEmpty() && from != null && query(from)["id"] in ids) firstEntry(root, page) else null
        val own = named ?: first?.let { walk(it, page, emptySet()).urls.toList() } ?: emptyList()
        val title = if (own.isEmpty()) null else if (named != null) all.title else titleOf(first)
        return Found(own, if (own.isEmpty()) all.urls.toList() else emptyList(), title, named != null)
    }

    private val titleNames = listOf(
        Regex("""(^|_)(title|subject)$""", RegexOption.IGNORE_CASE),
        Regex("""(^|_)name$""", RegexOption.IGNORE_CASE),
        Regex("""(^|_)(caption|description|desc|text|content)$""", RegexOption.IGNORE_CASE),
    )
    /** Names of other things around a video. */
    private val notTheVideo = Regex("""author|user|nick|channel|owner|music|song|artist|categor|cate|tag|file|site|creator|singer|album|singer|shop|menu|board|group|type|class|cover|image|player""", RegexOption.IGNORE_CASE)

    /** What an entry calls its video: "title", then "items_name" and the like, then a description; its own fields before those inside it. */
    internal fun titleOf(v: Any?, depth: Int = 0): String? {
        if (v !is JSONObject) return null
        val keys = v.keys().asSequence().filterNot { notTheVideo.containsMatchIn(it) }.toList()
        for (names in titleNames) {
            keys.filter { names.containsMatchIn(it) }.sortedBy { it.length }.forEach { k ->
                (v.opt(k) as? String)?.let { Titles.clean(it) }?.let { return it }
            }
        }
        if (depth < 2) keys.forEach { k -> titleOf(v.opt(k), depth + 1)?.let { return it } }
        return null
    }

    /**
     * What [text] calls the video the address [page] is about: the name in the smallest entry with the address's
     * number under the same name ("items_id"), or as its "id". Data about a video doesn't always have its streams.
     */
    fun titleById(text: String, page: String): String? {
        val asked = query(page).filterKeys { idName.containsMatchIn(it) }.filterValues { it.length > 1 && it != "0" }
        if (asked.isEmpty()) return null
        val root = try {
            JSONTokener(text.trimStart('\uFEFF')).nextValue()
        } catch (_: Exception) {
            return null
        }
        for ((name, id) in asked) if (!name.equals("id", true)) entryWith(root, name, id)?.let { titleOf(it) }?.let { return it }
        // "?id=38" and "items_id": 38 are the same.
        for (id in asked.values) for (name in VIDEO_IDS) entryWith(root, name, id)?.takeIf(::isTitled)?.let { titleOf(it) }?.let { return it }
        // An "id" alone can be anything's: there it takes a title, not just any name.
        for (id in asked.values) entryWith(root, "id", id)?.takeIf(::isTitled)?.let { titleOf(it) }?.let { return it }
        return null
    }

    private fun entryWith(v: Any?, name: String, id: String): JSONObject? = when (v) {
        is JSONArray -> (0 until v.length()).firstNotNullOfOrNull { entryWith(v.opt(it), name, id) }
        is JSONObject -> v.takeIf { o -> o.keys().asSequence().any { it.equals(name, true) && o.opt(it)?.toString() == id } && titleOf(o) != null }
            ?: v.keys().asSequence().toList().firstNotNullOfOrNull { entryWith(v.opt(it), name, id) }
        else -> null
    }

    /** It says that its name is a video's: comments and people have an id and a "name" too. */
    internal fun isTitled(o: JSONObject) = o.keys().asSequence().any { titleNames[0].containsMatchIn(it) && !notTheVideo.containsMatchIn(it) || videoName.matches(it) }

    private val videoName = Regex("""(items?|video|short|contents?)_?name""", RegexOption.IGNORE_CASE)

    /** What data calls the number of a video, and nothing else. */
    internal val VIDEO_IDS = listOf("items_id", "item_id", "video_id", "short_id", "itemsId", "itemId", "videoId", "shortId")

    private const val MANY = 4

    /** Every stream address in [v]. */
    internal fun urlsOf(v: Any?, page: String): Set<String> = walk(v, page, emptySet()).urls

    /** [open]: no list has been left yet on the way up from [own], so what surrounds it is still about it. */
    private class Part(val urls: Set<String>, val hasId: Boolean, val own: List<String>?, val title: String? = null, val open: Boolean = false)

    /** [Part.own]: the streams of the smallest entry that has both the id and a stream; [Part.title]: its name. */
    private fun walk(v: Any?, page: String, ids: Set<String>): Part {
        val parts = when (v) {
            is JSONObject -> v.keys().asSequence().map { walk(v.opt(it), page, ids) }.toList()
            is JSONArray -> (0 until v.length()).map { walk(v.opt(it), page, ids) }
            is String -> return Part(urlsIn(v, page), v in ids, null)
            is Number -> return Part(emptySet(), v.toString() in ids, null)
            else -> return Part(emptySet(), false, null)
        }
        val urls = parts.flatMapTo(LinkedHashSet()) { it.urls }
        val hasId = parts.any { it.hasId }
        val inner = parts.firstOrNull { it.own != null }
        val own = inner?.own ?: if (v is JSONObject && hasId && urls.isNotEmpty()) urls.toList() else null
        val open = own != null && v is JSONObject && inner?.open != false
        return Part(urls, hasId, own, inner?.title ?: if (open) titleOf(v) else null, open)
    }

    private fun firstEntry(v: Any?, page: String): Any? = when (v) {
        is JSONArray -> (0 until v.length()).asSequence().map { v.opt(it) }.firstOrNull { walk(it, page, emptySet()).urls.isNotEmpty() }
        is JSONObject -> {
            val children = v.keys().asSequence().map { v.opt(it) }.filter { walk(it, page, emptySet()).urls.isNotEmpty() }.toList()
            children.firstOrNull { it is JSONArray }?.let { firstEntry(it, page) }
                ?: children.firstOrNull { it is JSONObject }?.let { firstEntry(it, page) }
                ?: v
        }
        else -> null
    }

    private fun urlsIn(s: String, page: String): Set<String> {
        if (!s.contains(".m3u8", ignoreCase = true)) return emptySet()
        val t = s.trim()
        val found = if (t.none { it.isWhitespace() || it == '"' || it == '<' } && (t.startsWith("http", true) || t.startsWith("/"))) listOf(Streams.resolve(page, t))
        else inText.findAll(t).map { it.value }.toList()
        return found.filterTo(LinkedHashSet()) { Sniff.kind(it) == 2 }
    }
}
