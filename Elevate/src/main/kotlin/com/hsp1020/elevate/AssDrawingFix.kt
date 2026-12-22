package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.view.View
import android.util.Log
import androidx.annotation.OptIn
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.source.ConcatenatingMediaSource
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import androidx.media3.exoplayer.text.SubtitleDecoderFactory
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.Subtitle
import androidx.media3.extractor.text.SubtitleDecoder
import androidx.media3.extractor.text.SubtitleParser
import com.lagradost.cloudstream3.ui.player.AbstractPlayerFragment
import com.lagradost.cloudstream3.ui.player.CustomSubtitleDecoderFactory
import com.lagradost.cloudstream3.ui.player.CustomDecoder
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment
import com.lagradost.cloudstream3.ui.player.DelegatingSubtitleDecoder
import com.lagradost.cloudstream3.ui.player.UpdatedDefaultExtractorsFactory
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap

/** Install only before native prepare; never replace a player, media source or decoder. */
@OptIn(UnstableApi::class)
internal class AssDrawingFix(private val application: Application) : Application.ActivityLifecycleCallbacks {
    companion object {
        @Volatile var enabled = false
            private set

        private fun field(type: Class<*>, name: String): Field? =
            runCatching { type.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()

        private fun read(target: Any, name: String): Any? {
            var type: Class<*>? = target.javaClass
            while (type != null) {
                val member = field(type, name)
                if (member != null) return member.get(target)
                type = type.superclass
            }
            return null
        }

        private val rendererFactory by lazy { field(TextRenderer::class.java, "subtitleDecoderFactory") }
        private val rendererOutput by lazy { field(TextRenderer::class.java, "output") }
        private val rendererFormat by lazy { field(TextRenderer::class.java, "streamFormat") }
        private val parserField by lazy { field(DelegatingSubtitleDecoder::class.java, "parser") }
        private val extractorParserField by lazy {
            field(UpdatedDefaultExtractorsFactory::class.java, "subtitleParserFactory")
        }

        // Subtitle Sync List Recovery must see the actual native factory.
        fun nativeDecoderFactory(value: Any?): CustomSubtitleDecoderFactory? =
            (if (value is DecoderFactory) value.original else value) as? CustomSubtitleDecoderFactory

        private fun columns(format: Format): Int =
            format.initializationData.firstOrNull()?.let {
                AssDrawingFilter.columns(it.toString(Charsets.UTF_8))
            } ?: 0

        private fun warn(path: String, failure: Throwable? = null) {
            Log.w("ElevateAssDrawing", "Native subtitle filter unavailable: " + path, failure)
        }
    }

    private class Gate {
        @Volatile var active = true
        fun allows() = active && enabled
    }

    private class Parser(
        private val original: SubtitleParser, private val gate: Gate, private val sampleColumns: Int,
        private val filterDrawing: Boolean = true
    ) : SubtitleParser {
        // Media3 is compile-only: host D8 may expose Java default methods as
        // abstract interface methods. Emit every method on this plugin class.
        override fun reset() = original.reset()

        override fun getCueReplacementBehavior(): Int = original.getCueReplacementBehavior()

        private fun filtered(data: ByteArray, offset: Int, length: Int): ByteArray? =
            if (!gate.active) null else try {
                (if (original is CustomDecoder) ElevateSami.convert(data, offset, length) else null)
                    ?: if (enabled && filterDrawing) AssDrawingFilter.filter(data, offset, length, sampleColumns) else null
            } catch (_: Exception) { null }

        override fun parse(data: ByteArray, outputOptions: SubtitleParser.OutputOptions,
                           output: Consumer<CuesWithTiming>) =
            parse(data, 0, data.size, outputOptions, output)

        override fun parse(data: ByteArray, offset: Int, length: Int,
                           outputOptions: SubtitleParser.OutputOptions, output: Consumer<CuesWithTiming>) {
            val bytes = filtered(data, offset, length)
            if (bytes == null) original.parse(data, offset, length, outputOptions, output)
            else original.parse(bytes, 0, bytes.size, outputOptions, output)
        }

        override fun parseToLegacySubtitle(data: ByteArray, offset: Int, length: Int): Subtitle {
            val bytes = filtered(data, offset, length)
            return if (bytes == null) original.parseToLegacySubtitle(data, offset, length)
            else original.parseToLegacySubtitle(bytes, 0, bytes.size)
        }
    }

    private class ParserFactory(private val original: SubtitleParser.Factory, private val gate: Gate) :
        SubtitleParser.Factory {
        override fun supportsFormat(format: Format): Boolean = original.supportsFormat(format)

        override fun getCueReplacementBehavior(format: Format): Int =
            original.getCueReplacementBehavior(format)

        override fun create(format: Format): SubtitleParser {
            val parser = original.create(format)
            // MKV libass receives the raw samples from the extractor, not this no-op parser.
            // Keep the drawing fix for other formats and ordinary fallback parsers.
            return if (gate.allows() && format.sampleMimeType == MimeTypes.TEXT_SSA &&
                parser.javaClass.name != "com.lagradost.cloudstream3.ui.player.LibassSubtitleSupport\$NoOpSubtitleParser")
                Parser(parser, gate, columns(format)) else parser
        }
    }

    private class DecoderFactory(val original: SubtitleDecoderFactory, private val gate: Gate) :
        SubtitleDecoderFactory {
        override fun supportsFormat(format: Format): Boolean = original.supportsFormat(format)

        override fun createDecoder(format: Format): SubtitleDecoder {
            val decoder = original.createDecoder(format)
            if (gate.active && (enabled || ElevateSami.enabled) && decoder is DelegatingSubtitleDecoder) {
                try {
                    val member = parserField
                    val parser = member?.get(decoder)
                    // The native factory still owns latestDecoder and its sync cue list.
                    // CloudStream also detects SSA by content when the supplied MIME is wrong.
                    if (member != null && parser is CustomDecoder) {
                        // Only skip drawing removal when this decoder really has native libass;
                        // an enabled preference alone does not guarantee native initialization.
                        val nativeAss = read(parser, "assSupport") != null
                        member.set(decoder, Parser(parser, gate, columns(format), !nativeAss))
                    }
                } catch (failure: Exception) { warn("external parser", failure) }
                catch (failure: LinkageError) { warn("external parser", failure) }
            }
            return decoder
        }
    }

    /** Reuse the native renderer's existing callback and SubtitleView; no extra output layer. */
    private class LayoutOutput(
        private val original: TextOutput, private val renderer: TextRenderer,
        private val target: AbstractPlayerFragment<*>, private val player: ExoPlayer,
        private val gate: Gate
    ) : TextOutput {
        private var logged = false

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCues(cues: List<Cue>) = original.onCues(cues)

        override fun onCues(cueGroup: CueGroup) {
            if (gate.active && SrtLayoutFix.enabled &&
                target.playerView?.player === player &&
                cueGroup.cues.any { SrtLayoutFix.hasPadding(it.text) }) {
                try {
                    val mime = (rendererFormat?.get(renderer) as? Format)?.sampleMimeType
                    val selected = target.player.getCurrentPreferredSubtitle()?.mimeType
                    val isSrt = mime == MimeTypes.APPLICATION_SUBRIP ||
                        (mime == MimeTypes.APPLICATION_MEDIA3_CUES && selected == MimeTypes.APPLICATION_SUBRIP)
                    val view = target.subView
                    if (isSrt && view != null) {
                        val cues = SrtLayoutFix.nativeCues(cueGroup.cues,
                            SubtitlesFragment.getCurrentSavedStyle())
                        if (cues != null) {
                            view.setCues(cues)
                            if (!logged) {
                                logged = true
                                SubtitleDiagnostics.log("NATIVE_SRT_LAYOUT", "preserved=true cues=${cues.size}")
                            }
                            return
                        }
                    }
                } catch (failure: Exception) { warn("SRT layout", failure) }
                catch (failure: LinkageError) { warn("SRT layout", failure) }
            }
            original.onCues(cueGroup)
        }
    }

    private class Session {
        val callbacks = ElevatePlayerCallbacks()
        private var player: ExoPlayer? = null
        private var gate: Gate? = null
        private val restore = ArrayList<() -> Unit>()

        fun install(next: ExoPlayer?, target: AbstractPlayerFragment<*>) {
            if (player === next) return
            release()
            player = next ?: return
            val active = Gate().also { gate = it }
            // The callback runs on the application's main thread before prepare().
            try {
                val member = rendererFactory
                var installed = false
                var layoutInstalled = false
                var textRendererPresent = false
                for (i in 0 until next.rendererCount) {
                    val renderer = next.getRenderer(i) as? TextRenderer ?: continue
                    textRendererPresent = true
                    // Install in the same pre-prepare session as the existing parser fixes.
                    // A disabled layout fix is a pass-through, including after toggling it off.
                    val outputMember = if (SrtLayoutFix.enabled) rendererOutput else null
                    if (outputMember != null && rendererFormat != null) {
                        try {
                            val output = outputMember.get(renderer) as? TextOutput
                            if (output != null) {
                                val layout = LayoutOutput(output, renderer, target, next, active)
                                outputMember.set(renderer, layout)
                                restore.add {
                                    if (outputMember.get(renderer) === layout) outputMember.set(renderer, output)
                                }
                                layoutInstalled = true
                            }
                        } catch (failure: Exception) { warn("SRT layout output", failure) }
                        catch (failure: LinkageError) { warn("SRT layout output", failure) }
                    }
                    val original = member?.get(renderer) as? CustomSubtitleDecoderFactory ?: continue
                    val wrapper = DecoderFactory(original, active)
                    member.set(renderer, wrapper)
                    restore.add { if (member.get(renderer) === wrapper) member.set(renderer, original) }
                    installed = true
                }
                if (textRendererPresent && !installed && (enabled || ElevateSami.enabled)) warn("external factory")
                if (textRendererPresent && SrtLayoutFix.enabled) {
                    SubtitleDiagnostics.log("NATIVE_SRT_LAYOUT_HOOK", "installed=$layoutInstalled")
                    if (!layoutInstalled) warn("SRT layout output")
                }
            } catch (failure: Exception) { warn("external factory", failure) }
            catch (failure: LinkageError) { warn("external factory", failure) }
            if (!enabled) return
            try {
                val seen = Collections.newSetFromMap(IdentityHashMap<MediaSource, Boolean>())
                val factories = Collections.newSetFromMap(IdentityHashMap<UpdatedDefaultExtractorsFactory, Boolean>())
                var installed = false
                fun visit(source: MediaSource) {
                    if (!seen.add(source)) return
                    when (source) {
                        is ProgressiveMediaSource -> {
                            val creator = read(source, "progressiveMediaExtractorFactory") ?: return
                            // Media3's bundled extractor lambda captures the actual host factory.
                            val factory = creator.javaClass.declaredFields.asSequence()
                                .filter { !Modifier.isStatic(it.modifiers) &&
                                    ExtractorsFactory::class.java.isAssignableFrom(it.type) }
                                .mapNotNull { it.isAccessible = true; it.get(creator) as? UpdatedDefaultExtractorsFactory }
                                .firstOrNull() ?: return
                            if (!factories.add(factory)) return
                            val original = extractorParserField?.get(factory) as? SubtitleParser.Factory ?: return
                            val wrapper = ParserFactory(original, active)
                            factory.setSubtitleParserFactory(wrapper)
                            installed = true
                            restore.add {
                                if (extractorParserField?.get(factory) === wrapper)
                                    factory.setSubtitleParserFactory(original)
                            }
                        }
                        is MergingMediaSource -> (read(source, "mediaSources") as? Array<*>)
                            ?.filterIsInstance<MediaSource>()?.forEach(::visit)
                        is ConcatenatingMediaSource2 -> (read(source, "mediaSourceHolders") as? Iterable<*>)
                            ?.forEach { holder -> (holder?.let { read(it, "mediaSource") } as? MediaSource)?.let(::visit) }
                        is ConcatenatingMediaSource -> {
                            for (i in 0 until source.size) visit(source.getMediaSource(i))
                        }
                        is WrappingMediaSource -> (read(source, "mediaSource") as? MediaSource)?.let(::visit)
                    }
                }
                val snapshots = read(next, "mediaSourceHolderSnapshots") as? Iterable<*>
                snapshots?.forEach { holder ->
                    (holder?.let { read(it, "mediaSource") } as? MediaSource)?.let(::visit)
                }
                if (snapshots == null || (seen.any { it is ProgressiveMediaSource } && !installed))
                    warn("extractor factory")
            } catch (failure: Exception) { warn("extractor factory", failure) }
            catch (failure: LinkageError) { warn("extractor factory", failure) }
        }

        private fun release() {
            gate?.active = false
            gate = null
            // Existing parsers become pass-through even if a runtime field cannot be restored.
            restore.asReversed().forEach { runCatching(it) }
            restore.clear()
            player = null
        }

        fun detach() {
            callbacks.detach()
            release()
        }
    }

    private val fontFallback = LibassFontFallback(application)
    private val owners = LinkedHashSet<FragmentActivity>()
    private val sessions = LinkedHashMap<AbstractPlayerFragment<*>, Session>()
    private val lifecycle = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentPreAttached(fm: FragmentManager, f: Fragment, context: Context) {
            if (enabled && f is AbstractPlayerFragment<*>) fontFallback.refresh()
        }
        override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, state: Bundle?) = bind(f)
        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) = bind(f)
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            sessions.remove(f)?.detach()
        }
    }

    private fun bind(f: Fragment) {
        if ((!enabled && !ElevateSami.enabled && !SrtLayoutFix.enabled) || f !is AbstractPlayerFragment<*>) return
        val host = ElevatePlayerCallbacks.hostOf(f) ?: return
        if (host.callbacks == null) return
        val session = sessions.getOrPut(f) { Session() }
        session.callbacks.bind(host) { delegate, method, args ->
            if (method.name == "playerUpdated") {
                try { session.install(args?.getOrNull(0) as? ExoPlayer, f) }
                catch (failure: Exception) { warn("player attachment", failure) }
                catch (failure: LinkageError) { warn("player attachment", failure) }
            }
            ElevatePlayerCallbacks.forward(delegate, method, args)
        }
    }

    private fun use(activity: FragmentActivity) {
        if (!owners.add(activity)) return
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(lifecycle, true)
        activity.supportFragmentManager.visitElevateViews { _, f, _ -> bind(f) }
    }

    fun configure(drawing: Boolean, sami: Boolean, layout: Boolean) {
        val running = enabled || ElevateSami.enabled || SrtLayoutFix.enabled
        enabled = drawing
        ElevateSami.enabled = sami
        SrtLayoutFix.enabled = layout
        fontFallback.configure(drawing)
        if (running) return
        application.registerActivityLifecycleCallbacks(this)
        PipLibraryNavigation.currentPlayerHost()?.let(::use)
    }

    fun stop() {
        enabled = false
        ElevateSami.enabled = false
        SrtLayoutFix.enabled = false
        fontFallback.configure(false)
        application.unregisterActivityLifecycleCallbacks(this)
        owners.forEach { it.supportFragmentManager.unregisterFragmentLifecycleCallbacks(lifecycle) }
        owners.clear()
        sessions.values.forEach { it.detach() }
        sessions.clear()
    }

    override fun onActivityStarted(activity: Activity) { PipLibraryNavigation.playerHost(activity)?.let(::use) }
    override fun onActivityResumed(activity: Activity) { PipLibraryNavigation.playerHost(activity)?.let(::use) }
    override fun onActivityDestroyed(activity: Activity) {
        if (activity is FragmentActivity && owners.remove(activity)) {
            activity.supportFragmentManager.unregisterFragmentLifecycleCallbacks(lifecycle)
            sessions.keys.filter { it.activity === activity }.forEach { sessions.remove(it)?.detach() }
        }
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
