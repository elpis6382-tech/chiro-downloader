package io.github.apostolichiro.videodl.engine

/**
 * Which of a page's names is the video's. Many sites first show a page that checks the browser ("확인 중",
 * "Just a moment..."): its name, and names like "로딩 중", say nothing about the video.
 */
object Titles {
    private const val WAIT = "(?:잠시만|잠깐만|조금만)(?:요|기다려주세요|기다려주십시오|기다리세요|기다려요)?|기다려주세요|기다려주십시오"
    private const val WHAT = "브라우저|보안|접속|연결|페이지|사용자|자동|로봇|사람|쿠키|안전|방문자"

    /** What a page says about itself. [og]: og:title. [head]: the heading in the text. [doc]: the window's title. [site]: the site's name. */
    data class Page(val og: String? = null, val head: String? = null, val doc: String? = null, val site: String? = null)

    /** Whole names (lowercase, only letters and digits) of pages that are waiting for something, or of nothing. */
    private val waiting = Regex(
        """($WAIT)?(웹)?($WHAT)?(을|를|이|가|인지|여부|로)?(확인|검사|인증|로딩|로드|불러오는|이동|접속|연결|준비|처리)(하는|하고있는)?중(입니다|이에요|이예요)?($WAIT)?""" +
            """|($WHAT)(인지|여부)?(확인|검사|인증)(이필요합니다|필요)?|$WAIT|로딩""" +
            """|just(a|one)moment(please)?|(a|one)moment(please)?|pleasewait.*|(now)?loading|redirecting.*|checking(your|the|if)?(browser|connection|the).*""" +
            """|(verifying|verify)(you|your|that|human|browser|connection|device).*|attentionrequired.*|(ddos|bot)(guard|protection).*""" +
            """|security(check|verification)|(human|browser)(check|verification)|accessdenied|forbidden|403(forbidden)?|404(notfound)?|error|notfound""" +
            """|untitled|notitle|undefined|null|nan|index|home|홈|제목없음|무제|video|영상|동영상|비디오|shorts?|쇼츠|player|플레이어|items?\d*|master|playlist""",
    )
    private val between = Regex("""\s+[|–—·•»:-]\s+|\s*[|｜]\s*""")
    private val tag = Regex("""<[^>]{1,200}>""")
    private val address = Regex("""^(https?://|www\.)\S*$|^[\w-]+(\.[\w-]+)+(/\S*)?$""", RegexOption.IGNORE_CASE)

    private fun bare(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    private fun isNothing(s: String): Boolean = bare(s).let { it.isEmpty() || waiting.matches(it) }

    /** [title] tidied up, or null when it isn't a video's name. [site]: the site's own name or address, which isn't one either. */
    fun clean(title: String?, vararg site: String?): String? {
        val t = title?.replace(tag, " ")?.replace(Regex("""[\s\u00a0\u200b-\u200f\u2060\ufeff]+"""), " ")?.trim() ?: return null
        if (t.isEmpty() || address.matches(t) || isNothing(t)) return null
        val parts = t.split(between).filter { it.isNotBlank() }
        val names = site.filterNotNull().flatMap { listOf(bare(it), bare(it.removePrefix("www.").removePrefix("m.").removePrefix("shorts.").substringBeforeLast('.'))) }.filter { it.length > 1 }
        // "확인 중 | 사이트" is still the page that checks; "사이트 - 쇼츠" is only the site.
        // (What follows is then one word; a name of several words can well start with "잠시만".)
        if (parts.isEmpty() || (parts.size == 2 && isNothing(parts[0]) && bare(parts[0]) !in GENERIC && ' ' !in parts[1].trim())) return null
        if (parts.all { bare(it) in names || isNothing(it) }) return null
        return t.take(200)
    }

    private val metaTag = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
    private fun attribute(tag: String, name: String) =
        Regex("""\b$name\s*=\s*("([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE).find(tag)?.let { it.groupValues[2] + it.groupValues[3] }
    private fun plain(s: String) = Regex("""&(#x?[0-9a-fA-F]+|\w+);""").replace(s) { m ->
        val e = m.groupValues[1]
        when {
            e.startsWith("#x", true) -> e.drop(2).toIntOrNull(16)?.let { String(Character.toChars(it)) }
            e.startsWith("#") -> e.drop(1).toIntOrNull()?.let { String(Character.toChars(it)) }
            else -> mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ", "middot" to "·", "hellip" to "…")[e.lowercase()]
        } ?: m.value
    }

    /** What the page [html] calls itself, as the server sent it. */
    fun ofHtml(html: String): Page {
        val tags = metaTag.findAll(html).map { it.value }.take(200).toList()
        fun meta(name: String) = tags.firstOrNull { (attribute(it, "property") ?: attribute(it, "name")).equals(name, true) }?.let { attribute(it, "content") }?.let(::plain)?.ifBlank { null }
        val doc = Regex("""<title\b[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(html)?.groupValues?.get(1)?.let(::plain)
        return Page(og = meta("og:title") ?: meta("twitter:title"), doc = doc, site = meta("og:site_name"))
    }

    private val GENERIC = setOf("영상", "동영상", "비디오", "video", "쇼츠", "short", "shorts", "홈", "home")

    /** The video's name out of what is known, in this order: og:title, the site's data ([api]), the text's heading, the window's title. */
    fun pick(page: Page?, api: String?, vararg host: String?): String? {
        val site = arrayOf(page?.site, *host)
        return clean(page?.og, *site) ?: clean(api, *site) ?: clean(page?.head, *site) ?: clean(page?.doc, *site)
    }
}
