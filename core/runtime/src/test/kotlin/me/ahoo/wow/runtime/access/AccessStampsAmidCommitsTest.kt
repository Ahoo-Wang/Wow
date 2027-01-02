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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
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
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.sink.SinkSubscription
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.AccessStamped.Cause
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.TreeMap

/**
 * Every copy of an event ends with the attributes of the latest version, also when a commit comes while they are
 * stamped: the log's streams, which `wow.access` follows, and a Sink's index of them, which the Sink's subscription
 * follows, beside the walk of a raised access revision, an operator's retry, the follower's catch-up and the retry of
 * what a parking of either held back.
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

    /** The document of the fixtures as a version that no longer reads the department `closed` declares it. */
    private val unreadable = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> {
            check(it.department != "closed") { "No department is closed any more." }
            department = it.department
        }
        access(department) { it.department }
    }

    /**
     * An index of the streams as a Sink that stamps keeps it ([AccessStamps]): a record whose attributes are not those
     * of the stream before it, or are of a later version than its own and than that stream's, is written with a stamp
     * of the earlier ones, and a stamp passes over a stream of a later version's.
     */
    private class Index : Sink, AccessStamps {
        private class Held(var access: Map<String, Any?>?, var asOf: Int?, var epoch: Int = 0)

        private val streams = HashMap<AggregateRef, TreeMap<Int, Held>>()

        /** What comes right before the next stamps of the walk, a retry or a catch-up. */
        val before = Meanwhile()

        /** The aggregates of each write of the walk's, a retry's or a catch-up's stamps, with the version they are of. */
        val stamps = ArrayList<List<String>>()

        override suspend fun write(records: List<StateEventRecord>) = records.forEach { record ->
            val held = streams.getOrPut(record.ref) { TreeMap() }
            held.putIfAbsent(record.version, Held(record.access, record.accessVersion, record.accessEpoch))
            val access = checkNotNull(record.access)
            val asOf = checkNotNull(record.accessVersion)
            val before = held[record.version - 1]
            val owes = asOf > record.version && (before?.asOf ?: 0) < asOf
            if (record.version > 1 && (owes || before?.access != access)) {
                write(AccessStamp(record.ref, access, asOf, record.accessEpoch, 1, record.version))
            }
        }

        override suspend fun stamp(stamp: AccessStamp): Int = stampAll(listOf(stamp))

        override suspend fun stampAll(stamps: List<AccessStamp>): Int {
            before.comes()
            this.stamps += stamps.map { "${it.ref.id}@${it.asOf}" }
            return stamps.sumOf(::write)
        }

        private fun write(stamp: AccessStamp): Int = streams[stamp.ref].orEmpty()
            .filter { (version, held) ->
                val heldAsOf = held.asOf ?: 0
                version in stamp.from until stamp.until &&
                    (heldAsOf < stamp.asOf || (heldAsOf == stamp.asOf && held.epoch <= stamp.epoch))
            }
            .onEach { (_, held) ->
                held.access = stamp.access
                held.asOf = stamp.asOf
                held.epoch = stamp.epoch
            }.size

        fun history(ref: AggregateRef) = streams[ref].orEmpty().values.map { it.access }
    }

    /** What another writer does meanwhile, once each. */
    private class Meanwhile {
        private val next = ArrayDeque<suspend () -> Unit>()

        /** Whether the store does not answer. */
        @Volatile
        var down = false

        operator fun plusAssign(act: suspend () -> Unit) {
            next += act
        }

        suspend fun comes() {
            if (down) throw StorageUnavailableException("The store is down.")
            next.removeFirstOrNull()?.invoke()
        }
    }

    /** A service of [serves] over one [log] and one [index], its subscriptions driven by hand. */
    private inner class Service(private val serves: AggregateModel<Document> = raised) {
        val log = InMemoryEventLog()
        val snapshots = InMemorySnapshotStore()
        val index = Index()
        val ledger = InMemoryFailureLedger()

        /** What comes right before the next stamp of the walk, a retry or a catch-up on the log. */
        val beforeLog = Meanwhile()

        /** The stamps of the walk, a retry or a catch-up on the log, with the version they are of. */
        val logStamps = ArrayList<String>()

        /** The streams the walk looked for past the versions it had stamped. */
        val looks = ArrayList<String>()

        /** What comes right before the next look. */
        val beforeLook = Meanwhile()

        private val walked = object : WalkLog(log) {
            override suspend fun stamp(stamp: AccessStamp): Int {
                beforeLog.comes()
                logStamps += "${stamp.ref.id}@${stamp.asOf}"
                return super.stamp(stamp)
            }

            override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? {
                beforeLook.comes()
                looks += "${ref.id}@$version"
                return log.positionOf(ref, version)
            }
        }
        private val codec = EventCodec()
        private val kernel = Kernel(log, codec = codec, snapshots = snapshots)
        val leases = InMemoryLeaseStore()
        val walking = accessWalkingWithMembership(
            "office",
            LeaseGroup.of("service", "office"),
            "n-1",
            listOf(serves),
            Kernel(walked, codec = codec),
            { walked },
            leases,
            options,
            observer = observer,
            time = walkTime,
            skips = MaintenanceSkips("office", Work.ACCESS_WALK, { SkipLedger(ledger, 4) }),
        ).also { it.target(type, index) }
        val stamping = AccessStamping(
            "office",
            listOf(serves),
            kernel,
            { log.accessWalks },
            options,
            walking
        ).subscription
        val sink = SinkSubscription(
            SINK,
            type,
            index,
            SharedStateReader(
                SINK,
                listOf(serves),
                kernel,
                codec,
                SharedStates(codec, mapOf(SINK to setOf(type))),
                snapshots,
            ),
            masks = null,
            afterRetry = { walking.stampRetried(it, index) },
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
            val epoch = if (model === serves) log.accessWalks.walk(ref.type)?.epoch ?: 0 else 0
            Kernel(written, snapshots = snapshots, accessEpochs = { epoch }).execute(model, command)
            val stream = written.read(ref).toList().last()
            log.append(if (bare) stream.copyWith(access = null) else stream)
            return log.readEntries(ref).toList().last()
        }

        /** The entry of [id] at [version], as a subscription that reads it now does. */
        suspend fun entry(id: String, version: Int): LogEntry = log.readEntries(ref(id), version).first()

        /** `wow.access` handles [entry] as it read it. */
        suspend fun follow(entry: LogEntry, retried: Boolean = false) {
            val decoded = stamping.decoder.decode(entry.stream, entry.position, null)
            stamping.handle(if (retried) decoded.copy(retried = true) else decoded)
        }

        /** The Sink's subscription handles [entry] as it read it. */
        suspend fun index(entry: LogEntry) = sink.handle(sink.decoder.decode(entry.stream, entry.position, null))

        /** A commit both subscriptions handled. */
        suspend fun followed(id: String, department: String, model: AggregateModel<*> = raised) {
            val entry = commit(id, department, model)
            follow(entry)
            index(entry)
        }

        /** The log to a retry: [meanwhile] comes once the entries of an aggregate are read, before it handles them. */
        private fun reading(meanwhile: Meanwhile) = object : EventLog by log {
            override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> = flow {
                val read = log.readEntries(ref, fromVersion, toVersion).toList()
                meanwhile.comes()
                emitAll(read.asFlow())
            }
        }

        /** Whether [id] is parked for the walk, which an operator retries. */
        suspend fun walkSkips(id: String) =
            ledger.parked(SubscriptionId("office", MaintenanceSkips.ACCESS_WALK), ref(id)) != null

        /**
         * [subscription], which holds [id] back from its stream [from] on, runs and retries it: it reads the streams,
         * then [meanwhile] comes, then it handles what it read. It goes on running until [after].
         */
        suspend fun retries(
            subscription: Subscription,
            id: String,
            from: Int = 1,
            after: suspend () -> Unit = {},
            meanwhile: suspend () -> Unit = {},
        ) {
            ParkedAggregates(
                ledger
            ).park(ParkedAggregate.of(subscription.id, ref(id), 0, from, "It failed.", 1)).changed.assert().isTrue()
            val runs = SubscriptionRuntime(
                testGroup("office"),
                reading(Meanwhile().also { it += meanwhile }),
                InMemoryCheckpointStore().also {
                    if (from > 1) {
                        it.saveAll(
                            testGroup("office"),
                            listOf(Checkpoint.of(subscription.name, 0, entry(id, from - 1).position.sequence)),
                        )
                    }
                },
                ledger,
                listOf(subscription),
                testOptions(),
            )
            runs.start(setOf(0))
            try {
                // Until the partition is taken up.
                var outcome = RetryOutcome.NOT_HERE
                eventually { runs.retry(subscription.name, ref(id)).also { outcome = it } != RetryOutcome.NOT_HERE }
                outcome.assert().isEqualTo(RetryOutcome.RESOLVED)
                ledger.parked(subscription.id, ref(id)).assert().isNull()
                after()
            } finally {
                runs.stop()
            }
        }

        /** Commits of [id] to each of [departments], handled by a version before, whose Sink wrote them to the index. */
        suspend fun wroteBefore(id: String, vararg departments: String) = departments.forEach { department ->
            val entry = commit(id, department, model)
            follow(entry)
            val stream = entry.stream
            index.write(
                listOf(
                    StateEventRecord.of(
                        stream.ref, stream.version, stream.commandId, stream.requestId, stream.commandType,
                        stream.commitTime, events = emptyList(), scope = stream.scope, access = stream.access,
                        accessVersion = stream.accessVersion,
                        appendId = stream.appendId,
                    ),
                ),
            )
        }

        /** Keeps the snapshot of [id] at [version], where it is in [department]. */
        suspend fun keepsSnapshot(id: String, version: Int, department: String) {
            val streams = log.read(ref(id)).toList().take(version)
            val state = Document(id).also { it.department = department }
            snapshots.save(
                codec.snapshotOf(
                    model,
                    ref(id),
                    state,
                    version,
                    Scope("alice"),
                    streams.first().commitTime,
                    streams.last().commitTime,
                    appendId = streams.last().appendId,
                ),
            )
        }

        /** The walk of the model before is completed, with two commits of each of [ids] moved to `sales`. */
        suspend fun walkedBefore(vararg ids: String) {
            ids.forEach { id -> repeat(2) { followed(id, "sales", model) } }
            walkedAs(model)
        }

        /** The walk of [model]'s access schema is completed, before the first stream. */
        suspend fun walkedAs(model: AggregateModel<*>) {
            val walk = AccessWalk.first(AccessSchema.of(model), mapOf(0 to 0L), completed = true)
            log.accessWalks.replace(type, null, walk).assert().isTrue()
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
            service.log.accessWalks.walk(type)!!.let {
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
    fun `a commit a Sink that lags reads with a later one's attributes leaves every copy with the later one's`(): Unit =
        runBlocking {
            val service = Service()
            service.walkedBefore("d-1")
            // The look finds 3, `sales`, and 4, `eng`, which the subscriptions have not read yet.
            service.beforeLook += {
                service.followed("d-1", "eng")
                service.commit("d-1", "sales")
            }
            service.index.before += {}
            // The log is stamped as of 4; 5 is `sales`, as 3 was, before the index is.
            service.index.before += {
                service.commit("d-1", "eng")
                service.follow(service.entry("d-1", 4))
                service.follow(service.entry("d-1", 5))
                service.index(service.entry("d-1", 4))
            }
            service.walking.maintain().assert().isFalse()
            service.index(service.entry("d-1", 5))
            service.index.stamps.assert().containsExactly(listOf("d-1@2"), listOf("d-1@4"))
            service.holds("d-1", *Array(5) { "sales" })
        }

    @Test
    fun `a page whose lease is lost before each of its aggregates is looked at and stamped again is walked again`(): Unit =
        runBlocking {
            val lease = LeaseGroup.of("service", "office#access-walk/document")
            // Where the lease is lost, and a commit comes before the page's stamps of the index.
            val losses = mapOf<String, Service.(commits: suspend () -> Unit, loses: suspend () -> Unit) -> Unit>(
                "the page's stamps" to { commits, loses ->
                    index.before += {
                        commits()
                        loses()
                    }
                },
                "a look" to { commits, loses ->
                    index.before += commits
                    beforeLook += loses
                },
                "a look the store refuses" to { commits, loses ->
                    index.before += commits
                    beforeLook += {
                        loses()
                        throw StorageBusyException("The log store runs as many reads as it allows at once.")
                    }
                },
                "the log's stamp of one that moved on" to { _, loses ->
                    // `wow.access` has not followed the commit yet: it would have stamped the log already.
                    index.before += { index(commit("d-1", "eng")) }
                    beforeLog += {}
                    beforeLog += loses
                },
                "the index's stamps of those that moved on" to { commits, loses ->
                    index.before += commits
                    index.before += loses
                },
            )
            losses.forEach { (lostAt, losing) ->
                val service = Service()
                service.walkedBefore("d-1")
                service.losing({ service.followed("d-1", "eng") }) {
                    service.leases.release(lease, 0, "n-1")
                    walkTime += options.leaseTtl
                }
                service.walking.maintain().assert().describedAs(lostAt).isFalse()
                // The page is not recorded: the next run stamps its aggregate again.
                service.log.accessWalks.walk(type)!!.let {
                    it.schema.assert().isEqualTo(AccessSchema.of(raised))
                    it.cursor.assert().describedAs(lostAt).isNull()
                    it.walked.assert().describedAs(lostAt).isEqualTo(0)
                    it.completed.assert().describedAs(lostAt).isFalse()
                }
                service.walking.membership.heartbeat()
                service.walking.maintain()
                service.log.accessWalks.walk(type)!!.completed.assert().describedAs(lostAt).isTrue()
                service.holds("d-1", "sales", "sales", "sales")
            }
        }

    @Test
    fun `streams a retry read before the walk stamped them, and handled after, leave every copy with their attributes`(): Unit =
        runBlocking {
            Service().let { service ->
                service.walkedBefore("d-1")
                service.retries(service.stamping, "d-1") {
                    service.walking.maintain().assert().isFalse()
                    service.holds("d-1", "eng", "eng")
                }
                service.holds("d-1", "eng", "eng")
            }
            // The Sink's: the index holds none of the streams until the retry writes them.
            Service().let { service ->
                repeat(2) { service.follow(service.commit("d-1", "sales", model)) }
                service.walkedAs(model)
                service.retries(service.sink, "d-1") { service.walking.maintain().assert().isFalse() }
                service.holds("d-1", "eng", "eng")
                // The next commit's change is compared with what the retry left.
                service.followed("d-1", "eng")
                service.holds("d-1", "sales", "sales", "sales")
            }
        }

    @Test
    fun `a commit that comes while a retry's streams are stamped leaves every copy with its attributes`(): Unit =
        runBlocking {
            for (behindSink in listOf(false, true)) {
                val service = Service()
                service.walkedBefore("d-1")
                (if (behindSink) service.index.before else service.beforeLog) += { service.commit("d-1", "eng") }
                service.retries(if (behindSink) service.sink else service.stamping, "d-1")
                service.follow(service.entry("d-1", 3))
                service.index(service.entry("d-1", 3))
                service.holds("d-1", "sales", "sales", "sales")
            }
        }

    @Test
    fun `a log that takes no stamps holds back neither a retry of a Sink, which writes its index alone, nor what it follows`(): Unit =
        runBlocking {
            val service = Service()
            service.walkedBefore("d-1")
            // Another aggregate of the partition, whose second commit changes its attributes.
            val other = (2..99).map { "d-$it" }
                .first { Partitioner.partitionOf(ref(it), service.log.partitions) == 0 }
            service.commit(other, "sales")
            service.commit(other, "eng")
            service.beforeLog.down = true
            service.retries(
                service.sink,
                "d-1",
                after = { eventually { service.index.history(ref(other)) == List(2) { access("sales") } } },
            )
            service.index.history(ref("d-1")).assert().isEqualTo(List(2) { access("eng") })
            history(service.log, "d-1").assert().isEqualTo(List(2) { access("sales") })
            service.walkSkips("d-1").assert().isFalse()
        }

    @Test
    fun `a target that does not answer fails the last stamp of wow access' retry, which leaves the log as it was`(): Unit =
        runBlocking {
            val service = Service()
            service.walkedBefore("d-1")
            service.index.before.down = true
            // Neither is stamped: the parking stays, and a later retry stamps both.
            assertThrows<StorageUnavailableException> { service.walking.stampRetried(ref("d-1")) }
            service.logStamps.assert().isEmpty()
            service.holds("d-1", "sales", "sales")

            service.index.before.down = false
            service.retries(service.stamping, "d-1")
            service.holds("d-1", "eng", "eng")
            service.walkSkips("d-1").assert().isFalse()
        }

    @Test
    fun `a retry resolves its parking though the aggregate's whole history no longer replays, and parks it for the walk`(): Unit =
        runBlocking {
            for (behindSink in listOf(false, true)) {
                val service = Service(unreadable)
                service.wroteBefore("d-1", "closed", "finance")
                service.walkedAs(unreadable)
                service.keepsSnapshot("d-1", 2, "finance")
                val third = service.commit("d-1", "finance", unreadable)
                if (behindSink) service.follow(third) else service.index(third)
                service.retries(if (behindSink) service.sink else service.stamping, "d-1", from = 3)
                service.walkSkips("d-1").assert().isTrue()
                // Nothing holds the next commit back.
                service.followed("d-1", "legal", unreadable)
                service.holds("d-1", "legal", "legal", "legal", "legal")
            }
        }

    @Test
    fun `a retry resolves its parking though the store it writes refuses the stamps, and parks the aggregate for the walk`(): Unit =
        runBlocking {
            for (behindSink in listOf(false, true)) {
                val service = Service()
                service.walkedBefore("d-1")
                (if (behindSink) service.index.before else service.beforeLog) +=
                    { throw StorageRefusedException("The stamp is refused.") }
                service.retries(if (behindSink) service.sink else service.stamping, "d-1")
                service.walkSkips("d-1").assert().isTrue()
                // The log is not stamped either way: `wow.access` stamps the index before the log, which refused it.
                history(service.log, "d-1").assert().isEqualTo(List(2) { access("sales") })
                service.index.history(ref("d-1")).assert()
                    .isEqualTo(List(2) { access(if (behindSink) "sales" else "eng") })
                // An operator's retry of what the walk skips stamps every copy, and resolves it.
                service.walking.retry(ref("d-1")).assert().isTrue()
                service.walkSkips("d-1").assert().isFalse()
                service.holds("d-1", "eng", "eng")
            }
        }

    @Test
    fun `an aggregate a retry parks for the walk while the walk stamps it stays parked once the walk is completed`(): Unit =
        runBlocking {
            val service = Service()
            service.walkedBefore("d-1")
            // A retry of the Sink while the walk stamps the page, whose stamp the index then refuses.
            service.index.before += {
                service.index.before += { throw StorageRefusedException("The stamp is refused.") }
                service.walking.stampRetried(ref("d-1"), service.index)
                service.walkSkips("d-1").assert().isTrue()
            }
            service.walking.maintain().assert().isFalse()
            service.log.accessWalks.walk(type)!!.completed.assert().isTrue()
            service.walkSkips("d-1").assert().isTrue()
            service.walking.retry(ref("d-1")).assert().isTrue()
            service.walkSkips("d-1").assert().isFalse()
            service.holds("d-1", "eng", "eng")
        }

    @Test
    fun `a retry leaves the aggregate parked for the walk when it was, whose snapshot only the walk rewrites`(): Unit =
        runBlocking {
            val service = Service()
            service.walkedBefore("d-1")
            val walk = SubscriptionId("office", MaintenanceSkips.ACCESS_WALK)
            ParkedAggregates(
                service.ledger
            ).park(ParkedAggregate.of(walk, ref("d-1"), 0, 1, "Its snapshot was refused.", 1))
            service.retries(service.stamping, "d-1")
            history(service.log, "d-1").assert().isEqualTo(List(2) { access("eng") })
            service.walkSkips("d-1").assert().isTrue()
        }

    @Test
    fun `a retry of wow access stamps the index and the log, the log only when a stream of it holds others, a Sink's its index`(): Unit =
        runBlocking {
            val service = Service()
            repeat(3) { service.followed("d-1", "sales") }
            service.walkedAs(raised)
            service.log.accessWalks.stamp(
                AccessStamp(ref("d-1"), access("eng"), asOf = 3, epoch = 1, from = 1, until = 4)
            )
            service.retries(service.stamping, "d-1")
            service.logStamps.assert().isEmpty()
            service.index.stamps.assert().containsExactly(listOf("d-1@3"))

            val fourth = service.commit("d-1", "sales", model)
            service.index(fourth)
            service.retries(service.stamping, "d-1")
            service.logStamps.assert().containsExactly("d-1@4")
            service.index.stamps.assert().containsExactly(listOf("d-1@3"), listOf("d-1@4"))
            service.holds("d-1", "eng", "eng", "eng", "eng")

            service.retries(service.sink, "d-1")
            service.logStamps.assert().hasSize(1)
            service.index.stamps.assert().containsExactly(listOf("d-1@3"), listOf("d-1@4"), listOf("d-1@4"))
            service.holds("d-1", "eng", "eng", "eng", "eng")
            // Counted as what a parking held back, not as the walk's.
            observed.filterIsInstance<ObservedEvent.AccessStamped>().map { it.cause }.assert()
                .containsExactly(Cause.CATCH_UP, Cause.CATCH_UP, Cause.CATCH_UP)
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
