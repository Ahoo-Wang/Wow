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

package me.ahoo.wow.runtime.snapshot

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.StateCacheOptions
import me.ahoo.wow.runtime.access.AccessStamping
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LIFECYCLE_BODIES
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.state.KernelStateReads
import me.ahoo.wow.runtime.state.StateReplayLimitException
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.SnapshotLoaded.Outcome
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * Quiet aggregates whose snapshot was discarded for its schema fingerprint or left-out mark (#10332):
 * a load or history read that had to replay the log hands that one snapshot over to be rewritten in the background,
 * so the second load past an empty cache goes on from it.
 */
class QuietSnapshotRefreshTest {
    data class Add(val amount: Int)
    data class Added(val amount: Int)
    data class AddedV2(val amount: Int)
    data class Check(val reject: Boolean = true)

    /** The earlier release's state. */
    class TallyBefore {
        var total: Int = 0
    }

    /** The newer release's state: gained an optional field at the same state revision. */
    class TallyAfter(var total: Int = 0, var urgent: Boolean = false)

    private class CountingLog(private val delegate: EventLog = InMemoryEventLog(2)) : EventLog by delegate {
        val streamsRead = AtomicInteger()

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            delegate.read(ref, fromVersion, toVersion).onEach { streamsRead.incrementAndGet() }

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
            delegate.readTail(ref, fromVersion, earlier).also { streamsRead.addAndGet(it.streams.size) }
    }

    private val log = CountingLog()
    private val snapshots = InMemorySnapshotStore()
    private val checkpoints = InMemoryCheckpointStore()
    private val leases = InMemoryLeaseStore()
    private val ledger = InMemoryFailureLedger()
    private val reservations = InMemoryReservationStore()
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val loads = CopyOnWriteArrayList<ObservedEvent.SnapshotLoaded>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is ObservedEvent.SnapshotLoaded) loads += event
        }
    }

    private val backends = object : BackendFactory {
        override fun backends(context: String): ContextBackends = ContextBackends(
            log = log,
            checkpoints = checkpoints,
            leases = leases,
            ledger = ledger,
            snapshots = SnapshotTargets.single(snapshots),
            reservations = reservations,
        )
    }

    /** [HISTORY] commits of 1 to [ref] by a release of [model], and the snapshot it writes of the last. */
    private suspend fun <S : Any> history(ref: AggregateRef, model: AggregateModel<S>) {
        val codec = EventCodec()
        val kernel = Kernel(log, codec)
        val last = (1..HISTORY).map {
            val add = Command("c-${ref.id}-$it", "r-${ref.id}-$it", ref, Add(1))
            kernel.execute(model, add) as CommandOutcome.Committed
        }.last()
        snapshots.save(
            codec.snapshotOf(
                model,
                ref,
                codec.stateText(last.state),
                last.stream.version,
                last.stream.scope,
                last.first!!.eventTime,
                last.stream.commitTime,
                appendId = last.stream.appendId,
                access = emptyMap(),
                leftOut = last.leftOut,
            ),
        ).written.assert().isTrue()
    }

    private suspend fun fingerprintOf(ref: AggregateRef): String = snapshots.load(ref)!!.schemaFingerprint

    @Test
    fun `loading a quiet aggregate twice from a snapshot of another shape rewrites it so the second load skips replay`() =
        scenario {
            val ref = TALLY.ref(TENANT, "quiet-1")
            val control = TALLY.ref(TENANT, "control-1")
            history(ref, beforeModel())
            history(control, afterModel())
            fingerprintOf(ref).assert().isNotEqualTo(fingerprintOf(control))
            val node = startNode("after", afterModel())
            fingerprintOf(ref).assert().isNotEqualTo(fingerprintOf(control))
            val fitting = streamsReadBy(node, control)
            fitting.assert().isEqualTo(1)

            // First load: discards the old snapshot, replays the whole history, has the snapshot written again.
            streamsReadBy(node, ref).assert().isGreaterThanOrEqualTo(HISTORY)
            outcomes().assert().containsExactly(Outcome.DISCARDED)
            eventually { fingerprintOf(ref) == fingerprintOf(control) }

            // Second load, nothing cached: reads no more of the log than one with a fitting snapshot.
            streamsReadBy(node, ref).assert().isEqualTo(fitting)
            outcomes().assert().containsExactly(Outcome.HIT)
            snapshots.load(ref)!!.state.assert().contains("\"total\":$HISTORY")
        }

    /**
     * No node leaves a field out by a name its class no longer has. The event has an upgrade, for else the model alone
     * says that no class reads the field, whatever the name's class.
     */
    @Test
    fun `loading a quiet aggregate with a left-out mark naming a moved class rewrites it with this node's mark`() =
        scenario {
            val ref = TALLY.ref(TENANT, "moved-1")
            val model = upgradedModel()
            history(ref, model)
            val last = log.read(ref, HISTORY).toList().single()
            log.append(
                last.copyWith(
                    version = HISTORY + 1,
                    commandId = "c-legacy",
                    requestId = "r-legacy",
                    events = listOf(EventRecord(ADDED, 2, """{"amount":2,"legacy":99}""")),
                ),
            )
            val plain = fingerprintOf(ref)
            val moved = snapshots.load(ref)!!.copyWith(
                version = HISTORY + 1,
                state = """{"total":${HISTORY + 2},"urgent":false}""",
                schemaFingerprint = "$plain without Added:com.old.pkg.MovedAdded.legacy",
            )
            snapshots.save(moved).written.assert().isTrue()
            val node = startNode("moved", model)

            streamsReadBy(node, ref).assert().isGreaterThanOrEqualTo(HISTORY)
            outcomes().assert().containsExactly(Outcome.DISCARDED)
            eventually { fingerprintOf(ref) == "$plain without Added:${AddedV2::class.java.name}.legacy" }

            // The snapshot's own stream alone, which proves it.
            streamsReadBy(node, ref).assert().isEqualTo(1)
            outcomes().assert().containsExactly(Outcome.HIT)
        }

    @Test
    fun `a history read refused with replay-too-long hands the aggregate over so a later read succeeds`() = scenario {
        val ref = TALLY.ref(TENANT, "long-1")
        history(ref, beforeModel())
        val before = fingerprintOf(ref)
        val node = startNode("bounded", afterModel())
        val kernel = node.context(TALLY.context).kernel
        val reads = KernelStateReads(
            node.registry,
            mapOf(TALLY.context to KernelStateReads.ContextReads(kernel, snapshots)),
            maxReplay = 5,
        )
        assertThrows<StateReplayLimitException> { reads.at(ref, HISTORY) }
        // Written again with no limit on the replay.
        eventually { fingerprintOf(ref) != before }
        reads.at(ref, HISTORY)!!.version.assert().isEqualTo(HISTORY)
    }

    private fun scenario(steps: suspend () -> Unit): Unit = runBlocking {
        try {
            steps()
        } finally {
            nodes.forEach { it.stop() }
        }
    }

    /** The streams of the log a load of [ref] on [node] reads, which leaves its outcome in [loads]. */
    private suspend fun streamsReadBy(node: ServiceNode, ref: AggregateRef): Int {
        loads.clear()
        log.streamsRead.set(0)
        rejectCheck(node, ref)
        return log.streamsRead.get()
    }

    /** How the loads of a cache miss ended since [loads] was cleared. */
    private fun outcomes(): List<Outcome> = loads.map { it.outcome }

    /** A load that commits nothing: a commit would have the snapshot subscription write the snapshot. */
    private suspend fun rejectCheck(node: ServiceNode, ref: AggregateRef) {
        val result = node.gateway.execute(
            ServerCommandRequest(
                context = TALLY.context,
                aggregate = TALLY.name,
                command = Check::class.java.simpleName,
                body = CommandBody.Value(Check(reject = true)),
                caller = Caller(TENANT),
                aggregateId = ref.id,
                wait = WaitPlan.COMMITTED.within(5.seconds),
            ),
        )
        result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
    }

    private suspend fun startNode(
        name: String,
        model: AggregateModel<*>,
    ): ServiceNode {
        val options = fastNodeOptions().copyWith(
            stateCache = StateCacheOptions(capacity = 0),
        )
        val node = ServiceNode(
            SERVICE,
            name,
            "$name.internal:9090",
            listOf(model),
            manifest(model),
            backends,
            channel,
            options = options,
            observer = observer,
        )
        nodes += node
        channel.bind(node.address, node.forwardHandler)
        node.start()
        awaitCaughtUp()
        return node
    }

    /**
     * Waits until built-in subscriptions (`wow.snapshot`, `wow.access`) finish scanning the pre-seeded log so their
     * startup `kernel.streamAt` / log reads cannot run concurrently with [streamsReadBy] measurements.
     */
    private suspend fun awaitCaughtUp() {
        val group = CheckpointGroup(LeaseGroup(SERVICE, TALLY.context))
        val subscriptions = listOf(SystemSubscriptions.SNAPSHOT, AccessStamping.NAME)
        eventually {
            (0 until log.partitions).all { partition ->
                val head = log.head(partition) ?: return@all true
                subscriptions.all { sub ->
                    (checkpoints.loadCheckpoint(group, sub, partition)?.position ?: 0L) >= head
                }
            }
        }
    }

    private fun beforeModel(): AggregateModel<TallyBefore> = aggregate(TALLY.context, TALLY.name) {
        initial { TallyBefore() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added>(ADDED) { total += it.amount }
        decide<Check>(Creation.NONE) { _, _ -> Decision.reject("check", "noop") }
    }

    private fun afterModel(): AggregateModel<TallyAfter> = aggregate(TALLY.context, TALLY.name) {
        initial { TallyAfter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added>(ADDED) { total += it.amount }
        decide<Check>(Creation.NONE) { _, _ -> Decision.reject("check", "noop") }
    }

    private fun upgradedModel(): AggregateModel<TallyAfter> = aggregate(TALLY.context, TALLY.name) {
        initial { TallyAfter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(AddedV2(body.amount)) }
        evolve<AddedV2>(ADDED, revision = 2) { total += it.amount }
        upgrade<AddedV2>(1) { it }
        decide<Check>(Creation.NONE) { _, _ -> Decision.reject("check", "noop") }
    }

    private fun manifest(model: AggregateModel<*>): Manifest {
        val prefix = "${TALLY.context}.${TALLY.name}"
        val commands = model.commandTypes.filter { it.name.startsWith("$prefix.") }
        val events = listOf(Added::class.java, AddedV2::class.java)
            .mapNotNull { type -> runCatching { model.eventType(type) }.getOrNull() }

        fun simple(name: String) = name.substringAfterLast('.')
        return Manifest(
            service = ServiceInfo("shop-service"),
            contexts = listOf(
                ContextManifest(
                    TALLY.context,
                    aggregates = listOf(
                        AggregateManifest(
                            TALLY.name,
                            state = StateManifest(schema = Manifest.schemaRef(prefix)),
                            commands = commands.map {
                                CommandManifest(
                                    simple(it.name),
                                    schema = Manifest.schemaRef(it.name),
                                    creation = if (it.type == Check::class.java) Creation.NONE else Creation.ALLOWED,
                                )
                            } + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(TALLY.context, TALLY.name, it) },
                            events = events.map {
                                EventManifest(
                                    simple(it.name),
                                    revision = it.revision,
                                    schema = Manifest.schemaRef(it.name),
                                )
                            },
                            snapshot = SnapshotManifest(stateRevision = model.stateRevision),
                        ),
                    ),
                ),
            ),
            defs = buildMap {
                put(prefix, mapOf("type" to "object", CLASS_KEYWORD to model.stateType.name))
                commands.forEach { put(it.name, mapOf("type" to "object", CLASS_KEYWORD to it.type.name)) }
                events.forEach { put(it.name, mapOf("type" to "object", CLASS_KEYWORD to it.type.name)) }
                putAll(LIFECYCLE_BODIES)
            },
        )
    }

    private companion object {
        const val SERVICE = "shop-service"
        val TALLY = AggregateType("shop", "tally")
        const val ADDED = "shop.tally.Added"
        const val TENANT = "t"
        const val HISTORY = 300
    }
}
