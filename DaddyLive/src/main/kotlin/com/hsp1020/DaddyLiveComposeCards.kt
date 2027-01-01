package com.hsp1020

import android.app.Application
import com.hsp1020.homecompose.ComposeHomeBridge
import java.io.Closeable

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal object DaddyLiveComposeCards {
    private val title = mapOf("titleLines" to 4, "titleMinLines" to 4)

    fun register(app: Application): Closeable = ComposeHomeBridge.register(
        application = app,
        owner = "DaddyLive",
        presentationWithContext = { card, role ->
            if (card.apiName == "DaddyLive" && (role == "home" || role == "expanded")) title else null
        },
    )
}
