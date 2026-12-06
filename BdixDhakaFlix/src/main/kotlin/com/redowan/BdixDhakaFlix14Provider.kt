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
                val href = a.attr("href")
                val yearUrl = resolve(sr.origin, href)
                try {
                    app.get(yearUrl).document
                        .select("tbody > tr:gt(1)")
                        .map { SourcedRow(it, sr.origin) }
                } catch (_: Exception) {
                    emptyList()
                }
            }
        }.awaitAll().flatten()

        val allPosts = (directPosts + yearPosts)
            .distinctBy { it.row.selectFirst("td.fb-n > a")?.attr("href") }

        val sortedPosts = allPosts.sortedByDescending { sr ->
            sr.row.selectFirst("td.fb-d")?.text()?.trim().orEmpty()
        }

        val startIndex = (page.coerceAtLeast(1) - 1) * pageSize
        val pagePosts = sortedPosts.drop(startIndex).take(pageSize)

        val home = pagePosts.map { sr ->
            async { getPostResult(sr) }
        }.awaitAll().filterNotNull()

        newHomePageResponse(request.name, home, pagePosts.size == pageSize)
    }

    private suspend fun getPostResult(sr: SourcedRow): SearchResponse? = coroutineScope {
        val folderHtml = sr.row.selectFirst("td.fb-n > a") ?: return@coroutineScope null
        val name = folderHtml.text()
        if (name.isBlank()) return@coroutineScope null
        val url = resolve(sr.origin, folderHtml.attr("href"))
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
    }

    // --- Search ------------------------------------------------------------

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
        val rawName = nameFromUrl(url)
        val isTv = containsAnyLoop(url, tvSeriesKeyword)
        val origin = originOf(url)

        val docDeferred = async { app.get(url).document }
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

            newTvSeriesLoadResponse(rawName, url, TvType.TvSeries, episodesData) {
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
            val fileLink = tableHtml
                .select("td.fb-n > a[href~=(?i)\\.(mkv|mp4)]")
                .firstOrNull()
                ?.attr("href")
                ?.let { resolve(origin, it) }

            newMovieLoadResponse(rawName, url, TvType.Movie, fileLink ?: url) {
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
