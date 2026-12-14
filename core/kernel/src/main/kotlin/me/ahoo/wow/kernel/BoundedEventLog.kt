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

package me.ahoo.wow.kernel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import kotlin.time.Duration

/**
 * [log] with a per-operation [timeout] bound on the point and stream reads used in the command and `/state` paths
 * ([read], [readTail], [findByRequestId], [positionOf]) (#8923). A read that gives no answer within [timeout] is
 * cancelled and throws [StorageUnavailableException], so a slow or hung store answers as unavailable within the
 * caller's wait instead of hanging the lane. Caller cancellation still propagates unchanged. Writes (`append`,
 * `appendAll`, `voidRequest`, `claimCreation`) and infinite subscription [tail]s are delegated untouched.
 */
internal class BoundedEventLog(
    private val log: EventLog,
    private val timeout: Duration,
) : EventLog by log {
    override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
        bounded("reading streams of $ref") {
            log.read(ref, fromVersion, toVersion).collect { emit(it) }
        }
    }

    override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
        bounded("reading the tail of $ref") { log.readTail(ref, fromVersion, earlier) }

    override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
        bounded("looking up request $requestId on $ref") { log.findByRequestId(ref, requestId) }

    override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
        bounded("looking up request $requestId on $type") { log.findByRequestId(type, tenantId, requestId) }

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
        bounded("reading the position of $ref@$version") { log.positionOf(ref, version) }

    private suspend inline fun <T> bounded(action: String, crossinline block: suspend () -> T): T {
        val outcome = withTimeoutOrNull(timeout) {
            try {
                Outcome.Value(block())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                // Preserves the thrown instance across withTimeoutOrNull without coroutine stack-trace copying.
                @Suppress("TooGenericExceptionCaught")
                failure: Throwable,
            ) {
                Outcome.Thrown(failure)
            }
        } ?: throw StorageUnavailableException("Timed out after $timeout while $action.")
        return outcome.unwrap()
    }

    /** Distinguishes a returned nullable value, a thrown failure, and a timeout (`null` from [withTimeoutOrNull]). */
    private sealed interface Outcome<out T> {
        fun unwrap(): T

        class Value<T>(private val value: T) : Outcome<T> {
            override fun unwrap(): T = value
        }

        class Thrown(private val cause: Throwable) : Outcome<Nothing> {
            override fun unwrap(): Nothing = throw cause
        }
    }
}
