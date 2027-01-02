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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.id.AggregateIdGenerator
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

/** The ids of the creation commands that name none (decision D191). */
class CreationIdsTest {
    data class Open(val note: String = "")
    data class Touch(val note: String = "")
    data class Opened(val note: String)

    private val type = AggregateType("shop", "order")
    private val model = aggregate<Any>(type.context, type.name) {
        initial { Any() }
        decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.note)) }
        decide<Touch> { _, _ -> Decision.NoOp }
        evolve<Opened> { }
    }

    /** One partition: a caller of another scope then takes the first id drawn ([Claims] has four). */
    private val log = InMemoryEventLog(partitions = 1)
    private var drawn = 0
    private val creations = CreationIds(
        IdGenerators(aggregates = AggregateIdGenerator { "${it.name}-n${++drawn}" }),
        CommittedRequests.of(log),
    )

    private suspend fun committed(requestId: String, id: String, scope: Scope) {
        log.append(
            EventStreamRecord(
                ref = type.ref("t", id),
                version = 1,
                commandId = "c-$requestId",
                requestId = requestId,
                commandType = "shop.order.Open",
                commitTime = 1L,
                events = listOf(EventRecord("shop.order.Opened", 1, "{}")),
                scope = scope,
                appendId = "append-$requestId",
            ),
            null,
        )
    }

    @Test
    fun `a request that committed keeps its id within its scope, any other draws a new one`(): Unit = runBlocking {
        committed("r-1", "o-1", Scope("alice", "s-1"))
        checkNotNull(creations.idOf(type, "t", "r-1", Scope("alice", "s-1"))).assert().isEqualTo("o-1")
        checkNotNull(creations.idOf(type, "t", "r-1", wholeTenant = true)).assert().isEqualTo("o-1")
        drawn.assert().isEqualTo(0)
        checkNotNull(creations.idOf(type, "t", "r-1", Scope("bob", "s-1"))).assert().isEqualTo("order-n1")
        checkNotNull(creations.idOf(type, "t", "r-1", Scope("alice", "s-2"))).assert().isEqualTo("order-n2")
        // An aggregate of its tenant checks the space alone (decision D189).
        checkNotNull(creations.idOf(type, "t", "r-1", Scope("bob", "s-1"), Ownership.TENANT)).assert().isEqualTo("o-1")
        checkNotNull(creations.idOf(type, "t", "r-1", ownership = Ownership.TENANT)).assert().isEqualTo("o-1")
        checkNotNull(creations.idOf(type, "t", "r-2")).assert().isEqualTo("order-n3")
        checkNotNull(creations.idOf(type, "other", "r-1")).assert().isEqualTo("order-n4")
        // With no owner and no tenant level, an owner's stream is another scope's too (#10304).
        checkNotNull(creations.idOf(type, "t", "r-1")).assert().isEqualTo("order-n5")
        committed("r-3", "o-3", Scope(spaceId = "s-1"))
        checkNotNull(creations.idOf(type, "t", "r-3")).assert().isEqualTo("o-3")
    }

    @Test
    fun `a command that names its aggregate is kept, one that names none is given its id`(): Unit = runBlocking {
        val named = Command("c-1", "r-1", type.ref("t", "o-9"), Open())
        checkNotNull(creations.assign(model, named)).assert().isSameAs(named)
        val unnamed = Command("c-2", "r-2", type.unassigned("t"), Open())
        unnamed.ref.isAssigned.assert().isFalse()
        val assigned = checkNotNull(creations.assign(model, unnamed))
        assigned.ref.assert().isEqualTo(type.ref("t", "order-n1"))
        // Marked: another attempt of its request may be given another id (#8545); a named one never is.
        assigned.assigned.assert().isTrue()
        assigned.copyWith(ref = unnamed.ref, assigned = false).assert().isEqualTo(unnamed)
        runCatching { creations.assign(model, Command("c-3", "r-3", type.unassigned("t"), Touch())) }
            .exceptionOrNull()!!.message.assert().contains("names no shop.order to act on")
        runCatching { creations.assign(model, Command("c-4", "r-4", type.unassigned("t"), "unknown")) }
            .exceptionOrNull().assert().isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `a command to an aggregate whose id is its owner's takes its scope's owner, and fails without one`(): Unit =
        runBlocking {
            val basket = aggregate<Any>(type.context, "basket") {
                id(AggregateIdSource.OWNER)
                initial { Any() }
                decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.note)) }
                decide<Touch> { _, _ -> Decision.NoOp }
                evolve<Opened> { }
            }
            val unnamed = Command("c-1", "r-1", basket.type.unassigned("t"), Touch(), scope = Scope("alice", "s-1"))
            val own = checkNotNull(creations.assign(basket, unnamed))
            own.ref.assert().isEqualTo(basket.type.ref("t", "alice"))
            // Every attempt of the request takes the owner's id: not marked.
            own.assigned.assert().isFalse()
            val opening = Command("c-2", "r-2", basket.type.unassigned("t"), Open(), scope = Scope(ownerId = "bob"))
            checkNotNull(creations.assign(basket, opening)).ref.assert().isEqualTo(basket.type.ref("t", "bob"))
            drawn.assert().isEqualTo(0)
            val named = Command("c-3", "r-3", basket.type.ref("t", "carol"), Touch(), scope = Scope(ownerId = "alice"))
            checkNotNull(creations.assign(basket, named)).assert().isSameAs(named)
            runCatching { creations.assign(basket, Command("c-4", "r-4", basket.type.unassigned("t"), Touch())) }
                .exceptionOrNull()!!.message.assert().contains("has no owner to take it from")
        }

    @Test
    fun `a voided request takes no id, nothing drawn or claimed, and is refused with COMMAND_REQUEST_VOIDED`(): Unit =
        runBlocking {
            val claims = Claims()
            claims.log.voidRequest(type.ref("t", "o-1"), "r-1", null)
            val creations = drawing(claims)

            creations.idOf(type, "t", "r-1", Scope("alice", "s-1")).assert().isNull()
            creations.assign(
                model,
                Command("c-1", "r-1", type.ref("t", AggregateRef.UNASSIGNED), Open())
            ).assert().isNull()

            drawn.assert().isEqualTo(0)
            claims.held.assert().isEmpty()
            val refusal = CreationIds.voided("r-1")
            refusal.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
            refusal.message.assert().contains("r-1").contains("new request id")
        }

    /** The ids of [committed], drawn as `<type>-n<count>`. */
    private fun drawing(committed: CommittedRequests) =
        CreationIds(IdGenerators(aggregates = AggregateIdGenerator { "${it.name}-n${++drawn}" }), committed)

    /** A log of four partitions that claims, as MongoDB's: the request's first claim holds. */
    private inner class Claims(val log: InMemoryEventLog = InMemoryEventLog(partitions = PARTITIONS)) :
        CommittedRequests {
        val held = ConcurrentHashMap<String, CreationClaim>()
        val partitionLookups = mutableListOf<Pair<AggregateRef, String>>()
        val typeLookups = mutableListOf<String>()

        override suspend fun find(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestAnswer {
            partitionLookups += ref to requestId
            return RequestAnswer.of(ref, requestId, log.findByRequestId(ref, requestId), sourceAppendId)
        }

        override suspend fun find(
            type: AggregateType,
            tenantId: String,
            requestId: String,
            sourceAppendId: String?,
        ): RequestAnswer {
            typeLookups += requestId
            return RequestAnswer.of(
                type.unassigned(tenantId),
                requestId,
                log.findByRequestId(type, tenantId, requestId),
                sourceAppendId,
            )
        }

        override suspend fun claim(
            type: AggregateType,
            tenantId: String,
            requestId: String,
            claim: CreationClaim,
        ): CreationClaim = held.putIfAbsent("$type/$tenantId/$requestId", claim) ?: claim

        override suspend fun hasCreationClaims(type: AggregateType): Boolean =
            held.keys.any { it.startsWith("$type/") }

        override fun partitions(type: AggregateType): Int = PARTITIONS

        fun partitionOf(ref: AggregateRef): Int = Partitioner.partitionOf(ref, PARTITIONS)
    }

    @Test
    fun `every attempt of a request in its scope takes the id the first claimed, each drawing one`(): Unit =
        runBlocking {
            val claims = Claims()
            val creations = drawing(claims)
            checkNotNull(creations.idOf(type, "t", "r-1", Scope("alice", "s-1"))).assert().isEqualTo("order-n1")
            // A retry while the first attempt is still deciding: nothing committed yet, the claim holds.
            checkNotNull(creations.idOf(type, "t", "r-1", Scope("alice", "s-1"))).assert().isEqualTo("order-n1")
            checkNotNull(creations.idOf(type, "t", "r-1", Scope("alice"))).assert().isEqualTo("order-n1")
            drawn.assert().isEqualTo(3)
            claims.held.values.single().assert().isEqualTo(CreationClaim.of("order-n1", Scope("alice", "s-1")))
            // Another request, tenant or type claims apart.
            checkNotNull(creations.idOf(type, "t", "r-2", Scope("alice", "s-1"))).assert().isEqualTo("order-n4")
            checkNotNull(creations.idOf(type, "other", "r-1", Scope("alice", "s-1"))).assert().isEqualTo("order-n5")
        }

    @Test
    fun `a caller of another scope gets an id of its own, in the partition of the request's aggregate`(): Unit =
        runBlocking {
            val claims = Claims()
            val creations = drawing(claims)
            val claimed = checkNotNull(creations.idOf(type, "t", "r-1", Scope("alice", "s-1")))
            val stranger = checkNotNull(creations.idOf(type, "t", "r-1", Scope("bob", "s-1")))
            stranger.assert().isNotEqualTo(claimed)
            claims.partitionOf(type.ref("t", stranger)).assert().isEqualTo(claims.partitionOf(type.ref("t", claimed)))
            // An aggregate of its tenant checks the space alone (decision D189): the claim answers it.
            checkNotNull(
                creations.idOf(type, "t", "r-1", Scope("bob", "s-1"), Ownership.TENANT)
            ).assert().isEqualTo(claimed)
        }

    @Test
    fun `a caller of another scope reusing a committed request draws in the partition of its aggregate`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = PARTITIONS)
            val claims = Claims(log)
            val creations = drawing(claims)
            log.append(
                EventStreamRecord(
                    ref = type.ref("t", "o-1"),
                    version = 1,
                    commandId = "c-1",
                    requestId = "r-1",
                    commandType = "shop.order.Open",
                    commitTime = 1L,
                    events = listOf(EventRecord("shop.order.Opened", 1, "{}")),
                    scope = Scope("alice", "s-1"),
                    appendId = "append-1",
                ),
                null,
            )
            val stranger = checkNotNull(creations.idOf(type, "t", "r-1", Scope("bob", "s-1")))
            stranger.assert().isNotEqualTo("o-1")
            claims.partitionOf(type.ref("t", stranger)).assert().isEqualTo(claims.partitionOf(type.ref("t", "o-1")))
            claims.held.assert().isEmpty()
        }

    @Test
    fun `a generator that gives no id in the partition of the request's aggregate fails the stranger`(): Unit =
        runBlocking {
            val claims = Claims()
            val elsewhere = generateSequence(1) { it + 1 }.map { "order-$it" }.first {
                claims.partitionOf(type.ref("t", it)) != claims.partitionOf(type.ref("t", "order-0"))
            }
            val creations = CreationIds(
                IdGenerators(aggregates = AggregateIdGenerator { if (drawn++ == 0) "order-0" else elsewhere }),
                claims,
            )
            checkNotNull(creations.idOf(type, "t", "r-1", Scope("alice"))).assert().isEqualTo("order-0")
            assertThrownBy<IllegalStateException> { runBlocking { creations.idOf(type, "t", "r-1", Scope("bob")) } }
                .hasMessageContaining("gave no id in partition")
        }

    @Test
    fun `a generator that aims gives every attempt of a request an id in its slot, uses single-partition lookup, and claims nothing`(): Unit =
        runBlocking {
            val claims = Claims()
            val creations = CreationIds(IdGenerators.DEFAULT, claims)
            val slot = Partitioner.slotOfRequest(type, "t", "r-1")
            val partition = Partitioner.partitionOfRequest(type, "t", "r-1", PARTITIONS)
            val attempts = (1..8).map { checkNotNull(creations.idOf(type, "t", "r-1", Scope("alice", "s-1"))) }
            attempts.toSet().assert().hasSize(8)
            attempts.forEach { id ->
                val ref = type.ref("t", id)
                Partitioner.slotOf(ref).assert().isEqualTo(slot)
                claims.partitionOf(ref).assert().isEqualTo(partition)
                // An id in its request's slot is in its request's partition at every valid count.
                listOf(1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024, 2048, 4096).forEach { count ->
                    Partitioner.partitionOf(ref, count).assert()
                        .describedAs("id $id at P=$count")
                        .isEqualTo(Partitioner.partitionOfRequest(type, "t", "r-1", count))
                }
            }
            // A caller of another scope is aimed there too: the request key meets it, as besides gives it.
            val stranger = checkNotNull(creations.idOf(type, "t", "r-1", Scope("bob")))
            Partitioner.slotOf(type.ref("t", stranger)).assert().isEqualTo(slot)
            claims.partitionOf(type.ref("t", stranger)).assert().isEqualTo(partition)
            claims.held.assert().isEmpty()
            // Every lookup used the single-partition 2-arg path; never the cross-partition 3-arg scatter-gather.
            claims.typeLookups.assert().isEmpty()
            claims.partitionLookups.assert().hasSize(9)
            claims.partitionLookups.forEach { (ref, requestId) ->
                requestId.assert().isEqualTo("r-1")
                Partitioner.slotOf(ref).assert().isEqualTo(slot)
            }
        }

    @Test
    fun `a generator that aims reuses a committed id and refuses a voided request via single-partition lookup`(): Unit =
        runBlocking {
            val claims = Claims()
            val creations = CreationIds(IdGenerators.DEFAULT, claims)
            val aimed = checkNotNull(creations.idOf(type, "t", "r-1", Scope("alice", "s-1")))
            committedIn(claims.log, aimed, Scope("alice", "s-1"))
            checkNotNull(creations.idOf(type, "t", "r-1", Scope("alice", "s-1"))).assert().isEqualTo(aimed)
            claims.typeLookups.assert().isEmpty()
            claims.partitionLookups.assert().hasSize(2)

            claims.log.voidRequest(type.ref("t", aimed), "r-void", null)
            creations.idOf(type, "t", "r-void", Scope("alice", "s-1")).assert().isNull()
            claims.typeLookups.assert().isEmpty()
            claims.partitionLookups.assert().hasSize(3)
        }

    @Test
    fun `a custom generator that only aims at the log's partition count falls back from SLOTS and still uses single-partition lookup`(): Unit =
        runBlocking {
            val claims = Claims()
            val seenCounts = mutableListOf<Int>()
            val smallOnly = object : AggregateIdGenerator {
                override fun next(type: AggregateType): String = error("should not draw")

                override fun nextIn(type: AggregateType, tenantId: String, partition: Int, partitions: Int): String? {
                    seenCounts += partitions
                    return if (partitions <= PARTITIONS) {
                        AggregateIdGenerator.UUID_V7.nextIn(type, tenantId, partition, partitions)
                    } else {
                        null
                    }
                }
            }
            val creations = CreationIds(IdGenerators(aggregates = smallOnly), claims)
            val id = checkNotNull(creations.idOf(type, "t", "r-1", Scope("alice")))
            seenCounts.assert().containsExactly(Partitioner.SLOTS, PARTITIONS)
            claims.partitionOf(type.ref("t", id)).assert()
                .isEqualTo(Partitioner.partitionOfRequest(type, "t", "r-1", PARTITIONS))
            claims.typeLookups.assert().isEmpty()
            claims.partitionLookups.assert().hasSize(1)
            claims.held.assert().isEmpty()
        }

    @Test
    fun `a non-aiming generator at SLOTS partitions asks nextIn once before falling back to type lookup and claim`(): Unit =
        runBlocking {
            var nextInCalls = 0
            val nonAiming = object : AggregateIdGenerator {
                override fun next(type: AggregateType): String = "order-fixed"

                override fun nextIn(type: AggregateType, tenantId: String, partition: Int, partitions: Int): String? {
                    nextInCalls++
                    return null
                }
            }
            val committed = object : CommittedRequests {
                val typeLookups = mutableListOf<String>()
                val partitionLookups = mutableListOf<String>()

                override suspend fun find(
                    ref: AggregateRef,
                    requestId: String,
                    sourceAppendId: String?,
                ): RequestAnswer = RequestAnswer.Free.also { partitionLookups += requestId }

                override suspend fun find(
                    type: AggregateType,
                    tenantId: String,
                    requestId: String,
                    sourceAppendId: String?,
                ): RequestAnswer = RequestAnswer.Free.also { typeLookups += requestId }

                override suspend fun claim(
                    type: AggregateType,
                    tenantId: String,
                    requestId: String,
                    claim: CreationClaim,
                ): CreationClaim = claim

                override suspend fun hasCreationClaims(type: AggregateType): Boolean = false

                override fun partitions(type: AggregateType): Int = Partitioner.SLOTS
            }
            val creations = CreationIds(IdGenerators(aggregates = nonAiming), committed)
            checkNotNull(creations.idOf(type, "t", "r-1")).assert().isEqualTo("order-fixed")
            nextInCalls.assert().isEqualTo(1)
            committed.partitionLookups.assert().isEmpty()
            committed.typeLookups.assert().containsExactly("r-1")
        }

    @Test
    fun `a caller of another scope reusing a committed request is aimed at the partition of its aggregate`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = PARTITIONS)
            val creations = CreationIds(IdGenerators.DEFAULT, Claims(log))
            committedIn(log, "o-1", Scope("alice", "s-1"))
            val stranger = checkNotNull(creations.idOf(type, "t", "r-1", Scope("bob", "s-1")))
            stranger.assert().isNotEqualTo("o-1")
            Partitioner.partitionOf(type.ref("t", stranger), PARTITIONS).assert()
                .isEqualTo(Partitioner.partitionOf(type.ref("t", "o-1"), PARTITIONS))
        }

    private suspend fun committedIn(log: InMemoryEventLog, id: String, scope: Scope) {
        log.append(
            EventStreamRecord(
                ref = type.ref("t", id),
                version = 1,
                commandId = "c-1",
                requestId = "r-1",
                commandType = "shop.order.Open",
                commitTime = 1L,
                events = listOf(EventRecord("shop.order.Opened", 1, "{}")),
                scope = scope,
                appendId = "append-1",
            ),
            null,
        )
    }

    @Test
    fun `the committed requests of each type are its log's, nothing for a type without one`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = PARTITIONS)
        val claim = CreationClaim.of("o-1", Scope("alice"))
        val unserved = AggregateType("elsewhere", "order")
        val committed = CommittedRequests.of { if (it == type) log else null }
        committed.find(type, "t", "r-1").assert().isEqualTo(RequestAnswer.Free)
        committed.find(type.ref("t", "o-1"), "r-1").assert().isEqualTo(RequestAnswer.Free)
        committed.claim(type, "t", "r-1", claim).assert().isSameAs(claim)
        committed.hasCreationClaims(type).assert().isFalse()
        committed.partitions(type).assert().isEqualTo(PARTITIONS)
        committed.find(unserved, "t", "r-1").assert().isEqualTo(RequestAnswer.Free)
        committed.find(unserved.ref("t", "o-1"), "r-1").assert().isEqualTo(RequestAnswer.Free)
        committed.claim(unserved, "t", "r-1", claim).assert().isSameAs(claim)
        committed.hasCreationClaims(unserved).assert().isFalse()
        committed.partitions(unserved).assert().isEqualTo(1)
    }

    @Test
    fun `without committed requests every creation draws a new id`(): Unit = runBlocking {
        CommittedRequests.NONE.find(type, "t", "r-1").assert().isEqualTo(RequestAnswer.Free)
        CommittedRequests.NONE.find(type.ref("t", "o-1"), "r-1").assert().isEqualTo(RequestAnswer.Free)
        val claim = CreationClaim.of("fresh", Scope.NONE)
        CommittedRequests.NONE.claim(type, "t", "r-1", claim).assert().isSameAs(claim)
        CommittedRequests.NONE.hasCreationClaims(type).assert().isFalse()
        CommittedRequests.NONE.partitions(type).assert().isEqualTo(1)
        CommittedRequests.of(InMemoryEventLog(partitions = PARTITIONS)).let { committed ->
            committed.claim(type, "t", "r-1", claim).assert().isSameAs(claim)
            committed.partitions(type).assert().isEqualTo(PARTITIONS)
        }
        CreationIds(IdGenerators(aggregates = AggregateIdGenerator { "fresh" }), CommittedRequests.NONE)
            .idOf(type, "t", "r-1")
            .assert().isEqualTo("fresh")
    }

    @Test
    fun `an id a generator gives that admission refuses as an id should fail the creation, drawn or aimed`(): Unit =
        runBlocking {
            // #6594: no aggregate is created that no route by its id reaches; the generator's defect, not the sender's.
            val drawing = CreationIds(
                IdGenerators(aggregates = AggregateIdGenerator { "o/1" }),
                CommittedRequests.of(log),
            )
            val aiming = CreationIds(
                IdGenerators(
                    aggregates = object : AggregateIdGenerator {
                        override fun next(type: AggregateType): String = "o-1"

                        override fun nextIn(type: AggregateType, tenantId: String, partition: Int, partitions: Int) =
                            "o;1"
                    },
                ),
                CommittedRequests.of(log),
            )
            assertThrownBy<IllegalStateException> { runBlocking { drawing.idOf(type, "t", "r-1") } }
                .hasMessage(
                    "The id generator of shop.order gave an id admission refuses: The aggregate id 'o/1' holds '/', " +
                        "which a gateway's path check refuses in a path, so no route by its id would reach it: an " +
                        "aggregate id holds no '/', ';' or '\\'.",
                )
            assertThrownBy<IllegalStateException> { runBlocking { aiming.idOf(type, "t", "r-1") } }
                .hasMessageContaining("'o;1'")
            // Beside a request of another scope, drawn or aimed alike.
            committed("r-2", "o-2", Scope("alice"))
            assertThrownBy<IllegalStateException> { runBlocking { drawing.idOf(type, "t", "r-2", Scope("bob")) } }
                .hasMessageContaining("'o/1'")
            assertThrownBy<IllegalStateException> { runBlocking { aiming.idOf(type, "t", "r-2", Scope("bob")) } }
                .hasMessageContaining("'o;1'")
        }

    /**
     * A partition-keyed log like MongoDB: `findByRequestId(ref, ...)` sees only [ref]'s partition, while
     * `findByRequestId(type, ...)` searches all partitions, and `claimCreation` stores durable per-type claims.
     */
    private fun partitionScopedLog(): PartitionScopedLog = PartitionScopedLog()

    private inner class PartitionScopedLog {
        private val perPartition = List(PARTITIONS) { InMemoryEventLog(partitions = 1) }
        val claims = ConcurrentHashMap<Triple<AggregateType, String, String>, CreationClaim>()
        val partitionLookups = AtomicInteger()
        val typeLookups = AtomicInteger()
        val hasClaimsChecks = AtomicInteger()

        private fun partitionOf(ref: AggregateRef): Int = Partitioner.partitionOf(ref, PARTITIONS)

        val log: EventLog = object : EventLog by perPartition[0] {
            override val partitions: Int get() = PARTITIONS

            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?) =
                perPartition[partitionOf(stream.ref)].append(stream, transport)

            override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
                partitionLookups.incrementAndGet()
                return perPartition[partitionOf(ref)].findByRequestId(ref, requestId)
            }

            override suspend fun findByRequestId(
                type: AggregateType,
                tenantId: String,
                requestId: String,
            ): RequestLookup? {
                typeLookups.incrementAndGet()
                return perPartition.firstNotNullOfOrNull { it.findByRequestId(type, tenantId, requestId) }
            }

            override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?) =
                perPartition[partitionOf(ref)].voidRequest(ref, requestId, sourceAppendId)

            override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean =
                one.type == other.type && one.tenantId == other.tenantId && partitionOf(one) == partitionOf(other)

            override suspend fun claimCreation(
                type: AggregateType,
                tenantId: String,
                requestId: String,
                claim: CreationClaim,
            ): CreationClaim = claims.putIfAbsent(Triple(type, tenantId, requestId), claim) ?: claim

            override suspend fun hasCreationClaims(type: AggregateType): Boolean {
                hasClaimsChecks.incrementAndGet()
                return claims.keys.any { it.first == type }
            }
        }
    }

    private fun idOutsideAimedPartition(requestId: String, prefix: String): String {
        val aimedPartition = Partitioner.partitionOfRequest(type, "t", requestId, PARTITIONS)
        return generateSequence(1) { it + 1 }.map { "$prefix-$it" }
            .first { Partitioner.partitionOf(type.ref("t", it), PARTITIONS) != aimedPartition }
    }

    private suspend fun appendOpen(target: EventLog, id: String, requestId: String, commitTime: Long) {
        target.append(
            EventStreamRecord(
                ref = type.ref("t", id),
                version = 1,
                commandId = "c-$requestId",
                requestId = requestId,
                commandType = "shop.order.Open",
                commitTime = commitTime,
                events = listOf(EventRecord("shop.order.Opened", 1, "{}")),
                scope = Scope("alice"),
                appendId = "a-$requestId",
            ),
            null,
        )
    }

    @Test
    fun `switching from a non-aiming generator to an aiming one falls back to cross-partition lookup and claims when claims exist`(): Unit =
        runBlocking {
            val store = partitionScopedLog()
            val committedId = idOutsideAimedPartition("req-committed", "cosid-committed")
            val pendingId = idOutsideAimedPartition("req-pending", "cosid-pending")
            val sagaId = idOutsideAimedPartition("wow:saga:order:1", "cosid-saga")
            val voidedId = idOutsideAimedPartition("req-voided", "cosid-voided")
            val queued = ArrayDeque(listOf(committedId, pendingId, sagaId))
            val nonAiming = CreationIds(
                IdGenerators(aggregates = AggregateIdGenerator { queued.removeFirst() }),
                CommittedRequests.of(store.log),
            )

            // 1. Committed under non-aiming generator (CosId).
            checkNotNull(nonAiming.idOf(type, "t", "req-committed", Scope("alice"))).assert().isEqualTo(committedId)
            appendOpen(store.log, committedId, "req-committed", 1L)
            // 2. Claimed but uncommitted under non-aiming generator.
            checkNotNull(nonAiming.idOf(type, "t", "req-pending", Scope("alice"))).assert().isEqualTo(pendingId)
            // 3. Saga-derived creation committed under non-aiming generator.
            checkNotNull(nonAiming.idOf(type, "t", "wow:saga:order:1", Scope("alice"))).assert().isEqualTo(sagaId)
            appendOpen(store.log, sagaId, "wow:saga:order:1", 2L)
            // 4. Voided request in a non-aimed partition.
            store.log.voidRequest(type.ref("t", voidedId), "req-voided", null)

            // Full-stop switch to UUIDv7 (aiming generator): fresh CreationIds instance.
            store.partitionLookups.set(0)
            store.typeLookups.set(0)
            store.hasClaimsChecks.set(0)
            val aimed = CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(store.log))

            checkNotNull(aimed.idOf(type, "t", "req-committed", Scope("alice"))).assert().isEqualTo(committedId)
            checkNotNull(aimed.idOf(type, "t", "req-pending", Scope("alice"))).assert().isEqualTo(pendingId)
            checkNotNull(aimed.idOf(type, "t", "wow:saga:order:1", Scope("alice"))).assert().isEqualTo(sagaId)
            aimed.idOf(type, "t", "req-voided", Scope("alice")).assert().isNull()

            // hasCreationClaims is checked once per node per type and cached.
            store.hasClaimsChecks.get().assert().isEqualTo(1)
            store.partitionLookups.get().assert().isEqualTo(0)
            store.typeLookups.get().assert().isEqualTo(4)

            // 5. Never-claimed type on the same node still checks only 1 partition and writes no claim.
            val freshType = AggregateType("shop", "invoice")
            store.partitionLookups.set(0)
            store.typeLookups.set(0)
            val firstFresh = checkNotNull(aimed.idOf(freshType, "t", "inv-1", Scope("alice")))
            val secondFresh = checkNotNull(aimed.idOf(freshType, "t", "inv-2", Scope("alice")))
            firstFresh.assert().isNotEqualTo(secondFresh)
            store.partitionLookups.get().assert().isEqualTo(2)
            store.typeLookups.get().assert().isEqualTo(0)
            store.claims.keys.none { it.first == freshType }.assert().isTrue()
            store.hasClaimsChecks.get().assert().isEqualTo(2)
        }

    @Test
    fun `two aiming nodes with stale negative cache still meet at the same partition and refresh after ttl`(): Unit =
        runBlocking {
            val store = partitionScopedLog()
            val now = AtomicLong(1_000_000_000L)
            val ttl = 30.seconds

            // Node A warms a negative cache while no claims exist.
            val nodeA = CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(store.log), ttl, now::get)
            val warmupId = checkNotNull(nodeA.idOf(type, "t", "req-warmup", Scope("alice")))
            appendOpen(store.log, warmupId, "req-warmup", 1L)
            store.hasClaimsChecks.get().assert().isEqualTo(1)

            // A non-aiming canary writes a claim and commits outside the aimed partition, then exits.
            val canaryId = idOutsideAimedPartition("req-canary", "cosid-canary")
            val canary = CreationIds(
                IdGenerators(aggregates = AggregateIdGenerator { canaryId }),
                CommittedRequests.of(store.log),
            )
            checkNotNull(canary.idOf(type, "t", "req-canary", Scope("alice"))).assert().isEqualTo(canaryId)
            appendOpen(store.log, canaryId, "req-canary", 2L)

            // Node B starts on UUIDv7 and observes hasCreationClaims = true.
            val nodeB = CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(store.log), ttl, now::get)

            // Fresh request R1 on Node B (fallback mode) claims an ID aimed at R1's partition.
            val r1Id = checkNotNull(nodeB.idOf(type, "t", "req-fresh-1", Scope("alice")))
            Partitioner.partitionOf(type.ref("t", r1Id), PARTITIONS).assert()
                .isEqualTo(Partitioner.partitionOfRequest(type, "t", "req-fresh-1", PARTITIONS))
            appendOpen(store.log, r1Id, "req-fresh-1", 3L)

            // Retrying R1 on stale Node A (still caching false) checks R1's aimed partition and finds R1.
            checkNotNull(nodeA.idOf(type, "t", "req-fresh-1", Scope("alice"))).assert().isEqualTo(r1Id)

            // Reverse order: fresh request R2 on stale Node A, retried on Node B, resolves to the same aggregate.
            val r2Id = checkNotNull(nodeA.idOf(type, "t", "req-fresh-2", Scope("alice")))
            appendOpen(store.log, r2Id, "req-fresh-2", 4L)
            checkNotNull(nodeB.idOf(type, "t", "req-fresh-2", Scope("alice"))).assert().isEqualTo(r2Id)

            // Once the negative cache TTL elapses, Node A refreshes to true permanently and resolves the canary request.
            now.addAndGet(ttl.inWholeNanoseconds)
            checkNotNull(nodeA.idOf(type, "t", "req-canary", Scope("alice"))).assert().isEqualTo(canaryId)
            val checksAfterRefresh = store.hasClaimsChecks.get()
            now.addAndGet(ttl.inWholeNanoseconds * 10)
            checkNotNull(nodeA.idOf(type, "t", "req-canary", Scope("alice"))).assert().isEqualTo(canaryId)
            store.hasClaimsChecks.get().assert().isEqualTo(checksAfterRefresh)
        }

    private companion object {
        const val PARTITIONS = 4
    }
}
