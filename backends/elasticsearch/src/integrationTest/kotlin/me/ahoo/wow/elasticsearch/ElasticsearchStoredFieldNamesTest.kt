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

import co.elastic.clients.elasticsearch._types.mapping.Property
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventSinks
import me.ahoo.wow.elasticsearch.query.ElasticsearchEventQueries
import me.ahoo.wow.elasticsearch.query.ElasticsearchSnapshotQueries
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * #8543 (D488 ⑥): every stored document field and index mapping property in Elasticsearch uses `snake_case` (outside
 * WowJson/user payload subtrees), while snapshot and event queries keep camelCase logical paths and records.
 */
class ElasticsearchStoredFieldNamesTest {
    private val operator = Operator.of("op-2", "op-tenant-2", actedElsewhere = true)
    private val firstOperator = Operator.of("op-1", "op-tenant-1", actedElsewhere = false)
    private val scope = Scope(ownerId = "owner-1", spaceId = "space-1")

    @Test
    fun `every stored snapshot and event document and index mapping uses snake_case`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val type = AggregateType(context, "order")
        val ref = type.ref("tenant-1", "o-1")
        writeFixtures(context, type, ref)

        val snapshotIndex = ElasticsearchFixture.names.snapshots(context, type.name)
        val eventsIndex = ElasticsearchFixture.names.events(context, type.name)
        val rawSnapshot = ElasticsearchFixture.client.get(
            { it.index(snapshotIndex).id(ElasticsearchNames.documentId(ref)) },
            ObjectNode::class.java,
        ).await().source()!!
        val rawEvent = ElasticsearchFixture.client.get(
            { it.index(eventsIndex).id(ElasticsearchNames.streamId(ref, 1)) },
            ObjectNode::class.java,
        ).await().source()!!

        camelCaseKeys(rawSnapshot, SKIP_SUBTREES).assert().isEmpty()
        camelCaseKeys(rawEvent, SKIP_SUBTREES).assert().isEmpty()
        assertSnakeSnapshotDocument(rawSnapshot)
        assertSnakeEventDocument(rawEvent)

