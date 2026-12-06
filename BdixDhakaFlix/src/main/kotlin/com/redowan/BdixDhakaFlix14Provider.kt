
package com.redowanNewziku

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.*

// -----------------------------------------------------------------------------
// TMDb Models
// -----------------------------------------------------------------------------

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

// -----------------------------------------------------------------------------
// Provider Models
// -----------------------------------------------------------------------------

private data class SourcedRow(
    val row: Element,
    val origin: String
)

// -----------------------------------------------------------------------------
// Provider
// -----------------------------------------------------------------------------

open class BdixDhakaFlix14Provider : MainAPI() {

    override var mainUrl = "http://172.16.50.14"
    override var name = "(BDIX) DhakaFlix"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val hasQuickSearch = false
    override val instantLinkLoading = true
    override var lang = "bn"

    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.AnimeMovie,
        TvType.TvSeries
    )

    open val year = 2025
    open val serverName = "DHAKA-FLIX-14"

    private val tvSeriesKeywords = listOf(
        "KOREAN TV",
        "TV-WEB-Series",
        "TV Series"
    )

    // -------------------------------------------------------------------------
    // Servers
    // -------------------------------------------------------------------------

    private val base14 = "http://172.16.50.14/DHAKA-FLIX-14"
    private val base7 = "http://172.16.50.7/DHAKA-FLIX-7"
    private val base12 = "http://172.16.50.12"

    // Special category identifier for automatic TV folder discovery.
    private val autoTvCategory = "TV_SERIES_AUTO"

    // -------------------------------------------------------------------------
    // Categories
    // -------------------------------------------------------------------------

    override val mainPage = mainPageOf(

        // Merged Animation Movies
        "$base14/Animation Movies (1080p)/|$base14/Animation Movies/"
            to "Animation Movies",

        // Merged English Movies
        "$base14/English Movies (1080p)/|$base7/English Movies/"
            to "English Movies",

        // Server 14
        "$base14/Hindi Movies/"
            to "Hindi Movies",

        "$base14/IMDb Top-250 Movies/"
            to "IMDb Top-250 Movies",

        "$base14/SOUTH INDIAN MOVIES/Hindi Dubbed/"
            to "Hindi Dubbed",

        "$base14/SOUTH INDIAN MOVIES/South Movies/"
            to "South Movies",

        "$base14/KOREAN TV %26 WEB Series/"
            to "Korean TV & WEB Series",

        // Server 12 - Automatically discover every TV Series folder
        autoTvCategory to "TV Series"
    )

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private val yearFolderRegex =
        Regex("""^\(?\d{4}\)?(?:\s*.*)?$""")

    private fun decode(value: String): String {
        return URLDecoder.decode(
            value,
            StandardCharsets.UTF_8.toString()
        )
    }

    private fun resolve(origin: String, href: String): String {
        return when {
            href.startsWith("http", true) -> href
            href.startsWith("//") -> "http:$href"
            href.startsWith("/") -> "$origin$href"
            else -> "$origin/$href"
        }
    }

    private fun originOf(url: String): String {
        return try {
            val uri = URI(url)
            "${uri.scheme}://${uri.authority}"
        } catch (_: Exception) {
            mainUrl
        }
    }

    private fun rowName(row: Element): String {
        return row.selectFirst("td.fb-n > a")
            ?.text()
            ?.trim()
            .orEmpty()
    }

    private fun rowHref(row: Element): String {
        return row.selectFirst("td.fb-n > a")
            ?.attr("href")
            .orEmpty()
    }

    private fun isFolder(row: Element): Boolean {
        return row.selectFirst("td.fb-i > img")
            ?.attr("alt")
            ?.equals("folder", true) == true
    }

    private fun isVideo(href: String): Boolean {
        return href.contains(Regex("""(?i)\.(mkv|mp4)$"""))
    }

    private fun cleanTitle(title: String): String {
        return title
            .replace(Regex("""^\d{1,3}\.\s*"""), "")
            .replace(Regex("""\s*\([^)]*?\d{4}.*?\).*$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun nameFromUrl(url: String): String {
        return decode(url.trimEnd('/').substringAfterLast('/'))
    }

    private fun isTvSeries(url: String): Boolean {
        val decoded = decode(url)

        return tvSeriesKeywords.any {
            decoded.contains(it, ignoreCase = true)
        }
    }

    // -------------------------------------------------------------------------
    // Fetch Directory
    // -------------------------------------------------------------------------

    private suspend fun getRows(url: String): List<SourcedRow> {
        return try {
            val origin = originOf(url)

            app.get(url)
                .document
                .select("tbody > tr:gt(1)")
                .map { SourcedRow(it, origin) }

        } catch (_: Exception) {
            emptyList()
        }
    }

    // -------------------------------------------------------------------------
    // Automatic TV Folder Discovery - Server 12
    // -------------------------------------------------------------------------

    private suspend fun getAllTvSeriesFolders(): List<SourcedRow> =
        coroutineScope {

            // Read server 12 root directory.
            val rootRows = getRows(base12)

            // Find every directory beginning with "TV Series".
            val tvFolders = rootRows.filter { item ->
                isFolder(item.row) &&
                    rowName(item.row).startsWith(
                        "TV Series",
                        ignoreCase = true
                    )
            }

            // Open every discovered folder concurrently.
            tvFolders.map { folder ->
                async {
                    val href = rowHref(folder.row)

                    if (href.isBlank()) {
                        emptyList()
                    } else {
                        getRows(resolve(folder.origin, href))
                    }
                }
            }.awaitAll().flatten()
        }

    // -------------------------------------------------------------------------
    // TMDb Metadata
    // -------------------------------------------------------------------------

    private suspend fun getExternalMetadata(
        rawName: String,
        isTv: Boolean,
        fullDetails: Boolean = false
    ): TmdbItem? {
        return try {
            val type = if (isTv) "tv" else "movie"

            val search = app.get(
                "https://api.themoviedb.org/3/search/$type",
                params = mapOf(
                    "api_key" to "e6333b32409e02a4a6eba6fb7ff866bb",
                    "query" to cleanTitle(rawName)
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
            } else {
                search
            }

        } catch (_: Exception) {
            null
        }
    }

    // -------------------------------------------------------------------------
    // Local Poster
    // -------------------------------------------------------------------------

    private suspend fun getLocalPoster(url: String): String? {
        return try {
            val origin = originOf(url)
            val doc = app.get(url, cacheTime = 60).document

            val images = doc.select(
                """td.fb-n > a[href~=(?i)\.(png|jpe?g)]"""
            ).map { it.attr("href") }

            val poster = images.firstOrNull { img ->
                img.contains("a_al_", true) ||
                    img.contains("a11", true) ||
                    img.contains("poster", true) ||
                    img.contains("folder", true)
            } ?: images.firstOrNull()

            poster?.let { resolve(origin, it) }

        } catch (_: Exception) {
            null
        }
    }

    // -------------------------------------------------------------------------
    // Build Search Result
    // -------------------------------------------------------------------------

    private suspend fun getPostResult(
        item: SourcedRow
    ): SearchResponse? = coroutineScope {

        val name = rowName(item.row)
        val href = rowHref(item.row)

        if (name.isBlank() || href.isBlank()) {
            return@coroutineScope null
        }

        val url = resolve(item.origin, href)
        val isTv = isTvSeries(url)

        val metaTask = async {
            getExternalMetadata(name, isTv)
        }

        val posterTask = async {
            getLocalPoster(url)
        }

        val meta = metaTask.await()
        val localPoster = posterTask.await()

        val poster = meta?.posterPath?.let {
            "https://image.tmdb.org/t/p/w500$it"
        } ?: localPoster

        newAnimeSearchResponse(
            name,
            url,
            if (isTv) TvType.TvSeries else TvType.Movie
        ) {
            this.posterUrl = poster
            this.score = Score.from10(meta?.voteAverage)

            addDubStatus(
                dubExist = "Dual" in name,
                subExist = "ESub" in name
            )
        }
    }

    // -------------------------------------------------------------------------
    // Main Page
    // -------------------------------------------------------------------------

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse = coroutineScope {

        val pageSize = 20
        val isAutoTv = request.data == autoTvCategory

        // Fetch category sources.
        val sourced: List<SourcedRow> = if (isAutoTv) {

            // Automatically discover all TV Series folders on server 12.
            getAllTvSeriesFolders()

        } else {

            // Normal categories and merged categories.
            request.data
                .split("|")
                .filter { it.isNotBlank() }
                .map { url ->
                    async { getRows(url) }
                }
                .awaitAll()
                .flatten()
        }

        // ---------------------------------------------------------------------
        // Year Folder Detection
        // ---------------------------------------------------------------------

        val yearFolders = sourced.filter { item ->
            isFolder(item.row) &&
                yearFolderRegex.matches(rowName(item.row))
        }

        val yearFolderUrls = yearFolders.mapNotNull { item ->
            val href = rowHref(item.row)

            if (href.isBlank()) null
            else resolve(item.origin, href)
        }.toSet()

        // Direct series / movie folders.
        val directPosts = sourced.filter { item ->
            val href = rowHref(item.row)

            href.isNotBlank() &&
                resolve(item.origin, href) !in yearFolderUrls
        }

        // Crawl year folders.
        val yearPosts = yearFolders.map { item ->
            async {
                val href = rowHref(item.row)

                if (href.isBlank()) {
                    emptyList()
                } else {
                    getRows(resolve(item.origin, href))
                }
            }
        }.awaitAll().flatten()

        // ---------------------------------------------------------------------
        // Merge and Remove Duplicates
        // ---------------------------------------------------------------------

        val allPosts = (directPosts + yearPosts)
            .distinctBy { item ->
                resolve(item.origin, rowHref(item.row))
            }

        // ---------------------------------------------------------------------
        // Last Modified Sorting - Newest First
        // ---------------------------------------------------------------------

        val sortedPosts = allPosts.sortedByDescending { item ->
            item.row.selectFirst("td.fb-d")
                ?.text()
                ?.trim()
                .orEmpty()
        }

        // ---------------------------------------------------------------------
        // Pagination
        // ---------------------------------------------------------------------

        val start = (page.coerceAtLeast(1) - 1) * pageSize

        val pagePosts = sortedPosts
            .drop(start)
            .take(pageSize)

        val home = pagePosts.map { item ->
            async {
                getPostResult(item)
            }
        }.awaitAll().filterNotNull()

        newHomePageResponse(
            request.name,
            home,
            start + pagePosts.size < sortedPosts.size
        )
    }

    // -------------------------------------------------------------------------
    // Search
    // -------------------------------------------------------------------------

    override suspend fun search(query: String): List<SearchResponse> =
        coroutineScope {

            val servers = listOf(
                base14 to "DHAKA-FLIX-14",
                base7 to "DHAKA-FLIX-7"
            )

            servers.map { (base, server) ->
                async {

                    val origin = originOf(base)

                    try {
                        val body = """
                            {
                                "action":"get",
                                "search":{
                                    "href":"/$server/",
                                    "pattern":${AppUtils.toJson(query)},
                                    "ignorecase":true
                                }
                            }
                        """.trimIndent().toRequestBody(
                            "application/json".toMediaType()
                        )

                        val response = app.post(
                            "$base/",
                            requestBody = body
                        ).text

                        val parsed = AppUtils.parseJson<SearchResult>(
                            response
                        )

                        parsed.search
                            .filter { it.size == null }
                            .take(40)
                            .map { post ->

                                async {

                                    val name = nameFromUrl(post.href)
                                    val url = resolve(origin, post.href)
                                    val isTv = isTvSeries(url)

                                    val metaTask = async {
                                        getExternalMetadata(name, isTv)
                                    }

                                    val posterTask = async {
                                        getLocalPoster(url)
                                    }

                                    val meta = metaTask.await()
                                    val localPoster = posterTask.await()

                                    val poster = meta?.posterPath?.let {
                                        "https://image.tmdb.org/t/p/w500$it"
                                    } ?: localPoster

                                    newAnimeSearchResponse(
                                        name,
                                        url,
                                        if (isTv) TvType.TvSeries else TvType.Movie
                                    ) {
                                        this.posterUrl = poster
                                        this.score = Score.from10(
                                            meta?.voteAverage
                                        )

                                        addDubStatus(
                                            dubExist = "Dual" in name,
                                            subExist = "ESub" in name
                                        )
                                    }
                                }
                            }.awaitAll()

                    } catch (_: Exception) {
                        emptyList()
                    }
                }
            }.awaitAll()
                .flatten()
                .distinctBy { it.url }
        }

    // -------------------------------------------------------------------------
    // Load Movie / TV Series
    // -------------------------------------------------------------------------

    override suspend fun load(url: String): LoadResponse =
        coroutineScope {

            val rawName = nameFromUrl(url)
            val origin = originOf(url)
            val isTv = isTvSeries(url)

            val docTask = async {
                app.get(url).document
            }

            val metaTask = async {
                getExternalMetadata(
                    rawName,
                    isTv,
                    fullDetails = true
                )
            }

            val doc = docTask.await()
            val meta = metaTask.await()

            val tmdbPoster = meta?.posterPath?.let {
                "https://image.tmdb.org/t/p/w500$it"
            }

            val tmdbBackdrop = meta?.backdropPath?.let {
                "https://image.tmdb.org/t/p/w1280$it"
            }

            val images = doc.select(
                """td.fb-n > a[href~=(?i)\.(png|jpe?g)]"""
            ).map { it.attr("href") }

            val localPoster = (
                images.firstOrNull { img ->
                    img.contains("a_al_", true) ||
                        img.contains("a11", true) ||
                        img.contains("poster", true) ||
                        img.contains("folder", true)
                } ?: images.firstOrNull()
            )?.let {
                resolve(origin, it)
            }

            val poster = tmdbPoster ?: localPoster

            val rows = doc.select("tbody > tr:gt(1)")

            // -----------------------------------------------------------------
            // TV Series
            // -----------------------------------------------------------------

            if (isTv) {

                val episodes = mutableListOf<Episode>()

                // Find season folders.
                val seasonFolders = rows
                    .filter { isFolder(it) }
                    .mapNotNull { row ->

                        val href = rowHref(row)

                        if (href.isBlank()) {
                            null
                        } else {
                            rowName(row) to resolve(origin, href)
                        }
                    }

                // Direct video files in the series directory.
                var directEpisode = 0

                rows.forEach { row ->

                    val href = rowHref(row)

                    if (!isFolder(row) && isVideo(href)) {

                        directEpisode++

                        episodes.add(
                            newEpisode(resolve(origin, href)) {
                                this.name = rowName(row)
                                this.season = 1
                                this.episode = directEpisode
                            }
                        )
                    }
                }

                // Extract every season concurrently.
                val extractedSeasons = seasonFolders.mapIndexed { index, folder ->

                    async {

                        val (folderName, folderUrl) = folder

                        // Detect Season 1, Season 2, S01, S02, etc.
                        val explicitSeason = Regex(
                            """(?i)(?:season|s)\s*0*(\d+)"""
                        ).find(folderName)
                            ?.groupValues
                            ?.getOrNull(1)
                            ?.toIntOrNull()

                        val seasonNumber = explicitSeason ?: (index + 1)

                        extractSeason(
                            folderUrl,
                            seasonNumber
                        )
                    }
                }.awaitAll()

                extractedSeasons.forEach {
                    episodes.addAll(it)
                }

                // Remove duplicate episode links.
                val uniqueEpisodes = episodes.distinctBy {
                    it.data
                }

                newTvSeriesLoadResponse(
                    rawName,
                    url,
                    TvType.TvSeries,
                    uniqueEpisodes.toMutableList()
                ) {

                    this.posterUrl = poster
                    this.backgroundPosterUrl = tmdbBackdrop
                    this.plot = meta?.overview

                    this.year = (
                        meta?.firstAirDate ?: meta?.releaseDate
                    )?.split("-")?.firstOrNull()?.toIntOrNull()

                    this.score = Score.from10(meta?.voteAverage)

                    meta?.id?.let {
                        addTMDbId(it.toString())
                    }

                    addActors(
                        meta?.credits?.cast?.map {
                            Actor(
                                it.name ?: "",
                                it.profilePath?.let { path ->
                                    "https://image.tmdb.org/t/p/w500$path"
                                }
                            )
                        }
                    )
                }

            } else {

                // -----------------------------------------------------------------
                // Movies
                // -----------------------------------------------------------------

                val fileLink = rows
                    .firstOrNull { isVideo(rowHref(it)) }
                    ?.let {
                        resolve(origin, rowHref(it))
                    }

                newMovieLoadResponse(
                    rawName,
                    url,
                    TvType.Movie,
                    fileLink ?: url
                ) {

                    this.posterUrl = poster
                    this.backgroundPosterUrl = tmdbBackdrop
                    this.plot = meta?.overview

                    this.year = meta?.releaseDate
                        ?.split("-")
                        ?.firstOrNull()
                        ?.toIntOrNull()

                    this.score = Score.from10(meta?.voteAverage)

                    meta?.id?.let {
                        addTMDbId(it.toString())
                    }

                    addActors(
                        meta?.credits?.cast?.map {
                            Actor(
                                it.name ?: "",
                                it.profilePath?.let { path ->
                                    "https://image.tmdb.org/t/p/w500$path"
                                }
                            )
                        }
                    )
                }
            }
        }

    // -------------------------------------------------------------------------
    // Extract Season Episodes
    // -------------------------------------------------------------------------

    private suspend fun extractSeason(
        url: String,
        seasonNumber: Int
    ): List<Episode> {

        return try {

            val origin = originOf(url)
            val doc = app.get(url).document

            doc.select(
                """tbody > tr:gt(1) > td.fb-n > a[href~=(?i)\.(mkv|mp4)]"""
            ).mapIndexed { index, element ->

                val href = element.attr("href")
                val name = element.text().trim()

                newEpisode(resolve(origin, href)) {
                    this.name = name
                    this.season = seasonNumber
                    this.episode = index + 1
                }
            }

        } catch (_: Exception) {
            emptyList()
        }
    }

    // -------------------------------------------------------------------------
    // Load Links
    // -------------------------------------------------------------------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {

        callback.invoke(
            newExtractorLink(
                data,
                this.name,
                url = data,
                type = ExtractorLinkType.VIDEO
            )
        )

        return true
    }

    // -------------------------------------------------------------------------
    // Search Models
    // -------------------------------------------------------------------------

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
