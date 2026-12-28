package io.github.apostolichiro.videodl.engine

/**
 * Follows which video of a feed is on screen, and what is known about each of them. Sites do this in different ways:
 * some change the address with every swipe (before or after the next video starts), some never do. The number in the
 * address counts at once when it changes, and stays the video's until the name on the screen says that it is another. Everything known about
 * a number is kept for when someone swipes back to it.
 */
class ShortTracker {
    /**
     * [id]: the video's number, null when nothing says which one it is. [page]: the address of this very video.
     * [video]: its identity, never that of another one. [cur]: its source in the page, "" while it isn't certain that
     * what plays is this one. [how]: what said so.
     */
    data class Short(val id: String?, val page: String, val video: String, val cur: String, val how: String)

    /** What the page says is on screen: the source [cur] of the video; [dom]: its number by what is around it ([sure]: by its stream); [list]: the playlist its player uses, when there's no doubt about it; [slot]: where on the page it is, with its length and the words there; [away]: places that are still on the page, but out of sight. [byTitle]: [dom] was told by its name on the video; [shown]: all numbers whose names can be read there; [title]: the name that can be read there. */
    data class Seen(val cur: String, val dom: String? = null, val sure: Boolean = false, val list: String? = null, val slot: String? = null, val away: List<String> = emptyList(), val byTitle: Boolean = false, val shown: Set<String> = emptySet(), val title: String? = null)

    @Volatile var address = ""
        private set
    @Volatile var now: Short? = null
        private set
    /** What is on screen may already be the next one: asking again in a moment will tell. */
    @Volatile var unsure = false
        private set
    /** Why the number isn't known, "" when it is. */
    @Volatile var why = ""
        private set
    /** Videos were swiped away and the address stayed. */
    private var still = false
    /** The video the page was opened with. */
    var first: String? = null
        private set
    /** The site changes the address with every swipe: then that is what counts. */
    var follows = false
        private set

    /** Which number every source turned out to have. */
    private val sources = LinkedHashMap<String, String>()
    /** Nothing was seen playing yet: what does first is what the page was opened with. */
    private var fresh = true
    /** Where the last one with a number was, and which that was. */
    private var lastSlot: Pair<String, String>? = null
    /** Where each number, and each source, was on the page. */
    private val places = HashMap<String, String>()
    /** The name that could be read on each number's video when it was certain which one that was. */
    private val written = HashMap<String, String>()
    /** The source that started playing last. */
    private var latest = ""
    /** The sources that started just before the address went on to a number: likely that number's. */
    private val likely = HashMap<String, String>()
    /** The sources the address did not follow: a player that started over. */
    private val stayed = HashSet<String>()
    /** The playlist of every source. */
    private val listOf = LinkedHashMap<String, String>()
    /** The playlists the player used for a video (by identity). */
    private val played = LinkedHashMap<String, String>()
    /** Whose stream is whose: [Feed.streamKey] to identity. */
    private val owners = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val items = LinkedHashMap<String, Feed.Item>()
    private val steps = ArrayDeque<String>()

    /** What happened, oldest first, for the record. */
    val log: List<String> get() = synchronized(steps) { steps.toList() }

    private fun note(s: String) = synchronized(steps) {
        if (steps.lastOrNull() != s) steps += s
        while (steps.size > 12) steps.removeFirst()
    }

    fun item(id: String?): Feed.Item? = id?.let { items[it] }
    fun known(): List<Feed.Item> = items.values.toList().takeLast(150)

    /** A page was loaded. */
    fun loaded(url: String) {
        sources.clear()
        fresh = true
        unsure = false
        still = false
        why = ""
        lastSlot = null
        latest = ""
        likely.clear()
        places.clear()
        written.clear()
        stayed.clear()
        listOf.clear()
        played.clear()
        owners.clear()
        items.clear()
        follows = false
        address = url
        first = if (Feed.isFeed(url)) Feed.idIn(url) else null
        synchronized(steps) { steps.clear() }
        now = if (Feed.isFeed(url)) byAddress() else null
        note("페이지 열림 ${first ?: "(번호 없음)"}")
    }

    /** The address changed without loading a page. True when another video is meant now. */
    fun moved(url: String): Boolean {
        if (url == address) return false
        val before = if (Feed.isFeed(address)) Feed.idIn(address) else null
        address = url
        if (!Feed.isFeed(url)) {
            now = null
            return true
        }
        val id = Feed.idIn(url)
        if (now != null && (id == null || id == before)) return false
        if (before != null) {
            follows = true
            still = false
            // Some sites start the next video first and change the address after that.
            if (id != null && latest.isNotEmpty() && latest !in sources && latest !in stayed && taken(before)) likely[id] = latest
        }
        note("주소 $before→$id")
        unsure = false
        why = ""
        // At once: whatever still plays, this is the one the person went to.
        now = byAddress()
        return true
    }

