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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.elasticsearch.query.RewriteMeta
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord

/**
 * Shared domain constants, release-pinned frozen sample literals, and query schemas for
 * [ElasticsearchFrozenSamplesTest] (#10425); raw Elasticsearch index/document dump and restore helpers live in
 * [ElasticsearchFrozenSamplesIo].
 */
internal object ElasticsearchFrozenSamplesFixture {
    const val CONTEXT = "shop"
    const val AGGREGATE = "order"
    const val REMOVED_AGGREGATE = "legacy"

    /** Aggregate name exceeding Elasticsearch's 63-char index limit to exercise [ElasticsearchNames.limited] hashing. */
    const val LONG_NAME_AGGREGATE = "extremely_long_aggregate_name_for_hash_cutting_sample"
    const val FIXED_TIME = 1_760_950_800_000L
    const val INDICES_FILE = "indices.json"
    const val DOCUMENTS_FILE = "documents.json"
    const val BIG_LONG = 9_007_199_254_740_993L
    const val HIGH_PRECISION_DECIMAL = "12345678901234567.123456789"
    const val REWRITE_CLAIM = "frozen-claim-10-0-0"

    val ORDER_TYPE = AggregateType(CONTEXT, AGGREGATE)
    val REMOVED_TYPE = AggregateType(CONTEXT, REMOVED_AGGREGATE)
    val LONG_NAME_TYPE = AggregateType(CONTEXT, LONG_NAME_AGGREGATE)
    val ORDER_REF: AggregateRef = ORDER_TYPE.ref("t1", "ord-1")
    val DELETED_REF: AggregateRef = ORDER_TYPE.ref("t1", "ord-2")
    val MINIMAL_REF: AggregateRef = ORDER_TYPE.ref("t1", "ord-min")
    val EMPTY_TAGS_REF: AggregateRef = ORDER_TYPE.ref("t1", "ord-empty-tags")
    val LONG_NAME_REF: AggregateRef = LONG_NAME_TYPE.ref("t1", "ln-1")

    /** Long tenant + id exceeding 512 UTF-8 bytes to exercise bounded Elasticsearch document `_id` hashing. */
    val LONG_REF: AggregateRef = ORDER_TYPE.ref("t".repeat(64), "id-" + "a".repeat(480))

    val OWNER_SCOPE = Scope("u-owner", "sp-1")
    val OPERATOR = Operator("u-op", "t1", actedElsewhere = true)
    val FIRST_OPERATOR = Operator("u-first", "t1", actedElsewhere = false)

