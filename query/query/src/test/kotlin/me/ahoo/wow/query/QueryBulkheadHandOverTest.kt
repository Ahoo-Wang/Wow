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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.admission.QueryBulkhead
import me.ahoo.wow.query.admission.under
import me.ahoo.wow.query.backend.chunks
import me.ahoo.wow.query.error.QueryBusyException
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.store.QueryStores
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.minutes

/**
 * A permit the bulkhead's semaphore hands to a waiting query at the moment its wait ends (#7569): its wait runs out, or
 * its caller is cancelled, after the hand-over and before the waiter's own code has the permit. On a real dispatcher
 * that moment is a race the timer's thread wins now and then; [HandOver] lands it every time, on each way a query takes
 * a permit, and the bulkhead's `running`, `queued` and contended count are read right afterwards.
 */
class QueryBulkheadHandOverTest {
    /**
     * [path]'s read, started in [handOver] on a bulkhead of one permit and left waiting for it: the read takes that
     * permit itself as another query would ([Path.read]'s `hold`), and the test gives it back to hand it over.
     */
    private suspend fun CoroutineScope.waiting(
        path: Path,
        bulkhead: QueryBulkhead,
        handOver: HandOver,
    ): Deferred<Result<String>> {
        val waiter = async(handOver) { runCatching { path.read(bulkhead) { bulkhead.acquire() } } }
        bulkhead.running.assert().isEqualTo(1)
        bulkhead.queued.assert().isEqualTo(1)
        return waiter
    }

    /** The permit is free again: a next query is admitted at once, without waiting. */
    private suspend fun QueryBulkhead.admitsAtOnce() {
        run { "next" }.assert().isEqualTo("next")
        takeContended().assert().isZero()
        running.assert().isZero()
    }

    @ParameterizedTest
    @EnumSource(Path::class)
    fun `a permit handed over as the wait runs out should be taken, not lost`(path: Path): Unit = runBlocking {
        val bulkhead = QueryBulkhead("main", 1, maxWait = 1.minutes)
        val handOver = HandOver()
        val waiter = waiting(path, bulkhead, handOver)
        handOver.atHandOver = { handOver.timeOut() }
        bulkhead.release()
        val answer = waiter.await()
        bulkhead.running.assert().isZero()
        bulkhead.queued.assert().isZero()
        bulkhead.takeContended().assert().isEqualTo(1)
        // The permit was the waiter's: its query ran.
        answer.getOrThrow().assert().isEqualTo(path.answer)
        bulkhead.admitsAtOnce()
    }

    @ParameterizedTest
    @EnumSource(Path::class)
    fun `a caller cancelled as it is handed a permit should give the permit back`(path: Path): Unit = runBlocking {
        val bulkhead = QueryBulkhead("main", 1, maxWait = 1.minutes)
        val handOver = HandOver()
        val waiter = waiting(path, bulkhead, handOver)
        handOver.atHandOver = { waiter.cancel() }
        bulkhead.release()
        waiter.join()
        bulkhead.running.assert().isZero()
        bulkhead.queued.assert().isZero()
        bulkhead.takeContended().assert().isEqualTo(1)
        waiter.isCancelled.assert().isTrue()
        bulkhead.admitsAtOnce()
    }

    @ParameterizedTest
    @EnumSource(Path::class)
    fun `a wait that runs out before a permit is handed over should be refused and take none`(path: Path): Unit =
        runBlocking {
            val bulkhead = QueryBulkhead("main", 1, maxWait = 1.minutes)
            val handOver = HandOver()
            val waiter = waiting(path, bulkhead, handOver)
            handOver.timeOut()
            val answer = waiter.await()
            // Still the one permit the other query holds.
            bulkhead.running.assert().isEqualTo(1)
            bulkhead.queued.assert().isZero()
            bulkhead.takeContended().assert().isEqualTo(1)
            answer.exceptionOrNull().assert().isInstanceOf(QueryBusyException::class.java)
            bulkhead.release()
            bulkhead.admitsAtOnce()
        }

    @ParameterizedTest
    @EnumSource(Path::class)
    fun `a caller cancelled while it waits should take no permit and leave its queue slot`(path: Path): Unit =
        runBlocking {
            val bulkhead = QueryBulkhead("main", 1, maxWait = 1.minutes)
            val handOver = HandOver()
            val waiter = waiting(path, bulkhead, handOver)
            waiter.cancel()
            waiter.join()
            bulkhead.running.assert().isEqualTo(1)
            bulkhead.queued.assert().isZero()
            bulkhead.takeContended().assert().isEqualTo(1)
            waiter.isCancelled.assert().isTrue()
            bulkhead.release()
            bulkhead.admitsAtOnce()
        }

    /**
     * The ways a query takes a permit, each reading with the bulkhead's one permit held by another query when it asks
     * for its own: [read]'s `hold` takes it just before, and, for a chunked stream, between its first chunk and its
     * second, when the stream has given back the first chunk's permit and asks again. Each answers [answer].
     */
    enum class Path(val answer: String) {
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
}

/**
 * Runs the coroutine it intercepts in place, in the thread that resumes it, and keeps each timer it is asked for
 * instead of starting it, for the test to fire ([timeOut]). Not being a dispatcher, it is resumed through its
 * continuation's [Continuation.resumeWith] with nothing checked in between, so [atHandOver], once armed, runs at the
 * moment the semaphore has handed the waiter its permit and before the waiter's own code goes on: the moment a timer or
 * a cancellation on another thread meets by chance.
 */
@OptIn(InternalCoroutinesApi::class)
private class HandOver : AbstractCoroutineContextElement(ContinuationInterceptor), ContinuationInterceptor, Delay {
    private val timers = ArrayDeque<Runnable>()

    /** What lands at the next resumption: the hand-over, once the waiter waits. */
    var atHandOver: (() -> Unit)? = null

    /** The waiter's wait runs out now: the latest timer it was given, its bulkhead's `maxWait`. */
    fun timeOut() = timers.last().run()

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
        return DisposableHandle { timers.remove(block) }
    }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) =
        error("A waiter for a permit does not delay.")
}
