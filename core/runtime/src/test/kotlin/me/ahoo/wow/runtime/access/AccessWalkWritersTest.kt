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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.binding.aggregateManifest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.log.HandoffOptions
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.runtime.snapshot.LogProgress
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * The access walk waits until every subscription that writes a type's history from log entries (`wow.access` and every
 * stamping target Sink) has checkpointed past the walk's heads (#7473).
 */
class AccessWalkWritersTest : AccessWalkingFixtures() {
    /**
     * An in-memory stamping Sink that mirrors ElasticsearchEventSink's version-guarded stamping and blocks its write of
     * a version until [release] is completed.
     */
    private class GatedStampingSink(
        private val gateVersion: Int,
        val entered: CompletableDeferred<Unit> = CompletableDeferred(),
        val release: CompletableDeferred<Unit> = CompletableDeferred(),
    ) : Sink,
        AccessStamps {
        private data class Doc(val access: Map<String, Any?>?, val accessVersion: Int, val accessEpoch: Int = 0)

        private val docs = ConcurrentHashMap<Pair<AggregateRef, Int>, Doc>()
        val stampCalls = AtomicInteger()

        fun accessOf(ref: AggregateRef, version: Int): Map<String, Any?>? = docs[ref to version]?.access

        override suspend fun write(records: List<StateEventRecord>) {
            for (record in records) {
                if (record.version == gateVersion) {
                    entered.complete(Unit)
                    release.await()
                }
                docs.putIfAbsent(
                    record.ref to record.version,
                    Doc(record.access, record.accessVersion ?: record.version, record.accessEpoch)
                )
                val access = record.access
                if (access != null && record.version > 1) {
                    val before = docs[record.ref to (record.version - 1)]?.access
                    if (before != access) {
                        stamp(
                            AccessStamp(
                                record.ref,
                                access,
                                record.accessVersion ?: record.version,
                                record.accessEpoch,
                                1,
                                record.version,
                            ),
                        )
                    }
                }
            }
        }

        override suspend fun stamp(stamp: AccessStamp): Int {
            stampCalls.incrementAndGet()
            var written = 0
            for (version in stamp.from until stamp.until) {
                docs.computeIfPresent(stamp.ref to version) { _, current ->
                    val advances = current.accessVersion < stamp.asOf ||
                        (current.accessVersion == stamp.asOf && current.accessEpoch <= stamp.epoch)
                    if (advances) {
                        written++
                        Doc(stamp.access, stamp.asOf, stamp.epoch)
                    } else {
                        current
                    }
                }
            }
            return written
        }

        override suspend fun stampAll(stamps: List<AccessStamp>): Int = stamps.sumOf { stamp(it) }
    }

    /** Counts [list] calls against [delegate] to verify cached ready heads avoid repeated checkpoint reads. */
    private class CountingCheckpoints(
        private val delegate: InMemoryCheckpointStore = InMemoryCheckpointStore(),
    ) : CheckpointStore by delegate {
        val listCalls = AtomicInteger()

        override suspend fun list(group: CheckpointGroup, subscription: String): List<Checkpoint> {
            listCalls.incrementAndGet()
            return delegate.list(group, subscription)
        }
    }

    private object NoOpStamps : AccessStamps {
        override suspend fun stamp(stamp: AccessStamp): Int = 0
    }

    private fun withCapturedLogs(block: (ListAppender<ILoggingEvent>) -> Unit) {
        val logger = LoggerFactory.getLogger(AccessWalking::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block(appender)
        } finally {
            logger.detachAppender(appender)
        }
    }

    private fun revisedDocumentModel() = aggregate<Document>("office", "document") {
        accessRevision(2)
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        access(AccessAttribute.single<Document, String>("department", String::class.java)) { "new-${it.department}" }
    }

