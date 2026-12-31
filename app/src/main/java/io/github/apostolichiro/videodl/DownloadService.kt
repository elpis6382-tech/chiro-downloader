package io.github.apostolichiro.videodl

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.apostolichiro.videodl.engine.Direct
import io.github.apostolichiro.videodl.engine.Instagram
import io.github.apostolichiro.videodl.engine.Engine
import io.github.apostolichiro.videodl.engine.Errors
import io.github.apostolichiro.videodl.engine.Event
import io.github.apostolichiro.videodl.engine.Feed
import io.github.apostolichiro.videodl.engine.Fmt
import io.github.apostolichiro.videodl.engine.Links
import io.github.apostolichiro.videodl.engine.PageData
import io.github.apostolichiro.videodl.engine.Recording
import io.github.apostolichiro.videodl.engine.Sniff
import io.github.apostolichiro.videodl.engine.Streams
import io.github.apostolichiro.videodl.engine.Titles
import io.github.apostolichiro.videodl.engine.fixableByUpdate
import io.github.apostolichiro.videodl.engine.needsLogin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Works through the download list in the foreground (so it keeps going with the screen off),
 * up to [Store.maxParallel] links at the same time.
 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val running = mutableSetOf<String>()
    private var lastStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var lastNotify = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Store.init(this)
        Notifs.ensureChannels(this)
        if (intent?.action == ACTION_CANCEL || intent?.action == ACTION_PAUSE) {
            val id = intent.getStringExtra(EXTRA_ID)
            val stop: (String) -> Unit = if (intent.action == ACTION_PAUSE) ::pause else ::cancel
            if (id != null) stop(id) else Store.jobs.value.filter { it.status == Status.QUEUED || it.status.active }.forEach { stop(it.id) }
            synchronized(lock) { if (running.isEmpty()) stopSelfResult(startId) }
            return START_NOT_STICKY
        }
        ServiceCompat.startForeground(
            this, Notifs.ID_PROGRESS, Notifs.progress(this, "영상 다운로더", "준비 중…", null, null),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        synchronized(lock) {
            lastStartId = startId
            if (wakeLock == null) {
                wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "videodl:download").apply { acquire(6 * 60 * 60 * 1000L) }
            }
        }
        pump()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun releaseWakeLock() {
        try { wakeLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        wakeLock = null
    }

    /** Starts waiting jobs until [Store.maxParallel] run at once; stops the service when nothing is left. */
    private fun pump() {
        synchronized(lock) {
            while (running.size < Store.maxParallel) {
                val job = Store.nextQueued() ?: break
                running += job.id
                // Claim it right away so it isn't picked twice.
                Store.update(job.id) { it.copy(status = Status.PREPARING, step = "STARTING", progress = null, error = null, detail = null) }
                scope.launch {
                    try {
                        process(job)
                    } catch (e: Exception) {
                        Store.update(job.id, persist = true) { it.copy(status = Status.FAILED, error = "앱 안에서 문제가 생겼어요: ${e.message}", progress = null) }
                    } finally {
                        synchronized(lock) { running -= job.id }
                        pump()
                    }
                }
            }
            if (running.isEmpty()) {
                releaseWakeLock()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelfResult(lastStartId)
            }
        }
        notifyProgress(force = true)
    }

    private fun process(job: Job) {
        val id = job.id
        val work = File(cacheDir, "dl/$id")
        val cookieFile = File(cacheDir, "dl/$id.cookies")
        var keepWork = false
        try {
            fun ready(): Boolean = try {
                Engine.init(this)
                true
            } catch (e: Exception) {
                fail(id, "다운로드 엔진을 준비하지 못했어요. 앱을 다시 설치해 보세요.", e.message)
                false
            }
            // What the browser played is fetched without it; it only has to be there in time for the MP4.
            if (job.origin == Origin.STREAM) scope.launch { runCatching { Engine.init(this@DownloadService) } } else if (!ready()) return
            // Sites change all the time, so a yt-dlp from the last day is worth a short wait (a stream the browser
            // caught doesn't need yt-dlp).
            val stale = Store.engineVersion == null || System.currentTimeMillis() - Store.engineCheckedAt > DAY
            if (stale && job.origin != Origin.STREAM) {
                Store.update(id) { it.copy(step = "UPDATING") }
                notifyProgress(force = true)
                App.updateEngine(this, DAY)
            }
            if (isPaused(id)) {
                keepWork = true
                return markPaused(id)
            }
            if (isCancelled(id)) return markCancelled(id)

            val youtube = Links.isYouTube(job.url)
            // Pages opened in the app's browser use its logins right away (except YouTube, which
            // works best logged out); links from elsewhere only when a site asks for a login.
            val firstCookies = if (job.origin != Origin.LINK && !youtube) Cookies.export(job.url, cookieFile) else null
            var req = Engine.Request(
                url = job.url,
                quality = job.quality,
                cookies = firstCookies,
                referer = if (job.origin == Origin.STREAM) job.mediaReferer ?: job.referer else job.referer,
                userAgent = if (youtube) null else job.userAgent,
                outName = when (job.origin) {
                    Origin.SITE -> job.pageTitle?.substringBeforeLast('.')
                    // A stream has no title of its own: it is saved under the page's.
                    Origin.STREAM -> job.pageTitle ?: job.title ?: "video"
                    else -> null
                },
                singleItem = job.origin == Origin.BROWSER,
                // The sheet already looked the video up: start from that instead of looking again.
                infoJson = if (job.origin == Origin.LINK || job.origin == Origin.BROWSER) Infos.infoJsonFor(job.url) else null,
            )
            // Streams keep the page's title instead of whatever name the stream file has.
            var fromFallback = job.origin == Origin.STREAM
            var nextFallback = 0
            var updated = false
            // A paused download carries on with the pieces it already has; any later attempt starts clean
            // (a file aria2c left half-written must not be continued by another downloader).
            // A stream the browser saw a page play is first fetched the way the browser fetched it (some sites
            // refuse yt-dlp's requests); yt-dlp is the backup. Everything else goes to yt-dlp first.
            val directTried = mutableSetOf<String>()
            var directError: String? = null
            var directRecord: String? = null
            var outcome = Engine.Outcome(emptyList(), "not started", false, null, false)
            // Instagram posts with photos: yt-dlp only does videos, so the post is read and fetched here.
            val instagram = job.origin != Origin.STREAM && job.origin != Origin.SITE && Instagram.shortcode(job.url) != null
            var post: Instagram.Post? = null
            if (instagram && Instagram.mayHavePhotos(job.url)) {
                post = InstaPosts.cached(job.url)
                    ?: Instagram.fetch(job.url, job.userAgent, InstaPosts.cookie())
                    ?: Instagram.embedPhoto(job.url, job.userAgent)
                if (post?.hasPhotos == true) {
                    if (!job.resume) work.deleteRecursively()
                    outcome = runInstagram(job, post, work)
                }
            }
            if (job.origin == Origin.STREAM) {
                if (!job.resume) work.deleteRecursively()
                // The chosen stream, then the same video's other addresses; yt-dlp only when none of them works.
                val streams = (listOf(job.url) + job.fallbacks.filter { Sniff.kind(it) == 2 }).distinct()
                directTried += streams
                outcome = runDirect(job, streams, work)
                directError = outcome.error
                directRecord = outcome.log
            }
            var attempts = 0
            // (An address that was only a guess isn't given to yt-dlp: it could be another short.)
            if (outcome.files.isEmpty() && !outcome.cancelled && !isCancelled(id) && !(job.video != null && job.guess)) {
                if (!ready()) return
                outcome = runDownload(job, req, work, fromFallback, fresh = !job.resume || job.origin == Origin.STREAM)
                attempts = 1
            }
            while (outcome.files.isEmpty() && outcome.error != null && !outcome.cancelled && !isCancelled(id) && attempts in 1..5) {
                val err = outcome.error
                var next: Engine.Request? = null
                when {
                    // The saved lookup may be too old (video addresses expire): look the video up again.
                    req.infoJson != null -> next = req.copy(infoJson = null)
                    // Many connections at once failed in the middle of the download: one connection.
                    req.fast && outcome.started -> next = req.copy(fast = false)
                    // The site wants a login and the in-app browser has one.
                    Errors.needsLogin(err) && req.cookies == null && Cookies.has(req.url) ->
                        next = req.copy(cookies = Cookies.export(req.url, cookieFile))
                    // The page itself can't be read, but the browser saw it play a video stream.
                    nextFallback < job.fallbacks.size -> {
                        val stream = job.fallbacks[nextFallback++]
                        fromFallback = true
                        next = Engine.Request(
                            url = stream,
                            quality = job.quality,
                            cookies = Cookies.export(stream, cookieFile) ?: req.cookies,
                            referer = job.referer ?: job.url,
                            userAgent = job.userAgent,
                            outName = job.pageTitle ?: job.title ?: "video",
                        )
                    }
                    // Maybe the site changed today: get the newest yt-dlp and try once more.
                    !updated && Errors.fixableByUpdate(err) -> {
                        updated = true
                        Store.update(id) { it.copy(status = Status.PREPARING, step = "UPDATING", progress = null) }
                        notifyProgress(force = true)
                        if (App.updateEngine(this, HOUR)) {
                            fromFallback = false
                            next = req.copy(url = job.url)
                        }
                    }
                }
                if (next == null || isCancelled(id)) break
                req = next
                Store.update(id) { it.copy(status = Status.PREPARING, step = null, progress = null, speed = null, etaSec = null, doneBytes = null, totalBytes = null) }
                outcome = runDownload(job, req, work, fromFallback, fresh = true)
                attempts++
            }
            // yt-dlp couldn't do the Instagram post: its video straight from Instagram's own answer (logged in).
            if (instagram && outcome.files.isEmpty() && !outcome.cancelled && !isCancelled(id)) {
                val p = post ?: Instagram.fetch(job.url, job.userAgent, InstaPosts.cookie())
                if (p != null && !p.hasPhotos) {
                    val o = runInstagram(job, p, work)
                    if (o.files.isNotEmpty() || o.cancelled) outcome = o
                }
            }
            // yt-dlp couldn't: the streams the page played, fetched the browser's way.
            if (outcome.files.isEmpty() && !outcome.cancelled && !isCancelled(id)) {
                for (stream in job.fallbacks) {
                    if (!directTried.add(stream)) continue
                    val o = runDirect(job, listOf(stream), work)
                    if (o.files.isNotEmpty() || o.cancelled || isCancelled(id)) {
                        outcome = o
                        break
                    }
                }
            }
            if (outcome.cancelled || isCancelled(id)) Engine.killLeftovers(work)
            if (isPaused(id)) {
                keepWork = true
                return markPaused(id)
            }
            if (outcome.cancelled || isCancelled(id)) return markCancelled(id)
            if (outcome.files.isEmpty()) {
                // For a stream the browser played, why that failed says more than what yt-dlp made of it afterwards.
                val direct = directError
                if (direct != null) fail(id, Errors.korean(direct), (directRecord ?: "").take(9000) + "\n\n" + (outcome.log ?: "").takeLast(4000))
                else fail(id, Errors.korean(outcome.error), outcome.log?.takeLast(6000))
                return
            }

            // A file called .mp4 that isn't really one (a stream's raw pieces, or pieces disguised as pictures)
            // won't play in most players: repackage it into a real MP4 first.
            val files = outcome.files.map { f ->
                if (!Engine.needsRepair(f)) f else {
                    Store.update(id) { it.copy(status = Status.PROCESSING, step = "Repair", progress = null, speed = null, etaSec = null) }
                    notifyProgress(force = true)
                    Engine.repairToMp4(this, f) ?: f
                }
            }

            Store.update(id) { it.copy(status = Status.SAVING, progress = null, speed = null, etaSec = null) }
            notifyProgress(force = true)
            val saving = SystemClock.elapsedRealtime()
            val saved = mutableListOf<SavedFile>()
            var saveError: String? = null
            for (f in files) {
                try {
                    saved += Saver.save(this, f, nameFor(id, f, files.size))
                } catch (e: Exception) {
                    saveError = e.message ?: e.toString()
                }
            }
            if (saved.isEmpty()) {
                fail(id, Errors.korean(saveError), saveError)
                return
            }
            val partial = outcome.error ?: saveError
            Store.update(id, persist = true) {
                it.copy(
                    status = Status.DONE, files = saved, progress = 1f, speed = null, etaSec = null, step = null, resume = false,
                    error = partial?.let { p -> "일부는 못 받았어요. " + Errors.korean(p) },
                    detail = outcome.log?.takeLast(6000)?.plus("\n폴더에 저장: %.1f초".format((SystemClock.elapsedRealtime() - saving) / 1000.0)),
                )
            }
            Store.get(id)?.let { Notifs.finished(this, it) }
        } finally {
            if (!keepWork) work.deleteRecursively()
            cookieFile.delete()
            cancelRequested.remove(id)
            pauseRequested.remove(id)
        }
    }

    /**
     * What [f] is saved as: the video's name as it is known by now. A page that checks the browser first (or no
     * name at all) isn't one; then the site and the time tell the files apart.
     */
    private fun nameFor(id: String, f: File, count: Int): String {
        val job = Store.get(id) ?: return f.name
        if (count > 1 || (job.origin != Origin.STREAM && Titles.clean(f.nameWithoutExtension) != null)) return f.name
        val name = Titles.clean(job.title) ?: Titles.clean(job.pageTitle)
            ?: Texts.short(job.video)?.takeIf { Feed.numberOf(job.video) != null }
            ?: (Links.host(job.referer ?: job.url) + " " + java.text.SimpleDateFormat("MM-dd HHmm", java.util.Locale.KOREA).format(java.util.Date()))
        return Engine.fileName(name) + "." + f.extension
    }

    /**
     * Instagram's photo addresses often say .heic while sending a JPEG (or the other way round): the file is
     * named after what it really is, so the gallery opens it.
     */
    private fun photoExtension(f: File, isVideo: Boolean): File {
        if (isVideo) return f
        val head = ByteArray(12)
        val n = try { f.inputStream().use { it.read(head) } } catch (_: Exception) { return f }
        if (n < 12) return f
        val ext = when {
            head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() -> "jpg"
            head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte() -> "png"
            String(head, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(head, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "webp"
            String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp" -> "heic"
            else -> return f
        }
        if (f.extension.equals(ext, true)) return f
        val to = File(f.parentFile, f.nameWithoutExtension + "." + ext)
        return if (f.renameTo(to)) to else f
    }

    /** Every photo and video of an Instagram post, at its largest size. */
    private fun runInstagram(job: Job, post: Instagram.Post, work: File): Engine.Outcome {
        val id = job.id
        val owner = post.owner ?: "instagram"
        val title = post.title ?: "인스타그램 게시물"
        Store.update(id) { it.copy(status = Status.DOWNLOADING, title = it.title ?: title, thumbnail = it.thumbnail ?: post.cover, step = null, progress = 0f) }
        notifyProgress(force = true)
        val headers = Direct.Headers("인스타그램", job.userAgent, "https://www.instagram.com/", MediaRequests::cookie, wholeReferer = true, sendOrigin = false)
        val files = mutableListOf<File>()
        return try {
            post.items.forEachIndexed { i, item ->
                val name = if (post.items.size == 1) "${owner}_${post.code}" else "${owner}_${post.code}_${i + 1}"
                files += photoExtension(Direct.download(this, item.url, headers, File(work, "instagram"), name, stopped = { isCancelled(id) }) { done, total, fraction, speed ->
                    Store.update(id) {
                        it.copy(
                            status = Status.DOWNLOADING, index = i + 1, count = post.items.size,
                            progress = (i + (fraction ?: 0f)) / post.items.size, doneBytes = done, totalBytes = total, speed = speed,
                        )
                    }
                    notifyProgress()
                }, item.isVideo)
            }
            Engine.Outcome(files, null, false, null, true)
        } catch (e: Direct.Stopped) {
            Engine.Outcome(emptyList(), null, true, null, true)
        } catch (e: Exception) {
            android.util.Log.w("VideoDl", "instagram download failed", e)
            // Whatever came through is kept.
            Engine.Outcome(files, if (files.isEmpty()) (e.message ?: e.toString()) else null, false, "instagram: $e", files.isNotEmpty())
        }
    }

    /**
     * Fetches the video of the page a stream was found on. First the addresses ([urls], and before them the list the
     * page's player really used), asking like the in-app browser did and then through the page itself. When no
     * address can be asked for again, what the player handed the browser is taken: from the tab if the video is all
     * there, else from the page opened once more out of sight. A file that is less than the best quality the site
     * is known to have is only kept until a better one is there.
     */
    private fun runDirect(job: Job, given: List<String>, work: File): Engine.Outcome {
        val id = job.id
        val page = job.referer
        // A short can be known by its number alone: then the page stands in for an address.
        var urls = given.filterNot { it == page }
        // (1.2.18 said of shorts that it didn't know their number, also when the page's address had it.)
        val old = job.video != null && job.trace == null && Feed.isUnnumbered(job.video)
        val video = if (old && page != null) Feed.idIn(page)?.let { Feed.identity(page, it) } ?: job.video else job.video
        val name = job.pageTitle ?: job.title ?: "video"
        val stopped = { isCancelled(id) }
        // What was asked and answered, for the record (which way worked, or why none did).
        val notes = java.util.Collections.synchronizedList(mutableListOf<String>())
        fun record(s: Direct.Source) = "[${s.via}] ${Direct.hostOf(s.url)}${Direct.pathOf(s.url)}\n" + synchronized(s.record) { s.record.joinToString("\n") }
        val refusing = mutableSetOf<String>()
        var first: Exception? = null
        var step: String? = null
        // The best quality this video is known to have (its height), and the best file so far.
        var goal = 0
        var best: File? = null
        var bestHeight = 0
        // How long the last MP4 took to put together.
        var mp4 = 0L
        // Video servers that refused a piece of it in every way there is.
        val dead = mutableSetOf<String>()
        // As far as the player got, when that wasn't all of it.
        var partial: BrowserLine.Partial? = null

        fun learn(height: Int?) {
            if (height != null && height > goal) goal = height
        }

        /**
         * Keeps [f] if it's better than what there was. True when it can stay at that: it is the best quality known,
         * and ([sure]) there is no sign of others. [said]: how tall the site says it is (its lists don't mind black bars).
         */
        fun keep(f: File?, sure: Boolean, said: Int = 0): Boolean {
            if (f == null) return false
            val h = Engine.heightOf(f)
            val good = sure && (h == 0 || maxOf(h, said) >= goal * 0.9)
            notes += "받은 화질: ${if (h > 0) "${h}p" else "모름"} (알려진 최고: ${if (goal > 0) "${goal}p" else "모름"})" + if (good) "" else " - 더 좋은 화질을 찾아봄"
            if (best == null || h > bestHeight) {
                best?.delete()
                val to = File(File(work, "best").apply { mkdirs() }, f.name)
                best = if (f.renameTo(to)) to else f
                bestHeight = h
            } else {
                f.delete()
            }
            return good
        }

        /** The page knows better than the job what the video is called. */
        fun name(t: String?) {
            if (t == null || Titles.clean(Store.get(id)?.title) != null) return
            notes += "제목: $t"
            Store.update(id) { it.copy(title = t, pageTitle = t) }
        }

        fun progress(done: Long, total: Long?, fraction: Float?, speed: Double?) {
            Store.update(id) {
                it.copy(
                    status = Status.DOWNLOADING, step = step, doneBytes = done, totalBytes = total, progress = fraction, speed = speed,
                    etaSec = if (speed != null && speed > 0 && total != null && total > done) ((total - done) / speed).toLong() else null,
                )
            }
            notifyProgress()
        }

        /** [fresh]: from a page opened just now, whose addresses may work where the older ones didn't. */
        fun ask(sources: List<Direct.Source>, fresh: Boolean = false): File? = try {
            if (sources.isEmpty()) null else Direct.downloadFirst(this, sources, File(work, "direct"), name, stopped, if (fresh) mutableSetOf() else dead, ::progress)
        } catch (e: Direct.Stopped) {
            throw e
        } catch (e: Exception) {
            if (first == null) first = e
            null
        } finally {
            sources.forEach {
                if (it.record.isNotEmpty()) notes += record(it)
                refusing += it.refusedBy
                learn(it.best?.height)
            }
        }

        // How long the player of a tab can be made to load the rest: not for films, that would fill the phone's memory.
        fun canPush(l: BrowserLine.Look) = video != null || l.length <= SHORT_S || l.have >= 0.6

        /**
         * What the player of [l] gave the browser, or the file the page holds. [again]: opens the page anew, to go on
         * where a long video got stuck. [drive]: the video in the tab may be moved all the way through.
         */
        fun take(l: BrowserLine.Look, visit: Boolean, firm: Boolean = false, drive: Boolean = false, again: (() -> BrowserLine.Look)? = null): File? {
            val where = if (visit) "화면 뒤 페이지" else "보던 탭"
            try {
                if (l.locked) throw Recording.Protected()
                val dir = File(work, "recorded").apply { deleteRecursively(); mkdirs() }
                val out = File(dir, Engine.outputName(name).replace("%%", "%") + ".mp4")
                val made = when (l.kind) {
                    BrowserLine.Kind.FILE -> {
                        val raw = File(dir, "page.bin")
                        BrowserLine.file(l, raw, stopped) { done, total -> progress(done, total, if (total > 0) done.toFloat() / total else null, null) }
                        Engine.remux(this, raw, out, forceTs = false).also { raw.delete() }
                    }
                    BrowserLine.Kind.SCRIPT -> {
                        val started = SystemClock.elapsedRealtime()
                        if (!visit) notes += "[$where] 이미 있는 양: ${(l.have * 100).toInt().coerceIn(0, 100)}%"
                        var room = false
                        val r = BrowserLine.record(
                            l, visit, !visit && !drive && canPush(l), firm, dir, stopped, { notes += "[$where] $it" }, drive, again,
                        ) { had, all, bytes ->
                            val secs = (SystemClock.elapsedRealtime() - started) / 1000.0
                            val share = if (all > 0) (had / all).coerceIn(0.0, 1.0) else 0.0
                            // How big it is going to be, once enough of a long video is there to tell.
                            val total = if (all > SHORT_S && share > 0.03) maxOf((bytes / share).toLong(), bytes) else null
                            if (total != null && !room) {
                                room = true
                                // It is put together from its parts, so there have to be two of it for a moment.
                                if (dir.usableSpace < 2 * total - bytes) throw java.io.IOException("No space left: ${Fmt.size(2 * total - bytes)} needed, ${Fmt.size(dir.usableSpace)} free")
                            }
                            progress(bytes, total, if (all > 0) share.toFloat() else null, if (secs > 1) bytes / secs else null)
                        }
                        val from = SystemClock.elapsedRealtime()
                        try {
                            val video = r.video?.let { t -> File(dir, "video.mp4").also(t::write) }
                            val audio = r.audio?.let { t -> File(dir, "audio.mp4").also(t::write) }
                            val main = video ?: audio ?: throw java.io.IOException("플레이어가 넣은 데이터가 없음")
                            r.close()
                            Engine.remux(this, main, out, forceTs = false, audio = audio?.takeIf { video != null }, sameClock = true).also { video?.delete(); audio?.delete() }
                        } finally {
                            r.close()
                            mp4 = SystemClock.elapsedRealtime() - from
                        }
                    }
                    else -> throw java.io.IOException(l.kind?.label ?: "재생 중인 영상이 없음")
                }
                if (!made) throw java.io.IOException("받은 데이터를 MP4로 만들지 못함")
                notes += "성공: ${where}에서 재생한 데이터"
                return out
            } catch (e: Direct.Stopped) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("VideoDl", "taking what the player played failed", e)
                notes += "[$where] 재생한 데이터 받기 실패: ${e.message}"
                if (e is BrowserLine.Partial && e.had > (partial?.had ?: 0.0)) partial = e
                if (e.message?.startsWith("No space left") == true) throw e
                if (e is Recording.Protected || e.message == "is live") throw e
                return null
            }
        }

        Store.update(id) { it.copy(status = Status.DOWNLOADING, step = null, progress = null, speed = null, etaSec = null) }
        notifyProgress(force = true)
        var visit: BrowserLine.Visit? = null
        return try {
            val began = SystemClock.elapsedRealtime()
            fun after() = "%.1f초".format((SystemClock.elapsedRealtime() - began) / 1000.0)
            var tab = BrowserLine.look(page, video, stopped)
            // Right after a swipe it can take the browser a second to be certain which player is this video's.
            if (tab == null && video != null) for (i in 1..15) {
                if (stopped() || !BrowserLine.isOpen(page)) break
                Thread.sleep(100)
                tab = BrowserLine.look(page, video, stopped) ?: continue
                break
            }
            job.trace?.let { notes += "쇼츠 구분: $it" }
            val number = Feed.numberOf(video)
            var guess = job.guess || old || urls.isEmpty()
            // What the site itself says about this number: its name, and its addresses when those weren't certain. Asked on
            // the side: a video the tab has doesn't need to wait for that.
            val asking = if (number == null || page == null || !(guess || Titles.clean(job.title) == null)) null else PageData.shortsApi(page)?.let { api ->
                java.util.concurrent.FutureTask { Direct.data(MediaRequests.source(api, page, job.userAgent))?.let { PageData.streams(it, page, api) } }
                    .also { t -> scope.launch(Dispatchers.IO) { t.run() } }
            }
            var heard = false
            fun hear(ms: Long) {
                if (asking == null || heard) return
                val said = try {
                    asking.get(ms, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (_: java.util.concurrent.TimeoutException) {
                    return
                } catch (_: Exception) {
                    null
                }
                heard = true
                val own = said?.own.orEmpty().map(Sniff::clean).filter { Sniff.kind(it) == 2 }
                notes += "사이트에 ${number}번을 물어봄: 제목 ${said?.title ?: "없음"}, 주소 ${own.size}개"
                name(said?.title)
                if (guess && own.isNotEmpty()) {
                    urls = own
                    guess = false
                }
            }
            val fromTab = video != null && tab?.kind == BrowserLine.Kind.SCRIPT && tab.plain
            hear(if (fromTab) 0 else 15_000)
            // Other pages say what they are called when they are loaded anew.
            if (video == null && page?.startsWith("http") == true && Titles.clean(Store.get(id)?.title, Direct.hostOf(page)) == null) {
                val html = Direct.data(MediaRequests.source(page, page, job.userAgent))
                name(html?.let { Titles.pick(Titles.ofHtml(it), null, Direct.hostOf(page)) })
            }
            if (guess && !fromTab) notes += if (urls.isEmpty()) "이 영상의 주소는 못 찾음 (플레이어가 받은 데이터로 받음)" else "어느 주소가 이 영상 것인지 확실하지 않음"
            val kind = tab?.kind ?: MediaRequests.kindOn(page)
            notes += "재생 방식: " + (kind?.label ?: "모름 (이 페이지에서 영상이 재생되는 것을 보지 못함)") + if (tab == null) " / 보던 탭은 닫혔거나 다른 영상으로 넘어감" else ""
            tab?.lines?.let { notes += it }
            fun source(u: String, playerList: Boolean = false, onlyBrowser: Boolean = false) =
                MediaRequests.source(u, page, job.userAgent, job.mediaReferer, applicationContext, playerList, onlyBrowser)
            // Pages with short videos hold the lists of the next ones too, and those are often just as long.
            val feed = video != null
            // A player that was given a list made in the page: the site's own addresses are not what it used. Next to a
            // short they are the next shorts'. Elsewhere they may be where the page got its list from, and are kept for later.
            var spare = emptyList<String>()
            fun onlyPlayed() {
                if (tab?.list?.startsWith("blob:") == true) urls.filterNot(MediaRequests::wasPlayed).let { unused ->
                    if (unused.isNotEmpty()) {
                        if (!feed) spare = unused.filter { Sniff.kind(it) == 2 }
                        notes += (if (spare.isEmpty()) "플레이어가 쓰지 않은 주소라 건너뜀: " else "플레이어가 쓰지 않은 주소라 나중에 해봄: ") + unused.joinToString { Direct.hostOf(it) + Direct.pathOf(it) }
                        urls = urls - unused.toSet()
                    }
                }
            }
            onlyPlayed()
            /** How long the video of the list at [u] is, or null. */
            fun lengthOf(u: String): Double? = Direct.playlist(source(u))?.let { t ->
                val p = Streams.parse(t, u)
                val v = Streams.best(p.variants) ?: return@let p.seconds
                Direct.playlist(source(v.url, playerList = true))?.let { Streams.parse(it, v.url).seconds }
            }
            fun certainList(l: BrowserLine.Look) = l.list?.takeIf { !feed || !l.doubt }
            learn(tab?.takeIf { !feed || !it.doubt }?.top)
            learn(tab?.height)
            // Which of the lists of qualities the page has is this video's: the one that is just as long.
            // [others]: there may be better qualities than what is known, in lists that couldn't be read.
            var others = false
            var used = tab?.let(::certainList)
            val tabBest = tab != null && (tab.isBest || (feed && !guess && tab.single && used?.let { u -> urls.any { Feed.sameStream(it, u) } } == true) || (feed && tab.plain))
            if (!feed && tab != null && !tab.isBest && tab.top == 0) for (m in tab.masters) {
                val v = Direct.playlist(source(m, playerList = true))?.let { Streams.best(Streams.parse(it, m).variants) }
                val long = v?.let { b -> Direct.playlist(source(b.url, playerList = true))?.let { Streams.parse(it, b.url).seconds } }
                if (v == null || long == null) {
                    others = true
                    continue
                }
                // Another video's.
                if (kotlin.math.abs(long - tab.length) > maxOf(1.5, tab.length * 0.02)) continue
                notes += "화질 목록을 따로 찾음: ${Direct.hostOf(m)}${Direct.pathOf(m)} (최고 ${v.height ?: "?"}p)"
                learn(v.height)
                used = m
                others = false
                break
            }
            // Lists known to have the best quality first, the player's own before others.
            fun inOrder() = (listOfNotNull(used) + urls).distinct().sortedByDescending { MediaRequests.bestOf(it) ?: 0 }
            learn(inOrder().firstOrNull()?.let(MediaRequests::bestOf))
            var sources = inOrder().map { source(it, playerList = it == used) }
            val inTab = tab != null && tab.kind == BrowserLine.Kind.SCRIPT
            // On sites known to refuse, what is there already comes first (when it is the best there is), and where only
            // the player ever got anything, the addresses are left for last. A video the tab has all of is just taken.
            val site = page?.let(Direct::hostOf) ?: ""
            val byPlayer = site in Store.playerSites
            val known = byPlayer || urls.any { Direct.hostOf(it) in Store.browserHosts }
            var prepared = 0L
            var tabTried = !inTab
            var done = false
            var asked = false
            // A tab someone left isn't going to get any more of it.
            fun worthIt() = tab!!.have >= 0.97 || tab.playing
            // Nobody can say which page would show a short without a number: then the tab is the only place to get it from.
            val firm = feed && number == null
            // Shorts are taken from the tab first: the player gets the little that is missing by itself, and their servers
            // often give every piece only once.
            if (inTab && tabBest && (tab!!.have >= 0.97 || feed || (canPush(tab) && tab.playing && (known || tab.have >= 0.6)))) {
                tabTried = true
                prepared = SystemClock.elapsedRealtime()
                done = keep(take(tab, visit = false, firm = firm), sure = true)
                if (!done || Titles.clean(Store.get(id)?.title) == null) hear(if (done) 1_500 else 15_000)
                if (!done && heard) {
                    onlyPlayed()
                    sources = inOrder().map { source(it, playerList = it == used) }
                }
            }
            fun askAll() {
                asked = true
                // Those the player didn't use can belong to any video of the page: only one that is just as long is this one.
                val more = if (tab == null || tab.length <= 0) emptyList() else spare.take(6).filter { u ->
                    val long = lengthOf(u)
                    val same = long != null && kotlin.math.abs(long - tab.length) <= maxOf(1.5, tab.length * 0.02)
                    notes += "사이트의 목록 ${Direct.hostOf(u)}${Direct.pathOf(u)}: " + (long?.let { "%.0f초짜리".format(it) } ?: "읽지 못함") + if (same) ", 이 영상과 같은 길이" else ", 쓰지 않음"
                    same
                }
                sources = sources + more.map { source(it) }
                val f = ask(sources)
                val from = sources.firstOrNull { it.worked }
                // Nothing to be had from the addresses here, whoever asks: not tried first again.
                if (from == null && inTab && site.isNotEmpty() && (dead.isNotEmpty() || sources.any { it.refusedBy.isNotEmpty() })) Store.playerSites += site
                if (from != null && site.isNotEmpty()) Store.playerSites -= site
                // One quality without a list of others: there may still be one, when the page has such lists.
                done = keep(f, sure = from?.best != null || !others || !inTab, said = from?.best?.height ?: 0) || done
            }
            // A long video whose list was made in the page, on a site that has a script of its own between the page and the
            // servers: only its player is sure to get the pieces. The addresses are for when that fails.
            val scripted = !feed && inTab && tab!!.length > SHORT_S && tab.worker && tab.list?.startsWith("blob:") == true
            if (!done && !byPlayer && !guess && !scripted) askAll()
            if (!done && !tabTried && tabBest && worthIt()) {
                tabTried = true
                done = keep(take(tab, visit = false), sure = true)
            }
            // Which page shows a short without a number can't be told: the feed would open another one. But the site's list
            // may have its name by now.
            var shows = page.takeIf { !Feed.isUnnumbered(video) }
            if (!done && page != null && Feed.isNamed(video)) for (n in 1..3) {
                val api = PageData.shortsApi(page, n) ?: break
                val list = Direct.data(MediaRequests.source(api, page, job.userAgent))?.let { Feed.items(it, page) } ?: break
                val i = list.firstOrNull { it.title != null && Feed.named(page, it.title) == video } ?: continue
                notes += "제목으로 번호를 찾음: ${i.id}"
                shows = Feed.pageOf(page, i.id)
                urls = i.urls.filter { Sniff.kind(it) == 2 }.map(Sniff::clean)
                guess = false
                break
            }
            val open = shows
            if (!done && open?.startsWith("http") == true) {
                step = "PLAYER"
                Store.update(id) { it.copy(step = step, progress = null, speed = null, etaSec = null, doneBytes = null, totalBytes = null) }
                notifyProgress(force = true)
                var looked = false
                fun start(): BrowserLine.Look {
                    visit?.close()
                    val v = BrowserLine.Visit(applicationContext, open).also { visit = it }
                    // (When it's opened again to go on, the first look has said it all.)
                    val again = looked
                    return v.start(if (feed) 0.0 else tab?.length ?: 0.0, stopped).also { l ->
                        looked = true
                        if (!again) {
                            notes += "[화면 뒤 페이지] 재생 방식: " + (l.kind?.label ?: "모름")
                            notes += l.lines
                        }
                        name(l.title(open, v.apiName))
                        learn(l.top)
                        learn(l.height)
                    }
                }
                try {
                    val l = start()
                    // This visit has its own addresses. The page can fetch them side by side, which pays off for a long
                    // video, and the best quality can be asked for whatever the player shows.
                    fun list(l: BrowserLine.Look): Boolean {
                        val from = listOfNotNull(
                            certainList(l)?.let { source(it, playerList = true, onlyBrowser = true) }
                                ?: l.address?.takeIf { it !in urls }?.let { source(it) }
                                ?: urls.firstOrNull()?.takeIf { !guess }?.let { source(it, onlyBrowser = true) }?.takeIf { it.stream && best == null },
                        )
                        return keep(ask(from, fresh = true), sure = true, said = from.firstOrNull()?.best?.height ?: 0)
                    }
                    val script = l.kind == BrowserLine.Kind.SCRIPT
                    if (script && l.length <= SHORT_S) {
                        done = keep(take(l, visit = true), sure = l.isBest || l.list == null)
                        // Addresses that work only once are used up by now: a new visit gets new ones.
                        if (!done) list(if (best == null) l else start())
                    } else if (script && (scripted || byPlayer || l.worker || dead.isNotEmpty() || l.list?.startsWith("blob:") == true)) {
                        // Its player is moved through the video from start to end; asked at the addresses first, the
                        // pieces it needs could be used up.
                        done = keep(take(l, visit = true, again = ::start), sure = l.isBest || l.list == null)
                        if (!done) list(start())
                    } else {
                        done = list(l)
                        if (!done) keep(take(if (script) start() else l, visit = true, again = ::start), sure = true)
                    }
                    if (best == null && l.kind == BrowserLine.Kind.ITSELF) {
                        first = java.io.IOException(Errors.PLAIN + "이 영상은 브라우저가 직접 재생하고 영상 서버가 다른 요청을 모두 막아서 받을 수 없어요.")
                    }
                } catch (e: BrowserLine.NotStarted) {
                    notes += e.lines
                    notes += "[화면 뒤 페이지] 실패: ${e.message}"
                } catch (e: java.io.IOException) {
                    // The tab may still have it.
                    if (e is Recording.Protected || e.message == "is live" || e.message?.startsWith("No space left") == true) throw e
                    notes += "[화면 뒤 페이지] 실패: ${e.message}"
                    if (first == null) first = e
                }
            }
            // (Another video would be worse than none, and what the tab played is the right one.)
            if (guess && best == null && !tabTried) {
                tabTried = true
                keep(take(tab!!, visit = false), sure = true)
            }
            // Once more with all that can be done in the tab, if it still has the video.
            if (best == null && feed && inTab && !firm) BrowserLine.look(page, video, stopped)?.takeIf { it.kind == BrowserLine.Kind.SCRIPT }?.let {
                notes += "[보던 탭] 다시 시도"
                keep(take(it, visit = false, firm = true), sure = true)
            }
            if (best == null && !asked && (sources.isNotEmpty() || spare.isNotEmpty()) && (!guess || number == null)) askAll()
            if (best == null && !asked && first == null) first = java.io.IOException(
                Errors.PLAIN + if (feed) "이 쇼츠의 영상 데이터를 받지 못했어요. 영상이 재생되는 동안 다시 눌러 주세요." else "이 페이지에서 영상 주소를 찾지 못했어요. 영상을 재생한 뒤 다시 눌러 주세요.",
            )
            // Better the quality that was watched than nothing.
            if (best == null && !tabTried) {
                if (feed || tab!!.length <= SHORT_S || tab.have >= 0.97) keep(take(tab!!, visit = false), sure = true)
                // A long one the tab has only the start of. The last thing left: move the video in the tab itself.
                else BrowserLine.look(page, video, stopped)?.takeIf { it.kind == BrowserLine.Kind.SCRIPT }?.let {
                    step = "TAB"
                    visit?.close()
                    keep(take(it, visit = false, drive = true), sure = true)
                }
            }
            partial?.takeIf { best == null && it.all > SHORT_S }?.let {
                fun t(s: Double) = "%d분 %02d초".format(s.toInt() / 60, s.toInt() % 60)
                first = java.io.IOException(Errors.PLAIN + "긴 영상(${t(it.all)})을 ${t(it.had)}까지만 받고 막혔어요. 잠시 뒤에 다시 해보고, 그래도 안 되면 이 영상을 눌러 기록을 [복사]해 주세요.")
            }
            val made = best
            if (made != null && goal > 0 && bestHeight in 1 until (goal * 0.9).toInt()) notes += "사이트에는 ${goal}p가 있다고 하는데 ${bestHeight}p까지만 받아짐"
            if (made != null) {
                notes += "걸린 시간: ${after()}" + if (prepared > 0 && mp4 > 0) " (준비 %.1f초, MP4로 만들기 %.1f초)".format((prepared - began) / 1000.0, mp4 / 1000.0) else ""
                if (sources.none { it.worked } && site.isNotEmpty()) Store.playerSites += site
                if (refusing.isNotEmpty()) Store.browserHosts += refusing + listOfNotNull(urls.firstOrNull()?.let(Direct::hostOf))
                Engine.Outcome(listOf(made), null, false, notes.joinToString("\n"), true)
            } else {
                val e = first ?: java.io.IOException("nothing to download")
                Engine.Outcome(emptyList(), e.message ?: e.toString(), false, notes.joinToString("\n"), false)
            }
        } catch (e: Direct.Stopped) {
            Engine.Outcome(emptyList(), null, true, null, true)
        } catch (e: Exception) {
            Engine.Outcome(emptyList(), e.message ?: e.toString(), false, notes.joinToString("\n"), false)
        } finally {
            visit?.close()
        }
    }

    private fun runDownload(job: Job, req: Engine.Request, work: File, fromFallback: Boolean, fresh: Boolean): Engine.Outcome {
        val id = job.id
        Store.update(id) { it.copy(step = null) }
        notifyProgress(force = true)
        return Engine.download(this, id, req, work, fresh) { ev ->
            when (ev) {
                is Event.Looking -> Unit
                is Event.Item -> Store.update(id) {
                    it.copy(
                        title = if (fromFallback) it.title else Titles.clean(ev.title) ?: it.title, index = ev.index, count = ev.count,
                        thumbnail = it.thumbnail ?: ev.thumbnail,
                    )
                }
                is Event.Part -> Store.update(id) {
                    it.copy(
                        status = Status.DOWNLOADING, progress = null, speed = null, etaSec = null,
                        step = when {
                            ev.audio -> "AUDIO"
                            ev.videoOnly -> "VIDEO_ONLY"
                            else -> null
                        },
                    )
                }
                is Event.Download -> Store.update(id) {
                    it.copy(
                        status = Status.DOWNLOADING,
                        title = if (fromFallback) it.title else Titles.clean(ev.title) ?: it.title,
                        progress = ev.fraction ?: it.progress.takeIf { _ -> ev.total == null && it.status == Status.DOWNLOADING },
                        doneBytes = ev.done ?: it.doneBytes,
                        totalBytes = ev.total ?: it.totalBytes.takeIf { _ -> ev.done != null && it.status == Status.DOWNLOADING },
                        speed = ev.speed,
                        etaSec = ev.etaSec,
                        step = if (!ev.partKnown) it.step else when {
                            ev.audioOnly -> "AUDIO"
                            ev.videoOnly -> "VIDEO_ONLY"
                            else -> null
                        },
                        index = ev.index ?: it.index,
                        count = ev.count ?: it.count,
                    )
                }
                is Event.Post -> if (ev.step != "MoveFiles") Store.update(id) {
                    it.copy(
                        status = Status.PROCESSING, step = ev.step, title = if (fromFallback) it.title else Titles.clean(ev.title) ?: it.title,
                        progress = null, speed = null, etaSec = null,
                    )
                }
            }
            notifyProgress()
        }
    }

    private fun fail(id: String, message: String, detail: String?) {
        // (The system's own notification may be switched off, and people stay on the page they are on.)
        Store.notice.value = "못 받았어요: $message ([받는 중]에서 다시 시도할 수 있어요)"
        Store.update(id, persist = true) { it.copy(status = Status.FAILED, error = message, detail = detail, progress = null, speed = null, etaSec = null, step = null) }
        Store.get(id)?.let { Notifs.finished(this, it) }
    }

    private fun markCancelled(id: String) {
        if (Store.removeAfterStop.remove(id)) {
            Store.remove(id)
            return
        }
        Store.update(id, persist = true) { it.copy(status = Status.CANCELLED, progress = null, speed = null, etaSec = null, step = null, resume = false) }
    }

    private fun markPaused(id: String) {
        Store.update(id, persist = true) { it.copy(status = Status.PAUSED, speed = null, etaSec = null, step = null, resume = true) }
    }

    /** One notification for everything that's running. */
    private fun notifyProgress(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastNotify < 700) return
        lastNotify = now
        val ids = synchronized(lock) { running.toList() }
        val jobs = ids.mapNotNull { Store.get(it) }
        if (jobs.isEmpty()) return
        val waiting = Store.jobs.value.count { it.status == Status.QUEUED }
        val n = try {
            if (jobs.size == 1) {
                val job = jobs[0]
                val text = Texts.status(job) + if (waiting > 0) " · 대기 ${waiting}개" else ""
                val percent = job.progress?.let { (it * 100).toInt() }?.takeIf { job.status == Status.DOWNLOADING }
                Notifs.progress(this, Texts.title(job), text, percent, job.id)
            } else {
                val known = jobs.mapNotNull { it.progress?.takeIf { _ -> it.status == Status.DOWNLOADING } }
                val percent = if (known.size == jobs.size) (known.average() * 100).toInt() else null
                val speed = jobs.sumOf { it.speed ?: 0.0 }
                val text = buildString {
                    append(jobs.joinToString(", ") { Texts.title(it).take(16) })
                    if (speed > 0) append(" · " + Fmt.speed(speed))
                    if (waiting > 0) append(" · 대기 ${waiting}개")
                }
                Notifs.progress(this, "영상 ${jobs.size}개 받는 중", text, percent, null, cancelAll = true)
            }
        } catch (_: Exception) {
            return
        }
        try {
            NotificationManagerCompat.from(this).notify(Notifs.ID_PROGRESS, n)
        } catch (_: SecurityException) {
        }
    }

    companion object {
        const val ACTION_CANCEL = "io.github.apostolichiro.videodl.CANCEL"
        const val ACTION_PAUSE = "io.github.apostolichiro.videodl.PAUSE"
        const val EXTRA_ID = "id"
        private const val HOUR = 60 * 60 * 1000L
        /** Videos up to this long (s) are had quickest by letting the page's player go through them. */
        private const val SHORT_S = 180.0
        private const val DAY = 24 * HOUR
        private val cancelRequested: MutableSet<String> = ConcurrentHashMap.newKeySet<String>()
        private val pauseRequested: MutableSet<String> = ConcurrentHashMap.newKeySet<String>()

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java))
        }

        /** Stopped for good, or paused: either way the running yt-dlp is ended. */
        fun isCancelled(id: String) = id in cancelRequested || id in pauseRequested

        fun isPaused(id: String) = id in pauseRequested

        /** Stops a running download, or takes a waiting one off the list. */
        fun cancel(id: String) {
            val job = Store.get(id) ?: return
            when {
                job.status == Status.QUEUED || job.status == Status.PAUSED -> {
                    if (Store.removeAfterStop.remove(id)) Store.remove(id)
                    else Store.update(id, persist = true) { it.copy(status = Status.CANCELLED, resume = false) }
                }
                job.status.active -> {
                    pauseRequested -= id
                    cancelRequested += id
                    Engine.cancel(id)
                }
            }
        }

        /** Stops a download but keeps what it already has, to go on later. */
        fun pause(id: String) {
            val job = Store.get(id) ?: return
            when {
                job.status == Status.QUEUED -> Store.update(id, persist = true) { it.copy(status = Status.PAUSED) }
                // Saving into the Download folder takes a moment and can't be split; let it finish.
                job.status.active && job.status != Status.SAVING -> {
                    pauseRequested += id
                    Engine.cancel(id)
                }
            }
        }
    }
}
