package com.hsp1020.elevate

import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.SpannedString
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.CharacterStyle
import android.text.style.ParagraphStyle
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Display-only actor translations using the existing Plot Translation engine and cache. */
internal object ElevateActorTextTranslation {
    private var translator: ElevatePlotTranslation? = null
    private val panels = linkedSetOf<Panel>()

    fun use(value: ElevatePlotTranslation) {
        if (translator === value) return
        panels.toList().forEach { it.disable() }
        translator = value
        panels.toList().forEach { it.enable() }
    }

    fun release(value: ElevatePlotTranslation) {
        if (translator !== value) return
        translator = null
        panels.toList().forEach { it.disable() }
    }

    private fun snapshot(text: CharSequence): CharSequence =
        if (text is Spanned) SpannedString(text) else text.toString()

    // Translate text segments rather than flattening AniList links and spoiler spans.
    private class Parts(val original: CharSequence) {
        private val styled = original as? Spanned
        private val spans: List<Any> = if (styled == null) emptyList() else
            styled.getSpans(0, original.length, CharacterStyle::class.java).toList() +
                styled.getSpans(0, original.length, ParagraphStyle::class.java).toList()
        private val bounds = (listOf(0, original.length) + spans.flatMap {
            listOf(styled!!.getSpanStart(it), styled.getSpanEnd(it))
        }).filter { it in 0..original.length }.distinct().sorted()
        private val pieces = bounds.zipWithNext().map { (start, end) ->
            val raw = original.subSequence(start, end).toString()
            val trimmed = raw.trim()
            val key = trimmed.takeIf { it.any(Char::isLetter) }?.let(TextUtils::htmlEncode)
            raw to key
        }
        val keys = pieces.mapNotNull { it.second }

        fun render(results: Map<String, String?>): CharSequence? {
            val builder = SpannableStringBuilder()
            val offsets = mutableMapOf(0 to 0)
            var changed = false
            for ((index, piece) in pieces.withIndex()) {
                val (raw, key) = piece
                val translated = key?.let { results[it] }?.takeIf { it.isNotBlank() }
                val trimmed = raw.trim()
                if (translated != null && translated != trimmed) {
                    val start = raw.indexOf(trimmed)
                    builder.append(raw.substring(0, start))
                    builder.append(translated)
                    builder.append(raw.substring(start + trimmed.length))
                    changed = true
                } else builder.append(raw)
                offsets[bounds[index + 1]] = builder.length
            }
            if (!changed) return null
            if (styled != null) {
                for (span in spans) {
                    val start = offsets[styled.getSpanStart(span)] ?: continue
                    val end = offsets[styled.getSpanEnd(span)] ?: continue
                    // Retain original click handlers, URLs, formatting and spoiler IDs.
                    builder.setSpan(span, start, end, styled.getSpanFlags(span))
                }
            }
            return builder
        }
    }

    internal class Panel(private val root: View, private val castOnly: Boolean = false) :
        View.OnAttachStateChangeListener {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val bindings = linkedMapOf<TextView, Binding>()
        private val results = linkedMapOf<String, String?>()
        private var tree: ViewTreeObserver? = null
        private var target: String? = null
        private var job: Job? = null
        private var generation = 0L
        private var closed = false
        private var scheduled = false
        private val layout = ViewTreeObserver.OnGlobalLayoutListener { scan() }
        private val flush = Runnable { scheduled = false; translate() }

        private inner class Binding(val view: TextView) : TextWatcher {
            var original = snapshot(view.text)
            var version = 0L
            var done = false
            var translated = false
            private var writing = false

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun afterTextChanged(s: Editable?) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (writing) return
                original = snapshot(s.orEmpty())
                version++
                done = false
                translated = false
                schedule()
            }

            fun apply(value: CharSequence) {
                writing = true
                try {
                    view.text = value
                    translated = true
                } finally { writing = false }
            }

            fun close() {
                view.removeTextChangedListener(this)
                if (translated) view.text = original
            }
        }

        init {
            panels.add(this)
            root.addOnAttachStateChangeListener(this)
            enable()
        }

        fun enable() {
            if (closed || tree != null || !root.isAttachedToWindow) return
            target = translator?.targetLanguage() ?: return
            val observer = root.viewTreeObserver
            if (!observer.isAlive) return
            tree = observer
            observer.addOnGlobalLayoutListener(layout)
            scan()
        }

        fun disable() {
            generation++
            root.removeCallbacks(flush)
            scheduled = false
            job?.cancel()
            job = null
            tree?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layout)
            tree = null
            target = null
            bindings.values.toList().forEach { it.close() }
            bindings.clear()
            results.clear()
        }

        fun close() {
            if (closed) return
            closed = true
            panels.remove(this)
            root.removeOnAttachStateChangeListener(this)
            disable()
            scope.cancel()
        }

        override fun onViewAttachedToWindow(v: View) = enable()
        override fun onViewDetachedFromWindow(v: View) = disable()

        private fun scan() {
            if (target == null || closed) return
            val visible = linkedSetOf<TextView>()
            fun visit(view: View) {
                if (!view.isShown) return
                if (view is TextView) {
                    if (!castOnly || view.id == R.id.actor_name ||
                        view.id == R.id.voice_actor_name || view.id == R.id.actor_extra)
                        visible.add(view)
                } else if (view is ViewGroup) {
                    for (i in 0 until view.childCount) visit(view.getChildAt(i))
                }
            }
            visit(root)
            val iterator = bindings.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key !in visible) {
                    entry.value.close()
                    iterator.remove()
                }
            }
            for (view in visible) {
                if (view !in bindings) {
                    val binding = Binding(view)
                    bindings[view] = binding
                    view.addTextChangedListener(binding)
                }
            }
            schedule()
        }

        private fun schedule() {
            if (target == null || closed || scheduled || job != null ||
                bindings.values.none { !it.done }) return
            scheduled = true
            root.post(flush)
        }

        private fun translate() {
            val engine = translator ?: return
            val locale = target ?: return
            if (closed || job != null) return
            val pending = bindings.values.filter { !it.done }.map {
                Triple(it, it.version, Parts(it.original))
            }
            if (pending.isEmpty()) return
            val missing = pending.flatMap { it.third.keys }.distinct().filterNot(results::containsKey)
            val ticket = generation
            job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val translated = if (missing.isEmpty()) emptyMap()
                        else engine.translateMany(missing, locale)
                    if (generation != ticket || translator !== engine) return@launch
                    for (key in missing) results[key] = translated[key]?.html()?.toString()?.trim()
                    for ((binding, version, parts) in pending) {
                        if (bindings[binding.view] !== binding || binding.version != version) continue
                        binding.done = true
                        // Invalid span boundaries must not break the native actor UI.
                        val display = runCatching { parts.render(results) }.getOrNull()
                        display?.let { binding.apply(it) }
                    }
                    while (results.size > 512) results.remove(results.keys.first())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (generation == ticket) for ((binding, version, _) in pending) {
                        if (binding.version == version) binding.done = true
                    }
                } finally {
                    if (generation == ticket) {
                        job = null
                        schedule()
                    }
                }
            }
            job?.start()
        }
    }
}
