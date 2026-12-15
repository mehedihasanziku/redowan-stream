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
import java.util.Calendar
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

private data class CachedCategory(
    val groups: List<List<DirEntry>>,
    val at: Long
)

private data class CategoryWalk(
    val yearFolders: List<DirEntry>,
    val ordinaryFolders: List<DirEntry>,
    val directPosts: List<DirEntry>,
    val processedYears: Int = 0,
    val groups: List<List<DirEntry>> = emptyList(),
    val ordinaryProcessed: Boolean = false,
    val completed: Boolean = false,
    val at: Long = System.currentTimeMillis()
)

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
        Regex("""\s*[\(\[]\((?:19|20)\d{2})[\)\]].*$""") to " | Y:$1",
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
    for ((regex, replacement) in Patterns.titleRules) {
        out = out.replace(regex, replacement)
    }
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
    tryOrDefault(value) {
        URLDecoder.decode(value, StandardCharsets.UTF_8.toString())
    }

private fun displayNameFromUrl(url: String) =
    urlDecode(url.trimEnd('/').substringAfterLast('/'))

private fun detectQuality(text: String): Int? {
    val value = Patterns.quality.find(urlDecode(text))?.value?.lowercase() ?: return null
    return if (value == "4k") Qualities.P2160.value
    else value.removeSuffix("p").toIntOrNull()
}

private fun qualityDisplayName(quality: Int): String =
    Qualities.getStringByIntFull(quality)

private fun yearFromDate(date: String?): Int? =
    date?.substringBefore("-")?.toIntOrNull()

private fun yearFromName(cleaned: String): String? =
    Regex("""Y:((?:19|20)\d{2})""").find(cleaned)?.groupValues?.getOrNull(1)

private fun queryFromCleanTitle(cleaned: String): String =
    cleaned.replace(
        Regex("""\s*\|?\s*Y:(?:19|20)\d{2}\s*$"""),
        ""
    ).trim()

private val currentYear: Int =
    Calendar.getInstance().get(Calendar.YEAR)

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

private fun TmdbItem?.poster() =
    this?.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }

private fun TmdbItem?.backdrop() =
    this?.backdropPath?.let { "https://image.tmdb.org/t/p/w1280$it" }