    private suspend fun appendStamped(log: EventLog, ref: AggregateRef, version: Int, dept: String) {
        log.append(
            EventStreamRecord(
                ref = ref,
                version = version,
                commandId = "c-$version",
                requestId = "r-$version",
                commandType = "office.document.Move",
                commitTime = version * 1_000L,
                events = listOf(EventRecord("office.document.Moved", 1, """{"department":"$dept"}""")),
                scope = Scope("alice"),
                access = AccessValues.ofStream(mapOf("department" to dept), Scope("alice")),
                accessVersion = version,
                appendId = "append-$version",
            ),
        ).assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    private fun publishedDocumentManifest(published: PublishedManifest): Manifest = Manifest(
        service = ServiceInfo("office-service"),
        contexts = listOf(
            ContextManifest(
                name = "office",
                aggregates = listOf(
                    aggregateManifest(
                        "document",
                        listOf("Move" to Creation.ALLOWED),
                        listOf("Moved"),
                        context = "office"
                    )
                        .copyWith(
                            access = listOf(AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING))
                        ),
                ),
                published = listOf(published),
            ),
        ),
    )

    @Test
    fun `a running node holds the walk until a stamping target Sink passes its heads, preventing stale overwrites`(): Unit =
        runBlocking {
            val revisedModel = revisedDocumentModel()
            val backends = InMemoryBackends(partitions = 1)
            val log = backends.backends("office").log
            val ref = revisedModel.type.ref("tenant", "d-1")
            // Two streams written under an earlier access revision before the node starts.
            appendStamped(log, ref, 1, "sales")
            appendStamped(log, ref, 2, "legal")

            val sink = GatedStampingSink(gateVersion = 2)
            val published = PublishedManifest(aggregate = "document", topic = "office.document", includeState = false)
            val manifest = publishedDocumentManifest(published)
            val sinks = PublishedSinks(
                published = mapOf("office" to listOf(published)),
                processor = "wow.events.search",
                masks = null,
            ) { _, _ -> sink }

            withCapturedLogs { events ->
                val node = ServiceNode(
                    "office-service",
                    "node-1",
                    "node-1.internal:9090",
                    listOf(revisedModel),
                    manifest,
                    backends,
                    LoopbackClusterChannel(),
                    subscriptions = sinks.factory,
                    options = fastNodeOptions().copyWith(
                        access = AccessStampOptions(walkBatch = 2, walkRate = 1_000_000, interval = 25.milliseconds),
                        handoff = HandoffOptions(probeInterval = 25.milliseconds),
                    ),
                )
                try {
                    runBlocking {
                        node.start()
                        sink.entered.await()
                        val walking = checkNotNull(node.context("office").accessWalking)
                        // The walk is claimed over heads {0: 2}, but waits while the stamping Sink is still at version 2.
                        eventually { walking.ownWalk(revisedModel.type)?.heads == mapOf(0 to 2L) }
                        eventually {
                            synchronized(events) {
                                events.list.any {
                                    it.level == Level.WARN && "wow.events.search.document" in it.formattedMessage
                                }
                            }
                        }
                        walking.pending(revisedModel.type).assert().isTrue()
                        walking.ownWalk(revisedModel.type)!!.completed.assert().isFalse()
                        sink.stampCalls.get().assert().isEqualTo(0)

                        // Release the Sink so it finishes writing version 2 and checkpoints past heads.
                        sink.release.complete(Unit)
                        eventually { walking.ownWalk(revisedModel.type)?.completed == true }
                        walking.pending(revisedModel.type).assert().isFalse()
                        val expected = AccessValues.ofStream(mapOf("department" to "new-legal"), Scope("alice"))
                        log.read(ref).toList().map { it.access }.assert().containsExactly(expected, expected)
                        sink.accessOf(ref, 1).assert().isEqualTo(expected)
                        sink.accessOf(ref, 2).assert().isEqualTo(expected)
                    }
                } finally {
                    runBlocking { node.stop() }
                }
            }
        }

    @Test
    fun `a node's stamping Sink that reads a stream before the walk stamps it, and writes it after, ends with the walk's`() =
        listOf(1, 10).forEach(::writtenAfterTheWalk)

