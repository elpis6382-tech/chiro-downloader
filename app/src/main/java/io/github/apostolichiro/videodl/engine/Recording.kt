package io.github.apostolichiro.videodl.engine

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * Puts together what a page's player handed the browser to play ([PageStreams.HOOK] writes it down). Every track
 * comes as fragmented MP4: an init part (ftyp+moov), then fragments (moof+mdat) that each say where they belong.
 * After the video was moved around they come in any order and some come twice, so they are sorted by their own time.
 */
class Recording(private val dir: File) {
    /** The video is copy-protected. */
    class Protected : IOException("DRM")

    private class Fragment(val start: Double, val end: Double, val at: Long, val size: Int)

    /** Fragments that belong to the same init part; another quality has another one. */
    private inner class Group(val init: ByteArray, val scales: Map<Long, Long>, val defaults: Map<Long, Long>, val height: Int) {
        val fragments = mutableListOf<Fragment>()

        /** In order, without the ones whose time is already covered. */
        fun inOrder(): List<Fragment> {
            val out = mutableListOf<Fragment>()
            for (f in fragments.sortedWith(compareBy<Fragment> { it.start }.thenByDescending { it.end })) {
                val before = out.lastOrNull()
                if (before == null || f.start >= before.end - 0.005 || f.end > before.end + SAME) out += f
            }
            return out
        }

        /** Up to where it is complete, from the start of the video. */
        fun edge(): Double {
            var end = 0.0
            for ((i, f) in inOrder().withIndex()) {
                if (f.start > end + if (i > 0) GAP else if (startsLate) Double.MAX_VALUE else FIRST) break
                end = maxOf(end, f.end)
            }
            return end
        }
    }

    inner class Track(val mime: String, index: Int) {
        val isVideo = mime.startsWith("video/", ignoreCase = true)
        private val store = File(dir, "track$index.parts")
        private val out = RandomAccessFile(store, "rw").apply { setLength(0) }
        private var pending = ByteArray(0)
        private var ftyp = ByteArray(0)
        private var moof: ByteArray? = null
        private val groups = LinkedHashMap<Int, Group>()
        private var current: Group? = null

        /** The best quality there is something of. */
        private val best get() = groups.values.maxWithOrNull(compareBy<Group> { it.height }.thenBy { it.edge() })
        val height get() = best?.height ?: 0
        val qualities get() = groups.size
        val edge get() = best?.edge() ?: 0.0
        internal val used get() = best?.inOrder()?.sumOf { it.size.toLong() } ?: 0L
        /** Where its last fragment ends, whatever is missing before it. */
        val last get() = best?.fragments?.maxOfOrNull { it.end } ?: 0.0

        /** The player started over in the middle of a part: what came of it is void. */
        internal fun cut() {
            pending = ByteArray(0)
            moof = null
        }

        internal fun add(bytes: ByteArray, from: Int, size: Int, offset: Double) {
            var data = bytes
            var at = from
            var end = from + size
            if (pending.isNotEmpty()) {
                data = pending + bytes.copyOfRange(from, end)
                at = 0
                end = data.size
                pending = ByteArray(0)
            }
            while (end - at >= 8) {
                var head = 8
                var n = u32(data, at)
                val type = String(data, at + 4, 4, Charsets.ISO_8859_1)
                if (type.any { it !in ' '..'~' }) throw IOException("the player's data is not MP4 ($mime)")
                if (n == 1L) {
                    if (end - at < 16) break
                    head = 16
                    n = u64(data, at + 8)
                }
                if (n < head || n > MAX_BOX) throw IOException("the player's data is not MP4 ($mime)")
                if (end - at < n) break
                box(type, data.copyOfRange(at, at + n.toInt()), offset)
                at += n.toInt()
            }
            if (at < end) pending = data.copyOfRange(at, end)
        }

        private fun box(type: String, b: ByteArray, offset: Double) {
            when (type) {
                "ftyp" -> ftyp = b
                "moov" -> {
                    val init = ftyp + b
                    current = groups.getOrPut(init.contentHashCode()) { readInit(init, b) }
                }
                "moof" -> moof = b
                "mdat" -> {
                    val m = moof ?: return
                    val g = current ?: return
                    moof = null
                    val (start, end) = place(m, g, offset)
                    val at = out.length()
                    out.seek(at)
                    out.write(m)
                    out.write(b)
                    g.fragments += Fragment(start, end, at, m.size + b.size)
                }
            }
        }

        /** A plain MP4 (still in fragments) of the best quality. */
        fun write(to: File) {
            val g = best ?: throw IOException("nothing recorded")
            to.outputStream().buffered(1 shl 20).use { o ->
                o.write(g.init)
                for (f in g.inOrder()) copy(f, o)
            }
        }

        private fun copy(f: Fragment, o: OutputStream) {
            val b = ByteArray(f.size)
            out.seek(f.at)
            out.readFully(b)
            o.write(b)
        }

        internal fun close() {
            try { out.close() } catch (_: Exception) {}
            store.delete()
        }
    }