private fun TmdbItem?.actors() = this?.credits?.cast?.take(3)?.map {
    Actor(
        it.name ?: "",
        it.profilePath?.let { path ->
            "https://image.tmdb.org/t/p/w500$path"
        }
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

    override val supportedTypes =
        setOf(TvType.Movie, TvType.AnimeMovie, TvType.TvSeries)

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
    private val categoryWalkCache = ConcurrentHashMap<String, CategoryWalk>()
    private val categoryTtlMs = 30 * 60 * 1000L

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

    private fun isVideoUrl(url: String) =
        Patterns.video.containsMatchIn(url)

    private fun isTvSeriesUrl(url: String) = urlDecode(url).let { decoded ->
        tvSeriesKeywords.any { decoded.contains(it, true) }
    }

    private fun movieGroupKey(entry: DirEntry): String {
        val cleaned = cleanTitle(entry.name)
        val title = queryFromCleanTitle(cleaned)
            .lowercase()
            .replace(Patterns.nonAlnum, "")
        val year = yearFromName(cleaned).orEmpty()
        return "$title|$year"
    }

    private fun groupKey(group: List<DirEntry>): String {
        val first = group.firstOrNull() ?: return ""
        return if (isTvSeriesUrl(first.url)) {
            "TV:${first.url}"
        } else {
            "MOVIE:${movieGroupKey(first)}"
        }
    }

    private fun mergeGroups(
        existing: List<List<DirEntry>>,
        added: List<List<DirEntry>>
    ): List<List<DirEntry>> {
        val result = existing.toMutableList()
        val known = result.mapTo(mutableSetOf()) { groupKey(it) }

        added.forEach { group ->
            val key = groupKey(group)
            if (key !in known) {
                result.add(group)
                known.add(key)
            }
        }

        return result
    }

    private fun sortGroups(groups: List<List<DirEntry>>): List<List<DirEntry>> =
        groups.sortedWith(
            compareBy<List<DirEntry>> { yearRank(groupYear(it)) }
                .thenByDescending { groupDate(it) }
        )

    // ───────────── DIRECTORY PARSING / FETCHING ─────────────

    private fun Element.toDirEntry(origin: String, hint: Int?): DirEntry? {
        val link = selectFirst("td.fb-n > a") ?: return null
        val href = link.attr("href")
        if (href.isBlank()) return null

        val isFolder = selectFirst("td.fb-i > img")
            ?.attr("alt")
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

    private fun parseDirectoryRows(
        doc: Document,
        origin: String,
        hint: Int?
    ): List<DirEntry> =
        doc.select("tbody > tr:gt(1)").mapNotNull {
            it.toDirEntry(origin, hint)
        }

    private fun Document.imageLinks(): List<String> =
        select("td.fb-n > a")
            .map { it.attr("href") }
            .filter { Patterns.image.containsMatchIn(it) }

    private fun choosePosterUrl(
        images: List<String>,
        origin: String
    ): String? {
        val best = images.firstOrNull {
            it.contains("a_al_", true) ||
                it.contains("a11", true) ||
                it.contains("poster", true) ||
                it.contains("folder", true)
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
    ): List<DirEntry> =
        fetchDirectoryPage(url, hint).rows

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
                    it.copy(
                        posterOverride = it.posterOverride ?: page.poster
                    )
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
    ): List<DirEntry> = coroutineScope {
        if (data == autoTvCategory) {
            fetchAllTvSeriesFolders(categoryName)
        } else {
            data.split("|")
                .filter { it.isNotBlank() }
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
                            it.copy(
                                posterOverride = it.posterOverride ?: page.poster
                            )
                        }
                    }
                }
                .awaitAll()
                .flatten()
        }
    }

    private suspend fun flattenCollectionFolders(
        entries: List<DirEntry>
    ): List<DirEntry> = coroutineScope {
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

    private fun groupEntries(
        entries: List<DirEntry>
    ): List<List<DirEntry>> =
        entries
            .groupBy {
                if (isTvSeriesUrl(it.url)) {
                    "TV:${it.url}"
                } else {
                    "MOVIE:${movieGroupKey(it)}"
                }
            }
            .values
            .map { group ->
                group.distinctBy { it.url }
            }

    // ───────────── POSTERS ─────────────

    private suspend fun fetchLocalPoster(url: String): String? =
        tryOrDefault(null) {
            val folderUrl = if (isVideoUrl(url)) {
                url.substringBeforeLast('/', url) + "/"
            } else {
                url
            }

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
    ): List<List<DirEntry>> {

        val isForeignLanguage = data.contains(
            "$base7/Foreign Language Movies/",
            ignoreCase = true
        )

        val now = System.currentTimeMillis()

        // Completed category cache.
        categoryCache[data]?.let { cached ->
            if (now - cached.at < categoryTtlMs) {
                remoteLog(
                    "CATEGORY CACHE HIT | GROUPS=${cached.groups.size}",
                    categoryLogTag(categoryName, "CACHE")
                )
                return cached.groups
            } else {
                categoryCache.remove(data)
                categoryWalkCache.remove(data)
            }
        }

        // Foreign Language retains its original full-expansion behavior.
        if (isForeignLanguage) {
            remoteLog(
                "CATEGORY CACHE MISS | Starting Foreign Language inspection",
                categoryLogTag(categoryName, "CACHE")
            )

            val sourced = fetchCategoryEntries(data, categoryName)

            val allPosts = (
                sourced.filter { !it.isFolder } +
                    fetchAllChildren(
                        sourced.filter { it.isFolder },
                        categoryName
                    )
                ).distinctBy { it.url }

            val groups = sortGroups(
                groupEntries(flattenCollectionFolders(allPosts))
            )

            categoryCache[data] = CachedCategory(groups, now)

            remoteLog(
                "FINAL GROUPS | ${groups.size}",
                categoryLogTag(categoryName, "RESULT")
            )

            return groups
        }

        // Restore or initialize progressive category state.
        var walk = categoryWalkCache[data]

        if (walk == null || now - walk.at >= categoryTtlMs) {
            remoteLog(
                "CATEGORY CACHE MISS | Starting progressive inspection",
                categoryLogTag(categoryName, "CACHE")
            )

            val sourced = fetchCategoryEntries(data, categoryName)

            val yearFolders = sourced
                .filter {
                    it.isFolder && Patterns.yearFolder.matches(it.name)
                }
                .sortedByDescending {
                    Patterns.yearInName.find(it.name)
                        ?.value
                        ?.toIntOrNull() ?: 0
                }

            val ordinaryFolders = sourced.filter {
                it.isFolder && !Patterns.yearFolder.matches(it.name)
            }

            val directPosts = sourced.filter {
                !it.isFolder
            }

            walk = CategoryWalk(
                yearFolders = yearFolders,
                ordinaryFolders = ordinaryFolders,
                directPosts = directPosts,
                at = now
            )

            categoryWalkCache[data] = walk

            remoteLog(
                """
                CATEGORY INITIALIZED
                TOTAL: ${sourced.size}
                YEAR FOLDERS: ${yearFolders.size}
                ORDINARY FOLDERS: ${ordinaryFolders.size}
                DIRECT FILES: ${directPosts.size}
                YEARS: ${yearFolders.joinToString(" | ") { it.name }}
                """.trimIndent(),
                categoryLogTag(categoryName, "INIT")
            )
        }

        if (walk.completed) {
            return walk.groups
        }

        // Each page requests enough groups to fill that page.
        val requestedGroups = page.coerceAtLeast(1) * pageSize

        // Process year folders progressively, newest first.
        while (
            walk.processedYears < walk.yearFolders.size &&
            walk.groups.size < requestedGroups
        ) {
            val folder = walk.yearFolders[walk.processedYears]

            remoteLog(
                "YEAR START | ${folder.name} | ${folder.url}",
                categoryLogTag(categoryName, "YEAR")
            )

            val pageResult = fetchDirectoryPage(
                folder.url,
                folder.qualityHint,
                categoryName
            )

            val children = pageResult.rows.map {
                it.copy(
                    posterOverride = it.posterOverride ?: pageResult.poster
                )
            }

            val yearGroups = sortGroups(
                groupEntries(
                    flattenCollectionFolders(children)
                )
            )

            walk = walk.copy(
                processedYears = walk.processedYears + 1,
                groups = mergeGroups(walk.groups, yearGroups)
            )

            categoryWalkCache[data] = walk

            remoteLog(
                "YEAR DONE | ${folder.name} | ENTRIES=${children.size} | GROUPS=${walk.groups.size}",
                categoryLogTag(categoryName, "YEAR")
            )
        }

        // After all year folders, process ordinary folders.
        if (
            walk.processedYears >= walk.yearFolders.size &&
            !walk.ordinaryProcessed
        ) {
            remoteLog(
                "ORDINARY FOLDERS START | COUNT=${walk.ordinaryFolders.size}",
                categoryLogTag(categoryName, "ORDINARY")
            )

            val ordinaryEntries = fetchAllChildren(
                walk.ordinaryFolders,
                categoryName
            )

            val ordinaryGroups = sortGroups(
                groupEntries(
                    flattenCollectionFolders(ordinaryEntries)
                )
            )

            walk = walk.copy(
                groups = mergeGroups(walk.groups, ordinaryGroups),
                ordinaryProcessed = true
            )

            categoryWalkCache[data] = walk

            remoteLog(
                "ORDINARY FOLDERS DONE | ENTRIES=${ordinaryEntries.size} | GROUPS=${walk.groups.size}",
                categoryLogTag(categoryName, "ORDINARY")
            )
        }

        // Direct files and collection folders are added last.
        if (
            walk.processedYears >= walk.yearFolders.size &&
            walk.ordinaryProcessed &&
            !walk.completed
        ) {
            val directGroups = groupEntries(
                flattenCollectionFolders(walk.directPosts)
            )

            walk = walk.copy(
                groups = mergeGroups(walk.groups, directGroups),
                completed = true
            )

            categoryWalkCache[data] = walk

            categoryCache[data] = CachedCategory(
                walk.groups,
                now
            )

            remoteLog(
                "CATEGORY COMPLETE | GROUPS=${walk.groups.size}",
                categoryLogTag(categoryName, "RESULT")
            )
        }

        return walk.groups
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
                val itemYear = yearFromDate(
                    item.firstAirDate ?: item.releaseDate
                )
                year == null || itemYear?.toString() == year
            }

            val search = match ?: if (year == null) {
                candidates.firstOrNull()
            } else {
                null
            }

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

        result?.let {
            tmdbCache[key] = it
        }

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

        newAnimeSearchResponse(
            title,
            url,
            if (isTv) TvType.TvSeries else TvType.Movie
        ) {
            this.posterUrl = resolvedPoster
            addDubStatus(
                dubExist = hasDubMarker(title),
                subExist = hasSubMarker(title)
            )
        }
    }

    private suspend fun buildGroupedMovieCard(
        items: List<DirEntry>
    ): SearchResponse? = coroutineScope {
        if (items.isEmpty()) return@coroutineScope null

        val rawName = items.first().name
        val cleaned = cleanTitle(rawName)

        val variants = items.map {
            PlaybackVariant(
                it.url,
                detectQuality(it.name)
                    ?: it.qualityHint
                    ?: Qualities.Unknown.value
            )
        }
            .distinctBy { it.url }
            .sortedByDescending { it.quality }

        val fromCollection = items.any { it.fromCollection }

        val poster = items.firstNotNullOfOrNull {
            it.posterOverride
        } ?: fetchLocalPoster(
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
            addDubStatus(
                dubExist = hasDubMarker(rawName),
                subExist = hasSubMarker(rawName)
            )
        }
    }

    private suspend fun buildSingleEntryCard(
        item: DirEntry
    ): SearchResponse? {
        if (item.name.isBlank()) return null

        val cleaned = cleanTitle(item.name)

        if (item.isVideo) {
            return newMovieSearchResponse(
                cleaned,
                item.url,
                TvType.Movie
            ) {
                this.posterUrl = item.posterOverride
            }
        }

        return buildFolderCard(
            item.name,
            item.url,
            isTvSeriesUrl(item.url),
            item.posterOverride
        )
    }

    private suspend fun buildCardForGroup(
        group: List<DirEntry>
    ): SearchResponse? {
        val first = group.first()

        return if (isTvSeriesUrl(first.url)) {
            buildSingleEntryCard(first)
        } else {
            buildGroupedMovieCard(group)
        }
    }

    // ───────────── MAIN PAGE ─────────────

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse = coroutineScope {

        val groups = getCategoryGroups(
            request.data,
            request.name,
            page
        )

        val start = (page.coerceAtLeast(1) - 1) * pageSize
        val pageGroups = groups.drop(start).take(pageSize)

        val home = pageGroups
            .map { async { buildCardForGroup(it) } }
            .awaitAll()
            .filterNotNull()

        val hasMore = start + pageGroups.size < groups.size ||
            categoryWalkCache[request.data]?.completed == false

        newHomePageResponse(
            request.name,
            home,
            hasMore
        )
    }

    // ───────────── SEARCH ─────────────

    private suspend fun searchOneServer(
        server: Server,
        query: String
    ): List<DirEntry> =
        tryOrDefault(emptyList()) {
            val body = mapOf(
                "action" to "get",
                "search" to mapOf(
                    "href" to "/${server.id}/",
                    "pattern" to query,
                    "ignorecase" to true
                )
            ).toJson().toRequestBody(
                "application/json".toMediaType()
            )

            val origin = originFromUrl(server.base)

            val response = app.post(
                "${server.base}/",
                requestBody = body
            ).text

            AppUtils.parseJson<DirSearchResult>(response)
                .search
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

    override suspend fun search(
        query: String
    ): List<SearchResponse> = coroutineScope {
        val hits = searchServers
            .map { server ->
                async { searchOneServer(server, query) }
            }
            .awaitAll()
            .flatten()
            .distinctBy { it.url }

        groupEntries(
            flattenCollectionFolders(hits)
        )
            .map { async { buildCardForGroup(it) } }
            .awaitAll()
            .filterNotNull()
    }

    // ───────────── LOAD (TMDB enrichment) ─────────────

    private fun decodeGroupedData(
        data: String
    ): GroupedMovieData? {
        if (!data.trimStart().startsWith("{")) return null

        return tryOrDefault<GroupedMovieData?>(null) {
            AppUtils.parseJson<GroupedMovieData>(data)
        }?.takeIf {
            it.variants.isNotEmpty()
        }
    }

    override suspend fun load(
        url: String
    ): LoadResponse = coroutineScope {
        decodeGroupedData(url)?.let {
            return@coroutineScope loadGroupedMovie(url, it)
        }

        if (isVideoUrl(url)) {
            return@coroutineScope loadVideoFile(url)
        }

        loadFolder(url)
    }

    private suspend fun loadGroupedMovie(
        data: String,
        grouped: GroupedMovieData
    ): LoadResponse {
        val meta = fetchTmdbMetadata(
            grouped.title,
            false,
            fullDetails = true
        )

        val firstVideoUrl = grouped.variants.first().url
        val localPoster = fetchLocalPoster(firstVideoUrl)

        val poster = if (grouped.fromCollection) {
            meta.poster() ?: localPoster
        } else {
            localPoster ?: meta.poster()
        }

        val sourcePageUrl =
            firstVideoUrl.substringBeforeLast('/', firstVideoUrl) + "/"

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

            this.tags = if (qualities.isNotEmpty()) {
                listOf("Quality:") + qualities
            } else {
                emptyList()
            }
        }
    }

    private suspend fun loadVideoFile(
        url: String
    ): LoadResponse {
        val raw = displayNameFromUrl(url)
        val cleaned = cleanTitle(raw)

        val meta = fetchTmdbMetadata(
            cleaned,
            false,
            fullDetails = true
        )

        val localPoster = fetchLocalPoster(url)
        val poster = localPoster ?: meta.poster()

        val sourcePageUrl =
            url.substringBeforeLast('/', url) + "/"

        return newMovieLoadResponse(
            cleaned,
            sourcePageUrl,
            TvType.Movie,
            url
        ) {
            applyTmdbMetadata(meta, poster)
        }
    }

    private suspend fun loadFolder(
        url: String
    ): LoadResponse = coroutineScope {
        val rawName = displayNameFromUrl(url)
        val isTv = isTvSeriesUrl(url)
        val cleaned = cleanTitle(rawName)

        val pageTask = async {
            fetchDirectoryPage(url)
        }

        val metaTask = async {
            fetchTmdbMetadata(
                cleaned,
                isTv,
                fullDetails = true
            )
        }

        val page = pageTask.await()
        val meta = metaTask.await()

        val poster = page.poster ?: meta.poster()
        val rows = page.rows

        if (isTv) {
            loadTvSeries(url, rawName, rows, meta, poster)
        } else {
            loadMovieFolder(url, rawName, rows, meta, poster)
        }
    }

    private suspend fun loadTvSeries(
        url: String,
        rawName: String,
        rows: List<DirEntry>,
        meta: TmdbItem?,
        poster: String?
    ): LoadResponse = coroutineScope {

        val directEpisodes = rows
            .filter { !it.isFolder && it.isVideo }
            .mapIndexed { index, row ->
                newEpisode(row.url) {
                    this.name = row.name
                    this.season = 1
                    this.episode = index + 1
                }
            }

        val seasonEpisodes = rows
            .filter { it.isFolder }
            .mapIndexed { index, folder ->
                async {
                    val explicitSeason = Patterns.season
                        .find(folder.name)
                        ?.groupValues
                        ?.getOrNull(1)
                        ?.toIntOrNull()

                    fetchSeasonEpisodes(
                        folder.url,
                        explicitSeason ?: (index + 1)
                    )
                }
            }
            .awaitAll()
            .flatten()

        newTvSeriesLoadResponse(
            rawName,
            url,
            TvType.TvSeries,
            (directEpisodes + seasonEpisodes)
                .distinctBy { it.data }
                .toMutableList()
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
        val fileLink = rows.firstOrNull {
            it.isVideo
        }?.url

        val raw = fileLink?.let {
            displayNameFromUrl(it)
        } ?: rawName

        return newMovieLoadResponse(
            cleanTitle(raw),
            url,
            TvType.Movie,
            fileLink ?: url
        ) {
            applyTmdbMetadata(meta, poster)
        }
    }

    private suspend fun fetchSeasonEpisodes(
        url: String,
        seasonNumber: Int
    ): List<Episode> =
        fetchDirectory(url)
            .filter { it.isVideo }
            .mapIndexed { index, row ->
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
            newExtractorLink(
                this.name,
                displayName,
                url = url,
                type = ExtractorLinkType.VIDEO
            ) {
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
                    fetchDirectory(variant.url)
                        .firstOrNull { it.isVideo }
                        ?.url
                } ?: continue

                val quality = variant.quality
                    .takeIf { it != Qualities.Unknown.value }
                    ?: detectQuality(videoUrl)
                    ?: Qualities.Unknown.value

                emitVideoLink(
                    callback,
                    this.name,
                    videoUrl,
                    quality
                )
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
