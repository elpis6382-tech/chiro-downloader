package io.github.apostolichiro.videodl.engine

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Downloads a video the browser saw a page play the way the browser itself fetched it: Android's own
 * connection, the page's cookies, the browser's User-Agent, Referer and Origin. Some sites refuse
 * yt-dlp's requests (403) but not these. HLS streams are fetched piece by piece (6 at a time, AES-128
 * decrypted when needed) and put together into an MP4 with ffmpeg, with their sound when that is a stream of its own.
 */
object Direct {
    private const val TAG = "VideoDl"

    /** The playlist uses something this downloader doesn't do (then yt-dlp gets its turn). */
    class Unsupported(message: String) : Exception(message)

    /** Paused or cancelled. */
    class Stopped : Exception("stopped")

    /**
     * One way of asking for a video, like a browser would. [sent]: the headers the browser itself sent for [sentTo].
     * [referer] is cut down to the site's name for other sites, like browsers do, unless [wholeReferer].
     */
    class Headers(
        val label: String, val userAgent: String?, val referer: String?, val cookie: (String) -> String?,
        val sent: Map<String, String> = emptyMap(), val sentTo: String? = null,
        val wholeReferer: Boolean = false, val sendOrigin: Boolean = true,
        val jar: java.net.CookieManager = newJar(),
    ) {
        internal fun refererFor(url: String): String? {
            val r = referer ?: return null
            val from = originOf(r)
            return when {
                wholeReferer || from == null || from == originOf(url) -> r
                r.startsWith("https:", true) && url.startsWith("http:", true) -> null
                else -> "$from/"
            }
        }
    }

    /** Who asked for something: the page's player (it was only read along), the page, or a blank page at the server's own address. */
    enum class How(val label: String) { PLAYER("플레이어가 받은 것"), PAGE("페이지가 받은 것"), SERVER("영상 서버 주소로 받은 것") }

    /** What came back, and the address it came from in the end. */
    class Got(val data: ByteArray, val url: String, val how: How = How.PLAYER, val at: Long = System.currentTimeMillis())

    /** The browser that played the video. Servers that turn the app itself away still answer it. */
    interface Browser {
        fun get(url: String, stopped: () -> Boolean): Got
    }

    /**
     * An address to download, and the ways to ask for it: as the app ([headers], the next when the site refuses
     * one), or through the page's [browser], which goes first with [browserFirst]. [seen]: a list as the page's player
     * got it, if it did ([stream]: that is what [url] is, whatever it looks like). [via]: where the address came from.
     * What was asked and answered is kept in [record], without the addresses' secret parts.
     */
    class Source(
        val url: String, val headers: List<Headers>, val via: String = "",
        val browser: Browser? = null, val browserFirst: Boolean = false,
        val stream: Boolean = isStream(url), val seen: (String) -> Got? = { null },
    ) {
        val record: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        /** It was a list of qualities, of which the best was taken: how tall that is said to be. */
        @Volatile var best: Streams.Variant? = null
            internal set
        /** This is where the file came from. */
        @Volatile var worked = false
            internal set
        /** The app was refused and the browser wasn't: next time the browser goes first. */
        @Volatile var browserHelped = false
            internal set
        /** The servers that refused the app. */
        val refusedBy: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }

    /** A server refused a piece of a stream, whoever asked: the other pieces needn't be tried. */
    private class PieceRefused(val host: String, message: String) : IOException(message)

    /** The server answered with an error. */
    private class HttpError(val code: Int, val host: String) : IOException("HTTP Error $code")

    /** Cookies the servers hand out on the way (with a redirect or a playlist, often needed for the pieces). */
    fun newJar() = java.net.CookieManager(null) { uri, c ->
        val d = c.domain?.trimStart('.')?.lowercase()
        val host = uri.host?.lowercase() ?: ""
        d == null || host == d || host.endsWith(".$d")
    }

