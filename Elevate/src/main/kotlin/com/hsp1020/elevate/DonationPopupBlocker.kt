package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import com.lagradost.cloudstream3.CommonActivity

internal class DonationPopupBlocker(private val app: Application) :
    Application.ActivityLifecycleCallbacks {

    private val hosts = mutableSetOf<FragmentActivity>()

    private val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentCreated(
            fm: FragmentManager,
            f: Fragment,
            savedInstanceState: Bundle?
        ) {
            if (f !is DialogFragment || f.javaClass.simpleName != "DonationDialogFragment") return
            if (!ElevateFeaturePrefs.enabled(app, ElevateFeature.BLOCK_DONATION_POPUPS)) return

            // Suppress dialog creation before the fragment's view and onStart.
            f.setShowsDialog(false)
            // Removal must be asynchronous while FragmentManager is executing transactions.
            f.dismissAllowingStateLoss()
        }
    }

    private fun bind(activity: Activity) {
        if (activity !is FragmentActivity || activity.isDestroyed || !hosts.add(activity)) return
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(callbacks, true)
    }

    fun start() {
        app.registerActivityLifecycleCallbacks(this)
        (CommonActivity.activity as? FragmentActivity)?.let(::bind)
    }

    fun stop() {
        app.unregisterActivityLifecycleCallbacks(this)
        hosts.forEach { it.supportFragmentManager.unregisterFragmentLifecycleCallbacks(callbacks) }
        hosts.clear()
    }

    // API 29+: register before restored fragments are created; older devices use onActivityCreated.
    override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) = bind(activity)
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = bind(activity)
    override fun onActivityResumed(activity: Activity) = bind(activity)

    override fun onActivityDestroyed(activity: Activity) {
        if (activity is FragmentActivity && hosts.remove(activity)) {
            activity.supportFragmentManager.unregisterFragmentLifecycleCallbacks(callbacks)
        }
    }

    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