    val ORDER_MANIFEST: Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                CONTEXT,
                aggregates = listOf(
                    AggregateManifest(
                        AGGREGATE,
                        state = StateManifest("#/\$defs/shop.OrderState"),
                        events = listOf(
                            EventManifest("Placed", schema = "#/\$defs/shop.Placed"),
                            EventManifest("Paid", schema = "#/\$defs/shop.Paid"),
                            EventManifest("Audited", schema = "#/\$defs/shop.Audited"),
                        ),
                        access = listOf(
                            AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
                            AccessAttributeManifest("tags", AccessAttributeManifest.Type.STRING, multiple = true),
                            AccessAttributeManifest("rank", AccessAttributeManifest.Type.INTEGER),
                            AccessAttributeManifest("vip", AccessAttributeManifest.Type.BOOLEAN),
                            AccessAttributeManifest("nullableAttr", AccessAttributeManifest.Type.STRING),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "shop.OrderState" to mapOf("type" to "object"),
            "shop.Placed" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "item" to mapOf("type" to "string"),
                    "summary" to mapOf("type" to "string", "x-wow-text" to emptyMap<String, Any>()),
                    "day" to mapOf("type" to "string", "format" to "date"),
                    "amount" to mapOf("type" to "number"),
                    "labels" to mapOf("type" to "object", "additionalProperties" to mapOf("type" to "string")),
                    "lines" to mapOf(
                        "type" to "array",
                        "items" to mapOf(
                            "type" to "object",
                            "properties" to mapOf(
                                "sku" to mapOf("type" to "string"),
                                "qty" to mapOf("type" to "integer", "format" to "int32"),
                            ),
                        ),
                    ),
                ),
            ),
            "shop.Paid" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "amount" to mapOf("type" to "number"),
                    "preciseAmount" to mapOf("type" to "number"),
                    "note" to mapOf("type" to "string"),
                ),
            ),
            "shop.Audited" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "bigNumber" to mapOf("type" to "integer", "format" to "int64"),
                    "flag" to mapOf("type" to "boolean"),
                    "nothing" to mapOf("type" to "string"),
                    "items" to mapOf("type" to "array", "items" to mapOf("type" to "string")),
                ),
            ),
        ),
    )

    val SNAPSHOT_SCHEMA_DECLARATION: QuerySchemaDeclaration = querySchema {
        field("access.region") { types(QueryValueType.STRING) }
        field("access.tags") { items { types(QueryValueType.STRING) } }
        field("access.rank") { types(QueryValueType.INTEGER) }
        field("access.vip") { types(QueryValueType.BOOLEAN) }
        field("access.nullableAttr") { types(QueryValueType.STRING) }
        field("state.item") { types(QueryValueType.STRING) }
        field("state.description") {
            types(QueryValueType.STRING)
            text()
        }
        field("state.day") {
            types(QueryValueType.STRING)
            semantic(Temporal.Date)
        }
        field("state.total") { types(QueryValueType.DECIMAL) }
        field("state.paid") { types(QueryValueType.DECIMAL) }
        field("state.preciseAmount") { types(QueryValueType.DECIMAL) }
        field("state.note") { types(QueryValueType.STRING) }
        field("state.labels") { values { types(QueryValueType.STRING) } }
        field("state.lines") {
            items {
                kind(QueryValueKind.OBJECT)
                property("sku") { types(QueryValueType.STRING) }
                property("qty") { types(QueryValueType.INTEGER) }
            }
        }
        field("state.bigNumber") { types(QueryValueType.INTEGER) }
        field("state.flag") { types(QueryValueType.BOOLEAN) }
        field("state.nothing") { types(QueryValueType.STRING) }
        field("state.items") { items { types(QueryValueType.STRING) } }
    }

    val LONG_NAME_SCHEMA_DECLARATION: QuerySchemaDeclaration = querySchema {
        field("state.item") { types(QueryValueType.STRING) }
    }

    data class ExpectedElasticsearchSample(
        val release: String,
        val activeSnapshot: SnapshotRecord,
        val deletedSnapshot: SnapshotRecord,
        val minimalSnapshot: SnapshotRecord,
        val emptyTagsSnapshot: SnapshotRecord,
        val longIdSnapshot: SnapshotRecord,
        val longNameSnapshot: SnapshotRecord,
        val snapshotTable: SnapshotTable,
        val removedSnapshotTable: SnapshotTable,
        val longNameSnapshotTable: SnapshotTable,
        val expectedRewriteMeta: RewriteMeta,
        val orderEventStreams: List<StateEventRecord>,
        val emptyTagsEventStream: StateEventRecord,
        val minimalEventStream: StateEventRecord,
        val longIdEventStream: StateEventRecord,
        val expectedActiveSnapshotQuery: String,
        val expectedMinimalSnapshotQuery: String,
        val expectedOrderEventsQuery: List<String>,
        val expectedMinimalEventQuery: String,
        val expectedLongIdEventQuery: String,
    )

    /**
     * Returns immutable, release-pinned expectations for [release]. Every frozen release keeps its own literal
     * baseline so future additive fields in `10.1+` never silently alter `10.0.0`'s expectations.
     */
    fun expectedOf(release: String): ExpectedElasticsearchSample = when (release) {
        "10.0.0" -> expected10_0_0()
        else -> error("No frozen Elasticsearch expectations registered for release: $release")
    }

    private fun expected10_0_0(): ExpectedElasticsearchSample = ExpectedElasticsearchSample(
        release = "10.0.0",
        activeSnapshot = activeSnapshotLiteral(),
        deletedSnapshot = deletedSnapshotLiteral(),
        minimalSnapshot = minimalSnapshotLiteral(),
        emptyTagsSnapshot = emptyTagsSnapshotLiteral(),
        longIdSnapshot = longIdSnapshotLiteral(),
        longNameSnapshot = longNameSnapshotLiteral(),
        snapshotTable = snapshotTableLiteral(),
        removedSnapshotTable = removedSnapshotTableLiteral(),
        longNameSnapshotTable = longNameSnapshotTableLiteral(),
        expectedRewriteMeta = RewriteMeta(
            fields = listOf("state.item"),
            covers = listOf("state.item"),
            claim = REWRITE_CLAIM,
        ),
        orderEventStreams = listOf(eventStreamV1Literal(), eventStreamV2Literal()),
        emptyTagsEventStream = emptyTagsEventStreamLiteral(),
        minimalEventStream = minimalEventStreamLiteral(),
        longIdEventStream = longIdEventStreamLiteral(),
        expectedActiveSnapshotQuery = EXPECTED_ACTIVE_SNAPSHOT_QUERY_10_0_0,
        expectedMinimalSnapshotQuery = EXPECTED_MINIMAL_SNAPSHOT_QUERY_10_0_0,
        expectedOrderEventsQuery = listOf(EXPECTED_ORDER_EVENT_1_QUERY_10_0_0, EXPECTED_ORDER_EVENT_2_QUERY_10_0_0),
        expectedMinimalEventQuery = EXPECTED_MINIMAL_EVENT_QUERY_10_0_0,
        expectedLongIdEventQuery = EXPECTED_LONG_ID_EVENT_QUERY_10_0_0,
    )

    private fun activeSnapshotLiteral(): SnapshotRecord = SnapshotRecord.of(
        ref = ORDER_REF,
        version = 2,
        schemaFingerprint = "fp-order-v1",
        state = """{"item":"Widget","description":"Express widget parcel","day":"2025-10-20",""" +
            """"total":19.50,"paid":19.50,"preciseAmount":$HIGH_PRECISION_DECIMAL,"note":"card",""" +
            """"labels":{"tier":"gold"},"lines":[{"sku":"SKU-1","qty":2}]}""",
        scope = OWNER_SCOPE,
        access = linkedMapOf(
            "region" to "eu",
            "tags" to listOf("vip"),
            "rank" to 4_200_000_000L,
            "vip" to true,
            "nullableAttr" to null,
        ),
        firstEventTime = FIXED_TIME,
        lastEventTime = FIXED_TIME + 1_000L,
        operator = OPERATOR,
        firstOperator = FIRST_OPERATOR,
        deleted = false,
        stateRevision = 2,
        epoch = 3,
        schedules = linkedMapOf(
            "remind" to ScheduleRule.Cron.of("0 0 9 * * *", "UTC", Misfire.CATCH_UP),
            "daily" to ScheduleRule.Cron.of("0 30 8 * * *", "UTC", Misfire.COALESCE),
            "expire" to ScheduleRule.After.of(60_000L),
            "at-check" to ScheduleRule.At.of(FIXED_TIME + 90_000L),
        ),
        appendId = "append-2",
    )

    private fun deletedSnapshotLiteral(): SnapshotRecord = SnapshotRecord.of(
        ref = DELETED_REF,
        version = 1,
        schemaFingerprint = "fp-order-v1",
        state = """{"item":"Canceled","total":0.00,"paid":0.00,"note":""}""",
        scope = Scope.NONE,
        access = emptyMap(),
        firstEventTime = FIXED_TIME,
        lastEventTime = FIXED_TIME,
        operator = null,
        firstOperator = null,
        deleted = true,
        stateRevision = 2,
        epoch = 3,
        schedules = emptyMap(),
        appendId = "append-1",
    )

    private fun minimalSnapshotLiteral(): SnapshotRecord = SnapshotRecord.of(
        ref = MINIMAL_REF,
        version = 1,
        schemaFingerprint = "fp-order-v1",
        state = """{"bigNumber":$BIG_LONG,"flag":true,"nothing":null,"items":["a","b"]}""",
        scope = Scope.NONE,
        access = emptyMap(),
        firstEventTime = FIXED_TIME + 3_000L,
        lastEventTime = FIXED_TIME + 3_000L,
        operator = null,
        firstOperator = null,
        deleted = false,
        stateRevision = 1,
        epoch = 0,
        schedules = emptyMap(),
        appendId = "append-1",
    )

    private fun emptyTagsSnapshotLiteral(): SnapshotRecord = SnapshotRecord.of(
        ref = EMPTY_TAGS_REF,
        version = 1,
        schemaFingerprint = "fp-order-v1",
        state = """{"item":"Untagged","total":10.00,"paid":10.00,"note":"empty-tags"}""",
        scope = OWNER_SCOPE,
        access = linkedMapOf("region" to "ap", "tags" to emptyList<String>()),
        firstEventTime = FIXED_TIME + 3_500L,
        lastEventTime = FIXED_TIME + 3_500L,
        operator = FIRST_OPERATOR,
        firstOperator = FIRST_OPERATOR,
        deleted = false,
        stateRevision = 2,
        epoch = 3,
        schedules = emptyMap(),
        appendId = "append-1",
    )

    private fun longIdSnapshotLiteral(): SnapshotRecord = SnapshotRecord.of(
        ref = LONG_REF,
        version = 1,
        schemaFingerprint = "fp-order-v1",
        state = """{"item":"Bounded","total":5.00,"paid":5.00,"note":"long-id"}""",
        scope = OWNER_SCOPE,
        access = linkedMapOf("region" to "us"),
        firstEventTime = FIXED_TIME + 4_000L,
        lastEventTime = FIXED_TIME + 4_000L,
        operator = FIRST_OPERATOR,
        firstOperator = FIRST_OPERATOR,
        deleted = false,
        stateRevision = 2,
        epoch = 3,
        schedules = emptyMap(),
        appendId = "append-1",
    )

    private fun longNameSnapshotLiteral(): SnapshotRecord = SnapshotRecord.of(
        ref = LONG_NAME_REF,
        version = 1,
        schemaFingerprint = "fp-long-v1",
        state = """{"item":"HashedName"}""",
        scope = OWNER_SCOPE,
        access = emptyMap(),
        firstEventTime = FIXED_TIME + 4_500L,
        lastEventTime = FIXED_TIME + 4_500L,
        operator = FIRST_OPERATOR,
        firstOperator = FIRST_OPERATOR,
        deleted = false,
        stateRevision = 1,
        epoch = 1,
        schedules = emptyMap(),
        appendId = "append-1",
    )

    private fun snapshotTableLiteral(): SnapshotTable = SnapshotTable.of(
        revision = 2,
        accessSchema = "v2-schema",
        epoch = 3,
        rebuilding = true,
        backfilled = false,
        fill = SnapshotFill.BACKFILL,
        removed = false,
        generation = 2,
        marks = 1L,
    )

    private fun removedSnapshotTableLiteral(): SnapshotTable = SnapshotTable.of(
        revision = 1,
        accessSchema = "v1-schema",
        epoch = 2,
        rebuilding = false,
        backfilled = true,
        fill = SnapshotFill.SUBSCRIPTION,
        removed = true,
        generation = 1,
        marks = 0L,
    )

    private fun longNameSnapshotTableLiteral(): SnapshotTable = SnapshotTable.of(
        revision = 1,
        accessSchema = "v1-long",
        epoch = 1,
        rebuilding = false,
        backfilled = true,
        fill = SnapshotFill.SUBSCRIPTION,
        removed = false,
        generation = 1,
        marks = 0L,
    )

    private fun eventStreamV1Literal(): StateEventRecord = StateEventRecord.of(
        ref = ORDER_REF,
        version = 1,
        commandId = "cmd-1",
        requestId = "req-1",
        commandType = "$CONTEXT.$AGGREGATE.Place",
        commitTime = FIXED_TIME,
        events = listOf(
            StateEventPayload.ofText(
                "shop.order.Placed",
                1,
                """{"item":"Widget","summary":"Express widget parcel","day":"2025-10-20","amount":19.50,""" +
                    """"labels":{"tier":"gold"},"lines":[{"sku":"SKU-1","qty":2}]}""",
            ),
        ),
        scope = OWNER_SCOPE,
        operator = FIRST_OPERATOR,
        access = linkedMapOf(
            "owner" to "u-owner",
            "space" to "sp-1",
            "region" to "eu",
            "tags" to listOf("gold", "vip"),
            "rank" to 4_200_000_000L,
            "vip" to true,
        ),
        accessVersion = 1,
        accessEpoch = 1,
        appendId = "append-1",
    )

    private fun eventStreamV2Literal(): StateEventRecord = StateEventRecord.of(
        ref = ORDER_REF,
        version = 2,
        commandId = "cmd-2",
        requestId = "req-2",
        commandType = "$CONTEXT.$AGGREGATE.Pay",
        commitTime = FIXED_TIME + 1_000L,
        events = listOf(
            StateEventPayload.ofText(
                "shop.order.Paid",
                1,
                """{"amount":19.50,"preciseAmount":$HIGH_PRECISION_DECIMAL,"note":"card"}""",
            ),
            StateEventPayload.ofText(
                "wow.schedule.ScheduleSet",
                1,
                """{"key":"at-check","rule":{"type":"at","epochMillis":1760950890000},""" +
                    """"target":{"type":{"context":"shop","name":"order"},"tenantId":"t1","id":"ord-1"},""" +
                    """"commandType":"shop.order.Verify","command":{"check":true}}""",
            ),
        ),
        scope = OWNER_SCOPE,
        operator = OPERATOR,
        access = linkedMapOf(
            "owner" to "u-owner",
            "space" to "sp-1",
            "region" to "eu",
            "tags" to listOf("vip"),
            "rank" to 4_200_000_000L,
            "vip" to true,
            "nullableAttr" to null,
        ),
        accessVersion = 2,
        accessEpoch = 1,
        appendId = "append-2",
    )

    private fun emptyTagsEventStreamLiteral(): StateEventRecord = StateEventRecord.of(
        ref = EMPTY_TAGS_REF,
        version = 1,
        commandId = "cmd-empty-1",
        requestId = "req-empty-1",
        commandType = "$CONTEXT.$AGGREGATE.Place",
        commitTime = FIXED_TIME + 3_500L,
        events = listOf(
            StateEventPayload.ofText("shop.order.Placed", 1, """{"item":"Untagged","amount":10.00}"""),
        ),
        scope = OWNER_SCOPE,
        operator = FIRST_OPERATOR,
        access = linkedMapOf(
            "owner" to "u-owner",
            "space" to "sp-1",
            "region" to "ap",
            "tags" to emptyList<String>(),
        ),
        accessVersion = 1,
        accessEpoch = 1,
        appendId = "append-1",
    )

    private fun minimalEventStreamLiteral(): StateEventRecord = StateEventRecord.of(
        ref = MINIMAL_REF,
        version = 1,
        commandId = "cmd-min-1",
        requestId = "req-min-1",
        commandType = "$CONTEXT.$AGGREGATE.Audit",
        commitTime = FIXED_TIME + 3_000L,
        events = listOf(
            StateEventPayload.ofText(
                "shop.order.Audited",
                1,
                """{"bigNumber":$BIG_LONG,"flag":true,"nothing":null,"items":["a","b"]}""",
            ),
        ),
        scope = Scope.NONE,
        operator = null,
        access = null,
        accessVersion = null,
        accessEpoch = 0,
        appendId = "append-1",
    )

    private fun longIdEventStreamLiteral(): StateEventRecord = StateEventRecord.of(
        ref = LONG_REF,
        version = 1,
        commandId = "cmd-long-1",
        requestId = "req-long-1",
        commandType = "$CONTEXT.$AGGREGATE.Place",
        commitTime = FIXED_TIME + 4_000L,
        events = listOf(
            StateEventPayload.ofText("shop.order.Placed", 1, """{"item":"Bounded","amount":5.00}"""),
        ),
        scope = OWNER_SCOPE,
        operator = FIRST_OPERATOR,
        access = linkedMapOf("owner" to "u-owner", "space" to "sp-1", "region" to "us"),
        accessVersion = 1,
        accessEpoch = 1,
        appendId = "append-1",
    )
}

