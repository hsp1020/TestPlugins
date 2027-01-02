package com.hsp1020.elevate

import android.app.Application
import com.hsp1020.homecompose.ComposeHomeBridge
import com.hsp1020.homecompose.ProviderDialog
import com.hsp1020.homecompose.hero.ElevateComposeHero
import com.hsp1020.homecompose.hero.HeroPresentation
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream4.compose.ImmutableSearchResponse
import kotlinx.coroutines.CancellationException
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream4.compose.SearchResponseOperation
import java.io.Closeable

/** Only the home card features with a matching native Compose callback.
 * Other home hooks remain independent; no synthetic state or navigation. */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal class HomeFeatureController(
    app: Application,
    private var originalRatios: Boolean,
    private var liveAutoplay: Boolean,
    private var providerOrder: SearchProviderOrderHook?,
    private var ratings: ElevateEnhancedRatings?,
    private var metadata: ElevateMetadataSwap?,
    private var plot: ElevatePlotTranslationHook?,
    private var heroConfig: List<Any?>,
) : Closeable {
    // This cache API is present in the installed host, but not in the plugin compile API.
    // Resolve the exact host method once without calling load() again.
    private val findHeroCache by lazy {
        runCatching {
            APIRepository.Companion.javaClass.getMethod("findCache", String::class.java, String::class.java)
        }.getOrNull()
    }

    private fun cachedHero(response: ImmutableSearchResponse): LoadResponse? =
        runCatching {
            getApiFromNameNull(response.apiName)?.let { api ->
                findHeroCache?.invoke(APIRepository.Companion, api.name, api.fixUrl(response.url)) as? LoadResponse
            }
        }.getOrNull()

    private val hero = ElevateComposeHero(
        { ratings },
        { owner, response -> (owner as ElevateEnhancedRatings).fetchComposeHero(response, cachedHero(response)) },
        { owner, values, size -> (owner as ElevateEnhancedRatings).decorateComposeHero(values, size) },
        { heroConfig.takeIf { metadata != null || plot != null } },
        { response -> runCatching { metadata?.shouldSwapComposeHero(response, cachedHero(response)) == true }.getOrDefault(false) },
        { response ->
            val fallback = HeroPresentation(response, response.syncData["logo_foreign_language"] == "true", false)
            try { metadata?.swapComposeHero(response, cachedHero(response)) ?: fallback }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { fallback }
        },
        { display, originalTitle ->
            try { plot?.translateComposeHero(display, originalTitle) ?: display }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { display }
        }
    )
    private val intrinsic = mapOf(
        "intrinsicRatio" to true, "intrinsicLandscapeOnly" to true,
        "landscapeThreshold" to 1f, "intrinsicDisplayRatio" to false
    )
    private val interceptRow = mapOf("interceptRow" to true)

    private val registration = ComposeHomeBridge.register(
            application = app,
            owner = "Elevate",
            fallbackPresentation = true,
            presentationWithContext = { card, role ->
                val resume = role == "resume"
                val catalog = role == "home" || role == "expanded"
                val expanded = role == "expanded" || role == "resume-expanded"
                val ratio = originalRatios && !card.posterUrl.isNullOrBlank() &&
                    (resume || expanded)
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
            providerOrderActive = { providerOrder != null },
            providerDialogRenderer = ProviderDialog.renderer({ providerOrder?.composeRank(it) }, ::saveProviderOrder),
            heroRenderer = hero.renderer,
            heroActive = { ratings != null || metadata != null || plot != null },
        )

    private fun saveProviderOrder(names: List<String>) {
        providerOrder?.saveComposeOrder(names)
        registration.refresh()
    }

    fun update(originalRatios: Boolean, liveAutoplay: Boolean,
               providerOrder: SearchProviderOrderHook?, ratings: ElevateEnhancedRatings?,
               metadata: ElevateMetadataSwap?, plot: ElevatePlotTranslationHook?,
               heroConfig: List<Any?>) {
        if (this.originalRatios == originalRatios && this.liveAutoplay == liveAutoplay &&
            this.providerOrder === providerOrder && this.ratings === ratings &&
            this.metadata === metadata && this.plot === plot && this.heroConfig == heroConfig) return
        this.originalRatios = originalRatios
        this.liveAutoplay = liveAutoplay
        this.providerOrder = providerOrder
        this.ratings = ratings
        this.metadata = metadata
        this.plot = plot
        this.heroConfig = heroConfig
        registration.refresh()
    }

    override fun close() = registration.close()
}
