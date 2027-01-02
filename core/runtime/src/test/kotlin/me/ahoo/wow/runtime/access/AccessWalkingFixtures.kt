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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * A document type with a department attribute, its history appended without attributes, and the walks over it: what
 * the access walks' tests share, each test with its own.
 */
abstract class AccessWalkingFixtures {
    class Document(val id: String) {
        var department: String? = null
    }

    data class Move(val department: String)

    data class Moved(val department: String)

    protected val department = AccessAttribute.single<Document, String>("department", String::class.java)
    protected val model = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        access(department) { it.department }
    }
    protected val type = model.type
    protected val options = AccessStampOptions(walkBatch = 2, walkRate = 1_000_000, interval = 1.seconds)

    /**
     * The walks' clock (#8489): it moves only when the test moves it, so the deadline [AccessStampOptions.interval] on
     * passes where the test says, never because a loaded machine was slow. A test whose pace or lease needs time
     * to pass gives its walk a clock of its own.
     */
    protected val walkTime = TestTimeSource()
    protected val observed = ArrayList<ObservedEvent>()
    protected val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            observed += event
        }
    }

    /**
     * A scope that runs nothing launched in it: a node entered in it keeps no membership timer, so a test that drives
     * the runs by hand has the one heartbeat of its enter.
     */
    protected val noHeartbeats: CoroutineScope = CoroutineScope(Job().apply { cancel() })

    protected fun access(department: String) = AccessValues.ofStream(mapOf("department" to department), Scope("alice"))

    /** Appends to [log] the streams of [ids], each moved to [departments] in turn, without attributes. */
    protected fun unstamped(log: EventLog, ids: List<String>, vararg departments: String) = runBlocking {
        val written = InMemoryEventLog()
        val kernel = Kernel(written)
        ids.forEach { id ->
            val ref = type.ref("tenant", id)
            departments.forEachIndexed { index, moved ->
                kernel.execute(model, Command("c-$id-$index", "r-$id-$index", ref, Move(moved), scope = Scope("alice")))
            }
            written.read(ref).toList().forEach { log.append(it.copyWith(access = null)) }
        }
    }

    protected fun history(log: EventLog, id: String) =
        runBlocking { log.read(type.ref("tenant", id)).toList().map { it.access } }

    protected fun walking(log: InMemoryEventLog, leases: InMemoryLeaseStore = InMemoryLeaseStore()) = accessWalkingWithMembership(
        "office",
        LeaseGroup.of("service", "office"),
        "n-1",
        listOf(model),
        Kernel(log),
        { log },
        leases,
        options,
        observer = observer,
        time = walkTime,
    )

    protected fun walkingOf(
        log: EventLog,
        leases: LeaseStore = InMemoryLeaseStore(),
        options: AccessStampOptions = this.options,
        time: TimeSource = walkTime,
    ) = accessWalkingWithMembership(
        "office",
        LeaseGroup.of("service", "office"),
        "n-1",
        listOf(model),
        Kernel(log),
        { log },
        leases,
        options,
        observer = observer,
        time = time,
    )

    /**
     * Test double base over [log] whose [accessWalks] forwards every [AccessWalks] method to overridable methods here,
     * and whose [afterClaim] constructs a [ClaimedLog] backed by `this` so overrides of [read], [positionOf], [walk],
     * and [aggregates] are always observed inside `afterClaim`.
     */
    protected open class WalkLog(val log: EventLog) : EventLog by log {
        protected val delegateWalks: AccessWalks get() = checkNotNull(log.accessWalks)

        open suspend fun stamp(stamp: AccessStamp): Int = delegateWalks.stamp(stamp)

        open suspend fun stampAll(stamps: List<AccessStamp>): Int = delegateWalks.stampAll(stamps)

        open suspend fun holds(type: AggregateType): Boolean = delegateWalks.holds(type)

        open suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
            delegateWalks.aggregates(type, after, limit)

        open suspend fun walk(type: AggregateType): AccessWalk? = delegateWalks.walk(type)

        open suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean =
            delegateWalks.replace(type, before, after)

        open fun serve(schemas: Map<AggregateType, String>) = delegateWalks.serve(schemas)

        open suspend fun <T> afterClaim(type: AggregateType, block: suspend (ClaimedLog) -> T): T =
            block(ClaimedLog.of(this, accessWalks, type, walk(type)))

        override val accessWalks: AccessWalks = object : AccessWalks {
            override suspend fun stamp(stamp: AccessStamp): Int = this@WalkLog.stamp(stamp)

            override suspend fun stampAll(stamps: List<AccessStamp>): Int = this@WalkLog.stampAll(stamps)

            override suspend fun holds(type: AggregateType): Boolean = this@WalkLog.holds(type)

            override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
                this@WalkLog.aggregates(type, after, limit)

            override suspend fun walk(type: AggregateType): AccessWalk? = this@WalkLog.walk(type)

            override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean =
                this@WalkLog.replace(type, before, after)

            override fun serve(schemas: Map<AggregateType, String>) = this@WalkLog.serve(schemas)

            override suspend fun <T> afterClaim(type: AggregateType, block: suspend (ClaimedLog) -> T): T =
                this@WalkLog.afterClaim(type, block)
        }
    }

    /** [log], recording the reads and stamps the walk makes, in order, by aggregate id. */
    protected class Recording(log: InMemoryEventLog) : WalkLog(log) {
        val calls = CopyOnWriteArrayList<String>()

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
            calls += "read ${ref.id}"
            return log.read(ref, fromVersion, toVersion)
        }

        override suspend fun stamp(stamp: AccessStamp): Int {
            calls += "stamp ${stamp.ref.id}"
            return super.stamp(stamp)
        }

        override suspend fun stampAll(stamps: List<AccessStamp>): Int {
            calls += "stampAll"
            return super.stampAll(stamps)
        }
    }
}
