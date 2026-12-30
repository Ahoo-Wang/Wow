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
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.elasticsearch.query.RewriteFixture.Companion.INDEX
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.schema.QueryModelRef
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.lang.management.ManagementFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * How one node follows a rewrite an index owes (#8953): run at once, apart from the load and the queries that ask for
 * it, done once it ended clean, run again after a back-off when it failed, and dropped once the index is gone. How its
 * claim and the documents it skips go is [ElasticsearchRewritePagingTest]'s, and what several nodes make of one rewrite
 * [ElasticsearchRewriteCoordinationTest]'s.
 */
@Timeout(ElasticsearchRewritesTest.TIMEOUT_SECONDS)
class ElasticsearchRewritesTest {
    private val cluster = RewriteFixture()
    private val time = cluster.time
    private val rewrites = cluster.rewrites

    @AfterEach
    fun tearDown() = cluster.close()

    /** The look the last query launched, if any. */
    @Volatile
    private var launched: Job? = null

    /** A query backend of the index whose queries have its rewrite looked at, as the bindings make it. */
    private val backend = ElasticsearchQueryBackend(
        QueryModelRef.Snapshot(AggregateType("ctx", "thing")),
        cluster.client,
        INDEX,
        object : ElasticsearchQueryDocuments {
            override val payload = "state"
            override fun record(source: ObjectNode): ObjectNode = source
        },
        before = { rewrites.follow(INDEX)?.let { launched = it } },
    )

    private suspend fun count() =
        backend.count(QueryAdmission.Trusted.count(CountQuery(limit = LIMIT), nativeSchema()))

    private suspend fun list() =
        backend.list(QueryAdmission.Trusted.list(ListQuery(limit = 1), nativeSchema())).toList()

    /** [NAME] is mapped, which a node of the cluster did not acknowledge: its rewrite is owed, and looked at later. */
    private fun oweLater() {
        cluster.records.record = RewriteMeta(listOf(NAME))
        runBlocking { rewrites.owe(INDEX, listOf(NAME)) { false } }.assert().isNull()
    }

    @Test
    fun `a field mapped has its rewrite run at once, and once that ended clean the index owes nothing more`() {
        val infos = rewriteLogs(Level.INFO) { cluster.owe(NAME) }

        cluster.runs.assert().containsExactly(listOf(NAME))
        rewrites.owes(INDEX).assert().isFalse()
        rewrites.freshness(INDEX).assert().isNull()
        cluster.records.record.assert().isNull()
        infos.joinToString().assert().contains("[$INDEX]", "again for [$NAME], in pages", "3 updated")
        time += 10.seconds
        cluster.look()
        cluster.runs.size.assert().isEqualTo(1)
    }

    @Test
    fun `a rewrite that fails is owed still, and runs again after a back-off that doubles`() {
        val failures = ArrayDeque(listOf(IOException("timed out"), mappingFailure("security_exception", status = 403)))
        cluster.pages = {
            failures.removeFirstOrNull()?.let { throw it }
            PagedRewriteResult(updated = 3)
        }
        rewriteLogs(Level.WARN) { cluster.owe(NAME) }.single().assert()
            .contains("[$INDEX]", "[$NAME]", "timed out", "looked at again in 10s")
        rewrites.owes(INDEX).assert().isTrue()
        rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)

        time += 10.seconds
        rewriteLogs(Level.WARN) { cluster.look() }.single().assert().contains("looked at again in 20s")
        // Not due at 10 s any more, due at 20 s.
        time += 10.seconds
        cluster.look()
        cluster.runs.size.assert().isEqualTo(2)
        time += 10.seconds
        cluster.look()
        cluster.runs.size.assert().isEqualTo(3)
        rewrites.owes(INDEX).assert().isFalse()
        cluster.records.record.assert().isNull()
    }

    @Test
    fun `an index deleted while its pages run owes nothing, with no warning and no other run (#11672)`() {
        cluster.pages = {
            cluster.records.record = null
            throw indexGone()
        }
        rewriteLogs(Level.WARN) { cluster.owe(NAME) }.assert().isEmpty()

        rewrites.owes(INDEX).assert().isFalse()
        rewrites.freshness(INDEX).assert().isNull()
        time += 10.minutes
        cluster.look()
        cluster.runs.size.assert().isEqualTo(1)
        cluster.records.record.assert().isNull()

        // A page read of an index just deleted fails with the point in time that went with it.
        cluster.pages = {
            cluster.records.record = null
            throw mappingFailure("all shards failed", "search_phase_execution_exception", status = 404)
        }
        rewriteLogs(Level.WARN) { cluster.owe(NAME) }.assert().isEmpty()
        rewrites.owes(INDEX).assert().isFalse()
    }

    @Test
    fun `an index that is there and cannot be written through its alias is warned of, and owes the rewrite (#11672)`() {
        cluster.pages = { throw indexGone() }

        rewriteLogs(Level.WARN) { cluster.owe(NAME) }.single().assert().contains("[$INDEX]", "looked at again in 10s")
        rewrites.owes(INDEX).assert().isTrue()
        cluster.look()
        cluster.runs.size.assert().isEqualTo(1)
    }

    @Test
    fun `while a rewrite runs, neither the schema load that owes it nor a query waits, and none starts another`(): Unit =
        runBlocking {
            val began = CompletableDeferred<Unit>()
            val held = CompletableDeferred<PagedRewriteResult>()
            cluster.pages = {
                began.complete(Unit)
                held.await()
            }
            // The load goes on here, its look still in the pages.
            val look = cluster.map(NAME)
            began.await()
            // Past the interval and the longest back-off, a query goes straight on, with no look of its own.
            time += 10.minutes
            repeat(3) { rewrites.follow(INDEX).assert().isNull() }
            rewrites.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)

            held.complete(PagedRewriteResult(updated = 3))
            look.join()
            cluster.runs.size.assert().isEqualTo(1)
            rewrites.owes(INDEX).assert().isFalse()
        }

    @Test
    fun `a look cancelled while its pages run keeps the rewrite owed, run again at a later look`() {
        val began = CompletableDeferred<Unit>()
        cluster.pages = {
            began.complete(Unit)
            awaitCancellation()
        }
        runBlocking {
            val look = cluster.map(NAME)
            began.await()
            look.cancelAndJoin()
        }
        rewrites.owes(INDEX).assert().isTrue()

        cluster.pages = { PagedRewriteResult(updated = 3) }
        time += 10.seconds
        cluster.look()
        cluster.runs.size.assert().isEqualTo(2)
        rewrites.owes(INDEX).assert().isFalse()
    }

    @Test
    fun `an index that owes nothing costs one map read, with no look and no allocation`() {
        rewrites.follow(INDEX).assert().isNull()
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        repeat(WARM_UP) { rewrites.follow(INDEX) }
        val before = threads.currentThreadAllocatedBytes
        repeat(CALLS) { rewrites.follow(INDEX) }
        val allocated = threads.currentThreadAllocatedBytes - before
        // One object a call would be at least 16 bytes each: CALLS times that.
        allocated.assert().isLessThan(CALLS.toLong())
    }

    @Test
    fun `a query whose look fails answers as it would, and the debt stays`(): Unit = runBlocking {
        cluster.pages = { throw IOException("the cluster is away") }
        oweLater()
        time += 10.seconds

        count().assert().isEqualTo(2L)
        checkNotNull(launched).join()
        cluster.runs.size.assert().isEqualTo(1)
        rewrites.owes(INDEX).assert().isTrue()

        // A list, whose hook runs as its flow is collected, the same.
        launched = null
        time += 20.seconds
        list().size.assert().isEqualTo(1)
        checkNotNull(launched).join()
        cluster.runs.size.assert().isEqualTo(2)
        rewrites.owes(INDEX).assert().isTrue()
    }

    @Test
    fun `a query answers while the look it launched still rewrites the index`(): Unit = runBlocking {
        cluster.pages = { awaitCancellation() }
        oweLater()
        time += 10.seconds

        count().assert().isEqualTo(2L)
        list().size.assert().isEqualTo(1)
        val look = checkNotNull(launched)
        look.isActive.assert().isTrue()
        look.cancelAndJoin()
    }

    @Test
    fun `a query of an index that owes nothing launches no look`(): Unit = runBlocking {
        count().assert().isEqualTo(2L)
        launched.assert().isNull()
        cluster.runs.assert().isEmpty()
    }

    @Test
    fun `a mapping whose call failed still owes the rewrite, run after a back-off once the index is read to owe it`() {
        cluster.records.record = RewriteMeta(listOf(NAME))
        runCatching { runBlocking { rewrites.owe(INDEX, listOf(NAME)) { throw IOException("timed out") } } }
            .exceptionOrNull().assert().isInstanceOf(IOException::class.java)
        rewrites.owes(INDEX).assert().isTrue()
        cluster.runs.assert().isEmpty()

        time += 10.seconds
        cluster.look()
        cluster.runs.assert().containsExactly(listOf(NAME))
        rewrites.owes(INDEX).assert().isFalse()
    }

    @Test
    fun `a mapping whose call failed and that is not on the index owes nothing once read`() {
        cluster.records.mappedFields = mutableSetOf()
        runCatching { runBlocking { rewrites.owe(INDEX, listOf(NAME)) { throw IOException("timed out") } } }
        time += 10.seconds
        cluster.look()

        rewrites.owes(INDEX).assert().isFalse()
        cluster.records.record.assert().isNull()
        cluster.runs.assert().isEmpty()
    }

    @Test
    fun `a field whose mapping was refused is not recorded as owed once the others are mapped`() {
        runCatching {
            runBlocking {
                rewrites.owe(INDEX, listOf("state.age", NAME)) {
                    throw mappingFailure("mapper [state.age] cannot be changed")
                }
            }
        }
        cluster.owe(NAME)

        cluster.runs.assert().containsExactly(listOf(NAME))
        cluster.records.record.assert().isNull()
    }

    @Test
    fun `a mapping not acknowledged by every node is rewritten at a look after a back-off, not at once`() {
        oweLater()
        cluster.runs.assert().isEmpty()
        rewrites.owes(INDEX).assert().isTrue()

        time += 10.seconds
        cluster.look()
        cluster.runs.assert().containsExactly(listOf(NAME))
    }

    @Test
    fun `a look backing off between a query's read of the time and its claim is not followed at once`(): Unit =
        runBlocking {
            var interleave: (() -> Unit)? = null
            // The time as the rewrites read it, running [interleave] once, just after a read of it.
            val clock = object : TimeSource {
                override fun markNow(): TimeMark {
                    val mark = time.markNow()
                    return object : TimeMark {
                        override fun elapsedNow(): Duration = mark.elapsedNow().also {
                            interleave?.let { run ->
                                interleave = null
                                run()
                            }
                        }
                    }
                }
            }
            cluster.records.record = RewriteMeta(listOf(NAME))
            val rewrites = cluster.rewritesTimedBy(clock)
            // The first run stops without failing, so that the second one's failure is the first to back off.
            cluster.pages = { PagedRewriteResult(completed = false) }
            checkNotNull(rewrites.resume(INDEX, listOf(NAME))).join()
            val held = CompletableDeferred<PagedRewriteResult>()
            cluster.pages = { held.await() }
            time += 10.seconds
            val first = checkNotNull(rewrites.follow(INDEX))
            time += 10.seconds
            // This query reads the time while the first look still rewrites the index; then that run fails, and the
            // look backs off before this query claims.
            interleave = {
                held.completeExceptionally(IOException("timed out"))
                runBlocking { first.join() }
            }
            rewrites.follow(INDEX).assert().isNull()
            cluster.runs.size.assert().isEqualTo(2)
        }

    @Test
    fun `a clean run whose record was not written retries that alone, and goes on with what is still owed (#8958)`() {
        cluster.pages = {
            // Another node maps a field meanwhile, and the write that takes this run's off the record fails.
            cluster.records.owe(INDEX, listOf("state.b"))
            cluster.records.changeFails = 1
            PagedRewriteResult(updated = 3)
        }
        rewriteLogs(Level.WARN) { cluster.owe("state.a") }.assert().hasSize(1)
        rewrites.owes(INDEX).assert().isTrue()
        cluster.records.record?.fields.assert().isEqualTo(listOf("state.a", "state.b"))

        cluster.pages = { PagedRewriteResult(updated = 3) }
        time += 10.seconds
        cluster.look()
        cluster.runs.assert().containsExactly(listOf("state.a"), listOf("state.b"))
        rewrites.owes(INDEX).assert().isFalse()
        cluster.records.record.assert().isNull()
    }

    @Test
    fun `resumed debt runs once, and a field another node mapped has it looked at again (#8958)`() {
        fun resume(vararg fields: String): Job? =
            runBlocking { rewrites.resume(INDEX, fields.toList())?.also { it.join() } }
        resume().assert().isNull()
        rewrites.owes(INDEX).assert().isFalse()

        cluster.records.record = RewriteMeta(listOf("state.a"))
        cluster.pages = { throw IOException("timed out") }
        resume("state.a", "state.a").assert().isNotNull()
        rewrites.owes(INDEX).assert().isTrue()
        cluster.runs.assert().containsExactly(listOf("state.a"))
        // The debt covers it already: nothing is looked at.
        resume("state.a").assert().isNull()

        // A new field makes a debt of its own, which waits for the claim of the older one as for another node's.
        cluster.pages = { PagedRewriteResult(updated = 3) }
        runBlocking { cluster.records.owe(INDEX, listOf("state.b")) }
        resume("state.a", "state.b").assert().isNotNull()
        cluster.runs.size.assert().isEqualTo(1)
        time += 3.minutes
        cluster.look()
        cluster.runs.assert().containsExactly(listOf("state.a"), listOf("state.a", "state.b"))
        rewrites.owes(INDEX).assert().isFalse()
        cluster.records.record.assert().isNull()
    }

    internal companion object {
        private const val NAME = "state.name"

        /** A query held by its look would wait for a run that never ends: a row fails at this bound. */
        const val TIMEOUT_SECONDS = 30L

        const val WARM_UP = 10_000
        const val LIMIT = 100
        const val CALLS = 100_000
    }
}
