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

package me.ahoo.wow.runtime.admission

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.RetryCheckUnknownException
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.timer.ContextTimerFirer
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.id.AggregateIdGenerator
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A creation that names its source commit and no aggregate: admission looks up what holds its request before it goes
 * anywhere, so a commit or a void of another source is its conflict there and then. Left to the aggregate's lane, a
 * forward that timed out or a log that failed would make a known conflict an unknown outcome, retried until its budget
 * is spent.
 */
class CreationSourceConflictTest {
    data class Reserve(val quantity: Int)
    data class Reserved(val quantity: Int)
    class Item

    private val item = AggregateType("stock", "item")
    private val model = aggregate<Item>(item.context, item.name) {
        initial { Item() }
        decide<Reserve>(Creation.ALLOWED) { _, body -> Decision.events(Reserved(body.quantity)) }
        evolve<Reserved> { }
    }
    private val memory = InMemoryEventLog()

    /** The calls of the log made in an aggregate's lane. */
    private val reached = CopyOnWriteArrayList<String>()

    private fun gone(call: String): Nothing {
        reached += call
        throw IOException("The log is gone.")
    }

    /** The log as a lane finds it: gone since admission read it, so whatever gets there ends unknown. */
    private val lane = object : EventLog by memory {
        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            flow { gone("read") }

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
            gone("readTail")

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
            gone("findByRequestId")

        override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup =
            gone("voidRequest")

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome = gone("append")
    }

    private fun command(ref: AggregateRef, request: String, source: String?, scope: Scope = Scope.NONE) = Command(
        id = "c-$request",
        requestId = request,
        ref = ref,
        body = Reserve(1),
        scope = scope,
        causation = Causation("root-1", "sales.order/$TENANT/o-1@1"),
        sourceAppendId = source,
    )

    private fun creation(request: String, source: String?, scope: Scope = Scope.NONE) =
        command(item.unassigned(TENANT), request, source, scope)

    /** Makes the log hold [request] from [stored]: by a commit on [HELD] in [scope], or [voided]. */
    private suspend fun hold(
        request: String,
        stored: String?,
        voided: Boolean = false,
        scope: Scope = Scope.NONE,
    ) {
        if (voided) {
            memory.voidRequest(item.ref(TENANT, HELD), request, stored)
        } else {
            val target = item.ref(TENANT, "$HELD-${request.hashCode()}")
            Kernel(memory).execute(model, command(target, request, stored, scope))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }
    }

    private suspend fun committedOn(request: String): AggregateRef =
        (memory.findByRequestId(item, TENANT, request) as EventStreamRecord).ref

    private fun SourceCommitConflictException.assertNames(request: String, held: String?, case: String) {
        listOf(requestId, sent, stored).assert().describedAs(case).isEqualTo(listOf(request, SENT, held))
    }

    @Test
    fun `a creation given its id conflicts at the one lookup that finds its request, aimed or drawn`(): Unit =
        runBlocking {
            val drawing = IdGenerators(aggregates = AggregateIdGenerator { "${it.name}-drawn" })
            for ((way, ids) in listOf("aimed" to IdGenerators.DEFAULT, "drawn" to drawing)) {
                for (stored in listOf(STORED, null)) {
                    val request = "r-$way-$stored"
                    hold(request, stored)
                    val reads = AdmissionReads(memory)
                    val creations = CreationIds(ids, CommittedRequests.of(reads))

                    assertThrows<SourceCommitConflictException> { creations.assign(model, creation(request, SENT)) }
                        .assertNames(request, stored, request)
                    reads.lookups.assert().describedAs(request).containsExactly(request)
                    reads.claims.assert().describedAs(request).isEmpty()

                    // Of the same source, or of none, it goes where its request committed, for one lookup as well.
                    for (sent in setOf(stored, null)) {
                        val assigned = checkNotNull(creations.assign(model, creation(request, sent)))
                        assigned.ref.assert().describedAs(request).isEqualTo(committedOn(request))
                        assigned.assigned.assert().describedAs(request).isTrue()
                    }
                    reads.lookups.assert().describedAs(request).hasSize(1 + setOf(stored, null).size)
                }
            }
        }

    /** One way the refusal of a command that names no aggregate is proven, by a lookup admission makes. */
    private class Way(
        val request: String,
        val creation: Creation = Creation.ALLOWED,
        val idFromBody: Boolean = false,
    )

