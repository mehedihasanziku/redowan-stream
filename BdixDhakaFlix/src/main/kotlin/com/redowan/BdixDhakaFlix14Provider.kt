package com.redowanNewziku

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.net.HttpURLConnection
import java.net.URL

// ───────────────────────────── DATA MODELS ─────────────────────────────

data class TmdbSearchResponse(val results: List<TmdbItem>?)

data class TmdbItem(
    val id: Int?,
    @JsonProperty("poster_path") val posterPath: String?,
    @JsonProperty("backdrop_path") val backdropPath: String?,
    val overview: String?,
    @JsonProperty("release_date") val releaseDate: String?,
    @JsonProperty("first_air_date") val firstAirDate: String?,
    @JsonProperty("vote_average") val voteAverage: Double?,
    val videos: TmdbVideoResponse? = null,
    val credits: TmdbCreditsResponse? = null
)

data class TmdbVideoResponse(val results: List<TmdbVideo>?)
data class TmdbVideo(val key: String?, val site: String?, val type: String?)
data class TmdbCreditsResponse(val cast: List<TmdbCast>?)

data class TmdbCast(
    val name: String?,
    @JsonProperty("profile_path") val profilePath: String?,
    val character: String?
)

/** Response of the server-side directory search API. */
data class DirSearchResult(val search: List<DirSearchHit>)

data class DirSearchHit(
    val fetched: Boolean,
    val href: String,
    val managed: Boolean,
    val size: Long?,
    val time: Long
)

/** One playable source (a video file or a folder containing one) at a given quality. */
data class PlaybackVariant(val url: String, val quality: Int)

/** Serialized into the "url" of a grouped movie card (all qualities of one movie). */
data class GroupedMovieData(
    val title: String,
    val variants: List<PlaybackVariant>
)

/** One directory row / search hit, parsed once and reused everywhere. */
private data class DirEntry(
    val name: String,
    val href: String,
    val url: String,
    val isFolder: Boolean,
    val date: String,
    val origin: String,
    val qualityHint: Int? = null
) {
    val isVideo: Boolean get() = Patterns.video.containsMatchIn(href)
}

private data class Server(val base: String, val id: String)

// ───────────────────────────── PATTERNS / PURE HELPERS ─────────────────────────────

private object Patterns {
    val yearFolder = Regex("""^\(?\d{4}\)?(?:\s*.*)?$""")
    val video = Regex("""(?i)\.(mkv|mp4)(?:$|[?#])""")
    val image = Regex("""(?i)\.(png|jpe?g)(?:$|[?#])""")
    val quality = Regex("""(?i)(2160p|1440p|1080p|720p|576p|480p|360p|240p|144p|4k)""")
    val yearInName = Regex("""(?<!\d)(?:19|20)\d{2}(?!\d)""")
    val season = Regex("""(?i)(?:season|s)\s*0*(\d+)""")
    val nonAlnum = Regex("""[^a-z0-9]""")

    /** Applied in order; order matters. */
    val titleRules: List<Pair<Regex, String>> = listOf(
        Regex("""(?i)\.(mkv|mp4|avi|mov)$""") to "",
        Regex("""^\d{1,4}\s*[\.\-_]\s*""") to "",
        Regex("""\s*[\(\[]\d{4}[\)\]].*$""") to "",
        Regex("""(?i)\b(480p|576p|720p|1080p|1440p|2160p|4k|8k|uhd|hdr10\+?|hdr|dv|dolby[ ._-]?vision)\b.*$""") to "",
        Regex("""(?i)\b(x264|x265|h264|h265|hevc|av1|10bit|8bit|bluray|blu[ ._-]?ray|brrip|bdrip|webrip|web[ ._-]?dl|hdtv|dvdrip)\b.*$""") to "",
        Regex("""(?i)\b(dual[ ._-]?audio|multi[ ._-]?audio|hindi|english|japanese|korean|bangla|dubbed|subbed|esub|subtitles?|aac|ac3|dts|ddp|truehd|atmos|hdhub|yify|rarbg)\b.*$""") to "",
        Regex("""\s*[\[\(].*?[\]\)]""") to "",
        Regex("""[._]+""") to " ",
        Regex("""\s*-\s*""") to " - ",
        Regex("""\s+""") to " "
    )

    val dubMarkers = listOf("Dual", "Dubbed", "Hindi")
    val subMarkers = listOf("ESub", "Subbed", "Subtitles")
}

private fun cleanTitle(title: String): String {
    var out = title
    for ((regex, replacement) in Patterns.titleRules) out = out.replace(regex, replacement)
    return out.trim(' ', '-', '_', '.', '[', ']', '(', ')').trim()
}

private fun hasDubMarker(raw: String) = Patterns.dubMarkers.any { it in raw }
private fun hasSubMarker(raw: String) = Patterns.subMarkers.any { it in raw }

/** Runs [block]; returns [fallback] on any error except coroutine cancellation. */
private inline fun <T> tryOrDefault(fallback: T, block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    fallback
}

