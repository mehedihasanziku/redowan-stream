package com.redowanNewziku

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDubStatus
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.*

data class TmdbSearchResponse(val results: List<TmdbItem>?)
data class TmdbItem(
    val id: Int?,
    @JsonProperty("poster_path") val posterPath: String?,
    @JsonProperty("backdrop_path") val backdropPath: String?,
    @JsonProperty("overview") val overview: String?,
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

/** A row paired with the origin (scheme://host) of the server it was scraped from. */
private data class SourcedRow(val row: Element, val origin: String)

/** A folder entry from the homepage listing. */
private data class Entry(val name: String, val url: String, val date: String)

/** One playable file of a movie, e.g. label "720p". Stored as JSON in the link data. */
data class MovieSource(val label: String, val quality: Int, val url: String)

private val resolutionRegex = Regex("""(?i)\b(2160|1080|720|576|480)p\b""")
private val yearParenRegex = Regex("""\(((?:19|20)\d{2})\)""")

open class BdixDhakaFlix14Provider : MainAPI() {
    // Default server (used by loadLinks / generic paths).
    override var mainUrl = "http://172.16.50.14"
    override var name = "(BDIX) DhakaFlix"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val hasQuickSearch = false
    override val instantLinkLoading = true
    override var lang = "bn"
    override val supportedTypes = setOf(
        TvType.Movie, TvType.AnimeMovie, TvType.TvSeries
    )
    open val year = 2025
    open val tvSeriesKeyword: List<String>? = listOf("KOREAN%20TV%20%26%20WEB%20Series", "TV-WEB-Series")
    open val serverName: String = "DHAKA-FLIX-14"

    // --- Server bases ------------------------------------------------------
    private val base14 = "http://172.16.50.14/DHAKA-FLIX-14"
    private val base7  = "http://172.16.50.7/DHAKA-FLIX-7"

    // --- Category definitions ---------------------------------------------
    // `data` is a `|`-separated list of FULL category URLs.
    // A single URL = unmerged category. Multiple URLs = merged feed.
    override val mainPage = mainPageOf(
        // Flat on .14 + year-foldered on .7
        "$base14/Animation Movies (1080p)/|$base14/Animation Movies/" to "Animation Movies",
        "$base14/English Movies (1080p)/|$base7/English Movies/"     to "English Movies",

        // Single-source categories
        "$base14/Hindi Movies/"                                     to "Hindi Movies",
        "$base14/IMDb Top-250 Movies/"                              to "IMDb Top-250 Movies",
        "$base14/SOUTH INDIAN MOVIES/Hindi Dubbed/"                 to "Hindi Dubbed",
        "$base14/SOUTH INDIAN MOVIES/South Movies/"                 to "South Movies",
        "$base14/KOREAN TV %26 WEB Series/"                         to "Korean TV & WEB Series"
    )

    // --- Helpers -----------------------------------------------------------

    /** Resolve an href against an origin (scheme://authority). */
    private fun resolve(origin: String, href: String): String = when {
        href.startsWith("http") -> href
        href.startsWith("/")    -> "$origin$href"
        else                    -> "$origin/$href"
    }

    /** Extract scheme://authority from any absolute URL. */
    private fun originOf(url: String): String = try {
        val uri = URI(url)
        "${uri.scheme}://${uri.authority}"
    } catch (_: Exception) {
        mainUrl
    }

    private fun cleanTitle(title: String): String {
        return title
            .replace(Regex("""^\d{1,3}\.\s*"""), "")
            .replace(Regex("""\s*\([^)]*?\d{4}.*?\).*$"""), "")
            .replace("  ", " ")
            .trim()
    }

    // Year folder names: "2025", "(2025)", "(2025) 1080p", "2025 1080p", etc.
    private val yearFolderRegex = Regex("""^\(?\d{4}\)?(?:\s*.*)?$""")

    private suspend fun getExternalMetadata(
        rawName: String,
        isTv: Boolean,
        fullDetails: Boolean = false
    ): TmdbItem? {
        val clean = cleanTitle(rawName)
        val type = if (isTv) "tv" else "movie"
        return try {
            val search = app.get(
                "https://api.themoviedb.org/3/search/$type",
                params = mapOf(
                    "api_key" to "e6333b32409e02a4a6eba6fb7ff866bb",
                    "query" to clean
                ),
                timeout = 10,
                cacheTime = 60
            ).parsed<TmdbSearchResponse>().results?.firstOrNull()

            if (fullDetails && search?.id != null) {
                app.get(
                    "https://api.themoviedb.org/3/$type/${search.id}",
                    params = mapOf(
                        "api_key" to "e6333b32409e02a4a6eba6fb7ff866bb",
                        "append_to_response" to "videos,credits"
                    ),
                    cacheTime = 60
                ).parsed<TmdbItem>()
            } else search
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun getLocalPoster(url: String): String? {
        return try {
            val origin = originOf(url)
            val doc = app.get(url, cacheTime = 60).document
            val allImages = doc.select("td.fb-n > a[href~=(?i)\\.(png|jpe?g)]").map { it.attr("href") }
            val posterPath = allImages.find { img ->
                val lower = img.lowercase()
                lower.contains("a_al_") || lower.contains("a11") ||
                    lower.contains("poster") || lower.contains("folder")
            } ?: allImages.firstOrNull()
            posterPath?.let { resolve(origin, it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun containsAnyLoop(text: String, keyword: List<String>?): Boolean {
        if (!keyword.isNullOrEmpty()) {
            for (k in keyword) {
                if (text.contains(k, ignoreCase = true)) return true
            }
        }
        return false
    }

    /**
     * Movie key for homepage merging: same title and year, ignoring
     * resolution, [tags], and punctuation. "Steps (2026) 720p NF [Dual Audio]"
     * and "Steps (2026) 1080p NF [Dual Audio]" both give "steps|2026".
     */
    private fun groupKey(name: String): String {
        val base = name.replace(Regex("""\[.*?]"""), " ")
        val yearMatch = yearParenRegex.find(base)
        val title = (if (yearMatch != null) base.substring(0, yearMatch.range.first) else base)
            .replace(resolutionRegex, " ")
            .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
            .trim()
            .lowercase()
        return "$title|${yearMatch?.groupValues?.get(1).orEmpty()}"
    }

    /** Clean display title for a movie on the homepage: "Steps (2026)". */
    private fun displayTitle(name: String): String {
        val m = yearParenRegex.find(name)
        return if (m != null) {
            name.substring(0, m.range.last + 1).trim()
        } else {
            name.replace(resolutionRegex, "").replace(Regex("""\s{2,}"""), " ").trim()
        }
    }

    private fun qualityValue(label: String): Int = when {
        label.startsWith("1080") -> Qualities.P1080.value
        label.startsWith("720")  -> Qualities.P720.value
        label.startsWith("480")  -> Qualities.P480.value
        else                     -> Qualities.Unknown.value
    }

    /** A url is either a plain folder URL or a JSON list of folder URLs (merged movie). */
    private fun parseSourceUrls(url: String): List<String> {
        if (!url.trimStart().startsWith("[")) return listOf(url)
        val list = runCatching { AppUtils.parseJson<List<String>>(url) }.getOrNull()
        return if (list.isNullOrEmpty()) listOf(url) else list
    }

    /** Find the playable file in one movie folder and label it by its resolution. */
    private suspend fun movieSourceFrom(folderUrl: String): MovieSource? {
        val fileHref = (try {
            app.get(folderUrl, cacheTime = 60).document
                .select("tbody > tr:gt(1) > td.fb-n > a[href~=(?i)\\.(mkv|mp4)]")
                .firstOrNull()?.attr("href")
        } catch (_: Exception) {
            null
        }) ?: return null

        val folderName = nameFromUrl(folderUrl)
        val label = resolutionRegex.find(folderName)?.groupValues?.get(1)?.let { "${it}p" }
            ?: "Source"
        return MovieSource(label, qualityValue(label), resolve(originOf(folderUrl), fileHref))
    }

    // --- Main page ---------------------------------------------------------

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse = coroutineScope {

        val pageSize = 20
        val categoryUrls = request.data.split("|").filter { it.isNotBlank() }

        // Fetch every source in parallel, tagging each row with its origin.
        val sourced: List<SourcedRow> = categoryUrls.map { categoryUrl ->
            async {
                val origin = originOf(categoryUrl)
                try {
                    app.get(categoryUrl).document
                        .select("tbody > tr:gt(1)")
                        .map { SourcedRow(it, origin) }
                } catch (_: Exception) {
                    emptyList()
                }
            }
        }.awaitAll().flatten()

        // Detect year folders across all sources.
        val yearFolderRows = sourced.filter { sr ->
            val name = sr.row.selectFirst("td.fb-n > a")?.text()?.trim() ?: ""
            val isFolder = sr.row.selectFirst("td.fb-i > img")?.attr("alt") == "folder"
            isFolder && yearFolderRegex.matches(name)
        }.sortedByDescending { sr ->
            sr.row.selectFirst("td.fb-n > a")
                ?.text()
                ?.filter { it.isDigit() }
                ?.take(4)
                ?.toIntOrNull() ?: 0
        }

        val yearHrefs = yearFolderRows.mapNotNull {
            it.row.selectFirst("td.fb-n > a")?.attr("href")
        }.toSet()

        // Direct posts = everything that is not a year folder.
        val directPosts = sourced.filter {
            val href = it.row.selectFirst("td.fb-n > a")?.attr("href")
            href !in yearHrefs
        }

        // Crawl every year folder against its own origin.
        val yearPosts: List<SourcedRow> = yearFolderRows.map { sr ->
            async {
                val a = sr.row.selectFirst("td.fb-n > a")
                    ?: return@async emptyList<SourcedRow>()
                val yearUrl = resolve(sr.origin, a.attr("href"))
                try {
                    app.get(yearUrl).document
                        .select("tbody > tr:gt(1)")
                        .map { SourcedRow(it, sr.origin) }
                } catch (_: Exception) {
                    emptyList()
                }
            }
        }.awaitAll().flatten()

        // Rows -> entries, deduplicated and sorted newest first.
        val allEntries: List<Entry> = (directPosts + yearPosts)
            .mapNotNull { sr ->
                val a = sr.row.selectFirst("td.fb-n > a") ?: return@mapNotNull null
                val name = a.text().trim()
                if (name.isBlank()) return@mapNotNull null
                Entry(
                    name = name,
                    url = resolve(sr.origin, a.attr("href")),
                    date = sr.row.selectFirst("td.fb-d")?.text()?.trim().orEmpty()
                )
            }
            .distinctBy { it.url }
            .sortedByDescending { it.date }

        // Group movies with the same title and year. TV entries stay one per folder.
        // groupBy keeps first-seen order, so the newest entry leads each group.
        val groups: List<List<Entry>> = allEntries.groupBy { e ->
            if (containsAnyLoop(e.url, tvSeriesKeyword)) e.url else groupKey(e.name)
        }.values.toList()

        val startIndex = (page.coerceAtLeast(1) - 1) * pageSize
        val pageGroups = groups.drop(startIndex).take(pageSize)

        val home = pageGroups.map { group ->
            async { buildHomeItem(group) }
        }.awaitAll().filterNotNull()

        newHomePageResponse(request.name, home, pageGroups.size == pageSize)
    }

    /**
     * One homepage card per group. A merged movie's url is a JSON list of
     * folder URLs, which load() expands into one link per quality.
     */
    private suspend fun buildHomeItem(group: List<Entry>): SearchResponse? = coroutineScope {
        val first = group.firstOrNull() ?: return@coroutineScope null
        val isTv = containsAnyLoop(first.url, tvSeriesKeyword)
        val url = if (group.size == 1) first.url else group.map { it.url }.toJson()
        val title = if (isTv) first.name else displayTitle(first.name)

        val metaDeferred = async { getExternalMetadata(first.name, isTv) }
        val posterDeferred = async { getLocalPoster(first.url) }

        val meta = metaDeferred.await()
        val tmdbPoster = meta?.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        val finalPoster = tmdbPoster ?: posterDeferred.await()

        newAnimeSearchResponse(title, url, if (isTv) TvType.TvSeries else TvType.Movie) {
            this.posterUrl = finalPoster
            this.score = Score.from10(meta?.voteAverage)
            addDubStatus(
                dubExist = "Dual" in first.name,
                subExist = "ESub" in first.name
            )
        }
    }

    // --- Search (unchanged: one result per folder) ------------------------

    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        // Search both servers so merged categories surface results from both.
        val servers = listOf(
            base14 to "DHAKA-FLIX-14",
            base7  to "DHAKA-FLIX-7"
        )

        val allResults: List<SearchResponse> = servers.flatMap { (base, server) ->
            val origin = originOf(base)
            val body = (
                """{"action":"get","search":{"href":"/$server/","pattern":"$query","ignorecase":true}}"""
            ).toRequestBody("application/json".toMediaType())

            try {
                val doc = app.post("$base/", requestBody = body).text
                val parsed = AppUtils.parseJson<SearchResult>(doc)

                parsed.search.take(40).map { post ->
                    async {
                        if (post.size == null) {
                            val href = post.href
                            val name = nameFromUrl(href)
                            val url = resolve(origin, href)
                            val isTv = containsAnyLoop(url, tvSeriesKeyword)

                            val metaDeferred = async { getExternalMetadata(name, isTv) }
                            val localPosterDeferred = async { getLocalPoster(url) }

                            val meta = metaDeferred.await()
                            val tmdbPoster = meta?.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
                            val localPoster = localPosterDeferred.await()
                            val finalPoster = tmdbPoster ?: localPoster

                            newAnimeSearchResponse(name, url, if (isTv) TvType.TvSeries else TvType.Movie) {
                                this.posterUrl = finalPoster
                                this.score = Score.from10(meta?.voteAverage)
                                addDubStatus(
                                    dubExist = "Dual" in name,
                                    subExist = "ESub" in name
                                )
                            }
                        } else null
                    }
                }.awaitAll().filterNotNull()
            } catch (_: Exception) {
                emptyList()
            }
        }

        allResults
            .distinctBy { it.url }
    }

    private val nameRegex = Regex(""".*/([^/]+)(?:/[^/]*)*$""")
    private fun nameFromUrl(href: String): String {
        val hrefDecoded = URLDecoder.decode(href, StandardCharsets.UTF_8.toString())
        val name = nameRegex.find(hrefDecoded)?.groups?.get(1)?.value
        return name.toString()
    }

    // --- Load --------------------------------------------------------------

    override suspend fun load(url: String): LoadResponse = coroutineScope {
        val sourceUrls = parseSourceUrls(url)
        val primary = sourceUrls.first()
        val rawName = nameFromUrl(primary)
        val isTv = containsAnyLoop(primary, tvSeriesKeyword)
        val origin = originOf(primary)

        val docDeferred = async { app.get(primary).document }
        val metaDeferred = async { getExternalMetadata(rawName, isTv, fullDetails = true) }

        val doc = docDeferred.await()
        val meta = metaDeferred.await()

        val tmdbPoster = meta?.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }
        val tmdbBackdrop = meta?.backdropPath?.let { "https://image.tmdb.org/t/p/w1280$it" }

        val allImages = doc.select("td.fb-n > a[href~=(?i)\\.(png|jpe?g)]").map { it.attr("href") }
        val posterPath = allImages.find { img ->
            val lower = img.lowercase()
            lower.contains("a_al_") || lower.contains("a11") ||
                lower.contains("poster") || lower.contains("folder")
        } ?: allImages.firstOrNull()

        val localPoster = posterPath?.let { resolve(origin, it) }
        val finalPoster = tmdbPoster ?: localPoster

        val tableHtml = doc.select("tbody > tr:gt(1)")

        if (isTv) {
            val episodesData = mutableListOf<Episode>()
            val seasonFolders = mutableListOf<Pair<String, Int>>()
            var seasonNum = 0

            tableHtml.forEach {
                val aHtml = it.selectFirst("td.fb-n > a")
                val href = aHtml?.attr("href") ?: return@forEach
                val link = resolve(origin, href)

                if (it.selectFirst("td.fb-i > img")?.attr("alt") == "folder") {
                    seasonNum++
                    if (link.isNotBlank()) {
                        seasonFolders.add(Pair(link, seasonNum))
                    }
                } else if (href.contains(Regex("(?i)\\.(mkv|mp4)"))) {
                    val title = aHtml.text()
                    episodesData.add(
                        newEpisode(link) {
                            this.name = title
                            this.season = 1
                        }
                    )
                }
            }

            if (seasonFolders.isNotEmpty()) {
                val extractedSeasons = seasonFolders.map { (seasonLink, sNum) ->
                    async {
                        val epList = mutableListOf<Episode>()
                        seasonExtractor(seasonLink, epList, sNum)
                        epList
                    }
                }.awaitAll()

                extractedSeasons.forEach { episodesData.addAll(it) }
            }

            newTvSeriesLoadResponse(rawName, primary, TvType.TvSeries, episodesData) {
                this.posterUrl = finalPoster
                this.backgroundPosterUrl = tmdbBackdrop
                this.plot = meta?.overview
                this.year = (meta?.firstAirDate ?: meta?.releaseDate)
                    ?.split("-")?.firstOrNull()?.toIntOrNull()
                this.score = Score.from10(meta?.voteAverage)
                meta?.id?.let { addTMDbId(it.toString()) }
                addActors(meta?.credits?.cast?.map {
                    Actor(it.name ?: "", it.profilePath?.let { p -> "https://image.tmdb.org/t/p/w500$p" })
                })
            }
        } else {
            // One playable file per folder, looked up in parallel.
            val sources = sourceUrls
                .map { folderUrl -> async { movieSourceFrom(folderUrl) } }
                .awaitAll()
                .filterNotNull()

            // Fallback for a single folder that yields no labelled source: first file on the page.
            val linkData = if (sources.isNotEmpty()) {
                sources.toJson()
            } else {
                tableHtml.select("td.fb-n > a[href~=(?i)\\.(mkv|mp4)]")
                    .firstOrNull()
                    ?.attr("href")
                    ?.let { resolve(origin, it) }
                    ?: primary
            }

            val movieTitle = displayTitle(rawName)

            newMovieLoadResponse(movieTitle, url, TvType.Movie, linkData) {
                this.posterUrl = finalPoster
                this.backgroundPosterUrl = tmdbBackdrop
                this.plot = meta?.overview
                this.year = meta?.releaseDate?.split("-")?.firstOrNull()?.toIntOrNull()
                this.score = Score.from10(meta?.voteAverage)
                meta?.id?.let { addTMDbId(it.toString()) }
                addActors(meta?.credits?.cast?.map {
                    Actor(it.name ?: "", it.profilePath?.let { p -> "https://image.tmdb.org/t/p/w500$p" })
                })
            }
        }
    }

    private suspend fun seasonExtractor(
        url: String,
        episodesData: MutableList<Episode>,
        seasonNum: Int
    ) {
        val origin = originOf(url)
        val doc = app.get(url).document
        var episodeNum = 0
        doc.select("tbody > tr:gt(1) > td.fb-n > a[href~=(?i)\\.(mkv|mp4)]").forEach {
            episodeNum++
            val name = it.text()
            val link = resolve(origin, it.attr("href"))
            episodesData.add(
                newEpisode(link) {
                    this.name = name
                    this.season = seasonNum
                    this.episode = episodeNum
                }
            )
        }
    }

    // --- Link loading ------------------------------------------------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Movies: JSON list of MovieSource, one link per quality (highest first).
        val sources = if (data.trimStart().startsWith("[")) {
            runCatching { AppUtils.parseJson<List<MovieSource>>(data) }.getOrNull()
        } else null

        if (!sources.isNullOrEmpty()) {
            sources.sortedByDescending { it.quality }.forEach { src ->
                callback(
                    newExtractorLink(
                        this.name,
                        "${this.name} ${src.label}",
                        url = src.url,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.quality = src.quality
                    }
                )
            }
            return true
        }

        // TV episodes and single-file fallbacks: a direct file URL.
        callback(
            newExtractorLink(
                this.name,
                this.name,
                url = data,
                type = ExtractorLinkType.VIDEO
            )
        )
        return true
    }

    // --- Search response models -------------------------------------------

    data class SearchResult(
        val search: List<Search>
    )

    data class Search(
        val fetched: Boolean,
        val href: String,
        val managed: Boolean,
        val size: Long?,
        val time: Long
    )
}
