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
 */
object BrowserLine {
    private const val TAG = "VideoDl"

    /** The page that was asked is gone. */
    private class Lost(message: String) : IOException(message)

    private class Frame(val me: String, @Volatile var page: String, val main: Boolean, val view: WebView, val proxy: JavaScriptReplyProxy)
    private class Waiting(val frame: Frame, val result: CompletableFuture<LineMessage.Reply> = CompletableFuture())

    private val frames = LinkedHashMap<String, Frame>()
    private val askedBy = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 200
    }
    private val waiting = ConcurrentHashMap<Int, Waiting>()
    private val ids = AtomicInteger(1)
    private val main = Handler(Looper.getMainLooper())

    private val binary by lazy { WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER) }

    /** Puts [PageStreams.HOOK] into every page of [view]. [onPage] gets what it reports about videos. */
    fun attach(view: WebView, onPage: (JSONObject) -> Unit) {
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
            WebViewCompat.addDocumentStartJavaScript(view, PageStreams.HOOK, setOf("*"))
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
            synchronized(frames) { askedBy[Sniff.clean(asked)] = me }
            onPage(JSONObject().put("page", page).put("loaded", org.json.JSONArray().put(asked)).put("written", org.json.JSONArray()))
            return
        }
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

    /** One question to a page, waiting for the answer. */
    private fun ask(f: Frame, url: String, headers: Map<String, String>, credentials: String, timeoutMs: Long, stopped: () -> Boolean): LineMessage.Reply {
        val id = ids.getAndIncrement()
        val w = Waiting(f)
        waiting[id] = w
        try {
            val q = JSONObject().put("id", id).put("url", url).put("credentials", credentials).put("binary", binary)
                .put("headers", JSONObject(headers)).toString()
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

    /**
     * The browser of the page [page], for the video at [first]. With [app] the page may be opened again out of
     * sight when no tab has it any more.
     */
    class Line(private val app: Context?, private val page: String?, private val first: String) : Direct.Browser {
        @Volatile private var frame: Frame? = null
        @Volatile private var hidden: HiddenPage? = null
        private var opened = false

        override fun get(url: String, stopped: () -> Boolean): Direct.Got {
            var last: IOException = Lost("영상이 있던 페이지를 찾지 못함")
            repeat(3) {
                val current = frame
                val tries = if (current != null) listOf(current) else candidates().ifEmpty { if (open(stopped)) candidates() else emptyList() }
                if (tries.isEmpty()) throw last
                next@ for (f in tries) {
                    // A player asks other servers without cookies; some sites want them.
                    for (credentials in listOf("same-origin", "include")) {
                        try {
                            val r = ask(f, url, MediaRequests.playerHeaders(url), credentials, if (current == null) 25_000 else 120_000, stopped)
                            if (r.status in 200..299) {
                                frame = f
                                return Direct.Got(r.data, r.url.ifEmpty { url })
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
            val made = CompletableFuture<HiddenPage?>()
            main.post { made.complete(try { HiddenPage(app, page) } catch (e: Exception) { Log.w(TAG, "page not opened", e); null }) }
            val h = made.get() ?: return false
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

    /** A page that isn't shown anywhere. */
    @SuppressLint("SetJavaScriptEnabled")
    private class HiddenPage(app: Context, page: String) {
        @Volatile var finishedAt = 0L
        @Volatile var gone = false
        val view = WebView(app)

        init {
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.userAgentString = view.settings.userAgentString.replace("; wv", "")
            CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
            attach(view) {}
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest) = request.url.scheme?.startsWith("http") != true

                override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                    finishedAt = 0
                }

                override fun onPageFinished(v: WebView, url: String) {
                    finishedAt = SystemClock.elapsedRealtime()
                }

                override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest): WebResourceResponse? {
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
