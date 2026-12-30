package io.github.apostolichiro.videodl.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.apostolichiro.videodl.Downloads
import io.github.apostolichiro.videodl.InfoState
import io.github.apostolichiro.videodl.InstaPosts
import io.github.apostolichiro.videodl.Infos
import io.github.apostolichiro.videodl.Job
import io.github.apostolichiro.videodl.MediaRequests
import io.github.apostolichiro.videodl.NewJob
import io.github.apostolichiro.videodl.Origin
import io.github.apostolichiro.videodl.QuickMeta
import io.github.apostolichiro.videodl.SheetRequest
import io.github.apostolichiro.videodl.Status
import io.github.apostolichiro.videodl.Store
import io.github.apostolichiro.videodl.engine.Direct
import io.github.apostolichiro.videodl.engine.Estimate
import io.github.apostolichiro.videodl.engine.Feed
import io.github.apostolichiro.videodl.engine.Fmt
import io.github.apostolichiro.videodl.engine.Instagram
import io.github.apostolichiro.videodl.engine.Links
import io.github.apostolichiro.videodl.engine.Quality
import io.github.apostolichiro.videodl.engine.Sniff
import io.github.apostolichiro.videodl.engine.Streams
import io.github.apostolichiro.videodl.engine.Titles
import io.github.apostolichiro.videodl.engine.Web
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.delay
import io.github.apostolichiro.videodl.BuildConfig
import io.github.apostolichiro.videodl.Texts
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Bottom sheet: what the link holds, which quality, and [다운로드]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadSheet(req: SheetRequest, app: AppActions) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()

    // The browser may already be looking the page up; otherwise the sheet does it.
    val flow = remember(req) { req.info ?: MutableStateFlow<InfoState?>(null) }
    val shared by flow.collectAsStateWithLifecycle()
    var own by remember(req) { mutableStateOf<InfoState?>(null) }
    LaunchedEffect(req) {
        if (req.info == null && !req.feed) {
            own = InfoState.Loading
            own = Infos.fetch(ctx, req.url, req.referer, req.userAgent)
        }
    }
    // (Nobody but the browser knows anything about a short.)
    val info = if (req.feed) InfoState.Failed("") else if (req.info != null) shared ?: InfoState.Loading else own ?: InfoState.Loading
    val preview = (info as? InfoState.Ready)?.preview
    // What the browser found on the page, also when it only turns up while the sheet is open.
    var found by remember(req) { mutableStateOf(req.found) }
    LaunchedEffect(req) { req.live?.collect { if (it.isNotEmpty()) found = it } }
    var hints by remember(req) { mutableStateOf(req.hints?.value ?: Streams.Hints()) }
    LaunchedEffect(req) { req.hints?.collect { hints = it } }
    // An ordinary page whose video the browser caught: that stream is downloaded, asked for like the browser did,
    // and yt-dlp is only the backup (sites it knows, like Instagram, still go to it first: their played streams
    // are often picture-only pieces).
    val ordinary = req.origin == Origin.BROWSER && !Web.isVideoPage(req.url)
    val streamNow = ordinary && (Sniff.hasStream(found) || (preview == null && found.isNotEmpty()))
    // Of the videos the page played, the one that is the page's own (the one its address names or the longest; not an ad or a preview), best first.
    suspend fun choose(): List<Streams.Pick> = withContext(Dispatchers.IO) {
        Streams.rank(found, hints) { u -> Direct.playlist(MediaRequests.source(u, req.url, req.userAgent))?.also { MediaRequests.noteQualities(u, it) } }
    }
    val ranked by produceState<List<Streams.Pick>?>(null, found, hints) {
        value = null
        if (found.isNotEmpty()) value = choose()
    }
    val pick = ranked?.firstOrNull()
    val streamOrder = ranked?.map { it.url } ?: found
    val quick by produceState<QuickMeta.Meta?>(null, req.url) {
        // A feed calls itself something, not the video.
        if (!req.feed) value = withContext(Dispatchers.IO) { QuickMeta.fetch(req.url) }
    }
    // The browser saw the real page; the app asking for it by itself may only get the one that checks the browser.
    val live by (req.name ?: remember(req) { MutableStateFlow<String?>(null) }).collectAsStateWithLifecycle()
    val name = live ?: quick?.title ?: Titles.clean(preview?.title) ?: Titles.clean(req.pageTitle)
    // Instagram posts can be photos or albums, which yt-dlp doesn't know: those are read from Instagram itself.
    val insta by produceState(InstaPosts.cached(req.url), req.url) {
        if (value == null && Instagram.mayHavePhotos(req.url)) value = InstaPosts.get(req.url, req.userAgent)
    }
    val photos = insta?.takeIf { it.hasPhotos }

    // Always the best there is.
    val quality = Quality.BEST
    val jobs by Store.jobs.collectAsStateWithLifecycle()
    val jobsKey = jobs.map { it.id to it.status }.hashCode()
    // The same video is never downloaded twice: finished (and still on the phone), or still going.
    // In a feed that goes by the video, never by the page: its address can stay the same for all of them.
    val video = req.video
    val dup by produceState<Job?>(null, req.url, quality, jobsKey, video, hints) {
        value = withContext(Dispatchers.IO) { Downloads.duplicateOf(ctx, req.url, quality, req.origin, req.referer, video, hints.own.toList()) }
    }
    // Which video the app takes this for and why, and what it was compared with.
    val checked = if (!req.feed || video == null) null else dup?.let { d ->
        "겹친 기록 ${d.id.take(8)} (${Downloads.sameVideo(d, video, hints.own.toList())}, 그 기록의 기준 ${d.video ?: "없음"}, ${Texts.title(d).take(30)})"
    } ?: "겹친 기록 없음"
    val done = dup?.status == Status.DONE

    fun close(after: () -> Unit = {}) {
        scope.launch { state.hide() }.invokeOnCompletion {
            Store.sheet.value = null
            after()
        }
    }

    // The rest of the video is loaded while this is read, unless it's there already.
    val going = remember(req) { java.util.concurrent.atomic.AtomicBoolean(false) }
    val there by rememberUpdatedState(dup != null)
    LaunchedEffect(req) {
        delay(200)
        if (!there) req.ahead?.invoke(true)
    }
    DisposableEffect(req) {
        onDispose { if (!going.get()) req.ahead?.invoke(false) }
    }

    fun start(n: NewJob) {
        going.set(true)
        close { app.download(n) }
    }

    ModalBottomSheet(
        onDismissRequest = { Store.sheet.value = null },
        sheetState = state,
        containerColor = colors.background,
        dragHandle = {
            Box(Modifier.padding(top = 10.dp, bottom = 6.dp).size(width = 36.dp, height = 4.dp).clip(CircleShape).background(colors.outline))
        },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 28.dp)) {
            Header(info, req, quick, name, streamNow, pick?.seconds, photos, ordinary, found)
            Spacer(Modifier.height(18.dp))

            // What "최고 화질" comes to for this video, once the lookup knows.
            // An ordinary page with nothing to download yet: its address alone isn't a video.
            val nothingYet = ordinary && !streamNow && preview == null && photos == null && dup == null && !req.ready
            val best = preview?.choices?.get(Quality.BEST)
            val detail = when {
                photos != null -> photos.summary
                // (Addresses that may be another short's say nothing about this one.)
                req.feed && hints.own.isEmpty() -> ""
                streamNow -> listOfNotNull(pick?.height?.let { "${it}p" }, pick?.seconds?.let { "길이 " + durationText(it.toLong()) }).joinToString(" · ")
                info is InfoState.Loading -> "확인 중…"
                best != null -> listOfNotNull(Estimate.resLabel(best.res), best.bytes?.let { "약 " + Fmt.size(it) }).joinToString(" · ")
                else -> ""
            }
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).border(1.dp, colors.outlineVariant, RoundedCornerShape(16.dp))
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(if (photos != null) "원본 크기로 받아요" else "최고 화질로 받아요", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }

            dup?.let {
                Text(
                    if (done) (if (photos != null) "이미 받은 게시물이에요" else "이미 받은 영상이에요") else if (it.status == Status.PAUSED) "받다가 멈춰 있어요 (일시정지했거나 앱이 꺼졌어요)" else "지금 받고 있어요",
                    style = MaterialTheme.typography.bodySmall, color = colors.tertiary, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 12.dp, start = 4.dp),
                )
            }

            if (checked != null) Text(
                "확인용 ${BuildConfig.VERSION_NAME}: url_id=${req.urlId ?: "없음"} · items_id=" + Feed.numberOf(video).let { n ->
                    if (n == null) "찾는 중 (${if (req.urlId != null) "화면 제목이 ${req.urlId}번과 다름" else "주소에 번호 없음"})" else if (req.urlId != null && n != req.urlId) "$n (화면의 쇼츠, 주소는 안 바뀜)" else n
                } + " · 기준 ${video?.take(60)} · 찾은 주소 ${found.size}개 · ${if (req.ready || found.isNotEmpty()) "버튼 켜짐" else "버튼 꺼짐 (번호도 제목도 없음)"} · $checked",
                style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, maxLines = 5, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 10.dp, start = 4.dp).clickable { app.copy("${req.trace}\n중복 검사: $checked\n제목: ${name ?: "없음"}") },
            )

            Spacer(Modifier.height(14.dp))
            val label = when {
                dup != null && done -> if (photos != null) "받은 사진 보기" else "받은 영상 보기"
                dup?.status == Status.PAUSED -> "이어서 받기"
                dup != null -> "받는 중 보기"
                photos != null -> if (photos.items.size == 1) "사진 다운로드" else "${photos.items.size}개 모두 다운로드"
                nothingYet && req.feed -> "다시 찾기"
                nothingYet -> if (info is InfoState.Loading) "영상 찾는 중…" else "영상을 먼저 재생해 주세요"
                !streamNow && preview?.isPlaylist == true -> "${preview.playlistCount}개 모두 다운로드"
                else -> "다운로드"
            }
            Box(
                Modifier.fillMaxWidth().height(54.dp).clip(RoundedCornerShape(16.dp))
                    .then(if (nothingYet) Modifier.background(LocalAccents.current.fabIdle) else Modifier.background(LocalAccents.current.fab))
                    .clickable(enabled = !(nothingYet && info is InfoState.Loading)) {
                        val d = dup
                        when {
                            d != null && done -> close { d.files.firstOrNull()?.let { f -> app.play(d, f) } }
                            d?.status == Status.PAUSED -> close {
                                app.resume(d.id)
                                Store.notice.value = Downloads.duplicateNotice(d)
                            }
                            d != null -> close { Store.tab.value = Store.TAB_PROGRESS }
                            nothingYet && req.retry != null -> scope.launch { req.retry.invoke() }
                            nothingYet -> close { Store.notice.value = "이 페이지에서 아직 영상을 못 찾았어요. 영상을 재생한 뒤 다시 눌러 주세요." }
                            photos != null -> start(
                                NewJob(
                                    url = req.url, quality = quality, origin = req.origin, referer = req.referer, pageTitle = req.pageTitle,
                                    userAgent = req.userAgent, title = photos.title, thumbnail = photos.cover,
                                ),
                            )
                            req.feed -> scope.launch {
                                // By what was on screen when the button was pressed, whatever the feed shows by now. The
                                // addresses only when they are this video's for sure, or when there is no number to go by.
                                val sure = req.hints?.value?.own.orEmpty().toList()
                                val chosen = sure.ifEmpty { null }
                                    ?: if (Feed.numberOf(video) != null) emptyList() else ranked?.map { it.url }?.ifEmpty { null } ?: found
                                start(
                                    NewJob(
                                        url = chosen.firstOrNull() ?: req.url, quality = quality, origin = Origin.STREAM, referer = req.url,
                                        pageTitle = name, userAgent = req.userAgent, fallbacks = chosen.drop(1), title = name, thumbnail = req.pageImage,
                                        mediaReferer = chosen.firstOrNull()?.let(MediaRequests::refererOf), video = video,
                                        trace = "${req.trace}\n중복 검사: $checked", guess = sure.isEmpty(),
                                    ),
                                )
                            }
                            streamNow -> scope.launch {
                                // Pressed before the right video was picked: pick it now (a moment at most).
                                val chosen = ranked?.map { it.url }?.ifEmpty { null }
                                    ?: withTimeoutOrNull(3_000) { choose() }?.map { it.url }?.ifEmpty { null } ?: found
                                start(
                                    NewJob(
                                        url = chosen.first(), quality = quality, origin = Origin.STREAM, referer = req.url,
                                        pageTitle = name, userAgent = req.userAgent, fallbacks = chosen.drop(1),
                                        title = name, thumbnail = req.pageImage ?: quick?.image ?: preview?.thumbnail,
                                        mediaReferer = MediaRequests.refererOf(chosen.first()),
                                    ),
                                )
                            }
                            else -> start(
                                NewJob(
                                    url = req.url, quality = quality, origin = req.origin, referer = req.referer, pageTitle = req.pageTitle,
                                    userAgent = req.userAgent, fallbacks = streamOrder, title = preview?.title, thumbnail = preview?.thumbnail,
                                ),
                            )
                        }
                    }
                    .semantics { contentDescription = if (dup == null) "다운로드" else label },
                contentAlignment = Alignment.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (dup != null) Icons.Rounded.PlayArrow else AppIcons.Download, null, tint = Color.White, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(label, color = Color.White, style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}

@Composable
private fun Header(info: InfoState, req: SheetRequest, quick: QuickMeta.Meta?, name: String?, streamNow: Boolean, streamSeconds: Double?, photos: Instagram.Post?, ordinary: Boolean, found: List<String>) {
    val colors = MaterialTheme.colorScheme
    val p = (info as? InfoState.Ready)?.preview
    // While yt-dlp is still looking, the page's own title and picture stand in.
    // (A feed's address says nothing about the video; its name comes with the site's data.)
    var waited by remember(req) { mutableStateOf(false) }
    LaunchedEffect(req) {
        delay(4_000)
        waited = true
    }
    val title = photos?.title ?: p?.title?.takeIf { !ordinary } ?: name ?: (if (req.feed && !waited) "제목 찾는 중…" else Texts.short(req.video)) ?: Links.host(req.url)
    val picture = photos?.cover ?: p?.thumbnail ?: req.pageImage ?: quick?.image
    Row(verticalAlignment = Alignment.CenterVertically) {
        ThumbBox(netImage(picture), 128.dp, 72.dp, AppIcons.Movie, if (photos != null) null else (p?.duration ?: streamSeconds)?.let { durationText(it.toLong()) })
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f).heightIn(min = 72.dp), verticalArrangement = Arrangement.Center) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (photos != null) {
                Text(
                    listOfNotNull(photos.owner?.let { "@$it" }, photos.summary).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = colors.tertiary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 3.dp),
                )
            } else if (req.feed) {
                val ok = req.ready || found.isNotEmpty()
                Text(
                    if (ok) req.doubt ?: "지금 화면에 있는 쇼츠를 받아요"
                    else "지금 화면의 쇼츠를 알아내지 못했어요. 이 창을 닫고 영상을 한 번 재생한 뒤 다시 누르거나 [다시 찾기]를 눌러 주세요.",
                    style = MaterialTheme.typography.bodySmall, color = if (ok && req.doubt == null) colors.tertiary else colors.error, modifier = Modifier.padding(top = 3.dp),
                )
            } else if (ordinary && !streamNow && info !is InfoState.Ready) {
                Text(
                    if (info is InfoState.Loading) "이 페이지에서 영상을 찾고 있어요."
                    else "아직 영상을 못 찾았어요. 이 창을 닫고 영상을 재생하면 파란 버튼이 켜져요.",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 3.dp),
                )
            } else when (info) {
                InfoState.Loading -> if (streamNow) {
                    Text("페이지에서 재생된 영상을 바로 받을 수 있어요", style = MaterialTheme.typography.bodySmall, color = colors.tertiary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp))
                } else Row(Modifier.padding(top = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp, color = colors.primary)
                    Spacer(Modifier.width(6.dp))
                    Text("용량 확인 중 · 기다리지 않고 받아도 돼요", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                is InfoState.Ready -> {
                    val pv = info.preview
                    val meta = listOfNotNull(
                        pv.uploader,
                        pv.playlistCount?.let { "재생목록 · 영상 ${it}개" },
                        Links.host(req.url).takeIf { pv.uploader == null },
                    ).joinToString(" · ")
                    if (meta.isNotEmpty()) {
                        Text(meta, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp))
                    }
                }
                is InfoState.Failed -> Text(
                    if (streamNow) "페이지에서 재생된 영상을 바로 받을 수 있어요"
                    else if (found.isNotEmpty()) "[다운로드]를 누르면 이 페이지가 재생한 영상으로 받아요."
                    else "바로 받을 영상을 못 찾았어요. 영상을 한 번 재생한 뒤 다시 눌러 보거나, 그래도 [다운로드]를 눌러 보세요.",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 3.dp),
                )
            }
        }
    }
}
