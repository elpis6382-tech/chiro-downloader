package io.github.apostolichiro.videodl

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import io.github.apostolichiro.videodl.engine.AdBlock
import io.github.apostolichiro.videodl.engine.Direct
import io.github.apostolichiro.videodl.engine.Feed
import io.github.apostolichiro.videodl.engine.Instagram
import io.github.apostolichiro.videodl.engine.Links
import io.github.apostolichiro.videodl.engine.PageData
import io.github.apostolichiro.videodl.engine.PageStreams
import io.github.apostolichiro.videodl.engine.Sniff
import io.github.apostolichiro.videodl.engine.Streams
import io.github.apostolichiro.videodl.engine.Titles
import io.github.apostolichiro.videodl.engine.Web
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream

/** Full-screen video from a web page (the player's own full-screen button). */
interface FullscreenHost {
    fun showCustomView(view: View, callback: WebChromeClient.CustomViewCallback)
    fun hideCustomView()
}

/** One browser tab. Its WebView is only made once the tab shows a web page. */
class WebTab internal constructor(val id: Long, private val owner: Tabs, startUrl: String?) {
    /** "" while the tab shows the app's home page. */
    val url = MutableStateFlow(startUrl ?: "")
    val title = MutableStateFlow("")
    /** The video's name, as well as it is known ([title] is often only that of a page that checks the browser first). */
    val name = MutableStateFlow<String?>(null)
    private var pageNames: Titles.Page? = null
    /** Its name in the data the site sent for this very video. */
    private var apiName: String? = null
    /** The og:title of each page: sites that change pages without reloading often leave the first one's in place. */
    private var lastOg: Pair<String, String>? = null

    /**
     * The video on screen in a feed of short ones. [page]: the address of this very video ([url] can still be that
     * of the first). [video]: its identity, null when it can't be told which one it is. [cur]: its source in the page.
     */
    data class Short(val page: String, val video: String?, val item: Feed.Item?, val cur: String) {
        /** What [BrowserLine] knows it by. */
        val place get() = video ?: "cur:$cur"
    }

    val short = MutableStateFlow<Short?>(null)
    /** The videos of the feed, as far as the site's data has been seen. */
    private val items = LinkedHashMap<String, Feed.Item>()
    /** The first video that played at the address (its key, the video's source): the one the address is about. */
    private var firstAt: Pair<String, String>? = null
    private var shortCheck: Job? = null
    private var waits = 0
    val progress = MutableStateFlow(100)
    val canGoBack = MutableStateFlow(false)
    val canGoForward = MutableStateFlow(false)
    /** Video streams/files the page loaded, best first. */
    val found = MutableStateFlow<List<String>>(emptyList())
    /** Looked up ahead of time on pages known to hold one video, so the download sheet opens ready. */
    val info = MutableStateFlow<InfoState?>(null)
    val snapshot = MutableStateFlow<Bitmap?>(null)
    /** The page's own picture (og:image), for the download sheet. */
    val pageImage = MutableStateFlow<String?>(null)
    /** On an Instagram post: the post (its photos and videos), read ahead so the button lights up for photos too. */
    val post = MutableStateFlow<Instagram.Post?>(null)

    private var pending: String? = startUrl?.takeIf { it.isNotBlank() }
    internal var view: WebView? = null
        private set
    /** The tab whose page opened this one (a link or popup that opens a new window). */
    internal var opener: WebTab? = null
    private var lookup: Job? = null
    private var postLookup: Job? = null
    private var streamScan: Job? = null
    /** What [found] is made of: what the page was seen loading (newest first), and streams only written in it. */
    private var played: List<String> = emptyList()
    private var written: List<String> = emptyList()
    /** The streams of the very video the page is about (its id is in the page's address). */
    private var own: List<String> = emptyList()
    /** How long the video is that started last. */
    private var seconds: Double? = null
    /** What else is known about [found], to pick the right one. */
    val hints = MutableStateFlow(Streams.Hints())
    /** Goes up with every page, to tell answers that come too late. */
    @Volatile private var pageNo = 0
    private var shortsApi: Job? = null
    /** The streams of the page before, on sites that change pages without reloading: they aren't this page's. */
    private var previous: Set<String> = emptySet()
    private val streamLock = Any()
    private var lookedUp: String? = null

