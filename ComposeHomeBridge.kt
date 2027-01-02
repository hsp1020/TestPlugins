@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

/*
 * Compose home bridge: uses native CloudStream HomeViewModel and render helpers.
 * The stock shell/row dispatch below follows CloudStream f2ffe6a (GPL-3.0).
 * This file is shared source, compiled into each extension; no cross-extension class dependency.
 */
package com.hsp1020.homecompose

import android.app.Application
import android.app.Activity
import android.os.Bundle
import android.os.Looper
import android.util.Log
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.graphics.painter.BitmapPainter
import java.io.Closeable
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.ui.home.AndroidRepository
import com.lagradost.cloudstream3.ui.home.HomeScreen
import com.lagradost.cloudstream4.compose.CloudStreamThemeAppSettings
import com.lagradost.cloudstream4.compose.whiteColor
import com.lagradost.cloudstream3.ui.home.HomeScreen.translation
import com.lagradost.cloudstream3.ui.home.HomeScreen.CustomText
import com.lagradost.cloudstream3.ui.home.HomeScreen.LoadingPoster
import com.lagradost.cloudstream3.ui.home.HomeScreen.FloatingActionButton
import com.lagradost.cloudstream3.ui.home.HomeScreen.SelectAPIDialog
import com.lagradost.cloudstream3.ui.home.HomeScreen.PhoneHeader
import com.lagradost.cloudstream3.ui.home.HomeScreen.TvHeader
import com.lagradost.cloudstream3.ui.home.HomeScreen.PhoneHeroLoading
import com.lagradost.cloudstream3.ui.home.HomeScreen.PhoneHeroRow
import com.lagradost.cloudstream3.ui.home.HomeScreen.TvHeroLoading
import com.lagradost.cloudstream3.ui.home.HomeScreen.TvHeroRow
import com.lagradost.cloudstream3.ui.home.HomeScreen.redirectToPlay
import com.lagradost.cloudstream3.ui.home.HomeScreen.PhoneBookmarkRow
import com.lagradost.cloudstream3.ui.home.HomeScreen.TvBookmarkRow
import com.lagradost.cloudstream3.ui.home.HomeScreen.TvLoadingRow
import com.lagradost.cloudstream3.ui.home.HomeScreen.ResponsePopup

import android.content.res.Configuration
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.text.TextPaint
import android.graphics.Typeface
import android.graphics.Canvas
import android.graphics.Paint
import android.text.StaticLayout
import android.text.Layout
import android.text.TextDirectionHeuristics
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.CreationExtras
import kotlin.reflect.KClass
import kotlin.uuid.Uuid
import com.lagradost.cloudstream4.viewmodels.ImmutableHero
import coil3.compose.AsyncImage
import com.lagradost.cloudstream3.CloudStreamApp.Companion.openBrowser
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.throwAbleToResource
import com.lagradost.cloudstream3.ui.download.DOWNLOAD_ACTION_PLAY_FILE
import com.lagradost.cloudstream3.ui.download.DownloadButtonSetup.handleDownloadClick
import com.lagradost.cloudstream3.ui.download.DownloadClickEvent
import com.lagradost.cloudstream3.ui.home.AndroidRepository.noPluginsFound
import com.lagradost.cloudstream3.ui.result.START_ACTION_LOAD_EP
import com.lagradost.cloudstream3.ui.result.START_ACTION_RESUME_LATEST
import com.lagradost.cloudstream3.utils.AppContextUtils.loadResult
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream4.compose.BlackButton
import com.lagradost.cloudstream4.compose.EMULATOR
import com.lagradost.cloudstream4.compose.FOCUS_EXTRA_WIDTH
import com.lagradost.cloudstream4.compose.HORIZONTAL_ASPECT_RATIO
import com.lagradost.cloudstream4.compose.ImmutableHomePageList
import com.lagradost.cloudstream4.compose.ImmutableSearchResponse
import com.lagradost.cloudstream4.compose.IsScrolling
import com.lagradost.cloudstream4.compose.LeftAlignedFocusFollower
import com.lagradost.cloudstream4.compose.LocalItemConfiguration
import com.lagradost.cloudstream4.compose.PHONE
import com.lagradost.cloudstream4.compose.SearchResponseAction
import com.lagradost.cloudstream4.compose.SearchResponseItem
import com.lagradost.cloudstream4.compose.SearchResponseOperation
import com.lagradost.cloudstream4.compose.VERTICAL_ASPECT_RATIO
import com.lagradost.cloudstream4.compose.WhiteButton
import com.lagradost.cloudstream4.compose.calculateImageSize
import com.lagradost.cloudstream4.compose.fadedOutline
import com.lagradost.cloudstream4.compose.focusOutline
import com.lagradost.cloudstream4.compose.isLayout
import com.lagradost.cloudstream4.compose.loading
import com.lagradost.cloudstream4.compose.posterWidth
import com.lagradost.cloudstream4.compose.whiteOutline
import com.lagradost.cloudstream4.generated.resources.Res
import com.lagradost.cloudstream4.generated.resources.no_results_found
import com.lagradost.cloudstream4.generated.resources.poster
import com.lagradost.cloudstream4.rememberAccountData
import com.lagradost.cloudstream4.rememberDatabase
import com.lagradost.cloudstream4.state.ObserveEffect
import com.lagradost.cloudstream4.state.SearchableData
import com.lagradost.cloudstream4.viewmodels.HomeAction
import com.lagradost.cloudstream4.viewmodels.HomeEffect
import com.lagradost.cloudstream4.viewmodels.HomeState
import com.lagradost.cloudstream4.viewmodels.HomeViewModel
import com.lagradost.cloudstream4.viewmodels.SelectAPIDialog
import com.mihon.material.padding
import com.mihon.presentation.secondaryItemAlpha
import com.mihon.presentation.settings.collectAsState
import kotlinx.collections.immutable.PersistentList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

private const val TAG_KEY = 0x7e484f4d
private const val PROTOCOL = "hsp-compose-home-v1"
private const val BRIDGE_REVISION = 3
private const val HOME_CLASS = "com.lagradost.cloudstream3.ui.home.HomeFragment2"
private typealias Raw = MutableMap<String, Any>
private val CARD_GEOMETRY = setOf("intrinsicRatio", "intrinsicLandscapeOnly", "landscapeThreshold",
    "intrinsicDisplayRatio", "intrinsicLandscapeAspect", "intrinsicPortraitAspect", "aspectRatio", "horizontal")

typealias HomePresentation = (ImmutableSearchResponse) -> Map<String, Any?>?
typealias HomeInterceptor = (HomeAction) -> Boolean
typealias HomeHeroRenderer = @Composable (SearchableData<Uuid, ImmutableHero>, (HomeAction) -> Unit, Boolean) -> Unit
typealias HomeProviderDialogRenderer = @Composable (SelectAPIDialog, String?, (HomeAction) -> Unit) -> Unit
typealias HomeContextPresentation = (ImmutableSearchResponse, String) -> Map<String, Any?>?
typealias HomeRowPlacement = (ImmutableHomePageList) -> Map<String, Any?>?
typealias HomeRowInterceptor = (SearchResponseAction, ImmutableHomePageList?) -> Boolean
typealias HomeStateInterceptor = (HomeAction, HomeState) -> Boolean
typealias HomeExtraRows = (HomeState) -> List<ImmutableHomePageList>

// The host ComposableLambda implements multiple FunctionN interfaces, so Kotlin
// TypeIntrinsics reports its first arity (2) even when Function5 is implemented.
// Check the exact lowered interface without a second Kotlin function-arity cast.
@Suppress("UNCHECKED_CAST")
private fun <T> hostCallback(value: Any?, signature: Class<*>): T? =
    if (signature.isInstance(value)) value as T else null