    fun originOf(url: String): String? = Regex("""^https?://[^/?#]+""", RegexOption.IGNORE_CASE).find(url)?.value?.lowercase()
    fun hostOf(url: String): String = originOf(url)?.substringAfter("://")?.substringAfterLast('@')?.substringBefore(':') ?: ""
    fun pathOf(url: String): String = url.substringBefore('#').substringBefore('?').substringAfter("://").let { if ('/' in it) "/" + it.substringAfter('/') else "" }

    /** Cookie headers put together; a name in a later one replaces the same name before it. */
    fun mergeCookies(vararg headers: String?): String? {
        val all = LinkedHashMap<String, String>()
        headers.filterNotNull().flatMap { it.split(';') }.map { it.trim() }.filter { it.isNotEmpty() }.forEach { all[it.substringBefore('=')] = it }
        return all.values.joinToString("; ").ifEmpty { null }
    }

    /** The first of [sources] that works. Each keeps its pieces apart: two streams' pieces must never be mixed. */
    fun downloadFirst(
        ctx: Context, sources: List<Source>, dir: File, name: String,
        stopped: () -> Boolean, dead: MutableSet<String> = mutableSetOf(), onProgress: (Long, Long?, Float?, Double?) -> Unit,
    ): File {
        var first: Exception? = null
        // Servers that turned the app away: not asked by the app again for the same video at another address.
        val refusing = mutableSetOf<String>()
        for (s in sources) {
            val app = s.headers.map { it.label to (AppNet(it, stopped, s.record) as Net) }
            // Only streams: a whole file would have to fit into the page's memory.
            val browser = if (!s.stream) emptyList() else listOfNotNull(
                s.browser?.let { "브라우저로" to (BrowserNet(it, s.seen, stopped, s.record) as Net) },
            )
            s.record += "브라우저가 받은 목록: " + (s.seen(s.url)?.let { "있음 (${it.data.size}바이트)" } ?: "없음")
            val ways = if (s.browserFirst) browser + app else app.take(1) + browser + app.drop(1)
            var turnedAway = false
            var closed: String? = null
            for ((label, net) in ways) {
                // Other headers only help when it was the headers that were refused.
                if (net is AppNet && net !== app[0].second && !turnedAway) continue
                if (net is AppNet && !turnedAway && hostOf(s.url) in refusing) {
                    s.record += "건너뜀: $label - 이미 앱을 막은 서버"
                    continue
                }
                try {
                    val f = download(ctx, s.url, s.stream, net, File(dir, Integer.toHexString(s.url.hashCode())), name, s, stopped, dead, onProgress)
                    (net as? BrowserNet)?.finish()
                    s.record += "성공: $label"
                    s.worked = true
                    if (net is BrowserNet && !s.browserFirst) s.browserHelped = true
                    return f
                } catch (e: Stopped) {
                    throw e
                } catch (e: Exception) {
                    (net as? BrowserNet)?.finish()
                    Log.w(TAG, "direct download of ${s.url} failed", e)
                    s.record += "실패: $label - ${e.message}"
                    if (first == null) first = e
                    if (e is PieceRefused) closed = e.host
                    if (net is AppNet && refused(e)) {
                        turnedAway = true
                        if (e is HttpError) {
                            s.refusedBy += e.host
                            refusing += e.host
                        }
                    }
                }
            }
            // Every way of asking was tried there.
            closed?.let { dead += it }
        }
        throw first ?: IOException("nothing to download")
    }

    fun isStream(url: String) = Sniff.kind(url) == 2 || url.substringBefore('?').endsWith(".m3u8", true)

    private fun refused(e: Exception) = e.message?.let { "HTTP Error 401" in it || "HTTP Error 403" in it } == true