    val isHome get() = url.value.isEmpty()

    /** The tab's WebView, made (and the remembered page loaded) on first use. */
    fun webView(): WebView {
        view?.let { return it }
        val v = owner.makeWebView(this)
        view = v
        pending?.let { pending = null; v.loadUrl(it) }
        return v
    }

    fun load(target: String) {
        url.value = target
        found.value = emptyList()
        webView().loadUrl(target)
        onUrl(target)
    }

    /** Back inside the tab; from the first page back to the home page. False when there is nowhere to go. */
    fun back(): Boolean {
        val v = view
        if (v != null && v.canGoBack()) {
            v.goBack()
            return true
        }
        // A tab a page opened: back closes it and goes back to the tab it came from, like Chrome.
        if (opener?.let { owner.isOpen(it) } == true) {
            owner.close(this)
            return true
        }
        if (!isHome) {
            showHome()
            return true
        }
        return false
    }

    fun forward() {
        view?.takeIf { it.canGoForward() }?.goForward()
    }

    fun reload() {
        view?.reload()
    }

    fun stop() {
        view?.stopLoading()
    }

    /** Back to the app's home page in this tab (the WebView is let go). */
    fun showHome() {
        onNewPage()
        lookup?.cancel()
        view?.let { owner.release(it) }
        view = null
        pending = null
        url.value = ""
        short.value = null
        items.clear()
        firstAt = null
        title.value = ""
        owner.barHidden.value = false
        progress.value = 100
        info.value = null
        postLookup?.cancel()
        post.value = null
        lookedUp = null
        canGoBack.value = false
        canGoForward.value = false
    }

    /** A new page is loading: what the one before it had is gone. */
    internal fun onNewPage() {
        streamScan?.cancel()
        synchronized(streamLock) {
            previous = emptySet()
            forgetStreams()
        }
    }

    private fun forgetStreams() {
        pageNo++
        pageNames = null
        apiName = null
        name.value = null
        shortsApi?.cancel()
        shortsApi = null
        played = emptyList()
        written = emptyList()
        own = emptyList()
        seconds = null
        show()
    }

    /** What the page says about itself now ([r]: og, head, doc, site). */
    private fun onNames(r: org.json.JSONObject) {
        // Only the first video of a feed can be what its page calls itself.
        val s = short.value
        if (s != null && s.video != Feed.idIn(url.value)?.let { Feed.identity(url.value, it) }) return
        fun s(k: String) = r.optString(k).ifBlank { null }
        val key = Links.normalize(url.value)
        val og = s("og")
        val old = og != null && lastOg?.let { it.second == og && it.first != key } == true
        if (og != null && !old) lastOg = key to og
        pageNames = Titles.Page(if (old) null else og, s("head"), s("doc") ?: title.value, s("site"))
        named()
    }

    private fun named() {
        if (isHome || Web.isVideoSite(url.value)) return
        val host = Direct.hostOf(url.value)
        val s = short.value
        // A feed's own names (og:title too) are often those of the first video, or of the feed.
        val n = (if (Feed.isFeed(url.value)) Titles.clean(apiName, host) else null)
            ?: Titles.pick(pageNames ?: Titles.Page(doc = title.value), apiName, host) ?: return
        if (n == name.value) return
        name.value = n
        if (s == null || s.video != null) Downloads.nameLater(owner.activity, s?.page ?: url.value, n, s?.video)
    }

    /** Looks (a little later) which video of the feed is on screen. */
    private fun checkShort(delayMs: Long) {
        if (!Feed.isFeed(url.value)) {
            short.value = null
            return
        }
        if (delayMs > 0) shortCheck?.cancel()
        val check = owner.scope.launch {
            delay(delayMs)
            whichShort()
        }
        if (delayMs > 0) shortCheck = check
    }

