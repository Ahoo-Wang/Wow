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

package me.ahoo.wow.clickhouse.sink

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.query.ClickHouseDatasetSources
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetSource
import me.ahoo.wow.query.dataset.QueryDatasetSource.Masked
import me.ahoo.wow.query.dataset.QueryDatasetSource.Opaque
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/**
 * A flat column follows its property alone: every top-level scalar of the state has one, the same however the schema
 * spells its type or its object, under a name no other property and no access attribute changes; and what the state
 * protects is protected in the column whatever the spelling.
 */
class FlatColumnSpellingsTest {
    private val scalars = linkedMapOf<String, Any?>(
        "status" to mapOf("type" to "string", "enum" to listOf("OPEN", "CLOSED")),
        "note" to mapOf("type" to listOf("string", "null")),
        "count" to mapOf("type" to "integer", "format" to "int32"),
        "total" to mapOf("type" to "number", "format" to "decimal", "x-wow-decimal" to mapOf("scale" to 2)),
        "supply" to mapOf("type" to "integer", "format" to "bigint"),
        "rate" to mapOf("type" to "number"),
        "open" to mapOf("type" to "boolean"),
        "version" to mapOf("type" to "integer", "format" to "int32"),
    )

    /** A write-only value of each type, and a sensitive one: what no column may hold without its mark. */
    private val protected = linkedMapOf<String, Any?>(
        "pin" to mapOf("type" to "integer", "format" to "int32", "writeOnly" to true),
        "code" to mapOf("type" to "string", "writeOnly" to true),
        "version" to mapOf("type" to "integer", "writeOnly" to true),
        "phone" to mapOf(
            "type" to "string",
            "x-wow-sensitive" to mapOf("level" to "display"),
            "x-wow-mask" to mapOf("keepPrefix" to 3, "keepSuffix" to 4),
        ),
        "note" to mapOf("type" to "string"),
    )

    private fun tables(manifest: Manifest) = SinkTables(manifest, ClickHouseSinkOptions(DATABASE))

    private fun columnsOf(manifest: Manifest): List<FlatColumn> =
        tables(manifest).schemaOf(StateSpellings.WALLET).flatColumns

    private fun namesOf(vararg properties: String, access: List<AccessAttributeManifest> = emptyList()) = columnsOf(
        StateSpellings.manifestOf(StateSpellings.objectOf(properties.associateWith { STRING }), access = access),
    ).associate { it.property to it.name }

    private fun catalogOf(manifest: Manifest, role: String): Set<CatalogSensitive> = tables(manifest)
        .let { it.catalogOf(it.schemaOf(StateSpellings.WALLET)) }.single { it.role == role }.sensitive.toSet()

    private fun sourceOf(manifest: Manifest, table: String): Map<String, QueryDatasetSource.Column> = checkNotNull(
        ClickHouseDatasetSources(manifest, DATABASE).sourceOf(
            QueryDataset.of(DatasetName.of(StateSpellings.WALLET.context, StateSpellings.WALLET.name)) {
                tenant("tenant_id")
                storage(WowJson.mapper.createObjectNode().put("table", table))
                field("tenant_id") {}
            },
        ),
    ).columns

    @TestFactory
    fun `each spelling of a state should give the columns its inline form gets`(): List<DynamicTest> {
        val inline = columnsOf(StateSpellings.inline(scalars))
        inline.map { it.property }.assert().containsExactlyElementsOf(scalars.keys)
        return StateSpellings.of(scalars).map { (spelling, manifest) ->
            DynamicTest.dynamicTest(spelling) { columnsOf(manifest).assert().isEqualTo(inline) }
        }
    }

