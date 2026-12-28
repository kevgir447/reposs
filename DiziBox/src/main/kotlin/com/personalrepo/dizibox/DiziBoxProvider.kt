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
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.Score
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
        if (body.contains("Güvenlik taramasından geçiriliyorsunuz", ignoreCase = true)) return true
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
            // Önce CloudStream'in uygulama içi CloudflareKiller WebView'ını dene (çerezleri de paylaşır).
            try {
                val cfRes = app.get(
                    url,
                    headers = headers,
                    cookies = DEFAULT_COOKIES,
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

    override val mainPage = mainPageOf(
        "/"                                                    to "Son Eklenen Bölümler",
        "/dizi-arsivi/page/SAYFA/?ulke[]=turkiye&yil=&imdb"    to "Yerli",
        "/dizi-arsivi/page/SAYFA/?tur[0]=aile&yil&imdb"        to "Aile",
        "/dizi-arsivi/page/SAYFA/?tur[0]=aksiyon&yil&imdb"     to "Aksiyon",
        "/dizi-arsivi/page/SAYFA/?tur[0]=animasyon&yil&imdb"   to "Animasyon",
        "/dizi-arsivi/page/SAYFA/?tur[0]=belgesel&yil&imdb"    to "Belgesel",
        "/dizi-arsivi/page/SAYFA/?tur[0]=bilimkurgu&yil&imdb"  to "Bilimkurgu",
        "/dizi-arsivi/page/SAYFA/?tur[0]=dram&yil&imdb"        to "Dram",
        "/dizi-arsivi/page/SAYFA/?tur[0]=fantastik&yil&imdb"   to "Fantastik",
        "/dizi-arsivi/page/SAYFA/?tur[0]=gerilim&yil&imdb"     to "Gerilim",
        "/dizi-arsivi/page/SAYFA/?tur[0]=gizem&yil&imdb"       to "Gizem",
        "/dizi-arsivi/page/SAYFA/?tur[0]=komedi&yil&imdb"      to "Komedi",
        "/dizi-arsivi/page/SAYFA/?tur[0]=korku&yil&imdb"       to "Korku",
        "/dizi-arsivi/page/SAYFA/?tur[0]=macera&yil&imdb"      to "Macera",
        "/dizi-arsivi/page/SAYFA/?tur[0]=romantik&yil&imdb"    to "Romantik",
        "/dizi-arsivi/page/SAYFA/?tur[0]=savas&yil&imdb"       to "Savaş",
        "/dizi-arsivi/page/SAYFA/?tur[0]=suc&yil&imdb"         to "Suç",
        "/dizi-arsivi/page/SAYFA/?tur[0]=tarih&yil&imdb"       to "Tarih",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse = withSource { base ->
        val rawPath = request.data.replace("SAYFA", "$page")
        val url = if (request.data == "/" && page > 1) {
            "${base.trimEnd('/')}/page/$page/"
        } else {
            resolveTargetUrl(base, rawPath)
        }
        val document = Jsoup.parse(fetchText(url, base), url)

        val home = mutableListOf<SearchResponse>()
        document.select("article.detailed-article").forEach { el ->
            el.toMainPageResult(base)?.let { res ->
                if (home.none { it.url == res.url }) home.add(res)
            }
        }
        if (home.isEmpty()) {
            document.select("article.grid-box").forEach { el ->
                el.toGridResult(base)?.let { res ->
                    if (home.none { it.url == res.url }) home.add(res)
                }
            }
        }
        // Fallback: DiziBox tema sınıfı değiştiyse görselli dizi/bölüm kartlarını yakala.
        if (home.isEmpty()) {
            document.select("article a[href], div.poster a[href], div.item a[href], a.poster[href]").forEach { link ->
                val href = fixAbsolute(base, link.attr("href")) ?: return@forEach
                if (EXCLUDED_PATH_PARTS.any { href.contains(it, ignoreCase = true) }) return@forEach
                if (!href.startsWith(base.trimEnd('/'))) return@forEach
                val img = link.selectFirst("img") ?: link.parent()?.selectFirst("img") ?: return@forEach
                val title = link.attr("title").trim()
                    .ifEmpty { link.selectFirst("h2, h3, h4, span.title, div.post-title")?.text()?.trim().orEmpty() }
                    .ifEmpty { img.attr("alt").trim() }
                    .ifEmpty { link.text().trim() }
                if (title.length < 2 || title.length > 140) return@forEach
                val posterUrl = fixAbsolute(
                    base,
                    img.attr("data-src").takeIf { it.isNotBlank() }
                        ?: img.attr("data-lazy-src").takeIf { it.isNotBlank() }
                        ?: img.attr("src")
                )
                if (home.none { it.url == href }) {
                    home.add(newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = posterUrl })
                }
            }
        }

        if (home.isEmpty() && page == 1) {
            Log.w(TAG, "Boş kategori: ${request.name} url=$url title=${document.title()} len=${document.html().length}")
        }

        newHomePageResponse(request.name, home, hasNext = home.isNotEmpty())
    }

    private fun Element.toMainPageResult(base: String): SearchResponse? {
        val link = this.selectFirst("h3 a") ?: return null
        val title = link.text().trim().takeIf { it.isNotEmpty() } ?: return null
        val href = fixAbsolute(base, link.attr("href")) ?: return null
        val img = this.selectFirst("img")
        val posterUrl = fixAbsolute(base, img?.attr("src")?.takeIf { it.isNotBlank() } ?: img?.attr("data-src"))

        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = posterUrl }
    }

    private fun Element.toGridResult(base: String): SearchResponse? {
        val link = this.selectFirst("div.post-title a") ?: this.selectFirst("a") ?: return null
        val title = link.text().trim().takeIf { it.isNotEmpty() } ?: return null
        val href = fixAbsolute(base, link.attr("href")) ?: return null
        val img = this.selectFirst("img")
        val posterUrl = fixAbsolute(base, img?.attr("src")?.takeIf { it.isNotBlank() } ?: img?.attr("data-src"))

        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = posterUrl }
    }

    override suspend fun search(query: String): List<SearchResponse> = withSource { base ->
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "${base.trimEnd('/')}/?s=$encoded"
        val document = Jsoup.parse(fetchText(url, base), url)

        document.select("article.detailed-article").mapNotNull { it.toMainPageResult(base) }
            .ifEmpty { document.select("article.grid-box").mapNotNull { it.toGridResult(base) } }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? = withSource { base ->
        val targetUrl = resolveTargetUrl(base, url)
        val document = Jsoup.parse(fetchText(targetUrl, base), targetUrl)

        val title = document.selectFirst("div.tv-overview h1 a")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: return@withSource null
        val poster = fixAbsolute(base, document.selectFirst("div.tv-overview figure img")?.attr("src"))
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
        } else if (document.selectFirst("div#video-area iframe") != null) {
            // Ana sayfadan doğrudan bölüm bağlantısı geldiyse oynatılabilir tek bölüm olarak ekle.
            episodeList.add(newEpisode(targetUrl) {
                this.name = title
                this.season = 1
                this.episode = 1
            })
        }

        newTvSeriesLoadResponse(title, targetUrl, TvType.TvSeries, episodeList) {
            this.posterUrl = poster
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
                val altIframe = subDoc.selectFirst("div#video-area iframe")?.attr("src") ?: return@forEach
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
