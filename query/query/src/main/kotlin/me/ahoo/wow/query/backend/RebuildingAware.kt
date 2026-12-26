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

package me.ahoo.wow.query.backend

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.read.FreshnessSignal
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Implemented by a [QueryBackend] that can answer provisional queries while its backing table does not exist yet
 * even though the aggregate's event log already holds commits.
 */
@InternalWowApi
interface RebuildingAware {
    /** Whether the last query or metadata check found the backing table missing while the log held commits. */
    fun isRebuilding(): Boolean

    /** Refreshes and returns whether the backing table is currently missing while the log holds commits. */
    suspend fun checkRebuilding(): Boolean = isRebuilding()
}

/**
 * Implemented by a [QueryBackend] that tracks an in-memory [FreshnessSignal] of its own (for example, an Elasticsearch
 * index owing a background rewrite of earlier documents for a newly mapped field, #10373).
 *
 * Implementations read in-memory state only and never suspend or call external storage.
 */
@InternalWowApi
interface BackendFreshnessAware {
    /** The backend's current [FreshnessSignal], or `null` when it adds nothing to the host's sampled freshness. */
    fun freshnessSignal(): FreshnessSignal?
}

/**
 * Per-request coroutine context element recording the [FreshnessSignal] observed while executing the current query
 * (including whether a cold-start backend answered provisionally while its backing table was missing and the
 * aggregate's event log already held commits, #10344 / #10343).
 *
 * Tracking per request avoids races against a concurrent query observing table creation and clearing shared status
 * before the earlier query writes its HTTP response headers.
 */
@InternalWowApi
class RebuildingTracker : AbstractCoroutineContextElement(Key) {
    private val observed = AtomicBoolean(false)
    private val observedSignal = AtomicReference<FreshnessSignal?>(null)

    val rebuilding: Boolean
        get() = observed.get()

    /** The highest-precedence [FreshnessSignal] observed during this request, or `null` if none was recorded. */
    val signal: FreshnessSignal?
        get() = observedSignal.get()

    /** Merges [signal] into this request's observed freshness using [FreshnessSignal.merge]. */
    fun observe(signal: FreshnessSignal) {
        observedSignal.updateAndGet { current -> current?.merge(signal) ?: signal }
    }

    fun markRebuilding() {
        observed.set(true)
        observe(FreshnessSignal.REBUILDING)
    }

    @InternalWowApi
    companion object Key : CoroutineContext.Key<RebuildingTracker>
}
