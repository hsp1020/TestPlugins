package com.hsp1020.elevate

import android.app.Application
import com.hsp1020.homecompose.ComposeHomeBridge
import com.hsp1020.homecompose.hero.ElevateComposeHero
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream4.compose.SearchResponseOperation
import java.io.Closeable

/** Only the home card features with a matching native Compose callback.
 * Other home hooks remain independent; no synthetic state or navigation. */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal class ElevateComposeHome(
    app: Application,
    private var originalRatios: Boolean,
    private var liveAutoplay: Boolean,
    private var providerOrder: SearchProviderOrderHook?,
    private var phoneLayout: Boolean,
    private var ratings: ElevateEnhancedRatings?,
) : Closeable {
    private val hero = ElevateComposeHero(
        { phoneLayout }, { ratings },
        { owner, response -> (owner as ElevateEnhancedRatings).fetchComposeHero(response) },
        { owner, values, size -> (owner as ElevateEnhancedRatings).decorateComposeHero(values, size) }
    )
    private val intrinsic = mapOf(
        "intrinsicRatio" to true, "intrinsicLandscapeOnly" to true,
        "landscapeThreshold" to 1f, "intrinsicDisplayRatio" to false
    )
    private val interceptRow = mapOf("interceptRow" to true)

    private val registration = ComposeHomeBridge.register(
            application = app,
            owner = "Elevate",
            presentationWithContext = { card, role ->
                val resume = role == "resume"
                val catalog = role == "home" || role == "expanded"
                val expanded = role == "expanded" || role == "resume-expanded"
                val ratio = originalRatios && !card.posterUrl.isNullOrBlank() &&
                    (resume || (expanded && card.apiName != "YouTube" && card.apiName != "Anilife" &&
                        !ElevateHostAccess.isStremio(card.apiName)))
                val click = liveAutoplay && catalog && card.type == TvType.Live
                when {
                    ratio && click -> intrinsic + interceptRow
                    ratio -> intrinsic
                    click -> interceptRow
                    else -> null
                }
            },
            rowIntercept = click@{ action, row ->
                // The native continue-watching, hero, long press and other actions
                // do not opt into the old catalog autoplay behavior.
                if (!liveAutoplay || row == null ||
                    action.operation != SearchResponseOperation.Open ||
                    action.response.type != TvType.Live) return@click false
                val card = action.response
                if (row.items.none { it.uuid == card.uuid }) return@click false
                val api = getApiFromNameNull(card.apiName) ?: return@click false
                val response = api.newLiveSearchResponse(card.name, card.url, TvType.Live, false) {
                    posterUrl = card.posterUrl
                    posterHeaders = card.posterHeaders
                    id = card.id
                    quality = card.quality
                    score = card.score
                    lang = card.language
                }
                launchLiveHomeCard(response)
            },
            providerRank = { providerOrder?.composeRank(it) },
            providerOrderSave = { providerOrder?.saveComposeOrder(it) },
            providerOrderActive = { providerOrder != null },
            heroRenderer = hero.renderer,
            heroActive = { phoneLayout || ratings != null },
        )

    fun update(originalRatios: Boolean, liveAutoplay: Boolean,
               providerOrder: SearchProviderOrderHook?, phoneLayout: Boolean,
               ratings: ElevateEnhancedRatings?) {
        if (this.originalRatios == originalRatios && this.liveAutoplay == liveAutoplay &&
            this.providerOrder === providerOrder && this.phoneLayout == phoneLayout && this.ratings === ratings) return
        this.originalRatios = originalRatios
        this.liveAutoplay = liveAutoplay
        this.providerOrder = providerOrder
        this.phoneLayout = phoneLayout
        this.ratings = ratings
        registration.refresh()
    }

    override fun close() = registration.close()
}
