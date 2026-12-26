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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Function
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/** The events [ElasticsearchRewrites] logged at [level] while [block] ran. */
internal inline fun rewriteLogs(level: Level, block: () -> Unit): List<String> {
    val logger = LoggerFactory.getLogger(ElasticsearchRewrites::class.java) as Logger
    val events = CopyOnWriteArrayList<ILoggingEvent>()
    val appender = RewriteLogAppender(events).apply { start() }
    logger.addAppender(appender)
    try {
        block()
    } finally {
        logger.detachAppender(appender)
        appender.stop()
    }
    return events.filter { it.level == level }.map { it.formattedMessage }
}

internal class RewriteLogAppender(private val events: MutableList<ILoggingEvent>) : AppenderBase<ILoggingEvent>() {
    override fun append(eventObject: ILoggingEvent) {
        events += eventObject
    }
}

/** How the cluster reports a task: one that ended clean, unless told otherwise. */
internal fun taskStatus(
    completed: Boolean = true,
    response: String? = """{"updated":3,"failures":[]}""",
    error: ErrorCause? = null,
): GetTasksResponse = mockk {
    every { completed() } returns completed
    every { error() } returns error
    every { response() } returns response?.let { JsonData.fromJson(it) }
}

/** A task that stopped at a document that does not fit the mapping. */
internal const val REFUSED_RESPONSE: String =
    """{"failures":[{"index":"i","id":"8","status":400,"cause":{"type":"mapper","reason":"bad"}}]}"""

/** The cluster's answer about a task it does not know. */
internal val taskGone = ElasticsearchException(
    "tasks.get",
    ErrorResponse.of {
        it.status(404).error { error -> error.type("resource_not_found_exception").reason("task not found") }
    },
)

/** The record of one index in memory: a write lands at once, unless the row has it fail. */
internal class InMemoryRewriteRecords : RewriteRecords {
    private val stored = AtomicReference<RewriteMeta?>()

    /** What the index records now; a row sets it as another node does. */
    var record: RewriteMeta?
        get() = stored.get()
        set(value) = stored.set(value)

    /** How many of the next changes fail. */
    var changeFails = 0

    /** One-shot exception thrown on the next [change], if set. */
    var nextChangeFailure: Exception? = null

    /** Hook run immediately after a [change] applies, before returning what stands. */
    var afterChange: (() -> Unit)? = null

    override suspend fun read(index: String): RewriteMeta? = record

    override suspend fun change(
        index: String,
        settled: Collection<String>,
        change: (RewriteMeta) -> RewriteMeta?,
    ): RewriteMeta? {
        nextChangeFailure?.let {
            nextChangeFailure = null
            throw it
        }
        if (changeFails > 0) {
            changeFails--
            throw IOException("the record was not written")
        }
        stored.updateAndGet { it?.let(change)?.normalized() }
        afterChange?.invoke()
        return stored.get()
    }

    /** Fields currently mapped on the simulated index; null means every field passed to [owe] is mapped. */
    var mappedFields: MutableSet<String>? = null

    override suspend fun owe(index: String, fields: Collection<String>): RewriteMeta? {
        val present = mappedFields?.let { mapped -> fields.filter { it in mapped } } ?: fields
        if (present.isEmpty()) return record
        return stored.updateAndGet { (it ?: RewriteMeta(emptyList())).owing(present).normalized() }
    }
}

/**
 * One node's [rewrites] of one index, its record in memory, on a cluster that answers the task as each row sets it.
 * The node's claims are not waited for; its looks run apart from the row, which joins them.
 */
internal class RewriteFixture : AutoCloseable {
    val time = TestTimeSource()
    val records = InMemoryRewriteRecords()
    val refreshes = AtomicInteger()

    /** The reads of a task. */
    val reads = AtomicInteger()

    /** The fields each task started covers, in order. */
    val started = CopyOnWriteArrayList<List<String>>()

    /** How many times the rewrite in pages was called. */
    val pagedCalls = AtomicInteger()

    /** What the next reads of the task answer, in order; the last one stays. */
    val answers = ArrayDeque<() -> CompletableFuture<GetTasksResponse>>()

    /** How many of the next starts of a task fail. */
    var startFails = 0

    /** How many shard copies the next refreshes fail on. */
    var refreshFails = 0

    /** A refresh that answers only when the row completes it, if set. */
    var heldRefresh: CompletableFuture<RefreshResponse>? = null

    /** The rewrite in pages, as the row has it end. */
    var paged: suspend (onPage: suspend () -> Boolean) -> PagedRewriteResult = { onPage ->
        if (onPage()) {
            PagedRewriteResult(
                updated = 5,
                refusedCount = 1,
                refusedSamples = listOf(RefusedDocument("8", 400, "mapper")),
            )
        } else {
            PagedRewriteResult(completed = false)
        }
    }

    val client: ElasticsearchAsyncClient = run {
        val indices = mockk<ElasticsearchIndicesAsyncClient>()
        every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } answers {
            refreshes.incrementAndGet()
            heldRefresh ?: CompletableFuture.completedFuture(refreshed(refreshFails))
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

    val rewrites: ElasticsearchRewrites = rewritesTimedBy(time)

    /** One node's rewrites, timed by [clock]. */
    fun rewritesTimedBy(clock: TimeSource): ElasticsearchRewrites = ElasticsearchRewrites(
        client = client,
        rewrite = { _, fields ->
            if (startFails > 0) {
                startFails--
                throw IOException("no connection")
            }
            started += fields
            "node:${started.size}"
        },
        records = records,
        rewritePaged = { _, onPage ->
            pagedCalls.incrementAndGet()
            paged(onPage)
        },
        scope = scope,
        timeSource = clock,
        pause = {},
    )

    /** What a refresh that failed on [failed] shard copies answers. */
    fun refreshed(failed: Int = 0): RefreshResponse =
        RefreshResponse.of { it.shards { shards -> shards.total(1).successful(1 - failed).failed(failed) } }

    /** The next read of the task answers [status]. */
    fun answer(status: GetTasksResponse = taskStatus()) {
        answers += { CompletableFuture.completedFuture(status) }
    }

    /** The next read of the task fails. */
    fun answer(failure: Throwable) {
        answers += { CompletableFuture.failedFuture(failure) }
    }

    /** [fields] are mapped and recorded, acknowledged by every node: the look launched. */
    suspend fun map(vararg fields: String): Job = checkNotNull(
        rewrites.owe(INDEX, fields.toList()) {
            records.owe(INDEX, fields.toList())
            true
        },
    )

    /** [fields] are mapped, and the look at the rewrite they owe has ended. */
    fun owe(vararg fields: String) = runBlocking { map(*fields).join() }

    /** One query's look, waited for: none when it is not due. */
    fun look() = runBlocking { rewrites.follow(INDEX)?.join() }

    override fun close() = scope.cancel()

    companion object {
        const val INDEX = "wow_snapshot__ctx__thing"
    }
}