    /** The source [cur] started playing. */
    fun started(cur: String) {
        latest = cur
    }

    /** Whether a source is known for [id], perhaps another than [cur]. */
    private fun taken(id: String, cur: String? = null) = id in sources.values || likely[id]?.let { it != cur } == true

    private fun byAddress(): Short {
        val id = Feed.idIn(address) ?: return Short(null, address, Feed.NOBODY, "", "모름")
        return Short(id, address, Feed.identity(address, id), "", "주소")
    }

    private fun remember(cur: String, id: String, list: String?) {
        sources[cur] = id
        while (sources.size > 200) sources.remove(sources.keys.first())
        if (list != null) own(Feed.identity(address, id), list)
    }

    private fun own(video: String, list: String) {
        played[video] = list
        while (played.size > 200) played.remove(played.keys.first())
        owners[Feed.streamKey(list)] = video
    }

    private fun settle(id: String, seen: Seen?, how: String) {
        if (seen != null) {
            remember(seen.cur, id, seen.list)
            lastSlot = seen.slot?.let { it to id }
            seen.slot?.let { places[id] = it }
            seen.title?.let { written.putIfAbsent(id, it) }
        }
        now = Short(id, Feed.pageOf(address, id) ?: address, Feed.identity(address, id), seen?.cur ?: "", how)
        note("화면 $id ($how)" + if (seen == null) ", 재생 중인 영상과는 못 맞춤" else "")
    }

    /** What plays has no number: its playlist is what tells it from others, or else its source in the page. */
    private fun unknown(seen: Seen, because: String) {
        why = because
        val video = seen.title?.let { Feed.named(address, it) } ?: seen.list?.let(Feed::identity) ?: Feed.unknown(seen.cur)
        if (seen.list != null && !Feed.isNamed(video)) own(video, seen.list)
        if (lastSlot?.first != seen.slot) lastSlot = null
        now = Short(null, address, video, seen.cur, "모름")
        note("번호 모름: $because")
    }

    /** Another video than the address's, without a number so far: known by the name that is written on it. */
    private fun byName(s: Seen, named: String?): Boolean {
        val video = s.title?.let { Feed.named(address, it) } ?: return false
        why = if (named != null) "주소는 ${named}번 그대로인데 화면의 제목은 ${named}번의 제목이 아님" else "주소에 번호가 없음"
        sources.remove(s.cur)
        now = Short(null, address, video, s.cur, "화면 제목")
        note("화면 제목으로 구별: ${s.title.take(30)}")
        return true
    }

    /** Whether the video on screen carries the name the site gives [id]; null when that can't be told. */
    private fun carries(id: String, s: Seen): Boolean? = when {
        id in s.shown -> true
        s.title == null -> null
        written[id]?.let { Feed.named(address, it) != null && Feed.named(address, it) == Feed.named(address, s.title) } == true -> true
        item(id)?.title == null && written[id] == null -> null
        else -> false
    }

    /** Whether [a] and [b] (see [Seen.slot]) are different slides of the page for sure. */
    private fun elsewhere(a: String?, b: String?): Boolean =
        a != null && b != null && a.substringBefore('|').split(',').toSet().intersect(b.substringBefore('|').split(',').toSet()).isEmpty()

    /** The slide [place] is still there, but was moved out of sight. */
    private fun away(place: String?, s: Seen): Boolean =
        elsewhere(place, s.slot) && place!!.substringBefore('|').split(',').any { it in s.away }

    /** Nothing but the source changed: the player started over. */
    private fun samePlace(a: String?, b: String?): Boolean = a != null && b != null && !elsewhere(a, b) && !longer(a, b)

    private fun longer(a: String?, b: String?): Boolean {
        fun tenths(x: String?) = x?.split('|')?.getOrNull(1)?.toIntOrNull()
        return kotlin.math.abs((tenths(a) ?: return false) - (tenths(b) ?: return false)) > 3
    }

    /** The number of the source [s], as far as it was seen before. */
    private fun before(s: Seen): String? {
        val byList = s.list?.let { owners[Feed.streamKey(it)] }?.takeIf { it.startsWith("id:") }?.substringAfterLast(':')
        if (byList != null) return byList
        // One source can get another video.
        if (s.list != null && listOf[s.cur]?.let { Feed.sameStream(it, s.list) } == false) sources.remove(s.cur)
        if (away(places[s.cur], s)) sources.remove(s.cur)
        // A player that starts over: a new source, and everything else is as it was.
        return sources[s.cur] ?: lastSlot?.takeIf { s.slot != null && it.first == s.slot && (s.list == null || played[Feed.identity(address, it.second)]?.let { l -> Feed.differs(l, s.list) } != true) }?.second
    }

