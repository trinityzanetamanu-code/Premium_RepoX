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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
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

    private suspend fun downloadSubtitle(task: SubtitleTask) {
        val initialInfo = task.info ?: return
        val abortFlag = AtomicBoolean(false)
        val infoRef = AtomicReference(initialInfo)
        val refreshMutex = Mutex()
        val rateLimiter = PodjavSubtitleCache.rateLimiter(task.pid)

        suspend fun refreshInfo(used: SubtitleInfo): SubtitleInfo? {
            return refreshMutex.withLock {
                val current = infoRef.get()
                if (current.url != used.url) return@withLock current
                var fresh: SubtitleInfo? = null
                for (attempt in 0 until 2) {
                    if (abortFlag.get()) break
                    fresh = fetchSubtitleInfo(task.pid, task.bid, task.referer)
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

        suspend fun fetchSegment(index: Int, segmented: Boolean): Boolean {
            var attempt = 0
            while (!abortFlag.get()) {
                val info = infoRef.get()
                val separator = if (info.url.contains("?")) "&" else "?"
                val url = if (segmented) {
                    "${info.url}${separator}m=x&s=$index"
                } else {
                    "${info.url}${separator}m=x"
                }
                if (!rateLimiter.acquire { abortFlag.get() }) return false
                if (abortFlag.get()) return false
                val response = try {
                    app.get(
                        url,
                        referer = task.referer,
                        headers = mapOf("Accept" to "*/*"),
                        timeout = 25
                    )
                } catch (e: Exception) {
                    null
                }
                if (response == null) {
                    attempt++
                    if (attempt >= 5) return false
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
                            return false
                        }
                        task.storeSegment(index, decoded)
                        return true
                    }
                    response.code == 403 -> {
                        if (attempt < 4) {
                            refreshInfo(info)
                            attempt++
                            continue
                        }
                        return false
                    }
                    response.code == 429 -> {
                        rateLimiter.noteRateLimited()
                        attempt++
                        if (attempt > 6) return false
                    }
                    response.code in 500..599 || response.code == 408 -> {
                        attempt++
                        if (attempt >= 5) return false
                        delay(minOf(8000L, 1000L * attempt))
                    }
                    else -> {
                        attempt++
                        if (attempt >= 3) return false
                        delay(1500L * attempt)
                    }
                }
            }
            return false
        }

        suspend fun runBatch(batch: List<Int>, segmented: Boolean, signalEarly: Boolean) {
            if (batch.isEmpty()) return
            val cursor = AtomicInteger(0)
            val batchStart = System.currentTimeMillis()
            coroutineScope {
                val workers = (0 until minOf(SUBTITLE_DOWNLOAD_WORKERS, batch.size)).map {
                    async(Dispatchers.IO) {
                        while (!abortFlag.get()) {
                            val position = cursor.getAndIncrement()
                            if (position >= batch.size) break
                            val index = batch[position]
                            if (task.hasSegment(index)) continue
                            try {
                                fetchSegment(index, segmented)
                            } catch (e: Exception) {
                                // Keep other segments in this batch running.
                            }
                        }
                    }
                }
                if (signalEarly && !task.initialReady) {
                    val watcher = launch {
                        while (!workers.all { it.isCompleted }) {
                            delay(200L)
                            if (!task.hasAnyCue()) continue
                            val elapsed = System.currentTimeMillis() - batchStart
                            val hasPrefix = task.hasContiguousPrefix(MIN_INITIAL_SEGMENTS)
                            if ((elapsed >= INITIAL_READY_GRACE_MS && hasPrefix) ||
                                elapsed >= INITIAL_READY_MAX_WAIT_MS
                            ) {
                                task.markInitialReady()
                                break
                            }
                        }
                    }
                    try {
                        workers.awaitAll()
                    } finally {
                        watcher.cancel()
                    }
                } else {
                    workers.awaitAll()
                }
            }
            if (signalEarly && !task.initialReady && task.hasAnyCue()) task.markInitialReady()
        }

        try {
            val segSeconds = initialInfo.segSeconds ?: 0
            val segmented = segSeconds > 0
            if (!segmented) {
                if (!task.hasSegment(0)) {
                    runBatch(listOf(0), false, true)
                } else {
                    task.markInitialReady()
                }
                if (task.hasSegment(0)) task.markComplete()
            } else if (task.durationSeconds > 0) {
                val expected = ((task.durationSeconds + segSeconds - 1L) / segSeconds)
                    .toInt()
                    .coerceIn(1, SUBTITLE_MAX_SEGMENTS)
                var cursor = 0
                while (!task.completedAll && !abortFlag.get() && cursor < expected) {
                    val batch = mutableListOf<Int>()
                    while (cursor < expected && batch.size < SUBTITLE_RATE_MAX_REQUESTS) {
                        if (!task.hasSegment(cursor)) batch.add(cursor)
                        cursor++
                    }
                    if (batch.isEmpty()) continue
                    val before = task.fetchedCount()
                    runBatch(batch, true, true)
                    if (task.fetchedCount() == before) break
                    if (task.hasAllKnownSegments(expected)) task.markComplete()
                }
            } else {
                while (!task.completedAll && !abortFlag.get()) {
                    val start = task.firstMissingSequentialIndex(SUBTITLE_MAX_SEGMENTS)
                    if (start == null) {
                        task.markComplete()
                        break
                    }
                    val batch = mutableListOf<Int>()
                    var index = start
                    while (index < SUBTITLE_MAX_SEGMENTS && batch.size < SUBTITLE_RATE_MAX_REQUESTS) {
                        if (!task.hasSegment(index)) batch.add(index)
                        index++
                    }
                    if (batch.isEmpty()) {
                        task.markComplete()
                        break
                    }
                    val before = task.fetchedCount()
                    runBatch(batch, true, true)
                    if (task.fetchedCount() == before) break
                    if (task.detectUnknownEnd() != null) {
                        task.markComplete(persist = false)
                        break
                    }
                }
            }
        } catch (e: Exception) {
            // Serve whatever was decoded before the error.
        } finally {
            task.markInitialReady()
            task.finishRun()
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
                val subtitleId = PodjavSubtitleCache.sanitizeId(if (bid == "1") pid else "${pid}_$bid")
                val hasCompleteCache = PodjavSubtitleCache.isComplete(subtitleId)
                val runningTask = if (hasCompleteCache) null else PodjavSubtitleServer.find(subtitleId)?.takeIf { it.running }
                val hasCachedSubtitle = hasCompleteCache || PodjavSubtitleCache.hasContent(subtitleId)
                val subtitleInfo = when {
                    hasCompleteCache -> null
                    runningTask != null -> runningTask.info
                    else -> fetchSubtitleInfo(pid, bid, data)
                }
                if (subtitleInfo != null || hasCachedSubtitle || runningTask != null) {
                    val firstMeta = subtitleSources.firstOrNull()
                    val subLabel = firstMeta?.label?.takeIf { it.isNotBlank() } ?: "Indonesia"
                    val durationSeconds = extractDurationSeconds(document)
                    val task = runningTask ?: PodjavSubtitleServer.obtain(subtitleId) { key ->
                        SubtitleTask(
                            id = key,
                            pid = pid,
                            bid = bid,
                            initialInfo = subtitleInfo,
                            initialDurationSeconds = durationSeconds,
                            initialReferer = data
                        )
                    }
                    val localUrl = PodjavSubtitleServer.publish(subtitleId, task)
                    if (localUrl != null) {
                        if (subtitleInfo != null) {
                            if (task.prepareAndBeginRun(subtitleInfo, durationSeconds, data)) {
                                try {
                                    thread(isDaemon = true, name = "PodjavSubtitleDownload-$subtitleId") {
                                        try {
                                            runBlocking(Dispatchers.IO) {
                                                downloadSubtitle(task)
                                            }
                                        } catch (e: Throwable) {
                                            task.finishRun()
                                        }
                                    }
                                } catch (e: Throwable) {
                                    task.finishRun()
                                }
                            } else if (!task.running) {
                                task.releaseCachePin()
                            }
                        } else if (!task.running) {
                            task.markInitialReady()
                            task.releaseCachePin()
                        }
                        subtitleCallback.invoke(newSubtitleFile(subLabel, localUrl))
                    } else {
                        if (!task.running) task.releaseCachePin()
                        emitDirectSubtitles(subtitleSources, subtitleCallback)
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

private const val SUBTITLE_RATE_WINDOW_MS = 62_000L
private const val SUBTITLE_RATE_MAX_REQUESTS = 40
private const val SUBTITLE_DOWNLOAD_WORKERS = 5
private const val SUBTITLE_MAX_SEGMENTS = 600
private const val INITIAL_READY_GRACE_MS = 8_000L
private const val INITIAL_READY_MAX_WAIT_MS = 20_000L
private const val MIN_INITIAL_SEGMENTS = 8
private const val MAX_CACHED_SUBTITLES = 8

private class SubtitleTask(
    val id: String,
    val pid: String,
    val bid: String,
    initialInfo: SubtitleInfo?,
    initialDurationSeconds: Int,
    initialReferer: String
) {
    private val stateLock = Any()
    private val cachePinned = AtomicBoolean(false)
    @Volatile
    private var initialLatch = CountDownLatch(1)
    private val segments = ConcurrentHashMap<Int, List<SubtitleCue>>()

    @Volatile
    var initialReady: Boolean = false

    @Volatile
    var completedAll: Boolean = false

    @Volatile
    var running: Boolean = false

    @Volatile
    var sequence: Long = 0

    @Volatile
    var info: SubtitleInfo? = initialInfo

    @Volatile
    var durationSeconds: Int = initialDurationSeconds

    @Volatile
    var referer: String = initialReferer

    @Volatile
    private var snapshotDirty: Boolean = true

    @Volatile
    private var snapshotCache: String = "WEBVTT\n\n"

    init {
        val cached = PodjavSubtitleCache.readAndPin(id)
        cachePinned.set(true)
        for ((index, raw) in cached.segments) {
            segments[index] = parseSubtitleCues(raw)
        }
        synchronized(stateLock) {
            completedAll = cached.complete || (info != null && hasVerifiedAllLocked())
            if (completedAll && !cached.complete) {
                PodjavSubtitleCache.markComplete(id, segments.keys.toList())
            }
        }
        if (segments.isNotEmpty() || completedAll) {
            initialReady = true
            initialLatch.countDown()
        }
    }

    private fun ensureCachePinned() {
        if (cachePinned.compareAndSet(false, true)) {
            PodjavSubtitleCache.pin(id)
        }
    }

    fun releaseCachePin() {
        if (cachePinned.compareAndSet(true, false)) {
            PodjavSubtitleCache.unpin(id)
        }
    }

    private fun detectUnknownEndLocked(): Int? {
        var index = 0
        var sawCue = false
        var emptyStreak = 0
        while (index < SUBTITLE_MAX_SEGMENTS && segments.containsKey(index)) {
            val cues = segments[index].orEmpty()
            if (cues.isNotEmpty()) {
                sawCue = true
                emptyStreak = 0
            } else if (sawCue) {
                emptyStreak++
                if (emptyStreak >= 2) return index
            }
            index++
        }
        return null
    }

    private fun hasVerifiedAllLocked(): Boolean {
        val currentInfo = info ?: return false
        val segSeconds = currentInfo.segSeconds ?: 0
        if (segSeconds <= 0) return segments.containsKey(0)
        if (durationSeconds <= 0) return false
        val count = ((durationSeconds + segSeconds - 1L) / segSeconds)
            .toInt()
            .coerceIn(1, SUBTITLE_MAX_SEGMENTS)
        for (index in 0 until count) {
            if (!segments.containsKey(index)) return false
        }
        return count > 0
    }

    fun prepareAndBeginRun(newInfo: SubtitleInfo, newDurationSeconds: Int, newReferer: String): Boolean {
        synchronized(stateLock) {
            if (running) return false
            info = newInfo
            durationSeconds = newDurationSeconds
            referer = newReferer
            if (!completedAll && hasVerifiedAllLocked()) {
                completedAll = true
                PodjavSubtitleCache.markComplete(id, segments.keys.toList())
            }
            if (completedAll) {
                markInitialReady()
                return false
            }
            initialReady = false
            initialLatch = CountDownLatch(1)
            ensureCachePinned()
            running = true
            return true
        }
    }

    fun hasSegment(index: Int): Boolean = segments.containsKey(index)

    fun fetchedCount(): Int = segments.size

    fun hasAnyCue(): Boolean = segments.values.any { it.isNotEmpty() }

    fun hasContiguousPrefix(count: Int): Boolean {
        for (index in 0 until count) {
            if (!segments.containsKey(index)) return false
        }
        return true
    }

    fun firstMissingSequentialIndex(limit: Int): Int? {
        for (index in 0 until limit) {
            if (!segments.containsKey(index)) return index
        }
        return null
    }

    fun detectUnknownEnd(): Int? = detectUnknownEndLocked()

    fun hasAllKnownSegments(count: Int): Boolean {
        for (index in 0 until count) {
            if (!segments.containsKey(index)) return false
        }
        return true
    }

    fun storeSegment(index: Int, content: String) {
        val cues = parseSubtitleCues(content)
        PodjavSubtitleCache.putSegment(id, index, content)
        synchronized(stateLock) {
            segments[index] = cues
            snapshotDirty = true
            if (!completedAll && hasVerifiedAllLocked()) {
                completedAll = true
                PodjavSubtitleCache.markComplete(id, segments.keys.toList())
            }
        }
    }

    fun markComplete(persist: Boolean = true) {
        synchronized(stateLock) {
            if (!completedAll) completedAll = true
            if (persist) PodjavSubtitleCache.markComplete(id, segments.keys.toList())
        }
        markInitialReady()
    }

    fun markInitialReady() {
        initialReady = true
        initialLatch.countDown()
    }

    fun awaitInitialReady(timeoutMs: Long): Boolean =
        initialReady || initialLatch.await(timeoutMs, TimeUnit.MILLISECONDS)

    fun finishRun() {
        synchronized(stateLock) {
            if (!completedAll && hasVerifiedAllLocked()) {
                completedAll = true
                PodjavSubtitleCache.markComplete(id, segments.keys.toList())
            }
            running = false
            releaseCachePin()
            markInitialReady()
        }
    }

    fun snapshot(): String {
        if (!snapshotDirty) return snapshotCache
        synchronized(stateLock) {
            if (!snapshotDirty) return snapshotCache
            val merged = ArrayList<SubtitleCue>()
            for (index in segments.keys.sorted()) {
                segments[index]?.let { merged.addAll(it) }
            }
            snapshotCache = buildVtt(merged)
            snapshotDirty = false
            return snapshotCache
        }
    }
}

private data class CachedSubtitleData(
    val segments: Map<Int, String>,
    val complete: Boolean
)

private class CachedSubtitleEntry {
    val segments = ConcurrentHashMap<Int, String>()

    @Volatile
    var complete: Boolean = false

    @Volatile
    var lastAccess: Long = 0L
}

private object PodjavSubtitleCache {
    private val entries = ConcurrentHashMap<String, CachedSubtitleEntry>()
    private val rateLimiters = ConcurrentHashMap<String, SubtitleRateLimiter>()
    private val activeIds = ConcurrentHashMap<String, AtomicInteger>()
    private val lock = Any()

    private fun baseDir(): File {
        val root = try {
            val context = CloudStreamApp.context
            if (context != null) context.filesDir else null
        } catch (e: Throwable) {
            null
        } ?: File(System.getProperty("java.io.tmpdir") ?: ".", "podjav-fallback")
        return File(root, "podjav_subtitles")
    }

    fun sanitizeId(raw: String): String {
        val cleaned = raw.trim().replace(Regex("""[^A-Za-z0-9_-]"""), "_")
        return cleaned.ifBlank { "subtitle" }
    }

    private fun cacheDir(id: String): File = File(File(baseDir(), "cache"), sanitizeId(id))

    private fun segmentFileName(index: Int): String =
        String.format(Locale.US, "seg_%06d.vtt", index)

    private fun entry(rawId: String): CachedSubtitleEntry {
        val id = sanitizeId(rawId)
        entries[id]?.let {
            it.lastAccess = System.currentTimeMillis()
            return it
        }
        synchronized(lock) {
            entries[id]?.let {
                it.lastAccess = System.currentTimeMillis()
                return it
            }
            val loaded = CachedSubtitleEntry()
            try {
                val dir = cacheDir(id)
                if (dir.isDirectory) {
                    dir.listFiles()?.forEach { file ->
                        if (file.name.startsWith("seg_") && file.name.endsWith(".vtt")) {
                            val index = file.name
                                .removePrefix("seg_")
                                .removeSuffix(".vtt")
                                .toIntOrNull()
                            if (index != null) {
                                try {
                                    loaded.segments[index] = file.readText(Charsets.UTF_8)
                                } catch (e: Exception) {
                                    // Ignore unreadable cache entries.
                                }
                            }
                        }
                    }
                    loaded.complete = validateCompleteMarker(dir, loaded.segments)
                    dir.setLastModified(System.currentTimeMillis())
                }
            } catch (e: Throwable) {
                // Cache is optional; in-memory data still works.
            }
            loaded.lastAccess = System.currentTimeMillis()
            entries[id] = loaded
            cleanupLocked(id)
            return loaded
        }
    }

    private fun validateCompleteMarker(dir: File, segments: Map<Int, String>): Boolean {
        val marker = File(dir, "complete.marker")
        if (!marker.isFile) return false
        return try {
            val raw = marker.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) return false
            val tokens = raw.split(',')
            val listed = tokens.mapNotNull { it.trim().toIntOrNull() }
            if (listed.isEmpty() || listed.size != tokens.size) return false
            val listedSet = listed.toSet()
            if (listedSet.size != listed.size) return false
            listedSet.all { segments.containsKey(it) } && segments.keys.all { it in listedSet }
        } catch (e: Throwable) {
            false
        }
    }

    private fun pinLocked(id: String) {
        val counter = activeIds[id]
        if (counter == null) {
            activeIds[id] = AtomicInteger(1)
        } else {
            counter.incrementAndGet()
        }
    }

    fun pin(rawId: String) {
        val id = sanitizeId(rawId)
        synchronized(lock) {
            pinLocked(id)
        }
    }

    fun unpin(rawId: String) {
        val id = sanitizeId(rawId)
        synchronized(lock) {
            val counter = activeIds[id] ?: return
            if (counter.decrementAndGet() <= 0) {
                activeIds.remove(id)
            }
        }
    }

    fun setActive(rawId: String, active: Boolean) {
        if (active) pin(rawId) else unpin(rawId)
    }

    private fun cleanupLocked(keepId: String) {
        try {
            val cacheRoot = File(baseDir(), "cache")
            val dirs = cacheRoot.listFiles { file -> file.isDirectory } ?: return
            val activeOthers = dirs.count { it.name != keepId && activeIds.containsKey(it.name) }
            val others = dirs
                .filter { it.name != keepId && !activeIds.containsKey(it.name) }
                .sortedByDescending { it.lastModified() }
            val allowedOthers = (MAX_CACHED_SUBTITLES - 1 - activeOthers).coerceAtLeast(0)
            for (dir in others.drop(allowedOthers)) {
                dir.deleteRecursively()
                entries.remove(dir.name)
            }
        } catch (e: Throwable) {
            // Best-effort eviction only.
        }
    }

    fun readAndPin(rawId: String): CachedSubtitleData {
        val id = sanitizeId(rawId)
        synchronized(lock) {
            pinLocked(id)
            val cached = entry(id)
            val copy = HashMap<Int, String>(cached.segments)
            return CachedSubtitleData(copy, cached.complete)
        }
    }

    fun hasContent(rawId: String): Boolean {
        val cached = entry(rawId)
        return cached.complete || cached.segments.isNotEmpty()
    }

    fun isComplete(rawId: String): Boolean = entry(rawId).complete

    fun putSegment(rawId: String, index: Int, content: String) {
        val id = sanitizeId(rawId)
        val cached = entry(id)
        cached.segments[index] = content
        cached.lastAccess = System.currentTimeMillis()
        try {
            val dir = cacheDir(id)
            if (!dir.exists()) dir.mkdirs()
            dir.setLastModified(System.currentTimeMillis())
            val target = File(dir, segmentFileName(index))
            val temp = File(dir, target.name + ".tmp")
            temp.writeText(content, Charsets.UTF_8)
            if (!temp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                temp.delete()
            }
        } catch (e: Throwable) {
            // Cache is optional; the active task still has the decoded segment.
        }
    }

    fun markComplete(rawId: String, expectedIndices: Collection<Int>? = null) {
        val id = sanitizeId(rawId)
        val cached = entry(id)
        val indices = (expectedIndices ?: cached.segments.keys.toList())
            .filter { it >= 0 }
            .distinct()
            .sorted()
        if (indices.isEmpty()) return
        cached.lastAccess = System.currentTimeMillis()
        if (!indices.all { cached.segments.containsKey(it) }) {
            cached.complete = false
            try {
                File(cacheDir(id), "complete.marker").delete()
            } catch (e: Throwable) {
                // Best-effort cleanup of stale marker.
            }
            return
        }
        try {
            val dir = cacheDir(id)
            if (!dir.exists()) dir.mkdirs()
            dir.setLastModified(System.currentTimeMillis())
            val marker = File(dir, "complete.marker")
            val temp = File(dir, marker.name + ".tmp")
            val content = indices.joinToString(",")
            temp.writeText(content, Charsets.UTF_8)
            val written = if (!temp.renameTo(marker)) {
                try {
                    marker.writeText(content, Charsets.UTF_8)
                    temp.delete()
                    true
                } catch (e: Throwable) {
                    temp.delete()
                    false
                }
            } else {
                true
            }
            if (written) cached.complete = true
        } catch (e: Throwable) {
            // Cache is optional; completion will be re-verified on next load.
        }
    }

    fun rateLimiter(rawKey: String): SubtitleRateLimiter {
        val key = sanitizeId(rawKey)
        synchronized(lock) {
            return rateLimiters[key] ?: SubtitleRateLimiter(key).also {
                rateLimiters[key] = it
            }
        }
    }

    fun rateFile(rawKey: String): File? {
        return try {
            val dir = File(baseDir(), "rate")
            if (!dir.exists()) dir.mkdirs()
            File(dir, sanitizeId(rawKey) + ".txt")
        } catch (e: Throwable) {
            null
        }
    }
}

private class SubtitleRateLimiter(private val key: String) {
    private val lock = Any()
    private val requests = ArrayList<Long>()
    private val stateFile: File? = PodjavSubtitleCache.rateFile(key)
    private val cooldownFile: File? = stateFile?.let { File(it.parentFile, key + ".cooldown") }
    private var cooldownUntil: Long = 0L

    init {
        try {
            val now = System.currentTimeMillis()
            stateFile?.readLines()?.forEach { line ->
                val timestamp = line.trim().toLongOrNull()
                if (timestamp != null &&
                    timestamp <= now + 5000L &&
                    now - timestamp < SUBTITLE_RATE_WINDOW_MS
                ) {
                    requests.add(timestamp)
                }
            }
            requests.sort()
        } catch (e: Throwable) {
            // Ignore unreadable limiter state.
        }
        try {
            val now = System.currentTimeMillis()
            val savedCooldown = cooldownFile?.takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim()?.toLongOrNull()
            if (savedCooldown != null && savedCooldown > now) {
                cooldownUntil = savedCooldown
            }
        } catch (e: Throwable) {
            // Ignore unreadable cooldown state.
        }
    }

    private fun persistLocked() {
        try {
            val file = stateFile ?: return
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val content = requests.joinToString("\n")
            val temp = File(parent, file.name + ".tmp")
            temp.writeText(content, Charsets.UTF_8)
            if (!temp.renameTo(file)) {
                file.writeText(content, Charsets.UTF_8)
                temp.delete()
            }
        } catch (e: Throwable) {
            // Limiter still works in memory if disk persistence fails.
        }
    }

    suspend fun acquire(cancelled: () -> Boolean): Boolean {
        while (true) {
            var waitMs = 0L
            synchronized(lock) {
                if (cancelled()) return false
                val now = System.currentTimeMillis()
                while (requests.isNotEmpty() && now - requests.first() >= SUBTITLE_RATE_WINDOW_MS) {
                    requests.removeAt(0)
                }
                val allowedAt = maxOf(
                    if (requests.size >= SUBTITLE_RATE_MAX_REQUESTS) {
                        requests.first() + SUBTITLE_RATE_WINDOW_MS
                    } else {
                        0L
                    },
                    cooldownUntil
                )
                if (allowedAt <= now) {
                    requests.add(now)
                    persistLocked()
                    return true
                }
                waitMs = allowedAt - now
            }
            if (cancelled()) return false
            delay(minOf(maxOf(waitMs, 50L), 1000L))
        }
    }

    fun noteRateLimited() {
        synchronized(lock) {
            val deadline = maxOf(cooldownUntil, System.currentTimeMillis() + SUBTITLE_RATE_WINDOW_MS)
            cooldownUntil = deadline
            try {
                val file = cooldownFile ?: return
                val parent = file.parentFile
                if (parent != null && !parent.exists()) parent.mkdirs()
                val content = deadline.toString()
                val temp = File(parent, file.name + ".tmp")
                temp.writeText(content, Charsets.UTF_8)
                if (!temp.renameTo(file)) {
                    file.writeText(content, Charsets.UTF_8)
                    temp.delete()
                }
            } catch (e: Throwable) {
                // Cooldown still works in memory if disk persistence fails.
            }
        }
    }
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
    private const val MAX_ENTRIES = 8
    private val entries = ConcurrentHashMap<String, SubtitleTask>()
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

    @Synchronized
    fun obtain(id: String, factory: (String) -> SubtitleTask): SubtitleTask {
        val key = PodjavSubtitleCache.sanitizeId(id)
        val task = entries[key] ?: factory(key).also { entries[key] = it }
        task.sequence = sequence.incrementAndGet()
        return task
    }

    fun find(id: String): SubtitleTask? = entries[PodjavSubtitleCache.sanitizeId(id)]

    fun publish(id: String, task: SubtitleTask): String? {
        val localPort = try {
            ensureStarted()
        } catch (e: Exception) {
            return null
        }
        val key = PodjavSubtitleCache.sanitizeId(id)
        synchronized(this) {
            task.sequence = sequence.incrementAndGet()
            entries[key] = task
            while (entries.size > MAX_ENTRIES) {
                val candidate = entries.entries
                    .filter { it.key != key && !it.value.running }
                    .minByOrNull { it.value.sequence }
                    ?: break
                if (!entries.remove(candidate.key, candidate.value)) break
            }
        }
        return "http://127.0.0.1:$localPort/$key.vtt"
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
            val task = if (id != null) {
                entries[PodjavSubtitleCache.sanitizeId(id)]
            } else {
                null
            }
            val out = socket.getOutputStream()
            if (task == null) {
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
            while (!task.initialReady) {
                if (task.awaitInitialReady(1500L)) break
                // Keepalive byte agar read timeout OkHttp tidak memutus respons
                // selama batch segmen pertama masih diunduh.
                out.write('\n'.code)
                out.flush()
            }
            val snapshot = task.snapshot()
            if (snapshot.length > headerText.length) {
                out.write(snapshot.substring(headerText.length).toByteArray(Charsets.UTF_8))
                out.flush()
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