/** All values crossing independent plugin classloaders are host/JDK/Kotlin types. */
private class Registry(val raw: Raw) {
    @Suppress("UNCHECKED_CAST")
    private val participants get() = raw.getValue("participants") as MutableMap<String, Raw>
    @Suppress("UNCHECKED_CAST")
    val revision get() = raw.getValue("revision") as MutableStateFlow<Int>
    fun bump() { revision.value += 1 }
    var currentState: HomeState?
        get() = raw["state"] as? HomeState
        set(value) { if (value == null) raw.remove("state") else raw["state"] = value }
    val size get() = participants.size
    val owner get() = raw["owner"] as? String
    fun contains(owner: String) = owner in participants
    fun owns(owner: String, registration: Any) = participants[owner]?.get("registration") === registration
    fun register(owner: String, data: Raw) { participants[owner] = data; bump() }
    fun remove(owner: String) { participants.remove(owner); bump() }
    fun render(owner: String): Boolean {
        val render = participants[owner]?.get("render") as? Function0<*> ?: return false
        raw["owner"] = owner
        render.invoke()
        return true
    }
    // Old installed bridge copies share the same protocol/tag but cannot
    // consume owner render callbacks added in this revision. Prefer the newest
    // available shell when installing or handing ownership off.
    private fun version(data: Raw?) = (data?.get("bridgeRevision") as? Number)?.toInt() ?: 1
    val ownerRevision get() = version(owner?.let(participants::get))
    fun nextOwner() = participants.entries.maxByOrNull { version(it.value) }?.key
    // Explicit provider policies always precede generic presentation/click
    // defaults, regardless of which extension owns or installed the shell.
    private fun policyParticipants() = participants.values.toList().sortedBy { it["fallbackPresentation"] == true }
    fun providerDialogRenderer(): HomeProviderDialogRenderer? = participants.values.toList().firstNotNullOfOrNull { p ->
        val active = p["providerOrderActive"] as? Function0<*> ?: return@firstNotNullOfOrNull null
        if (runCatching { active.invoke() == true }.getOrDefault(false))
            hostCallback<HomeProviderDialogRenderer>(p["providerDialogRenderer"], Function5::class.java)
        else null
    }
    @Suppress("UNCHECKED_CAST")
    fun heroRenderer(): HomeHeroRenderer? = participants.values.toList().firstNotNullOfOrNull { p ->
        val active = p["heroActive"] as? Function0<*> ?: return@firstNotNullOfOrNull null
        if (runCatching { active.invoke() == true }.getOrDefault(false))
            hostCallback<HomeHeroRenderer>(p["heroRenderer"], Function5::class.java)
        else null
    }
    @Suppress("UNCHECKED_CAST")
    fun placement(row: ImmutableHomePageList): Map<String, Any?> =
        participants.values.toList().firstNotNullOfOrNull { p ->
            val h = p["rowPlacement"] as? HomeRowPlacement
            runCatching { h?.invoke(row) }.getOrNull()
        }.orEmpty()
    @Suppress("UNCHECKED_CAST")
    fun consumeRow(action: SearchResponseAction, row: ImmutableHomePageList?): Boolean =
        policyParticipants().any { p ->
            val h = p["rowIntercept"] as? HomeRowInterceptor
            runCatching { h?.invoke(action, row) == true }.getOrDefault(false)
        }
    fun requiresRow(row: ImmutableHomePageList) = row.items.any { presentation(it, "home") != null || presentation(it, "expanded") != null } || placement(row).isNotEmpty()
    fun hasExtra(state: HomeState, revision: Int) = extraRows(state, revision).isNotEmpty()
    fun requiresHome(state: HomeState, revision: Int): Boolean =
        heroRenderer() != null || providerDialogRenderer() != null || hasExtra(state, revision) || state.rows.sorted.mapNotNull { state.rows[it] }.any(::requiresRow) ||
            state.continueWatching[state.accountIndex]?.data?.values?.any { presentation(it, "resume") != null || presentation(it, "resume-expanded") != null } == true
    fun combinedRows(state: HomeState, extra: List<ImmutableHomePageList>): List<ImmutableHomePageList> {
        val native = state.rows.sorted.mapNotNull { state.rows[it] }
        val result = mutableListOf<ImmutableHomePageList>()
        val anchored = extra.groupBy { placement(it)["afterName"] as? String }
        result += extra.filter { row -> placement(row)["pinToTop"] == true || (placement(row)["afterName"] as? String).let { name -> name == null || native.none { it.name == name } } }
        for (row in native) {
            result += row
            result += anchored[row.name].orEmpty().filterNot { it in result }
        }
        return result
    }
    @Suppress("UNCHECKED_CAST")
    fun presentation(response: ImmutableSearchResponse, role: String = "home"): Map<String, Any?>? {
        val result = LinkedHashMap<String, Any?>()
        // Geometry is a single policy: if a provider defines intrinsicRatio
        // (including false), generic sizing must not fill missing geometry keys.
        val ordered = policyParticipants()
        for (fallback in listOf(false, true)) {
            val group = ordered.filter { (it["fallbackPresentation"] == true) == fallback }
            val explicitGeometry = fallback && CARD_GEOMETRY.any(result::containsKey)
            fun merge(value: Map<String, Any?>?) {
                value?.forEach { (k, v) ->
                    if (v != null && k !in result && (!explicitGeometry || k !in CARD_GEOMETRY)) result[k] = v
                }
            }
            for (p in group) {
                val handler = p["presentation"] as? HomePresentation
                merge(runCatching { handler?.invoke(response) }.getOrNull())
            }
            for (p in group) {
                val handler = p["presentationWithContext"] as? HomeContextPresentation
                merge(runCatching { handler?.invoke(response, role) }.getOrNull())
            }
        }
        // A negative geometry claim prevents generic sizing but alone needs no renderer.
        if (result["intrinsicRatio"] == false) result.remove("intrinsicRatio")
        return result.takeIf { it.isNotEmpty() }
    }
    @Suppress("UNCHECKED_CAST")
    fun consume(action: HomeAction, state: HomeState): Boolean {
        for (p in participants.values.toList()) {
            val handler = p["intercept"] as? HomeInterceptor
            if (handler != null && runCatching { handler(action) }.getOrDefault(false)) return true
            val stateHandler = p["interceptWithState"] as? HomeStateInterceptor
            if (stateHandler != null && runCatching { stateHandler(action, state) }.getOrDefault(false)) return true
        }
        return false
    }
    @Suppress("UNCHECKED_CAST", "UNUSED_PARAMETER")
    fun extraRows(state: HomeState, revision: Int): List<ImmutableHomePageList> {
        val result = mutableListOf<ImmutableHomePageList>()
        for (p in participants.values.toList()) {
            val handler = p["rows"] as? HomeExtraRows ?: continue
            val computed: List<ImmutableHomePageList> = runCatching { handler(state) }.getOrElse { emptyList<ImmutableHomePageList>() }
            result.addAll(computed)
        }
        return result.filter { it.isEnabled && it.apiName == state.activeApi }
            .distinctBy { it.apiName to it.name }.sortedBy { it.order }
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun from(view: ComposeView, create: Boolean): Registry? {
            val value = view.getTag(TAG_KEY)
            if (value == null && create) {
                val data: Raw = linkedMapOf(
                    "protocol" to PROTOCOL,
                    "participants" to linkedMapOf<String, Raw>(),
                    "revision" to MutableStateFlow(0)
                )
                view.setTag(TAG_KEY, data)
                return Registry(data)
            }
            val data = value as? MutableMap<*, *> ?: return null
            if (data["protocol"] != PROTOCOL || data["participants"] !is MutableMap<*, *> || data["revision"] !is MutableStateFlow<*>) return null
            return Registry(data as Raw)
        }
    }
}

object ComposeHomeBridge {
    private fun root(fragment: Fragment): ComposeView? {
        if (fragment.javaClass.name != HOME_CLASS || Looper.myLooper() != Looper.getMainLooper()) return null
        return fragment.view as? ComposeView
    }

    private fun abiCompatible(view: ComposeView): Boolean = runCatching {
        val loader = view.javaClass.classLoader
        val requiredResources = listOf("string/error", "string/no_data", "string/reload_provider", "string/dismiss", "string/go_to_downloads", "string/result_open_in_browser", "string/blank_repo_message", "string/no_provider_selected", "string/continue_watching", "drawable/keyboard_arrow_down", "drawable/chevron_right", "string/home_more_info")
        if (requiredResources.any { view.resources.getIdentifier(it.substringAfter('/'), it.substringBefore('/'), view.context.packageName) == 0 }) return@runCatching false
        fun method(type: String, name: String, count: Int): Boolean = Class.forName(type, false, loader).methods.any {
            it.name == name && it.parameterCount == count
        }
        method("com.lagradost.cloudstream4.compose.ComposeFragmentKt", "CloudStreamThemeAppSettings", 3) &&
            method("com.lagradost.cloudstream4.compose.SearchViewsKt", "SearchResponseItem", 17) &&
            method("com.lagradost.cloudstream3.ui.home.HomeScreen", "Content", 4) &&
            method("com.lagradost.cloudstream4.viewmodels.HomeViewModel", "getState", 0) &&
            method("com.lagradost.cloudstream4.viewmodels.HomeViewModel", "getEffect", 0) &&
            method("com.lagradost.cloudstream4.viewmodels.HomeViewModel", "onAction", 1)
    }.getOrDefault(false)

