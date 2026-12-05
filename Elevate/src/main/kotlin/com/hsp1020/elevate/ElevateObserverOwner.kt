package com.hsp1020.elevate

import androidx.lifecycle.LifecycleOwner

// Share the view lifecycle without sharing the native LiveData observer owner.
internal fun LifecycleOwner.isolatedElevateOwner(): LifecycleOwner {
    val sharedLifecycle = lifecycle
    return object : LifecycleOwner {
        override val lifecycle = sharedLifecycle
    }
}
