package io.github.apostolichiro.videodl

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.apostolichiro.videodl.engine.AdBlock
import io.github.apostolichiro.videodl.engine.Direct
import io.github.apostolichiro.videodl.engine.Feed
import io.github.apostolichiro.videodl.engine.Fmt
import io.github.apostolichiro.videodl.engine.LineMessage
import io.github.apostolichiro.videodl.engine.Links
import io.github.apostolichiro.videodl.engine.PageData
import io.github.apostolichiro.videodl.engine.Moves
import io.github.apostolichiro.videodl.engine.PageStreams
import io.github.apostolichiro.videodl.engine.Recording
import io.github.apostolichiro.videodl.engine.Sniff
import io.github.apostolichiro.videodl.engine.Titles
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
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
 * the bytes back ([Line]).
 *
 * What a page may fetch is up to the video's server: a video the browser plays all by itself (without a player's
 * script) can be shown by every page, but often read by none. Then a blank page at the server's own address asks
 * ([Servers]).
 *
 * And some servers answer every address only once, or only the player: then nothing can be asked for again. What
 * the player hands the browser to play is the video too, so the page writes that down, and the app takes it
 * ([record]): from the tab when it was played there, else from the page opened once more out of sight ([Visit]).
 */
object BrowserLine {
    private const val TAG = "VideoDl"
    /** The size of a phone's screen, for pages out of sight. */
    private const val WIDTH = 1080
    private const val HEIGHT = 1920
    private const val BLANK = "<!DOCTYPE html><html><head><title></title><link rel=\"icon\" href=\"data:,\"></head><body></body></html>"

    /** The page that was asked is gone. */
    private class Lost(message: String) : IOException(message)

    /** How a video gets its data. Only what a script hands over can be written down. */
    enum class Kind(val word: String, val label: String) {
        SCRIPT("script", "페이지의 플레이어 (스크립트가 영상 데이터를 넣음)"),
        ITSELF("itself", "브라우저가 직접 재생 (페이지 안에서는 영상 데이터가 안 보임)"),
        FILE("blob", "페이지가 통째로 받아 둔 파일"),
        WORKER("worker", "페이지의 플레이어 (화면 밖 작업자가 넣어서 데이터가 안 보임)"),
        LIVE("live", "실시간 화면 전송"),
        UNSEEN("unseen", "페이지의 플레이어 (데이터를 넣는 곳을 찾지 못함)");

        companion object {
            fun of(word: String) = entries.firstOrNull { it.word == word }
        }
    }