    /** The stream a retry of the node's Sink, of [batch] records a write, reads before the walk and writes after it. */
    private fun writtenAfterTheWalk(batch: Int): Unit =
        runBlocking {
            val revisedModel = revisedDocumentModel()
            val type = revisedModel.type
            val backends = InMemoryBackends(partitions = 1)
            val (log, ledger, leases) = backends.backends("office").let { Triple(it.log, it.ledger, it.leases) }
            val ref = type.ref("tenant", "d-1")
            appendStamped(log, ref, 1, "sales")
            // The walk waits for a node of the revision before.
            val before = AccessSchema.of(model)
            checkNotNull(log.accessWalks)
                .replace(type, null, AccessWalk.first(before, mapOf(0 to 1L), completed = true))
            val served = setOf(ModelMembership.groupOf(type, 1, before))
            leases.heartbeat("office-service", "node-0", "node-0", 1.hours, served, "office#model")

            val written = GatedStampingSink(gateVersion = 0)
            val failing = AtomicBoolean(true)
            val retried = CompletableDeferred<Unit>()
            val writes = CompletableDeferred<Unit>()
            val sink = object : Sink, AccessStamps by written {
                override val maxBatch: Int = batch

                override suspend fun write(records: List<StateEventRecord>) {
                    if (failing.get()) throw StorageRefusedException("The document is refused.")
                    retried.complete(Unit)
                    writes.await()
                    written.write(records)
                }
            }
            val published = PublishedManifest(aggregate = "document", topic = "office.document", includeState = false)
            val sinks = PublishedSinks(
                published = mapOf("office" to listOf(published)),
                processor = "wow.events.search",
                masks = null,
            ) { _, _ -> sink }
            val node = ServiceNode(
                "office-service",
                "node-1",
                "node-1.internal:9090",
                listOf(revisedModel),
                publishedDocumentManifest(published),
                backends,
                LoopbackClusterChannel(),
                subscriptions = sinks.factory,
                options = fastNodeOptions().copyWith(
                    access = AccessStampOptions(walkBatch = 2, walkRate = 1_000_000, interval = 25.milliseconds),
                    handoff = HandoffOptions(probeInterval = 25.milliseconds),
                ),
            )
            try {
                node.start()
                val name = "wow.events.search.document"
                eventually { ledger.parked(SubscriptionId("office", name), ref) != null }
                failing.set(false)
                val retry = async { node.context("office").subscriptions.retry(name, ref) }
                retried.await()

                leases.leave("office-service", "node-0", "office#model")
                val walking = checkNotNull(node.context("office").accessWalking)
                eventually { walking.ownWalk(type)?.completed == true }
                writes.complete(Unit)
                retry.await().assert().isEqualTo(RetryOutcome.RESOLVED)
                val expected = AccessValues.ofStream(mapOf("department" to "new-sales"), Scope("alice"))
                log.read(ref).toList().map { it.access }.assert().containsExactly(expected)
                written.accessOf(ref, 1).assert().isEqualTo(expected)
            } finally {
                node.stop()
            }
        }

