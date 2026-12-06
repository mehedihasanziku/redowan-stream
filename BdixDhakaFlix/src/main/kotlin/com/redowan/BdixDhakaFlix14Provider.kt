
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

private data class SourcedRow(val row: Element, val origin: String)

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

    private val base14 = "http://172.16.50.14/DHAKA-FLIX-14"
    private val base7 = "http://172.16.50.7/DHAKA-FLIX-7"
    private val base12 = "http://172.16.50.12"
    private val tvSeriesRoot = "$base12/DHAKA-FLIX-12/TV-WEB-Series/"
    private val autoTvCategory = "TV_SERIES_AUTO"

    private val tvSeriesKeywords = listOf(
        "KOREAN TV",
        "TV-WEB-Series",
        "TV Series"
    )

    private val yearFolderRegex =
        Regex("""^\(?\d{4}\)?(?:\s*.*)?$""")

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

    private fun decode(value: String) =
        URLDecoder.decode(value, StandardCharsets.UTF_8.toString())

    private fun resolve(origin: String, href: String): String = when {
        href.startsWith("http", true) -> href
        href.startsWith("//") -> "http:$href"
        href.startsWith("/") -> "$origin$href"
        else -> "$origin/$href"
    }

    private fun originOf(url: String): String = try {
        val uri = URI(url)
        "${uri.scheme}://${uri.authority}"
    } catch (_: Exception) {
        mainUrl
    }

    private fun rowName(row: Element) =
        row.selectFirst("td.fb-n > a")?.text()?.trim().orEmpty()

    private fun rowHref(row: Element) =
        row.selectFirst("td.fb-n > a")?.attr("href").orEmpty()

    private fun isFolder(row: Element) =
        row.selectFirst("td.fb-i > img")
            ?.attr("alt")
            ?.equals("folder", true) == true

    private fun isVideo(href: String) =
        href.contains(Regex("""(?i)\.(mkv|mp4)(?:$|[?#])"""))

    private fun cleanTitle(title: String) = title
        .replace(Regex("""^\d{1,3}\.\s*"""), "")
        .replace(Regex("""\s*\([^)]*?\d{4}.*?\).*$"""), "")
        .replace(Regex("""\s+"""), " ")
        .trim()

    private fun nameFromUrl(url: String) =
        decode(url.trimEnd('/').substringAfterLast('/'))

    private fun isTvSeries(url: String): Boolean {
        val decoded = decode(url)
        return tvSeriesKeywords.any {
            decoded.contains(it, ignoreCase = true)
        }
    }

    private suspend fun getRows(url: String): List<SourcedRow> = try {
        val origin = originOf(url)

        app.get(url).document
            .select("tbody > tr:gt(1)")
            .map { SourcedRow(it, origin) }
    } catch (_: Exception) {
        emptyList()
    }

    private suspend fun expandCollectionFolders(
        items: List<SourcedRow>
    ): List<SourcedRow> = coroutineScope {
    
        items.map { item ->
            async {
                val folderName = rowName(item.row)
    
                // Don't inspect ordinary movie folders.
                if (!isFolder(item.row) ||
                    !folderName.contains("collection", true)
                ) {
                    return@async listOf(item)
                }
    
                val href = rowHref(item.row)
                if (href.isBlank()) {
                    return@async listOf(item)
                }
    
                val contents = getRows(resolve(item.origin, href))
    
                val videos = contents.filter {
                    !isFolder(it.row) && isVideo(rowHref(it.row))
                }
    
                if (videos.size > 1) videos else listOf(item)
            }
        }.awaitAll().flatten()
    }

    // Automatically discover every TV Series folder under TV-WEB-Series.
    private suspend fun getAllTvSeriesFolders(): List<SourcedRow> =
        coroutineScope {

            getRows(tvSeriesRoot)
                .filter {
                    isFolder(it.row) &&
                        rowName(it.row).startsWith("TV Series", true)
                }
                .map { folder ->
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

    private suspend fun getExternalMetadata(
        rawName: String,
        isTv: Boolean,
        fullDetails: Boolean = false
    ): TmdbItem? = try {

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

    private suspend fun getLocalPoster(url: String): String? = try {

        val origin = originOf(url)

        val images = app.get(url, cacheTime = 60).document
            .select(
                """td.fb-n > a[href~=(?i)\.(png|jpe?g)]"""
            )
            .map { it.attr("href") }

        val poster = images.firstOrNull {
            it.contains("a_al_", true) ||
                it.contains("a11", true) ||
                it.contains("poster", true) ||
                it.contains("folder", true)
        } ?: images.firstOrNull()

        poster?.let { resolve(origin, it) }

    } catch (_: Exception) {
        null
    }

    private suspend fun getPostResult(
        item: SourcedRow
    ): SearchResponse? = coroutineScope {
    
        val originalName = rowName(item.row)
        val href = rowHref(item.row)
    
        if (originalName.isBlank() || href.isBlank()) {
            return@coroutineScope null
        }
    
        val url = resolve(item.origin, href)
    
        val name = if (isVideo(url)) {
            originalName.substringBeforeLast(".")
        } else {
            originalName
        }
    
        val isTv = isTvSeries(url)
    
        // Direct video entries don't need homepage metadata requests.
        if (isVideo(url)) {
            return@coroutineScope newAnimeSearchResponse(
                name,
                url,
                TvType.Movie
            ) {
                addDubStatus(
                    dubExist = "Dual" in name,
                    subExist = "ESub" in name
                )
            }
        }
    
        val metaTask = async {
            getExternalMetadata(name, isTv)
        }
    
        val posterTask = async {
            getLocalPoster(url)
        }
    
        val meta = metaTask.await()
    
        val poster = meta?.posterPath?.let {
            "https://image.tmdb.org/t/p/w500$it"
        } ?: posterTask.await()
    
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

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse = coroutineScope {

        val pageSize = 20
        val isAutoTv = request.data == autoTvCategory

        val sourced = if (isAutoTv) {
            getAllTvSeriesFolders()
        } else {
            request.data.split("|")
                .filter { it.isNotBlank() }
                .map { url ->
                    async { getRows(url) }
                }
                .awaitAll()
                .flatten()
        }

        val yearFolders = sourced.filter {
            isFolder(it.row) &&
                yearFolderRegex.matches(rowName(it.row))
        }

        val yearFolderUrls = yearFolders.mapNotNull {
            rowHref(it.row)
                .takeIf { href -> href.isNotBlank() }
                ?.let { href -> resolve(it.origin, href) }
        }.toSet()

        val directPosts = sourced.filter {
            val href = rowHref(it.row)

            href.isNotBlank() &&
                resolve(it.origin, href) !in yearFolderUrls
        }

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

        // Expand collection folders into individual video entries.
        val allPosts = expandCollectionFolders(
            (directPosts + yearPosts).distinctBy {
                resolve(it.origin, rowHref(it.row))
            }
        ).distinctBy {
            resolve(it.origin, rowHref(it.row))
        }

        val sortedPosts = allPosts.sortedByDescending {
            it.row.selectFirst("td.fb-d")
                ?.text()
                ?.trim()
                .orEmpty()
        }

        val start = (page.coerceAtLeast(1) - 1) * pageSize

        val pagePosts = sortedPosts
            .drop(start)
            .take(pageSize)

        val home = pagePosts
            .map { async { getPostResult(it) } }
            .awaitAll()
            .filterNotNull()

        newHomePageResponse(
            request.name,
            home,
            start + pagePosts.size < sortedPosts.size
        )
    }

    override suspend fun search(
        query: String
    ): List<SearchResponse> = coroutineScope {

        val servers = listOf(
            base14 to "DHAKA-FLIX-14",
            base7 to "DHAKA-FLIX-7"
        )

        servers.map { (base, server) ->
            async {
                val origin = originOf(base)

                try {
                    val escapedQuery = query
                        .replace("\\", "\\\\")
                        .replace("\"", "\\\"")
                        .replace("\n", "\\n")
                        .replace("\r", "\\r")
                        .replace("\t", "\\t")

                    val body = """
                        {"action":"get","search":{"href":"/$server/","pattern":"$escapedQuery","ignorecase":true}}
                    """.trimIndent()
                        .toRequestBody("application/json".toMediaType())

                    val response = app.post(
                        "$base/",
                        requestBody = body
                    ).text

                    val parsed = AppUtils.parseJson<SearchResult>(response)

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

                                val poster = meta?.posterPath?.let {
                                    "https://image.tmdb.org/t/p/w500$it"
                                } ?: posterTask.await()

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
                        }.awaitAll()

                } catch (_: Exception) {
                    emptyList()
                }
            }
        }.awaitAll().flatten().distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse =
        coroutineScope {

            // Handle direct video files from collection folders.
            if (isVideo(url)) {

                val rawName = cleanTitle(
                    nameFromUrl(url).substringBeforeLast(".")
                )

                val meta = getExternalMetadata(
                    rawName,
                    false,
                    fullDetails = true
                )

                return@coroutineScope newMovieLoadResponse(
                    rawName,
                    url,
                    TvType.Movie,
                    url
                ) {
                    this.posterUrl = meta?.posterPath?.let {
                        "https://image.tmdb.org/t/p/w500$it"
                    }

                    this.backgroundPosterUrl = meta?.backdropPath?.let {
                        "https://image.tmdb.org/t/p/w1280$it"
                    }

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
            ).map {
                it.attr("href")
            }

            val localPoster = (
                images.firstOrNull {
                    it.contains("a_al_", true) ||
                        it.contains("a11", true) ||
                        it.contains("poster", true) ||
                        it.contains("folder", true)
                } ?: images.firstOrNull()
            )?.let {
                resolve(origin, it)
            }

            val poster = tmdbPoster ?: localPoster

            val rows = doc.select("tbody > tr:gt(1)")

            if (isTv) {

                val episodes = mutableListOf<Episode>()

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

                val extractedSeasons = seasonFolders.mapIndexed {
                    index,
                    folder ->

                    async {
                        val (folderName, folderUrl) = folder

                        val explicitSeason = Regex(
                            """(?i)(?:season|s)\s*0*(\d+)"""
                        )
                            .find(folderName)
                            ?.groupValues
                            ?.getOrNull(1)
                            ?.toIntOrNull()

                        extractSeason(
                            folderUrl,
                            explicitSeason ?: index + 1
                        )
                    }
                }.awaitAll()

                extractedSeasons.forEach {
                    episodes.addAll(it)
                }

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
                    )?.split("-")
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

            } else {

                val fileLink = rows
                    .firstOrNull {
                        isVideo(rowHref(it))
                    }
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

    private suspend fun extractSeason(
        url: String,
        seasonNumber: Int
    ): List<Episode> = try {

        val origin = originOf(url)
        val doc = app.get(url).document

        doc.select(
            """tbody > tr:gt(1) > td.fb-n > a[href~=(?i)\.(mkv|mp4)]"""
        ).mapIndexed { index, element ->

            newEpisode(
                resolve(origin, element.attr("href"))
            ) {
                this.name = element.text().trim()
                this.season = seasonNumber
                this.episode = index + 1
            }
        }

    } catch (_: Exception) {
        emptyList()
    }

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