    /** Called on main thread after the native fragment has created its root. */
    fun install(
        fragment: Fragment,
        owner: String,
        presentation: HomePresentation = { null },
        intercept: HomeInterceptor = { false },
        rows: HomeExtraRows = { emptyList() },
        interceptWithState: HomeStateInterceptor = { _, _ -> false },
        rowPlacement: HomeRowPlacement = { null },
        rowIntercept: HomeRowInterceptor = { _, _ -> false },
        presentationWithContext: HomeContextPresentation = { _, _ -> null },
        providerOrderActive: () -> Boolean = { false },
        heroRenderer: Any? = null, // Opaque lowered Compose callback across extension class loaders.
        heroActive: () -> Boolean = { false },
        providerDialogRenderer: Any? = null,
        fallbackPresentation: Boolean = false,
        registration: Any = Any()
    ): Boolean {
        val view = root(fragment) ?: return false
        if (!abiCompatible(view)) return false
        val registry = Registry.from(view, true) ?: return false
        // The same owner can be reloaded by a different extension classloader.
        // Replacing its content must never reuse the previous composition slots.
        if (registry.owns(owner, registration)) return true
        val mustRender = registry.size == 0 || registry.owner == owner || registry.ownerRevision < BRIDGE_REVISION
        registry.register(owner, linkedMapOf<String, Any>(
            "registration" to registration,
            "bridgeRevision" to BRIDGE_REVISION,
            "presentation" to presentation,
            "intercept" to intercept,
            "rows" to rows,
            "interceptWithState" to interceptWithState,
            "rowPlacement" to rowPlacement,
            "rowIntercept" to rowIntercept,
            "presentationWithContext" to presentationWithContext,
            "providerOrderActive" to providerOrderActive,
            "heroActive" to heroActive,
            "fallbackPresentation" to fallbackPresentation,
            "render" to {
                view.disposeComposition()
                view.setContent {
                    CloudStreamThemeAppSettings { BridgeRoot(registry) }
                }
            }
        ).apply {
            if (heroRenderer != null) put("heroRenderer", heroRenderer)
            if (providerDialogRenderer != null) put("providerDialogRenderer", providerDialogRenderer)
        })
        if (mustRender) {
            try { registry.render(owner) }
            catch (failure: Throwable) {
                if (failure !is Exception && failure !is LinkageError) throw failure
                registry.remove(owner)
                if (registry.size == 0) view.setTag(TAG_KEY, null)
                Log.w("ComposeHomeBridge", "Unsupported host ABI", failure)
                restore(view)
                return false
            }
        }
        return true
    }

    fun currentState(fragment: Fragment): HomeState? = root(fragment)?.let { Registry.from(it, false)?.currentState }

    fun refresh(fragment: Fragment) { root(fragment)?.let { Registry.from(it, false)?.bump() } }

    fun uninstall(fragment: Fragment, owner: String, registration: Any) {
        val view = root(fragment) ?: return
        val registry = Registry.from(view, false) ?: return
        if (!registry.owns(owner, registration)) return
        val wasOwner = registry.owner == owner
        registry.remove(owner)
        if (registry.size == 0) {
            view.setTag(TAG_KEY, null)
            restore(view)
        } else if (wasOwner) registry.nextOwner()?.let { next ->
            try { registry.render(next) }
            catch (failure: Throwable) {
                if (failure !is Exception && failure !is LinkageError) throw failure
                Log.w("ComposeHomeBridge", "Owner handoff failed; restoring native home", failure)
                view.setTag(TAG_KEY, null)
                restore(view)
            }
        }
    }

    private fun restore(view: ComposeView) {
        view.disposeComposition()
        view.setContent { CloudStreamThemeAppSettings { HomeScreen.Content() } }
    }

    class Registration internal constructor(private val closeAction: () -> Unit, private val refreshAction: () -> Unit) : Closeable {
        override fun close() = closeAction()
        fun refresh() = refreshAction()
    }

    /** Event-driven convenience registration. Existing active fragment may also use install(). */
    fun register(
        application: Application,
        owner: String,
        presentation: HomePresentation = { null },
        intercept: HomeInterceptor = { false },
        rows: HomeExtraRows = { emptyList() },
        interceptWithState: HomeStateInterceptor = { _, _ -> false },
        rowPlacement: HomeRowPlacement = { null },
        rowIntercept: HomeRowInterceptor = { _, _ -> false },
        presentationWithContext: HomeContextPresentation = { _, _ -> null },
        providerOrderActive: () -> Boolean = { false },
        heroRenderer: Any? = null, // Opaque lowered Compose callback across extension class loaders.
        heroActive: () -> Boolean = { false },
        providerDialogRenderer: Any? = null,
        fallbackPresentation: Boolean = false
    ): Registration {
        val closed = AtomicBoolean(false)
        val registration = Any()
        val managers = WeakHashMap<FragmentActivity, FragmentManager.FragmentLifecycleCallbacks>()
        val attached = WeakHashMap<Fragment, Boolean>()
        fun attach(f: Fragment) {
            if (closed.get()) return
            if (f in attached && root(f)?.let { Registry.from(it, false)?.contains(owner) } == true) return
            if (install(f, owner, presentation, intercept, rows, interceptWithState, rowPlacement, rowIntercept, presentationWithContext, providerOrderActive, heroRenderer, heroActive, providerDialogRenderer, fallbackPresentation, registration)) attached[f] = true
        }
        fun scan(manager: FragmentManager) {
            manager.fragments.forEach { f ->
                attach(f)
                if (f.isAdded) scan(f.childFragmentManager)
            }
        }
        fun track(a: Activity) {
            if (closed.get()) return
            val host = a as? FragmentActivity ?: return
            if (host.isFinishing || host.isDestroyed) return
            if (host !in managers) {
                val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
                    override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: android.view.View, saved: Bundle?) = attach(f)
                    override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) { attached.remove(f) }
                }
                host.supportFragmentManager.registerFragmentLifecycleCallbacks(callbacks, true)
                managers[host] = callbacks
            }
            scan(host.supportFragmentManager)
        }
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, state: Bundle?) = track(a)
            override fun onActivityStarted(a: Activity) = track(a)
            override fun onActivityResumed(a: Activity) = track(a)
            override fun onActivityPaused(a: Activity) = Unit
            override fun onActivityStopped(a: Activity) = Unit
            override fun onActivitySaveInstanceState(a: Activity, out: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) {
                val host = a as? FragmentActivity ?: return
                managers.remove(host)?.let { host.supportFragmentManager.unregisterFragmentLifecycleCallbacks(it) }
            }
        }
        application.registerActivityLifecycleCallbacks(callbacks)
        // Plugins can load while MainActivity is already resumed. Lifecycle
        // registration does not replay past callbacks; attach to the current home once.
        val attachCurrent = { CommonActivity.activity?.let(::track); Unit }
        if (Looper.myLooper() == Looper.getMainLooper()) attachCurrent()
        else android.os.Handler(Looper.getMainLooper()).post { attachCurrent() }
        val closeAction: () -> Unit = closeAction@{
            if (!closed.compareAndSet(false, true)) return@closeAction
            val close = {
                application.unregisterActivityLifecycleCallbacks(callbacks)
                managers.toMap().forEach { (host, listener) -> host.supportFragmentManager.unregisterFragmentLifecycleCallbacks(listener) }
                attached.keys.toList().forEach { uninstall(it, owner, registration) }
                managers.clear(); attached.clear()
            }
            if (Looper.myLooper() == Looper.getMainLooper()) close()
            else android.os.Handler(Looper.getMainLooper()).post { close() }
            Unit
        }
        val refreshAction: () -> Unit = refreshAction@{
            if (closed.get()) return@refreshAction
            val run = { attached.keys.toList().forEach(::refresh) }
            if (Looper.myLooper() == Looper.getMainLooper()) run()
            else android.os.Handler(Looper.getMainLooper()).post { run() }
            Unit
        }
        return Registration(closeAction, refreshAction)
    }
}

private data class CardSpec(
    val horizontal: Boolean,
    val aspectRatio: Float?,
    val titleLines: Int?,
    val titleMinLines: Int?,
    val intrinsic: Boolean,
    val onIntrinsic: (Float) -> Unit,
    val hideTitle: Boolean,
    val fallbackEmoji: String?,
    val posterBadges: List<String>?,
    val displayTitle: String?,
    val posterBadgePreferLeft: Boolean
)

