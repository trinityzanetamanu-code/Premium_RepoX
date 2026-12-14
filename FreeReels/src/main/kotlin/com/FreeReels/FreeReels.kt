package com.FreeReels

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.security.SecureRandom

class FreeReels : MainAPI() {
    override var mainUrl = "https://m.mydramawave.com"

    // API native resmi FreeReels (bukan API H5 yang paywall).
    // Versi 2.4.0 adalah versi klien resmi yang respons JSON-nya masih
    // plaintext; konten yang disajikan tetap jalur IAA gratis yang sama.
    private val apiUrl = "https://apiv2.free-reels.com/frv2-api"
    private val appVersion = "2.4.0"

    override var name = "FreeReels"
    override var lang = "id"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.Anime)

    private val secureRandom = SecureRandom()
    private val deviceId = (1..32).map { "0123456789abcdef"[secureRandom.nextInt(16)] }.joinToString("")
    private val sessionId = java.util.UUID.randomUUID().toString()

    private val authSalt = "8IAcbWyCsVhYv82S2eofRqK1DF3nNDAv"
    private val oauthSalt = "$authSalt&"

    private var sessionToken: String? = null
    private var sessionSecret: String? = null
    private val sessionLock = Mutex()

    private data class NativeCategory(
        val key: String,
        val name: String,
        val tabKey: String,
        val positionIndex: Int,
        val rankType: String? = null
    )

    // Urutan ini wajib sama dengan aplikasi resmi.
    private val nativeCategories = listOf(
        NativeCategory("popular", "POPULER", "503", 10000),
        NativeCategory("dubbing", "DUBBING", "514", 10000),
        NativeCategory("anime", "ANIME", "547", 10001),
        NativeCategory("rank", "PERINGKAT", "", 10000, rankType = "popular"),
        NativeCategory("new", "BARU", "505", 10000),
        NativeCategory("coming_soon", "SEGERA HADIR", "622", 10000),
        NativeCategory("female", "WANITA", "504", 10000),
        NativeCategory("male", "PRIA", "506", 10000)
    )

    override val mainPage = mainPageOf(
        "popular" to "POPULER",
        "dubbing" to "DUBBING",
        "anime" to "ANIME",
        "rank" to "PERINGKAT",
        "new" to "BARU",
        "coming_soon" to "SEGERA HADIR",
        "female" to "WANITA",
        "male" to "PRIA"
    )

    private fun md5(input: String): String {
        val md = MessageDigest.getInstance("MD5")
        return md.digest(input.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun getNativeHeaders(language: String = "id", includeAuth: Boolean = true): MutableMap<String, String> {
        val english = language.equals("en", ignoreCase = true)
        val locale = if (english) "en-US" else "id-ID"
        val headers = mutableMapOf(
            "Accept" to "application/json",
            "Content-Type" to "application/json",
            "OpCountryCode" to "ID",
            "X-AppEngine-Country" to "ID",
            "app-language" to language,
            "prefer_country" to "ID",
            "locale" to locale,
            "language" to language,
            "country" to "ID",
            "X-Timezone" to "Asia/Jakarta",
            "timezone" to "7",
            "X-Timezone-offset" to "7",
            "network-type" to "WIFI",
            "screen-width" to "411",
            "screen-height" to "891",
            "is-mainland" to "false",
            "device-memory" to "8.00",
            "device-country" to "ID",
            "device-language" to locale,
            "x-device-model" to "23090RA98G",
            "x-device-manufacturer" to "Xiaomi",
            "x-device-brand" to "Redmi",
            "x-device-product" to "sky",
            "x-device-fingerprint" to "Redmi/sky_global/sky:14/UKQ1.231003.002/V816.0.11.0.UMWMIXM:user/release-keys",
            "session-id" to sessionId,
            "device-id" to deviceId,
            "device-version" to "34",
            "device" to "android",
            "app-name" to "com.freereels.app",
            "app-version" to appVersion,
            "channel" to "googleplay",
            "User-Agent" to "okhttp/4.12.0"
        )

        if (includeAuth && sessionToken != null) {
            headers["Authorization"] =
                "oauth_signature=${md5(oauthSalt + (sessionSecret ?: ""))},oauth_token=${sessionToken},ts=${System.currentTimeMillis()}"
        }
        return headers
    }

    private suspend fun ensureSession(force: Boolean = false) {
        if (!force && sessionToken != null) return
        sessionLock.withLock {
            if (!force && sessionToken != null) return@withLock

            sessionToken = null
            sessionSecret = null

            val body = mapOf(
                "device_id" to deviceId,
                "device_name" to "sky",
                "sign" to md5(authSalt + deviceId)
            ).toJson().toRequestBody("application/json".toMediaTypeOrNull())

            val response = app.post(
                "$apiUrl/anonymous/login",
                headers = getNativeHeaders(includeAuth = false),
                requestBody = body
            ).text

            val auth = tryParseJson<NativeAuthResponse>(response)
            val token = auth?.data?.authKey
            if (token.isNullOrBlank()) {
                throw ErrorLoadingException("Gagal membuat sesi tamu FreeReels")
            }
            sessionToken = token
            sessionSecret = auth.data?.authSecret ?: ""
        }
    }

    private fun isAuthFailure(text: String): Boolean {
        return Regex("\"code\"\\s*:\\s*401").containsMatchIn(text)
    }

    private suspend fun apiGet(path: String): String {
        ensureSession()
        var text = app.get("$apiUrl$path", headers = getNativeHeaders()).text
        if (isAuthFailure(text)) {
            ensureSession(force = true)
            text = app.get("$apiUrl$path", headers = getNativeHeaders()).text
        }
        return text
    }

    private suspend fun apiPost(path: String, body: RequestBody, language: String = "id"): String {
        ensureSession()
        var text = app.post(
            "$apiUrl$path",
            headers = getNativeHeaders(language = language),
            requestBody = body
        ).text
        if (isAuthFailure(text)) {
            ensureSession(force = true)
            text = app.post(
                "$apiUrl$path",
                headers = getNativeHeaders(language = language),
                requestBody = body
            ).text
        }
        return text
    }

    private fun extractMovies(dataObj: UniversalFeedData?, dest: MutableList<UniversalItem>) {
        if (dataObj == null) return

        fun extract(itemsList: List<UniversalItem>?) {
            itemsList?.forEach { item ->
                if (item.type?.contains("banner", ignoreCase = true) == true) return@forEach

                val hasIdentity = !item.key.isNullOrBlank() || item.id != null || item.seriesId != null
                if (hasIdentity && (!item.title.isNullOrBlank() || !item.name.isNullOrBlank())) {
                    dest.add(item)
                }

                // Modul pembungkus tidak punya identitas, tetapi item di dalamnya
                // tetap harus ditelusuri.
                extract(item.items)
                extract(item.list)
            }
        }

        extract(dataObj.items)
        extract(dataObj.list)
        extract(dataObj.components)
        extract(dataObj.modules)
    }

    private fun hasPlayableSource(ep: NativeEpisode): Boolean {
        return !ep.externalAudioH264.isNullOrBlank() ||
            !ep.externalAudioH265.isNullOrBlank() ||
            !ep.m3u8Url.isNullOrBlank() ||
            !ep.videoUrl.isNullOrBlank()
    }

    private fun cleanMediaUrl(raw: String?): String? {
        val url = raw?.trim()
            ?.replace("\\/", "/")
            ?.replace("&amp;", "&")
            ?: return null
        if (url.isBlank()) return null
        if (url.startsWith("//")) return "https:$url"
        return if (url.startsWith("http", ignoreCase = true)) url else fixUrlNull(url)
    }

    private fun pickVideoUrl(ep: NativeEpisode): String? {
        // Gunakan mapNotNull agar field kosong ("") tidak menghentikan
        // pencarian ke field berikutnya.
        val candidates = listOf(
            ep.externalAudioH264,
            ep.m3u8Url,
            ep.videoUrl,
            ep.externalAudioH265
        )
        return candidates.asSequence().mapNotNull { cleanMediaUrl(it) }.firstOrNull()
    }

    private suspend fun getCategoryPage(category: NativeCategory, page: Int): Pair<List<UniversalItem>, Boolean> {
        // PERINGKAT memakai data ranking asli dari server, bukan daftar drama biasa.
        if (category.rankType != null) {
            if (page > 1) return emptyList<UniversalItem>() to false
            val body = mapOf("type" to category.rankType)
                .toJson()
                .toRequestBody("application/json".toMediaTypeOrNull())
            val data = tryParseJson<UniversalFeedResponse>(
                apiPost("/homepage/v3/rank", body)
            )?.data ?: return emptyList<UniversalItem>() to false

            val items = mutableListOf<UniversalItem>()
            extractMovies(data, items)
            return items to false
        }

        val indexPath = "/homepage/v2/tab/index?tab_key=${category.tabKey}" +
            "&position_index=${category.positionIndex}&rec_trigger=0"
        val moduleIndex = tryParseJson<UniversalFeedResponse>(apiGet(indexPath))?.data
            ?: return emptyList<UniversalItem>() to false

        if (page <= 1) {
            val items = mutableListOf<UniversalItem>()
            extractMovies(moduleIndex, items)
            val hasMore = moduleIndex.pageInfo?.hasMore == true &&
                !moduleIndex.pageInfo?.next.isNullOrBlank()
            return items to hasMore
        }

        val recommendModule = moduleIndex.items?.firstOrNull {
            it.type == "recommend" && !it.moduleKey.isNullOrBlank()
        } ?: moduleIndex.items?.firstOrNull { !it.moduleKey.isNullOrBlank() }

        val moduleKey = recommendModule?.moduleKey ?: return emptyList<UniversalItem>() to false
        var currentNext: String? = moduleIndex.pageInfo?.next
            ?: return emptyList<UniversalItem>() to false
        var currentData: UniversalFeedData? = null

        for (i in 1 until page) {
            if (currentNext.isNullOrBlank()) break
            val body = mapOf(
                "module_key" to moduleKey,
                "next" to currentNext,
                "user_new_theater" to false
            ).toJson().toRequestBody("application/json".toMediaTypeOrNull())

            currentData = tryParseJson<UniversalFeedResponse>(
                apiPost("/homepage/v2/tab/feed", body)
            )?.data
            currentNext = currentData?.pageInfo?.next
        }

        val items = mutableListOf<UniversalItem>()
        extractMovies(currentData, items)
        val hasMore = items.isNotEmpty() &&
            currentData?.pageInfo?.hasMore == true &&
            !currentNext.isNullOrBlank()
        return items to hasMore
    }

    private suspend fun findNativeItemBySeriesKey(seriesKey: String): UniversalItem? {
        for (cat in nativeCategories) {
            val (items, _) = getCategoryPage(cat, 1)
            val match = items.firstOrNull {
                it.key == seriesKey || it.id?.toString() == seriesKey || it.seriesId?.toString() == seriesKey
            }
            if (match != null) return match
        }
        return null
    }

    private suspend fun fetchEpisodeFromApi(
        seriesKey: String,
        episodeId: String?,
        index: Int?
    ): NativeEpisode? {
        return try {
            ensureSession()
            val episodes = tryParseJson<NativeDetailResponse>(
                apiGet("/drama/info_v2?series_id=$seriesKey&scene=detail&first_launch=false")
            )?.data?.info?.episodeList ?: return null

            episodes.firstOrNull { ep ->
                (!episodeId.isNullOrBlank() && ep.id == episodeId) ||
                    (index != null && ep.index == index)
            } ?: episodes.firstOrNull { index != null && it.index == index }
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        ensureSession()
        val category = nativeCategories.find { it.key == request.data }
            ?: throw ErrorLoadingException("Kategori tidak ditemukan")

        val (rawItems, hasMore) = getCategoryPage(category, page)

        val items = rawItems.mapNotNull { item ->
            val title = (item.title ?: item.name)?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val idStr = (item.id?.toString() ?: item.key ?: item.seriesId?.toString())
                ?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null

            val isDubbed = category.key == "dubbing" ||
                title.contains("Dubbed", true) ||
                title.contains("Sulih Suara", true) ||
                title.contains("(Dub)", true)

            newAnimeSearchResponse(title, idStr, TvType.AsianDrama) {
                this.posterUrl = fixUrlNull(item.cover ?: item.verticalCover)
            }.apply { if (isDubbed) addDubStatus(DubStatus.Dubbed) }
        }.distinctBy { it.url }

        return newHomePageResponse(request.name, items, hasNext = hasMore)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        ensureSession()
        val nextToken = if (page == 1) "" else "offset=${(page - 1) * 20}&page_size=20"
        val searchItems = mutableListOf<UniversalItem>()
        var hasMore = false

        // Cari dengan bahasa aplikasi, lalu fallback ke Inggris bila kosong.
        for (language in listOf("id", "en")) {
            val body = mapOf(
                "scence" to "series_tag",
                "keyword" to query,
                "next" to nextToken,
                "timestamp" to System.currentTimeMillis().toString()
            ).toJson().toRequestBody("application/json".toMediaTypeOrNull())

            val response = apiPost("/search/drama", body, language = language)

            try {
                val dataObj = tryParseJson<UniversalFeedResponse>(response)?.data
                if (dataObj != null) {
                    hasMore = dataObj.pageInfo?.hasMore ?: false
                    extractMovies(dataObj, searchItems)
                }
            } catch (e: Exception) {
            }
            if (searchItems.isNotEmpty()) break
        }

        val list = searchItems.mapNotNull { item ->
            val title = (item.name ?: item.title)?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val idStr = (item.id?.toString() ?: item.key ?: item.seriesId?.toString())
                ?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null

            val isDubbed = title.contains("Dubbed", true) ||
                title.contains("Sulih Suara", true) ||
                title.contains("(Dub)", true)

            newAnimeSearchResponse(title, idStr, TvType.AsianDrama) {
                this.posterUrl = fixUrlNull(item.cover ?: item.verticalCover)
            }.apply { if (isDubbed) addDubStatus(DubStatus.Dubbed) }
        }.distinctBy { it.url }

        return newSearchResponseList(list, hasNext = hasMore)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return search(query, 1)?.items ?: emptyList()
    }

    private suspend fun resolveSeriesId(input: String): String {
        val trimmed = input.trim()
        Regex("/share/episode/([A-Za-z0-9]+)").find(trimmed)?.let { return it.groupValues[1] }
        // Tautan detail memakai query, mis. https://m.mydramawave.com/detail?id=xxxx
        Regex("[?&](?:id|series_id|series_key)=([A-Za-z0-9]+)").find(trimmed)?.let { return it.groupValues[1] }
        if (!trimmed.contains("/l/")) {
            return trimmed.substringBefore("?").substringBefore("#").trimEnd('/')
                .substringAfterLast("/").ifBlank { trimmed }
        }

        return try {
            val response = app.get(
                trimmed,
                headers = mapOf("User-Agent" to "Mozilla/5.0 (Linux; Android 14; 23090RA98G) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
            )
            val finalUrl = response.url
            Regex("/share/episode/([A-Za-z0-9]+)").find(finalUrl)?.groupValues?.get(1)
                ?: Regex("[?&](?:id|series_id|series_key)=([A-Za-z0-9]+)").find(finalUrl)?.groupValues?.get(1)
                ?: Regex("/share/episode/([A-Za-z0-9]+)").find(response.text)?.groupValues?.get(1)
                ?: trimmed.substringAfterLast("/").substringBefore("?")
        } catch (e: Exception) {
            trimmed.substringAfterLast("/").substringBefore("?")
        }
    }

    override suspend fun load(url: String): LoadResponse {
        ensureSession()
        val seriesId = resolveSeriesId(url)

        var info: DramaInfo? = null

        try {
            info = tryParseJson<NativeDetailResponse>(
                apiGet("/drama/info_v2?series_id=$seriesId&scene=detail&first_launch=false")
            )?.data?.info
        } catch (e: Exception) {
        }

        var nativeItem: UniversalItem? = null
        if (info == null || info.episodeList.isNullOrEmpty()) {
            nativeItem = findNativeItemBySeriesKey(seriesId)
        }

        val mainCover = fixUrlNull(
            info?.cover ?: info?.verticalCover ?: nativeItem?.cover ?: nativeItem?.verticalCover
        )
        val mainTitle = info?.name ?: nativeItem?.title ?: nativeItem?.name ?: "Drama"
        val mainPlot = info?.desc

        val episodeList = mutableListOf<Episode>()

        if (info != null && !info.episodeList.isNullOrEmpty()) {
            info.episodeList.sortedBy { it.index ?: Int.MAX_VALUE }.forEach { ep ->
                val episodeName = ep.name?.takeIf { it.isNotBlank() && !it.equals(mainTitle, ignoreCase = true) }
                    ?: "Episode ${ep.index ?: (episodeList.size + 1)}"
                episodeList.add(newEpisode(EpisodePlayData(seriesId, ep).toJson()) {
                    this.name = episodeName
                    this.episode = ep.index
                    this.posterUrl = fixUrlNull(ep.cover) ?: mainCover
                    if (!hasPlayableSource(ep)) {
                        this.description = "Sumber video episode ini belum tersedia"
                    }
                })
            }
        } else if (nativeItem?.episodeInfo != null && hasPlayableSource(nativeItem.episodeInfo)) {
            val ep = nativeItem.episodeInfo
            episodeList.add(newEpisode(EpisodePlayData(seriesId, ep).toJson()) {
                this.name = ep.name ?: mainTitle
                this.episode = ep.index ?: 1
                this.posterUrl = fixUrlNull(ep.cover) ?: mainCover
            })
        }

        // Jangan throw jika episode kosong: biarkan UI tetap menampilkan
        // poster/judul, dan tandai sebagai coming soon.
        if (mainTitle == "Drama" && mainCover == null && episodeList.isEmpty()) {
            throw ErrorLoadingException("Data film tidak ditemukan di server.")
        }

        // Konten SEGERA HADIR resmi punya free_start di masa depan. CloudStream
        // menampilkan penanda "Coming Soon" dan menyembunyikan daftar episode
        // berbayar, tanpa membuka episode yang masih terkunci.
        val notYetAvailable = (info?.freeStart ?: 0L) > System.currentTimeMillis() / 1000L

        return newTvSeriesLoadResponse(mainTitle, url, TvType.AsianDrama, episodeList) {
            this.posterUrl = mainCover
            this.plot = mainPlot
            this.comingSoon = episodeList.isEmpty() || notYetAvailable
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = tryParseJson<EpisodePlayData>(data)
        var ep = payload?.ep ?: tryParseJson<NativeEpisode>(data)
            ?: throw ErrorLoadingException("Data episode tidak valid.")
        var videoUrl = pickVideoUrl(ep)

        // URL episode dapat berubah/kedaluwarsa. Ambil ulang data episode
        // dari server bila data tersimpan tidak lagi punya sumber video.
        val seriesKey = payload?.seriesKey
        if (videoUrl == null && !seriesKey.isNullOrBlank()) {
            val fresh = fetchEpisodeFromApi(seriesKey, ep.id, ep.index)
            if (fresh != null) {
                ep = fresh
                videoUrl = pickVideoUrl(fresh)
            }
        }

        if (videoUrl == null) {
            val label = ep.index?.let { "Episode $it" } ?: "Episode ini"
            throw ErrorLoadingException("$label tidak memiliki sumber video yang bisa diputar saat ini.")
        }

        val isM3u8 = videoUrl.contains(".m3u8", ignoreCase = true)
        callback.invoke(
            newExtractorLink(
                source = name,
                name = name,
                url = videoUrl,
                type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.headers = mapOf(
                    "Origin" to "https://m.mydramawave.com",
                    "Referer" to "https://m.mydramawave.com/"
                )
            }
        )

        ep.subtitleList?.forEach { sub ->
            val subUrl = sub.vtt ?: sub.subtitle
            if (!subUrl.isNullOrBlank()) {
                subtitleCallback.invoke(
                    newSubtitleFile(sub.displayName ?: sub.language ?: "id", fixUrl(subUrl))
                )
            }
        }
        return true
    }
}

// ==========================================
// DATA MODELS API NATIVE
// ==========================================

data class NativeAuthResponse(@JsonProperty("data") val data: AuthData?)
data class AuthData(
    @JsonProperty("auth_key") val authKey: String?,
    @JsonProperty("auth_secret") val authSecret: String?,
    @JsonProperty("token") val token: String?
)

data class UniversalFeedResponse(@JsonProperty("data") val data: UniversalFeedData?)
data class UniversalFeedData(
    @JsonProperty("items") val items: List<UniversalItem>?,
    @JsonProperty("list") val list: List<UniversalItem>?,
    @JsonProperty("components") val components: List<UniversalItem>?,
    @JsonProperty("modules") val modules: List<UniversalItem>?,
    @JsonProperty("page_info") val pageInfo: PageInfo?
)

data class UniversalItem(
    @JsonProperty("id") val id: Any?,
    @JsonProperty("key") val key: String?,
    @JsonProperty("series_id") val seriesId: Any?,
    @JsonProperty("title") val title: String?,
    @JsonProperty("name") val name: String?,
    @JsonProperty("cover") val cover: String?,
    @JsonProperty("vertical_cover") val verticalCover: String?,
    @JsonProperty("type") val type: String?,
    @JsonProperty("module_key") val moduleKey: String?,
    @JsonProperty("episode_info") val episodeInfo: NativeEpisode?,
    @JsonProperty("items") val items: List<UniversalItem>?,
    @JsonProperty("list") val list: List<UniversalItem>?
)

data class PageInfo(
    @JsonProperty("has_more") val hasMore: Boolean?,
    @JsonProperty("next") val next: String?
)

data class NativeDetailResponse(@JsonProperty("data") val data: DramaInfoData?)
data class DramaInfoData(@JsonProperty("info") val info: DramaInfo?)
data class DramaInfo(
    @JsonProperty("name") val name: String?,
    @JsonProperty("cover") val cover: String?,
    @JsonProperty("vertical_cover") val verticalCover: String?,
    @JsonProperty("desc") val desc: String?,
    @JsonProperty("free_start") val freeStart: Long?,
    @JsonProperty("episode_list") val episodeList: List<NativeEpisode>?
)

/** Data yang disimpan pada setiap episode CloudStream: kunci seri + data episode asli. */
data class EpisodePlayData(
    @JsonProperty("series_key") val seriesKey: String?,
    @JsonProperty("ep") val ep: NativeEpisode?
)

data class NativeEpisode(
    @JsonProperty("id") val id: String?,
    @JsonProperty("index") val index: Int?,
    @JsonProperty("name") val name: String?,
    @JsonProperty("cover") val cover: String?,
    @JsonProperty("unlock") val unlock: Boolean?,
    @JsonProperty("video_type") val videoType: String?,
    @JsonProperty("episode_price") val episodePrice: Int?,
    @JsonProperty("external_audio_h264_m3u8") val externalAudioH264: String?,
    @JsonProperty("external_audio_h265_m3u8") val externalAudioH265: String?,
    @JsonProperty("m3u8_url") val m3u8Url: String?,
    @JsonProperty("video_url") val videoUrl: String?,
    @JsonProperty("subtitle_list") val subtitleList: List<NativeSubtitle>?
)

data class NativeSubtitle(
    @JsonProperty("language") val language: String?,
    @JsonProperty("subtitle") val subtitle: String?,
    @JsonProperty("vtt") val vtt: String?,
    @JsonProperty("display_name") val displayName: String?
)