    /** The same right now, for someone who is about to download it (waits a moment at most). */
    suspend fun settleShort() {
        if (Feed.isFeed(url.value)) withTimeoutOrNull(700) { whichShort() }
    }

    private suspend fun whichShort() {
        val v = view ?: return
        val here = url.value
        if (!Feed.isFeed(here)) return
        val known = items.values.toList().takeLast(150)
        val r = withContext(Dispatchers.IO) { BrowserLine.which(v, known) } ?: return
        if (url.value != here || view !== v) return
        val cur = r.optString("cur")
        if (cur.isEmpty()) return
        val key = Links.normalize(here)
        if (firstAt?.first != key) {
            // Some sites change the address first and the video a moment later: this is still the one before.
            if (firstAt?.second == cur && waits < 3) {
                waits++
                checkShort(500)
                return
            }
            waits = 0
            firstAt = key to cur
        }
        val named = Feed.idIn(here)
        // The page says which one it is; else the address does, for the first that played there.
        val id = r.optString("item").ifEmpty { null } ?: named?.takeIf { firstAt == key to cur }
        val item = id?.let { items[it] }
        val now = Short(id?.let { Feed.pageOf(here, it) } ?: here, id?.let { Feed.identity(here, it) }, item, cur)
        BrowserLine.seenAt(now.place, v, cur)
        val before = short.value
        if (now == before) return
        short.value = now
        val same = before != null && before.video == now.video && (now.video != null || before.cur == cur)
        val urls = item?.let { usable(it.urls).map(Sniff::clean) }.orEmpty()
        urls.forEach { MediaRequests.noteFoundIn(it, here) }
        synchronized(streamLock) {
            if (urls.isNotEmpty()) own = urls else if (!same && id != named) own = emptyList()
            r.optDouble("secs", 0.0).takeIf { it > 0 }?.let { seconds = it }
            show()
        }
        if (!same || item?.title != null) {
            if (item?.title != null) apiName = item.title else if (id != named || !same && before != null) apiName = null
            // Another video than the one the page was opened with: nothing of the page's names is about it.
            if (id != named) pageNames = Titles.Page(head = r.optString("head").ifBlank { null })
            if (!same && before != null) name.value = null
            item?.cover?.let { c -> pageImage.value = runCatching { java.net.URL(java.net.URL(here), c).toString() }.getOrNull() }
            named()
        }
    }

    /** Called with [streamLock]. */
    private fun show() {
        val here = Direct.hostOf(url.value)
        val spare = if (own.isEmpty() && written.size <= Sniff.MAX_WRITTEN) written.filter { it !in played && Direct.hostOf(it) == here } else emptyList()
        hints.value = Streams.Hints(own.toSet(), seconds, spare)
        found.value = Sniff.merge(played, written, own)
    }

    /** The page asked for [u] with [headers] (called from the WebView's own threads). */
    internal fun onRequest(u: String, headers: Map<String, String>) {
        if (Sniff.kind(u) == null) return
        MediaRequests.note(u, headers)
        onPlayed(u)
    }

    private fun onPlayed(u: String) = synchronized(streamLock) {
        played = Sniff.add(played, u)
        show()
    }

    /**
     * Looks for HLS streams in the page itself: what it already loaded (a request can slip by while the page is
     * still starting) and addresses written in it before anything plays. Players are often set up a moment
     * after the page is done, so it looks a few more times until there is a stream.
     */
    internal fun findStreams(firstDelayMs: Long = 0) {
        streamScan?.cancel()
        if (isHome || Web.isVideoSite(url.value)) return
        askShortsApi()
        streamScan = owner.scope.launch {
            for (wait in longArrayOf(firstDelayMs, 2_000, 3_000, 5_000, 10_000, 20_000)) {
                delay(wait)
                if (Sniff.hasStream(found.value)) return@launch
                val v = view ?: return@launch
                v.evaluateJavascript(PageStreams.SCAN) { r ->
                    if (view === v && r != null && r != "null") try { onPageStreams(org.json.JSONObject(r), scan = true) } catch (_: Exception) {}
                }
            }
        }
    }