@Composable
private fun rememberCardSpec(registry: Registry, response: ImmutableSearchResponse, horizontal: Boolean, role: String): CardSpec {
    val revision by registry.revision.collectAsState()
    val policy = remember(response, revision, role) { registry.presentation(response, role) }
    var measured by remember(response.apiName, response.url, response.posterUrl) { mutableStateOf<Float?>(null) }
    val intrinsic = policy?.get("intrinsicRatio") == true
    val threshold = (policy?.get("landscapeThreshold") as? Number)?.toFloat() ?: 1.15f
    val explicitRatio = (policy?.get("aspectRatio") as? Number)?.toFloat()
    val landscapeOnly = policy?.get("intrinsicLandscapeOnly") == true
    val learned = measured?.takeIf { !landscapeOnly || it > threshold }
    val measuredAspect = if (intrinsic && learned != null) {
        (policy?.get(if (learned > threshold) "intrinsicLandscapeAspect" else "intrinsicPortraitAspect") as? Number)?.toFloat()
            ?: learned.takeUnless { policy?.get("intrinsicDisplayRatio") == false }
    } else null
    val ratio = (measuredAspect ?: explicitRatio)?.takeIf { it.isFinite() && it > 0 }
    val orientation = if (intrinsic && learned != null) learned > threshold
        else (policy?.get("horizontal") as? Boolean) ?: explicitRatio?.let { it > threshold } ?: horizontal
    return CardSpec(orientation, ratio, (policy?.get("titleLines") as? Number)?.toInt()?.coerceIn(1, 8),
        (policy?.get("titleMinLines") as? Number)?.toInt()?.coerceIn(1, 8), intrinsic, { value -> if (value.isFinite() && value > 0 && measured != value) measured = value },
        policy?.get("hideTitle") == true, policy?.get("fallbackEmoji") as? String,
        (policy?.get("posterBadges") as? List<*>)?.map { it as? String ?: "" }?.takeIf { it.size == 4 && it.any(String::isNotBlank) },
        policy?.get("displayTitle") as? String,
        policy?.get("posterBadgePreferLeft") == true)
}


/** Replace exactly one native aspectRatio modifier in the existing card's
 * innerModifier chain. This uses Modifier's public virtual then() contract;
 * no LayoutNode access or reflective mutation. The class token comes from
 * the installed Compose implementation, not a private class-name guess.
 */
private class NativeAspectOnce(
    private val delegate: Modifier,
    private val ratio: Float,
    private val targetClass: Class<*>
) : Modifier {
    override fun <R> foldIn(initial: R, operation: (R, Modifier.Element) -> R): R = delegate.foldIn(initial, operation)
    override fun <R> foldOut(initial: R, operation: (Modifier.Element, R) -> R): R = delegate.foldOut(initial, operation)
    override fun any(predicate: (Modifier.Element) -> Boolean): Boolean = delegate.any(predicate)
    override fun all(predicate: (Modifier.Element) -> Boolean): Boolean = delegate.all(predicate)
    override infix fun then(other: Modifier): Modifier =
        if (other.javaClass == targetClass) delegate.then(Modifier.aspectRatio(ratio))
        else NativeAspectOnce(delegate.then(other), ratio, targetClass)
}
private fun withNativeAspect(modifier: Modifier, ratio: Float?): Modifier {
    if (ratio == null || !ratio.isFinite() || ratio <= 0) return modifier
    val nativeAspectElement = Modifier.aspectRatio(1f)
    return NativeAspectOnce(modifier, ratio, nativeAspectElement.javaClass)
}

@Composable
private fun hostResource(name: String, type: String): Int {
    val context = LocalContext.current
    return remember(context, name, type) { context.resources.getIdentifier(name, type, context.packageName) }
}

/** Native-size badge typography measured from YouTube's rendered badge-shape:
 * 12px/500, 18px line height, 1x4px padding, 4px radius/inset, black 60%.
 * Only text drawing; the original poster request/size/click remain unchanged. */
private fun posterBadgePaint(textSizePx: Float): TextPaint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    textSize = textSizePx
    color = android.graphics.Color.WHITE
}

private fun fitPosterBadge(text: String, available: Float, paint: TextPaint): String {
    if (text.isBlank() || available <= 0f) return ""
    if (paint.measureText(text) <= available) return text
    val suffix = ".."
    val room = available - paint.measureText(suffix)
    if (room <= 0f) return if (paint.measureText(suffix) <= available) suffix else ""
    val count = paint.breakText(text, true, room, null)
    if (count <= 0) return suffix
    // Do not split emoji, combining marks, or joined scripts.
    val boundaries = android.icu.text.BreakIterator.getCharacterInstance().apply { setText(text) }
    var end = if (boundaries.isBoundary(count)) count else boundaries.preceding(count)
    while (end > 0) {
        val candidate = text.substring(0, end).trimEnd() + suffix
        if (paint.measureText(candidate) <= available) return candidate
        end = boundaries.preceding(end)
    }
    return suffix
}

private fun fitPosterBadgePair(left: String, right: String, available: Float, padding: Float, gap: Float, paint: TextPaint, preferLeft: Boolean = false): Pair<String, String> {
    if (left.isBlank()) return "" to fitPosterBadge(right, available - padding * 2, paint)
    if (right.isBlank()) return fitPosterBadge(left, available - padding * 2, paint) to ""
    // Reserve the actual right badge width first; allow each side to use the remaining width.
    val total = available - padding * 4 - gap
    if (total <= 0f) return "" to ""
    val leftWidth = paint.measureText(left)
    val rightWidth = paint.measureText(right)
    if (leftWidth + rightWidth <= total - 2f) return left to right
    // A primary label may use the entire row. The optional secondary badge never
    // steals width from it; it appears on sufficiently wide thumbnails only.
    if (preferLeft) return fitPosterBadge(left, available - padding * 2 - 1f, paint) to ""
    val rightText = fitPosterBadge(right, total - minOf(leftWidth, total * 0.35f) - 2f, paint)
    val leftText = fitPosterBadge(left, total - paint.measureText(rightText) - 2f, paint)
    return leftText to rightText
}

/** Single cached text overlay shared by the existing Compose and View card paths.
 * No child views, bitmap copies, image requests, or per-frame text measurement. */
class PosterBadgePainter(textSize: Float, private val lineHeight: Float, private val padding: Float, private val vertical: Float) {
    private val paint = posterBadgePaint(textSize)
    private val back = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
    private data class Label(val layout: StaticLayout, val right: Boolean, val bottom: Boolean)
    private var labels: List<Label> = emptyList()
    private var width = 0
    private var height = 0
    private var last: List<String>? = null
    private var bottomInset = 0f
    private var preferLeft = false

    fun update(badges: List<String>, width: Int, height: Int, bottomInset: Float) =
        update(badges, width, height, bottomInset, false)

    fun update(badges: List<String>, width: Int, height: Int, bottomInset: Float, preferLeft: Boolean) {
        if (last == badges && this.width == width && this.height == height && this.bottomInset == bottomInset && this.preferLeft == preferLeft) return
        last = badges; this.width = width; this.height = height; this.bottomInset = bottomInset; this.preferLeft = preferLeft
        val available = width - padding * 2
        fun layout(text: String): StaticLayout? {
            if (text.isBlank() || available <= 0) return null
            val w = kotlin.math.ceil(paint.measureText(text).toDouble()).toInt().coerceAtLeast(1)
            return StaticLayout.Builder.obtain(text, 0, text.length, paint, w)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
                .setIncludePad(false).setMaxLines(1).build()
        }
        val top = fitPosterBadgePair(badges[0], badges[1], available, padding, padding, paint, preferLeft)
        val bottom = fitPosterBadgePair(badges[2], badges[3], available, padding, padding, paint, preferLeft)
        labels = listOfNotNull(layout(top.first)?.let { Label(it, false, false) }, layout(top.second)?.let { Label(it, true, false) },
            layout(bottom.first)?.let { Label(it, false, true) }, layout(bottom.second)?.let { Label(it, true, true) })
    }

    fun draw(canvas: Canvas) {
        for (label in labels) {
            val h = maxOf(lineHeight, label.layout.height.toFloat()) + vertical * 2
            val w = label.layout.width + padding * 2
            if (w > width - padding * 2 || h > height - padding * 2) continue
            // Narrow/short posters must not show two rows overlapping.
            if (label.bottom && (h + padding * 2 + bottomInset > height || (labels.any { !it.bottom } && h * 2 + padding * 3 + bottomInset > height))) continue
            val x = if (label.right) width - padding - w else padding
            val y = if (label.bottom) height - padding - h - bottomInset else padding
            canvas.drawRoundRect(x, y, x + w, y + h, padding, padding, back)
            canvas.save()
            canvas.translate(x + padding, y + (h - label.layout.height) / 2)
            label.layout.draw(canvas)
            canvas.restore()
        }
    }
}

