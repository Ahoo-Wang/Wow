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

package me.ahoo.wow.clickhouse.query

import com.clickhouse.client.api.Client
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.query.annotation.SensitivityLevel.DISPLAY
import me.ahoo.wow.clickhouse.sink.CatalogFixtures
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetConfig
import me.ahoo.wow.query.dataset.QueryDatasetSource
import me.ahoo.wow.query.dataset.QueryDatasetSource.Masked
import me.ahoo.wow.query.dataset.QueryDatasetSource.Opaque
import me.ahoo.wow.query.dataset.QueryDatasetSources
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.store.StoreResources
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * What the Sink's tables of a Manifest hold, as the Sink describes them in `wow_catalog` (#6587): a dataset over one
 * inherits its state's protection, from the same function over the same Manifest.
 */
class ClickHouseDatasetSourcesTest {
    private val sources = ClickHouseDatasetSources(CatalogFixtures.MANIFEST, DATABASE)

    private fun over(table: String): QueryDataset = QueryDataset.of(AggregateType("crm", "rows")) {
        tenant("tenant_id")
        storage(WowJson.mapper.createObjectNode().put("table", table))
        field("tenant_id") {}
    }

    private fun columnsOf(table: String): Map<String, QueryDatasetSource.Column> =
        checkNotNull(sources.sourceOf(over(table))).columns

    @Test
    fun `a flat column should hold its state property's value, masked as the state masks it`() {
        val source = checkNotNull(sources.sourceOf(over("crm__member__state_flat")))
        source.description.assert().isEqualTo(
            "crm_db.crm__member__state_flat, the ClickHouse Sink's table of crm.member"
        )
        source.columns.assert().isEqualTo(mapOf("phone" to PHONE))
        // The table may name its database, the one the Sink writes to.
        sources.sourceOf(over("$DATABASE.crm__member__state_flat")).assert().isEqualTo(source)
        // A state that protects nothing: its flat table is known, with nothing protected.
        columnsOf("crm__store__state_flat").assert().isEmpty()
    }

    /**
     * A level this version does not know is read as confidential, the strongest it enforces, masked and never compared
     * (`SensitivityLevel`'s promise), and warned of once per value.
     */
    @Test
    fun `a flat column at a level this version does not know should be masked as confidential, warned of once`() {
        val manifest = CatalogFixtures.MANIFEST.copyWith(defs = phoneAt("later"))
        val column = checkNotNull(
            ClickHouseDatasetSources(manifest, DATABASE).sourceOf(over("crm__member__state_flat"))
        )
            .columns.getValue("phone")
        val keep = QueryMask.Keep.of(prefix = 3, suffix = 4)
        column.assert().isEqualTo(Masked.of("state.phone", SensitivityLevel.CONFIDENTIAL, keep))
        ClickHouseDatasetSources.unknownLevels.assert().contains("later")
        ClickHouseDatasetSources.levelOf("state.phone", "later").assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
    }

    @Test
    fun `a write-only property's flat column should be masked whole, and its document opaque`() {
        @Suppress("UNCHECKED_CAST")
        val state = CatalogFixtures.MANIFEST.defs.getValue("MemberState") as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        val properties = state.getValue("properties") as Map<String, Any?>
        val pin = mapOf("type" to "integer", "writeOnly" to true)
        // Write-only beside a lower level and a mask that keeps an end: masked whole, confidential, all the same.
        val shown = mapOf(
            "type" to "string",
            "writeOnly" to true,
            "x-wow-sensitive" to mapOf("level" to "display"),
            "x-wow-mask" to mapOf("keepPrefix" to 0, "keepSuffix" to 4),
        )
        val manifest = CatalogFixtures.MANIFEST.copyWith(
            defs = CatalogFixtures.MANIFEST.defs +
                ("MemberState" to state + ("properties" to properties + ("pin" to pin) + ("shown" to shown))),
        )
        val sources = ClickHouseDatasetSources(manifest, DATABASE)
        checkNotNull(sources.sourceOf(over("crm__member__state_flat"))).columns.assert().isEqualTo(
            mapOf(
                "phone" to PHONE,
                "pin" to Masked("state.pin", SensitivityLevel.CONFIDENTIAL, QueryMask.FULL, writeOnly = true),
                "shown" to Masked("state.shown", SensitivityLevel.CONFIDENTIAL, QueryMask.FULL, writeOnly = true),
            ),
        )
        (checkNotNull(sources.sourceOf(over("crm__member__state"))).columns["state"] as Opaque).paths.assert()
            .contains("state.pin")
    }

    /** The fixture's definitions, the member's phone marked at [level]. */
    @Suppress("UNCHECKED_CAST")
    private fun phoneAt(level: String): Map<String, Any?> {
        val state = CatalogFixtures.MANIFEST.defs.getValue("MemberState") as Map<String, Any?>
        val properties = state.getValue("properties") as Map<String, Any?>
        val phone = properties.getValue("phone") as Map<String, Any?> + ("x-wow-sensitive" to mapOf("level" to level))
        return CatalogFixtures.MANIFEST.defs + ("MemberState" to state + ("properties" to properties + ("phone" to phone)))
    }

