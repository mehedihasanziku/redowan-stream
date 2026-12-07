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

private data class Server(val name: String, val root: String)
private data class SourcedRow(val row: Element, val origin: String, val qualityHint: Int? = null)
private data class PlaybackVariant(val url: String, val quality: Int)
private data class GroupedMovieData(val title: String, val variants: List<PlaybackVariant>)
private data class SearchHit(val href: String, val origin: String)

open class BdixDhakaFlix14Provider : MainAPI() {
    override var mainUrl = "http://172.16.50.14"
    override var name = "(BDIX) DhakaFlix"
    override var lang = "bn"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val hasQuickSearch = false
    override val instantLinkLoading = true
    override val supportedTypes = setOf(TvType.Movie, TvType.AnimeMovie, TvType.TvSeries)

    private val base14 get() = "$mainUrl/DHAKA-FLIX-14"
    private val base7 = "http://172.16.50.7/DHAKA-FLIX-7"
    private val base12 = "http://172.16.50.12"
    private val tvSeriesRoot get() = "$base12/DHAKA-FLIX-12/TV-WEB-Series/"
    private val autoTvCategory = "TV_SERIES_AUTO"
    private val pageSize = 20

    private val servers: List<Server>
        get() = listOf(
            Server("DHAKA-FLIX-14", base14),
            Server("DHAKA-FLIX-7", base7),
            Server("DHAKA-FLIX-12", base12)
        )

    private val tvSeriesKeywords = listOf("KOREAN TV", "TV-WEB-Series", "TV Series")
    private val yearFolderRegex = Regex("""^\(?\d{4}\)?(?:\s*.*)?$""")
    private val videoRegex = Regex("""(?i)\.(mkv|mp4)(?:$|[?#])""")
    private val imageRegex = Regex("""(?i)\.(png|jpe?g)(?:$|[?#])""")
    private val qualityRegex = Regex("""(?i)(2160p|1440p|1080p|720p|576p|480p|360p|240p|144p|4k)""")
    private val tmdbApiKey = "e6333b32409e02a4a6eba6fb7ff866bb"

    override val mainPage
        get() = mainPageOf(
            "$base14/Animation Movies (1080p)/|$base14/Animation Movies/" to "Animation Movies",
            "$base14/English Movies (1080p)/|$base7/English Movies/" to "English Movies",
            "$base14/Hindi Movies/" to "Hindi Movies",
            "$base14/IMDb Top-250 Movies/" to "IMDb Top-250 Movies",
            "$base14/SOUTH INDIAN MOVIES/Hindi Dubbed/" to "Hindi Dubbed",
            "$base14/SOUTH INDIAN MOVIES/South Movies/" to "South Movies",
            "$base14/KOREAN TV %26 WEB Series/" to "Korean TV & WEB Series",
            autoTvCategory to "TV Series"
        )

