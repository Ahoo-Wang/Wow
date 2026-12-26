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

package me.ahoo.wow.query.read

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.query.backend.RebuildingTracker
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryError

/** Composes [next] after this listener in registration order. */
internal fun FreshnessListener?.andThen(next: FreshnessListener): FreshnessListener {
    val prev = this ?: return next
    return FreshnessListener { freshness ->
        prev.read(freshness)
        next.read(freshness)
    }
}

/**
 * Maps a [QueryError] of [engine] to the [WowProblemException] the public port would answer it with, using
 * [statusOverrides], the context's error table in [engine], else [FrameworkErrors.problemOf].
 */
internal fun problemOfQueryError(
    failure: Throwable,
    engine: QueryEngine,
    statusOverrides: Map<String, Int>,
    context: String? = null,
): Throwable {
    val error = failure as? QueryError ?: return failure
    val problem = FrameworkErrors.problemOf(error.errorCode, error.message, cause = failure)
    val status = statusOverrides[error.errorCode] ?: engine.errorStatus(error.errorCode, context) ?: problem.status
    if (status == problem.status && error.violations.isEmpty()) return problem
    return WowProblemException(
        problem.code,
        status,
        problem.retry,
        problem.retryAfter,
        error.message,
        problem.result,
        problem.cause,
        error.violations,
    )
}

/**
 * Runs a single-response query [block] under a fresh [RebuildingTracker] when [listener] is present, propagating any
 * observed signal to an enclosing [RebuildingTracker] and notifying [listener] once before returning.
 */
internal suspend fun <T> observeQuery(listener: FreshnessListener?, block: suspend () -> T): T {
    if (listener == null) return block()
    val outer = currentCoroutineContext()[RebuildingTracker]
    val tracker = RebuildingTracker()
    val result = withContext(tracker) { block() }
    forwardToOuter(outer, tracker)
    listener.read((tracker.signal ?: FreshnessSignal.UNKNOWN).freshness)
    return result
}

/**
 * Wraps a streaming query [Flow] so that when [listener] is present, upstream runs under a fresh [RebuildingTracker]
 * and [listener] is invoked exactly once strictly before the first element (or on clean empty completion), never on
 * failure before answering.
 */
internal fun <T> Flow<T>.observeFlow(listener: FreshnessListener?): Flow<T> {
    if (listener == null) return this
    return flow {
        val outer = currentCoroutineContext()[RebuildingTracker]
        val tracker = RebuildingTracker()
        var reported = false
        this@observeFlow.flowOn(tracker).collect { item ->
            if (!reported) {
                reported = true
                forwardToOuter(outer, tracker)
                listener.read((tracker.signal ?: FreshnessSignal.UNKNOWN).freshness)
            }
            emit(item)
        }
        if (!reported) {
            forwardToOuter(outer, tracker)
            listener.read((tracker.signal ?: FreshnessSignal.UNKNOWN).freshness)
        }
    }
}

private fun forwardToOuter(outer: RebuildingTracker?, inner: RebuildingTracker) {
    if (outer == null) return
    if (inner.rebuilding) outer.markRebuilding()
    inner.signal?.let(outer::observe)
}
