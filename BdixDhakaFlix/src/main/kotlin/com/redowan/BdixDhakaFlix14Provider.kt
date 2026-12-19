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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap

private const val INDEX_URL = ""
private const val INDEX_COOKIE = "Deterrence-Bypass=1"
private const val DEBUG = false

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
    val credits: TmdbCreditsResponse? = null
)

data class TmdbCreditsResponse(val cast: List<TmdbCast>?)

data class TmdbCast(
    val name: String?,
    @JsonProperty("profile_path") val profilePath: String?
)

data class DirSearchResult(val search: List<DirSearchHit>)

data class DirSearchHit(
    val fetched: Boolean,
    val href: String,
    val managed: Boolean,
    val size: Long?,
    val time: Long
)

data class PlaybackVariant(val url: String, val quality: Int)

data class GroupedMovieData(
    val title: String,
    val variants: List<PlaybackVariant>,
    val fromCollection: Boolean = false
)

private data class DirEntry(
    val name: String,
    val href: String,
    val url: String,
    val isFolder: Boolean,
    val date: String,
    val origin: String,
    val qualityHint: Int? = null,
    val fromCollection: Boolean = false,
    val posterOverride: String? = null
) {
    val isVideo: Boolean get() = Patterns.video.containsMatchIn(href)
}

private data class DirPage(
    val rows: List<DirEntry>,
    val poster: String?
)

private data class Server(val base: String, val id: String)

// ───────────────────────────── PATTERNS / PURE HELPERS ─────────────────────────────

private object Patterns {
    val yearFolder = Regex("""^\(?\d{4}\)?(?:\s.*)?$""")
    val video = Regex("""(?i)\.(mkv|mp4)(?:$|[?#])""")
    val image = Regex("""(?i)\.(png|jpe?g)(?:$|[?#])""")
    val quality = Regex("""(?i)(2160p|1440p|1080p|720p|576p|480p|360p|240p|144p|4k)""")
    val yearInName = Regex("""(?<!\d)(?:19|20)\d{2}(?!\d)""")
    val season = Regex("""(?i)(?:season|s)\s*0*(\d+)""")
    val nonAlnum = Regex("""[^a-z0-9]""")

