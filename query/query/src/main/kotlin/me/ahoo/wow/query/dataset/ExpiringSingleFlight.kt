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

package me.ahoo.wow.query.dataset

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import me.ahoo.wow.api.annotation.InternalWowApi
import java.time.Duration

/**
 * Single-flight expiring cache for dataset table metadata, [load]ed at most once per [ttl].
 *
 * Callers finding no fresh entry share one in-flight load: the first leads it and concurrent callers await its result.
 * Failed loads are never cached, so subsequent calls recover immediately. A leader cancelled while loading completes
 * the shared deferred with `null` rather than failing it, handing off the load cleanly to any waiting caller.
 * Calling [invalidate] marks any cached entry expired and detaches any in-flight load so the next [get] starts a fresh
 * load immediately without clearing [current].
 */
@InternalWowApi
class ExpiringSingleFlight<T : Any>(
    private val ttl: Duration,
    private val clock: () -> Long = System::nanoTime,
    private val load: suspend () -> T,
) {
    @Volatile
    private var cached: Entry<T>? = null

    private var generation: Long = 0L

    private var loading: CompletableDeferred<T?>? = null

    private data class Entry<T : Any>(
        val value: T,
        val readAt: Long,
        val generation: Long,
        val expired: Boolean = false,
    )

    /** Returns a fresh cached value, or loads one (coalescing concurrent callers). */
    suspend fun get(): T {
        while (true) {
            val attempt = synchronized(this) {
                fresh()?.let { return it }
                val running = loading
                if (running != null) {
                    Attempt(running, leads = false, startGeneration = generation)
                } else {
                    val created = CompletableDeferred<T?>()
                    loading = created
                    Attempt(created, leads = true, startGeneration = generation)
                }
            }
            val resolved = if (attempt.leads) lead(attempt) else attempt.pending.await()
            if (resolved != null) return resolved
        }
    }

    /** The value as last loaded; callers must call [get] before reading [current]. */
    fun current(): T = checkNotNull(cached) { "The value is loaded before it is used." }.value

    /**
     * Marks the cached entry expired and detaches any in-flight load so the next [get] starts a fresh load immediately
     * without clearing [current].
     */
    fun invalidate() {
        synchronized(this) {
            generation++
            cached = cached?.copy(expired = true)
            loading = null
        }
    }

    private fun fresh(): T? = cached?.takeIf {
        !it.expired && ttl.isPositive && clock() - it.readAt < ttl.toNanos()
    }?.value

    @Suppress("TooGenericExceptionCaught") // Any failure settles the shared flight before rethrowing.
    private suspend fun lead(attempt: Attempt<T>): T {
        try {
            val value = load()
            val readAt = clock()
            synchronized(this) {
                val current = generation == attempt.startGeneration
                val existing = cached
                if (existing == null || attempt.startGeneration >= existing.generation) {
                    cached = Entry(value, readAt, attempt.startGeneration, expired = !current)
                }
                if (loading === attempt.pending) {
                    loading = null
                }
            }
            attempt.pending.complete(value)
            return value
        } catch (cancelled: CancellationException) {
            settle(attempt.pending) { it.complete(null) }
            throw cancelled
        } catch (failure: Throwable) {
            settle(attempt.pending) { it.completeExceptionally(failure) }
            throw failure
        }
    }

    private inline fun settle(
        pending: CompletableDeferred<T?>,
        end: (CompletableDeferred<T?>) -> Unit,
    ) {
        synchronized(this) {
            if (loading === pending) {
                loading = null
            }
        }
        end(pending)
    }

    private class Attempt<T : Any>(
        val pending: CompletableDeferred<T?>,
        val leads: Boolean,
        val startGeneration: Long,
    )
}
