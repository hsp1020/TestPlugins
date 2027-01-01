
package com.hsp1020

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.view.View
import android.view.inspector.WindowInspector
import com.lagradost.cloudstream3.R
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getActivity
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.ui.subtitles.SUBTITLE_AUTO_SELECT_KEY
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import android.content.SharedPreferences
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

@CloudstreamPlugin
class StremioCPlugin : Plugin() {
    private val PREF_FILE = "StremioC"
    private var reloadScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val reloadMutex = Mutex()
    private var reloadGeneration = 0
    private var isUnloaded = false
    private val ratingUiHandler = Handler(Looper.getMainLooper())
    private var ratingPlotHook: RatingPlotImageHook? = null
    private var composeHome: StremioComposeHome? = null
    private var activeSettingsDialog: SettingsBottomFragment? = null
    private var activeBrowser: CatalogBrowserDialog? = null
    private val registeredProviders = mutableListOf<StremioC>()
    private var lastHomeProviderSignature: List<Triple<String, String, List<Pair<String, String>>>>? = null
    private fun dismissProviderPicker(host: AppCompatActivity) {

        runCatching {
            val roots = if (Build.VERSION.SDK_INT >= 29) WindowInspector.getGlobalWindowViews() else {

                val manager = Class.forName("android.view.WindowManagerGlobal")
                val instance = manager.getMethod("getInstance").invoke(null)
                @Suppress("UNCHECKED_CAST")
                (manager.getDeclaredField("mViews").apply { isAccessible = true }
                    .get(instance) as List<View>).toList()
            }
            roots.firstOrNull { root ->
                root.context.getActivity() === host &&
                    root.findViewById<View>(R.id.listview1) != null &&
                    root.findViewById<View>(R.id.tvtypes_chips_scroll) != null
            }?.findViewById<View>(R.id.cancel_btt)?.performClick()
        }
    }

