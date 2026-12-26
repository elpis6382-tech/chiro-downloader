package io.github.apostolichiro.videodl

import android.content.Context
import android.webkit.CookieManager
import io.github.apostolichiro.videodl.engine.Direct
import io.github.apostolichiro.videodl.engine.Links
import io.github.apostolichiro.videodl.engine.Sniff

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
        synchronized(seen) {
            lists[Sniff.clean(url)] = Direct.Got(text.toByteArray(), from.ifEmpty { url })
            playedBy[Sniff.clean(url)] = false
        }
    }

    private val playedBy = object : LinkedHashMap<String, Boolean>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 200
    }

    /** The browser plays the stream [url] all by itself ([itself]), or a player in the page asked for it. */
    fun notePlayer(url: String, itself: Boolean) {
        synchronized(seen) { playedBy[Sniff.clean(url)] = itself }
    }

    /** Null when it hasn't been seen playing. The browser asks for any media with a Range, a player's script asks for a list without one. */
    private fun playsItself(url: String): Boolean? = synchronized(seen) {
        val u = Sniff.clean(url)
        playedBy[u] ?: if (u in lists) false else seen[u]?.headers?.takeIf { it.isNotEmpty() }?.keys?.any { it.equals("Range", true) }?.takeIf { it }
    }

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
     * away are asked through the page's browser; with [app] the page may be opened again for that, and [withPlayer]
     * also to take what its player receives.
     */
    fun source(url: String, page: String?, userAgent: String?, referer: String? = null, app: Context? = null, withPlayer: Boolean = false): Direct.Source {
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
            url, listOf(like, withPage, noOrigin), (s?.via ?: Via.PLAYED).label,
            browser = BrowserLine.Line(app, page, url) { Direct.movedTo(it, like) }, browserFirst = Direct.hostOf(url) in Store.browserHosts,
            player = app?.takeIf { withPlayer }?.let { BrowserLine.Player(it, page) }, itself = playsItself(url),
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
