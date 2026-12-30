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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.elasticsearch.query.RewriteFixture.Companion.INDEX
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How one node's rewrite goes from page to page: it skips the documents that do not fit the mapping, logs them and
 * holds the index at `behind` (#8959, #10373), under a claim it renews as it goes (#10755).
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ElasticsearchRewritePagingTest {
    private val cluster = RewriteFixture()
    private val time = cluster.time
    private val rewrites = cluster.rewrites

    /** The run of `state.name` as another node claims it. */
    private val theirs = RewriteMeta(listOf("state.name"), covers = listOf("state.name"), claim = "another-node")

    @AfterEach
    fun tearDown() = cluster.close()

    @Test
    fun `a rewrite that skipped refused documents keeps the debt owed, reports behind and runs no more (#8959, #10373)`() {
        cluster.pages = { ONE_REFUSED }
        val errors = rewriteLogs(Level.ERROR) { cluster.owe("state.name") }

        // Debt stays owed in _meta (claim released) and this node reports behind without running it again.
        rewrites.owes(INDEX).assert().isTrue()
        rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.HELD)
        rewrites.freshness(INDEX)!!.freshness.assert().isEqualTo(ReadFreshness.BEHIND)
        cluster.records.record.assert().isEqualTo(RewriteMeta(listOf("state.name")))
        errors.single().assert()
            .contains("[$INDEX]", "[state.name]", "indexed 5 documents", "skipped 1 refused documents")
            .contains("document [8] (status 400, mapper)")
            .contains("not run again", "stays owed", "behind", "written again", "rebuilt", "sink generation")
        time += 10.minutes
        cluster.look()
        rewrites.owes(INDEX).assert().isTrue()
        rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.HELD)
        cluster.runs.size.assert().isEqualTo(1)

        // Once another node clears the debt after the refused document is fixed, this node drops behind on next look.
        cluster.records.record = null
        time += 10.seconds
        cluster.look()
        rewrites.owes(INDEX).assert().isFalse()
        rewrites.freshness(INDEX).assert().isNull()
    }

    @Test
    fun `a failed claim release after refused pages retries releasing the claim without running pages again (#10373)`() {
        cluster.pages = {
            // Cause the post-page claim release to fail transiently once.
            cluster.records.changeFails = 1
            ONE_REFUSED
        }
        rewriteLogs(Level.ERROR) { cluster.owe("state.name") }.assert().hasSize(1)

        // Already marked held (behind) even though claim release failed; claim is still present.
        rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.HELD)
        cluster.records.record?.claim.assert().isNotNull()

        // Next look after back-off releases the claim without running the rewrite again.
        time += 10.seconds
        cluster.look()
        cluster.records.record.assert().isEqualTo(RewriteMeta(listOf("state.name")))
        cluster.runs.size.assert().isEqualTo(1)
        rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.HELD)
    }

    @Test
    fun `a held rewrite releases its own claim alone, never one another node made meanwhile (#10373)`() {
        cluster.pages = {
            cluster.records.changeFails = 1
            ONE_REFUSED
        }
        rewriteLogs(Level.ERROR) { cluster.owe("state.name") }.assert().hasSize(1)

        // Made after this node read its own claim, and before it releases it.
        cluster.records.beforeChange = { cluster.records.record = theirs }
        time += 10.seconds
        cluster.look()
        cluster.records.record.assert().isEqualTo(theirs)
        rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.HELD)
        cluster.runs.size.assert().isEqualTo(1)
    }

    @Test
    fun `a run another node claimed a moment earlier is followed, its claim left standing (#10755)`() {
        cluster.records.beforeChange = { cluster.records.record = theirs }
        cluster.owe("state.name")

        cluster.runs.assert().isEmpty()
        cluster.records.record.assert().isEqualTo(theirs)
        rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)
    }

    @Test
    fun `a claim overwritten with an earlier one of the same node starts no run until a later look (#10755)`() {
        cluster.pages = { throw IOException("a page failed") }
        rewriteLogs(Level.WARN) { cluster.owe("state.name") }.assert().hasSize(1)
        val earlier = checkNotNull(cluster.records.record)
        cluster.pages = { PagedRewriteResult(updated = 3) }
        cluster.records.afterChange = {
            cluster.records.afterChange = null
            cluster.records.record = earlier
        }
        time += 10.seconds
        cluster.look()
        cluster.runs.size.assert().isEqualTo(1)
        cluster.records.record.assert().isEqualTo(earlier)

        time += 10.seconds
        cluster.look()
        cluster.runs.size.assert().isEqualTo(2)
        cluster.records.record.assert().isNull()
        rewrites.owes(INDEX).assert().isFalse()
    }

    @Test
    fun `a field mapped while pages run is owed still once they end, and gets a run of its own (#8959)`(): Unit =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<PagedRewriteResult>()
            cluster.pages = {
                entered.complete(Unit)
                release.await()
            }
            val older = cluster.map("state.name")
            entered.await()
            // The pages were claimed for state.name alone: the newer debt waits, and starts nothing beside them.
            cluster.map("state.age").join()
            cluster.runs.assert().containsExactly(listOf("state.name"))
            cluster.records.record?.fields.assert().isEqualTo(listOf("state.name", "state.age"))
            cluster.records.record?.covers.assert().isEqualTo(listOf("state.name"))
            release.complete(PagedRewriteResult(updated = 1))
            older.join()
            // The older look settles what its run covered, and leaves the newer debt to its own look.
            rewrites.owes(INDEX).assert().isTrue()
            cluster.records.record.assert().isEqualTo(RewriteMeta(listOf("state.age")))

            time += 10.seconds
            rewrites.follow(INDEX)?.join()
            cluster.runs.assert().containsExactly(listOf("state.name"), listOf("state.age"))
            rewrites.owes(INDEX).assert().isFalse()
            cluster.records.record.assert().isNull()
        }

    @Test
    fun `refused pages covering a newly mapped field hold the newer debt at behind without rerunning (#10373)`() {
        cluster.pages = { ONE_REFUSED }
        // Mapped after the older look read the record and before it claims the run, which so covers both.
        cluster.records.beforeChange = {
            runBlocking {
                rewrites.owe(INDEX, listOf("state.age")) {
                    cluster.records.owe(INDEX, listOf("state.age"))
                    false
                }
            }
        }
        cluster.owe("state.name")

        cluster.runs.assert().containsExactly(listOf("state.name", "state.age"))
        cluster.records.record.assert().isEqualTo(RewriteMeta(listOf("state.name", "state.age")))
        rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.HELD)
        time += 10.seconds
        cluster.look()
        cluster.runs.size.assert().isEqualTo(1)
        rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.HELD)
    }

    @Test
    fun `pages renew their claim once each minute, and stop once another node has the run (#10755)`() {
        val claims = mutableListOf<String?>()
        val went = mutableListOf<Boolean>()
        cluster.pages = { onPage ->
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
        cluster.owe("state.name")

        went.assert().containsExactly(true, true, true, false)
        // Read at 0 s, 30 s and 60 s: renewed at the third.
        claims[1].assert().isEqualTo(claims[0])
        claims[2].assert().isNotNull().isNotEqualTo(claims[0])
        // The run it lost is not settled: the claim of the node that has it stands, and is followed.
        cluster.records.record.assert().isEqualTo(theirs)
        rewrites.owes(INDEX).assert().isTrue()
        time += 10.seconds
        cluster.look()
        cluster.runs.size.assert().isEqualTo(1)
    }

    @Test
    fun `a single heartbeat failure or reverted own token does not abort a paged rewrite (#10755)`() {
        val went = mutableListOf<Boolean>()
        cluster.pages = { onPage ->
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
        val warnings = rewriteLogs(Level.WARN) { cluster.owe("state.name") }

        went.assert().containsExactly(true, true)
        warnings.any { "renewing the claim of the paged rewrite failed" in it }.assert().isTrue()
        cluster.records.record.assert().isNull()
        rewrites.owes(INDEX).assert().isFalse()
    }

    @Test
    fun `heartbeat failures lasting past the stale window abort the paged rewrite so a peer can take over (#10755)`() {
        val went = mutableListOf<Boolean>()
        cluster.pages = { onPage ->
            cluster.records.changeFails = 5
            time += 60.seconds
            went += onPage() // 1m elapsed: tolerated
            time += 60.seconds
            went += onPage() // 2m elapsed: tolerated
            time += 60.seconds
            went += onPage() // 3m elapsed: throws out so paged rewrite aborts and backs off
            PagedRewriteResult(updated = 3)
        }
        rewriteLogs(Level.WARN) { cluster.owe("state.name") }.assert().isNotEmpty()

        went.assert().containsExactly(true, true)
        rewrites.owes(INDEX).assert().isTrue()
        cluster.records.record.assert().isNotNull()
    }
}
