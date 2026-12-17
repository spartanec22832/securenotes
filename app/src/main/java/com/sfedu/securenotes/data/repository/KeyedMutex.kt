package com.sfedu.securenotes.data.repository

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Per-key coroutine [Mutex] registry that serializes operations sharing the same key
 * while allowing independent keys to proceed concurrently and reclaiming idle entries.
 *
 * Supports sequential coroutine-context reentrancy so nested calls along the same call chain
 * (e.g. a use case calling [com.sfedu.securenotes.core.files.FileTransitionCoordinator]) do not
 * self-deadlock while concurrent coroutines still wait on the key lock.
 */
internal class KeyedMutex<K : Any> {
    private class Entry(
        val mutex: Mutex = Mutex(),
        var waiters: Int = 0
    )

    private class HeldLocks(
        val locks: Map<KeyedMutex<*>, Set<Any>>
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<HeldLocks>

        fun holds(owner: KeyedMutex<*>, key: Any): Boolean =
            locks[owner]?.contains(key) == true

        fun plus(owner: KeyedMutex<*>, key: Any): HeldLocks {
            val updated = locks.toMutableMap()
            updated[owner] = updated[owner].orEmpty() + key
            return HeldLocks(updated)
        }
    }

    private val map = HashMap<K, Entry>()
    private val mapLock = Any()

    suspend fun <T> withLock(key: K, block: suspend () -> T): T {
        val currentHeld = coroutineContext[HeldLocks]
        if (currentHeld?.holds(this, key) == true) {
            return block()
        }
        val entry = synchronized(mapLock) {
            val current = map.getOrPut(key) { Entry() }
            current.waiters++
            current
        }
        return try {
            entry.mutex.withLock {
                val nextHeld = currentHeld?.plus(this, key) ?: HeldLocks(mapOf(this to setOf(key)))
                withContext(nextHeld) {
                    block()
                }
            }
        } finally {
            synchronized(mapLock) {
                entry.waiters--
                if (entry.waiters == 0 && map[key] === entry) {
                    map.remove(key)
                }
            }
        }
    }
}
