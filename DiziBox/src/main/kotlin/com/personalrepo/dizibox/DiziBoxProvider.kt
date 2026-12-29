package com.personalrepo.dizibox

import android.util.Base64
import android.util.Log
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

    override var sequentialMainPage = true
    override var sequentialMainPageDelay = 120L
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
        if (looksLikeChallenge(r.status, null, r.body)) throw IOException(CF_FAILED_MESSAGE)
        if (r.status !in 200..299) throw IOException("DiziBox tarayıcı HTTP ${r.status}: $url")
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

    override val mainPage = mainPageOf(
        "/"                                                    to "Son Eklenen Bölümler",
        "/dizi-arsivi/page/SAYFA/?ulke%5B0%5D=turkiye&yil&imdb"    to "Yerli",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=aile&yil&imdb"        to "Aile",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=aksiyon&yil&imdb"     to "Aksiyon",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=animasyon&yil&imdb"   to "Animasyon",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=belgesel&yil&imdb"    to "Belgesel",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=bilimkurgu&yil&imdb"  to "Bilimkurgu",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=dram&yil&imdb"        to "Dram",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=fantastik&yil&imdb"   to "Fantastik",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=gerilim&yil&imdb"     to "Gerilim",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=gizem&yil&imdb"       to "Gizem",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=komedi&yil&imdb"      to "Komedi",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=korku&yil&imdb"       to "Korku",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=macera&yil&imdb"      to "Macera",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=romantik&yil&imdb"    to "Romantik",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=savas&yil&imdb"       to "Savaş",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=suc&yil&imdb"         to "Suç",
        "/dizi-arsivi/page/SAYFA/?tur%5B0%5D=tarih&yil&imdb"       to "Tarih",
        "/__tanilama"                                            to "Tanılama (geçici)",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse = withSource { base ->
        if (request.data == "/__tanilama" && page == 1) {
            return@withSource runDiagnostics(base, request.name)
        }
        val rawPath = request.data.replace("SAYFA", "$page")
        val url = if (request.data == "/" && page > 1) {
            "${base.trimEnd('/')}/page/$page/"
        } else {
            resolveTargetUrl(base, rawPath)
        }
        var document = Jsoup.parse(fetchText(url, base), url)
        var home = collectResults(document, base, request.data == "/")

        if (home.isEmpty()) {
            // Doğrudan istek yumuşak engel (örn. 200 ile Cloudflare ara sayfası) döndürdüyse
            // aynı sayfayı bir kez de tarayıcı içinden isteyip yeniden ayrıştır.
            runCatching {
                val browserText = fetchText(url, base, forceBrowser = true)
                val browserDoc = Jsoup.parse(browserText, url)
                val browserResults = collectResults(browserDoc, base, request.data == "/")
                if (browserResults.isNotEmpty()) {
                    document = browserDoc
                    home = browserResults
                }
            }.onFailure { Log.w(TAG, "Tarayıcı tekrar denemesi başarısız (${request.name}): ${it.message}") }
        }

        if (home.isEmpty() && page == 1) {
            Log.w(TAG, "Boş kategori: ${request.name} url=$url title=${document.title()} len=${document.html().length}")
        }

        newHomePageResponse(request.name, home, hasNext = home.isNotEmpty())
    }

    /** Geçici tanılama: sonuçlar ana sayfadaki "Tanılama" satırında kart başlığı olarak görünür. */
    private suspend fun runDiagnostics(base: String, rowName: String): HomePageResponse {
        val items = mutableListOf<SearchResponse>()
        var seq = 0
        fun add(text: String) {
            seq++
            items.add(
                newTvSeriesSearchResponse("T$seq ${text.take(140)}", "$base/__tanilama-$seq", TvType.TvSeries) {
                    this.posterUrl = null
                }
            )
        }

        fun counts(html: String, url: String): String {
            val doc = Jsoup.parse(html, url)
            return "len=${html.length} title=${doc.title().take(28)}" +
                " poster=${doc.select("article.article-series-poster").size}" +
                " epCard=${doc.select("article.article-episode-card").size}" +
                " serSmall=${doc.select("article.article-series-small-grid").size}" +
                " epSmall=${doc.select("article.article-episode-small-grid").size}" +
                " detailed=${doc.select("article.detailed-article").size}" +
                " gridBox=${doc.select("article.grid-box").size}" +
                " dizilerLink=${doc.select("a[href*='/diziler/']").size}"
        }

        val homeUrl = "${base.trimEnd('/')}/"
        runCatching { add("AnaSayfa(normal): " + counts(fetchText(homeUrl, base), homeUrl)) }
            .onFailure { add("AnaSayfa(normal) HATA: ${it.message?.take(110)}") }

        val archiveUrl = resolveTargetUrl(base, "/dizi-arsivi/page/1/?ulke%5B0%5D=turkiye&yil&imdb")
        runCatching { add("ArsivYerli(normal): " + counts(fetchText(archiveUrl, base), archiveUrl)) }
            .onFailure { add("ArsivYerli(normal) HATA: ${it.message?.take(110)}") }

        runCatching { add("ArsivYerli(tarayici): " + counts(fetchText(archiveUrl, base, forceBrowser = true), archiveUrl)) }
            .onFailure { add("ArsivYerli(tarayici) HATA: ${it.message?.take(110)}") }

        val posterUrl = "${base.trimEnd('/')}/wp-content/uploads/afisler/amandaland-200x290.jpg"
        runCatching {
            val coilHeaders = mapOf("User-Agent" to USER_AGENT) + imageHeaders(base)
            val res = app.get(posterUrl, headers = coilHeaders, timeout = 20L)
            add(
                "AfisCoil HTTP=${res.code} tip=${res.headers["Content-Type"]} uz=${res.headers["Content-Length"]}" +
                    " cookieVar=${coilHeaders.containsKey("Cookie")}"
            )
        }.onFailure { add("AfisCoil HATA: ${it.message?.take(110)}") }

        runCatching {
            val r = BrowserFetcher.fetch(posterUrl)
            add("AfisTarayici HTTP=${r.status} govdeUz=${r.body.length}")
        }.onFailure { add("AfisTarayici HATA: ${it.message?.take(110)}") }

        val detailUrl = resolveTargetUrl(base, "/diziler/fool-night/")
        runCatching {
            val doc = Jsoup.parse(fetchText(detailUrl, base), detailUrl)
            add(
                "Detay len=${doc.html().length} h1=${doc.selectFirst("h1")?.text()?.take(24)}" +
                    " sezonLink=${doc.select("div#seasons-list a").size}" +
                    " bolumLink=${doc.select("a[href*='-bolum-izle']").size}" +
                    " videoArea=${doc.select("div#video-area iframe").size}"
            )
        }.onFailure { add("Detay HATA: ${it.message?.take(110)}") }

        return newHomePageResponse(rowName, items, hasNext = false)
    }

    private fun collectResults(
        document: org.jsoup.nodes.Document,
        base: String,
        isHome: Boolean,
    ): MutableList<SearchResponse> {
        val headers = imageHeaders(base)
        val home = mutableListOf<SearchResponse>()
        fun add(res: SearchResponse?) {
            if (res != null && home.none { it.url == res.url }) home.add(res)
        }

        if (isHome) {
            document.select(
                "article.article-series-poster, article.article-episode-card, " +
                    "article.article-series-small-grid, article.article-episode-small-grid"
            ).forEach { add(it.toHomeCardResult(base, headers)) }
        }

        document.select("article.detailed-article").forEach { add(it.toMainPageResult(base, headers)) }

        if (home.isEmpty()) {
            document.select(
                "article.article-series-poster, article.article-episode-card, " +
                    "article.article-series-small-grid, article.article-episode-small-grid"
            ).forEach { add(it.toHomeCardResult(base, headers)) }
        }

        if (home.isEmpty()) {
            document.select("article.grid-box").forEach { add(it.toGridResult(base, headers)) }
        }

        // Fallback: DiziBox tema sınıfı değiştiyse görselli dizi/bölüm kartlarını yakala.
        if (home.isEmpty()) {
            document.select("article a[href], div.poster a[href], div.item a[href], a.poster[href], a[href*='/diziler/']").forEach { link ->
                val href = fixAbsolute(base, link.attr("href")) ?: return@forEach
                if (EXCLUDED_PATH_PARTS.any { href.contains(it, ignoreCase = true) }) return@forEach
                if (!href.startsWith(base.trimEnd('/'))) return@forEach
                val root = link.parents().firstOrNull { it.tagName() == "article" } ?: link.parent() ?: link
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

        val episodeList = mutableListOf<Episode>()
        val seasonLinks = document.select("div#seasons-list a")
        if (seasonLinks.isNotEmpty()) {
            seasonLinks.forEach { seasonLink ->
                val seasonUrl = fixAbsolute(base, seasonLink.attr("href")) ?: return@forEach
                val epDoc = try {
                    Jsoup.parse(fetchText(seasonUrl, base, referer = targetUrl), seasonUrl)
                } catch (e: Exception) {
                    Log.w(TAG, "Sezon yüklenemedi ($seasonUrl): ${e.message}")
                    return@forEach
                }

                epDoc.select("article.grid-box").forEach ep@{ epElem ->
                    val epLink = epElem.selectFirst("div.post-title a") ?: return@ep
                    val epTitle = epLink.text().trim()
                    val epHref = fixAbsolute(base, epLink.attr("href")) ?: return@ep
                    val epSeason = Regex("""(\d+)\.\s*Sezon""", RegexOption.IGNORE_CASE).find(epTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                    val epEpisode = Regex("""(\d+)\.\s*Bölüm""", RegexOption.IGNORE_CASE).find(epTitle)?.groupValues?.get(1)?.toIntOrNull()

                    if (episodeList.none { it.data == epHref }) {
                        episodeList.add(newEpisode(epHref) {
                            this.name = epTitle
                            this.season = epSeason
                            this.episode = epEpisode
                        })
                    }
                }
            }
        }

        if (episodeList.isEmpty()) {
            // Yedek: detay sayfasındaki bölüm bağlantılarını doğrudan topla (farklı tema işaretlemesi).
            document.select("article.grid-box div.post-title a, a[href*='-bolum-izle'], a[href*='/bolum/']").forEach { epLink ->
                val epHref = fixAbsolute(base, epLink.attr("href")) ?: return@forEach
                val epText = epLink.text().trim().ifEmpty { epLink.attr("title").trim() }
                val fromHref = Regex("""(\d+)-sezon-(\d+)-bolum""", RegexOption.IGNORE_CASE).find(epHref)
                val epSeason = Regex("""(\d+)\.\s*Sezon""", RegexOption.IGNORE_CASE).find(epText)?.groupValues?.get(1)?.toIntOrNull()
                    ?: fromHref?.groupValues?.get(1)?.toIntOrNull() ?: 1
                val epEpisode = Regex("""(\d+)\.\s*Bölüm""", RegexOption.IGNORE_CASE).find(epText)?.groupValues?.get(1)?.toIntOrNull()
                    ?: fromHref?.groupValues?.get(2)?.toIntOrNull()
                val epName = epText.ifEmpty { epHref.substringAfterLast('/').trimEnd('/') }
                if (epName.length >= 2 && episodeList.none { it.data == epHref }) {
                    episodeList.add(newEpisode(epHref) {
                        this.name = epName
                        this.season = epSeason
                        this.episode = epEpisode
                    })
                }
            }
        }

        if (episodeList.isEmpty() && document.selectFirst("div#video-area iframe") != null) {
            // Ana sayfadan doğrudan bölüm bağlantısı geldiyse oynatılabilir tek bölüm olarak ekle.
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

    private suspend fun iframeDecode(
        base: String,
        refererPage: String,
        rawIframe: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var iframe = fixAbsolute(base, rawIframe) ?: return false

        return when {
            iframe.contains("/player/king/king.php") -> {
                iframe = iframe.replace("king.php?v=", "king.php?wmode=opaque&v=")
                val subDoc = Jsoup.parse(fetchText(iframe, base, referer = refererPage), iframe)
                val subFrame = fixAbsolute(base, subDoc.selectFirst("div#Player iframe")?.attr("src")) ?: return false
                val iDoc = fetchText(subFrame, base, referer = "${base.trimEnd('/')}/")
                val cryptData = Regex("""CryptoJS\.AES\.decrypt\("([^"]+)",""").find(iDoc)?.groupValues?.get(1) ?: return false
                val cryptPass = Regex("""","([^"]+)"\);""").find(iDoc)?.groupValues?.get(1) ?: return false
                val decrypted = CryptoJsAes.decrypt(cryptPass, cryptData) ?: return false
                val vidUrl = Regex("""file\s*:\s*['"]([^'"]+)['"]""").find(decrypted)?.groupValues?.get(1) ?: return false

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
                val subFrame = fixAbsolute(base, subDoc.selectFirst("div#Player iframe")?.attr("src")) ?: return false
                loadExtractor(subFrame, "${base.trimEnd('/')}/", subtitleCallback, callback)
                true
            }

            else -> {
                loadExtractor(iframe, "${base.trimEnd('/')}/", subtitleCallback, callback)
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

        val mainIframe = document.selectFirst("div#video-area iframe")?.attr("src")
            ?: document.selectFirst("#video-area iframe, .video-area iframe, iframe[src*='/player/'], iframe[src*='embed']")?.attr("src")
        if (!mainIframe.isNullOrBlank()) {
            runCatching {
                iframeDecode(base, targetUrl, mainIframe, subtitleCallback) { link ->
                    emitted++
                    callback(link)
                }
            }.onFailure { Log.w(TAG, "Ana iframe hatası: ${it.message}") }
        }

        document.select("div.video-toolbar option[value]").forEach { opt ->
            val altRaw = opt.attr("value").trim()
            if (altRaw.isEmpty()) return@forEach
            val altUrl = fixAbsolute(base, altRaw) ?: return@forEach
            if (altUrl == targetUrl) return@forEach

            try {
                val subDoc = Jsoup.parse(fetchText(altUrl, base, referer = targetUrl), altUrl)
                val altIframe = subDoc.selectFirst("div#video-area iframe")?.attr("src")
                    ?: subDoc.selectFirst("#video-area iframe, .video-area iframe, iframe[src*='/player/'], iframe[src*='embed']")?.attr("src")
                    ?: return@forEach
                iframeDecode(base, altUrl, altIframe, subtitleCallback) { link ->
                    emitted++
                    callback(link)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Alternatif kaynak hatası ($altUrl): ${e.message}")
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
