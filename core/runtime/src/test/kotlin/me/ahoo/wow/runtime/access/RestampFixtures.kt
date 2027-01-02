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

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.sink.SinkSubscription
import me.ahoo.wow.runtime.snapshot.LogProgress
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.LeaseGroup
import kotlin.time.Duration.Companion.seconds

/** Who commits a stream: a node of the access schema before the walk's, one that keeps no attributes, or the claim's. */
internal enum class CommittedBy { BEFORE, BARE, CLAIM }

/** What is written next: a stamp of the log, one of a target, or the walk's record. */
internal enum class NextWrite { LOG, TARGET, RECORD }

/**
 * What the tests of the rule every stamp follows ([AccessRestamps]) share: a service at access revision 2 while older
 * nodes still commit, over a log of one partition, each of its subscriptions driven by hand, one step at a time.
 */
internal abstract class RestampFixtures : AccessWalkingFixtures() {
    /** The document of the fixtures at access revision 2, which derives `sales` as `eng` and `eng` as `sales`. */
    protected val raised = aggregate<Document>("office", "document") {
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

    /** What [raised] derives of a document in [department]. */
    protected fun derived(department: String): Map<String, Any?> = when (department) {
        "sales" -> access("eng")
        "eng" -> access("sales")
        else -> access(department)
    }

    protected fun ref(id: String): AggregateRef = type.ref("tenant", id)

    /** The service, its history kept by the log and by the stores of the Sinks named [sinks]. */
    protected inner class Service(private val sinks: List<String> = listOf(INDEX, STATE)) {
        /** What comes right before each write of a stamp or of the walk's record: another writer, or the node's end. */
        var meanwhile: suspend (NextWrite) -> Unit = {}

        val log = InMemoryEventLog(partitions = 1)
        val checkpoints = InMemoryCheckpointStore()
        val ledger = InMemoryFailureLedger()
        val index = StampedIndex { meanwhile(NextWrite.TARGET) }
        val state = StampedState { meanwhile(NextWrite.TARGET) }
        private val leases = InMemoryLeaseStore()
        private val progress = LogProgress(GROUP, log, checkpoints, ledger)
        private val codec = EventCodec()
        private val kernel = Kernel(log, codec)
        private var commits = 0

        /** Where the streams committed at the walk's claim are: they need no stamp to be at its epoch. */
        private val claimed = HashSet<LogPosition>()

        /** The log as the walks and `wow.access` have it: a run of a walk turns one page, whose reads pass its time. */
        private val walked = object : WalkLog(log) {
            override suspend fun stamp(stamp: AccessStamp): Int {
                meanwhile(NextWrite.LOG)
                return super.stamp(stamp)
            }

            override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
                super.aggregates(type, after, limit).also { walkTime += 2.seconds }

            override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean {
                meanwhile(NextWrite.RECORD)
                return super.replace(type, before, after)
            }
        }

        /** The Sinks' subscriptions. */
        val runs = sinks.map { SinkRun(it) }

        /** Claims the walk of [raised] over what is committed by now: open, or [completed]. */
        suspend fun claims(completed: Boolean) {
            val heads = mapOf(0 to checkNotNull(log.head(0)))
            val walk = AccessWalk.first(AccessSchema.of(raised), heads, completed = completed)
            log.accessWalks.replace(type, null, walk).assert().isTrue()
        }

        suspend fun walk(): AccessWalk = checkNotNull(log.accessWalks.walk(type))

        /** Commits a move of [id] to [department]; the entry the subscriptions read. */
        suspend fun commit(id: String, department: String, by: CommittedBy = CommittedBy.BEFORE): LogEntry {
            val ref = ref(id)
            val command = Command("c-${++commits}", "r-$commits", ref, Move(department), scope = Scope("alice"))
            when (by) {
                CommittedBy.BEFORE -> kernel.execute(model, command)
                CommittedBy.CLAIM -> Kernel(log, codec, accessEpochs = { EPOCH }).execute(raised, command)
                CommittedBy.BARE -> {
                    val written = InMemoryEventLog(partitions = 1)
                    log.read(ref).toList().forEach { written.append(it) }
                    Kernel(written, codec).execute(model, command)
                    val stream = written.read(ref).toList().last()
                    log.append(stream.copyWith(access = null, accessVersion = null, accessEpoch = 0))
                }
            }
            val entry = log.readEntries(ref).toList().last()
            if (by == CommittedBy.CLAIM) claimed += entry.position
            return entry
        }

        /** Every Sink reads, writes and checkpoints through [entry]. */
        suspend fun sinksPass(entry: LogEntry) = runs.forEach { it.passes(entry) }

        /** `wow.access` checkpoints past [entry]. */
        suspend fun accessPasses(entry: LogEntry) = save(AccessStamping.NAME, entry.position.sequence)

        suspend fun save(subscription: String, position: Long) =
            checkpoints.saveAll(progress.checkpointGroup, listOf(Checkpoint.of(subscription, 0, position)))

        /** The claim epoch of each stream of [id] in the log. */
        suspend fun epochs(id: String): List<Int> = log.read(ref(id)).toList().map { it.accessEpoch }

        /** The log and every target hold what [raised] derives of [department] for the whole history of [id]. */
        suspend fun holds(id: String, department: String) {
            val streams = log.read(ref(id)).toList()
            val current = List(streams.size) { derived(department) }
            streams.map { it.access }.assert().isEqualTo(current)
            if (INDEX in sinks) index.history(ref(id)).assert().isEqualTo(current)
            if (STATE in sinks) state.row(ref(id)).assert().isEqualTo(streams.size to derived(department))
        }

        /**
         * No stream of the log was raised to the claim's epoch before every Sink checkpointed past it, but one the open
         * walk still stamps the targets of: its heads reach the stream, and its record has not gone past the aggregate.
         */
        suspend fun keepsTheRule() {
            val walk = walk()
            val passed = runs.minOf { it.saved }
            val ahead = if (walk.completed) emptyList() else aggregates(walk.cursor)
            for (ref in aggregates(after = null)) {
                val raisedEarly = log.readEntries(ref).toList().filter {
                    it.stream.accessEpoch == EPOCH && it.position !in claimed && it.position.sequence > passed
                }
                val owed = raisedEarly.filter { ref !in ahead || it.position.sequence > walk.heads.getValue(0) }
                owed.map { "${ref.id}@${it.stream.version}" }.assert().isEmpty()
            }
        }

        private suspend fun aggregates(after: String?): List<AggregateRef> =
            log.accessWalks.aggregates(type, after, MAX_AGGREGATES).refs

        private fun sinkOf(name: String): Subscription = SinkSubscription(
            name,
            type,
            if (name == INDEX) index else state,
            SharedStateReader(
                name,
                listOf(raised),
                kernel,
                codec,
                SharedStates(codec, mapOf(name to setOf(type))),
            ),
            masks = null,
            accessEpochOf = { EPOCH },
        ).subscription

        /** The Sink [name]'s subscription: it reads entries, writes them later, and checkpoints later still. */
        inner class SinkRun(val name: String) {
            private var subscription = sinkOf(name)
            private val unwritten = ArrayDeque<SubscribedEntry>()
            private var read = 0L
            private var written = 0L

            /** Its checkpoint. */
            var saved = 0L
                private set

            /** Another node takes it over: what was read and not checkpointed is read again. */
            fun restarts() {
                subscription = sinkOf(name)
                unwritten.clear()
                read = saved
                written = saved
            }

            suspend fun reads() {
                if (read >= (log.head(0) ?: 0L)) return
                val entry = log.tail(0, read).first()
                unwritten += subscription.decoder.decode(entry.stream, entry.position, null)
                read = entry.position.sequence
            }

            suspend fun writes() {
                val entry = unwritten.removeFirstOrNull() ?: return
                subscription.handle(entry)
                written = checkNotNull(entry.position).sequence
            }

            suspend fun checkpoints() {
                if (written == saved) return
                save(name, written)
                saved = written
            }

            suspend fun passes(entry: LogEntry) {
                while (written < entry.position.sequence) {
                    if (unwritten.isEmpty()) reads()
                    writes()
                }
                checkpoints()
            }
        }

        /** A node that starts now: what its walks and its `wow.access` remember is its own. */
        inner class Node {
            val walking = accessWalkingWithMembership(
                "office",
                GROUP,
                "n-1",
                listOf(raised),
                Kernel(walked, codec),
                { walked },
                leases,
                AccessStampOptions(walkBatch = 1, walkRate = 1_000_000, interval = 1.seconds),
                observer = observer,
                time = walkTime,
                skips = MaintenanceSkips("office", Work.ACCESS_WALK, { SkipLedger(ledger, 1) }),
                progressOf = { progress },
            ).also {
                if (INDEX in sinks) it.target(type, index, INDEX)
                if (STATE in sinks) it.target(type, state, STATE)
            }

            /** `wow.access`. */
            val access: Subscription =
                AccessStamping("office", listOf(raised), kernel, { walked.accessWalks }, options, walking).subscription

            /** `wow.access` handles [entry] as it was read. */
            suspend fun follow(entry: LogEntry, retried: Boolean = false) {
                val decoded = access.decoder.decode(entry.stream, entry.position, null)
                access.handle(decoded.copy(retried = retried))
            }

            /** `wow.access` handles the stream of [id] at [version] as the log holds it now. */
            suspend fun follow(id: String, version: Int) {
                follow(log.readEntries(ref(id), version, version).first())
            }

            /** What `wow.access` does once a retry handled what the parking of [ref] held back. */
            suspend fun afterRetry(ref: AggregateRef) {
                checkNotNull(access.afterRetry)(ref)
            }

            /** Runs the walk, a page a run, until it is completed. */
            suspend fun walks() {
                repeat(MAX_RUNS) { if (!walk().completed) walking.maintain() }
                walk().completed.assert().isTrue()
            }
        }
    }

    companion object {
        /** The Sink of the index of the streams, and that of the table of the current states. */
        const val INDEX = "wow.index.document"
        const val STATE = "wow.warehouse.document"

        /** The claim epoch of the walk. */
        const val EPOCH = 1

        val GROUP: LeaseGroup = LeaseGroup.of("service", "office")

        private const val MAX_RUNS = 20
        private const val MAX_AGGREGATES = 100
    }
}