    @Test
    fun `walk waits for wow access checkpoint on non-empty partitions, skips empty partitions, and logs once per lagging set`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 2)
            unstamped(log, listOf("d-1"), "sales", "legal")
            val nonEmpty = (0 until 2).single { (log.head(it) ?: 0L) > 0L }
            val empty = 1 - nonEmpty
            val head = checkNotNull(log.head(nonEmpty))
            val checkpoints = CountingCheckpoints()
            val progress = LogProgress(OFFICE, log, checkpoints, InMemoryFailureLedger())
            val walking = accessWalkingWithMembership(
                "office",
                OFFICE,
                "n-1",
                listOf(model),
                Kernel(log),
                { log },
                InMemoryLeaseStore(),
                options,
                observer = observer,
                progressOf = { progress },
                time = walkTime,
            )
            withCapturedLogs { events ->
                runBlocking {
                    // First run claims the walk and waits because wow.access has no checkpoint for the non-empty partition.
                    walking.maintain().assert().isFalse()
                    walking.pending(type).assert().isTrue()
                    history(log, "d-1").assert().containsExactly(null, null)

                    // Second run with the same lagging writer does not duplicate the warning.
                    walking.maintain().assert().isFalse()
                    val warnings = synchronized(events) { events.list.filter { it.level == Level.WARN } }
                    warnings.size.assert().isEqualTo(1)
                    warnings.single().formattedMessage.assert()
                        .contains("wow.access", "p$nonEmpty=0/$head")
                        .doesNotContain("p$empty=")

                    // Saving checkpoint only for the non-empty partition suffices (empty partition has no checkpoint row).
                    checkpoints.saveAll(
                        CheckpointGroup.of(OFFICE),
                        listOf(Checkpoint.of(AccessStamping.NAME, nonEmpty, head)),
                    )
                    walking.maintain().assert().isFalse()
                    walking.pending(type).assert().isFalse()
                    history(log, "d-1").assert().containsExactly(access("legal"), access("legal"))
                    val resumed = synchronized(events) {
                        events.list.filter { it.level == Level.INFO && "resumes" in it.formattedMessage }
                    }
                    resumed.size.assert().isEqualTo(1)
                }
            }
        }

    @Test
    fun `walk waits for both wow access and registered target subscriptions, logs narrowed set, and caches ready heads`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            unstamped(log, listOf("d-1"), "sales", "legal")
            val head = checkNotNull(log.head(0))
            val checkpoints = CountingCheckpoints()
            val progress = LogProgress(OFFICE, log, checkpoints, InMemoryFailureLedger())
            val walking = accessWalkingWithMembership(
                "office",
                OFFICE,
                "n-1",
                listOf(model),
                Kernel(log),
                { log },
                InMemoryLeaseStore(),
                options,
                progressOf = { progress },
                time = walkTime,
            )
            // Register a named target twice (deduplicated) and an unnamed target (ignored by barrier).
            walking.target(type, NoOpStamps, "wow.events.search.document")
            walking.target(type, NoOpStamps, "wow.events.search.document")
            walking.target(type, NoOpStamps, subscription = null)

            withCapturedLogs { events ->
                runBlocking {
                    // Both wow.access and the Sink lag.
                    walking.maintain().assert().isFalse()
                    walking.pending(type).assert().isTrue()
                    synchronized(events) { events.list.filter { it.level == Level.WARN } }.let { warnings ->
                        warnings.size.assert().isEqualTo(1)
                        warnings.single().formattedMessage.assert()
                            .contains("wow.access", "wow.events.search.document")
                    }

                    // wow.access passes; only the Sink remains lagging -> updated warning logged once.
                    checkpoints.saveAll(CheckpointGroup.of(OFFICE), listOf(Checkpoint.of(AccessStamping.NAME, 0, head)))
                    walking.maintain().assert().isFalse()
                    walking.pending(type).assert().isTrue()
                    synchronized(events) { events.list.filter { it.level == Level.WARN } }.let { warnings ->
                        warnings.size.assert().isEqualTo(2)
                        warnings.last().formattedMessage.assert()
                            .contains("wow.events.search.document")
                            .doesNotContain("wow.access")
                    }

                    // Sink passes -> walk stamps and completes.
                    checkpoints.saveAll(
                        CheckpointGroup.of(OFFICE),
                        listOf(Checkpoint.of("wow.events.search.document", 0, head)),
                    )
                    walking.maintain().assert().isFalse()
                    walking.pending(type).assert().isFalse()
                    history(log, "d-1").assert().containsExactly(access("legal"), access("legal"))
                }
            }
        }

    @Test
    fun `a walk claimed again after a run looked at the writers waits until they passed its own heads`(): Unit =
        runBlocking {
            val raised = revisedDocumentModel()
            val ref = raised.type.ref("tenant", "d-1")
            val schema = AccessSchema.of(raised)
            val log = InMemoryEventLog(partitions = 1)
            val checkpoints = InMemoryCheckpointStore()
            val passed = suspend {
                checkpoints.saveAll(
                    CheckpointGroup.of(OFFICE),
                    listOf(Checkpoint.of(AccessStamping.NAME, 0, checkNotNull(log.head(0)))),
                )
            }
            val held = InMemoryLeaseStore()
            // What comes between a run's look at the writers and its first page.
            var meanwhile: suspend () -> Unit = {}
            val leases = object : LeaseStore by held {
                override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
                    meanwhile.also { meanwhile = {} }()
                    return held.acquire(group, partition, owner, ttl)
                }
            }
            fun node(id: String) = accessWalkingWithMembership(
                "office",
                OFFICE,
                id,
                listOf(raised),
                Kernel(log),
                { log },
                leases,
                options,
                progressOf = { LogProgress(OFFICE, log, checkpoints, InMemoryFailureLedger()) },
                time = walkTime,
            )

            val walking = node("n-1")
            val stamping =
                AccessStamping(
                    "office",
                    listOf(raised),
                    Kernel(log),
                    { log.accessWalks },
                    options,
                    walking
                ).subscription
            appendStamped(log, ref, 1, "sales")
            passed()
            lateinit var read: LogEntry
            meanwhile = {
                appendStamped(log, ref, 2, "legal")
                read = log.readEntries(ref, 2).toList().single()
                val current = checkNotNull(log.accessWalks.walk(raised.type))
                log.accessWalks.replace(raised.type, current, current.claimed(schema, mapOf(0 to 2L))).assert().isTrue()
            }
            walking.maintain().assert().isFalse()
            // `wow.access` handles the commit it had read by then; the walk is left for any node.
            stamping.handle(stamping.decoder.decode(read.stream, read.position, null))
            passed()
            node("n-2").maintain().assert().isFalse()
            checkNotNull(log.accessWalks.walk(raised.type)).completed.assert().isTrue()
            val expected = AccessValues.ofStream(mapOf("department" to "new-legal"), Scope("alice"))
            log.read(ref).toList().map { it.access }.assert().containsExactly(expected, expected)
        }

    @Test
    fun `writers barrier caches passed heads, clears cache on new target registration, and treats all-zero heads as ready`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val checkpoints = CountingCheckpoints()
            val progress = LogProgress(OFFICE, log, checkpoints, InMemoryFailureLedger())
            val writers = AccessWalkWriters { progress }

            // All-zero / empty heads are immediately ready without querying checkpoints.
            writers.ready(type, AccessWalk.first("s", mapOf(0 to 0L))).assert().isTrue()
            writers.ready(type, AccessWalk.first("s", emptyMap())).assert().isTrue()
            checkpoints.listCalls.get().assert().isEqualTo(0)

            // Once passed, repeated checks for the same claim epoch hit cache.
            checkpoints.saveAll(CheckpointGroup.of(OFFICE), listOf(Checkpoint.of(AccessStamping.NAME, 0, 5L)))
            val walk = AccessWalk.first("s", mapOf(0 to 5L))
            writers.ready(type, walk).assert().isTrue()
            val callsAfterPass = checkpoints.listCalls.get()
            callsAfterPass.assert().isEqualTo(1)
            writers.ready(type, walk).assert().isTrue()
            checkpoints.listCalls.get().assert().isEqualTo(callsAfterPass)

            // Registering a new target clears the cached ready heads so the new writer is checked.
            writers.register(type, "wow.events.search.document")
            writers.ready(type, walk).assert().isFalse()
            checkpoints.saveAll(CheckpointGroup.of(OFFICE), listOf(Checkpoint.of("wow.events.search.document", 0, 5L)))
            writers.ready(type, walk).assert().isTrue()

            // A type with no LogProgress wired is immediately ready.
            AccessWalkWriters { null }.ready(type, walk).assert().isTrue()
        }

    @Test
    fun `the writers pass the log's heads read once a walk, not only the frontiers the walk was claimed at`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            unstamped(log, listOf("d-1"), "a", "b", "c", "d", "e")
            val head = checkNotNull(log.head(0))
            val checkpoints = CountingCheckpoints()
            val writers = AccessWalkWriters {
                LogProgress(OFFICE, log, checkpoints, InMemoryFailureLedger())
            }
            // Claimed at a frontier below the head (MongoDB, #8429): the streams between them committed before the
            // claim, and a writer that has not written them yet must not write them after the walk stamps.
            val walk = AccessWalk.first("s", mapOf(0 to head - 2))
            checkpoints.saveAll(CheckpointGroup.of(OFFICE), listOf(Checkpoint.of(AccessStamping.NAME, 0, head - 2)))
            writers.ready(type, walk).assert().isFalse()
            // The barrier is read once for the walk: a later commit does not move it on.
            unstamped(log, listOf("d-2"), "f")
            checkpoints.saveAll(CheckpointGroup.of(OFFICE), listOf(Checkpoint.of(AccessStamping.NAME, 0, head)))
            writers.ready(type, walk).assert().isTrue()
            // Claimed again at the same frontiers (new epoch): the log moved on above them, and the barrier is read anew.
            val reclaimed = walk.claimed("s", walk.heads)
            writers.ready(type, reclaimed).assert().isFalse()
            checkpoints.saveAll(
                CheckpointGroup.of(OFFICE),
                listOf(Checkpoint.of(AccessStamping.NAME, 0, checkNotNull(log.head(0)))),
            )
            writers.ready(type, reclaimed).assert().isTrue()
            // Another walk's barrier is read for it, not taken from the one before.
            unstamped(log, listOf("d-3"), "g")
            writers.ready(type, reclaimed.claimed("s", mapOf(0 to head - 1))).assert().isFalse()
        }

    @Test
    fun `what a walk may stamp is its confirmed barrier, whatever the Sinks passed since, and nothing for another claim`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            unstamped(log, listOf("d-1"), "a", "b")
            val head = checkNotNull(log.head(0))
            val checkpoints = InMemoryCheckpointStore()
            val writers = AccessWalkWriters {
                LogProgress(OFFICE, log, checkpoints, InMemoryFailureLedger())
            }
            suspend fun passes(position: Long) = checkpoints.saveAll(
                CheckpointGroup.of(OFFICE),
                listOf(AccessStamping.NAME, SINK).map { Checkpoint.of(it, 0, position) },
            )
            val walk = AccessWalk.first("s", mapOf(0 to head))
            // No Sink writes another store of the history: nothing is waited for.
            writers.passed(type, walk).assert().isNull()
            writers.register(type, SINK)
            writers.ready(type, walk).assert().isFalse()
            checkNotNull(writers.passed(type, walk)).holds(LogPosition(0, 1)).assert().isFalse()

            passes(head)
            writers.ready(type, walk).assert().isTrue()
            unstamped(log, listOf("d-2"), "c")
            passes(head + 1)
            checkNotNull(writers.passed(type, walk)).let {
                it.holds(LogPosition(0, head)).assert().isTrue()
                it.holds(LogPosition(0, head + 1)).assert().isFalse()
                it.holds(LogPosition(1, 1)).assert().isFalse()
            }
            val reclaimed = walk.claimed("s", walk.heads)
            checkNotNull(writers.passed(type, reclaimed)).holds(LogPosition(0, 1)).assert().isFalse()
            writers.ready(type, reclaimed).assert().isTrue()
            checkNotNull(writers.passed(type, reclaimed)).holds(LogPosition(0, head + 1)).assert().isTrue()

            // Without checkpoints at hand, nothing tells how far a Sink is.
            val blind = AccessWalkWriters { null }
            blind.register(type, SINK)
            blind.passed(type, walk).assert().isNull()
        }

    @Test
    fun `a walk claimed at frontiers all at 0 waits for the writers to pass the heads above them`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            unstamped(log, listOf("d-1"), "a", "b")
            val head = checkNotNull(log.head(0))
            val checkpoints = CountingCheckpoints()
            val writers = AccessWalkWriters {
                LogProgress(OFFICE, log, checkpoints, InMemoryFailureLedger())
            }
            // The first sequence still in flight with streams committed above it (MongoDB, #8429): not completed, and
            // its history reads hold those streams.
            val walk = AccessWalk.first("s", mapOf(0 to 0L))
            writers.ready(type, walk).assert().isFalse()
            checkpoints.saveAll(CheckpointGroup.of(OFFICE), listOf(Checkpoint.of(AccessStamping.NAME, 0, head)))
            writers.ready(type, walk).assert().isTrue()
        }

    @Test
    fun `a walk claimed again before its first page, at the same frontiers, waits for what was committed above them`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            unstamped(log, listOf("d-1"), "a", "b")
            // A sequence below them stays in flight (MongoDB, #8429).
            val stuck = object : WalkLog(log) {
                override suspend fun frontier(partition: Int): Long = 1
            }
            val leases = InMemoryLeaseStore()
            val checkpoints = InMemoryCheckpointStore()
            suspend fun passes(position: Long) =
                checkpoints.saveAll(CheckpointGroup.of(OFFICE), listOf(Checkpoint.of(AccessStamping.NAME, 0, position)))
            val walking = accessWalkingWithMembership(
                "office", OFFICE, "n-1", listOf(model), Kernel(stuck), { stuck }, leases, options,
                progressOf = { LogProgress(OFFICE, log, checkpoints, InMemoryFailureLedger()) },
                time = walkTime,
            )
            walking.maintain()
            val claimed = log.accessWalks.walk(type)!!
            leases.heartbeat(
                "service",
                "n-0",
                "n-0",
                1.hours,
                setOf(ModelMembership.groupOf(type, 1, "other")),
                "office#model",
            )
            unstamped(log, listOf("d-2"), "c")
            walking.maintain()
            leases.leave("service", "n-0", "office#model")

            passes(2)
            repeat(2) { walking.maintain() }
            log.accessWalks.walk(type)!!.let {
                it.epoch.assert().isEqualTo(claimed.epoch + 1)
                it.walked.assert().isEqualTo(0)
                it.completed.assert().isFalse()
            }
            passes(3)
            walking.maintain()
            log.accessWalks.walk(type)!!.walked.assert().isEqualTo(2)
            walking.pending(type).assert().isFalse()
        }

    @Test
    fun `a lagging type does not block another ready type in the same context`(): Unit = runBlocking {
        class Memo(val id: String) {
            var label: String? = null
        }
        data class Tag(val label: String)
        data class Tagged(val label: String)

        val labelAttr = AccessAttribute.single<Memo, String>("label", String::class.java)
        val memoModel = aggregate<Memo>("office", "memo") {
            initial { Memo(it.id) }
            decide<Tag>(Creation.ALLOWED) { _, command -> Decision.events(Tagged(command.label)) }
            evolve<Tagged> { label = it.label }
            access(labelAttr) { it.label }
        }
        val docLog = InMemoryEventLog(partitions = 1)
        val memoLog = InMemoryEventLog(partitions = 1)
        unstamped(docLog, listOf("d-1"), "sales")
        val memoRef = memoModel.type.ref("tenant", "m-1")
        memoLog.append(
            EventStreamRecord(
                ref = memoRef,
                version = 1,
                commandId = "mc-1",
                requestId = "mr-1",
                commandType = "office.memo.Tag",
                commitTime = 1_000L,
                events = listOf(EventRecord("office.memo.Tagged", 1, """{"label":"urgent"}""")),
                scope = Scope("alice"),
                access = null,
                appendId = "append-mr-1",
            ),
        ).assert().isInstanceOf(AppendOutcome.Committed::class.java)

        val docCheckpoints = InMemoryCheckpointStore()
        val memoCheckpoints = InMemoryCheckpointStore()
        val atHead = Checkpoint.of(AccessStamping.NAME, 0, checkNotNull(memoLog.head(0)))
        memoCheckpoints.saveAll(CheckpointGroup.of(OFFICE), listOf(atHead))
        // Two log groups of one context: one checkpoint group, each in its own store (#11118).
        val progressByType = mapOf(
            type to LogProgress(OFFICE, docLog, docCheckpoints, InMemoryFailureLedger()),
            memoModel.type to LogProgress(OFFICE, memoLog, memoCheckpoints, InMemoryFailureLedger()),
        )
        val logs = mapOf(type to docLog, memoModel.type to memoLog)
        val walking = accessWalkingWithMembership(
            "office",
            OFFICE,
            "n-1",
            listOf(model, memoModel),
            Kernel(docLog),
            logs::get,
            InMemoryLeaseStore(),
            options,
            progressOf = progressByType::get,
            time = walkTime,
        )
        // Document waits on wow.access; memo is ready and completes in the same maintain() run.
        walking.maintain().assert().isFalse()
        walking.pending(type).assert().isTrue()
        walking.pending(memoModel.type).assert().isFalse()
        memoLog.read(memoRef).toList().map { it.access }
            .assert().containsExactly(AccessValues.ofStream(mapOf("label" to "urgent"), Scope("alice")))
    }

    private companion object {
        /** The office context's log group, whose checkpoints the walks wait for. */
        val OFFICE = LeaseGroup.of("service", "office")

        /** The subscription of a Sink that writes an index of the streams. */
        const val SINK = "wow.events.search.document"
    }
}
