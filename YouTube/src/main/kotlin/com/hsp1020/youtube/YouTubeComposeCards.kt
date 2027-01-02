package com.hsp1020.youtube

import android.app.Application
import com.hsp1020.homecompose.ComposeHomeBridge
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream4.compose.ImmutableSearchResponse
import com.lagradost.cloudstream4.compose.SearchResponseOperation
import java.io.Closeable

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal object YouTubeComposeCards {
    private val title = mapOf("intrinsicRatio" to false, "titleLines" to 4, "titleMinLines" to 4)
    private val short = mapOf("intrinsicRatio" to false, "horizontal" to false, "aspectRatio" to 9f / 16f, "titleLines" to 4, "titleMinLines" to 4)
    private val video = mapOf("intrinsicRatio" to false, "horizontal" to true, "aspectRatio" to 16f / 9f, "titleLines" to 4, "titleMinLines" to 4)
    private val resumeShort = short - setOf("aspectRatio", "titleLines", "titleMinLines")
    private val resumeVideo = video - setOf("aspectRatio", "titleLines", "titleMinLines")

    fun register(app: Application, play: (SearchResponse) -> Boolean): Closeable =
        ComposeHomeBridge.register(
            application = app,
            owner = "YouTube",
            presentationWithContext = { card, role ->
                val base = when {
                    card.apiName != "YouTube" -> null
                    role == "resume-expanded" -> when {
                        card.url.contains("/shorts/") -> resumeShort
                        card.url.contains("/watch?v=") -> resumeVideo
                        else -> mapOf("intrinsicRatio" to false)
                    }
                    role !in setOf("home", "expanded") -> null
                    card.url.contains("/shorts/") -> short
                    card.url.contains("/watch?v=") -> video
                    else -> title
                }
                if (card.apiName != "YouTube" || role !in setOf("home", "expanded", "resume", "resume-expanded")) base
                else {
                    val isResume = role == "resume" || role == "resume-expanded"
                    val presentation = YoutubeProvider.cardPresentation(card.name, card.url, isResume,
                        card.watchEpisode?.episode, card.watchPosition?.duration?.inWholeSeconds)
                    if (presentation == null || (!presentation.hasBadges && presentation.title == card.name)) base
                    else buildMap<String, Any?> {
                        base?.let(::putAll)
                        if (presentation.hasBadges) put("posterBadges", listOf(presentation.topLeft, presentation.topRight, presentation.bottomLeft, presentation.bottomRight))
                        if (presentation.title != card.name) put("displayTitle", presentation.title)
                        if (presentation.preferLeft) put("posterBadgePreferLeft", true)
                    }
                }
            },
            rowIntercept = intercept@{ result, clickedRow ->
                if (result.operation != SearchResponseOperation.Open) return@intercept false
                val card = result.response
                val shorts = card.url.contains("/shorts/")
                if (card.apiName != "YouTube" ||
                    (!shorts && !card.url.contains("/watch?v=")) ||
                    card.url.contains("list=")) return@intercept false

                // Only actual native catalog rows, including their expanded sheet. Leave
                // hero/continue-watching/search and browser/metadata actions native.
                val row = clickedRow ?: return@intercept false
                val position = row.items.indexOfFirst { it.uuid == card.uuid }
                if (position < 0) return@intercept false
                if (YoutubeUtils.extractYoutubeId(card.url) == null) return@intercept false
                val api = APIHolder.getApiFromNameNull("YouTube") as? YoutubeProvider
                    ?: return@intercept false
                fun asCard(item: ImmutableSearchResponse): SearchResponse =
                    api.composeHomeCard(item.name, item.url, item.posterUrl)

                // Preserve the exact XML Home click queue cap and clicked-row order.
                if (shorts && card.url.contains("ctx=home")) {
                    val selected = row.items.asSequence()
                        .drop((position - 199).coerceAtLeast(0))
                        .filter { it.apiName == "YouTube" && it.url.contains("/shorts/") }
                        .take(200).map(::asCard).toList()
                    YoutubeProvider.rememberVisibleHomeShorts(card.url, selected)
                }
                play(asCard(card))
            },
        )
}
