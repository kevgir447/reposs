package com.personalrepo.hdfilmcehennemi

import android.util.Log
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.personalrepo.shared.BrowserFetcher
import com.personalrepo.shared.DynamicMainAPI
import com.personalrepo.shared.SourceSpec
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class HDFilmCehennemiProvider : DynamicMainAPI(SPEC) {
    override var mainUrl = "https://www.hdfilmcehennemi.is"
    override var name = "HDFilmCehennemi"
    override val hasMainPage = true
    override var lang = "tr"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override var sequentialMainPage = true
    override var sequentialMainPageDelay = 120L
    override var sequentialMainPageScrollDelay = 120L

    private val cloudflareKiller by lazy { CloudflareKiller() }
    private val browserHosts: ConcurrentHashMap<String, Long> = ConcurrentHashMap()

    private fun isBrowserHost(host: String): Boolean {
        val until = browserHosts[host] ?: return false
        if (System.currentTimeMillis() < until) return true
        browserHosts.remove(host, until)
        return false
    }

    private fun markBrowserHost(host: String) {
        browserHosts[host] = System.currentTimeMillis() + BROWSER_HOST_TTL_MS
    }

    private fun looksLikeChallenge(code: Int, cfMitigated: String?, body: String): Boolean {
        if (cfMitigated.equals("challenge", ignoreCase = true)) return true
        if (code != 403 && code != 503) return false
        return body.contains("Just a moment", ignoreCase = true) ||
            body.contains("challenges.cloudflare.com", ignoreCase = true) ||
            body.contains("cf-chl-", ignoreCase = true)
    }

    private suspend fun fetchText(
        url: String,
        base: String,
        referer: String = base,
        extraHeaders: Map<String, String> = emptyMap(),
    ): String {
        val host = URI(url).host ?: ""
        if (!isBrowserHost(host)) {
            val headers = getHeaders(referer) + extraHeaders
            val res = app.get(url, headers = headers, timeout = HTTP_TIMEOUT_S)
            val text = res.text
            if (res.code in 200..299 && !looksLikeChallenge(res.code, res.headers["Cf-Mitigated"], text)) {
                return text
            }
            if (res.code != 403 && res.code != 503 && !looksLikeChallenge(res.code, res.headers["Cf-Mitigated"], text)) {
                throw IOException("HDFilmCehennemi HTTP ${res.code}: $url")
            }
            try {
                val cfRes = app.get(
                    url,
                    headers = headers,
                    interceptor = cloudflareKiller,
                    timeout = 25L
                )
                val cfText = cfRes.text
                if (cfRes.code in 200..299 && !looksLikeChallenge(cfRes.code, cfRes.headers["Cf-Mitigated"], cfText)) {
                    return cfText
                }
            } catch (e: Exception) {
                Log.w(TAG, "CloudflareKiller başarısız, BrowserFetcher'a geçiliyor: ${e.message}")
            }
            Log.w(TAG, "Doğrudan istek ${res.code} ile engellendi, tarayıcıya geçiliyor: $host")
            markBrowserHost(host)
        }
        val r = BrowserFetcher.fetch(url, method = "GET", headers = extraHeaders)
        if (looksLikeChallenge(r.status, null, r.body)) throw IOException(CF_FAILED_MESSAGE)
        if (r.status !in 200..299) throw IOException("HDFilmCehennemi tarayıcı HTTP ${r.status}: $url")
        return r.body
    }

    private fun resolveTargetUrl(base: String, raw: String): String {
        val cleanBase = base.trimEnd('/')
        if (raw.startsWith("http://") || raw.startsWith("https://")) {
            val pathStart = raw.indexOf('/', startIndex = raw.indexOf("://") + 3)
            return if (pathStart >= 0) cleanBase + raw.substring(pathStart) else cleanBase
        }
        val rel = if (raw.startsWith("/")) raw else "/$raw"
        return cleanBase + rel
    }

    private fun fixAbsolute(base: String, raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            else -> runCatching { URI(base.trimEnd('/') + "/").resolve(trimmed).toString() }.getOrNull()
        }
    }

    override val mainPage = mainPageOf(
        "/"                                  to "Yeni Eklenen Filmler",
        "/yabancidiziizle-2"                 to "Yeni Eklenen Diziler",
        "/category/tavsiye-filmler-izle2"    to "Tavsiye Filmler",
        "/imdb-7-puan-uzeri-filmler"         to "IMDB 7+ Filmler",
        "/en-cok-yorumlananlar-1"            to "En Çok Yorumlananlar",
        "/en-cok-begenilen-filmleri-izle"    to "En Çok Beğenilenler",
        "/tur/aile-filmleri-izleyin-6"       to "Aile Filmleri",
        "/tur/aksiyon-filmleri-izleyin-3"    to "Aksiyon Filmleri",
        "/tur/animasyon-filmlerini-izleyin-4" to "Animasyon Filmleri",
        "/tur/belgesel-filmlerini-izle-1"    to "Belgesel Filmleri",
        "/tur/bilim-kurgu-filmlerini-izleyin-2" to "Bilim Kurgu Filmleri",
        "/tur/komedi-filmlerini-izleyin-1"   to "Komedi Filmleri",
        "/tur/korku-filmlerini-izle-2/"      to "Korku Filmleri",
        "/tur/romantik-filmleri-izle-1"      to "Romantik Filmleri",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse = withSource { base ->
        val rawUrl = resolveTargetUrl(base, request.data).trimEnd('/')
        val url = if (page > 1) "$rawUrl/page/$page/" else if (request.data == "/") "$rawUrl/" else rawUrl
        val document = Jsoup.parse(fetchText(url, base), url)

        val home = document.select("div.section-content a.poster")
            .ifEmpty { document.select("a.poster") }
            .mapNotNull { it.toSearchResult(base) }

        newHomePageResponse(request.name, home, hasNext = home.isNotEmpty())
    }

    private fun Element.toSearchResult(base: String): SearchResponse? {
        val title = this.selectFirst("strong.poster-title")?.text()?.trim()
            ?: this.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null
        val href = fixAbsolute(base, this.attr("href")) ?: return null
        val img = this.selectFirst("img")
        val posterUrl = fixAbsolute(base, img?.attr("data-src")?.takeIf { it.isNotBlank() } ?: img?.attr("src"))
        val isSeries = href.contains("/dizi/")

        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = posterUrl }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = posterUrl }
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> = withSource { base ->
        val encoded = URLEncoder.encode(query, "UTF-8")
        val body = fetchText(
            url = "${base.trimEnd('/')}/search?q=$encoded",
            base = base,
            extraHeaders = mapOf(
                "X-Requested-With" to "fetch",
                "Accept" to "application/json, text/plain, */*",
            )
        )

        val parsed = runCatching { jsonMapper.readValue<SearchResults>(body) }.getOrNull() ?: return@withSource emptyList()
        parsed.results.mapNotNull { resultHtml ->
            val doc = Jsoup.parse(resultHtml, base)
            val title = doc.selectFirst("h4.title")?.text()?.trim() ?: return@mapNotNull null
            val href = fixAbsolute(base, doc.selectFirst("a")?.attr("href")) ?: return@mapNotNull null
            val img = doc.selectFirst("img")
            val posterUrl = fixAbsolute(base, img?.attr("src")?.takeIf { it.isNotBlank() } ?: img?.attr("data-src"))
                ?.replace("/thumb/", "/list/")
            val isSeries = href.contains("/dizi/")

            if (isSeries) {
                newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = posterUrl }
            } else {
                newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = posterUrl }
            }
        }
    }

    override suspend fun load(url: String): LoadResponse? = withSource { base ->
        val targetUrl = resolveTargetUrl(base, url)
        val document = Jsoup.parse(fetchText(targetUrl, base), targetUrl)

        val title = document.selectFirst("h1.section-title")?.text()?.substringBefore(" izle")?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: return@withSource null
        val poster = fixAbsolute(
            base,
            document.select("aside.post-info-poster img.lazyload").lastOrNull()?.attr("data-src")
                ?.takeIf { it.isNotBlank() }
                ?: document.selectFirst("aside.post-info-poster img")?.attr("src")
        )
        val tags = document.select("div.post-info-genres a").map { it.text().trim() }.filter { it.isNotEmpty() }
        val year = document.selectFirst("div.post-info-year-country a")?.text()?.trim()?.toIntOrNull()
        val isSeries = document.select("div.seasons").isNotEmpty() || document.select("div.seasons-tab-content a").isNotEmpty()
        val description = document.selectFirst("article.post-info-content > p")?.text()?.trim()
        val score = Score.from10(document.selectFirst("div.post-info-imdb-rating span")?.text()?.substringBefore("(")?.trim())
        val actors = document.select("div.post-info-cast a").mapNotNull { el ->
            val actorName = el.selectFirst("strong")?.text()?.trim() ?: return@mapNotNull null
            val actorImg = fixAbsolute(base, el.selectFirst("img")?.attr("data-src"))
            Actor(actorName, actorImg)
        }
        val trailer = document.selectFirst("div.post-info-trailer button")
            ?.attr("data-modal")
            ?.takeIf { it.contains("trailer/") }
            ?.substringAfter("trailer/")
            ?.let { "https://www.youtube.com/embed/$it" }

        val recommendations = document.select("div.section-slider-container div.slider-slide").mapNotNull { slide ->
            val link = slide.selectFirst("a") ?: return@mapNotNull null
            val recName = link.attr("title").trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val recHref = fixAbsolute(base, link.attr("href")) ?: return@mapNotNull null
            val img = slide.selectFirst("img")
            val recPoster = fixAbsolute(base, img?.attr("data-src")?.takeIf { it.isNotBlank() } ?: img?.attr("src"))
            if (recHref.contains("/dizi/")) {
                newTvSeriesSearchResponse(recName, recHref, TvType.TvSeries) { this.posterUrl = recPoster }
            } else {
                newMovieSearchResponse(recName, recHref, TvType.Movie) { this.posterUrl = recPoster }
            }
        }

        if (isSeries) {
            val episodes = document.select("div.seasons-tab-content a").mapNotNull { el ->
                val epName = el.selectFirst("h4")?.text()?.trim() ?: el.text().trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val epHref = fixAbsolute(base, el.attr("href")) ?: return@mapNotNull null
                val epEpisode = Regex("""(\d+)\.\s*Bölüm""", RegexOption.IGNORE_CASE).find(epName)?.groupValues?.get(1)?.toIntOrNull()
                val epSeason = Regex("""(\d+)\.\s*Sezon""", RegexOption.IGNORE_CASE).find(epName)?.groupValues?.get(1)?.toIntOrNull() ?: 1

                newEpisode(epHref) {
                    this.name = epName
                    this.season = epSeason
                    this.episode = epEpisode
                }
            }

            newTvSeriesLoadResponse(title, targetUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.year = year
                this.plot = description
                this.tags = tags
                this.score = score
                this.recommendations = recommendations
                addActors(actors)
                addTrailer(trailer)
            }
        } else {
            newMovieLoadResponse(title, targetUrl, TvType.Movie, targetUrl) {
                this.posterUrl = poster
                this.year = year
                this.plot = description
                this.tags = tags
                this.score = score
                this.recommendations = recommendations
                addActors(actors)
                addTrailer(trailer)
            }
        }
    }

    private suspend fun invokeLocalSource(
        base: String,
        sourceName: String,
        iframeUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val doc = Jsoup.parse(fetchText(iframeUrl, base, referer = "${base.trimEnd('/')}/"), iframeUrl)
        val scriptData = doc.select("script")
            .firstOrNull { it.data().contains("sources:") }
            ?.data() ?: return

        val unpacked = runCatching { getAndUnpack(scriptData) }.getOrDefault("")
        val rawFileLink = unpacked.substringAfter("file_link=\"", "").substringBefore("\";", "")
        val streamUrl = if (rawFileLink.isNotEmpty()) {
            runCatching { base64Decode(rawFileLink) }.getOrNull()
        } else {
            Regex("""file\s*:\s*["']([^"']+\.(?:m3u8|mp4)[^"']*)["']""").find(unpacked.ifEmpty { scriptData })?.groupValues?.get(1)
        } ?: return

        callback.invoke(
            newExtractorLink(
                source = name,
                name = sourceName,
                url = fixAbsolute(base, streamUrl) ?: streamUrl,
                type = INFER_TYPE
            ) {
                this.referer = "${base.trimEnd('/')}/"
                this.quality = Qualities.Unknown.value
            }
        )

        val subData = scriptData.substringAfter("tracks: [", "").substringBefore("]", "")
        if (subData.isNotBlank()) {
            val subs = runCatching { jsonMapper.readValue<List<SubSource>>("[$subData]") }.getOrNull().orEmpty()
            subs.filter { it.kind == "captions" && !it.file.isNullOrBlank() }.forEach { sub ->
                val subUrl = fixAbsolute(base, sub.file) ?: return@forEach
                subtitleCallback.invoke(newSubtitleFile(sub.label ?: "Altyazı", subUrl))
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withSource { base ->
        val targetUrl = resolveTargetUrl(base, data)
        val document = Jsoup.parse(fetchText(targetUrl, base), targetUrl)
        var emitted = 0

        document.select("div.alternative-links").forEach { element ->
            val langCode = element.attr("data-lang").uppercase()
            element.select("button.alternative-link").forEach { button ->
                val videoId = button.attr("data-video").trim()
                if (videoId.isEmpty()) return@forEach
                val sourceName = (button.text().replace("(HDrip Xbet)", "").trim() + " $langCode").trim()

                try {
                    val apiGet = fetchText(
                        url = "${base.trimEnd('/')}/video/$videoId/",
                        base = base,
                        referer = targetUrl,
                        extraHeaders = mapOf(
                            "Content-Type" to "application/json",
                            "X-Requested-With" to "fetch",
                        )
                    )
                    var iframe = Regex("""data-src=\\"([^"]+)""").find(apiGet)?.groupValues?.get(1)
                        ?.replace("\\", "")
                        ?: Regex("""data-src="([^"]+)""").find(apiGet)?.groupValues?.get(1)
                        ?: return@forEach

                    if (iframe.contains("?rapidrame_id=")) {
                        iframe = "${base.trimEnd('/')}/playerr/" + iframe.substringAfter("?rapidrame_id=")
                    } else {
                        iframe = fixAbsolute(base, iframe) ?: return@forEach
                    }

                    invokeLocalSource(base, sourceName, iframe, subtitleCallback) { link ->
                        emitted++
                        callback(link)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Alternatif kaynak hatası ($sourceName): ${e.message}")
                }
            }
        }

        emitted > 0
    }

    private fun getHeaders(referer: String): Map<String, String> = mapOf(
        "User-Agent" to (WebViewResolver.webViewUserAgent ?: FALLBACK_USER_AGENT),
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
        "Accept-Language" to "tr-TR,tr;q=0.9,en;q=0.8",
        "Referer" to referer,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class SubSource(
        @JsonProperty("file") val file: String? = null,
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("kind") val kind: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class SearchResults(
        @JsonProperty("results") val results: List<String> = emptyList(),
    )

    companion object {
        private const val TAG = "HDFilmCehennemi"
        private const val HTTP_TIMEOUT_S = 15L
        private const val BROWSER_HOST_TTL_MS = 15 * 60_000L
        private const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private const val CF_FAILED_MESSAGE =
            "HDFilmCehennemi: site bu ağda hem uygulamayı hem tarayıcıyı engelliyor (Cloudflare)."
        private val jsonMapper by lazy { jacksonObjectMapper() }

        val SPEC = SourceSpec(
            key = "hdfilmcehennemi",
            identityMarker = "hdfilmcehennemi",
            probePath = "/",
            displayName = "HDFilmCehennemi",
            acceptCloudflareChallenge = true,
        )
    }
}