    val titleRules: List<Pair<Regex, String>> = listOf(
        Regex("""(?i)\.(mkv|mp4|avi|mov)$""") to "",
        Regex("""^\d{1,4}\s*[.\- _]\s*""") to "",
        Regex("""\s*[\(\[]((?:19|20)\d{2})[\)\]].*$""") to " | Y:$1",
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

private inline fun <T> tryOrDefault(fallback: T, block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    fallback
}

private fun urlDecode(value: String): String =
    tryOrDefault(value) { URLDecoder.decode(value, StandardCharsets.UTF_8.toString()) }

private fun displayNameFromUrl(url: String) =
    urlDecode(url.trimEnd('/').substringAfterLast('/'))

private fun qualityLabel(rawName: String): String? {
    val source = urlDecode(rawName)
    return when {
        Regex("""hdtc|cam""", RegexOption.IGNORE_CASE).containsMatchIn(source) -> "POOR"
        Regex("""webrip|web""", RegexOption.IGNORE_CASE).containsMatchIn(source) -> "HQ"
        else -> null
    }
}

// Embedded JPEG placeholders: no SVG renderer and no external poster request.
private const val QUALITY_POOR_POSTER = "data:image/jpeg;base64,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"
private const val QUALITY_HQ_POSTER = "data:image/jpeg;base64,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"

private fun qualityPoster(rawName: String, sourceUrl: String? = null): String? {
    val label = qualityLabel("$rawName ${sourceUrl.orEmpty()}")
    return when (label) {
        "POOR" -> QUALITY_POOR_POSTER
        "HQ" -> QUALITY_HQ_POSTER
        else -> null
    }
}

private fun detectQuality(text: String): Int? {
    val value = Patterns.quality.find(urlDecode(text))?.value?.lowercase() ?: return null
    return if (value == "4k") Qualities.P2160.value else value.removeSuffix("p").toIntOrNull()
}

private fun qualityDisplayName(quality: Int): String = Qualities.getStringByIntFull(quality)

private fun yearFromDate(date: String?): Int? = date?.substringBefore("-")?.toIntOrNull()

private fun yearFromName(cleaned: String): String? =
    Regex("""Y:((?:19|20)\d{2})""").find(cleaned)?.groupValues?.getOrNull(1)

private fun queryFromCleanTitle(cleaned: String): String =
    cleaned.replace(Regex("""\s*\|?\s*Y:(?:19|20)\d{2}\s*$"""), "").trim()

private val currentYear: Int = Calendar.getInstance().get(Calendar.YEAR)

private fun groupYear(group: List<DirEntry>): Int {
    group.forEach { entry ->
        yearFromName(cleanTitle(entry.name))?.toIntOrNull()?.let { return it }
    }
    group.forEach { entry ->
        Patterns.yearInName.find(urlDecode(entry.url))?.value?.toIntOrNull()?.let { return it }
        Patterns.yearInName.find(entry.date)?.value?.toIntOrNull()?.let { return it }
    }
    return currentYear
}

private fun yearRank(year: Int): Int = currentYear - year

private fun dateOnly(date: String): String =
    date.trim().substringBefore(' ').substringBefore('T')

private fun groupDate(group: List<DirEntry>): String =
    group.maxOfOrNull { dateOnly(it.date) }.orEmpty()

private fun TmdbItem?.poster() = this?.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
private fun TmdbItem?.backdrop() = this?.backdropPath?.let { "https://image.tmdb.org/t/p/w1280$it" }
private fun TmdbItem?.actors() = this?.credits?.cast?.take(3)?.map {
    Actor(
        it.name ?: "",
        it.profilePath?.let { path -> "https://image.tmdb.org/t/p/w500$path" }
    )
}

private fun LoadResponse.applyTmdbMetadata(meta: TmdbItem?, poster: String?) {
    this.posterUrl = poster
    this.backgroundPosterUrl = poster ?: meta.backdrop()
    this.plot = meta?.overview
    this.year = yearFromDate(meta?.firstAirDate ?: meta?.releaseDate)
    this.score = Score.from10(meta?.voteAverage)
    meta?.id?.let { addTMDbId(it.toString()) }
    addActors(meta.actors())
}

// ───────────────────────────── PROVIDER ─────────────────────────────

open class BdixDhakaFlix14Provider : MainAPI() {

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

    private val base14 = "$mainUrl/DHAKA-FLIX-14"
    private val base7 = "http://172.16.50.7/DHAKA-FLIX-7"
    private val base12 = "http://172.16.50.12"
    private val tvSeriesRoot = "$base12/DHAKA-FLIX-12/TV-WEB-Series/"
    private val autoTvCategory = "TV_SERIES_AUTO"
    private val tvSeriesKeywords = listOf("KOREAN TV", "TV-WEB-Series", "TV Series")
    private val tmdbApiKey = "e6333b32409e02a4a6eba6fb7ff866bb"
    private val tmdbApi = "https://api.themoviedb.org/3"
    private val serverSemaphore = Semaphore(2)
    private val pageSize = 20
    private val maxHitsPerServer = 40

    private val searchServers = listOf(
        Server(base14, "DHAKA-FLIX-14"),
        Server(base7, "DHAKA-FLIX-7"),
        Server("$base12/DHAKA-FLIX-12", "DHAKA-FLIX-12")
    )

    private val tmdbCache = ConcurrentHashMap<String, TmdbItem>()

    private val categoryCache = ConcurrentHashMap<String, CachedCategory>()
    private val categoryRefreshJobs = ConcurrentHashMap<String, Job>()
    private val categoryBackgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val categoryTtlMs = 30 * 60 * 1000L
    private data class CachedCategory(
        val groups: List<List<DirEntry>>,
        val at: Long,
        val complete: Boolean
    )

    override val mainPage = mainPageOf(
        "$base14/Animation Movies (1080p)/|$base14/Animation Movies/" to "Animation Movies",
        "$base14/English Movies (1080p)/|$base7/English Movies/" to "English Movies",
        "$base14/Hindi Movies/" to "Hindi Movies",
        "$base14/SOUTH INDIAN MOVIES/Hindi Dubbed/" to "South Movies Hindi Dubbed",
        "$base14/SOUTH INDIAN MOVIES/South Movies/" to "South Movies",
        // "$base14/IMDb Top-250 Movies/" to "IMDb Top-250 Movies",
        "$base14/KOREAN TV %26 WEB Series/" to "Korean TV & WEB Series",
        "$base7/Kolkata Bangla Movies/" to "Kolkata Bangla Movies",
        "$base7/Foreign Language Movies/" to "Foreign Language Movies",
        autoTvCategory to "TV Series"
    )

    // ───────────── REMOTE LOGGING ─────────────

    private suspend fun remoteLog(
        message: String,
        tag: String = "DEBUG"
    ) {
        if (!DEBUG) return

        try {
            app.post(
                INDEX_URL,
                data = mapOf(
                    "action" to "remote_log",
                    "tag" to tag,
                    "message" to message
                ),
                headers = mapOf("Cookie" to INDEX_COOKIE)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Ignore remote logging failures.
        }
    }

    private fun categoryLogTag(categoryName: String, action: String): String {
        val cleanName = categoryName.filterNot { it.isWhitespace() }
        return "${cleanName}_$action"
    }

    // ───────────── URL / TYPE HELPERS ─────────────

    private fun toAbsoluteUrl(origin: String, href: String): String = when {
        href.startsWith("http", true) -> href
        href.startsWith("//") -> "http:$href"
        href.startsWith("/") -> "$origin$href"
        else -> "$origin/$href"
    }

    private fun originFromUrl(url: String): String = tryOrDefault(mainUrl) {
        URI(url.replace(" ", "%20")).let {
            "${it.scheme}://${it.rawAuthority}"
        }
    }

    private fun isVideoUrl(url: String) = Patterns.video.containsMatchIn(url)

    private fun isTvSeriesUrl(url: String) = urlDecode(url).let { decoded ->
        tvSeriesKeywords.any { decoded.contains(it, true) }
    }

    private fun movieGroupKey(entry: DirEntry): String {
        val cleaned = cleanTitle(entry.name)
        val title = queryFromCleanTitle(cleaned).lowercase().replace(Patterns.nonAlnum, "")
        val year = yearFromName(cleaned).orEmpty()
        return "$title|$year"
    }

    // ───────────── DIRECTORY PARSING / FETCHING ─────────────

    private fun Element.toDirEntry(origin: String, hint: Int?): DirEntry? {
        val link = selectFirst("td.fb-n > a") ?: return null
        val href = link.attr("href")
        if (href.isBlank()) return null

        val isFolder = selectFirst("td.fb-i > img")?.attr("alt")
            ?.equals("folder", true) == true

        if (!isFolder && !Patterns.video.containsMatchIn(href)) return null

        return DirEntry(
            name = link.text().trim(),
            href = href,
            url = toAbsoluteUrl(origin, href),
            isFolder = isFolder,
            date = selectFirst("td.fb-d")?.text()?.trim().orEmpty(),
            origin = origin,
            qualityHint = hint
        )
    }

    private fun parseDirectoryRows(doc: Document, origin: String, hint: Int?): List<DirEntry> =
        doc.select("tbody > tr:gt(1)").mapNotNull { it.toDirEntry(origin, hint) }

    private fun Document.imageLinks(): List<String> =
        select("td.fb-n > a").map { it.attr("href") }.filter { Patterns.image.containsMatchIn(it) }

    private fun choosePosterUrl(images: List<String>, origin: String): String? {
        val best = images.firstOrNull {
            it.contains("a_al_", true) || it.contains("a11", true) ||
                it.contains("poster", true) || it.contains("folder", true)
        } ?: images.firstOrNull()
        return best?.let { toAbsoluteUrl(origin, it) }
    }

    private suspend fun fetchDirectoryPage(
        url: String,
        hint: Int? = detectQuality(url),
        categoryName: String = "DEBUG"
    ): DirPage {
        try {
            val response = serverSemaphore.withPermit { app.get(url) }
            val doc = response.document
            val origin = originFromUrl(url)
            val rows = parseDirectoryRows(doc, origin, hint)
            val poster = choosePosterUrl(doc.imageLinks(), origin)

            remoteLog(
                """
                URL: $url
                HTTP: ${response.code}
                TITLE: ${doc.title()}
                ROWS: ${rows.size}
                FOLDERS: ${rows.count { it.isFolder }}
                VIDEOS: ${rows.count { it.isVideo }}
                NAMES: ${rows.joinToString(" | ") { it.name }}
                """.trimIndent(),
                categoryLogTag(categoryName, "FETCH")
            )

            return DirPage(rows, poster)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            remoteLog(
                """
                FETCH FAILED
                URL: $url
                ERROR TYPE: ${e::class.java.name}
                ERROR: ${e.message}
                """.trimIndent(),
                categoryLogTag(categoryName, "ERROR")
            )

            return DirPage(emptyList(), null)
        }
    }

    private suspend fun fetchDirectory(
        url: String,
        hint: Int? = detectQuality(url)
    ): List<DirEntry> = fetchDirectoryPage(url, hint).rows

    private suspend fun fetchAllChildren(
        folders: List<DirEntry>,
        categoryName: String = "DEBUG"
    ): List<DirEntry> = coroutineScope {
        folders.map { folder ->
            async {
                remoteLog(
                    "START | ${folder.name} | ${folder.url}",
                    categoryLogTag(categoryName, "EXPAND")
                )

                val page = fetchDirectoryPage(
                    folder.url,
                    folder.qualityHint,
                    categoryName
                )

                remoteLog(
                    "DONE | ${folder.name} | ROWS=${page.rows.size}",
                    categoryLogTag(categoryName, "EXPAND")
                )

                page.rows.map {
                    it.copy(posterOverride = it.posterOverride ?: page.poster)
                }
            }
        }.awaitAll().flatten()
    }

    private suspend fun fetchCategoryEntries(
        data: String,
        categoryName: String
    ): List<DirEntry> = coroutineScope {
        val urls = if (data == autoTvCategory) {
            listOf(tvSeriesRoot)
        } else {
            data.split("|").filter { it.isNotBlank() }
        }

        urls.map { url ->
            async {
                remoteLog(
                    "ROOT FETCH | $url",
                    categoryLogTag(categoryName, "FETCH")
                )

                val page = fetchDirectoryPage(url, categoryName = categoryName)
                val rows = page.rows.map {
                    it.copy(posterOverride = it.posterOverride ?: page.poster)
                }

                if (data == autoTvCategory) {
                    rows.filter { it.isFolder && it.name.startsWith("TV Series", true) }
                } else {
                    rows
                }
            }
        }.awaitAll().flatten()
    }

    private suspend fun buildCategoryGroups(
        data: String,
        categoryName: String,
        complete: Boolean
    ): List<List<DirEntry>> {
        val isForeignLanguage = data.contains(
            "$base7/Foreign Language Movies/",
            ignoreCase = true
        )
        val sourced = fetchCategoryEntries(data, categoryName)

        val foldersToExpand: List<DirEntry>
        val entriesToKeep: List<DirEntry>

        if (data == autoTvCategory) {
            foldersToExpand = if (complete) sourced else sourced.take(2)
            entriesToKeep = emptyList()
        } else if (isForeignLanguage) {
            val folders = sourced.filter { it.isFolder }
            foldersToExpand = if (complete) folders else folders.take(2)
            entriesToKeep = sourced.filter { !it.isFolder }
        } else {
            val yearFolders = sourced.filter {
                it.isFolder && Patterns.yearFolder.matches(it.name)
            }
            foldersToExpand = if (complete) {
                yearFolders
            } else {
                yearFolders.sortedByDescending {
                    Patterns.yearInName.find(it.name)?.value?.toIntOrNull() ?: 0
                }.take(2)
            }
            entriesToKeep = sourced.filterNot { it in yearFolders }
        }

        val allPosts = (
            entriesToKeep + fetchAllChildren(foldersToExpand, categoryName)
        ).distinctBy { it.url }

        // Expand collection directories, but never descend into each movie folder.
        val collectionEntries = if (complete) {
            allPosts
        } else {
            val collections = allPosts.filter {
                it.isFolder && it.name.contains("collection", true)
            }
            val limitedCollections = collections.take(2).toSet()
            allPosts.filterNot { it in collections && it !in limitedCollections }
        }

        return groupEntries(flattenCollectionFolders(collectionEntries))
            .sortedWith(
                compareBy<List<DirEntry>> { yearRank(groupYear(it)) }
                    .thenByDescending { groupDate(it) }
            )
    }

    private fun scheduleCategoryRefresh(data: String, categoryName: String) {
        synchronized(categoryRefreshJobs) {
            if (categoryRefreshJobs[data]?.isActive == true) return

            categoryRefreshJobs[data] = categoryBackgroundScope.launch {
                try {
                    remoteLog(
                        "BACKGROUND REFRESH START",
                        categoryLogTag(categoryName, "CACHE")
                    )
                    val groups = buildCategoryGroups(data, categoryName, complete = true)
                    categoryCache[data] = CachedCategory(
                        groups = groups,
                        at = System.currentTimeMillis(),
                        complete = true
                    )
                    remoteLog(
                        "BACKGROUND REFRESH DONE | GROUPS=${groups.size}",
                        categoryLogTag(categoryName, "CACHE")
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    remoteLog(
                        "BACKGROUND REFRESH FAILED | ${e.message}",
                        categoryLogTag(categoryName, "ERROR")
                    )
                } finally {
                    categoryRefreshJobs.remove(data)
                }
            }
        }
    }

    private suspend fun flattenCollectionFolders(entries: List<DirEntry>): List<DirEntry> =
        coroutineScope {
            entries.map { entry ->
                async {
                    if (entry.isFolder && entry.name.contains("collection", true)) {
                        val page = fetchDirectoryPage(entry.url)

                        page.rows
                            .filter { it.isFolder || it.isVideo }
                            .map { child ->
                                if (child.isFolder) {
                                    // Individual movie folders load their own poster when needed.
                                    child.copy(posterOverride = null)
                                } else {
                                    // Direct videos inherit the collection folder poster.
                                    child.copy(
                                        fromCollection = true,
                                        posterOverride = child.posterOverride ?: page.poster
                                    )
                                }
                            }
                            .ifEmpty { listOf(entry) }
                    } else {
                        listOf(entry)
                    }
                }
            }.awaitAll().flatten().distinctBy { it.url }
        }

    private fun groupEntries(entries: List<DirEntry>): List<List<DirEntry>> =
        entries
            .groupBy { if (isTvSeriesUrl(it.url)) "TV:${it.url}" else "MOVIE:${movieGroupKey(it)}" }
            .values
            .map { group -> group.distinctBy { it.url } }

    // ───────────── POSTERS ─────────────

    private suspend fun fetchLocalPoster(url: String): String? = tryOrDefault(null) {
        val folderUrl = if (isVideoUrl(url)) url.substringBeforeLast('/', url) + "/" else url
        val images = serverSemaphore.withPermit {
            app.get(folderUrl, cacheTime = 60).document.imageLinks()
        }
        choosePosterUrl(images, originFromUrl(folderUrl))
    }

    // ───────────── CATEGORY GROUPS (memory → live) ─────────────

    private suspend fun getCategoryGroups(
        data: String,
        categoryName: String
    ): List<List<DirEntry>> {
        val now = System.currentTimeMillis()
        val cached = categoryCache[data]

        if (cached != null) {
            // Serve cached results immediately; refresh stale or partial data separately.
            if (!cached.complete || now - cached.at >= categoryTtlMs) {
                scheduleCategoryRefresh(data, categoryName)
            }
            remoteLog(
                "CATEGORY CACHE HIT | GROUPS=${cached.groups.size} | COMPLETE=${cached.complete}",
                categoryLogTag(categoryName, "CACHE")
            )
            return cached.groups
        }

        // First visit: fetch the root and only a small number of folders needed
        // to produce an initial page. The full directory scan runs independently.
        remoteLog(
            "CATEGORY CACHE MISS | Building initial page",
            categoryLogTag(categoryName, "CACHE")
        )

        val initialGroups = buildCategoryGroups(data, categoryName, complete = false)
        categoryCache[data] = CachedCategory(
            groups = initialGroups,
            at = System.currentTimeMillis(),
            complete = false
        )
        scheduleCategoryRefresh(data, categoryName)
        return initialGroups
    }

    // ───────────── TMDB (only from load / info page) ─────────────

    private suspend fun fetchTmdbMetadata(
        cleanedName: String,
        isTv: Boolean,
        fullDetails: Boolean = false
    ): TmdbItem? {
        val year = yearFromName(cleanedName)
        val query = queryFromCleanTitle(cleanedName)
        if (query.isBlank()) return null

        val type = if (isTv) "tv" else "movie"
        val key = "$type|${query.lowercase()}|$year|$fullDetails"
        tmdbCache[key]?.let { return it }

        val result = tryOrDefault<TmdbItem?>(null) {
            val params = mutableMapOf(
                "api_key" to tmdbApiKey,
                "query" to query
            )
            if (!isTv && year != null) {
                params["primary_release_year"] = year
            }

            val candidates = app.get(
                "$tmdbApi/search/$type",
                params = params,
                timeout = 10,
                cacheTime = 60
            ).parsed<TmdbSearchResponse>().results.orEmpty()

            val match = candidates.firstOrNull { item ->
                val itemYear = yearFromDate(item.firstAirDate ?: item.releaseDate)
                year == null || itemYear?.toString() == year
            }
            val search = match ?: if (year == null) candidates.firstOrNull() else null

            if (fullDetails && search?.id != null) {
                app.get(
                    "$tmdbApi/$type/${search.id}",
                    params = mapOf(
                        "api_key" to tmdbApiKey,
                        "append_to_response" to "credits"
                    ),
                    cacheTime = 60
                ).parsed<TmdbItem>()
            } else {
                search
            }
        }

        result?.let { tmdbCache[key] = it }
        return result
    }

    // ───────────── CARD BUILDERS (no TMDB) ─────────────

    private suspend fun buildFolderCard(
        title: String,
        url: String,
        isTv: Boolean,
        poster: String? = null
    ): SearchResponse = coroutineScope {
        newAnimeSearchResponse(title, url, if (isTv) TvType.TvSeries else TvType.Movie) {
            this.posterUrl = qualityPoster(title, url) ?: poster
            addDubStatus(dubExist = hasDubMarker(title), subExist = hasSubMarker(title))
        }
    }

    private suspend fun buildGroupedMovieCard(items: List<DirEntry>): SearchResponse? =
        coroutineScope {
            if (items.isEmpty()) return@coroutineScope null

            val rawName = items.first().name
            val cleaned = cleanTitle(rawName)

            val variants = items.map {
                PlaybackVariant(
                    it.url,
                    detectQuality(it.name) ?: it.qualityHint ?: Qualities.Unknown.value
                )
            }.distinctBy { it.url }.sortedByDescending { it.quality }

            val fromCollection = items.any { it.fromCollection }

            // Do not fetch each movie folder just to paint the homepage poster.
            val poster = qualityPoster(
                items.joinToString(" ") { it.name },
                items.joinToString(" ") { it.url }
            ) ?: items.firstNotNullOfOrNull { it.posterOverride }

            newAnimeSearchResponse(
                cleaned,
                GroupedMovieData(
                    title = cleaned,
                    variants = variants,
                    fromCollection = fromCollection
                ).toJson(),
                TvType.Movie
            ) {
                this.posterUrl = poster
                addDubStatus(dubExist = hasDubMarker(rawName), subExist = hasSubMarker(rawName))
            }
        }

    private suspend fun buildSingleEntryCard(item: DirEntry): SearchResponse? {
        if (item.name.isBlank()) return null

        val cleaned = cleanTitle(item.name)

        if (item.isVideo) {
            return newMovieSearchResponse(cleaned, item.url, TvType.Movie) {
                this.posterUrl = qualityPoster(item.name, item.url) ?: item.posterOverride
            }
        }
        return buildFolderCard(item.name, item.url, isTvSeriesUrl(item.url), item.posterOverride)
    }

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
        val groups = getCategoryGroups(request.data, request.name)

        val start = (page.coerceAtLeast(1) - 1) * pageSize
        val pageGroups = groups.drop(start).take(pageSize)

        val home = pageGroups.map { async { buildCardForGroup(it) } }.awaitAll().filterNotNull()

        newHomePageResponse(request.name, home, start + pageGroups.size < groups.size)
    }

    // ───────────── SEARCH ─────────────

    private suspend fun searchOneServer(server: Server, query: String): List<DirEntry> =
        tryOrDefault(emptyList()) {
            val body = mapOf(
                "action" to "get",
                "search" to mapOf(
                    "href" to "/${server.id}/",
                    "pattern" to query,
                    "ignorecase" to true
                )
            ).toJson().toRequestBody("application/json".toMediaType())

            val origin = originFromUrl(server.base)
            val response = app.post("${server.base}/", requestBody = body).text

            AppUtils.parseJson<DirSearchResult>(response).search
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
        }

    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        val hits = searchServers
            .map { server -> async { searchOneServer(server, query) } }
            .awaitAll().flatten().distinctBy { it.url }

        groupEntries(flattenCollectionFolders(hits))
            .map { async { buildCardForGroup(it) } }
            .awaitAll().filterNotNull()
    }

    // ───────────── LOAD (TMDB enrichment) ─────────────

    private fun decodeGroupedData(data: String): GroupedMovieData? {
        if (!data.trimStart().startsWith("{")) return null
        return tryOrDefault<GroupedMovieData?>(null) {
            AppUtils.parseJson<GroupedMovieData>(data)
        }?.takeIf { it.variants.isNotEmpty() }
    }

    override suspend fun load(url: String): LoadResponse = coroutineScope {
        decodeGroupedData(url)?.let { return@coroutineScope loadGroupedMovie(url, it) }
        if (isVideoUrl(url)) return@coroutineScope loadVideoFile(url)
        loadFolder(url)
    }

    private suspend fun loadGroupedMovie(
        data: String,
        grouped: GroupedMovieData
    ): LoadResponse {
        val meta = fetchTmdbMetadata(grouped.title, false, fullDetails = true)
        val firstVideoUrl = grouped.variants.first().url
        val localPoster = fetchLocalPoster(firstVideoUrl)

        val poster = if (grouped.fromCollection) {
            meta.poster() ?: localPoster
        } else {
            localPoster ?: meta.poster()
        }

        val sourcePageUrl = firstVideoUrl.substringBeforeLast('/', firstVideoUrl) + "/"

        val qualities = grouped.variants
            .map { it.quality }
            .filter { it != Qualities.Unknown.value }
            .distinct()
            .sortedDescending()
            .map { qualityDisplayName(it) }

        return newMovieLoadResponse(
            grouped.title,
            sourcePageUrl,
            TvType.Movie,
            data
        ) {
            applyTmdbMetadata(meta, poster)
            this.tags = if (qualities.isNotEmpty()) listOf("Quality:") + qualities else emptyList()
        }
    }

    private suspend fun loadVideoFile(url: String): LoadResponse {
        val raw = displayNameFromUrl(url)
        val cleaned = cleanTitle(raw)

        val meta = fetchTmdbMetadata(cleaned, false, fullDetails = true)
        val localPoster = fetchLocalPoster(url)
        val poster = localPoster ?: meta.poster()

        val sourcePageUrl = url.substringBeforeLast('/', url) + "/"

        return newMovieLoadResponse(cleaned, sourcePageUrl, TvType.Movie, url) {
            applyTmdbMetadata(meta, poster)
        }
    }

    private suspend fun loadFolder(url: String): LoadResponse = coroutineScope {
        val rawName = displayNameFromUrl(url)
        val isTv = isTvSeriesUrl(url)
        val cleaned = cleanTitle(rawName)

        val pageTask = async { fetchDirectoryPage(url) }
        val metaTask = async { fetchTmdbMetadata(cleaned, isTv, fullDetails = true) }
        val page = pageTask.await()
        val meta = metaTask.await()

        val poster = page.poster ?: meta.poster()
        val rows = page.rows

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
        val directEpisodes = rows.filter { !it.isFolder && it.isVideo }
            .mapIndexed { index, row ->
                newEpisode(row.url) {
                    this.name = row.name
                    this.season = 1
                    this.episode = index + 1
                }
            }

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

        return newMovieLoadResponse(cleanTitle(raw), url, TvType.Movie, fileLink ?: url) {
            applyTmdbMetadata(meta, poster)
        }
    }

    private suspend fun fetchSeasonEpisodes(
        url: String,
        seasonNumber: Int
    ): List<Episode> =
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
        val grouped = decodeGroupedData(data)

        if (grouped != null) {
            for (variant in grouped.variants) {
                val videoUrl = if (isVideoUrl(variant.url)) {
                    variant.url
                } else {
                    fetchDirectory(variant.url).firstOrNull { it.isVideo }?.url
                } ?: continue

                val quality = variant.quality.takeIf { it != Qualities.Unknown.value }
                    ?: detectQuality(videoUrl)
                    ?: Qualities.Unknown.value

                emitVideoLink(callback, this.name, videoUrl, quality)
            }
            return true
        }

        val raw = displayNameFromUrl(data)
        emitVideoLink(
            callback,
            cleanTitle(raw),
            data,
            detectQuality(raw) ?: Qualities.Unknown.value
        )
        return true
    }
}