    /** A small text from [s], asked for like a download; null when it can't be read (a quick try, nothing is repeated). */
    private fun quickText(s: Source, limit: Int, headers: List<Headers> = s.headers): Got? {
        for (h in headers) {
            try {
                val c = open(s.url, h, quick = true)
                try {
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    c.inputStream.use { i ->
                        while (out.size() < limit) {
                            val n = i.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    return Got(out.toByteArray(), c.url.toString())
                } finally {
                    c.disconnect()
                }
            } catch (e: Exception) {
                if (!refused(e)) return null
            }
        }
        return null
    }

    /** A playlist's text (its addresses whole, also after a redirect), or null. */
    fun playlist(s: Source): String? {
        s.seen(s.url)?.let { g -> playlistOf(g, s.url)?.let { return it } }
        fun app(h: List<Headers>) = quickText(s, 2 shl 20, h)?.let { playlistOf(it, s.url) }
        fun browser() = try {
            s.browser?.get(s.url) { false }?.let { playlistOf(it, s.url) }
        } catch (_: Exception) {
            null
        }
        return if (s.browserFirst) browser() ?: app(s.headers) else app(s.headers.take(1)) ?: browser() ?: app(s.headers.drop(1))
    }

    /** Data a page's script would fetch, or null. */
    fun data(s: Source): String? = quickText(s, 4 shl 20)?.data?.toString(Charsets.UTF_8)

    /**
     * A site's own address often only points to a list on another server, and the names in that list belong there:
     * looked for on the site instead, every piece is refused.
     */
    private fun playlistOf(got: Got, asked: String): String? {
        val t = got.data.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n')
        if (!t.startsWith("#EXTM3U")) return null
        return if (got.url == asked) t else Streams.absolute(t, got.url)
    }

    /** [onProgress]: bytes so far, total bytes (estimated for streams), share done, bytes per second. */
    fun download(
        ctx: Context, url: String, h: Headers, dir: File, name: String,
        stopped: () -> Boolean, onProgress: (Long, Long?, Float?, Double?) -> Unit,
    ): File = download(ctx, url, isStream(url), AppNet(h, stopped, mutableListOf()), dir, name, null, stopped, emptySet(), onProgress)

    private fun download(
        ctx: Context, url: String, stream: Boolean, net: Net, dir: File, name: String, source: Source?,
        stopped: () -> Boolean, dead: Set<String>, onProgress: (Long, Long?, Float?, Double?) -> Unit,
    ): File {
        dir.mkdirs()
        val safe = Engine.outputName(name).replace("%%", "%")
        if (stream) return hls(ctx, url, net, dir, safe, source, stopped, dead, onProgress)
        return file(url, (net as AppNet).h, dir, safe, source?.record, stopped, onProgress)
    }

    /** How the bytes of a stream are fetched. */
    private interface Net {
        /** A playlist: every answer goes into the record. */
        fun list(url: String): Got
        fun bytes(url: String, counted: AtomicLong? = null): ByteArray
    }

    /** By the app itself. */
    private class AppNet(val h: Headers, val stopped: () -> Boolean, val record: MutableList<String>) : Net {
        override fun list(url: String) = get(url, h, stopped, record = record)
        override fun bytes(url: String, counted: AtomicLong?) = get(url, h, stopped, counted).data
    }

    /** By the page's browser. */
    private class BrowserNet(val b: Browser, val seen: (String) -> Got?, val stopped: () -> Boolean, val record: MutableList<String>) : Net {
        private val counts = ConcurrentHashMap<How, AtomicInteger>()
        private val missing: MutableSet<String> = ConcurrentHashMap.newKeySet()

        override fun list(url: String): Got {
            val had = seen(url)
            // What the player got a moment ago needs no second request (some lists can only be asked for once).
            if (had != null && System.currentTimeMillis() - had.at < FRESH_MS) return used(had, url)
            return try {
                b.get(url, stopped).also { note("200", it.url, "${it.data.size}바이트, ${it.how.label}") }
            } catch (e: Stopped) {
                throw e
            } catch (e: Exception) {
                note("실패", url, e.message ?: "")
                had?.let { used(it, url) } ?: throw e
            }
        }

        private fun used(g: Got, url: String) = g.also { note("플레이어가 받은 목록 사용", url, "${it.data.size}바이트") }

        private fun note(what: String, url: String, more: String) {
            if (record.size < 60) record += "[브라우저] $what ${hostOf(url)}${pathOf(url)} ($more)"
        }

        /** The pieces in one line: who received how many, and which could not be had. */
        fun finish() {
            if (counts.isEmpty() && missing.isEmpty()) return
            record += "[브라우저] 조각: " + How.entries.joinToString(" · ") { "${it.label} ${counts[it]?.get() ?: 0}개" } + " · 못 받은 것 ${missing.size}개" +
                (missing.firstOrNull()?.let { " (예: $it)" } ?: "")
        }

        override fun bytes(url: String, counted: AtomicLong?): ByteArray {
            var last: Exception? = null
            for (attempt in 0 until 3) {
                if (stopped()) throw Stopped()
                try {
                    val g = b.get(url, stopped)
                    counts.computeIfAbsent(g.how) { AtomicInteger() }.incrementAndGet()
                    counted?.addAndGet(g.data.size.toLong())
                    return g.data
                } catch (e: Stopped) {
                    throw e
                } catch (e: Exception) {
                    last = e
                    if (refused(e)) break
                    Thread.sleep(700L * (attempt + 1))
                }
            }
            missing += hostOf(url) + pathOf(url)
            throw last ?: IOException("download failed")
        }
    }

    /** How long a list the player got can be used as it is: the addresses in it often stop working after a while. */
    private const val FRESH_MS = 5 * 60_000L

    /**
     * Where the site itself sends [url] on to, or null when it doesn't. The page can't see that, and the server it
     * leads to isn't asked.
     */
    fun movedTo(url: String, h: Headers): String? {
        var current = url
        repeat(5) {
            val c = try { connect(current, h, null, quick = true).first } catch (_: Exception) { return null }
            val to = try {
                if (c.responseCode !in 300..399) return null
                try { h.jar.put(java.net.URI(current), c.headerFields) } catch (_: Exception) {}
                c.getHeaderField("Location")?.let { URL(URL(current), it).toString() } ?: return null
            } catch (_: Exception) {
                return null
            } finally {
                c.disconnect()
            }
            if (originOf(to) != originOf(current)) return to
            current = to
        }
        return null
    }

    /** Headers the connection makes itself, or that are worked out anew for every address. */
    private val ownHeaders = setOf(
        "referer", "origin", "cookie", "range", "host", "connection", "accept-encoding", "content-length", "content-type",
        "if-none-match", "if-modified-since", "if-range", "cache-control", "pragma",
    )

    /** One request for [url], without following it anywhere, and how many cookies go with it. */
    private fun connect(url: String, h: Headers, range: Long?, quick: Boolean): Pair<HttpURLConnection, Int> {
        val uri = try { java.net.URI(url) } catch (_: Exception) { null }
        val given = uri?.let { u -> try { h.jar.get(u, emptyMap())["Cookie"]?.joinToString("; ") } catch (_: Exception) { null } }
        val cookies = mergeCookies(h.cookie(url), given)
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = if (quick) 5_000 else 15_000
            readTimeout = if (quick) 6_000 else 30_000
            instanceFollowRedirects = false
            setRequestProperty("Accept", "*/*")
            setRequestProperty("Accept-Language", "ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7")
            h.userAgent?.let { setRequestProperty("User-Agent", it) }
            // What the browser sent, as it was. What the page's player adds itself (a token) only goes where it went before.
            val sameHost = h.sentTo != null && hostOf(h.sentTo) == hostOf(url)
            h.sent.forEach { (k, v) ->
                val n = k.lowercase()
                if (n !in ownHeaders && (sameHost || (n != "authorization" && !n.startsWith("x-")))) setRequestProperty(k, v)
            }
            h.refererFor(url)?.let { setRequestProperty("Referer", it) }
            // A player's script asks another site for the video in the name of the page's site.
            val origin = h.referer?.let(::originOf)
            if (h.sendOrigin && origin != null && origin != originOf(url)) setRequestProperty("Origin", origin)
            cookies?.let { setRequestProperty("Cookie", it) }
            range?.let { setRequestProperty("Range", "bytes=$it-") }
        }
        return c to (cookies?.count { it == ';' }?.plus(1) ?: 0)
    }

    /** [record]: gets a line for every answer. */
    private fun open(url: String, h: Headers, range: Long? = null, quick: Boolean = false, record: MutableList<String>? = null): HttpURLConnection {
        var current = url
        repeat(8) {
            val uri = try { java.net.URI(current) } catch (_: Exception) { null }
            val (c, cookies) = connect(current, h, range, quick)
            val code = c.responseCode
            if (uri != null) try { h.jar.put(uri, c.headerFields) } catch (_: Exception) {}
            if (record != null && record.size < 60) {
                record += "[앱] $code ${hostOf(current)}${pathOf(current)} (Referer ${h.refererFor(current)?.substringBefore('?') ?: "없음"}, 쿠키 ${cookies}개)"
            }
            if (code in 300..399) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc == null) throw IOException("HTTP $code")
                current = URL(URL(current), loc).toString()
                return@repeat
            }
            if (code !in 200..299) {
                c.disconnect()
                throw HttpError(code, hostOf(current))
            }
            return c
        }
        throw IOException("too many redirects")
    }

    private fun get(url: String, h: Headers, stopped: () -> Boolean, counted: AtomicLong? = null, record: MutableList<String>? = null): Got {
        var last: Exception? = null
        for (attempt in 0 until 4) {
            if (stopped()) throw Stopped()
            try {
                val c = open(url, h, record = record)
                try {
                    val out = java.io.ByteArrayOutputStream(maxOf(c.contentLength, 64 * 1024))
                    val buf = ByteArray(64 * 1024)
                    c.inputStream.use { s ->
                        while (true) {
                            val n = s.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            counted?.addAndGet(n.toLong())
                            if (stopped()) throw Stopped()
                        }
                    }
                    return Got(out.toByteArray(), c.url.toString())
                } finally {
                    c.disconnect()
                }
            } catch (e: Stopped) {
                throw e
            } catch (e: Exception) {
                last = e
                // Refused: there are other ways to ask, the same one again won't help.
                if (refused(e)) break
                // 404 won't get better by asking again right away.
                if (e.message?.contains("HTTP Error 4") == true && attempt >= 1) break
                Thread.sleep(800L * (attempt + 1))
            }
        }
        throw last ?: IOException("download failed")
    }

    private fun text(url: String, net: Net): String = playlistOf(net.list(url), url) ?: throw IOException("not a stream playlist")

    /** One stream of pieces (the video, or its sound when that comes separately) and where its pieces are kept. */
    private class Track(val segments: List<Streams.Segment>, val parts: File, val joined: File, val jumps: Boolean) {
        fun file(i: Int) = File(parts, "%05d.bin".format(i))
        fun ok(i: Int) = File(parts, "%05d.ok".format(i))
        val map get() = segments.first().map
    }

    private fun track(playlist: String, url: String, dir: File, name: String): Track {
        val media = Streams.media(playlist, url)
        media.unsupported?.let { throw Unsupported(it) }
        if (media.segments.isEmpty()) throw IOException("empty stream")
        return Track(
            media.segments, File(dir, name).apply { mkdirs() }, File(dir, "$name.joined"),
            jumps = playlist.contains("#EXT-X-DISCONTINUITY", ignoreCase = true),
        )
    }

    private fun hls(
        ctx: Context, url: String, net: Net, dir: File, name: String, source: Source?,
        stopped: () -> Boolean, dead: Set<String>, onProgress: (Long, Long?, Float?, Double?) -> Unit,
    ): File {
        var mediaUrl = url
        var playlist = text(url, net)
        val variants = Streams.parse(playlist, url).variants
        val best = Streams.best(variants)
        if (best != null) {
            source?.best = best
            source?.record?.add("사이트가 준 화질: " + variants.joinToString(", ") { "${it.height ?: "?"}p ${it.bandwidth / 1000}kbps" }.take(300) + " / 고른 것: ${best.height ?: "?"}p ${best.bandwidth / 1000}kbps")
            mediaUrl = best.url
            playlist = text(mediaUrl, net)
        }
        val video = track(playlist, mediaUrl, dir, "parts")
        val audio = best?.audio?.takeIf { it != mediaUrl }?.let { track(text(it, net), it, dir, "parts-audio") }
        val tracks = listOfNotNull(video, audio)
        // Side by side, so the size estimate holds from the start.
        val pieces = tracks.flatMap { t -> t.segments.indices.map { t to it } }.sortedBy { it.second }
        hostOf(video.segments.first().url).let { if (it in dead) throw IOException("이미 모든 방법을 막은 영상 서버라 다시 묻지 않음: $it") }

        val keys = ConcurrentHashMap<String, ByteArray>()
        val done = AtomicInteger(pieces.count { (t, i) -> t.ok(i).exists() })
        val got = AtomicLong(0)
        val started = System.currentTimeMillis()
        val broken = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val pool = Executors.newFixedThreadPool(6)
        val futures = mutableListOf<Future<*>>()
        fun fail(e: Throwable): Nothing {
            if (stopped()) throw Stopped()
            val host = hostOf(pieces[0].first.segments[0].url)
            source?.record?.add("조각을 받다가 멈춤 (${done.get()}/${pieces.size}, $host): ${e.message}")
            throw if (e is Exception && refused(e)) PieceRefused(host, e.message ?: "") else e
        }
        try {
            // One piece goes ahead of the others: where that is refused, the rest is not asked for. One from the middle,
            // as some servers give every piece only once, and the player has had the first ones.
            val left = pieces.filterNot { (t, i) -> t.ok(i).exists() }
            val scout = left.getOrNull(left.size / 2)?.takeIf { left.size > 8 }
            val clear = java.util.concurrent.CountDownLatch(if (scout == null) 0 else 1)
            (listOfNotNull(scout) + left.filter { it !== scout }).forEach { p ->
                val (t, i) = p
                val seg = t.segments[i]
                futures += pool.submit {
                    if (p !== scout) clear.await()
                    if (broken.get() != null) return@submit
                    try {
                        var data = net.bytes(seg.url, got)
                        seg.key?.let { k ->
                            val key = keys.getOrPut(k.uri ?: throw Unsupported("key without address")) { net.bytes(k.uri) }
                            val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
                            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(Streams.iv(k, seg.sequence)))
                            data = c.doFinal(data)
                        }
                        t.file(i).writeBytes(data)
                        t.ok(i).createNewFile()
                        done.incrementAndGet()
                    } catch (e: Exception) {
                        broken.compareAndSet(null, e)
                    } finally {
                        if (p === scout) clear.countDown()
                    }
                }
            }
            // Report progress while the pieces come in.
            while (futures.any { !it.isDone }) {
                if (stopped()) throw Stopped()
                // One piece that can't be had is enough: don't go through all the others first.
                broken.get()?.let { fail(it) }
                report(done.get(), pieces.size, got.get(), started, onProgress)
                Thread.sleep(500)
            }
            broken.get()?.let { fail(it) }
        } finally {
            pool.shutdownNow()
        }
        report(done.get(), pieces.size, got.get(), started, onProgress)

        // Put the pieces together (fMP4 streams start with their init piece), then make a real MP4 of it.
        tracks.forEach { t ->
            t.joined.outputStream().buffered(1 shl 20).use { out ->
                t.map?.let { out.write(net.bytes(it)) }
                t.segments.indices.forEach { i -> t.file(i).inputStream().use { it.copyTo(out, 1 shl 20) } }
            }
        }
        val result = File(dir, "$name.mp4")
        val made = if (audio == null) Engine.remux(ctx, video.joined, result, forceTs = video.map == null)
        else {
            val plainAudio = audio.map == null && isPlainAudio(audio.joined)
            Engine.remux(
                ctx, video.joined, result, forceTs = video.map == null,
                audio = audio.joined, audioTs = audio.map == null && !plainAudio,
                // Sound in a plain audio file has no clock of its own, and one that jumps can't be trusted.
                sameClock = !plainAudio && (video.map == null) == (audio.map == null) && !video.jumps && !audio.jumps,
            )
        }
        if (!made) throw IOException("could not make an MP4 of the stream")
        tracks.forEach { t ->
            t.joined.delete()
            t.parts.deleteRecursively()
        }
        return result
    }

    /** Sound pieces can be plain AAC, MP3 or AC-3 instead of MPEG-TS (told by their first bytes). */
    private fun isPlainAudio(f: File): Boolean {
        val head = ByteArray(3)
        if (f.inputStream().use { it.read(head) } < 3) return false
        val (a, b) = head[0].toInt() and 0xFF to (head[1].toInt() and 0xFF)
        return String(head, Charsets.ISO_8859_1) == "ID3" || (a == 0xFF && b >= 0xE0) || (a == 0x0B && b == 0x77)
    }

    private fun report(done: Int, total: Int, bytes: Long, started: Long, onProgress: (Long, Long?, Float?, Double?) -> Unit) {
        val secs = (System.currentTimeMillis() - started) / 1000.0
        val estimate = if (done > 0) bytes * total / done else null
        onProgress(bytes, estimate, done.toFloat() / total, if (secs > 0.5) bytes / secs else null)
    }

    private fun file(
        url: String, h: Headers, dir: File, name: String, record: MutableList<String>?,
        stopped: () -> Boolean, onProgress: (Long, Long?, Float?, Double?) -> Unit,
    ): File {
        val ext = url.substringBefore('?').substringAfterLast('.', "mp4").lowercase().takeIf { it.length in 2..4 } ?: "mp4"
        val part = File(dir, "$name.$ext.part")
        val have = if (part.exists()) part.length() else 0L
        val c = open(url, h, range = have.takeIf { it > 0 }, record = record)
        try {
            if (c.contentType?.startsWith("text/html", ignoreCase = true) == true) throw IOException("a web page, not a video")
            val resumed = c.responseCode == 206
            val total = c.contentLengthLong.takeIf { it > 0 }?.let { if (resumed) it + have else it }
            var count = if (resumed) have else 0L
            val started = System.currentTimeMillis()
            var lastReport = 0L
            java.io.FileOutputStream(part, resumed).buffered(1 shl 20).use { out ->
                c.inputStream.use { s ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        if (stopped()) throw Stopped()
                        val n = s.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        count += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport > 500) {
                            lastReport = now
                            val secs = (now - started) / 1000.0
                            onProgress(count, total, total?.let { count.toFloat() / it }, if (secs > 0.5) (count - (if (resumed) have else 0)) / secs else null)
                        }
                    }
                }
            }
            if (total != null && part.length() < total) throw IOException("download cut short")
            if (part.length() == 0L) throw IOException("the file is empty")
        } finally {
            c.disconnect()
        }
        val result = File(dir, "$name.$ext")
        result.delete()
        if (!part.renameTo(result)) throw IOException("could not finish the file")
        Log.i(TAG, "direct download done: ${result.length()} bytes")
        return result
    }
}
