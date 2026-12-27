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
import io.github.apostolichiro.videodl.engine.Fmt
import io.github.apostolichiro.videodl.engine.Links
import io.github.apostolichiro.videodl.engine.Recording
import io.github.apostolichiro.videodl.engine.Sniff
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
            try {
                Engine.init(this)
            } catch (e: Exception) {
                fail(id, "다운로드 엔진을 준비하지 못했어요. 앱을 다시 설치해 보세요.", e.message)
                return
            }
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
            if (outcome.files.isEmpty() && !outcome.cancelled && !isCancelled(id)) {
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
            val saved = mutableListOf<SavedFile>()
            var saveError: String? = null
            for (f in files) {
                try {
                    saved += Saver.save(this, f)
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
                    detail = outcome.log?.takeLast(6000),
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
     * there, else from the page opened once more out of sight.
     */
    private fun runDirect(job: Job, urls: List<String>, work: File): Engine.Outcome {
        val id = job.id
        val page = job.referer
        val name = job.pageTitle ?: job.title ?: "video"
        val stopped = { isCancelled(id) }
        // What was asked and answered, for the record (which way worked, or why none did).
        val notes = java.util.Collections.synchronizedList(mutableListOf<String>())
        fun record(s: Direct.Source) = "[${s.via}] ${Direct.hostOf(s.url)}${Direct.pathOf(s.url)}\n" + synchronized(s.record) { s.record.joinToString("\n") }
        val refusing = mutableSetOf<String>()
        var first: Exception? = null
        var step: String? = null

        fun progress(done: Long, total: Long?, fraction: Float?, speed: Double?) {
            Store.update(id) {
                it.copy(
                    status = Status.DOWNLOADING, step = step, doneBytes = done, totalBytes = total, progress = fraction, speed = speed,
                    etaSec = if (speed != null && speed > 0 && total != null && total > done) ((total - done) / speed).toLong() else null,
                )
            }
            notifyProgress()
        }

        fun ask(sources: List<Direct.Source>): File? = try {
            if (sources.isEmpty()) null else Direct.downloadFirst(this, sources, File(work, "direct"), name, stopped, ::progress)
        } catch (e: Direct.Stopped) {
            throw e
        } catch (e: Exception) {
            if (first == null) first = e
            null
        } finally {
            sources.forEach {
                notes += record(it)
                refusing += it.refusedBy
            }
        }

        /** What the player of [l] gave the browser, or the file the page holds. */
        fun take(l: BrowserLine.Look, visit: Boolean): File? {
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
                        if (!visit && !l.isBest) throw java.io.IOException("더 좋은 화질이 따로 있음")
                        val started = SystemClock.elapsedRealtime()
                        val r = BrowserLine.record(l, visit, dir, stopped, { notes += "[$where] $it" }) { had, all, bytes ->
                            val secs = (SystemClock.elapsedRealtime() - started) / 1000.0
                            progress(bytes, null, if (all > 0) (had / all).toFloat().coerceIn(0f, 1f) else null, if (secs > 1) bytes / secs else null)
                        }
                        try {
                            val video = r.video?.let { t -> File(dir, "video.mp4").also(t::write) }
                            val audio = r.audio?.let { t -> File(dir, "audio.mp4").also(t::write) }
                            val main = video ?: audio ?: throw java.io.IOException("플레이어가 넣은 데이터가 없음")
                            Engine.remux(this, main, out, forceTs = false, audio = audio?.takeIf { video != null }, sameClock = true).also { video?.delete(); audio?.delete() }
                        } finally {
                            r.close()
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
                if (e is Recording.Protected || e.message == "is live") throw e
                return null
            }
        }

        Store.update(id) { it.copy(status = Status.DOWNLOADING, step = null, progress = null, speed = null, etaSec = null) }
        notifyProgress(force = true)
        var visit: BrowserLine.Visit? = null
        return try {
            val tab = BrowserLine.look(page, stopped)
            val kind = tab?.kind ?: MediaRequests.kindOn(page)
            notes += "재생 방식: " + (kind?.label ?: "모름 (이 페이지에서 영상이 재생되는 것을 보지 못함)") + if (tab == null) " / 보던 탭은 닫혔거나 다른 영상으로 넘어감" else ""
            tab?.lines?.let { notes += it }
            fun source(u: String, playerList: Boolean = false, onlyBrowser: Boolean = false) =
                MediaRequests.source(u, page, job.userAgent, job.mediaReferer, applicationContext, playerList, onlyBrowser)
            val used = tab?.list
            val sources = listOfNotNull(used?.let { source(it, playerList = true) }) + urls.filter { it != used }.map { source(it) }
            // On sites known to refuse, what is there already comes first.
            val known = urls.any { Direct.hostOf(it) in Store.browserHosts }
            var tabTried = tab == null
            var made: File? = null
            if (tab != null && known && tab.kind == BrowserLine.Kind.SCRIPT) {
                tabTried = true
                made = take(tab, visit = false)
            }
            made = made ?: ask(sources)
            if (made == null && tab != null && !tabTried) made = take(tab, visit = false)
            if (made == null && page?.startsWith("http") == true) {
                step = "PLAYER"
                Store.update(id) { it.copy(step = step, progress = null, speed = null, etaSec = null, doneBytes = null, totalBytes = null) }
                notifyProgress(force = true)
                fun open(): BrowserLine.Look {
                    visit?.close()
                    val v = BrowserLine.Visit(applicationContext, page).also { visit = it }
                    return v.start(stopped).also { l ->
                        notes += "[화면 뒤 페이지] 재생 방식: " + (l.kind?.label ?: "모름")
                        notes += l.lines
                    }
                }
                try {
                    val l = open()
                    // This visit has its own addresses. The page can fetch them side by side, which pays off for a long video.
                    fun list() = ask(
                        listOfNotNull(
                            l.list?.let { source(it, playerList = true, onlyBrowser = true) }
                                ?: l.address?.takeIf { it !in urls }?.let { source(it) }
                                ?: source(urls[0], onlyBrowser = true).takeIf { it.stream },
                        ),
                    )
                    if (l.kind == BrowserLine.Kind.SCRIPT && l.length <= SHORT_S) {
                        made = take(l, visit = true) ?: list()
                    } else {
                        // Addresses that work only once are used up by asking: the player gets new ones with a new visit.
                        made = list() ?: take(if (l.kind == BrowserLine.Kind.SCRIPT) open() else l, visit = true)
                    }
                    if (made == null && l.kind == BrowserLine.Kind.ITSELF) {
                        first = java.io.IOException(Errors.PLAIN + "이 영상은 브라우저가 직접 재생하고 영상 서버가 다른 요청을 모두 막아서 받을 수 없어요.")
                    }
                } catch (e: BrowserLine.NotStarted) {
                    notes += e.lines
                    notes += "[화면 뒤 페이지] 실패: ${e.message}"
                }
            }
            if (made != null) {
                if (refusing.isNotEmpty()) Store.browserHosts += refusing + Direct.hostOf(urls[0])
                Engine.Outcome(listOf(made!!), null, false, notes.joinToString("\n"), true)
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
                        title = if (fromFallback) it.title else ev.title ?: it.title, index = ev.index, count = ev.count,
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
                        title = if (fromFallback) it.title else ev.title ?: it.title,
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
                        status = Status.PROCESSING, step = ev.step, title = if (fromFallback) it.title else ev.title ?: it.title,
                        progress = null, speed = null, etaSec = null,
                    )
                }
            }
            notifyProgress()
        }
    }

    private fun fail(id: String, message: String, detail: String?) {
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
