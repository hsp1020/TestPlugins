package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Resources
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.preference.PreferenceManager
import com.google.android.material.button.MaterialButton
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.utils.UIHelper.hideSystemUI

internal const val ELEVATE_UPSCALING_BUTTON_TAG = "elevate_upscaling_button"

/** Independent opt-in; use the same fragment and pre-prepare callback lifecycle
 * as native subtitle fixes. No player instance, overlay or polling loop. */
@OptIn(UnstableApi::class)
internal class UpscalingController(private val application: Application, private val resources: Resources) :
    Application.ActivityLifecycleCallbacks {
    private val prefs = application.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
    private val assets = UpscalingAssets(resources)
    private val nativePrefs = PreferenceManager.getDefaultSharedPreferences(application)
    private val hideNames = application.getString(R.string.hide_player_control_names_key)
    private val owners = linkedSetOf<FragmentActivity>()
    private val sessions = linkedMapOf<GeneratorPlayer, Session>()
    private var running = false

    private fun choice(): UpscalingChoice {
        val saved = prefs.getString("UPSCALING_METHOD", "ANIME4K") ?: "ANIME4K"
        val method = runCatching { UpscalingMethod.valueOf(if (saved == "SPAN") "QUICKSRNET" else saved) }
            .getOrDefault(UpscalingMethod.ANIME4K).takeUnless { it == UpscalingMethod.NONE } ?: UpscalingMethod.ANIME4K
        val mode = runCatching { Anime4KMode.valueOf(prefs.getString("UPSCALING_ANIME4K_MODE", "A") ?: "A") }.getOrDefault(Anime4KMode.A)
        val quality = runCatching { Anime4KQuality.valueOf(prefs.getString("UPSCALING_ANIME4K_QUALITY", "FAST") ?: "FAST") }.getOrDefault(Anime4KQuality.FAST)
        return UpscalingChoice(method, mode, quality)
    }
    private fun select(choice: UpscalingChoice) {
        Log.i("ElevateUpscaling", "PRESET_SELECTED method=${choice.method} mode=${choice.mode} quality=${choice.quality}")
        prefs.edit().putString("UPSCALING_METHOD", choice.method.name)
            .putString("UPSCALING_ANIME4K_MODE", choice.mode.name)
            .putString("UPSCALING_ANIME4K_QUALITY", choice.quality.name).apply()
        sessions.values.forEach { it.bridge?.change(it.effectiveChoice()) }
    }

    private val nativeSettings = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == hideNames) sessions.values.toList().forEach { it.root.post { it.syncStyle() } }
    }
    private val lifecycle = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, state: Bundle?) = bind(f)
        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) = bind(f)
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) { sessions.remove(f)?.detach() }
    }

    fun start() {
        if (running) return
        Log.i("ElevateUpscaling", "FEATURE_START method=${choice().method} mode=${choice().mode} quality=${choice().quality}")
        running = true
        nativePrefs.registerOnSharedPreferenceChangeListener(nativeSettings)
        application.registerActivityLifecycleCallbacks(this)
        PipLibraryNavigation.currentPlayerHost()?.let(::use)
    }
    fun stop() {
        if (!running) return
        Log.i("ElevateUpscaling", "FEATURE_STOP reopen video to apply")
        running = false
        application.unregisterActivityLifecycleCallbacks(this)
        nativePrefs.unregisterOnSharedPreferenceChangeListener(nativeSettings)
        owners.forEach { it.supportFragmentManager.unregisterFragmentLifecycleCallbacks(lifecycle) }
        owners.clear()
        sessions.values.forEach { it.detach() }
        sessions.clear()
    }
    private fun use(activity: FragmentActivity) {
        if (!running || !owners.add(activity)) return
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(lifecycle, true)
        activity.supportFragmentManager.visitElevateViews { _, f, _ -> bind(f) }
    }
    private fun bind(f: Fragment) {
        if (!running || f !is GeneratorPlayer || !f.isAdded) return
        val root = f.view ?: return
        val existing = sessions[f]
        val session = if (existing?.root === root) existing else {
            existing?.detach()
            Session(f, root).also { sessions[f] = it }
        }
        session.bind()
    }

    private inner class Session(val fragment: GeneratorPlayer, val root: View) {
        private val callbacks = ElevatePlayerCallbacks()
        var bridge: UpscalingBridge? = null
        private var currentPlayer: ExoPlayer? = null
        private var hasNativeDimensions = false
        private var awaitingChangedDimensions = false
        private var nativeFallback = false
        private var fallbackReason: String? = null
        private var button: MaterialButton? = null
        private var previous: View? = null
        private var next: View? = null
        private var previousRight = View.NO_ID
        private var nextLeft = View.NO_ID
        private var dialog: AlertDialog? = null
        private var dialogRefresh: (() -> Unit)? = null
        private var disabledForVideo = false
        private var hadPlayer = false

        fun effectiveChoice(): UpscalingChoice = choice().let { if (disabledForVideo) it.copy(method = UpscalingMethod.NONE) else it }
        private fun selectMethod(method: UpscalingMethod) {
            disabledForVideo = method == UpscalingMethod.NONE
            if (disabledForVideo) {
                Log.i("ElevateUpscaling", "VIDEO_PRESET_NONE")
                bridge?.change(effectiveChoice())
            } else select(choice().copy(method = method))
        }

        fun bind() {
            val host = ElevatePlayerCallbacks.hostOf(fragment)
            if (host != null && host.callbacks != null) {
                callbacks.bind(host) intercept@{ delegate, method, args ->
                    if (method.name == "playerUpdated") {
                        val p = args?.getOrNull(0) as? ExoPlayer
                        if (p !== currentPlayer) {
                            bridge?.stop()
                            bridge = null
                            hasNativeDimensions = false
                            awaitingChangedDimensions = false
                            currentPlayer = p
                            if (p != null) {
                                if (hadPlayer) disabledForVideo = false
                                hadPlayer = true
                            }
                            if (p != null && !nativeFallback && running) {
                                try {
                                    Log.i("ElevateUpscaling", "PLAYER_UPDATED fragment=${fragment.javaClass.simpleName}")
                                    val surface = fragment.playerView?.videoSurfaceView
                                    val display = UpscalingSize(surface?.width ?: 0, surface?.height ?: 0)
                                    if (UpscalingBridge.supportedRuntime()) {
                                        bridge = UpscalingBridge(root.context.applicationContext, resources,
                                            assets, p, effectiveChoice(), display, { size ->
                                            if (currentPlayer === p) repairChangedDimensions(size)
                                        }, {
                                            if (currentPlayer === p) dialogRefresh?.invoke()
                                        }) { reason ->
                                            if (running && currentPlayer === p && !nativeFallback) fallbackToNative(reason, null)
                                        }.also { Log.i("ElevateUpscaling", "INSTALL_QUEUED result=${it.install()}") }
                                    } else {
                                        fallbackReason = "Unsupported Media3 version"
                                        Log.i("ElevateUpscaling", "Unsupported runtime; native playback")
                                    }
                                } catch (failure: Exception) { Log.w("ElevateUpscaling", "Native playback", failure) }
                                catch (failure: LinkageError) { Log.w("ElevateUpscaling", "Incompatible runtime", failure) }
                            }
                        }
                    }
                    if (method.name == "playerError" && !nativeFallback && bridge?.attached == true) {
                        val error = args?.getOrNull(0) as? Throwable
                        if (error != null && UpscalingBridge.ownFailure(error)) {
                            fallbackToNative(bridge?.status?.takeUnless { it == "Active" } ?: "Native playback fallback", error) {
                                ElevatePlayerCallbacks.forward(delegate, method, args)
                            }
                            return@intercept null
                        }
                    }
                    val result = ElevatePlayerCallbacks.forward(delegate, method, args)
                    if (method.name == "playerDimensionsLoaded" && args?.size == 2 &&
                        bridge?.attached == true && !nativeFallback) {
                        val width = args[0] as? Int ?: 0
                        val height = args[1] as? Int ?: 0
                        if (width > 0 && height > 0) {
                            hasNativeDimensions = true
                            awaitingChangedDimensions = false
                        } else if (hasNativeDimensions) {
                            // Track changes first reset Media3's reported size to UNKNOWN.
                            // Do not infer a size or overwrite the native event.
                            val state = currentPlayer?.playbackState
                            awaitingChangedDimensions = state == androidx.media3.common.Player.STATE_BUFFERING ||
                                state == androidx.media3.common.Player.STATE_READY
                        }
                    }
                    result
                }
            }
            addButton()
            if (button == null) root.post {
                if (running && fragment.view === root && sessions[fragment] === this) addButton()
            }
        }

        private fun repairChangedDimensions(size: UpscalingSize) {
            // Restore only a label that the active native player reset during a real size switch.
            if (!awaitingChangedDimensions || !running || nativeFallback ||
                bridge?.attached != true || fragment.view !== root) return
            awaitingChangedDimensions = false
            try {
                fragment.setPlayerDimen(size.width to size.height)
                Log.i("ElevateUpscaling", "SOURCE_RESOLUTION_TRANSITION ${size.width}x${size.height}")
            } catch (failure: Exception) {
                Log.w("ElevateUpscaling", "Source resolution label unavailable", failure)
            } catch (failure: LinkageError) {
                Log.w("ElevateUpscaling", "Source resolution label incompatible", failure)
            }
        }

        private fun fallbackToNative(reason: String, error: Throwable?, onReloadFailure: () -> Unit = {}) {
            if (nativeFallback) return
            nativeFallback = true
            fallbackReason = "Not applied · Reopen video to retry"
            bridge?.stop()
            bridge = null
            hasNativeDimensions = false
            awaitingChangedDimensions = false
            Log.w("ElevateUpscaling", "Returning to native playback once: $reason", error)
            dialogRefresh?.invoke()
            root.post {
                if (fragment.isAdded && fragment.view === root) {
                    try {
                        Log.i("ElevateUpscaling", "NATIVE_RELOAD_START")
                        fragment.player.reloadPlayer(fragment.requireContext())
                        Log.i("ElevateUpscaling", "NATIVE_RELOAD_REQUESTED")
                    } catch (failure: Exception) {
                        Log.e("ElevateUpscaling", "Native reload failed", failure)
                        onReloadFailure()
                    }
                }
            }
        }

        private fun addButton() {
            if (!running || fragment.view !== root) return
            val scroll = root.findViewById<View>(R.id.player_controls_scroll) ?: return
            if (scroll.visibility == View.GONE) return
            val holder = root.findViewById<LinearLayout>(R.id.player_lock_holder) ?: return
            if (button?.parent === holder) { syncStyle(); return }
            removeButton()
            val sample = holder.findViewById<MaterialButton>(R.id.player_resize_btt)
                ?.takeIf { it.parent === holder && it.layoutParams is LinearLayout.LayoutParams } ?: return
            val iconId = resources.getIdentifier("ic_elevate_upscaling", "drawable", "com.example")
            val icon = if (iconId != 0) runCatching { resources.getDrawable(iconId, null) }.getOrNull() else null
            if (icon == null) return
            // Append to the same native holder, avoiding the PiP/Recap insertion slots.
            val left = (holder.childCount - 1 downTo 0).map { holder.getChildAt(it) }
                .firstOrNull { it.isFocusable && it.visibility == View.VISIBLE && it.id != View.NO_ID }
                ?: sample
            val index = holder.indexOfChild(left) + 1
            val right = holder.getChildAt(index)?.takeIf { it.isFocusable && it.id != View.NO_ID }
            val control = nativeExtraPlayerButton(root.context, sample, "Upscaling", icon).apply {
                tag = ELEVATE_UPSCALING_BUTTON_TAG
                setOnClickListener { showDialog() }
                nextFocusLeftId = left.id
                nextFocusRightId = right?.id ?: left.nextFocusRightId
            }
            previous = left
            next = right
            previousRight = left.nextFocusRightId
            nextLeft = right?.nextFocusLeftId ?: View.NO_ID
            holder.addView(control, index)
            left.nextFocusRightId = control.id
            right?.nextFocusLeftId = control.id
            button = control
            syncStyle()
        }

        fun syncStyle() {
            val control = button ?: return
            val sample = root.findViewById<MaterialButton>(R.id.player_resize_btt) ?: return
            control.setTextSize(TypedValue.COMPLEX_UNIT_PX, sample.textSize)
            control.iconPadding = sample.iconPadding
            control.iconGravity = sample.iconGravity
            control.setPadding(sample.paddingLeft, sample.paddingTop, sample.paddingRight, sample.paddingBottom)
        }

        private fun showDialog() {
            val act = fragment.activity ?: return
            if (dialog?.isShowing == true) return
            Log.i("ElevateUpscaling", "DIALOG_OPEN method=${effectiveChoice().method}")
            // Every control is inflated from the host's existing speed dialog.
            data class NativeParts(val root: LinearLayout, val label: TextView, val row: LinearLayout,
                                   val buttons: List<MaterialButton>)
            fun nativeParts(count: Int = 3): NativeParts? = runCatching {
                val body = LayoutInflater.from(act).inflate(R.layout.speed_dialog, LinearLayout(act), false) as LinearLayout
                val label = body.findViewById<TextView>(R.id.speed_text)
                val row = body.findViewById<MaterialButton>(R.id.speed_25).parent as LinearLayout
                val buttons = (0 until row.childCount).mapNotNull { row.getChildAt(it) as? MaterialButton }.toMutableList()
                val nativeCount = buttons.size
                while (count > buttons.size) {
                    val extraBody = LayoutInflater.from(act).inflate(R.layout.speed_dialog, null, false)
                    val extra = extraBody.findViewById<MaterialButton>(R.id.speed_25)
                    (extra.parent as LinearLayout).removeView(extra)
                    row.addView(extra)
                    buttons += extra
                }
                require(buttons.size >= count) { "Required $count buttons, got ${buttons.size}" }
                Log.d("ElevateUpscaling", "DIALOG_NATIVE_ROW original=$nativeCount requested=$count available=${buttons.size}")
                buttons.drop(count).forEach(row::removeView)
                body.removeAllViews()
                NativeParts(body, label, row, buttons.take(count))
            }.getOrElse {
                Log.e("ElevateUpscaling", "Native speed layout unavailable", it)
                null
            }
            data class DialogContent(
                val body: LinearLayout,
                val methodButtons: Map<UpscalingMethod, MaterialButton>,
                val buttonRows: List<List<MaterialButton>>,
                val methodRowSizes: List<Int>,
                val modeRowSizes: List<Int>,
                val refresh: () -> Unit,
                val expandedHeight: (Int, Int) -> Int
            )
            var refreshPopup: () -> Unit = {}
            fun buildContent(compact: Boolean, measurement: Boolean = false): DialogContent? {
                val methodGroups = UpscalingMethod.entries.toList().chunked(if (compact) 5 else 3)
                val methodParts = methodGroups.map { nativeParts(it.size) ?: return null }
                val modeGroups = Anime4KMode.entries.toList().chunked(if (compact) 6 else 3)
                val modeParts = modeGroups.map { nativeParts(it.size) ?: return null }
                val modeFirst = modeParts.first()
                val quality = nativeParts() ?: return null
                val methodInfo = nativeParts()?.label ?: return null
                val modeInfo = nativeParts()?.label ?: return null
                methodInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                modeInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                val body = methodParts.first().root
                val title = methodParts.first().label
                val titleBottomMargin = (title.layoutParams as LinearLayout.LayoutParams).bottomMargin
                val methodButtons = linkedMapOf<UpscalingMethod, MaterialButton>()
                val animeViews = listOf(modeFirst.label, modeInfo) + modeParts.map { it.row } + listOf(quality.row)
                var probeMode = Anime4KMode.A
                fun refresh() {
                    val selected = if (measurement)
                        UpscalingChoice(UpscalingMethod.ANIME4K, probeMode, Anime4KQuality.BALANCED)
                    else effectiveChoice()
                    val status = if (measurement) "Active" else bridge?.status ?: fallbackReason ?: "Reopen video to apply"
                    title.text = when {
                        selected.method == UpscalingMethod.NONE -> "Upscaling: None"
                        status == "Active" -> "Upscaling: ${selected.method.label}"
                        // Keep the detailed bridge states and logs; simplify only the visible label.
                        status == "Waiting for video" || status == "Processing first frame" ||
                            status.startsWith("Preparing QuickSRNet ") ||
                            status.startsWith("Downloading QuickSRNet QNN (") -> "Preparing"
                        else -> status
                    }
                    val hasDescription = selected.method != UpscalingMethod.NONE
                    methodInfo.text = if (hasDescription) selected.method.description else ""
                    methodInfo.visibility = if (hasDescription) View.VISIBLE else View.GONE
                    val titleParams = title.layoutParams as LinearLayout.LayoutParams
                    val bottomMargin = if (hasDescription) 0 else titleBottomMargin
                    if (titleParams.bottomMargin != bottomMargin) {
                        titleParams.bottomMargin = bottomMargin
                        title.layoutParams = titleParams
                    }
                    modeFirst.label.text = "Mode: ${selected.mode.label} / Quality: ${selected.quality.label}"
                    modeInfo.text = selected.mode.description
                    val anime = selected.method == UpscalingMethod.ANIME4K
                    animeViews.forEach { it.visibility = if (anime) View.VISIBLE else View.GONE }
                    val rows = methodParts.map { it.buttons } +
                        if (anime) modeParts.map { it.buttons } + listOf(quality.buttons) else emptyList()
                    rows.forEachIndexed { rowIndex, row ->
                        row.forEachIndexed { column, b ->
                            b.nextFocusLeftId = row[(column - 1).coerceAtLeast(0)].id
                            b.nextFocusRightId = row[(column + 1).coerceAtMost(row.lastIndex)].id
                            fun nearest(target: List<MaterialButton>) = target[((2 * column + 1) * target.size / (2 * row.size)).coerceAtMost(target.lastIndex)].id
                            b.nextFocusUpId = nearest(rows[(rowIndex - 1).coerceAtLeast(0)])
                            b.nextFocusDownId = nearest(rows[(rowIndex + 1).coerceAtMost(rows.lastIndex)])
                        }
                    }
                }
                fun preset(view: MaterialButton, label: String, click: () -> Unit) {
                    view.id = View.generateViewId()
                    view.text = label
                    if (!measurement) view.setOnClickListener { click(); refreshPopup() }
                }
                fun addCompactLabel(label: TextView) {
                    label.id = View.generateViewId()
                    val params = LinearLayout.LayoutParams(label.layoutParams as LinearLayout.LayoutParams)
                    params.topMargin = 0
                    params.bottomMargin = 0
                    body.addView(label, params)
                }
                body.addView(title)
                addCompactLabel(methodInfo)
                methodGroups.zip(methodParts).forEach { (methods, parts) ->
                    methods.zip(parts.buttons).forEach { (method, button) ->
                        preset(button, method.label) { selectMethod(method) }
                        methodButtons[method] = button
                    }
                    body.addView(parts.row)
                }
                addCompactLabel(modeFirst.label)
                addCompactLabel(modeInfo)
                modeGroups.zip(modeParts).forEach { (modes, parts) ->
                    modes.zip(parts.buttons).forEach { (mode, button) ->
                        preset(button, mode.label) { select(choice().copy(mode = mode)) }
                    }
                    body.addView(parts.row)
                }
                Anime4KQuality.entries.zip(quality.buttons).forEach { (q, button) ->
                    preset(button, q.label) { select(choice().copy(quality = q)) }
                }
                body.addView(quality.row)
                refresh()
                return DialogContent(body, methodButtons,
                    methodParts.map { it.buttons } + modeParts.map { it.buttons } + listOf(quality.buttons),
                    methodGroups.map { it.size }, modeGroups.map { it.size }, ::refresh,
                    { widthSpec, heightSpec ->
                        Anime4KMode.entries.maxOf { mode ->
                            probeMode = mode
                            refresh()
                            body.measure(widthSpec, heightSpec)
                            body.measuredHeight
                        }
                    })
            }
            // Measure both arrangements at the dialog's actual inner width. Keep the native
            // 3-column layout whenever its content fits; only compact when height is limited.
            val standard = buildContent(false) ?: return
            val compact = buildContent(true)
            // Detached probes measure the complete Anime4K layout independently of the
            // selected method. Lock the arrangement to the available viewport, not which
            // rows happen to be visible when a different method is chosen.
            val standardProbe = buildContent(false, measurement = true) ?: standard
            val compactProbe = compact?.let { buildContent(true, measurement = true) }
            var probeWidth = -1
            var probeFontScale = -1f
            var standardExpandedHeight = 0
            var compactExpandedHeight = Int.MAX_VALUE
            var compactFitsWidth = false
            var layoutWindowHeight = -1
            var layoutWidth = -1
            var layoutFontScale = -1f
            var layoutBudgetHeight = 0
            var compactPreferred = false
            refreshPopup = {
                standard.refresh()
                compact?.refresh?.invoke()
            }
            // Preserve native button sizes and horizontal spacing. Only the compact variant
            // may reclaim the original row margins when the actual viewport needs it.
            data class RowSpacing(val row: View, val top: Int, val bottom: Int)
            val compactSpacing = compact?.buttonRows.orEmpty().mapNotNull { buttons ->
                val row = buttons.firstOrNull()?.parent as? View ?: return@mapNotNull null
                val params = row.layoutParams as? LinearLayout.LayoutParams ?: return@mapNotNull null
                RowSpacing(row, params.topMargin, params.bottomMargin)
            }
            val minRowMargin = (4f * act.resources.displayMetrics.density + 0.5f).toInt()
            fun fitCompactSpacing(content: DialogContent, availableHeight: Int, widthSpec: Int, heightSpec: Int): Boolean {
                val visible = compactSpacing.filter { it.row.visibility == View.VISIBLE }
                // Reconstruct the height at native margins, also on a later remeasure.
                val nativeMarginHeight = visible.sumOf { it.top + it.bottom }
                val currentMarginHeight = visible.sumOf {
                    val params = it.row.layoutParams as LinearLayout.LayoutParams
                    params.topMargin + params.bottomMargin
                }
                val nativeHeight = content.body.measuredHeight + nativeMarginHeight - currentMarginHeight
                fun capacity(original: Int) = (original - minRowMargin).coerceAtLeast(0)
                var remainingCapacity = visible.sumOf { capacity(it.top) + capacity(it.bottom) }
                var remainingCut = (nativeHeight - availableHeight).coerceIn(0, remainingCapacity)
                // Distribute the necessary reduction proportionally, preserving a gap between rows.
                fun fittedMargin(original: Int): Int {
                    val cap = capacity(original)
                    val cut = if (remainingCapacity == 0) 0
                        else (remainingCut.toLong() * cap / remainingCapacity).toInt()
                    remainingCut -= cut
                    remainingCapacity -= cap
                    return original - cut
                }
                var changed = false
                visible.forEach { spacing ->
                    val params = spacing.row.layoutParams as LinearLayout.LayoutParams
                    val top = fittedMargin(spacing.top)
                    val bottom = fittedMargin(spacing.bottom)
                    if (params.topMargin != top || params.bottomMargin != bottom) {
                        params.topMargin = top
                        params.bottomMargin = bottom
                        spacing.row.layoutParams = params
                        changed = true
                    }
                }
                if (changed) content.body.measure(widthSpec, heightSpec)
                return changed
            }
            var activeContent = standard
            var lastLayoutLog: String? = null
            val bodyFrame = FrameLayout(act)
            val originalParams = standard.body.layoutParams
            bodyFrame.addView(standard.body, FrameLayout.LayoutParams(-1, -2))
            compact?.body?.let {
                it.visibility = View.GONE
                bodyFrame.addView(it, FrameLayout.LayoutParams(-1, -2))
            }
            val scroll = object : ScrollView(act) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED) return
                    val availableWidth = measuredWidth - paddingLeft - paddingRight
                    val availableHeight = View.MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom
                    if (availableWidth <= 0 || availableHeight <= 0) return
                    val widthSpec = View.MeasureSpec.makeMeasureSpec(availableWidth, View.MeasureSpec.EXACTLY)
                    val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                    val fontScale = act.resources.configuration.fontScale
                    if (probeWidth != availableWidth || probeFontScale != fontScale) {
                        probeWidth = availableWidth
                        probeFontScale = fontScale
                        standardExpandedHeight = standardProbe.expandedHeight(widthSpec, heightSpec)
                        compactExpandedHeight = compactProbe?.expandedHeight?.invoke(widthSpec, heightSpec) ?: Int.MAX_VALUE
                        // Probe all controls, even when Anime4K is not currently selected.
                        compactFitsWidth = compactProbe?.buttonRows?.flatten()?.all { button ->
                            val label = button.transformationMethod?.getTransformation(button.text, button)
                                ?: button.text
                            android.text.Layout.getDesiredWidth(label, button.paint) <=
                                button.measuredWidth - button.compoundPaddingLeft - button.compoundPaddingRight
                        } == true
                    }
                    val standardHeight = standardExpandedHeight
                    val windowHeight = act.window.decorView.height
                    if (layoutWidth != availableWidth || layoutWindowHeight != windowHeight || layoutFontScale != fontScale) {
                        layoutWidth = availableWidth
                        layoutWindowHeight = windowHeight
                        layoutFontScale = fontScale
                        layoutBudgetHeight = availableHeight
                        compactPreferred = standardHeight > layoutBudgetHeight && compactFitsWidth &&
                            compactExpandedHeight < standardHeight
                    }
                    var next = standard
                    var compactSpacingChanged = false
                    if (compactPreferred && compact != null) {
                        next = compact
                        compact.body.measure(widthSpec, heightSpec)
                        compactSpacingChanged = fitCompactSpacing(compact, availableHeight, widthSpec, heightSpec)
                    }
                    if (activeContent !== next) {
                        val focusedLabel = (activeContent.body.findFocus() as? MaterialButton)?.text?.toString()
                        activeContent.body.visibility = View.GONE
                        activeContent = next
                        next.body.visibility = View.VISIBLE
                        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                        if (focusedLabel != null) {
                            post {
                                if (activeContent === next && isShown) {
                                    next.buttonRows.flatten().firstOrNull { it.text.toString() == focusedLabel }
                                        ?.takeIf { it.isShown }?.requestFocus()
                                }
                            }
                        }
                    } else if (next === compact && compactSpacingChanged) {
                        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    }
                    val detail = "rows=${next.methodRowSizes} modeRows=${next.modeRowSizes} " +
                        "available=${availableWidth}x$availableHeight layoutBudget=$layoutBudgetHeight standardHeight=$standardHeight " +
                        "compactExpandedHeight=$compactExpandedHeight contentHeight=${next.body.measuredHeight} compact=${next !== standard} " +
                        "viewportHeight=${measuredHeight - paddingTop - paddingBottom} " +
                        "scrollNeeded=${next.body.measuredHeight > measuredHeight - paddingTop - paddingBottom}"
                    if (lastLayoutLog != detail) {
                        lastLayoutLog = detail
                        Log.i("ElevateUpscaling", "DIALOG_LAYOUT $detail")
                    }
                }
            }.apply {
                layoutParams = originalParams
                isVerticalScrollBarEnabled = false
                addView(bodyFrame, FrameLayout.LayoutParams(-1, -2))
            }
            val popup = AlertDialog.Builder(act, R.style.AlertDialogCustom).setView(scroll).create()
            dialog = popup
            dialogRefresh = refreshPopup
            popup.setOnDismissListener { dialogRefresh = null; dialog = null; act.hideSystemUI() }
            popup.show()
            Log.i("ElevateUpscaling", "DIALOG_SHOWN method=${effectiveChoice().method}")
            activeContent.methodButtons[effectiveChoice().method]?.requestFocus()
        }

        private fun removeButton() {
            val control = button ?: return
            previous?.takeIf { it.nextFocusRightId == control.id }?.nextFocusRightId = previousRight
            next?.takeIf { it.nextFocusLeftId == control.id }?.nextFocusLeftId = nextLeft
            if (control.hasFocus()) previous?.requestFocus()
            (control.parent as? LinearLayout)?.removeView(control)
            control.setOnClickListener(null)
            button = null
            previous = null
            next = null
        }
        fun detach() {
            dialog?.dismiss()
            dialogRefresh = null
            dialog = null
            callbacks.detach()
            bridge?.stop()
            bridge = null
            currentPlayer = null
            hasNativeDimensions = false
            awaitingChangedDimensions = false
            removeButton()
        }
    }

    override fun onActivityStarted(activity: Activity) { PipLibraryNavigation.playerHost(activity)?.let(::use) }
    override fun onActivityResumed(activity: Activity) { PipLibraryNavigation.playerHost(activity)?.let(::use) }
    override fun onActivityDestroyed(activity: Activity) {
        if (activity is FragmentActivity && owners.remove(activity)) {
            activity.supportFragmentManager.unregisterFragmentLifecycleCallbacks(lifecycle)
            sessions.keys.filter { it.activity === activity }.toList().forEach { sessions.remove(it)?.detach() }
        }
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
}
