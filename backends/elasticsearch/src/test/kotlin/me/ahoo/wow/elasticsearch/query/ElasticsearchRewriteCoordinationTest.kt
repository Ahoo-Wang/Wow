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

package me.ahoo.wow.elasticsearch.query

import ch.qos.logback.classic.Level
import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ErrorCause
import co.elastic.clients.elasticsearch.core.UpdateByQueryRequest
import co.elastic.clients.elasticsearch.core.UpdateByQueryResponse
import co.elastic.clients.elasticsearch.tasks.ElasticsearchTasksAsyncClient
import co.elastic.clients.elasticsearch.tasks.GetTasksRequest
import co.elastic.clients.elasticsearch.tasks.GetTasksResponse
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.future.await
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.logical
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.objectValue
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.scalar
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Function
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * What the nodes of a service make of one rewrite through the record their index holds of it (#10755): one task runs
 * however many nodes load the schema, each follows it and any settles it, and the run of a node that stopped is taken
 * over. The nodes share a mapping and its tasks, and nothing else: each has a clock of its own, which the row moves.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ElasticsearchRewriteCoordinationTest {
    private val store = FakeMappingStore(
        """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"type":"object","dynamic":false}}}""",
    )

    /** What each task started covers, in order: the first is `node:1`. */
    private val runs = CopyOnWriteArrayList<List<String>>()

    /** How the cluster reports a task that does not run still. */
    private val reports = ConcurrentHashMap<String, () -> CompletableFuture<GetTasksResponse>>()

    private val tasks = mockk<ElasticsearchTasksAsyncClient> {
        every { get(any<Function<GetTasksRequest.Builder, ObjectBuilder<GetTasksRequest>>>()) } answers {
            val request = firstArg<Function<GetTasksRequest.Builder, ObjectBuilder<GetTasksRequest>>>()
            val task = request.apply(GetTasksRequest.Builder()).build().taskId()
            reports[task]?.invoke() ?: CompletableFuture.completedFuture(taskStatus(completed = false))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() = scope.cancel()

    private fun started(covers: List<String>): String = synchronized(runs) {
        runs += covers
        "node:${runs.size}"
    }

    private fun ended(task: String, status: GetTasksResponse = taskStatus()) {
        reports[task] = { CompletableFuture.completedFuture(status) }
    }

    /** One node of the service. */
    private inner class Node {
        val time = TestTimeSource()

        /** Whether mapping writes are acknowledged by every node of the cluster. */
        @Volatile
        var acknowledged: Boolean = true

        /** Runs once, before the node's next write of the mapping lands. */
        @Volatile
        var beforePut: () -> Unit = {}

        /** Runs while the node waits for its claim to stand. */
        @Volatile
        var whileClaimed: suspend () -> Unit = {}

        /** Runs as the node starts a task. */
        @Volatile
        var whileStarting: () -> Unit = {}

        /** Runs once, after the node's next write of the mapping lands, throwing if non-null. */
        @Volatile
        var failAfterPut: (() -> Exception?) = { null }

        /** The node's rewrite in pages: one that ends at once, unless told otherwise. */
        @Volatile
        var pages: suspend (onPage: suspend () -> Boolean) -> PagedRewriteResult = { PagedRewriteResult() }

        /** How often the node rewrote the index in pages. */
        val paged = AtomicInteger()

        val client: ElasticsearchAsyncClient = store.client(
            onPut = {
                val hook = beforePut
                beforePut = {}
                hook()
                acknowledged
            },
            afterPut = {
                val failure = failAfterPut()
                failAfterPut = { null }
                if (failure != null) throw failure
            },
        ).also { client ->
            every { client.tasks() } returns tasks
            every {
                client.updateByQuery(any<Function<UpdateByQueryRequest.Builder, ObjectBuilder<UpdateByQueryRequest>>>())
            } answers {
                val task = started(listOf(NAME))
                CompletableFuture.completedFuture(UpdateByQueryResponse.of { it.task(task) })
            }
        }

        private val records =
            ElasticsearchRewriteRecords(client, ElasticsearchIndexMappingResolver(client), listOf("state."))

        val rewrites = ElasticsearchRewrites(
            client = client,
            rewrite = { _, covers ->
                whileStarting()
                started(covers)
            },
            records = records,
            rewritePaged = { _, onPage ->
                paged.incrementAndGet()
                pages(onPage)
            },
            scope = scope,
            timeSource = time,
            pause = { whileClaimed() },
        )

        val owes: Boolean get() = rewrites.owes(INDEX)

        val freshness: FreshnessSignal? get() = rewrites.freshness(INDEX)

        /** Maps [field], as the load of a new release's schema does, and ends the look at the rewrite it owes. */
        suspend fun map(field: String) {
            val name = field.removePrefix("state.")
            val mapping = """{"properties":{"state":{"properties":{"$name":{"type":"keyword"}}}}}"""
            rewrites.owe(INDEX, listOf(field)) {
                records.putOwing(INDEX, WowJson.mapper.readTree(mapping) as ObjectNode, listOf(field))
            }?.join()
        }

        /** Loads a schema whose fields the index maps already: the look at the rewrite the index owes. */
        fun load(): Job = checkNotNull(rewrites.resume(INDEX, store.owedRewrites()))

        /** A query of the index, [after] the last: the look it launches, if one is due, has ended. */
        suspend fun look(after: Duration = 10.seconds) {
            time += after
            rewrites.follow(INDEX)?.join()
        }
    }

    @Test
    fun `three nodes that load a new release's schema one after another start one rewrite`(): Unit = runBlocking {
        val schema = logical(SnapshotFields.STATE to objectValue(mapOf("name" to scalar(QueryValueType.STRING))))
        val nodes = List(3) { Node() }.map { node ->
            ElasticsearchStateMappings(
                node.client,
                ElasticsearchIndexMappingResolver(node.client),
                ElasticsearchPayload.Root(SnapshotFields.STATE),
                timeSource = node.time,
                rewritePause = {},
                rewriteScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            )
        }

        nodes.map { it.manage(INDEX, schema).created }.assert()
            .containsExactly(listOf(NAME), emptyList(), emptyList())

        runs.size.assert().isEqualTo(1)
        nodes.forEach { it.owes(INDEX).assert().isTrue() }
        store.rewrite().assert().isEqualTo(RUNNING)
    }

    @Test
    fun `nodes that load an index mid-rewrite follow the task that runs, and any of them settles it`(): Unit =
        runBlocking {
            val (first, second, third) = List(3) { Node() }
            first.map(NAME)
            store.rewrite().assert().isEqualTo(RUNNING)
            val puts = store.putCount
            listOf(second, third).forEach { it.load().join() }
            listOf(first, second, third).forEach { it.look() }
            listOf(runs.size, store.putCount).assert().containsExactly(1, puts)

            // The node that started the task is not needed: two others find it ended at once, and both settle it.
            val report = CompletableFuture<GetTasksResponse>()
            reports["node:1"] = { report }
            val looks = listOf(second, third).map { node ->
                node.time += 10.seconds
                checkNotNull(node.rewrites.follow(INDEX))
            }
            report.complete(taskStatus())
            looks.joinAll()
            listOf(first.owes, second.owes, third.owes).assert().containsExactly(true, false, false)
            store.rewrite().assert().isNull()
            store.meta()[ElasticsearchIndices.META_INDEX].stringValue().assert().isEqualTo("snapshot")

            val settled = store.putCount
            first.look()
            first.owes.assert().isFalse()
            listOf(runs.size, store.putCount).assert().containsExactly(1, settled)
        }

    @Test
    fun `a node that loads the index while another's claim stands waits for the task, and follows it`(): Unit =
        runBlocking {
            store.record(RewriteMeta(listOf(NAME)))
            val (first, second) = List(2) { Node() }
            val whileClaimed = CopyOnWriteArrayList<Int>()
            first.whileClaimed = {
                second.load().join()
                whileClaimed += runs.size
            }
            first.load().join()

            whileClaimed.assert().containsExactly(0)
            store.rewrite().assert().isEqualTo(RUNNING)
            second.look()
            runs.assert().containsExactly(listOf(NAME))
        }

    @Test
    fun `of two nodes that claim at once the last claim stands, and the other node starts nothing`(): Unit =
        runBlocking {
            store.record(RewriteMeta(listOf(NAME)))
            val (first, second) = List(2) { Node() }
            val firstClaimed = CompletableFuture<Unit>()
            val secondClaimed = CompletableFuture<Unit>()
            val starters = CopyOnWriteArrayList<String>()
            first.whileStarting = { starters += "first" }
            second.whileStarting = { starters += "second" }
            // Both read an index no node claimed. The second's claim lands once the first's has, over it.
            lateinit var firstLook: Job
            first.whileClaimed = {
                firstClaimed.complete(Unit)
                secondClaimed.await()
            }
            second.beforePut = {
                firstLook = first.load()
                firstClaimed.join()
            }
            second.whileClaimed = {
                secondClaimed.complete(Unit)
                firstLook.join()
            }
            second.load().join()

            starters.assert().containsExactly("second")
            store.rewrite().assert().isEqualTo(RUNNING)
            first.look()
            listOf(first.owes, second.owes).assert().containsExactly(true, true)
            runs.size.assert().isEqualTo(1)
        }

    @Test
    fun `a claim written late does not stand before a task that runs, and starts no second one`(): Unit = runBlocking {
        store.record(RewriteMeta(listOf(NAME)))
        val (first, second) = List(2) { Node() }
        // Written while the first node starts its task: the task takes its place.
        first.whileStarting = { store.record(checkNotNull(store.rewrite()).claimed("a-late-claim")) }
        // Written once the task was recorded, and off the record with it: the first node puts it back.
        second.beforePut = { runBlocking { first.load().join() } }
        second.whileClaimed = { first.look() }
        second.load().join()

        runs.assert().containsExactly(listOf(NAME))
        store.rewrite().assert().isEqualTo(RUNNING)
        second.owes.assert().isTrue()
    }

    @Test
    fun `a claim held up for longer than the wait starts a second task, and the losing node names the one to cancel`(): Unit =
        runBlocking {
            store.record(RewriteMeta(listOf(NAME)))
            val (first, second) = List(2) { Node() }
            second.beforePut = { runBlocking { first.load().join() } }
            second.load().join()
            // No comparison guards a mapping's _meta, so this race is narrowed, not closed: it costs a second pass.
            runs.size.assert().isEqualTo(2)
            store.rewrite()?.task.assert().isEqualTo("node:2")

            val warnings = rewriteLogs(Level.WARN) { first.look() }
            warnings.single().assert().contains("[$INDEX]", "follows [node:2]", "[node:1] may be cancelled")
            rewriteLogs(Level.WARN) { listOf(first, second).forEach { it.look() } }.assert().isEmpty()
            store.rewrite()?.task.assert().isEqualTo("node:2")
            runs.size.assert().isEqualTo(2)
        }

    @Test
    fun `the claim of a node that stopped is taken over once it stood for three minutes on the clock of another`(): Unit =
        runBlocking {
            store.record(RewriteMeta(listOf(NAME), covers = listOf(NAME), claim = "a-node-that-stopped"))
            val node = Node()
            node.load().join()
            repeat(17) { node.look() }
            // A node that starts only now knows nothing of the claim's age.
            val late = Node()
            late.load().join()
            runs.assert().isEmpty()

            val warnings = rewriteLogs(Level.WARN) { node.look() }
            warnings.single().assert().contains("[$INDEX]", "not renewed its claim for 3m", "takes the rewrite over")
            runs.assert().containsExactly(listOf(NAME))
            store.rewrite().assert().isEqualTo(RUNNING)
            late.look()
            runs.size.assert().isEqualTo(1)
        }

    @Test
    fun `a task that is gone, failed, was cancelled or timed out is run again by a node that did not start it`(): Unit =
        runBlocking {
            val ends = listOf<() -> CompletableFuture<GetTasksResponse>>(
                { CompletableFuture.failedFuture(taskGone) },
                {
                    CompletableFuture.completedFuture(
                        taskStatus(response = null, error = ErrorCause.of { it.type("node_closed") }),
                    )
                },
                {
                    CompletableFuture.completedFuture(
                        taskStatus(response = """{"canceled":"by user","failures":[]}"""),
                    )
                },
                { CompletableFuture.completedFuture(taskStatus(response = """{"timed_out":true,"failures":[]}""")) },
            )
            for (end in ends) {
                runs.clear()
                reports.clear()
                reports[LOST] = end
                store.record(RewriteMeta(listOf(NAME), covers = listOf(NAME), task = LOST))
                val node = Node()
                val warnings = rewriteLogs(Level.WARN) { node.load().join() }
                warnings.single().assert().contains("[$INDEX]", "[$NAME]", "runs again in 10s")
                // Off the record at once, so no other node follows it; run again after the back-off.
                store.rewrite().assert().isEqualTo(RewriteMeta(listOf(NAME)))
                runs.assert().isEmpty()

                node.look()
                store.rewrite().assert().isEqualTo(RUNNING)
                ended("node:1")
                node.look()
                store.rewrite().assert().isNull()
                runs.assert().containsExactly(listOf(NAME))
            }
        }

    @Test
    fun `a node that finds a task lost leaves the one another node recorded in its place`(): Unit = runBlocking {
        store.record(RewriteMeta(listOf(NAME), covers = listOf(NAME), task = LOST))
        val replaced = RewriteMeta(listOf(NAME), covers = listOf(NAME), task = "node:of-another")
        reports[LOST] = {
            store.record(replaced)
            CompletableFuture.failedFuture(taskGone)
        }
        val node = Node()
        node.load().join()
        store.rewrite().assert().isEqualTo(replaced)

        node.look()
        store.rewrite().assert().isEqualTo(replaced)
        runs.assert().isEmpty()
        node.owes.assert().isTrue()
    }

    @Test
    fun `a field a second release maps while a task runs joins what is owed, and one new run covers it`(): Unit =
        runBlocking {
            val (first, second) = List(2) { Node() }
            first.map("state.a")
            second.map("state.b")
            // The task that runs keeps its cover: it may have passed documents that state.b would index.
            store.rewrite().assert()
                .isEqualTo(RewriteMeta(listOf("state.a", "state.b"), covers = listOf("state.a"), task = "node:1"))
            runs.size.assert().isEqualTo(1)

            ended("node:1")
            // Second settles node:1 and starts node:2; when first looks next, node:1 is done so no duplicate WARN logs.
            val warnings = rewriteLogs(Level.WARN) {
                second.look()
                first.look()
            }
            warnings.assert().isEmpty()
            store.rewrite().assert()
                .isEqualTo(RewriteMeta(listOf("state.b"), covers = listOf("state.b"), task = "node:2"))
            runs.assert().containsExactly(listOf("state.a"), listOf("state.b"))

            ended("node:2")
            second.look()
            first.look()
            store.rewrite().assert().isNull()
            listOf(first.owes, second.owes).assert().containsExactly(false, false)
            runs.size.assert().isEqualTo(2)
        }

    @Test
    fun `unacknowledged settle reconciles concurrent mapping even if the mapper never looks again`(): Unit =
        runBlocking {
            val (settler, mapper) = List(2) { Node() }
            settler.map("state.a")
            ended("node:1")

            // Both nodes get acknowledged=false; mapper maps state.b while settler's stale settle PUT is in flight.
            // Only settler looks afterwards: reconcileOwed inside replace() alone must preserve state.b.
            settler.acknowledged = false
            mapper.acknowledged = false
            settler.beforePut = { runBlocking { mapper.map("state.b") } }
            settler.look()

            settler.acknowledged = true
            settler.look()
            store.rewrite().assert()
                .isEqualTo(RewriteMeta(listOf("state.b"), covers = listOf("state.b"), task = "node:2"))
            runs.assert().containsExactly(listOf("state.a"), listOf("state.b"))
        }

    @Test
    fun `timed-out mapping and settle writes that applied still preserve the new field through expected debt`(): Unit =
        runBlocking {
            val (settler, mapper) = List(2) { Node() }
            settler.map("state.a")
            ended("node:1")

            // Both PUTs apply on the cluster and then throw IOException (simulating client timeout past ack),
            // bypassing reconcileOwed on both sides: settler drops, so only mapper's debt.expected saves state.b.
            settler.failAfterPut = { java.io.IOException("settle timed out after apply") }
            mapper.failAfterPut = { java.io.IOException("map timed out after apply") }
            settler.beforePut = {
                runCatching { runBlocking { mapper.map("state.b") } }
            }
            settler.look()
            store.rewrite().assert().isNull()

            mapper.look()
            store.rewrite().assert()
                .isEqualTo(RewriteMeta(listOf("state.b"), covers = listOf("state.b"), task = "node:2"))
            runs.assert().containsExactly(listOf("state.a"), listOf("state.b"))
        }

    @Test
    fun `while a node rewrites in pages under a claim it renews, no other starts a run beside it`(): Unit =
        runBlocking {
            val (pager, other) = List(2) { Node() }
            pager.map(NAME)
            other.load().join()
            ended("node:1", taskStatus(response = REFUSED_RESPONSE))
            val claims = CopyOnWriteArrayList<String?>()
            pager.pages = { onPage ->
                // Four minutes of pages: longer than a claim may stay the same.
                repeat(8) {
                    check(onPage()) { "The claim of the pages was lost." }
                    claims += store.rewrite()?.claim
                    pager.time += 30.seconds
                    other.look(30.seconds)
                }
                PagedRewriteResult(updated = 8)
            }
            pager.look()

            claims.assert().doesNotContainNull().hasSize(8)
            claims.distinct().size.assert().isEqualTo(4)
            store.rewrite().assert().isNull()
            listOf(pager.paged.get(), other.paged.get(), runs.size).assert().containsExactly(1, 0, 1)
            other.look()
            listOf(pager.owes, other.owes).assert().containsExactly(false, false)
        }

    @Test
    fun `the pages of a node that stopped are taken over once its claim stood for three minutes`(): Unit = runBlocking {
        val (pager, other) = List(2) { Node() }
        pager.map(NAME)
        other.load().join()
        ended("node:1", taskStatus(response = REFUSED_RESPONSE))
        val paging = CompletableFuture<Unit>()
        pager.pages = { onPage ->
            onPage()
            paging.complete(Unit)
            awaitCancellation()
        }
        pager.time += 10.seconds
        val stopped = checkNotNull(pager.rewrites.follow(INDEX))
        paging.await()
        stopped.cancelAndJoin()

        // The first of these looks sees the claim, the last sees it 170 seconds old.
        repeat(18) { other.look() }
        listOf(other.paged.get(), runs.size).assert().containsExactly(0, 1)
        other.look()
        store.rewrite()?.task.assert().isEqualTo("node:2")

        // Its own task meets the same document, and it goes on in pages itself.
        ended("node:2", taskStatus(response = REFUSED_RESPONSE))
        other.look()
        listOf(other.paged.get(), runs.size).assert().containsExactly(1, 2)
        store.rewrite().assert().isNull()
        other.owes.assert().isFalse()
    }

    @Test
    fun `when one node skips refused documents in pages, live peers hold at behind without rerunning (#10373)`():
        Unit = runBlocking {
        val (first, second, third) = List(3) { Node() }
        first.map(NAME)
        second.load().join()
        third.load().join()
        ended("node:1", taskStatus(response = REFUSED_RESPONSE))

        val refused = PagedRewriteResult(
            updated = 5,
            refusedCount = 1,
            refusedSamples = listOf(RefusedDocument("8", 400, "mapper")),
        )
        first.pages = { onPage ->
            check(onPage()) { "The claim of the pages was lost." }
            // second looks while first holds the paged claim; third looks only after first releases it.
            second.look()
            refused
        }
        val errors = rewriteLogs(Level.ERROR) {
            first.look()
            second.look()
            third.look()
            repeat(3) { listOf(first, second, third).forEach { it.look() } }
        }

        // Only 1 task, 1 paged pass, and 1 ERROR across all 3 live peers; all 3 hold at HELD (behind).
        errors.assert().hasSize(1)
        listOf(runs.size, first.paged.get(), second.paged.get(), third.paged.get()).assert().containsExactly(1, 1, 0, 0)
        listOf(first.freshness, second.freshness, third.freshness).assert()
            .containsExactly(FreshnessSignal.HELD, FreshnessSignal.HELD, FreshnessSignal.HELD)
        store.rewrite().assert().isEqualTo(RewriteMeta(listOf(NAME)))

        // A fourth node starting later re-runs and settles once the refused document is fixed; all peers clear.
        val fourth = Node()
        fourth.load().join()
        runs.size.assert().isEqualTo(2)
        ended("node:2")
        fourth.look()
        store.rewrite().assert().isNull()
        listOf(first, second, third).forEach { it.look() }
        listOf(first.freshness, second.freshness, third.freshness, fourth.freshness).assert()
            .containsExactly(null, null, null, null)
    }

    @Test
    fun `two peers racing to claim refused pages run one paged pass and both hold at behind (#10373)`(): Unit =
        runBlocking {
            val (first, second) = List(2) { Node() }
            first.map(NAME)
            second.load().join()
            ended("node:1", taskStatus(response = REFUSED_RESPONSE))

            val firstClaimed = CompletableFuture<Unit>()
            val secondClaimed = CompletableFuture<Unit>()
            lateinit var firstLook: Job
            first.whileClaimed = {
                firstClaimed.complete(Unit)
                secondClaimed.await()
            }
            second.beforePut = {
                first.time += 10.seconds
                firstLook = checkNotNull(first.rewrites.follow(INDEX))
                firstClaimed.join()
            }
            second.whileClaimed = {
                secondClaimed.complete(Unit)
                firstLook.join()
            }
            second.pages = {
                PagedRewriteResult(
                    updated = 5,
                    refusedCount = 1,
                    refusedSamples = listOf(RefusedDocument("8", 400, "mapper")),
                )
            }
            second.look()
            first.look()

            listOf(runs.size, first.paged.get(), second.paged.get()).assert().containsExactly(1, 0, 1)
            listOf(first.freshness, second.freshness).assert()
                .containsExactly(FreshnessSignal.HELD, FreshnessSignal.HELD)
            store.rewrite().assert().isEqualTo(RewriteMeta(listOf(NAME)))
        }

    @Test
    fun `late peer seeing a renewed paged claim, fast-completing claim race, and newly mapped field behave cleanly (#10373)`():
        Unit = runBlocking {
        // 1. Late peer that never saw the task observes a pager renewing its claim (<owner>:1 -> <owner>:2),
        //    then holds at behind once the pager finishes with refused docs and releases its claim.
        store.record(RewriteMeta(listOf(NAME), covers = listOf(NAME), claim = "pager:1"))
        val late = Node()
        late.load().join()
        store.record(RewriteMeta(listOf(NAME), covers = listOf(NAME), claim = "pager:2"))
        late.look()
        store.record(RewriteMeta(listOf(NAME)))
        late.look()
        late.freshness.assert().isEqualTo(FreshnessSignal.HELD)
        listOf(runs.size, late.paged.get()).assert().containsExactly(0, 0)

        // 2. Peer whose claimWait ends AFTER another node already finished refused pages and released its claim.
        store.record(RewriteMeta(listOf(NAME), covers = listOf(NAME), task = "node:99"))
        ended("node:99", taskStatus(response = REFUSED_RESPONSE))
        val racer = Node()
        racer.whileClaimed = { store.record(RewriteMeta(listOf(NAME))) }
        racer.load().join()
        racer.freshness.assert().isEqualTo(FreshnessSignal.HELD)
        racer.paged.get().assert().isEqualTo(0)

        // 3. Peer following a refused task whose _meta gained a new field still runs for the new field.
        store.record(RewriteMeta(listOf(NAME), covers = listOf(NAME), task = "node:100"))
        val follower = Node()
        follower.load().join()
        ended("node:100", taskStatus(response = REFUSED_RESPONSE))
        store.record(RewriteMeta(listOf(NAME, "state.extra")))
        follower.look()
        runs.assert().containsExactly(listOf(NAME, "state.extra"))
        follower.freshness.assert().isEqualTo(FreshnessSignal.REBUILDING)
    }

    @Test
    fun `a record reads back as it was written, whichever run it names`() {
        val both = listOf("state.a", "state.b")
        mapOf(
            RewriteMeta(both) to """{"fields":["state.a","state.b"]}""",
            RewriteMeta(both, covers = listOf("state.a"), task = "node:123") to
                """{"fields":["state.a","state.b"],"covers":["state.a"],"task":"node:123"}""",
            RewriteMeta(both, covers = both, claim = "opaque") to
                """{"fields":["state.a","state.b"],"covers":["state.a","state.b"],"claim":"opaque"}""",
        ).forEach { (record, json) ->
            record.toJson().toString().assert().isEqualTo(json)
            RewriteMeta.read(WowJson.mapper.readTree(json)).assert().isEqualTo(record)
        }
    }

    @Test
    fun `what is no record is read as none, and a run that is not whole as no run`() {
        RewriteMeta.read(null).assert().isNull()
        // The first is what a 10.0 release candidate wrote: it is not carried over.
        listOf("""["state.a"]""", """"state.a"""", "null", "{}", """{"fields":[]}""", """{"fields":"state.a"}""")
            .forEach { RewriteMeta.read(WowJson.mapper.readTree(it)).assert().describedAs(it).isNull() }
        listOf(
            """{"fields":["state.a"],"task":"node:1"}""",
            """{"fields":["state.a"],"covers":["state.a"]}""",
            """{"fields":["state.a"],"covers":["state.a"],"task":" "}""",
            """{"fields":["state.a"],"covers":["state.a"],"task":"node:1","claim":"opaque"}""",
        ).forEach {
            RewriteMeta.read(WowJson.mapper.readTree(it)).assert().describedAs(it)
                .isEqualTo(RewriteMeta(listOf("state.a")))
        }
    }

    @Test
    fun `an index that owes nothing has no entry, and the indices behind one name have one record`() {
        fun mapping(rewrite: RewriteMeta?): ElasticsearchIndexMapping {
            val meta = ElasticsearchIndexMapping.metaWithRewrite(emptyMap(), rewrite)
            return ElasticsearchIndexMapping.from(INDEX, typeMappingOf("""{"_meta":$meta,"properties":{}}"""))
        }
        ElasticsearchIndexMapping.metaWithRewrite(emptyMap(), RewriteMeta(emptyList()))
            .has(ElasticsearchIndices.META_REWRITE).assert().isFalse()

        val claimed = mapping(RewriteMeta(listOf("state.a"), covers = listOf("state.a"), claim = "opaque"))
        val running = mapping(
            RewriteMeta(listOf("state.a", "state.b"), covers = listOf("state.b"), task = "node:1"),
        )
        // What any of them owes, and the task that runs before a claim to start one.
        ElasticsearchIndexMapping.common(INDEX, mapOf("1" to claimed, "2" to mapping(null), "3" to running))
            .rewriteMeta.assert()
            .isEqualTo(RewriteMeta(listOf("state.a", "state.b"), covers = listOf("state.b"), task = "node:1"))
        ElasticsearchIndexMapping.common(INDEX, mapOf("1" to claimed, "2" to mapping(null)))
            .rewriteMeta.assert()
            .isEqualTo(RewriteMeta(listOf("state.a"), covers = listOf("state.a"), claim = "opaque"))
    }

    private companion object {
        const val INDEX = "wow_snapshot__shop__order"
        const val NAME = "state.name"

        /** A task the cluster ran before the row began. */
        const val LOST = "node:lost"

        /** The record of the first task a row starts for [NAME]. */
        val RUNNING = RewriteMeta(listOf(NAME), covers = listOf(NAME), task = "node:1")
    }
}