    override fun load(context: Context) {
        if (isUnloaded) {
            reloadScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        }
        isUnloaded = false
        val appContext = context.applicationContext
        StremioC.initializeActorImage(appContext, resources)
        NativeCoilDispatcher.configure(appContext)

        val subtitlePrefs = appContext.getSharedPrefs()
        val rawSubtitleLanguage = subtitlePrefs.getString(SUBTITLE_AUTO_SELECT_KEY, null)
        if (rawSubtitleLanguage != null) {
            val language = rawSubtitleLanguage.trim().removeSurrounding("\"")
            // Compose reads the literal preference; the legacy settings reader expects JSON.
            val composeSettings = runCatching {
                Class.forName("com.lagradost.cloudstream3.ui.subtitles.SubtitlesScreen",
                    false, CloudStreamApp::class.java.classLoader)
            }.isSuccess
            val none = language.isEmpty() || language.equals("None", true) ||
                language.equals("und", true) || language == appContext.getString(R.string.none)
            val canonical = when {
                composeSettings && none -> "None"
                !composeSettings && language.equals("None",true) -> JSONObject.quote(appContext.getString(R.string.none))
                language.matches(Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*")) ->
                    if (composeSettings) language else JSONObject.quote(language)
                else -> rawSubtitleLanguage
            }
            if (canonical != rawSubtitleLanguage &&
                subtitlePrefs.getString(SUBTITLE_AUTO_SELECT_KEY, null) == rawSubtitleLanguage) {
                subtitlePrefs.edit().putString(SUBTITLE_AUTO_SELECT_KEY, canonical).apply()
            }
        }

        try {
            val stremioCBackupStr = try {
                CloudStreamApp.getKey<String>("native_backup_stremioc")
            } catch (e: Throwable) {
                null
            }

            if (!stremioCBackupStr.isNullOrBlank()) {
                val stremioCPrefs = appContext.getSharedPreferences("StremioC", Context.MODE_PRIVATE)
                val localComplete = stremioCPrefs.contains("stremio_c_restore_complete")
                val localHash = stremioCPrefs.getString("stremio_c_last_applied_backup_hash", "") ?: ""
                val incomingHash = stremioCBackupStr.hashCode().toString()

                if (!localComplete || localHash != incomingHash) {
                    val editor = stremioCPrefs.edit()
                    editor.clear() 
                    jsonToPrefs(JSONObject(stremioCBackupStr), editor)
                    editor.putBoolean("stremio_c_restore_complete", true)
                    editor.putString("stremio_c_last_applied_backup_hash", incomingHash)
                    editor.commit()
                }
            }
        } catch (e: Throwable) {
        }

        try {
            val streamPlayBackupStr = try {
                CloudStreamApp.getKey<String>("native_backup_streamplay")
            } catch (e: Throwable) {
                null
            }

            if (!streamPlayBackupStr.isNullOrBlank()) {
                val streamPlayPrefs = appContext.getSharedPreferences("StreamPlay", Context.MODE_PRIVATE)
                val localComplete = streamPlayPrefs.contains("streamplay_restore_complete")
                val localHash = streamPlayPrefs.getString("streamplay_last_applied_backup_hash", "") ?: ""
                val incomingHash = streamPlayBackupStr.hashCode().toString()

                if (!localComplete || localHash != incomingHash) {
                    val editor = streamPlayPrefs.edit()
                    editor.clear()
                    jsonToPrefs(JSONObject(streamPlayBackupStr), editor)
                    editor.putBoolean("streamplay_restore_complete", true)
                    editor.putString("streamplay_last_applied_backup_hash", incomingHash)
                    editor.commit()
                }
            }
        } catch (e: Throwable) {
        }

        try {
            registerMainAPI(StremioC("", "StremioC"))
        } catch (e: Throwable) {
        }
        reload(appContext)

        ratingUiHandler.post {
            runCatching { ratingPlotHook?.stop() }
            runCatching { composeHome?.close() }
            composeHome = runCatching {
                // Fail closed if the installed host lacks the required Compose API.
                Class.forName("com.lagradost.cloudstream3.ui.home.HomeFragment2", false,
                    CloudStreamApp::class.java.classLoader)
                StremioComposeHome(appContext as android.app.Application) { host, target, snapshot ->
                    openCatalogBrowser(host, target, snapshot)
                }
            }.getOrNull()
            ratingPlotHook = resources?.let { pluginResources ->
                runCatching {
                    RatingPlotImageHook(appContext, pluginResources) { target, snapshot ->
                        (CommonActivity.activity as? AppCompatActivity)?.let { host ->
                            openCatalogBrowser(host, target, snapshot)
                        }
                    }.also { it.start() }
                }.getOrNull()
            }
        }

        appContext.getSharedPreferences("StremioC", Context.MODE_PRIVATE).let { prefs ->
            if (listOf("collections_enabled", "collections_json", "collections_url").any { prefs.contains(it) }) {
                prefs.edit().remove("collections_enabled").remove("collections_json")
                    .remove("collections_url").apply()
            }
        }
        openSettings = { currentContext ->
            (currentContext.getActivity() as? AppCompatActivity)?.let { host ->
                if (host.isFinishing || host.isDestroyed) return@let
                activeBrowser?.dismiss()
                activeSettingsDialog?.dismiss()
                dismissProviderPicker(host)
                val prefs = appContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
                lateinit var settings: SettingsBottomFragment
                settings = SettingsBottomFragment(this, prefs, host)
                activeSettingsDialog = settings
                settings.show {
                    if (activeSettingsDialog === settings) activeSettingsDialog = null
                }
            }
        }
    }

    private fun openCatalogBrowser(
        host: AppCompatActivity,
        target: CatalogShortcutTarget? = null,
        snapshot: CatalogHomeSnapshot? = null,
        closeProviderPicker: Boolean = false
    ) {
        if (host.isFinishing || host.isDestroyed) return
        val pluginResources = resources ?: return
        activeBrowser?.dismiss()
        activeSettingsDialog?.dismiss()
        if (closeProviderPicker) dismissProviderPicker(host)
        val prefs = host.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        lateinit var browser: CatalogBrowserDialog

        val catalogTarget = if (target?.catalogId == "top" && !target.genre.isNullOrBlank())
            target.copy(addonUrl = "https://v3-cinemeta.strem.io/manifest.json")
        else target
        browser = CatalogBrowserDialog(host, pluginResources, prefs, { url ->
            stremioProviderSnapshot().filterIsInstance<StremioC>().firstOrNull {
                stremioManifestUrl(it.mainUrl.fixSourceUrl()) == stremioManifestUrl(url.fixSourceUrl())
            }
        }, catalogTarget, snapshot)
        activeBrowser = browser
        browser.show {
            if (activeBrowser === browser) {
                activeBrowser = null
                activeSettingsDialog?.dismiss()
                activeSettingsDialog = null
            }
        }
    }

    override fun beforeUnload() {
        isUnloaded = true
        lastHomeProviderSignature = null
        reloadGeneration++
        reloadScope.cancel()
        ratingUiHandler.post {
            activeBrowser?.dismiss()
            activeBrowser = null
            activeSettingsDialog?.dismiss()
            activeSettingsDialog = null
            runCatching { ratingPlotHook?.stop() }
            ratingPlotHook = null
            runCatching { composeHome?.close() }
            composeHome = null
        }
        super.beforeUnload()
    }

    private suspend fun reloadManifest(prefs: SharedPreferences, source: String): String? {
        val url = stremioManifestUrl(source)
        stremioReadManifest(prefs, source, requireFresh = true)?.let { return it }
        return runSuspendCatching {
            val response = StremioC.customSession.get(url, timeout = 20L)
            if (response.code !in 200..299) return@runSuspendCatching null
            val raw = response.text
            val parsed = JSONObject(raw)
            if (parsed.optJSONArray("catalogs") == null) return@runSuspendCatching null
            StremioC.saveManifest(prefs, url, raw, stremioManifestCachePolicy(response.headers),
                parsed.optString("version").takeIf { it.isNotBlank() })
            raw
        }.getOrNull() ?: stremioReadManifest(prefs, source)
    }

    fun reload(context: Context) {
        enqueueReload(context)
    }

    // Called only after SyncCS commits changed addon settings. Keep the same
    // registration and native home notification as the settings UI.
    fun reloadFromSync(context: Context): Job? {
        if (isUnloaded) return null
        StremioC.invalidateSyncSettingsCache()
        return enqueueReload(context)
    }

    private fun enqueueReload(context: Context): Job? {
        if (isUnloaded) return null
        val appContext = context.applicationContext
        val requestGeneration = ++reloadGeneration
        return reloadScope.launch {
            reloadMutex.withLock {
                if (isUnloaded || requestGeneration != reloadGeneration) return@withLock
                try {
                val prefs = appContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
                val links = SettingsRepository.readLinks(prefs).filter { it.enabled && it.link.isNotBlank() }

                registeredProviders.forEach { provider ->
                    APIHolder.allProviders.remove(provider)
                    APIHolder.removePluginMapping(provider)
                }
                registeredProviders.clear()
                val manifestPrefs = appContext.getSharedPreferences("StremioC_Manifest", Context.MODE_PRIVATE)
                // Installed CineStream can register after us during a cold start.
                // Reserve its known display name without loading/unloading external plugins.
                val reserveCineStream = links.any { it.name.equals("CineStream", ignoreCase = true) } &&
                    (PluginManager.getPluginsOnline().any { it.internalName.equals("CineStream", ignoreCase = true) } ||
                        PluginManager.getPluginsLocal().any { it.internalName.equals("CineStream", ignoreCase = true) })
                // Fetch distinct manifests in parallel, but register providers in the saved order.
                val limit = Semaphore(4)
                val manifests = links.distinctBy { stremioManifestUrl(it.link) }.associate { item ->
                    stremioManifestUrl(item.link) to async(Dispatchers.IO) {
                        runSuspendCatching {
                            val raw = limit.withPermit { reloadManifest(manifestPrefs, item.link) }
                            raw?.let { parseJson<StremioC.Manifest>(it) }
                        }.getOrNull()
                    }
                }
                for (item in links) {
                    try {
                        val manifest = manifests.getValue(stremioManifestUrl(item.link)).await()
                        currentCoroutineContext().ensureActive()
                        val searchCatalogs = manifest?.catalogs.orEmpty()
                            .filter { it.supportsSearch() && !it.id.isNullOrBlank() && !it.type.isNullOrBlank() }
                            .distinctBy { it.id to it.type }

                        val providers = stremioProviderSnapshot()
                        val collision = (reserveCineStream && item.name.equals("CineStream", ignoreCase = true)) ||
                            providers.any { it !is StremioC && it.name.equals(item.name, ignoreCase = true) }
                        val homeLabel = if (!collision) item.name else {
                            val occupied = providers.mapTo(HashSet()) { it.name.lowercase(java.util.Locale.ROOT) }
                            val base = "${item.name} (Stremio)"
                            var label = base
                            var suffix = 2
                            while (!occupied.add(label.lowercase(java.util.Locale.ROOT))) label = "$base (${suffix++})"
                            label
                        }
                        val homeProvider = StremioC(item.link, homeLabel, item.id, disableSearch = true)
                        val key = stremioCatalogKey(item.link)
                        val ttl = if (manifestPrefs.getBoolean("manifest_no_store_$key", false)) 0L else {
                            val now = System.currentTimeMillis()
                            val age = now - manifestPrefs.getLong("manifest_saved_at_$key", now)
                            val lifetime = manifestPrefs.getLong("manifest_ttl_ms_$key", 3_600_000L)
                            if (age in 0 until lifetime) lifetime - age else 0L
                        }
                        manifest?.let { homeProvider.primeManifest(it, ttl) }
                        registerMainAPI(homeProvider)
                        registeredProviders.add(homeProvider)

                        val occupied = stremioProviderSnapshot().mapTo(HashSet()) { it.name }
                        searchCatalogs.forEach { catalog ->
                            val catalogName = catalog.name?.trim().orEmpty()
                                .ifBlank { catalog.id.orEmpty() }
                            val typeName = catalog.type.orEmpty().replaceFirstChar { it.uppercase() }
                            val label = "${catalogName} - ${typeName}"
                            var uniqueLabel = label
                            var suffix = 2
                            while (!occupied.add(uniqueLabel)) {
                                uniqueLabel = "${label} (${suffix++})"
                            }
                            val provider = StremioC(
                                item.link, uniqueLabel, item.id, catalog.id, catalog.type,
                                showHome = false, searchResultProvider = homeProvider
                            )
                            provider.primeManifest(requireNotNull(manifest), ttl)
                            registerMainAPI(provider)
                            registeredProviders.add(provider)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                    }
                }
                currentCoroutineContext().ensureActive()
                val homeSignature = registeredProviders.filter { it.hasMainPage }.map { provider ->
                    Triple(provider.name, provider.mainUrl, provider.mainPage.map { it.name to it.data })
                }
                val homeChanged = (lastHomeProviderSignature ?: emptyList()) != homeSignature
                lastHomeProviderSignature = homeSignature
                runCatching { composeHome?.providersReloaded() }
                try {
                    MainActivity.afterPluginsLoadedEvent.invoke(homeChanged)
                } catch (e: Throwable) {
                }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                }
            }
        }
    }
}
