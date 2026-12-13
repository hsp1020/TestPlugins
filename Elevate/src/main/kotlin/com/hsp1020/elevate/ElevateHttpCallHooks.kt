package com.hsp1020.elevate

import com.lagradost.cloudstream3.app
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Interceptor

/** One immutable delegation chain for call observers and request guards. */
internal object ElevateHttpCallHooks {
    private data class Registration(val observer: ((Call) -> Unit)?, val guard: Interceptor?)
    @Volatile private var observers = emptyMap<Any, Registration>()
    private val creating = ThreadLocal<Call?>()

    private class Factory(val delegate: EventListener.Factory) : EventListener.Factory {
        override fun create(call: Call): EventListener {
            if (creating.get() === call) return delegate.create(call)
            val previous = creating.get()
            creating.set(call)
            return try {
                observers.values.forEach { entry -> runCatching { entry.observer?.invoke(call) } }
                delegate.create(call)
            } finally {
                if (previous == null) creating.remove() else creating.set(previous)
            }
        }
    }

    @Synchronized fun set(key: Any, observer: ((Call) -> Unit)?, guard: Interceptor? = null) {
        observers = if (observer == null && guard == null) observers - key
            else observers + (key to Registration(observer, guard))
        ensureInstalled()
    }

    @Synchronized fun ensureInstalled() {
        val client = app.baseClient
        val current = client.eventListenerFactory
        val missingGuards = observers.values.mapNotNull { it.guard }.filter { guard ->
            client.interceptors.none { it === guard }
        }
        val factory = if (observers.values.none { it.observer != null }) (current as? Factory)?.delegate ?: current
            else if (current is Factory) current else Factory(current)
        if (missingGuards.isNotEmpty() || factory !== current) {
            app.baseClient = client.newBuilder().apply {
                missingGuards.forEach { addInterceptor(it) }
                if (factory !== current) eventListenerFactory(factory)
            }.build()
        }
    }
}
