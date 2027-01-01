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

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventDocuments
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test

/** The fields a document of this format names, read and written without a pre-release's default (D414). */
class ElasticsearchDocumentFieldsTest {
    private fun record(accessVersion: Int?, accessEpoch: Int = 0) = StateEventRecord.of(
        AggregateType("shop", "order").ref("tenant", "o-1"),
        3,
        commandId = "c-1",
        requestId = "r-1",
        commandType = "shop.order.Place",
        commitTime = 1_000L,
        events = listOf(StateEventPayload.of("shop.order.Placed", 1, WowJson.mapper.readTree("{}"))),
        access = mapOf("region" to "eu"),
        accessVersion = accessVersion,
        accessEpoch = accessEpoch,
        appendId = "append-3",
    )

    @Test
    fun `an events document should write the version and epoch its access attributes are of, never one in its place`() {
        val doc = ElasticsearchEventDocuments.document(record(accessVersion = 2, accessEpoch = 3))
        doc.path(ElasticsearchEventIndex.ACCESS_VERSION).intValue().assert().isEqualTo(2)
        doc.path(ElasticsearchEventIndex.ACCESS_AS_OF_EPOCH).intValue().assert().isEqualTo(3)
        assertThrownBy<IllegalStateException> { ElasticsearchEventDocuments.document(record(accessVersion = null)) }
            .message().contains("shop.order/tenant/o-1@3 holds access attributes without the version they are of")
    }

    @Test
    fun `a snapshot document should name its state revision and claim epoch, never read defaults when missing`() {
        val document = WowJson.mapper.createObjectNode().put(ElasticsearchSnapshotDocuments.AGGREGATE_ID, "o-1")
        assertThrownBy<IllegalStateException> { ElasticsearchSnapshotDocuments.stateRevisionOf(document) }
            .message().contains("A snapshot document names its state_revision; this one does not")
        assertThrownBy<IllegalStateException> { ElasticsearchSnapshotDocuments.claimEpochOf(document) }
            .message().contains("A snapshot document names its claim_epoch; this one does not")
        document.put(ElasticsearchSnapshotDocuments.STATE_REVISION, 2)
        document.put(ElasticsearchSnapshotDocuments.CLAIM_EPOCH, 5)
        ElasticsearchSnapshotDocuments.stateRevisionOf(document).assert().isEqualTo(2)
        ElasticsearchSnapshotDocuments.claimEpochOf(document).assert().isEqualTo(5)
    }

    @Test
    fun `snapshot documents store snake_case fields and translate back to camelCase query records`() {
        val type = AggregateType("shop", "order")
        val snapshot = SnapshotRecord.of(
            type.ref("tenant", "o-1"), 3, "fp", """{"title":"Book"}""", Scope("owner-1", "space-1"),
            firstEventTime = 10L, lastEventTime = 20L,
            access = mapOf("region" to null, "tier" to "gold"),
            operator = Operator.of("u-2", "t-2", actedElsewhere = true),
            firstOperator = Operator.of("u-1", "t-1", actedElsewhere = false),
            schedules = mapOf("remind" to ScheduleRule.At.of(30L)),
            stateRevision = 2, epoch = 5, appendId = "append-3",
        )
        val doc = ElasticsearchSnapshotDocuments.document(snapshot, staleVersion = 4)
        doc.path("tenant_id").asString().assert().isEqualTo("tenant")
        doc.path("aggregate_id").asString().assert().isEqualTo("o-1")
        doc.path("first_event_time").longValue().assert().isEqualTo(10L)
        doc.path("last_event_time").longValue().assert().isEqualTo(20L)
        doc.path("append_id").asString().assert().isEqualTo("append-3")
        doc.path("schema_fingerprint").asString().assert().isEqualTo("fp")
        doc.path("state_revision").intValue().assert().isEqualTo(2)
        doc.path("claim_epoch").intValue().assert().isEqualTo(5)
        doc.path("stale_version").intValue().assert().isEqualTo(4)
        doc.path("operator").path("tenant_id").asString().assert().isEqualTo("t-2")
        doc.path("operator").path("acted_elsewhere").booleanValue().assert().isTrue()
        doc.path("first_operator").path("tenant_id").asString().assert().isEqualTo("t-1")
        doc.path("access_null").single().asString().assert().isEqualTo("region")
        doc.path("schedules").toString().assert()
            .isEqualTo("""[{"key":"remind","rule":{"type":"at","epochMillis":30}}]""")
        ElasticsearchSnapshotDocuments.staleVersionOf(doc).assert().isEqualTo(4)
        ElasticsearchSnapshotDocuments.snapshot(type, doc).assert().isEqualTo(snapshot.copyWith(staleVersion = 4))
        ElasticsearchSnapshotDocuments.tagOf(doc).assert().isEqualTo(snapshot.copyWith(staleVersion = 4).tag)

        val record = ElasticsearchSnapshotDocuments.record(doc)
        // Nothing the store keeps for itself: a search does not filter it out, so the record alone leaves it behind.
        record.propertyNames().assert().containsExactlyElementsOf(ElasticsearchSnapshotDocuments.PHYSICAL.keys)
        record.path("tenantId").asString().assert().isEqualTo("tenant")
        record.path("aggregateId").asString().assert().isEqualTo("o-1")
        record.path("ownerId").asString().assert().isEqualTo("owner-1")
        record.path("spaceId").asString().assert().isEqualTo("space-1")
        record.path("firstEventTime").longValue().assert().isEqualTo(10L)
        record.path("lastEventTime").longValue().assert().isEqualTo(20L)
        record.path("operator").path("tenantId").asString().assert().isEqualTo("t-2")
        record.path("operator").path("actedElsewhere").booleanValue().assert().isTrue()
        record.path("firstOperator").path("tenantId").asString().assert().isEqualTo("t-1")
        record.path("schedules").toString().assert().isEqualTo("""{"remind":{"type":"at","epochMillis":30}}""")

        val partial = WowJson.mapper.createObjectNode().apply {
            set("operator", WowJson.mapper.createObjectNode().put("tenant_id", "t-2"))
            putNull("first_operator")
        }
        ElasticsearchSnapshotDocuments.record(partial).let { mapped ->
            mapped.path("operator").path("tenantId").asString().assert().isEqualTo("t-2")
            mapped.path("operator").has("id").assert().isFalse()
            mapped.path("firstOperator").isNull.assert().isTrue()
            mapped.has("schedules").assert().isFalse()
        }
    }

