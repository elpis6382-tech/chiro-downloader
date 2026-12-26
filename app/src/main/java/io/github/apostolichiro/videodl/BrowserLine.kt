package io.github.apostolichiro.videodl

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.apostolichiro.videodl.engine.AdBlock
import io.github.apostolichiro.videodl.engine.Direct
import io.github.apostolichiro.videodl.engine.LineMessage
import io.github.apostolichiro.videodl.engine.Links
import io.github.apostolichiro.videodl.engine.PageStreams
import io.github.apostolichiro.videodl.engine.Sniff
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Some video servers only answer a real browser. The page's own browser can fetch such a video, because it is
 * what plays it: the app asks the page (or the frame its player sits in) for the list and every piece, and gets
 * the bytes back. When the page is closed by then, it is opened once more out of sight.
 *
 * What a page may fetch is up to the video's server: a video the browser plays all by itself (without a player's
 * script) can be shown by every page, but often read by none. Then a blank page at the server's own address asks
 * ([Servers]). And when a server only answers the player's own requests, the player is made to go through the
 * whole video and what it receives is taken ([Player]).
 */
object BrowserLine {
    private const val TAG = "VideoDl"
    private const val BLANK = "<!DOCTYPE html><html><head><title></title><link rel=\"icon\" href=\"data:,\"></head><body></body></html>"

    /** The page that was asked is gone. */
    private class Lost(message: String) : IOException(message)

    private class Frame(val me: String, @Volatile var page: String, val main: Boolean, val view: WebView, val proxy: JavaScriptReplyProxy) {
        /** Its player got a playlist. */
        @Volatile var hasList = false
    }
    private class Waiting(val frame: Frame, val result: CompletableFuture<LineMessage.Reply> = CompletableFuture())

