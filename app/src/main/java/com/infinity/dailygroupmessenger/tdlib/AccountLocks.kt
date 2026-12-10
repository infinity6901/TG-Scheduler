package com.infinity.dailygroupmessenger.tdlib

import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * One mutex per Telegram account. A TDLib database directory must only ever be opened by a single
 * client at a time, so login, logout and scheduled sends all serialize on the same lock.
 *
 * The channel forwarder keeps an account open for hours. To avoid starving the others it holds the
 * lock only while nobody else wants it: anything that is about to wait for the lock first calls
 * [requestYield] (and [releaseYield] when done); the forwarder notices, closes its client, releases the
 * lock and reopens afterwards.
 */
object AccountLocks {
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val yieldRequests = ConcurrentHashMap<String, AtomicInteger>()

    fun of(accountId: String): Mutex = locks.getOrPut(accountId) { Mutex() }

    fun requestYield(accountId: String) {
        yieldRequests.getOrPut(accountId) { AtomicInteger() }.incrementAndGet()
    }

    fun releaseYield(accountId: String) {
        yieldRequests[accountId]?.updateAndGet { if (it > 0) it - 1 else 0 }
    }

    fun isYieldRequested(accountId: String): Boolean = (yieldRequests[accountId]?.get() ?: 0) > 0
}
