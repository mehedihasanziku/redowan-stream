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
    private val logEndpoint = "https://cors-bypass-hell-deamon.cfrules.workers.dev/?url=https://dev-cwv-vitals.pantheonsite.io/wp-content/plugins/cooldude/dhakaflix-log.php"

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