    private val frames = LinkedHashMap<String, Frame>()
    private val askedBy = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 200
    }
    private val waiting = ConcurrentHashMap<Int, Waiting>()
    private val ids = AtomicInteger(1)
    private val main = Handler(Looper.getMainLooper())

    private val binary by lazy { WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER) }

    @Volatile private var appContext: Context? = null

    /** Puts [PageStreams.HOOK] into every page of [view]. [onPage] gets what it reports about videos. */
    fun attach(view: WebView, script: String = PageStreams.HOOK, onPage: (JSONObject) -> Unit) {
        appContext = view.context.applicationContext
        try {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) || !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
            WebViewCompat.addWebMessageListener(view, PageStreams.LISTENER, setOf("*")) { v, message, _, isMain, proxy ->
                try {
                    if (binary && message.type == WebMessageCompat.TYPE_ARRAY_BUFFER) LineMessage.read(message.arrayBuffer)?.let(::answered)
                    else message.data?.let { onText(v, JSONObject(it), isMain, proxy, onPage) }
                } catch (e: Exception) {
                    Log.w(TAG, "page message not understood", e)
                }
            }
            WebViewCompat.addDocumentStartJavaScript(view, script, setOf("*"))
        } catch (_: Exception) {
            // The browser works without it; streams are still seen when they play.
        }
    }

    private fun onText(view: WebView, o: JSONObject, isMain: Boolean, proxy: JavaScriptReplyProxy, onPage: (JSONObject) -> Unit) {
        if (o.has("answer")) {
            val a = o.getJSONObject("answer")
            answered(LineMessage.of(a, Base64.decode(a.optString("data"), Base64.DEFAULT)))
            return
        }
        val me = o.optString("me")
        val page = o.optString("page")
        if (me.isNotEmpty() && page.startsWith("http")) {
            val gone = synchronized(frames) {
                val known = frames[me]
                if (known != null) {
                    known.page = page
                    emptyList()
                } else {
                    // A new page in this view: the frames of the one before are gone.
                    val old = if (isMain) frames.values.filter { it.view === view } else emptyList()
                    old.forEach { frames.remove(it.me) }
                    frames[me] = Frame(me, page, isMain, view, proxy)
                    old
                }
            }
            gone.forEach { fail(it, "페이지가 바뀜") }
        }
        if (o.has("playlist")) {
            val asked = o.getString("asked")
            MediaRequests.notePlaylist(asked, o.getString("from"), o.getString("playlist"))
            synchronized(frames) {
                askedBy[Sniff.clean(asked)] = me
                frames[me]?.hasList = true
            }
            onPage(JSONObject().put("page", page).put("loaded", org.json.JSONArray().put(asked)).put("written", org.json.JSONArray()))
            return
        }
        // The video that just started has the stream itself as its source.
        if (o.optInt("itself") > 0) o.getJSONArray("loaded").let { a -> for (i in 0 until a.length()) MediaRequests.notePlayer(a.getString(i), itself = true) }
        if (!o.has("hello")) onPage(o)
    }

    private fun answered(r: LineMessage.Reply) {
        waiting.remove(r.id)?.result?.complete(r)
    }

    private fun fail(f: Frame, why: String) {
        waiting.entries.filter { it.value.frame === f }.forEach { (id, w) ->
            waiting.remove(id)
            w.result.completeExceptionally(Lost(why))
        }
    }

    /** [view] is about to be closed. */
    fun drop(view: WebView) {
        val gone = synchronized(frames) {
            frames.values.filter { it.view === view }.also { l -> l.forEach { frames.remove(it.me) } }
        }
        gone.forEach { fail(it, "페이지가 닫힘") }
    }

    private fun forget(f: Frame) {
        synchronized(frames) { frames.remove(f.me) }
    }

    /** One question to a page (see [PageStreams.HOOK]), waiting for the answer. */
    private fun ask(f: Frame, question: JSONObject, timeoutMs: Long, stopped: () -> Boolean): LineMessage.Reply {
        val id = ids.getAndIncrement()
        val w = Waiting(f)
        waiting[id] = w
        try {
            val q = question.put("id", id).put("binary", binary).toString()
            main.post {
                try {
                    f.proxy.postMessage(q)
                } catch (_: Exception) {
                    w.result.completeExceptionally(Lost("페이지가 닫힘"))
                }
            }
            val end = SystemClock.elapsedRealtime() + timeoutMs
            while (true) {
                if (stopped()) throw Direct.Stopped()
                try {
                    return w.result.get(400, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    if (SystemClock.elapsedRealtime() > end) throw Lost("페이지가 답하지 않음")
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
            }
        } finally {
            waiting.remove(id)
        }
    }

    private fun fetch(url: String, headers: Map<String, String> = emptyMap(), credentials: String, policy: String? = null) =
        JSONObject().put("url", url).put("credentials", credentials).put("headers", JSONObject(headers)).put("policy", policy)

    /** Servers whose answers pages may not read, found out since the app was started. */
    private val unreadable: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * The browser of the page [page], for the video at [first]. With [app] the page may be opened again out of
     * sight when no tab has it any more. [movedTo]: where the site sends an address on to, if it does.
     */
    class Line(private val app: Context?, private val page: String?, private val first: String, private val movedTo: (String) -> String?) : Direct.Browser {
        @Volatile private var frame: Frame? = null
        @Volatile private var hidden: HiddenPage? = null
        private var opened = false
        /** What worked for a server: the page itself (true), or a blank page at the server's own address. */
        private val byPage = ConcurrentHashMap<String, Boolean>()
        /** Servers that only answered without a Referer. */
        private val unnamed: MutableSet<String> = ConcurrentHashMap.newKeySet()

        override fun get(url: String, stopped: () -> Boolean): Direct.Got {
            val host = Direct.hostOf(url)
            (byPage[host] ?: if (host in unreadable) false else null)?.let { return if (it) fromPage(url, stopped) else fromServer(url, stopped) }
            // Without the page at hand, the server's own address is asked first: that needs no page to be opened.
            val pageFirst = frame != null || candidates().isNotEmpty()
            val why = mutableListOf<String>()
            for (viaPage in listOf(pageFirst, !pageFirst)) {
                try {
                    val got = if (viaPage) fromPage(url, stopped) else fromServer(url, stopped)
                    // The site's own addresses can each lead somewhere else: nothing to remember there.
                    if (viaPage || Direct.originOf(url) != page?.let(Direct::originOf)) byPage[host] = viaPage
                    if (byPage[host] == false && pageFirst && why.none { "HTTP" in it }) unreadable += host
                    return got
                } catch (e: IOException) {
                    why += (if (viaPage) "페이지: " else "영상 서버 주소: ") + e.message
                }
            }
            throw IOException(why.joinToString(" / "))
        }

        /**
         * Asks from a blank page at the address of [url]'s own server: to the browser that isn't another site.
         * Where a site only points on to another server, that one has to be asked at its own address.
         */
        private fun fromServer(url: String, stopped: () -> Boolean): Direct.Got {
            val site = page?.let(Direct::originOf)
            var at = url
            repeat(4) {
                val origin = Direct.originOf(at) ?: throw IOException("not a web address")
                // The page could have read its own site's answer, so that one leads elsewhere.
                if (origin != site) {
                    val f = Servers.at(origin, app ?: appContext, stopped) ?: throw IOException("서버 주소로 페이지를 열지 못함")
                    // Some servers only want to see themselves as the Referer, some none at all.
                    var r = LineMessage.Reply(0, 0, "", null, ByteArray(0))
                    for (policy in if (origin in unnamed) listOf("no-referrer") else listOf(null, "no-referrer")) {
                        r = ask(f, fetch(at, credentials = "include", policy = policy), 120_000, stopped)
                        if (r.status in 200..299 && policy != null) unnamed += origin
                        if (r.status != 401 && r.status != 403) break
                    }
                    if (r.status in 200..299) return Direct.Got(r.data, r.url.ifEmpty { at }, Direct.How.SERVER)
                    if (r.status != 0) throw IOException("HTTP Error ${r.status}")
                }
                at = movedTo(at) ?: throw IOException("browser: 답을 읽지 못함")
            }
            throw IOException("too many redirects")
        }

        private fun fromPage(url: String, stopped: () -> Boolean): Direct.Got {
            var last: IOException = Lost("영상이 있던 페이지를 찾지 못함")
            repeat(3) {
                val current = frame
                val tries = if (current != null) listOf(current) else candidates().ifEmpty { if (open(stopped)) candidates() else emptyList() }
                if (tries.isEmpty()) throw last
                next@ for (f in tries) {
                    // A player asks other servers without cookies; some sites want them.
                    for (credentials in listOf("same-origin", "include")) {
                        try {
                            val r = ask(f, fetch(url, MediaRequests.playerHeaders(url), credentials), if (current == null) 25_000 else 120_000, stopped)
                            if (r.status in 200..299) {
                                frame = f
                                return Direct.Got(r.data, r.url.ifEmpty { url }, if (r.kept) Direct.How.PLAYER else Direct.How.PAGE)
                            }
                            // A server's own answer says more than a request that never got one.
                            if (r.status != 0) last = IOException("HTTP Error ${r.status}")
                            else if (last is Lost || last.message?.startsWith("HTTP") != true) last = IOException("browser: ${r.error}")
                        } catch (e: Lost) {
                            last = e
                            forget(f)
                            if (frame === f) frame = null
                            continue@next
                        }
                    }
                }
                // Asked and refused: asking the same page again won't help. A page that went away is looked for again.
                if (last !is Lost) throw last
            }
            throw last
        }

        /** The frame that played the video first, then others of the same page that a player could sit in. */
        private fun candidates(): List<Frame> = synchronized(frames) {
            val mine = hidden?.view
            val key = page?.let(Links::normalize)
            val views = frames.values.filter { it.main && (it.view === mine || Links.normalize(it.page) == key) }.map { it.view }
            val here = frames.values.filter { it.view in views }
            val asked = askedBy[Sniff.clean(first)]?.let { frames[it] }
            val ref = MediaRequests.refererOf(first)?.let(Direct::originOf)
            val site = page?.let(Direct::originOf)
            (
                listOfNotNull(asked) + here.filter { Direct.originOf(it.page) == ref } + here.filter { it.main } +
                    // The same tab, gone on to another video of the site.
                    frames.values.filter { it.main && Direct.originOf(it.page) == site }
                ).distinct().take(4)
        }

        /** Opens the page out of sight and waits until it has settled (some reload themselves once at first). */
        @Synchronized
        private fun open(stopped: () -> Boolean): Boolean {
            if (opened) return hidden?.gone == false
            if (app == null || page == null || !page.startsWith("http")) return false
            opened = true
            val h = make(app, page).get() ?: return false
            hidden = h
            val end = SystemClock.elapsedRealtime() + 30_000
            while (SystemClock.elapsedRealtime() < end) {
                if (stopped()) throw Direct.Stopped()
                val done = h.finishedAt
                if (h.gone) return false
                if (done > 0 && SystemClock.elapsedRealtime() - done > 2_000) break
                Thread.sleep(200)
            }
            return true
        }

        override fun close() {
            hidden?.let { h -> main.post { h.close() } }
            hidden = null
            frame = null
        }
    }

    private enum class Kind { PAGE, PLAYER, BLANK }

    private fun make(app: Context, page: String, kind: Kind = Kind.PAGE): CompletableFuture<HiddenPage?> {
        val made = CompletableFuture<HiddenPage?>()
        main.post { made.complete(try { HiddenPage(app, page, kind) } catch (e: Exception) { Log.w(TAG, "page not opened", e); null }) }
        return made
    }

    /** Blank pages at the addresses of video servers. Nothing is loaded from there to show them; closed when not used for a while. */
    private object Servers {
        private const val IDLE_MS = 60_000L

        private class Entry(val page: CompletableFuture<HiddenPage?>, @Volatile var used: Long = SystemClock.elapsedRealtime())

        private val pages = ConcurrentHashMap<String, Entry>()

        fun at(origin: String, app: Context?, stopped: () -> Boolean): Frame? {
            if (app == null) return null
            val end = SystemClock.elapsedRealtime() + 20_000
            while (SystemClock.elapsedRealtime() < end) {
                if (stopped()) throw Direct.Stopped()
                val e = pages.computeIfAbsent(origin) {
                    main.postDelayed(::sweep, IDLE_MS)
                    Entry(make(app, "$origin/", Kind.BLANK))
                }
                e.used = SystemClock.elapsedRealtime()
                val h = e.page.get()
                if (h == null || h.gone) pages.remove(origin, e)
                if (h == null) return null
                synchronized(frames) { frames.values.firstOrNull { it.view === h.view && it.main } }?.let { return it }
                Thread.sleep(50)
            }
            return null
        }

        private fun sweep() {
            val now = SystemClock.elapsedRealtime()
            pages.entries.filter { now - it.value.used > IDLE_MS && it.value.page.isDone && !busy(it.value.page.get()) }.forEach { (origin, e) ->
                if (pages.remove(origin, e)) e.page.get()?.close()
            }
            if (pages.isNotEmpty()) main.postDelayed(::sweep, IDLE_MS)
        }

        private fun busy(h: HiddenPage?) = h != null && waiting.values.any { it.frame.view === h.view }
    }

    /**
     * The player of the page [page], opened once more out of sight and without sound. It asks for the video itself;
     * the app only takes along what it receives, and moves it on to what is still missing.
     */
    class Player(private val app: Context, private val page: String?) : Direct.Browser {
        private var hidden: HiddenPage? = null
        private var frame: Frame? = null
        private val said = java.util.Collections.synchronizedList(mutableListOf<String>())

        override fun news(): List<String> = synchronized(said) { said.toList().also { said.clear() } }

        override fun get(url: String, stopped: () -> Boolean): Direct.Got {
            val f = start(stopped)
            val r = try {
                ask(f, JSONObject().put("url", url).put("player", 1), 60_000, stopped)
            } catch (e: Lost) {
                throw IOException("플레이어가 60초 안에 받지 못함 (${e.message})")
            }
            if (r.status !in 200..299) throw IOException("player: ${r.error ?: r.status}")
            return Direct.Got(r.data, r.url.ifEmpty { url }, Direct.How.PLAYER)
        }

        /** Opens the page and gets its video going, until its player has a list. */
        @Synchronized
        private fun start(stopped: () -> Boolean): Frame {
            frame?.let { return it }
            if (hidden != null || page == null || !page.startsWith("http")) throw IOException("플레이어를 시작하지 못함")
            val h = make(app, page, Kind.PLAYER).get() ?: throw IOException("페이지를 열지 못함")
            hidden = h
            val end = SystemClock.elapsedRealtime() + 40_000
            while (SystemClock.elapsedRealtime() < end && !h.gone) {
                val here = synchronized(frames) { frames.values.filter { it.view === h.view } }
                here.firstOrNull { it.hasList }?.let { f ->
                    said += "플레이어가 목록을 받음 (${Direct.hostOf(f.page)})"
                    frame = f
                    return f
                }
                val answers = here.map { f -> try { ask(f, JSONObject().put("play", 1), 3_000, stopped) } catch (_: Lost) { null } }
                if (answers.any { it?.itself == true } && synchronized(frames) { here.none { it.hasList } }) {
                    throw IOException("브라우저가 직접 재생하는 영상이라 플레이어가 받는 것이 없음")
                }
                Thread.sleep(700)
            }
            throw IOException("플레이어가 40초 안에 영상 목록을 받지 않음")
        }

        override fun close() {
            hidden?.let { h -> main.post { h.close() } }
            frame = null
        }
    }

    /** A page that isn't shown anywhere. A [Kind.BLANK] one is only an empty page at the address [page]. */
    @SuppressLint("SetJavaScriptEnabled")
    private class HiddenPage(app: Context, page: String, kind: Kind) {
        @Volatile var finishedAt = 0L
        @Volatile var gone = false
        val view = WebView(app)

        init {
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.userAgentString = view.settings.userAgentString.replace("; wv", "")
            CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
            attach(view, if (kind == Kind.PLAYER) PageStreams.HOOK_ALONE else PageStreams.HOOK) {}
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest) = request.url.scheme?.startsWith("http") != true

                override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                    finishedAt = 0
                }

                override fun onPageFinished(v: WebView, url: String) {
                    finishedAt = SystemClock.elapsedRealtime()
                }

                override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest): WebResourceResponse? {
                    if (kind == Kind.BLANK && request.isForMainFrame) {
                        return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(BLANK.toByteArray()))
                    }
                    val host = request.url.host
                    return if (host != null && !request.isForMainFrame && AdBlock.blocks(host)) {
                        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    } else null
                }

                override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                    close()
                    return true
                }
            }
            view.layout(0, 0, 1080, 1920)
            view.loadUrl(page)
        }

        fun close() {
            if (gone) return
            gone = true
            drop(view)
            view.stopLoading()
            view.destroy()
        }
    }
}
