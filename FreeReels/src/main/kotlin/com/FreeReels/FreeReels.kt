package com.FreeReels

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import android.util.Base64

class FreeReels : MainAPI() {
    override var mainUrl = "https://m.mydramawave.com"
    private val h5ApiUrl = "https://api.mydramawave.com/h5-api"
    
    override var name = "FreeReels"
    override var lang = "id"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.Anime)

    private val secureRandom = SecureRandom()
    private val deviceId = (1..32).map { "0123456789abcdef"[secureRandom.nextInt(16)] }.joinToString("")
    private val sessionId = java.util.UUID.randomUUID().toString()
    
    private val authSalt = "8IAcbWyCsVhYv82S2eofRqK1DF3nNDAv&"
    private val cryptoKey = "2r36789f45q01ae5" 
    
    private var sessionToken: String? = null
    private var sessionSecret: String? = null
    private val sessionLock = Mutex()

    // 🪄 Kategori Segera Hadir dihapus sesuai permintaan
    private data class NativeCategory(val key: String, val name: String, val tabKey: String, val posIndex: Int)
    
    private val nativeCategories = listOf(
        NativeCategory("popular", "Populer", "993", 10000),
        NativeCategory("new", "New", "995", 10000),
        NativeCategory("dubbing", "Dubbing", "1002", 10000),
        NativeCategory("female", "Perempuan", "994", 10000),
        NativeCategory("male", "Laki-Laki", "996", 10000),
        NativeCategory("anime", "Anime", "1005", 10001)
    )

    override val mainPage = mainPageOf(
        "popular" to "Populer",
        "new" to "New",
        "dubbing" to "Dubbing",
        "female" to "Perempuan",
        "male" to "Laki-Laki",
        "anime" to "Anime"
    )

    private fun decryptIfNeeded(raw: String): String {
        val text = raw.trim()
        if (text.startsWith("{") || text.startsWith("[")) return text
        return try {
            val decoded = Base64.decode(text, Base64.DEFAULT)
            val iv = decoded.copyOfRange(0, 16)
            val payload = decoded.copyOfRange(16, decoded.size)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            val secretKey = SecretKeySpec(cryptoKey.toByteArray(Charsets.UTF_8), "AES")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, IvParameterSpec(iv))
            String(cipher.doFinal(payload), Charsets.UTF_8)
        } catch (e: Exception) {
            text
        }
    }

    private fun md5(input: String): String {
        val md = MessageDigest.getInstance("MD5")
        return md.digest(input.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun getNativeHeaders(isVip: Boolean = false, language: String = "id"): MutableMap<String, String> {
        val ts = System.currentTimeMillis()
        val signature = md5(authSalt + (sessionSecret ?: ""))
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
            "app-name" to "com.dramawave.h5",
            "app-version" to "1.2.20",
            "device-id" to deviceId,
            "device-hash" to deviceId,
            "device-os" to "android",
            "device-version" to "34",
            "device" to "h5",
            "Skip-Encrypt" to "1",
            "User-Agent" to "okhttp/4.12.0",
            "Authorization" to "oauth_signature=$signature,oauth_token=${sessionToken ?: "undefined"},ts=$ts"
        )
        
        if (isVip) headers["internal-user-code"] = "666666" 
        return headers
    }

    private suspend fun ensureSession() {
        if (sessionToken != null) return
        sessionLock.withLock {
            if (sessionToken != null) return@withLock 
            val reqBody = mapOf("device_id" to deviceId).toJson().toRequestBody("application/json".toMediaTypeOrNull())
            val res = app.post("$h5ApiUrl/anonymous/login", headers = getNativeHeaders(), requestBody = reqBody).text
            val authData = tryParseJson<NativeAuthResponse>(decryptIfNeeded(res))
            sessionToken = authData?.data?.authKey ?: authData?.data?.token
            sessionSecret = authData?.data?.authSecret ?: ""
        }
    }

    private fun extractMovies(dataObj: UniversalFeedData?, dest: MutableList<UniversalItem>) {
        if (dataObj == null) return
        fun extract(itemsList: List<UniversalItem>?) {
            itemsList?.forEach { item ->
                if (item.type?.contains("banner", ignoreCase = true) == true) return@forEach
                if (!item.title.isNullOrBlank() || !item.name.isNullOrBlank()) dest.add(item)
                extract(item.items)
                extract(item.list)
            }
        }
        extract(dataObj.items)
        extract(dataObj.list)
        extract(dataObj.components)
        extract(dataObj.modules)
    }

    private suspend fun getCategoryPage(category: NativeCategory, page: Int): Pair<List<UniversalItem>, Boolean> {
        val url = "$h5ApiUrl/homepage/v2/tab/index?tab_key=${category.tabKey}&position_index=${category.posIndex}&rec_trigger=0"
        val res = app.get(url, headers = getNativeHeaders(isVip = false)).text 
        val moduleIndex = tryParseJson<UniversalFeedResponse>(res)?.data ?: return emptyList<UniversalItem>() to false

        if (page <= 1) {
            val items = mutableListOf<UniversalItem>()
            moduleIndex.items?.forEach { mod -> mod.items?.let { items.addAll(it) }; mod.list?.let { items.addAll(it) } }
            moduleIndex.list?.forEach { mod -> mod.items?.let { items.addAll(it) }; mod.list?.let { items.addAll(it) } }
            if (items.isEmpty()) {
                moduleIndex.items?.let { items.addAll(it) }
                moduleIndex.list?.let { items.addAll(it) }
            }
            val hasMore = moduleIndex.pageInfo?.hasMore == true || !moduleIndex.pageInfo?.next.isNullOrBlank()
            return items to hasMore
        }

        val recommendModule = moduleIndex.items?.firstOrNull { it.type == "recommend" } ?: moduleIndex.list?.firstOrNull { it.type == "recommend" } ?: moduleIndex.modules?.firstOrNull { it.type == "recommend" }
        val recommendKey = recommendModule?.moduleKey ?: category.tabKey
        
        var currentNext = moduleIndex.pageInfo?.next
        var currentData: UniversalFeedData? = null
        
        for (i in 1 until page) {
            if (currentNext.isNullOrBlank()) break
            val reqBody = mapOf("module_key" to recommendKey, "next" to currentNext).toJson().toRequestBody("application/json".toMediaTypeOrNull())
            val feedRes = app.post("$h5ApiUrl/homepage/v2/tab/feed", headers = getNativeHeaders(isVip = false), requestBody = reqBody).text
            currentData = tryParseJson<UniversalFeedResponse>(feedRes)?.data
            currentNext = currentData?.pageInfo?.next
        }

        val items = mutableListOf<UniversalItem>()
        extractMovies(currentData, items)
        return items to (currentData?.pageInfo?.hasMore == true || !currentNext.isNullOrBlank())
    }

    private suspend fun findNativeItemBySeriesKey(seriesKey: String): UniversalItem? {
        for (cat in nativeCategories) {
            val (items, _) = getCategoryPage(cat, 1)
            val match = items.firstOrNull { it.key == seriesKey || it.id?.toString() == seriesKey }
            if (match != null) return match
        }
        return null
    }

    private fun hasPlayableSource(ep: NativeEpisode): Boolean {
        return !ep.externalAudioH264.isNullOrBlank() || !ep.externalAudioH265.isNullOrBlank() || !ep.m3u8Url.isNullOrBlank() || !ep.videoUrl.isNullOrBlank()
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
        // Urutan prioritas: H264 (paling kompatibel) -> m3u8 -> video_url -> H265.
        // Penting: gunakan cleanMediaUrl, bukan elvis, karena field kosong ("")
        // tidak boleh menghentikan pencarian ke field berikutnya.
        val candidates = listOf(
            ep.externalAudioH264,
            ep.m3u8Url,
            ep.videoUrl,
            ep.externalAudioH265
        )
        return candidates.asSequence().mapNotNull { cleanMediaUrl(it) }.firstOrNull()
    }

    private fun isLockedEpisode(ep: NativeEpisode): Boolean {
        if (hasPlayableSource(ep)) return false
        return ep.videoType.equals("charge", ignoreCase = true) || ep.unlock == false
    }

    private suspend fun fetchEpisodeFromApi(
        seriesKey: String,
        episodeId: String?,
        index: Int?
    ): NativeEpisode? {
        return try {
            ensureSession()
            val resRaw = app.get(
                "$h5ApiUrl/drama/info?series_id=$seriesKey",
                headers = getNativeHeaders(isVip = true)
            ).text
            val episodes = tryParseJson<NativeDetailResponse>(decryptIfNeeded(resRaw))?.data?.info?.episodeList
                ?: return null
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
        val cat = nativeCategories.find { it.key == request.data } ?: throw ErrorLoadingException("Kategori tidak ditemukan")
        val (rawItems, hasMore) = getCategoryPage(cat, page)

        val items = rawItems.mapNotNull { item -> 
            val title = item.title ?: item.name ?: return@mapNotNull null
            val idStr = item.id?.toString() ?: item.key ?: item.seriesId?.toString() ?: return@mapNotNull null
            if (title.equals("Ranking", ignoreCase = true) || title.equals("Peringkat", ignoreCase = true) || title.equals("Top", ignoreCase = true)) return@mapNotNull null
            
            val isDubbed = title.contains("Dubbed", true) || title.contains("Sulih Suara", true) || title.contains("(Dub)", true)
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

        // Pencarian h5 hanya mengembalikan hasil untuk bahasa Inggris.
        // Coba Inggris dulu, lalu fallback ke Indonesia untuk judul lokal.
        for (language in listOf("en", "id")) {
            val reqBody = mapOf(
                "scence" to "series_tag",
                "keyword" to query,
                "next" to nextToken,
                "timestamp" to System.currentTimeMillis().toString()
            ).toJson().toRequestBody("application/json".toMediaTypeOrNull())
            val res = app.post(
                "$h5ApiUrl/search/drama",
                headers = getNativeHeaders(isVip = false, language = language),
                requestBody = reqBody
            ).text

            try {
                val dataObj = tryParseJson<UniversalFeedResponse>(decryptIfNeeded(res))?.data
                if (dataObj != null) {
                    hasMore = dataObj.pageInfo?.hasMore ?: false
                    extractMovies(dataObj, searchItems)
                }
            } catch (e: Exception) {}
            if (searchItems.isNotEmpty()) break
        }
        
        val list = searchItems.mapNotNull { item ->
            val title = item.name ?: item.title ?: return@mapNotNull null
            val idStr = item.id?.toString() ?: item.key ?: item.seriesId?.toString() ?: return@mapNotNull null
            val isDubbed = title.contains("Dubbed", true) || title.contains("Sulih Suara", true) || title.contains("(Dub)", true)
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
            val resRaw = app.get(
                "$h5ApiUrl/drama/info?series_id=$seriesId",
                headers = getNativeHeaders(isVip = true)
            ).text
            info = tryParseJson<NativeDetailResponse>(decryptIfNeeded(resRaw))?.data?.info
        } catch(e: Exception){}

        var nativeItem: UniversalItem? = null
        if (info == null || info.episodeList.isNullOrEmpty()) {
            nativeItem = findNativeItemBySeriesKey(seriesId)
        }

        val mainCover = fixUrlNull(info?.cover ?: info?.verticalCover ?: nativeItem?.cover ?: nativeItem?.verticalCover)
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
                    if (isLockedEpisode(ep)) {
                        this.description = "Terkunci - episode berbayar, perlu dibuka di aplikasi resmi"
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

        // 🪄 SOLUSI ELEGAN: Jangan throw ErrorLoadingException jika episode kosong.
        // Biarkan CloudStream yang meng-handle UI-nya dengan poster dan judul yang utuh.
        if (mainTitle == "Drama" && mainCover == null && episodeList.isEmpty()) {
             throw ErrorLoadingException("Data film benar-benar hilang dari server.")
        }

        return newTvSeriesLoadResponse(mainTitle, url, TvType.AsianDrama, episodeList) {
            this.posterUrl = mainCover
            this.plot = mainPlot
            // Jika kosong/dihapus, otomatis ditandai sebagai Segera Hadir agar tidak error
            this.comingSoon = episodeList.isEmpty() 
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val payload = tryParseJson<EpisodePlayData>(data)
        var ep = payload?.ep ?: tryParseJson<NativeEpisode>(data)
            ?: throw ErrorLoadingException("Data episode tidak valid.")
        var videoUrl = pickVideoUrl(ep)

        // URL episode gratis dapat kedaluwarsa / berubah. Ambil ulang data episode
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
            if (isLockedEpisode(ep)) {
                throw ErrorLoadingException("$label terkunci di server (episode berbayar). Buka di aplikasi/web resmi untuk membuka episode ini.")
            }
            throw ErrorLoadingException("$label tidak memiliki sumber video yang bisa diputar saat ini.")
        }

        val isM3u8 = videoUrl.contains(".m3u8", ignoreCase = true)
        callback.invoke(newExtractorLink(source = name, name = name, url = videoUrl, type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
            this.headers = mapOf("Origin" to "https://m.mydramawave.com", "Referer" to "https://m.mydramawave.com/")
        })

        ep.subtitleList?.forEach { sub ->
            val subUrl = sub.vtt ?: sub.subtitle
            if (!subUrl.isNullOrBlank()) {
                subtitleCallback.invoke(newSubtitleFile(sub.displayName ?: sub.language ?: "id", fixUrl(subUrl)))
            }
        }
        return true
    }
}

// ==========================================
// DATA MODELS PURE NATIVE
// ==========================================
data class NativeAuthResponse(@JsonProperty("data") val data: AuthData?)
data class AuthData(@JsonProperty("auth_key") val authKey: String?, @JsonProperty("auth_secret") val authSecret: String?, @JsonProperty("token") val token: String?)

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

data class PageInfo(@JsonProperty("has_more") val hasMore: Boolean?, @JsonProperty("next") val next: String?)

data class NativeDetailResponse(@JsonProperty("data") val data: DramaInfoData?)
data class DramaInfoData(@JsonProperty("info") val info: DramaInfo?)
data class DramaInfo(
    @JsonProperty("name") val name: String?, 
    @JsonProperty("cover") val cover: String?, 
    @JsonProperty("vertical_cover") val verticalCover: String?,
    @JsonProperty("desc") val desc: String?, 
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
