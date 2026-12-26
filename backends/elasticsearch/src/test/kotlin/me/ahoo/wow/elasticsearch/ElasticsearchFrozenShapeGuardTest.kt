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

package me.ahoo.wow.elasticsearch

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorCause
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import co.elastic.clients.elasticsearch.cluster.ElasticsearchClusterAsyncClient
import co.elastic.clients.elasticsearch.cluster.HealthRequest
import co.elastic.clients.elasticsearch.cluster.HealthResponse
import co.elastic.clients.elasticsearch.cluster.health.IndexHealthStats
import co.elastic.clients.elasticsearch.indices.Alias
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest
import co.elastic.clients.elasticsearch.indices.CreateIndexResponse
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetIndexRequest
import co.elastic.clients.elasticsearch.indices.GetIndexResponse
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.elasticsearch.indices.IndexState
import co.elastic.clients.elasticsearch.indices.get_mapping.IndexMappingRecord
import co.elastic.clients.json.JsonpUtils
import co.elastic.clients.json.jackson.JacksonJsonpMapper
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventDocuments
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotTables
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.io.StringReader
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.function.Function
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Golden fail-on-change guard for every frozen Elasticsearch storage shape (#8631):
 * - Snapshot, event-stream, and snapshot-table registry definitions (`_meta` values, `ignore_malformed`, root
 *   `dynamic`/`date_detection`/`numeric_detection`, the access attributes' dynamic template, `ignore_above`, and every
 *   system property type and parameter, the fixed `nested` schedules among them).
 * - Concrete index `--1` suffix and `is_write_index: true` alias creation captured from [ElasticsearchIndices.ensure].
 * - Index naming, cut-name SHA-256 hash (`ElasticsearchNames.limited`), document `_id`, stream `_id`, bounded `_id`
 *   over 512 UTF-8 bytes, and snapshot registry `_id`.
 * - Built-in fields of snapshot, event-stream, and snapshot-table registry documents.
 *
 * Run with `-Dwow-test.snapshot.update=true` to intentionally rewrite the golden files after a deliberate format change.
 */
class ElasticsearchFrozenShapeGuardTest {
    @Test
    fun `every Elasticsearch index definition, alias creation, _meta, and naming rule should match the frozen golden`() {
        val defaultNames = ElasticsearchNames()
        val prefixedNames = ElasticsearchNames("prod-cluster")
        val snapshotAlias = defaultNames.snapshots("shop", "order")
        val createRequestJson = captureCreateIndexRequest(snapshotAlias, ElasticsearchSnapshotIndex.DEFINITION)
        val longAggregateId = "id-" + "a".repeat(600)
        val orderType = AggregateType("shop", "order")

        val payload = linkedMapOf<String, Any?>(
            "meta_keys" to linkedMapOf(
                "index" to ElasticsearchIndices.META_INDEX,
                "format" to ElasticsearchIndices.META_FORMAT,
                "concrete_suffix" to ElasticsearchIndices.CONCRETE_SUFFIX,
            ),
            "names" to linkedMapOf(
                "snapshot_alias" to snapshotAlias,
                "snapshot_concrete" to ElasticsearchIndices.concreteOf(snapshotAlias),
                "events_alias" to defaultNames.events("shop", "order"),
                "snapshot_tables_alias" to defaultNames.snapshotTables,
                "prefixed_snapshot_alias" to prefixedNames.snapshots("shop", "order"),
                "prefixed_events_alias" to prefixedNames.events("shop", "order"),
                "prefixed_snapshot_tables" to prefixedNames.snapshotTables,
                "cut_name_hash" to ElasticsearchNames.of(
                    ElasticsearchNames.SNAPSHOT,
                    "very-long-bounded-context-name",
                    "extremely_long_aggregate_root_identifier_name",
                ),
            ),
            "document_ids" to linkedMapOf(
                "snapshot_id" to ElasticsearchNames.documentId(orderType.ref("t1", "ord-1")),
                "stream_id" to ElasticsearchNames.streamId(orderType.ref("t1", "ord-1"), 4),
                "bounded_snapshot_id" to ElasticsearchNames.documentId(orderType.ref("t1", longAggregateId)),
                "snapshot_registry_id" to snapshotAlias,
            ),
            "snapshot_index_definition" to WowJson.mapper.readTree(ElasticsearchSnapshotIndex.DEFINITION),
            "events_index_definition" to WowJson.mapper.readTree(ElasticsearchEventIndex.DEFINITION),
            "snapshot_table_registry_definition" to WowJson.mapper.readTree(ElasticsearchSnapshotTables.TABLE_DEFINITION),
            "captured_create_index_request" to createRequestJson,
        )
        val rendered = WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload) + "\n"
        assertGolden(rendered, GOLDEN_DIR.resolve("elasticsearch-indices.json"))
    }

    @Test
    fun `every Elasticsearch built-in document shape should match the frozen golden JSON`() {
        val ref = AggregateType("shop", "order").ref("t1", "ord-1")
        val access = linkedMapOf("region" to "eu", "tags" to listOf("vip", "gold"), "empty" to null)
        val op = Operator("u-op", "t1", actedElsewhere = true)
        val snapshot = SnapshotRecord(
            ref = ref,
            version = 4,
            schemaFingerprint = "43bfa906ccc015f9",
            state = """{"total":19.50,"status":"PAID"}""",
            scope = Scope("u-owner", "sp-1"),
            deleted = false,
            firstEventTime = 1_760_950_700_000L,
            lastEventTime = 1_760_950_800_000L,
            access = access,
            operator = op,
            firstOperator = Operator("u-first", "t1", actedElsewhere = false),
            schedules = linkedMapOf(
                "expire" to ScheduleRule.After(60_000L),
                "daily" to ScheduleRule.Cron("0 0 9 * * *", timeZone = "UTC"),
            ),
            stateRevision = 2,
            epoch = 3,
        )
        val body = WowJson.mapper.readTree("""{"amount":19.50,"currency":"USD"}""")
        val paid = StateEventPayload("shop.order.Paid", 1, body)
        val eventRecord = StateEventRecord(
            ref = ref,
            version = 4,
            commandId = "cmd-4",
            requestId = "req-4",
            commandType = "shop.order.Pay",
            commitTime = 1_760_950_800_000L,
            events = listOf(paid),
            scope = Scope("u-owner", "sp-1"),
            access = access,
            operator = op,
            accessVersion = 4,
            accessEpoch = 3,
        )
        val tableRecord = SnapshotTable(
            revision = 2,
            accessSchema = "region:string",
            epoch = 3,
            rebuilding = true,
            backfilled = false,
            fill = SnapshotFill.BACKFILL,
            removed = false,
            generation = 1,
            marks = 2L,
        )
        val payload = linkedMapOf<String, Any?>(
            "snapshot_document" to ElasticsearchSnapshotDocuments.document(snapshot, staleVersion = 3),
            "event_stream_document" to ElasticsearchEventDocuments.document(eventRecord),
            "snapshot_table_registry_document" to ElasticsearchSnapshotTables.document(null, tableRecord),
        )
        val rendered = WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload) + "\n"
        assertGolden(rendered, GOLDEN_DIR.resolve("elasticsearch-documents.json"))
    }

    private fun captureCreateIndexRequest(alias: String, definition: String): JsonNode {
        var createdRequest: CreateIndexRequest? = null
        val concrete = ElasticsearchIndices.concreteOf(alias)
        val mapper = JacksonJsonpMapper()
        val indicesClient = mockIndicesClient(
            alias = alias,
            concrete = concrete,
            definition = definition,
            mapper = mapper,
            wasCreated = { createdRequest != null },
            onCreate = { createdRequest = it },
        )
        val clusterClient = mockk<ElasticsearchClusterAsyncClient> {
            every {
                health(any<Function<HealthRequest.Builder, ObjectBuilder<HealthRequest>>>())
            } returns CompletableFuture.completedFuture(healthyResponse(concrete))
        }
        val asyncClient = mockk<ElasticsearchAsyncClient> {
            every { indices() } returns indicesClient
            every { cluster() } returns clusterClient
        }
        runBlocking {
            ElasticsearchIndices(asyncClient).ensure(
                index = alias,
                kind = ElasticsearchSnapshotIndex.KIND,
                format = ElasticsearchSnapshotIndex.FORMAT,
                definition = definition,
                ddl = Ddl.AUTO,
            )
        }
        val request = checkNotNull(createdRequest)
        return WowJson.mapper.createObjectNode()
            .put("index", request.index())
            .set("body", WowJson.mapper.readTree(JsonpUtils.toJsonString(request, mapper)))
    }

    private fun mockIndicesClient(
        alias: String,
        concrete: String,
        definition: String,
        mapper: JacksonJsonpMapper,
        wasCreated: () -> Boolean,
        onCreate: (CreateIndexRequest) -> Unit,
    ): ElasticsearchIndicesAsyncClient {
        val createdTemplate = CreateIndexRequest.of { it.index(concrete).withJson(StringReader(definition)) }
        val createdMapping = deserializeMapping(ElasticsearchSnapshotIndex.MAPPINGS, mapper)
        return mockk {
            every {
                get(any<Function<GetIndexRequest.Builder, ObjectBuilder<GetIndexRequest>>>())
            } answers {
                if (!wasCreated()) {
                    CompletableFuture.failedFuture(notFoundException())
                } else {
                    val state = IndexState.of {
                        it.aliases(alias, Alias.of { a -> a.isWriteIndex(true) })
                            .settings(createdTemplate.settings())
                    }
                    CompletableFuture.completedFuture(
                        mockk<GetIndexResponse> { every { indices() } returns mapOf(concrete to state) },
                    )
                }
            }
            every { create(any<CreateIndexRequest>()) } answers {
                onCreate(firstArg())
                CompletableFuture.completedFuture(
                    CreateIndexResponse.of { it.acknowledged(true).shardsAcknowledged(true).index(concrete) },
                )
            }
            every { getMapping(any<GetMappingRequest>()) } answers {
                val record = mockk<IndexMappingRecord> { every { mappings() } returns createdMapping }
                CompletableFuture.completedFuture(
                    mockk<GetMappingResponse> { every { mappings() } returns mapOf(concrete to record) },
                )
            }
        }
    }

    private fun notFoundException(): ElasticsearchException = ElasticsearchException(
        "indices.get",
        ErrorResponse.of {
            it.status(404).error(ErrorCause.of { cause -> cause.type("index_not_found_exception").reason("missing") })
        },
    )

    private fun deserializeMapping(json: String, mapper: JacksonJsonpMapper): TypeMapping =
        mapper.jsonProvider().createParser(StringReader(json)).use { parser ->
            TypeMapping._DESERIALIZER.deserialize(parser, mapper)
        }

    private fun healthyResponse(concrete: String): HealthResponse {
        val stats = mockk<IndexHealthStats> {
            every { numberOfShards() } returns 1
            every { activePrimaryShards() } returns 1
        }
        return mockk { every { indices() } returns mapOf(concrete to stats) }
    }

    private fun assertGolden(actual: String, file: Path) {
        if (UPDATE) {
            file.parent.createDirectories()
            file.writeText(actual)
            return
        }
        if (!file.exists()) {
            throw AssertionError("Missing golden file $file: run with -D$UPDATE_PROP=true to write it.")
        }
        actual.assert().describedAs("Frozen Elasticsearch guard $file (rewrite with -D$UPDATE_PROP=true)")
            .isEqualTo(file.readText())
    }

    private companion object {
        const val UPDATE_PROP = "wow-test.snapshot.update"
        val UPDATE = System.getProperty(UPDATE_PROP).equals("true", ignoreCase = true)
        val GOLDEN_DIR: Path = Path.of("src/test/resources/frozen")
    }
}
