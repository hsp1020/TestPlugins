package com.hsp1020.elevate

import android.app.Application
import android.util.Log
import android.util.TypedValue
import androidx.core.content.res.FontResourcesParserCompat
import com.lagradost.cloudstream3.ui.player.CustomDecoder
import com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment
import java.io.File
import kotlin.math.abs

/** Keep libass's attached-font matching; replace only its default font path before player creation. */
internal class LibassFontFallback(private val application: Application) {
    private val defaults by lazy {
        try {
            val host = Class.forName(
                "com.lagradost.cloudstream3.ui.player.LibassSubtitleSupport",
                false, CustomDecoder::class.java.classLoader
            )
            // Host uses listOf(three paths), an Arrays.asList-backed fixed-size list.
            // Modify one element, never replace the static final field or native handles.
            @Suppress("UNCHECKED_CAST")
            val paths = host.getDeclaredField("DEFAULT_FONTS").apply { isAccessible = true }
                .get(null) as? MutableList<String>
            paths?.takeIf { it.isNotEmpty() }
        } catch (_: ClassNotFoundException) {
            null // Older CloudStream has no libass.
        } catch (failure: Throwable) {
            Log.w("ElevateAssDrawing", "Native ASS font fallback unavailable", failure)
            null
        }
    }
    private var original: String? = null
    private var installed: String? = null
    private var enabled = false
    private val styleListener: (SaveCaptionStyle) -> Unit = { style -> refresh(style) }

    fun configure(active: Boolean) {
        val next = active && defaults != null
        if (enabled != next) {
            enabled = next
            if (next) SubtitlesFragment.applyStyleEvent += styleListener
            else SubtitlesFragment.applyStyleEvent -= styleListener
        }
        if (next) refresh()
        else restore()
    }

    fun refresh(style: SaveCaptionStyle = SubtitlesFragment.getCurrentSavedStyle()) {
        if (!enabled) return
        try {
            val path = selectedFont(style)
            if (path == null) {
                restore()
                return
            }
            val paths = defaults ?: return
            if (installed == path && paths[0] == path) return
            if (installed == null || paths[0] != installed) original = paths[0]
            paths[0] = path
            installed = path
            Log.i("ElevateAssDrawing", "Native ASS fallback font selected")
        } catch (failure: Throwable) {
            restore()
            Log.w("ElevateAssDrawing", "Native ASS fallback font unavailable", failure)
        }
    }

    private fun restore() {
        val path = installed ?: return
        try {
            val paths = defaults ?: return
            if (paths[0] == path) original?.let { paths[0] = it }
        } catch (failure: Throwable) {
            Log.w("ElevateAssDrawing", "Native ASS fallback restore failed", failure)
        } finally {
            installed = null
            original = null
        }
    }

    private fun selectedFont(style: SaveCaptionStyle): String? {
        style.typefaceFilePath?.let(::File)?.takeIf { it.isFile && it.canRead() }
            ?.let { return it.absolutePath }
        val resource = style.font?.resource?.takeIf { it != 0 } ?: return null
        val resources = application.resources
        val value = TypedValue()
        resources.getValue(resource, value, true)
        // Font families (e.g. Google Sans) need an actual font file, not their XML.
        val id = if (value.string?.endsWith(".xml", true) == true) {
            val xml = resources.getXml(resource)
            val family = try {
                FontResourcesParserCompat.parse(xml, resources)
            } finally {
                xml.close()
            } as? FontResourcesParserCompat.FontFamilyFilesResourceEntry ?: return null
            family.entries.minByOrNull { abs(it.weight - 400) + if (it.isItalic) 1000 else 0 }
                ?.resourceId?.takeIf { it != 0 } ?: return null
        } else resource
        // Resource fonts live inside the APK; FreeType needs a readable filesystem path.
        @Suppress("DEPRECATION")
        val version = application.packageManager.getPackageInfo(application.packageName, 0).lastUpdateTime
        val target = File(application.cacheDir, "elevate-ass-font-$version-$id")
        if (!target.isFile || target.length() == 0L) {
            val temp = File.createTempFile("elevate-ass-font-", ".tmp", application.cacheDir)
            try {
                resources.openRawResource(id).use { input ->
                    temp.outputStream().use { output -> input.copyTo(output) }
                }
                if (temp.length() == 0L || !temp.renameTo(target)) return null
            } finally {
                temp.delete()
            }
        }
        return target.absolutePath.takeIf { target.canRead() }
    }
}
