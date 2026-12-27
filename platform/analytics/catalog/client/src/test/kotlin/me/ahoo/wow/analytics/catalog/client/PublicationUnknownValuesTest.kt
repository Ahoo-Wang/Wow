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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.MaskRule
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * What a node of one 10.x version does with a value a catalog of a later one writes. A change to any of these changes
 * what a node already in service shows or hides.
 */
class PublicationUnknownValuesTest {
    private fun publication(
        field: String = """{"types":["string"]}""",
        accessSource: String? = null,
        metrics: String = "",
        deduplicate: String = "NONE",
    ): Publication = WowJson.mapper.readValue(
        """{"name":"shop.orders","context":"shop","dataset":"orders","scope":{"tenantless":true},
        "schema":{"fields":{"value":$field}},"storage":{"table":"db.orders","deduplicate":"$deduplicate"},
        "accessSources":[${accessSource.orEmpty()}],"metrics":[$metrics]}""",
        Publication::class.java,
    )

    private fun accessSource(members: String = ""): String =
        """{"alias":"o","context":"shop","aggregate":"order",
        "accessColumnPrefix":"__access_o_","rawAccessColumn":"__access_o__raw"$members}"""

    private fun sourceOf(members: String = "") =
        toQueryDataset(publication(accessSource = accessSource(members))).scope.accessSources.single()

    private fun declaredValue(field: String) =
        toQueryDataset(publication(field = field)).declaration.fields.getValue(QueryField("value"))

    private fun withheld(publication: Publication) =
        PublicationCodec.decode(publication) as DecodedPublication.Withheld

    @Test
    fun `a publication of an unknown status is not read, and only a retirement removes the dataset`() {
        val orders = DatasetName.of("shop", "orders")
        val responseBody = AtomicReference(feedJson(1000L, datasetsJson = descriptorJson("orders", 1)))
        withCatalogServer(responseBody) { port ->
            val datasets = QueryDatasets()
            val subscriber = DatasetCatalogSubscriber(
                datasets,
                DatasetCatalogOptions(endpoint = "http://127.0.0.1:$port"),
                launch = testCatalogLaunch,
            )
            subscriber.sync()
            datasets[orders]!!.unavailable.assert().isNull()

            responseBody.set(feedJson(2000L, true, descriptorJson("orders", 2, status = "PARKED")))
            subscriber.sync()
            datasets[orders]!!.unavailable.assert().isEqualTo(DatasetCatalogSubscriber.UNREADABLE_PUBLICATION)

            responseBody.set(feedJson(3000L, true, descriptorJson("orders", 3, status = "RETIRED")))
            subscriber.sync()
            datasets[orders].assert().isNull()
        }
    }