private const val EXPECTED_ACTIVE_SNAPSHOT_QUERY_10_0_0 = """
    {
      "tenantId": "t1",
      "aggregateId": "ord-1",
      "version": 2,
      "firstEventTime": 1760950800000,
      "lastEventTime": 1760950801000,
      "ownerId": "u-owner",
      "spaceId": "sp-1",
      "deleted": false,
      "access": {"region": "eu", "tags": ["vip"], "rank": 4200000000, "vip": true, "nullableAttr": null},
      "operator": {"id": "u-op", "tenantId": "t1", "actedElsewhere": true},
      "firstOperator": {"id": "u-first", "tenantId": "t1", "actedElsewhere": false},
      "schedules": {
        "remind": {"type": "cron", "expression": "0 0 9 * * *", "timeZone": "UTC", "misfire": "catch-up"},
        "daily": {"type": "cron", "expression": "0 30 8 * * *", "timeZone": "UTC", "misfire": "coalesce"},
        "expire": {"type": "after", "millis": 60000},
        "at-check": {"type": "at", "epochMillis": 1760950890000}
      },
      "state": {
        "item": "Widget",
        "description": "Express widget parcel",
        "day": "2025-10-20",
        "total": 19.50,
        "paid": 19.50,
        "preciseAmount": 12345678901234567.123456789,
        "note": "card",
        "labels": {"tier": "gold"},
        "lines": [{"sku": "SKU-1", "qty": 2}]
      }
    }
"""

