package com.personalrepo.dizibox

import org.jsoup.nodes.Document
import java.net.URI
import java.util.Locale

internal data class DiziBoxEpisode(
    val url: String,
    val name: String,
    val season: Int,
    val episode: Int?,
)

internal object DiziBoxHtml {
    private val seasonNumber = Regex("""(\d+)[. _-]*sezon""", RegexOption.IGNORE_CASE)
    private val episodeNumber = Regex("""(\d+)[. _-]*b[oö]l[uü]m""", RegexOption.IGNORE_CASE)
    private val episodePath = Regex("""(?:^|[/_-])\d+[-_. ]*bolum(?:[-_/]|$)""", RegexOption.IGNORE_CASE)

    private fun localUrl(raw: String, pageUrl: String, base: String): String? {
        if (raw.isBlank() || raw.startsWith("#")) return null
        return runCatching {
            val uri = URI(pageUrl).resolve(raw.trim())
            val baseUri = URI(base)
            val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.")
            val baseHost = baseUri.host?.lowercase(Locale.ROOT)?.removePrefix("www.")
            if (uri.scheme !in listOf("http", "https") || host == null || host != baseHost ||
                uri.userInfo != null || uri.port != baseUri.port
            ) return@runCatching null
            buildString {
                append(baseUri.scheme).append("://").append(baseUri.rawAuthority)
                append(uri.rawPath.orEmpty())
                uri.rawQuery?.let { append('?').append(it) }
            }
        }.getOrNull()
    }

    /** Menüdeki tür bağlantılarını diziye ait etiketlerle karıştırmaz. */
    fun genres(root: org.jsoup.nodes.Element): Set<String> {
        val scoped = root.select(
            ".tv-overview a[href*='/tur/'], .tv-info a[href*='/tur/'], " +
                ".tv-info-content a[href*='/tur/'], .tv-genres a[href*='/tur/'], " +
                ".post-info-genres a[href*='/tur/'], a[rel=tag][href*='/tur/']"
        )
        val links = if (scoped.isNotEmpty()) scoped else root.select("a[href*='/tur/']").filter { link ->
            link.parents().none { it.tagName() in setOf("nav", "header", "footer", "aside") }
        }
        return links.mapNotNull { link ->
            val path = runCatching { URI(link.attr("href")).path }.getOrNull() ?: return@mapNotNull null
            path.substringAfter("/tur/", "").substringBefore("/").takeIf { it.isNotBlank() }
                ?.lowercase(Locale.ROOT)
        }.toSet()
    }

    fun mirrors(doc: Document, pageUrl: String, base: String): List<String> {
        val result = linkedSetOf(pageUrl)
        for (option in doc.select("select.woca-linkpages-dd option[value], .video-toolbar option[value]")) {
            localUrl(option.attr("value"), pageUrl, base)?.let(result::add)
        }
        val pagePath = runCatching { URI(pageUrl).path.trimEnd('/') }.getOrNull().orEmpty()
        if (pagePath.isNotEmpty()) {
            for (link in doc.select(".video-toolbar a[href]")) {
                val url = localUrl(link.attr("href"), pageUrl, base) ?: continue
                val path = runCatching { URI(url).path.trimEnd('/') }.getOrNull() ?: continue
                if (path == pagePath || path.startsWith("$pagePath/")) result.add(url)
            }
        }
        return result.toList()
    }

    fun episodes(doc: Document, pageUrl: String, base: String, defaultSeason: Int = 1): List<DiziBoxEpisode> {
        val result = linkedMapOf<String, DiziBoxEpisode>()
        for (link in doc.select("a[href]")) {
            val url = localUrl(link.attr("href"), pageUrl, base) ?: continue
            if (url == pageUrl) continue
            val path = runCatching { URI(url).path }.getOrNull() ?: continue
            val text = link.text().trim().removePrefix("İzledim ").trim()
            val label = listOf(text, link.attr("title"), link.attr("aria-label"))
                .firstOrNull { episodeNumber.containsMatchIn(it) }
            if (!episodePath.containsMatchIn(path) && label == null) continue
            val combined = "${label.orEmpty()} $path"
            val season = seasonNumber.find(combined)?.groupValues?.get(1)?.toIntOrNull()
                ?: link.parents().asSequence().mapNotNull { it.attr("data-season").toIntOrNull() }.firstOrNull()
                ?: defaultSeason
            val episode = episodeNumber.find(combined)?.groupValues?.get(1)?.toIntOrNull()
            val name = label ?: "Sezon $season Bölüm ${episode ?: ""}".trim()
            result.putIfAbsent(url, DiziBoxEpisode(url, name, season, episode))
        }
        return result.values.sortedWith(compareBy<DiziBoxEpisode> { it.season }.thenBy { it.episode ?: Int.MAX_VALUE })
    }

    fun seasons(doc: Document, pageUrl: String, base: String): List<Pair<String, Int>> {
        val result = linkedMapOf<String, Int>()
        for (link in doc.select("#seasons-list a[href], .seasons a[href], .seasons-list a[href], a[data-season][href]")) {
            val url = localUrl(link.attr("href"), pageUrl, base) ?: continue
            if (url == pageUrl) continue
            val path = runCatching { URI(url).path }.getOrNull() ?: continue
            if (episodePath.containsMatchIn(path) || episodeNumber.containsMatchIn(link.text())) continue
            val number = seasonNumber.find("${link.text()} $path")?.groupValues?.get(1)?.toIntOrNull()
                ?: link.attr("data-season").toIntOrNull() ?: continue
            result.putIfAbsent(url, number)
        }
        return result.toList()
    }
}
