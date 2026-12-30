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
import kotlinx.coroutines.CompletableDeferred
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
import me.ahoo.wow.elasticsearch.query.RewriteNode.Companion.INDEX
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.logical
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.objectValue
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.scalar
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What the nodes of a service make of one rewrite through the record their index holds of it (#10755): one node runs it
 * however many load the schema, each other follows it, and the run of a node that stopped is taken over. The nodes
 * share a mapping, and nothing else: each has a clock of its own, which the row moves.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ElasticsearchRewriteCoordinationTest {
    private val store = FakeMappingStore(
        """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"type":"object","dynamic":false}}}""",
    )

    /** What the run of each node covered as its pages began, in order. */
    private val runs = CopyOnWriteArrayList<List<String>>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() = scope.cancel()

    /** One node of the service. */
    private fun newNode() = RewriteNode(store, runs, scope)

    /** Both nodes read an index no node claimed: the claim of [second] lands once that of [first] has, over it. */
    private suspend fun claimAtOnce(first: RewriteNode, second: RewriteNode) {
        val firstClaimed = CompletableFuture<Unit>()
        val secondClaimed = CompletableFuture<Unit>()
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
    }

    /** Records the run of [NAME] as a 10.0 release candidate did, by the task it had the server run. */
    private fun recordTask() = store.applyPut(
        """{"_meta":{"wow_index":"snapshot","wow_format":1,""" +
            """"wow_rewrite":{"fields":["$NAME"],"covers":["$NAME"],"task":"$TASK"}}}""",
    )

    @Test
    fun `three nodes that load a new release's schema one after another start one rewrite`(): Unit = runBlocking {
        store.pages.held = CompletableFuture()
        val schema = logical(SnapshotFields.STATE to objectValue(mapOf("name" to scalar(QueryValueType.STRING))))
        val looks = SupervisorJob()
        val nodes = List(3) { newNode() }
        val mappings = nodes.map { node ->
            ElasticsearchStateMappings(
                node.client,
                ElasticsearchIndexMappingResolver(node.client),
                ElasticsearchPayload.Root(SnapshotFields.STATE),
                timeSource = node.time,
                rewritePause = {},
                rewriteScope = CoroutineScope(looks + Dispatchers.Unconfined),
            )
        }

        mappings.map { it.manage(INDEX, schema).created }.assert()
            .containsExactly(listOf(NAME), emptyList(), emptyList())

        store.pages.passes.assert().isEqualTo(1)
        mappings.forEach { it.owes(INDEX).assert().isTrue() }
        store.rewrite()?.covers.assert().isEqualTo(listOf(NAME))

        store.pages.held.complete(Unit)
        looks.children.toList().joinAll()
        store.rewrite().assert().isNull()
        nodes.forEach { it.time += 10.seconds }
        mappings.forEach {
            it.follow(INDEX)?.join()
            it.owes(INDEX).assert().isFalse()
        }
        store.pages.passes.assert().isEqualTo(1)
    }

    @Test
    fun `nodes that load an index mid-rewrite follow the node that runs it, and owe nothing once it ended`(): Unit =
        runBlocking {
            val (first, second, third) = List(3) { newNode() }
            val held = HeldPages()
            first.pages = { held.run() }
            val run = checkNotNull(first.owe(NAME))
            held.began.await()
            val puts = store.putCount
            listOf(second, third).forEach { it.load().join() }
            listOf(second, third).forEach { it.look() }
            listOf(runs.size, store.putCount).assert().containsExactly(1, puts)

            held.end.complete(PagedRewriteResult(updated = 3))
            run.join()
            listOf(first.owes, second.owes, third.owes).assert().containsExactly(false, true, true)
            store.rewrite().assert().isNull()
            store.meta()[ElasticsearchIndices.META_INDEX].stringValue().assert().isEqualTo("snapshot")

            val settled = store.putCount
            listOf(second, third).forEach { it.look() }
            listOf(second.owes, third.owes).assert().containsExactly(false, false)
            listOf(runs.size, store.putCount).assert().containsExactly(1, settled)
        }

    @Test
    fun `a node that loads the index while another's claim stands starts nothing beside it`(): Unit = runBlocking {
        store.record(RewriteMeta(listOf(NAME)))
        val (first, second) = List(2) { newNode() }
        val whileClaimed = CopyOnWriteArrayList<Int>()
        first.whileClaimed = {
            second.load().join()
            whileClaimed += runs.size
        }
        first.load().join()

        whileClaimed.assert().containsExactly(0)
        second.look()
        second.owes.assert().isFalse()
        runs.assert().containsExactly(listOf(NAME))
    }

    @Test
    fun `of two nodes that claim at once the last claim stands, and the other node starts nothing`(): Unit =
        runBlocking {
            store.record(RewriteMeta(listOf(NAME)))
            val (first, second) = List(2) { newNode() }
            val starters = CopyOnWriteArrayList<String>()
            first.pages = {
                starters += "first"
                PagedRewriteResult()
            }
            second.pages = {
                starters += "second"
                PagedRewriteResult()
            }
            claimAtOnce(first, second)

            starters.assert().containsExactly("second")
            store.rewrite().assert().isNull()
            first.look()
            listOf(first.owes, second.owes).assert().containsExactly(false, false)
            runs.size.assert().isEqualTo(1)
        }

    @Test
    fun `a claim held up for longer than the wait starts a second run, and the first stops at its next renewal`(): Unit =
        runBlocking {
            store.record(RewriteMeta(listOf(NAME)))
            val (first, second) = List(2) { newNode() }
            val firstBegan = CompletableFuture<Unit>()
            val overtaken = CompletableDeferred<Unit>()
            val wentOn = CopyOnWriteArrayList<Boolean>()
            lateinit var firstLook: Job
            first.pages = { onPage ->
                firstBegan.complete(Unit)
                overtaken.await()
                first.time += 1.minutes
                wentOn += onPage()
                PagedRewriteResult(completed = false)
            }
            // No comparison guards a mapping's _meta, so this race is narrowed, not closed: it costs a second pass.
            second.beforePut = {
                firstLook = first.load()
                firstBegan.join()
            }
            second.whileClaimed = {
                overtaken.complete(Unit)
                firstLook.join()
            }
            second.load().join()

            wentOn.assert().containsExactly(false)
            runs.size.assert().isEqualTo(2)
            store.rewrite().assert().isNull()
            first.look()
            listOf(first.owes, second.owes).assert().containsExactly(false, false)
            runs.size.assert().isEqualTo(2)
        }

    @Test
    fun `the claim of a node that stopped is taken over once it stood for three minutes on the clock of another`(): Unit =
        runBlocking {
            store.record(RewriteMeta(listOf(NAME), covers = listOf(NAME), claim = "a-node-that-stopped"))
            val node = newNode()
            node.load().join()
            repeat(17) { node.look() }
            // A node that starts only now knows nothing of the claim's age.
            val late = newNode()
            late.load().join()
            runs.assert().isEmpty()

            val warnings = rewriteLogs(Level.WARN) { node.look() }
            warnings.single().assert().contains("[$INDEX]", "not renewed its claim for 3m", "takes the rewrite over")
            runs.assert().containsExactly(listOf(NAME))
            store.rewrite().assert().isNull()
            late.look()
            late.owes.assert().isFalse()
            runs.size.assert().isEqualTo(1)
        }

    @Test
    fun `the task a release candidate recorded is followed like a claim, and taken over after three minutes (#11672)`():
        Unit = runBlocking {
        recordTask()
        val node = newNode()
        node.load().join()
        repeat(17) { node.look() }
        runs.assert().isEmpty()
        store.rewrite()?.task.assert().isEqualTo(TASK)
        node.freshness.assert().isEqualTo(FreshnessSignal.REBUILDING)

        val warnings = rewriteLogs(Level.WARN) { node.look() }
        warnings.single().assert().contains("[$INDEX]", "[$TASK]", "takes the rewrite over")
        runs.assert().containsExactly(listOf(NAME))
        store.rewrite().assert().isNull()
        node.owes.assert().isFalse()
    }

    @Test
    fun `a recorded task that goes says nothing of refused documents, so the rewrite runs (#11672)`(): Unit =
        runBlocking {
            recordTask()
            val node = newNode()
            node.load().join()
            store.record(RewriteMeta(listOf(NAME)))
            node.look()
            runs.size.assert().isEqualTo(1)
            store.rewrite().assert().isNull()
            node.owes.assert().isFalse()

            // Nor is a claim seen before the task taken for the run that ended.
            store.record(RewriteMeta(listOf(NAME), covers = listOf(NAME), claim = "another-node"))
            val other = newNode()
            other.load().join()
            recordTask()
            other.look()
            store.record(RewriteMeta(listOf(NAME)))
            other.look()
            runs.size.assert().isEqualTo(2)
            other.freshness.assert().isNull()
        }

    @Test
    fun `an index deleted while a node rewrites it is owed by no node, and none writes to it again (#11672)`(): Unit =
        runBlocking {
            store.record(RewriteMeta(listOf(NAME)))
            val (first, second) = List(2) { newNode() }
            first.pages = {
                second.load().join()
                store.delete()
                throw indexGone()
            }
            val warnings = rewriteLogs(Level.WARN) { first.load().join() }
            val puts = store.putCount
            second.look()

            warnings.assert().isEmpty()
            listOf(first.owes, second.owes).assert().containsExactly(false, false)
            listOf(first, second).forEach { it.look() }
            listOf(runs.size, store.putCount).assert().containsExactly(1, puts)
            store.snapshotJson().assert().isNull()
        }

    @Test
    fun `a field a second release maps while a run goes on joins what is owed, and one new run covers it`(): Unit =
        runBlocking {
            val (first, second) = List(2) { newNode() }
            val held = HeldPages()
            first.pages = { held.run() }
            val run = checkNotNull(first.owe("state.a"))
            held.began.await()
            second.map("state.b")
            // The run that goes on keeps its cover: it may have passed documents that state.b would index.
            val record = checkNotNull(store.rewrite())
            record.fields.assert().containsExactly("state.a", "state.b")
            record.covers.assert().containsExactly("state.a")
            record.claim.assert().isNotNull()
            runs.size.assert().isEqualTo(1)

            held.end.complete(PagedRewriteResult(updated = 3))
            run.join()
            second.look()
            runs.assert().containsExactly(listOf("state.a"), listOf("state.b"))
            store.rewrite().assert().isNull()
            listOf(first.owes, second.owes).assert().containsExactly(false, false)
        }

    @Test
    fun `unacknowledged settle reconciles concurrent mapping even if the mapper never looks again`(): Unit =
        runBlocking {
            val (settler, mapper) = List(2) { newNode() }
            settler.pages = {
                // Both nodes get acknowledged=false; mapper maps state.b while settler's stale settle PUT is in flight.
                // Only settler looks afterwards: reconcileOwed inside replace() alone must preserve state.b.
                settler.acknowledged = false
                mapper.acknowledged = false
                settler.beforePut = { runBlocking { mapper.map("state.b") } }
                PagedRewriteResult(updated = 3)
            }
            settler.map("state.a")
            store.rewrite().assert().isEqualTo(RewriteMeta(listOf("state.b")))

            settler.acknowledged = true
            settler.pages = { PagedRewriteResult(updated = 3) }
            settler.look()
            runs.assert().containsExactly(listOf("state.a"), listOf("state.b"))
            store.rewrite().assert().isNull()
        }

    @Test
    fun `timed-out mapping and settle writes that applied still preserve the new field through expected debt`(): Unit =
        runBlocking {
            val (settler, mapper) = List(2) { newNode() }
            settler.pages = {
                // Both PUTs apply on the cluster and then throw IOException (simulating client timeout past ack),
                // bypassing reconcileOwed on both sides: settler drops, so only mapper's debt.expected saves state.b.
                settler.failAfterPut = { IOException("settle timed out after apply") }
                mapper.failAfterPut = { IOException("map timed out after apply") }
                settler.beforePut = {
                    runCatching { runBlocking { mapper.map("state.b") } }
                }
                PagedRewriteResult(updated = 3)
            }
            settler.map("state.a")
            store.rewrite().assert().isNull()

            mapper.look()
            runs.assert().containsExactly(listOf("state.a"), listOf("state.b"))
            store.rewrite().assert().isNull()
            mapper.owes.assert().isFalse()
        }

    @Test
    fun `while a node rewrites under a claim it renews, no other starts a run beside it`(): Unit = runBlocking {
        store.record(RewriteMeta(listOf(NAME)))
        val (pager, other) = List(2) { newNode() }
        val claims = CopyOnWriteArrayList<String?>()
        pager.pages = { onPage ->
            other.load().join()
            // Four minutes of pages: longer than a claim may stay the same.
            repeat(8) {
                check(onPage()) { "The claim of the pages was lost." }
                claims += store.rewrite()?.claim
                pager.time += 30.seconds
                other.look(30.seconds)
            }
            PagedRewriteResult(updated = 8)
        }
        pager.load().join()

        claims.assert().doesNotContainNull().hasSize(8)
        claims.distinct().size.assert().isEqualTo(4)
        store.rewrite().assert().isNull()
        other.look()
        listOf(pager.owes, other.owes).assert().containsExactly(false, false)
        runs.size.assert().isEqualTo(1)
    }

    @Test
    fun `the pages of a node that stopped are taken over, and start again, once its claim stood for three minutes`():
        Unit = runBlocking {
        val (pager, other) = List(2) { newNode() }
        val paging = CompletableDeferred<Unit>()
        pager.pages = { onPage ->
            onPage()
            paging.complete(Unit)
            awaitCancellation()
        }
        val stopped = checkNotNull(pager.owe(NAME))
        paging.await()
        stopped.cancelAndJoin()
        other.load().join()

        // The load saw the claim, and the last of these looks sees it 170 seconds old.
        repeat(17) { other.look() }
        runs.size.assert().isEqualTo(1)
        other.look()
        runs.assert().containsExactly(listOf(NAME), listOf(NAME))
        store.rewrite().assert().isNull()
        other.owes.assert().isFalse()
    }

    @Test
    fun `when one node skips refused documents in pages, live peers hold at behind without rerunning (#10373)`():
        Unit = runBlocking {
        val (first, second, third) = List(3) { newNode() }
        val nodes = listOf(first, second, third)
        first.pages = { onPage ->
            check(onPage()) { "The claim of the pages was lost." }
            // Both follow the run while its claim stands, and find it released.
            second.load().join()
            third.load().join()
            ONE_REFUSED
        }
        val errors = rewriteLogs(Level.ERROR) {
            first.map(NAME)
            repeat(4) { nodes.forEach { it.look() } }
        }

        // Only 1 paged pass, and 1 ERROR across all 3 live peers; all 3 hold at HELD (behind).
        errors.assert().hasSize(1)
        runs.size.assert().isEqualTo(1)
        nodes.map { it.freshness }.assert()
            .containsExactly(FreshnessSignal.HELD, FreshnessSignal.HELD, FreshnessSignal.HELD)
        store.rewrite().assert().isEqualTo(RewriteMeta(listOf(NAME)))

        // A fourth node starting later re-runs and settles once the refused document is fixed; all peers clear.
        val fourth = newNode()
        fourth.load().join()
        runs.size.assert().isEqualTo(2)
        store.rewrite().assert().isNull()
        nodes.forEach { it.look() }
        (nodes + fourth).map { it.freshness }.assert().containsExactly(null, null, null, null)
    }

    @Test
    fun `two peers racing to claim refused pages run one paged pass and both hold at behind (#10373)`(): Unit =
        runBlocking {
            store.record(RewriteMeta(listOf(NAME)))
            val (first, second) = List(2) { newNode() }
            second.pages = { ONE_REFUSED }
            claimAtOnce(first, second)
            first.look()

            runs.size.assert().isEqualTo(1)
            listOf(first.freshness, second.freshness).assert()
                .containsExactly(FreshnessSignal.HELD, FreshnessSignal.HELD)
            store.rewrite().assert().isEqualTo(RewriteMeta(listOf(NAME)))
        }

    @Test
    fun `a renewed claim that goes holds a late peer, but not for a field it did not cover (#10373)`(): Unit =
        runBlocking {
            // A peer that sees another node renew its claim holds at behind once that claim is released.
            store.record(RewriteMeta(listOf(NAME), covers = listOf(NAME), claim = "pager:1"))
            val late = newNode()
            late.load().join()
            store.record(RewriteMeta(listOf(NAME), covers = listOf(NAME), claim = "pager:2"))
            late.look()
            store.record(RewriteMeta(listOf(NAME)))
            late.look()
            late.freshness.assert().isEqualTo(FreshnessSignal.HELD)
            runs.assert().isEmpty()

            // The same with a field mapped meanwhile, which that run did not cover: it owes a run.
            store.record(RewriteMeta(listOf(NAME), covers = listOf(NAME), claim = "pager:3"))
            val follower = newNode()
            follower.load().join()
            store.record(RewriteMeta(listOf(NAME, "state.extra")))
            follower.look()
            runs.assert().containsExactly(listOf(NAME, "state.extra"))
            follower.owes.assert().isFalse()
        }

    @Test
    fun `a claim that goes while it is waited out is made again, unless nothing is owed any more`(): Unit =
        runBlocking {
            // Nothing tells why it went and left no other: the node claims again at its next look.
            store.record(RewriteMeta(listOf(NAME)))
            val racer = newNode()
            racer.whileClaimed = {
                racer.whileClaimed = {}
                store.record(RewriteMeta(listOf(NAME)))
            }
            racer.load().join()
            runs.assert().isEmpty()
            racer.freshness.assert().isEqualTo(FreshnessSignal.REBUILDING)
            racer.look()
            runs.assert().containsExactly(listOf(NAME))
            racer.owes.assert().isFalse()

            store.record(RewriteMeta(listOf(NAME)))
            val late = newNode()
            late.whileClaimed = { store.record(null) }
            late.load().join()
            late.owes.assert().isFalse()
            runs.size.assert().isEqualTo(1)
        }

    private companion object {
        const val NAME = "state.name"

        /** A task a 10.0 release candidate had the server run. */
        const val TASK = "node:1"
    }
}
