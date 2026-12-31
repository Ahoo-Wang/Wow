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

package me.ahoo.wow.elasticsearch.events

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch._types.ShardStatistics
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.BulkResponse
import co.elastic.clients.elasticsearch.core.MgetRequest
import co.elastic.clients.elasticsearch.core.MgetResponse
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.SearchResponse
import co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem
import co.elastic.clients.elasticsearch.core.search.Hit
import co.elastic.clients.elasticsearch.core.search.HitsMetadata
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetIndexRequest
import co.elastic.clients.elasticsearch.indices.GetIndexResponse
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.elasticsearch.indices.RefreshRequest
import co.elastic.clients.elasticsearch.indices.RefreshResponse
import co.elastic.clients.elasticsearch.indices.get_mapping.IndexMappingRecord
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.elasticsearch.ElasticsearchIndexRefusedException
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.sink.SinkRefusedException
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Function
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * An [ElasticsearchEventSink] whose index is refused fails its writes as a refused destination, and asks the cluster
 * again only once its [ElasticsearchRefusalBackoff] is over.
 */
class ElasticsearchEventSinkRefusalTest {
    private val type = AggregateType("shop", "order")

    private fun record(version: Int) = StateEventRecord.of(
        type.ref("tenant", "o1"),
        version,
        commandId = "c-$version",
        requestId = "r-$version",
        commandType = "shop.order.Place",
        commitTime = 1_000L + version,
        events = listOf(StateEventPayload.of("shop.order.Placed", 1, WowJson.mapper.createObjectNode())),
        scope = Scope("owner", null),
        appendId = "append-$version",
    )

    @Test
    fun `a refused index fails the write as SinkRefusedException and backs off metadata calls`(): Unit = runBlocking {
        val getCalls = AtomicInteger(0)
        val notFound = ElasticsearchException(
            "indices.get",
            ErrorResponse.of {
                it.status(404).error { e -> e.type("index_not_found_exception").reason("missing") }
            },
        )
        val indices = mockk<ElasticsearchIndicesAsyncClient> {
            every { get(any<Function<GetIndexRequest.Builder, ObjectBuilder<GetIndexRequest>>>()) } answers {
                getCalls.incrementAndGet()
                CompletableFuture.failedFuture<GetIndexResponse>(notFound)
            }
        }
        val client = mockk<ElasticsearchAsyncClient> { every { indices() } returns indices }
        val sink = ElasticsearchEventSink(client, ElasticsearchNames("p"), type, Ddl.VALIDATE, null)

        val first = assertThrows<SinkRefusedException> { sink.write(listOf(record(1))) }
        first.cause.assert().isInstanceOf(ElasticsearchIndexRefusedException::class.java)
        val callsAfterFirst = getCalls.get()

        repeat(4) { i ->
            assertThrows<SinkRefusedException> { sink.write(listOf(record(i + 2))) }
        }
        getCalls.get().assert().isEqualTo(callsAfterFirst)
    }

    private val clock = TestTimeSource()

    /** The requests for the index, and the writes of its documents, that reached the cluster. */
    private var asked = 0
    private var written = 0

    /** What a request for the index fails with; null where it is there. */
    private var refusal: ElasticsearchException? = null

    /** Whether a write finds no alias. */
    private var missing = false

    /** The writes on their way, for the test to answer; null where each is answered at once. */
    private var inFlight: MutableList<CompletableFuture<BulkResponse>>? = null

    /** The version of the newest stream a search finds; null where the search finds no index. */
    private var newest: Int? = null

    /** Whether a checkpoint of the Sink is above 0. */
    private var advanced = false

    /** The mappings behind the name of the index; empty where it has none to check. */
    private var layout = emptyMap<String, IndexMappingRecord>()

    private fun answer(status: Int, type: String) = ElasticsearchException(
        "es",
        ErrorResponse.of { it.status(status).error { e -> e.type(type).reason("the reason of $type") } },
    )

    private fun <T> answered(value: T): CompletableFuture<T> {
        asked++
        val failure = refusal ?: return CompletableFuture.completedFuture(value)
        return CompletableFuture.failedFuture(failure)
    }

