package com.hsp1020.elevate

import android.net.Uri

internal enum class PosterService(val title: String, val host: String) {
    RPDB("RPDB", "api.ratingposterdb.com"),
    XRDB("XRDB", "xrdb.elfhosted.com"),
    OPDB("OpenPosterDB", "openposterdb.com"),
    AIORATINGS("AIORatings", "api.aioratings.com"),
    TOP_POSTERS("TOP Posters", "api.top-posters.com"),
    EASY_RATINGS("EasyRatingsDB", "easyratingsdb.com")
}

internal data class PosterIds(
    val imdb: String? = null,
    val tmdb: String? = null,
    val mal: String? = null,
    val anilist: String? = null,
    val kitsu: String? = null
) {
    val available get() = imdb != null || tmdb != null ||
        mal != null || anilist != null || kitsu != null

    suspend fun preferImdb(movie: Boolean, origin: String): PosterIds {
        if (imdb != null || tmdb == null) return this
        return copy(imdb = ElevateIdResolver.imdbForTmdb(tmdb, movie, origin))
    }
}

internal fun animePosterProvider(host: String?) = when (host) {
    "myanimelist.net" -> "mal"
    "anilist.co" -> "anilist"
    "kitsu.app", "kitsu.io" -> "kitsu"
    else -> null
}

/** Only source identities, not incidental MAL/AniList/Kitsu metadata IDs. */
internal fun xrdbOriginalAnimeId(url: String, syncId: String? = null): String? {
    val pattern = Regex("^(${ElevateMediaIdentity.animePrefixPattern}):([1-9][0-9]*)$", RegexOption.IGNORE_CASE)
    fun explicit(value: String?): String? = value?.trim()?.let(pattern::matchEntire)
        ?.let { "${it.groupValues[1].lowercase()}:${it.groupValues[2]}" }

    explicit(url)?.let { return it }
    fun pathId(value: String?): String? {
        if (value.isNullOrBlank()) return null
        return runCatching { Uri.parse(value).pathSegments }.getOrNull()
            ?.asReversed()?.firstNotNullOfOrNull { segment ->
                explicit(Uri.decode(segment).removeSuffix(".json"))
            }
    }
    val json = runCatching { org.json.JSONObject(url) }.getOrNull()
    for (field in listOf("id", "url", "syncId")) {
        val value = json?.optString(field)
        explicit(value)?.let { return it }
        pathId(value)?.let { return it }
    }
    pathId(url)?.let { return it }
    val uri = runCatching { Uri.parse(url) }.getOrNull()
    val kind = animePosterProvider(uri?.host?.lowercase()?.removePrefix("www."))
    if (kind != null && uri?.pathSegments?.firstOrNull() == "anime") {
        val numeric = uri.pathSegments.getOrNull(1)?.toLongOrNull()
            ?: syncId?.toLongOrNull()
        if (numeric != null && numeric > 0L) return "${kind}:${numeric}"
    }
    return explicit(syncId)
}

internal data class PosterConfig(
    val service: PosterService,
    val key: String,
    val xrdbProfile: String,
    val xrdbBase: String,
    val xrdbRenderKey: String,
    val xrdbVersionOverride: String
) {
    val ready get() = if (service == PosterService.XRDB) xrdbBase.isNotBlank() else key.isNotBlank()

    fun fallback(ids: PosterIds, movie: Boolean, version: String?, allowAnime: Boolean = false): String? =
        if (ids.imdb != null && (allowAnime || ids.tmdb != null))
            image(ids.copy(imdb = null), movie, version) else null

    fun image(
        ids: PosterIds, isMovie: Boolean, version: String? = null,
        originalAnimeId: String? = null
    ): String? {
        if (!ready || (!ids.available && (service != PosterService.XRDB ||
                originalAnimeId == null))) return null
        val kind = if (isMovie) "movie" else "series"
        if (service == PosterService.XRDB) {
            val base = Uri.parse(xrdbBase.trim().trimEnd('/'))
            if (base.scheme != "https" || base.host.isNullOrBlank() ||
                !base.userInfo.isNullOrBlank() || !base.query.isNullOrBlank() ||
                !base.fragment.isNullOrBlank()) return null
            val artworkId = originalAnimeId ?: ids.imdb
                ?: ids.tmdb?.let { "tmdb:${kind}:${it}" }
                ?: ids.mal?.let { "mal:${it}" }
                ?: ids.anilist?.let { "anilist:${it}" }
                ?: ids.kitsu?.let { "kitsu:${it}" }
                ?: return null
            return base.buildUpon().appendPath("poster").appendPath(artworkId)
                .apply {
                    if (xrdbProfile.isNotBlank()) appendQueryParameter("config", xrdbProfile)
                    if (xrdbRenderKey.isNotBlank()) appendQueryParameter("key", xrdbRenderKey)
                    if (version != null) appendQueryParameter("v", version)
                }.build().toString()
        }
        if (ids.imdb == null && ids.tmdb == null) return null
        val type = if (ids.imdb != null) "imdb" else "tmdb"
        val id = ids.imdb ?: "${kind}-${ids.tmdb ?: return null}"
        val url = when (service) {
            PosterService.RPDB, PosterService.OPDB, PosterService.AIORATINGS ->
                "https://${service.host}/${Uri.encode(key)}/${type}/poster-default/${id}.jpg"
            PosterService.TOP_POSTERS ->
                "https://${service.host}/${Uri.encode(key)}/${type}/poster/${id}.jpg"
            PosterService.EASY_RATINGS -> {
                val externalId = ids.imdb ?: "tmdb:${ids.tmdb ?: return null}"
                "https://${service.host}/${Uri.encode(key)}/poster/${externalId}.jpg?type=${kind}"
            }
            PosterService.XRDB -> return null
        }
        val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        return url.takeIf { parsed.scheme == "https" && !parsed.host.isNullOrBlank() }
    }
}
