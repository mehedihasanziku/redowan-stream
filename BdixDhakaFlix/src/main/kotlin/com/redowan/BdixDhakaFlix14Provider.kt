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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

private const val INDEX_URL =
    "https://dev-cwv-vitals.pantheonsite.io/wp-content/plugins/cooldude/dhakaflix-cache.php"

private const val INDEX_COOKIE = "Deterrence-Bypass=1"
private const val DEBUG = true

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
        Regex("""\s*[\[(].*?[\])].*""") to "",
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

private fun entryYear(entry: DirEntry): Int? {
    yearFromName(cleanTitle(entry.name))?.toIntOrNull()?.let { return it }

    Patterns.yearInName.find(urlDecode(entry.name))
        ?.value?.toIntOrNull()?.let { return it }

    Patterns.yearInName.find(urlDecode(entry.url))
        ?.value?.toIntOrNull()?.let { return it }

    return null
}

private fun groupYear(group: List<DirEntry>): Int? =
    group.firstNotNullOfOrNull { entryYear(it) }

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
    private val pageSize = 20
    private val maxHitsPerServer = 40

    private val searchServers = listOf(
        Server(base14, "DHAKA-FLIX-14"),
        Server(base7, "DHAKA-FLIX-7"),
        Server("$base12/DHAKA-FLIX-12", "DHAKA-FLIX-12")
    )

    private val tmdbCache = ConcurrentHashMap<String, TmdbItem>()

    private val categoryCache = ConcurrentHashMap<String, CachedCategory>()
    private val categoryTtlMs = 30 * 60 * 1000L

    private data class CachedCategory(
        val mutex: Mutex = Mutex(),
        var at: Long = System.currentTimeMillis(),
        var initialized: Boolean = false,
        var yearFolders: List<DirEntry> = emptyList(),
        var nextYearIndex: Int = 0,
        var entries: MutableList<DirEntry> = mutableListOf(),
        var groups: List<List<DirEntry>> = emptyList(),
        var hasMore: Boolean = true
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

    // Group by normalized title without forcing unknown-year entries
    // into separate groups from entries that have a known year.
    private fun movieGroupTitle(entry: DirEntry): String {
        val cleaned = cleanTitle(entry.name)
        return queryFromCleanTitle(cleaned)
            .lowercase()
            .replace(Patterns.nonAlnum, "")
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
            val response = app.get(url)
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
                    folder.qualityHint ?: detectQuality(folder.url),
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

    private suspend fun fetchAllTvSeriesFolders(
        categoryName: String
    ): List<DirEntry> =
        fetchAllChildren(
            fetchDirectory(tvSeriesRoot).filter {
                it.isFolder && it.name.startsWith("TV Series", true)
            },
            categoryName
        )

    private suspend fun fetchCategoryEntries(
        data: String,
        categoryName: String
    ): List<DirEntry> =
        coroutineScope {
            if (data == autoTvCategory) {
                fetchAllTvSeriesFolders(categoryName)
            } else {
                data.split("|").filter { it.isNotBlank() }
                    .map { url ->
                        async {
                            remoteLog(
                                "ROOT FETCH | $url",
                                categoryLogTag(categoryName, "FETCH")
                            )

                            val page = fetchDirectoryPage(
                                url,
                                categoryName = categoryName
                            )

                            remoteLog(
                                """
                                ROOT RESULT
                                URL: $url
                                ROWS: ${page.rows.size}
                                FOLDERS: ${page.rows.count { it.isFolder }}
                                YEAR FOLDERS: ${
                                    page.rows.filter {
                                        it.isFolder && Patterns.yearFolder.matches(it.name)
                                    }.joinToString(" | ") { it.name }
                                }
                                OTHER FOLDERS: ${
                                    page.rows.filter {
                                        it.isFolder && !Patterns.yearFolder.matches(it.name)
                                    }.joinToString(" | ") { it.name }
                                }
                                """.trimIndent(),
                                categoryLogTag(categoryName, "FETCH")
                            )

                            page.rows.map {
                                it.copy(posterOverride = it.posterOverride ?: page.poster)
                            }
                        }
                    }
                    .awaitAll()
                    .flatten()
            }
        }

    private suspend fun flattenCollectionFolders(entries: List<DirEntry>): List<DirEntry> =
        coroutineScope {
            entries.map { entry ->
                async {
                    if (entry.isFolder && entry.name.contains("collection", true)) {
                        val page = fetchDirectoryPage(entry.url)
                        page.rows
                            .filter { !it.isFolder && it.isVideo }
                            .map {
                                it.copy(
                                    fromCollection = true,
                                    posterOverride = it.posterOverride ?: page.poster
                                )
                            }
                            .ifEmpty { listOf(entry) }
                    } else {
                        listOf(entry)
                    }
                }
            }.awaitAll().flatten().distinctBy { it.url }
        }

    private fun groupEntries(entries: List<DirEntry>): List<List<DirEntry>> {
        val result = mutableListOf<List<DirEntry>>()

        // Keep TV entries separate, as before.
        entries.filter { isTvSeriesUrl(it.url) }
            .groupBy { it.url }
            .values
            .forEach { result += it.distinctBy { entry -> entry.url } }

        // Group movie entries by normalized title first.
        val movieBuckets = entries
            .filterNot { isTvSeriesUrl(it.url) }
            .groupBy { movieGroupTitle(it) }

        for ((_, bucket) in movieBuckets) {
            val yearGroups = bucket
                .filter { entryYear(it) != null }
                .groupBy { entryYear(it)!! }

            val unknownYear = bucket.filter { entryYear(it) == null }

            when (yearGroups.size) {
                0 -> {
                    result += bucket.distinctBy { it.url }
                }

                1 -> {
                    // One known year: merge unknown-year entries into it.
                    result += (
                        yearGroups.values.first() + unknownYear
                    ).distinctBy { it.url }
                }

                else -> {
                    // Multiple known years: keep each release separate.
                    yearGroups.values.forEach {
                        result += it.distinctBy { entry -> entry.url }
                    }

                    // Do not guess which release unknown-year entries belong to.
                    if (unknownYear.isNotEmpty()) {
                        result += unknownYear.distinctBy { it.url }
                    }
                }
            }
        }

        return result
    }

    private fun sortGroups(groups: List<List<DirEntry>>): List<List<DirEntry>> =
        groups.sortedWith(
            compareByDescending<List<DirEntry>> { groupYear(it) ?: Int.MIN_VALUE }
                .thenByDescending { groupDate(it) }
        )

    // ───────────── POSTERS ─────────────

    private suspend fun fetchLocalPoster(url: String): String? = tryOrDefault(null) {
        val folderUrl = if (isVideoUrl(url)) url.substringBeforeLast('/', url) + "/" else url
        choosePosterUrl(
            app.get(folderUrl, cacheTime = 60).document.imageLinks(),
            originFromUrl(folderUrl)
        )
    }

    // ───────────── CATEGORY GROUPS (PROGRESSIVE YEAR LOADING) ─────────────

    private suspend fun getCategoryGroups(
        data: String,
        categoryName: String,
        page: Int
    ): Pair<List<List<DirEntry>>, Boolean> {
        val isForeignLanguage = data.contains(
            "$base7/Foreign Language Movies/",
            ignoreCase = true
        )

        val now = System.currentTimeMillis()

        val state = categoryCache.compute(data) { _, old ->
            if (old == null || now - old.at >= categoryTtlMs) {
                CachedCategory()
            } else {
                old
            }
        }!!

        return state.mutex.withLock {
            val targetGroups = page.coerceAtLeast(1) * pageSize

            if (!state.initialized) {
                remoteLog(
                    "CATEGORY CACHE MISS | Starting live inspection",
                    categoryLogTag(categoryName, "CACHE")
                )

                val sourced = fetchCategoryEntries(data, categoryName)

                remoteLog(
                    """
                    PARTITION RESULT
                    TOTAL: ${sourced.size}
                    YEAR FOLDERS: ${
                        sourced.count {
                            it.isFolder && Patterns.yearFolder.matches(it.name)
                        }
                    }
                    DIRECT POSTS: ${
                        sourced.count {
                            !(it.isFolder && Patterns.yearFolder.matches(it.name))
                        }
                    }
                    YEARS: ${
                        sourced.filter {
                            it.isFolder && Patterns.yearFolder.matches(it.name)
                        }.joinToString(" | ") { it.name }
                    }
                    """.trimIndent(),
                    categoryLogTag(categoryName, "PARTITION")
                )

                if (isForeignLanguage) {
                    // Preserve existing Foreign Language Movies behavior:
                    // expand every folder.
                    val folders = sourced.filter { it.isFolder }
                    val directPosts = sourced.filter { !it.isFolder }

                    val allPosts = (
                        directPosts + fetchAllChildren(folders, categoryName)
                    ).distinctBy { it.url }

                    state.entries = flattenCollectionFolders(allPosts).toMutableList()
                    state.groups = sortGroups(groupEntries(state.entries))
                    state.hasMore = false
                } else if (data == autoTvCategory) {
                    state.entries = flattenCollectionFolders(sourced).toMutableList()
                    state.groups = sortGroups(groupEntries(state.entries))
                    state.hasMore = false
                } else {
                    val (yearFolders, directPosts) = sourced.partition {
                        it.isFolder && Patterns.yearFolder.matches(it.name)
                    }

                    state.yearFolders = yearFolders.sortedByDescending {
                        Patterns.yearInName.find(it.name)?.value?.toIntOrNull()
                            ?: it.name.filter { char -> char.isDigit() }.toIntOrNull()
                            ?: 0
                    }

                    // Direct files and ordinary folders are retained.
                    // Collection folders are expanded so their files can be
                    // included in the same release-year sorting.
                    state.entries = flattenCollectionFolders(directPosts)
                        .distinctBy { it.url }
                        .toMutableList()

                    state.groups = sortGroups(groupEntries(state.entries))
                    state.hasMore = state.yearFolders.isNotEmpty()

                    remoteLog(
                        """
                        PROGRESSIVE INITIALIZED
                        YEAR FOLDERS: ${state.yearFolders.size}
                        TAIL ENTRIES: ${state.entries.size}
                        YEARS: ${state.yearFolders.joinToString(" | ") { it.name }}
                        """.trimIndent(),
                        categoryLogTag(categoryName, "PROGRESS")
                    )
                }

                state.initialized = true
                state.at = now
            } else {
                remoteLog(
                    "CATEGORY CACHE HIT | GROUPS=${state.groups.size} | NEXT YEAR=${state.nextYearIndex}",
                    categoryLogTag(categoryName, "CACHE")
                )
            }

            // Expand one year folder at a time until this page can be filled.
            while (
                state.nextYearIndex < state.yearFolders.size &&
                state.groups.size < targetGroups
            ) {
                val folder = state.yearFolders[state.nextYearIndex]

                remoteLog(
                    "START YEAR ${state.nextYearIndex + 1}/${state.yearFolders.size} | ${folder.name}",
                    categoryLogTag(categoryName, "EXPAND")
                )

                val pageResult = fetchDirectoryPage(
                    folder.url,
                    folder.qualityHint ?: detectQuality(folder.url),
                    categoryName
                )

                val children = pageResult.rows.map {
                    it.copy(posterOverride = it.posterOverride ?: pageResult.poster)
                }

                val expanded = flattenCollectionFolders(children)

                state.entries = (state.entries + expanded)
                    .distinctBy { it.url }
                    .toMutableList()

                state.nextYearIndex++
                state.groups = sortGroups(groupEntries(state.entries))
                state.hasMore = state.nextYearIndex < state.yearFolders.size

                remoteLog(
                    """
                    DONE YEAR | ${folder.name}
                    ROWS: ${pageResult.rows.size}
                    EXPANDED ENTRIES: ${expanded.size}
                    TOTAL ENTRIES: ${state.entries.size}
                    TOTAL GROUPS: ${state.groups.size}
                    NEXT YEAR INDEX: ${state.nextYearIndex}
                    """.trimIndent(),
                    categoryLogTag(categoryName, "EXPAND")
                )
            }

            state.hasMore = state.nextYearIndex < state.yearFolders.size

            remoteLog(
                """
                PROGRESS RESULT
                GROUPS: ${state.groups.size}
                PROCESSED YEARS: ${state.nextYearIndex}
                TOTAL YEARS: ${state.yearFolders.size}
                HAS MORE: ${state.hasMore}
                """.trimIndent(),
                categoryLogTag(categoryName, "RESULT")
            )

            state.groups to state.hasMore
        }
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
        val resolvedPoster = poster ?: fetchLocalPoster(url)
        newAnimeSearchResponse(title, url, if (isTv) TvType.TvSeries else TvType.Movie) {
            this.posterUrl = resolvedPoster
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

            val poster = items.firstNotNullOfOrNull { it.posterOverride }
                ?: fetchLocalPoster(
                    variants.firstOrNull { !isVideoUrl(it.url) }?.url
                        ?: variants.first().url
                )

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
                this.posterUrl = item.posterOverride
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
        val (groups, hasMoreGroups) = getCategoryGroups(
            request.data,
            request.name,
            page
        )

        val start = (page.coerceAtLeast(1) - 1) * pageSize
        val pageGroups = groups.drop(start).take(pageSize)

        val home = pageGroups.map { async { buildCardForGroup(it) } }
            .awaitAll()
            .filterNotNull()

        val hasNext = hasMoreGroups || start + pageGroups.size < groups.size

        newHomePageResponse(request.name, home, hasNext)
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
