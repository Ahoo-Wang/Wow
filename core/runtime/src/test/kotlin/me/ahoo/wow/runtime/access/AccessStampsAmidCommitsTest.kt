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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.sink.SinkSubscription
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import java.util.TreeMap

/**
 * Every copy of an event ends with the attributes of the latest version, also when a commit comes while they are
 * stamped: the log's streams, which `wow.access` follows, and a Sink's index of them, which the Sink's subscription
 * follows, beside the walk of a raised access revision, an operator's retry and the follower's catch-up.
 */
class AccessStampsAmidCommitsTest : AccessWalkingFixtures() {
    /** The document of the fixtures at access revision 2, which derives `sales` as `eng` and `eng` as `sales`. */
    private val raised = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        accessRevision(2)
        access(department) {
            when (it.department) {
                "sales" -> "eng"
                "eng" -> "sales"
                else -> it.department
            }
        }
    }

    /**
     * An index of the streams as a Sink that stamps keeps it: a record whose attributes are not those of the stream
     * before it is written with a stamp of the earlier ones, and a stamp passes over a stream of a later version's.
     */
    private class Index : Sink, AccessStamps {
        private class Held(var access: Map<String, Any?>?, var asOf: Int?)

        private val streams = HashMap<AggregateRef, TreeMap<Int, Held>>()

        /** What comes right before the next stamps of the walk, a retry or a catch-up. */
        val before = Meanwhile()

        /** The aggregates of each write of the walk's, a retry's or a catch-up's stamps, with the version they are of. */
        val stamps = ArrayList<List<String>>()

        override suspend fun write(records: List<StateEventRecord>) = records.forEach { record ->
            val held = streams.getOrPut(record.ref) { TreeMap() }
            held.putIfAbsent(record.version, Held(record.access, record.accessVersion))
            val access = record.access
            if (access != null && record.version > 1 && held[record.version - 1]?.access != access) {
                write(AccessStamp(record.ref, access, checkNotNull(record.accessVersion), 1, record.version))
            }
        }

        override suspend fun stamp(ref: AggregateRef, access: Map<String, Any?>, asOf: Int, from: Int, until: Int): Int =
            stampAll(listOf(AccessStamp(ref, access, asOf, from, until)))

        override suspend fun stampAll(stamps: List<AccessStamp>): Int {
            before.comes()
            this.stamps += stamps.map { "${it.ref.id}@${it.asOf}" }
            return stamps.sumOf(::write)
        }

        private fun write(stamp: AccessStamp): Int = streams[stamp.ref].orEmpty()
            .filter { (version, held) -> version in stamp.from until stamp.until && (held.asOf ?: 0) <= stamp.asOf }
            .onEach { (_, held) ->
                held.access = stamp.access
                held.asOf = stamp.asOf
            }.size

        fun history(ref: AggregateRef) = streams[ref].orEmpty().values.map { it.access }
    }

    /** What another writer does meanwhile, once each. */
    private class Meanwhile {
        private val next = ArrayDeque<suspend () -> Unit>()

        operator fun plusAssign(act: suspend () -> Unit) {
            next += act
        }

        suspend fun comes() {
            next.removeFirstOrNull()?.invoke()
        }
    }

    /** A service at revision [raised] over one [log] and one [index], its subscriptions driven by hand. */
    private inner class Service {
        val log = InMemoryEventLog()
        val index = Index()
        val ledger = InMemoryFailureLedger()

        /** What comes right before the next stamp of the walk, a retry or a catch-up on the log. */
        val beforeLog = Meanwhile()

        /** The streams the walk looked for past the versions it had stamped. */
        val looks = ArrayList<String>()

        /** What comes right before the next look. */
        val beforeLook = Meanwhile()

        private val walked = object : EventLog by log, AccessWalks by log {
            override suspend fun stamp(
                ref: AggregateRef,
                access: Map<String, Any?>,
                asOf: Int,
                from: Int,
                until: Int,
            ): Int {
                beforeLog.comes()
                return log.stamp(ref, access, asOf, from, until)
            }

            override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? {
                beforeLook.comes()
                looks += "${ref.id}@$version"
                return log.positionOf(ref, version)
            }
        }
        private val codec = EventCodec()
        private val kernel = Kernel(log, codec = codec)
        val leases = InMemoryLeaseStore()
        val walking = AccessWalking(
            "office",
            LeaseGroup.of("service", "office"),
            "n-1",
            listOf(raised),
            Kernel(walked, codec = codec),
            { walked },
            leases,
            options,
            observer = observer,
            time = walkTime,
            skips = MaintenanceSkips("office", Work.ACCESS_WALK, { SkipLedger(ledger, 4) }),
        ).also { it.target(type, index) }
        private val stamping = AccessStamping("office", listOf(raised), kernel, { log }, options, walking).subscription
        private val sink = SinkSubscription(
            SINK,
            type,
            index,
            SharedStateReader(SINK, listOf(raised), kernel, codec, SharedStates(codec, mapOf(SINK to setOf(type)))),
            masks = null,
        ).subscription
        private var commands = 0

        /** Commits a move of [id] to [department] as a node of [model] does; the entry the subscriptions read. */
        suspend fun commit(
            id: String,
            department: String,
            model: AggregateModel<*> = raised,
            bare: Boolean = false,
        ): LogEntry {
            val ref = ref(id)
            val written = InMemoryEventLog()
            log.read(ref).toList().forEach { written.append(it) }
            val command = Command("c-${++commands}", "r-$commands", ref, Move(department), scope = Scope("alice"))
            Kernel(written).execute(model, command)
            val stream = written.read(ref).toList().last()
            log.append(if (bare) stream.copyWith(access = null) else stream)
            return log.readEntries(ref).toList().last()
        }

        /** `wow.access` handles [entry] as it read it. */
        suspend fun follow(entry: LogEntry) =
            stamping.handle(stamping.decoder.decode(entry.stream, entry.position, null))

        /** The Sink's subscription handles [entry] as it read it. */
        suspend fun index(entry: LogEntry) = sink.handle(sink.decoder.decode(entry.stream, entry.position, null))

        /** A commit both subscriptions handled. */
        suspend fun followed(id: String, department: String, model: AggregateModel<*> = raised) {
            val entry = commit(id, department, model)
            follow(entry)
            index(entry)
        }

        /** The walk of the model before is completed, with two commits of each of [ids] moved to `sales`. */
        suspend fun walkedBefore(vararg ids: String) {
            ids.forEach { id -> repeat(2) { followed(id, "sales", model) } }
            walkedAs(model)
        }

        /** The walk of [model]'s access schema is completed, before the first stream. */
        suspend fun walkedAs(model: AggregateModel<*>) {
            val walk = AccessWalk(AccessSchema.of(model), mapOf(0 to 0L), completed = true)
            log.claim(type, walk, expected = null).assert().isTrue()
        }

        /** Both copies of [id]'s history hold [departments], the attributes of its streams in turn. */
        fun holds(id: String, vararg departments: String) {
            history(log, id).assert().isEqualTo(departments.map(::access))
            index.history(ref(id)).assert().isEqualTo(departments.map(::access))
        }
    }

    private fun ref(id: String) = type.ref("tenant", id)

    private fun walked() = observed.filterIsInstance<ObservedEvent.AccessWalked>().sumOf { it.aggregates }

    @Test
    fun `a page that no commit came upon stamps each copy once, for one look past each aggregate's version`(): Unit =
        runBlocking {
            val service = Service()
            service.walkedBefore("d-1", "d-2", "d-3")
            service.holds("d-1", "sales", "sales")
            service.walking.maintain().assert().isFalse()
            listOf("d-1", "d-2", "d-3").forEach { service.holds(it, "eng", "eng") }
            service.index.stamps.flatten().assert().containsExactly("d-1@2", "d-2@2", "d-3@2")
            service.looks.assert().containsExactly("d-1@3", "d-2@3", "d-3@3")
            walked().assert().isEqualTo(3)
            // The next commit's change is compared with what the walk stamped.
            service.followed("d-1", "eng")
            service.holds("d-1", "sales", "sales", "sales")
        }

    @Test
    fun `a commit that comes before a page's stamps of the index leaves every copy with its attributes`(): Unit =
        runBlocking {
            val service = Service()
            service.walkedBefore("d-1", "d-2")
            // The first page is d-1 alone: the walk learns its pace from it.
            service.index.before += { service.followed("d-1", "eng") }
            service.walking.maintain().assert().isFalse()
            service.holds("d-1", "sales", "sales", "sales")
            service.holds("d-2", "eng", "eng")
            service.index.stamps.assert().containsExactly(listOf("d-1@2"), listOf("d-1@3"), listOf("d-2@2"))
            // Counted once, though stamped twice.
            walked().assert().isEqualTo(2)
            service.log.walk(type)!!.let {
                it.walked.assert().isEqualTo(2)
                it.completed.assert().isTrue()
            }
        }

    @Test
    fun `a commit that comes before an aggregate's stamp of the log leaves every copy with its attributes`(): Unit =
        runBlocking {
            val service = Service()
            service.walkedBefore("d-1", "d-2", "d-3")
            service.beforeLog += {}
            service.beforeLog += { service.followed("d-2", "eng") }
            service.walking.maintain().assert().isFalse()
            service.holds("d-1", "eng", "eng")
            service.holds("d-2", "sales", "sales", "sales")
            service.holds("d-3", "eng", "eng")
            // Of a page, only the aggregate that moved on is stamped again.
            service.index.stamps.assert()
                .containsExactly(listOf("d-1@2"), listOf("d-2@2", "d-3@2"), listOf("d-2@3"))
        }

    @Test
    fun `a commit that comes while an aggregate is stamped again is compared with its own version's attributes`(): Unit =
        runBlocking {
            for ((last, attribute) in listOf("sales" to "eng", "eng" to "sales", "legal" to "legal")) {
                val service = Service()
                service.walkedBefore("d-1")
                service.index.before += { service.followed("d-1", "eng") }
                service.index.before += { service.followed("d-1", last) }
                service.walking.maintain().assert().isFalse()
                service.holds("d-1", attribute, attribute, attribute, attribute)
                service.looks.assert().containsExactly("d-1@3")
            }
        }

    @Test
    fun `a look past an aggregate's version that the store refuses waits, and is taken again`(): Unit = runBlocking {
        val service = Service()
        service.beforeLook += { throw StorageBusyException("The log store runs as many reads as it allows at once.") }
        service.walkedBefore("d-1")
        service.index.before += { service.followed("d-1", "eng") }
        service.walking.maintain().assert().isFalse()
        service.holds("d-1", "sales", "sales", "sales")
        checkNotNull(service.walking.share(type)).assert().isLessThan(options.walkShare)
    }

    @Test
    fun `a page whose lease is lost before each of its aggregates is looked at and stamped again is walked again`(): Unit =
        runBlocking {
            val lease = LeaseGroup.of("service", "office#access-walk/document")
            for (lostAt in listOf("the page's stamps", "a look", "the stamps of those that moved on")) {
                val service = Service()
                service.walkedBefore("d-1")
                val loses: suspend () -> Unit = {
                    service.leases.release(lease, 0, "n-1")
                    walkTime += options.leaseTtl
                }
                service.index.before += {
                    service.followed("d-1", "eng")
                    if (lostAt == "the page's stamps") loses()
                }
                if (lostAt == "a look") service.beforeLook += loses
                service.index.before += { if (lostAt == "the stamps of those that moved on") loses() }
                service.walking.maintain().assert().isFalse()
                service.log.walk(type)!!.completed.assert().describedAs(lostAt).isFalse()
                service.walking.maintain()
                service.log.walk(type)!!.completed.assert().describedAs(lostAt).isTrue()
                service.holds("d-1", "sales", "sales", "sales")
            }
        }

    @Test
    fun `a commit that comes while an operator retries an aggregate leaves every copy with its attributes`(): Unit =
        runBlocking {
            for (onLog in listOf(false, true)) {
                val service = Service()
                service.walkedBefore("d-1")
                (if (onLog) service.beforeLog else service.index.before) += { service.followed("d-1", "eng") }
                service.walking.retry(ref("d-1")).assert().isTrue()
                service.holds("d-1", "sales", "sales", "sales")
            }
        }

    @Test
    fun `a stream without attributes that the Sink read before the log was stamped leaves every copy with its state's`(): Unit =
        runBlocking {
            val service = Service()
            val read = List(3) { service.commit("d-1", "sales") } + service.commit("d-1", "eng", bare = true)
            service.walkedAs(raised)
            // The Sink holds what it read while the follower catches up: the index holds none of it yet.
            read.forEach { service.follow(it) }
            history(service.log, "d-1").assert().isEqualTo(List(4) { access("sales") })
            service.index.stamps.assert().containsExactly(listOf("d-1@4"))
            read.forEach { service.index(it) }
            service.holds("d-1", "sales", "sales", "sales", "sales")
        }

    private companion object {
        const val SINK = "wow.index.document"
    }
}
