package com.hsp1020

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.appcompat.app.AppCompatActivity
import com.hsp1020.homecompose.ComposeHomeBridge
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream4.compose.ImmutableHomePageList
import com.lagradost.cloudstream4.compose.ImmutableSearchResponse
import com.lagradost.cloudstream4.compose.SearchResponseOperation
import com.lagradost.cloudstream4.viewmodels.HomeAction
import com.lagradost.cloudstream4.viewmodels.HomeState
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.*
import java.io.Closeable
import kotlin.uuid.Uuid

/** Collection folder tiles exist only in the renderer: never expose them to provider load(),
 * the native hero loader, pagination, bookmarks or playback. */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal class StremioComposeHome(
    application: Application,
    private val openCatalog: (AppCompatActivity, CatalogShortcutTarget, CatalogHomeSnapshot?) -> Unit
) : Closeable {
    private val prefs = application.getSharedPreferences("StremioC", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private data class FolderTile(
        val folder: StremioCollectionFolder,
        val response: ImmutableSearchResponse,
        val shortcut: CatalogShortcutTarget,
        val snapshot: CatalogHomeSnapshot
    )
    private data class CollectionRow(
        val row: ImmutableHomePageList,
        val shortcut: CatalogShortcutTarget,
        val snapshot: CatalogHomeSnapshot,
        val presentation: CollectionPresentation,
        val anchorName: String?,
        val tiles: List<FolderTile>
    )
    private var provider: StremioC? = null
    private var job: Job? = null
    private var generation = 0
    private var loaded = emptyList<CollectionRow>()
    private var isLoading = false
    private var preferenceUpdate: Job? = null
    private val registration = ComposeHomeBridge.register(
        application, "StremioC", presentationWithContext = { card, role ->
            when (role) {
                "home", "expanded" -> presentation(card)
                "resume-expanded" -> if (isProvider(card)) mapOf("intrinsicRatio" to false) else null
                else -> null
            }
        },
        interceptWithState = ::intercept, rows = ::rows, rowPlacement = ::placement
    )

    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        val selected = provider ?: return@OnSharedPreferenceChangeListener
        val addon = stremioCatalogKey(selected.mainUrl)
        if (key == null || key == "catalog_order_$addon" ||
            key.startsWith("tab_enabled_${addon}_") || key.startsWith("tab_home_${addon}_")) {
            preferenceUpdate?.cancel(null)
            preferenceUpdate = scope.launch { invalidate() }
        }
    }
    init { prefs.registerOnSharedPreferenceChangeListener(preferenceListener) }

    fun invalidate() {
        val selected = provider ?: return
        selected.invalidateCollectionExport()
        load(selected)
        registration.refresh()
    }

    fun providersReloaded() {
        // Provider registration replaces the MainAPI instances. Resolve the current instance
        // and discard the old snapshot, including collection-only catalog changes which
        // cannot be detected from the native media mainPage list.
        val selected = provider?.name?.let { APIHolder.getApiFromNameNull(it) as? StremioC }
            ?.takeIf { it.hasMainPage }
        if (selected !== provider) load(selected)
        registration.refresh()
    }

    private fun load(selected: StremioC?) {
        generation++
        val epoch = generation
        job?.cancel(null)
        provider = selected
        loaded = emptyList()
        if (selected == null) return
        job = scope.launch {
            val data = loadStremioCollectionRows(prefs, selected)
            if (epoch != generation || provider !== selected) return@launch
            loaded = createRows(selected, data)
            registration.refresh()
        }
    }

    private fun rows(state: HomeState): List<ImmutableHomePageList> {
        val selected = state.activeApi?.let { APIHolder.getApiFromNameNull(it) as? StremioC }
            ?.takeIf { it.hasMainPage }
        val reload = state.isLoading && !isLoading && provider === selected && selected != null
        isLoading = state.isLoading
        if (selected !== provider || reload) {
            // The loader runs asynchronously; only the desired provider and generation
            // are changed here, never the native HomeState or Compose state.
            if (reload) selected.invalidateCollectionExport()
            load(selected)
            return emptyList()
        }
        if (state.isLoading || selected == null) return emptyList()
        return loaded.map { it.row }
    }

    private fun createRows(
        source: StremioC,
        result: List<Pair<StremioC.Catalog, Pair<List<StremioCollectionFolder>, Int>>>
    ): List<CollectionRow> {
        val anchorNames = source.mainPage.associate { entry ->
            val route = entry.data.substringAfter("/catalog/", "")
            val type = Uri.decode(route.substringBefore('/'))
            val id = Uri.decode(route.substringAfter('/', "").substringBefore('/').removeSuffix(".json"))
            (id to type) to entry.name
        }
        return result.filter { it.second.first.isNotEmpty() }
            .sortedByDescending { it.second.first.first().presentation.pinToTop }
            .mapIndexedNotNull { order, (catalog, page) ->
                val (folders, count) = page
                val style = folders.first().presentation
                val anchor = if (style.pinToTop) null else
                    style.afterId?.let { id -> style.afterType?.let { type -> anchorNames[id to type] } }
                val catalogId = catalog.id ?: return@mapIndexedNotNull null
                val genre = catalog.homeGenre() ?: if (catalog.requiresExtra("genre"))
                    catalog.browseGenres().firstOrNull() else null
                val target = CatalogShortcutTarget(source.mainUrl, "collection", catalogId, genre)
                val snapshot = CatalogHomeSnapshot(target, emptyList(), count,
                    catalog.supportsExtra("skip") && count > 0 && folders.isNotEmpty(), folders)
                val tiles = folders.map { folder ->
                    val id = Uuid.random()
                    val itemTarget = target.copy(folderId = folder.id)
                    FolderTile(folder, ImmutableSearchResponse(
                        uuid = id, name = folder.title, url = "stremioc-collection:$id",
                        apiName = source.name, type = null, posterUrl = folder.cover
                    ), itemTarget, snapshot.copy(target = itemTarget))
                }
                CollectionRow(ImmutableHomePageList(
                    order = order, name = catalog.name ?: catalogId, uuid = Uuid.random(),
                    isEnabled = true, page = 1, hasNext = false, isLoading = false,
                    isHorizontalImages = false, items = tiles.map { it.response }.toPersistentList(),
                    apiName = source.name
                ), target, snapshot, style, anchor, tiles)
            }
    }

    private fun tileFor(response: ImmutableSearchResponse): FolderTile? =
        loaded.asSequence().filter { it.row.apiName == response.apiName }
            .flatMap { it.tiles.asSequence() }
            .firstOrNull { it.response.uuid == response.uuid && it.response.url == response.url }

    private fun isProvider(response: ImmutableSearchResponse): Boolean =
        response.apiName.equals("StremioC", true) || APIHolder.getApiFromNameNull(response.apiName) is StremioC

    private fun presentation(response: ImmutableSearchResponse): Map<String, Any?>? {
        val tile = tileFor(response)
        if (tile != null) {
            val folder = tile.folder
            return mapOf(
                "intrinsicRatio" to true,
                "intrinsicDisplayRatio" to false,
                "horizontal" to folder.shape.equals("landscape", true),
                "landscapeThreshold" to 1.15f,
                "hideTitle" to folder.hideTitle,
                "fallbackEmoji" to folder.emoji
            )
        }
        if (response.posterUrl.isNullOrBlank() ||
            !isProvider(response)) return null
        return mapOf("intrinsicRatio" to true, "landscapeThreshold" to 1.15f, "intrinsicDisplayRatio" to false)
    }

    private fun placement(row: ImmutableHomePageList): Map<String, Any?>? {
        val collection = loaded.firstOrNull { it.row.uuid == row.uuid && it.row.apiName == row.apiName }
        if (collection == null) {
            val source = APIHolder.getApiFromNameNull(row.apiName) as? StremioC ?: return null
            val route = source.mainPage.firstOrNull { it.name == row.name }?.data
                ?.substringAfter("/catalog/", "").orEmpty()
            val type = Uri.decode(route.substringBefore('/')).takeIf { it.isNotBlank() } ?: return null
            val id = Uri.decode(route.substringAfter('/', "").substringBefore('/').removeSuffix(".json"))
                .takeIf { it.isNotBlank() } ?: return null
            val target = CatalogShortcutTarget(source.mainUrl, type, id)
            return mapOf("onHeaderClick" to {
                val items = row.items.map { response ->
                    source.newMovieSearchResponse(response.name, response.url, response.type ?: TvType.Others) {
                        posterUrl = response.posterUrl
                    }
                }
                val cursor = source.homeCursorFor(target, items)
                val snapshot = cursor?.let { CatalogHomeSnapshot(target, items, it, row.hasNext) }
                open(target, snapshot)
            })
        }
        return mapOf("afterName" to collection.anchorName,
            "pinToTop" to collection.presentation.pinToTop,
            "hideTitle" to collection.presentation.hideTitle,
            "onHeaderClick" to { open(collection.shortcut, collection.snapshot) })
    }

    private fun intercept(action: HomeAction, state: HomeState): Boolean {
        if (action !is HomeAction.ResultAction) return false
        val response = action.data.response
        val tile = tileFor(response) ?: return response.url.startsWith("stremioc-collection:")
        if (state.activeApi != response.apiName) return true
        if (action.data.operation == SearchResponseOperation.Open ||
            action.data.operation == SearchResponseOperation.Metadata) {
            open(tile.shortcut, tile.snapshot)
        }
        return true
    }

    private fun open(target: CatalogShortcutTarget, snapshot: CatalogHomeSnapshot?): Boolean {
        val host = CommonActivity.activity as? AppCompatActivity ?: return true
        if (!host.isFinishing && !host.isDestroyed) openCatalog(host, target, snapshot)
        return true
    }

    override fun close() {
        prefs.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        registration.close()
        scope.cancel()
        provider = null
        loaded = emptyList()
    }
}