    @Test
    fun `a refusal to prove conflicts at the one lookup that finds its request, on every way to prove it`(): Unit =
        runBlocking {
            val ways = listOf(
                Way("r-readable"),
                Way("r-oversized-" + "x".repeat(OVERSIZED)),
                Way("r-id-in-its-body", idFromBody = true),
                Way("r-creates-nothing", creation = Creation.NONE),
            )
            val refusal = ErrorInfo(FrameworkCodes.COMMAND_INVALID, "It is invalid.")
            for (way in ways) {
                for (stored in listOf(STORED, null)) {
                    for (voided in listOf(false, true)) {
                        val request = "${way.request}-$stored-$voided"
                        hold(request, stored, voided)
                        val reads = AdmissionReads(memory)
                        val proofs = RefusalProofs(CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(reads)))
                        suspend fun prove(source: String?): RefusalProof = proofs.prove(
                            model,
                            "$item.Reserve",
                            creation(request, source),
                            refusal,
                            way.creation,
                            way.idFromBody,
                        )

                        assertThrows<SourceCommitConflictException> {
                            prove(SENT)
                        }.assertNames(request, stored, request)
                        reads.lookups.assert().describedAs(request).containsExactly(request)

                        for (sent in setOf(stored, null)) {
                            val proof = prove(sent)
                            if (voided) {
                                proof.assert().describedAs(request).isInstanceOf(RefusalProof.Known::class.java)
                            } else {
                                (proof as RefusalProof.Routed).command.ref.assert().describedAs(request)
                                    .isEqualTo(committedOn(request))
                            }
                        }
                    }
                }
            }
        }

    /** An id of an aggregate that is not in the partition of [ref]. */
    private fun idOutsideThePartitionOf(ref: AggregateRef): String {
        fun partitionOf(other: AggregateRef) = Partitioner.partitionOf(other, memory.partitions)
        return generateSequence(0) { it + 1 }.map { "i-elsewhere-$it" }
            .first { partitionOf(item.ref(TENANT, it)) != partitionOf(ref) }
    }

    /**
     * A request a stream of another scope holds is given an id of its own in that stream's partition, which a generator
     * may never give. That failure is the generator's, and leaves a refusal unknown; a conflict is known before it.
     */
    @Test
    fun `a request held in another scope conflicts before an id beside it is drawn, assigned or refused`(): Unit =
        runBlocking {
            val refusal = ErrorInfo(FrameworkCodes.COMMAND_INVALID, "It is invalid.")
            for (stored in listOf(STORED, null)) {
                val request = "r-beside-$stored"
                hold(request, stored, scope = Scope("alice"))
                val elsewhere = idOutsideThePartitionOf(committedOn(request))
                val drawn = AtomicInteger()
                val drawing = AggregateIdGenerator {
                    drawn.incrementAndGet()
                    elsewhere
                }
                val reads = AdmissionReads(memory)
                val creations = CreationIds(IdGenerators(aggregates = drawing), CommittedRequests.of(reads))
                val proofs = RefusalProofs(creations)
                fun bobs(source: String?) = creation(request, source, Scope("bob"))
                suspend fun prove(source: String?): RefusalProof =
                    proofs.prove(model, "$item.Reserve", bobs(source), refusal, Creation.ALLOWED)

                assertThrows<SourceCommitConflictException> { creations.assign(model, bobs(SENT)) }
                    .assertNames(request, stored, "assigned $request")
                assertThrows<SourceCommitConflictException> { prove(SENT) }
                    .assertNames(request, stored, "refused $request")
                drawn.get().assert().describedAs(request).isEqualTo(0)
                reads.lookups.assert().describedAs(request).containsExactly(request, request)

                // Of the same source, or of none, there is no conflict to tell: the id is drawn, and none is given.
                assertThrows<IllegalStateException> { creations.assign(model, bobs(stored)) }
                    .message.assert().describedAs(request).contains("gave no id in partition")
                assertThrows<RetryCheckUnknownException> { prove(stored) }
                drawn.get().assert().describedAs(request).isGreaterThan(0)
            }
        }

    private fun timer(name: String) = Timer(
        id = "t-$name",
        owner = item.ref(TENANT, "owner"),
        key = name,
        version = 1,
        partition = 0,
        rule = ScheduleRule.At(0),
        dueAt = 0,
        target = item.unassigned(TENANT),
        commandType = "$item.Reserve",
        body = """{"quantity":1}""",
        sourceRequestId = "req-$name",
        sourceAppendId = SENT,
    )

    @Test
    fun `a timer's creation conflicts before its lane, which could tell nothing, valid or refused`(): Unit =
        runBlocking {
            val refusing = CommandValidator { listOf(Violation.of("quantity", "Rule", "refused")) }
            for (validators in listOf(emptyList<CommandValidator>(), listOf(refusing))) {
                val held = timer("held-${validators.size}")
                hold(held.requestId, STORED)
                val reads = AdmissionReads(memory)
                val coordinator = WaitCoordinator(
                    Executor(Kernel(lane)),
                    WaitRegistry(),
                    SubscriptionDirectory.NONE,
                    { _, _, _ -> },
                    Origin("stock-service", "node-1"),
                )
                val creations = CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(reads))
                val firer = ContextTimerFirer(listOf(model), coordinator, admissionOf(creations, validators))
                try {
                    assertThrows<SourceCommitConflictException> { firer.fire(held) }
                        .assertNames(held.requestId, STORED, held.key)
                    reads.lookups.assert().containsExactly(held.requestId)
                    reached.assert().isEmpty()

                    // One whose request nothing holds does get there, and ends as what its lane could not tell.
                    val free = runCatching { firer.fire(timer("free-${validators.size}")) }.exceptionOrNull()
                    checkNotNull(free).assert().isNotInstanceOf(SourceCommitConflictException::class.java)
                    reached.assert().isNotEmpty()
                    reached.clear()
                } finally {
                    coordinator.join()
                    coordinator.close()
                }
            }
        }

    private companion object {
        const val TENANT = "acme"
        const val HELD = "i-held"

        /** Longer than a request id may be. */
        const val OVERSIZED = 300
        const val SENT = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        const val STORED = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"
    }
}
