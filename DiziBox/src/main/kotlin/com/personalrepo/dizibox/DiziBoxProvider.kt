package com.personalrepo.dizibox

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.personalrepo.shared.BrowserFetcher
import com.personalrepo.shared.DynamicMainAPI
import com.personalrepo.shared.SourceSpec
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class DiziBoxProvider : DynamicMainAPI(SPEC) {
    override var mainUrl = "https://www.dizibox.live"
    override var name = "DiziBox"
    override val hasMainPage = true
    override var lang = "tr"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.TvSeries)

    // CloudStream bütün satırları tek 120 saniyelik çağrıda bekler.
    override var sequentialMainPage = false
    override val getMainPageTimeoutMs: Long = 45_000L
    override var sequentialMainPageScrollDelay = 120L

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
        if (body.contains("Güvenlik taramasından geçiriliyorsunuz", ignoreCase = true)) return true
        // Cloudflare ara sayfası bazı durumlarda 200 ile döner; başlık metni güvenilir işarettir.
        val head = body.take(60_000)
        val title = Regex("""<title[^>]*>(.*?)</title>""", RegexOption.IGNORE_CASE)
            .find(head)?.groupValues?.get(1).orEmpty()
        if (title.contains("just a moment", ignoreCase = true) ||
            title.contains("bir dakika", ignoreCase = true)
        ) return true
        if (code != 403 && code != 503) return false
        return head.contains("Just a moment", ignoreCase = true) ||
            head.contains("challenges.cloudflare.com", ignoreCase = true) ||
            head.contains("cf-chl-", ignoreCase = true)
    }

    private suspend fun fetchText(
        url: String,
        base: String,
        referer: String = base,
        extraHeaders: Map<String, String> = emptyMap(),
        forceBrowser: Boolean = false,
    ): String {
        val host = URI(url).host ?: ""
        if (!forceBrowser && !isBrowserHost(host)) {
            val headers = getHeaders(referer) + extraHeaders
            val res = app.get(
                url,
                headers = headers,
                cookies = DEFAULT_COOKIES,
                timeout = HTTP_TIMEOUT_S
            )
            val text = res.text
            if (res.code in 200..299 && !looksLikeChallenge(res.code, res.headers["Cf-Mitigated"], text)) {
                return text
            }
            if (res.code != 403 && res.code != 503 && !looksLikeChallenge(res.code, res.headers["Cf-Mitigated"], text)) {
                throw IOException("DiziBox HTTP ${res.code}: $url")
            }
            Log.w(TAG, "Doğrudan istek ${res.code} ile engellendi, tarayıcıya geçiliyor: $host")
            markBrowserHost(host)
        }
        runCatching {
            val cm = android.webkit.CookieManager.getInstance()
            DEFAULT_COOKIES.forEach { (k, v) -> cm.setCookie(base, "$k=$v; Path=/") }
            cm.flush()
        }
        val r = BrowserFetcher.fetch(url, method = "GET", headers = extraHeaders)
        if (looksLikeChallenge(r.status, null, r.body)) throw ErrorLoadingException(CF_FAILED_MESSAGE + " Eklenti ayarlarından WebView doğrulamasını deneyin.")
        if (r.status == 403 || r.status == 503) {
            throw ErrorLoadingException("DiziBox: site erişimi engellendi (HTTP ${r.status}). Eklenti ayarlarından WebView doğrulamasını deneyin.")
        }
        if (r.status !in 200..299) throw ErrorLoadingException("DiziBox: site HTTP ${r.status}")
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

    private fun isFlagImage(img: Element): Boolean {
        val cls = img.className().lowercase()
        val src = img.attr("src").lowercase()
        val dataSrc = img.attr("data-src").lowercase()
        return cls.contains("language-flag") ||
            src.contains("altyazi.png") ||
            dataSrc.contains("altyazi.png") ||
            img.attr("alt").equals("Dil Seçeneği", ignoreCase = true)
    }

    private fun usableImageUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.startsWith("data:", ignoreCase = true)) return null
        return trimmed
    }

    /** Küçük afiş boyutlarını CloudStream kartlarına uygun 200x290 boyutuna yükseltir. */
    private fun upgradedPosterUrl(url: String): String =
        Regex("""-(?:50x50|220x140|300x81|150x150|100x100)\.(jpe?g|png|webp)$""", RegexOption.IGNORE_CASE)
            .replace(url) { "-200x290.${it.groupValues[1]}" }

    private fun backgroundImageUrl(base: String, root: Element): String? {
        val el = root.selectFirst(".box-image[style]")
            ?: root.selectFirst("[style*=background-image]")
            ?: return null
        val raw = Regex("""url\(["']?([^"')]+)["']?\)""").find(el.attr("style"))?.groupValues?.get(1)
        return fixAbsolute(base, usableImageUrl(raw))?.let { upgradedPosterUrl(it) }
    }

    private fun posterUrlFromElement(base: String, root: Element): String? {
        val imgs = root.select("img").filter { !isFlagImage(it) }
        val preferred = imgs.firstOrNull {
            val cls = it.className()
            cls.contains("main-cover") || cls.contains("wp-post-image") ||
                cls.contains("afis") || cls.contains("square-thumbnail") || cls.contains("small-thumbnail")
        } ?: imgs.firstOrNull()

        val candidates = listOfNotNull(
            usableImageUrl(preferred?.attr("data-src")),
            usableImageUrl(preferred?.attr("data-lazy-src")),
            usableImageUrl(preferred?.attr("srcset")?.substringBefore(",")?.trim()?.substringBefore(" ")),
            usableImageUrl(preferred?.attr("src")),
        )
        val raw = candidates.firstOrNull()
            ?: imgs.asSequence().mapNotNull { usableImageUrl(it.attr("data-src")) }.firstOrNull()
            ?: imgs.asSequence().mapNotNull { usableImageUrl(it.attr("data-lazy-src")) }.firstOrNull()
            ?: imgs.asSequence().mapNotNull { usableImageUrl(it.attr("src")) }.firstOrNull()
            ?: return backgroundImageUrl(base, root)
        return fixAbsolute(base, raw)?.let { upgradedPosterUrl(it) } ?: backgroundImageUrl(base, root)
    }

    /**
     * Afiş istekleri Cloudflare'e takılmasın diye sayfa bağlamındaki Referer, WebView User-Agent
     * ve (varsa) cf_clearance dahil çerezler Coil'a başlık olarak verilir.
     */
    private fun imageHeaders(base: String): Map<String, String> {
        val headers = mutableMapOf(
            "Referer" to "${base.trimEnd('/')}/",
            "User-Agent" to (WebViewResolver.webViewUserAgent ?: FALLBACK_USER_AGENT),
        )
        val cookie = runCatching { android.webkit.CookieManager.getInstance().getCookie(base) }.getOrNull()
        // Yalnızca cf_clearance gönderilir; alakasız/eski çerezler Cloudflare'da uyumsuzluk yapıp afişi engelleyebilir.
        if (!cookie.isNullOrBlank() && cookie.contains("cf_clearance")) headers["Cookie"] = cookie
        return headers
    }

    private val homeBaseLock = Mutex()
    private val homeRequests = Semaphore(4)
    @Volatile private var homeBase: Pair<Long, String>? = null
    @Volatile private var homeBaseFailureUntil = 0L
    private val categorySignatures = ConcurrentHashMap<String, Set<String>>()

    private suspend fun resolveHomeBase(): String {
        fun cached(): String? = homeBase?.takeIf {
            System.currentTimeMillis() - it.first in 0 until 60_000L
        }?.second
        cached()?.let { return it }
        return homeBaseLock.withLock {
            cached()?.let { return@withLock it }
            if (System.currentTimeMillis() < homeBaseFailureUntil) {
                throw ErrorLoadingException("DiziBox kaynak adresi şu anda çözümlenemiyor.")
            }
            try {
                resolveBase().also { homeBase = System.currentTimeMillis() to it }
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                homeBaseFailureUntil = System.currentTimeMillis() + 15_000L
                throw e
            }
        }
    }

    override val mainPage = mainPageOf(
        "/" to "Son Eklenen Bölümler",
        "/dizi-arsivi/page/SAYFA/?ulke%5B%5D=turkiye&yil&imdb" to "Yerli",
        "/tur/aile/page/SAYFA/" to "Aile",
        "/tur/aksiyon/page/SAYFA/" to "Aksiyon",
        "/tur/animasyon/page/SAYFA/" to "Animasyon",
        "/tur/belgesel/page/SAYFA/" to "Belgesel",
        "/tur/bilimkurgu/page/SAYFA/" to "Bilimkurgu",
        "/tur/dram/page/SAYFA/" to "Dram",
        "/tur/fantastik/page/SAYFA/" to "Fantastik",
        "/tur/gerilim/page/SAYFA/" to "Gerilim",
        "/tur/gizem/page/SAYFA/" to "Gizem",
        "/tur/komedi/page/SAYFA/" to "Komedi",
        "/tur/korku/page/SAYFA/" to "Korku",
        "/tur/macera/page/SAYFA/" to "Macera",
        "/tur/romantik/page/SAYFA/" to "Romantik",
        "/tur/savas/page/SAYFA/" to "Savaş",
        "/tur/suc/page/SAYFA/" to "Suç",
        "/tur/tarih/page/SAYFA/" to "Tarih",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val response = try {
            withTimeoutOrNull(MAIN_PAGE_TIMEOUT_MS) {
                val base = resolveHomeBase()
                homeRequests.withPermit {
                    val genre = Regex("""^/tur/([^/]+)/""").find(request.data)?.groupValues?.get(1)
                    val path = when {
                        genre != null -> "/dizi-arsivi/page/$page/?tur%5B0%5D=$genre&yil&imdb"
                        request.data == "/" && page > 1 -> "/page/$page/"
                        else -> request.data.replace("SAYFA", "$page")
                    }
                    val url = resolveTargetUrl(base, path)
                    val doc = Jsoup.parse(fetchText(url, base), url)
                    var cards: List<SearchResponse> = collectResults(doc, base, request.data == "/", genre)
                    if (genre != null) {
                        val key = "$genre:$page"
                        fun duplicate(items: List<SearchResponse>): Boolean {
                            val signature = items.map { it.url }.toSet()
                            return signature.size >= 5 && categorySignatures.any { (other, urls) ->
                                other != key && other.substringAfter(':') == "$page" && urls == signature
                            }
                        }
                        if (duplicate(cards)) {
                            val alternate = base.trimEnd('/') + "/tur/$genre/" + if (page > 1) "page/$page/" else ""
                            cards = try {
                                withTimeoutOrNull(ALTERNATE_TIMEOUT_MS) {
                                    collectResults(Jsoup.parse(fetchText(alternate, base), alternate), base, false, genre)
                                }.orEmpty()
                            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                emptyList()
                            }
                            if (duplicate(cards)) cards = emptyList()
                        }
                        val signature = cards.map { it.url }.toSet()
                        if (signature.isNotEmpty()) {
                            if (categorySignatures.size > 100) categorySignatures.clear()
                            categorySignatures[key] = signature
                        }
                    }
                    newHomePageResponse(request.name, cards, hasNext = cards.isNotEmpty())
                }
            }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Ana sayfa satırı açılamadı: " + request.name)
            null
        }
        if (response != null) return response
        if (request.data == "/") {
            throw ErrorLoadingException("DiziBox erişilemedi. Eklenti ayarlarından WebView doğrulamasını deneyin.")
        }
        return newHomePageResponse(request.name, emptyList(), hasNext = false)
    }

    private fun collectResults(
        document: org.jsoup.nodes.Document,
        base: String,
        isHome: Boolean,
        genre: String? = null,
    ): MutableList<SearchResponse> {
        val headers = imageHeaders(base)
        val home = mutableListOf<SearchResponse>()
        fun add(res: SearchResponse?) {
            if (res != null && home.none { it.url == res.url }) home.add(res)
        }
        fun matchesGenre(card: Element): Boolean {
            if (genre == null) return true
            val tags = card.select("a[href*='/tur/']").mapNotNull { link ->
                runCatching { URI(base).resolve(link.attr("href")).path }
                    .getOrNull()?.substringAfter("/tur/", "")?.substringBefore("/")?.takeIf { it.isNotEmpty() }
            }
            return tags.isEmpty() || tags.any { it.equals(genre, ignoreCase = true) }
        }

        if (isHome) {
            document.select(
                "article.article-series-poster, article.article-episode-card, " +
                    "article.article-series-small-grid, article.article-episode-small-grid"
            ).filter(::matchesGenre).forEach { add(it.toHomeCardResult(base, headers)) }
        }

        document.select("article.detailed-article").filter(::matchesGenre).forEach { add(it.toMainPageResult(base, headers)) }

        if (home.isEmpty()) {
            document.select(
                "article.article-series-poster, article.article-episode-card, " +
                    "article.article-series-small-grid, article.article-episode-small-grid"
            ).filter(::matchesGenre).forEach { add(it.toHomeCardResult(base, headers)) }
        }

        if (home.isEmpty()) {
            document.select("article.grid-box").filter(::matchesGenre).forEach { add(it.toGridResult(base, headers)) }
        }

        // Fallback: DiziBox tema sınıfı değiştiyse görselli dizi/bölüm kartlarını yakala.
        if (home.isEmpty()) {
            document.select("article a[href], div.poster a[href], div.item a[href], a.poster[href], a[href*='/diziler/']").forEach { link ->
                val href = fixAbsolute(base, link.attr("href")) ?: return@forEach
                if (EXCLUDED_PATH_PARTS.any { href.contains(it, ignoreCase = true) }) return@forEach
                if (!href.startsWith(base.trimEnd('/'))) return@forEach
                val root = link.parents().firstOrNull { it.tagName() == "article" } ?: link.parent() ?: link
                if (!matchesGenre(root)) return@forEach
                val img = link.selectFirst("img") ?: root.selectFirst("img") ?: return@forEach
                val title = link.attr("title").trim()
                    .ifEmpty { link.selectFirst("h2, h3, h4, span.title, div.post-title")?.text()?.trim().orEmpty() }
                    .ifEmpty { root.selectFirst("h3, h4, .post-title, .tv-title, .poster-title")?.text()?.trim().orEmpty() }
                    .ifEmpty { img.attr("alt").trim() }
                    .ifEmpty { link.text().trim() }
                if (title.length < 2 || title.length > 140) return@forEach
                val posterUrl = posterUrlFromElement(base, root)
                add(newTvSeriesSearchResponse(cleanCardTitle(title), href, TvType.TvSeries) {
                    this.posterUrl = posterUrl
                    this.posterHeaders = headers
                })
            }
        }
        return home
    }

    private fun cleanCardTitle(raw: String): String {
        val noSeason = raw.replace(
            Regex("""\s*\d+\.\s*Sezon.*$""", setOf(RegexOption.IGNORE_CASE)),
            ""
        ).trim()
        val noIzle = Regex("""\s+izle\s*$""", RegexOption.IGNORE_CASE).replace(noSeason, "").trim()
        return noIzle.ifEmpty { noSeason }.ifEmpty { raw.trim() }
    }

    private fun Element.toHomeCardResult(base: String, headers: Map<String, String>): SearchResponse? {
        val link = this.selectFirst("a[href]") ?: return null
        val href = fixAbsolute(base, link.attr("href")) ?: return null
        if (EXCLUDED_PATH_PARTS.any { href.contains(it, ignoreCase = true) }) return null

        val episodeCard = hasClass("article-episode-card") || hasClass("article-episode-small-grid")
        var title = this.selectFirst(".poster-title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: this.selectFirst("a.episode-card-title")?.attr("title")?.trim()?.takeIf { it.isNotEmpty() }
            ?: this.selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: this.selectFirst(".tv-title strong.archive")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: this.selectFirst(".tv-title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: this.selectFirst("a[title]")?.attr("title")?.trim()?.takeIf { it.isNotEmpty() }
            ?: link.text().trim().takeIf { it.isNotEmpty() }
            ?: return null
        if (episodeCard) title = cleanCardTitle(title) else title = cleanCardTitle(title)
        if (title.length < 2 || title.length > 140) return null

        val posterUrl = posterUrlFromElement(base, this)
        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
            this.posterUrl = posterUrl
            this.posterHeaders = headers
        }
    }

    private fun Element.toMainPageResult(base: String, headers: Map<String, String>): SearchResponse? {
        val link = this.selectFirst("h3 a") ?: return null
        val title = link.text().trim().takeIf { it.isNotEmpty() } ?: return null
        val href = fixAbsolute(base, link.attr("href")) ?: return null
        val posterUrl = posterUrlFromElement(base, this)

        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
            this.posterUrl = posterUrl
            this.posterHeaders = headers
        }
    }

    private fun Element.toGridResult(base: String, headers: Map<String, String>): SearchResponse? {
        val link = this.selectFirst("div.post-title a") ?: this.selectFirst("a") ?: return null
        val title = link.text().trim().takeIf { it.isNotEmpty() } ?: return null
        val href = fixAbsolute(base, link.attr("href")) ?: return null
        val posterUrl = posterUrlFromElement(base, this)

        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
            this.posterUrl = posterUrl
            this.posterHeaders = headers
        }
    }

    override suspend fun search(query: String): List<SearchResponse> = withSource { base ->
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "${base.trimEnd('/')}/?s=$encoded"
        val document = Jsoup.parse(fetchText(url, base), url)
        val headers = imageHeaders(base)

        document.select("article.detailed-article").mapNotNull { it.toMainPageResult(base, headers) }
            .ifEmpty { document.select("article.grid-box").mapNotNull { it.toGridResult(base, headers) } }
            .ifEmpty {
                document.select("article.article-series-poster, article.article-episode-card, article.article-series-small-grid, article.article-episode-small-grid")
                    .mapNotNull { it.toHomeCardResult(base, headers) }
            }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? = withSource { base ->
        val targetUrl = resolveTargetUrl(base, url)
        val document = Jsoup.parse(fetchText(targetUrl, base), targetUrl)

        val title = document.selectFirst("div.tv-overview h1 a")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.title().substringBefore(" - DiziBOX").substringBefore(" - Dizibox")
                .substringBefore(" izle").trim().takeIf { it.isNotEmpty() }
            ?: return@withSource null
        val posterImg = document.selectFirst("div.tv-overview figure img")
            ?: document.selectFirst("img.afis, img.main-cover, img.wp-post-image")
        val poster = fixAbsolute(
            base,
            usableImageUrl(posterImg?.attr("data-src")) ?: usableImageUrl(posterImg?.attr("src"))
        )?.let { upgradedPosterUrl(it) }
            ?: fixAbsolute(base, usableImageUrl(document.selectFirst("meta[property=og:image]")?.attr("content")))
                ?.let { upgradedPosterUrl(it) }
        val description = document.selectFirst("div.tv-story p")?.text()?.trim()
        val year = document.selectFirst("a[href*='/yil/']")?.text()?.trim()?.toIntOrNull()
        val tags = document.select("a[href*='/tur/']").map { it.text().trim() }.filter { it.isNotEmpty() }
        val score = Score.from10(document.selectFirst("span.label-imdb b")?.text()?.trim())
        val actors = document.select("a[href*='/oyuncu/']").mapNotNull {
            val actorName = it.text().trim()
            if (actorName.isEmpty()) null else Actor(actorName)
        }
        val trailer = document.selectFirst("div.tv-overview iframe")?.attr("src")

        val found = linkedMapOf<String, DiziBoxEpisode>()
        fun collectEpisodes(doc: org.jsoup.nodes.Document, pageUrl: String, defaultSeason: Int = 1) {
            DiziBoxHtml.episodes(doc, pageUrl, base, defaultSeason).forEach { found.putIfAbsent(it.url, it) }
        }
        collectEpisodes(document, targetUrl)

        // Bazı temalarda sezonlar ayrı sayfalara bağlanır, bazılarında bölümler aynı HTML içindedir.
        DiziBoxHtml.seasons(document, targetUrl, base).forEach { (seasonUrl, number) ->
            try {
                val seasonDoc = Jsoup.parse(fetchText(seasonUrl, base, referer = targetUrl), seasonUrl)
                collectEpisodes(seasonDoc, seasonUrl, number)
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Sezon yüklenemedi: $number")
            }
        }
        val episodeList = found.values.map { ep ->
            newEpisode(ep.url) {
                this.name = ep.name
                this.season = ep.season
                this.episode = ep.episode
            }
        }.toMutableList()
        if (episodeList.isEmpty() && document.selectFirst("#video-area iframe, .video-area iframe") != null) {
            episodeList.add(newEpisode(targetUrl) {
                this.name = title
                this.season = 1
                this.episode = 1
            })
        }

        newTvSeriesLoadResponse(title, targetUrl, TvType.TvSeries, episodeList) {
            this.posterUrl = poster
            this.posterHeaders = imageHeaders(base)
            this.plot = description
            this.year = year
            this.tags = tags
            this.score = score
            addActors(actors)
            addTrailer(trailer)
        }
    }

    private suspend fun dispatchPlayer(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val uri = runCatching { URI(url) }.getOrNull() ?: return
        if (uri.scheme !in setOf("http", "https") || uri.host == null) return
        suspend fun emit(media: String, mediaReferer: String) {
            callback(newExtractorLink(
                source = name, name = name, url = media, type = ExtractorLinkType.M3U8
            ) {
                this.referer = mediaReferer
                this.quality = getQualityFromName("1080p")
            })
        }
        if (uri.path.orEmpty().endsWith(".m3u8", ignoreCase = true)) {
            emit(url, referer)
            return
        }
        if (uri.host.contains("vidmoly", ignoreCase = true)) {
            try {
                val html = app.get(url, headers = getHeaders(referer), timeout = HTTP_TIMEOUT_S).text
                val scripts = Jsoup.parse(html).select("script").map { it.data() }
                val candidates = sequenceOf(html) + scripts.asSequence().mapNotNull { script ->
                    runCatching { getAndUnpack(script) }.getOrNull()
                }
                for (candidate in candidates) {
                    val normalized = candidate.replace("\\/", "/")
                    val media = Regex("""https?://[^"'\s<>]+\.m3u8(?:\?[^"'\s<>]*)?""", RegexOption.IGNORE_CASE)
                        .find(normalized)?.value ?: continue
                    emit(media, url)
                    return
                }
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (_: Exception) {
                Log.w(TAG, "VidMoly oynatıcı yanıtı okunamadı")
            }
        }
        loadExtractor(url, referer, subtitleCallback, callback)
    }

    private suspend fun iframeDecode(
        base: String,
        refererPage: String,
        rawIframe: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var iframe = fixAbsolute(base, rawIframe) ?: return false

        if (iframe.contains("/player/haydi.php", ignoreCase = true)) {
            val encoded = Regex("""[?&]v=([^&]+)""").find(iframe)?.groupValues?.get(1)
            val decoded = encoded?.let {
                runCatching {
                    String(Base64.decode(URLDecoder.decode(it.replace("+", "%2B"), "UTF-8"), Base64.DEFAULT), Charsets.UTF_8).trim()
                }.getOrNull()
            }
            if (decoded != null && (decoded.startsWith("https://") || decoded.startsWith("http://") || decoded.startsWith("//"))) {
                val destination = if (decoded.startsWith("//")) "https:$decoded" else decoded
                dispatchPlayer(destination, refererPage, subtitleCallback, callback)
                return true
            }
        }

        return when {
            iframe.contains("/player/king/king.php") -> {
                iframe = iframe.replace("king.php?v=", "king.php?wmode=opaque&v=")
                val subDoc = Jsoup.parse(fetchText(iframe, base, referer = refererPage), iframe)
                val subFrame = subDoc.selectFirst("iframe[src]")?.attr("src")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { runCatching { URI(iframe).resolve(it).toString() }.getOrNull() } ?: return false
                val iDoc = fetchText(subFrame, base, referer = "${base.trimEnd('/')}/")
                val encrypted = Regex("""CryptoJS\.AES\.decrypt\(\s*["']([^"']+)["']\s*,\s*["']([^"']+)["']\s*\)""")
                    .find(iDoc) ?: return false
                val cryptData = encrypted.groupValues[1]
                val cryptPass = encrypted.groupValues[2]
                val decrypted = CryptoJsAes.decrypt(cryptPass, cryptData) ?: return false
                val vidUrl = Regex("""["']?file["']?\s*:\s*['"]([^'"]+)['"]""").find(decrypted)?.groupValues?.get(1)
                    ?.replace("\\/", "/") ?: return false

                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name (King)",
                        url = vidUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = subFrame
                        this.quality = getQualityFromName("1080p")
                    }
                )
                true
            }

            iframe.contains("/player/moly/moly.php") || iframe.contains("/player/haydi.php") -> {
                val normalized = iframe
                    .replace("moly.php?h=", "moly.php?wmode=opaque&h=")
                    .replace("haydi.php?v=", "haydi.php?wmode=opaque&v=")
                var subDoc = Jsoup.parse(fetchText(normalized, base, referer = refererPage), normalized)
                val atobData = Regex("""unescape\("([^"]+)"\)""").find(subDoc.html())?.groupValues?.get(1)
                if (atobData != null) {
                    val decoded = runCatching {
                        val unescaped = URLDecoder.decode(atobData, "UTF-8")
                        String(Base64.decode(unescaped, Base64.DEFAULT), Charsets.UTF_8)
                    }.getOrNull()
                    if (!decoded.isNullOrBlank()) {
                        subDoc = Jsoup.parse(decoded, base)
                    }
                }
                val subFrame = subDoc.selectFirst("iframe[src]")?.attr("src")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { runCatching { URI(normalized).resolve(it).toString() }.getOrNull() } ?: return false
                dispatchPlayer(subFrame, refererPage, subtitleCallback, callback)
                true
            }

            else -> {
                dispatchPlayer(iframe, refererPage, subtitleCallback, callback)
                true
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

        val mirrors = DiziBoxHtml.mirrors(document, targetUrl, base)
        for (mirror in mirrors) {
            try {
                val doc = if (mirror == targetUrl) document
                    else Jsoup.parse(fetchText(mirror, base, referer = targetUrl), mirror)
                val frameElement: Element = doc.selectFirst(
                    "#video-area iframe[src], #video-area iframe[data-src], " +
                        ".video-area iframe[src], iframe[src*='/player/'], iframe[src*='embed']"
                ) ?: continue
                val iframe = frameElement.attr("src").ifBlank { frameElement.attr("data-src") }
                if (iframe.isBlank()) continue
                val resolved = runCatching { URI(mirror).resolve(iframe).toString() }.getOrNull() ?: continue
                iframeDecode(base, mirror, resolved, subtitleCallback) { link ->
                    emitted++
                    callback(link)
                }
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Oynatıcı seçeneği açılamadı")
            }
        }
        if (emitted == 0) Log.w(TAG, "Bölüm için oynatılabilir bağlantı bulunamadı")

        emitted > 0
    }

    private fun getHeaders(referer: String): Map<String, String> = mapOf(
        "User-Agent" to (WebViewResolver.webViewUserAgent ?: FALLBACK_USER_AGENT),
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
        "Accept-Language" to "tr-TR,tr;q=0.9,en;q=0.8",
        "Referer" to referer,
    )

    /** OpenSSL Salted__ / CryptoJS AES-256-CBC decryptor (MD5 EVP_BytesToKey). */
    private object CryptoJsAes {
        private val SALTED_PREFIX = "Salted__".toByteArray(Charsets.US_ASCII)

        fun decrypt(passphrase: String, base64Cipher: String): String? = runCatching {
            val raw = Base64.decode(base64Cipher, Base64.DEFAULT)
            if (raw.size <= 16) return@runCatching null
            if (!raw.copyOfRange(0, 8).contentEquals(SALTED_PREFIX)) return@runCatching null

            val salt = raw.copyOfRange(8, 16)
            val cipherBytes = raw.copyOfRange(16, raw.size)
            val keyAndIv = evpBytesToKey(passphrase.toByteArray(Charsets.UTF_8), salt, 32, 16)
            val key = SecretKeySpec(keyAndIv.first, "AES")
            val iv = IvParameterSpec(keyAndIv.second)

            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, key, iv)
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        }.getOrNull()

        private fun evpBytesToKey(password: ByteArray, salt: ByteArray, keyLen: Int, ivLen: Int): Pair<ByteArray, ByteArray> {
            val md5 = MessageDigest.getInstance("MD5")
            val derived = ByteArray(keyLen + ivLen)
            var offset = 0
            var previous = ByteArray(0)
            while (offset < derived.size) {
                md5.reset()
                if (previous.isNotEmpty()) md5.update(previous)
                md5.update(password)
                md5.update(salt)
                previous = md5.digest()
                val copyLen = minOf(previous.size, derived.size - offset)
                System.arraycopy(previous, 0, derived, offset, copyLen)
                offset += copyLen
            }
            return derived.copyOfRange(0, keyLen) to derived.copyOfRange(keyLen, keyLen + ivLen)
        }
    }

    companion object {
        private const val TAG = "DiziBox"
        private const val ALTERNATE_TIMEOUT_MS = 6_000L
        private const val MAIN_PAGE_TIMEOUT_MS = 18_000L
        private const val HTTP_TIMEOUT_S = 15L
        private const val BROWSER_HOST_TTL_MS = 15 * 60_000L
        private const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private const val CF_FAILED_MESSAGE =
            "DiziBox: site bu ağda hem uygulamayı hem tarayıcıyı engelliyor (Cloudflare)."
        private val DEFAULT_COOKIES = mapOf(
            "LockUser" to "true",
            "isTrustedUser" to "true",
            "dbxu" to "1722403730363",
        )
        private val EXCLUDED_PATH_PARTS = listOf(
            "/tur/", "/yil/", "/oyuncu/", "/ulke/", "/dizi-arsivi", "/page/",
            "/iletisim", "/dmca", "/gizlilik", "/giris", "/kayit", "/wp-content/", "/wp-json/"
        )

        val SPEC = SourceSpec(
            key = "dizibox",
            identityMarker = "dizibox",
            probePath = "/",
            displayName = "DiziBox",
            acceptCloudflareChallenge = true,
        )
    }
}
