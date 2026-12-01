package com.Rebahin

import android.content.SharedPreferences
import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.util.concurrent.TimeUnit

class RebahinProvider internal constructor(
    private val browser: RebahinBrowser?,
    private val homeCache: SharedPreferences?
) : MainAPI() {
    constructor() : this(null, null)

    override var mainUrl = REBAHIN_HOME_URL
    override var name = "Rebahin"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override var sequentialMainPageScrollDelay: Long = 200L

    private val catalogRequests = Mutex()
    private var lastCatalogRequest: Long? = null
    private var lastCatalogDenial: Long? = null

    private companion object {
        const val HOME_CACHE_FRESH_MS = 5 * 60 * 1000L
        const val CATALOG_REQUEST_INTERVAL_MS = 800L
        const val CATALOG_DENIAL_COOLDOWN_MS = 5_000L
        val LEGACY_HOSTS = setOf("rebahinxxi3.autos", "rebahinxxi3.boats")
        val PAGE_SUFFIX = Regex("""/page/(\d+)/?$""")
        val SEASON_NUMBER = Regex("""\bseason\s+(\d+)\b""", RegexOption.IGNORE_CASE)
        val EPISODE_NUMBER = Regex("""\b(?:episode|eps?)\s*\.?\s*(\d+)\b""", RegexOption.IGNORE_CASE)
        val STYLE_URL = Regex("""url\(\s*['"]?([^'")]+)""", RegexOption.IGNORE_CASE)
        val TMDB_FILENAME = Regex("""[A-Za-z0-9]{27}\.jpg""")
        val ABYSS_HOSTS = setOf("abyssplayer.com", "player.abyssplayer.com")
        val SERVER_ACTION = Regex("""load_(?:movie|episode)_iframe\(\s*(\d+)\s*,\s*(\d+)\s*\)\s*;?""")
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
            val page = browser.read(url, referer)
            return Jsoup.parse(page.html, page.url)
        }
        val response = app.get(url, referer = referer, timeout = 15L)
        return response.okhttpResponse.use {
            if (response.code == 403 || response.headers["cf-mitigated"].equals("challenge", ignoreCase = true))
                throw RebahinAccessDenied()
            if (!response.isSuccessful) throw ErrorLoadingException("Rebahin mengembalikan HTTP ${response.code}.")
            Jsoup.parse(response.text, response.url)
        }
    }

    private data class CatalogPage(
        val results: List<SearchResponse>,
        val hasNext: Boolean,
        val savedAt: Long = System.currentTimeMillis()
    ) {
        fun response(request: MainPageRequest) = newHomePageResponse(request, results, hasNext)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val category = siteUrl(request.data.removeSuffix("page/"))?.toHttpUrlOrNull()
            ?: throw ErrorLoadingException("Alamat kategori Rebahin tidak valid.")
        val url = if (page == 1) category else category.newBuilder()
            .encodedPath("${category.encodedPath.trimEnd('/')}/page/$page/")
            .build()
        val key = url.toString()
        if (page > 1) return catalogPage(page(key), page).response(request)

        val saved = readCatalog(key)
        if (saved != null && System.currentTimeMillis() - saved.savedAt in 0 until HOME_CACHE_FRESH_MS) {
            return saved.response(request)
        }

        val live = catalogAttempt {
            withTimeoutOrNull(if (saved == null) 15_000L else 4_000L) {
                catalogPage(requestCatalog(key), page)
            }
        }
        if (live != null && live.results.isNotEmpty()) {
            saveCatalog(key, live)
            return live.response(request)
        }
        if (saved != null) return saved.copy(hasNext = false).response(request)

        // Reuse a v10 browser cache when it still has a previously loaded catalog page.
        if (browser?.handles(key) == true) {
            val cached = withTimeoutOrNull(2_500L) {
                catalogAttempt {
                    val old = browser.readCachedCatalog(key, mainUrl)
                    catalogPage(Jsoup.parse(old.html, old.url), page)
                }
            }
            if (cached != null && cached.results.isNotEmpty()) {
                val offline = cached.copy(hasNext = false, savedAt = 0L)
                saveCatalog(key, offline)
                return offline.response(request)
            }
        }
        return newHomePageResponse(request, emptyList(), hasNext = false)
    }

    private suspend fun requestCatalog(url: String): Document = catalogRequests.withLock {
        val now = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
        lastCatalogDenial?.let { if (now - it < CATALOG_DENIAL_COOLDOWN_MS) throw RebahinAccessDenied() }
        lastCatalogRequest?.let { delay((CATALOG_REQUEST_INTERVAL_MS - (now - it)).coerceAtLeast(0L)) }
        lastCatalogRequest = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
        try {
            page(url)
        } catch (error: RebahinAccessDenied) {
            lastCatalogDenial = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
            throw error
        }
    }

    private suspend fun catalogAttempt(block: suspend () -> CatalogPage?): CatalogPage? = try {
        block()
    } catch (_: IOException) {
        null
    } catch (_: ErrorLoadingException) {
        null
    }

    private fun catalogPage(document: Document, page: Int): CatalogPage {
        val host = document.location().toHttpUrlOrNull()?.host
        val results = document.searchResults()
        val hasNext = results.isNotEmpty() && document.select(".pagination a[href], .wp-pagenavi a[href], a[rel=next][href]")
            .any { anchor ->
                val next = anchor.absUrl("href").toHttpUrlOrNull() ?: return@any false
                val nextPage = PAGE_SUFFIX.find(next.encodedPath)?.groupValues?.get(1)?.toIntOrNull()
                next.host == host && nextPage != null && nextPage > page
            }
        return CatalogPage(results, hasNext)
    }

    private fun readCatalog(url: String): CatalogPage? {
        val encoded = homeCache?.getString(url, null) ?: return null
        return try {
            val page = JSONObject(encoded)
            val items = page.getJSONArray("items")
            val results = (0 until items.length()).mapNotNull { index ->
                val item = items.getJSONObject(index)
                val href = siteUrl(item.getString("url")) ?: return@mapNotNull null
                val quality = SearchQuality.entries.firstOrNull { it.name == item.optString("quality") }
                catalogCard(
                    item.getString("name"), href, item.optBoolean("series"),
                    item.optString("poster").takeIf { it.isNotBlank() }, quality
                )
            }
            results.takeIf { it.isNotEmpty() }?.let {
                CatalogPage(it, page.getBoolean("hasNext"), page.getLong("savedAt"))
            }
        } catch (_: JSONException) {
            null
        }
    }

    private fun saveCatalog(url: String, page: CatalogPage) {
        val items = JSONArray()
        for (result in page.results) {
            items.put(JSONObject()
                .put("name", result.name)
                .put("url", result.url)
                .put("series", result.type == TvType.TvSeries)
                .put("poster", result.posterUrl)
                .put("quality", result.quality?.name))
        }
        val encoded = JSONObject().put("items", items)
            .put("hasNext", page.hasNext).put("savedAt", page.savedAt)
        homeCache?.edit()?.putString(url, encoded.toString())?.apply()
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
        val poster = posterUrl(baseUri(), img?.attr("data-original"), img?.attr("data-src"), img?.attr("src"))
        val quality = selectFirst("span.mli-quality")?.text()?.let(::getQualityFromString)
        val series = href.toHttpUrlOrNull()?.pathSegments?.firstOrNull() == "series" ||
            selectFirst(".mli-eps") != null

        return catalogCard(title, href, series, poster, quality)
    }

    private fun catalogCard(
        title: String, href: String, series: Boolean, poster: String?, quality: SearchQuality?
    ): SearchResponse =
        if (series) {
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

    private fun posterUrl(base: String, vararg candidates: String?): String? {
        val original = candidates.mapNotNull { httpUrl(base, it)?.toHttpUrlOrNull() }
        original.firstOrNull { it.host == "image.tmdb.org" }?.let { return it.toString() }
        for (image in original) {
            val filename = image.pathSegments.lastOrNull() ?: continue
            if (siteUrl(image.toString()) != null && image.encodedPath.startsWith("/wp-content/uploads/") &&
                TMDB_FILENAME.matches(filename)
            ) {
                return "https://image.tmdb.org/t/p/w342/$filename"
            }
        }
        return original.firstOrNull()?.toString()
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

        val poster = posterUrl(
            detailUrl,
            document.selectFirst("meta[itemprop=image]")?.attr("content"),
            document.selectFirst("meta[property=og:image]")?.attr("content"),
            STYLE_URL.find(document.selectFirst("div.mvic-thumb")?.attr("style").orEmpty())?.groupValues?.get(1)
        )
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

    private fun decodePlayer(value: String): String? = try {
        String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8).trim().takeIf {
            it.startsWith("/") || it.startsWith("https://", true) || it.startsWith("http://", true)
        }
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun playerUrl(base: String, value: String): String? {
        val input = value.trim()
        if (input.startsWith("/") || input.startsWith("https://", true) || input.startsWith("http://", true)) {
            return httpUrl(base, input)
        }
        val decoded = decodePlayer(input) ?: return null
        val target = httpUrl(base, decoded)?.toHttpUrlOrNull() ?: return null
        if (target.encodedPath.trimEnd('/') == "/iembed") return target.toString()
        return base.toHttpUrlOrNull()?.newBuilder()?.encodedPath("/iembed/")?.query(null)
            ?.addQueryParameter("source", input)?.fragment(null)?.build()?.toString()
    }

    private data class PlayerCandidate(val source: String, val pageUrl: String? = null)

    private fun playerCandidates(watch: Document, parts: List<String>): List<PlayerCandidate> {
        val episode = parts.size > 1
        val elements = if (episode) {
            watch.select("#list-eps a.btn-eps[data-iframe]")
        } else {
            watch.select(".server-wrapper [data-iframe], #iframe-embed, #colimedia iframe")
                .ifEmpty { watch.select("[data-iframe]") }
        }
        val controls = elements.mapNotNull { element ->
            val source = element.attr("data-iframe").ifBlank { element.attr("src").ifBlank { element.attr("data-src") } }
                .takeIf { it.isNotBlank() }?.trim() ?: return@mapNotNull null
            val action = SERVER_ACTION.matchEntire(element.attr("onclick").trim())
            val pageUrl = action?.destructured?.let { (episodeId, server) ->
                watch.location().toHttpUrlOrNull()?.newBuilder()
                    ?.setQueryParameter("ep", episodeId)?.setQueryParameter("sv", server)?.build()?.toString()
            }
            PlayerCandidate(source, pageUrl)
        }
        if (!episode) return controls

        val bySource = controls.associateBy { it.source }
        return parts.drop(1).map { source -> bySource[source.trim()] ?: PlayerCandidate(source) }
    }

    internal suspend fun sitePlayer(data: String): String? {
        val parts = data.split("##")
        val watchUrl = siteUrl(parts.first()) ?: return null
        val watch = page(watchUrl)
        val servers = playerCandidates(watch, parts).filter { it.pageUrl != null }
        val preferred = servers.firstOrNull { candidate ->
            val source = decodePlayer(candidate.source) ?: candidate.source
            httpUrl(watch.location(), source)?.toHttpUrlOrNull()?.host in ABYSS_HOSTS
        }
        return preferred?.pageUrl ?: (if (parts.size > 1) servers.firstOrNull()?.pageUrl else null) ?: watch.location()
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
        val candidates = playerCandidates(watch, parts)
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
            document.select("video[src], video[data-src], video source[src], video source[data-src]").forEach { source ->
                val url = httpUrl(player, source.attr("src").ifBlank { source.attr("data-src") }) ?: return@forEach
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
            val abyss = if (host in ABYSS_HOSTS) extractorApis.lastOrNull {
                it.mainUrl.toHttpUrlOrNull()?.host in ABYSS_HOSTS
            } else null
            if (abyss != null) {
                try {
                    abyss.getUrl(url, referer, ::emitSubtitle, markLink)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logError(e)
                }
            } else {
                loadExtractor(url, referer, ::emitSubtitle, markLink)
            }
            if (!emitted) readMedia(page(url, referer))
        }

        if (parts.size == 1) readMedia(watch)
        for (candidate in candidates) {
            val url = playerUrl(watch.location(), candidate.source) ?: continue
            val address = url.toHttpUrlOrNull() ?: continue
            try {
                if (address.encodedPath.trimEnd('/') == "/iembed" && siteUrl(url) != null) {
                    val source = address.queryParameter("source") ?: continue
                    if (!seenPlayers.add(address.host to source)) continue
                    val wrapper = page(url, candidate.pageUrl ?: watch.location())
                    val loadedPath = wrapper.location().toHttpUrlOrNull()?.encodedPath?.trimEnd('/')
                    if (siteUrl(wrapper.location()) != null && loadedPath != "/iembed") continue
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
