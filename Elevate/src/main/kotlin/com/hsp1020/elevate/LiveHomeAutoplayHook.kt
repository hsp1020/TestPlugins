package com.hsp1020.elevate

import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.result.START_ACTION_LOAD_EP
import com.lagradost.cloudstream3.utils.AppContextUtils.loadSearchResult

/** Native live playback from the Compose Home card. */
internal fun launchLiveHomeCard(card: SearchResponse): Boolean {
    if (card.type != TvType.Live) return false
    val api = getApiFromNameNull(card.apiName) ?: return false
    if (PipLibraryNavigation.switchLiveInPip(card)) return true
    val id = card.url.replace(api.mainUrl, "").replace("/", "").hashCode()
    loadSearchResult(card, START_ACTION_LOAD_EP, id)
    return true
}
