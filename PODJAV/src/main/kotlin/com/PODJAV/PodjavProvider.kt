package com.PODJAV

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class PodjavProvider : MainAPI() {
    override var name = "PODJAV"
    override var mainUrl = "https://podjav.tv"
    override var lang = "id"
    override val hasMainPage = true
    
    // Memberikan label NSFW agar konten dewasa terpisah di aplikasi
    override val supportedTypes = setOf(TvType.NSFW)

    // Daftar kategori/genre yang akan muncul di halaman utama (Tanpa Baru Upload)
    override val mainPage = mainPageOf(
        "$mainUrl/genre/affair/" to "Perselingkuhan",
        "$mainUrl/genre/abuse/" to "Pelecehan",
        "$mainUrl/genre/cuckold/" to "Istri Tidak Setia",
        "$mainUrl/genre/married-woman/" to "Wanita Menikah",
        "$mainUrl/genre/rape/" to "Kekerasan",
        "$mainUrl/genre/young-wife/" to "Istri Muda",
        "$mainUrl/genre/sweat/" to "Sweat",
        "$mainUrl/genre/kiss/" to "Kiss",
        "$mainUrl/genre/step-mother/" to "Ibu Tiri"
    )

    /**
     * Mengubah elemen kotak film di website menjadi objek hasil pencarian
     */
    private fun Element.toSearchResult(): SearchResponse? {
        // Abaikan elemen jika itu adalah iklan (banner-card)
        if (this.hasClass("banner-card")) return null

        val url = this.attr("href")
        // Pastikan URL valid dan mengarah ke situs podjav
        if (url.isBlank() || !url.startsWith("http")) return null

        // Ambil judul dari class card-title atau data-title
        // data-title dipakai kalau .card-title kosong. attr() mengembalikan ""
        // (bukan null) saat atribut tidak ada, jadi kekosongan diperiksa lewat
        // isNotBlank() setelah dibersihkan, bukan lewat rantai ?: saja.
        val titleText = cleanTitle(
            this.selectFirst(".card-title")?.text() ?: this.attr("data-title")
        ).takeIf { it.isNotBlank() } ?: return null
        
        // Ambil gambar sampul/poster
        val posterUrl = this.selectFirst("img.thumb")?.attr("src")

        // Mendeteksi label Uncensored.
        // Dipastikan langsung dari sumber HTML situs; dua penanda ini selalu ada:
        //   <span class="badge-uncen">UNCEN</span>
        //   data-genre="... uncensored"
        // data-genre dipecah per token supaya cocok persis, bukan sekadar contains.
        val isUncensored = this.selectFirst("span.badge-uncen") != null ||
            this.attr("data-genre").split(" ").any { it.equals("uncensored", ignoreCase = true) }

        // Hanya yang uncensored diberi penanda; yang disensor dibiarkan polos.
        // Satu ikon di depan judul, tidak memakan ruang judul seperti teks panjang.
        val finalTitle = if (isUncensored) "👑 $titleText" else titleText

        return newMovieSearchResponse(finalTitle, url, TvType.NSFW) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse? {
        val items = mutableListOf<HomePageList>()
        
        // Handle URL untuk pagination (halaman 1, 2, dst)
        val url = if (page == 1) {
            request.data
        } else {
            if (request.data == "$mainUrl/") "$mainUrl/page/$page/" else "${request.data}page/$page/"
        }
        
        val document = app.get(url).document

        if (request.name == "Baru Upload" && page == 1) {
            // Mengambil semua section film di beranda (Trending, Terbaru, dll)
            document.select("section").forEach { section ->
                val sectionTitle = section.selectFirst(".section-title")?.text() ?: return@forEach
                
                // Lewati section yang bukan berisi daftar film
                if (sectionTitle.contains("Artis", true) || 
                    sectionTitle.contains("TENTANG", true) || 
                    sectionTitle.contains("FAQ", true)) return@forEach
                
                val list = section.select("a.video-card").mapNotNull { it.toSearchResult() }
                if (list.isNotEmpty()) {
                    // isHorizontalImages = true -> kartu jadi landscape.
                    // Sampul podjav memang berformat lebar (~2:1), selama ini
                    // dipotong paksa ke potret sehingga cuma terlihat sepotong.
                    items.add(HomePageList(sectionTitle, list, isHorizontalImages = true))
                }
            }
        } else {
            // Logika untuk halaman kategori/genre atau halaman 2 ke atas
            val elements = document.select("a.video-card")
            val list = elements.mapNotNull { it.toSearchResult() }
            if (list.isNotEmpty()) {
                items.add(HomePageList(request.name, list, isHorizontalImages = true))
            }
        }

        if (items.isEmpty()) return null
        return newHomePageResponse(items, hasNext = true)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        // Menerjemahkan teks pencarian agar spasi aman di URL
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/?s=$encodedQuery"
        val document = app.get(url).document

        // Mencari semua elemen a.video-card di halaman hasil pencarian
        return document.select("a.video-card").mapNotNull { it.toSearchResult() }
    }

    /**
     * Membersihkan judul dari situs.
     *
     * Semua judul podjav berpola "KODE Sub Indo : deskripsi". Potongan
     * "Sub Indo :" muncul di SETIAP judul sehingga tidak menambah informasi
     * apa pun, tapi memakan ~10 karakter dari jatah 2 baris judul CloudStream.
     * Dibuang supaya deskripsinya kebagian ruang lebih banyak.
     *
     * Pola \s*Sub\s+[A-Za-z]+\s*:\s* juga menangkap "Sub Dutch", "Sub English",
     * dan varian bahasa lain yang dipakai situs. Judul tanpa pola itu
     * dibiarkan apa adanya.
     */
    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("""\s*Sub\s+[A-Za-z]+\s*:\s*""", RegexOption.IGNORE_CASE), ": ")
        .replace(Regex("""\s{2,}"""), " ")
        .trim()

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document

        val titleText = cleanTitle(document.selectFirst("h1.video-info-title")?.text() ?: "")
            .takeIf { it.isNotBlank() } ?: return null
        // POSTER HALAMAN DETAIL
        // Halaman detail memuat DUA gambar untuk film yang sama:
        //   video[data-poster]  -> JUL-657-cover.jpg   sampul penuh, lebar ~2:1
        //   .video-info-top img -> JAV-JUL-657-1.jpg   200x283, tegak
        // Header detail CloudStream berbentuk lebar dan memakai centerCrop, jadi
        // gambar tegak pasti terpotong atas-bawah. Sampul lebar hampir pas mengisi
        // wadah itu, sehingga tampil paling utuh.
        //
        // JANGAN pakai "img[src*='-poster']": karusel "Rekomendasi JAV" di bagian
        // bawah halaman berisi gambar -poster.jpg MILIK FILM LAIN, dan poster film
        // ini sendiri tidak mengandung kata "poster" pada namanya. selectFirst akan
        // mengambil poster film lain.
        //
        // og:image juga tidak dipakai: isinya sama dengan versi tegak 379x538.
        val posterUrl = document.selectFirst("video[data-poster]")
            ?.attr("data-poster")?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst(".video-info-top img")?.attr("src")

        // SINOPSIS
        // Selector lama "#tab-synopsis .text-sm p" sudah tidak cocok dengan tata
        // letak situs sekarang -> muncul "Plot Tidak Ditemukan".
        // Dicoba berjenjang, dari yang paling spesifik ke yang paling tahan banting.
        // Cara terakhir tidak bergantung nama class sama sekali: cari heading yang
        // teksnya "SYNOPSIS", lalu ambil elemen berisi teks panjang sesudahnya.
        val plot = document.selectFirst("#tab-synopsis .text-sm p")?.text()
            ?: document.selectFirst("#tab-synopsis p")?.text()
            ?: document.selectFirst("[class*=synopsis] p")?.text()
            ?: document.selectFirst("[id*=synopsis] p")?.text()
            ?: document.select("h1,h2,h3,h4,h5,h6,div,span,strong")
                .firstOrNull { it.ownText().trim().equals("SYNOPSIS", ignoreCase = true) }
                ?.let { heading ->
                    generateSequence(heading.nextElementSibling()) { it.nextElementSibling() }
                        .take(6)
                        .map { it.text().trim() }
                        .firstOrNull { it.length > 40 }
                        ?: heading.parent()?.select("p")
                            ?.map { it.text().trim() }
                            ?.firstOrNull { it.length > 40 }
                }
            // meta[name=description] SENGAJA tidak dipakai sebagai cadangan:
            // isinya cuma "Nonton JAV <judul>", yaitu judul yang diulang.
            // Lebih jujur menyatakan sinopsisnya memang belum ada.
            ?: "Sinopsis belum tersedia."
        
        val tags = mutableListOf<String>()
        var year: Int? = null
        val actors = mutableListOf<ActorData>()

        // Mengambil metadata dari tabel informasi film
        document.select(".info-row-item").forEach { row ->
            val label = row.selectFirst(".info-label")?.text()?.trim() ?: ""
            val values = row.select(".info-value a").map { it.text().trim() }
            
            when {
                label.contains("Genre", true) -> tags.addAll(values)
                label.contains("Cast", true) -> values.forEach { actors.add(ActorData(Actor(it))) }
                label.contains("Tahun", true) -> year = values.firstOrNull()?.toIntOrNull()
            }
        }

        // Mengambil daftar video rekomendasi
        val recommendations = document.select(".carousel-track a.reko-card").mapNotNull {
            val recUrl = it.attr("href").trim().takeIf { href -> href.isNotBlank() }
                ?: return@mapNotNull null
            val imgElem = it.selectFirst("img") ?: return@mapNotNull null
            val recPoster = imgElem.attr("src")
            val recTitle = it.selectFirst(".reko-card-title")?.text() ?: return@mapNotNull null
            
            newMovieSearchResponse(recTitle, recUrl, TvType.NSFW) {
                this.posterUrl = recPoster
            }
        }

        return newMovieLoadResponse(titleText, url, TvType.NSFW, url) {
            this.posterUrl = posterUrl
            this.plot = plot
            this.tags = tags
            this.year = year
            this.actors = actors
            this.recommendations = recommendations
        }
    }

    private fun parseSubtitleSources(raw: String): List<SubtitleSource> {
        if (raw.isBlank() || raw == "[]") return emptyList()
        return try {
            AppUtils.tryParseJson<List<SubtitleSource>>(raw) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private suspend fun emitDirectSubtitles(
        subtitles: List<SubtitleSource>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        subtitles.forEach { sub ->
            val rawSrc = sub.src?.trim().orEmpty()
            if (rawSrc.isNotBlank()) {
                var subUrl = fixUrl(rawSrc)
                if (!subUrl.endsWith("vtt", ignoreCase = true)) subUrl += "#.vtt"
                subtitleCallback.invoke(
                    newSubtitleFile(
                        sub.label?.takeIf { it.isNotBlank() } ?: "Indonesia",
                        subUrl
                    )
                )
            }
        }
    }

    private fun extractDurationSeconds(document: Document): Int {
        val durationRegex = Regex("\"duration\"\\s*:\\s*\"([^\"]+)\"")
        document.select("script[type=application/ld+json]").forEach { script ->
            durationRegex.findAll(script.data()).forEach { match ->
                val seconds = parseIsoDuration(match.groupValues.getOrNull(1).orEmpty())
                if (seconds > 0) return seconds
            }
        }
        document.select(".info-row-item").forEach { row ->
            val label = row.selectFirst(".info-label")?.text()?.trim().orEmpty()
            val isRuntime = label.contains("runtime", true) ||
                label.contains("durasi", true) ||
                label.contains("duration", true)
            if (isRuntime) {
                val value = row.selectFirst(".info-value")?.text()?.trim().orEmpty()
                val minutes = Regex("""(\d+)\s*(?:menit|min|minutes?)""", RegexOption.IGNORE_CASE)
                    .find(value)?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (minutes != null && minutes > 0) return minutes * 60
                val hhmm = Regex("""(\d+):(\d+)""").find(value)
                if (hhmm != null) {
                    val first = hhmm.groupValues[1].toIntOrNull() ?: 0
                    val second = hhmm.groupValues[2].toIntOrNull() ?: 0
                    if (value.contains(":")) return (first * 60 + second) * 60
                }
                val plain = Regex("""(\d+)""").find(value)?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (plain != null && plain > 0) return plain * 60
            }
        }
        return 0
    }

    private fun parseIsoDuration(value: String): Int {
        val match = Regex(
            """^P(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)(?:\.\d+)?S)?)?$""",
            RegexOption.IGNORE_CASE
        ).matchEntire(value.trim()) ?: return 0
        val days = match.groupValues[1].toIntOrNull() ?: 0
        val hours = match.groupValues[2].toIntOrNull() ?: 0
        val minutes = match.groupValues[3].toIntOrNull() ?: 0
        val seconds = match.groupValues[4].toIntOrNull() ?: 0
        return days * 86400 + hours * 3600 + minutes * 60 + seconds
    }

    private suspend fun fetchSubtitleInfo(pid: String, bid: String, referer: String): SubtitleInfo? {
        return try {
            val response = app.post(
                "$mainUrl/subtitle-ajax.php",
                data = mapOf("pid" to pid, "bid" to bid),
                referer = referer,
                headers = mapOf(
                    "Origin" to mainUrl,
                    "Accept" to "application/json"
                ),
                timeout = 20
            )
            if (response.code != 200) return null
            val parsed = AppUtils.tryParseJson<SubtitleAjaxResponse>(response.text) ?: return null
            if (parsed.success != true) return null
            val dataNode = parsed.data ?: return null
            if (!dataNode.isObject) return null
            val urlNode = dataNode.get("url") ?: return null
            if (!urlNode.isTextual) return null
            val rawUrl = urlNode.asText().trim()
            if (rawUrl.isBlank()) return null
            val url = if (rawUrl.startsWith("//")) "https:$rawUrl" else fixUrl(rawUrl)
            val token = Regex("""[?&]token=([0-9a-fA-F]+)""").find(url)?.groupValues?.getOrNull(1).orEmpty()
            val segSeconds = dataNode.get("seg")?.asText()?.trim()?.toIntOrNull()?.takeIf { it > 0 }
                ?: Regex("""[?&]sg=(\d+)""").find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
            SubtitleInfo(url, token, segSeconds)
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun downloadSubtitle(
        job: SubtitleJob,
        initialInfo: SubtitleInfo,
        pid: String,
        bid: String,
        durationSeconds: Int,
        referer: String
    ) {
        val segmentCues = ConcurrentHashMap<Int, List<SubtitleCue>>()
        val abortFlag = AtomicBoolean(false)
        val infoRef = AtomicReference(initialInfo)
        val refreshMutex = Mutex()
        val rateMutex = Mutex()
        var nextSlot = 0L
        var pausedUntil = 0L
        var spacingMs = 250L
        var rateLimitStrikes = 0

        suspend fun throttle(): Boolean {
            rateMutex.withLock {
                while (true) {
                    if (job.cancelled || abortFlag.get()) return false
                    val now = System.currentTimeMillis()
                    val target = maxOf(nextSlot, pausedUntil)
                    if (target <= now) {
                        nextSlot = now + spacingMs
                        return true
                    }
                    delay(minOf(target - now, 1000L))
                }
            }
        }

        suspend fun noteRateLimited(retryAfterSeconds: Long) {
            rateMutex.withLock {
                val now = System.currentTimeMillis()
                if (now >= pausedUntil) {
                    rateLimitStrikes = minOf(rateLimitStrikes + 1, 4)
                }
                val baseSeconds = maxOf(5L, retryAfterSeconds)
                val backoffSeconds = baseSeconds * (1L shl (rateLimitStrikes - 1).coerceAtLeast(0))
                pausedUntil = maxOf(pausedUntil, now + backoffSeconds * 1000L)
                spacingMs = minOf(maxOf(spacingMs * 2, 250L), 1500L)
            }
        }

        suspend fun refreshInfo(used: SubtitleInfo): SubtitleInfo? {
            return refreshMutex.withLock {
                val current = infoRef.get()
                if (current.url != used.url) return@withLock current
                var fresh: SubtitleInfo? = null
                for (attempt in 0 until 2) {
                    if (abortFlag.get() || job.cancelled) break
                    fresh = fetchSubtitleInfo(pid, bid, referer)
                    if (fresh != null) break
                    delay(1500L * (attempt + 1))
                }
                if (fresh != null) {
                    infoRef.set(fresh)
                    fresh
                } else {
                    abortFlag.set(true)
                    null
                }
            }
        }

        suspend fun fetchSegment(index: Int, segmented: Boolean): List<SubtitleCue>? {
            var attempt = 0
            while (!job.cancelled && !abortFlag.get()) {
                val info = infoRef.get()
                val separator = if (info.url.contains("?")) "&" else "?"
                val url = if (segmented) {
                    "${info.url}${separator}m=x&s=$index"
                } else {
                    "${info.url}${separator}m=x"
                }
                if (!throttle()) return null
                if (job.cancelled || abortFlag.get()) return null
                val response = try {
                    app.get(
                        url,
                        referer = referer,
                        headers = mapOf("Accept" to "*/*"),
                        timeout = 25
                    )
                } catch (e: Exception) {
                    null
                }
                if (response == null) {
                    attempt++
                    if (attempt >= 5) return null
                    delay(minOf(5000L, 1000L * attempt))
                    continue
                }
                when {
                    response.code == 200 -> {
                        val decoded = try {
                            decodeSubtitlePayload(response.text.trim(), info.token)
                        } catch (e: Exception) {
                            null
                        }
                        if (decoded == null || !looksLikeSubtitle(decoded)) {
                            if (attempt < 2) {
                                refreshInfo(info)
                                attempt++
                                continue
                            }
                            return null
                        }
                        return parseSubtitleCues(decoded)
                    }
                    response.code == 403 -> {
                        if (attempt < 4) {
                            refreshInfo(info)
                            attempt++
                            continue
                        }
                        return null
                    }
                    response.code == 429 -> {
                        val retryAfter = response.headers["Retry-After"]?.trim()?.toLongOrNull() ?: 5L
                        noteRateLimited(retryAfter)
                        attempt++
                        if (attempt > 50) return null
                    }
                    response.code in 500..599 || response.code == 408 -> {
                        attempt++
                        if (attempt >= 5) return null
                        delay(minOf(8000L, 1000L * attempt))
                    }
                    else -> {
                        attempt++
                        if (attempt >= 3) return null
                        delay(1500L * attempt)
                    }
                }
            }
            return null
        }

        try {
            val segSeconds = initialInfo.segSeconds ?: 0
            val segmented = segSeconds > 0
            if (segmented && durationSeconds <= 0) {
                var index = 0
                var emptyStreak = 0
                var sawCue = false
                while (index < 600 && !job.cancelled && !abortFlag.get()) {
                    val cues = fetchSegment(index, true)
                    if (cues != null) {
                        if (cues.isNotEmpty()) {
                            segmentCues[index] = cues
                            sawCue = true
                            emptyStreak = 0
                        } else if (sawCue) {
                            emptyStreak++
                            if (emptyStreak >= 2) break
                        }
                    }
                    index++
                }
            } else {
                val count = if (segmented) {
                    ((durationSeconds + segSeconds - 1) / segSeconds).coerceAtLeast(1)
                } else {
                    1
                }
                val cursor = AtomicInteger(0)
                val workers = minOf(3, count)
                coroutineScope {
                    (0 until workers).map {
                        async(Dispatchers.IO) {
                            while (!job.cancelled && !abortFlag.get()) {
                                val index = cursor.getAndIncrement()
                                if (index >= count) break
                                val cues = fetchSegment(index, segmented)
                                if (cues != null) segmentCues[index] = cues
                            }
                        }
                    }.awaitAll()
                }
            }
        } catch (e: Exception) {
            // Serve whatever was decoded before the error.
        } finally {
            val merged = buildVtt(segmentCues.values.flatten())
            job.finish(merged)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data).document

        // Cari elemen video utama
        val videoElement = document.selectFirst("#podjavPlayer")
        var embedUrl: String? = null
        var foundDirectLink = false

        // 1. Ambil data dari JSON data-sources
        if (videoElement != null) {
            val dataSourcesRaw = videoElement.attr("data-sources")
            if (dataSourcesRaw.isNotBlank() && dataSourcesRaw != "[]") {
                val sources = AppUtils.parseJson<List<VideoSource>>(dataSourcesRaw)
                
                sources.forEach { source ->
                    val url = source.url
                    if (url.isNotBlank()) {
                        // CEK TIPE LINK: Apakah ini Direct Link atau Embed?
                        val isDirectMp4 = source.type == "mp4" || url.contains(".mp4", ignoreCase = true)
                        val isDirectM3u8 = source.type == "m3u8" || url.contains(".m3u8", ignoreCase = true)

                        if (isDirectMp4 || isDirectM3u8) {
                            // JIKA DIRECT LINK (.mp4 / .m3u8): Langsung kirim ke player!
                            callback.invoke(
                                newExtractorLink(
                                    source = this.name,
                                    // source.label sering berisi string KOSONG,
                                    // bukan null, sehingga "?:" tidak pernah aktif
                                    // dan nama server tampil blank di daftar pemutar.
                                    // isNotBlank() menangani keduanya sekaligus.
                                    name = source.label?.takeIf { it.isNotBlank() }
                                        ?: if (isDirectMp4) "Podjav (MP4)" else "Podjav (M3U8)",
                                    url = url,
                                    type = if (isDirectMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                                ) {
                                    this.referer = mainUrl
                                    this.quality = Qualities.P720.value
                                }
                            )
                            foundDirectLink = true
                        } else if (source.type == "embed" && embedUrl == null) {
                            // JIKA EMBED LINK: Simpan dulu untuk kita bongkar nanti
                            embedUrl = url
                        }
                    }
                }
            }
            
            // Ekstrak Subtitle
            val subtitleSources = parseSubtitleSources(videoElement.attr("data-subtitles"))
            val pid = videoElement.attr("data-post-id").trim()
            val bid = videoElement.attr("data-blog-id").trim().ifBlank { "1" }

            if (pid.isNotBlank()) {
                val subtitleInfo = fetchSubtitleInfo(pid, bid, data)
                if (subtitleInfo != null) {
                    val firstMeta = subtitleSources.firstOrNull()
                    val subLabel = firstMeta?.label?.takeIf { it.isNotBlank() } ?: "Indonesia"
                    val durationSeconds = extractDurationSeconds(document)
                    val job = SubtitleJob()
                    val localUrl = PodjavSubtitleServer.publish(pid, job)
                    if (localUrl != null) {
                        thread(isDaemon = true, name = "PodjavSubtitleDownload-$pid") {
                            runBlocking(Dispatchers.IO) {
                                downloadSubtitle(
                                    job = job,
                                    initialInfo = subtitleInfo,
                                    pid = pid,
                                    bid = bid,
                                    durationSeconds = durationSeconds,
                                    referer = data
                                )
                            }
                        }
                        subtitleCallback.invoke(newSubtitleFile(subLabel, localUrl))
                    }
                } else {
                    emitDirectSubtitles(subtitleSources, subtitleCallback)
                }
            } else {
                emitDirectSubtitles(subtitleSources, subtitleCallback)
            }

        }


        // Jika kita sudah menemukan direct link (seperti MP4), HENTIKAN proses.
        // Kita tidak perlu susah-susah mencari dan membongkar iframe lagi.
        if (foundDirectLink) return true


        // ==========================================
        // PROSES UNTUK LINK EMBED / PIHAK KETIGA
        // ==========================================
        
        // 2. Fallback: Jika tidak ada direct link dan embedUrl kosong, cari tag iframe manual
        if (embedUrl == null) {
            embedUrl = document.selectFirst("iframe#podjavEmbed")?.attr("src")
                ?: document.selectFirst(".player-wrapper iframe")?.attr("src")
                ?: document.selectFirst("iframe")?.attr("src")
        }

        // 3. Proses bongkar link Embed
        if (embedUrl != null) {
            if (embedUrl.startsWith("//")) embedUrl = "https:$embedUrl"
            
            try {
                // Kunjungi halaman embed (misal: movearnpre.com / vidhide)
                val iframeResponse = app.get(embedUrl, referer = mainUrl).text
                
                // Gunakan fungsi Unpack untuk membongkar script
                val unpacked = getAndUnpack(iframeResponse)

                // Cari link m3u8 atau mp4 dari script yang sudah dibongkar
                val linkRegex = Regex("""file:\s*["']((?:https?://|/)[^"']*\.(?:m3u8|mp4)[^"']*)["']""")
                val alternateLinkRegex = Regex("""["']((?:https?://|/)[^"']*\.(?:m3u8|mp4)[^"']*)["']""")
                
                var videoLink = linkRegex.find(unpacked)?.groupValues?.get(1)
                    ?: alternateLinkRegex.find(unpacked)?.groupValues?.get(1)
                    ?: linkRegex.find(iframeResponse)?.groupValues?.get(1)
                    ?: alternateLinkRegex.find(iframeResponse)?.groupValues?.get(1)

                if (videoLink != null) {
                    if (videoLink.startsWith("/")) {
                        val uri = URI(embedUrl)
                        videoLink = "${uri.scheme}://${uri.host}$videoLink"
                    }

                    val isMp4 = videoLink.contains(".mp4", ignoreCase = true)

                    callback.invoke(
                        newExtractorLink(
                            source = this.name,
                            name = "Server Eksternal " + if (isMp4) "(MP4)" else "(M3U8)",
                            url = videoLink,
                            type = if (isMp4) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                        ) {
                            this.referer = embedUrl 
                            this.quality = Qualities.P720.value
                        }
                    )
                } else {
                    // Jika regex gagal, serahkan ke Extractor bawaan Cloudstream
                    loadExtractor(embedUrl, mainUrl, subtitleCallback, callback)
                }
            } catch (e: Exception) {
                loadExtractor(embedUrl, mainUrl, subtitleCallback, callback)
            }
        }

        return true
    }
}

/**
 * Model data untuk membaca data-sources dan data-subtitles dari player baru
 */
data class VideoSource(
    @JsonProperty("url") val url: String,
    @JsonProperty("type") val type: String?,
    @JsonProperty("label") val label: String?
)

data class SubtitleSource(
    @JsonProperty("src") val src: String? = null,
    @JsonProperty("srclang") val srclang: String? = null,
    @JsonProperty("label") val label: String? = null
)

/**
 * Balasan /subtitle-ajax.php
 * Contoh: {"success":true,"data":{"url":"\/subtitle.php?pid=18986&bid=1&sg=60&token=...","seg":60}}
 * data juga bisa berupa string "blocked" atau object berisi "ts" (Turnstile).
 */
data class SubtitleAjaxResponse(
    @JsonProperty("success") val success: Boolean? = null,
    @JsonProperty("data") val data: JsonNode? = null
)

private data class SubtitleInfo(
    val url: String,
    val token: String,
    val segSeconds: Int?
)

private data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val timing: String,
    val text: String
)

private class SubtitleJob {
    private val done = CountDownLatch(1)

    @Volatile
    var finalContent: String? = null

    @Volatile
    var cancelled: Boolean = false

    @Volatile
    var sequence: Long = 0

    fun finish(content: String) {
        if (finalContent == null) finalContent = content
        done.countDown()
    }

    fun awaitDone(timeoutMs: Long): Boolean = done.await(timeoutMs, TimeUnit.MILLISECONDS)
}

private fun decodeSubtitlePayload(payload: String, token: String): String? {
    if (!payload.startsWith("PJ1:")) return payload
    val parts = payload.split(":", limit = 3)
    if (parts.size != 3) return null
    val seed = token + parts[1]
    var x = 2166136261L
    for (ch in seed) {
        x = x xor ch.code.toLong()
        x = (x * 16777619L) and 0xFFFFFFFFL
    }
    if (x == 0L) x = 1L
    val raw = try {
        Base64.decode(parts[2], Base64.DEFAULT)
    } catch (e: Exception) {
        return null
    }
    val out = ByteArray(raw.size)
    for (i in raw.indices) {
        x = x xor ((x shl 13) and 0xFFFFFFFFL)
        x = x xor (x ushr 17)
        x = x xor ((x shl 5) and 0xFFFFFFFFL)
        x = x and 0xFFFFFFFFL
        out[i] = (raw[i].toInt() xor (x.toInt() and 0xFF)).toByte()
    }
    return String(out, Charsets.UTF_8)
}

private fun looksLikeSubtitle(content: String): Boolean {
    val trimmed = content.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
    if (trimmed.startsWith("WEBVTT", ignoreCase = true)) return true
    return Regex("""\d{1,2}:\d{2}(?::\d{2})?[.,]\d{1,3}\s*-->\s*\d{1,2}:\d{2}(?::\d{2})?[.,]\d{1,3}""")
        .containsMatchIn(trimmed)
}

private fun parseVttTimestampMs(raw: String): Long {
    val match = Regex("""^(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{1,3})$""").matchEntire(raw.trim()) ?: return 0L
    val hours = match.groupValues[1].toLongOrNull() ?: 0L
    val minutes = match.groupValues[2].toLongOrNull() ?: 0L
    val seconds = match.groupValues[3].toLongOrNull() ?: 0L
    val millis = match.groupValues[4].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
    return ((hours * 60 + minutes) * 60 + seconds) * 1000 + millis
}

private fun parseSubtitleCues(content: String): List<SubtitleCue> {
    val normalized = content
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .removePrefix("\uFEFF")
    val blocks = mutableListOf<List<String>>()
    var current = mutableListOf<String>()
    for (line in normalized.split('\n')) {
        if (line.isBlank()) {
            if (current.isNotEmpty()) {
                blocks.add(current)
                current = mutableListOf()
            }
        } else {
            current.add(line)
        }
    }
    if (current.isNotEmpty()) blocks.add(current)

    val cues = mutableListOf<SubtitleCue>()
    for (block in blocks) {
        val timingIndex = block.indexOfFirst { it.contains("-->") }
        if (timingIndex < 0) continue
        val timingLine = block[timingIndex].trim().replace(',', '.')
        val text = block.drop(timingIndex + 1)
            .joinToString("\n") { it.trimEnd() }
            .trim()
        val startToken = timingLine.substringBefore("-->").trim()
        val endToken = timingLine.substringAfter("-->").trim()
            .split(Regex("""\s+""")).firstOrNull().orEmpty()
        val startMs = parseVttTimestampMs(startToken)
        val endMs = parseVttTimestampMs(endToken)
        if (startToken.isNotEmpty() && endToken.isNotEmpty()) {
            cues.add(SubtitleCue(startMs, endMs, timingLine, text))
        }
    }
    return cues
}

private fun buildVtt(cues: List<SubtitleCue>): String {
    val seen = HashSet<String>()
    val unique = cues
        .sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs }.thenBy { it.timing })
        .filter { seen.add(it.timing + "\n" + it.text) }
    val builder = StringBuilder("WEBVTT\n\n")
    for (cue in unique) {
        builder.append(cue.timing).append('\n')
        if (cue.text.isNotEmpty()) builder.append(cue.text).append('\n')
        builder.append('\n')
    }
    return builder.toString()
}

private object PodjavSubtitleServer {
    private val entries = ConcurrentHashMap<String, SubtitleJob>()
    private val sequence = AtomicLong(0)
    private var port = 0
    private var serverSocket: ServerSocket? = null

    @Synchronized
    private fun ensureStarted(): Int {
        if (port > 0) return port
        val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        port = socket.localPort
        thread(isDaemon = true, name = "PodjavSubtitleServer") {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (e: Exception) {
                    break
                }
                thread(isDaemon = true, name = "PodjavSubtitleHttp") {
                    handle(client)
                }
            }
        }
        return port
    }

    fun publish(id: String, job: SubtitleJob): String? {
        val localPort = try {
            ensureStarted()
        } catch (e: Exception) {
            return null
        }
        job.sequence = sequence.incrementAndGet()
        val old = entries.put(id, job)
        old?.cancelled = true
        if (entries.size > 8) {
            entries.entries
                .filter { it.key != id }
                .minByOrNull { it.value.sequence }
                ?.let { oldest ->
                    if (entries.remove(oldest.key, oldest.value)) {
                        oldest.value.cancelled = true
                    }
                }
        }
        return "http://127.0.0.1:$localPort/$id.vtt"
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 5000
            val input = socket.getInputStream().bufferedReader(Charsets.UTF_8)
            val requestLine = input.readLine() ?: return
            while (true) {
                val line = input.readLine() ?: break
                if (line.isEmpty()) break
            }
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.US)
            val path = parts[1].substringBefore('?')
            val id = if (path.startsWith("/") && path.endsWith(".vtt", ignoreCase = true)) {
                path.substring(1, path.length - 4)
            } else {
                null
            }
            val job = if (id != null) entries[id] else null
            val out = socket.getOutputStream()
            if (job == null) {
                val body = "Not found".toByteArray(Charsets.UTF_8)
                out.write(
                    ("HTTP/1.1 404 Not Found\r\n" +
                        "Content-Type: text/plain; charset=utf-8\r\n" +
                        "Content-Length: ${body.size}\r\n" +
                        "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
                )
                if (method != "HEAD") out.write(body)
                out.flush()
                return
            }
            out.write(
                ("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/vtt; charset=utf-8\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
            )
            if (method == "HEAD") {
                out.flush()
                return
            }
            val headerText = "WEBVTT\n\n"
            out.write(headerText.toByteArray(Charsets.UTF_8))
            out.flush()
            val headerChars = headerText.length
            var bodyWritten = false
            while (!bodyWritten) {
                val snapshot = job.finalContent
                if (snapshot != null) {
                    if (snapshot.length > headerChars) {
                        out.write(snapshot.substring(headerChars).toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                    break
                }
                if (job.cancelled) break
                if (!job.awaitDone(1500L)) {
                    val ready = job.finalContent
                    if (ready != null) {
                        if (ready.length > headerChars) {
                            out.write(ready.substring(headerChars).toByteArray(Charsets.UTF_8))
                            out.flush()
                        }
                        bodyWritten = true
                    } else if (job.cancelled) {
                        break
                    } else {
                        // Kirim byte keepalive agar read timeout OkHttp (10 detik)
                        // tidak memutus unduhan subtitle yang masih berjalan.
                        out.write('\n'.code)
                        out.flush()
                    }
                }
            }
        } catch (e: Exception) {
            // Client disconnected or subtitle finished; ignore socket errors.
        } finally {
            try {
                socket.close()
            } catch (e: Exception) {
            }
        }
    }
}
