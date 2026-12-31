package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.framework.HostVersion
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

internal object MiniNext921Policy {
    fun supports(version: HostVersion) =
        version == HostVersion.BILI_9_21_0 || version == HostVersion.BILI_9_24_0 ||
            version == HostVersion.BILI_9_25_0 || version == HostVersion.BILI_9_26_0

    // n(session, index, ..., Boolean auto, mask): bit 0x08 defaults auto to null.
    fun theseus2Automatic(auto: Boolean?, mask: Int) = auto == true && mask and 0x08 == 0

    fun changesItem(current: Int?, target: Int) = current != null && current >= 0 && target >= 0 && current != target

    // The legacy completion listener writes 99; the explicit next/previous paths write 0.
    fun legacyAutomatic(inCompletion: Boolean, fromAutoPlay: Int?) = inCompletion && fromAutoPlay == 99

    fun shouldSuppress(enabled: Boolean, automatic: Boolean, related: Boolean) =
        enabled && automatic && related
}

/** Reference identity, not content equality: the same video can also be in an ordinary playlist. */
internal class MiniNextRelatedItems {
    private val queue = ReferenceQueue<Any>()
    private val items = HashSet<IdentityRef>()

    @Synchronized
    fun record(item: Any) {
        prune()
        items.add(IdentityRef(item, queue))
    }

    @Synchronized
    operator fun contains(item: Any?): Boolean {
        prune()
        return item != null && IdentityRef(item) in items
    }

    private fun prune() {
        while (true) {
            val ref = queue.poll() ?: return
            items.remove(ref)
        }
    }

    private class IdentityRef(item: Any, queue: ReferenceQueue<Any>? = null) : WeakReference<Any>(item, queue) {
        private val hash = System.identityHashCode(item)
        override fun hashCode() = hash

        override fun equals(other: Any?): Boolean =
            this === other || (other is IdentityRef && get()?.let { it === other.get() } == true)
    }
}
