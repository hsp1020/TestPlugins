package com.hsp1020.elevate

import com.lagradost.cloudstream3.ui.player.AbstractPlayerFragment
import com.lagradost.cloudstream3.ui.player.PlayerView
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/** Main-thread, per-feature binding; forward unknown runtime callbacks unchanged. */
internal class ElevatePlayerCallbacks {
    var host: PlayerView? = null
        private set
    private var node: Node? = null

    fun bind(target: PlayerView, intercept: (PlayerView.Callbacks, Method, Array<out Any?>?) -> Any?): Boolean {
        val previous = node
        if (host === target && previous != null) {
            var current = target.callbacks
            while (current != null) {
                val link = nodeOf(current) ?: break
                if (link === previous) return false
                current = link.delegate
            }
        }
        detach()
        val original = target.callbacks ?: return false
        val link = Node(original, intercept)
        val type = PlayerView.Callbacks::class.java
        target.callbacks = Proxy.newProxyInstance(type.classLoader, arrayOf(type), link) as PlayerView.Callbacks
        host = target
        node = link
        return true
    }

    fun detach() {
        val removed = node ?: return
        var current = host?.callbacks
        var parent: Node? = null
        while (current != null) {
            val link = nodeOf(current) ?: break
            if (link === removed) {
                if (parent == null) host?.callbacks = link.delegate
                else parent.delegate = link.delegate
                break
            }
            parent = link
            current = link.delegate
        }
        // If another component replaced the host callback, release our feature anyway.
        removed.intercept = null
        host = null
        node = null
    }

    private class Node(
        var delegate: PlayerView.Callbacks,
        var intercept: ((PlayerView.Callbacks, Method, Array<out Any?>?) -> Any?)?
    ) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            if (method.declaringClass == Any::class.java) {
                return when (method.name) {
                    "equals" -> proxy === args?.getOrNull(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "ElevatePlayerCallbacks"
                    else -> forward(delegate, method, args)
                }
            }
            // Existing player attachment, before host prepare; diagnostics must never affect forwarding.
            if (method.name == "playerUpdated") {
                try { ElevatePlaybackHttpDiagnostics.playerUpdated(args?.getOrNull(0)) }
                catch (_: Exception) { /* optional diagnostic */ }
                catch (_: LinkageError) { /* optional host API */ }
            }
            val handler = intercept
            return if (handler != null) handler(delegate, method, args)
            else forward(delegate, method, args)
        }
    }

    companion object {
        private val hostField by lazy {
            runCatching {
                AbstractPlayerFragment::class.java.getDeclaredField("playerHostView").apply {
                    isAccessible = true
                }
            }.getOrNull()
        }

        fun hostOf(fragment: AbstractPlayerFragment<*>): PlayerView? =
            runCatching { hostField?.get(fragment) as? PlayerView }.getOrNull()

        private fun nodeOf(callbacks: PlayerView.Callbacks): Node? =
            if (Proxy.isProxyClass(callbacks.javaClass)) Proxy.getInvocationHandler(callbacks) as? Node
            else null

        fun forward(delegate: PlayerView.Callbacks, method: Method, args: Array<out Any?>?): Any? {
            // Keep frequent position/status calls typed through each layer.
            if (method.name == "playerPositionChanged" && args?.size == 2 &&
                args[0] is Long && args[1] is Long) {
                delegate.playerPositionChanged(args[0] as Long, args[1] as Long)
                return null
            }
            if (method.name == "playerStatusChanged" && method.parameterTypes.isEmpty()) {
                delegate.playerStatusChanged()
                return null
            }
            return try {
                if (args == null || args.isEmpty()) method.invoke(delegate)
                else method.invoke(delegate, *args)
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        }
    }
}
