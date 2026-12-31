package io.github.apostolichiro.videodl

import io.github.apostolichiro.videodl.engine.Recording
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException

/** frag.mp4: 4 seconds of blue, 64x48, in four fragments of a second. */
class RecordingTest {
    @get:Rule val tmp = TemporaryFolder()

    private val whole = javaClass.getResourceAsStream("/frag.mp4")!!.readBytes()

    /** The file's boxes by name, in order. */
    private val boxes = buildList {
        var at = 0
        while (at < whole.size) {
            val n = java.nio.ByteBuffer.wrap(whole, at, 4).int
            add(String(whole, at + 4, 4) to whole.copyOfRange(at, at + n))
            at += n
        }
    }
    private val init = boxes.filter { it.first == "ftyp" || it.first == "moov" }.map { it.second }.reduce(ByteArray::plus)
    private val moofs = boxes.filter { it.first == "moof" }.map { it.second }
    private val mdats = boxes.filter { it.first == "mdat" }.map { it.second }
    private fun piece(i: Int) = moofs[i] + mdats[i]

    private fun part(bytes: ByteArray, track: Int = 0, offset: Double = 0.0, cut: Boolean = false) = ByteArrayOutputStream().also { b ->
        DataOutputStream(b).apply {
            writeByte(track); writeByte(if (cut) 1 else 0); writeShort(0); writeDouble(offset); writeInt(bytes.size); write(bytes)
        }
    }.toByteArray()

    private fun recording() = Recording(tmp.newFolder())
    private val video = listOf("video/mp4; codecs=\"avc1\"")

    private fun Recording.result() = tmp.newFile().also { this.video!!.write(it) }.readBytes()

    @Test
    fun putsFragmentsInOrderOnce() {
        val r = recording()
        val seen = r.add(part(init) + part(piece(2)) + part(piece(0)) + part(piece(0)), video)
        assertEquals(mapOf(0 to 4), seen)
        assertEquals(1.0, r.edge(1), 0.01)
        assertFalse(r.complete(1, 4.0, false))
        r.add(part(init) + part(piece(1)), video)
        assertEquals(3.0, r.edge(1), 0.01)
        r.add(part(piece(3)), video)
        assertTrue(r.complete(1, 4.0, false))
        assertEquals(48, r.video!!.height)
        assertEquals(1, r.video!!.qualities)
        assertArrayEquals(init + piece(0) + piece(1) + piece(2) + piece(3), r.result())
    }

    @Test
    fun goesOnWithAnotherPlayer() {
        val r = recording()
        val sound = "audio/mp4; codecs=\"mp4a\""
        r.add(part(init, 1) + part(piece(0), 1) + part(piece(1).copyOf(60), 1), listOf(sound) + video)
        assertEquals(1.0, r.video!!.edge, 0.01)
        // The page was opened again: half a part is void, and its tracks come in another order.
        r.goOn()
        r.add(part(init) + part(piece(1)) + part(piece(2)) + part(piece(3)), video + sound)
        assertEquals(4.0, r.video!!.edge, 0.01)
        assertArrayEquals(init + piece(0) + piece(1) + piece(2) + piece(3), r.result())
    }

    @Test
    fun readsPartsThatEndAnywhere() {
        val r = recording()
        val all = init + piece(0) + piece(1) + piece(2) + piece(3)
        all.toList().chunked(777).forEach { r.add(part(it.toByteArray()), video) }
        assertTrue(r.complete(1, 4.0, false))
        assertArrayEquals(all, r.result())
    }

    @Test
    fun forgetsAPartThePlayerGaveUp() {
        val r = recording()
        r.add(part(init) + part(piece(0).copyOf(100)) + part(ByteArray(0), cut = true) + part(piece(0)), video)
        assertEquals(1.0, r.edge(1), 0.01)
    }

    @Test
    fun movesFragmentsToWhereThePlayerPutThem() {
        val r = recording()
        // The second period of a video starts over at zero, and the player adds what came before.
        r.add(part(init) + part(piece(0)) + part(piece(0), offset = 1.0), video)
        assertEquals(2.0, r.edge(1), 0.01)
    }

    @Test
    fun waitsForEveryTrackAndKnowsALateStart() {
        val r = recording()
        r.add(part(init) + part(piece(2)) + part(piece(3)), video)
        assertEquals(0.0, r.edge(1), 0.01)
        assertEquals(0.0, r.edge(2), 0.01)
        r.startsLate = true
        assertTrue(r.complete(1, 4.0, false))
        assertFalse(r.complete(2, 4.0, true))
    }

    @Test
    fun leavesProtectedVideosAlone() {
        val locked = init.copyOf()
        val at = String(locked, Charsets.ISO_8859_1).indexOf("avc1", String(locked, Charsets.ISO_8859_1).indexOf("stsd"))
        "encv".toByteArray().copyInto(locked, at)
        assertThrows(Recording.Protected::class.java) { recording().add(part(locked), video) }
        assertThrows(IOException::class.java) { recording().add(part(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 1, 2, 3, 4, 5)), listOf("video/webm")) }
    }
}
