package io.github.apostolichiro.videodl.engine

import org.json.JSONObject

/** What a page answers when the app asks it to fetch something ([PageStreams.HOOK]). */
object LineMessage {
    /**
     * [status]: the server's answer, or 0 when there was none ([error] says why). [url]: where it came from in the end.
     * [kept]: the page's own player had received it. [itself]: the browser plays the video by itself, without a script.
     */
    class Reply(
        val id: Int, val status: Int, val url: String, val error: String?, val data: ByteArray,
        val kept: Boolean = false, val itself: Boolean = false,
    )

    /** The size of the description (4 bytes), the description (JSON), then the bytes themselves. */
    fun read(message: ByteArray): Reply? {
        if (message.size < 4) return null
        val n = ((message[0].toInt() and 0xFF) shl 24) or ((message[1].toInt() and 0xFF) shl 16) or
            ((message[2].toInt() and 0xFF) shl 8) or (message[3].toInt() and 0xFF)
        if (n < 2 || n > message.size - 4) return null
        return try {
            of(JSONObject(String(message, 4, n, Charsets.UTF_8)), message.copyOfRange(4 + n, message.size))
        } catch (_: Exception) {
            null
        }
    }

    fun of(o: JSONObject, data: ByteArray) = Reply(o.getInt("id"), o.optInt("status"), o.optString("url"), o.optString("error").ifEmpty { null }, data, o.optInt("kept") == 1, o.optInt("itself") == 1)
}