    /** The player was at the very start and got nothing for it: one of the tracks begins later. */
    var startsLate = false

    private val tracks = LinkedHashMap<Int, Track>()
    val video get() = tracks.values.firstOrNull { it.isVideo }
    val audio get() = tracks.values.firstOrNull { !it.isVideo }
    var bytes = 0L
        private set

    // Which track of the page's player is which one here.
    private val now = mutableMapOf<Int, Track>()

    /** What comes next is from another player with the same video (the page was opened again): it goes on with that. */
    fun goOn() {
        now.clear()
        tracks.values.forEach { it.cut() }
    }

    /** Adds one answer of the page: [track, cut, -, -, offset (8 bytes), size (4)] and the bytes, again and again. Returns how many parts of each track it had. */
    fun add(message: ByteArray, mimes: List<String>): Map<Int, Int> {
        val seen = LinkedHashMap<Int, Int>()
        var at = 0
        while (at + 16 <= message.size) {
            val i = message[at].toInt() and 0xFF
            val cut = message[at + 1].toInt() != 0
            val offset = java.lang.Double.longBitsToDouble(u64(message, at + 4))
            val n = u32(message, at + 12).toInt()
            at += 16
            if (n < 0 || at + n > message.size) throw IOException("the page's answer is cut short")
            val t = now.getOrPut(i) {
                val mime = mimes.getOrElse(i) { "video/mp4" }
                tracks.values.firstOrNull { it !in now.values && it.isVideo == mime.startsWith("video/", ignoreCase = true) }
                    ?: Track(mime, tracks.size).also { tracks[tracks.size] = it }
            }
            if (cut) t.cut() else t.add(message, at, n, offset)
            at += n
            bytes += n
            seen[i] = (seen[i] ?: 0) + 1
        }
        return seen
    }

    /** How much of that ends up in the video. */
    val used: Long get() = tracks.values.sumOf { it.used }

    /** Up to where every one of [count] tracks is complete. */
    fun edge(count: Int): Double = if (tracks.size < count || tracks.isEmpty()) 0.0 else tracks.values.minOf { it.edge }

    /** Every one of [count] tracks has all of its [length] seconds. [ended]: the player has said that was all of it. */
    fun complete(count: Int, length: Double, ended: Boolean, slack: Double = 0.35): Boolean =
        count > 0 && tracks.size >= count && tracks.values.all { t ->
            t.edge > 0 && t.edge >= t.last - SAME && (t.edge >= length - slack || (ended && t.edge >= length - ENDED))
        }

    fun close() = tracks.values.forEach { it.close() }

