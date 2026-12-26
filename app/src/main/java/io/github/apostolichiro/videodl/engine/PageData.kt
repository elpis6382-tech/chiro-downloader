package io.github.apostolichiro.videodl.engine

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Video addresses in the data (JSON) a page is built from. A list there holds many videos; the page's own is the
 * entry with the id from the page's address.
 */
object PageData {
    /** [own]: the streams of the video the page is about. [others]: when that can't be told, everything found. */
    class Found(val own: List<String>, val others: List<String>)

    private val address = Regex("""^(https?://[^/?#]+)([^?#]*)(?:\?([^#]*))?""", RegexOption.IGNORE_CASE)
    private val idName = Regex("""(^|_)(id|idx|no|seq|code)$""", RegexOption.IGNORE_CASE)
    private val inText = Regex("""https?://[^\s"'<>\\]+?\.m3u8[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)

    private fun query(url: String): Map<String, String> =
        (address.find(url)?.groupValues?.get(3) ?: "").split('&').filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }

    /**
     * Short-form pages (shorts.site/?id=...) hold no video address at all: it comes with the list their script asks
     * for. This is that request, or null for other pages.
     */
    fun shortsApi(page: String): String? {
        val m = address.find(page) ?: return null
        val site = m.groupValues[1]
        if (!site.substringAfter("://").startsWith("shorts.", ignoreCase = true) || m.groupValues[2].trim('/').isNotEmpty()) return null
        val q = query(page)
        val id = q["id"]?.ifEmpty { null } ?: return null
        val ids = q["ids"]?.ifEmpty { null } ?: id
        return "$site/__api/?_Action=short&_Method=collection&page=1&limit=10&id=$id&ids=$ids&media_sdk=1&ads=1"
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
        val own = all.own?.takeIf { it.size <= MANY }
            // Asked for by the page's id, but its entries don't say theirs: the one asked for comes first.
            ?: if (ids.isNotEmpty() && from != null && query(from)["id"] in ids) firstEntry(root, page) else emptyList()
        return Found(own, if (own.isEmpty()) all.urls.toList() else emptyList())
    }

    private const val MANY = 4

    private class Part(val urls: Set<String>, val hasId: Boolean, val own: List<String>?)

    /** [Part.own]: the streams of the smallest entry that has both the id and a stream. */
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
        val own = parts.firstNotNullOfOrNull { it.own } ?: if (v is JSONObject && hasId && urls.isNotEmpty()) urls.toList() else null
        return Part(urls, hasId, own)
    }

    private fun firstEntry(v: Any?, page: String): List<String> = when (v) {
        is JSONArray -> (0 until v.length()).asSequence().map { walk(v.opt(it), page, emptySet()).urls }.firstOrNull { it.isNotEmpty() }?.toList() ?: emptyList()
        is JSONObject -> {
            val children = v.keys().asSequence().map { v.opt(it) }.filter { walk(it, page, emptySet()).urls.isNotEmpty() }.toList()
            children.firstOrNull { it is JSONArray }?.let { firstEntry(it, page) }
                ?: children.firstOrNull { it is JSONObject }?.let { firstEntry(it, page) }
                ?: walk(v, page, emptySet()).urls.toList()
        }
        else -> emptyList()
    }

    private fun urlsIn(s: String, page: String): Set<String> {
        if (!s.contains(".m3u8", ignoreCase = true)) return emptySet()
        val t = s.trim()
        val found = if (t.none { it.isWhitespace() || it == '"' || it == '<' } && (t.startsWith("http", true) || t.startsWith("/"))) listOf(Streams.resolve(page, t))
        else inText.findAll(t).map { it.value }.toList()
        return found.filterTo(LinkedHashSet()) { Sniff.kind(it) == 2 }
    }
}
