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

package me.ahoo.wow.query

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.admission.QueryBulkhead
import me.ahoo.wow.query.admission.under
import me.ahoo.wow.query.backend.chunks
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.store.QueryStores
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

/**
 * The ways a query takes a bulkhead permit, each reading with the bulkhead's permits held by other queries when it asks
 * for its own: [read]'s `hold` takes one just before, and, for a chunked stream, between its first chunk and its second,
 * when the stream has given back the first chunk's permit and asks again. Each answers [answer].
 */
enum class PermitPath(val answer: String) {
    /** `run` of a block: a page or a count of [me.ahoo.wow.query.admission.BulkheadQueryBackend]. */
    BLOCK("read") {
        override suspend fun read(bulkhead: QueryBulkhead, hold: suspend () -> Unit): String {
            hold()
            return bulkhead.run { answer }
        }
    },

    /** `run` of a flow: a streamed list or aggregation. */
    FLOW("read") {
        override suspend fun read(bulkhead: QueryBulkhead, hold: suspend () -> Unit): String {
            hold()
            return bulkhead.run(flowOf(answer)).single()
        }
    },

    /** A state read's replay of its log ([QueryStores.replay]). */
    REPLAY("read") {
        override suspend fun read(bulkhead: QueryBulkhead, hold: suspend () -> Unit): String {
            hold()
            return QueryStores(bulkheads = mapOf(bulkhead.store to bulkhead)).replay(bulkhead.store) { answer }
        }
    },

    /** A stream of keyset chunks, a permit taken for each chunk and given back before its records are emitted. */
    CHUNKS("o-1, o-2") {
        override suspend fun read(bulkhead: QueryBulkhead, hold: suspend () -> Unit): String {
            val storage = InMemoryQueryStorage()
            listOf("o-1", "o-2").forEach { id ->
                storage.save(
                    SnapshotRecord(
                        ref = ManifestFixtures.ORDER.ref("tenant", id),
                        version = 1,
                        schemaFingerprint = "test",
                        state = """{"buyer":"Alice","total":1}""",
                        scope = Scope("owner"),
                        firstEventTime = 1,
                        lastEventTime = 1,
                    ),
                )
            }
            val admitted =
                QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, size = 1), ManifestFixtures.orderSchema())
            return storage.binding(ManifestFixtures.ORDER).backend.under(bulkhead).chunks(admitted)
                .map { it.record["aggregateId"].asString() }
                .onEach { if (it == "o-1") hold() }
                .toList().joinToString()
        }
    };

    abstract suspend fun read(bulkhead: QueryBulkhead, hold: suspend () -> Unit): String
}

/**
 * Runs the coroutine it intercepts in place, in the thread that resumes it, and keeps each timer it is asked for
 * instead of starting it, for the test to fire ([timeOut], [timeOutEnclosing]). Not being a dispatcher, it is resumed
 * through its continuation's [Continuation.resumeWith] with nothing checked in between, so [atHandOver], once armed,
 * runs at the moment the semaphore has handed the waiter its permit and before the waiter's own code goes on: the
 * moment a timer or a cancellation on another thread meets by chance. [atTimer], once armed, runs as a timer is asked
 * for: as `withTimeoutOrNull` starts, before its block.
 */
@OptIn(InternalCoroutinesApi::class)
internal class HandOver : AbstractCoroutineContextElement(ContinuationInterceptor), ContinuationInterceptor, Delay {
    private val timers = ArrayDeque<Runnable>()

    /** What lands at the next resumption: the hand-over, once the waiter waits. */
    var atHandOver: (() -> Unit)? = null

    /** What runs as the next timer is asked for. */
    var atTimer: (() -> Unit)? = null

    /** The waiter's wait runs out now: the latest timer it was given, its bulkhead's `maxWait`. */
    fun timeOut() = timers.last().run()

    /** A timeout around the waiter's read runs out now: the first timer it was given. */
    fun timeOutEnclosing() = timers.first().run()

    override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> = object : Continuation<T> {
        override val context: CoroutineContext get() = continuation.context

        override fun resumeWith(result: Result<T>) {
            atHandOver?.let { landing ->
                atHandOver = null
                landing()
            }
            continuation.resumeWith(result)
        }
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        timers.addLast(block)
        atTimer?.let { landing ->
            atTimer = null
            landing()
        }
        return DisposableHandle { timers.remove(block) }
    }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) =
        error("A waiter for a permit does not delay.")
}

/**
 * A dispatcher that queues what it is given until the test [runs][runQueued] it, on the test's thread, and keeps each
 * timer it is asked for, for the test to fire ([timeOut]): a resumption the semaphore dispatches waits in the queue,
 * where the dispatcher checks the waiter's job before running it (the library's prompt cancellation).
 */
@OptIn(InternalCoroutinesApi::class)
internal class QueuedDispatcher : CoroutineDispatcher(), Delay {
    private val tasks = ArrayDeque<Runnable>()
    private val timers = ArrayDeque<Runnable>()

    /** Whether a resumption waits to run. */
    val pending: Boolean get() = tasks.isNotEmpty()

    /** Runs what is queued, and what that queues, until nothing is. */
    fun runQueued() {
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
    }

    /** The waiter's wait runs out now: the latest timer it was given. */
    fun timeOut() = timers.last().run()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        tasks.addLast(block)
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        timers.addLast(block)
        return DisposableHandle { timers.remove(block) }
    }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) =
        error("A waiter for a permit does not delay.")
}
