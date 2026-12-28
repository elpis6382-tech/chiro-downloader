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
import io.github.apostolichiro.videodl.engine.ShortTracker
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
    /** The og:title and the title of each page: sites that change pages without reloading often leave the first one's in place. */
    private var lastOg: Pair<String, String>? = null
    private var lastDoc: Pair<String, String>? = null
    /** The page that was really loaded; others were reached without loading. */
    private var loadedKey = ""
    /** What the site's data calls the video with the address's number. */
    private var sureName: String? = null
    /** What the server says about the page's address, asked for when the page was reached without loading. */
    private var serverNames: Titles.Page? = null
    private var askedServer = ""
    /** Which page the server gave a name first: one it gives to every page is the site's. */
    private val serverSaid = LinkedHashMap<String, String>()

    /** Which video of a feed of short ones is on screen: everything about them (address, name, streams) goes by this. */
    private val tracker = ShortTracker()
    val short = MutableStateFlow<ShortTracker.Short?>(null)
    /** The heading next to that video. */
    private var shortHead: String? = null
    private var shortCheck: Job? = null
    /** The address and the video that were asked about last, and how often. */
    private var asking = ""
    private var waits = 0

    /** What is known of one video of a feed. A download sheet opened for it follows this, whatever the tab shows by then. */
    class Known {
        val name = MutableStateFlow<String?>(null)
        val found = MutableStateFlow<List<String>>(emptyList())
        val hints = MutableStateFlow(Streams.Hints())
        var image: String? = null
    }

    private val knowns = object : LinkedHashMap<String, Known>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Known>?) = size > 300
    }

    fun known(video: String): Known = synchronized(knowns) { knowns.getOrPut(video) { Known() } }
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
    /** Goes up with every page that is loaded, but not when a feed goes on to its next video. */
    private var loadNo = 0
    private var shortsApi: Job? = null
    /** What the site was asked about its videos already. */
    private val askedApis = mutableMapOf<String, Long>()
    /** Lists that may be those of the video on screen, or of another that is just as long. */
    private var maybe: List<String> = emptyList()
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
        startFeed("")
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
        loadedKey = Links.normalize(url.value)
        startFeed(url.value)
    }

    private fun startFeed(page: String) {
        loadNo++
        shortCheck?.cancel()
        askedApis.clear()
        // Names stay right, addresses are often good for one visit only.
        synchronized(knowns) {
            knowns.keys.removeAll { Feed.isUnnumbered(it) }
            knowns.values.forEach {
                it.found.value = emptyList()
                it.hints.value = Streams.Hints()
            }
        }
        short.value = null
        tracker.loaded(page)
        onShort()
        if (short.value != null) checkShort(600)
    }

    private fun forgetStreams() {
        pageNo++
        pageNames = null
        apiName = null
        sureName = null
        serverNames = null
        name.value = null
        shortsApi?.cancel()
        shortsApi = null
        played = emptyList()
        written = emptyList()
        maybe = emptyList()
        own = emptyList()
        seconds = null
        hints.value = Streams.Hints()
        found.value = emptyList()
    }

    /** What the page says about itself now ([r]: og, head, doc, site). */
    private fun onNames(r: org.json.JSONObject) {
        val s = short.value
        // Only the video of a feed that its address is about can be what the page calls itself.
        if (s != null && (s.id == null || s.id != Feed.idIn(url.value))) return
        fun s(k: String) = r.optString(k).ifBlank { null }
        val key = s?.video ?: Links.normalize(url.value)
        val og = s("og")
        val old = og != null && lastOg?.let { it.second == og && it.first != key } == true
        if (og != null && !old) lastOg = key to og
        val doc = s("doc") ?: title.value
        val loaded = s == null && key == loadedKey
        val oldDoc = !loaded && lastDoc?.let { it.second == doc && it.first != key } == true
        if (!oldDoc) lastDoc = key to doc
        pageNames = Titles.Page(if (old) null else og, s("head"), if (oldDoc) null else doc, s("site"))
        named()
        if (s == null && !Web.isVideoSite(url.value) && (!loaded || name.value == null)) askServer(key)
    }

    /**
     * Sites that change pages without loading often leave the first one's names in place, and what a page shows first
     * can be "로딩 중". What the server answers for this very address has the right one.
     */
    private fun askServer(key: String) {
        val v = view ?: return
        if (askedServer == key) return
        askedServer = key
        owner.scope.launch {
            val r = withContext(Dispatchers.IO) { BrowserLine.serverNames(v) } ?: return@launch
            if (view !== v || Links.normalize(url.value) != key) return@launch
            fun own(k: String) = r.optString(k).ifBlank { null }?.takeIf { t -> serverSaid.getOrPut(t) { key } == key }
            while (serverSaid.size > 200) serverSaid.remove(serverSaid.keys.first())
            serverNames = Titles.Page(own("og"), null, own("doc"), r.optString("site").ifBlank { null })
            named()
        }
    }

    private fun named() {
        if (isHome || Web.isVideoSite(url.value)) return
        val host = Direct.hostOf(url.value)
        val s = short.value
        val page = pageNames
        val n = when {
            s == null -> {
                val sent = serverNames
                Titles.clean(sureName, host, page?.site)
                    ?: Titles.pick(Titles.Page(sent?.og ?: page?.og, page?.head, sent?.doc ?: if (page == null) title.value else page.doc, sent?.site ?: page?.site), apiName, host)
            }
            // A feed's own names (og:title too) are often those of the first video, or of the feed: its data comes first.
            s.id != null && s.id == tracker.first -> Titles.clean(tracker.item(s.id)?.title, host) ?: Titles.pick(page ?: Titles.Page(doc = title.value), null, host)
            else -> Titles.clean(tracker.item(s.id)?.title, host) ?: Titles.pick(Titles.Page(page?.og, shortHead, page?.doc, page?.site), null, host)
        } ?: return
        if (s != null) known(s.video).name.value = n
        if (n == name.value) return
        name.value = n
        if (s?.video != Feed.NOBODY) Downloads.nameLater(owner.activity, s?.page ?: url.value, n, s?.video)
    }

    /** Looks (a little later) which video of the feed is on screen. */
    private fun checkShort(delayMs: Long) {
        shortCheck?.cancel()
        if (!Feed.isFeed(url.value)) return
        shortCheck = owner.scope.launch {
            delay(delayMs)
            while (whichShort()) delay(400)
        }
    }

    /**
     * The same right now, for someone who is about to download it. With a number and nothing that speaks against it
     * there's nothing to wait for; right after a swipe it can take a second.
     */
    suspend fun settleShort() {
        // The address first: it can be ahead of what the app was told.
        view?.url?.let(::follow)
        if (!Feed.isFeed(url.value)) return
        shortCheck?.cancel()
        val looking = owner.scope.launch { while (whichShort()) delay(200) }
        shortCheck = looking
        withTimeoutOrNull(if (short.value?.id != null && !tracker.unsure) 250L else 1_300L) { looking.join() }
        if (tracker.unsure) withTimeoutOrNull(1_000) { looking.join() }
    }

    /** Whether [s] can be downloaded: by its number, or from what plays. An address isn't needed for that. */
    fun canTake(s: ShortTracker.Short) = s.id != null || (Feed.isNamed(s.video) && s.cur.isNotEmpty())

    /**
     * Someone is about to download what is on screen: its player gets the rest of it meanwhile, so that it is there
     * when they press the button. [on] false: they changed their mind.
     */
    fun loadAhead(cur: String, on: Boolean) {
        val v = view ?: return
        if (cur.isNotEmpty()) owner.scope.launch(Dispatchers.IO) { BrowserLine.ahead(v, cur, if (on) 20_000 else 0) }
    }

    /** What to tell someone who is about to download, when the screen and the address don't seem to agree. */
    val doubt: String? get() = tracker.why.takeIf { it.isNotEmpty() && short.value?.id != null }?.let {
        "화면이 다른 쇼츠로 넘어간 것 같은데 제목을 확인하지 못했어요. 주소에 있는 ${short.value?.id}번으로 받아요."
    }

    /** Asks the site right now what the short on screen is called and where it is, for someone who is about to download it. */
    fun askNow() = askShortsApi(now = true)

    /** The page is at [now], which nobody told the app yet. */
    private fun follow(now: String) {
        if (isHome || !now.startsWith("http") || Links.normalize(now) == Links.normalize(url.value) || Direct.originOf(now) != Direct.originOf(url.value)) return
        onUrl(now)
        readMeta(800)
        findStreams(800)
    }

    /** Asks the page which video is on screen. True when that should be asked again in a moment. */
    private suspend fun whichShort(): Boolean {
        val v = view ?: return false
        if (!Feed.isFeed(url.value)) return false
        val load = loadNo
        val r = withContext(Dispatchers.IO) { BrowserLine.which(v, (tracker.known() + listOfNotNull(tracker.item(Feed.idIn(url.value)))).distinctBy { it.id }) } ?: return false
        if (view !== v || load != loadNo) return false
        follow(r.optString("page"))
        val cur = r.optString("cur")
        if (cur.isEmpty() || short.value == null) return false
        val about = tracker.address + " " + cur
        if (about != asking) {
            asking = about
            waits = 0
        }
        fun s(k: String) = r.optString(k).ifBlank { null }
        val seen = ShortTracker.Seen(cur, s("item"), r.optInt("sure") == 1, s("list"), s("slot"), r.optJSONArray("away")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList(), r.optInt("read") == 1,
            r.optJSONArray("shown")?.let { a -> List(a.length()) { a.getString(it) }.toSet() } ?: emptySet(), Titles.clean(s("title"), Direct.hostOf(url.value)))
        val again = tracker.seen(seen, waits)
        if (again) waits++
        onShort()
        // The rest is about what plays, which may not be the one that is meant.
        if (tracker.now?.cur != cur) return again
        shortHead = seen.title ?: s("head")
        synchronized(streamLock) {
            maybe = r.optJSONArray("maybe")?.let { a -> usable(List(a.length()) { a.getString(it) }) }.orEmpty().map(Sniff::clean)
            r.optDouble("secs", 0.0).takeIf { it > 0 }?.let { seconds = it }
            show()
        }
        named()
        return again
    }

    /** What [tracker] says now goes for everything shown and downloaded. */
    private fun onShort() {
        val now = tracker.now
        val before = short.value
        if (now == null) {
            short.value = null
            return
        }
        val same = before?.video == now.video
        val sure = usable(tracker.streams(now)).map(Sniff::clean).distinct()
        sure.forEach { MediaRequests.noteFoundIn(it, url.value) }
        synchronized(streamLock) {
            if (!same) {
                seconds = null
                maybe = emptyList()
            }
            own = sure
            short.value = now
            show()
        }
        if (!same) {
            // What was found out about this one before, if it was on screen already.
            val k = known(now.video)
            name.value = k.name.value
            pageImage.value = k.image
            shortHead = null
            pageNames = null
        }
        if (now.cur.isNotEmpty()) view?.let { BrowserLine.seenAt(now.video, it, now.cur) }
        if (now.id != null && before != null && before.id == null && (sure.any { Feed.identity(it) == before.video } || tracker.item(now.id)?.title?.let { Feed.named(url.value, it) } == before.video)) Downloads.identify(before.video, now.video)
        tracker.item(now.id)?.cover?.let { c -> runCatching { java.net.URL(java.net.URL(url.value), c).toString() }.getOrNull()?.let {
            known(now.video).image = it
            pageImage.value = it
        } }
        named()
        if (tracker.first != null && (now.id != tracker.first || now.cur.isNotEmpty())) askShortsApi()
    }

    /** How the app knows which video is on screen, for the record. */
    fun trace(): String {
        val s = short.value ?: return ""
        val item = tracker.item(s.id)
        val k = known(s.video)
        return "앱 ${BuildConfig.VERSION_NAME}, url_id=${Feed.idIn(url.value) ?: "없음"}, items_id=${s.id ?: "모름"} (${s.how}), 기준 ${s.video}, " +
            (if (tracker.why.isEmpty()) "" else "이유: ${tracker.why}, ") +
            "재생 중인 영상과 ${if (s.cur.isEmpty()) "못 맞춤" else "맞춤"}, 찾은 주소 ${k.found.value.size}개, " +
            "버튼 ${if (canTake(s)) "켜짐" else if (k.found.value.isNotEmpty()) "켜짐 (주소만 있음)" else "꺼짐 (번호도 제목도 없음)"}, " +
            "사이트 목록의 제목 ${if (item?.title != null) "있음" else if (item != null) "없음" else "(목록에 없음)"}, 확실한 주소 ${tracker.streams(s).size}개, 아는 영상 ${tracker.known().size}개\n" +
            "지나온 순서: " + tracker.log.joinToString(" · ")
    }

    /** Called with [streamLock]. */
    private fun show() {
        val here = Direct.hostOf(url.value)
        val s = short.value
        // In a feed nothing that is known to be another of its videos.
        fun List<String>.mine() = if (s == null) this else filterNot { tracker.isOthers(it, s.video) }
        val p = (maybe + played).distinct().mine()
        val w = written.mine()
        val spare = if (own.isEmpty() && w.size <= Sniff.MAX_WRITTEN) w.filter { it !in p && Direct.hostOf(it) == here } else emptyList()
        val h = Streams.Hints(own.toSet(), seconds, spare)
        val f = if (s != null && own.isNotEmpty()) own else Sniff.merge(p, w, own)
        if (s == null) {
            hints.value = h
            found.value = f
            return
        }
        // Someone who swipes back finds what was there before.
        val k = known(s.video)
        if (f.isNotEmpty() && (own.isNotEmpty() || k.hints.value.own.isEmpty())) k.found.value = f
        if (own.isNotEmpty() || k.hints.value.own.isEmpty()) k.hints.value = h
        hints.value = k.hints.value
        found.value = k.found.value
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
                // The address changed without a new page, perhaps in a way the browser doesn't tell the app about.
                if (o.optInt("main") == 1) follow(page)
                return
            }
            o.optString("cur").takeIf { it.isNotEmpty() && short.value != null }?.let {
                if (o.optInt("main") == 1) tracker.started(it)
                checkShort(250)
            }
            if (o.has("data")) {
                val text = o.getString("data")
                val from = o.optString("from")
                val main = o.optInt("main") == 1
                owner.scope.launch {
                    if (Feed.isFeed(url.value)) takeFeed(text, if (main) page else url.value, from, MediaRequests.Via.PAGE) else takeData(text, page, from, MediaRequests.Via.PAGE)
                }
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
                o.optDouble("seconds", 0.0).takeIf { it > 0 && short.value == null }?.let { seconds = it }
                show()
            }
        } catch (_: Exception) {
        }
    }

    private fun usable(urls: List<String>) =
        urls.filter { Sniff.kind(it) == 2 && !AdBlock.blocks(android.net.Uri.parse(it).host ?: "") }

    /** Streams in the data [text] that [from] answered to the page or frame at [page]. */
    private suspend fun takeData(text: String, page: String, from: String, via: MediaRequests.Via) {
        val no = pageNo
        val here = url.value
        if (isHome || Web.isVideoSite(here)) return
        val data = withContext(Dispatchers.Default) { PageData.streams(text, page, from, here) }
        if (no != pageNo) return
        val sure = withContext(Dispatchers.Default) { PageData.titleById(text, here) } ?: data.title?.takeIf { data.named }
        if (no != pageNo) return
        if (sure != null || data.title != null) {
            if (sure != null) sureName = sure
            if (data.title != null) apiName = data.title
            named()
        }
        val mine = usable(data.own).map(Sniff::clean)
        val others = usable(data.others).map(Sniff::clean)
        if (mine.isEmpty() && others.isEmpty()) return
        (mine + others).forEach { MediaRequests.noteFoundIn(it, page, via) }
        synchronized(streamLock) {
            if (mine.isNotEmpty()) own = mine
            written = (written + others).distinct().take(24)
            show()
        }
    }

    /**
     * The same for a feed: every video in it is kept with its own number, name and streams, whichever is on screen
     * by now. [at]: the feed's address when the data came.
     */
    private suspend fun takeFeed(text: String, at: String, from: String, via: MediaRequests.Via) {
        val load = loadNo
        val (data, list, called) = withContext(Dispatchers.Default) { Triple(PageData.streams(text, at, from), Feed.items(text, at), PageData.titleById(text, at)) }
        if (load != loadNo || short.value == null) return
        val id = Feed.idIn(at)
        val mine = usable(data.own).map(Sniff::clean)
        val all = list.map { i -> i.copy(title = i.title ?: data.title?.takeIf { data.named && i.id == id }, urls = usable(i.urls).map(Sniff::clean)) }
            .filterTo(mutableListOf()) { it.urls.isNotEmpty() }
        // The entry has the address's number under another name, or a list without numbers was asked for with it.
        if (id != null && mine.isNotEmpty() && all.none { it.id == id } && (data.named || (list.isEmpty() && tracker.item(id) == null))) {
            all.removeAll { i -> i.urls.any { it in mine } }
            all += Feed.Item(id, data.title, mine)
        }
        // Its name alone is worth something too.
        if (id != null && called != null && all.none { it.id == id && it.title != null }) all += Feed.Item(id, called, emptyList())
        val others = if (all.none { it.urls.isNotEmpty() }) usable(data.others).map(Sniff::clean) else emptyList()
        (mine + others).forEach { MediaRequests.noteFoundIn(it, at, via) }
        val host = Direct.hostOf(at)
        val nameless = Store.jobs.value.filter { it.video != null && Titles.clean(it.title) == null }.mapTo(mutableSetOf()) { it.video }
        val fresh = all.any { it.title != null && tracker.item(it.id)?.title == null }
        for (i in all) {
            tracker.learn(i)
            val video = Feed.identity(url.value, i.id)
            val n = Titles.clean(i.title, host)
            synchronized(knowns) { knowns[video] }?.let { k ->
                if (n != null) k.name.value = n
                if (i.urls.isNotEmpty()) {
                    k.found.value = i.urls
                    k.hints.value = k.hints.value.copy(own = i.urls.toSet())
                }
            }
            if (n != null && video in nameless) Downloads.nameLater(owner.activity, at, n, video)
        }
        if (others.isNotEmpty()) synchronized(streamLock) { written = (written + others).distinct().take(24) }
        onShort()
        // With new names it may turn out which one is on screen.
        if (all.isNotEmpty() && (tracker.now?.id == null || tracker.why.isNotEmpty() || fresh)) checkShort(0)
    }

    /**
     * On short-form pages the video's address and name only come with a list their script asks for: the app asks for
     * the one of the video on screen too, as the page, so both are there whatever the page already had. When the site
     * doesn't answer the app, the page itself is made to ask once more, and [PageStreams.HOOK] reads along.
     */
    private fun askShortsApi(now: Boolean = false) {
        val s = short.value ?: return
        val page = if (s.id != null) s.page else url.value
        val id = Feed.idIn(page) ?: return
        // One known by its name only comes some places after the address's one in the same list.
        fun complete() = if (short.value?.video == s.video && s.id == null && Feed.isNamed(s.video)) false
            else tracker.item(id)?.let { it.title != null && it.urls.isNotEmpty() } == true
        if (complete()) return
        val api = PageData.shortsApi(page) ?: return
        val key = api + " " + s.video
        // Not at every look, but again for someone who comes back to one that is still without a name.
        val time = android.os.SystemClock.elapsedRealtime()
        if (time - (askedApis[key] ?: -60_000L) < if (now) 3_000 else 20_000) return
        askedApis[key] = time
        shortsApi?.cancel()
        shortsApi = owner.scope.launch {
            for ((n, wait) in longArrayOf(0, 1_500, 4_000).withIndex()) {
                if (n > 0) delay(wait)
                if (complete()) return@launch
                val ua = view?.settings?.userAgentString
                val ask = if (s.id == null) PageData.shortsApi(page, n + 1) ?: api else api
                val text = withContext(Dispatchers.IO) { Direct.data(MediaRequests.source(ask, page, ua)) }
                if (text != null) takeFeed(text, page, ask, MediaRequests.Via.API)
                if (complete() || (s.id == null && short.value?.id != null)) return@launch
                view?.evaluateJavascript("fetch(" + org.json.JSONObject.quote(ask) + ",{credentials:'include'}).catch(function(){})", null)
            }
        }
    }

    /** The tab is at [u] now; the browser and the page both tell, sometimes twice. */
    internal fun onUrl(u: String) {
        if (u.isBlank() || u == "about:blank") return
        url.value = u
        view?.let {
            canGoBack.value = it.canGoBack()
            canGoForward.value = it.canGoForward()
        }
        val key = Links.normalize(u)
        // In a feed: from here on this is the video that is meant, before anything else looks at it.
        val other = tracker.moved(u)
        if (key == lookedUp) return
        if (short.value != null && !other) {
            // Still the same one, only something else in the address changed.
            lookedUp = key
            return
        }
        // Another page (also when a site changes pages without reloading): the videos seen so far were the old page's.
        if (lookedUp != null) synchronized(streamLock) {
            previous = previous + played + written
            // From one video of a feed to another: [onShort] puts in place what is known of that one.
            if (short.value != null && Feed.isFeed(u)) written = emptyList() else forgetStreams()
        }
        lookedUp = key
        onShort()
        checkShort(250)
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
                // In a feed that is the picture of the first one, or of the feed.
                if (short.value?.let { it.id == null || it.id != tracker.first || tracker.item(it.id)?.cover != null } != true) pageImage.value = o?.optString("image")?.takeIf { it.startsWith("http") }
                o?.let(::onNames)
            }
        }, delayMs)
    }

    /** Starts the lookup now (the person pressed the download button on a page that wasn't looked up yet). */
    fun lookUpNow() {
        val u = url.value
        // yt-dlp knows nothing about the shorts of sites it has no part for.
        if (Feed.isFeed(u)) return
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