@Composable
private fun BridgeCard(
    spec: CardSpec,
    response: ImmutableSearchResponse,
    onAction: (SearchResponseAction) -> Unit,
    isHorizontal: Boolean,
    modifier: Modifier = Modifier,
    innerModifier: Modifier = Modifier,
    showText: Boolean = true,
    isClickable: Boolean = true,
    onRelease: Boolean = false,
    translation: (@Composable (DubStatus, Int?) -> String)? = null,
    bottomContent: (@Composable () -> Unit)? = null,
    imageSize: coil3.size.Size? = null
) {
    val config = LocalItemConfiguration.current
    // Stay on native image loading by default. For original-aspect policies, the single
    // custom image slot reports decoded dimensions; no extra network lookup or polling.
    val image: (@Composable () -> Unit)? = if (spec.intrinsic || spec.fallbackEmoji != null || spec.posterBadges != null) {
        {
            val fallback = BitmapPainter(if (spec.horizontal) config.horizontalFallbackPoster else config.verticalFallbackPoster)
            var imageFailed by remember(response.apiName, response.url, response.posterUrl, response.posterHeaders) { mutableStateOf(false) }
            val badges = spec.posterBadges
            val posterModifier = if (badges == null) Modifier.fillMaxSize() else Modifier.fillMaxSize().drawWithCache {
                val painter = PosterBadgePainter(12.sp.toPx(), 18.sp.toPx(), 4.dp.toPx(), 1.dp.toPx())
                painter.update(badges, size.width.toInt(), size.height.toInt(), if (bottomContent != null || (config.title && !config.bottomTitle)) 50.dp.toPx() else 0f, spec.posterBadgePreferLeft)
                onDrawWithContent { drawContent(); drawIntoCanvas { painter.draw(it.nativeCanvas) } }
            }
            if ((response.posterUrl.isNullOrBlank() || imageFailed) && spec.fallbackEmoji != null) {
                Box(posterModifier, contentAlignment = Alignment.Center) {
                    Text(spec.fallbackEmoji, style = MaterialTheme.typography.displaySmall)
                }
            } else AsyncImage(
                model = response.imageRequest(imageSize),
                contentDescription = response.name,
                contentScale = ContentScale.Crop,
                fallback = fallback, error = fallback,
                onError = { imageFailed = true },
                onSuccess = { result ->
                    val w = result.result.image.width
                    val h = result.result.image.height
                    if ((spec.intrinsic || spec.fallbackEmoji != null) && w > 8 && h > 8) spec.onIntrinsic(w.toFloat() / h)
                },
                modifier = posterModifier
            )
        }
    } else null
    val title: (@Composable () -> Unit)? = if (showText && config.title && ((spec.titleLines != null && bottomContent == null) ||
        (spec.displayTitle != null && (bottomContent == null || config.bottomTitle)))) {
        {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (!spec.hideTitle) Text(spec.displayTitle ?: response.name, style = MaterialTheme.typography.bodyMedium,
                    color = if (config.bottomTitle) MaterialTheme.colorScheme.onBackground else whiteColor,
                    maxLines = spec.titleLines ?: 2, minLines = (spec.titleMinLines ?: 1).coerceAtMost(spec.titleLines ?: 2),
                    overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            }
        }
    } else null
    SearchResponseItem(
        response = response, onAction = onAction, isHorizontal = spec.horizontal,
        modifier = modifier, innerModifier = withNativeAspect(innerModifier, spec.aspectRatio), showText = showText && !spec.hideTitle,
        isClickable = isClickable, onRelease = onRelease, customText = title, customImage = image,
        translation = translation, bottomContent = bottomContent, imageSize = imageSize
    )
}

/** The host uses one cancellable homepage query for all rows. Serialize only
 * Expand actions while the bridge is rendering; first-page loading stays native. */
private class HomePaginationRequests {
    private data class Page(val name: String, val number: Int)
    private var api: String? = null
    private var account: Int? = null
    private var active: Page? = null
    private var waitingForRefresh: Any? = null
    private val pending = LinkedHashMap<String, Int>()

    fun clear() {
        api = null
        account = null
        active = null
        waitingForRefresh = null
        pending.clear()
    }

    fun resetForReload(state: HomeState) {
        clear()
        api = state.activeApi
        account = state.accountIndex
        // Do not dispatch stale row effects before the asynchronous reload starts.
        waitingForRefresh = state.rows.data
    }

    private fun ready(state: HomeState): Boolean {
        if (api != state.activeApi || account != state.accountIndex) {
            clear()
            api = state.activeApi
            account = state.accountIndex
        }
        if (state.isLoading) {
            active = null
            pending.clear()
            waitingForRefresh = null
            return false
        }
        waitingForRefresh?.let { previousRows ->
            if (previousRows === state.rows.data || state.rows.data.values.any { it.page != 1 || it.isLoading }) return false
            // A fast refresh may finish before Compose observes the loading state.
            waitingForRefresh = null
        }
        active?.let { request ->
            val row = state.rows[request.name]
            // The host advances page on success and clears hasNext on failure/end.
            // Reserve the slot even before the asynchronous host sets isLoading.
            if (row == null || !row.isEnabled || !row.hasNext || row.page != request.number) {
                active = null
            }
        }
        return true
    }

    private fun next(state: HomeState): HomeAction.Expand? {
        if (active != null || state.rows.data.values.any { it.isLoading }) return null
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val (name, page) = iterator.next()
            iterator.remove()
            val row = state.rows[name] ?: continue
            if (!row.isEnabled || !row.hasNext || row.page != page) continue
            active = Page(name, page)
            return HomeAction.Expand(name)
        }
        return null
    }

    fun request(state: HomeState, name: String): HomeAction.Expand? {
        if (!ready(state)) return null
        val row = state.rows[name] ?: return null
        if (!row.isEnabled || !row.hasNext || row.isLoading || active?.name == name) return null
        pending[name] = row.page
        return next(state)
    }

    fun advance(state: HomeState): HomeAction.Expand? =
        if (ready(state)) next(state) else null
}

