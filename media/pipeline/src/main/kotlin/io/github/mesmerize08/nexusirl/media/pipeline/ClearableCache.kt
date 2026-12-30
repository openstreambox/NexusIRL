package io.github.mesmerize08.nexusirl.media.pipeline

import java.util.concurrent.ConcurrentHashMap

/**
 * A cache for answers that go stale all at once, such as what the phone allowed before the camera
 * permission was granted. An answer that was still being worked out during [clear] is returned to
 * whoever asked, but not kept.
 */
internal class ClearableCache<K : Any, V : Any> {
    @Volatile
    private var entries = ConcurrentHashMap<K, V>()

    operator fun get(key: K): V? = entries[key]

    fun getOrCompute(key: K, compute: () -> V): V {
        val current = entries
        return current[key] ?: compute().also { current[key] = it }
    }

    fun clear() {
        entries = ConcurrentHashMap()
    }
}