    /** A search for the newest stream, answered as [newest] says. */
    private fun searched(): CompletableFuture<SearchResponse<ObjectNode>> {
        val version = newest ?: return CompletableFuture.failedFuture(answer(404, "index_not_found_exception"))
        val source = ElasticsearchEventDocuments.document(record(version))
        val hits = listOf(Hit.of<ObjectNode> { it.index("events").id("newest").source(source) })
        return CompletableFuture.completedFuture(
            SearchResponse.of { response ->
                response.took(1)
                    .timedOut(false)
                    .shards(ShardStatistics.of { it.total(1).successful(1).skipped(0).failed(0) })
                    .hits(HitsMetadata.of { it.hits(hits) })
            },
        )
    }

    /** A log restored to its first commit, holding none after it, with checkpoints of the Sink as [advanced] says. */
    private val restoredLog = object : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced

        override suspend fun holds(ref: AggregateRef, version: Int, commandId: String, commitTime: Long): Boolean =
            version == 1
    }

    /** A Sink whose index has no layout to check under `none`; no test has one that is there under `validate`. */
    private fun sink(ddl: Ddl, sinkCheckpoints: SinkCheckpoints? = null): ElasticsearchEventSink {
        val state = mockk<GetIndexResponse>()
        val mapping = mockk<GetMappingResponse> { every { mappings() } answers { layout } }
        val indices = mockk<ElasticsearchIndicesAsyncClient> {
            every { get(any<Function<GetIndexRequest.Builder, ObjectBuilder<GetIndexRequest>>>()) } answers {
                answered(state)
            }
            every { getMapping(any<GetMappingRequest>()) } answers { answered(mapping) }
            every { refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } answers {
                CompletableFuture.completedFuture(
                    RefreshResponse.of { it.shards { s -> s.total(1).successful(1).failed(0) } },
                )
            }
        }
        val client = mockk<ElasticsearchAsyncClient> {
            every { indices() } returns indices
            every { search(any<SearchRequest>(), ObjectNode::class.java) } answers { searched() }
            every {
                mget(any<Function<MgetRequest.Builder, ObjectBuilder<MgetRequest>>>(), ObjectNode::class.java)
            } answers {
                val request = firstArg<Function<MgetRequest.Builder, ObjectBuilder<MgetRequest>>>()
                    .apply(MgetRequest.Builder()).build()
                CompletableFuture.completedFuture(
                    MgetResponse.of<ObjectNode> { response ->
                        response.docs(
                            request.ids().map { id ->
                                MultiGetResponseItem.of { item ->
                                    item.result { it.index("p_wow_events__shop__order").id(id).found(false) }
                                }
                            },
                        )
                    },
                )
            }
            every { bulk(any<BulkRequest>()) } answers {
                written++
                val waiting = inFlight
                when {
                    waiting != null -> CompletableFuture<BulkResponse>().also { waiting += it }
                    missing -> CompletableFuture.failedFuture(answer(404, "index_not_found_exception"))
                    else -> CompletableFuture.completedFuture(
                        BulkResponse.of { it.errors(false).took(1).items(emptyList()) },
                    )
                }
            }
        }
        return ElasticsearchEventSink(
            client,
            ElasticsearchNames("p"),
            type,
            ddl,
            null,
            sinkCheckpoints = sinkCheckpoints,
            timeSource = clock,
        )
    }

    private fun refused(sink: ElasticsearchEventSink, version: Int = 1): SinkRefusedException =
        assertThrows<SinkRefusedException> { runBlocking { sink.write(listOf(record(version))) } }

    @Test
    fun `a refused index is asked for again once each pause is over, twice as long as the last, 30 s at most`() {
        refusal = answer(403, "security_exception")
        val sink = sink(Ddl.VALIDATE)
        val pauses = listOf(1, 2, 4, 8, 16, 30, 30)
        pauses.forEachIndexed { index, pause ->
            val first = refused(sink)
            // In the words of the failure, which it keeps.
            first.cause.assert().isInstanceOf(ElasticsearchException::class.java)
            first.message.assert().isEqualTo(first.cause?.message)
            asked.assert().isEqualTo(index + 1)
            clock += pause.seconds - 1.milliseconds
            refused(sink).message.assert().isEqualTo(first.message)
            assertThrows<SinkRefusedException> { runBlocking { sink.prepare() } }
            asked.assert().isEqualTo(index + 1)
            clock += 1.milliseconds
        }
        written.assert().isEqualTo(0)
    }

    @Test
    fun `an unavailable cluster is thrown as it is, asked again at once, and ends the backoff`() {
        val sink = sink(Ddl.VALIDATE)
        refusal = answer(403, "security_exception")
        repeat(2) {
            refused(sink)
            clock += 2.seconds
        }
        refusal = answer(503, "unavailable")
        repeat(2) {
            assertThrows<StorageUnavailableException> { runBlocking { sink.write(listOf(record(1))) } }
        }
        asked.assert().isEqualTo(4)
        // From the first pause again.
        refusal = answer(403, "security_exception")
        refused(sink)
        clock += 1.seconds
        refused(sink)
        asked.assert().isEqualTo(6)
    }

    @Test
    fun `a prepared index ends the backoff`() {
        val sink = sink(Ddl.NONE)
        refusal = answer(403, "security_exception")
        repeat(2) {
            refused(sink)
            clock += 2.seconds
        }
        refusal = null
        runBlocking { sink.write(listOf(record(1))) }
        written.assert().isEqualTo(1)
        // Deleted under the Sink: refused by the write itself, and from the first pause again.
        missing = true
        refused(sink, version = 2)
        refused(sink, version = 2)
        written.assert().isEqualTo(2)
        missing = false
        clock += 1.seconds
        runBlocking { sink.write(listOf(record(2))) }
        written.assert().isEqualTo(3)
    }

    @Test
    fun `an index that vanished before it was compared with the log takes no write until it is`() {
        val sink = sink(Ddl.NONE, restoredLog)
        // Listed, and gone at the search for its newest stream: asked for again at every write, with no pause.
        repeat(2) { again ->
            assertThrows<StorageUnavailableException> { runBlocking { sink.write(listOf(record(2))) } }
                .message.assert().contains("vanished before it was compared with the event log")
            (asked to written).assert().isEqualTo(1 + again to 0)
        }
        // The one that came back is ahead of the log.
        newest = 7
        assertThrows<ElasticsearchEventsIndexAheadException> { runBlocking { sink.write(listOf(record(2))) } }
        (asked to written).assert().isEqualTo(3 to 0)
        // The one after it is not.
        newest = 1
        runBlocking { sink.write(listOf(record(2))) }
        (asked to written).assert().isEqualTo(4 to 1)
    }

    /** Startup finds the index aligned, a preparation finds it [gone], and a write the one that is back, ahead. */
    private fun comparedAgain(gone: String, prepare: (ElasticsearchEventSink) -> Unit) {
        newest = 1
        advanced = false
        val sink = sink(Ddl.NONE, restoredLog)
        runBlocking { sink.startupRefusal() }.assert().describedAs(gone).isNull()
        prepare(sink)
        // Restored by hand, from a backup of the index that is ahead of the log.
        refusal = null
        layout = emptyMap()
        newest = 7
        clock += 1.seconds
        assertThrows<ElasticsearchEventsIndexAheadException>(gone) {
            runBlocking { sink.write(listOf(record(2))) }
        }
        written.assert().describedAs(gone).isEqualTo(0)
    }

    @Test
    fun `an index gone after startup compared it with the log is compared again once one is back`() {
        comparedAgain("missing") { sink ->
            refusal = answer(404, "index_not_found_exception")
            runBlocking { sink.prepare() }
        }
        comparedAgain("removed") { sink ->
            refusal = answer(404, "index_not_found_exception")
            advanced = true
            assertThrows<SinkDestinationRemovedException> { runBlocking { sink.prepare() } }
        }
        comparedAgain("refused") { sink ->
            layout = mapOf("another" to IndexMappingRecord.of { it.mappings { mapping -> mapping } })
            assertThrows<SinkRefusedException> { runBlocking { sink.prepare() } }
                .cause.assert().isInstanceOf(ElasticsearchIndexRefusedException::class.java)
        }
    }

    @Test
    fun `an index swapped while its preparation was refused with a 403 is compared with the log again`() {
        newest = 1
        val sink = sink(Ddl.NONE, restoredLog)
        runBlocking { sink.startupRefusal() }.assert().isNull()
        // The account may not read the index: refused by the cluster, not for what the index is.
        refusal = answer(403, "security_exception")
        val forbidden = assertThrows<SinkRefusedException> { runBlocking { sink.prepare() } }
        forbidden.cause.assert().isInstanceOf(ElasticsearchException::class.java)
        // Granted again, on an index ahead of the log: the pause still answers with the refusal.
        refusal = null
        newest = 7
        refused(sink, version = 2).message.assert().isEqualTo(forbidden.message)
        clock += 1.seconds
        assertThrows<ElasticsearchEventsIndexAheadException> { runBlocking { sink.prepare() } }
        assertThrows<ElasticsearchEventsIndexAheadException> { runBlocking { sink.write(listOf(record(2))) } }
        written.assert().isEqualTo(0)
        // The one that agrees with the log is written to.
        newest = 1
        runBlocking { sink.write(listOf(record(2))) }
        written.assert().isEqualTo(1)
    }

    @Test
    fun `writes in flight that meet one missing index back off once`() {
        val sink = sink(Ddl.NONE)
        runBlocking { sink.write(listOf(record(1))) }
        val waiting = mutableListOf<CompletableFuture<BulkResponse>>()
        inFlight = waiting
        val failures = runBlocking {
            val writes = (2..5).map { version ->
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { sink.write(listOf(record(version))) }.exceptionOrNull()
                }
            }
            // All of them reached the cluster before the index was found missing.
            waiting.assert().hasSize(4)
            waiting.forEach { it.completeExceptionally(answer(404, "index_not_found_exception")) }
            writes.awaitAll()
        }
        failures.forEach { it.assert().isInstanceOf(SinkRefusedException::class.java) }
        inFlight = null
        refused(sink, version = 2)
        written.assert().isEqualTo(5)
        // The first pause, not the fourth.
        clock += 1.seconds
        runBlocking { sink.write(listOf(record(2))) }
        written.assert().isEqualTo(6)
    }

    @Test
    fun `a refusal met while the pause of another lasts is that one, and lengthens nothing`() {
        val backoff = ElasticsearchRefusalBackoff(clock)
        val first = SinkRefusedException("first")
        backoff.record(first).assert().isSameAs(first)
        repeat(3) { backoff.record(SinkRefusedException("beside it")).assert().isSameAs(first) }
        clock += 1.seconds
        backoff.active().assert().isNull()
        // The one after it is another incident, or the same not mended: twice as long.
        val second = SinkRefusedException("second")
        backoff.record(second).assert().isSameAs(second)
        clock += 2.seconds - 1.milliseconds
        backoff.active().assert().isSameAs(second)
        clock += 1.milliseconds
        backoff.active().assert().isNull()
    }

    @Test
    fun `an index never made under none is written to again only once its pause is over, each longer`() {
        refusal = answer(404, "index_not_found_exception")
        missing = true
        val sink = sink(Ddl.NONE)
        refused(sink).message.assert().isEqualTo(ElasticsearchIndices.missingAlias(sink.index))
        repeat(3) { refused(sink).message.assert().isEqualTo(ElasticsearchIndices.missingAlias(sink.index)) }
        (asked to written).assert().isEqualTo(1 to 1)
        clock += 1.seconds
        refused(sink)
        (asked to written).assert().isEqualTo(2 to 2)
        clock += 1.seconds
        refused(sink)
        (asked to written).assert().isEqualTo(2 to 2)
        clock += 1.seconds
        refused(sink)
        (asked to written).assert().isEqualTo(3 to 3)
        // The operator makes it.
        refusal = null
        missing = false
        clock += 4.seconds
        runBlocking { sink.write(listOf(record(1))) }
        (asked to written).assert().isEqualTo(4 to 4)
    }
}
