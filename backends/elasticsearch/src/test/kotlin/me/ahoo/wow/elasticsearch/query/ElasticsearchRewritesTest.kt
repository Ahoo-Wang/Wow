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
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorCause
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch.indices.RefreshResponse
import co.elastic.clients.elasticsearch.tasks.GetTasksResponse
import io.mockk.verify
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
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
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * How one node follows a rewrite an index owes (#8953): its task looked at once each interval whatever the queries,
 * done once it ended clean, run again after a back-off when it did not. A task a document did not fit the mapping of is
 * [ElasticsearchRewritePagingTest]'s, and what several nodes make of one rewrite
 * [ElasticsearchRewriteCoordinationTest]'s. The cluster is a mock that answers the task as each row sets it.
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

    /** The refreshes asked for, and the tasks started. */
    private fun runs(): List<Int> = listOf(cluster.refreshes.get(), cluster.started.size)

    @Test
    fun `a rewrite is started after a refresh, and its task is read once each interval whatever the queries`() {
        cluster.answer(taskStatus(completed = false))
        cluster.owe("state.name")
        runs().assert().containsExactly(1, 1)

        repeat(5) { cluster.look() }
        cluster.reads.get().assert().isEqualTo(0)
        time += 10.seconds
        repeat(5) { cluster.look() }
        cluster.reads.get().assert().isEqualTo(1)
        rewrites.owes(INDEX).assert().isTrue()
    }

    @Test
    fun `a rewrite whose task ended clean is owed no more, and is not read again`() {
        // A report with no failures field is as clean as one with none.
        cluster.answer(taskStatus(response = """{"updated":3}"""))
        cluster.owe("state.name")
        time += 10.seconds
        cluster.look()

        rewrites.owes(INDEX).assert().isFalse()
        cluster.records.record.assert().isNull()
        time += 10.seconds
        cluster.look()
        listOf(cluster.reads.get(), cluster.started.size).assert().containsExactly(1, 1)
    }

    @Test
    fun `a cancelled, lost or failed task runs again after a refresh and a back-off`() {
        fun ended(response: String?, error: ErrorCause? = null): () -> CompletableFuture<GetTasksResponse> =
            { CompletableFuture.completedFuture(taskStatus(response = response, error = error)) }
        val ends = listOf<() -> CompletableFuture<GetTasksResponse>>(
            ended("""{"canceled":"by user request","failures":[]}"""),
            { CompletableFuture.failedFuture(taskGone) },
            ended(
                """{"failures":[{"index":"i","id":"1","status":429,""" +
                    """"cause":{"type":"rejected","reason":"$VALUE"}}]}""",
            ),
            ended(null, ErrorCause.of { it.type("node_closed").reason(VALUE) }),
            // A scroll lost with its node, a write block, a slice cancelled alone: none is a document that misfits.
            ended(
                """{"failures":[{"index":"i","shard":0,"status":404,""" +
                    """"reason":{"type":"missing","reason":"$VALUE"}}]}""",
            ),
            ended("""{"failures":[{"index":"i","shard":0,"status":400,"reason":{"type":"query"}}]}"""),
            // A shard failure naming no index, its reason a bare text: neither is quoted.
            ended("""{"failures":[{"shard":1,"status":500,"reason":"$VALUE"}]}"""),
            // A search timeout ends the task early, with no failure.
            ended("""{"updated":1,"timed_out":true,"failures":[]}"""),
            ended("""{"failures":[{"index":"i","id":"1","status":403,"cause":{"type":"block"}}]}"""),
            ended("""{"failures":[],"slices":[{"slice_id":0},{"slice_id":1,"canceled":"by user"}]}"""),
            // A report Elasticsearch did not write, and a failure of no known shape: neither is a document refused.
            ended(null),
            ended("""{"failures":["unknown"]}"""),
        )
        for (end in ends) {
            cluster.answers.clear()
            cluster.answers += end
            cluster.started.clear()
            cluster.refreshes.set(0)
            cluster.owe("state.name")
            time += 10.seconds
            // Elasticsearch's reason quotes a preview of the value: never logged, its type is (#9828).
            rewriteLogs(Level.WARN) { cluster.look() }.joinToString().assert().isNotEmpty().doesNotContain(VALUE)
            // Not at once: after the back-off, at the next look a query makes. Until then no node follows a dead task.
            cluster.started.size.assert().isEqualTo(1)
            rewrites.owes(INDEX).assert().isTrue()
            cluster.records.record.assert().isEqualTo(RewriteMeta(listOf("state.name")))
            cluster.answers.clear()
            cluster.answer()
            time += 10.seconds
            cluster.look()
            runs().assert().containsExactly(2, 2)
            time += 10.seconds
            cluster.look()
            rewrites.owes(INDEX).assert().isFalse()
        }
    }

    @Test
    fun `a read of the task that fails keeps the debt for the next look, and runs nothing again`() {
        cluster.answer(IOException("timed out"))
        cluster.answer(
            ElasticsearchException(
                "tasks.get",
                ErrorResponse.of { it.status(503).error { error -> error.type("unavailable").reason("no master") } },
            ),
        )
        cluster.answer()
        cluster.owe("state.name")
        time += 10.seconds
        val warnings = rewriteLogs(Level.WARN) { cluster.look() }
        warnings.single().assert().contains("[$INDEX]", "[state.name]", "looked at again in 10s")
        rewrites.owes(INDEX).assert().isTrue()
        // An Elasticsearch failure that is not "gone" is kept the same way, with the back-off doubled.
        time += 10.seconds
        rewriteLogs(Level.WARN) { cluster.look() }.single().assert().contains("looked at again in 20s")
        rewrites.owes(INDEX).assert().isTrue()
        time += 20.seconds
        cluster.look()

        rewrites.owes(INDEX).assert().isFalse()
        cluster.started.size.assert().isEqualTo(1)
    }

    @Test
    fun `while a rewrite starts, neither the schema load that owes it nor a query waits, and none starts another`(): Unit =
        runBlocking {
            val held = CompletableFuture<RefreshResponse>()
            cluster.heldRefresh = held
            // The load goes on here, its look still at the refresh.
            val look = cluster.map("state.name")
            while (cluster.refreshes.get() == 0) yield()
            time += 10.minutes
            rewrites.follow(INDEX).assert().isNull()
            held.complete(cluster.refreshed())
            look.join()
            runs().assert().containsExactly(1, 1)
        }

    @Test
    fun `a look cancelled while its refresh runs keeps the rewrite owed, started at a later look`() {
        cluster.heldRefresh = CompletableFuture()
        runBlocking {
            val look = cluster.map("state.name")
            while (cluster.refreshes.get() == 0) yield()
            look.cancelAndJoin()
        }
        rewrites.owes(INDEX).assert().isTrue()
        cluster.started.size.assert().isEqualTo(0)

        cluster.heldRefresh = null
        time += 10.seconds
        cluster.look()
        cluster.started.size.assert().isEqualTo(1)
    }

    @Test
    fun `a rewrite that does not start is owed, and starts at a look after a back-off that doubles`() {
        cluster.startFails = 2
        cluster.answer()
        cluster.owe("state.name")
        rewrites.owes(INDEX).assert().isTrue()
        time += 10.seconds
        cluster.look()
        // The second failure doubles the back-off: not due at 10 s, due at 20 s.
        time += 10.seconds
        cluster.look()
        cluster.started.size.assert().isEqualTo(0)
        time += 10.seconds
        cluster.look()
        cluster.started.size.assert().isEqualTo(1)
        time += 10.seconds
        cluster.look()
        rewrites.owes(INDEX).assert().isFalse()
    }

    @Test
    fun `while one query's look holds the claim, another query neither looks nor waits`(): Unit = runBlocking {
        val held = CompletableFuture<GetTasksResponse>()
        cluster.answers += { held }
        cluster.map("state.name").join()
        time += 10.seconds
        val first = checkNotNull(rewrites.follow(INDEX))
        // The look is still reading the task, past the interval and the longest back-off: a second query goes straight
        // on, with no look of its own.
        repeat(3) { rewrites.follow(INDEX).assert().isNull() }
        time += 10.minutes
        repeat(3) { rewrites.follow(INDEX).assert().isNull() }
        held.complete(taskStatus())
        first.join()
        cluster.reads.get().assert().isEqualTo(1)
        rewrites.owes(INDEX).assert().isFalse()
    }

    @Test
    fun `a look whose task's report has an unexpected shape fails nothing, and keeps the debt`() {
        cluster.answer(taskStatus(response = """{"failures":"none"}"""))
        cluster.answer()
        cluster.owe("state.name")
        time += 10.seconds
        val job = runBlocking { checkNotNull(rewrites.follow(INDEX)).also { it.join() } }

        job.isCancelled.assert().isFalse()
        rewrites.owes(INDEX).assert().isTrue()
        time += 10.seconds
        cluster.look()
        rewrites.owes(INDEX).assert().isFalse()
        cluster.started.size.assert().isEqualTo(1)
    }

    @Test
    fun `an index that owes nothing costs one map read, with no look, no client call and no allocation`() {
        rewrites.follow(INDEX).assert().isNull()
        verify(exactly = 0) {
            cluster.client.tasks()
            cluster.client.indices()
        }
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        repeat(WARM_UP) { rewrites.follow(INDEX) }
        val before = threads.currentThreadAllocatedBytes
        repeat(CALLS) { rewrites.follow(INDEX) }
        val allocated = threads.currentThreadAllocatedBytes - before
        // One object a call would be at least 16 bytes each: CALLS times that.
        allocated.assert().isLessThan(CALLS.toLong())
    }

    @Test
    fun `a query whose look at the task fails answers as it would, and the debt stays`(): Unit = runBlocking {
        cluster.answer(IOException("the tasks API is down"))
        cluster.map("state.name").join()
        time += 10.seconds

        count().assert().isEqualTo(2L)
        checkNotNull(launched).join()
        cluster.reads.get().assert().isEqualTo(1)
        rewrites.owes(INDEX).assert().isTrue()

        // A list, whose hook runs as its flow is collected, the same.
        launched = null
        time += 10.seconds
        list().size.assert().isEqualTo(1)
        checkNotNull(launched).join()
        cluster.reads.get().assert().isEqualTo(2)
        rewrites.owes(INDEX).assert().isTrue()
    }

    @Test
    fun `a query answers while its look at the task still waits on the cluster`(): Unit = runBlocking {
        cluster.answers += { CompletableFuture() }
        cluster.map("state.name").join()
        time += 10.seconds

        count().assert().isEqualTo(2L)
        list().size.assert().isEqualTo(1)
        val look = checkNotNull(launched)
        look.isActive.assert().isTrue()
        look.cancelAndJoin()
    }

    @Test
    fun `a query of an index that owes nothing launches no look and calls nothing but its search`(): Unit =
        runBlocking {
            count().assert().isEqualTo(2L)
            launched.assert().isNull()
            verify(exactly = 0) {
                cluster.client.tasks()
                cluster.client.indices()
            }
        }

    @Test
    fun `a mapping whose call failed still owes the rewrite, run after a back-off once the index is read to owe it`() {
        cluster.records.record = RewriteMeta(listOf("state.name"))
        runCatching { runBlocking { rewrites.owe(INDEX, listOf("state.name")) { throw IOException("timed out") } } }
            .exceptionOrNull().assert().isInstanceOf(IOException::class.java)
        rewrites.owes(INDEX).assert().isTrue()
        runs().assert().containsExactly(0, 0)

        cluster.answer()
        time += 10.seconds
        cluster.look()
        runs().assert().containsExactly(1, 1)
        time += 10.seconds
        cluster.look()
        rewrites.owes(INDEX).assert().isFalse()
    }

    @Test
    fun `a mapping whose call failed and that is not on the index owes nothing once read`() {
        cluster.records.mappedFields = mutableSetOf()
        runCatching { runBlocking { rewrites.owe(INDEX, listOf("state.name")) { throw IOException("timed out") } } }
        time += 10.seconds
        cluster.look()

        rewrites.owes(INDEX).assert().isFalse()
        cluster.records.record.assert().isNull()
        runs().assert().containsExactly(0, 0)
    }

    @Test
    fun `a field whose mapping was refused is not recorded as owed once the others are mapped`() {
        runCatching {
            runBlocking {
                rewrites.owe(INDEX, listOf("state.age", "state.name")) {
                    throw mappingFailure("mapper [state.age] cannot be changed")
                }
            }
        }
        cluster.owe("state.name")

        cluster.started.assert().containsExactly(listOf("state.name"))
        cluster.records.record?.fields.assert().isEqualTo(listOf("state.name"))
    }

    @Test
    fun `a 403 reading the task names the missing monitor privilege, unlike a 403 writing the record`() {
        val forbidden = mappingFailure("security_exception", status = 403)
        cluster.answer(forbidden)
        cluster.owe("state.name")
        time += 10.seconds
        val taskWarnings = rewriteLogs(Level.WARN) { cluster.look() }
        taskWarnings.single().assert().contains("check the cluster privilege monitor")

        // A 403 on `_meta` change (missing index `manage`) must NOT misblame `monitor`.
        val other = RewriteFixture()
        try {
            other.records.record = RewriteMeta(listOf("state.name"))
            other.records.nextChangeFailure = forbidden
            val writeWarnings = rewriteLogs(Level.WARN) {
                runBlocking { other.rewrites.resume(INDEX, listOf("state.name"))?.join() }
            }
            writeWarnings.single().assert().doesNotContain("monitor")
        } finally {
            other.close()
        }
    }

    @Test
    fun `a mapping not acknowledged by every node is rewritten at a look after a back-off, not at once`() {
        cluster.records.record = RewriteMeta(listOf("state.name"))
        runBlocking { rewrites.owe(INDEX, listOf("state.name")) { false } }.assert().isNull()
        cluster.started.size.assert().isEqualTo(0)
        rewrites.owes(INDEX).assert().isTrue()

        time += 10.seconds
        cluster.look()
        runs().assert().containsExactly(1, 1)
    }

    @Test
    fun `a refresh that failed on a shard copy starts no rewrite, which runs after a back-off`() {
        cluster.refreshFails = 1
        cluster.owe("state.name")
        cluster.started.size.assert().isEqualTo(0)
        rewrites.owes(INDEX).assert().isTrue()

        cluster.refreshFails = 0
        time += 10.seconds
        cluster.look()
        cluster.started.size.assert().isEqualTo(1)
    }

    @Test
    fun `a field mapped while a rewrite runs gets one run of its own once the older task ended`(): Unit = runBlocking {
        val held = CompletableFuture<GetTasksResponse>()
        cluster.answers += { held }
        cluster.answer(taskStatus(completed = false))
        cluster.answer()
        cluster.map("state.name").join()
        time += 10.seconds
        val older = checkNotNull(rewrites.follow(INDEX))
        while (cluster.reads.get() == 0) yield()
        cluster.map("state.age").join()
        cluster.records.record.assert()
            .isEqualTo(RewriteMeta(listOf("state.name", "state.age"), covers = listOf("state.name"), task = "node:1"))

        // The older look settles what its task covered, and leaves the newer debt to its own look.
        held.complete(taskStatus())
        older.join()
        rewrites.owes(INDEX).assert().isTrue()
        cluster.records.record.assert().isEqualTo(RewriteMeta(listOf("state.age")))

        time += 10.seconds
        rewrites.follow(INDEX)?.join()
        cluster.started.assert().containsExactly(listOf("state.name"), listOf("state.age"))
        time += 10.seconds
        rewrites.follow(INDEX)?.join()
        rewrites.owes(INDEX).assert().isFalse()
        cluster.records.record.assert().isNull()
    }

    @Test
    fun `a look backing off between a query's read of the time and its claim is not followed at once`(): Unit =
        runBlocking {
            val held = CompletableFuture<GetTasksResponse>()
            cluster.answers += { held }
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
            cluster.records.record = RewriteMeta(listOf("state.name"))
            val rewrites = cluster.rewritesTimedBy(clock)
            checkNotNull(rewrites.resume(INDEX, listOf("state.name"))).join()
            time += 10.seconds
            val first = checkNotNull(rewrites.follow(INDEX))
            time += 10.seconds
            // This query reads the time while the first look still reads its task; then that read fails, and the look
            // backs off before this query claims.
            interleave = {
                held.completeExceptionally(IOException("timed out"))
                runBlocking { first.join() }
            }
            rewrites.follow(INDEX).assert().isNull()
            cluster.reads.get().assert().isEqualTo(1)
        }

    @Test
    fun `resumed debt starts once, follows the run for new fields too, and retries a clear that failed (#8958)`() {
        fun resume(vararg fields: String) = runBlocking { rewrites.resume(INDEX, fields.toList())?.join() }
        resume()
        rewrites.owes(INDEX).assert().isFalse()

        cluster.records.record = RewriteMeta(listOf("state.a"))
        resume("state.a", "state.a")
        rewrites.owes(INDEX).assert().isTrue()
        cluster.started.assert().containsExactly(listOf("state.a"))

        // Already covered by the active debt: nothing is looked at. A field another node added is not covered by the
        // run, which is followed: no second one is started beside it.
        runBlocking { rewrites.resume(INDEX, listOf("state.a")).assert().isNull() }
        cluster.answer(taskStatus(completed = false))
        cluster.answer()
        runBlocking { cluster.records.owe(INDEX, listOf("state.b")) }
        resume("state.a", "state.b")
        listOf(cluster.reads.get(), cluster.started.size).assert().containsExactly(1, 1)

        // Clean end whose clear fails transiently: stays owed, then retries only the clear, and goes on with the rest.
        cluster.records.changeFails = 1
        time += 10.seconds
        cluster.look()
        rewrites.owes(INDEX).assert().isTrue()
        cluster.records.record?.fields.assert().isEqualTo(listOf("state.a", "state.b"))
        val readsBeforeRetry = cluster.reads.get()

        time += 10.seconds
        cluster.look()
        cluster.reads.get().assert().isEqualTo(readsBeforeRetry)
        cluster.started.assert().containsExactly(listOf("state.a"), listOf("state.b"))
        time += 10.seconds
        cluster.look()
        rewrites.owes(INDEX).assert().isFalse()
        cluster.records.record.assert().isNull()
    }

    internal companion object {
        /** A value Elasticsearch's reason quotes, as a mapper error does. */
        private const val VALUE = "value [4111-1111]"

        /** A query held by its look would wait for a read that never answers: a row fails at this bound. */
        const val TIMEOUT_SECONDS = 30L

        const val WARM_UP = 10_000
        const val LIMIT = 100
        const val CALLS = 100_000
    }
}
