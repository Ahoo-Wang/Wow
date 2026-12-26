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
import co.elastic.clients.elasticsearch._types.Refresh
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.UpdateByQueryRequest
import co.elastic.clients.elasticsearch.core.UpdateByQueryResponse
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation
import co.elastic.clients.elasticsearch.indices.PutMappingRequest
import co.elastic.clients.json.JsonpUtils
import co.elastic.clients.json.jackson.JacksonJsonpMapper
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.io.StringReader
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Once a payload field is mapped on an index that holds documents, every document written before the mapping is
 * found by it (#8953), on the container the module's tests use. The index refreshes only when the store or the test
 * asks: a document written just before the mapping is in no refresh until one is made. The looks at the rewrite's task
 * run on a clock the test moves; the rewrite's end is waited for on the index's state, never on a time.
 */
class ElasticsearchMappingRewriteTest {
    private val index = "it_mapped_" + UUID.randomUUID().toString().replace("-", "").take(SUFFIX)
    private val time = TestTimeSource()
    private val schema = LogicalQuerySchema(
        QueryValueSchema(
            QueryValueKind.OBJECT,
            properties = mapOf(
                SnapshotFields.STATE to QueryValueSchema(
                    QueryValueKind.OBJECT,
                    properties = mapOf(
                        "name" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.STRING)),
                    ),
                ),
            ),
        ),
    )

    private fun mappings(client: ElasticsearchAsyncClient) = ElasticsearchStateMappings(
        client,
        ElasticsearchIndexMappingResolver(client),
        ElasticsearchPayload.Root(SnapshotFields.STATE),
        rewriteRate = -1,
        timeSource = time,
        rewritePause = {},
    )

    /** What the index records once it satisfies [until]: a rewrite starts apart from the load that owes it. */
    private suspend fun recorded(until: (RewriteMeta?) -> Boolean): RewriteMeta? {
        val resolver = ElasticsearchIndexMappingResolver(ElasticsearchFixture.client)
        repeat(MAX_LOOKS) {
            val record = resolver.refresh(index).rewriteMeta
            if (until(record)) return record
            delay(LOOK_PAUSE)
        }
        error("The rewrite record of [$index] did not come to what the row waits for.")
    }

    /** An index whose `state` is not mapped dynamically, refreshed only when asked: A refreshed, B written after. */
    private fun twoDocuments() {
        val client = ElasticsearchFixture.client
        client.indices().create {
            it.index(index).withJson(
                StringReader(
                    """{"settings":{"refresh_interval":"-1","number_of_replicas":0},""" +
                        """"mappings":{"properties":{"state":{"type":"object","dynamic":false}}}}""",
                ),
            )
        }.get()
        write("a", "A")
        client.indices().refresh { it.index(index) }.get()
        write("b", "B")
    }

    private fun write(id: String, name: String) {
        ElasticsearchFixture.client.index<Any> {
            it.index(index).id(id).withJson(StringReader("""{"state":{"name":"$name"}}""")).refresh(Refresh.False)
        }.get()
    }

    /** Looks at the rewrite each interval, as queries do, until the index owes none. */
    private suspend fun ElasticsearchStateMappings.followed() {
        repeat(MAX_LOOKS) {
            if (!owes(index)) return
            time += 10.seconds
            follow(index)?.join()
            delay(LOOK_PAUSE)
        }
        owes(index).assert().describedAs("the rewrite of [$index] ended").isFalse()
    }

    /** The documents a search of `state.name` = [name] finds, once the index is refreshed. */
    private fun found(name: String): Long {
        val client = ElasticsearchFixture.client
        client.indices().refresh { it.index(index) }.get()
        return client.count { it.index(index).query { q -> q.term { t -> t.field("state.name").value(name) } } }
            .get().count()
    }

    @Test
    fun `a document written just before a field is mapped is found by it once the rewrite ends`(): Unit = runBlocking {
        twoDocuments()
        val mappings = mappings(ElasticsearchFixture.client)

        mappings.manage(index, schema).created.assert().containsExactly("state.name")
        mappings.followed()

        found("A").assert().isEqualTo(1L)
        found("B").assert().isEqualTo(1L)
    }

    @Test
    fun `a rewrite that did not start runs at a later look, and the documents are found`(): Unit = runBlocking {
        twoDocuments()
        val client = spyk(ElasticsearchFixture.client)
        every { client.updateByQuery(any<UpdateByQueryRequest>()) } returns
            CompletableFuture.failedFuture(IOException("no connection")) andThenAnswer { callOriginal() }
        val mappings = mappings(client)

        // The schema's load does not fail with it: the index owes the rewrite.
        mappings.manage(index, schema).created.assert().containsExactly("state.name")
        mappings.owes(index).assert().isTrue()
        mappings.followed()

        found("A").assert().isEqualTo(1L)
        found("B").assert().isEqualTo(1L)
    }

    @Test
    fun `a rewrite whose task is gone runs again, and the documents are found`(): Unit = runBlocking {
        twoDocuments()
        val client = spyk(ElasticsearchFixture.client)
        val node = ElasticsearchFixture.client.nodes().info().get().nodes().keys.first()
        // Started as a task the cluster never ran: as one lost with its node, nothing indexed again.
        val lost = mockk<UpdateByQueryResponse> { every { task() } returns "$node:$LOST" }
        every { client.updateByQuery(any<UpdateByQueryRequest>()) } returns
            CompletableFuture.completedFuture(lost) andThenAnswer { callOriginal() }
        val mappings = mappings(client)

        mappings.manage(index, schema)
        mappings.followed()

        found("A").assert().isEqualTo(1L)
        found("B").assert().isEqualTo(1L)
        verify(exactly = 2) { client.updateByQuery(any<UpdateByQueryRequest>()) }
    }

    @Test
    fun `a mapping applied whose call failed still rewrites, and the documents are found`(): Unit = runBlocking {
        twoDocuments()
        val client = spyk(ElasticsearchFixture.client)
        val indices = spyk(ElasticsearchFixture.client.indices())
        every { client.indices() } returns indices
        // The cluster applies the mapping; its answer is lost, as to a response timeout.
        every { indices.putMapping(any<PutMappingRequest>()) } answers {
            callOriginal().thenCompose { CompletableFuture.failedFuture(IOException("response timeout")) }
        } andThenAnswer { callOriginal() }
        val mappings = mappings(client)

        runCatching { mappings.manage(index, schema) }.exceptionOrNull().assert().isNotNull()
        // The next load finds the field mapped: nothing to map, the rewrite still owed.
        mappings.manage(index, schema).created.assert().isEmpty()
        mappings.owes(index).assert().isTrue()
        mappings.followed()

        found("A").assert().isEqualTo(1L)
        found("B").assert().isEqualTo(1L)
    }

    @Test
    fun `an index that maps the field already runs no rewrite, and a clean one runs once`(): Unit = runBlocking {
        twoDocuments()
        val client = spyk(ElasticsearchFixture.client)
        val mappings = mappings(client)
        mappings.manage(index, schema)
        mappings.followed()
        repeat(3) {
            time += 10.seconds
            mappings.follow(index)?.join()
        }

        // A node that finds the field mapped: nothing to map, nothing owed.
        val other = mappings(client)
        other.manage(index, schema).created.assert().isEmpty()
        other.owes(index).assert().isFalse()
        verify(exactly = 1) { client.updateByQuery(any<UpdateByQueryRequest>()) }
    }

    @Test
    fun `a mapping update without _meta leaves stored _meta intact on Elasticsearch (#8958)`(): Unit = runBlocking {
        val client = ElasticsearchFixture.client
        val indices = ElasticsearchIndices(client)
        indices.ensure(
            index,
            ElasticsearchSnapshotIndex.KIND,
            ElasticsearchSnapshotIndex.FORMAT,
            ElasticsearchSnapshotIndex.DEFINITION,
            Ddl.AUTO,
        )
        // Put _meta.wow_rewrite alongside wow_index and wow_format, then send a mapping update without _meta.
        client.indices().putMapping(
            PutMappingRequest.of {
                it.index(index).withJson(
                    StringReader(
                        """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},""" +
                            """"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}""",
                    ),
                )
            },
        ).get()
        client.indices().putMapping(
            PutMappingRequest.of {
                it.index(index).withJson(
                    StringReader("""{"properties":{"access":{"properties":{"region":{"type":"keyword"}}}}}"""),
                )
            },
        ).get()

        val stored = checkNotNull(indices.mapping(index))
        ElasticsearchIndices.checkLayout(
            index,
            stored,
            ElasticsearchSnapshotIndex.KIND,
            ElasticsearchSnapshotIndex.FORMAT
        )
        val parsed = ElasticsearchIndexMapping.from(index, stored)
        parsed.owedRewrites.assert().containsExactly("state.name")
        // ddl: validate still accepts the index while wow_rewrite is present in _meta.
        indices.ensure(
            index,
            ElasticsearchSnapshotIndex.KIND,
            ElasticsearchSnapshotIndex.FORMAT,
            ElasticsearchSnapshotIndex.DEFINITION,
            Ddl.VALIDATE,
        ).assert().isEqualTo(ElasticsearchIndices.Ensured.PRESENT)
    }

    @Test
    fun `a rewrite owed when a node stops is resumed by the next node from _meta and cleared once done (#8958)`():
        Unit = runBlocking {
        val client = ElasticsearchFixture.client
        val indices = ElasticsearchIndices(client)
        indices.ensure(
            index,
            ElasticsearchSnapshotIndex.KIND,
            ElasticsearchSnapshotIndex.FORMAT,
            ElasticsearchSnapshotIndex.DEFINITION,
            Ddl.AUTO,
        )
        client.indices().putSettings {
            it.index(index).withJson(StringReader("""{"index":{"refresh_interval":"-1"}}"""))
        }.get()
        write("a", "A")
        client.indices().refresh { it.index(index) }.get()
        write("b", "B")

        // Node 1 maps state.name, persists _meta.wow_rewrite alongside wow_index/wow_format, and fails before rewriting.
        val failingClient = spyk(client)
        every { failingClient.updateByQuery(any<UpdateByQueryRequest>()) } returns
            CompletableFuture.failedFuture(IOException("node stopping"))
        val node1 = mappings(failingClient)
        node1.manage(index, schema).created.assert().containsExactly("state.name")
        node1.owes(index).assert().isTrue()
        // It stopped between its claim on the run and the run's start: the claim is all it leaves.
        recorded { it?.claim != null }?.covers.assert().isEqualTo(listOf("state.name"))
        found("A").assert().isEqualTo(0L)
        found("B").assert().isEqualTo(0L)

        val duringDebt = checkNotNull(indices.mapping(index))
        ElasticsearchIndices.checkLayout(
            index,
            duringDebt,
            ElasticsearchSnapshotIndex.KIND,
            ElasticsearchSnapshotIndex.FORMAT
        )
        ElasticsearchIndexMapping.from(index, duringDebt).owedRewrites.assert().containsExactly("state.name")

        // Node 2 starts fresh: state.name is already mapped (plan.created empty), yet it resumes the rewrite from _meta,
        // once it saw the claim of node 1 unchanged for three minutes.
        val node2 = mappings(client)
        node2.manage(index, schema).created.assert().isEmpty()
        node2.owes(index).assert().isTrue()
        node2.followed()

        found("A").assert().isEqualTo(1L)
        found("B").assert().isEqualTo(1L)

        // _meta.wow_rewrite is cleared, while wow_index and wow_format remain intact.
        val afterClear = checkNotNull(indices.mapping(index))
        ElasticsearchIndices.checkLayout(
            index,
            afterClear,
            ElasticsearchSnapshotIndex.KIND,
            ElasticsearchSnapshotIndex.FORMAT
        )
        ElasticsearchIndexMapping.from(index, afterClear).owedRewrites.assert().isEmpty()

        // Node 3 finds no debt and starts no rewrite.
        val spyClient = spyk(client)
        val node3 = mappings(spyClient)
        node3.manage(index, schema).created.assert().isEmpty()
        node3.owes(index).assert().isFalse()
        verify(exactly = 0) { spyClient.updateByQuery(any<UpdateByQueryRequest>()) }
    }

    @Test
    fun `two nodes mapping different fields at once preserve both rewrite debts on Elasticsearch (#9416)`():
        Unit = runBlocking {
        val client = ElasticsearchFixture.client
        val indices = seedSnapshotIndexWithTwoFields(client)
        val schemaOther = stateFieldSchema("other")
        val aPutInFlight = CountDownLatch(1)
        val releaseA = CountDownLatch(1)

        // Node A maps state.name; its first putMapping is held until Node B has mapped state.other and "stopped".
        val nodeA = mappings(clientHoldingFirstPutFor(client, "state.name", aPutInFlight, releaseA))
        val clientB = spyk(client)
        every { clientB.updateByQuery(any<UpdateByQueryRequest>()) } returns
            CompletableFuture.failedFuture(IOException("node B stopped"))
        val nodeB = mappings(clientB)

        val jobA = launch(Dispatchers.Default) { nodeA.manage(index, schema) }
        aPutInFlight.await()
        nodeB.manage(index, schemaOther).created.assert().containsExactly("state.other")
        recorded { it?.claim != null }?.covers.assert().isEqualTo(listOf("state.other"))
        releaseA.countDown()
        jobA.join()

        val afterRace = checkNotNull(indices.mapping(index))
        ElasticsearchIndices.checkLayout(
            index,
            afterRace,
            ElasticsearchSnapshotIndex.KIND,
            ElasticsearchSnapshotIndex.FORMAT,
        )
        ElasticsearchIndexMapping.from(index, afterRace).owedRewrites.assert()
            .containsExactlyInAnyOrder("state.name", "state.other")

        // Node A's one run covers all the index owes, node B's field too: nothing is left for a restarting peer.
        nodeA.followed()
        ElasticsearchIndexMapping.from(index, checkNotNull(indices.mapping(index))).owedRewrites.assert().isEmpty()
        val nodeC = mappings(client)
        nodeC.manage(index, schemaOther).created.assert().isEmpty()
        nodeC.owes(index).assert().isFalse()
        found("A").assert().isEqualTo(1L)
        found("B").assert().isEqualTo(1L)
        found("state.other", "X").assert().isEqualTo(1L)
        found("state.other", "Y").assert().isEqualTo(1L)
    }

    @Test
    fun `a rewrite skips documents that do not fit the new mapping and indexes all remaining documents (#8959)`():
        Unit = runBlocking {
        val client = ElasticsearchFixture.client
        val indices = seedRefusedDocumentsIndex(client, REFUSED_TOTAL)
        val logger = LoggerFactory.getLogger(ElasticsearchRewrites::class.java.packageName) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val mappings = mappings(client)
        try {
            mappings.manage(index, schema).created.assert().containsExactly("state.name")
            mappings.waitUntilHeld()
        } finally {
            logger.detachAppender(appender)
        }

        // Every valid document — including those past the aborted first _update_by_query batch — is indexed.
        found("first").assert().isEqualTo(1L)
        found("middle").assert().isEqualTo((REFUSED_TOTAL - 4).toLong())
        found("last").assert().isEqualTo(1L)

        // Debt still stands in _meta.wow_rewrite (without a stale claim) and status is behind (#10373).
        mappings.owes(index).assert().isTrue()
        mappings.freshness(index)!!.freshness.assert().isEqualTo(ReadFreshness.BEHIND)
        assertLayoutRewriteMeta(indices, RewriteMeta(listOf("state.name")))

        val errors = appender.list.filter { it.level == Level.ERROR }.map { it.formattedMessage }
        errors.single().assert()
            .contains("[$index]", "[state.name]", "skipped 2 refused documents")
            .contains("document [doc-0001]", "document [doc-1048]", "document_parsing_exception")

        // After the refused documents are written again and a second store loads the schema, both debt and behind go.
        write("doc-0001", "fixed-1")
        write("doc-1048", "fixed-2")
        client.indices().refresh { it.index(index) }.get()

        val second = mappings(client)
        second.manage(index, schema).created.assert().isEmpty()
        second.owes(index).assert().isTrue()
        second.followed()
        second.owes(index).assert().isFalse()
        second.freshness(index).assert().isNull()

        assertLayoutRewriteMeta(indices, null)
        found("fixed-1").assert().isEqualTo(1L)
        found("fixed-2").assert().isEqualTo(1L)

        // The first store clears behind on its next look once _meta.wow_rewrite is gone.
        time += 10.seconds
        mappings.follow(index)?.join()
        mappings.owes(index).assert().isFalse()
        mappings.freshness(index).assert().isNull()
    }

    private suspend fun ElasticsearchStateMappings.waitUntilHeld() {
        repeat(MAX_LOOKS) {
            if (freshness(index) == FreshnessSignal.HELD) return
            time += 10.seconds
            follow(index)?.join()
            delay(LOOK_PAUSE)
        }
        freshness(index).assert().isEqualTo(FreshnessSignal.HELD)
    }

    private suspend fun seedRefusedDocumentsIndex(
        client: ElasticsearchAsyncClient,
        total: Int,
    ): ElasticsearchIndices {
        val indices = ElasticsearchIndices(client)
        indices.ensure(
            index,
            ElasticsearchSnapshotIndex.KIND,
            ElasticsearchSnapshotIndex.FORMAT,
            ElasticsearchSnapshotIndex.DEFINITION,
            Ddl.AUTO,
        )
        client.indices().putSettings {
            it.index(index).withJson(StringReader("""{"index":{"refresh_interval":"-1"}}"""))
        }.get()
        // Seed >1,000 documents (exceeding _update_by_query's 1,000-doc scroll batch) with two malformed docs whose
        // state.name is an object instead of a string: _update_by_query aborts at batch 1 and never reaches the tail.
        val nodes = JsonNodeFactory.instance
        val operations = (0 until total).map { i ->
            val id = "doc-%04d".format(i)
            val doc = nodes.objectNode().apply {
                val state = putObject("state")
                when (i) {
                    0 -> state.put("name", "first")
                    1 -> state.putObject("name").put("bad", "first-malformed")
                    total - 2 -> state.putObject("name").put("bad", "tail-malformed")
                    total - 1 -> state.put("name", "last")
                    else -> state.put("name", "middle")
                }
            }
            BulkOperation.of { op -> op.index<ObjectNode> { it.id(id).document(doc) } }
        }
        client.bulk(BulkRequest.of { it.index(index).operations(operations).refresh(Refresh.False) }).get()
            .errors().assert().isFalse()
        return indices
    }

    private suspend fun assertLayoutRewriteMeta(indices: ElasticsearchIndices, expected: RewriteMeta?) {
        val mapping = checkNotNull(indices.mapping(index))
        ElasticsearchIndices.checkLayout(
            index,
            mapping,
            ElasticsearchSnapshotIndex.KIND,
            ElasticsearchSnapshotIndex.FORMAT,
        )
        ElasticsearchIndexMapping.from(index, mapping).rewriteMeta.assert().isEqualTo(expected)
    }

    private suspend fun seedSnapshotIndexWithTwoFields(client: ElasticsearchAsyncClient): ElasticsearchIndices {
        val indices = ElasticsearchIndices(client)
        indices.ensure(
            index,
            ElasticsearchSnapshotIndex.KIND,
            ElasticsearchSnapshotIndex.FORMAT,
            ElasticsearchSnapshotIndex.DEFINITION,
            Ddl.AUTO,
        )
        client.indices().putSettings {
            it.index(index).withJson(StringReader("""{"index":{"refresh_interval":"-1"}}"""))
        }.get()
        client.index<Any> {
            it.index(index).id("a").withJson(StringReader("""{"state":{"name":"A","other":"X"}}"""))
                .refresh(Refresh.False)
        }.get()
        client.indices().refresh { it.index(index) }.get()
        client.index<Any> {
            it.index(index).id("b").withJson(StringReader("""{"state":{"name":"B","other":"Y"}}"""))
                .refresh(Refresh.False)
        }.get()
        return indices
    }

    private fun clientHoldingFirstPutFor(
        client: ElasticsearchAsyncClient,
        needle: String,
        inFlight: CountDownLatch,
        release: CountDownLatch,
    ): ElasticsearchAsyncClient {
        val jsonpMapper = JacksonJsonpMapper()
        val heldOnce = AtomicBoolean(false)
        val spyClient = spyk(client)
        val spyIndices = spyk(client.indices())
        every { spyClient.indices() } returns spyIndices
        every { spyIndices.putMapping(any<PutMappingRequest>()) } answers {
            val json = JsonpUtils.toJsonString(firstArg<PutMappingRequest>(), jsonpMapper)
            if (needle in json && heldOnce.compareAndSet(false, true)) {
                inFlight.countDown()
                release.await()
            }
            callOriginal()
        }
        return spyClient
    }

    private fun stateFieldSchema(field: String): LogicalQuerySchema = LogicalQuerySchema(
        QueryValueSchema(
            QueryValueKind.OBJECT,
            properties = mapOf(
                SnapshotFields.STATE to QueryValueSchema(
                    QueryValueKind.OBJECT,
                    properties = mapOf(
                        field to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.STRING)),
                    ),
                ),
            ),
        ),
    )

    private fun found(field: String, value: String): Long {
        val client = ElasticsearchFixture.client
        client.indices().refresh { it.index(index) }.get()
        return client.count { it.index(index).query { q -> q.term { t -> t.field(field).value(value) } } }
            .get().count()
    }

    private companion object {
        const val SUFFIX = 12
        const val MAX_LOOKS = 600
        const val LOST = 999_999_999
        const val REFUSED_TOTAL = 1_050
        val LOOK_PAUSE = 50.milliseconds
    }
}
