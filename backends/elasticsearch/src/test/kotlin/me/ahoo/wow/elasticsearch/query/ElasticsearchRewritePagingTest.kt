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
import co.elastic.clients.elasticsearch.tasks.GetTasksResponse
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.elasticsearch.query.RewriteFixture.Companion.INDEX
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How one node goes on once a rewrite's task stopped at a document that does not fit the mapping (#8959): in pages,
 * which skip such documents and log them, under a claim it renews as it goes (#10755).
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ElasticsearchRewritePagingTest {
    private val cluster = RewriteFixture()
    private val time = cluster.time
    private val rewrites = cluster.rewrites

    @AfterEach
    fun tearDown() = cluster.close()

    @Test
    fun `a task a document did not fit the mapping of goes on in pages, keeps the debt owed and reports behind (#8959, #10373)`() {
        cluster.answer(
            taskStatus(
                response = """{"failures":[{"index":"i","id":"7","status":429,"cause":{"type":"rejected"}},""" +
                    """{"index":"i","id":"8","status":400,"cause":{"type":"mapper","reason":"not a date"}}]}""",
            ),
        )
        cluster.owe("state.name")
        rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)
        time += 10.seconds
        val errors = rewriteLogs(Level.ERROR) { cluster.look() }

        // Debt stays owed in _meta (claim released) and this node reports behind without running it again.
        rewrites.owes(INDEX).assert().isTrue()
        rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.HELD)
        rewrites.freshness(INDEX)!!.freshness.assert().isEqualTo(ReadFreshness.BEHIND)
        cluster.records.record.assert().isEqualTo(RewriteMeta(listOf("state.name")))
        cluster.pagedCalls.get().assert().isEqualTo(1)
        errors.single().assert()
            .contains("[$INDEX]", "[state.name]", "indexed 5 documents", "skipped 1 refused documents")
            .contains("document [8] (status 400, mapper)")
            // Elasticsearch's reason quotes a preview of the value: it is never logged (#9828).
            .doesNotContain("not a date")
            .contains("not run again", "stays owed", "behind", "written again", "rebuilt", "sink generation")
        time += 10.minutes
        cluster.look()
        rewrites.owes(INDEX).assert().isTrue()
        rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.HELD)
        cluster.started.size.assert().isEqualTo(1)
        cluster.pagedCalls.get().assert().isEqualTo(1)

        // Once another node clears the debt after the refused document is fixed, this node drops behind on next look.
        cluster.records.record = null
        time += 10.seconds
        cluster.look()
        rewrites.owes(INDEX).assert().isFalse()
        rewrites.freshness(INDEX).assert().isNull()
    }

    @Test
    fun `a failed claim release after refused pages retries releasing the claim without running pages again (#10373)`() {
        cluster.answer(taskStatus(response = REFUSED_RESPONSE))
        cluster.paged = { onPage ->
            onPage()
            // Cause the post-page claim release to fail transiently once.
            cluster.records.changeFails = 1
            PagedRewriteResult(
                updated = 5,
                refusedCount = 1,
                refusedSamples = listOf(RefusedDocument("8", 400, "mapper")),
            )
        }
        cluster.owe("state.name")
        time += 10.seconds
        rewriteLogs(Level.ERROR) { cluster.look() }.assert().hasSize(1)

        // Already marked held (behind) even though claim release failed; claim is still present.
        rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.HELD)
        cluster.records.record?.claim.assert().isNotNull()

        // Next look after back-off releases the claim without running another task or paged rewrite.
        time += 10.seconds
        cluster.look()
        cluster.records.record.assert().isEqualTo(RewriteMeta(listOf("state.name")))
        cluster.started.size.assert().isEqualTo(1)
        cluster.pagedCalls.get().assert().isEqualTo(1)
        rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.HELD)
    }

    @Test
    fun `a transient failure in pages goes on in pages without another task (#8959)`() {
        var attempts = 0
        cluster.paged = {
            attempts++
            if (attempts == 1) throw IOException("bulk 429")
            PagedRewriteResult(updated = 12, refusedCount = 0)
        }
        cluster.answer(taskStatus(response = REFUSED_RESPONSE))
        cluster.owe("state.name")
        time += 10.seconds
        rewriteLogs(Level.WARN) { cluster.look() }.assert().isNotEmpty()
        rewrites.owes(INDEX).assert().isTrue()
        cluster.started.size.assert().isEqualTo(1)
        cluster.pagedCalls.get().assert().isEqualTo(1)

        // After the back-off the look goes straight on in pages, and finishes cleanly with no document refused.
        time += 10.seconds
        val infos = rewriteLogs(Level.INFO) { cluster.look() }
        rewrites.owes(INDEX).assert().isFalse()
        cluster.started.size.assert().isEqualTo(1)
        cluster.pagedCalls.get().assert().isEqualTo(2)
        infos.any { "12 updated" in it }.assert().isTrue()
    }

    @Test
    fun `a field mapped while pages run is owed still once they end, and gets a run of its own (#8959)`(): Unit =
        runBlocking {
            val entered = CompletableFuture<Unit>()
            val release = CompletableFuture<Unit>()
            cluster.paged = {
                entered.complete(Unit)
                release.join()
                PagedRewriteResult(updated = 1, completed = true)
            }
            cluster.answer(taskStatus(response = REFUSED_RESPONSE))
            cluster.map("state.name").join()
            time += 10.seconds
            val older = checkNotNull(rewrites.follow(INDEX))
            entered.join()
            // The pages were claimed for state.name alone: the newer debt waits, and starts nothing beside them.
            cluster.map("state.age").join()
            cluster.started.size.assert().isEqualTo(1)
            cluster.records.record?.covers.assert().isEqualTo(listOf("state.name"))
            release.complete(Unit)
            older.join()
            rewrites.owes(INDEX).assert().isTrue()
            cluster.records.record.assert().isEqualTo(RewriteMeta(listOf("state.age")))

            time += 10.seconds
            rewrites.follow(INDEX)?.join()
            cluster.started.assert().containsExactly(listOf("state.name"), listOf("state.age"))
        }

    @Test
    fun `a task found refused after a field was mapped again goes on in pages for both`(): Unit = runBlocking {
        cluster.paged = { onPage ->
            if (onPage()) PagedRewriteResult(updated = 5, refusedCount = 0) else PagedRewriteResult(completed = false)
        }
        val held = CompletableFuture<GetTasksResponse>()
        cluster.answers += { held }
        cluster.answer(taskStatus(completed = false))
        cluster.map("state.name").join()
        time += 10.seconds
        val older = checkNotNull(rewrites.follow(INDEX))
        while (cluster.reads.get() == 0) yield()
        cluster.map("state.age").join()

        held.complete(taskStatus(response = REFUSED_RESPONSE))
        older.join()
        // The pages began after state.age was mapped, so they covered it: the newer debt finds nothing recorded.
        cluster.records.record.assert().isNull()
        rewrites.owes(INDEX).assert().isTrue()
        time += 10.seconds
        rewrites.follow(INDEX)?.join()
        rewrites.owes(INDEX).assert().isFalse()
        listOf(cluster.started.size, cluster.pagedCalls.get()).assert().containsExactly(1, 1)
    }

    @Test
    fun `refused pages covering a newly mapped field hold the newer debt at behind without rerunning (#10373)`(): Unit =
        runBlocking {
            val held = CompletableFuture<GetTasksResponse>()
            cluster.answers += { held }
            cluster.answer(taskStatus(completed = false))
            cluster.map("state.name").join()
            time += 10.seconds
            val older = checkNotNull(rewrites.follow(INDEX))
            while (cluster.reads.get() == 0) yield()
            cluster.map("state.age").join()

            held.complete(taskStatus(response = REFUSED_RESPONSE))
            older.join()
            // Default fixture skips 1 refused doc: debt stays owed for both fields and the newer debt is held.
            cluster.records.record.assert().isEqualTo(RewriteMeta(listOf("state.name", "state.age")))
            rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.HELD)
            time += 10.seconds
            rewrites.follow(INDEX)?.join()
            listOf(cluster.started.size, cluster.pagedCalls.get()).assert().containsExactly(1, 1)
            rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.HELD)
        }

    @Test
    fun `pages renew their claim once each minute, and stop once another node has the run (#10755)`() {
        val claims = mutableListOf<String?>()
        val theirs = RewriteMeta(listOf("state.name"), covers = listOf("state.name"), claim = "another-node")
        val went = mutableListOf<Boolean>()
        cluster.paged = { onPage ->
            repeat(3) {
                went += onPage()
                claims += cluster.records.record?.claim
                time += 30.seconds
            }
            // Another node took this one for stopped: the next renewal finds the claim is not its own any more.
            cluster.records.record = theirs
            time += 60.seconds
            went += onPage()
            PagedRewriteResult(updated = 1, completed = false)
        }
        cluster.answer(taskStatus(response = REFUSED_RESPONSE))
        cluster.owe("state.name")
        time += 10.seconds
        cluster.look()

        went.assert().containsExactly(true, true, true, false)
        // Read at 0 s, 30 s and 60 s: renewed at the third.
        claims[1].assert().isEqualTo(claims[0])
        claims[2].assert().isNotNull().isNotEqualTo(claims[0])
        // The run it lost is not settled: the claim of the node that has it stands, and is followed.
        cluster.records.record.assert().isEqualTo(theirs)
        rewrites.owes(INDEX).assert().isTrue()
    }

    @Test
    fun `a single heartbeat failure or reverted own token does not abort a paged rewrite (#10755)`() {
        val went = mutableListOf<Boolean>()
        cluster.paged = { onPage ->
            val initial = checkNotNull(cluster.records.record)
            // Transient heartbeat failure at 1m is tolerated while within the 3m stale window.
            time += 60.seconds
            cluster.records.changeFails = 1
            went += onPage()
            // Next renewal at 2m succeeds, while a concurrent write restores an earlier token of this same node
            // before change() returns (pinning debt.owns(standing?.claim) rather than exact token equality).
            time += 60.seconds
            cluster.records.afterChange = {
                cluster.records.afterChange = null
                cluster.records.record = initial
            }
            went += onPage()
            PagedRewriteResult(updated = 3)
        }
        cluster.answer(taskStatus(response = REFUSED_RESPONSE))
        cluster.owe("state.name")
        time += 10.seconds
        val warnings = rewriteLogs(Level.WARN) { cluster.look() }

        went.assert().containsExactly(true, true)
        warnings.any { "renewing the claim of the paged rewrite failed" in it }.assert().isTrue()
        cluster.records.record.assert().isNull()
        rewrites.owes(INDEX).assert().isFalse()
    }

    @Test
    fun `heartbeat failures lasting past the stale window abort the paged rewrite so a peer can take over (#10755)`() {
        val went = mutableListOf<Boolean>()
        cluster.paged = { onPage ->
            cluster.records.changeFails = 5
            time += 60.seconds
            went += onPage() // 1m elapsed: tolerated
            time += 60.seconds
            went += onPage() // 2m elapsed: tolerated
            time += 60.seconds
            went += onPage() // 3m elapsed: throws out so paged rewrite aborts and backs off
            PagedRewriteResult(updated = 3)
        }
        cluster.answer(taskStatus(response = REFUSED_RESPONSE))
        cluster.owe("state.name")
        time += 10.seconds
        rewriteLogs(Level.WARN) { cluster.look() }.assert().isNotEmpty()

        went.assert().containsExactly(true, true)
        rewrites.owes(INDEX).assert().isTrue()
        cluster.records.record.assert().isNotNull()
    }
}
