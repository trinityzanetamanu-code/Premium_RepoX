package com.Rebahin

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class RebahinProvider internal constructor(private val browser: RebahinBrowser?) : MainAPI() {
    constructor() : this(null)

    override var mainUrl = REBAHIN_HOME_URL
    override var name = "Rebahin"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override var sequentialMainPage = true
    override var sequentialMainPageDelay: Long = 800L
    override var sequentialMainPageScrollDelay: Long = 200L

    private companion object {
        val LEGACY_HOSTS = setOf("rebahinxxi3.autos", "rebahinxxi3.boats")
        val PAGE_SUFFIX = Regex("""/page/(\d+)/?$""")
        val SEASON_NUMBER = Regex("""\bseason\s+(\d+)\b""", RegexOption.IGNORE_CASE)
        val EPISODE_NUMBER = Regex("""\b(?:episode|eps?)\s*\.?\s*(\d+)\b""", RegexOption.IGNORE_CASE)
        val STYLE_URL = Regex("""url\(\s*['"]?([^'")]+)""", RegexOption.IGNORE_CASE)
        val PLAYER_CONFIG = Regex("""\b(?:var|let|const)\s+config\s*=\s*(?=\{)""")
        val JUICY_CONFIG = Regex("""(?s)_juicycodes\((.*?)\)""")
    }

    override val mainPage = mainPageOf(
        "/movies/" to "Movies",
        "/series/" to "Serial TV",
        "/country/indonesia/" to "Indonesia",
        "/genre/series-indonesia/" to "Series Indonesia",
        "/country/south-korea/" to "South Korea",
        "/genre/drama-korea/" to "Drama Korea",
        "/genre/action/" to "Action",
        "/genre/adventure/" to "Adventure",
        "/genre/war/" to "War",
        "/genre/adult/" to "Adult",
        "/country/philippines/" to "Philippines"
    )

    private fun siteUrl(value: String): String? {
        val base = mainUrl.toHttpUrlOrNull() ?: return null
        val url = base.resolve(value.trim())?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
            ?: return null
        val host = url.host.removePrefix("www.")
        if (host == base.host.removePrefix("www.")) return url.toString()
        if (host !in LEGACY_HOSTS) return null
        return base.newBuilder()
            .encodedPath(url.encodedPath)
            .encodedQuery(url.encodedQuery)
            .fragment(null)
            .build().toString()
    }

    private fun httpUrl(base: String, value: String?): String? {
        val source = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return base.toHttpUrlOrNull()?.resolve(source)?.takeIf {
            it.username.isEmpty() && it.password.isEmpty()
        }?.toString()
    }

    private suspend fun page(url: String, referer: String = mainUrl): Document {
        if (browser?.canRead(url) == true) {
            val page = browser.read(url)
            return Jsoup.parse(page.html, page.url)
        }
        val response = app.get(url, referer = referer, timeout = 15L)
        return response.okhttpResponse.use {
            if (response.headers["cf-mitigated"] == "challenge") {
                val error = if (browser?.handles(url) == true) browser.verificationRequired() else
                    ErrorLoadingException("Rebahin meminta verifikasi akses (HTTP ${response.code}).")
                throw error
            }
            if (!response.isSuccessful) throw ErrorLoadingException("Rebahin mengembalikan HTTP ${response.code}.")
            Jsoup.parse(response.text, response.url)
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val category = siteUrl(request.data.removeSuffix("page/"))?.toHttpUrlOrNull()
            ?: throw ErrorLoadingException("Alamat kategori Rebahin tidak valid.")
        val url = if (page == 1) category else category.newBuilder()
            .encodedPath("${category.encodedPath.trimEnd('/')}/page/$page/")
            .build()
        val document = page(url.toString())
        val results = document.searchResults()
        val hasNext = results.isNotEmpty() && document.select(".pagination a[href], .wp-pagenavi a[href], a[rel=next][href]")
            .any { anchor ->
                val next = anchor.absUrl("href").toHttpUrlOrNull() ?: return@any false
                val nextPage = PAGE_SUFFIX.find(next.encodedPath)?.groupValues?.get(1)?.toIntOrNull()
                next.host == url.host && nextPage != null && nextPage > page
            }
        return newHomePageResponse(request, results, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val searchUrl = mainUrl.toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("s", query.trim())?.build() ?: return emptyList()
        return page(searchUrl.toString()).searchResults()
    }

    private fun Document.searchResults(): List<SearchResponse> =
        select("div.ml-item").mapNotNull { it.toSearchResult() }.distinctBy { it.url }

    private fun Element.toSearchResult(): SearchResponse? {
        val anchor = selectFirst("a.ml-mask[href]") ?: return null
        val title = anchor.attr("title").ifBlank { anchor.selectFirst(".mli-info h2")?.text().orEmpty() }
            .takeIf { it.isNotBlank() } ?: return null
        val href = siteUrl(anchor.absUrl("href").takeIf { it.isNotBlank() } ?: return null) ?: return null
        val img = selectFirst("img.mli-thumb")
        val poster = httpUrl(baseUri(), img?.attr("data-original")?.ifBlank {
            img.attr("data-src").ifBlank { img.attr("src") }
        })
        val quality = selectFirst("span.mli-quality")?.text()?.let(::getQualityFromString)
        val series = href.toHttpUrlOrNull()?.pathSegments?.firstOrNull() == "series" ||
            selectFirst(".mli-eps") != null

        return if (series) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                posterUrl = poster
                this.quality = quality
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                posterUrl = poster
                this.quality = quality
            }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = page(siteUrl(url) ?: return null)
        val detailUrl = siteUrl(document.location()) ?: return null
        val title = document.selectFirst("meta[itemprop=name]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("h3[itemprop=name], h1.entry-title")?.ownText()?.takeIf { it.isNotBlank() }
            ?: return null
        val isSeries = detailUrl.toHttpUrlOrNull()?.pathSegments?.firstOrNull() == "series"
        val cover = document.selectFirst("a.mvi-cover")
        val background = httpUrl(detailUrl, STYLE_URL.find(cover?.attr("style").orEmpty())?.groupValues?.get(1))
        val playUrl = siteUrl(cover?.absUrl("href").orEmpty().ifBlank {
            val action = if (isSeries) "watch" else "play"
            "${detailUrl.trimEnd('/')}/$action/"
        }) ?: return null

        val poster = httpUrl(detailUrl, document.selectFirst("meta[property=og:image]")?.attr("content"))
            ?: httpUrl(detailUrl, document.selectFirst("meta[itemprop=image]")?.attr("content"))
            ?: httpUrl(detailUrl, STYLE_URL.find(
                document.selectFirst("div.mvic-thumb")?.attr("style").orEmpty()
            )?.groupValues?.get(1))
        val plot = document.selectFirst("div.sinopsis-indo, div.desc, div.rt-Text")?.text()?.trim()
        val rating = document.selectFirst("[itemprop=ratingValue], span.irank-voters, span.rating, div.btn-danger.averagerate")
        val parsedScore = rating?.attr("content")?.ifBlank { rating.text() }?.trim()?.replace(',', '.')
            ?.toFloatOrNull()?.takeIf { it in 0f..10f }?.let { Score.from10(it) }

        val metadata = document.select("div.mvic-info p").associateBy { it.text().substringBefore(':').trim() }
        val year = metadata["Release Date"]?.text()?.substringAfter(':')?.trim()?.take(4)?.toIntOrNull()
            ?: Regex("""\((\d{4})\)\s*$""").find(title)?.groupValues?.get(1)?.toIntOrNull()
        val duration = metadata["Duration"]?.text()?.let { Regex("""\d+""").find(it)?.value?.toIntOrNull() }
        val genres = metadata["Genre"]?.select("a")?.map { it.text() }.orEmpty()
        val cast = metadata["Actors"]?.select("a")?.map { ActorData(Actor(it.text())) }.orEmpty()

        return if (isSeries) {
            val watch = page(playUrl, detailUrl)
            val season = SEASON_NUMBER.find(title)?.groupValues?.get(1)?.toIntOrNull()
            val episodes = watch.select("#list-eps a.btn-eps[data-iframe]")
                .filter { it.attr("data-iframe").isNotBlank() }
                .groupBy { button ->
                    val label = button.text().trim()
                    val number = EPISODE_NUMBER.find(label)?.groupValues?.get(1)?.toIntOrNull()
                        ?: label.toIntOrNull()
                    val episodeSeason = button.attr("data-season").toIntOrNull() ?: season
                    Triple(episodeSeason, number, if (number == null) label else "")
                }
                .map { (episode, buttons) ->
                    val sources = buttons.map { it.attr("data-iframe").trim() }.distinct()
                    val data = (listOf(watch.location()) + sources).joinToString("##")
                    newEpisode(data) {
                        name = buttons.first().text().trim()
                        this.season = episode.first
                        this.episode = episode.second
                    }
                }

            newTvSeriesLoadResponse(title, detailUrl, TvType.TvSeries, episodes) {
                posterUrl = poster
                backgroundPosterUrl = background
                this.plot = plot
                score = parsedScore
                this.year = year
                this.duration = duration
                tags = genres
                actors = cast
            }
        } else {
            newMovieLoadResponse(title, detailUrl, TvType.Movie, playUrl) {
                posterUrl = poster
                backgroundPosterUrl = background
                this.plot = plot
                score = parsedScore
                this.year = year
                this.duration = duration
                tags = genres
                actors = cast
            }
        }
    }

    private fun decryptJuicyCodes(payload: String): String {
        if (payload.length < 3) return ""
        
        val salt = payload.takeLast(3)
        val ciphertext = payload.dropLast(3)

        var saltDigits = ""
        for (ch in salt) {
            saltDigits += (ch.code - 100).toString()
        }
        val saltValue = saltDigits.toIntOrNull() ?: return ""

        val cleanCiphertext = ciphertext.replace("_", "+").replace("-", "/")
        val decodedBytes = Base64.decode(cleanCiphertext, Base64.DEFAULT)
        val decodedString = String(decodedBytes, Charsets.UTF_8)

        val symbolMap = listOf("`", "%", "-", "+", "*", "$", "!", "_", "^", "=")
        var digitString = ""
        for (ch in decodedString) {
            val idx = symbolMap.indexOf(ch.toString())
            if (idx != -1) {
                digitString += idx.toString()
            }
        }

        val sb = java.lang.StringBuilder()
        val chunks = digitString.chunked(4)
        for (chunk in chunks) {
            if (chunk.length == 4) {
                val chunkInt = chunk.toIntOrNull() ?: continue
                val charCode = (chunkInt % 1000) - saltValue
                sb.append(charCode.toChar())
            }
        }
        return sb.toString()
    }

    private fun playerUrl(base: String, value: String): String? {
        val input = value.trim()
        if (input.startsWith("/") || input.startsWith("https://", true) || input.startsWith("http://", true)) {
            return httpUrl(base, input)
        }
        val decoded = try {
            String(Base64.decode(input, Base64.DEFAULT), Charsets.UTF_8).trim()
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (!decoded.startsWith("/") && !decoded.startsWith("https://", true) && !decoded.startsWith("http://", true)) {
            return null
        }
        val target = httpUrl(base, decoded)?.toHttpUrlOrNull() ?: return null
        if (target.encodedPath.trimEnd('/') == "/iembed") return target.toString()
        return base.toHttpUrlOrNull()?.newBuilder()?.encodedPath("/iembed/")?.query(null)
            ?.addQueryParameter("source", input)?.fragment(null)?.build()?.toString()
    }

    private fun mediaType(url: String, declared: String? = null): ExtractorLinkType? {
        val path = url.toHttpUrlOrNull()?.encodedPath?.lowercase() ?: return null
        return when {
            path.endsWith(".m3u8") || declared in setOf("hls", "m3u8", "application/x-mpegurl", "application/vnd.apple.mpegurl") ->
                ExtractorLinkType.M3U8
            path.endsWith(".mpd") || declared in setOf("dash", "application/dash+xml") -> ExtractorLinkType.DASH
            path.endsWith(".mp4") || path.endsWith(".webm") || declared in setOf("mp4", "video/mp4", "video/webm") ->
                ExtractorLinkType.VIDEO
            else -> null
        }
    }

    private fun playerConfigs(document: Document): List<JsonNode> =
        document.select("script").mapNotNull { script ->
            val code = script.data()
            try {
                val packed = JUICY_CONFIG.find(code)?.groupValues?.get(1)
                    ?.replace(Regex("""["'+\s]"""), "")
                val config = if (packed == null) code else decryptJuicyCodes(packed)
                val assignment = PLAYER_CONFIG.find(config) ?: return@mapNotNull null
                val json = config.substring(assignment.range.last + 1)
                mapper.factory.createParser(json).use { mapper.readTree<JsonNode>(it) }
            } catch (_: Exception) {
                null
            }
        }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("##")
        val watchUrl = siteUrl(parts.first()) ?: return false
        val watch = page(watchUrl)
        val candidates = if (parts.size > 1) {
            parts.drop(1)
        } else {
            val servers = watch.select(".server-wrapper [data-iframe], #iframe-embed, #colimedia iframe")
                .ifEmpty { watch.select("[data-iframe]") }
            servers.map { it.attr("data-iframe").ifBlank { it.attr("src").ifBlank { it.attr("data-src") } } }
        }
        val seenLinks = mutableSetOf<String>()
        val seenSubtitles = mutableSetOf<String>()
        val seenPlayers = mutableSetOf<Pair<String, String>>()

        fun emitSubtitle(file: SubtitleFile) {
            if (seenSubtitles.add(file.url)) subtitleCallback(file)
        }

        fun emitLink(link: ExtractorLink) {
            if (link.url.toHttpUrlOrNull() != null && seenLinks.add(link.url)) callback(link)
        }

        suspend fun emitMedia(url: String, referer: String, type: String? = null, label: String? = null) {
            val format = mediaType(url, type?.lowercase()) ?: return
            emitLink(newExtractorLink(name, "Rebahin", url, format) {
                this.referer = referer
                quality = getQualityFromName(label)
            })
        }

        suspend fun readMedia(document: Document) {
            val player = document.location()
            document.select("video[src], video source[src]").forEach { source ->
                val url = httpUrl(player, source.attr("src")) ?: return@forEach
                emitMedia(url, player, source.attr("type"), source.attr("label"))
            }
            document.select("video track[src]").forEach { track ->
                if (track.attr("kind").lowercase() !in setOf("captions", "subtitles")) return@forEach
                val url = httpUrl(player, track.attr("src")) ?: return@forEach
                emitSubtitle(newSubtitleFile(track.attr("label").ifBlank { track.attr("srclang") }, url))
            }
            for (config in playerConfigs(document)) {
                val sources = config.path("sources")
                val video = if (sources.isArray) sources.toList() else listOf(sources, config)
                for (source in video) {
                    val url = httpUrl(player, source.path("file").asText(null)) ?: continue
                    emitMedia(url, player, source.path("type").asText(null), source.path("label").asText(null))
                }
                for (track in config.path("tracks")) {
                    if (track.path("kind").asText().lowercase() !in setOf("captions", "subtitles")) continue
                    val url = httpUrl(player, track.path("file").asText(null)) ?: continue
                    emitSubtitle(newSubtitleFile(track.path("label").asText("Subtitle"), url))
                }
            }
        }

        suspend fun resolvePlayer(url: String, referer: String) {
            var emitted = false
            val markLink: (ExtractorLink) -> Unit = { link ->
                if (link.url.toHttpUrlOrNull() != null) {
                    emitted = true
                    emitLink(link)
                }
            }
            val host = url.toHttpUrlOrNull()?.host
            val abyss = if (host == "player.abyssplayer.com") extractorApis.lastOrNull {
                it.mainUrl.toHttpUrlOrNull()?.host in setOf("abyssplayer.com", "player.abyssplayer.com")
            } else null
            if (abyss != null) abyss.getUrl(url, referer, ::emitSubtitle, markLink)
            if (!emitted) loadExtractor(url, referer, ::emitSubtitle, markLink)
            if (!emitted) readMedia(page(url, referer))
        }

        if (parts.size == 1) readMedia(watch)
        for (candidate in candidates) {
            val url = playerUrl(watch.location(), candidate) ?: continue
            val address = url.toHttpUrlOrNull() ?: continue
            try {
                if (address.encodedPath.trimEnd('/') == "/iembed" && siteUrl(url) != null) {
                    val source = address.queryParameter("source") ?: continue
                    if (!seenPlayers.add(address.host to source)) continue
                    val wrapper = page(url, watch.location())
                    readMedia(wrapper)
                    for (iframe in wrapper.select("iframe[src], iframe[data-src]")) {
                        val resolved = httpUrl(wrapper.location(), iframe.attr("src").ifBlank { iframe.attr("data-src") })
                            ?: continue
                        try {
                            if (mediaType(resolved) != null) emitMedia(resolved, wrapper.location())
                            else resolvePlayer(resolved, wrapper.location())
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logError(e)
                        }
                    }
                } else if (seenPlayers.add(address.host to url)) {
                    if (mediaType(url) != null) emitMedia(url, watch.location())
                    else resolvePlayer(url, watch.location())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logError(e)
            }
        }

        return seenLinks.isNotEmpty()
    }
}