    internal class Frame(val me: String, @Volatile var page: String, val main: Boolean, val view: WebView, val proxy: JavaScriptReplyProxy)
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
            MediaRequests.notePlaylist(asked, listOf(o.getString("from"), asked, page).first { it.startsWith("http") }, o.getString("playlist"))
            synchronized(frames) { askedBy[Sniff.clean(asked)] = me }
            onPage(JSONObject().put("page", page).put("main", if (isMain) 1 else 0).put("loaded", org.json.JSONArray().put(asked)).put("written", org.json.JSONArray()))
            return
        }
        // A video just started. It belongs to the page in the address bar, also when it sits in a frame.
        Kind.of(o.optString("kind"))?.let { kind ->
            val top = synchronized(frames) { frames.values.firstOrNull { it.main && it.view === view } }?.page ?: page
            MediaRequests.notePlaying(top, kind)
        }
        if (!o.has("hello")) onPage(o.put("main", if (isMain) 1 else 0))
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

    private fun send(f: Frame, question: JSONObject): Pair<Int, Waiting> {
        val id = ids.getAndIncrement()
        val w = Waiting(f)
        waiting[id] = w
        val q = question.put("id", id).put("binary", binary).toString()
        main.post {
            try {
                f.proxy.postMessage(q)
            } catch (_: Exception) {
                w.result.completeExceptionally(Lost("페이지가 닫힘"))
            }
        }
        return id to w
    }

    /** The same question to several frames at once. Pages drop frames (ads mostly) without a word: those don't answer. */
    private fun askAll(all: List<Frame>, question: JSONObject, timeoutMs: Long, stopped: () -> Boolean): List<Pair<Frame, JSONObject>> {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        val sent = all.map { it to send(it, JSONObject(question.toString())) }
        try {
            return sent.mapNotNull { (f, s) ->
                if (stopped()) throw Direct.Stopped()
                try {
                    f to s.second.result.get((end - SystemClock.elapsedRealtime()).coerceAtLeast(1), TimeUnit.MILLISECONDS).info
                } catch (_: TimeoutException) {
                    if (!f.main) forget(f)
                    null
                } catch (_: ExecutionException) {
                    null
                }
            }
        } finally {
            sent.forEach { waiting.remove(it.second.first) }
        }
    }

    /** One question to a page (see [PageStreams.HOOK]), waiting for the answer. */
    private fun ask(f: Frame, question: JSONObject, timeoutMs: Long, stopped: () -> Boolean): LineMessage.Reply {
        val (id, w) = send(f, question)
        try {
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
     * The browser of the page [page], in a tab or out of sight ([Visit]), for the video at [first]. [movedTo]: where
     * the site sends an address on to, if it does.
     */
    class Line(private val app: Context?, private val page: String?, private val first: String, private val movedTo: (String) -> String?) : Direct.Browser {
        @Volatile private var frame: Frame? = null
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
                val tries = if (current != null) listOf(current) else candidates()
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
            val key = page?.let(Links::normalize)
            val views = frames.values.filter { it.main && Links.normalize(it.page) == key }.map { it.view }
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

    }

    private fun make(app: Context, page: String, blank: Boolean): CompletableFuture<HiddenPage?> {
        val made = CompletableFuture<HiddenPage?>()
        main.post { made.complete(try { HiddenPage(app, page, blank) } catch (e: Exception) { Log.w(TAG, "page not opened", e); null }) }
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
                    Entry(make(app, "$origin/", blank = true))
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

        fun has(view: WebView) = pages.values.any { it.page.isDone && it.page.get()?.view === view }

        private fun busy(h: HiddenPage?) = h != null && waiting.values.any { it.frame.view === h.view }
    }

    /** What a page plays at the moment, in the frame that plays it. [lines]: the same for the record. */
    class Look internal constructor(internal val from: Frame, internal val info: JSONObject, val lines: List<String>) {
        val kind get() = Kind.of(info.optString("kind"))
        /** The address of the list its player used, if it was seen. */
        val list get() = info.optString("asked").ifEmpty { null }
        /** Another video's list may be meant by [list]: there are several that are just as long. */
        val doubt get() = info.optInt("doubt") == 1
        /** Its list has no other qualities. */
        val single get() = list != null && info.optInt("choices") <= 1
        /** The address the browser plays by itself. */
        val address get() = info.optString("address").takeIf { kind == Kind.ITSELF && it.isNotEmpty() }
        val locked get() = info.optInt("locked") == 1
        /** The site has a service worker: a script that can answer the page's requests in the server's place. */
        val worker get() = info.optInt("sw") == 1
        val endless get() = info.optInt("endless") == 1
        val length get() = info.optDouble("length", 0.0)
        /** How much of the video its player has already handed over (0 to 1). */
        val have get() = info.optDouble("have", 0.0)
        val playing get() = info.optInt("playing") == 1
        val height get() = info.optInt("height")
        /** The best quality its list has; 0 when that isn't known. */
        val top get() = info.optInt("top")
        /** What is playing is the best there is, for sure: its list says so, or there are no other qualities. */
        val isBest get() = when {
            list == null -> false
            info.optInt("choices") > 1 -> top > 0 && height >= top * 0.9
            info.optInt("choices") == 1 -> true
            else -> masters.isEmpty()
        }
        /** No sign of other qualities, though its list wasn't seen. */
        val plain get() = info.optInt("choices") <= 1 && masters.isEmpty()
        /** Lists of several qualities the page's player got (of this video or of others), newest first. */
        val masters get() = info.optJSONArray("masters")?.let { a -> List(a.length()) { a.getString(it) }.reversed() } ?: emptyList()
        /** What the page calls itself. */
        internal var names: JSONObject? = null
        /** The video's name, as far as the page says; [api]: from the data it fetched. */
        fun title(page: String, api: String? = null): String? {
            fun s(k: String) = names?.optString(k)?.ifBlank { null }
            val host = Direct.hostOf(page)
            // What a feed calls itself isn't the video's name.
            if (Feed.isFeed(page)) return Titles.clean(api, host) ?: Titles.clean(s("head"), host, s("site"))
            return Titles.pick(Titles.Page(s("og"), s("head"), s("doc"), s("site")), api, host)
        }
    }

    private fun describe(f: Frame, o: JSONObject): String {
        val where = (if (f.main) "본문 " else "안쪽 틀 ") + Direct.hostOf(f.page)
        if (o.optInt("videos") == 0) return "[페이지] $where: 엿보기 켜짐, 영상 없음, 본 목록 ${o.optInt("lists")}개"
        val src = o.optString("src")
        return "[페이지] $where: 엿보기 켜짐, 영상 ${o.optInt("videos")}개, " +
            "주소 ${if (src.startsWith("http")) Direct.hostOf(src) + Direct.pathOf(src) else src.ifEmpty { "없음" }} (m3u8 ${if (o.optInt("m3u8") == 1) "맞음" else "아님"}), " +
            "%.0f/%.0f초, %dp, ".format(o.optDouble("time", 0.0), o.optDouble("length", 0.0), o.optInt("height")) +
            "본 목록 ${o.optInt("lists")}개" +
            (o.optJSONArray("tall")?.takeIf { it.length() > 0 }?.let { a -> " (화질 " + List(a.length()) { a.getInt(it) }.sortedDescending().joinToString("/") + "p)" } ?: "") + ", 적어 둔 데이터 ${Fmt.size(o.optLong("bytes"))}" +
            (when (o.optString("lost")) { "" -> ""; "big" -> " (너무 커서 버림)"; else -> " (오래돼서 버림)" }) +
            (if (o.optInt("sw") == 1) ", 서비스 워커 있음" else "") +
            (o.optString("failed").ifEmpty { null }?.let { ", 재생 오류: ${it.take(80)}" } ?: "")
    }

    /** What the frames of [view] play; null when none of them answers. */
    private fun look(view: WebView, question: JSONObject, stopped: () -> Boolean): Look? {
        val here = synchronized(frames) { frames.values.filter { it.view === view } }
        // Frames that are gone don't answer; the page itself does within a moment.
        val answers = askAll(here, question, 2_000, stopped)
        answers.forEach { (f, o) -> o.optString("page").takeIf { it.startsWith("http") }?.let { f.page = it } }
        if (answers.isEmpty()) return null
        val (f, o) = answers.maxWith(compareBy({ Kind.of(it.second.optString("kind")) != null }, { it.second.optDouble("area", 0.0) * (1 + it.second.optInt("playing")) }, { it.second.optDouble("length", 0.0) }))
        return Look(f, o, answers.filter { it.first === f || it.second.optInt("videos") > 0 || it.second.optInt("lists") > 0 }.map { describe(it.first, it.second) })
            .also { l -> l.names = answers.firstOrNull { it.first.main }?.second?.optJSONObject("names") }
    }

    /** Where a video of a feed was seen: in [view], as the one with the source [cur]. */
    private class Place(val view: java.lang.ref.WeakReference<WebView>, val cur: String)

    private val places = object : LinkedHashMap<String, Place>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Place>?) = size > 200
    }

    /** The video [video] of a feed is the one with the source [cur] in [view]. */
    fun seenAt(video: String, view: WebView, cur: String) {
        synchronized(places) { places[video] = Place(java.lang.ref.WeakReference(view), cur) }
    }

    /** Which of [items] is on screen in [view], and the source of the video that is; null when the page doesn't answer. */
    fun which(view: WebView, items: List<Feed.Item>): JSONObject? {
        val f = synchronized(frames) { frames.values.firstOrNull { it.main && it.view === view } } ?: return null
        return try {
            ask(f, JSONObject().put("which", JSONArray(items.map { it.toJson() })), 1_500) { false }.info
        } catch (_: IOException) {
            null
        }
    }

    /** Has the player of the video with the source [cur] in [view] get the rest of it for up to [ms] (0: no longer). */
    fun ahead(view: WebView, cur: String, ms: Long) {
        val f = synchronized(frames) { frames.values.filter { it.view === view } }
        for (it in f) try {
            ask(it, JSONObject().put("ahead", cur).put("ms", ms), 2_000) { false }
        } catch (_: IOException) {
        }
    }

    /** Whether a tab still shows the site of [page]. */
    fun isOpen(page: String?): Boolean {
        val site = page?.let(Direct::originOf) ?: return false
        return synchronized(frames) { frames.values.any { it.main && Direct.originOf(it.page) == site && !Servers.has(it.view) } }
    }

    /** What the server calls the page in [view], loaded anew by the page itself ({og, doc, site}); null when that didn't work. */
    fun serverNames(view: WebView): JSONObject? {
        val f = synchronized(frames) { frames.values.firstOrNull { it.main && it.view === view } } ?: return null
        return try {
            ask(f, JSONObject().put("html", 1), 15_000) { false }.info.optJSONObject("names")
        } catch (_: IOException) {
            null
        }
    }

    /**
     * What the tab that still shows [page] plays; null when no tab shows it any more. In a feed the page's address
     * doesn't tell its videos apart: there it is the one known as [video], also when the tab has gone on.
     */
    fun look(page: String?, video: String?, stopped: () -> Boolean): Look? {
        if (video != null) {
            val p = synchronized(places) { places[video] } ?: return null
            val v = p.view.get() ?: return null
            return look(v, JSONObject().put("state", 1).put("src", p.cur), stopped)?.takeIf { it.kind != null }
        }
        val key = page?.let(Links::normalize) ?: return null
        val site = Direct.originOf(page)
        val views = synchronized(frames) { frames.values.filter { it.main && Direct.originOf(it.page) == site && !Servers.has(it.view) }.map { it.view } }
        for (v in views.distinct()) {
            val l = look(v, JSONObject().put("state", 1), stopped) ?: continue
            // Sites change pages without loading: only now it's known which one the tab shows.
            if (synchronized(frames) { frames.values.any { it.view === v && it.main && Links.normalize(it.page) == key } }) return l
        }
        return null
    }

    /** Only the first [had] of [all] seconds could be had. */
    class Partial(val had: Double, val all: Double, message: String) : IOException(message)

    /**
     * Takes the video [l] plays as its player handed it to the browser, and makes an MP4 of it in [dir]. In a page
     * out of sight ([visit]) the video is moved on to what is still missing, and with [again] the page is opened anew
     * to go on where the last one got stuck. In a tab someone may be watching: there its player is only made to believe
     * so ([push]), or, when nothing else is left, the video is moved for a moment ([firm]) or all the way through
     * ([drive]), and then put back. Without any of that only a video that is all there already (or soon) is taken.
     * [progress]: seconds had, of all; bytes.
     */
    fun record(
        l: Look, visit: Boolean, push: Boolean, firm: Boolean, dir: File, stopped: () -> Boolean, note: (String) -> Unit,
        drive: Boolean = false, again: (() -> Look)? = null, progress: (Double, Double, Long) -> Unit,
    ): Recording {
        if (l.locked) throw Recording.Protected()
        var from = l.from
        var rec = l.info.optInt("rec")
        var recording = Recording(dir)
        val done = mutableMapOf<Int, Int>()
        val began = SystemClock.elapsedRealtime()
        val moves = if (visit || drive) Moves(began, again != null) else null
        var advanced = began
        var edge = 0.0
        var length = l.length
        var seek: Double? = null
        var restarts = 0
        // The player started over: how long the video was that it had before.
        var before = 0.0
        // The player is made to get the rest from the start: see [PageStreams.HOOK].
        var step = if (push && l.have < 0.97) 1 else 0
        var pushed = 0
        // How long the site's server was what everyone waited for.
        var server = 0L
        var last = began
        var mark = 0.0
        fun line() = "%.0f초 중 %.0f초까지 받음 (%s, %.0f초 걸림".format(length, edge, Fmt.size(recording.bytes), (SystemClock.elapsedRealtime() - began) / 1000.0) +
            (moves?.let { ", 마지막으로 옮긴 위치 %.0f초, 옮김 ${it.count}번, 페이지 ${it.visits}번 엶".format(it.last) } ?: "") + ")"

        /** Opens the page anew to go on where this one got stuck, or gives up. */
        fun renew(why: String) {
            var reason = why
            while (true) {
                if (moves == null || again == null || !moves.again()) throw Partial(edge, length, reason)
                note("${line()} - $reason: 페이지를 다시 열어 이어 받음")
                for (i in 1..20 * moves.fruitless) {
                    if (stopped()) throw Direct.Stopped()
                    Thread.sleep(100)
                }
                val n = try {
                    again()
                } catch (e: IOException) {
                    reason = e.message ?: e.toString()
                    continue
                }
                if (n.locked) throw Recording.Protected()
                if (n.kind != Kind.SCRIPT || kotlin.math.abs(n.length - length) > maxOf(2.0, length * 0.02)) {
                    reason = "다시 연 페이지에서 다른 것이 재생됨 (%.0f초)".format(n.length)
                    continue
                }
                from = n.from
                rec = n.info.optInt("rec")
                recording.goOn()
                done.clear()
                seek = null
                moves.opened(SystemClock.elapsedRealtime())
                return
            }
        }
        try {
            while (true) {
                if (stopped()) throw Direct.Stopped()
                val q = JSONObject().put("record", 1).put("rec", rec).put("done", JSONArray((0 until (done.keys.maxOrNull() ?: -1) + 1).map { done[it] ?: 0 }))
                seek?.let { q.put("seek", it) }
                if (step > 0) q.put("push", step)
                if (drive) q.put("drive", 1)
                seek = null
                val r = try {
                    ask(from, q, 30_000, stopped)
                } catch (e: Lost) {
                    if (again == null) throw e
                    renew(e.message ?: "페이지가 사라짐")
                    continue
                }
                val o = r.info
                if (o.optInt("locked") == 1) throw Recording.Protected()
                if (o.optInt("endless") == 1) throw IOException("is live")
                val mimes = o.optJSONArray("tracks")?.let { a -> List(a.length()) { a.getString(it) } }
                if (mimes == null) {
                    if (again == null) throw IOException("플레이어가 넣은 데이터가 없음")
                    renew("플레이어가 넣은 데이터가 없음")
                    continue
                }
                rec = o.getInt("rec")
                if (o.optString("lost").isNotEmpty()) {
                    if (again == null) throw IOException("페이지가 적어 둔 데이터가 이미 지워짐 (${Fmt.size(recording.bytes)}까지 받고 버림)")
                    renew("페이지가 적어 둔 데이터가 지워짐")
                    continue
                }
                val long = o.optDouble("length", 0.0)
                if (before > 0 && long > 0) {
                    // Only the same video can go on where the last one stopped. (An advertisement was before it, or comes in between.)
                    if (kotlin.math.abs(long - before) > maxOf(1.0, before * 0.01)) {
                        if (again != null && edge > 60) {
                            before = 0.0
                            renew("플레이어가 다른 영상으로 넘어감")
                            continue
                        }
                        recording.close()
                        recording = Recording(dir)
                        edge = 0.0
                    }
                    before = 0.0
                }
                if (long > 0) length = long
                recording.add(r.data, mimes).forEach { (i, n) -> done[i] = (done[i] ?: 0) + n }
                val now = SystemClock.elapsedRealtime()
                val busy = o.optInt("busy") > 0
                if (busy) server += now - last
                last = now
                pushed = maxOf(pushed, o.optInt("step"))
                if (o.optInt("more") == 1) continue
                val e = if (r.data.isNotEmpty() || edge == 0.0) recording.edge(mimes.size) else edge
                if (e > edge + 0.01) advanced = now
                edge = e
                progress(edge, length, recording.bytes)
                if (moves != null && length > LONG_S && edge >= mark + maxOf(60.0, length / 8)) {
                    mark = edge
                    note(line())
                }
                val to = moves?.next(now, r.data.isNotEmpty(), edge, o.optDouble("at", 0.0), length, o.optInt("busy"), o.optInt("bad"))
                // Its player is still in the page, also when that shows another video by now.
                val there = o.optInt("there") == 1
                val stuck = moves?.stuck(now) ?: (now - advanced > if (push && there) (if (busy) 2 * PUSH_STUCK_MS else PUSH_STUCK_MS) else TAB_STUCK_MS)
                if (length > 0 && edge > length - 4 && recording.complete(mimes.size, length, o.optInt("ended") == 1, if (stuck) (if (visit) 2.0 else 0.6) else 0.35)) {
                    note(
                        "플레이어가 넣은 데이터: ${Fmt.size(recording.bytes)} 중 ${Fmt.size(recording.used)} 씀, %.1f초 중 %.1f초, %dp, ".format(length, edge, recording.video?.height ?: 0) +
                            if (moves != null) "위치 옮김 ${moves.count}번, 페이지 ${moves.visits}번 엶" else if (step > 0) "모자란 뒷부분은 플레이어가 마저 불러옴 (${maxOf(step, pushed)}단계)" else "이미 다 있었음",
                    )
                    note("모으는 데 %.1f초, 그중 영상 서버를 기다린 시간 %.1f초".format((now - began) / 1000.0, server / 1000.0))
                    return recording
                }
                if (stuck) {
                    // The player started over with a new source.
                    if (moves != null && o.optInt("now") != 0 && o.optInt("now") != rec && restarts++ < 2) {
                        recording.goOn()
                        done.clear()
                        rec = 0
                        before = length
                        moves.opened(now)
                        continue
                    }
                    val why = "%.1f초 중 %.1f초까지만 받음 (%s 버림, 화질 %d가지".format(length, edge, Fmt.size(recording.bytes), recording.video?.qualities ?: 0) +
                        (if (moves != null || !push) "" else if (there) ", 재촉 ${maxOf(step, pushed)}단계" else ", 사이트가 플레이어를 이미 치움") + ")"
                    if (again == null) throw Partial(edge, length, why)
                    renew(if (o.optInt("bad") > 0) "영상 서버가 조각을 막음" else "더 나아가지 않음")
                    continue
                }
                if (moves == null && now - began > TAB_LIMIT_MS && (!push || now - advanced > 3_000)) throw Partial(edge, length, "%.0f초 중 %.0f초까지만 재생됨".format(length, edge))
                if (step > 0 && there && firm && !busy && now - advanced > 5_000) step = 9
                // It has been at the start already, and there was nothing.
                if (to != null && edge == 0.0 && moves.count > 2 && recording.bytes > 0) recording.startsLate = true
                seek = to
                Thread.sleep(if (r.data.isNotEmpty()) 30 else 100)
            }
        } catch (e: Exception) {
            recording.close()
            throw e
        } finally {
            if (drive) try {
                ask(from, JSONObject().put("record", 1).put("rec", rec).put("done", JSONArray(List(8) { 1 shl 30 })).put("drive", 2), 3_000) { false }
            } catch (_: Exception) {
            }
        }
    }

    /** The whole file a video has as its source inside its page. */
    fun file(l: Look, to: File, stopped: () -> Boolean, progress: (Long, Long) -> Unit) {
        to.outputStream().buffered(1 shl 20).use { out ->
            var at = 0L
            while (true) {
                val r = ask(l.from, JSONObject().put("blob", 1).put("at", at), 30_000, stopped)
                if (r.status != 200) throw IOException("페이지의 파일을 읽지 못함: ${r.error}")
                out.write(r.data)
                at += r.data.size
                val size = r.info.optLong("size")
                progress(at, size)
                if (at >= size || r.data.isEmpty()) return
            }
        }
    }

    /**
     * The page [page] opened once more, out of sight and without sound, to play its video there. It lives until
     * [close], whatever happens to the tab it came from.
     */
    class Visit(private val app: Context, private val page: String) {
        private var hidden: HiddenPage? = null

        /** Gets the video going and says what plays. [long]: how long the video is, when that is known and it is a long one. */
        fun start(long: Double, stopped: () -> Boolean): Look {
            val h = make(app, page, blank = false).get() ?: throw IOException("페이지를 화면 뒤에서 열지 못함")
            hidden = h
            val began = SystemClock.elapsedRealtime()
            var taps = 0
            var last: Look? = null
            while (!h.gone) {
                val now = SystemClock.elapsedRealtime() - began
                // Some players only start when they are pressed.
                val tap = h.finishedAt > 0 && taps < 3 && now > 5_000 + taps * 6_000
                if (tap) taps++
                val l = look(h.view, JSONObject().put("play", 1).put("tap", if (tap) 1 else 0), stopped)
                if (l != null) last = l
                // (An advertisement before it is a video too.)
                if (l?.kind != null && (l.endless || l.locked || (l.length > 0 && (long < LONG_S || l.length > long * 0.9)))) return l
                if (now > START_MS) break
                Thread.sleep(250)
            }
            throw NotStarted(
                last?.lines ?: emptyList(),
                if (h.gone) "페이지가 멈춤" else "${START_MS / 1000}초 안에 영상이 시작되지 않음" + if ((last?.length ?: 0.0) > 0) " (%.0f초짜리 다른 영상만 재생됨)".format(last!!.length) else "",
            )
        }

        /** The video's name in the data the page fetched. */
        val apiName get() = hidden?.apiName

        fun close() {
            hidden?.let { h -> main.post { h.close() } }
            hidden = null
        }
    }

    /** The page was opened but nothing played. [lines]: what it looked like at the end. */
    class NotStarted(val lines: List<String>, message: String) : IOException(message)

    private const val START_MS = 40_000L
    private const val TAB_STUCK_MS = 2_500L
    private const val PUSH_STUCK_MS = 14_000L
    /** From how many seconds on a video is a long one. */
    private const val LONG_S = 180.0
    /** Someone may be watching for an hour: a page of its own is faster then. */
    private const val TAB_LIMIT_MS = 12_000L

    /** Where pages out of sight are put while the app is on screen (main thread only). */
    private var stage: ViewGroup? = null
    private val open = mutableSetOf<HiddenPage>()

    /**
     * The app's window came to the front ([on]) or went away (null). Many players only start in a page that is
     * really drawn, so pages out of sight sit under the app's own content, one pixel inside the screen. Without a
     * window they run on their own, as a page that isn't attached to any counts as visible.
     */
    fun onStage(on: ViewGroup?) {
        stage = on
        open.forEach { it.place() }
    }

    /** A page nobody sees. A [blank] one is only an empty page at the address [page]. */
    @SuppressLint("SetJavaScriptEnabled")
    private class HiddenPage(app: Context, page: String, private val blank: Boolean) {
        @Volatile var finishedAt = 0L
        @Volatile var gone = false
        @Volatile var apiName: String? = null
        val view = WebView(app)
        /** Keeps fingers and the keyboard away from the page. */
        private val box = object : FrameLayout(app) {
            override fun dispatchTouchEvent(e: MotionEvent) = false
        }

        init {
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.userAgentString = view.settings.userAgentString.replace("; wv", "")
            // Nobody looks at it: its pictures would only hold the video up.
            view.settings.blockNetworkImage = true
            CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
            attach(view, if (blank) PageStreams.HOOK else PageStreams.HOOK_ALONE) { o ->
                val data = o.optString("data")
                if (data.isNotEmpty() && apiName == null) kotlin.concurrent.thread {
                    (PageData.titleById(data, page) ?: PageData.streams(data, o.optString("page"), o.optString("from"), page).title)?.let { apiName = it }
                }
            }
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest) = request.url.scheme?.startsWith("http") != true

                override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                    finishedAt = 0
                }

                override fun onPageFinished(v: WebView, url: String) {
                    finishedAt = SystemClock.elapsedRealtime()
                }

                override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest): WebResourceResponse? {
                    if (blank && request.isForMainFrame) {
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
            view.layout(0, 0, WIDTH, HEIGHT)
            if (!blank) {
                box.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                box.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                box.addView(view, FrameLayout.LayoutParams(WIDTH, HEIGHT))
                open += this
                place()
            }
            view.loadUrl(page)
        }

        fun place() {
            val to = stage
            if (box.parent === to) return
            (box.parent as? ViewGroup)?.removeView(box)
            if (to == null) return
            to.addView(box, 0, ViewGroup.LayoutParams(WIDTH, HEIGHT))
            box.translationX = (to.width.takeIf { it > 0 } ?: to.resources.displayMetrics.widthPixels) - 1f
        }

        fun close() {
            if (gone) return
            gone = true
            open -= this
            drop(view)
            (box.parent as? ViewGroup)?.removeView(box)
            box.removeAllViews()
            view.stopLoading()
            view.destroy()
        }
    }
}
