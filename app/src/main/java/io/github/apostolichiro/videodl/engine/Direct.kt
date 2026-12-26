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

    /**
     * An address to download, and the ways to ask for it (the next when the site refuses one). [via]: where the
     * address came from. What was asked and answered is kept in [record], without the addresses' secret parts.
     */
    class Source(val url: String, val headers: List<Headers>, val via: String = "") {
        val record: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    }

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
        stopped: () -> Boolean, onProgress: (Long, Long?, Float?, Double?) -> Unit,
    ): File {
        var first: Exception? = null
        for (s in sources) for (h in s.headers) {
            try {
                return download(ctx, s.url, h, File(dir, Integer.toHexString(s.url.hashCode())), name, s.record, stopped, onProgress)
                    .also { s.record += "성공: ${h.label}" }
            } catch (e: Stopped) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "direct download of ${s.url} failed", e)
                s.record += "실패: ${h.label} - ${e.message}"
                if (first == null) first = e
                if (!refused(e)) break
            }
        }
        throw first ?: IOException("nothing to download")
    }

    private fun refused(e: Exception) = e.message?.let { "HTTP Error 401" in it || "HTTP Error 403" in it } == true

    /** A small text from [s], asked for like a download; null when it can't be read (a quick try, nothing is repeated). */
    private fun quickText(s: Source, limit: Int): Got? {
        for (h in s.headers) {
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
    fun playlist(s: Source): String? = quickText(s, 2 shl 20)?.let { playlistOf(it, s.url) }

    /** Data a page's script would fetch, or null. */
    fun data(s: Source): String? = quickText(s, 4 shl 20)?.data?.toString(Charsets.UTF_8)

    /** What came back, and the address it came from in the end. */
    private class Got(val data: ByteArray, val url: String)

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
        ctx: Context, url: String, h: Headers, dir: File, name: String, record: MutableList<String>? = null,
        stopped: () -> Boolean, onProgress: (Long, Long?, Float?, Double?) -> Unit,
    ): File {
        dir.mkdirs()
        val safe = Engine.outputName(name).replace("%%", "%")
        val isStream = Sniff.kind(url) == 2 || url.substringBefore('?').endsWith(".m3u8", true)
        return if (isStream) hls(ctx, url, h, dir, safe, record, stopped, onProgress) else file(url, h, dir, safe, record, stopped, onProgress)
    }

    /** Headers the connection makes itself, or that are worked out anew for every address. */
    private val ownHeaders = setOf(
        "referer", "origin", "cookie", "range", "host", "connection", "accept-encoding", "content-length", "content-type",
        "if-none-match", "if-modified-since", "if-range", "cache-control", "pragma",
    )

    /** [record]: gets a line for every answer. */
    private fun open(url: String, h: Headers, range: Long? = null, quick: Boolean = false, record: MutableList<String>? = null): HttpURLConnection {
        var current = url
        repeat(8) {
            val uri = try { java.net.URI(current) } catch (_: Exception) { null }
            val referer = h.refererFor(current)
            val given = uri?.let { u -> try { h.jar.get(u, emptyMap())["Cookie"]?.joinToString("; ") } catch (_: Exception) { null } }
            val cookies = mergeCookies(h.cookie(current), given)
            val c = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = if (quick) 5_000 else 15_000
                readTimeout = if (quick) 6_000 else 30_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Language", "ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7")
                h.userAgent?.let { setRequestProperty("User-Agent", it) }
                // What the browser sent, as it was. What the page's player adds itself (a token) only goes where it went before.
                val sameHost = h.sentTo != null && hostOf(h.sentTo) == hostOf(current)
                h.sent.forEach { (k, v) ->
                    val n = k.lowercase()
                    if (n !in ownHeaders && (sameHost || (n != "authorization" && !n.startsWith("x-")))) setRequestProperty(k, v)
                }
                referer?.let { setRequestProperty("Referer", it) }
                // A player's script asks another site for the video in the name of the page's site.
                val origin = h.referer?.let(::originOf)
                if (h.sendOrigin && origin != null && origin != originOf(current)) setRequestProperty("Origin", origin)
                cookies?.let { setRequestProperty("Cookie", it) }
                range?.let { setRequestProperty("Range", "bytes=$it-") }
            }
            val code = c.responseCode
            if (uri != null) try { h.jar.put(uri, c.headerFields) } catch (_: Exception) {}
            if (record != null && record.size < 60) {
                record += "$code ${hostOf(current)}${pathOf(current)} (Referer ${referer?.substringBefore('?') ?: "없음"}, 쿠키 ${cookies?.count { it == ';' }?.plus(1) ?: 0}개)"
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
                throw IOException("HTTP Error $code")
            }
            return c
        }
        throw IOException("too many redirects")
    }

    private fun bytes(url: String, h: Headers, stopped: () -> Boolean, counted: AtomicLong? = null): ByteArray = get(url, h, stopped, counted).data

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
                // A refused playlist is asked for another way instead.
                if (record != null && refused(e)) break
                // 403/404 won't get better by asking again right away.
                if (e.message?.contains("HTTP Error 4") == true && attempt >= 1) break
                Thread.sleep(800L * (attempt + 1))
            }
        }
        throw last ?: IOException("download failed")
    }

    private fun text(url: String, h: Headers, record: MutableList<String>?, stopped: () -> Boolean): String =
        playlistOf(get(url, h, stopped, record = record ?: mutableListOf()), url) ?: throw IOException("not a stream playlist")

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
        ctx: Context, url: String, h: Headers, dir: File, name: String, record: MutableList<String>?,
        stopped: () -> Boolean, onProgress: (Long, Long?, Float?, Double?) -> Unit,
    ): File {
        var mediaUrl = url
        var playlist = text(url, h, record, stopped)
        val best = Streams.best(Streams.parse(playlist, url).variants)
        if (best != null) {
            mediaUrl = best.url
            playlist = text(mediaUrl, h, record, stopped)
        }
        val video = track(playlist, mediaUrl, dir, "parts")
        val audio = best?.audio?.takeIf { it != mediaUrl }?.let { track(text(it, h, record, stopped), it, dir, "parts-audio") }
        val tracks = listOfNotNull(video, audio)
        // Side by side, so the size estimate holds from the start.
        val pieces = tracks.flatMap { t -> t.segments.indices.map { t to it } }.sortedBy { it.second }

        val keys = ConcurrentHashMap<String, ByteArray>()
        val done = AtomicInteger(pieces.count { (t, i) -> t.ok(i).exists() })
        val got = AtomicLong(0)
        val started = System.currentTimeMillis()
        val pool = Executors.newFixedThreadPool(6)
        val futures = mutableListOf<Future<*>>()
        try {
            pieces.forEach { (t, i) ->
                if (t.ok(i).exists()) return@forEach
                val seg = t.segments[i]
                futures += pool.submit {
                    var data = bytes(seg.url, h, stopped, got)
                    seg.key?.let { k ->
                        val key = keys.getOrPut(k.uri ?: throw Unsupported("key without address")) { bytes(k.uri, h, stopped) }
                        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
                        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(Streams.iv(k, seg.sequence)))
                        data = c.doFinal(data)
                    }
                    t.file(i).writeBytes(data)
                    t.ok(i).createNewFile()
                    done.incrementAndGet()
                }
            }
            // Report progress while the pieces come in.
            while (futures.any { !it.isDone }) {
                if (stopped()) throw Stopped()
                report(done.get(), pieces.size, got.get(), started, onProgress)
                Thread.sleep(500)
            }
            futures.forEach { f ->
                try {
                    f.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    record?.add("조각을 받다가 멈춤 (${done.get()}/${pieces.size}, ${hostOf(pieces[0].first.segments[0].url)}): ${e.cause?.message}")
                    throw e.cause ?: e
                }
            }
        } finally {
            pool.shutdownNow()
        }
        report(done.get(), pieces.size, got.get(), started, onProgress)

        // Put the pieces together (fMP4 streams start with their init piece), then make a real MP4 of it.
        tracks.forEach { t ->
            t.joined.outputStream().buffered(1 shl 20).use { out ->
                t.map?.let { out.write(bytes(it, h, stopped)) }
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