    @Test
    fun `a document column with protected paths in it should be opaque, as is state_numbers`() {
        val state = columnsOf("crm__member__state")
        // The flat columns computed on _state are masked as _state_flat's.
        state["phone"].assert().isEqualTo(PHONE)
        val document = state["state"] as Opaque
        document.paths.assert().contains("state.phone", "state.address.street", "state.cards.{key}", "state.notes")
        (state["state_numbers"] as Opaque).paths.assert().containsExactlyInAnyOrder("state.phone", "state.notes")
        val history = columnsOf("crm__member__state_events")
        history.keys.assert().containsExactlyInAnyOrder("state", "state_numbers", "events")
        // A schedule's command among the events, whole (#7433).
        history["events"].assert().isEqualTo(Opaque.of(listOf("events.body.phone", "events.body.command")))
        columnsOf("crm__member__events").assert()
            .isEqualTo(mapOf("body" to Opaque.of(listOf("body.phone", "body.command"))))
        // Nothing protected in the state: no document column is opaque.
        columnsOf("crm__store__state").assert().isEmpty()

        // A top-level sensitive property named `body` on `_state` stays Masked (not confused with `_events.body`).
        @Suppress("UNCHECKED_CAST")
        val memberState = CatalogFixtures.MANIFEST.defs.getValue("MemberState") as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        val properties = memberState.getValue("properties") as Map<String, Any?>
        val bodyProp = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))
        val withBody = CatalogFixtures.MANIFEST.copyWith(
            defs = CatalogFixtures.MANIFEST.defs +
                ("MemberState" to memberState + ("properties" to properties + ("body" to bodyProp))),
        )
        val withBodyColumns = checkNotNull(
            ClickHouseDatasetSources(withBody, DATABASE).sourceOf(over("crm__member__state")),
        ).columns
        withBodyColumns["body"].assert().isEqualTo(
            Masked.of("state.body", SensitivityLevel.CONFIDENTIAL, QueryMask.FULL),
        )
    }

    @Test
    fun `each table of the Sink should hold one aggregate's rows, by their id and tenant columns, as the Sink writes them`() {
        val tables = listOf(
            "crm__member__state_flat",
            "crm__member__state",
            "crm__member__state_events",
            "crm__member__events"
        )
        tables.forEach { table ->
            val source = checkNotNull(sources.sourceOf(over(table)))
            source.aggregate.assert().describedAs(table).isEqualTo(AggregateType("crm", "member"))
            source.id.assert().describedAs(table).isEqualTo("aggregate_id")
            source.tenant.assert().describedAs(table).isEqualTo("tenant_id")
            source.declaresAccess.assert().describedAs(table).isFalse()
        }
        // An aggregate whose Manifest declares access attributes says so, whichever node hosts it.
        val declaring = CatalogFixtures.MANIFEST.copyWith(
            contexts = CatalogFixtures.MANIFEST.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map {
                        if (it.name != "member") it else it.copyWith(access = listOf(REGION))
                    },
                )
            },
        )
        tables.forEach { table ->
            checkNotNull(ClickHouseDatasetSources(declaring, DATABASE).sourceOf(over(table))).declaresAccess.assert()
                .describedAs(table).isTrue()
        }
        // The columns each of them has, as the Sink makes them.
        val sinkColumns = listOf(
            ClickHouseSinkSchema.BASE_COLUMNS,
            ClickHouseSinkSchema.EVENT_COLUMNS,
            ClickHouseSinkSchema.FLAT_SYSTEM_COLUMNS,
        )
        sinkColumns.forEach { columns -> columns.map { it.name }.assert().contains("aggregate_id", "tenant_id") }
    }

    @Test
    fun `the Sink's materialized views should read as the tables they fill`() {
        val stateView = checkNotNull(sources.sourceOf(over("crm__member__state_mv")))
        stateView.description.assert()
            .isEqualTo("crm_db.crm__member__state_mv, the ClickHouse Sink's table of crm.member")
        stateView.columns.assert().isEqualTo(columnsOf("crm__member__state"))
        stateView.aggregate.assert().isEqualTo(AggregateType("crm", "member"))
        stateView.tenant.assert().isEqualTo("tenant_id")
        columnsOf("crm__member__events_mv").assert().isEqualTo(columnsOf("crm__member__events"))
    }

    @Test
    fun `a table under a release candidate's name should be held as the table of the name it has now`() {
        listOf("state_flat", "state", "state_events", "events", "state_mv", "events_mv").forEach { suffix ->
            val now = checkNotNull(sources.sourceOf(over("crm__member__$suffix")))
            val former = checkNotNull(sources.sourceOf(over("crm_member_$suffix")))
            former.description.assert()
                .isEqualTo("crm_db.crm_member_$suffix, the ClickHouse Sink's table of crm.member")
            former.columns.assert().isEqualTo(now.columns)
            former.aggregate.assert().isEqualTo(now.aggregate)
            former.id.assert().isEqualTo(now.id)
            former.tenant.assert().isEqualTo(now.tenant)
            former.declaresAccess.assert().isEqualTo(now.declaresAccess)
        }
        columnsOf("crm_member_state_flat").assert().isEqualTo(mapOf("phone" to PHONE))
    }

    @Test
    fun `an engine over the Sink's tables should refuse a dataset file one of them contradicts`() {
        val tenantless = QueryDataset.of(AggregateType("crm", "rows")) {
            tenantless()
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "crm__member__state_flat"))
            listOf("id", "tenant_id").forEach { field(it) { types(QueryValueType.STRING) } }
        }
        val datasets = QueryDatasets(listOf(tenantless))
        assertThrows<IllegalArgumentException> {
            QueryEngine.Builder(CatalogFixtures.MANIFEST).datasets(datasets, InMemoryDatasetStorage(sources = sources))
                .build()
        }.message.assert()
            .contains(
                "declares itself tenantless, but reads crm_db.crm__member__state_flat, the ClickHouse Sink's table"
            )
    }

    @Test
    fun `a table the Sink does not write, or of another database, should be unknown`() {
        sources.sourceOf(over("crm_member_orders")).assert().isNull()
        sources.sourceOf(over("other_db.crm__member__state_flat")).assert().isNull()
        assertThrows<IllegalArgumentException> { sources.sourceOf(over("a.b.c")) }
        sources.toString().assert().startsWith("ClickHouseDatasetSources(crm_db, [")
    }

    @Test
    fun `a table name two aggregates share should be unknown`() {
        fun aggregate(context: String) = ContextManifest(
            context,
            aggregates = listOf(AggregateManifest("order", state = StateManifest("#/\$defs/State"))),
        )
        val shared = Manifest(
            contexts = listOf(aggregate("shop-a"), aggregate("shop_a")),
            defs = mapOf("State" to mapOf("type" to "object", "properties" to emptyMap<String, Any>())),
        )
        ClickHouseDatasetSources(shared, DATABASE).sourceOf(over("shop_a__order__state_flat")).assert().isNull()
    }

    @Test
    fun `a name an aggregate has now should win over the name another's table had before`() {
        // Built in code: `_b_` is no aggregate name a Manifest read from a file holds. Its former `a__b__state_flat`
        // is the name `a`.`b`'s live table has now.
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "a",
                    aggregates = listOf(
                        "b",
                        "_b_"
                    ).map { AggregateManifest(it, state = StateManifest("#/\$defs/State")) },
                ),
            ),
            defs = mapOf("State" to mapOf("type" to "object", "properties" to emptyMap<String, Any>())),
        )
        val sources = ClickHouseDatasetSources(manifest, DATABASE)
        ClickHouseSinkSchema.formerNamesOf(AggregateType("a", "_b_")).keys.assert().contains("a__b__state_flat")
        checkNotNull(sources.sourceOf(over("a__b__state_flat"))).aggregate.assert().isEqualTo(AggregateType("a", "b"))
        checkNotNull(
            sources.sourceOf(over("a___b___state_flat"))
        ).aggregate.assert().isEqualTo(AggregateType("a", "_b_"))
        // Two former names that meet, the context and the aggregate split otherwise, are unknown, as on `main`.
        val split = Manifest(
            contexts = listOf("a-b" to "c", "a" to "b-c").map { (context, aggregate) ->
                ContextManifest(
                    context,
                    aggregates = listOf(AggregateManifest(aggregate, state = StateManifest("#/\$defs/State")))
                )
            },
            defs = mapOf("State" to mapOf("type" to "object", "properties" to emptyMap<String, Any>())),
        )
        ClickHouseDatasetSources(split, DATABASE).sourceOf(over("a_b_c_state_flat")).assert().isNull()
        ClickHouseDatasetSources(split, DATABASE).sourceOf(over("a_b__c__state_flat")).assert().isNotNull()
    }

    @Test
    fun `the backend's bindings should tell the sources of the node's Manifest, or none without one`() {
        val provider = ClickHouseDatasetProvider()
        val client = Client.Builder().addEndpoint("http://127.0.0.1:1").setUsername("default").build()
        val settings = mapOf("database" to DATABASE)
        fun open(resources: Map<String, Any>, options: Map<String, String> = settings): QueryDatasetSources {
            val config = QueryDatasetConfig.of("clickhouse", options, StoreResources.of(resources))
            return provider.open(config) as QueryDatasetSources
        }
        open(mapOf("client" to client, "manifest" to CatalogFixtures.MANIFEST))
            .sourceOf(over("crm__member__state_flat"))!!.columns.assert().isEqualTo(mapOf("phone" to PHONE))
        open(mapOf("client" to client)).sourceOf(over("crm__member__state_flat")).assert().isNull()
        // Bindings over a client of their own tell them too.
        val own = open(mapOf("manifest" to CatalogFixtures.MANIFEST), settings + ("endpoint" to "http://127.0.0.1:1"))
        own.sourceOf(over("crm__member__state_flat"))!!.columns.keys.assert().containsExactly("phone")
        (own as AutoCloseable).close()
    }

    private companion object {
        val REGION = AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING)

        const val DATABASE = "crm_db"
        val PHONE = Masked.of("state.phone", DISPLAY, QueryMask.Keep.of(prefix = 3, suffix = 4))
    }
}
