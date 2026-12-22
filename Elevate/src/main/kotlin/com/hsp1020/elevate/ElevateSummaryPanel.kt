package com.hsp1020.elevate

import android.graphics.Color
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive

/** Content for the existing player overlay. It does not own a window or player state. */
internal class ElevateSummaryPanel(
    private val fragment: GeneratorPlayer,
    private val vm: PlayerGeneratorViewModel,
    private val presentation: (LoadResponse) -> ElevateMetadataSwap.PlayerPresentation?,
    private val previousEpisodes: () -> List<ResultEpisode>,
    private val isOpen: () -> Boolean,
    standaloneHeader: Boolean,
    syncButtonStyle: MaterialButton?,
    close: () -> Unit
) {
    private val ctx = fragment.requireContext()
    private val tv = isLayout(TV or EMULATOR)
    private fun dp(value: Int) = elevateDp(value, ctx.resources.displayMetrics.density)
    private val initialMessage = "Choose a range to summarize. Full may contain spoilers."
    private val result = TextView(ctx).apply {
        text = initialMessage
        setTextColor(Color.WHITE)
        textSize = 13f
        setPadding(dp(14), dp(8), dp(14), dp(8))
        applyElevateNativeFont()
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val scroll = ScrollView(ctx).apply {
        isFocusable = tv
        isFillViewport = true
        addView(result, FrameLayout.LayoutParams(-1, -2))
    }
    private fun back(close: () -> Unit) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        contentDescription = "Back from AI Summary"
        if (tv) {
            isFocusable = true
            foreground = AppCompatResources.getDrawable(ctx, R.drawable.outline_drawable_forced)
        }
        addView(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_baseline_arrow_back_ios_24)
            setColorFilter(Color.WHITE)
        }, LinearLayout.LayoutParams(dp(14), dp(14)))
        addView(TextView(ctx).apply {
            text = "AI Summary"
            setTextColor(Color.WHITE)
            textSize = 13f
            applyElevateNativeFont(bold = true)
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) })
        setOnClickListener { close() }
    }
    // Copy the actual native sync action style. A theme wrapper alone can still
    // resolve MaterialButton's default accent tint instead of BlackButton.
    private val actionStyle = syncButtonStyle ?: LayoutInflater.from(ctx)
        .inflate(R.layout.subtitle_offset, null, false)
        .findViewById<MaterialButton>(R.id.reset_btt).apply {
            // The standalone overlay needs only the style sample, not the inflated layout.
            (parent as? ViewGroup)?.removeView(this)
        }

    private fun action(range: SummaryRange) = MaterialButton(actionStyle.context).apply {
        backgroundTintList = actionStyle.backgroundTintList
        rippleColor = actionStyle.rippleColor
        strokeColor = actionStyle.strokeColor
        strokeWidth = actionStyle.strokeWidth
        shapeAppearanceModel = actionStyle.shapeAppearanceModel
        setTextColor(actionStyle.textColors)
        typeface = actionStyle.typeface
        letterSpacing = actionStyle.letterSpacing
        textScaleX = actionStyle.textScaleX
        stateListAnimator = null
        foreground = actionStyle.foreground?.constantState
            ?.newDrawable(resources, context.theme)?.mutate()
        tag = actionStyle.tag
        text = range.label
        if (range == SummaryRange.FULL) contentDescription = "Full, may contain spoilers"
        setTextSize(13f)
        isAllCaps = false
        isSingleLine = true
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        insetTop = 0
        insetBottom = 0
        setPadding(dp(4), 0, dp(4), 0)
        includeFontPadding = false
        if (tv) isFocusable = true
        setOnClickListener { submit(range) }
    }
    private val previous = action(SummaryRange.PREVIOUS)
    private val first = action(SummaryRange.LAST_30S)
    private fun row(vararg buttons: MaterialButton) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        buttons.forEach {
            addView(it, LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                setMargins(dp(4), dp(2), dp(4), dp(2))
            })
        }
    }
    val view = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        if (standaloneHeader) addView(back(close),
            LinearLayout.LayoutParams(-1, dp(ELEVATE_PLAYER_HEADER_DP)))
        addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        addView(previous, LinearLayout.LayoutParams(-1, dp(40)).apply {
            setMargins(dp(4), dp(2), dp(4), dp(2))
        })
        addView(row(first, action(SummaryRange.LAST_2M),
            action(SummaryRange.LAST_5M)), LinearLayout.LayoutParams(-1, -2))
        addView(row(action(SummaryRange.LAST_10M), action(SummaryRange.SO_FAR),
            action(SummaryRange.FULL)), LinearLayout.LayoutParams(-1, -2))
    }
    private data class Playback(val instance: Int, val meta: Any?, val link: Any?,
        val player: Any?, val mediaItem: Any?)
    private fun playback(): Playback {
        val player = fragment.playerView?.player
        return Playback(vm.state.instance, vm.state.generatorState?.meta,
            ElevateHostAccess.currentLink(fragment), player, player?.currentMediaItem)
    }
    private var openedFor: Playback? = null
    private var fullConfirmationFor: Playback? = null
    private var task: Job? = null

    private fun show(text: String) {
        result.text = text
        scroll.scrollTo(0, 0)
    }

    fun opened() {
        cancel()
        openedFor = playback()
        updateActions()
        show(initialMessage)
        if (tv) first.requestFocus()
    }

    private fun updateActions() {
        val state = vm.state.generatorState
        val offline = state?.meta as? ExtractorUri
        val type = state?.response?.type ?: offline?.tvType
        val series = type?.isMovieType() != true &&
            (state?.meta is ResultEpisode || fragment.isThereEpisodes() || (offline?.episode ?: 0) > 0)
        previous.visibility = if (series) View.VISIBLE else View.GONE
    }

    fun checkPlayback() {
        val snapshot = openedFor ?: return
        if (!isOpen()) {
            cancel()
        } else if (snapshot != playback()) {
            invalidatePlayback()
        }
    }

    fun invalidatePlayback() {
        cancel()
        show(initialMessage)
        if (isOpen()) {
            openedFor = playback()
            updateActions()
        }
    }

    fun cancel() {
        task?.cancel()
        task = null
        openedFor = null
        fullConfirmationFor = null
    }

    private fun submit(range: SummaryRange) {
        if (!isOpen() || !ElevateFeaturePrefs.enabled(ctx, ElevateFeature.AI_SUMMARY)) return
        val snapshot = playback()
        // First Full press only displays an inline warning. Bind confirmation
        // to this playback so a different episode/source cannot inherit it.
        if (range == SummaryRange.FULL && fullConfirmationFor != snapshot) {
            cancel()
            openedFor = snapshot
            fullConfirmationFor = snapshot
            show("Contains spoilers. Press Full again to continue.")
            return
        }
        fullConfirmationFor = null
        val position = fragment.player.getPosition() ?: if (range == SummaryRange.PREVIOUS ||
            range == SummaryRange.FULL) 0L else {
            show("Playback position is unavailable.")
            return
        }
        task?.cancel()
        openedFor = snapshot
        show(if (range == SummaryRange.FULL) "Summarizing full story (spoilers)…" else "Summarizing…")
        task = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val output = try {
                ElevateSummary.request(fragment, vm, presentation,
                    if (range == SummaryRange.PREVIOUS) previousEpisodes() else emptyList(), range, position)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Avoid logging model input/output or credential-bearing transport errors.
                android.util.Log.w("ElevateSummary", "Summary failed: ${failure.javaClass.simpleName}")
                "Could not generate a summary."
            }
            if (isActive && isOpen() && openedFor == snapshot && snapshot == playback() &&
                ElevateFeaturePrefs.enabled(ctx, ElevateFeature.AI_SUMMARY)) show(output)
        }
    }
}