private const val EXPECTED_MINIMAL_SNAPSHOT_QUERY_10_0_0 = """
    {
      "tenantId": "t1",
      "aggregateId": "ord-min",
      "version": 1,
      "firstEventTime": 1760950803000,
      "lastEventTime": 1760950803000,
      "ownerId": null,
      "spaceId": null,
      "deleted": false,
      "access": {},
      "operator": null,
      "firstOperator": null,
      "schedules": {},
      "state": {"bigNumber": 9007199254740993, "flag": true, "nothing": null, "items": ["a", "b"]}
    }
"""

private const val EXPECTED_ORDER_EVENT_1_QUERY_10_0_0 = """
    {
      "tenantId": "t1",
      "aggregateId": "ord-1",
      "version": 1,
      "commandId": "cmd-1",
      "requestId": "req-1",
      "commandType": "shop.order.Place",
      "commitTime": 1760950800000,
      "ownerId": "u-owner",
      "spaceId": "sp-1",
      "access": {
        "owner": "u-owner",
        "space": "sp-1",
        "region": "eu",
        "tags": ["vip"],
        "rank": 4200000000,
        "vip": true,
        "nullableAttr": null
      },
      "operator": {"id": "u-first", "tenantId": "t1", "actedElsewhere": false},
      "events": [
        {
          "name": "shop.order.Placed",
          "revision": 1,
          "body": {
            "item": "Widget",
            "summary": "Express widget parcel",
            "day": "2025-10-20",
            "amount": 19.50,
            "labels": {"tier": "gold"},
            "lines": [{"sku": "SKU-1", "qty": 2}]
          }
        }
      ]
    }
"""

