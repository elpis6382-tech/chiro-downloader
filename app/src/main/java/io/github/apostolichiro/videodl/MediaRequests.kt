package io.github.apostolichiro.videodl

import android.content.Context
import android.webkit.CookieManager
import io.github.apostolichiro.videodl.engine.Direct
import io.github.apostolichiro.videodl.engine.Links
import io.github.apostolichiro.videodl.engine.Sniff
import io.github.apostolichiro.videodl.engine.Streams

/**
 * How the in-app browser asked for the videos its pages played, so a download can ask the same way. Many players
 * sit in a frame from another site, and the video's server wants to see that frame as the Referer, not the page.
 */
object MediaRequests {
    /** Where an address came from, for the record shown when a download fails. */
    enum class Via(val label: String) { PLAYED("브라우저가 재생한 주소"), PAGE("페이지에서 찾은 주소"), API("앱이 사이트 목록에서 받아 온 주소") }

    private class Seen(val referer: String?, val headers: Map<String, String>, val via: Via)

    private val seen = object : LinkedHashMap<String, Seen>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Seen>?) = size > 300
    }

    /** The browser asked for [url] with [headers]. Kept in memory only: they can hold a login token. */
    fun note(url: String, headers: Map<String, String>) {
        val referer = headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value?.ifBlank { null }
        synchronized(seen) { seen[Sniff.clean(url)] = Seen(referer, headers.toMap(), Via.PLAYED) }
    }

    /** [url] was found in (or for) the page or frame at [page], without seeing the browser ask for it. */
    fun noteFoundIn(url: String, page: String, via: Via = Via.PAGE) {
        if (!page.startsWith("http")) return
        val key = Sniff.clean(url)
        synchronized(seen) { if (key !in seen) seen[key] = Seen(page.substringBefore('#'), emptyMap(), via) }
    }

    /** The cookies handed out while looking at a page's streams are still there when one is downloaded a moment later. */
    private var jarOf = Triple("", 0L, Direct.newJar())

    private fun jarFor(page: String?): java.net.CookieManager = synchronized(seen) {
        val (of, at, jar) = jarOf
        if (page != null && page == of && System.currentTimeMillis() - at < 10 * 60_000L) jar
        else Direct.newJar().also { if (page != null) jarOf = Triple(page, System.currentTimeMillis(), it) }
    }

    private val lists = object : LinkedHashMap<String, Direct.Got>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Direct.Got>?) = size > 60
    }

    /** The page's player asked for [url] and got the list [text] from [from]. */
    fun notePlaylist(url: String, from: String, text: String) {
        synchronized(seen) { lists[Sniff.clean(url)] = Direct.Got(text.toByteArray(), from.ifEmpty { url }) }
    }

    /** Whether the page's own player got the list at [url]. */
    fun wasPlayed(url: String): Boolean = synchronized(seen) { Sniff.clean(url) in lists }

    private val tallest = object : LinkedHashMap<String, Int>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > 100
    }

    /** What the list [text] at [url] offers at best. */
    fun noteQualities(url: String, text: String) {
        val top = Streams.best(Streams.parse(text, url).variants)?.height ?: return
        synchronized(seen) { tallest[Sniff.clean(url)] = top }
    }

    /** How tall the best quality in the list at [url] is; null when that isn't known. */
    fun bestOf(url: String): Int? {
        val key = Sniff.clean(url)
        val list = synchronized(seen) {
            tallest[key]?.let { return it }
            lists[key]
        } ?: return null
        return Streams.best(Streams.parse(String(list.data), list.url).variants)?.height
    }

    private val kinds = object : LinkedHashMap<String, BrowserLine.Kind>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BrowserLine.Kind>?) = size > 60
    }

    /** A video on [page] just started, and gets its data like [kind] says. */
    fun notePlaying(page: String, kind: BrowserLine.Kind) {
        synchronized(seen) { kinds[Links.normalize(page)] = kind }
    }

    /** How the video on [page] was played last, also after the page was left. */
    fun kindOn(page: String?): BrowserLine.Kind? = page?.let { synchronized(seen) { kinds[Links.normalize(it)] } }

    /** What the page's player itself added to its request for [url], like a token. */
    fun playerHeaders(url: String): Map<String, String> = synchronized(seen) { seen[Sniff.clean(url)]?.headers }?.filterKeys {
        val n = it.lowercase()
        n == "authorization" || (n.startsWith("x-") && n != "x-requested-with")
    } ?: emptyMap()

    fun refererOf(url: String): String? = synchronized(seen) { seen[Sniff.clean(url)]?.referer }

    /**
     * How to ask for [url]: exactly like the browser did, and when that is refused, with the whole page address and
     * the page's own cookies, and at last without an Origin (a video tag, unlike a script, sends none).
     * [referer]: what the browser sent, remembered with the download for after a restart. Servers that turn the app
     * away are asked through the page's browser, which goes first when [playerList] says that [url] is the list the
     * page's player got. [onlyBrowser]: the app itself has had its turn.
     */
    fun source(
        url: String, page: String?, userAgent: String?, referer: String? = null, app: Context? = null,
        playerList: Boolean = false, onlyBrowser: Boolean = false,
    ): Direct.Source {
        val s = synchronized(seen) { seen[Sniff.clean(url)] }
        val sent = s?.headers ?: emptyMap()
        val ref = s?.referer ?: referer ?: page
        // Pages can ask the browser to tell other sites their whole address; normally those only get the site's name.
        val whole = sent.isNotEmpty() && s?.referer != null && Direct.originOf(s.referer) != Direct.originOf(url) && Direct.pathOf(s.referer).length > 1
        val jar = jarFor(page)
        val like = Direct.Headers("브라우저와 같게", userAgent, ref, ::cookie, sent = sent, sentTo = url, wholeReferer = whole, jar = jar)
        val withPage = Direct.Headers("페이지 주소·쿠키로", userAgent, page ?: ref, { cookieWithPage(it, page) }, sent = sent, sentTo = url, wholeReferer = true, jar = jar)
        val noOrigin = Direct.Headers("Origin 없이", userAgent, ref, ::cookie, sent = sent, sentTo = url, wholeReferer = whole, sendOrigin = false, jar = jar)
        return Direct.Source(
            url, if (onlyBrowser || !url.startsWith("http")) emptyList() else listOf(like, withPage, noOrigin),
            if (playerList) "플레이어가 쓴 목록" else (s?.via ?: Via.PLAYED).label,
            browser = BrowserLine.Line(app, page, url) { Direct.movedTo(it, like) },
            browserFirst = playerList || Direct.hostOf(url) in Store.browserHosts, stream = playerList || Direct.isStream(url),
            seen = { u -> synchronized(seen) { lists[Sniff.clean(u)] } },
        )
    }

    fun cookie(url: String): String? = try {
        CookieManager.getInstance().getCookie(url)
    } catch (_: Exception) {
        null
    }

    /** Also the page's cookies, for another server of the same site. Never for other companies' servers. */
    private fun cookieWithPage(url: String, page: String?): String? {
        val own = cookie(url)
        if (page == null || Links.baseDomain(Direct.hostOf(url)) != Links.baseDomain(Direct.hostOf(page))) return own
        return Direct.mergeCookies(cookie(page), own)
    }
}
