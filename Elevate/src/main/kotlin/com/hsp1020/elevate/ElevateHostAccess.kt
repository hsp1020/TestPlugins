package com.hsp1020.elevate

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.ui.player.FullScreenPlayer
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.ResultViewModel2

/** Cache host members only. Never hold the model, player or an optional provider. */
internal object ElevateHostAccess {
    private fun field(owner: Class<*>, name: String) = runCatching {
        owner.getDeclaredField(name).apply { isAccessible = true }
    }.getOrNull()

    val response by lazy { field(ResultViewModel2::class.java, "currentResponse") }
    val episodes by lazy { field(ResultViewModel2::class.java, "currentEpisodes") }
    val sourceDialog by lazy { field(FullScreenPlayer::class.java, "selectSourceDialog") }
    val subtitleDialog by lazy { field(FullScreenPlayer::class.java, "selectSubtitlesDialog") }
    val autoLanguage by lazy { field(GeneratorPlayer::class.java, "preferredAutoSelectSubtitles") }
    private val link by lazy { field(GeneratorPlayer::class.java, "currentSelectedLink") }
    fun currentLink(player: GeneratorPlayer) = runCatching {
        link?.get(player) as? com.lagradost.cloudstream3.ui.player.VideoLink
    }.getOrNull()
    val selected by lazy { field(GeneratorPlayer::class.java, "currentSelectedSubtitles") }
    val quality by lazy { field(FullScreenPlayer::class.java, "currentQualityProfile") }
    val loadLink by lazy {
        GeneratorPlayer::class.java.getDeclaredMethod("loadLink", Pair::class.java,
            Boolean::class.javaPrimitiveType!!).apply { isAccessible = true }
    }
    private val setSubtitles by lazy {
        GeneratorPlayer::class.java.getDeclaredMethod("setSubtitles", SubtitleData::class.java,
            Boolean::class.javaPrimitiveType!!).apply { isAccessible = true }
    }

    fun select(player: GeneratorPlayer, sub: SubtitleData?) =
        setSubtitles.invoke(player, sub, false) as? Boolean

    private const val STREMIO = "com.hsp1020.StremioC"
    fun isStremio(api: String?, provider: String? = null): Boolean {
        if (api.isNullOrBlank()) return false
        if (api.equals("StremioC", true)) return true
        if (provider != null) return provider == STREMIO
        return runCatching {
            APIHolder.allProviders.any { it.name == api && it.javaClass.name == STREMIO }
        }.getOrDefault(false)
    }

    fun stremioMap(name: String): Map<*, *>? = runCatching {
        val provider = APIHolder.allProviders.firstOrNull { it.javaClass.name == STREMIO }
            ?: return@runCatching null
        field(provider.javaClass, name)?.get(null) as? Map<*, *>
    }.getOrNull()
}