private fun urlDecode(value: String): String =
    tryOrDefault(value) { URLDecoder.decode(value, StandardCharsets.UTF_8.toString()) }

private fun displayNameFromUrl(url: String) = urlDecode(url.trimEnd('/').substringAfterLast('/'))

private fun detectQuality(text: String): Int? {
    val value = Patterns.quality.find(urlDecode(text))?.value?.lowercase() ?: return null
    return if (value == "4k") Qualities.P2160.value else value.removeSuffix("p").toIntOrNull()
}

private fun qualityDisplayName(quality: Int): String = Qualities.getStringByIntFull(quality)

private fun yearFromDate(date: String?): Int? = date?.substringBefore("-")?.toIntOrNull()

// ── TMDB mapping helpers

private fun TmdbItem?.poster() = this?.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
private fun TmdbItem?.backdrop() = this?.backdropPath?.let { "https://image.tmdb.org/t/p/w1280$it" }
private fun TmdbItem?.actors() = this?.credits?.cast?.map {
    Actor(
        it.name ?: "",
        it.profilePath?.let { path -> "https://image.tmdb.org/t/p/w500$path" }
    )
}

/** Fills every LoadResponse field that comes from TMDB / local poster. */
private fun LoadResponse.applyTmdbMetadata(meta: TmdbItem?, poster: String?) {
    this.posterUrl = poster
    this.backgroundPosterUrl = meta.backdrop()
    this.plot = meta?.overview
    this.year = yearFromDate(meta?.firstAirDate ?: meta?.releaseDate)
    this.score = Score.from10(meta?.voteAverage)
    meta?.id?.let { addTMDbId(it.toString()) }
    addActors(meta.actors())
}

// ───────────────────────────── PROVIDER ─────────────────────────────

open class BdixDhakaFlix14Provider : MainAPI() {
    // ───────────────── REMOTE DEBUG LOGGER ─────────────────

    // The exact endpoint supplied by you. It forwards requests to your PHP receiver.
    private val logEndpoint = "https://dev-cwv-vitals.pantheonsite.io/wp-content/plugins/cooldude/dhakaflix-log.php"