private const val EXPECTED_ORDER_EVENT_2_QUERY_10_0_0 = """
    {
      "tenantId": "t1",
      "aggregateId": "ord-1",
      "version": 2,
      "commandId": "cmd-2",
      "requestId": "req-2",
      "commandType": "shop.order.Pay",
      "commitTime": 1760950801000,
      "ownerId": "u-owner",
      "spaceId": "sp-1",
      "access": {
        "owner": "u-owner",
        "space": "sp-1",
        "region": "eu",
        "tags": ["vip"],
        "rank": 4200000000,
        "vip": true,
        "nullableAttr": null
      },
      "operator": {"id": "u-op", "tenantId": "t1", "actedElsewhere": true},
      "events": [
        {
          "name": "shop.order.Paid",
          "revision": 1,
          "body": {"amount": 19.50, "preciseAmount": 12345678901234567.123456789, "note": "card"}
        },
        {
          "name": "wow.schedule.ScheduleSet",
          "revision": 1,
          "body": {
            "key": "at-check",
            "rule": {"type": "at", "epochMillis": 1760950890000},
            "target": {"type": {"context": "shop", "name": "order"}, "tenantId": "t1", "id": "ord-1"},
            "commandType": "shop.order.Verify",
            "command": {"check": true}
          }
        }
      ]
    }
"""

