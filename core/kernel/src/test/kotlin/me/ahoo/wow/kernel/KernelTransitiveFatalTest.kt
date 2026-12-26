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
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import org.junit.jupiter.api.Test
import java.io.IOException

/**
 * A fatal error of the JVM in what a command meets, the cause of a failure or suppressed by one, leaves the kernel
 * itself, wherever the command meets it: the failure around it is never answered, looked up or decided again (#11233).
 */
class KernelTransitiveFatalTest {
    data class Reserve(val key: String)

    /** One place where a command meets a failure: [meet] has the scene fail with one there, and runs the command. */
    private class Site(val name: String, val meet: suspend Scene.(Throwable) -> Any) {
        /** What the command, or the batch, came to in a scene of its own that fails with [failure] here. */
        suspend fun run(failure: Throwable): Result<Any> {
            val scene = Scene()
            scene.create()
            return runCatching { meet(scene, failure) }
        }
    }

    /** One cart, its kernel, and what each part of them fails with. */
    private class Scene {
        val log = FailingLog()
        val undone = mutableListOf<String>()

        /** What deciding an item of that product throws, its compensation, and its after-append action. */
        val deciding = HashMap<String, Throwable>()
        val undoing = HashMap<String, Throwable>()
        val following = HashMap<String, Throwable>()

        /** What reading what a stream carries for its delivery throws. */
        var tracing: Throwable? = null

        /** What the reservation store throws. */
        var reserving: Throwable? = null

        private val model = aggregate<CartState>("example", "cart") {
            initial { CartState(it.id) }
            decide<CreateCart>(Creation.REQUIRED) { _, body -> Decision.events(CartCreated(body.owner)) }
            decide<AddItem> { _, body ->
                onAppendFailure {
                    undone += body.productId
                    undoing[body.productId]?.let { throw it }
                }
                following[body.productId]?.let { failure -> afterAppend { throw failure } }
                deciding[body.productId]?.let { throw it }
                Decision.events(ItemAdded(body.productId, body.quantity))
            }
            decideSuspending<Reserve> { _, body ->
                if (reserve("keys", body.key)) Decision.NoOp else Decision.reject("key.taken", body.key)
            }
            evolve<CartCreated> { owner = it.owner }
            evolve<ItemAdded> { items[it.productId] = (items[it.productId] ?: 0) + it.quantity }
        }
        private val ref = model.type.ref("tenant", "cart-1")
        private val memory = InMemoryReservationStore()
        private val kernel = Kernel(
            log,
            options = KernelOptions(recentRequests = 256),
            reservations = object : ReservationStore by memory {
                override suspend fun read(scope: ReservationScope, digest: String, majority: Boolean): String? =
                    reserving?.let { throw it } ?: memory.read(scope, digest, majority)
            },
            observer = object : Observer {
                override fun appending(stream: EventStreamRecord): Observation = object : Observation {
                    override val trace: Map<String, String> get() = tracing?.let { throw it } ?: emptyMap()
                }
            },
        )
        private var sequence = 0

        private fun command(body: Any, requestId: String = "request-${++sequence}") =
            Command("command-${++sequence}", requestId, ref, body)

        suspend fun create() {
            execute(CreateCart("alice"))
        }

        suspend fun execute(body: Any, requestId: String = "request-${++sequence}"): CommandOutcome =
            kernel.execute(model, command(body, requestId))

        suspend fun add(product: String, requestId: String = "request-${++sequence}"): CommandOutcome =
            execute(AddItem(product, 1), requestId)

        suspend fun batch(vararg bodies: Any): List<BatchOutcome> =
            kernel.executeBatch(model, bodies.map { QueuedCommand(command(it)) })

        suspend fun addBoth(): List<BatchOutcome> = batch(AddItem("a", 1), AddItem("b", 1))
    }

    /** An in-memory log each of whose operations fails, or answers an append, as set. */
    private class FailingLog(private val memory: InMemoryEventLog = InMemoryEventLog()) : EventLog by memory {
        /** What an append answers of each stream instead of appending it, or throws. */
        var appending: ((EventStreamRecord) -> AppendOutcome)? = null

