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

package me.ahoo.wow.runtime.matrix

import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.eachEvent
import me.ahoo.wow.runtime.StateCacheOptions
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.log.HandoffOptions
import me.ahoo.wow.runtime.matrix.SelfLogVersions.CART
import me.ahoo.wow.runtime.matrix.SelfLogVersions.FUNCTION
import me.ahoo.wow.runtime.matrix.SelfLogVersions.MARKED_FUNCTION
import me.ahoo.wow.runtime.matrix.SelfLogVersions.PROCESSOR
import me.ahoo.wow.runtime.matrix.SelfLogVersions.Recorder
import me.ahoo.wow.runtime.matrix.SelfLogVersions.SERVICE
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * One cell of the self-log family (#7611), end to end through real [ServiceNode]s sharing one [InMemoryBackends]:
 *
 * - `n-decides-on-n1` / `n1-decides-on-n`: one version commits to the shared log; a fresh node of the other version
 *   decides a command through its `CommandGateway` (`WaitCoordinator` -> `LocalExecution` -> `Executor` -> `Kernel`),
 *   asserting either every committed value reached `decide` or the caller received `CommandResult.Status.FAILED` with
 *   `ResultCodes.FAILED`, naming the unreadable event, and nothing committed.
 * - `n-cached-on-n1`: a node of N commits v1 so its `StateCache` holds the state, N+1 commits v2 to the shared log,
 *   and the same node of N (still holding the stale cached state, handoff probe disabled) executes both a mutating
 *   command and an unchanged command (`Decision.unchanged`), proving both reload the log before deciding.
 * - `n-handles-n1` / `n1-handles-n`: one version commits the row's event followed by a sentinel; a node of the other
 *   version runs own-context projection subscriptions (`onCart` for all cart events, and `onMarked` for `Marked` alone)
 *   over the shared log, asserting exact event + state delivery or visible parking.
 * - `snapshots`: both N -> N+1 and N+1 -> N write a real snapshot (`WaitPlan.SNAPSHOT`) and the other version loads
 *   with a cold cache, asserting incompatible state schemas/revisions fall back to log replay while fitting snapshots
 *   preserve every committed value.
 * - `snapshot-by-n-of-n1`: N+1 commits, a node of N, whose snapshot subscription runs, writes the snapshot of that commit
 *   (or parks the aggregate it cannot read), and a fresh node of N+1 decides on it with a cold cache, asserting that it
 *   decides on its own state: from the log wherever N's snapshot lacks a value, from the snapshot where it lacks none.
 */
internal class SelfLogCell(private val row: SelfLogRow, private val column: SelfLogColumn) {
    private val backends = InMemoryBackends(PARTITIONS)
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val commands = AtomicInteger()

    suspend fun answer(): SelfLogAnswer = try {
        when (column) {
            SelfLogColumn.N_DECIDES_ON_N1 -> nDecidesOnN1()
            SelfLogColumn.N_CACHED_ON_N1 -> nCachedOnN1()
            SelfLogColumn.N1_DECIDES_ON_N -> n1DecidesOnN()
            SelfLogColumn.N_HANDLES_N1 -> nHandlesN1()
            SelfLogColumn.N1_HANDLES_N -> n1HandlesN()
            SelfLogColumn.SNAPSHOTS -> snapshots()
            SelfLogColumn.SNAPSHOT_BY_N_OF_N1 -> snapshotByNOfN1()
        }
    } finally {
        nodes.forEach { it.stop() }
    }

    /** N+1 commits v1 to the shared log; a fresh node of N decides `SelfLogMark(2)` through its gateway. */
    private suspend fun nDecidesOnN1(): SelfLogAnswer {
        val ref = CART.ref(TENANT, "n-decides-on-n1")
        commitDirect(Version.N1, ref, SelfLogVersions.n1Command(row, 1))
        val recorder = Recorder()
        val nodeN = startedNode("n", Version.N, recorder)
        val result = execute(nodeN, ref.id, SelfLogMark(2))
        return checkNDecision(
            ref,
            result,
            recorder,
            expectedVersion = 1,
            expectedItems = listOf(SelfLogVersions.n1Item(row, 1))
        )
    }

    /**
     * N commits v1 (populating its `StateCache`), N+1 commits v2 directly to the shared log, and the SAME node of N
     * (with handoff probe paused so the stale cache entry stays in place) decides both a mutating command on one
     * aggregate and an unchanged command on a second aggregate.
     */
    private suspend fun nCachedOnN1(): SelfLogAnswer {
        val recorder = Recorder()
        val options = fastNodeOptions().copyWith(
            stateCache = StateCacheOptions(capacity = 64),
            handoff = HandoffOptions(probeInterval = 1.hours),
        )
        val nodeN = startedNode("n-cached", Version.N, recorder, options = options)

        // 1. Mutating command on stale cache: append hits version conflict, drops cache, reloads v2.
        val mutatingRef = CART.ref(TENANT, "n-cached-mutating")
        val firstMutating = execute(nodeN, mutatingRef.id, SelfLogMark(1))
        if (firstMutating.status != CommandResult.Status.SUCCEEDED || firstMutating.version != 1) {
            throw AssertionError("${row.key} × ${column.key}: initial v1 commit on N failed: $firstMutating")
        }
        commitDirect(Version.N1, mutatingRef, SelfLogVersions.n1Command(row, 2))
        recorder.seen.clear()
        val mutatingResult = execute(nodeN, mutatingRef.id, SelfLogMark(3))
        val expectedAfterV2 = listOf("mark:1", SelfLogVersions.n1Item(row, 2))
        val mutatingAnswer = checkNDecision(
            mutatingRef,
            mutatingResult,
            recorder,
            expectedVersion = 2,
            expectedItems = expectedAfterV2
        )

        // 2. Unchanged command (`Decision.unchanged`) on stale cache: next-version slot check sees v2, reloads v2.
        val unchangedRef = CART.ref(TENANT, "n-cached-unchanged")
        val firstUnchanged = execute(nodeN, unchangedRef.id, SelfLogMark(1))
        if (firstUnchanged.status != CommandResult.Status.SUCCEEDED || firstUnchanged.version != 1) {
            throw AssertionError("${row.key} × ${column.key}: initial v1 commit on N failed: $firstUnchanged")
        }
        commitDirect(Version.N1, unchangedRef, SelfLogVersions.n1Command(row, 2))
        recorder.seen.clear()
        val unchangedResult = execute(nodeN, unchangedRef.id, SelfLogProbe(3))
        val unchangedAnswer = checkNDecision(
            unchangedRef,
            unchangedResult,
            recorder,
            expectedVersion = 2,
            expectedItems = expectedAfterV2,
            commitsOnSuccess = false,
        )

        return combine(mutatingAnswer, unchangedAnswer)
    }

    /** N commits `ItemAdded(1)` to the shared log; a fresh node of N+1 decides `SelfLogMark(2)` through its gateway. */
    private suspend fun n1DecidesOnN(): SelfLogAnswer {
        val ref = CART.ref(TENANT, "n1-decides-on-n")
        commitDirect(Version.N, ref, SelfLogAdd(1))
        val recorder = Recorder()
        val nodeN1 = startedNode("n1", Version.N1, recorder)
        val result = execute(nodeN1, ref.id, SelfLogMark(2))
        if (result.status != CommandResult.Status.SUCCEEDED) {
            return SelfLogAnswer.Altered("n1 failed to decide on N's commit: $result")
        }
        val seen = recorder.seen.lastOrNull()
            ?: return SelfLogAnswer.Altered("n1 committed without calling decide")
        if (row == SelfLogRow.RETIRED) {
            return if (seen.items.isEmpty()) {
                SelfLogAnswer.ValueSkipped("n1 skipped retired ${SelfLogVersions.ITEM_ADDED}@1")
            } else {
                SelfLogAnswer.Altered("retired n1 unexpectedly saw ${seen.items}")
            }
        }
        if (seen.items != listOf("item:1")) {
            return SelfLogAnswer.Lost("n1 saw ${seen.items}, expected [item:1]")
        }
        if (row.changesStateSchema && seen.label != "v2:1") {
            return SelfLogAnswer.Altered("n1 saw label=${seen.label}, expected v2:1")
        }
        val promisedEvent = SelfLogVersions.n1EventOfN(row, 1)
        val decoded = recorder.evolved.filterNot { it is SelfLogEvent.Marked }.distinct()
        if (decoded != listOf(promisedEvent)) {
            return SelfLogAnswer.Altered("n1 evolved $decoded, promised [$promisedEvent]")
        }
        return skippedFields(ref, decoded, "n1") ?: SelfLogAnswer.Delivered
    }

    /**
     * N+1 commits its row event + sentinel to the shared log; a node of N runs both an all-event projection (`onCart`)
     * and a `Marked`-only projection (`onMarked`) against its own context's log.
     */
    private suspend fun nHandlesN1(): SelfLogAnswer {
        val ref = CART.ref(TENANT, "n-handles-n1")
        commitDirect(Version.N1, ref, SelfLogVersions.n1Command(row, 1))
        commitDirect(Version.N1, ref, SelfLogMark(SENTINEL))

        val received = CopyOnWriteArrayList<Pair<SelfLogEvent, List<String>>>()
        val markedSeen = CopyOnWriteArrayList<List<String>>()
        val subscriptions = ownSubscriptions(received, markedSeen)
        val nodeN = startedNode("n-sub", Version.N, Recorder(), subscriptions = subscriptions, withSubscriptions = true)

        val expectedMarkedCount = if (row == SelfLogRow.RETIRED) 2 else 1
        eventually {
            received.any { it.first == SelfLogEvent.Marked(SENTINEL) } ||
                nodeN.parked.get(CART_SUB, ref) != null
        }
        eventually {
            markedSeen.size >= expectedMarkedCount || nodeN.parked.get(MARKED_SUB, ref) != null
        }

        val cartParked = nodeN.parked.get(CART_SUB, ref) != null
        val markedParked = nodeN.parked.get(MARKED_SUB, ref) != null
        if (cartParked && markedParked) {
            return SelfLogAnswer.FailedVisibly
        }
        if (cartParked != markedParked) {
            return SelfLogAnswer.Altered(
                "inconsistent parking on N: onCart parked=$cartParked, onMarked parked=$markedParked",
            )
        }
        val expectedEvent = SelfLogVersions.nEventOfN1(row, 1)
            ?: return SelfLogAnswer.Lost("N subscription did not park on unreadable ${row.key}; received=$received")
        val nonSentinel = received.filterNot { it.first == SelfLogEvent.Marked(SENTINEL) }
        val expectedState = listOf(SelfLogVersions.n1Item(row, 1))
        if (nonSentinel.map { it.first } != listOf(expectedEvent)) {
            return SelfLogAnswer.Altered("N received ${nonSentinel.map { it.first }}, expected [$expectedEvent]")
        }
        if (nonSentinel.single().second != expectedState) {
            return SelfLogAnswer.Altered("N handler saw state ${nonSentinel.single().second}, expected $expectedState")
        }
        if (markedSeen.last() != expectedState + "mark:$SENTINEL") {
            return SelfLogAnswer.Altered(
                "onMarked saw ${markedSeen.last()}, expected ${expectedState + "mark:$SENTINEL"}"
            )
        }
        return skippedFields(ref, nonSentinel.map { it.first }, "n subscription") ?: SelfLogAnswer.Delivered
    }

    /** N commits `ItemAdded(1)` + sentinel; a node of N+1 runs an own-context projection over the shared log. */
    private suspend fun n1HandlesN(): SelfLogAnswer {
        val ref = CART.ref(TENANT, "n1-handles-n")
        commitDirect(Version.N, ref, SelfLogAdd(1))
        commitDirect(Version.N, ref, SelfLogMark(SENTINEL))

        val received = CopyOnWriteArrayList<Pair<SelfLogEvent, ObservedState>>()
        val markedSeen = CopyOnWriteArrayList<ObservedState>()
        val subscriptions = ownSubscriptionsV2(received, markedSeen)
        val nodeN1 = startedNode(
            "n1-sub",
            Version.N1,
            Recorder(),
            subscriptions = subscriptions,
            withSubscriptions = true
        )

        eventually {
            received.any { it.first == SelfLogEvent.Marked(SENTINEL) } ||
                nodeN1.parked.get(CART_SUB, ref) != null
        }
        if (nodeN1.parked.get(CART_SUB, ref) != null) {
            return SelfLogAnswer.FailedVisibly
        }
        val nonSentinel = received.filterNot { it.first == SelfLogEvent.Marked(SENTINEL) }
        if (row == SelfLogRow.RETIRED) {
            return if (nonSentinel.isEmpty()) {
                SelfLogAnswer.ValueSkipped("n1 subscription skipped retired ${SelfLogVersions.ITEM_ADDED}@1")
            } else {
                SelfLogAnswer.Altered("retired n1 subscription unexpectedly received $nonSentinel")
            }
        }
        val promised = SelfLogVersions.n1EventOfN(row, 1)
        if (nonSentinel.map { it.first } != listOf(promised)) {
            return SelfLogAnswer.Altered("n1 received ${nonSentinel.map { it.first }}, promised [$promised]")
        }
        val state = nonSentinel.single().second
        if (state.items != listOf("item:1")) {
            return SelfLogAnswer.Altered("n1 handler saw state ${state.items}, expected [item:1]")
        }
        if (row.changesStateSchema && state.label != "v2:1") {
            return SelfLogAnswer.Altered("n1 handler saw label=${state.label}, expected v2:1")
        }
        return skippedFields(ref, nonSentinel.map { it.first }, "n1 subscription") ?: SelfLogAnswer.Delivered
    }

    /**
     * Both directions over the shared snapshot store:
     * 1. N writes a snapshot (`WaitPlan.SNAPSHOT`), stops, and a cold node of N+1 loads and decides.
     * 2. N+1 writes a snapshot (`WaitPlan.SNAPSHOT`), stops, and a cold node of N loads and decides.
     */
    private suspend fun snapshots(): SelfLogAnswer =
        combine(snapshotNToN1(), snapshotN1ToN())

    private suspend fun snapshotNToN1(): SelfLogAnswer {
        val ref = CART.ref(TENANT, "snap-n-to-n1")
        val writer = startedNode("snap-writer-n", Version.N, Recorder())
        val written = execute(writer, ref.id, SelfLogAdd(1), wait = WaitPlan.SNAPSHOT.within(5.seconds))
        if (written.status != CommandResult.Status.SUCCEEDED) {
            throw AssertionError("${row.key} × snapshots: N snapshot write failed: $written")
        }
        writer.stop()

        val recorder = Recorder()
        val reader = startedNode("snap-reader-n1", Version.N1, recorder)
        val result = execute(reader, ref.id, SelfLogMark(2))
        reader.stop()
        return checkSnapshotLoad(
            result = result,
            recorder = recorder,
            expectedItems = listOf("item:1"),
            expectedLabel = if (row.changesStateSchema) "v2:1" else null,
            who = "N+1 over N's snapshot",
        )
    }

    private suspend fun snapshotN1ToN(): SelfLogAnswer {
        val ref = CART.ref(TENANT, "snap-n1-to-n")
        val writer = startedNode("snap-writer-n1", Version.N1, Recorder())
        val written = execute(
            writer,
            ref.id,
            SelfLogVersions.n1Command(row, 1),
            wait = WaitPlan.SNAPSHOT.within(5.seconds),
        )
        if (written.status != CommandResult.Status.SUCCEEDED) {
            throw AssertionError("${row.key} × snapshots: N+1 snapshot write failed: $written")
        }
        writer.stop()

        val recorder = Recorder()
        val reader = startedNode("snap-reader-n", Version.N, recorder)
        val result = execute(reader, ref.id, SelfLogMark(2))
        reader.stop()
        return checkSnapshotLoad(
            result = result,
            recorder = recorder,
            expectedItems = listOf(SelfLogVersions.n1OwnItem(row, 1)),
            expectedLabel = null,
            who = "N over N+1's snapshot",
        )
    }

    /**
     * N+1 commits v1, a node of N owns the partitions and writes its snapshot, and a cold node of N+1 decides; what N
     * left out of the snapshot of an aggregate no command comes for is back once N+1 rebuilt it ([checkIdleSnapshot]).
     */
    private suspend fun snapshotByNOfN1(): SelfLogAnswer {
        // The service as it ran before the upgrade: a node that finds a log no node claimed walks it, and rewrites its
        // snapshots, which is no part of an upgrade.
        startedNode("snap-before-n", Version.N, Recorder()).let { before ->
            execute(before, "snap-before", SelfLogAdd(0), wait = WaitPlan.SNAPSHOT.within(5.seconds))
            before.stop()
        }
        val ref = CART.ref(TENANT, "snap-n-of-n1")
        val idle = CART.ref(TENANT, "snap-n-of-n1-idle")
        listOf(ref, idle).forEach { commitDirect(Version.N1, it, SelfLogVersions.n1Command(row, 1)) }
        val between = startedNode("snap-between-n", Version.N, Recorder())
        val snapshots = backends.backends(CART.context).snapshots!!.primary
        eventually {
            listOf(ref, idle).all { snapshots.load(it)?.version == 1 || between.parked.get(SNAPSHOT_SUB, it) != null }
        }
        between.stop()

        val recorder = Recorder()
        val reader = startedNode("snap-after-n1", Version.N1, recorder)
        val result = execute(reader, ref.id, SelfLogMark(2))
        val loaded = checkSnapshotLoad(
            result = result,
            recorder = recorder,
            expectedItems = listOf(SelfLogVersions.n1OwnItem(row, 1)),
            expectedLabel = if (row.changesStateSchema) "v2:1" else null,
            who = "N+1 over N's snapshot of its own commit",
            replays = row.changesStateSchema || row.unreadByN || row.leftOutByN,
        )
        if (row.leftOutByN) {
            reader.context(CART.context).snapshotMaintenance!!.maintain()
        }
        reader.stop()
        return if (loaded == SelfLogAnswer.Delivered && row.leftOutByN) checkIdleSnapshot(snapshots, idle) else loaded
    }

    /** The stored snapshot of [ref], which lists and counts read, once a node of N+1 ran its snapshot maintenance. */
    private suspend fun checkIdleSnapshot(snapshots: SnapshotStore, ref: AggregateRef): SelfLogAnswer {
        val stored = snapshots.load(ref) ?: return SelfLogAnswer.Lost("no snapshot of $ref is stored")
        val item = SelfLogVersions.n1OwnItem(row, 1)
        return when {
            " without " in stored.schemaFingerprint ->
                SelfLogAnswer.Altered("N+1 left N's snapshot of its commit in place: ${stored.schemaFingerprint}")

            "\"$item\"" !in stored.state ->
                SelfLogAnswer.Lost("the snapshot N+1 rebuilt holds no $item: ${stored.state}")

            else -> SelfLogAnswer.Delivered
        }
    }

    private fun checkSnapshotLoad(
        result: CommandResult,
        recorder: Recorder,
        expectedItems: List<String>,
        expectedLabel: String?,
        who: String,
        replays: Boolean = row.changesStateSchema,
    ): SelfLogAnswer {
        if (result.status != CommandResult.Status.SUCCEEDED) {
            return SelfLogAnswer.Altered("$who failed to decide: $result")
        }
        val seen = recorder.seen.lastOrNull()
            ?: return SelfLogAnswer.Altered("$who committed without calling decide")
        if (seen.items != expectedItems) {
            return SelfLogAnswer.Lost("$who saw ${seen.items}, expected $expectedItems")
        }
        val replayed = recorder.evolved.filterNot { it is SelfLogEvent.Marked }
        return when {
            replays && (replayed.isEmpty() || (expectedLabel != null && seen.label != expectedLabel)) ->
                SelfLogAnswer.Altered("$who reused an incompatible snapshot (label=${seen.label}, replayed=$replayed)")

            !replays && replayed.isNotEmpty() ->
                SelfLogAnswer.Altered("$who unnecessarily replayed over a fitting snapshot: $replayed")

            else -> SelfLogAnswer.Delivered
        }
    }

    /**
     * Checks the outcome of a command sent to Node N over a log holding N+1's commit at [expectedVersion].
     * Verifies both the caller's [CommandResult] (open point #1) and that nothing was committed on failure.
     */
    private suspend fun checkNDecision(
        ref: AggregateRef,
        result: CommandResult,
        recorder: Recorder,
        expectedVersion: Int,
        expectedItems: List<String>,
        commitsOnSuccess: Boolean = true,
    ): SelfLogAnswer {
        val logVersion = backends.backends(CART.context).log.read(ref).toList().size
        if (result.status == CommandResult.Status.FAILED) {
            return checkNFailedDecision(result, expectedVersion, logVersion)
        }
        if (result.status != CommandResult.Status.SUCCEEDED) {
            return SelfLogAnswer.Altered("unexpected command status: $result")
        }
        val expectedAfter = if (commitsOnSuccess) expectedVersion + 1 else expectedVersion
        if (logVersion != expectedAfter) {
            return SelfLogAnswer.Altered("succeeded command left log version $logVersion, expected $expectedAfter")
        }
        val seen = recorder.seen.lastOrNull()
            ?: return SelfLogAnswer.Altered("command succeeded without calling decide")
        if (seen.items != expectedItems) {
            return SelfLogAnswer.Lost("N decided on stale/incomplete state ${seen.items}, expected $expectedItems")
        }
        return skippedFields(ref, recorder.evolved, "n") ?: SelfLogAnswer.Delivered
    }

    private fun checkNFailedDecision(
        result: CommandResult,
        expectedVersion: Int,
        logVersion: Int,
    ): SelfLogAnswer {
        val error = result.error
            ?: return SelfLogAnswer.Altered("command failed without error payload: $result")
        if (error.code != ResultCodes.FAILED) {
            return SelfLogAnswer.Altered("expected ${ResultCodes.FAILED}, got ${error.code}: ${error.message}")
        }
        if (logVersion != expectedVersion) {
            return SelfLogAnswer.Altered("failed command still changed log version $expectedVersion -> $logVersion")
        }
        val unread = SelfLogVersions.unreadByN(row)
        if (unread != null) {
            val (name, revision) = unread
            val msg = error.message
            if (!msg.contains(name) || !msg.contains("revision $revision") || !msg.contains("committed nothing")) {
                return SelfLogAnswer.Altered("failure message did not name unreadable $name@$revision: $msg")
            }
        }
        return SelfLogAnswer.FailedVisibly
    }

    /**
     * Compares every non-null field stored in [ref]'s log events against the corresponding [decoded] event; returns
     * [SelfLogAnswer.ValueSkipped] naming the first field omitted by the reader, or null when every stored field was
     * preserved.
     */
    private suspend fun skippedFields(
        ref: AggregateRef,
        decoded: List<SelfLogEvent>,
        who: String,
    ): SelfLogAnswer.ValueSkipped? {
        val byN = decoded.associateBy { it.n }
        val streams = backends.backends(CART.context).log.read(ref).toList()
        for (stream in streams) {
            for (stored in stream.events) {
                val storedTree = WowJson.mapper.readTree(stored.body) as? ObjectNode ?: continue
                val n = storedTree.get("n")?.asInt() ?: continue
                val received = byN[n] ?: continue
                val receivedTree = WowJson.mapper.valueToTree<ObjectNode>(received)
                val missing = storedTree.properties()
                    .filter { !it.value.isNull && !receivedTree.has(it.key) }
                    .map { it.key }
                    .sorted()
                    .firstOrNull()
                if (missing != null) {
                    val detail = "$who skipped field $missing of ${stored.name}@${stored.revision}"
                    return SelfLogAnswer.ValueSkipped(detail)
                }
            }
        }
        return null
    }

    private fun combine(first: SelfLogAnswer, second: SelfLogAnswer): SelfLogAnswer = when {
        first is SelfLogAnswer.Lost -> first
        second is SelfLogAnswer.Lost -> second
        first is SelfLogAnswer.Altered -> first
        second is SelfLogAnswer.Altered -> second
        first == second -> first
        else -> SelfLogAnswer.Altered("mutating answered $first while unchanged answered $second")
    }

    private suspend fun commitDirect(version: Version, ref: AggregateRef, body: Any) {
        val log = backends.backends(CART.context).log
        val model = SelfLogVersions.model(row, version)
        val id = commands.incrementAndGet()
        val outcome = Kernel(log).execute(model, Command("c-$id", "r-$id", ref, body))
        if (outcome !is CommandOutcome.Committed) {
            throw AssertionError("${row.key} × ${column.key}: direct commit of $body on $version was $outcome")
        }
    }

    private suspend fun startedNode(
        name: String,
        version: Version,
        recorder: Recorder,
        options: ServiceNodeOptions = fastNodeOptions(),
        subscriptions: SubscriptionFactory = SubscriptionFactory.NONE,
        withSubscriptions: Boolean = false,
    ): ServiceNode {
        val model = SelfLogVersions.model(row, version, recorder)
        val manifest = SelfLogVersions.manifest(row, version, model, withSubscriptions)
        val node = ServiceNode(
            SERVICE,
            name,
            "$name.internal:9090",
            listOf(model),
            manifest,
            backends,
            channel,
            options = options,
            subscriptions = subscriptions,
        )
        nodes += node
        channel.bind(node.address, node.forwardHandler)
        node.start()
        return node
    }

    private suspend fun execute(
        node: ServiceNode,
        id: String,
        body: Any,
        wait: WaitPlan = WaitPlan.COMMITTED.within(5.seconds),
    ): CommandResult = node.gateway.execute(
        ServerCommandRequest(
            context = CART.context,
            aggregate = CART.name,
            command = body.javaClass.simpleName,
            body = CommandBody.Value(body),
            caller = Caller(TENANT),
            aggregateId = id,
            wait = wait,
        ),
    )

    private fun ownSubscriptions(
        received: CopyOnWriteArrayList<Pair<SelfLogEvent, List<String>>>,
        markedSeen: CopyOnWriteArrayList<List<String>>,
    ): SubscriptionBindings {
        val onCart = ProcessorBinding.project<SelfLogCart>(
            PROCESSOR,
            FUNCTION,
            SelfLogCart::class.java,
            eventType = SelfLogEvent::class.java,
        ) { event, context ->
            eachEvent(event, SelfLogEvent::class.java, context) { typed, _ ->
                received += typed.event to typed.state.items.toList()
            }
        }
        val onMarked = ProcessorBinding.project<SelfLogCart>(
            PROCESSOR,
            MARKED_FUNCTION,
            SelfLogCart::class.java,
            eventType = SelfLogEvent.Marked::class.java,
        ) { event, context ->
            eachEvent(event, SelfLogEvent.Marked::class.java, context) { typed, _ ->
                markedSeen += typed.state.items.toList()
            }
        }
        return SubscriptionBindings(mapOf(CART.context to listOf(onCart, onMarked)))
    }

    private fun ownSubscriptionsV2(
        received: CopyOnWriteArrayList<Pair<SelfLogEvent, ObservedState>>,
        markedSeen: CopyOnWriteArrayList<ObservedState>,
    ): SubscriptionBindings {
        val stateClass = if (row.changesStateSchema) SelfLogCartV2::class.java else SelfLogCart::class.java
        val onCart = ProcessorBinding.project(
            PROCESSOR,
            FUNCTION,
            stateClass,
            eventType = SelfLogEvent::class.java,
        ) { event, context ->
            eachEvent(event, SelfLogEvent::class.java, context) { typed, _ ->
                val label = (typed.state as? SelfLogCartV2)?.label
                received += typed.event to ObservedState(typed.state.items.toList(), label)
            }
        }
        val onMarked = ProcessorBinding.project(
            PROCESSOR,
            MARKED_FUNCTION,
            stateClass,
            eventType = SelfLogEvent.Marked::class.java,
        ) { event, context ->
            eachEvent(event, SelfLogEvent.Marked::class.java, context) { typed, _ ->
                val label = (typed.state as? SelfLogCartV2)?.label
                markedSeen += ObservedState(typed.state.items.toList(), label)
            }
        }
        return SubscriptionBindings(mapOf(CART.context to listOf(onCart, onMarked)))
    }

    private companion object {
        const val PARTITIONS = 2
        const val TENANT = "t"
        const val SENTINEL = 0
        val CART_SUB = SubscriptionId(CART.context, "$PROCESSOR.$FUNCTION")
        val MARKED_SUB = SubscriptionId(CART.context, "$PROCESSOR.$MARKED_FUNCTION")
        val SNAPSHOT_SUB = SubscriptionId(CART.context, SystemSubscriptions.SNAPSHOT)
    }
}
