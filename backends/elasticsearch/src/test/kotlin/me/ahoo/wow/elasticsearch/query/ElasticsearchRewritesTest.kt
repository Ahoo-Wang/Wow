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
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorCause
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.SearchResponse
import co.elastic.clients.elasticsearch.core.search.Hit
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.RefreshRequest
import co.elastic.clients.elasticsearch.indices.RefreshResponse
import co.elastic.clients.elasticsearch.tasks.ElasticsearchTasksAsyncClient
import co.elastic.clients.elasticsearch.tasks.GetTasksRequest
import co.elastic.clients.elasticsearch.tasks.GetTasksResponse
import co.elastic.clients.json.JsonData
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.list
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.slf4j.LoggerFactory
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.lang.management.ManagementFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Function
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * How a rewrite an index owes is followed (#8953): its task looked at once each interval whatever the queries, done
 * once it ended clean, run again after a back-off when it did not and a run again may end otherwise, given up when a
 * document does not fit the mapping. The cluster is a mock that answers the task as each row sets it.
 */
class ElasticsearchRewritesTest {
    private val time = TestTimeSource()
    private val refreshes = AtomicInteger()
    private val reads = AtomicInteger()
    private val started = CopyOnWriteArrayList<List<String>>()

    /** What the next reads of the task answer, in order; the last one stays. */
    private val answers = ArrayDeque<() -> CompletableFuture<GetTasksResponse>>()

    /** Whether the next start of a rewrite fails. */
    private var startFails = 0

    private val client: ElasticsearchAsyncClient = run {
        val indices = mockk<ElasticsearchIndicesAsyncClient>()
        every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } answers {
            refreshes.incrementAndGet()
            CompletableFuture.completedFuture(mockk<RefreshResponse>())
        }
        val tasks = mockk<ElasticsearchTasksAsyncClient>()
        every { tasks.get(any<Function<GetTasksRequest.Builder, ObjectBuilder<GetTasksRequest>>>()) } answers {
            reads.incrementAndGet()
            (if (answers.size > 1) answers.removeFirst() else answers.first()).invoke()
        }
        val hit = Hit.of<ObjectNode> { it.index(INDEX).id("a").source(JsonNodeFactory.instance.objectNode()) }
        val found = SearchResponse.of<ObjectNode> { response ->
            response.took(0).timedOut(false)
                .shards { it.total(1).successful(1).failed(0) }
                .hits { it.hits(listOf(hit)).total { total -> total.value(2).relation(TotalHitsRelation.Eq) } }
        }
        mockk {
            every { indices() } returns indices
            every { tasks() } returns tasks
            every { search(any<SearchRequest>(), ObjectNode::class.java) } returns
                CompletableFuture.completedFuture(found)
        }
    }

    private val rewrites = ElasticsearchRewrites(
        client,
        { _, fields ->
            if (startFails > 0) {
                startFails--
                throw IOException("no connection")
            }
            started += fields
            "node:${started.size}"
        },
        time,
    )

    /** The look the last query launched, if any. */
    @Volatile
    private var launched: Job? = null

    /** A query backend of the index whose queries have its rewrite looked at, as the bindings make it. */
    private val backend = ElasticsearchQueryBackend(
        AggregateType("ctx", "thing"),
        client,
        INDEX,
        object : ElasticsearchQueryDocuments {
            override val tieBreakers = emptyList<String>()
            override val storeFields = emptyList<String>()
            override fun record(source: ObjectNode): ObjectNode = source
        },
        before = { rewrites.follow(INDEX)?.let { launched = it } },
    )

    private suspend fun count() =
        backend.count(QueryAdmission.Trusted.count(CountQuery(limit = LIMIT), nativeSchema()))

    private suspend fun list() =
        backend.list(QueryAdmission.Trusted.list(ListQuery(limit = 1), nativeSchema())).toList()

    private fun status(
        completed: Boolean = true,
        response: String? = """{"updated":3,"failures":[]}""",
        error: ErrorCause? = null,
    ): () -> CompletableFuture<GetTasksResponse> = {
        CompletableFuture.completedFuture(
            mockk {
                every { completed() } returns completed
                every { error() } returns error
                every { response() } returns response?.let { JsonData.fromJson(it) }
            },
        )
    }

    private fun failing(failure: Throwable): () -> CompletableFuture<GetTasksResponse> =
        { CompletableFuture.failedFuture(failure) }

    private val gone = ElasticsearchException(
        "tasks.get",
        ErrorResponse.of {
            it.status(404).error { error -> error.type("resource_not_found_exception").reason("task not found") }
        },
    )

    /** One query's look, waited for: none when it is not due. */
    private fun look() = runBlocking { rewrites.follow(INDEX)?.join() }

    /** The events the rewrites logged at [level] while [block] ran. */
    private fun logged(level: Level, block: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(ElasticsearchRewrites::class.java.packageName) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == level }.map { it.formattedMessage }
    }

    @Test
    fun `a rewrite is started after a refresh, and its task is read once each interval whatever the queries`() {
        answers += status(completed = false)
        runBlocking { rewrites.owe(INDEX, listOf("state.name")) }
        listOf(refreshes.get(), started.size).assert().containsExactly(1, 1)

        repeat(5) { look() }
        reads.get().assert().isEqualTo(0)
        time += 10.seconds
        repeat(5) { look() }
        reads.get().assert().isEqualTo(1)
        rewrites.owes(INDEX).assert().isTrue()
    }

    @Test
    fun `a rewrite whose task ended clean is owed no more, and is not read again`() {
        answers += status()
        runBlocking { rewrites.owe(INDEX, listOf("state.name")) }
        time += 10.seconds
        look()

        rewrites.owes(INDEX).assert().isFalse()
        time += 10.seconds
        look()
        listOf(reads.get(), started.size).assert().containsExactly(1, 1)
    }

    @Test
    fun `a cancelled, lost or failed task runs again after a refresh and a back-off`() {
        val ends = listOf(
            status(response = """{"canceled":"by user request","failures":[]}"""),
            failing(gone),
            status(response = """{"failures":[{"index":"i","id":"1","status":429,"cause":{"type":"rejected"}}]}"""),
            status(response = null, error = ErrorCause.of { it.type("node_closed").reason("closed") }),
        )
        for (end in ends) {
            answers.clear()
            answers += end
            started.clear()
            refreshes.set(0)
            runBlocking { rewrites.owe(INDEX, listOf("state.name")) }
            time += 10.seconds
            look()
            // Not at once: after the back-off, at the next look a query makes.
            started.size.assert().isEqualTo(1)
            rewrites.owes(INDEX).assert().isTrue()
            answers.clear()
            answers += status()
            time += 10.seconds
            look()
            listOf(started.size, refreshes.get()).assert().containsExactly(2, 2)
            time += 10.seconds
            look()
            rewrites.owes(INDEX).assert().isFalse()
        }
    }

    @Test
    fun `a task a document did not fit the mapping of is given up, not run again, with one error naming it`() {
        answers += status(
            response = """{"failures":[{"index":"i","id":"7","status":429,"cause":{"type":"rejected"}},""" +
                """{"index":"i","id":"8","status":400,"cause":{"type":"mapper","reason":"not a date"}}]}""",
        )
        runBlocking { rewrites.owe(INDEX, listOf("state.name")) }
        time += 10.seconds
        val errors = logged(Level.ERROR) { look() }

        rewrites.owes(INDEX).assert().isFalse()
        errors.single().assert()
            .contains("[$INDEX]", "[state.name]", "document [8] (status 400, mapper: not a date)")
            .contains("not run again", "written again", "rebuilt", "sink generation")
        time += 10.minutes()
        look()
        started.size.assert().isEqualTo(1)
    }

    @Test
    fun `a read of the task that fails keeps the debt for the next look, and runs nothing again`() {
        answers += failing(IOException("timed out"))
        answers += status()
        runBlocking { rewrites.owe(INDEX, listOf("state.name")) }
        time += 10.seconds
        val warnings = logged(Level.WARN) { look() }
        warnings.single().assert().contains("[$INDEX]", "[state.name]", "looked at again in 10s")
        rewrites.owes(INDEX).assert().isTrue()
        time += 10.seconds
        look()

        rewrites.owes(INDEX).assert().isFalse()
        started.size.assert().isEqualTo(1)
    }

    @Test
    fun `a rewrite that does not start is owed, and starts at a look after a back-off that doubles`() {
        startFails = 2
        answers += status()
        runBlocking { rewrites.owe(INDEX, listOf("state.name")) }
        rewrites.owes(INDEX).assert().isTrue()
        time += 10.seconds
        look()
        // The second failure doubles the back-off: not due at 10 s, due at 20 s.
        time += 10.seconds
        look()
        started.size.assert().isEqualTo(0)
        time += 10.seconds
        look()
        started.size.assert().isEqualTo(1)
        time += 10.seconds
        look()
        rewrites.owes(INDEX).assert().isFalse()
    }

    @Test
    fun `while one query's look holds the claim, another query neither looks nor waits`(): Unit = runBlocking {
        val held = CompletableFuture<GetTasksResponse>()
        answers += { held }
        rewrites.owe(INDEX, listOf("state.name"))
        time += 10.seconds
        val first = checkNotNull(rewrites.follow(INDEX))
        // The look is still reading the task, past the interval and the longest back-off: a second query goes straight
        // on, with no look of its own.
        repeat(3) { rewrites.follow(INDEX).assert().isNull() }
        time += 10.minutes()
        repeat(3) { rewrites.follow(INDEX).assert().isNull() }
        held.complete(status()().get())
        first.join()
        reads.get().assert().isEqualTo(1)
        rewrites.owes(INDEX).assert().isFalse()
    }

    @Test
    fun `a look whose task's report has an unexpected shape fails nothing, and keeps the debt`() {
        answers += status(response = """{"failures":"none"}""")
        answers += status()
        runBlocking { rewrites.owe(INDEX, listOf("state.name")) }
        time += 10.seconds
        val job = runBlocking { checkNotNull(rewrites.follow(INDEX)).also { it.join() } }

        job.isCancelled.assert().isFalse()
        rewrites.owes(INDEX).assert().isTrue()
        time += 10.seconds
        look()
        rewrites.owes(INDEX).assert().isFalse()
        started.size.assert().isEqualTo(1)
    }

    @Test
    fun `an index that owes nothing costs one map read, with no look, no client call and no allocation`() {
        rewrites.follow(INDEX).assert().isNull()
        verify(exactly = 0) {
            client.tasks()
            client.indices()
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
        answers += failing(IOException("the tasks API is down"))
        rewrites.owe(INDEX, listOf("state.name"))
        time += 10.seconds

        count().assert().isEqualTo(2L)
        checkNotNull(launched).join()
        reads.get().assert().isEqualTo(1)
        rewrites.owes(INDEX).assert().isTrue()

        // A list, whose hook runs as its flow is collected, the same.
        launched = null
        time += 10.seconds
        list().size.assert().isEqualTo(1)
        checkNotNull(launched).join()
        reads.get().assert().isEqualTo(2)
        rewrites.owes(INDEX).assert().isTrue()
    }

    @Test
    @Timeout(QUERY_TIMEOUT_SECONDS)
    fun `a query answers while its look at the task still waits on the cluster`(): Unit = runBlocking {
        answers += { CompletableFuture() }
        rewrites.owe(INDEX, listOf("state.name"))
        time += 10.seconds

        count().assert().isEqualTo(2L)
        list().size.assert().isEqualTo(1)
        val look = checkNotNull(launched)
        look.isActive.assert().isTrue()
        look.cancel()
    }

    @Test
    fun `a query of an index that owes nothing launches no look and calls nothing but its search`(): Unit =
        runBlocking {
            count().assert().isEqualTo(2L)
            launched.assert().isNull()
            verify(exactly = 0) {
                client.tasks()
                client.indices()
            }
        }

    private fun Int.minutes() = (this * 60).seconds

    private companion object {
        const val INDEX = "wow_snapshot__ctx__thing"
        const val WARM_UP = 10_000
        const val LIMIT = 100

        /** A query held by its look would wait for a read that never answers: the row fails at this bound. */
        const val QUERY_TIMEOUT_SECONDS = 30L
        const val CALLS = 100_000
    }
}