    @TestFactory
    fun `each spelling of a state should mark what it protects as its inline form does`(): List<DynamicTest> {
        val inline = StateSpellings.inline(protected)
        val flat = mapOf(
            "pin" to writeOnly("pin"),
            "code" to writeOnly("code"),
            "state_version" to writeOnly("version"),
            "phone" to Masked.of("state.phone", SensitivityLevel.DISPLAY, QueryMask.Keep.of(prefix = 3, suffix = 4)),
        )
        sourceOf(inline, "shop__wallet__state_flat").assert().isEqualTo(flat)
        return StateSpellings.of(protected).map { (spelling, manifest) ->
            DynamicTest.dynamicTest(spelling) {
                sourceOf(manifest, "shop__wallet__state_flat").assert().isEqualTo(flat)
                sourceOf(manifest, "shop__wallet__state").assert().isEqualTo(sourceOf(inline, "shop__wallet__state"))
                listOf(CatalogEntries.STATE_FLAT, CatalogEntries.STATE).forEach { role ->
                    catalogOf(manifest, role).assert().describedAs(role).isEqualTo(catalogOf(inline, role))
                }
            }
        }
    }

    @Test
    fun `a nullable reference to a scalar should be that scalar, nullable`() {
        val manifest = StateSpellings.manifestOf(
            StateSpellings.objectOf(
                linkedMapOf(
                    "status" to StateSpellings.nullableReference("Status"),
                    "total" to StateSpellings.nullableReference("Total"),
                    "pin" to StateSpellings.nullableReference("Pin"),
                ),
            ),
            mapOf(
                "Status" to scalars["status"],
                "Total" to scalars["total"],
                "Pin" to protected["pin"],
            ),
        )
        columnsOf(manifest).assert().containsExactly(
            FlatColumn("status", "Nullable(String)", "JSONExtract(state, 'status', 'Nullable(String)')"),
            FlatColumn("total", "Nullable(Decimal(76, 38))", "toDecimal256OrNull(state_numbers['total'], 38)"),
            FlatColumn("pin", "Nullable(Int64)", "JSONExtract(state, 'pin', 'Nullable(Int64)')", writeOnly = true),
        )
        sourceOf(manifest, "shop__wallet__state_flat").assert().isEqualTo(mapOf("pin" to writeOnly("pin")))
    }

    @Test
    fun `a write-only property should be marked in its column whatever its name holds`() {
        // A name with a dot is no path of a query, and a column all the same.
        val manifest = StateSpellings.inline(linkedMapOf("card.cvv" to protected["code"], "note" to STRING))
        columnsOf(manifest).map { it.name }.assert().containsExactly("card.cvv", "note")
        listOf(CatalogEntries.STATE_FLAT, CatalogEntries.STATE).forEach { role ->
            catalogOf(manifest, role).assert().describedAs(role).contains(CatalogSensitive("card.cvv", "confidential"))
        }
        sourceOf(manifest, "shop__wallet__state_flat").assert().isEqualTo(mapOf("card.cvv" to writeOnly("card.cvv")))
    }

    @Test
    fun `state_numbers should be protected by each top-level value's mark, whatever its name holds`() {
        val card = StateSpellings.objectOf(mapOf("number" to protected["pin"]))
        fun numbersOf(manifest: Manifest) = listOf("shop__wallet__state", "shop__wallet__state_events").map { table ->
            sourceOf(manifest, table)["state_numbers"]
        }
        // A number below the top level is not among them.
        val nested = StateSpellings.inline(linkedMapOf("card" to card))
        numbersOf(nested).assert().containsOnlyNulls()
        val dotted = StateSpellings.inline(linkedMapOf("card" to card, "card.pin" to protected["pin"]))
        numbersOf(dotted).assert().containsOnly(Opaque.of(listOf("state.card.pin")))
        listOf(CatalogEntries.STATE, CatalogEntries.STATE_EVENTS).forEach { role ->
            val whole = CatalogSensitive("state_numbers", "confidential")
            catalogOf(nested, role).assert().describedAs(role).doesNotContain(whole)
            catalogOf(dotted, role).assert().describedAs(role).contains(whole)
        }
    }