        val snapshotMapping = ElasticsearchFixture.client.indices().getMapping { it.index(snapshotIndex) }.await()
            .mappings().values.single().mappings().properties()
        val eventsMapping = ElasticsearchFixture.client.indices().getMapping { it.index(eventsIndex) }.await()
            .mappings().values.single().mappings().properties()
        camelCaseMappingKeys(snapshotMapping, SKIP_SUBTREES).assert().isEmpty()
        camelCaseMappingKeys(eventsMapping, SKIP_SUBTREES).assert().isEmpty()
    }

    @Test
    fun `snapshot queries translate snake_case fields and return camelCase records`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val type = AggregateType(context, "order")
        val ref = type.ref("tenant-1", "o-1")
        writeFixtures(context, type, ref)

        val binding = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)
            .binding(type)
        val schema = DefaultQueryModelSchemaProvider(
            QuerySchemaContext(QueryModelRef.Snapshot(type)),
            emptyList(),
            binding.storage,
        ).schema()
        val filter = snapshotOperatorFilter()
        val full = binding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(
                    filter,
                    sort = listOf(
                        Sort(QueryField("lastEventTime"), Sort.Direction.ASC),
                        Sort(QueryField("operator.tenantId"), Sort.Direction.ASC),
                    ),
                ),
                schema,
            ),
        ).toList().single()
        full.path("tenantId").asString().assert().isEqualTo("tenant-1")
        full.path("operator").path("tenantId").asString().assert().isEqualTo("op-tenant-2")
        full.path("firstOperator").path("actedElsewhere").booleanValue().assert().isFalse()
        full.has("tenant_id").assert().isFalse()
        full.has("first_operator").assert().isFalse()

        val projected = binding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(
                    filter,
                    projection = Projection(
                        include = listOf(
                            QueryField("tenantId"),
                            QueryField("operator.tenantId"),
                            QueryField("firstOperator.actedElsewhere"),
                        ),
                    ),
                ),
                schema,
            ),
        ).toList().single()
        projected.path("tenantId").asString().assert().isEqualTo("tenant-1")
        projected.path("operator").path("tenantId").asString().assert().isEqualTo("op-tenant-2")
        projected.path("firstOperator").path("actedElsewhere").booleanValue().assert().isFalse()
    }

    private fun snapshotOperatorFilter() = AndFilter(
        listOf(
            EqualFilter(QueryField("tenantId"), WowJson.mapper.valueToTree("tenant-1")),
            EqualFilter(QueryField("ownerId"), WowJson.mapper.valueToTree("owner-1")),
            EqualFilter(QueryField("firstEventTime"), WowJson.mapper.valueToTree(1_000L)),
            EqualFilter(QueryField("lastEventTime"), WowJson.mapper.valueToTree(2_000L)),
            EqualFilter(QueryField("operator.tenantId"), WowJson.mapper.valueToTree("op-tenant-2")),
            EqualFilter(QueryField("operator.actedElsewhere"), WowJson.mapper.valueToTree(true)),
            EqualFilter(QueryField("firstOperator.tenantId"), WowJson.mapper.valueToTree("op-tenant-1")),
            EqualFilter(QueryField("firstOperator.actedElsewhere"), WowJson.mapper.valueToTree(false)),
        ),
    )

    @Test
    fun `event queries translate snake_case fields and return camelCase records`(): Unit = runBlocking {
        val context = ElasticsearchFixture.newContext()
        val type = AggregateType(context, "order")
        val ref = type.ref("tenant-1", "o-1")
        writeFixtures(context, type, ref)

        val binding = ElasticsearchEventQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)
            .binding(type)
        val schema = DefaultQueryModelSchemaProvider(
            QuerySchemaContext(QueryModelRef.Events(type)),
            emptyList(),
            binding.storage,
        ).schema()
        val filter = AndFilter(
            listOf(
                EqualFilter(QueryField("commandId"), WowJson.mapper.valueToTree("cmd-1")),
                EqualFilter(QueryField("commandType"), WowJson.mapper.valueToTree("$context.order.Place")),
                EqualFilter(QueryField("commitTime"), WowJson.mapper.valueToTree(1_000L)),
                EqualFilter(QueryField("operator.tenantId"), WowJson.mapper.valueToTree("op-tenant-2")),
                EqualFilter(QueryField("operator.actedElsewhere"), WowJson.mapper.valueToTree(true)),
            ),
        )
        val projected = binding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(
                    filter,
                    sort = listOf(Sort(QueryField("commitTime"), Sort.Direction.ASC)),
                    projection = Projection(
                        include = listOf(QueryField("commandId"), QueryField("operator.tenantId")),
                    ),
                ),
                schema,
            ),
        ).toList().single()
        projected.path("commandId").asString().assert().isEqualTo("cmd-1")
        projected.path("operator").path("tenantId").asString().assert().isEqualTo("op-tenant-2")
        projected.has("command_id").assert().isFalse()
    }

    private suspend fun writeFixtures(context: String, type: AggregateType, ref: AggregateRef) {
        val store = ElasticsearchFixture.store()
        val snapshots = store.snapshots(context) as ElasticsearchSnapshotStore
        snapshots.save(
            SnapshotRecord.of(
                ref = ref,
                version = 1,
                schemaFingerprint = "fp-1",
                state = """{"displayName":"Widget"}""",
                scope = scope,
                access = mapOf("region" to null, "customTag" to "vip"),
                firstEventTime = 1_000L,
                lastEventTime = 2_000L,
                operator = operator,
                firstOperator = firstOperator,
                schedules = mapOf("remind" to ScheduleRule.At.of(3_000L)),
                appendId = "append-1",
            ),
        ).written.assert().isTrue()
        snapshots.markStale(ref).assert().isTrue()

        val sink = ElasticsearchEventSinks.of(store).sinkOf(context, type.name)
        sink.write(
            listOf(
                StateEventRecord.of(
                    ref = ref,
                    version = 1,
                    commandId = "cmd-1",
                    requestId = "req-1",
                    commandType = "$context.order.Place",
                    commitTime = 1_000L,
                    events = listOf(
                        StateEventPayload.of("Placed", 1, WowJson.mapper.readTree("""{"displayName":"Widget"}""")),
                    ),
                    scope = scope,
                    operator = operator,
                    access = mapOf("region" to null, "customTag" to "vip"),
                    accessVersion = 1,
                    appendId = "append-1",
                ),
            ),
        )

        val snapshotIndex = ElasticsearchFixture.names.snapshots(context, type.name)
        val eventsIndex = ElasticsearchFixture.names.events(context, type.name)
        ElasticsearchFixture.client.indices().refresh { it.index(snapshotIndex, eventsIndex) }.await()
    }

    private fun assertSnakeSnapshotDocument(rawSnapshot: ObjectNode) {
        rawSnapshot.propertyNames().assert().contains(
            "tenant_id",
            "aggregate_id",
            "owner_id",
            "space_id",
            "first_event_time",
            "last_event_time",
            "operator",
            "first_operator",
            "append_id",
            "schema_fingerprint",
            "state_revision",
            "claim_epoch",
            "stale_version",
            "access_present",
            "access_null",
        )
        rawSnapshot.path("operator").propertyNames().assert()
            .containsExactlyInAnyOrder("id", "tenant_id", "acted_elsewhere")
        rawSnapshot.path("first_operator").propertyNames().assert()
            .containsExactlyInAnyOrder("id", "tenant_id", "acted_elsewhere")
        // The entry's own fields are the store's; the rule in it is Wow's JSON, in camelCase.
        rawSnapshot.path("schedules").toString().assert()
            .isEqualTo("""[{"key":"remind","rule":{"type":"at","epochMillis":3000}}]""")
    }

    private fun assertSnakeEventDocument(rawEvent: ObjectNode) {
        rawEvent.propertyNames().assert().contains(
            "tenant_id",
            "aggregate_id",
            "command_id",
            "request_id",
            "command_type",
            "commit_time",
            "owner_id",
            "space_id",
            "operator",
            "access_version",
            "access_as_of_epoch",
            "access_present",
            "access_null",
        )
        rawEvent.path("operator").propertyNames().assert()
            .containsExactlyInAnyOrder("id", "tenant_id", "acted_elsewhere")
    }

    private fun camelCaseKeys(node: JsonNode, skip: Set<String>, path: String = ""): List<String> = when {
        node.isObject -> node.properties().flatMap { (key, value) ->
            val next = if (path.isEmpty()) key else "$path.$key"
            val own = if (key.any { it in 'A'..'Z' }) listOf(next) else emptyList()
            if (next in skip) own else own + camelCaseKeys(value, skip, next)
        }
        node.isArray -> node.flatMap { camelCaseKeys(it, skip, path) }
        else -> emptyList()
    }

    private fun camelCaseMappingKeys(
        properties: Map<String, Property>,
        skip: Set<String>,
        path: String = "",
    ): List<String> = properties.entries.flatMap { (key, property) ->
        val next = if (path.isEmpty()) key else "$path.$key"
        val own = if (key.any { it in 'A'..'Z' }) listOf(next) else emptyList()
        if (next in skip) {
            own
        } else {
            val nested = when {
                property.isObject -> property.`object`().properties()
                property.isNested -> property.nested().properties()
                else -> emptyMap()
            }
            own + camelCaseMappingKeys(nested, skip, next)
        }
    }

    private companion object {
        val SKIP_SUBTREES = setOf("state", "access", "schedules.rule", "access_present", "events.body")
    }
}
