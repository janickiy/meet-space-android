package com.meetspace.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Identical misses serialize by key. Unrelated requests can still use both workers. */
internal class ThumbnailRequests<K> {
    private class Request {
        val mutex = Mutex()
        var users = 0
    }

    private val pending = mutableMapOf<K, Request>()
    private val permits = Semaphore(2)

    suspend fun <T : Any> load(key: K, cached: () -> T?, fetch: suspend () -> T?): T? =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            cached()?.let { return@withContext it }
            val request = synchronized(pending) { pending.getOrPut(key, ::Request).apply { users++ } }
            try {
                request.mutex.withLock {
                    cached() ?: permits.withPermit { fetch() }
                }
            } finally {
                // A cancelled consumer leaves the next waiter free to fetch. The map only
                // tracks active calls and does not retain content or failed results.
                synchronized(pending) {
                    if (--request.users == 0) pending.remove(key)
                }
            }
        }

    suspend fun <T> withWorker(fetch: suspend () -> T): T = withContext(Dispatchers.IO) {
        permits.withPermit { fetch() }
    }
}
