package com.hsp1020.elevate

import android.app.Dialog
import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceResponse
import android.widget.ProgressBar
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SearchView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.settings.getCurrentLocale
import com.lagradost.cloudstream3.utils.SubtitleHelper.fromTagToLanguageName
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipInputStream

/** Localized menu label; the provider name remains unchanged. */
internal fun anissiaImportLabel(context: Context): String =
    when (getCurrentLocale(context).replace('_', '-').substringBefore('-').lowercase(Locale.ROOT)) {
        "ko" -> "Anissia에서 불러오기"
        "ja" -> "Anissiaから読み込む"
        "zh" -> "从 Anissia 加载"
        "es" -> "Cargar desde Anissia"
        "pt" -> "Carregar do Anissia"
        "fr" -> "Charger depuis Anissia"
        "de" -> "Von Anissia laden"
        "it" -> "Carica da Anissia"
        "ru" -> "Загрузить из Anissia"
        "uk" -> "Завантажити з Anissia"
        "tr" -> "Anissia'dan yükle"
        "ar" -> "التحميل من Anissia"
        "fa" -> "بارگیری از Anissia"
        "hi" -> "Anissia से लोड करें"
        "bn" -> "Anissia থেকে লোড করুন"
        "ur" -> "Anissia سے لوڈ کریں"
        "id", "ms" -> "Muat dari Anissia"
        "vi" -> "Tải từ Anissia"
        "th" -> "โหลดจาก Anissia"
        "fil", "tl" -> "Mag-load mula sa Anissia"
        "nl" -> "Laden vanuit Anissia"
        "pl" -> "Wczytaj z Anissia"
        "cs" -> "Načíst z Anissia"
        "sk" -> "Načítať z Anissia"
        "ro" -> "Încarcă din Anissia"
        "hu" -> "Betöltés az Anissia oldalról"
        "sv" -> "Läs in från Anissia"
        "da" -> "Indlæs fra Anissia"
        "no", "nb" -> "Last inn fra Anissia"
        "fi" -> "Lataa Anissiasta"
        "el" -> "Φόρτωση από Anissia"
        "he", "iw" -> "טעינה מ-Anissia"
        "ta" -> "Anissia இலிருந்து ஏற்று"
        "te" -> "Anissia నుండి లోడ్ చేయండి"
        "ml" -> "Anissia-യിൽ നിന്ന് ലോഡ് ചെയ്യുക"
        else -> "Load from Anissia"
    }

/** Use exactly the work-title component of the player's metadata presentation. */
internal fun anissiaRequest(vm: PlayerGeneratorViewModel,
    presentation: (LoadResponse) -> ElevateMetadataSwap.PlayerPresentation?,
    metadata: LoadResponse? = vm.state.generatorState?.response, context: Context? = null): ElevateAnissiaSearch.Request? {
    val state = vm.state.generatorState
    val episode = state?.meta as? ResultEpisode
    val offline = state?.meta as? ExtractorUri
    val shown = state?.response?.let(presentation)
    val title = shown?.title?.takeIf(String::isNotBlank)
        ?: episode?.headerName ?: offline?.headerName ?: metadata?.name ?: return null
    if (title.isBlank()) return null
    val row = episode?.let { shown?.present(it) ?: it }
    val type = row?.tvType ?: offline?.tvType ?: metadata?.type
    val movie = type?.isMovieType() == true
    val sync = metadata?.syncData.orEmpty() + shown?.sync.orEmpty()
    val ids = ElevateMediaIdentity.collect(metadata, episodeData = episode?.data, extraSync = shown?.sync)
    if (!ElevateMediaIdentity.anime(metadata, row, ids, sync, extraType = offline?.tvType,
            cachedAnime = context?.let { ElevateOfflineMedia.anime(it, offline?.parentId) },
            extraTags = shown?.genres)) return null
    val season = if (movie) null else row?.season ?: offline?.season
    val number = if (movie) null else row?.episode ?: offline?.episode
    val sourceSeason = ids.imdbSeason ?: season
    fun year(value: String?) = value?.take(4)?.toIntOrNull()?.takeIf { it in 1800..2100 }
    val seasonYear = sourceSeason?.let { sn ->
        runCatching { org.json.JSONObject(sync["metadata_season_years"].orEmpty()).optInt(sn.toString()) }
            .getOrNull()?.takeIf { it in 1800..2100 }
    }
    val firstYear = sourceSeason?.let { sn ->
        year(ElevateEpisodeMapping.sourceEpisodeStatuses(sync)[sn to 1]?.date)
            ?: ElevateMediaIdentity.episodes(metadata).filter { (it.season ?: 1) == sn && it.episode == 1 }
                .mapNotNull { ep -> ep.airDate?.let { date ->
                    java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
                        timeInMillis = date
                    }.get(java.util.Calendar.YEAR).takeIf { it in 1800..2100 }
                } }.distinct().singleOrNull()
    }
    val mapping = ElevateMediaIdentity.seasonMapping(sync, ids, sourceSeason)
    return ElevateAnissiaSearch.Request(title, season, number, seasonYear ?: firstYear, ids.tmdb, movie,
        ids = ids, mapping = mapping, sourceSeason = sourceSeason,
        fallbackYear = metadata?.year?.takeIf { movie || sourceSeason == 1 },
        yearSource = if (seasonYear != null) "SEASON_METADATA" else if (firstYear != null) "SEASON_E1" else null)

}

