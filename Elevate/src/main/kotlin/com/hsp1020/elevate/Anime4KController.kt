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

internal const val ELEVATE_ANIME4K_BUTTON_TAG = "elevate_anime4k_button"

/** Independent opt-in; use the same fragment and pre-prepare callback lifecycle
 * as native subtitle fixes. No player instance, overlay or polling loop. */
@OptIn(UnstableApi::class)
internal class Anime4KController(private val application: Application, private val resources: Resources) :
    Application.ActivityLifecycleCallbacks {
    private val prefs = application.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
    private val assets = Anime4KAssets(resources)
    private val nativePrefs = PreferenceManager.getDefaultSharedPreferences(application)
    private val hideNames = application.getString(R.string.hide_player_control_names_key)
    private val owners = linkedSetOf<FragmentActivity>()
    private val sessions = linkedMapOf<GeneratorPlayer, Session>()
    private var running = false

    private fun choice(): Anime4KChoice {
        val mode = runCatching { Anime4KMode.valueOf(prefs.getString("ANIME4K_MODE", "A") ?: "A") }.getOrDefault(Anime4KMode.A).takeUnless { it == Anime4KMode.NONE } ?: Anime4KMode.A
        val quality = runCatching { Anime4KQuality.valueOf(prefs.getString("ANIME4K_QUALITY", "FAST") ?: "FAST") }.getOrDefault(Anime4KQuality.FAST)
        return Anime4KChoice(mode, quality)
    }
    private fun select(choice: Anime4KChoice) {
        Log.i("ElevateAnime4K", "PRESET_SELECTED mode=${choice.mode} quality=${choice.quality}")
        prefs.edit().putString("ANIME4K_MODE", choice.mode.name).putString("ANIME4K_QUALITY", choice.quality.name).apply()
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
        Log.i("ElevateAnime4K", "FEATURE_START mode=${choice().mode} quality=${choice().quality}")
        running = true
        nativePrefs.registerOnSharedPreferenceChangeListener(nativeSettings)
        application.registerActivityLifecycleCallbacks(this)
        PipLibraryNavigation.currentPlayerHost()?.let(::use)
    }
    fun stop() {
        if (!running) return
        Log.i("ElevateAnime4K", "FEATURE_STOP reopen video to apply")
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
        var bridge: Anime4KBridge? = null
        private var currentPlayer: ExoPlayer? = null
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

        fun effectiveChoice(): Anime4KChoice = choice().let { if (disabledForVideo) it.copy(mode = Anime4KMode.NONE) else it }
        private fun selectMode(mode: Anime4KMode) {
            disabledForVideo = mode == Anime4KMode.NONE
            if (disabledForVideo) {
                Log.i("ElevateAnime4K", "VIDEO_PRESET_NONE")
                bridge?.change(effectiveChoice())
            } else select(choice().copy(mode = mode))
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
                            currentPlayer = p
                            if (p != null) {
                                if (hadPlayer) disabledForVideo = false
                                hadPlayer = true
                            }
                            if (p != null && !nativeFallback && running) {
                                try {
                                    Log.i("ElevateAnime4K", "PLAYER_UPDATED fragment=${fragment.javaClass.simpleName}")
                                    val surface = fragment.playerView?.videoSurfaceView
                                    val display = Anime4KSize(surface?.width ?: 0, surface?.height ?: 0)
                                    if (Anime4KBridge.supportedRuntime()) {
                                        bridge = Anime4KBridge(root.context.applicationContext, resources,
                                            assets, p, effectiveChoice(), display, {
                                            if (currentPlayer === p) dialogRefresh?.invoke()
                                        }) { reason ->
                                            if (running && currentPlayer === p && !nativeFallback) fallbackToNative(reason, null)
                                        }.also { Log.i("ElevateAnime4K", "INSTALL_QUEUED result=${it.install()}") }
                                    } else {
                                        fallbackReason = "Unsupported Media3 version"
                                        Log.i("ElevateAnime4K", "Unsupported runtime; native playback")
                                    }
                                } catch (failure: Exception) { Log.w("ElevateAnime4K", "Native playback", failure) }
                                catch (failure: LinkageError) { Log.w("ElevateAnime4K", "Incompatible runtime", failure) }
                            }
                        }
                    }
                    if (method.name == "playerError" && !nativeFallback && bridge?.attached == true) {
                        val error = args?.getOrNull(0) as? Throwable
                        if (error != null && Anime4KBridge.ownFailure(error)) {
                            fallbackToNative(bridge?.status?.takeUnless { it == "Active" } ?: "Native playback fallback", error) {
                                ElevatePlayerCallbacks.forward(delegate, method, args)
                            }
                            return@intercept null
                        }
                    }
                    ElevatePlayerCallbacks.forward(delegate, method, args)
                }
            }
            addButton()
            if (button == null) root.post {
                if (running && fragment.view === root && sessions[fragment] === this) addButton()
            }
        }

        private fun fallbackToNative(reason: String, error: Throwable?, onReloadFailure: () -> Unit = {}) {
            if (nativeFallback) return
            nativeFallback = true
            fallbackReason = "Not applied · Reopen video to retry"
            bridge?.stop()
            bridge = null
            Log.w("ElevateAnime4K", "Returning to native playback once: $reason", error)
            dialogRefresh?.invoke()
            root.post {
                if (fragment.isAdded && fragment.view === root) {
                    try {
                        Log.i("ElevateAnime4K", "NATIVE_RELOAD_START")
                        fragment.player.reloadPlayer(fragment.requireContext())
                        Log.i("ElevateAnime4K", "NATIVE_RELOAD_REQUESTED")
                    } catch (failure: Exception) {
                        Log.e("ElevateAnime4K", "Native reload failed", failure)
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
            val iconId = resources.getIdentifier("ic_elevate_anime4k", "drawable", "com.example")
            val icon = if (iconId != 0) runCatching { resources.getDrawable(iconId, null) }.getOrNull() else null
            if (icon == null) return
            // Append to the same native holder, avoiding the PiP/Recap insertion slots.
            val left = (holder.childCount - 1 downTo 0).map { holder.getChildAt(it) }
                .firstOrNull { it.isFocusable && it.visibility == View.VISIBLE && it.id != View.NO_ID }
                ?: sample
            val index = holder.indexOfChild(left) + 1
            val right = holder.getChildAt(index)?.takeIf { it.isFocusable && it.id != View.NO_ID }
            val control = nativeExtraPlayerButton(root.context, sample, "Anime4K", icon).apply {
                tag = ELEVATE_ANIME4K_BUTTON_TAG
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
            // Inflate the real CloudStream speed layout. Reuse its TextViews,
            // MaterialButtons, layout margins and theme; no custom font, tint,
            // check state, corner radius or window size.
            data class NativeParts(val root: LinearLayout, val label: TextView, val row: LinearLayout,
                                   val buttons: List<MaterialButton>)
            fun nativeParts(count: Int = 3): NativeParts? = runCatching {
                val body = LayoutInflater.from(act).inflate(R.layout.speed_dialog, null, false) as LinearLayout
                val label = body.findViewById<TextView>(R.id.speed_text)
                val row = body.findViewById<MaterialButton>(R.id.speed_25).parent as LinearLayout
                val buttons = (0 until row.childCount).mapNotNull { row.getChildAt(it) as? MaterialButton }
                require(buttons.size >= count)
                buttons.drop(count).forEach(row::removeView)
                body.removeAllViews()
                NativeParts(body, label, row, buttons.take(count))
            }.getOrElse {
                Log.e("ElevateAnime4K", "Native speed layout unavailable", it)
                null
            }
            val first = nativeParts(4) ?: return
            val second = nativeParts() ?: return
            val third = nativeParts() ?: return
            val info = nativeParts()?.label ?: return
            info.setTextSize(TypedValue.COMPLEX_UNIT_PX, first.buttons.first().textSize)
            val body = first.root
            val modeButtons = linkedMapOf<Anime4KMode, MaterialButton>()
            val qualityButtons = linkedMapOf<Anime4KQuality, MaterialButton>()
            fun refresh() {
                val selected = effectiveChoice()
                val status = bridge?.status ?: if (selected.mode == Anime4KMode.NONE) "Disabled for this video" else fallbackReason ?: "Reopen video to apply"
                first.label.text = status
                info.text = "${selected.mode.label}: ${selected.mode.description}"
                second.label.text = "Mode: ${selected.mode.label}"
                third.label.text = "Quality: ${selected.quality.label}"
            }
            // Native presets are momentary buttons, not checkboxes. Show the
            // selected values in native labels instead of inventing a checked tint.
            fun preset(view: MaterialButton, label: String, click: () -> Unit) {
                view.id = View.generateViewId()
                view.text = label
                view.setOnClickListener { click(); refresh() }
            }
            fun addCompactLabel(label: TextView) {
                label.id = View.generateViewId()
                val params = LinearLayout.LayoutParams(label.layoutParams as LinearLayout.LayoutParams)
                // Retain the XML's horizontal margins. Collapse only vertical margins
                // between the additional rows to fit the native dialog on landscape.
                params.topMargin = 0
                params.bottomMargin = 0
                body.addView(label, params)
            }
            body.addView(first.label)
            addCompactLabel(second.label)
            addCompactLabel(info)
            val modesByRow = listOf(Anime4KMode.entries.take(4), Anime4KMode.entries.drop(4))
            listOf(first, second).forEachIndexed { rowIndex, parts ->
                modesByRow[rowIndex].zip(parts.buttons).forEach { (mode, button) ->
                    preset(button, mode.label) { selectMode(mode) }
                    modeButtons[mode] = button
                }
                body.addView(parts.row)
            }
            addCompactLabel(third.label)
            Anime4KQuality.entries.zip(third.buttons).forEach { (quality, button) ->
                preset(button, quality.label) { select(choice().copy(quality = quality)) }
                qualityButtons[quality] = button
            }
            body.addView(third.row)
            val rows = listOf(first.buttons, second.buttons, third.buttons)
            rows.forEachIndexed { rowIndex, row ->
                row.forEachIndexed { column, b ->
                    b.nextFocusLeftId = row[(column - 1).coerceAtLeast(0)].id
                    b.nextFocusRightId = row[(column + 1).coerceAtMost(row.lastIndex)].id
                    fun nearest(target: List<MaterialButton>) = target[((2 * column + 1) * target.size / (2 * row.size)).coerceAtMost(target.lastIndex)].id
                    b.nextFocusUpId = nearest(rows[(rowIndex - 1).coerceAtLeast(0)])
                    b.nextFocusDownId = nearest(rows[(rowIndex + 1).coerceAtMost(rows.lastIndex)])
                }
            }
            refresh()
            val popup = AlertDialog.Builder(act, R.style.AlertDialogCustom).setView(body).create()
            dialog = popup
            dialogRefresh = ::refresh
            popup.setOnDismissListener { dialogRefresh = null; dialog = null; act.hideSystemUI() }
            popup.show()
            modeButtons[effectiveChoice().mode]?.requestFocus()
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
