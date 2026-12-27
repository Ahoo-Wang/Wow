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

@file:OptIn(InternalWowApi::class, WowSpi::class)

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.annotation.SensitivityLevel.CONFIDENTIAL
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.MaskRule
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A catalog publication whose protection this node cannot read is refused, never served with less of it (#9820): its
 * access source, its tenant column and `tenantless`, a field's sensitivity, and any member it does not know of them.
 */
class PublicationCodecRefusalTest {
    private val source = PublicationAccessSource(
        alias = "o",
        context = "ordering",
        aggregate = "order",
        role = "PRIMARY",
        accessColumnPrefix = "__access_o_",
        rawAccessColumn = "__access_o__raw",
    )

    private fun descriptor(
        scope: PublicationScope = PublicationScope(tenant = "tenant_id"),
        sources: List<PublicationAccessSource> = listOf(source),
        sensitivity: PublicationSensitivity? = null,
    ) = Publication(
        name = "analytics.orders",
        context = "analytics",
        dataset = "orders",
        schema = PublicationSchema(
            mapOf(
                "tenant_id" to PublicationField(types = listOf("string")),
                "phone" to PublicationField(types = listOf("string"), sensitive = sensitivity),
            ),
        ),
        scope = scope,
        storage = PublicationStorage("clickhouse", "wow_datasets.orders"),
        accessSources = sources,
    )

    private fun ruleOf(sensitivity: PublicationSensitivity) =
        toQueryDataset(descriptor(sensitivity = sensitivity))
            .declaration.fields.getValue(QueryField("phone")).maskRule

    private fun refusal(descriptor: Publication): String {
        val withheld = PublicationCodec.decode(descriptor) as DecodedPublication.Withheld
        withheld.protection.assert().isTrue()
        return withheld.reason
    }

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
        toQueryDataset(descriptor(sources = listOf(source.copy(policyMode = "delegated"))))
            .scope.accessSources.single().accessRule.assert().isNull()
    }

    @Test
    fun `a scope whose tenant column and tenantless disagree is refused`() {
        refusal(descriptor(scope = PublicationScope())).assert().contains("names none and is not tenantless")
        refusal(
            descriptor(scope = PublicationScope(tenant = " "))
        ).assert().contains("names none and is not tenantless")
        refusal(descriptor(scope = PublicationScope(tenant = "tenant_id", tenantless = true)))
            .assert().contains("names one and is tenantless")
        toQueryDataset(descriptor(scope = PublicationScope(tenantless = true)))
            .scope.tenantless.assert().isTrue()
        // A blank name is none.
        toQueryDataset(
            descriptor(scope = PublicationScope(" ", owner = " ", space = "", tenantless = true))
        )
            .scope.fields.assert().isEmpty()
    }

    @Test
    fun `a rule, a scope's column, a key or a mask this node cannot apply is refused for the protection`() {
        val declarative = source.copy(policyMode = "declarative", policyRule = """{"type":"new-in-10.9"}""")
        refusal(descriptor(sources = listOf(declarative))).assert().contains("new-in-10.9")
        refusal(descriptor(sources = listOf(source, source))).assert().contains("unique aliases")
        val undeclaredOwner = PublicationScope(tenant = "tenant_id", owner = "owner_id")
        refusal(descriptor(scope = undeclaredOwner)).assert().contains("[owner_id]")
        refusal(descriptor(sensitivity = PublicationSensitivity("display", keepPrefix = -1))).assert().isNotBlank()
        val marked = descriptor(sensitivity = PublicationSensitivity("display"))
        listOf(marked.copy(identity = "phone"), marked.copy(eventTime = "phone"), marked.copy(identity = "phone.area"))
            .forEach { refusal(it).assert().contains("is sensitive") }
    }

    @Test
    fun `a publication this node cannot read for another reason is refused as such`() {
        val undeclared = descriptor().copy(identity = "undeclared")
        (PublicationCodec.decode(undeclared) as DecodedPublication.Withheld).protection.assert().isFalse()
        assertThrows<IllegalArgumentException> { toQueryDataset(undeclared) }
    }

    @Test
    fun `the unavailable dataset of a publication should hold its name and its storage alone`() {
        val publication = descriptor().copy(title = "Orders")
        val dataset = PublicationCodec.unavailable(publication.datasetName, publication.storage, "why")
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
        (ruleOf(PublicationSensitivity(level = "sealed")) as DeclarationValue.Set<MaskRule>).value.level.assert()
            .isEqualTo(CONFIDENTIAL)
    }

    @Test
    fun `a sensitive block without a level is refused as unreadable protection`() {
        listOf(
            PublicationSensitivity(level = null),
            PublicationSensitivity(level = ""),
            PublicationSensitivity(level = "   "),
            PublicationSensitivity(level = null, keepSuffix = 4),
            PublicationSensitivity(),
        ).forEach { bad ->
            refusal(descriptor(sensitivity = bad)).assert().contains("non-blank sensitivity level")
        }
        val rawEmpty = """
            {
              "name":"analytics.orders","context":"analytics","dataset":"orders",
              "schema":{"fields":{"tenant_id":{"types":["string"]},"phone":{"types":["string"],"sensitive":{}}}},
              "scope":{"tenant":"tenant_id"},
              "storage":{"backend":"clickhouse","table":"wow_datasets.orders"}
            }
        """.trimIndent()
        (decodeJson(rawEmpty) as DecodedPublication.Withheld).protection.assert().isTrue()
        // An absent or null sensitive block stays unprotected.
        (
            toQueryDataset(descriptor(sensitivity = null))
                .declaration.fields.getValue(QueryField("phone")).maskRule is DeclarationValue.Set<*>
            ).assert().isFalse()
    }

    @Test
    fun `sensitivity declared on nested array items is refused as unreadable protection`() {
        val oneLevel = descriptor().copy(
            schema = PublicationSchema(
                mapOf(
                    "tenant_id" to PublicationField(types = listOf("string")),
                    "phones" to PublicationField(
                        kind = "array",
                        items = PublicationField(
                            types = listOf("string"),
                            sensitive = PublicationSensitivity("confidential"),
                        ),
                    ),
                ),
            ),
        )
        val twoLevels = descriptor().copy(
            schema = PublicationSchema(
                mapOf(
                    "tenant_id" to PublicationField(types = listOf("string")),
                    "matrix" to PublicationField(
                        kind = "array",
                        items = PublicationField(
                            kind = "array",
                            items = PublicationField(
                                types = listOf("string"),
                                sensitive = PublicationSensitivity("display"),
                            ),
                        ),
                    ),
                ),
            ),
        )
        listOf(oneLevel, twoLevels).forEach { refusal(it).assert().contains("on array items") }
    }

    @Test
    fun `redact combined with a non-zero keep length is refused as unreadable protection`() {
        listOf(
            PublicationSensitivity("confidential", keepPrefix = 2, redact = true),
            PublicationSensitivity("confidential", keepSuffix = 4, redact = true),
            PublicationSensitivity("confidential", keepPrefix = -1, redact = true),
        ).forEach { invalid -> refusal(descriptor(sensitivity = invalid)) }
    }

    @Test
    fun `a dataset file and a publication declare the same mask`() {
        fun fileRule(sensitive: String) = QueryDataset.parse(
            DatasetName.of("hr", "payroll"),
            """
            {
              "identity":"id","scope":{"tenant":"tenant_id"},"storage":{"table":"t"},"lineage":"none",
              "fields":{
                "id":{"types":["string"],"nullable":false},
                "tenant_id":{"types":["string"],"nullable":false},
                "s":{"types":["string"],"sensitive":$sensitive}
              }
            }
            """.trimIndent(),
        ).declaration.fields.getValue(QueryField("s")).maskRule

        ruleOf(PublicationSensitivity("display", keepPrefix = 1, keepSuffix = 2))
            .assert().isEqualTo(fileRule("""{"level":"display","keepPrefix":1,"keepSuffix":2}"""))
        ruleOf(PublicationSensitivity("confidential", redact = true))
            .assert().isEqualTo(fileRule("""{"level":"confidential","redact":true}"""))
    }

    @Test
    fun `a publication whose identity or scope key is masked by LEFT MASK_COLUMNS is withheld without protection flag`() {
        fun leftSource(mode: String, role: String = "LEFT", dependent: List<String>) = PublicationAccessSource(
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
            val decoded = PublicationCodec.decode(masked) as DecodedPublication.Withheld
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
            (PublicationCodec.decode(allowed) is DecodedPublication.Servable).assert().isTrue()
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
            """.trimIndent()
            val withheld = decodeJson(raw) as DecodedPublication.Withheld
            withheld.protection.assert().describedAs(fieldJson).isTrue()
            withheld.reason.assert().contains(expectedKey).doesNotContain(marker)
        }

        // What keeps the unknown members adds none of its own to the wire.
        val clean = WowJson.mapper.writeValueAsString(
            descriptor(sensitivity = PublicationSensitivity("confidential")),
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
        val validDecoded = decodeJson(rawDoc(sources = "[{$validSource}]"))
        (validDecoded is DecodedPublication.Servable).assert().isTrue()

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
            val withheld = decodeJson(raw) as DecodedPublication.Withheld
            withheld.protection.assert().describedAs(raw).isTrue()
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
        """.trimIndent()
        (decodeJson(rollingUpgrade) is DecodedPublication.Servable).assert().isTrue()

        val mapper = WowJson.mapper
        val pairs = listOf(
            mapper.readValue("""{"types":["string"]}""", PublicationField::class.java) to
                mapper.readValue("""{"types":["string"],"extra":1}""", PublicationField::class.java),
            mapper.readValue("""{"level":"display"}""", PublicationSensitivity::class.java) to
                mapper.readValue("""{"level":"display","extra":1}""", PublicationSensitivity::class.java),
            mapper.readValue("""{"tenant":"t"}""", PublicationScope::class.java) to
                mapper.readValue("""{"tenant":"t","extra":1}""", PublicationScope::class.java),
            mapper.readValue("""{"alias":"o"}""", PublicationAccessSource::class.java) to
                mapper.readValue("""{"alias":"o","extra":1}""", PublicationAccessSource::class.java),
        )
        pairs.forEach { (plain, extra) ->
            (plain == extra).assert().isFalse()
            (plain.hashCode() != extra.hashCode()).assert().isTrue()
        }
    }

    @Test
    fun `unknown non-null members on top-level Publication, PublicationSchema, PublicationStorage, and PublicationSemantic are withheld`() {
        val marker = "SECRET-VALUE-42"
        val protectionCases = listOf(
            "rowPolicy" to """
                {"name":"analytics.orders","context":"analytics","dataset":"orders",
                 "schema":{"fields":{"tenant_id":{"types":["string"]}}},
                 "scope":{"tenant":"tenant_id"},
                 "storage":{"backend":"clickhouse","table":"wow_datasets.orders"},
                 "rowPolicy":"$marker"}
            """.trimIndent(),
            "futureSchemaGuard" to """
                {"name":"analytics.orders","context":"analytics","dataset":"orders",
                 "schema":{"fields":{"tenant_id":{"types":["string"]}},"futureSchemaGuard":"$marker"},
                 "scope":{"tenant":"tenant_id"},
                 "storage":{"backend":"clickhouse","table":"wow_datasets.orders"}}
            """.trimIndent(),
            "encryption" to """
                {"name":"analytics.orders","context":"analytics","dataset":"orders",
                 "schema":{"fields":{"tenant_id":{"types":["string"]}}},
                 "scope":{"tenant":"tenant_id"},
                 "storage":{"backend":"clickhouse","table":"wow_datasets.orders","encryption":"$marker"}}
            """.trimIndent(),
        )
        protectionCases.forEach { (key, raw) ->
            val withheld = decodeJson(raw) as DecodedPublication.Withheld
            withheld.protection.assert().describedAs(key).isTrue()
            withheld.reason.assert().contains(key).doesNotContain(marker)
        }
        val semantic = """"semantic":{"type":"TEMPORAL_DATE","futureSemantic":"$marker"}"""
        listOf(
            """{"types":["string"],$semantic}""",
            """{"kind":"array","items":{"types":["string"],$semantic}}""",
            """{"kind":"array","items":{"kind":"array","items":{"types":["string"],$semantic}}}""",
        ).forEach { field ->
            val semanticRaw = """
                {"name":"analytics.orders","context":"analytics","dataset":"orders",
                 "schema":{"fields":{"tenant_id":{"types":["string"]},"created_on":$field}},
                 "scope":{"tenant":"tenant_id"},
                 "storage":{"backend":"clickhouse","table":"wow_datasets.orders"}}
            """.trimIndent()
            val withheld = decodeJson(semanticRaw) as DecodedPublication.Withheld
            withheld.protection.assert().describedAs(field).isTrue()
            withheld.reason.assert().describedAs(field)
                .contains("[TEMPORAL_DATE]", "futureSemantic").doesNotContain(marker)
        }
    }
}
