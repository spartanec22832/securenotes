package com.sfedu.securenotes.data.repository

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Per-key coroutine [Mutex] registry that serializes operations sharing the same key
 * while allowing independent keys to proceed concurrently and reclaiming idle entries.
 */
internal class KeyedMutex<K : Any> {
    private class Entry(
        val mutex: Mutex = Mutex(),
        var waiters: Int = 0
    )

    private val map = HashMap<K, Entry>()
    private val mapLock = Any()

    suspend fun <T> withLock(key: K, block: suspend () -> T): T {
        val entry = synchronized(mapLock) {
            val current = map.getOrPut(key) { Entry() }
            current.waiters++
            current
        }
        return try {
            entry.mutex.withLock {
                block()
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
