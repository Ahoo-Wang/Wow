/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/**
 * Takes this mutex within [bound], returning whether the caller now holds it.
 *
 * Records the acquisition inside `withTimeoutOrNull`'s block: if the timer fires after [Mutex.lock] has handed the lock
 * to this waiter and before `withTimeoutOrNull` completes, the caller still owns the lock and gets `true` instead of
 * leaking it; if the caller is cancelled at that moment, the lock is unlocked before the cancellation propagates
 * (#7620).
 */
internal suspend fun Mutex.tryLockWithin(bound: Duration): Boolean {
    if (tryLock()) {
        return true
    }
    if (!bound.isPositive()) {
        return false
    }
    var locked = false
    try {
        withTimeoutOrNull(bound) {
            lock()
            locked = true
        }
    } catch (cancelled: CancellationException) {
        if (locked) {
            unlock()
        }
        throw cancelled
    }
    return locked
}

/**
 * Runs [block] after trying to acquire this mutex within [bound] ([tryLockWithin]), passing whether the lock was
 * acquired, and unlocks it in `finally` whenever it was acquired.
 */
internal suspend fun <T> Mutex.withBoundedLock(bound: Duration, block: suspend (locked: Boolean) -> T): T {
    val locked = tryLockWithin(bound)
    return try {
        block(locked)
    } finally {
        if (locked) {
            unlock()
        }
    }
}