    companion object {
        /** Times that close together are the same moment. */
        private const val SAME = 0.05
        /** What a player lets pass between two fragments, and before the first. */
        private const val GAP = 0.5
        private const val FIRST = 1.5
        /** Sound often ends a little before the picture (or the other way round). */
        private const val ENDED = 3.0
        private const val MAX_BOX = 512L shl 20

        private fun u32(b: ByteArray, i: Int): Long =
            ((b[i].toLong() and 0xFF) shl 24) or ((b[i + 1].toLong() and 0xFF) shl 16) or ((b[i + 2].toLong() and 0xFF) shl 8) or (b[i + 3].toLong() and 0xFF)

        private fun u64(b: ByteArray, i: Int): Long = (u32(b, i) shl 32) or u32(b, i + 4)

        private fun put(b: ByteArray, i: Int, v: Long, size: Int) {
            for (k in 0 until size) b[i + k] = (v shr (8 * (size - 1 - k))).toByte()
        }

        /** The boxes in b[from, to): name, where the content starts, where it ends. */
        private fun boxes(b: ByteArray, from: Int, to: Int): List<Triple<String, Int, Int>> {
            val out = mutableListOf<Triple<String, Int, Int>>()
            var at = from
            while (at + 8 <= to) {
                val n = u32(b, at)
                if (n < 8 || at + n > to) break
                out += Triple(String(b, at + 4, 4, Charsets.ISO_8859_1), at + 8, at + n.toInt())
                at += n.toInt()
            }
            return out
        }

        private fun List<Triple<String, Int, Int>>.named(name: String) = filter { it.first == name }

        private fun Recording.readInit(init: ByteArray, moov: ByteArray): Group {
            val scales = mutableMapOf<Long, Long>()
            val defaults = mutableMapOf<Long, Long>()
            var height = 0
            val top = boxes(moov, 8, moov.size)
            for ((_, a, z) in top.named("trak")) {
                val trak = boxes(moov, a, z)
                val tkhd = trak.named("tkhd").firstOrNull() ?: continue
                val id = u32(moov, tkhd.second + if (moov[tkhd.second].toInt() == 1) 20 else 12)
                val mdia = trak.named("mdia").firstOrNull()?.let { boxes(moov, it.second, it.third) } ?: continue
                mdia.named("mdhd").firstOrNull()?.let { scales[id] = u32(moov, it.second + if (moov[it.second].toInt() == 1) 20 else 12) }
                val stbl = mdia.named("minf").firstOrNull()?.let { boxes(moov, it.second, it.third) }
                    ?.named("stbl")?.firstOrNull()?.let { boxes(moov, it.second, it.third) }
                val stsd = stbl?.named("stsd")?.firstOrNull() ?: continue
                for ((type, at, end) in boxes(moov, stsd.second + 8, stsd.third)) {
                    if (type == "encv" || type == "enca") throw Protected()
                    // A picture's size: 24 bytes into its description.
                    if (mdia.named("hdlr").firstOrNull()?.let { String(moov, it.second + 8, 4, Charsets.ISO_8859_1) } == "vide" && end - at >= 28) {
                        height = maxOf(height, (u32(moov, at + 24) and 0xFFFF).toInt())
                    }
                }
            }
            top.named("mvex").firstOrNull()?.let { m ->
                for ((_, a, _) in boxes(moov, m.second, m.third).named("trex")) defaults[u32(moov, a + 4)] = u32(moov, a + 12)
            }
            return Group(init, scales, defaults, height)
        }

        /** When a fragment starts and ends (s). With an [offset] the player gave, its own time is changed to match. */
        private fun place(moof: ByteArray, g: Group, offset: Double): Pair<Double, Double> {
            var start = Double.MAX_VALUE
            var end = 0.0
            for ((_, a, z) in boxes(moof, 8, moof.size).named("traf")) {
                val traf = boxes(moof, a, z)
                val tfhd = traf.named("tfhd").firstOrNull() ?: continue
                val flags = u32(moof, tfhd.second) and 0xFFFFFF
                if (flags and 0x1 != 0L) throw IOException("fragments with fixed places in their file")
                val id = u32(moof, tfhd.second + 4)
                val scale = (g.scales[id] ?: g.scales.values.firstOrNull())?.takeIf { it > 0 } ?: continue
                val usual = if (flags and 0x8 != 0L) u32(moof, tfhd.second + 8 + if (flags and 0x2 != 0L) 4 else 0) else g.defaults[id] ?: 0
                val tfdt = traf.named("tfdt").firstOrNull()?.second ?: throw IOException("a fragment without a time")
                val size = if (moof[tfdt].toInt() == 1) 8 else 4
                var time = if (size == 8) u64(moof, tfdt + 4) else u32(moof, tfdt + 4)
                if (offset != 0.0) {
                    time = maxOf(0L, time + Math.round(offset * scale))
                    put(moof, tfdt + 4, time, size)
                }
                var long = 0L
                for ((_, at, _) in traf.named("trun")) {
                    val f = u32(moof, at) and 0xFFFFFF
                    val n = u32(moof, at + 4).toInt()
                    if (f and 0x100 == 0L) {
                        long += usual * n
                        continue
                    }
                    val each = 4 * java.lang.Long.bitCount(f and 0xF00)
                    var p = at + 8 + (if (f and 0x1 != 0L) 4 else 0) + if (f and 0x4 != 0L) 4 else 0
                    repeat(n) {
                        long += u32(moof, p)
                        p += each
                    }
                }
                start = minOf(start, time.toDouble() / scale)
                end = maxOf(end, (time + long).toDouble() / scale)
            }
            if (start == Double.MAX_VALUE) throw IOException("a fragment without a time")
            return start to end
        }
    }
}
