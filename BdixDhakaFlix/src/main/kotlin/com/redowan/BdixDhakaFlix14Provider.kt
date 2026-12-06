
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
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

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

private data class SourcedRow(
    val row: Element,
    val origin: String,
    val qualityHint: Int? = null
)

private data class PlaybackVariant(
    val url: String,
    val quality: Int
)

private data class GroupedMovieData(
    val title: String,
    val variants: List<PlaybackVariant>
)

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

    private val base14 = "$mainUrl/DHAKA-FLIX-14"
    private val base7 = "http://172.16.50.7/DHAKA-FLIX-7"
    private val base12 = "http://172.16.50.12"

    private val tvSeriesRoot =
        "$base12/DHAKA-FLIX-12/TV-WEB-Series/"

    private val autoTvCategory = "TV_SERIES_AUTO"

    private val tvSeriesKeywords = listOf(
        "KOREAN TV",
        "TV-WEB-Series",
        "TV Series"
    )

    private val yearFolderRegex =
        Regex("""^\(?\d{4}\)?(?:\s*.*)?$""")

    private val videoRegex =
        Regex("""(?i)\.(mkv|mp4)(?:$|[?#])""")

    private val imageRegex =
        Regex("""(?i)\.(png|jpe?g)(?:$|[?#])""")

    private val qualityRegex =
        Regex("""(?i)(2160p|1440p|1080p|720p|576p|480p|360p|240p|144p|4k)""")

    private val tmdbApiKey =
        "e6333b32409e02a4a6eba6fb7ff866bb"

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

    // ---------------------------------------------------------
    // BASIC HELPERS
    // ---------------------------------------------------------

    private fun decode(value: String) =
        URLDecoder.decode(
            value,
            StandardCharsets.UTF_8.toString()
        )

    private fun resolve(
        origin: String,
        href: String
    ): String = when {
        href.startsWith("http", true) -> href
        href.startsWith("//") -> "http:$href"
        href.startsWith("/") -> "$origin$href"
        else -> "$origin/$href"
    }

    private fun originOf(url: String): String = try {
        URI(url).let {
            "${it.scheme}://${it.authority}"
        }
    } catch (_: Exception) {
        mainUrl
    }

    private fun rowName(row: Element) =
        row.selectFirst("td.fb-n > a")
            ?.text()
            ?.trim()
            .orEmpty()

    private fun rowHref(row: Element) =
        row.selectFirst("td.fb-n > a")
            ?.attr("href")
            .orEmpty()

    private fun isFolder(row: Element) =
        row.selectFirst("td.fb-i > img")
            ?.attr("alt")
            ?.equals("folder", true) == true

    private fun isVideo(href: String) =
        videoRegex.containsMatchIn(href)

    private fun isTvSeries(url: String) =
        tvSeriesKeywords.any {
            decode(url).contains(it, true)
        }

    private fun nameFromUrl(url: String) =
        decode(url.trimEnd('/').substringAfterLast('/'))

    // ---------------------------------------------------------
    // TITLE CLEANER
    // ---------------------------------------------------------

    private fun cleanTitle(title: String): String {
        return title
            .replace(Regex("""(?i)\.(mkv|mp4|avi|mov)$"""), "")
            .replace(Regex("""^\d{1,4}\s*[\.\-_]\s*"""), "")
            .replace(Regex("""\s*[\(\[]\d{4}[\)\]].*$"""), "")
            .replace(Regex("""(?i)\b(480p|576p|720p|1080p|1440p|2160p|4k|8k|uhd|hdr10\+?|hdr|dv|dolby[ ._-]?vision)\b.*$"""), "")
            .replace(Regex("""(?i)\b(x264|x265|h264|h265|hevc|av1|10bit|8bit|bluray|blu[ ._-]?ray|brrip|bdrip|webrip|web[ ._-]?dl|hdtv|dvdrip)\b.*$"""), "")
            .replace(Regex("""(?i)\b(dual[ ._-]?audio|multi[ ._-]?audio|hindi|english|japanese|korean|bangla|dubbed|subbed|esub|subtitles?|aac|ac3|dts|ddp|truehd|atmos|hdhub|yify|rarbg)\b.*$"""), "")
            .replace(Regex("""\s*[\[\(].*?[\]\)]"""), "")
            .replace(Regex("""[._]+"""), " ")
            .replace(Regex("""\s*-\s*"""), " - ")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', '_', '.', '[', ']', '(', ')')
            .trim()
    }

    // ---------------------------------------------------------
    // QUALITY DETECTION
    // ---------------------------------------------------------

    private fun qualityFromText(text: String): Int? {

        val value = qualityRegex.find(decode(text))
            ?.value
            ?.lowercase()
            ?: return null

        return when (value) {
            "4k" -> Qualities.P2160.value
            else -> value.removeSuffix("p").toIntOrNull()
        }
    }

    private fun qualityLabel(quality: Int): String =
        Qualities.getStringByIntFull(quality)

    private fun groupKey(item: SourcedRow): String {

        val name = rowName(item.row)

        val title = cleanTitle(name)
            .lowercase()
            .replace(Regex("""[^a-z0-9]"""), "")

        val year = Regex(
            """(?<!\d)(?:19|20)\d{2}(?!\d)"""
        ).find(name)?.value.orEmpty()

        return "$title|$year"
    }

    // ---------------------------------------------------------
    // TMDB HELPERS
    // ---------------------------------------------------------

    private fun TmdbItem?.poster() =
        this?.posterPath?.let {
            "https://image.tmdb.org/t/p/w500$it"
        }

    private fun TmdbItem?.backdrop() =
        this?.backdropPath?.let {
            "https://image.tmdb.org/t/p/w1280$it"
        }

    private fun TmdbItem?.actors() =
        this?.credits?.cast?.map {
            Actor(
                it.name ?: "",
                it.profilePath?.let { path ->
                    "https://image.tmdb.org/t/p/w500$path"
                }
            )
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
                "api_key" to tmdbApiKey,
                "query" to cleanTitle(rawName)
            ),
            timeout = 10,
            cacheTime = 60
        ).parsed<TmdbSearchResponse>().results?.firstOrNull()

        if (fullDetails && search?.id != null) {

            app.get(
                "https://api.themoviedb.org/3/$type/${search.id}",
                params = mapOf(
                    "api_key" to tmdbApiKey,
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

    // ---------------------------------------------------------
    // LOCAL POSTERS
    // ---------------------------------------------------------

    private suspend fun getLocalPoster(
        url: String
    ): String? = try {

        val origin = originOf(url)

        val images = app.get(url, cacheTime = 60)
            .document
            .select("td.fb-n > a")
            .filter {
                imageRegex.containsMatchIn(
                    it.attr("href")
                )
            }
            .map {
                it.attr("href")
            }

        val poster = images.firstOrNull {
            it.contains("a_al_", true) ||
            it.contains("a11", true) ||
            it.contains("poster", true) ||
            it.contains("folder", true)
        } ?: images.firstOrNull()

        poster?.let {
            resolve(origin, it)
        }

    } catch (_: Exception) {
        null
    }

    // ---------------------------------------------------------
    // DIRECTORY READING
    // ---------------------------------------------------------

    private suspend fun getRows(
        url: String,
        qualityHint: Int? = qualityFromText(url)
    ): List<SourcedRow> = try {

        val origin = originOf(url)

        app.get(url).document
            .select("tbody > tr:gt(1)")
            .map {
                SourcedRow(
                    it,
                    origin,
                    qualityHint
                )
            }

    } catch (_: Exception) {
        emptyList()
    }

    // ---------------------------------------------------------
    // AUTOMATIC TV SERIES DISCOVERY
    // ---------------------------------------------------------

    private suspend fun getAllTvSeriesFolders():
        List<SourcedRow> = coroutineScope {

        getRows(tvSeriesRoot)
            .filter {
                isFolder(it.row) &&
                rowName(it.row).startsWith(
                    "TV Series",
                    true
                )
            }
            .map { folder ->

                async {

                    val href = rowHref(folder.row)

                    if (href.isBlank()) {
                        emptyList()
                    } else {
                        getRows(
                            resolve(folder.origin, href),
                            folder.qualityHint
                        )
                    }
                }

            }
            .awaitAll()
            .flatten()
    }

    // ---------------------------------------------------------
    // COLLECTION EXPANSION
    // ---------------------------------------------------------

    private suspend fun expandCollectionFolders(
        posts: List<SourcedRow>
    ): List<SourcedRow> = coroutineScope {

        posts.map { item ->

            async {

                if (
                    isFolder(item.row) &&
                    rowName(item.row).contains(
                        "collection",
                        true
                    )
                ) {

                    val href = rowHref(item.row)

                    if (href.isBlank()) {

                        listOf(item)

                    } else {

                        val children = getRows(
                            resolve(item.origin, href),
                            item.qualityHint
                        ).filter {
                            !isFolder(it.row) &&
                            isVideo(rowHref(it.row))
                        }

                        if (children.isEmpty()) {
                            listOf(item)
                        } else {
                            children
                        }
                    }

                } else {
                    listOf(item)
                }
            }

        }.awaitAll()
            .flatten()
            .distinctBy {
                resolve(it.origin, rowHref(it.row))
            }
    }

    // ---------------------------------------------------------
    // NORMAL SEARCH RESPONSE
    // ---------------------------------------------------------

    private suspend fun getFolderSearchResponse(
        title: String,
        url: String,
        isTv: Boolean
    ): SearchResponse = coroutineScope {

        val metaTask = async {
            getExternalMetadata(title, isTv)
        }

        val posterTask = async {
            getLocalPoster(url)
        }

        val meta = metaTask.await()

        newAnimeSearchResponse(
            title,
            url,
            if (isTv) TvType.TvSeries else TvType.Movie
        ) {

            this.posterUrl =
                meta.poster() ?: posterTask.await()

            this.score = Score.from10(
                meta?.voteAverage
            )

            addDubStatus(
                dubExist = "Dual" in title,
                subExist = "ESub" in title
            )
        }
    }

    // ---------------------------------------------------------
    // GROUPED MOVIE RESPONSE
    // ---------------------------------------------------------

    private suspend fun getGroupedPostResult(
        items: List<SourcedRow>
    ): SearchResponse? = coroutineScope {

        if (items.isEmpty()) {
            return@coroutineScope null
        }

        val first = items.first()

        val title = cleanTitle(
            rowName(first.row)
        )

        val variants = items.map { item ->

            val url = resolve(
                item.origin,
                rowHref(item.row)
            )

            val quality = qualityFromText(
                rowName(item.row)
            ) ?: item.qualityHint
                ?: Qualities.Unknown.value

            PlaybackVariant(
                url = url,
                quality = quality
            )

        }.distinctBy {
            it.url
        }.sortedByDescending {
            it.quality
        }

        val groupedData = GroupedMovieData(
            title = title,
            variants = variants
        )

        val availableQualities = variants
            .map { it.quality }
            .filter {
                it != Qualities.Unknown.value
            }
            .distinct()
            .sortedDescending()
            .map {
                qualityLabel(it)
            }

        val displayTitle = if (
            availableQualities.isNotEmpty()
        ) {
            "$title [${availableQualities.joinToString(" + ")}]"
        } else {
            title
        }

        val metaTask = async {
            getExternalMetadata(title, false)
        }

        val posterTask = async {
            variants.firstOrNull()?.url?.let {
                getLocalPoster(it)
            }
        }

        val meta = metaTask.await()

        newMovieSearchResponse(
            displayTitle,
            groupedData.toJson(),
            TvType.Movie
        ) {

            this.posterUrl =
                meta.poster() ?: posterTask.await()

            this.score = Score.from10(
                meta?.voteAverage
            )
        }
    }

    // ---------------------------------------------------------
    // NORMAL POST RESULT
    // ---------------------------------------------------------

    private suspend fun getPostResult(
        item: SourcedRow
    ): SearchResponse? {

        val name = rowName(item.row)
        val href = rowHref(item.row)

        if (name.isBlank() || href.isBlank()) {
            return null
        }

        val url = resolve(item.origin, href)

        if (isVideo(href)) {

            val cleaned = cleanTitle(name)

            val meta = getExternalMetadata(
                cleaned,
                false
            )

            return newMovieSearchResponse(
                "$cleaned | $name",
                url,
                TvType.Movie
            ) {

                this.posterUrl = meta.poster()

                this.score = Score.from10(
                    meta?.voteAverage
                )
            }
        }

        return getFolderSearchResponse(
            name,
            url,
            isTvSeries(url)
        )
    }

    // ---------------------------------------------------------
    // MAIN PAGE
    // ---------------------------------------------------------

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse = coroutineScope {

        val pageSize = 20

        val isAutoTv =
            request.data == autoTvCategory

        val sourced = if (isAutoTv) {

            getAllTvSeriesFolders()

        } else {

            request.data.split("|")
                .filter {
                    it.isNotBlank()
                }
                .map { url ->
                    async {
                        getRows(url)
                    }
                }
                .awaitAll()
                .flatten()
        }

        // Find year folders
        val yearFolders = sourced.filter {

            isFolder(it.row) &&
            yearFolderRegex.matches(
                rowName(it.row)
            )
        }

        val yearFolderUrls = yearFolders.mapNotNull {

            rowHref(it.row)
                .takeIf {
                    it.isNotBlank()
                }
                ?.let { href ->
                    resolve(it.origin, href)
                }

        }.toSet()

        // Direct entries
        val directPosts = sourced.filter {

            val href = rowHref(it.row)

            href.isNotBlank() &&
            resolve(it.origin, href) !in yearFolderUrls
        }

        // Read year folders
        val yearPosts = yearFolders.map { item ->

            async {

                val href = rowHref(item.row)

                if (href.isBlank()) {
                    emptyList()
                } else {

                    getRows(
                        resolve(item.origin, href),
                        item.qualityHint
                    )
                }
            }

        }.awaitAll().flatten()

        val allPosts = (directPosts + yearPosts)
            .distinctBy {
                resolve(it.origin, rowHref(it.row))
            }

        // Expand collections
        val expandedPosts =
            expandCollectionFolders(allPosts)

        // Group movies but keep TV folders separate
        val groupedPosts = expandedPosts
            .groupBy { item ->

                val url = resolve(
                    item.origin,
                    rowHref(item.row)
                )

                if (isTvSeries(url)) {
                    "TV:$url"
                } else {
                    "MOVIE:${groupKey(item)}"
                }
            }
            .values
            .map { group ->

                group.distinctBy {
                    resolve(
                        it.origin,
                        rowHref(it.row)
                    )
                }
            }
            .sortedByDescending { group ->

                group.maxOfOrNull {
                    it.row.selectFirst("td.fb-d")
                        ?.text()
                        ?.trim()
                        .orEmpty()
                }.orEmpty()
            }

        // Pagination after grouping
        val start =
            (page.coerceAtLeast(1) - 1) * pageSize

        val pagePosts = groupedPosts
            .drop(start)
            .take(pageSize)

        val home = pagePosts.map { group ->

            async {

                val first = group.first()

                val firstUrl = resolve(
                    first.origin,
                    rowHref(first.row)
                )

                if (isTvSeries(firstUrl)) {

                    getPostResult(first)

                } else {

                    getGroupedPostResult(group)
                }
            }

        }.awaitAll().filterNotNull()

        newHomePageResponse(
            request.name,
            home,
            start + pagePosts.size < groupedPosts.size
        )
    }

    // ---------------------------------------------------------
    // SEARCH
    // ---------------------------------------------------------

    override suspend fun search(
        query: String
    ): List<SearchResponse> = coroutineScope {

        val servers = listOf(
            base14 to "DHAKA-FLIX-14",
            base7 to "DHAKA-FLIX-7"
        )

        val escapedQuery = query
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")

        servers.map { (base, server) ->

            async {

                try {

                    val body = """
                        {"action":"get","search":{"href":"/$server/","pattern":"$escapedQuery","ignorecase":true}}
                    """.trimIndent()
                        .toRequestBody(
                            "application/json".toMediaType()
                        )

                    val response = app.post(
                        "$base/",
                        requestBody = body
                    ).text

                    val results = AppUtils.parseJson<SearchResult>(
                        response
                    ).search.filter {
                        it.size == null
                    }.take(40)

                    results.map { post ->

                        async {

                            val name = nameFromUrl(
                                post.href
                            )

                            val url = resolve(
                                originOf(base),
                                post.href
                            )

                            val isTv = isTvSeries(url)

                            if (isTv) {

                                getFolderSearchResponse(
                                    name,
                                    url,
                                    true
                                )

                            } else {

                                getFolderSearchResponse(
                                    name,
                                    url,
                                    false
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
            .distinctBy {
                it.url
            }
    }

    // ---------------------------------------------------------
    // LOAD DETAILS
    // ---------------------------------------------------------

    override suspend fun load(
        url: String
    ): LoadResponse = coroutineScope {

        // Grouped movie data
        if (url.trimStart().startsWith("{")) {

            val grouped = try {
                AppUtils.parseJson<GroupedMovieData>(url)
            } catch (_: Exception) {
                null
            }

            if (
                grouped != null &&
                grouped.variants.isNotEmpty()
            ) {

                val meta = getExternalMetadata(
                    grouped.title,
                    false,
                    fullDetails = true
                )

                val poster = meta.poster()
                    ?: getLocalPoster(
                        grouped.variants.first().url
                    )

                val qualities = grouped.variants
                    .map {
                        it.quality
                    }
                    .filter {
                        it != Qualities.Unknown.value
                    }
                    .distinct()
                    .sortedDescending()
                    .map {
                        qualityLabel(it)
                    }

                val displayTitle = if (
                    qualities.isNotEmpty()
                ) {
                    "${grouped.title} [${qualities.joinToString(" + ")}]"
                } else {
                    grouped.title
                }

                return@coroutineScope newMovieLoadResponse(
                    displayTitle,
                    url,
                    TvType.Movie,
                    url
                ) {

                    this.posterUrl = poster
                    this.backgroundPosterUrl =
                        meta.backdrop()

                    this.plot = meta?.overview

                    this.year = meta?.releaseDate
                        ?.substringBefore("-")
                        ?.toIntOrNull()

                    this.score = Score.from10(
                        meta?.voteAverage
                    )

                    meta?.id?.let {
                        addTMDbId(it.toString())
                    }

                    addActors(meta.actors())
                }
            }
        }

        // Direct video URL
        if (isVideo(url)) {

            val raw = nameFromUrl(url)
            val cleaned = cleanTitle(raw)

            return@coroutineScope newMovieLoadResponse(
                "$cleaned | $raw",
                url,
                TvType.Movie,
                url
            )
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

        val images = doc.select("td.fb-n > a")
            .filter {
                imageRegex.containsMatchIn(
                    it.attr("href")
                )
            }
            .map {
                it.attr("href")
            }

        val localPoster = (images.firstOrNull {

            it.contains("a_al_", true) ||
            it.contains("a11", true) ||
            it.contains("poster", true) ||
            it.contains("folder", true)

        } ?: images.firstOrNull())?.let {
            resolve(origin, it)
        }

        val poster = meta.poster() ?: localPoster

        val rows = doc.select("tbody > tr:gt(1)")

        // -----------------------------------------------------
        // TV SERIES
        // -----------------------------------------------------

        if (isTv) {

            val episodes = mutableListOf<Episode>()

            val seasonFolders = rows
                .filter {
                    isFolder(it)
                }
                .mapNotNull { row ->

                    val folderName = rowName(row)
                    val href = rowHref(row)

                    if (href.isBlank()) {
                        null
                    } else {
                        folderName to resolve(origin, href)
                    }
                }

            var directEpisode = 0

            rows.forEach { row ->

                val href = rowHref(row)

                if (
                    !isFolder(row) &&
                    isVideo(href)
                ) {

                    directEpisode++

                    episodes.add(
                        newEpisode(
                            resolve(origin, href)
                        ) {

                            this.name = rowName(row)
                            this.season = 1
                            this.episode = directEpisode
                        }
                    )
                }
            }

            val extractedSeasons = seasonFolders
                .mapIndexed { index, folder ->

                    async {

                        val (folderName, folderUrl) =
                            folder

                        val explicitSeason = Regex(
                            """(?i)(?:season|s)\s*0*(\d+)"""
                        ).find(folderName)
                            ?.groupValues
                            ?.getOrNull(1)
                            ?.toIntOrNull()

                        extractSeason(
                            folderUrl,
                            explicitSeason ?: index + 1
                        )
                    }

                }.awaitAll()

            episodes.addAll(
                extractedSeasons.flatten()
            )

            return@coroutineScope newTvSeriesLoadResponse(
                rawName,
                url,
                TvType.TvSeries,
                episodes.distinctBy {
                    it.data
                }.toMutableList()
            ) {

                this.posterUrl = poster
                this.backgroundPosterUrl =
                    meta.backdrop()

                this.plot = meta?.overview

                this.year = (
                    meta?.firstAirDate
                        ?: meta?.releaseDate
                )?.substringBefore("-")
                    ?.toIntOrNull()

                this.score = Score.from10(
                    meta?.voteAverage
                )

                meta?.id?.let {
                    addTMDbId(it.toString())
                }

                addActors(meta.actors())
            }
        }

        // -----------------------------------------------------
        // NORMAL MOVIE
        // -----------------------------------------------------

        val fileLink = rows.firstOrNull {
            isVideo(rowHref(it))
        }?.let {
            resolve(origin, rowHref(it))
        }

        val raw = fileLink?.let {
            nameFromUrl(it)
        } ?: rawName

        val cleaned = cleanTitle(raw)

        newMovieLoadResponse(
            "$cleaned | $raw",
            url,
            TvType.Movie,
            fileLink ?: url
        ) {

            this.posterUrl = poster
            this.backgroundPosterUrl =
                meta.backdrop()

            this.plot = meta?.overview

            this.year = meta?.releaseDate
                ?.substringBefore("-")
                ?.toIntOrNull()

            this.score = Score.from10(
                meta?.voteAverage
            )

            meta?.id?.let {
                addTMDbId(it.toString())
            }

            addActors(meta.actors())
        }
    }

    // ---------------------------------------------------------
    // SEASON EXTRACTION
    // ---------------------------------------------------------

    private suspend fun extractSeason(
        url: String,
        seasonNumber: Int
    ): List<Episode> = try {

        val origin = originOf(url)

        app.get(url).document
            .select(
                "tbody > tr:gt(1) > td.fb-n > a"
            )
            .filter {
                isVideo(it.attr("href"))
            }
            .mapIndexed { index, element ->

                newEpisode(
                    resolve(
                        origin,
                        element.attr("href")
                    )
                ) {

                    this.name = element.text().trim()
                    this.season = seasonNumber
                    this.episode = index + 1
                }
            }

    } catch (_: Exception) {
        emptyList()
    }

    // ---------------------------------------------------------
    // VIDEO LINKS
    // ---------------------------------------------------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {

        // Grouped movie versions
        if (data.trimStart().startsWith("{")) {

            val grouped = try {
                AppUtils.parseJson<GroupedMovieData>(data)
            } catch (_: Exception) {
                null
            }

            if (
                grouped != null &&
                grouped.variants.isNotEmpty()
            ) {

                grouped.variants.forEach { variant ->

                    val videoUrl = if (
                        isVideo(variant.url)
                    ) {

                        variant.url

                    } else {

                        getRows(variant.url)
                            .firstOrNull {
                                isVideo(rowHref(it.row))
                            }
                            ?.let {
                                resolve(
                                    it.origin,
                                    rowHref(it.row)
                                )
                            }
                    } ?: return@forEach

                    val quality = if (
                        variant.quality !=
                        Qualities.Unknown.value
                    ) {

                        variant.quality

                    } else {

                        qualityFromText(videoUrl)
                            ?: Qualities.Unknown.value
                    }

                    callback(
                        newExtractorLink(
                            this.name,
                            qualityLabel(quality),
                            url = videoUrl,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.quality = quality
                        }
                    )
                }

                return true
            }
        }

        // Normal single video
        val raw = nameFromUrl(data)
        val cleaned = cleanTitle(raw)

        val quality = qualityFromText(raw)
            ?: Qualities.Unknown.value

        callback(
            newExtractorLink(
                this.name,
                "$cleaned | $raw",
                url = data,
                type = ExtractorLinkType.VIDEO
            ) {
                this.quality = quality
            }
        )

        return true
    }

    // ---------------------------------------------------------
    // SEARCH DATA
    // ---------------------------------------------------------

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
