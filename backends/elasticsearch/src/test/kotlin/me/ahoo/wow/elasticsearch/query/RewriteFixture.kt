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
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.SearchResponse
import co.elastic.clients.elasticsearch.core.search.Hit
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation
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
import java.util.concurrent.atomic.AtomicReference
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

/** What the pages of a rewrite fail with once the index was deleted, or its alias removed. */
internal fun indexGone(): ElasticsearchException = ElasticsearchException(
    "es/bulk",
    ErrorResponse.of {
        it.status(404).error { error -> error.type("index_not_found_exception").reason("no such index") }
    },
)

/** How a rewrite ends that skipped one document, whose value does not fit the mapping. */
internal val ONE_REFUSED = PagedRewriteResult(
    updated = 5,
    refusedCount = 1,
    refusedSamples = listOf(RefusedDocument("8", 400, "mapper")),
)

/** The record of one index in memory: a write lands at once, as an index is given it, unless the row has it fail. */
internal class InMemoryRewriteRecords : RewriteRecords {
    private val stored = AtomicReference<RewriteMeta?>()

    /** What the index records now; a row sets it as another node does. */
    var record: RewriteMeta?
        get() = stored.get()
        set(value) = stored.set(value)

    /** How many of the next changes fail. */
    @Volatile
    var changeFails = 0

    /** Hook run once, before the next [change] reads what stands. */
    @Volatile
    var beforeChange: (() -> Unit)? = null

    /** Hook run immediately after a [change] applies, before returning what stands. */
    @Volatile
    var afterChange: (() -> Unit)? = null

    override suspend fun read(index: String): RewriteMeta? = record

    override suspend fun change(
        index: String,
        settled: Collection<String>,
        change: (RewriteMeta) -> RewriteMeta?,
    ): RewriteMeta? {
        beforeChange?.let { hook ->
            beforeChange = null
            hook()
        }
        if (changeFails > 0) {
            changeFails--
            throw IOException("the record was not written")
        }
        stored.updateAndGet { it?.let(change)?.written() }
        afterChange?.invoke()
        return stored.get()
    }

    /** Fields currently mapped on the simulated index; null means every field passed to [owe] is mapped. */
    var mappedFields: MutableSet<String>? = null

    override suspend fun owe(index: String, fields: Collection<String>): RewriteMeta? {
        val present = mappedFields?.let { mapped -> fields.filter { it in mapped } } ?: fields
        if (present.isEmpty()) return record
        return stored.updateAndGet { (it ?: RewriteMeta(emptyList())).owing(present).written() }
    }
}

/**
 * One node's [rewrites] of one index, its record in memory, whose pages end as each row has them. The node's claims are
 * not waited for; its looks run apart from the row, which joins them.
 */
internal class RewriteFixture : AutoCloseable {
    val time = TestTimeSource()
    val records = InMemoryRewriteRecords()

    /** The fields each run covers, as its pages begin, in order. */
    val runs = CopyOnWriteArrayList<List<String>>()

    /** The rewrite in pages, as the row has it end: clean, unless told otherwise. */
    @Volatile
    var pages: suspend (onPage: suspend () -> Boolean) -> PagedRewriteResult = { PagedRewriteResult(updated = 3) }

    /** The client of the index's queries; the rewrites use none. */
    val client: ElasticsearchAsyncClient = run {
        val hit = Hit.of<ObjectNode> { it.index(INDEX).id("a").source(JsonNodeFactory.instance.objectNode()) }
        val found = SearchResponse.of<ObjectNode> { response ->
            response.took(0).timedOut(false)
                .shards { it.total(1).successful(1).failed(0) }
                .hits { it.hits(listOf(hit)).total { total -> total.value(2).relation(TotalHitsRelation.Eq) } }
        }
        mockk {
            every { search(any<SearchRequest>(), ObjectNode::class.java) } returns
                CompletableFuture.completedFuture(found)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val rewrites: ElasticsearchRewrites = rewritesTimedBy(time)

    /** One node's rewrites, timed by [clock]. */
    fun rewritesTimedBy(clock: TimeSource): ElasticsearchRewrites = ElasticsearchRewrites(
        rewrite = { _, onPage ->
            runs += records.record?.covers.orEmpty()
            pages(onPage)
        },
        records = records,
        scope = scope,
        timeSource = clock,
        pause = {},
    )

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