    @Test
    fun `a mark on the state or on a part of it should hold for each of its columns`() {
        val secrets = StateSpellings.objectOf(linkedMapOf("pin" to INTEGER, "code" to STRING))
        val display = mapOf("x-wow-sensitive" to mapOf("level" to "display"))
        val cvv = "cvv" to mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))
        fun flatOf(state: Map<String, Any?>, defs: Map<String, Any?> = emptyMap()) =
            sourceOf(StateSpellings.manifestOf(state, defs), "shop__wallet__state_flat")
        val written = mapOf("pin" to writeOnly("pin"), "code" to writeOnly("code"))
        flatOf(secrets + ("writeOnly" to true)).assert().isEqualTo(written)
        // Of a part's mark `wow_catalog` knows the state alone, so the column beside the part is held to it too.
        flatOf(
            StateSpellings.objectOf(mapOf("note" to STRING)) + ("allOf" to listOf(Manifest.refSchema("Secrets"))),
            mapOf("Secrets" to secrets + ("writeOnly" to true)),
        ).assert().isEqualTo(written + ("note" to writeOnly("note")))
        // A property's own mark stays where it is the higher one.
        flatOf(StateSpellings.objectOf(linkedMapOf("note" to STRING, cvv)) + display).assert().isEqualTo(
            mapOf(
                "note" to Masked.of("state.note", SensitivityLevel.DISPLAY),
                "cvv" to Masked.of("state.cvv", SensitivityLevel.CONFIDENTIAL),
            ),
        )
    }

    @Test
    fun `a view's audience and kind, enumerations its module uses twice, should be columns`() {
        val manifest = StateSpellings.manifestOf(
            StateSpellings.objectOf(
                linkedMapOf(
                    "audience" to Manifest.refSchema("view-store.ViewAudience"),
                    "kind" to Manifest.refSchema("view-store.ViewKind"),
                    "name" to STRING,
                ),
            ),
            mapOf(
                "view-store.ViewAudience" to mapOf("type" to "string", "enum" to listOf("personal", "shared")),
                "view-store.ViewKind" to mapOf("type" to "string", "enum" to listOf("record", "analysis")),
            ),
        )
        columnsOf(manifest).map { it.name to it.type }.assert()
            .containsExactly("audience" to "String", "kind" to "String", "name" to "String")
    }

    @Test
    fun `a property's column should keep its name whatever stands beside it`() {
        val properties = listOf(
            "id", "version", "state", "access", "numbers", "note", "access_region", "wow_note", "replacing_order",
        ).flatMap { listOf(it, "state_$it", "state_state_$it") }
        val region = AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING)
        val alone = properties.associateWith { namesOf(it).getValue(it) }
        // No two of them share a name, so all of them may stand side by side.
        alone.values.assert().doesNotHaveDuplicates()
        namesOf(*properties.toTypedArray()).assert().isEqualTo(alone)
        namesOf(*properties.reversed().toTypedArray()).assert().isEqualTo(alone)
        namesOf(*properties.toTypedArray(), access = listOf(region)).assert().isEqualTo(alone)
    }

    @Test
    fun `a property should take the prefix exactly where its name is Wow's`() {
        val expected = mapOf(
            "note" to "note",
            "state_note" to "state_note",
            // A stored column of `_state`, or one Wow computes on it.
            "version" to "state_version",
            "state_version" to "state_state_version",
            "state" to "state_state",
            "replacing_order" to "state_replacing_order",
            // A name of Wow's own, taken or not: an access attribute's, and a column a later version adds.
            "access_region" to "state_access_region",
            "state_access_region" to "state_state_access_region",
            "wow_note" to "state_wow_note",
            "accessible" to "accessible",
            "wow" to "wow",
        )
        namesOf(*expected.keys.toTypedArray()).assert().isEqualTo(expected)
    }

    private companion object {
        const val DATABASE = "wow"
        val STRING = mapOf("type" to "string")
        val INTEGER = mapOf("type" to "integer")

        /** The column that holds the write-only [property]: masked whole, and known as write-only. */
        fun writeOnly(property: String) =
            Masked("state.$property", SensitivityLevel.CONFIDENTIAL, QueryMask.FULL, writeOnly = true)
    }
}
