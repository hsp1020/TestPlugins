package com.hsp1020.elevate

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.LifecycleOwner
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer

// Share the view lifecycle without sharing the native LiveData observer owner.
internal fun LifecycleOwner.isolatedElevateOwner(): LifecycleOwner {
    val sharedLifecycle = lifecycle
    return object : LifecycleOwner {
        override val lifecycle = sharedLifecycle
    }
}

internal const val ELEVATE_HOME_FRAGMENT = "com.lagradost.cloudstream3.ui.home.HomeFragment"

internal fun FragmentManager.visitElevateViews(visit: (FragmentManager, Fragment, View) -> Unit) {
    fragments.forEach { fragment ->
        fragment.view?.let { visit(this, fragment, it) }
        if (fragment.isAdded) fragment.childFragmentManager.visitElevateViews(visit)
    }
}

internal fun FragmentManager.visitElevatePlayers(visit: (GeneratorPlayer, View) -> Unit) {
    visitElevateViews { _, fragment, view ->
        if (fragment is GeneratorPlayer) visit(fragment, view)
    }
}

internal fun FragmentManager.visitElevateHome(visit: (Fragment, View) -> Unit) {
    visitElevateViews { _, fragment, view ->
        if (fragment.javaClass.name == ELEVATE_HOME_FRAGMENT) visit(fragment, view)
    }
}

internal fun View.elevateChild(name: String): View? {
    val id = resources.getIdentifier(name, "id", context.packageName)
    return if (id == 0) null else findViewById(id)
}

internal fun elevateWindows(): List<View> =
    if (android.os.Build.VERSION.SDK_INT >= 29) android.view.inspector.WindowInspector.getGlobalWindowViews()
    else runCatching {
        val type = Class.forName("android.view.WindowManagerGlobal")
        val manager = type.getMethod("getInstance").invoke(null)
        @Suppress("UNCHECKED_CAST")
        type.getDeclaredField("mViews").apply { isAccessible = true }.get(manager) as List<View>
    }.getOrDefault(emptyList())

internal fun elevateWindowOwner(context: Context?, limit: Int = 12): Activity? {
    var current = context
    repeat(limit) {
        if (current is Activity) return current
        current = (current as? ContextWrapper)?.baseContext ?: return null
    }
    return null
}
