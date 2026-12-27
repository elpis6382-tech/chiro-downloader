package io.github.apostolichiro.videodl

import android.content.Context
import io.github.apostolichiro.videodl.engine.Engine
import io.github.apostolichiro.videodl.engine.Feed
import io.github.apostolichiro.videodl.engine.Links
import io.github.apostolichiro.videodl.engine.Quality
import io.github.apostolichiro.videodl.engine.Titles

/** Adding downloads. The same video is never downloaded twice (every way in goes through [duplicateOf]). */
object Downloads {
    /**
     * A download of the same video (and the same kind: video, or sound only) that is finished with its
     * file still on the phone, or still going. Pages and the streams the browser saw them play count as the same.
     * In a feed ([video] says which of its videos) only the video itself does, never the page; [streams]: its addresses.
     */
    fun duplicateOf(
        ctx: Context, url: String, quality: Quality, origin: Origin = Origin.LINK, page: String? = null,
        video: String? = null, streams: List<String> = emptyList(),
    ): Job? {
        val key = Links.normalize(url)
        val pageKey = page?.let { Links.normalize(it) }
        return Store.jobs.value.firstOrNull { j ->
            if (j.quality.audioOnly != quality.audioOnly) return@firstOrNull false
            if (j.status == Status.FAILED || j.status == Status.CANCELLED) return@firstOrNull false
            val jobKey = Links.normalize(j.url)
            val same = if (video != null) sameVideo(j, video, streams) else jobKey == key ||
                // The page again, after one of its streams was downloaded...
                (origin != Origin.STREAM && j.origin == Origin.STREAM && j.referer?.let { Links.normalize(it) } == key) ||
                // ...or a stream of a page that was downloaded as a whole.
                (origin == Origin.STREAM && pageKey != null && j.origin != Origin.STREAM && j.origin != Origin.SITE && jobKey == pageKey)
            same && (j.status != Status.DONE || (j.files.isNotEmpty() && Saver.exists(ctx, j.files[0].uri)))
        }
    }

    /**
     * The video on [page] turns out to be called [name]: downloads from there that have no name of their own yet
     * get it, and so do their files.
     */
    fun nameLater(ctx: Context, page: String, name: String, video: String? = null) {
        val key = Links.normalize(page)
        for (j in Store.jobs.value) {
            if (j.origin != Origin.STREAM || j.referer?.let(Links::normalize) != key || Titles.clean(j.title) != null) continue
            if (j.video != null && j.video != video) continue
            Store.update(j.id, persist = true) { it.copy(title = name, pageTitle = name) }
            val f = j.files.singleOrNull()?.takeIf { j.status == Status.DONE } ?: continue
            val to = Engine.fileName(name) + "." + f.name.substringAfterLast('.', "mp4")
            Saver.rename(ctx, f.uri, to)?.let { Store.renameFile(j.id, f.uri, it) }
        }
    }

    /** Whether [j] is the video [video] of a feed. Downloads from before videos had identities are told by their streams. */
    private fun sameVideo(j: Job, video: String, streams: List<String>): Boolean {
        if (j.video == video) return true
        if (j.video != null && !Feed.onlyStream(j.video) && !Feed.onlyStream(video)) return false
        val keys = streams.map(Feed::mediaKey)
        // Its fallbacks don't count: in a feed those can be the next videos.
        return j.origin == Origin.STREAM && Feed.mediaKey(j.url) in keys
    }

    fun duplicateOf(ctx: Context, n: NewJob): Job? =
        duplicateOf(ctx, n.url, n.quality, n.origin, n.referer, n.video, if (n.video != null) listOf(n.url) else emptyList())

    /** Finished and still on the phone (as opposed to still downloading). */
    fun alreadyHave(ctx: Context, url: String, quality: Quality): Job? =
        duplicateOf(ctx, url, quality)?.takeIf { it.status == Status.DONE }

    /** What to tell the person instead of downloading [dup] again. */
    fun duplicateNotice(dup: Job): String =
        if (dup.status == Status.DONE) "이미 받은 영상이에요: ${Texts.title(dup)}" else "이미 받고 있어요: ${Texts.title(dup)}"

    fun start(ctx: Context, n: NewJob): Job {
        val job = Store.add(n)
        DownloadService.start(ctx)
        return job
    }
}
