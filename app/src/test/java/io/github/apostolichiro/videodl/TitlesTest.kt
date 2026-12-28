package io.github.apostolichiro.videodl

import io.github.apostolichiro.videodl.engine.PageData
import io.github.apostolichiro.videodl.engine.Titles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TitlesTest {
    @Test
    fun namesOfWaitingPagesAreNoTitles() {
        for (t in listOf(
            "확인 중", "확인 중...", "확인중입니다", "잠시만", "잠시만요…", "잠시만 기다려 주세요", "잠시만 기다려 주십시오...", "브라우저를 확인 중입니다. 잠시만 기다려 주세요.",
            "로딩 중", "로딩중...", "로딩", "불러오는 중", "페이지 이동 중", "보안 확인", "사람인지 확인", "사람인지 확인하는 중입니다…", "접속 중입니다", "연결 확인 중",
            "Just a moment...", "Loading…", "Please wait", "Please wait while we check your browser", "Checking your browser before accessing site.tv", "Attention Required! | Cloudflare",
            "One moment, please...", "DDoS-Guard", "Access denied", "403 Forbidden", "404 Not Found", "확인 중 | 사이트", "Just a moment... - site.tv",
            "https://site.tv/shorts?id=7", "shorts.site.tv", "items1.m3u8", "items1", "video", "Untitled", "undefined", "", "  ", "...", null,
        )) assertNull(t, Titles.clean(t))
    }

    @Test
    fun realNamesStay() {
        for (t in listOf(
            "로딩 중에 생긴 일", "확인 중요한 순간들", "잠시만 안녕", "잠시만 - 어반자카파 라이브", "준비", "이동", "안전 운전", "고양이가 문을 여는 영상", "Loading Dock Fails 2024", "쇼츠 모음 #3", "3분 요리",
            "영상 - 비 오는 날 산책", "video | My dog", "A moment in time",
        )) assertEquals(t, Titles.clean(t))
        assertEquals("제목 한 줄", Titles.clean("  <b>제목</b>\n 한\u00a0줄 "))
    }

    @Test
    fun theSitesOwnNameIsNoTitle() {
        assertNull(Titles.clean("사이트TV", "사이트TV"))
        assertNull(Titles.clean("사이트TV - 쇼츠", "사이트TV"))
        assertNull(Titles.clean("Site", null, "shorts.site.tv"))
        assertEquals("고양이 - 사이트TV", Titles.clean("고양이 - 사이트TV", "사이트TV"))
    }

    @Test
    fun picksInOrder() {
        val gate = Titles.Page(og = "확인 중", head = "본문 제목", doc = "확인 중")
        assertEquals("API 제목", Titles.pick(gate, "API 제목"))
        assertEquals("본문 제목", Titles.pick(gate, null))
        assertEquals("OG 제목", Titles.pick(gate.copy(og = "OG 제목"), "API 제목"))
        assertEquals("창 제목", Titles.pick(Titles.Page(doc = "창 제목"), "확인 중"))
        assertNull(Titles.pick(Titles.Page(doc = "잠시만 기다려 주세요"), null))
    }

    @Test
    fun readsTheNameOfThePagesVideoFromTheData() {
        val page = "https://shorts.site.tv/?id=77"
        val api = PageData.shortsApi(page)!!
        fun entry(id: Int, more: String) = """{"items_id":$id,"author":{"name":"작성자","title":"반장"},"category_name":"동물",$more,"video":{"play_addr":{"url_list":["https://cdn.tv/$id/items1.m3u8"]}}}"""
        fun title(more: String) = PageData.streams("""{"title":"목록","data":[${entry(76, "\"items_name\":\"다른 영상\"")},${entry(77, more)}]}""", page, api).title
        assertEquals("우리 집 고양이", title(""" "items_name":"우리 집 고양이" """))
        assertEquals("진짜 제목", title(""" "items_name":"이름","title":"진짜 제목","description":"설명" """))
        assertEquals("설명뿐", title(""" "items_name":"확인 중","description":"설명뿐" """))
        assertEquals("안쪽", title(""" "info":{"subject":"안쪽"} """))
        // Nothing of its own: not the list's, not the maker's, not the category's.
        assertNull(title(""" "views":12 """))
        // The smallest entry with the id and the address has no name, but what holds it does.
        val nested = """[{"title":"바깥 제목","media":{"id":77,"hls":"https://cdn.tv/77/items1.m3u8"}},{"title":"남의 제목","media":{"id":78,"hls":"https://cdn.tv/78/items1.m3u8"}}]"""
        assertEquals("바깥 제목", PageData.streams(nested, page, api).title)
    }

    @Test
    fun theNameInThePageAsTheServerSendsIt() {
        val p = Titles.ofHtml("""<html><head><title>프리미엄 | 사이트TV</title><META content="여름밤 산책 &amp; 야시장 &#39;1부&#39;" property="og:title"/><meta property='og:site_name' content='사이트TV'></head></html>""")
        assertEquals("여름밤 산책 & 야시장 '1부'", p.og)
        assertEquals("여름밤 산책 & 야시장 '1부'", Titles.pick(p, null, "site.tv"))
        assertEquals("프리미엄 | 사이트TV", p.doc)
        assertEquals(null, Titles.pick(Titles.ofHtml("<title>확인 중</title>"), null, "site.tv"))
    }
}