    /**
     * Streams [PageStreams] found: in the page as it is now ([scan]), or in something it just fetched or played,
     * which on sites that build their pages from data is the only place the address ever shows up.
     */
    internal fun onPageStreams(o: org.json.JSONObject, scan: Boolean) {
        try {
            val page = o.getString("page")
            if (o.has("moved")) {
                // The address changed without a new page, in a way the browser didn't tell the app about.
                val now = view?.url ?: return
                if (o.optInt("main") == 1 && !isHome && Links.normalize(now) != Links.normalize(url.value) && Direct.originOf(now) == Direct.originOf(url.value)) {
                    onUrl(now)
                    readMeta(800)
                    findStreams(800)
                }
                return
            }
            if (o.optString("cur").isNotEmpty()) checkShort(250)
            if (o.has("data")) {
                val text = o.getString("data")
                val from = o.optString("from")
                owner.scope.launch { takeData(text, page, from, MediaRequests.Via.PAGE) }
                return
            }
            // The answer of a page that was left in the meantime.
            if (scan && Links.normalize(page) != Links.normalize(url.value)) return
            fun list(name: String): List<String> {
                val a = o.getJSONArray(name)
                return usable((0 until a.length()).map { a.getString(it) }).filterNot { scan && Sniff.clean(it) in previous }
            }
            val loaded = list("loaded")
            val inPage = if (Web.isVideoSite(url.value)) emptyList() else list("written")
            (loaded + inPage).forEach { MediaRequests.noteFoundIn(it, page) }
            synchronized(streamLock) {
                loaded.forEach { played = Sniff.add(played, it) }
                written = (written + inPage.map(Sniff::clean)).distinct().take(24)
                o.optDouble("seconds", 0.0).takeIf { it > 0 }?.let { seconds = it }
                show()
            }
        } catch (_: Exception) {
        }
    }

    private fun usable(urls: List<String>) =
        urls.filter { Sniff.kind(it) == 2 && !AdBlock.blocks(android.net.Uri.parse(it).host ?: "") }

    /** Streams in the data [text] that [from] answered to the page or frame at [page]. False when it has none for this page. */
    private suspend fun takeData(text: String, page: String, from: String, via: MediaRequests.Via): Boolean {
        val no = pageNo
        val here = url.value
        if (isHome || Web.isVideoSite(here)) return false
        val feed = Feed.isFeed(here)
        val (data, list) = withContext(Dispatchers.Default) { PageData.streams(text, page, from, here) to if (feed) Feed.items(text, page) else emptyList() }
        if (list.isNotEmpty()) {
            list.forEach { items[it.id] = it }
            while (items.size > 300) items.remove(items.keys.first())
            if (short.value?.item == null) checkShort(0)
        }
        // Someone swiped on: what the address is about isn't what is on screen.
        val left = feed && short.value?.let { it.video != Feed.idIn(here)?.let { id -> Feed.identity(here, id) } } == true
        if (no == pageNo && data.title != null && !left) {
            apiName = data.title
            named()
        }
        val mine = usable(data.own).map(Sniff::clean).let { if (left) emptyList() else it }
        val others = usable(data.others).map(Sniff::clean)
        if (no != pageNo || (mine.isEmpty() && others.isEmpty())) return false
        (mine + others).forEach { MediaRequests.noteFoundIn(it, page, via) }
        synchronized(streamLock) {
            if (mine.isNotEmpty()) own = mine
            written = (written + others).distinct().take(24)
            show()
        }
        return mine.isNotEmpty()
    }