internal fun importAnissiaSubtitle(fragment: GeneratorPlayer, subtitle: SubtitleData) {
    GeneratorPlayer::class.java.getDeclaredMethod("addAndSelectSubtitles", Array<SubtitleData>::class.java)
        .apply { isAccessible = true }.invoke(fragment, arrayOf(subtitle) as Any)
}

/** Only downloaded, validated subtitle payloads are given to the native player. */
private object AnissiaFiles {
    private const val MAX_BYTES = 20 * 1024 * 1024
    private const val MAX_EXPANDED = 40 * 1024 * 1024
    private const val TTL = 7L * 86_400_000L
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private suspend fun bounded(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            check(out.size() + n <= limit) { "Subtitle too large" }
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun decodeText(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        if (bytes.size >= 2 && ((bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte()) ||
                (bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte())))
            return bytes.toString(Charsets.UTF_16).removePrefix("\uFEFF")
        val decoded = runCatching { Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString() }.getOrNull()
            ?: runCatching { Charset.forName("MS949").newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString() }.getOrNull()
        return decoded?.removePrefix("\uFEFF")?.takeUnless { '\u0000' in it }
    }
    private fun textSubtitle(bytes: ByteArray): Pair<String, ByteArray>? {
        val text = decodeText(bytes) ?: return null
        val mime = ElevateSubtitleTranslation.subtitleMime(text.toByteArray(Charsets.UTF_8))
        val ext = when {
            mime == "text/x-ssa" && text.contains("[Events]", true) &&
                text.contains("Dialogue:", true) -> "ass"
            mime == "text/vtt" && text.trimStart().startsWith("WEBVTT", true) -> "vtt"
            Regex("""(?m)\d{1,2}:\d{2}:\d{2}[,.]\d{3}\s*-->\s*\d{1,2}:\d{2}:\d{2}[,.]\d{3}""")
                .containsMatchIn(text) -> "srt"
            else -> return null
        }
        return ext to text.toByteArray(Charsets.UTF_8)
    }

    private suspend fun unpack(bytes: ByteArray, episode: Int?, season: Int?, strict: Boolean = true): Pair<String, ByteArray>? {
        if (bytes.size < 4 || bytes[0] != 'P'.code.toByte() || bytes[1] != 'K'.code.toByte())
            return textSubtitle(bytes)
        val candidates = mutableListOf<Pair<String, Pair<String, ByteArray>>>()
        var expanded = 0
        var count = 0
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val entry = zip.nextEntry ?: break
                check(++count <= 256) { "Too many ZIP entries" }
                // Count every entry, including fonts; never extract archive paths onto disk.
                val payload = bounded(zip, MAX_EXPANDED - expanded)
                expanded += payload.size
                if (!entry.isDirectory && entry.name.substringAfterLast('.').lowercase(Locale.ROOT) in
                    setOf("ass", "ssa", "srt", "vtt")) {
                    textSubtitle(payload)?.let { candidates += entry.name to it }
                }
                zip.closeEntry()
            }
        }
        if (candidates.size == 1) {
            val only = candidates.single()
            val evidence = AnissiaEpisodeEvidence.fileSpans(only.first)
            return only.second.takeUnless {
                strict && episode != null && evidence.isNotEmpty() &&
                    !AnissiaEpisodeEvidence.single(evidence, episode, season)
            }
        }
        val matched = candidates.filter {
            episode == null || AnissiaEpisodeEvidence.single(AnissiaEpisodeEvidence.fileSpans(it.first), episode, season)
        }
        // Multiple different files may represent different episodes or cuts; don't guess.
        return matched.singleOrNull()?.second
            ?: matched.distinctBy { digest(it.second.second) }.singleOrNull()?.second
    }

    private fun dir(ctx: Context) = File(ctx.cacheDir, "elevate-anissia").apply { mkdirs() }
    private fun cacheKey(hit: ElevateAnissiaSearch.Hit, request: ElevateAnissiaSearch.Request): String =
        digest(listOf(request.title, request.season, request.episode, hit.creator, hit.page, hit.label)
            .joinToString("|").toByteArray(Charsets.UTF_8))
    private fun track(file: File, creator: String) = SubtitleData(
        "Korean", "Anissia · $creator", Uri.fromFile(file).toString(), SubtitleOrigin.DOWNLOADED_FILE,
        ElevateSubtitleTranslation.subtitleMime(file), emptyMap(), "ko"
    )

    private fun cached(ctx: Context, key: String): File? =
        dir(ctx).listFiles()?.firstOrNull {
            it.name.substringBeforeLast('.') == key && it.isFile &&
                System.currentTimeMillis() - it.lastModified() in 0 until TTL
        }?.also { it.setLastModified(System.currentTimeMillis()) }

    private fun store(ctx: Context, content: Pair<String, ByteArray>, key: String, creator: String): SubtitleData {
        val folder = dir(ctx)
        val file = File(folder, "$key.${content.first}")
        synchronized(this) {
            if (!file.isFile || !file.readBytes().contentEquals(content.second)) {
                val tmp = File.createTempFile("anissia_", ".tmp", folder)
                try {
                    tmp.writeBytes(content.second)
                    check(tmp.renameTo(file)) { "Cannot save subtitle" }
                } finally { tmp.delete() }
            }
            file.setLastModified(System.currentTimeMillis())
            val cutoff = System.currentTimeMillis() - TTL
            folder.listFiles()?.filter { it != file && it.lastModified() < cutoff }?.forEach { it.delete() }
        }
        return track(file, creator)
    }

    suspend fun cachedTrack(ctx: Context, hit: ElevateAnissiaSearch.Hit, request: ElevateAnissiaSearch.Request): SubtitleData? =
        withContext(Dispatchers.IO) { cached(ctx, cacheKey(hit, request))?.let { track(it, hit.creator) } }

    suspend fun direct(ctx: Context, hit: ElevateAnissiaSearch.Hit, request: ElevateAnissiaSearch.Request): SubtitleData? =
        withContext(Dispatchers.IO) {
            val key = cacheKey(hit, request)
            cached(ctx, key)?.let { return@withContext track(it, hit.creator) }
            val url = hit.url ?: return@withContext null
            // Google Drive's public file-view links are HTML. Use its documented web download link.
            val uri = Uri.parse(url)
            val resolved = if (uri.host == "drive.google.com" && uri.pathSegments.firstOrNull() == "file" &&
                uri.pathSegments.getOrNull(1) == "d") uri.pathSegments.getOrNull(2)?.let {
                Uri.parse("https://drive.google.com/uc").buildUpon().appendQueryParameter("export", "download")
                    .appendQueryParameter("id", it).build().toString()
            } ?: url else url
            val payload = ElevateSubtitleLoader.readBytes(resolved, mapOf("Referer" to hit.page),
                MAX_BYTES, hit.page)
            val material = unpack(payload, request.episode, request.season) ?: return@withContext null
            store(ctx, material, key, hit.creator)
        }

    /** Download initiated by the user's normal interaction with a loaded website.
     * Cookies are read separately per redirect origin, never copied across hosts. */
    suspend fun browser(ctx: Context, url: String, agent: String, creator: String,
        request: ElevateAnissiaSearch.Request, hit: ElevateAnissiaSearch.Hit?): SubtitleData? =
        withContext(Dispatchers.IO) {
            var next = ElevateAnissiaSearch.webUrl(url) ?: return@withContext null
            val cookieManager = CookieManager.getInstance()
            repeat(6) {
                currentCoroutineContext().ensureActive()
                val conn = URL(next).openConnection() as HttpURLConnection
                try {
                    conn.connectTimeout = 10000
                    conn.readTimeout = 20000
                    conn.instanceFollowRedirects = false
                    conn.setRequestProperty("User-Agent", agent)
                    cookieManager.getCookie(next)?.takeIf { it.isNotBlank() }?.let {
                        conn.setRequestProperty("Cookie", it)
                    }
                    val code = conn.responseCode
                    conn.headerFields.entries.firstOrNull { it.key?.equals("Set-Cookie", true) == true }
                        ?.value?.forEach { cookieManager.setCookie(next, it) }
                    if (code in 300..399) {
                        val location = conn.getHeaderField("Location") ?: return@withContext null
                        val target = URI(next).resolve(location).toString()
                        next = ElevateAnissiaSearch.webUrl(target) ?: return@withContext null
                    } else {
                        if (code !in 200..299) return@withContext null
                        if (conn.contentLength > MAX_BYTES) return@withContext null
                        val bytes = conn.inputStream.use { bounded(it, MAX_BYTES) }
                        val material = unpack(bytes, request.episode, request.season, strict = hit != null) ?: return@withContext null
                        val key = hit?.let { cacheKey(it, request) } ?: digest(material.second)
                        return@withContext store(ctx, material, key, creator)
                    }
                } finally { conn.disconnect() }
            }
            null
        }
}