private const val EXPECTED_MINIMAL_EVENT_QUERY_10_0_0 = """
    {
      "tenantId": "t1",
      "aggregateId": "ord-min",
      "version": 1,
      "commandId": "cmd-min-1",
      "requestId": "req-min-1",
      "commandType": "shop.order.Audit",
      "commitTime": 1760950803000,
      "ownerId": null,
      "spaceId": null,
      "access": null,
      "operator": null,
      "events": [
        {
          "name": "shop.order.Audited",
          "revision": 1,
          "body": {"bigNumber": 9007199254740993, "flag": true, "nothing": null, "items": ["a", "b"]}
        }
      ]
    }
"""

private val EXPECTED_LONG_ID_EVENT_QUERY_10_0_0 = """
    {
      "tenantId": "${"t".repeat(64)}",
      "aggregateId": "id-${"a".repeat(480)}",
      "version": 1,
      "commandId": "cmd-long-1",
      "requestId": "req-long-1",
      "commandType": "shop.order.Place",
      "commitTime": 1760950804000,
      "ownerId": "u-owner",
      "spaceId": "sp-1",
      "access": {"owner": "u-owner", "space": "sp-1", "region": "us"},
      "operator": {"id": "u-first", "tenantId": "t1", "actedElsewhere": false},
      "events": [{"name": "shop.order.Placed", "revision": 1, "body": {"item": "Bounded", "amount": 5.00}}]
    }
"""