    /**
     * On short-form pages the video's address only comes with a list their script asks for: the app asks for it
     * too, as the page, so the button is there without waiting for the video. When the site doesn't answer the
     * app, the page itself is made to ask once more, and [PageStreams.HOOK] reads along.
     */
    private fun askShortsApi() {
        val page = url.value
        val api = PageData.shortsApi(page) ?: return
        if (short.value?.let { it.video != null && it.item != null && it.item.id != Feed.idIn(page) } == true) return
        if (shortsApi != null) return
        shortsApi = owner.scope.launch {
            for (wait in longArrayOf(0, 1_500, 4_000)) {
                delay(wait)
                if (synchronized(streamLock) { own.isNotEmpty() }) return@launch
                val ua = view?.settings?.userAgentString
                val text = withContext(Dispatchers.IO) { Direct.data(MediaRequests.source(api, page, ua)) }
                if (text != null && takeData(text, page, api, MediaRequests.Via.API)) return@launch
                view?.evaluateJavascript("fetch(" + org.json.JSONObject.quote(api) + ",{credentials:'include'}).catch(function(){})", null)
            }
        }
    }

    internal fun onUrl(u: String) {
        if (u.isBlank() || u == "about:blank") return
        url.value = u
        view?.let {
            canGoBack.value = it.canGoBack()
            canGoForward.value = it.canGoForward()
        }
        val key = Links.normalize(u)
        if (key == lookedUp) return
        // Another page (also when a site changes pages without reloading): the videos seen so far were the old page's.
        if (lookedUp != null) synchronized(streamLock) {
            previous = previous + played + written
            forgetStreams()
        }
        lookedUp = key
        short.value = null
        checkShort(400)
        if (owner.current.value === this) owner.barHidden.value = false
        lookup?.cancel()
        info.value = null
        postLookup?.cancel()
        post.value = null
        if (Instagram.mayHavePhotos(u)) {
            postLookup = owner.scope.launch {
                delay(300)
                post.value = InstaPosts.get(u, view?.settings?.userAgentString)
            }
        }
        if (!Web.isVideoPage(u)) return
        lookup = owner.scope.launch {
            delay(600)
            info.value = InfoState.Loading
            info.value = Infos.fetch(owner.activity, u, referer = u, userAgent = view?.settings?.userAgentString)
        }
    }

    /** Reads the page's og:image and what it calls itself (pages that change without reloading get a moment to update it first). */
    internal fun readMeta(delayMs: Long = 0) {
        val v = view ?: return
        v.postDelayed({
            if (view !== v) return@postDelayed
            v.evaluateJavascript(META_JS) { r ->
                val o = try {
                    if (view !== v || r == null || r == "null") null else org.json.JSONObject(r)
                } catch (_: Exception) {
                    null
                }
                val swiped = short.value?.let { it.item != null && it.item.id != Feed.idIn(url.value) } == true
                if (!swiped) pageImage.value = o?.optString("image")?.takeIf { it.startsWith("http") }
                o?.let(::onNames)
            }
        }, delayMs)
    }

    /** Starts the lookup now (the person pressed the download button on a page that wasn't looked up yet). */
    fun lookUpNow() {
        val u = url.value
        // The browser has its video already: yt-dlp has nothing to add, and would only keep the phone busy.
        if (!Web.isVideoPage(u) && Sniff.hasStream(found.value)) return
        if (u.isBlank() || info.value is InfoState.Loading || info.value is InfoState.Ready) return
        lookedUp = Links.normalize(u)
        lookup?.cancel()
        info.value = InfoState.Loading
        lookup = owner.scope.launch {
            info.value = Infos.fetch(owner.activity, u, referer = u, userAgent = view?.settings?.userAgentString)
        }
    }

    internal fun destroy() {
        streamScan?.cancel()
        shortsApi?.cancel()
        lookup?.cancel()
        postLookup?.cancel()
        view?.let { owner.release(it) }
        view = null
    }
}

/** {image, og, head, doc, site}: the page's picture, and what it calls itself. */
private const val META_JS = "(function(){" + PageStreams.NAMES + """
  var u = meta('og:image') || meta('twitter:image'), o = names();
  try { o.image = u ? new URL(u, location.href).href : ''; } catch (e) { o.image = ''; }
  return o;
})()"""