    /** True when this should be asked again in a moment ([waited]: how often it was already, for the same video at the same address). */
    fun seen(s: Seen, waited: Int): Boolean {
        if (s.cur.isEmpty() || !Feed.isFeed(address)) return false
        latest = s.cur
        val named = Feed.idIn(address)
        val had = before(s)
        if (s.list != null) listOf[s.cur] = s.list
        if (s.slot != null) places[s.cur] = s.slot
        if (places.size > 500) places.clear()
        while (listOf.size > 200) listOf.remove(listOf.keys.first())
        val right = named?.let { carries(it, s) }
        // One source can get another video: what is written on it now counts for more than what it was before.
        val told = s.dom?.takeIf { s.sure || s.byTitle }
        val says = if (right == true || (named != null && had == named && right == null)) named else told ?: had ?: s.dom
        fun how(id: String) = if (id == told && s.byTitle) "화면 제목" else if (id == told) "사이트 데이터" else if (id == had) "아까 본 영상" else "화면"
        unsure = false
        why = ""
        if (named == null) {
            fresh = false
            if (says != null) settle(says, s, how(says)) else if (!byName(s, null)) unknown(s, "주소에 번호가 없고, 화면에서도 번호와 제목을 못 찾음")
            return says == null && waited < 2
        }
        val first = fresh && !follows
        fresh = false
        val other = says != null && says != named
        val wrong = right == false
        // A new source while the address's video has one already: it started over, or the address follows in a moment.
        val late = says == null && taken(named, s.cur)
        val place = places[named]
        // It looks like another video: the slide of the address's one was swiped away, or it is as long as another.
        val left = !first && right != true && (away(place, s) || (!follows && late && longer(place, s.slot)))
        when {
            says == named || (first && !(other && wrong)) -> {
                settle(named, s, if (right == true) "주소와 화면 제목" else if (says == named) "주소와 화면" else "주소")
                // Its name often is written there a moment later. It tells this one from the next.
                return s.title == null && written[named] == null && waited < 4
            }
            // Sites whose address stays while people swipe on: what is on screen has another number.
            !follows && other && (left || wrong || sources[s.cur].let { it != null && it != named }) -> settle(says!!, s, how(says))
            still && left && wrong && says == null && byName(s, named) -> return waited < 2
            // Give it a moment: often the one before still plays, or the address follows the video. Until then it is the address's.
            waited < (if (says == null && (!late || samePlace(place, s.slot)) && !left) 2 else if (left && !follows) 3 else 5) -> {
                settle(named, null, "주소")
                unsure = other || left || (late && !samePlace(place, s.slot))
                return true
            }
            left && other && told != null -> settle(says!!, s, how(says))
            left -> {
                still = !follows
                // Only the site's own name for the number can prove the address wrong. Without that proof the address counts.
                if (!wrong || !byName(s, named)) {
                    settle(named, null, "주소")
                    why = "화면이 다른 쇼츠로 넘어간 것 같지만 제목으로 확인하지 못해 주소의 번호를 씀"
                }
            }
            says == null -> {
                if (late) stayed += s.cur
                // (The address stayed, and no other source was ever seen to be its video: then it is this one.)
                settle(named, s.takeIf { !late || named !in sources.values || samePlace(place, s.slot) }, "주소")
            }
            // The site may call its videos something else in its data than in its addresses. The address counts.
            else -> settle(named, s.takeIf { says !in sources.values && s.cur !in sources }, "주소")
        }
        return false
    }

    /** What the site's data says about a video. */
    fun learn(i: Feed.Item) {
        val old = items.remove(i.id)
        items[i.id] = if (old == null) i else Feed.Item(i.id, (if (i.urls.isEmpty()) old.title ?: i.title else i.title ?: old.title), i.urls.ifEmpty { old.urls }, i.cover ?: old.cover, i.seconds ?: old.seconds)
        while (items.size > 300) items.remove(items.keys.first())
        i.urls.forEach { owners[Feed.streamKey(it)] = Feed.identity(address, i.id) }
    }

    /** The streams that are the video [s] for sure, those the site's data gives first. */
    fun streams(s: Short): List<String> = (item(s.id)?.urls.orEmpty() + listOfNotNull(played[s.video])).distinct()

    /** Whether [stream] is known to be another video than [video]. */
    fun isOthers(stream: String, video: String): Boolean = owners[Feed.streamKey(stream)]?.let { it != video } == true
}
