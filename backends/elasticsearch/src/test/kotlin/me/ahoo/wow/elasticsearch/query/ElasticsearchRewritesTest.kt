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
import ch.qos.logback.core.AppenderBase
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.list
import org.junit.jupiter.api.AfterEach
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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * How a rewrite an index owes is followed (#8953): its task looked at once each interval whatever the queries, done
 * once it ended clean, run again after a back-off when it did not and a run again may end otherwise, given up when a
 * document does not fit the mapping. The cluster is a mock that answers the task as each row sets it.
 */
@Suppress("LargeClass") // One mock cluster for every way a rewrite's task ends; split, each part would rebuild it.
@Timeout(ElasticsearchRewritesTest.TIMEOUT_SECONDS)
class ElasticsearchRewritesTest {
    private val time = TestTimeSource()
    private val refreshes = AtomicInteger()
    private val reads = AtomicInteger()
    private val started = CopyOnWriteArrayList<List<String>>()

    /** What the next reads of the task answer, in order; the last one stays. */
    private val answers = ArrayDeque<() -> CompletableFuture<GetTasksResponse>>()

    /** Whether the next start of a rewrite fails. */
    private var startFails = 0

    /** How many times the paged fallback rewrite was invoked. */
    private val pagedCalls = AtomicInteger()

    /** The behavior of the paged fallback rewrite when `_update_by_query` hits a 400 document refusal. */
    private var pagedHandler: suspend (String, List<String>, () -> Boolean) -> PagedRewriteResult = { _, _, active ->
        if (active()) {
            PagedRewriteResult(
                updated = 5,
                refusedCount = 1,
                refusedSamples = listOf(RefusedDocument("8", 400, "mapper")),
            )
        } else {
            PagedRewriteResult(completed = false)
        }
    }

    private val client: ElasticsearchAsyncClient = run {
        val indices = mockk<ElasticsearchIndicesAsyncClient>()
        every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } answers {
            refreshes.incrementAndGet()
            heldRefresh ?: CompletableFuture.completedFuture(
                RefreshResponse.of {
                    it.shards { shards -> shards.total(1).successful(1 - refreshFails).failed(refreshFails) }
                },
            )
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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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
        { _, _ -> mapsNow },
        time,
        scope = scope,
        rewritePaged = { index, fields, active ->
            pagedCalls.incrementAndGet()
            pagedHandler(index, fields, active)
        },
    )

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    /** A mapping put and acknowledged by every node. */
    private val mapped: suspend () -> Boolean = { true }

    /** Whether the index maps the fields when a debt whose mapping failed reads it. */
    private var mapsNow = true

    /** How many shard copies the next refreshes fail on. */
    private var refreshFails = 0

    /** A refresh that answers only when the row completes it, if set. */
    private var heldRefresh: CompletableFuture<RefreshResponse>? = null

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
        val logger = LoggerFactory.getLogger(ElasticsearchRewrites::class.java) as Logger
        val events = CopyOnWriteArrayList<ILoggingEvent>()
        val appender = object : AppenderBase<ILoggingEvent>() {
            override fun append(eventObject: ILoggingEvent) {
                events += eventObject
            }
        }.apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
        return events.filter { it.level == level }.map { it.formattedMessage }
    }

    @Test
    fun `a rewrite is started after a refresh, and its task is read once each interval whatever the queries`() {
        answers += status(completed = false)
        runBlocking { rewrites.owe(INDEX, listOf("state.name"), mapped) }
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
        // A report with no failures field is as clean as one with none.
        answers += status(response = """{"updated":3}""")
        runBlocking { rewrites.owe(INDEX, listOf("state.name"), mapped) }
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
            status(
                response = """{"failures":[{"index":"i","id":"1","status":429,""" +
                    """"cause":{"type":"rejected","reason":"$VALUE"}}]}""",
            ),
            status(response = null, error = ErrorCause.of { it.type("node_closed").reason(VALUE) }),
            // A scroll lost with its node, a write block, a slice cancelled alone: none is a document that misfits.
            status(
                response = """{"failures":[{"index":"i","shard":0,"status":404,""" +
                    """"reason":{"type":"missing","reason":"$VALUE"}}]}""",
            ),
            status(response = """{"failures":[{"index":"i","shard":0,"status":400,"reason":{"type":"query"}}]}"""),
            // A shard failure naming no index, its reason a bare text: neither is quoted.
            status(response = """{"failures":[{"shard":1,"status":500,"reason":"$VALUE"}]}"""),
            // A search timeout ends the task early, with no failure.
            status(response = """{"updated":1,"timed_out":true,"failures":[]}"""),
            status(response = """{"failures":[{"index":"i","id":"1","status":403,"cause":{"type":"block"}}]}"""),
            status(response = """{"failures":[],"slices":[{"slice_id":0},{"slice_id":1,"canceled":"by user"}]}"""),
            // A report Elasticsearch did not write, and a failure of no known shape: neither is a document refused.
            status(response = null),
            status(response = """{"failures":["unknown"]}"""),
        )
        for (end in ends) {
            answers.clear()
            answers += end
            started.clear()
            refreshes.set(0)
            runBlocking { rewrites.owe(INDEX, listOf("state.name"), mapped) }
            time += 10.seconds
            // Elasticsearch's reason quotes a preview of the value: never logged, its type is (#9828).
            logged(Level.WARN) { look() }.joinToString().assert().doesNotContain(VALUE)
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
    fun `a task a document did not fit the mapping of falls back to a paged rewrite and logs the refused documents (#8959)`() {
        answers += status(
            response = """{"failures":[{"index":"i","id":"7","status":429,"cause":{"type":"rejected"}},""" +
                """{"index":"i","id":"8","status":400,"cause":{"type":"mapper","reason":"not a date"}}]}""",
        )
        runBlocking { rewrites.owe(INDEX, listOf("state.name"), mapped) }
        time += 10.seconds
        val errors = logged(Level.ERROR) { look() }

        rewrites.owes(INDEX).assert().isFalse()
        pagedCalls.get().assert().isEqualTo(1)
        errors.single().assert()
            .contains("[$INDEX]", "[state.name]", "indexed 5 documents", "skipped 1 refused documents")
            .contains("document [8] (status 400, mapper)")
            // Elasticsearch's reason quotes a preview of the value: it is never logged (#9828).
            .doesNotContain("not a date")
            .contains("not run again", "written again", "rebuilt", "sink generation")
        time += 10.minutes()
        look()
        started.size.assert().isEqualTo(1)
        pagedCalls.get().assert().isEqualTo(1)
    }

    @Test
    fun `a transient failure during paged fallback retries paged rewrite directly without restarting update_by_query (#8959)`() {
        var attempts = 0
        pagedHandler = { _, _, _ ->
            attempts++
            if (attempts == 1) throw IOException("bulk 429")
            PagedRewriteResult(updated = 12, refusedCount = 0)
        }
        answers += status(
            response = """{"failures":[{"index":"i","id":"8","status":400,"cause":{"type":"mapper","reason":"bad"}}]}""",
        )
        runBlocking { rewrites.owe(INDEX, listOf("state.name"), mapped) }
        time += 10.seconds
        logged(Level.WARN) { look() }.assert().isNotEmpty()
        rewrites.owes(INDEX).assert().isTrue()
        started.size.assert().isEqualTo(1)
        pagedCalls.get().assert().isEqualTo(1)

        // After backoff, look() goes straight to paged rewrite and finishes cleanly with 0 refused documents.
        time += 10.seconds
        val infos = logged(Level.INFO) { look() }
        rewrites.owes(INDEX).assert().isFalse()
        started.size.assert().isEqualTo(1)
        pagedCalls.get().assert().isEqualTo(2)
        infos.any { "12 updated" in it }.assert().isTrue()
    }

    @Test
    fun `a paged rewrite superseded before finishing does not clear the newer debt (#8959)`(): Unit = runBlocking {
        val entered = CompletableFuture<Unit>()
        val release = CompletableFuture<Unit>()
        pagedHandler = { _, _, _ ->
            entered.complete(Unit)
            release.join()
            // Even if completed=true returns after a newer owe() replaced the debt, runPaged skips finish().
            PagedRewriteResult(updated = 1, completed = true)
        }
        answers += status(
            response = """{"failures":[{"index":"i","id":"8","status":400,"cause":{"type":"mapper","reason":"bad"}}]}""",
        )
        answers += status(completed = false)
        rewrites.owe(INDEX, listOf("state.name"), mapped)
        time += 10.seconds
        val older = checkNotNull(rewrites.follow(INDEX))
        entered.join()
        rewrites.owe(INDEX, listOf("state.age"), mapped)
        release.complete(Unit)
        older.join()
        rewrites.owes(INDEX).assert().isTrue()
    }

    @Test
    fun `a read of the task that fails keeps the debt for the next look, and runs nothing again`() {
        answers += failing(IOException("timed out"))
        answers += failing(
            ElasticsearchException(
                "tasks.get",
                ErrorResponse.of { it.status(503).error { error -> error.type("unavailable").reason("no master") } },
            ),
        )
        answers += status()
        runBlocking { rewrites.owe(INDEX, listOf("state.name"), mapped) }
        time += 10.seconds
        val warnings = logged(Level.WARN) { look() }
        warnings.single().assert().contains("[$INDEX]", "[state.name]", "looked at again in 10s")
        rewrites.owes(INDEX).assert().isTrue()
        // An Elasticsearch failure that is not "gone" is kept the same way, with the back-off doubled.
        time += 10.seconds
        logged(Level.WARN) { look() }.single().assert().contains("looked at again in 20s")
        rewrites.owes(INDEX).assert().isTrue()
        time += 20.seconds
        look()

        rewrites.owes(INDEX).assert().isFalse()
        started.size.assert().isEqualTo(1)
    }

    @Test
    fun `while a schema load starts the rewrite it owes, a query's look neither starts it again nor waits`() {
        val held = CompletableFuture<RefreshResponse>()
        heldRefresh = held
        runBlocking {
            val load = launch { rewrites.owe(INDEX, listOf("state.name"), mapped) }
            while (refreshes.get() == 0) yield()
            time += 10.minutes()
            rewrites.follow(INDEX).assert().isNull()
            held.complete(RefreshResponse.of { it.shards { shards -> shards.total(1).successful(1).failed(0) } })
            load.join()
        }
        listOf(refreshes.get(), started.size).assert().containsExactly(1, 1)
    }

    @Test
    fun `a task given up after a field was mapped again does not clear the newer rewrite`(): Unit = runBlocking {
        val held = CompletableFuture<GetTasksResponse>()
        answers += { held }
        answers += status(completed = false)
        rewrites.owe(INDEX, listOf("state.name"), mapped)
        time += 10.seconds
        val older = checkNotNull(rewrites.follow(INDEX))
        rewrites.owe(INDEX, listOf("state.age"), mapped)

        held.complete(
            status(response = """{"failures":[{"index":"i","id":"8","status":400,"cause":{"type":"mapper"}}]}""")()
                .get(),
        )
        older.join()
        rewrites.owes(INDEX).assert().isTrue()
    }

    @Test
    fun `a schema load cancelled while its refresh runs keeps the rewrite owed, started at a later look`() {
        val held = CompletableFuture<RefreshResponse>()
        heldRefresh = held
        runBlocking {
            val load = launch { rewrites.owe(INDEX, listOf("state.name"), mapped) }
            while (refreshes.get() == 0) yield()
            load.cancel()
            load.join()
        }
        rewrites.owes(INDEX).assert().isTrue()
        started.size.assert().isEqualTo(0)

        heldRefresh = null
        answers += status()
        time += 10.seconds
        look()
        started.size.assert().isEqualTo(1)
    }

    @Test
    fun `a rewrite that does not start is owed, and starts at a look after a back-off that doubles`() {
        startFails = 2
        answers += status()
        runBlocking { rewrites.owe(INDEX, listOf("state.name"), mapped) }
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
        rewrites.owe(INDEX, listOf("state.name"), mapped)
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
        runBlocking { rewrites.owe(INDEX, listOf("state.name"), mapped) }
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
        rewrites.owe(INDEX, listOf("state.name"), mapped)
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
    fun `a query answers while its look at the task still waits on the cluster`(): Unit = runBlocking {
        answers += { CompletableFuture() }
        rewrites.owe(INDEX, listOf("state.name"), mapped)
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
                client.tasks()
                client.indices()
            }
        }

    @Test
    fun `a mapping whose call failed still owes the rewrite, run after a back-off once the index is read to map it`() {
        runCatching { runBlocking { rewrites.owe(INDEX, listOf("state.name")) { throw IOException("timed out") } } }
            .exceptionOrNull().assert().isInstanceOf(IOException::class.java)
        rewrites.owes(INDEX).assert().isTrue()
        listOf(refreshes.get(), started.size).assert().containsExactly(0, 0)

        answers += status()
        time += 10.seconds
        look()
        listOf(refreshes.get(), started.size).assert().containsExactly(1, 1)
        time += 10.seconds
        look()
        rewrites.owes(INDEX).assert().isFalse()
    }

    @Test
    fun `a mapping whose call failed and that is not on the index owes nothing once read`() {
        mapsNow = false
        runCatching { runBlocking { rewrites.owe(INDEX, listOf("state.name")) { throw IOException("refused") } } }
        time += 10.seconds
        look()

        rewrites.owes(INDEX).assert().isFalse()
        listOf(refreshes.get(), started.size).assert().containsExactly(0, 0)
    }

    @Test
    fun `a mapping not acknowledged by every node is rewritten at a look after a back-off, not at once`() {
        answers += status()
        runBlocking { rewrites.owe(INDEX, listOf("state.name")) { false } }
        started.size.assert().isEqualTo(0)
        rewrites.owes(INDEX).assert().isTrue()

        time += 10.seconds
        look()
        listOf(refreshes.get(), started.size).assert().containsExactly(1, 1)
    }

    @Test
    fun `a refresh that failed on a shard copy starts no rewrite, which runs after a back-off`() {
        refreshFails = 1
        runBlocking { rewrites.owe(INDEX, listOf("state.name"), mapped) }
        started.size.assert().isEqualTo(0)
        rewrites.owes(INDEX).assert().isTrue()

        refreshFails = 0
        answers += status()
        time += 10.seconds
        look()
        started.size.assert().isEqualTo(1)
    }

    @Test
    fun `a field mapped while a rewrite is owed runs one rewrite of both, not cleared by the older task's end`(): Unit =
        runBlocking {
            val held = CompletableFuture<GetTasksResponse>()
            answers += { held }
            answers += status(completed = false)
            rewrites.owe(INDEX, listOf("state.name"), mapped)
            time += 10.seconds
            val older = checkNotNull(rewrites.follow(INDEX))
            rewrites.owe(INDEX, listOf("state.age"), mapped)
            started.last().assert().containsExactly("state.name", "state.age")

            // The older task ends clean while the newer one runs: the newer debt stays.
            held.complete(status()().get())
            older.join()
            rewrites.owes(INDEX).assert().isTrue()
        }

    @Test
    fun `a look backing off between a query's read of the time and its claim is not followed at once`(): Unit =
        runBlocking {
            val held = CompletableFuture<GetTasksResponse>()
            answers += { held }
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
            val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val rewrites = ElasticsearchRewrites(
                client,
                { _, _ -> "node:1" },
                { _, _ -> true },
                clock,
                scope = localScope,
                rewritePaged = { _, _, _ -> PagedRewriteResult() },
            )
            try {
                rewrites.owe(INDEX, listOf("state.name"), mapped)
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
                reads.get().assert().isEqualTo(1)
            } finally {
                localScope.cancel()
            }
        }

    @Test
    fun `resumed debt starts once, deduplicates covered fields, merges new ones, and retries transient clear failures (#8958)`() {
        val cleared = CopyOnWriteArrayList<List<String>>()
        var clearFails = 1
        val persisted = ElasticsearchRewrites(
            client,
            { _, fields ->
                started += fields
                "node:${started.size}"
            },
            { _, _ -> true },
            time,
            scope = scope,
            clear = { _, fields ->
                if (clearFails > 0) {
                    clearFails--
                    throw IOException("clear failed")
                }
                cleared += fields
            },
            rewritePaged = { _, _, _ -> PagedRewriteResult() },
        )
        runBlocking {
            persisted.resume(INDEX, emptyList())
            persisted.owes(INDEX).assert().isFalse()

            persisted.resume(INDEX, listOf("state.a", "state.a"))
            persisted.owes(INDEX).assert().isTrue()
            started.assert().containsExactly(listOf("state.a"))

            // Already covered by the active debt: no second rewrite is started.
            persisted.resume(INDEX, listOf("state.a"))
            started.size.assert().isEqualTo(1)

            // A newly discovered owed field merges with the active debt and starts one rewrite of both.
            persisted.resume(INDEX, listOf("state.b"))
            started.last().assert().containsExactly("state.a", "state.b")
        }

        // Clean end whose clear fails transiently: stays owed, then retries only clear without re-running rewrite.
        answers += status()
        time += 10.seconds
        runBlocking { persisted.follow(INDEX)?.join() }
        persisted.owes(INDEX).assert().isTrue()
        cleared.assert().isEmpty()
        val readsBeforeRetry = reads.get()
        val startedBeforeRetry = started.size

        time += 10.seconds
        runBlocking { persisted.follow(INDEX)?.join() }
        persisted.owes(INDEX).assert().isFalse()
        cleared.assert().containsExactly(listOf("state.a", "state.b"))
        reads.get().assert().isEqualTo(readsBeforeRetry)
        started.size.assert().isEqualTo(startedBeforeRetry)
    }

    @Test
    fun `permanent failure clears persisted debt, while a superseded older task does not clear (#8958)`(): Unit =
        runBlocking {
            val cleared = CopyOnWriteArrayList<List<String>>()
            val persisted = ElasticsearchRewrites(
                client,
                { _, fields ->
                    started += fields
                    "node:${started.size}"
                },
                { _, _ -> true },
                time,
                scope = scope,
                clear = { _, fields -> cleared += fields },
                rewritePaged = { _, _, _ ->
                    PagedRewriteResult(
                        updated = 3,
                        refusedCount = 1,
                        refusedSamples = listOf(RefusedDocument("8", 400, "mapper")),
                    )
                },
            )
            // Older task finishes clean after a newer owe replaced the debt: clear is skipped for the superseded debt.
            val held = CompletableFuture<GetTasksResponse>()
            answers += { held }
            answers += status(
                response = """{"failures":[{"index":"i","id":"8","status":400,"cause":{"type":"mapper","reason":"bad"}}]}""",
            )
            persisted.owe(INDEX, listOf("state.a"), mapped)
            time += 10.seconds
            val older = checkNotNull(persisted.follow(INDEX))
            persisted.owe(INDEX, listOf("state.b"), mapped)
            held.complete(status()().get())
            older.join()
            cleared.assert().isEmpty()
            persisted.owes(INDEX).assert().isTrue()

            // The newer debt hits a 400 permanent refusal: given up and cleared from persisted _meta.
            time += 10.seconds
            persisted.follow(INDEX)?.join()
            persisted.owes(INDEX).assert().isFalse()
            cleared.assert().containsExactly(listOf("state.a", "state.b"))
        }

    private fun Int.minutes() = (this * 60).seconds

    internal companion object {
        /** A value Elasticsearch's reason quotes, as a mapper error does. */
        private const val VALUE = "value [4111-1111]"

        /** A query held by its look would wait for a read that never answers: a row fails at this bound. */
        const val TIMEOUT_SECONDS = 30L

        const val INDEX = "wow_snapshot__ctx__thing"
        const val WARM_UP = 10_000
        const val LIMIT = 100
        const val CALLS = 100_000
    }
}
