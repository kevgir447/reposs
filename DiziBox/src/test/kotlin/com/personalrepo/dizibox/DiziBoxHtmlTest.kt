package com.personalrepo.dizibox

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Test

class DiziBoxHtmlTest {
    private val base = "https://www.dizibox.live"
    private val page = "$base/dizi/example/"

    @Test
    fun readsSeriesGenresWithoutNavigation() {
        val doc = Jsoup.parse("""
            <nav><a href="/tur/aksiyon/">Aksiyon</a></nav>
            <div class="tv-overview">
              <a href="/tur/dram/">Dram</a><a href="/tur/komedi/">Komedi</a>
            </div>
            <footer><a href="/tur/korku/">Korku</a></footer>
        """.trimIndent())
        assertEquals(setOf("dram", "komedi"), DiziBoxHtml.genres(doc))
    }

    @Test
    fun readsPlayerOptionsAndPreservesEncodedQueries() {
        val url = "$base/show-1-sezon-1-bolum/"
        val doc = Jsoup.parse("""
            <select class="woca-linkpages-dd">
              <option value="/show-1-sezon-1-bolum/" selected>DBX Pro</option>
              <option value="/show-1-sezon-1-bolum/?v=a%2Bb">Alternatif</option>
              <option value="javascript:void(0)">Geçersiz</option>
              <option value="https://other.example/video">Dış bağlantı</option>
            </select>
        """.trimIndent(), url)
        assertEquals(listOf(url, "$url?v=a%2Bb"), DiziBoxHtml.mirrors(doc, url, base))
    }

    @Test
    fun readsInlineEpisodesAndIgnoresUnrelatedLinks() {
        val doc = Jsoup.parse("""
            <div data-season="2">
              <a href="/example-2-sezon-3-bolum/">İzledim 2. Sezon 3. Bölüm</a>
              <a href="/example-2-sezon-3-bolum/#player">2. Sezon 3. Bölüm</a>
              <a href="https://other.example/1-bolum/">1. Bölüm</a>
              <a href="#season-2">2. Sezon</a>
              <a href="/example-2-sezon-4-bolum/">İzle</a>
            </div>
        """.trimIndent(), page)
        val episodes = DiziBoxHtml.episodes(doc, page, base)
        assertEquals(2, episodes.size)
        assertEquals(listOf(2, 2), episodes.map { it.season })
        assertEquals(listOf(3, 4), episodes.map { it.episode })
    }

    @Test
    fun onlyFollowsRealSeasonPages() {
        val doc = Jsoup.parse("""
            <div id="seasons-list">
              <a href="#s1">1. Sezon</a>
              <a href="/dizi/example/2-sezon/">2. Sezon</a>
              <a href="/example-2-sezon-1-bolum/">2. Sezon 1. Bölüm</a>
              <a href="https://other.example/3-sezon/">3. Sezon</a>
            </div>
        """.trimIndent(), page)
        assertEquals(listOf("$base/dizi/example/2-sezon/" to 2), DiziBoxHtml.seasons(doc, page, base))
    }

    @Test
    fun readsEpisodeCardsWithTitleAttributes() {
        val doc = Jsoup.parse("""<a href="/watch/abc" title="3. Sezon 7. Bölüm"><img src="x"></a>""", page)
        val episode = DiziBoxHtml.episodes(doc, page, base).single()
        assertEquals(3, episode.season)
        assertEquals(7, episode.episode)
    }
}