    private fun decode(value: String): String =
        URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.toString())

    private fun resolve(origin: String, href: String): String = when {
        href.startsWith("http", true) -> href
        href.startsWith("//") -> "http:$href"
        href.startsWith("/") -> "$origin$href"
        else -> "$origin/$href"
    }

    private fun originOf(url: String): String = try {
        URI(url).let { "${it.scheme}://${it.authority}" }
    } catch (_: Exception) {
        mainUrl
    }

    private fun rowName(row: Element): String = row.select("td.fb-n > a").text().trim()
    private fun rowHref(row: Element): String = row.select("td.fb-n > a").attr("href")
    private fun isFolder(row: Element): Boolean =
        row.select("td.fb-i > img").attr("alt").equals("folder", true)

    private fun isVideo(href: String): Boolean = videoRegex.containsMatchIn(href)
    private fun isTvSeries(url: String): Boolean =
        tvSeriesKeywords.any { decode(url).contains(it, true) }

    private fun nameFromUrl(url: String): String =
        decode(url.substringBefore("?").trimEnd('/').substringAfterLast('/'))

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

    private fun qualityFromText(text: String): Int? {
        val value = qualityRegex.find(decode(text))?.value?.lowercase() ?: return null
        return if (value == "4k") Qualities.P2160.value else value.removeSuffix("p").toIntOrNull()
    }

    private fun qualityLabel(quality: Int): String =
        Qualities.getStringByIntFull(quality)

    private fun resolveQuality(filename: String, qualityHint: Int? = null): Int =
        qualityFromText(filename) ?: qualityHint ?: Qualities.Unknown.value

    private fun groupKey(item: SourcedRow): String {
        val name = rowName(item.row)
        val title = cleanTitle(name).lowercase().replace(Regex("""[^a-z0-9]"""), "")
        val year = Regex("""(?<!\d)(?:19|20)\d{2}(?!\d)""").find(name)?.value.orEmpty()
        return "$title|$year"
    }

    private fun searchGroupKey(name: String): String {
        val title = cleanTitle(name).lowercase()
            .replace(Regex("""[^a-z0-9]"""), "")
        val year = Regex("""(?<!\d)(?:19|20)\d{2}(?!\d)""")
            .find(name)?.value.orEmpty()
        return "$title|$year"
    }

    private fun TmdbItem?.poster(): String? =
        this?.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" }

    private fun TmdbItem?.backdrop(): String? =
        this?.backdropPath?.let { "https://image.tmdb.org/t/p/w1280$it" }

    private fun TmdbItem?.actors(): List<Actor>? = this?.credits?.cast?.map {
        Actor(it.name ?: "", it.profilePath?.let { path -> "https://image.tmdb.org/t/p/w500$path" })
    }

    private suspend fun getExternalMetadata(
        rawName: String,
        isTv: Boolean,
        fullDetails: Boolean = false
    ): TmdbItem? = try {
        val type = if (isTv) "tv" else "movie"
        val search = app.get(
            "https://api.themoviedb.org/3/search/$type",
            params = mapOf("api_key" to tmdbApiKey, "query" to cleanTitle(rawName)),
            timeout = 10,
            cacheTime = 60
        ).parsed<TmdbSearchResponse>().results?.firstOrNull()

        if (fullDetails && search?.id != null) {
            app.get(
                "https://api.themoviedb.org/3/$type/${search.id}",
                params = mapOf("api_key" to tmdbApiKey, "append_to_response" to "videos,credits"),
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
        val rows = app.get(url, cacheTime = 60).document.select("tbody > tr:gt(1)")
        val images = mutableListOf<String>()

        for (row in rows) {
            val href = row.select("td.fb-n > a").attr("href")
            if (imageRegex.containsMatchIn(href)) images.add(href)
        }

        val poster = images.firstOrNull {
            it.contains("a_al_", true) || it.contains("a11", true) ||
                it.contains("poster", true) || it.contains("folder", true)
        } ?: images.firstOrNull()

        poster?.let { resolve(origin, it) }
    } catch (_: Exception) {
        null
    }

    private suspend fun findPoster(meta: TmdbItem?, url: String): String? =
        meta.poster() ?: getLocalPoster(url)

    private suspend fun getRows(
        url: String,
        qualityHint: Int? = qualityFromText(url)
    ): List<SourcedRow> = try {
        val origin = originOf(url)
        app.get(url).document.select("tbody > tr:gt(1)").map {
            SourcedRow(it, origin, qualityHint)
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun SourcedRow.url(): String = resolve(origin, rowHref(row))

    private suspend fun getAllTvSeriesFolders(): List<SourcedRow> = coroutineScope {
        getRows(tvSeriesRoot)
            .filter { isFolder(it.row) && rowName(it.row).startsWith("TV Series", true) }
            .map { folder ->
                async {
                    val href = rowHref(folder.row)
                    if (href.isBlank()) emptyList()
                    else getRows(resolve(folder.origin, href), folder.qualityHint)
                }
            }.awaitAll().flatten()
    }

    private suspend fun expandCollectionFolders(posts: List<SourcedRow>): List<SourcedRow> =
        coroutineScope {
            posts.map { item ->
                async {
                    if (isFolder(item.row) && rowName(item.row).contains("collection", true)) {
                        val href = rowHref(item.row)
                        if (href.isBlank()) listOf(item)
                        else {
                            val children = getRows(resolve(item.origin, href), item.qualityHint)
                                .filter { !isFolder(it.row) && isVideo(rowHref(it.row)) }
                            if (children.isEmpty()) listOf(item) else children
                        }
                    } else {
                        listOf(item)
                    }
                }
            }.awaitAll().flatten().distinctBy { it.url() }
        }

    private suspend fun getFolderSearchResponse(
        title: String,
        url: String,
        isTv: Boolean
    ): SearchResponse = coroutineScope {
        val metaTask = async { getExternalMetadata(title, isTv) }
        val posterTask = async { getLocalPoster(url) }
        val meta = metaTask.await()
        val poster = meta.poster() ?: posterTask.await()

        newAnimeSearchResponse(title, url, if (isTv) TvType.TvSeries else TvType.Movie) {
            this.posterUrl = poster
            this.score = Score.from10(meta?.voteAverage)
            addDubStatus(dubExist = "Dual" in title, subExist = "ESub" in title)
        }
    }

    private suspend fun getVideoSearchResponse(name: String, url: String): SearchResponse {
        val cleaned = cleanTitle(name)
        val meta = getExternalMetadata(cleaned, false)
        return newMovieSearchResponse(cleaned, url, TvType.Movie) {
            this.posterUrl = meta.poster()
            this.score = Score.from10(meta?.voteAverage)
        }
    }

    private suspend fun getSearchResult(href: String, origin: String): SearchResponse? {
        if (href.isBlank()) return null
        val url = resolve(origin, href)
        val name = nameFromUrl(href)
        return if (isVideo(href)) getVideoSearchResponse(name, url)
        else getFolderSearchResponse(name, url, isTvSeries(url))
    }

    private suspend fun getGroupedPostResult(items: List<SourcedRow>): SearchResponse? =
        coroutineScope {
            if (items.isEmpty()) return@coroutineScope null

            val title = cleanTitle(rowName(items.first().row))
            val variants = items.map {
                PlaybackVariant(it.url(), resolveQuality(rowName(it.row), it.qualityHint))
            }.distinctBy { it.url }.sortedByDescending { it.quality }

            if (variants.isEmpty()) return@coroutineScope null

            val groupedData = GroupedMovieData(title, variants)
            val metaTask = async { getExternalMetadata(title, false) }
            val posterTask = async { getLocalPoster(variants.first().url) }
            val meta = metaTask.await()
            val poster = meta.poster() ?: posterTask.await()

            newMovieSearchResponse(title, groupedData.toJson(), TvType.Movie) {
                this.posterUrl = poster
                this.score = Score.from10(meta?.voteAverage)
            }
        }

    private suspend fun getGroupedSearchResult(items: List<SearchHit>): SearchResponse? =
        coroutineScope {
            if (items.isEmpty()) return@coroutineScope null

            val variants = items.map {
                val url = resolve(it.origin, it.href)
                val filename = nameFromUrl(it.href)
                PlaybackVariant(url, resolveQuality(filename))
            }.distinctBy { it.url }
                .sortedByDescending { it.quality }

            if (variants.isEmpty()) return@coroutineScope null

            val title = cleanTitle(nameFromUrl(items.first().href))
            val groupedData = GroupedMovieData(title, variants)

            val metaTask = async { getExternalMetadata(title, false) }
            val posterTask = async { getLocalPoster(variants.first().url) }
            val meta = metaTask.await()
            val poster = meta.poster() ?: posterTask.await()

            newMovieSearchResponse(title, groupedData.toJson(), TvType.Movie) {
                this.posterUrl = poster
                this.score = Score.from10(meta?.voteAverage)
            }
        }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse = coroutineScope {
        val sourced = if (request.data == autoTvCategory) {
            getAllTvSeriesFolders()
        } else {
            request.data.split("|").filter { it.isNotBlank() }
                .map { url -> async { getRows(url) } }.awaitAll().flatten()
        }

        val yearFolders = sourced.filter {
            isFolder(it.row) && yearFolderRegex.matches(rowName(it.row))
        }
        val yearFolderUrls = yearFolders.map { it.url() }.toSet()

        val directPosts = sourced.filter {
            it.url() !in yearFolderUrls &&
                !(isFolder(it.row) && yearFolderRegex.matches(rowName(it.row)))
        }

        val yearPosts = yearFolders.map { folder ->
            async {
                val href = rowHref(folder.row)
                if (href.isBlank()) emptyList()
                else getRows(resolve(folder.origin, href), folder.qualityHint)
            }
        }.awaitAll().flatten()

        val expandedPosts = expandCollectionFolders(
            (directPosts + yearPosts).distinctBy { it.url() }
        )

        val groupedPosts = expandedPosts.groupBy {
            if (isTvSeries(it.url())) "TV:${it.url()}" else "MOVIE:${groupKey(it)}"
        }.values.map { group ->
            group.distinctBy { it.url() }
        }.sortedByDescending { group ->
            group.maxOfOrNull {
                it.row.select("td.fb-d").text().trim()
            }.orEmpty()
        }

        val start = (page.coerceAtLeast(1) - 1) * pageSize
        val pagePosts = groupedPosts.drop(start).take(pageSize)

        val home = pagePosts.map { group ->
            async {
                val first = group.first()
                if (isTvSeries(first.url())) {
                    getSearchResult(rowHref(first.row), first.origin)
                } else {
                    getGroupedPostResult(group)
                }
            }
        }.awaitAll().filterNotNull()

        newHomePageResponse(request.name, home, start + pagePosts.size < groupedPosts.size)
    }

    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        val escapedQuery = query
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")

        val hits = servers.map { server ->
            async {
                try {
                    val body = """
                        {"action":"get","search":{"href":"/${server.name}/","pattern":"$escapedQuery","ignorecase":true}}
                    """.trimIndent().toRequestBody("application/json".toMediaType())

                    val response = app.post(
                        "${server.root}/",
                        requestBody = body
                    ).text

                    AppUtils.parseJson<SearchResult>(response).search
                        .filter { it.size == null || isVideo(it.href) }
                        .take(40)
                        .map { SearchHit(it.href, originOf(server.root)) }
                } catch (_: Exception) {
                    emptyList()
                }
            }
        }.awaitAll().flatten().distinctBy {
            resolve(it.origin, it.href)
        }

        val videoHits = hits.filter { isVideo(it.href) }
        val folderHits = hits.filter { !isVideo(it.href) }

        val videoGroups = videoHits.groupBy {
            searchGroupKey(nameFromUrl(it.href))
        }

        val videoKeys = videoGroups.keys

        val groupedResults = videoGroups.values.mapNotNull { group ->
            getGroupedSearchResult(group)
        }

        val folderResults = folderHits
            .filter { searchGroupKey(nameFromUrl(it.href)) !in videoKeys }
            .mapNotNull { hit ->
                getSearchResult(hit.href, hit.origin)
            }

        (groupedResults + folderResults).distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse = coroutineScope {
        if (url.trimStart().startsWith("{")) {
            val grouped = try {
                AppUtils.parseJson<GroupedMovieData>(url)
            } catch (_: Exception) {
                null
            }

            if (grouped != null && grouped.variants.isNotEmpty()) {
                val meta = getExternalMetadata(grouped.title, false, fullDetails = true)
                val poster = findPoster(meta, grouped.variants.first().url)
                val qualities = grouped.variants.map { it.quality }
                    .filter { it != Qualities.Unknown.value }
                    .distinct().sortedDescending().map { qualityLabel(it) }

                return@coroutineScope newMovieLoadResponse(
                    grouped.title, url, TvType.Movie, url
                ) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = meta.backdrop()
                    this.plot = meta?.overview
                    this.year = meta?.releaseDate?.substringBefore("-")?.toIntOrNull()
                    this.score = Score.from10(meta?.voteAverage)
                    this.tags = if (qualities.isNotEmpty()) listOf("Quality:") + qualities else emptyList()
                    meta?.id?.let { addTMDbId(it.toString()) }
                    addActors(meta.actors())
                }
            }
        }

        if (isVideo(url)) {
            val raw = nameFromUrl(url)
            val cleaned = cleanTitle(raw)
            val meta = getExternalMetadata(cleaned, false, fullDetails = true)

            return@coroutineScope newMovieLoadResponse(
                cleaned, url, TvType.Movie, url
            ) {
                this.posterUrl = meta.poster()
                this.backgroundPosterUrl = meta.backdrop()
                this.plot = meta?.overview
                this.year = meta?.releaseDate?.substringBefore("-")?.toIntOrNull()
                this.score = Score.from10(meta?.voteAverage)
                meta?.id?.let { addTMDbId(it.toString()) }
                addActors(meta.actors())
            }
        }

        val rawName = nameFromUrl(url)
        val origin = originOf(url)
        val isTv = isTvSeries(url)

        val docTask = async { app.get(url).document }
        val metaTask = async { getExternalMetadata(rawName, isTv, fullDetails = true) }
        val doc = docTask.await()
        val meta = metaTask.await()
        val rows = doc.select("tbody > tr:gt(1)")

        val images = mutableListOf<String>()
        for (row in rows) {
            val href = row.select("td.fb-n > a").attr("href")
            if (imageRegex.containsMatchIn(href)) images.add(href)
        }

        val localPosterName = images.firstOrNull {
            it.contains("a_al_", true) || it.contains("a11", true) ||
                it.contains("poster", true) || it.contains("folder", true)
        } ?: images.firstOrNull()

        val localPoster = localPosterName?.let { resolve(origin, it) }
        val poster = meta.poster() ?: localPoster

        if (isTv) {
            val episodes = mutableListOf<Episode>()

            val seasonFolders = rows.filter { isFolder(it) }.mapNotNull { row ->
                val folderName = rowName(row)
                val href = rowHref(row)
                if (href.isBlank()) null else folderName to resolve(origin, href)
            }

            episodes.addAll(
                extractEpisodes(
                    rows.filter { !isFolder(it) && isVideo(rowHref(it)) },
                    origin,
                    1
                )
            )

            val extractedSeasons = seasonFolders.mapIndexed { index, folder ->
                async {
                    val (folderName, folderUrl) = folder
                    val season = Regex("""(?i)(?:season|s)\s*0*(\d+)""")
                        .find(folderName)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: index + 1
                    extractSeason(folderUrl, season)
                }
            }.awaitAll().flatten()

            episodes.addAll(extractedSeasons)

            return@coroutineScope newTvSeriesLoadResponse(
                rawName, url, TvType.TvSeries,
                episodes.distinctBy { it.data }.toMutableList()
            ) {
                this.posterUrl = poster
                this.backgroundPosterUrl = meta.backdrop()
                this.plot = meta?.overview
                this.year = (meta?.firstAirDate ?: meta?.releaseDate)
                    ?.substringBefore("-")?.toIntOrNull()
                this.score = Score.from10(meta?.voteAverage)
                meta?.id?.let { addTMDbId(it.toString()) }
                addActors(meta.actors())
            }
        }

        val fileLink = rows.firstOrNull {
            isVideo(rowHref(it))
        }?.let { resolve(origin, rowHref(it)) }

        val raw = fileLink?.let { nameFromUrl(it) } ?: rawName
        val cleaned = cleanTitle(raw)

        newMovieLoadResponse(
            cleaned, url, TvType.Movie, fileLink ?: url
        ) {
            this.posterUrl = poster
            this.backgroundPosterUrl = meta.backdrop()
            this.plot = meta?.overview
            this.year = meta?.releaseDate?.substringBefore("-")?.toIntOrNull()
            this.score = Score.from10(meta?.voteAverage)
            meta?.id?.let { addTMDbId(it.toString()) }
            addActors(meta.actors())
        }
    }

    private fun extractEpisodes(
        rows: List<Element>,
        origin: String,
        seasonNumber: Int
    ): List<Episode> {
        return rows.mapIndexed { index, row ->
            newEpisode(resolve(origin, rowHref(row))) {
                this.name = rowName(row)
                this.season = seasonNumber
                this.episode = index + 1
            }
        }
    }

    private suspend fun extractSeason(url: String, seasonNumber: Int): List<Episode> = try {
        val origin = originOf(url)
        val rows = app.get(url).document.select("tbody > tr:gt(1)")
        extractEpisodes(
            rows.filter { !isFolder(it) && isVideo(rowHref(it)) },
            origin,
            seasonNumber
        )
    } catch (_: Exception) {
        emptyList()
    }

    private suspend fun emitVideoLink(
        url: String,
        quality: Int,
        name: String,
        callback: (ExtractorLink) -> Unit
    ) {
        callback(
            newExtractorLink(this.name, name, url = url, type = ExtractorLinkType.VIDEO) {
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
        if (data.trimStart().startsWith("{")) {
            val grouped = try {
                AppUtils.parseJson<GroupedMovieData>(data)
            } catch (_: Exception) {
                null
            }

            if (grouped != null && grouped.variants.isNotEmpty()) {
                for (variant in grouped.variants) {
                    val videoUrl = if (isVideo(variant.url)) {
                        variant.url
                    } else {
                        getRows(variant.url).firstOrNull {
                            !isFolder(it.row) && isVideo(rowHref(it.row))
                        }?.url() ?: continue
                    }

                    val quality = if (variant.quality != Qualities.Unknown.value) {
                        variant.quality
                    } else {
                        resolveQuality(videoUrl)
                    }

                    emitVideoLink(videoUrl, quality, this.name, callback)
                }
                return true
            }
        }

        val videoUrl = if (isVideo(data)) {
            data
        } else {
            getRows(data).firstOrNull {
                !isFolder(it.row) && isVideo(rowHref(it.row))
            }?.url() ?: return false
        }

        val raw = nameFromUrl(videoUrl)
        val cleaned = cleanTitle(raw)
        emitVideoLink(videoUrl, resolveQuality(raw), this.name, callback)
        return true
    }

    data class SearchResult(val search: List<Search>)
    data class Search(
        val fetched: Boolean,
        val href: String,
        val managed: Boolean,
        val size: Long?,
        val time: Long
    )
}
