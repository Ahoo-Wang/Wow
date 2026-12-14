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

package me.ahoo.wow.runtime.access

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.AccessStamped.Cause
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * The access walks: each type's history stamped with its aggregates' current attributes, where no commit did.
 */
class AccessWalkingTest : AccessWalkingFixtures() {
    private fun heads(
        log: InMemoryEventLog
    ) = runBlocking { (0 until log.partitions).associateWith { log.head(it) ?: 0L } }

    @Test
    fun `a walk stamps each aggregate's whole history with its current attributes, a page at a time, and completes`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val ids = listOf("d-1", "d-2", "d-3")
            unstamped(log, ids, "sales", "legal")
            val walking = walking(log)
            walking.maintain().assert().isFalse()
            ids.forEach { history(log, it).assert().containsExactly(access("legal"), access("legal")) }
            // One aggregate to learn the pace from, then a page of two, then the empty page after a full one.
            val walk = AccessWalk(AccessSchema.of(model), heads(log), log.aggregates(type, null, 3).next, 3, true)
            log.walk(type).assert().isEqualTo(walk)
            walking.walks().assert().isEqualTo(mapOf(type to walk))
            observed.filterIsInstance<ObservedEvent.AccessWalked>().map { it.aggregates }.assert().containsExactly(
                1,
                2,
                0
            )
            observed.filterIsInstance<ObservedEvent.AccessStamped>().filter { it.cause == Cause.WALK }.sumOf { it.streams }
                .assert().isEqualTo(6)
            // A completed walk is not walked again.
            walking.maintain().assert().isFalse()
            observed.filterIsInstance<ObservedEvent.AccessWalked>().assert().hasSize(3)
        }

    @Test
    fun `a walk should rewrite each page's snapshots through one page of its snapshots`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        unstamped(log, listOf("d-1", "d-2", "d-3"), "sales")
        val pages = ArrayList<List<String>>()
        val snapshots = object : AccessSnapshots {
            override suspend fun rewrite(ref: AggregateRef, streams: List<EventStreamRecord>, state: CachedState) =
                error("A walk rewrites the snapshot of ${ref.id} through its page")

            override suspend fun page(type: AggregateType, walk: suspend (AccessSnapshots) -> Unit) {
                val page = ArrayList<String>()
                walk(AccessSnapshots { ref, _, _ -> page += ref.id })
                pages += page
            }
        }
        val walking = AccessWalking(
            "office",
            LeaseGroup.of("service", "office"),
            "n-1",
            listOf(model),
            Kernel(log),
            { log },
            InMemoryLeaseStore(),
            options,
            snapshots,
            time = walkTime,
        )
        walking.maintain().assert().isFalse()
        // The page of one to learn the pace from, the page of two, then the empty page after a full one.
        pages.assert().containsExactly(listOf("d-1"), listOf("d-2", "d-3"), emptyList())
    }

    @Test
    fun `a walk resumes after the page its log records`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        unstamped(log, listOf("d-1", "d-2", "d-3", "d-4"), "sales")
        // Another node walked the first page, then stopped.
        val first = log.aggregates(type, null, 2)
        log.claim(type, AccessWalk(AccessSchema.of(model), heads(log), first.next, walked = 2), expected = null)
        walking(log).maintain()
        val (walked, left) = listOf("d-1", "d-2", "d-3", "d-4").partition { id -> first.refs.any { it.id == id } }
        walked.forEach { history(log, it).assert().containsExactly(null) }
        left.forEach { history(log, it).assert().containsExactly(access("sales")) }
        log.walk(type)!!.walked.assert().isEqualTo(4)
    }

    @Test
    fun `another schema's walk stays while a node of it is left, then this node's schema is claimed`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            unstamped(log, listOf("d-1"), "sales")
            val older = "department:integer"
            log.claim(type, AccessWalk(older, heads(log), completed = true), expected = null)
            val members = "office#access"
            val served = setOf("document@${AccessSchema.hashOf(older)}")
            leases.heartbeat("service", "n-0", "n-0", 30.seconds, served, members)
            val walking = walking(log, leases)
            walking.maintain()
            log.walk(type)!!.schema.assert().isEqualTo(older)
            history(log, "d-1").assert().containsExactly(null)
            // The walk this node read is the other schema's, completed; its own has not started.
            walking.walks().getValue(type).completed.assert().isTrue()
            walking.ownWalk(type).assert().isNull()
            walking.pending(type).assert().isTrue()

            leases.leave("service", "n-0", members)
            walking.maintain()
            log.walk(type)!!.let {
                it.schema.assert().isEqualTo(AccessSchema.of(model))
                it.completed.assert().isTrue()
                walking.ownWalk(type).assert().isEqualTo(it)
                walking.pending(type).assert().isFalse()
            }
            history(log, "d-1").assert().containsExactly(access("sales"))
        }

    @Test
    fun `the follower stamps a stream without attributes after the walk's heads, and leaves one before them`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            unstamped(log, listOf("d-1"), "sales")
            // Claimed up to the heads, not walked yet.
            log.claim(type, AccessWalk(AccessSchema.of(model), heads(log)), expected = null)
            val walking = walking(log)
            // A node of an earlier version, still running, writes after them.
            unstamped(log, listOf("d-2"), "hr", "legal")
            val stamping = AccessStamping("office", listOf(model), Kernel(log), { log }, options, walking, observer)
            listOf("d-1", "d-2").forEach { id ->
                log.readEntries(type.ref("tenant", id)).toList().forEach {
                    stamping.subscription.handle(stamping.subscription.decoder.decode(it.stream, it.position, null))
                }
            }
            history(log, "d-1").assert().containsExactly(null)
            history(log, "d-2").assert().containsExactly(access("legal"), access("legal"))
            // Its whole history at its first stream, once.
            observed.filterIsInstance<ObservedEvent.AccessStamped>().map { it.cause to it.streams }
                .assert().containsExactly(Cause.CATCH_UP to 2)
        }

    @Test
    fun `before any walk is claimed, a stream without attributes is left to the first claim's`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        unstamped(log, listOf("d-1"), "sales")
        val walking = walking(log)
        val position = log.readEntries(type.ref("tenant", "d-1")).toList().single().position
        walking.covers(type, position).assert().isTrue()
        walking.maintain()
        walking.covers(type, position).assert().isTrue()
        history(log, "d-1").assert().containsExactly(access("sales"))
    }

    @Test
    fun `a type without a store of its history is not claimed, and the first run due after its first append claims it`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val walking = walking(log)
            walking.maintain().assert().isFalse()
            log.holds(type).assert().isFalse()
            log.walk(type).assert().isNull()
            walking.walks().assert().isEmpty()
            // A writer that told the log no schema (an import, an earlier version) writes the type's first stream: the
            // creation records no walk, and the next run due, the third, claims one with heads that reach it.
            unstamped(log, listOf("d-1"), "sales")
            walking.maintain().assert().isFalse()
            log.walk(type).assert().isNull()
            walking.maintain().assert().isFalse()
            log.walk(type)!!.let {
                it.completed.assert().isTrue()
                it.walked.assert().isEqualTo(1)
            }
            history(log, "d-1").assert().containsExactly(access("sales"))
        }

    @Test
    fun `a log that keeps no walks has none, and its streams are no walk's`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        unstamped(log, listOf("d-1"), "sales")
        val plain = object : EventLog by log {}
        val walking = walkingOf(plain)
        walking.maintain().assert().isFalse()
        walking.walks().assert().isEmpty()
        val position = log.readEntries(type.ref("tenant", "d-1")).toList().single().position
        walking.covers(type, position).assert().isFalse()
        walking.stampCurrent(model, type.ref("tenant", "d-1"), Cause.CATCH_UP).assert().isNull()
        walking.stop()
    }

    @Test
    fun `the follower reads a walk once, none claimed below the head it read, one claimed elsewhere by its heads`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            unstamped(log, listOf("d-1"), "sales")
            val position = log.readEntries(type.ref("tenant", "d-1")).toList().single().position
            val walking = walking(log)
            walking.covers(type, null).assert().isFalse()
            walking.covers(type, position).assert().isTrue()
            // Known to be below the head read before no walk was found.
            walking.covers(type, position).assert().isTrue()
            // A stream beyond the read head when no walk is claimed is not covered yet.
            walking.covers(type, position.copy(sequence = position.sequence + 1)).assert().isFalse()
            // Claimed by another node before this stream: the follower's to stamp.
            log.claim(type, AccessWalk(AccessSchema.of(model), mapOf(position.partition to 0L)), expected = null)
            walking(log).covers(type, position).assert().isFalse()
            // An aggregate without a stream has nothing to stamp.
            walking.stampCurrent(model, type.ref("tenant", "none"), Cause.CATCH_UP).assert().isNull()
        }

    @Test
    fun `the follower's line and a claim's heads are the log's frontiers, below which nothing commits later`(): Unit =
        runBlocking {
            val memory = InMemoryEventLog(partitions = 1)
            unstamped(memory, listOf("d-1", "d-2"), "sales")
            val first = memory.readEntries(type.ref("tenant", "d-1")).toList().single().position
            val second = memory.readEntries(type.ref("tenant", "d-2")).toList().single().position
            // Another node's open block holds the sequence of d-2 below the head (MongoDB, #8429): d-2 may commit after
            // the walk passed it, so it is the follower's.
            val log = object : EventLog by memory, AccessWalks by memory {
                override suspend fun frontier(partition: Int): Long = first.sequence
            }
            val walking = walkingOf(log)
            walking.covers(type, second).assert().isFalse()
            walking.covers(type, first).assert().isTrue()
            walking.maintain()
            memory.walk(type)!!.heads.assert().isEqualTo(mapOf(0 to first.sequence))
            walkingOf(log).covers(type, second).assert().isFalse()
            walking.stop()
        }

    @Test
    fun `a log with streams whose frontiers are all 0 claims a walk that is not completed, and walks it`(): Unit =
        runBlocking {
            val memory = InMemoryEventLog(partitions = 1)
            unstamped(memory, listOf("d-1"), "sales")
            // Its first sequence still in flight on another node (MongoDB, #8429): streams above a frontier at 0.
            val log = object : EventLog by memory, AccessWalks by memory {
                override suspend fun frontier(partition: Int): Long = 0L
            }
            val walking = walkingOf(log)
            walking.maintain()
            memory.walk(type)!!.let {
                it.heads.assert().isEqualTo(mapOf(0 to 0L))
                it.walked.assert().isEqualTo(1)
            }
            history(memory, "d-1").assert().containsExactly(access("sales"))
            walking.stop()
        }

    @Test
    fun `an empty held store claims its walk completed immediately`(): Unit = runBlocking {
        val log = InMemoryEventLog()
        var recorded: AccessWalk? = null
        val emptyHeld = object : EventLog by log, AccessWalks by log {
            override suspend fun holds(type: AggregateType): Boolean = true

            override suspend fun walk(type: AggregateType): AccessWalk? = recorded

            override suspend fun claim(type: AggregateType, walk: AccessWalk, expected: String?): Boolean {
                if (recorded?.schema != expected) return false
                recorded = walk
                return true
            }
        }
        val walking = walkingOf(emptyHeld)
        walking.maintain().assert().isFalse()
        walking.pending(type).assert().isFalse()
        recorded!!.let {
            it.completed.assert().isTrue()
            it.walked.assert().isEqualTo(0L)
        }
    }

    enum class Tier { GOLD }

    class Shelf(val id: String) {
        var tier: Tier? = null
        var open: Boolean = false
        var size: Int = 0
        val keepers: MutableList<String> = ArrayList()
    }

    @Test
    fun `an access schema names each attribute with the kind of its stored values, in name order`() {
        val shelf = aggregate<Shelf>("office", "shelf") {
            initial { Shelf(it.id) }
            access(AccessAttribute.single<Shelf, Tier>("tier", Tier::class.java)) { it.tier }
            access(AccessAttribute.single<Shelf, Boolean>("open", Boolean::class.javaObjectType)) { it.open }
            access(AccessAttribute.single<Shelf, Int>("size", Int::class.javaObjectType)) { it.size }
            access(AccessAttribute.multiple<Shelf, String>("keepers", String::class.java)) { it.keepers }
        }
        val schema = AccessSchema.of(shelf)
        schema.assert().isEqualTo("keepers:string[],open:boolean,size:integer,tier:enum")
        AccessSchema.hashOf(schema).assert().hasSize(16).isEqualTo(AccessSchema.hashOf(schema))
        AccessSchema.of(aggregate<Shelf>("office", "bare") { initial { Shelf(it.id) } }).assert().isEmpty()
    }

    @Test
    fun `a walk stamps the other stores of a type's history too, a store of another context's type not`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            unstamped(log, listOf("d-1"), "sales", "legal")
            val stamped = ArrayList<Triple<AggregateRef, Map<String, Any?>, Int>>()
            val index = object : AccessStamps {
                override suspend fun stamp(
                    ref: AggregateRef,
                    access: Map<String, Any?>,
                    asOf: Int,
                    from: Int,
                    until: Int,
                ): Int {
                    stamped += Triple(ref, access, asOf)
                    return until - from
                }
            }
            val walking = walking(log)
            walking.target(type, index)
            walking.target(AggregateType("hr", "document"), index)
            walking.maintain()
            stamped.assert().containsExactly(Triple(type.ref("tenant", "d-1"), access("legal"), 2))
        }

    @Test
    fun `a walk batches a page's target stamps through stampAll instead of stamping one aggregate at a time`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            unstamped(log, listOf("d-1", "d-2", "d-3", "d-4"), "sales", "legal")
            val batches = ArrayList<List<AccessStamp>>()
            var singleCalls = 0
            val index = object : AccessStamps {
                override suspend fun stamp(
                    ref: AggregateRef,
                    access: Map<String, Any?>,
                    asOf: Int,
                    from: Int,
                    until: Int,
                ): Int {
                    singleCalls++
                    return until - from
                }

                override suspend fun stampAll(stamps: List<AccessStamp>): Int {
                    batches += stamps
                    return stamps.sumOf { it.until - it.from }
                }
            }
            val walking = walkingOf(
                log,
                options = AccessStampOptions(
                    walkBatch = 10,
                    walkRate = 1_000_000,
                    interval = 1.seconds,
                    stampBatch = 100
                ),
            )
            walking.target(type, index)
            walking.maintain()

            // First page probes pace with 1 aggregate; second page batches all remaining 3 in one stampAll call.
            singleCalls.assert().isZero()
            batches.size.assert().isEqualTo(2)
            batches[0].size.assert().isEqualTo(1)
            batches[1].size.assert().isEqualTo(3)
            batches.flatten().map { it.ref.id to it.asOf }.assert().containsExactlyInAnyOrder(
                "d-1" to 2,
                "d-2" to 2,
                "d-3" to 2,
                "d-4" to 2,
            )

            // Direct single-aggregate stampCurrent also delegates through stampAllIn.
            walking.stampCurrent(model, type.ref("tenant", "d-1"), ObservedEvent.AccessStamped.Cause.CATCH_UP)
            singleCalls.assert().isZero()
            batches.size.assert().isEqualTo(3)
            batches.last().map { it.ref.id }.assert().containsExactly("d-1")
        }

    @Test
    fun `a failing batched target stamp rethrows systemic failure without advancing the walk`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            unstamped(log, listOf("d-1", "d-2"), "sales")
            val index = object : AccessStamps {
                override suspend fun stamp(
                    ref: AggregateRef,
                    access: Map<String, Any?>,
                    asOf: Int,
                    from: Int,
                    until: Int,
                ): Int = 0

                override suspend fun stampAll(stamps: List<AccessStamp>): Int {
                    throw StorageUnavailableException("search cluster down")
                }
            }
            val walking = walkingOf(
                log,
                options = AccessStampOptions(
                    walkBatch = 10,
                    walkRate = 1_000_000,
                    interval = 1.seconds,
                    stampBatch = 100
                ),
            )
            walking.target(type, index)

            org.junit.jupiter.api.assertThrows<StorageUnavailableException> {
                walking.maintain()
            }
            walking.walks().getValue(type).completed.assert().isFalse()
        }
}