    @Test
    fun `event documents and path maps translate snake_case fields and operator sub-fields`() {
        val ref = AggregateType("shop", "order").ref("tenant", "o-1")
        val op = Operator.of("u-2", "t-2", actedElsewhere = true)
        val eventDoc = ElasticsearchEventDocuments.document(
            StateEventRecord.of(
                ref = ref,
                version = 3,
                commandId = "c-1",
                requestId = "r-1",
                commandType = "shop.order.Place",
                commitTime = 1_000L,
                events = listOf(StateEventPayload.of("Placed", 1, WowJson.mapper.readTree("{}"))),
                scope = Scope("owner-1", "space-1"),
                operator = op,
                access = mapOf("region" to "eu"),
                accessVersion = 2,
                accessEpoch = 4,
                appendId = "append-3",
            ),
        )
        eventDoc.path("command_id").asString().assert().isEqualTo("c-1")
        eventDoc.path("request_id").asString().assert().isEqualTo("r-1")
        eventDoc.path("command_type").asString().assert().isEqualTo("shop.order.Place")
        eventDoc.path("commit_time").longValue().assert().isEqualTo(1_000L)
        eventDoc.path("operator").path("tenant_id").asString().assert().isEqualTo("t-2")
        eventDoc.path("access_version").intValue().assert().isEqualTo(2)
        eventDoc.path("access_as_of_epoch").intValue().assert().isEqualTo(4)
        val eventRecord = ElasticsearchEventDocuments.record(eventDoc)
        eventRecord.path("commandId").asString().assert().isEqualTo("c-1")
        eventRecord.path("commitTime").longValue().assert().isEqualTo(1_000L)
        eventRecord.path("operator").path("tenantId").asString().assert().isEqualTo("t-2")
        eventRecord.path("operator").path("actedElsewhere").booleanValue().assert().isTrue()
        eventRecord.has("access_version").assert().isFalse()
        eventRecord.has("access_as_of_epoch").assert().isFalse()

        ElasticsearchOperators.document(null).isNull.assert().isTrue()
        ElasticsearchOperators.of(WowJson.mapper.nullNode()).assert().isNull()
        ElasticsearchOperators.record(WowJson.mapper.nullNode()).isNull.assert().isTrue()
        ElasticsearchOperators.record(WowJson.mapper.valueToTree("raw")).isNull.assert().isTrue()

        fun path(vararg parts: String) = QueryPathTemplate(parts.map(QueryPathSegment::Property))
        ElasticsearchSnapshotDocuments.physical(path("firstOperator", "actedElsewhere"))
            .assert().isEqualTo(path("first_operator", "acted_elsewhere"))
        ElasticsearchSnapshotDocuments.logical(path("first_operator", "acted_elsewhere"))
            .assert().isEqualTo(path("firstOperator", "actedElsewhere"))
        ElasticsearchSnapshotDocuments.physical(QueryPathTemplate(emptyList()))
            .assert().isEqualTo(QueryPathTemplate(emptyList()))
        ElasticsearchEventDocuments.physical(path("operator", "tenantId"))
            .assert().isEqualTo(path("operator", "tenant_id"))
        ElasticsearchEventDocuments.logical(path("operator", "tenant_id"))
            .assert().isEqualTo(path("operator", "tenantId"))
        ElasticsearchEventDocuments.physical(path("commandId"))
            .assert().isEqualTo(path("command_id"))
        ElasticsearchEventDocuments.logical(path("command_id"))
            .assert().isEqualTo(path("commandId"))
    }
}
