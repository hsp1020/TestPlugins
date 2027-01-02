package com.anilife

import android.app.Application
import com.hsp1020.homecompose.ComposeHomeBridge
import java.io.Closeable

/** Use the existing Coil image dimensions, rather than sending a second image request. */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal object AnilifeComposeCards {
    private val adaptive = mapOf(
        "intrinsicRatio" to true, "landscapeThreshold" to 1.15f,
        "intrinsicLandscapeOnly" to false, "intrinsicDisplayRatio" to false
    )
    private val expanded = adaptive + mapOf(
        "intrinsicLandscapeAspect" to 1.8f, "intrinsicPortraitAspect" to 0.68f
    )

    fun register(app: Application): Closeable = ComposeHomeBridge.register(
        application = app,
        owner = "Anilife",
        presentationWithContext = { card, role ->
            if (card.apiName != "Anilife" || card.posterUrl.isNullOrBlank()) null
            else when (role) {
                "home" -> adaptive
                "expanded" -> expanded
                "resume-expanded" -> mapOf("intrinsicRatio" to false)
                else -> null
            }
        },
    )
}
