package com.infinity.dailygroupmessenger.tdlib

import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap

/**
 * One mutex per Telegram account. A TDLib database directory must only ever be opened by a single
 * client at a time, so login, logout and scheduled sends all serialize on the same lock.
 */
object AccountLocks {
    private val locks = ConcurrentHashMap<String, Mutex>()

    fun of(accountId: String): Mutex = locks.getOrPut(accountId) { Mutex() }
}
