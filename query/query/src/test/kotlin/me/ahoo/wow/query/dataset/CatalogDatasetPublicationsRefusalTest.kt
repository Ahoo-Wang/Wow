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

@file:OptIn(InternalWowApi::class)

package me.ahoo.wow.query.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.annotation.SensitivityLevel.CONFIDENTIAL
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.AccessSource
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Descriptor
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Field
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Scope
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Sensitivity
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.UnreadableProtectionException
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.MaskRule
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A catalog publication whose protection this node cannot read is refused, never served with less of it (#9820): its
 * access source, its tenant column and `tenantless`, a field's sensitivity level.
 */
class CatalogDatasetPublicationsRefusalTest {
    private val source = AccessSource(
        alias = "o",
        context = "ordering",
        aggregate = "order",
        role = "PRIMARY",
        accessColumnPrefix = "__access_o_",
        rawAccessColumn = "__access_o__raw",
    )

    private fun descriptor(
        scope: Scope = Scope(tenant = "tenant_id"),
        sources: List<AccessSource> = listOf(source),
        sensitivity: Sensitivity? = null,
    ) = Descriptor(
        name = "analytics.orders",
        context = "analytics",
        dataset = "orders",
        schema = CatalogDatasetPublications.Schema(
            mapOf(
                "tenant_id" to Field(types = listOf("string")),
                "phone" to Field(types = listOf("string"), sensitive = sensitivity),
            ),
        ),
        scope = scope,
        storage = CatalogDatasetPublications.Storage("clickhouse", "wow_datasets.orders"),
        accessSources = sources,
    )

    private fun ruleOf(sensitivity: Sensitivity) =
        CatalogDatasetPublications.toQueryDataset(descriptor(sensitivity = sensitivity))
            .declaration.fields.getValue(QueryField("phone")).maskRule

    private fun refusal(descriptor: Descriptor): String =
        assertThrows<UnreadableProtectionException> { CatalogDatasetPublications.toQueryDataset(descriptor) }.message!!

    @Test
    fun `an access source without its alias, context or aggregate is refused, not dropped`() {
        listOf(source.copy(alias = ""), source.copy(context = " "), source.copy(aggregate = "")).forEach {
            refusal(descriptor(sources = listOf(it))).assert().contains("no alias, context or aggregate")
        }
    }

    @Test
    fun `an access source with a policy this node cannot apply is refused`() {
        listOf(
            source.copy(policyMode = "declarative"),
            source.copy(policyMode = "delegated", policyRule = """{"type":"allow"}"""),
            source.copy(policyMode = "", policyRule = """{"type":"allow"}"""),
            source.copy(policyMode = "scripted"),
        ).forEach {
            refusal(descriptor(sources = listOf(it))).assert().contains("Access source [o]").contains("cannot apply")
        }
        CatalogDatasetPublications.toQueryDataset(descriptor(sources = listOf(source.copy(policyMode = "delegated"))))
            .scope.accessSources.single().accessRule.assert().isNull()
    }

    @Test
    fun `a scope whose tenant column and tenantless disagree is refused`() {
        refusal(descriptor(scope = Scope())).assert().contains("names none and is not tenantless")
        refusal(descriptor(scope = Scope(tenant = " "))).assert().contains("names none and is not tenantless")
        refusal(descriptor(scope = Scope(tenant = "tenant_id", tenantless = true)))
            .assert().contains("names one and is tenantless")
        CatalogDatasetPublications.toQueryDataset(descriptor(scope = Scope(tenantless = true)))
            .scope.tenantless.assert().isTrue()
        // A blank name is none.
        CatalogDatasetPublications.toQueryDataset(
            descriptor(scope = Scope(" ", owner = " ", space = "", tenantless = true))
        )
            .scope.fields.assert().isEmpty()
    }

    @Test
    fun `a rule, a scope's column, a key or a mask this node cannot apply is refused for the protection`() {
        val declarative = source.copy(policyMode = "declarative", policyRule = """{"type":"new-in-10.9"}""")
        refusal(descriptor(sources = listOf(declarative))).assert().contains("new-in-10.9")
        refusal(descriptor(sources = listOf(source, source))).assert().contains("unique aliases")
        refusal(descriptor(scope = Scope(tenant = "tenant_id", owner = "owner_id"))).assert().contains("[owner_id]")
        refusal(descriptor(sensitivity = Sensitivity("display", keepPrefix = -1))).assert().isNotBlank()
        val marked = descriptor(sensitivity = Sensitivity("display"))
        listOf(marked.copy(identity = "phone"), marked.copy(eventTime = "phone"), marked.copy(identity = "phone.area"))
            .forEach { refusal(it).assert().contains("is sensitive") }
    }

    @Test
    fun `a publication this node cannot read for another reason is refused as such`() {
        assertThrows<IllegalArgumentException> {
            CatalogDatasetPublications.toQueryDataset(descriptor().copy(identity = "undeclared"))
        }.assert().isNotInstanceOf(UnreadableProtectionException::class.java)
    }

    @Test
    fun `the unavailable dataset of a publication should hold its name and its storage alone`() {
        val dataset = CatalogDatasetPublications.toUnavailableDataset(descriptor().copy(title = "Orders"), "why")
        dataset.name.toString().assert().isEqualTo("analytics.orders")
        // Every caller sees it, whoever its publication's scope would show it to.
        dataset.title.assert().isNull()
        dataset.unavailable.assert().isEqualTo("why")
        dataset.backend.assert().isEqualTo("clickhouse")
        dataset.declaration.fields.keys.map { it.path }.assert().containsExactly("tenant_id", "owner_id", "space_id")
        // Whoever could see the dataset is told that it is unavailable, not that there is none.
        val scoped = Caller.of("acme", me.ahoo.wow.api.aggregate.Scope("alice", "sp-1"))
        DatasetVisibility.DEFAULT.visible(dataset, QueryCaller(scoped, QueryEntry.HTTP)).assert().isTrue()
    }

    /** A level added within 10.x protects no more than masking, so it is read as the strongest this node enforces. */
    @Test
    fun `a field of a sensitivity level this node does not know is served confidential, not unmasked`() {
        (ruleOf(Sensitivity(level = "sealed")) as DeclarationValue.Set<MaskRule>).value.level.assert()
            .isEqualTo(CONFIDENTIAL)
    }

    @Test
    fun `a sensitive block without a level is refused as unreadable protection`() {
        listOf(
            Sensitivity(level = null),
            Sensitivity(level = ""),
            Sensitivity(level = "   "),
            Sensitivity(level = null, keepSuffix = 4),
            Sensitivity(),
        ).forEach { bad ->
            val decoded = DatasetPublicationCodec.decode(descriptor(sensitivity = bad))
            val withheld = decoded as DatasetPublicationCodec.Decoded.Withheld
            withheld.protection.assert().describedAs("sensitivity=$bad").isTrue()
            (withheld.cause is UnreadableProtectionException).assert().isTrue()
        }
        val rawEmpty = """
            {
              "name":"analytics.orders","context":"analytics","dataset":"orders",
              "schema":{"fields":{"tenant_id":{"types":["string"]},"phone":{"types":["string"],"sensitive":{}}}},
              "scope":{"tenant":"tenant_id"},
              "storage":{"backend":"clickhouse","table":"wow_datasets.orders"}
            }
        """.trimIndent().toByteArray()
        val rawDecoded = DatasetPublicationCodec.decode(rawEmpty) as DatasetPublicationCodec.Decoded.Withheld
        rawDecoded.protection.assert().isTrue()
        // An absent or null sensitive block stays unprotected.
        (
            CatalogDatasetPublications.toQueryDataset(descriptor(sensitivity = null))
                .declaration.fields.getValue(QueryField("phone")).maskRule is DeclarationValue.Set<*>
            ).assert().isFalse()
    }

    @Test
    fun `sensitivity declared on nested array items is refused as unreadable protection`() {
        val oneLevel = descriptor().copy(
            schema = CatalogDatasetPublications.Schema(
                mapOf(
                    "tenant_id" to Field(types = listOf("string")),
                    "phones" to Field(
                        kind = "array",
                        items = Field(types = listOf("string"), sensitive = Sensitivity("confidential")),
                    ),
                ),
            ),
        )
        val twoLevels = descriptor().copy(
            schema = CatalogDatasetPublications.Schema(
                mapOf(
                    "tenant_id" to Field(types = listOf("string")),
                    "matrix" to Field(
                        kind = "array",
                        items = Field(
                            kind = "array",
                            items = Field(types = listOf("string"), sensitive = Sensitivity("display")),
                        ),
                    ),
                ),
            ),
        )
        listOf(oneLevel, twoLevels).forEach { nested ->
            val decoded = DatasetPublicationCodec.decode(nested) as DatasetPublicationCodec.Decoded.Withheld
            decoded.protection.assert().isTrue()
            (decoded.cause is UnreadableProtectionException).assert().isTrue()
        }
    }

    @Test
    fun `redact combined with a non-zero keep length is refused as unreadable protection`() {
        listOf(
            Sensitivity("confidential", keepPrefix = 2, redact = true),
            Sensitivity("confidential", keepSuffix = 4, redact = true),
            Sensitivity("confidential", keepPrefix = -1, redact = true),
        ).forEach { invalid ->
            val decoded = DatasetPublicationCodec.decode(descriptor(sensitivity = invalid))
            val withheld = decoded as DatasetPublicationCodec.Decoded.Withheld
            withheld.protection.assert().describedAs("sensitivity=$invalid").isTrue()
            (withheld.cause is UnreadableProtectionException).assert().isTrue()
        }
    }

    @Test
    fun `a publication whose identity or scope key is masked by LEFT MASK_COLUMNS is withheld without protection flag`() {
        fun leftSource(mode: String, role: String = "LEFT", dependent: List<String>) = AccessSource(
            alias = "pay",
            context = "pay",
            aggregate = "payment",
            role = role,
            accessMode = mode,
            accessColumnPrefix = "__access_pay_",
            rawAccessColumn = "__access_pay__raw",
            dependentColumns = dependent,
        )

        listOf(
            descriptor(sources = listOf(source, leftSource("MASK_COLUMNS", dependent = listOf("phone"))))
                .copy(identity = "phone"),
            descriptor(sources = listOf(source, leftSource("MASK_COLUMNS", dependent = listOf("tenant_id")))),
        ).forEach { masked ->
            val decoded = DatasetPublicationCodec.decode(masked) as DatasetPublicationCodec.Decoded.Withheld
            decoded.protection.assert().isFalse()
            decoded.reason.assert().contains("MASK_COLUMNS").contains("[pay]")
        }

        listOf(
            descriptor(sources = listOf(source, leftSource("RESTRICT", dependent = listOf("phone"))))
                .copy(identity = "phone"),
            descriptor(sources = listOf(source, leftSource("REFERENCE_ONLY", dependent = listOf("phone"))))
                .copy(identity = "phone"),
            descriptor(sources = listOf(source, leftSource("RESTRICT", role = "INNER", dependent = listOf("phone"))))
                .copy(identity = "phone"),
            descriptor(sources = listOf(source, leftSource("MASK_COLUMNS", dependent = listOf("phone")))),
        ).forEach { allowed ->
            (DatasetPublicationCodec.decode(allowed) is DatasetPublicationCodec.Decoded.Servable).assert().isTrue()
        }
    }

    @Test
    fun `unknown properties on Field, nested array items, or Sensitivity are withheld as unreadable protection`() {
        val marker = "VALUE-MARKER-9912"
        val cases = listOf(
            "properties" to """"phone":{"kind":"object","properties":{"raw":{"types":["string"],"note":"$marker"}}}""",
            "values" to """"phone":{"kind":"map","values":{"types":["string"],"note":"$marker"}}""",
            "additionalProperties" to """"phone":{"types":["string"],"additionalProperties":"$marker"}""",
            "anyOf" to """"phone":{"anyOf":[{"types":["string"],"note":"$marker"}]}""",
            "Sensitive" to """"phone":{"types":["string"],"Sensitive":{"level":"confidential","note":"$marker"}}""",
            "properties" to
                """"phones":{"kind":"array","items":{"kind":"object","properties":{"raw":{"note":"$marker"}}}}""",
            "strategy" to
                """"phone":{"types":["string"],"sensitive":{"level":"confidential","strategy":"$marker"}}""",
        )
        cases.forEach { (expectedKey, fieldJson) ->
            val raw = """
                {
                  "name":"analytics.orders","context":"analytics","dataset":"orders",
                  "schema":{"fields":{"tenant_id":{"types":["string"]},$fieldJson}},
                  "scope":{"tenant":"tenant_id"},
                  "storage":{"backend":"clickhouse","table":"wow_datasets.orders"}
                }
            """.trimIndent().toByteArray()
            val withheld = DatasetPublicationCodec.decode(raw) as DatasetPublicationCodec.Decoded.Withheld
            withheld.protection.assert().describedAs(fieldJson).isTrue()
            (withheld.cause is UnreadableProtectionException).assert().isTrue()
            withheld.reason.assert().contains(expectedKey).doesNotContain(marker)
        }

        // Standard DTOs serialize without emitting synthetic capture wrapper keys.
        val clean = me.ahoo.wow.spi.json.WowJson.mapper.writeValueAsString(
            descriptor(sensitivity = Sensitivity("confidential")),
        )
        clean.assert().doesNotContain("unknownProperties").doesNotContain("unknownEntries").doesNotContain("captured")
    }

    @Test
    fun `literal unknownProperties key cannot clear captured unknown members and unknown Scope or AccessSource keys withhold`() {
        fun rawDoc(
            fields: String = """"tenant_id":{"types":["string"]}""",
            scope: String = """{"tenant":"tenant_id"}""",
            sources: String = "[]",
        ) = """
            {"name":"analytics.orders","context":"analytics","dataset":"orders",
             "schema":{"fields":{$fields}},"scope":$scope,
             "storage":{"backend":"clickhouse","table":"wow_datasets.orders"},"accessSources":$sources}
        """.trimIndent()

        val validSource = """"alias":"o","context":"ordering","aggregate":"order","role":"PRIMARY",""" +
            """"accessColumnPrefix":"__access_o_","rawAccessColumn":"__access_o__raw""""
        val validDecoded = DatasetPublicationCodec.decode(rawDoc(sources = "[{$validSource}]").toByteArray())
        (validDecoded is DatasetPublicationCodec.Decoded.Servable).assert().isTrue()

        val cases = listOf(
            "Sensitive" to rawDoc(
                """"tenant_id":{"types":["string"]},""" +
                    """"phone":{"types":["string"],"Sensitive":{"level":"confidential"},"unknownProperties":{}}""",
            ),
            "strategy" to rawDoc(
                """"tenant_id":{"types":["string"]},""" +
                    """"phone":{"types":["string"],"sensitive":{"level":"display","keepPrefix":3,""" +
                    """"strategy":"x","unknownProperties":{}}}""",
            ),
            "unknownProperties" to rawDoc(
                """"tenant_id":{"types":["string"]},"phone":{"types":["string"],"unknownProperties":{"types":5}}""",
            ),
            "Owner" to rawDoc(scope = """{"tenant":"tenant_id","Owner":"owner_id"}"""),
            "ruleVersion" to rawDoc(sources = """[{$validSource,"ruleVersion":2}]"""),
        )
        cases.forEach { (expectedKey, raw) ->
            val decoded = DatasetPublicationCodec.decode(raw.toByteArray())
            val withheld = decoded as DatasetPublicationCodec.Decoded.Withheld
            withheld.protection.assert().describedAs(raw).isTrue()
            (withheld.cause is UnreadableProtectionException).assert().isTrue()
            withheld.reason.assert().contains(expectedKey)
        }
    }

    @Test
    fun `rolling upgrade null unknown members are accepted and UnknownAware equality distinguishes extras`() {
        val rollingUpgrade = """
            {
              "name":"analytics.orders","context":"analytics","dataset":"orders",
              "schema":{"fields":{
                "tenant_id":{"types":["string"],"futureFieldProp":null},
                "phone":{"types":["string"],"sensitive":{"level":"display","futureSensitivityProp":null}}
              }},
              "scope":{"tenant":"tenant_id","futureScopeProp":null},
              "storage":{"backend":"clickhouse","table":"wow_datasets.orders"},
              "accessSources":[{
                "alias":"o","context":"ordering","aggregate":"order","role":"PRIMARY",
                "accessColumnPrefix":"__access_o_","rawAccessColumn":"__access_o__raw",
                "attributes":[{"name":"region","type":"string"}],
                "futureSourceProp":null
              }]
            }
        """.trimIndent().toByteArray()
        (DatasetPublicationCodec.decode(rollingUpgrade) is DatasetPublicationCodec.Decoded.Servable).assert().isTrue()

        val mapper = me.ahoo.wow.spi.json.WowJson.mapper
        val pairs = listOf(
            mapper.readValue("""{"types":["string"]}""", Field::class.java) to
                mapper.readValue("""{"types":["string"],"extra":1}""", Field::class.java),
            mapper.readValue("""{"level":"display"}""", Sensitivity::class.java) to
                mapper.readValue("""{"level":"display","extra":1}""", Sensitivity::class.java),
            mapper.readValue("""{"tenant":"t"}""", Scope::class.java) to
                mapper.readValue("""{"tenant":"t","extra":1}""", Scope::class.java),
            mapper.readValue("""{"alias":"o","context":"c","aggregate":"a"}""", AccessSource::class.java) to
                mapper.readValue("""{"alias":"o","context":"c","aggregate":"a","extra":1}""", AccessSource::class.java),
        )
        pairs.forEach { (plain, extra) ->
            (plain == extra).assert().isFalse()
            (plain.hashCode() != extra.hashCode()).assert().isTrue()
        }
    }
}