        /** What reading an aggregate's entries, which settles an unknown append, throws. */
        var settling: Throwable? = null
        var lookup: Throwable? = null
        var position: Throwable? = null

        /** What reading a whole history throws, and what reading one version of it does. */
        var loading: Throwable? = null
        var confirming: Throwable? = null

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
            appending?.invoke(stream) ?: memory.append(stream, transport)

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
            appending?.let { answer -> streams.map { answer(it.stream) } } ?: memory.appendAll(streams)

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
            val failure = (if (toVersion == Int.MAX_VALUE) loading else confirming)
                ?: return memory.read(ref, fromVersion, toVersion)
            return flow { throw failure }
        }

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> {
            val failure = settling ?: return memory.readEntries(ref, fromVersion, toVersion)
            return flow { throw failure }
        }

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            lookup?.let { throw it }
            return memory.findByRequestId(ref, requestId)
        }

        override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? {
            position?.let { throw it }
            return memory.positionOf(ref, version)
        }
    }

    private val refused get() = IOException("refused")

    /** Where the log is asked for something no caller can cancel, so a cancellation there is the backend's own. */
    private val settlingSites = listOf(
        Site("an append, alone") { failure ->
            log.appending = { throw failure }
            add("a")
        },
        Site("an append, in a batch") { failure ->
            log.appending = { throw failure }
            addBoth()
        },
        Site("the read that settles an append, alone") { failure ->
            log.appending = { throw refused }
            log.settling = failure
            add("a")
        },
        Site("the read that settles an append, in a batch") { failure ->
            log.appending = { throw refused }
            log.settling = failure
            addBoth()
        },
        Site("the lookup after a conflict, alone") { failure ->
            log.appending = { AppendOutcome.Conflict.of(1) }
            log.lookup = failure
            add("a")
        },
        Site("the lookup after a conflict, in a batch") { failure ->
            log.appending = { AppendOutcome.Conflict.of(1) }
            log.lookup = failure
            addBoth()
        },
        Site("the cause of an unwritable stream, alone") { failure ->
            log.appending = { AppendOutcome.Unwritable.of(failure) }
            add("a")
        },
        Site("the cause of an unwritable stream, in a batch") { failure ->
            log.appending = { AppendOutcome.Unwritable.of(failure) }
            addBoth()
        },
        Site("the lookup after an unwritable stream, alone") { failure ->
            log.appending = { AppendOutcome.Unwritable.of(refused) }
            log.lookup = failure
            add("a")
        },
        Site("the lookup after an unwritable stream, in a batch") { failure ->
            log.appending = { AppendOutcome.Unwritable.of(refused) }
            log.lookup = failure
            addBoth()
        },
        Site("the position of an append its log calls a duplicate") { failure ->
            log.appending = { AppendOutcome.AlreadyCommitted.of(it) }
            log.position = failure
            add("a")
        },
        Site("the lookup after a failed decision") { failure ->
            deciding["a"] = refused
            log.lookup = failure
            add("a")
        },
    )

    private val otherSites = listOf(
        Site("what a stream carries, alone") { failure ->
            tracing = failure
            add("a")
        },
        Site("what a stream carries, in a batch") { failure ->
            tracing = failure
            addBoth()
        },
        Site("the load of the state, alone") { failure ->
            log.loading = failure
            add("a")
        },
        Site("the load of the state, in a batch") { failure ->
            log.loading = failure
            addBoth()
        },
        Site("the confirmation of a recent request") { failure ->
            add("a", requestId = "again")
            log.confirming = failure
            add("a", requestId = "again")
        },
        Site("a decision, alone") { failure ->
            deciding["a"] = failure
            add("a")
        },
        Site("a later decision of a batch") { failure ->
            deciding["b"] = failure
            addBoth()
        },
        Site("an after-append action, alone") { failure ->
            following["a"] = failure
            add("a")
        },
        Site("an after-append action, in a batch") { failure ->
            following["a"] = failure
            addBoth()
        },
        Site("a compensation, alone") { failure ->
            deciding["a"] = refused
            undoing["a"] = failure
            add("a")
        },
        Site("a compensation, in a batch") { failure ->
            deciding["b"] = refused
            undoing["b"] = failure
            addBoth()
        },
        Site("a reservation") { failure ->
            reserving = failure
            execute(Reserve("k"))
        },
        Site("an outage of the lookup after a refused stream, in a batch") { failure ->
            log.appending = { AppendOutcome.Rejected.of(refused) }
            log.lookup = StorageUnavailableException("The store is away.", failure)
            addBoth()
        },
        Site("an outage of the lookup after an unwritable stream, in a batch") { failure ->
            log.appending = { AppendOutcome.Unwritable.of(refused) }
            log.lookup = StorageUnavailableException("The store is away.", failure)
            addBoth()
        },
        Site("an outage of the lookup of a command its batch runs alone") { failure ->
            log.lookup = StorageUnavailableException("The store is away.", failure)
            batch(Reserve("k"))
        },
    )

    /** That [result] is the fatal error itself, or the copy a coroutine's boundary makes of what it throws. */
    private fun assertFatal(result: Result<Any>, site: Site) {
        result.exceptionOrNull().assert().describedAs(site.name)
            .isInstanceOf(OutOfMemoryError::class.java).hasMessage(FATAL)
    }

    /** What a command, or each of a batch's, came to: the class of its answer, or of what it failed with. */
    private fun endingOf(result: Result<Any>): String =
        result.fold({ answerOf(it) }) { "threw ${it.javaClass.name}" }

    private fun answerOf(answer: Any?): String = when (answer) {
        is List<*> -> answer.joinToString { answerOf(it) }
        is BatchOutcome.Done -> answerOf(answer.outcome)
        is BatchOutcome.Failed -> "failed with ${answer.failure.javaClass.name}"
        else -> checkNotNull(answer).javaClass.name
    }

    @Test
    fun `a fatal error that caused a failure, or that it suppressed, leaves the kernel itself`() = runTest {
        (settlingSites + otherSites).forEach { site ->
            assertFatal(site.run(IOException("lost", OutOfMemoryError(FATAL))), site)
            assertFatal(site.run(IOException("lost").apply { addSuppressed(OutOfMemoryError(FATAL)) }), site)
        }
    }

    @Test
    fun `a fatal error a backend's cancellation suppressed leaves the kernel itself`() = runTest {
        settlingSites.forEach { site ->
            val cancelled = CancellationException("stopped").apply { addSuppressed(OutOfMemoryError(FATAL)) }
            assertFatal(site.run(cancelled), site)
        }
    }

    @Test
    fun `a stack overflow in a failure, and what caused a cancellation, change nothing of how a command ends`() =
        runTest {
            (settlingSites + otherSites).forEach { site ->
                endingOf(site.run(IOException("lost", StackOverflowError("nested"))))
                    .assert().describedAs(site.name).isEqualTo(endingOf(site.run(IOException("lost"))))
                    .doesNotContain("OutOfMemoryError")
            }
            settlingSites.forEach { site ->
                val caused = CancellationException("stopped").apply { initCause(OutOfMemoryError("The parent's.")) }
                endingOf(site.run(caused))
                    .assert().describedAs(site.name).isEqualTo(endingOf(site.run(CancellationException("stopped"))))
                    .doesNotContain("OutOfMemoryError")
            }
        }

    @Test
    fun `nothing is compensated for a fatal error in what the log answered, nor for the others of its batch`() =
        runTest {
            val wrapped = IOException("lost", OutOfMemoryError(FATAL))
            listOf<(EventStreamRecord) -> AppendOutcome>({ throw wrapped }, { AppendOutcome.Unwritable.of(wrapped) })
                .forEach { answer ->
                    val scene = Scene()
                    scene.create()
                    scene.log.appending = answer
                    runCatching { scene.add("a") }.isFailure.assert().isTrue()
                    runCatching { scene.addBoth() }.isFailure.assert().isTrue()
                    scene.undone.assert().isEmpty()
                }
            val scene = Scene()
            scene.create()
            scene.deciding["b"] = wrapped
            runCatching { scene.addBoth() }.isFailure.assert().isTrue()
            // The attempt that met it undoes its own; the batch it abandons is the node's, which is going down.
            scene.undone.assert().containsExactly("b")
        }

    private companion object {
        const val FATAL = "not really"
    }
}
