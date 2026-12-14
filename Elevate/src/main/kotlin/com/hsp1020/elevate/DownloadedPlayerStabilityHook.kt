package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.os.Bundle

/** Downloaded-player callback ownership and resource cleanup. */
internal class DownloadedPlayerStabilityHook(private val application: Application) :
    Application.ActivityLifecycleCallbacks {
    private var running = false
    fun start() {
        if (running) return
        running = true
        application.registerActivityLifecycleCallbacks(this)
        ElevateActivityResultOwner.bootstrap()
    }

    fun stop() {
        if (!running) return
        running = false
        application.unregisterActivityLifecycleCallbacks(this)
        DownloadedPlayerLeakCleanup.stopTracking()
        ElevateActivityResultOwner.reset()
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit

    override fun onActivityPostCreated(activity: Activity, state: Bundle?) {
        ElevateActivityResultOwner.track(activity, "POST_CREATE")
        DownloadedPlayerLeakCleanup.trackLivePlayers(activity)
    }

    override fun onActivityPreDestroyed(activity: Activity) {
        ElevateActivityResultOwner.onDestroy(activity)
        DownloadedPlayerLeakCleanup.onDestroy(activity)
    }

    override fun onActivityDestroyed(activity: Activity) {
        ElevateActivityResultOwner.onDestroy(activity)
        // Fallback on older Android versions; callback removal is idempotent.
        DownloadedPlayerLeakCleanup.onDestroy(activity)
    }

    override fun onActivityStarted(activity: Activity) {
        // Also covers Android versions without onActivityPostCreated().
        ElevateActivityResultOwner.track(activity, "STARTED")
        DownloadedPlayerLeakCleanup.trackLivePlayers(activity)
    }
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
}