internal class ElevateAnissiaPicker(
    private val fragment: GeneratorPlayer,
    private val request: ElevateAnissiaSearch.Request,
    private val stillCurrent: () -> Boolean,
    private val applySubtitle: (SubtitleData) -> Unit
) {
    private val ctx = fragment.requireContext()
    private val owner = fragment.viewLifecycleOwner
    private val scope = owner.lifecycleScope
    private var dialog: Dialog? = null
    private var browser: Dialog? = null
    private var searchJob: Job? = null
    private var applyJob: Job? = null
    private var browserJob: Job? = null
    private var disposed = false
    private var serial = 0
    private val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_DESTROY) close()
    }

    private fun active() = !disposed && fragment.isAdded && stillCurrent() &&
        ElevateFeaturePrefs.enabled(ctx, ElevateFeature.ANISSIA_SUBTITLES)
    fun close() {
        if (disposed) return
        disposed = true
        serial++
        searchJob?.cancel(); applyJob?.cancel(); browserJob?.cancel()
        browser?.dismiss(); browser = null
        dialog?.dismiss(); dialog = null
        owner.lifecycle.removeObserver(observer)
    }
    private fun toast() {
        if (active()) Toast.makeText(ctx, R.string.no_subtitles, Toast.LENGTH_SHORT).show()
    }
    private fun finish(subtitle: SubtitleData) {
        if (!active()) { close(); return }
        close()
        applySubtitle(subtitle)
    }

    fun open() {
        if (!active()) return
        // Inflate the actual CloudStream layout/rows; no replacement of its online provider registry.
        val picker = Dialog(ctx, R.style.DialogFullscreenPlayer)
        val root = LayoutInflater.from(picker.context).inflate(R.layout.dialog_online_subtitles, null, false)
        picker.setContentView(root)
        fixSystemBarsPadding(root)
        val search = root.findViewById<SearchView>(R.id.subtitles_search)
        val list = root.findViewById<ListView>(R.id.subtitle_adapter)
        val loading = root.findViewById<View>(R.id.search_loading_bar)
        val apply = root.findViewById<MaterialButton>(R.id.apply_btt)
        val cancel = root.findViewById<MaterialButton>(R.id.cancel_btt)
        val yearButton = root.findViewById<MaterialButton>(R.id.year_btt)
        val filter = root.findViewById<View>(R.id.search_filter)
        val footer = root.findViewById<LinearLayout>(R.id.apply_btt_holder)
        // Inflate the host's actual Apply button, retaining its XML style, theme, padding,
        // font, text colors, background, min size and layout params.
        val buttonTemplate = LayoutInflater.from(picker.context)
            .inflate(R.layout.dialog_online_subtitles, null, false)
        val manual = buttonTemplate.findViewById<MaterialButton>(R.id.apply_btt)
        val manualParams = LinearLayout.LayoutParams(apply.layoutParams as LinearLayout.LayoutParams)
        (manual.parent as ViewGroup).removeView(manual)
        manual.id = View.generateViewId()
        manual.text = "Manual Search"
        footer.addView(manual, 0, manualParams)
        val korean = fromTagToLanguageName("ko", getCurrentLocale(ctx).replace('_', '-')) ?: "Korean"
        var selected: ElevateAnissiaSearch.Hit? = null
        // Metadata year remains a soft matching hint, never a default user filter.
        var year: Int? = null
        var explicitYear = false
        val adapter = object : ArrayAdapter<ElevateAnissiaSearch.Hit>(picker.context,
            R.layout.sort_bottom_single_choice_double_text) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = convertView ?: LayoutInflater.from(picker.context).inflate(
                    R.layout.sort_bottom_single_choice_double_text, parent, false)
                val item = getItem(position)
                v.findViewById<TextView>(R.id.main_text)?.text = item?.label.orEmpty()
                v.findViewById<TextView>(R.id.secondary_text)?.text =
                    if (item == null) "" else "$korean · ${item.creator}"
                v.findViewById<android.widget.ImageView>(R.id.drawable_end)?.setImageDrawable(null)
                return v
            }
        }
        list.adapter = adapter
        list.choiceMode = AbsListView.CHOICE_MODE_SINGLE
        list.setOnItemClickListener { _, _, position, _ -> selected = adapter.getItem(position) }
        fun setBusy(busy: Boolean) {
            loading.visibility = if (busy) View.VISIBLE else View.GONE
            apply.isEnabled = !busy
        }
        fun runSearch(value: String) {
            if (!active()) return
            val id = ++serial
            searchJob?.cancel()
            applyJob?.cancel()
            selected = null
            list.clearChoices()
            adapter.clear()
            setBusy(true)
            searchJob = scope.launch {
                try {
                    val hits = ElevateAnissiaSearch.search(request.copy(year = if (explicitYear) year else request.year, explicitYear = explicitYear), value)
                    if (id != serial || !active()) return@launch
                    adapter.addAll(hits)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    Log.w("ElevateAnissia", "Search failed: ${e.javaClass.simpleName}")
                    toast()
                } finally {
                    if (id == serial && active()) setBusy(false)
                }
            }
        }
        search.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextChange(newText: String?) = true
            override fun onQueryTextSubmit(query: String?): Boolean {
                query?.let(::runSearch)
                return true
            }
        })
        fun updateYear() { yearButton.text = year?.toString() ?: ctx.getString(R.string.none) }
        updateYear()
        yearButton.setOnClickListener {
            val thisYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
            val years = (thisYear downTo 1900).toList()
            val labels = (listOf(ctx.getString(R.string.none)) + years.map(Int::toString)).toTypedArray()
            androidx.appcompat.app.AlertDialog.Builder(picker.context)
                .setTitle(R.string.year)
                .setSingleChoiceItems(labels, year?.let { years.indexOf(it) + 1 } ?: 0) { d, which ->
                    year = years.getOrNull(which - 1)
                    explicitYear = true
                    updateYear(); d.dismiss(); runSearch(search.query.toString())
                }.show()
        }
        filter.setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(picker.context)
                .setTitle(R.string.subs_subtitle_languages).setSingleChoiceItems(arrayOf(korean), 0) { d, _ -> d.dismiss() }
                .show()
        }
        cancel.setOnClickListener { close() }
        manual.setOnClickListener {
            Log.i("ElevateAnissia", "MANUAL_SEARCH_CLICK disposed=$disposed added=${fragment.isAdded} searchShown=${dialog?.isShowing} browserShown=${browser?.isShowing}")
            applyJob?.cancel()
            val q = search.query.toString().ifBlank { request.title }
            openWeb(ElevateAnissiaSearch.manualUrl(q), null)
        }
        apply.setOnClickListener {
            val hit = selected ?: return@setOnClickListener
            if (!active() || applyJob?.isActive == true) return@setOnClickListener
            setBusy(true)
            val id = serial
            applyJob = scope.launch {
                try {
                    val subtitle = if (hit.browser) AnissiaFiles.cachedTrack(ctx, hit, request)
                        else AnissiaFiles.direct(ctx, hit, request)
                    if (!active() || id != serial) return@launch
                    if (subtitle != null) finish(subtitle) else openWeb(hit.page, hit)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    // A direct link may need the site's ordinary download flow.
                    if (active() && id == serial) openWeb(hit.page, hit)
                } finally { if (active() && id == serial) setBusy(false) }
            }
        }
        dialog = picker
        picker.setOnDismissListener { close() }
        owner.lifecycle.addObserver(observer)
        picker.show()
        search.setQuery(request.title, false)
        runSearch(request.title)
    }

    private fun openWeb(address: String, hit: ElevateAnissiaSearch.Hit?) {
        Log.i("ElevateAnissia", "WEB_REQUEST manual=${hit == null} disposed=$disposed added=${fragment.isAdded} current=${stillCurrent()} enabled=${ElevateFeaturePrefs.enabled(ctx, ElevateFeature.ANISSIA_SUBTITLES)} browserShown=${browser?.isShowing}")
        if (!active() || browser?.isShowing == true) {
            Log.w("ElevateAnissia", "WEB_ABORT inactive_or_existing_browser")
            return
        }
        val url = ElevateAnissiaSearch.webUrl(address) ?: run {
            Log.w("ElevateAnissia", "WEB_ABORT invalid_url"); toast(); return
        }
        var stage = "DIALOG_CREATE"
        var createdWindow: Dialog? = null
        var createdWeb: WebView? = null
        var cleaned = false
        fun cleanup() {
            if (cleaned) return
            cleaned = true
            browserJob?.cancel(); browserJob = null
            if (browser === createdWindow) browser = null
            createdWeb?.let { web ->
                runCatching { web.stopLoading() }
                runCatching { (web.parent as? ViewGroup)?.removeView(web) }
                runCatching { web.destroy() }
            }
        }
        try {
            val window = Dialog(fragment.requireActivity(), R.style.DialogFullscreenPlayer)
            createdWindow = window
            stage = "WEBVIEW_CREATE"
            val web = WebView(fragment.requireActivity())
            createdWeb = web
            Log.i("ElevateAnissia", "WEB_INIT webview_created")
            stage = "LAYOUT_CONFIG"
            val progress = ProgressBar(window.context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
            }
            val status = TextView(window.context).apply {
                text = ctx.getString(R.string.loading)
                gravity = android.view.Gravity.CENTER
                setTextColor(android.graphics.Color.WHITE)
            }
            val view = LinearLayout(window.context).apply {
                orientation = LinearLayout.VERTICAL
                addView(progress, LinearLayout.LayoutParams(-1, -2))
                addView(status, LinearLayout.LayoutParams(-1, -2))
                addView(web, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(MaterialButton(ContextThemeWrapper(window.context, R.style.BlackButton)).apply {
                    text = ctx.getString(R.string.sort_cancel)
                    setOnClickListener { window.dismiss() }
                }, LinearLayout.LayoutParams(-1, -2))
            }
            window.setContentView(view)
            fixSystemBarsPadding(view)
            stage = "SETTINGS"
            web.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
            var pageFailed = false
            fun pageError(reason: String) {
                pageFailed = true
                progress.visibility = View.GONE
                status.visibility = View.VISIBLE
                status.text = reason
                status.setOnClickListener { web.reload() }
                Log.w("ElevateAnissia", "WEB_ERROR $reason")
            }
            web.webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView, newProgress: Int) {
                    progress.progress = newProgress
                    progress.visibility = if (!pageFailed && newProgress < 100) View.VISIBLE else View.GONE
                }
            }
            web.webViewClient = object : WebViewClient() {
                @Suppress("DEPRECATION")
                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                    ElevateAnissiaSearch.webUrl(url) == null
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    request.isForMainFrame && ElevateAnissiaSearch.webUrl(request.url.toString()) == null
                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                    pageFailed = false
                    status.setOnClickListener(null)
                    status.text = ctx.getString(R.string.loading)
                    status.visibility = View.VISIBLE
                    progress.visibility = View.VISIBLE
                    Log.i("ElevateAnissia", "WEB_START host=${url?.let { Uri.parse(it).host }}")
                }
                override fun onPageCommitVisible(view: WebView, url: String?) {
                    if (!pageFailed) status.visibility = View.GONE
                    Log.i("ElevateAnissia", "WEB_VISIBLE host=${url?.let { Uri.parse(it).host }}")
                }
                override fun onPageFinished(view: WebView, url: String?) {
                    if (!pageFailed) status.visibility = View.GONE
                    Log.i("ElevateAnissia", "WEB_FINISH host=${url?.let { Uri.parse(it).host }}")
                }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) pageError("WebView error ${error.errorCode}")
                }
                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                    if (request.isForMainFrame) pageError("HTTP ${errorResponse.statusCode}")
                }
            }
            stage = "DOWNLOAD_LISTENER"
            web.setDownloadListener { downloadUrl, userAgent, disposition, mime, _ ->
                Log.i("ElevateAnissia", "WEB_DOWNLOAD active=${active()} busy=${browserJob?.isActive}")
                if (!active() || browserJob?.isActive == true) return@setDownloadListener
                val fileName = URLUtil.guessFileName(downloadUrl, disposition, mime)
                val ext = fileName.substringAfterLast('.').lowercase(Locale.ROOT)
                // A downloaded item must be a subtitle or ZIP. Never install or open other files.
                if (ext !in setOf("ass", "ssa", "srt", "vtt", "zip") &&
                    mime?.substringBefore(';') !in setOf("application/zip", "application/octet-stream", "text/plain")) {
                    toast(); return@setDownloadListener
                }
                val agent = userAgent ?: web.settings.userAgentString
                browserJob = scope.launch {
                    try {
                        val subtitle = AnissiaFiles.browser(ctx, downloadUrl, agent,
                            hit?.creator ?: "Anissia", request, hit)
                        if (!active() || !window.isShowing) return@launch
                        if (subtitle != null) finish(subtitle) else toast()
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { toast() }
                }
            }
            window.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && web.canGoBack()) {
                    web.goBack(); true
                } else false
            }
            browser = window
            window.setOnDismissListener {
                Log.i("ElevateAnissia", "WEB_DISMISS active=${active()}")
                cleanup()
                if (active()) dialog?.show()
            }
            stage = "HIDE_SEARCH"
            // Avoid two competing fullscreen dialog windows and restore the search on Back.
            dialog?.hide()
            stage = "SHOW_DIALOG"
            window.show()
            Log.i("ElevateAnissia", "WEB_SHOW showing=${window.isShowing}")
            window.window?.apply {
                setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            }
            Log.i("ElevateAnissia", "WEB_OPEN host=${Uri.parse(url).host}")
            stage = "POST_LOAD"
            val posted = web.post {
                Log.i("ElevateAnissia", "WEB_LOAD_CALLBACK showing=${window.isShowing} active=${active()}")
                if (window.isShowing && active()) {
                    try {
                        Log.i("ElevateAnissia", "WEB_LOAD host=${Uri.parse(url).host}")
                        web.loadUrl(url)
                        web.requestFocus()
                    } catch (e: Exception) {
                        Log.e("ElevateAnissia", "WEB_OPEN_FAILED stage=LOAD_URL type=${e.javaClass.name}")
                        Log.e("ElevateAnissia", e.stackTrace.joinToString("\n"))
                        window.dismiss(); toast()
                    }
                } else Log.w("ElevateAnissia", "WEB_ABORT load_callback_inactive")
            }
            Log.i("ElevateAnissia", "WEB_POST accepted=$posted")
            if (!posted) { window.dismiss(); toast() }
        } catch (e: Exception) {
            Log.e("ElevateAnissia", "WEB_OPEN_FAILED stage=$stage type=${e.javaClass.name}")
            Log.e("ElevateAnissia", e.stackTrace.joinToString("\n"))
            runCatching { createdWindow?.dismiss() }
            cleanup()
            if (active()) {
                dialog?.show()
                toast()
            }
        }
    }
}
