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
import android.widget.Toast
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
    // Diagnostic selection is intentionally process-local, not a preference.
    private var benchmarkVariant: UpscalingVariant? = null

    private fun choice(): UpscalingChoice {
        val saved = prefs.getString("UPSCALING_METHOD", "ANIME4K") ?: "ANIME4K"
        val method = runCatching { UpscalingMethod.valueOf(if (saved == "SPAN") "QUICKSRNET" else saved) }
            .getOrDefault(UpscalingMethod.ANIME4K)
        val mode = runCatching { Anime4KMode.valueOf(prefs.getString("UPSCALING_ANIME4K_MODE", "A") ?: "A") }.getOrDefault(Anime4KMode.A)
        val quality = runCatching { Anime4KQuality.valueOf(prefs.getString("UPSCALING_ANIME4K_QUALITY", "FAST") ?: "FAST") }.getOrDefault(Anime4KQuality.FAST)
        return UpscalingChoice(method, mode, quality, method.resolveVariant(benchmarkVariant ?: method.defaultVariant))
    }
    private fun select(choice: UpscalingChoice) {
        val previous = this.choice()
        val selected = choice.copy(variant = choice.method.resolveVariant(choice.variant))
        Log.i("ElevateUpscaling", "PRESET_SELECTED method=${selected.method} mode=${selected.mode} quality=${selected.quality} variant=${selected.variant}")
        if (previous.method != selected.method || previous.mode != selected.mode || previous.quality != selected.quality) {
            prefs.edit().putString("UPSCALING_METHOD", selected.method.name)
                .putString("UPSCALING_ANIME4K_MODE", selected.mode.name)
                .putString("UPSCALING_ANIME4K_QUALITY", selected.quality.name).apply()
        }
        sessions.values.forEach { it.bridge?.cancelBenchmark("manual selection"); it.bridge?.change(selected) }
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
        benchmarkVariant = null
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
                            if (p != null && !nativeFallback && running) {
                                try {
                                    Log.i("ElevateUpscaling", "PLAYER_UPDATED fragment=${fragment.javaClass.simpleName}")
                                    val surface = fragment.playerView?.videoSurfaceView
                                    val display = UpscalingSize(surface?.width ?: 0, surface?.height ?: 0)
                                    if (UpscalingBridge.supportedRuntime()) {
                                        bridge = UpscalingBridge(root.context.applicationContext, resources,
                                            assets, p, choice(), display, { size ->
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
                                } catch (failure: Exception) {
                                    val reason = "Connection failed"
                                    fallbackReason = reason
                                    Log.w("ElevateUpscaling", reason, failure)
                                    dialogRefresh?.invoke()
                                } catch (failure: LinkageError) {
                                    val reason = "Incompatible media library"
                                    fallbackReason = reason
                                    Log.w("ElevateUpscaling", reason, failure)
                                    dialogRefresh?.invoke()
                                }
                            }
                        }
                    }
                    if (method.name == "playerError" && !nativeFallback && bridge?.attached == true) {
                        val error = args?.getOrNull(0) as? Throwable
                        if (error != null && UpscalingBridge.ownFailure(error)) {
                            val reason = UpscalingBridge.unsupportedFailureReason(error)
                                ?: bridge?.status?.takeUnless {
                                    it == "Active" || it == "Waiting for video" || it == "Processing first frame" ||
                                        it.startsWith("Preparing") || it.startsWith("Downloading")
                                } ?: "Frame processing failed"
                            fallbackToNative(reason, error) {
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
            val failedPlayer = currentPlayer
            nativeFallback = true
            fallbackReason = reason
            bridge?.stop()
            bridge = null
            hasNativeDimensions = false
            awaitingChangedDimensions = false
            Log.w("ElevateUpscaling", "Returning to native playback once: $reason", error)
            dialogRefresh?.invoke()
            root.post {
                // The user may have already switched to another source while
                // this recovery was posted. Never reload that replacement.
                if (!fragment.isAdded || fragment.view !== root ||
                    failedPlayer == null || fragment.playerView?.player !== failedPlayer) return@post
                try {
                    val intent = ElevateHostAccess.capturePlaybackIntent(fragment)
                    Log.i("ElevateUpscaling", "NATIVE_RELOAD_START playWhenReady=${intent?.playWhenReady}")
                    fragment.player.reloadPlayer(fragment.requireContext())
                    ElevateHostAccess.restorePlaybackIntent(fragment, intent)
                    Log.i("ElevateUpscaling", "NATIVE_RELOAD_REQUESTED playWhenReady=${fragment.playerView?.player?.playWhenReady}")
                } catch (failure: Exception) {
                    Log.e("ElevateUpscaling", "Native reload failed", failure)
                    onReloadFailure()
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
            Log.i("ElevateUpscaling", "DIALOG_OPEN method=${choice().method}")
            // Every control is inflated from the host's existing speed dialog.
            data class NativeParts(val root: LinearLayout, val label: TextView, val row: LinearLayout,
                                   val buttons: List<MaterialButton>)
            fun nativeParts(): NativeParts? = runCatching {
                val body = LayoutInflater.from(act).inflate(R.layout.speed_dialog, LinearLayout(act), false) as LinearLayout
                val label = body.findViewById<TextView>(R.id.speed_text)
                val row = body.findViewById<MaterialButton>(R.id.speed_25).parent as LinearLayout
                val buttons = (0 until row.childCount).mapNotNull { row.getChildAt(it) as? MaterialButton }
                require(buttons.size >= 3) { "Native speed row needs three buttons" }
                buttons.drop(3).forEach(row::removeView)
                body.removeAllViews()
                NativeParts(body, label, row, buttons.take(3))
            }.getOrElse {
                Log.e("ElevateUpscaling", "Native speed layout unavailable", it)
                null
            }
            // One set of native controls. Reflow the same buttons, never swap two dialog trees.
            val methodParts = (0..2).map { nativeParts() ?: return }
            val modeParts = (0..1).map { nativeParts() ?: return }
            val quality = nativeParts() ?: return
            val benchmark = nativeParts() ?: return
            val automatic = nativeParts() ?: return
            val qsn = nativeParts() ?: return
            qsn.buttons.drop(1).forEach(qsn.row::removeView)
            val qsnButton = qsn.buttons.first()
            automatic.row.removeView(automatic.buttons[2])
            val capture = nativeParts() ?: return
            capture.row.removeView(capture.buttons[2])
            val body = methodParts.first().root
            val title = methodParts.first().label
            val methodInfo = methodParts[1].label
            val modeInfo = methodParts[2].label
            val modeTitle = modeParts.first().label
            val titleBottomMargin = (title.layoutParams as LinearLayout.LayoutParams).bottomMargin
            val methodRows = methodParts.map { it.row }
            val modeRows = modeParts.map { it.row }
            val rows = methodRows + modeRows + quality.row + benchmark.row + capture.row + automatic.row + qsn.row
            val benchmarkTitle = benchmark.label
            benchmark.row.removeView(benchmark.buttons[2])
            val benchmarkButtons = benchmark.buttons.take(2)
            val automaticButtons = automatic.buttons.take(2)
            val captureButtons = capture.buttons.take(2)
            val methods = methodParts.flatMap { it.buttons }
            val modes = modeParts.flatMap { it.buttons }
            val allButtons = methods + modes + quality.buttons + benchmarkButtons + captureButtons + automaticButtons + qsnButton
            val buttonParams = allButtons.associateWith { LinearLayout.LayoutParams(it.layoutParams as LinearLayout.LayoutParams) }
            val rowParams = rows.associateWith { LinearLayout.LayoutParams(it.layoutParams as LinearLayout.LayoutParams) }
            val methodButtons = UpscalingMethod.entries.zip(methods).toMap()

            fun label(view: TextView, info: Boolean = false) {
                view.id = View.generateViewId()
                if (info) view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                val params = LinearLayout.LayoutParams(view.layoutParams as LinearLayout.LayoutParams)
                params.topMargin = 0
                params.bottomMargin = 0
                body.addView(view, params)
            }
            body.addView(title)
            label(methodInfo, true)
            methodRows.forEach { body.addView(it) }
            label(modeTitle)
            label(modeInfo, true)
            modeRows.forEach { body.addView(it) }
            body.addView(quality.row)
            label(benchmarkTitle, true)
            body.addView(benchmark.row)
            body.addView(capture.row)
            body.addView(automatic.row)
            body.addView(qsn.row)

            fun arrange(compact: Boolean) {
                fun pack(groupRows: List<LinearLayout>, buttons: List<MaterialButton>, columns: Int) {
                    groupRows.forEach { it.removeAllViews() }
                    buttons.chunked(columns).forEachIndexed { index, group ->
                        group.forEach { button -> groupRows[index].addView(button, LinearLayout.LayoutParams(buttonParams.getValue(button))) }
                    }
                }
                pack(methodRows, methods, if (compact) 5 else 3)
                pack(modeRows, modes, if (compact) 6 else 3)
                rows.forEach { it.layoutParams = LinearLayout.LayoutParams(rowParams.getValue(it)) }
            }

            fun render(selected: UpscalingChoice, status: String, setFocus: Boolean, canAdjustAnime4K: Boolean = true) {
                title.text = when {
                    selected.method == UpscalingMethod.NONE -> "Upscaling: None"
                    status == "Active" -> "Upscaling: ${selected.method.label}"
                    status == "Waiting for video" || status == "Processing first frame" ||
                        status.startsWith("Preparing QuickSRNet ") ||
                        status.startsWith("Downloading QuickSRNet QNN (") -> "Preparing"
                    else -> status
                }
                val hasDescription = selected.method != UpscalingMethod.NONE
                methodInfo.text = if (hasDescription) selected.method.description else ""
                methodInfo.visibility = if (hasDescription) View.VISIBLE else View.GONE
                val titleParams = title.layoutParams as LinearLayout.LayoutParams
                val margin = if (hasDescription) 0 else titleBottomMargin
                if (titleParams.bottomMargin != margin) {
                    titleParams.bottomMargin = margin
                    title.layoutParams = titleParams
                }
                modeTitle.text = "Mode: ${selected.mode.label} / Quality: ${selected.quality.label}"
                modeInfo.text = selected.mode.description
                val anime = selected.method == UpscalingMethod.ANIME4K && canAdjustAnime4K
                modeTitle.visibility = if (anime) View.VISIBLE else View.GONE
                modeInfo.visibility = if (anime) View.VISIBLE else View.GONE
                rows.forEach { row ->
                    row.visibility = if (row.childCount > 0 && (row in methodRows || (anime && row !== benchmark.row) ||
                        (row === benchmark.row && selected.method.hasOptimizedVariant) || row === capture.row || row === automatic.row || row === qsn.row)) View.VISIBLE else View.GONE
                }
                val actual = bridge?.actualChoice?.takeIf { it.method == selected.method }
                val actualText = if (actual != null && actual.variant != selected.variant) " → ${actual.variant}" else ""
                benchmarkTitle.text = if (bridge?.benchmarkRunning == true) bridge?.benchmarkStatus else "Benchmark: ${selected.variant}$actualText" +
                    (bridge?.capturedPositionMs?.let { ms ->
                        val seconds = ms / 1000
                        " · ~%02d:%02d:%02d".format(java.util.Locale.ROOT, seconds / 3600, seconds / 60 % 60, seconds % 60)
                    } ?: bridge?.capturedPtsUs?.let { " · PTS $it µs" } ?: "")
                val benchmarking = bridge?.benchmarkRunning == true
                methods.forEach { it.isEnabled = !benchmarking }
                modes.forEach { it.isEnabled = !benchmarking }
                quality.buttons.forEach { it.isEnabled = !benchmarking }
                benchmarkButtons.forEach { it.isEnabled = canAdjustAnime4K && !benchmarking }
                automaticButtons[0].text = if (benchmarking) "Cancel Benchmark" else "Basic Benchmark"
                automaticButtons[1].text = "Optimized Benchmark"
                automaticButtons[0].isEnabled = benchmarking || canAdjustAnime4K
                automaticButtons[1].isEnabled = !benchmarking && canAdjustAnime4K
                qsnButton.isEnabled = !benchmarking && canAdjustAnime4K
                val capturable = !benchmarking && canAdjustAnime4K && (status == "Active" || status == "No upscale needed" || status == "Disabled for this video") && actual != null && bridge?.captureBusy == false
                captureButtons[0].isEnabled = capturable
                captureButtons[1].isEnabled = capturable && bridge?.capturedPtsUs != null
                if (setFocus) {
                    val visible = rows.filter { it.visibility == View.VISIBLE }.map { row ->
                        (0 until row.childCount).map { row.getChildAt(it) as MaterialButton }
                            .filter { it.visibility == View.VISIBLE && it.isEnabled }
                    }.filter { it.isNotEmpty() }
                    visible.forEachIndexed { index, buttons ->
                        buttons.forEachIndexed { column, button ->
                            button.nextFocusLeftId = buttons[(column - 1).coerceAtLeast(0)].id
                            button.nextFocusRightId = buttons[(column + 1).coerceAtMost(buttons.lastIndex)].id
                            fun nearest(target: List<MaterialButton>) =
                                target[((2 * column + 1) * target.size / (2 * buttons.size)).coerceAtMost(target.lastIndex)].id
                            button.nextFocusUpId = nearest(visible[(index - 1).coerceAtLeast(0)])
                            button.nextFocusDownId = nearest(visible[(index + 1).coerceAtMost(visible.lastIndex)])
                        }
                    }
                }
            }

            fun refresh() {
                val current = bridge
                val status = current?.status ?: fallbackReason ?: "Reopen video to apply"
                val canAdjustAnime4K = !nativeFallback && current != null &&
                    (current.attached || status == "Preparing") &&
                    !status.startsWith("FORMAT_UNSUPPORTED") && status != "HDR bypass" && status != "GLES3 unavailable"
                render(choice(), status, true, canAdjustAnime4K)
            }
            fun preset(button: MaterialButton, text: String, action: () -> Unit) {
                button.id = View.generateViewId()
                button.text = text
                button.setOnClickListener { action(); refresh() }
            }
            methodButtons.forEach { (method, button) -> preset(button, method.label) { benchmarkVariant = null; select(choice().copy(method = method, variant = method.defaultVariant)) } }
            Anime4KMode.entries.zip(modes).forEach { (mode, button) -> preset(button, mode.label) { select(choice().copy(mode = mode)) } }
            Anime4KQuality.entries.zip(quality.buttons).forEach { (q, button) -> preset(button, q.label) { select(choice().copy(quality = q)) } }
            preset(benchmarkButtons[0], "Original") { benchmarkVariant = UpscalingVariant.ORIGINAL; select(choice()) }
            preset(benchmarkButtons[1], "Optimized") { benchmarkVariant = choice().method.benchmarkVariant(true); select(choice()) }
            preset(automaticButtons[0], "Basic Benchmark") {
                val current = bridge
                if (current?.benchmarkRunning == true) current.cancelBenchmark("user cancelled")
                else if (current?.startBenchmark(false) == true) dialog?.dismiss()
                else Toast.makeText(act, "Benchmark needs seekable SDR video with at least 25 seconds", Toast.LENGTH_LONG).show()
            }
            preset(automaticButtons[1], "Optimized Benchmark") {
                if (bridge?.startBenchmark(true) == true) dialog?.dismiss()
                else Toast.makeText(act, "Benchmark needs seekable SDR video with at least 25 seconds", Toast.LENGTH_LONG).show()
            }
            preset(qsnButton, "QuickSRNet Benchmark") {
                if (bridge?.startQuickSrNetBenchmark() == true) dialog?.dismiss()
                else Toast.makeText(act, "Benchmark needs seekable SDR video with at least 25 seconds", Toast.LENGTH_LONG).show()
            }
            preset(captureButtons[0], "Capture PNG") {
                if (bridge?.requestCapture(false) == true) dialog?.dismiss()
                else Toast.makeText(act, "Frame capture unavailable", Toast.LENGTH_SHORT).show()
            }
            preset(captureButtons[1], "Repeat PTS") {
                if (bridge?.requestCapture(true) == true) dialog?.dismiss()
                else Toast.makeText(act, "Capture a frame first", Toast.LENGTH_SHORT).show()
            }

            // Always use the entire player viewport, never the height of the currently open
            // popup. A measurement of the largest possible contents decides the arrangement.
            fun expandedHeight(widthSpec: Int): Int = Anime4KMode.entries.maxOf { mode ->
                render(UpscalingChoice(UpscalingMethod.ANIME4K, mode, Anime4KQuality.BALANCED), "Active", false)
                body.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                body.measuredHeight
            }
            fun buttonsFit() = allButtons.filter { it.visibility == View.VISIBLE && (it.parent as? View)?.visibility == View.VISIBLE }.all { button ->
                val text = button.transformationMethod?.getTransformation(button.text, button) ?: button.text
                android.text.Layout.getDesiredWidth(text, button.paint) <=
                    button.measuredWidth - button.compoundPaddingLeft - button.compoundPaddingRight
            }
            fun fitMargins(excess: Int) {
                val visible = rows.filter { it.visibility == View.VISIBLE }
                val minimum = (4 * act.resources.displayMetrics.density + .5f).toInt()
                fun capacity(value: Int) = (value - minimum).coerceAtLeast(0)
                var room = visible.sumOf { rowParams.getValue(it).let { p -> capacity(p.topMargin) + capacity(p.bottomMargin) } }
                var cut = excess.coerceIn(0, room)
                fun shrink(value: Int): Int {
                    val space = capacity(value)
                    val n = if (room == 0) 0 else (cut.toLong() * space / room).toInt()
                    cut -= n
                    room -= space
                    return value - n
                }
                visible.forEach { row ->
                    row.layoutParams = LinearLayout.LayoutParams(rowParams.getValue(row)).apply {
                        topMargin = shrink(topMargin)
                        bottomMargin = shrink(bottomMargin)
                    }
                }
            }
            var lastGeometry: Triple<Int, Int, Float>? = null
            var compact = false
            var standardHeight = 0
            var expanded = 0
            var lastLayoutLog: String? = null
            val originalParams = body.layoutParams
            refresh()
            val scroll = object : ScrollView(act) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val width = View.MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
                    val visible = android.graphics.Rect().also { root.getWindowVisibleDisplayFrame(it) }.height()
                    val host = root.height.takeIf { it > 0 } ?: act.window.decorView.height
                    val decor = dialog?.window?.decorView
                    val budget = minOf(host, visible.takeIf { it > 0 } ?: host) -
                        (decor?.paddingTop ?: 0) - (decor?.paddingBottom ?: 0) - paddingTop - paddingBottom
                    val geometry = Triple(width, budget, act.resources.configuration.fontScale)
                    if (width > 0 && budget > 0 && View.MeasureSpec.getMode(widthMeasureSpec) != View.MeasureSpec.UNSPECIFIED &&
                        geometry != lastGeometry) {
                        lastGeometry = geometry
                        val focused = body.findFocus() as? MaterialButton
                        val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
                        arrange(false)
                        standardHeight = expandedHeight(widthSpec)
                        compact = false
                        expanded = standardHeight
                        if (standardHeight > budget) {
                            arrange(true)
                            val reduced = expandedHeight(widthSpec)
                            if (buttonsFit() && reduced < standardHeight) {
                                compact = true
                                if (reduced > budget) {
                                    fitMargins(reduced - budget)
                                    expanded = expandedHeight(widthSpec)
                                } else expanded = reduced
                            } else {
                                arrange(false)
                            }
                        }
                        refresh()
                        if (focused != null && focused.visibility == View.VISIBLE) post {
                            if (focused.isShown && isShown) focused.requestFocus()
                        }
                    }
                    // Measure only after the arrangement and actual visible sections are set.
                    // WRAP_CONTENT is preserved even when all Anime4K controls are hidden.
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    val detail = "rows=" + methodRows.filter { it.childCount > 0 }.map { it.childCount } +
                        " modeRows=" + modeRows.filter { it.childCount > 0 }.map { it.childCount } +
                        " available=$width x $budget standardHeight=$standardHeight expandedHeight=$expanded compact=$compact" +
                        " contentHeight=${body.measuredHeight} viewportHeight=${measuredHeight - paddingTop - paddingBottom}"
                    if (lastLayoutLog != detail) {
                        lastLayoutLog = detail
                        Log.i("ElevateUpscaling", "DIALOG_LAYOUT $detail")
                    }
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(originalParams as LinearLayout.LayoutParams).apply { height = -2 }
                isFillViewport = false
                isVerticalScrollBarEnabled = false
                addView(body, FrameLayout.LayoutParams(-1, -2))
            }
            val popup = AlertDialog.Builder(act, R.style.AlertDialogCustom).setView(scroll).create()
            dialog = popup
            dialogRefresh = ::refresh
            popup.setOnDismissListener { dialogRefresh = null; dialog = null; act.hideSystemUI() }
            popup.show()
            // AlertController installs custom views with MATCH_PARENT height; use natural content height.
            scroll.layoutParams = scroll.layoutParams.apply { height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT }
            popup.window?.let { window ->
                val params = window.attributes
                if (params.height != android.view.ViewGroup.LayoutParams.WRAP_CONTENT) {
                    params.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    window.attributes = params
                }
            }
            Log.i("ElevateUpscaling", "DIALOG_SHOWN method=${choice().method}")
            methodButtons[choice().method]?.requestFocus()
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
