package io.github.apostolichiro.videodl

import android.webkit.CookieManager
import io.github.apostolichiro.videodl.engine.Direct
import io.github.apostolichiro.videodl.engine.Sniff

/**
 * How the in-app browser asked for the videos its pages played, so a download can ask the same way. Many players
 * sit in a frame from another site, and the video's server wants to see that frame as the Referer, not the page.
 */
object MediaRequests {
    private class Seen(val referer: String?, val userAgent: String?, val extra: Map<String, String>)

    private val seen = object : LinkedHashMap<String, Seen>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Seen>?) = size > 300
    }

    /** The browser asked for [url] with [headers]. */
    fun note(url: String, headers: Map<String, String>) {
        fun of(name: String) = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.ifBlank { null }
        // What the page's own player adds, like a token. Kept in memory only.
        val extra = headers.filterKeys { k ->
            val n = k.lowercase()
            n == "authorization" || (n.startsWith("x-") && n != "x-requested-with")
        }
        synchronized(seen) { seen[Sniff.clean(url)] = Seen(of("Referer"), of("User-Agent"), extra) }
    }

    /** [url] was found in a page or frame at [page], without seeing the request itself. */
    fun noteFoundIn(url: String, page: String) {
        if (!page.startsWith("http")) return
        val key = Sniff.clean(url)
        synchronized(seen) { if (key !in seen) seen[key] = Seen(page.substringBefore('#'), null, emptyMap()) }
    }

    fun refererOf(url: String): String? = synchronized(seen) { seen[Sniff.clean(url)]?.referer }

    /**
     * How to ask for [url]: first exactly like the browser did, then (when that is refused) as a request from the
     * page itself. [referer]: what the browser sent, remembered with the download for after a restart.
     */
    fun source(url: String, page: String?, userAgent: String?, referer: String? = null): Direct.Source {
        val s = synchronized(seen) { seen[Sniff.clean(url)] }
        fun headers(ref: String?) = Direct.Headers(
            userAgent = s?.userAgent ?: userAgent, referer = ref, origin = ref?.let(::originOf), cookie = ::cookie,
            extra = s?.extra ?: emptyMap(), extraHost = hostOf(url),
        )
        return Direct.Source(url, listOf(s?.referer ?: referer ?: page, page).distinct().map(::headers))
    }

    private val origin = Regex("""^https?://[^/?#]+""", RegexOption.IGNORE_CASE)

    fun originOf(url: String): String? = origin.find(url)?.value

    private fun hostOf(url: String): String? = originOf(url)?.substringAfter("://")?.substringBefore(':')

    fun cookie(url: String): String? = try {
        CookieManager.getInstance().getCookie(url)
    } catch (_: Exception) {
        null
    }
}