@Composable
    private fun BridgeRoot(registry: Registry) {
        val db = rememberDatabase()
        val factory = remember(db) {
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: KClass<T>, extras: CreationExtras): T =
                    HomeViewModel(repository = AndroidRepository, db = db) as T
            }
        }
        val homeViewModel = viewModel(modelClass = HomeViewModel::class, factory = factory)
        //HandleReload(homeViewModel::onAction)
        val state by homeViewModel.state.collectAsState()
        ObserveEffect(homeViewModel.effect) { effect ->
            when (effect) {
                is HomeEffect.Error -> {

                }

                is HomeEffect.ResultEffect -> {
                    val response = effect.data.response
                    when (effect.data.operation) {
                        SearchResponseOperation.OpenInBrowser -> {
                            openBrowser(response.url)
                        }

                        SearchResponseOperation.Open -> {
                            loadResult(response.url, response.apiName, response.name)
                        }

                        SearchResponseOperation.Play -> {
                            val watchEpisode = response.watchEpisode
                            val episodeId = watchEpisode?.episodeId
                            if (episodeId != null) {
                                if (watchEpisode.isFromDownload) {
                                    handleDownloadClick(
                                        DownloadClickEvent(
                                            DOWNLOAD_ACTION_PLAY_FILE,
                                            DownloadObjects.DownloadEpisodeCached(
                                                name = response.name,
                                                poster = response.posterUrl,
                                                episode = watchEpisode.episode ?: 0,
                                                season = watchEpisode.season,
                                                id = episodeId,
                                                parentId = watchEpisode.parentId,
                                                score = null,
                                                description = null,
                                                cacheTime = System.currentTimeMillis(),
                                            )
                                        )
                                    )
                                } else {
                                    loadResult(
                                        response.url,
                                        response.apiName,
                                        response.name,
                                        START_ACTION_LOAD_EP,
                                        episodeId
                                    )
                                }
                            } else {
                                loadResult(
                                    response.url,
                                    response.apiName,
                                    response.name,
                                    START_ACTION_RESUME_LATEST
                                )
                            }
                        }

                        else -> {}
                    }
                }
            }
        }

        val revision by registry.revision.collectAsState()
        val useBridge = remember(state.rows, state.continueWatching[state.accountIndex], state.activeApi, state.selectAPIDialog, revision) {
            registry.requiresHome(state, revision)
        }
        val pagination = remember(homeViewModel) { HomePaginationRequests() }
        val renderedState by rememberUpdatedState(state)
        val onAction: (HomeAction) -> Unit = remember(registry, homeViewModel, useBridge, pagination) { { action: HomeAction ->
            val current = homeViewModel.state.value
            if (!registry.consume(action, current)) {
                when {
                    action is HomeAction.Expand && useBridge && current.rows[action.rowName] != null -> {
                        // Ignore effects from a row/page that was replaced after rendering.
                        if (current.activeApi == renderedState.activeApi && current.accountIndex == renderedState.accountIndex &&
                            current.rows[action.rowName]?.page == renderedState.rows[action.rowName]?.page) {
                            pagination.request(current, action.rowName)?.let(homeViewModel::onAction)
                        }
                    }
                    else -> {
                        if (action is HomeAction.SelectApi || action is HomeAction.Reload) pagination.resetForReload(current)
                        homeViewModel.onAction(action)
                    }
                }
            }
        } }
        SideEffect {
            registry.currentState = state
            // Use the existing home state composition, not polling or a new observer.
            if (useBridge) pagination.advance(homeViewModel.state.value)?.let(homeViewModel::onAction)
            else pagination.clear()
        }
        val holder = rememberSaveableStateHolder()
        if (useBridge) holder.SaveableStateProvider("hsp-bridge") { BridgeContent(state, onAction, registry, revision) }
        else holder.SaveableStateProvider("native-home") { HomeScreen.Content(state, onAction) }
    }
    @Composable
    private fun BridgeContent(state: HomeState, onAction: (HomeAction) -> Unit, registry: Registry, revision: Int) {
        val downloadsId = hostResource("navigation_downloads", "id")

        val fabExpanded = remember { mutableStateOf(true) }

        // Remove bottom inserts because that is already done by bottom bar
        // TODO @WindowInsets fix this when we have converted everything to compose
        val contentWindowInsets =
            ScaffoldDefaults.contentWindowInsets.only(
                WindowInsetsSides.Top + if (isLayout(PHONE)) {
                    WindowInsetsSides.End
                } else {
                    WindowInsetsSides.Horizontal
                }
            )

        com.mihon.material.Scaffold(
            contentWindowInsets = contentWindowInsets,
            floatingActionButton = {
                if (isLayout(PHONE)) {
                    FloatingActionButton(state = state, onAction = onAction, expanded = fabExpanded)
                }
            }
        ) { contentPadding ->
            Box {
                state.selectAPIDialog?.let { dialog ->
                    val renderer = registry.providerDialogRenderer()
                    if (renderer != null) renderer(dialog, state.activeApi, onAction)
                    else SelectAPIDialog(dialog = dialog, selectedAPIName = state.activeApi, onAction = onAction)
                }

                val settings = rememberAccountData()
                val lazyListState = rememberLazyListState()
                lazyListState.IsScrolling(up = {
                    fabExpanded.value = true
                }, down = {
                    fabExpanded.value = false
                })

                if (state.errorDialog != null) {
                    val error =
                        state.errorDialog?.let { throwAbleToResource<Nothing>(it) } as? Resource.Failure

                    AlertDialog(
                        properties = DialogProperties(usePlatformDefaultWidth = false),
                        containerColor = MaterialTheme.colorScheme.background,
                        onDismissRequest = {
                            onAction(HomeAction.DismissDialog)
                        },
                        title = {
                            Text(text = state.activeApi ?: stringResource(hostResource("error", "string")))
                        },
                        text = {
                            Text(
                                text = error?.errorString ?: stringResource(hostResource("no_data", "string")),
                                modifier = Modifier.verticalScroll(rememberScrollState()),
                                textAlign = TextAlign.Center
                            )
                        },
                        confirmButton = {
                            WhiteButton(text = stringResource(hostResource("reload_provider", "string"))) {
                                onAction(HomeAction.Reload)
                            }
                        },
                        dismissButton = {
                            BlackButton(text = stringResource(hostResource("dismiss", "string"))) {
                                onAction(HomeAction.DismissDialog)
                            }

                            val openInBrowserUrl = state.activeApiUrl
                            if (error?.isNetworkError == true) {
                                val activity = LocalActivity.current
                                BlackButton(text = stringResource(hostResource("go_to_downloads", "string"))) {
                                    if (downloadsId != 0) activity.navigate(downloadsId)
                                }
                            } else if (openInBrowserUrl != null) {
                                BlackButton(text = stringResource(hostResource("result_open_in_browser", "string"))) {
                                    openBrowser(openInBrowserUrl)
                                }
                            }
                        }
                    )
                }

                LazyColumn(contentPadding = contentPadding, state = lazyListState) {
                    item(key = "header", contentType = null) {
                        if (isLayout(PHONE)) {
                            PhoneHeader(state, onAction = onAction)
                        } else {
                            TvHeader(state, onAction = onAction)
                        }
                    }
                    item(key = "empty state", contentType = null) {
                        /** To help onboard people, we display an extra message if we have a blank screen */
                        if (
                            !state.isLoading
                            && state.activeApi == null
                            && state.continueWatching[state.accountIndex]?.data.isNullOrEmpty()
                            && state.bookmarks[state.accountIndex]?.data.isNullOrEmpty()
                        ) {
                            Text(
                                text = stringResource(
                                    if (noPluginsFound.value) {
                                        hostResource("blank_repo_message", "string")
                                    } else {
                                        hostResource("no_provider_selected", "string")
                                    }
                                ),
                                modifier = Modifier
                                    .secondaryItemAlpha()
                                    .fillMaxWidth()
                                    .padding(20.dp),
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                    item(key = "hero", contentType = null) {
                        val heroEnabled by settings.home.heroEnabled.collectAsState()
                        if (heroEnabled) {
                            Spacer(Modifier.height(MaterialTheme.padding.medium))
                            if (isLayout(PHONE or EMULATOR)) {
                                if (state.isLoading) {
                                    PhoneHeroLoading()
                                } else {
                                    val hero = registry.heroRenderer()
                                    if (hero != null) key(hero) { hero(state.hero, onAction, true) }
                                    else PhoneHeroRow(row = state.hero, onAction = onAction)
                                }
                            } else {
                                if (state.isLoading) {
                                    TvHeroLoading()
                                } else {
                                    val hero = registry.heroRenderer()
                                    if (hero != null) key(hero) { hero(state.hero, onAction, false) }
                                    else TvHeroRow(row = state.hero, onAction = onAction)
                                }
                            }
                        }
                    }
                    if (!state.isLoading) {
                        item(key = "continue watching", contentType = null) {
                            val continueWatchingEnabled by settings.home.continueWatchingEnabled.collectAsState()
                            val continueWatching = state.continueWatching[state.accountIndex]
                            if (continueWatchingEnabled && continueWatching != null && continueWatching.data.isNotEmpty()) {
                                if (isLayout(PHONE or EMULATOR)) {
                                    BridgePhoneResumeRow(registry = registry,
                                        showTitle = true,
                                        title = stringResource(hostResource("continue_watching", "string")),
                                        row = continueWatching,
                                        onAction = redirectToPlay(onAction)
                                    )
                                } else {
                                    BridgeTvResumeRow(registry = registry,
                                        showTitle = true,
                                        title = stringResource(hostResource("continue_watching", "string")),
                                        row = continueWatching,
                                        onAction = redirectToPlay(onAction)
                                    )
                                }
                            }
                        }
                        item(key = "bookmarks", contentType = null) {
                            val bookmarksEnabled by settings.home.bookmarksEnabled.collectAsState()
                            val bookmarks = state.bookmarks[state.accountIndex]

                            if (bookmarksEnabled && bookmarks != null && bookmarks.state.visibleOrder.isNotEmpty()) {
                                Spacer(Modifier.height(MaterialTheme.padding.small))
                                val activeInternalId = state.bookmarksActive.firstOrNull() ?: 0
                                if (isLayout(PHONE or EMULATOR)) {
                                    PhoneBookmarkRow(
                                        activeInternalId = activeInternalId,
                                        data = bookmarks,
                                        onAction = onAction
                                    )
                                } else {
                                    TvBookmarkRow(
                                        activeInternalId = activeInternalId,
                                        data = bookmarks,
                                        onAction = onAction
                                    )
                                }
                            }
                        }
                        val extended = registry.extraRows(state, revision)
                        items(registry.combinedRows(state, extended), key = { row ->
                            if (row in extended) "bridge:" + row.apiName + ":" + row.name else row.name
                        }) { row ->
                            val extension = row in extended
                            if (extension || registry.requiresRow(row)) {
                                if (isLayout(PHONE or EMULATOR)) BridgePhoneSearchRow(registry = registry, row = row, onAction = onAction)
                                else BridgeTvSearchRow(registry = registry, row = row, onAction = onAction)
                            } else {
                                if (isLayout(PHONE or EMULATOR)) HomeScreen.PhoneSearchRow(row = row, onAction = onAction)
                                else HomeScreen.TvSearchRow(row = row, onAction = onAction)
                            }
                        }
                    } else {
                        items(count = 10, key = null, contentType = { null }) {
                            TvLoadingRow()
                        }
                    }
                }

                state.popup?.let { popup ->
                    ResponsePopup(popup = popup, onAction = onAction)
                }
            }
        }
    }
    @Composable
    private fun BridgeTvResumeRow(registry: Registry,
        title: String,
        showTitle: Boolean,
        row: SearchableData<Int, ImmutableSearchResponse>,
        listState: LazyListState = rememberLazyListState(),
        onAction: (HomeAction) -> Unit
    ) {
        if (row.data.values.none { registry.presentation(it, "resume") != null || registry.presentation(it, "resume-expanded") != null }) {
            HomeScreen.TvResumeRow(title, showTitle, row, listState, onAction)
            return
        }
        BridgeTvRow(registry = registry,
            rowName = title,
            isExpandable = true,
            isHorizontal = false,
            isLoading = false,
            showTitle = showTitle,
            listState = listState,
            items = row.sorted,
            key = { _, id -> id },
            transform = { id -> row[id]!! },
            onAction = onAction
        )
    }

    @Composable
    private fun BridgePhoneResumeRow(registry: Registry,
        title: String,
        showTitle: Boolean,
        row: SearchableData<Int, ImmutableSearchResponse>,
        listState: LazyListState = rememberLazyListState(),
        onAction: (HomeAction) -> Unit,
        rowExpanded: MutableState<Boolean> = rememberSaveable { mutableStateOf(false) },
    ) {
        if (row.data.values.none { registry.presentation(it, "resume") != null || registry.presentation(it, "resume-expanded") != null }) {
            HomeScreen.PhoneResumeRow(title, showTitle, row, listState, onAction, rowExpanded)
            return
        }
        BridgePhoneRow(registry = registry,
            rowExpanded = rowExpanded,
            rowName = title,
            isExpandable = true,
            isHorizontal = false,
            isLoading = false,
            showTitle = showTitle,
            listState = listState,
            items = row.sorted,
            key = { _, id -> id },
            transform = { id -> row[id]!! },
            onAction = onAction
        )
    }

    @Composable
    private fun BridgeTvSearchRow(registry: Registry,
        row: ImmutableHomePageList,
        onAction: (HomeAction) -> Unit,
    ) {
        BridgeTvRow(registry = registry,
            rowName = row.name,
            sourceRow = row,
            isExpandable = row.hasNext || registry.placement(row).isEmpty(),
            isHorizontal = row.isHorizontalImages,
            isLoading = row.isLoading,
            showTitle = registry.placement(row)["hideTitle"] != true,
            items = row.items,
            key = { _, item -> item.uuid },
            transform = { response -> response },
            onAction = onAction
        )
    }

    @Composable
    private fun BridgePhoneSearchRow(registry: Registry,
        row: ImmutableHomePageList,
        rowExpanded: MutableState<Boolean> = rememberSaveable { mutableStateOf(false) },
        onAction: (HomeAction) -> Unit,
    ) {
        BridgePhoneRow(registry = registry,
            rowExpanded = rowExpanded,
            rowName = row.name,
            sourceRow = row,
            isExpandable = row.hasNext || registry.placement(row).isEmpty(),
            isHorizontal = row.isHorizontalImages,
            isLoading = row.isLoading,
            showTitle = registry.placement(row)["hideTitle"] != true,
            items = row.items,
            key = { _, item -> item.uuid },
            transform = { response -> response },
            onAction = onAction,
        )
    }
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun <T, V : Any> BridgePhoneRow(registry: Registry,
        rowName: String,
        sourceRow: ImmutableHomePageList? = null,
        isExpandable: Boolean,
        rowExpanded: MutableState<Boolean>,
        isHorizontal: Boolean,
        isLoading: Boolean,
        showTitle: Boolean,
        listState: LazyListState = rememberLazyListState(),
        items: PersistentList<T>,
        key: (Int, T) -> V,
        transform: (T) -> ImmutableSearchResponse,
        onAction: (HomeAction) -> Unit
    ) {
        val searchAction = remember<(SearchResponseAction) -> Unit>(onAction, sourceRow, registry) {
            { item ->
                if (!registry.consumeRow(item, sourceRow)) onAction(HomeAction.ResultAction(item))
            }
        }

        var rowExpanded by rowExpanded
        val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)

        if (rowExpanded) {
            val rowListState = rememberLazyGridState()
            val shouldLoadMore = remember {
                derivedStateOf {
                    val lastVisibleIndex =
                        rowListState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                    val totalItems = rowListState.layoutInfo.totalItemsCount
                    totalItems > 0 && lastVisibleIndex >= totalItems - 5
                }
            }
            SideEffect(shouldLoadMore.value) {
                if (shouldLoadMore.value && !isLoading && isExpandable) {
                    onAction(HomeAction.Expand(rowName))
                }
            }

            val scope = rememberCoroutineScope()
            ModalBottomSheet(
                sheetState = sheetState,
                containerColor = MaterialTheme.colorScheme.background,
                contentColor = MaterialTheme.colorScheme.onBackground,
                scrimColor = MaterialTheme.colorScheme.background.copy(0.5f),
                onDismissRequest = {
                    rowExpanded = false
                },
                modifier = Modifier.fillMaxSize(),
                dragHandle = { },
                shape = RectangleShape
            ) {
                Row(
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .clickable(
                            onClick = {
                                scope.launch {
                                    sheetState.hide()
                                }.invokeOnCompletion {
                                    rowExpanded = false
                                }
                            }
                        )
                        .padding(horizontal = MaterialTheme.padding.medium)
                ) {
                    Text(
                        text = rowName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Icon(
                        painter = painterResource(hostResource("keyboard_arrow_down", "drawable")),
                        contentDescription = null,
                    )
                }

                val posterWidth = posterWidth(isHorizontal)
                val imageSize = calculateImageSize(isHorizontal)

                if (items.isEmpty()) {
                    Text(
                        style = MaterialTheme.typography.bodyLarge,
                        text = org.jetbrains.compose.resources.stringResource(Res.string.no_results_found),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    val isLandscape =
                        LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(if (isLandscape) 6 else 3),
                        state = rowListState,
                        modifier = Modifier,
                        contentPadding = PaddingValues(
                            horizontal = MaterialTheme.padding.medium,
                            vertical = MaterialTheme.padding.extraSmall
                        ),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                    ) {
                        itemsIndexed(items, key = key) { _, t ->
                            val response = transform(t)
                            val spec = rememberCardSpec(registry, response, isHorizontal, if (sourceRow == null) "resume-expanded" else "expanded")
                            BridgeCard(spec = spec,
                                imageSize = calculateImageSize(spec.horizontal),
                                translation = ::translation,
                                response = response,
                                onAction = searchAction,
                                showText = true,
                                isHorizontal = spec.horizontal,
                                modifier = Modifier
                                    .width(posterWidth(spec.horizontal))
                                    .focusOutline(),
                                bottomContent = response.watchEpisode?.let { watchEpisode ->
                                    {
                                        CustomText(
                                            response = response,
                                            watchEpisode = watchEpisode
                                        )
                                    }
                                })
                        }
                        if (isLoading) {
                            items(count = 10, key = null, span = null, contentType = { null }) {
                                Column {
                                    val settings = LocalItemConfiguration.current
                                    Box(
                                        modifier = Modifier
                                            .aspectRatio(
                                                if (isHorizontal) {
                                                    HORIZONTAL_ASPECT_RATIO
                                                } else {
                                                    VERTICAL_ASPECT_RATIO
                                                }
                                            )
                                            .loading()
                                            .fadedOutline()
                                    )
                                    if (settings.title && settings.bottomTitle) {
                                        Spacer(modifier = Modifier.height(50.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Column(modifier = Modifier.animateContentSize()) {
            if (showTitle) {
                Row(
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusOutline()
                        .clickable {
                            val click = sourceRow?.let { registry.placement(it)["onHeaderClick"] } as? Function0<*>
                            if (click?.invoke() != true) rowExpanded = true
                        }
                        .padding(MaterialTheme.padding.medium)
                ) {
                    Text(
                        text = rowName,
                        color = MaterialTheme.colorScheme.onBackground,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Icon(
                        painter = painterResource(hostResource("chevron_right", "drawable")),
                        contentDescription = stringResource(hostResource("home_more_info", "string"))
                    )
                }
            }

            var hasFocus by remember { mutableStateOf(false) }
            val shouldLoadMore = remember {
                derivedStateOf {
                    val lastVisibleIndex =
                        listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                    val totalItems = listState.layoutInfo.totalItemsCount
                    // Do not expand if zero, as it is probably loading
                    totalItems > 0 && lastVisibleIndex >= totalItems - 5
                }
            }
            SideEffect(shouldLoadMore.value) {
                if (shouldLoadMore.value && !isLoading && isExpandable) {
                    onAction(HomeAction.Expand(rowName))
                }
            }
            val posterWidth = posterWidth(isHorizontal)
            val imageSize = calculateImageSize(isHorizontal)
            val focusRequester = remember { FocusRequester() }
            val touchSlop = LocalViewConfiguration.current.touchSlop
            CompositionLocalProvider(LocalViewConfiguration provides (object :
                ViewConfiguration by LocalViewConfiguration.current {
                override val touchSlop: Float = touchSlop * 2.0f
            })) {
                LazyRow(
                    state = listState,
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                    contentPadding = PaddingValues(horizontal = MaterialTheme.padding.medium),
                    modifier = Modifier
                        .onFocusChanged { newFocus ->
                            hasFocus = newFocus.hasFocus
                        }
                        .focusGroup()
                        .focusRestorer(fallback = focusRequester),
                    verticalAlignment = Alignment.CenterVertically) {
                    itemsIndexed(items, key = key) { index, t ->
                        val response = transform(t)
                        val spec = rememberCardSpec(registry, response, isHorizontal, if (sourceRow == null) "resume" else "home")
                        val isFirstItem = index == 0
                        BridgeCard(spec = spec,
                            imageSize = calculateImageSize(spec.horizontal),
                            translation = ::translation,
                            response = response,
                            onAction = searchAction,
                            showText = true,
                            isHorizontal = isHorizontal,
                            modifier = Modifier
                                .width(posterWidth(spec.horizontal))
                                .focusOutline()
                                .let { modifier ->
                                    if (isFirstItem) {
                                        modifier.focusRequester(focusRequester)
                                    } else {
                                        modifier
                                    }
                                }
                                .animateItem(
                                    fadeInSpec = androidx.compose.animation.core.spring(stiffness = 400f),
                                    placementSpec = androidx.compose.animation.core.spring(
                                        stiffness = 400f,
                                        visibilityThreshold = androidx.compose.ui.unit.IntOffset(1, 1)
                                    ),
                                    fadeOutSpec = androidx.compose.animation.core.spring(stiffness = 400f)
                                ),
                            bottomContent = response.watchEpisode?.let { watchEpisode ->
                                {
                                    CustomText(
                                        response = response,
                                        watchEpisode = watchEpisode
                                    )
                                }
                            })
                    }
                    if (isLoading) {
                        items(count = 10, key = null, contentType = { null }) {
                            LoadingPoster(isHorizontal)
                        }
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun <T, V : Any> BridgeTvRow(registry: Registry,
        rowName: String,
        sourceRow: ImmutableHomePageList? = null,
        isExpandable: Boolean,
        isHorizontal: Boolean,
        isLoading: Boolean,
        showTitle: Boolean,
        listState: LazyListState = rememberLazyListState(),
        items: PersistentList<T>,
        key: (Int, T) -> V,
        transform: (T) -> ImmutableSearchResponse,
        onAction: (HomeAction) -> Unit
    ) {
        val searchAction = remember<(SearchResponseAction) -> Unit>(onAction, sourceRow, registry) {
            { item ->
                if (!registry.consumeRow(item, sourceRow)) onAction(HomeAction.ResultAction(item))
            }
        }

        val posterWidth = posterWidth(isHorizontal)
        val imageSize = calculateImageSize(isHorizontal)
        val pxValue = with(LocalDensity.current) { MaterialTheme.padding.medium.toPx() }
        val newBringIntoViewSpec = remember(pxValue) { LeftAlignedFocusFollower(pxValue) }
        CompositionLocalProvider(LocalBringIntoViewSpec provides newBringIntoViewSpec) {
            Column {
                if (showTitle) {
                    Text(
                        text = rowName,
                        modifier = Modifier.padding(MaterialTheme.padding.medium).let { m ->
                            val click = sourceRow?.let { registry.placement(it)["onHeaderClick"] } as? Function0<*>
                            if (click == null) m else m.focusOutline().clickable { click.invoke() }
                        },
                        color = MaterialTheme.colorScheme.onBackground,
                        style = MaterialTheme.typography.titleMedium,
                    )
                }

                Box(
                    contentAlignment = Alignment.CenterStart,
                ) {
                    val isPreview = LocalInspectionMode.current
                    val lastFocusIndex = rememberSaveable {
                        mutableIntStateOf(0)
                    }
                    var hasFocus by remember { mutableStateOf(false) }
                    val shouldLoadMore = remember {
                        derivedStateOf {
                            val lastVisibleIndex =
                                listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                            val totalItems = listState.layoutInfo.totalItemsCount
                            // Do not expand if zero, as it is probably loading
                            totalItems > 0 && lastVisibleIndex >= totalItems - 5
                        }
                    }

                    SideEffect(shouldLoadMore.value) {
                        if (shouldLoadMore.value && !isLoading && isExpandable) {
                            onAction(HomeAction.Expand(rowName))
                        }
                    }
                    val focusRequester = remember { FocusRequester() }

                    LazyRow(
                        state = listState,
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                        contentPadding = PaddingValues(horizontal = MaterialTheme.padding.medium),
                        modifier =
                            Modifier
                                .onFocusChanged { newFocus ->
                                    hasFocus = newFocus.hasFocus
                                }
                                .focusGroup()
                                .focusRestorer(focusRequester),
                        verticalAlignment = Alignment.CenterVertically) {
                        itemsIndexed(items, key = key) { index, t ->
                            val response = transform(t)
                            val spec = rememberCardSpec(registry, response, isHorizontal, if (sourceRow == null) "resume" else "home")
                            val isFirstItem = 0 == index
                            var isFocused by remember { mutableStateOf(false) }
                            BridgeCard(spec = spec,
                                imageSize = calculateImageSize(spec.horizontal),
                                translation = ::translation,
                                response = response,
                                onAction = searchAction,
                                showText = false,
                                onRelease = true,
                                isHorizontal = spec.horizontal,
                                modifier = Modifier
                                    .width(
                                        posterWidth(spec.horizontal) + if (isFocused) {
                                            FOCUS_EXTRA_WIDTH
                                        } else {
                                            0.dp
                                        }
                                    )
                                    .alpha(
                                        if (isFocused) {
                                            0.0f
                                        } else {
                                            1.0f
                                        }
                                    )
                                    .onFocusChanged { newFocus ->
                                        isFocused = newFocus.hasFocus
                                        if (newFocus.isFocused) {
                                            lastFocusIndex.intValue = index
                                        }
                                    }
                                    .let { modifier ->
                                        if (isFirstItem) {
                                            modifier.focusRequester(focusRequester)
                                        } else {
                                            modifier
                                        }
                                    }
                            )
                        }
                        if (isLoading) {
                            items(count = 10, key = null, contentType = { null }) {
                                LoadingPoster(isHorizontal)
                            }
                        }
                        item(key = "tail", contentType = null) {
                            Spacer(modifier = Modifier.width(LocalWindowInfo.current.containerSize.width.dp))
                        }
                    }

                    val overlayResponse: ImmutableSearchResponse? =
                        lastFocusIndex.intValue.let(items::getOrNull)?.let(transform)
                    if ((hasFocus || isPreview) && overlayResponse != null) {
                        val spec = rememberCardSpec(registry, overlayResponse, isHorizontal, if (sourceRow == null) "resume" else "home")
                        //val settings = LocalItemConfiguration.current
                        Row {
                            Spacer(modifier = Modifier.width(MaterialTheme.padding.medium))
                            Column {
                                BridgeCard(spec = spec,
                                    translation = ::translation,
                                    imageSize = calculateImageSize(spec.horizontal),
                                    /*customImage = {
                                        val errorPainter = BitmapPainter(
                                            if (isHorizontal) {
                                                settings.horizontalFallbackPoster
                                            } else {
                                                settings.verticalFallbackPoster
                                            }
                                        )
                                        Crossfade(targetState = overlayResponse) { target ->
                                            AsyncImage(
                                                contentScale = ContentScale.Crop,
                                                model = target.imageRequest(imageSize),
                                                contentDescription = target.name,
                                                error = errorPainter,
                                                fallback = errorPainter,
                                                modifier = Modifier.fillMaxSize()
                                            )
                                        }
                                    },*/
                                    response = overlayResponse,
                                    onAction = searchAction,
                                    innerModifier = Modifier.whiteOutline(hasFocus = true),
                                    showText = true,
                                    isClickable = false,
                                    isHorizontal = spec.horizontal,
                                    modifier = Modifier
                                        .width(posterWidth(spec.horizontal) + FOCUS_EXTRA_WIDTH)
                                        .background(MaterialTheme.colorScheme.background),
                                    bottomContent = overlayResponse.watchEpisode?.let { watchEpisode ->
                                        {
                                            CustomText(
                                                response = overlayResponse,
                                                watchEpisode = watchEpisode
                                            )
                                        }
                                    })
                            }
                        }
                    }
                }
            }
        }
    }