    private val remoteLogQueue = ConcurrentLinkedQueue<Map<String, Any?>>()
    private val remoteLogFlushing = AtomicBoolean(false)
    private val remoteLogSessionId = java.util.UUID.randomUUID().toString()
    private val remoteLogScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // Periodic upload: every five seconds, even when fewer than 20 logs exist.
        remoteLogScope.launch {
            while (isActive) {
                delay(5_000)
                flushRemoteLogs()
            }
        }
    }

    private fun remoteLog(
        level: String,
        function: String,
        message: String,
        url: String? = null,
        method: String? = null,
        statusCode: Int? = null,
        durationMs: Long? = null,
        request: Any? = null,
        response: Any? = null,
        context: Any? = null,
        exception: Throwable? = null
    ) {
        val entry = mapOf<String, Any?>(
            "timestamp" to System.currentTimeMillis(),
            "level" to level,
            "tag" to "DhakaFlix",
            "function" to function,
            "message" to message,
            "url" to url,
            "method" to method,
            "status_code" to statusCode,
            "duration_ms" to durationMs,
            "request" to request,
            "response" to response,
            "context" to mapOf(
                "details" to context,
                "thread" to Thread.currentThread().name
            ),
            "exception" to exception?.let {
                mapOf(
                    "type" to it.javaClass.name,
                    "message" to it.message,
                    "stack_trace" to it.stackTraceToString()
                )
            }
        )

        remoteLogQueue.add(entry)

        if (remoteLogQueue.size >= 20) {
            remoteLogScope.launch { flushRemoteLogs() }
        }
    }

    private suspend fun flushRemoteLogs() {
        if (remoteLogQueue.isEmpty()) return
        if (!remoteLogFlushing.compareAndSet(false, true)) return

        try {
            while (remoteLogQueue.isNotEmpty()) {
                // A batch is capped by entry count, not by response/body length.
                val batch = remoteLogQueue.toList().take(100)
                if (batch.isEmpty()) break

                val payload = mapOf(
                    "provider" to "DhakaFlix",
                    "session_id" to remoteLogSessionId,
                    "device_id" to "android-device",
                    "logs" to batch
                ).toJson()

                val uploaded = withContext(Dispatchers.IO) {
                    var connection: HttpURLConnection? = null
                    try {
                        connection = URL(logEndpoint).openConnection() as HttpURLConnection
                        connection.requestMethod = "POST"
                        connection.connectTimeout = 15_000
                        connection.readTimeout = 20_000
                        connection.doOutput = true
                        connection.setRequestProperty(
                            "Content-Type",
                            "application/json; charset=utf-8"
                        )
                        connection.setRequestProperty("Accept", "application/json")
                        connection.setRequestProperty("Cookie", "Deterrence-Bypass=1")

                        connection.outputStream.use { output ->
                            output.write(payload.toByteArray(Charsets.UTF_8))
                            output.flush()
                        }

                        val code = connection.responseCode
                        // Read the response so the connection can be cleanly completed.
                        val responseStream = if (code in 200..299) {
                            connection.inputStream
                        } else {
                            connection.errorStream
                        }
                        responseStream?.use { it.readBytes() }
                        code in 200..299
                    } catch (_: Exception) {
                        false
                    } finally {
                        connection?.disconnect()
                    }
                }

                if (!uploaded) break // Keep this batch queued for the next attempt.

                // Remove exactly the successfully sent entries from the queue head.
                repeat(batch.size) { remoteLogQueue.poll() }
            }
        } catch (_: Exception) {
            // Logging must never crash or interrupt provider operations.
        } finally {
            remoteLogFlushing.set(false)
        }
    }

    private suspend fun <T> tracedRequest(
        function: String,
        url: String,
        method: String,
        request: Any? = null,
        responseInfo: (T) -> Any? = { it.toString() },
        block: suspend () -> T
    ): T {
        val started = System.currentTimeMillis()
        remoteLog(
            level = "DEBUG",
            function = function,
            message = "HTTP request started",
            url = url,
            method = method,
            request = request
        )

        try {
            val result = block()
            remoteLog(
                level = "INFO",
                function = function,
                message = "HTTP request completed",
                url = url,
                method = method,
                durationMs = System.currentTimeMillis() - started,
                response = "responseInfo(result)"
            )
            return result
        } catch (e: Exception) {
            remoteLog(
                level = "ERROR",
                function = function,
                message = "HTTP request failed: ${e.message}",
                url = url,
                method = method,
                durationMs = System.currentTimeMillis() - started,
                request = request,
                exception = e
            )
            throw e
        }
    }

    override var mainUrl = "http://172.16.50.14"
    override var name = "(BDIX) DhakaFlix"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val hasQuickSearch = false
    override val instantLinkLoading = true
    override var lang = "bn"

    override val supportedTypes = setOf(TvType.Movie, TvType.AnimeMovie, TvType.TvSeries)

    open val year = 2025
    open val serverName = "DHAKA-FLIX-14"

    // ── Servers & config

    private val base14 = "$mainUrl/DHAKA-FLIX-14"
    private val base7 = "http://172.16.50.7/DHAKA-FLIX-7"
    private val base12 = "http://172.16.50.12"
    private val tvSeriesRoot = "$base12/DHAKA-FLIX-12/TV-WEB-Series/"
    private val autoTvCategory = "TV_SERIES_AUTO"
    private val tvSeriesKeywords = listOf("KOREAN TV", "TV-WEB-Series", "TV Series")
    private val tmdbApiKey = "e6333b32409e02a4a6eba6fb7ff866bb"
    private val tmdbApi = "https://api.themoviedb.org/3"
    private val pageSize = 20
    private val maxHitsPerServer = 40

    private val searchServers = listOf(
        Server(base14, "DHAKA-FLIX-14"),
        Server(base7, "DHAKA-FLIX-7"),
        Server("$base12/DHAKA-FLIX-12", "DHAKA-FLIX-12")
    )

    /** In-memory TMDB cache (successful lookups only). */
    private val tmdbCache = ConcurrentHashMap<String, TmdbItem>()

    override val mainPage = mainPageOf(
        "$base14/Animation Movies (1080p)/|$base14/Animation Movies/" to "Animation Movies",
        "$base14/English Movies (1080p)/|$base7/English Movies/" to "English Movies",
        "$base14/Hindi Movies/" to "Hindi Movies",
        "$base14/IMDb Top-250 Movies/" to "IMDb Top-250 Movies",
        "$base14/SOUTH INDIAN MOVIES/Hindi Dubbed/" to "Hindi Dubbed",
        "$base14/SOUTH INDIAN MOVIES/South Movies/" to "South Movies",
        "$base14/KOREAN TV %26 WEB Series/" to "Korean TV & WEB Series",
        autoTvCategory to "TV Series"
    )

    // ───────────── URL / TYPE HELPERS ─────────────

    private fun toAbsoluteUrl(origin: String, href: String): String = when {
        href.startsWith("http", true) -> href
        href.startsWith("//") -> "http:$href"
        href.startsWith("/") -> "$origin$href"
        else -> "$origin/$href"
    }

    private fun originFromUrl(url: String): String = tryOrDefault(mainUrl) {
        URI(url).let { "${it.scheme}://${it.authority}" }
    }

    private fun isVideoUrl(url: String) = Patterns.video.containsMatchIn(url)

    private fun isTvSeriesUrl(url: String) = urlDecode(url).let { decoded ->
        tvSeriesKeywords.any { decoded.contains(it, true) }
    }

    /** Same title + same year ⇒ same movie (different qualities / folders / servers). */
    private fun movieGroupKey(entry: DirEntry): String {
        val title = cleanTitle(entry.name).lowercase().replace(Patterns.nonAlnum, "")
        val year = Patterns.yearInName.find(entry.name)?.value.orEmpty()
        return "$title|$year"
    }

    // ───────────── DIRECTORY PARSING / FETCHING ─────────────

    private fun Element.toDirEntry(origin: String, hint: Int?): DirEntry? {
        val link = selectFirst("td.fb-n > a") ?: return null
        val href = link.attr("href")
        if (href.isBlank()) return null
        return DirEntry(
            name = link.text().trim(),
            href = href,
            url = toAbsoluteUrl(origin, href),
            isFolder = selectFirst("td.fb-i > img")?.attr("alt")
                ?.equals("folder", true) == true,
            date = selectFirst("td.fb-d")?.text()?.trim().orEmpty(),
            origin = origin,
            qualityHint = hint
        )
    }

    private fun parseDirectoryRows(doc: Document, origin: String, hint: Int?): List<DirEntry> =
        doc.select("tbody > tr:gt(1)").mapNotNull { it.toDirEntry(origin, hint) }

    private suspend fun fetchDirectory(
        url: String,
        hint: Int? = detectQuality(url)
    ): List<DirEntry> = tryOrDefault(emptyList()) {
        val document = tracedRequest(
            function = "fetchDirectory",
            url = url,
            method = "GET",
            responseInfo = { doc ->
                // Full HTML is logged without a character limit, as requested.
                mapOf(
                    "html" to doc.outerHtml(),
                    "html_length" to doc.outerHtml().length
                )
            }
        ) {
            app.get(url).document
        }

        val entries = parseDirectoryRows(document, originFromUrl(url), hint)
        remoteLog(
            level = "INFO",
            function = "fetchDirectory",
            message = "Directory parsed",
            url = url,
            context = mapOf(
                "entry_count" to entries.size,
                "folder_count" to entries.count { it.isFolder },
                "video_count" to entries.count { it.isVideo },
                "entries" to entries.map {
                    mapOf("name" to it.name, "href" to it.href, "url" to it.url,
                        "folder" to it.isFolder, "date" to it.date)
                }
            )
        )
        entries
    }

    /** Lists the contents of many folders concurrently. */
    private suspend fun fetchAllChildren(folders: List<DirEntry>): List<DirEntry> = coroutineScope {
        folders.map { async { fetchDirectory(it.url, it.qualityHint) } }.awaitAll().flatten()
    }

    private suspend fun fetchAllTvSeriesFolders(): List<DirEntry> =
        fetchAllChildren(
            fetchDirectory(tvSeriesRoot).filter { it.isFolder && it.name.startsWith("TV Series", true) }
        )

    private suspend fun fetchCategoryEntries(data: String): List<DirEntry> = coroutineScope {
        if (data == autoTvCategory) {
            fetchAllTvSeriesFolders()
        } else {
            data.split("|").filter { it.isNotBlank() }
                .map { url -> async { fetchDirectory(url) } }
                .awaitAll().flatten()
        }
    }

    /** Collection folders are replaced by the video files they contain. */
    private suspend fun flattenCollectionFolders(entries: List<DirEntry>): List<DirEntry> =
        coroutineScope {
            entries.map { entry ->
                async {
                    if (entry.isFolder && entry.name.contains("collection", true)) {
                        fetchDirectory(entry.url, entry.qualityHint)
                            .filter { !it.isFolder && it.isVideo }
                            .ifEmpty { listOf(entry) }
                    } else {
                        listOf(entry)
                    }
                }
            }.awaitAll().flatten().distinctBy { it.url }
        }

    /**
     * Shared by main page AND search: TV entries stay individual,
     * movies are merged by title+year so every quality shows as ONE card.
     */
    private fun groupEntries(entries: List<DirEntry>): List<List<DirEntry>> =
        entries
            .groupBy { if (isTvSeriesUrl(it.url)) "TV:${it.url}" else "MOVIE:${movieGroupKey(it)}" }
            .values
            .map { group -> group.distinctBy { it.url } }

    // ───────────── POSTERS ─────────────

    private fun Document.imageLinks(): List<String> =
        select("td.fb-n > a").map { it.attr("href") }.filter { Patterns.image.containsMatchIn(it) }

    private fun choosePosterUrl(images: List<String>, origin: String): String? {
        val best = images.firstOrNull {
            it.contains("a_al_", true) || it.contains("a11", true) ||
                it.contains("poster", true) || it.contains("folder", true)
        } ?: images.firstOrNull()
        return best?.let { toAbsoluteUrl(origin, it) }
    }

    private suspend fun fetchLocalPoster(url: String): String? = tryOrDefault(null) {
        val document = tracedRequest(
            function = "fetchLocalPoster",
            url = url,
            method = "GET",
            responseInfo = { doc ->
                mapOf(
                    "html" to doc.outerHtml(),
                    "image_links" to doc.imageLinks()
                )
            }
        ) {
            app.get(url, cacheTime = 60).document
        }
        val poster = choosePosterUrl(document.imageLinks(), originFromUrl(url))
        remoteLog(
            level = "DEBUG",
            function = "fetchLocalPoster",
            message = "Local poster selection completed",
            url = url,
            context = mapOf("poster_url" to poster)
        )
        poster
    }

    // ───────────── TMDB ─────────────

    private suspend fun fetchTmdbMetadata(
        rawName: String,
        isTv: Boolean,
        fullDetails: Boolean = false
    ): TmdbItem? {
        val query = cleanTitle(rawName)
        if (query.isBlank()) return null

        val type = if (isTv) "tv" else "movie"
        val key = "$type|${query.lowercase()}|$fullDetails"
        tmdbCache[key]?.let {
            remoteLog(
                level = "DEBUG",
                function = "fetchTmdbMetadata",
                message = "TMDB cache hit",
                context = mapOf("query" to query, "type" to type, "full_details" to fullDetails)
            )
            return it
        }

        remoteLog(
            level = "DEBUG",
            function = "fetchTmdbMetadata",
            message = "TMDB lookup started",
            url = "$tmdbApi/search/$type",
            method = "GET",
            request = mapOf("query" to query, "type" to type, "full_details" to fullDetails)
        )

        val result = tryOrDefault<TmdbItem?>(null) {
            val searchUrl = "$tmdbApi/search/$type"
            val search = tracedRequest(
                function = "fetchTmdbMetadata.search",
                url = searchUrl,
                method = "GET",
                request = mapOf("query" to query, "type" to type),
                responseInfo = { it?.toJson() ?: "null" }
            ) {
                app.get(
                    searchUrl,
                    params = mapOf("api_key" to tmdbApiKey, "query" to query),
                    timeout = 10,
                    cacheTime = 60
                ).parsed<TmdbSearchResponse>().results?.firstOrNull()
            }

            if (fullDetails && search?.id != null) {
                val detailsUrl = "$tmdbApi/$type/${search.id}"
                tracedRequest(
                    function = "fetchTmdbMetadata.details",
                    url = detailsUrl,
                    method = "GET",
                    request = mapOf("tmdb_id" to search.id, "append_to_response" to "videos,credits"),
                    responseInfo = { it.toJson() }
                ) {
                    app.get(
                        detailsUrl,
                        params = mapOf(
                            "api_key" to tmdbApiKey,
                            "append_to_response" to "videos,credits"
                        ),
                        cacheTime = 60
                    ).parsed<TmdbItem>()
                }
            } else {
                search
            }
        }

        result?.let {
            tmdbCache[key] = it
            remoteLog(
                level = "INFO",
                function = "fetchTmdbMetadata",
                message = "TMDB metadata found",
                context = mapOf(
                    "query" to query,
                    "tmdb_id" to it.id,
                    "poster_path" to it.posterPath,
                    "backdrop_path" to it.backdropPath,
                    "overview" to it.overview,
                    "release_date" to it.releaseDate,
                    "first_air_date" to it.firstAirDate,
                    "vote_average" to it.voteAverage,
                    "videos" to it.videos?.toJson(),
                    "credits" to it.credits?.toJson()
                )
            )
        } ?: remoteLog(
            level = "WARNING",
            function = "fetchTmdbMetadata",
            message = "TMDB metadata not found",
            context = mapOf("query" to query, "type" to type)
        )

        return result
    }

    // ───────────── CARD BUILDERS (home + search) ─────────────

    /** Card for a folder that opens as a movie folder or a TV series. */
    private suspend fun buildFolderCard(
        title: String,
        url: String,
        isTv: Boolean
    ): SearchResponse = coroutineScope {
        val metaTask = async { fetchTmdbMetadata(title, isTv) }
        val posterTask = async { fetchLocalPoster(url) }
        val meta = metaTask.await()
        val poster = meta.poster() ?: posterTask.await()

        newAnimeSearchResponse(title, url, if (isTv) TvType.TvSeries else TvType.Movie) {
            this.posterUrl = poster
            this.score = Score.from10(meta?.voteAverage)
            addDubStatus(dubExist = hasDubMarker(title), subExist = hasSubMarker(title))
        }
    }

    /** ONE card for all quality variants of the same movie. */
    private suspend fun buildGroupedMovieCard(items: List<DirEntry>): SearchResponse? =
        coroutineScope {
            if (items.isEmpty()) return@coroutineScope null

            val rawName = items.first().name   // raw: markers like "Dual"/"ESub" live here
            val title = cleanTitle(rawName)    // cleaned: for display

            val variants = items.map {
                PlaybackVariant(
                    it.url,
                    detectQuality(it.name) ?: it.qualityHint ?: Qualities.Unknown.value
                )
            }.distinctBy { it.url }.sortedByDescending { it.quality }

            val metaTask = async { fetchTmdbMetadata(title, false) }
            val posterTask = async { fetchLocalPoster(variants.first().url) }
            val meta = metaTask.await()
            val poster = meta.poster() ?: posterTask.await()

            newAnimeSearchResponse(
                title,
                GroupedMovieData(title, variants).toJson(),
                TvType.Movie
            ) {
                this.posterUrl = poster
                this.score = Score.from10(meta?.voteAverage)
                addDubStatus(dubExist = hasDubMarker(rawName), subExist = hasSubMarker(rawName))
            }
        }

    /** Card for one entry (video file or folder). */
    private suspend fun buildSingleEntryCard(item: DirEntry): SearchResponse? {
        if (item.name.isBlank()) return null

        if (item.isVideo) {
            val cleaned = cleanTitle(item.name)
            val meta = fetchTmdbMetadata(cleaned, false)
            return newMovieSearchResponse("$cleaned | ${item.name}", item.url, TvType.Movie) {
                this.posterUrl = meta.poster()
                this.score = Score.from10(meta?.voteAverage)
            }
        }
        return buildFolderCard(item.name, item.url, isTvSeriesUrl(item.url))
    }

    /** TV group → single card; movie group → merged multi-quality card. */
    private suspend fun buildCardForGroup(group: List<DirEntry>): SearchResponse? {
        val first = group.first()
        return if (isTvSeriesUrl(first.url)) buildSingleEntryCard(first)
        else buildGroupedMovieCard(group)
    }

    // ───────────── MAIN PAGE ─────────────

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse = coroutineScope {
        val started = System.currentTimeMillis()
        remoteLog(
            level = "INFO",
            function = "getMainPage",
            message = "Main page loading started",
            context = mapOf("page" to page, "category" to request.name, "data" to request.data)
        )
        val sourced = fetchCategoryEntries(request.data)

        // Year folders (e.g. "2024") are flattened into their contents.
        val (yearFolders, directPosts) = sourced.partition {
            it.isFolder && Patterns.yearFolder.matches(it.name)
        }
        val allPosts = (directPosts + fetchAllChildren(yearFolders)).distinctBy { it.url }

        val groups = groupEntries(flattenCollectionFolders(allPosts))
            .sortedByDescending { group -> group.maxOfOrNull { it.date }.orEmpty() }

        val start = (page.coerceAtLeast(1) - 1) * pageSize
        val pageGroups = groups.drop(start).take(pageSize)

        val home = pageGroups.map { async { buildCardForGroup(it) } }.awaitAll().filterNotNull()

        val hasNext = start + pageGroups.size < groups.size
        remoteLog(
            level = "INFO",
            function = "getMainPage",
            message = "Main page loaded",
            durationMs = System.currentTimeMillis() - started,
            context = mapOf(
                "page" to page,
                "category" to request.name,
                "source_entries" to sourced.size,
                "groups" to groups.size,
                "returned_cards" to home.size,
                "has_next" to hasNext,
                "titles" to home.map { it.name }
            )
        )
        newHomePageResponse(request.name, home, hasNext)
    }

    // ───────────── SEARCH ─────────────

    /** Asks one server's index for folders matching [query]; returns them as entries. */
    private suspend fun searchOneServer(server: Server, query: String): List<DirEntry> =
        tryOrDefault(emptyList()) {
            val searchRequest = mapOf(
                "action" to "get",
                "search" to mapOf(
                    "href" to "/${server.id}/",
                    "pattern" to query,
                    "ignorecase" to true
                )
            )
            val body = searchRequest.toJson()
                .toRequestBody("application/json".toMediaType())
            val origin = originFromUrl(server.base)
            val requestUrl = "${server.base}/"

            val response = tracedRequest(
                function = "searchOneServer",
                url = requestUrl,
                method = "POST",
                request = searchRequest,
                responseInfo = { text ->
                    // Full response body; intentionally no 8K/5K truncation.
                    mapOf("body" to text, "body_length" to text.length)
                }
            ) {
                app.post(requestUrl, requestBody = body).text
            }

            val parsed = AppUtils.parseJson<DirSearchResult>(response)
            val results = parsed.search
                .filter { it.size == null }
                .take(maxHitsPerServer)
                .map { hit ->
                    val url = toAbsoluteUrl(origin, hit.href)
                    DirEntry(
                        name = displayNameFromUrl(hit.href),
                        href = hit.href,
                        url = url,
                        isFolder = true,
                        date = "",
                        origin = origin,
                        qualityHint = detectQuality(url)
                    )
                }

            remoteLog(
                level = "INFO",
                function = "searchOneServer",
                message = "Search response parsed",
                url = requestUrl,
                method = "POST",
                context = mapOf(
                    "server" to server.id,
                    "query" to query,
                    "raw_hit_count" to parsed.search.size,
                    "folder_result_count" to results.size,
                    "results" to results.map {
                        mapOf("name" to it.name, "href" to it.href, "url" to it.url)
                    }
                )
            )
            results
        }

    /**
     * 1) query all servers in parallel   2) merge + dedupe by URL
     * 3) expand "Collection" folders     4) group by title+year (same as home)
     * 5) one card per movie, one per TV series
     */
    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        val started = System.currentTimeMillis()
        remoteLog(
            level = "INFO",
            function = "search",
            message = "Provider search started",
            request = mapOf("query" to query, "servers" to searchServers.map { it.id })
        )
        val hits = searchServers
            .map { server -> async { searchOneServer(server, query) } }
            .awaitAll().flatten().distinctBy { it.url }

        val cards = groupEntries(flattenCollectionFolders(hits))
            .map { async { buildCardForGroup(it) } }
            .awaitAll().filterNotNull()

        remoteLog(
            level = "INFO",
            function = "search",
            message = "Provider search completed",
            durationMs = System.currentTimeMillis() - started,
            context = mapOf("query" to query, "raw_hits" to hits.size,
                "cards" to cards.size, "titles" to cards.map { it.name })
        )
        cards
    }

    // ───────────── LOAD ─────────────

    private fun decodeGroupedData(data: String): GroupedMovieData? {
        if (!data.trimStart().startsWith("{")) return null
        return tryOrDefault<GroupedMovieData?>(null) { AppUtils.parseJson<GroupedMovieData>(data) }
            ?.takeIf { it.variants.isNotEmpty() }
    }

    override suspend fun load(url: String): LoadResponse = coroutineScope {
        val started = System.currentTimeMillis()
        remoteLog(
            level = "INFO",
            function = "load",
            message = "Content loading started",
            url = url,
            context = mapOf(
                "is_video" to isVideoUrl(url),
                "is_grouped_movie" to (decodeGroupedData(url) != null),
                "is_tv_series" to isTvSeriesUrl(url)
            )
        )
        try {
            val result = decodeGroupedData(url)?.let { loadGroupedMovie(url, it) }
                ?: if (isVideoUrl(url)) loadVideoFile(url) else loadFolder(url)
            remoteLog(
                level = "INFO",
                function = "load",
                message = "Content loaded successfully",
                url = url,
                durationMs = System.currentTimeMillis() - started,
                context = mapOf("title" to result.name, "response_type" to result.javaClass.simpleName)
            )
            result
        } catch (e: Exception) {
            remoteLog(
                level = "ERROR",
                function = "load",
                message = "Content loading failed: ${e.message}",
                url = url,
                durationMs = System.currentTimeMillis() - started,
                exception = e
            )
            throw e
        }
    }

    private suspend fun loadGroupedMovie(data: String, grouped: GroupedMovieData): LoadResponse {
        val meta = fetchTmdbMetadata(grouped.title, false, fullDetails = true)
        val poster = meta.poster() ?: fetchLocalPoster(grouped.variants.first().url)

        val qualities = grouped.variants
            .map { it.quality }
            .filter { it != Qualities.Unknown.value }
            .distinct()
            .sortedDescending()
            .map { qualityDisplayName(it) }

        return newMovieLoadResponse(grouped.title, data, TvType.Movie, data) {
            applyTmdbMetadata(meta, poster)
            this.tags = if (qualities.isNotEmpty()) listOf("Quality:") + qualities else emptyList()
        }
    }

    private suspend fun loadVideoFile(url: String): LoadResponse {
        val raw = displayNameFromUrl(url)
        return newMovieLoadResponse("${cleanTitle(raw)} | $raw", url, TvType.Movie, url)
    }

    private suspend fun loadFolder(url: String): LoadResponse = coroutineScope {
        val rawName = displayNameFromUrl(url)
        val origin = originFromUrl(url)
        val isTv = isTvSeriesUrl(url)

        val docTask = async {
            tracedRequest(
                function = "loadFolder",
                url = url,
                method = "GET",
                responseInfo = { doc ->
                    mapOf("html" to doc.outerHtml(), "html_length" to doc.outerHtml().length)
                }
            ) { app.get(url).document }
        }
        val metaTask = async { fetchTmdbMetadata(rawName, isTv, fullDetails = true) }
        val doc = docTask.await()
        val meta = metaTask.await()

        val poster = meta.poster() ?: choosePosterUrl(doc.imageLinks(), origin)
        val rows = parseDirectoryRows(doc, origin, null)

        if (isTv) loadTvSeries(url, rawName, rows, meta, poster)
        else loadMovieFolder(url, rawName, rows, meta, poster)
    }

    private suspend fun loadTvSeries(
        url: String,
        rawName: String,
        rows: List<DirEntry>,
        meta: TmdbItem?,
        poster: String?
    ): LoadResponse = coroutineScope {
        // Loose episodes directly in the series folder → season 1
        val directEpisodes = rows.filter { !it.isFolder && it.isVideo }
            .mapIndexed { index, row ->
                newEpisode(row.url) {
                    this.name = row.name
                    this.season = 1
                    this.episode = index + 1
                }
            }

        // Season sub-folders
        val seasonEpisodes = rows.filter { it.isFolder }
            .mapIndexed { index, folder ->
                async {
                    val explicitSeason = Patterns.season.find(folder.name)
                        ?.groupValues?.getOrNull(1)?.toIntOrNull()
                    fetchSeasonEpisodes(folder.url, explicitSeason ?: (index + 1))
                }
            }.awaitAll().flatten()

        newTvSeriesLoadResponse(
            rawName,
            url,
            TvType.TvSeries,
            (directEpisodes + seasonEpisodes).distinctBy { it.data }.toMutableList()
        ) {
            applyTmdbMetadata(meta, poster)
        }
    }

    private suspend fun loadMovieFolder(
        url: String,
        rawName: String,
        rows: List<DirEntry>,
        meta: TmdbItem?,
        poster: String?
    ): LoadResponse {
        val fileLink = rows.firstOrNull { it.isVideo }?.url
        val raw = fileLink?.let { displayNameFromUrl(it) } ?: rawName

        return newMovieLoadResponse("${cleanTitle(raw)} | $raw", url, TvType.Movie, fileLink ?: url) {
            applyTmdbMetadata(meta, poster)
        }
    }

    private suspend fun fetchSeasonEpisodes(url: String, seasonNumber: Int): List<Episode> =
        fetchDirectory(url).filter { it.isVideo }.mapIndexed { index, row ->
            newEpisode(row.url) {
                this.name = row.name
                this.season = seasonNumber
                this.episode = index + 1
            }
        }

    // ───────────── VIDEO LINKS ─────────────

    private suspend fun emitVideoLink(
        callback: (ExtractorLink) -> Unit,
        displayName: String,
        url: String,
        quality: Int
    ) {
        callback(
            newExtractorLink(this.name, displayName, url = url, type = ExtractorLinkType.VIDEO) {
                this.quality = quality
            }
        )
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val started = System.currentTimeMillis()
        remoteLog(
            level = "INFO",
            function = "loadLinks",
            message = "Video link resolution started",
            url = data,
            context = mapOf(
                "is_casting" to isCasting,
                "is_grouped" to (decodeGroupedData(data) != null)
            )
        )

        try {
            val grouped = decodeGroupedData(data)
            if (grouped != null) {
                remoteLog(
                    level = "DEBUG",
                    function = "loadLinks",
                    message = "Grouped movie data decoded",
                    context = mapOf(
                        "title" to grouped.title,
                        "variant_count" to grouped.variants.size,
                        "variants" to grouped.variants.map {
                            mapOf("url" to it.url, "quality" to it.quality)
                        }
                    )
                )

                var emitted = 0
                for (variant in grouped.variants) {
                    val videoUrl = if (isVideoUrl(variant.url)) {
                        variant.url
                    } else {
                        fetchDirectory(variant.url).firstOrNull { it.isVideo }?.url
                    }

                    if (videoUrl == null) {
                        remoteLog(
                            level = "WARNING",
                            function = "loadLinks",
                            message = "No video file found in variant",
                            url = variant.url,
                            context = mapOf("movie" to grouped.title, "variant_quality" to variant.quality)
                        )
                        continue
                    }

                    val quality = variant.quality.takeIf { it != Qualities.Unknown.value }
                        ?: detectQuality(videoUrl)
                        ?: Qualities.Unknown.value

                    remoteLog(
                        level = "INFO",
                        function = "loadLinks",
                        message = "Resolved playable video URL",
                        url = videoUrl,
                        context = mapOf(
                            "movie" to grouped.title,
                            "variant_folder_or_file" to variant.url,
                            "quality" to quality,
                            "quality_name" to qualityDisplayName(quality)
                        )
                    )
                    emitVideoLink(callback, this.name, videoUrl, quality)
                    emitted++
                }

                remoteLog(
                    level = "INFO",
                    function = "loadLinks",
                    message = "Grouped link resolution completed",
                    durationMs = System.currentTimeMillis() - started,
                    context = mapOf("movie" to grouped.title, "emitted_links" to emitted)
                )
                return true
            }

            val raw = displayNameFromUrl(data)
            val quality = detectQuality(raw) ?: Qualities.Unknown.value
            remoteLog(
                level = "INFO",
                function = "loadLinks",
                message = "Direct video URL selected",
                url = data,
                context = mapOf("filename" to raw, "quality" to quality,
                    "quality_name" to qualityDisplayName(quality))
            )
            emitVideoLink(callback, "${cleanTitle(raw)} | $raw", data, quality)

            remoteLog(
                level = "INFO",
                function = "loadLinks",
                message = "Direct link resolution completed",
                url = data,
                durationMs = System.currentTimeMillis() - started
            )
            return true
        } catch (e: Exception) {
            remoteLog(
                level = "ERROR",
                function = "loadLinks",
                message = "Video link resolution failed: ${e.message}",
                url = data,
                durationMs = System.currentTimeMillis() - started,
                exception = e
            )
            throw e
        }
    }
}