/** The app's browser: any number of tabs, one in front. */
@SuppressLint("SetJavaScriptEnabled")
class Tabs(
    internal val activity: Activity,
    internal val scope: CoroutineScope,
    private val fullscreen: FullscreenHost,
    private val onSiteDownload: (url: String, userAgent: String, disposition: String?, mime: String?, page: String?) -> Unit,
) {
    private var nextId = 1L
    val list = MutableStateFlow<List<WebTab>>(emptyList())
    val current: MutableStateFlow<WebTab>
    /**
     * The bar below steps aside while a page is scrolled down (the page gets the whole height, which sites
     * like Instagram size their videos to) and comes back as soon as it is scrolled up, like Chrome's bars.
     */
    val barHidden = MutableStateFlow(false)

    init {
        val saved = Store.savedTabs.take(20)
        val tabs = if (saved.isEmpty()) listOf(WebTab(nextId++, this, null)) else saved.map { WebTab(nextId++, this, it.ifBlank { null }) }
        list.value = tabs
        current = MutableStateFlow(tabs[Store.savedTabIndex.coerceIn(0, tabs.size - 1)])
    }

    fun newTab(url: String? = null, select: Boolean = true): WebTab {
        val t = WebTab(nextId++, this, null)
        list.update { it + t }
        if (select) select(t)
        if (url != null) t.load(url)
        return t
    }

    fun select(t: WebTab) {
        val old = current.value
        if (old !== t) {
            capture(old)
            old.view?.let { pause(it) }
        }
        current.value = t
        barHidden.value = false
        t.view?.onResume()
    }

    fun close(t: WebTab) {
        val tabs = list.value
        val i = tabs.indexOf(t)
        if (i < 0) return
        t.destroy()
        val left = tabs - t
        left.forEach { if (it.opener === t) it.opener = null }
        if (left.isEmpty()) {
            val fresh = WebTab(nextId++, this, null)
            list.value = listOf(fresh)
            current.value = fresh
        } else {
            list.value = left
            // Closing a tab a page opened goes back to that page's tab.
            if (current.value === t) select(t.opener?.takeIf { it in left } ?: left[(i - 1).coerceAtLeast(0)])
        }
    }

    fun isOpen(t: WebTab) = t in list.value

    fun closeAll() {
        list.value.forEach { it.destroy() }
        val fresh = WebTab(nextId++, this, null)
        list.value = listOf(fresh)
        current.value = fresh
    }

    /** What was typed in the address bar: a web address, or a search. */
    fun open(input: String, tab: WebTab = current.value) {
        val target = Web.target(input, Store.searchEngine) ?: return
        tab.load(target)
    }

    fun save() {
        Store.savedTabs = list.value.map { it.url.value.takeUnless { u -> u == "about:blank" } ?: "" }
        Store.savedTabIndex = list.value.indexOf(current.value).coerceAtLeast(0)
    }

    /** Takes a small picture of the tab for the tab list. */
    fun capture(t: WebTab) {
        val v = t.view ?: return
        if (!v.isAttachedToWindow || v.width == 0 || v.height == 0) return
        val loc = IntArray(2)
        v.getLocationInWindow(loc)
        val bmp = Bitmap.createBitmap((v.width / 3).coerceAtLeast(1), (v.height / 3).coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(
                activity.window, Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height), bmp,
                { r -> if (r == PixelCopy.SUCCESS) t.snapshot.value = bmp },
                Handler(Looper.getMainLooper()),
            )
        } catch (_: Exception) {
        }
    }

    fun pauseAll() {
        list.value.forEach { t -> t.view?.let { pause(it) } }
    }

    fun resumeCurrent() {
        current.value.view?.onResume()
    }

    fun destroy() {
        list.value.forEach { it.destroy() }
    }

    private fun pause(v: WebView) {
        v.evaluateJavascript("document.querySelectorAll('video,audio').forEach(function(m){try{m.pause()}catch(e){}})", null)
        v.onPause()
    }

    internal fun release(v: WebView) {
        BrowserLine.drop(v)
        (v.parent as? ViewGroup)?.removeView(v)
        v.stopLoading()
        v.destroy()
    }

    private fun tabOf(v: WebView): WebTab? = list.value.firstOrNull { it.view === v }

    internal fun makeWebView(tab: WebTab): WebView = WebView(activity).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        // Links that open a new window go to a new tab; windows a page opens by itself (pop-up ads) don't open at all.
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = false
        // Some sites refuse logins inside apps; looking like the regular mobile browser avoids that.
        settings.userAgentString = settings.userAgentString.replace("; wv", "")
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        // Listens along with what pages fetch and play, from before their own scripts run (also inside frames).
        BrowserLine.attach(this) { tab.onPageStreams(it, scan = false) }

        // Which way the finger drags (pages often scroll inside their own boxes, so the WebView's own scroll
        // position can't tell): up hides the bar below, down brings it back. The touch still goes to the page.
        val step = 28 * resources.displayMetrics.density
        var lastY = 0f
        var startX = 0f
        var startY = 0f
        @SuppressLint("ClickableViewAccessibility")
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    startX = e.x; startY = e.y; lastY = e.y
                }
                android.view.MotionEvent.ACTION_MOVE -> if (e.pointerCount == 1) {
                    val dy = e.y - lastY
                    val sideways = kotlin.math.abs(e.x - startX) > kotlin.math.abs(e.y - startY)
                    if (!sideways && kotlin.math.abs(dy) > step) {
                        barHidden.value = dy < 0
                        lastY = e.y
                    } else if (sideways) {
                        lastY = e.y
                    }
                }
            }
            false
        }

        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                val scheme = u.scheme?.lowercase()
                if (scheme == "http" || scheme == "https" || scheme == "about" || scheme == "data" || scheme == "blob" || scheme == "javascript") return false
                // Ads like to jump to the store or another app on their own; only a tap may do that.
                if (!request.hasGesture()) return true
                try {
                    val i = if (scheme == "intent") Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, u)
                    i.addCategory(Intent.CATEGORY_BROWSABLE)
                    i.component = null
                    i.selector = null
                    activity.startActivity(i)
                } catch (_: ActivityNotFoundException) {
                } catch (_: Exception) {
                }
                return true
            }

            override fun onPageStarted(view: WebView, pageUrl: String, favicon: Bitmap?) {
                tab.pageImage.value = null
                tab.onUrl(pageUrl)
                tab.onNewPage()
            }

            override fun onPageFinished(view: WebView, pageUrl: String) {
                tab.onUrl(view.url ?: pageUrl)
                view.title?.takeIf { it.isNotBlank() }?.let { tab.title.value = it }
                tab.readMeta()
                tab.findStreams()
                CookieManager.getInstance().flush()
            }

            override fun doUpdateVisitedHistory(view: WebView, pageUrl: String, isReload: Boolean) {
                // Single-page sites (YouTube, Instagram...) change the address without loading a new page.
                tab.onUrl(pageUrl)
                tab.readMeta(1500)
                tab.findStreams(1500)
            }

            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                // Without this the whole app would close with the page.
                tabOf(view)?.showHome()
                Store.notice.value = "페이지가 멈춰서 닫았어요. 다시 열어 주세요."
                return true
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url
                val host = u.host
                if (host != null && !request.isForMainFrame && Store.adBlock && AdBlock.blocks(host)) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                tab.onRequest(u.toString(), request.requestHeaders ?: emptyMap())
                return null
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                tab.progress.value = newProgress
            }

            override fun onReceivedTitle(view: WebView, t: String?) {
                if (!t.isNullOrBlank()) {
                    tab.title.value = t
                    // The real page is there now, after one that checked the browser: it has more to say.
                    tab.readMeta(300)
                }
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                if (!isUserGesture && Store.adBlock) return false
                val from = tabOf(view)
                val t = newTab(null, select = true)
                t.opener = from
                t.url.value = "about:blank"
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                transport.webView = t.webView()
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView) {
                tabOf(window)?.let { close(it) }
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                fullscreen.showCustomView(view, callback)
            }

            override fun onHideCustomView() {
                fullscreen.hideCustomView()
            }
        }
        setDownloadListener { dlUrl, ua, disposition, mime, _ ->
            onSiteDownload(dlUrl, ua ?: settings.userAgentString, disposition, mime, url)
        }
    }
}