    @Test
    fun `an access source takes the narrowest reading of what it does not say or this node does not know`() {
        listOf(
            sourceOf(),
            sourceOf(""","accessMode":"REDACT","ownership":"department","joinKind":"FULL","role":"AUDITOR""""),
        ).forEach {
            it.mode.assert().isEqualTo(DatasetJoinAccessMode.RESTRICT)
            it.ownership.assert().isEqualTo(Ownership.OWNER)
            it.role.assert().isEqualTo(DatasetAccessSourceRole.INNER)
        }
        sourceOf(""","joinKind":"LEFT","role":"AUDITOR"""").role.assert().isEqualTo(DatasetAccessSourceRole.LEFT)
    }

    @Test
    fun `an unknown policy mode withholds the dataset for its protection`() {
        withheld(publication(accessSource = accessSource(""","policyMode":"scripted"""")))
            .protection.assert().isTrue()
    }

    @Test
    fun `a sensitivity with no level withholds for the protection, and one of an unknown level is confidential`() {
        withheld(publication(field = """{"types":["string"],"sensitive":{}}""")).protection.assert().isTrue()
        declaredValue("""{"types":["string"],"sensitive":null}""")
            .maskRule.assert().isEqualTo(declaredValue("""{"types":["string"]}""").maskRule)
        val unknown = declaredValue("""{"types":["string"],"sensitive":{"level":"sealed"}}""").maskRule
        (unknown as DeclarationValue.Set<MaskRule>).value.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
    }

    @Test
    fun `an epoch with no unit is in milliseconds, and an unknown unit withholds the publication`() {
        val declared = declaredValue("""{"types":["integer"],"semantic":{"type":"TEMPORAL_EPOCH"}}""").semanticType
        (declared as DeclarationValue.Set).value.assert()
            .isEqualTo(semanticTypeOf { semantic(Temporal.Epoch.of(TimeUnit.MILLISECONDS)) })

        val unknown = """{"types":["integer"],"semantic":{"type":"TEMPORAL_EPOCH","timeUnit":"FORTNIGHTS"}}"""
        withheld(publication(field = unknown)).protection.assert().isFalse()
    }

    @Test
    fun `a member this node does not know is refused where it could protect, and leaves out a KPI that holds it`() {
        withheld(publication(field = """{"types":["string"],"new":1}""")).protection.assert().isTrue()
        withheld(publication(accessSource = accessSource(""","new":1"""))).protection.assert().isTrue()
        val decoded = PublicationCodec.decode(
            publication(
                field = """{"types":["decimal"]}""",
                metrics = """{"name":"rows","metric":"COUNT","new":1},""" +
                    """{"name":"spent","metric":"SUM","field":"value","semantic":{"type":"DECIMAL","scale":2,"new":1}},""" +
                    """{"name":"kept","metric":"SUM","field":"value","semantic":{"type":"DECIMAL","scale":2,"new":null}}""",
            ),
        ) as DecodedPublication.Servable
        decoded.skippedMetrics.assert().containsExactly("rows", "spent")
        decoded.dataset.metrics.map { it.name }.assert().containsExactly("kept")

        // One on a field's semantic type may change what the value means; one written null says nothing.
        fun semantic(new: String) = """{"types":["string"],"semantic":{"type":"TEMPORAL_DATE","new":$new}}"""
        listOf(semantic("1"), """{"kind":"array","items":${semantic("1")}}""").forEach { field ->
            val refused = withheld(publication(field = field))
            refused.protection.assert().describedAs(field).isTrue()
            refused.reason.assert().describedAs(field).contains("new")
        }
        declaredValue("""{"types":["string"],"new":null}""")
        declaredValue(semantic("null"))
        declaredValue("""{"kind":"array","items":${semantic("null")}}""")
    }

    @Test
    fun `a member this node does not know on the publication, its schema or its storage withholds for the protection`() {
        fun publication(value: String, at: String) = WowJson.mapper.readValue(
            """{"name":"shop.orders","context":"shop","dataset":"orders","scope":{"tenantless":true}
            ${if (at == "publication") ""","new":$value""" else ""},
            "schema":{"fields":{"value":{"types":["string"]}}${if (at == "schema") ""","new":$value""" else ""}},
            "storage":{"table":"db.orders"${if (at == "storage") ""","new":$value""" else ""}}}""",
            Publication::class.java,
        )
        listOf("publication", "schema", "storage").forEach { at ->
            val refused = withheld(publication("1", at))
            refused.protection.assert().describedAs(at).isTrue()
            refused.reason.assert().describedAs(at).contains("new")
            // Written null, it says nothing: a node goes on through a rolling upgrade of the catalog.
            PublicationCodec.decode(publication("null", at)).assert().describedAs(at)
                .isInstanceOf(DecodedPublication.Servable::class.java)
            publication("null", at).assert().isEqualTo(publication("null", ""))
            publication("1", at).hashCode().assert().isNotEqualTo(publication("null", at).hashCode())
        }
    }

    @Test
    fun `an unknown kind, value type or semantic type says nothing of a field`() {
        val declared =
            declaredValue("""{"kind":"tensor","types":["quaternion","string"],"semantic":{"type":"GEOHASH"}}""")
        val plain = declaredValue("""{"types":["string"]}""")

        declared.kind.assert().isEqualTo(plain.kind)
        declared.valueTypes.assert().isEqualTo(plain.valueTypes)
        declared.semanticType.assert().isEqualTo(plain.semanticType)
    }

    @Test
    fun `an unknown KPI is left out and the publication is served`() {
        val decoded = PublicationCodec.decode(
            publication(
                metrics = """{"name":"mid","metric":"MEDIAN","field":"value"},{"name":"rows","metric":"COUNT"}""",
            ),
        ) as DecodedPublication.Servable

        decoded.skippedMetrics.assert().containsExactly("mid")
        decoded.dataset.metrics.map { it.name }.assert().containsExactly("rows")
    }

    @Test
    fun `an unknown deduplication is passed to the storage, and none writes nothing`() {
        toQueryDataset(publication(deduplicate = "BY_VERSION"))
            .storage["deduplicate"].asString().assert().isEqualTo("BY_VERSION")
        toQueryDataset(publication()).storage.has("deduplicate").assert().isFalse()
    }
}
