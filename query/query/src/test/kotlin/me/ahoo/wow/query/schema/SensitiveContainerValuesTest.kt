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

package me.ahoo.wow.query.schema

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.QueryScope
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.admission.QueryOperation
import me.ahoo.wow.query.mask.SchemaMasker
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/**
 * A sensitive value inside maps and nested collections stays protected end to end: masked in results and rejected
 * where admission protects it, never silently left raw. 9.x inferred these rules from `@Sensitive` value classes; the
 * 10.x schema states them directly on the container's leaf values, as the Manifest does.
 */
class SensitiveContainerValuesTest {
    private val phone = MaskRule(SensitivityLevel.DISPLAY)
    private val idCard = MaskRule(SensitivityLevel.CONFIDENTIAL)

    private val root = objectFixture(
        "aggregateId" to scalarFixture(),
        "deleted" to scalarFixture(QueryValueType.BOOLEAN),
        "state" to objectFixture(
            "phoneBook" to mapFixture(string(phone)),
            "groups" to arrayFixture(arrayFixture(string(phone))),
            "listBook" to mapFixture(arrayFixture(string(phone))),
            "idBook" to mapFixture(string(idCard)),
            "items" to arrayFixture(objectFixture("id" to mapFixture(string(idCard)))),
            "cards" to arrayFixture(objectFixture("number" to string(idCard))),
            "payments" to arrayFixture(
                objectFixture(
                    "status" to scalarFixture(),
                    "qty" to scalarFixture(QueryValueType.INTEGER),
                    "card" to string(idCard),
                ),
            ),
            "nested" to arrayFixture(
                objectFixture("cards" to arrayFixture(objectFixture("number" to string(idCard)))),
            ),
            "mixedNested" to arrayFixture(
                objectFixture(
                    "label" to scalarFixture(),
                    "cards" to arrayFixture(objectFixture("number" to string(idCard))),
                ),
            ),
            "phones" to arrayFixture(objectFixture("number" to string(phone))),
            "credentials" to arrayFixture(objectFixture("number" to string(idCard), "phone" to string(phone))),
            "secretTags" to arrayFixture(string(idCard)),
            "lines" to arrayFixture(objectFixture("sku" to scalarFixture())),
        ),
    )

    private val schema = boundSchemaFixture(root)

    @Test
    fun `values in maps and nested lists are masked and purely confidential containers fold empty`() {
        val record = WowJson.mapper.readTree(
            """{"state":{"phoneBook":{"home":"123456"},"groups":[["123456"]],"listBook":{"work":["123456"]},
                "idBook":{"main":"ab12","backup":"cd34"},"items":[{"id":{"x":"ab12"}}],
                "cards":[{"number":"4111"},{"number":"4222"},{"number":"4333"}],
                "payments":[{"status":"PAID","qty":2,"card":"4111"}],
                "nested":[{"cards":[{"number":"4111"}]}],
                "mixedNested":[{"label":"primary","cards":[{"number":"4111"},{"number":"4222"}]}],
                "phones":[{"number":"13800001111"}],
                "credentials":[{"number":"4111","phone":"13800001111"}],
                "secretTags":["s1","s2"]}}"""
        ) as ObjectNode
        val masked = SchemaMasker.create(schema)!!.mask(record).path("state")
        // DISPLAY containers keep their elements and mask their values in place.
        masked.path("phoneBook").path("home").stringValue().assert().isEqualTo("******")
        masked.path("groups").path(0).path(0).stringValue().assert().isEqualTo("******")
        masked.path("listBook").path("work").path(0).stringValue().assert().isEqualTo("******")
        masked.path("phones").path(0).path("number").stringValue().assert().isEqualTo("***********")
        // Purely CONFIDENTIAL arrays and maps fold to [] / {} so neither count nor keys leak.
        masked.path("idBook").isObject.assert().isTrue()
        masked.path("idBook").isEmpty.assert().isTrue()
        masked.path("items").isArray.assert().isTrue()
        masked.path("items").isEmpty.assert().isTrue()
        masked.path("cards").isArray.assert().isTrue()
        masked.path("cards").isEmpty.assert().isTrue()
        masked.path("nested").isArray.assert().isTrue()
        masked.path("nested").isEmpty.assert().isTrue()
        masked.path("secretTags").isArray.assert().isTrue()
        masked.path("secretTags").isEmpty.assert().isTrue()
        // Mixed containers (public + CONFIDENTIAL or DISPLAY + CONFIDENTIAL) keep their elements and mask leaves;
        // nested purely CONFIDENTIAL containers inside them still fold to [].
        masked.path("payments").size().assert().isEqualTo(1)
        masked.path("payments").path(0).path("status").stringValue().assert().isEqualTo("PAID")
        masked.path("payments").path(0).path("card").stringValue().assert().isEqualTo("****")
        masked.path("mixedNested").size().assert().isEqualTo(1)
        masked.path("mixedNested").path(0).path("label").stringValue().assert().isEqualTo("primary")
        masked.path("mixedNested").path(0).path("cards").isArray.assert().isTrue()
        masked.path("mixedNested").path(0).path("cards").isEmpty.assert().isTrue()
        masked.path("credentials").size().assert().isEqualTo(1)
        masked.path("credentials").path(0).path("number").stringValue().assert().isEqualTo("****")
        masked.path("credentials").path(0).path("phone").stringValue().assert().isEqualTo("***********")
    }

    @Test
    fun `values in maps and nested lists are protected from comparison and aggregation`() {
        assertThrows<QuerySchemaValidationException> {
            QueryAdmission.Trusted.count(CountQuery(EqualFilter(QueryField("state.idBook.main"), "ab12")), schema)
        }.violation.assert().isInstanceOf(QueryViolation.ProtectedComparison::class.java)
        assertThrows<QuerySchemaValidationException> {
            QueryAdmission.Trusted.count(
                CountQuery(ElementMatchFilter(QueryField("state.items"), EqualFilter(QueryField("id.x"), "ab12"))),
                schema,
            )
        }.violation.assert().isInstanceOf(QueryViolation.ProtectedComparison::class.java)
        assertThrows<QuerySchemaValidationException> {
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("state.phoneBook.home"), "home")),
                    metrics = listOf(AggregationMetric.Count("count")),
                ),
                schema,
            )
        }.violation.assert().isInstanceOf(QueryViolation.ProtectedAggregation::class.java)
    }

    @Test
    fun `ELEMENT_MATCH without an element field comparison checks container comparability`() {
        val cards = QueryField("state.cards")
        val payments = QueryField("state.payments")
        val items = QueryField("state.items")
        val nested = QueryField("state.nested")
        val status = QueryField("status")

        listOf<Pair<FilterExpression, QueryField<*>>>(
            ElementMatchFilter(cards, MatchAllFilter) to cards,
            ElementMatchFilter(cards, MatchNoneFilter) to cards,
            ElementMatchFilter(cards, AndFilter(listOf(MatchAllFilter))) to cards,
            ElementMatchFilter(cards, AndFilter(listOf(MatchNoneFilter))) to cards,
            ElementMatchFilter(cards, NorFilter(listOf(MatchNoneFilter))) to cards,
            ElementMatchFilter(cards, NorFilter(listOf(MatchAllFilter))) to cards,
            ElementMatchFilter(cards, OrFilter(listOf(MatchAllFilter))) to cards,
            ElementMatchFilter(cards, OrFilter(listOf(MatchNoneFilter))) to cards,
            ElementMatchFilter(items, MatchAllFilter) to items,
            ElementMatchFilter(payments, MatchAllFilter) to payments,
            ElementMatchFilter(payments, OrFilter(listOf(EqualFilter(status, "PAID"), MatchAllFilter))) to payments,
            ElementMatchFilter(payments, AndFilter(listOf(EqualFilter(status, "PAID"), MatchNoneFilter))) to payments,
            ElementMatchFilter(nested, ElementMatchFilter(QueryField("cards"), MatchAllFilter)) to
                QueryField("state.nested.cards"),
        ).forEach { (filter, expectedField) ->
            assertThrows<QuerySchemaValidationException> {
                QueryAdmission.Trusted.count(CountQuery(filter), schema)
            }.violation.assert().describedAs(filter.toString())
                .isEqualTo(QueryViolation.ProtectedComparison(expectedField))
        }
    }

    @Test
    fun `ELEMENT_MATCH still allows public element predicates, non-sensitive containers, DISPLAY policy and trusted scopes`() =
        runTest {
            val cards = QueryField("state.cards")
            val payments = QueryField("state.payments")
            val phones = QueryField("state.phones")
            val lines = QueryField("state.lines")
            val status = QueryField("status")

            // Comparable element fields inside a container holding a CONFIDENTIAL sibling stay queryable.
            listOf(
                ElementMatchFilter(payments, EqualFilter(status, "PAID")),
                ElementMatchFilter(
                    payments,
                    OrFilter(listOf(EqualFilter(status, "PAID"), EqualFilter(status, "OPEN"))),
                ),
                ElementMatchFilter(payments, NorFilter(listOf(EqualFilter(status, "CANCELLED")))),
                ElementMatchFilter(payments, AndFilter(listOf(EqualFilter(status, "PAID"), MatchAllFilter))),
                ElementMatchFilter(lines, MatchAllFilter),
            ).forEach { filter ->
                QueryAdmission.Trusted.count(CountQuery(filter), schema).query.filter
                    .assert().describedAs(filter.toString()).isInstanceOf(ElementMatchFilter::class.java)
            }

            // By default (displayComparable = false), a DISPLAY container refuses match-all ELEMENT_MATCH too.
            assertThrows<QuerySchemaValidationException> {
                QueryAdmission.Trusted.count(CountQuery(ElementMatchFilter(phones, MatchAllFilter)), schema)
            }.violation.assert().isEqualTo(QueryViolation.ProtectedComparison(phones))

            // When displayComparable is explicitly turned on, a DISPLAY container allows match-all ELEMENT_MATCH.
            val displayComparableSchema = QueryModelSchema(
                schema.model,
                schema.capabilities,
                LogicalQuerySchema(root, sensitivity = QuerySensitivityPolicy(displayComparable = true)),
                schema.bindings,
                profile = schema.profile,
            )
            QueryAdmission.Trusted.count(
                CountQuery(ElementMatchFilter(phones, MatchAllFilter)),
                displayComparableSchema,
            ).query.filter.assert().isInstanceOf(ElementMatchFilter::class.java)

            // Trusted admission scopes may still apply match-all ELEMENT_MATCH on a CONFIDENTIAL container.
            val caller = QueryCaller.IN_PROCESS.withScope(
                QueryScope.of(authenticated = ElementMatchFilter(cards, MatchAllFilter)),
            )
            val admitted = QueryAdmission(AggregateType("test", "card")).admit(
                QueryOperation.COUNT,
                CountQuery(MatchAllFilter),
                caller,
                { schema },
            )
            (admitted.query.filter as AndFilter).operands.first().assert()
                .isInstanceOf(ElementMatchFilter::class.java)
        }

    @Test
    fun `aggregation elements refuse purely protected containers regardless of element filter`() {
        val cards = QueryField("state.cards")
        val items = QueryField("state.items")
        val nested = QueryField("state.nested")
        val mixedNested = QueryField("state.mixedNested")
        val phones = QueryField("state.phones")
        val credentials = QueryField("state.credentials")
        val secretTags = QueryField("state.secretTags")
        val count = listOf(AggregationMetric.Count("count"))
        val rootGroup = listOf(
            AggregationGroup.Terms(QueryField("deleted"), "deleted", scope = AggregationGroupScope.ROOT),
        )

        listOf(
            AggregationQuery(IdFilter("target-id"), listOf(AggregationElement(cards, MatchAllFilter)), metrics = count) to cards,
            AggregationQuery(elements = listOf(AggregationElement(cards, MatchNoneFilter)), metrics = count) to cards,
            AggregationQuery(
                elements = listOf(AggregationElement(cards, AndFilter(listOf(MatchAllFilter)))),
                metrics = count,
            ) to cards,
            AggregationQuery(
                elements = listOf(AggregationElement(cards, NorFilter(listOf(MatchNoneFilter)))),
                metrics = count,
            ) to cards,
            AggregationQuery(
                elements = listOf(AggregationElement(cards, EqualFilter(QueryField("number"), "1234"))),
                metrics = count,
            ) to cards,
            AggregationQuery(elements = listOf(AggregationElement(cards)), groupBy = rootGroup, metrics = count) to cards,
            AggregationQuery(elements = listOf(AggregationElement(items)), metrics = count) to items,
            AggregationQuery(elements = listOf(AggregationElement(nested)), metrics = count) to nested,
            AggregationQuery(
                elements = listOf(AggregationElement(nested), AggregationElement(QueryField("cards"))),
                metrics = count,
            ) to nested,
            AggregationQuery(
                elements = listOf(AggregationElement(mixedNested), AggregationElement(QueryField("cards"))),
                metrics = count,
            ) to QueryField("state.mixedNested.cards"),
            AggregationQuery(elements = listOf(AggregationElement(phones)), metrics = count) to phones,
            AggregationQuery(
                elements = listOf(AggregationElement(phones, EqualFilter(QueryField("number"), "138"))),
                metrics = count,
            ) to phones,
            AggregationQuery(elements = listOf(AggregationElement(credentials)), metrics = count) to credentials,
            AggregationQuery(elements = listOf(AggregationElement(secretTags)), metrics = count) to secretTags,
        ).forEach { (query, expectedField) ->
            assertThrows<QuerySchemaValidationException> {
                QueryAdmission.Trusted.aggregate(query, schema)
            }.violation.assert().describedAs(query.toString())
                .isEqualTo(QueryViolation.ProtectedAggregation(expectedField))
        }
    }

    @Test
    fun `aggregation elements still allow unprotected and mixed containers`() {
        val payments = QueryField("state.payments")
        val mixedNested = QueryField("state.mixedNested")
        val lines = QueryField("state.lines")
        val count = listOf(AggregationMetric.Count("count"))

        listOf(
            AggregationQuery(elements = listOf(AggregationElement(payments)), metrics = count),
            AggregationQuery(
                elements = listOf(AggregationElement(payments, EqualFilter(QueryField("status"), "PAID"))),
                groupBy = listOf(AggregationGroup.Terms(QueryField("status"), "status")),
                metrics = count,
            ),
            AggregationQuery(elements = listOf(AggregationElement(mixedNested)), metrics = count),
            AggregationQuery(elements = listOf(AggregationElement(lines)), metrics = count),
        ).forEach { query ->
            QueryAdmission.Trusted.aggregate(query, schema).query.elements.assert()
                .describedAs(query.toString()).hasSize(1)
        }
    }

    @Test
    fun `aggregation elements check unions, open maps, unknown fields and physical aliases`() {
        val edgeSchema = edgeContainerSchema()
        val count = listOf(AggregationMetric.Count("count"))

        listOf(
            "state.allSensitiveUnion",
            "state.nullableSensitive",
            "state.partiallySensitivePath",
            "state.withWriteOnly",
            "state.openSensitive",
            "state.aliasedCards",
        ).forEach { path ->
            val field = QueryField(path)
            assertThrows<QuerySchemaValidationException> {
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(elements = listOf(AggregationElement(field)), metrics = count),
                    edgeSchema,
                )
            }.violation.assert().describedAs(path).isEqualTo(QueryViolation.ProtectedAggregation(field))
        }

        listOf(
            "state.mixedUnion",
            "state.openPublic",
            "state.openRemovedProbe",
            "state.openUnionPublic",
            "state.withUnknown",
        ).forEach { path ->
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(elements = listOf(AggregationElement(QueryField(path))), metrics = count),
                edgeSchema,
            ).query.elements.assert().describedAs(path).hasSize(1)
        }
    }

    @Test
    fun `aggregation elements stay refused for revealing callers and strict display policy`() = runTest {
        val count = listOf(AggregationMetric.Count("count"))
        val strictSchema = QueryModelSchema(
            schema.model,
            schema.capabilities,
            LogicalQuerySchema(root, sensitivity = QuerySensitivityPolicy(displayComparable = false)),
            schema.bindings,
            profile = schema.profile,
        )
        val revealingCaller = QueryCaller(entry = QueryEntry.IN_PROCESS, revealsDisplay = true)
        listOf(QueryField("state.cards"), QueryField("state.phones")).forEach { field ->
            assertThrows<QuerySchemaValidationException> {
                QueryAdmission(AggregateType("test", "card")).admit(
                    QueryOperation.AGGREGATION,
                    AggregationQuery(elements = listOf(AggregationElement(field)), metrics = count),
                    revealingCaller,
                    { strictSchema },
                )
            }.violation.assert().describedAs(field.path).isEqualTo(QueryViolation.ProtectedAggregation(field))
        }
        QueryAdmission.Trusted.aggregate(
            AggregationQuery(elements = listOf(AggregationElement(QueryField("state.payments"))), metrics = count),
            strictSchema,
        ).query.elements.assert().hasSize(1)
    }

    @Test
    fun `descriptor marks purely protected elements non-aggregatable while keeping mixed elements aggregatable`() {
        val elements = schema.describe(QueryBudget.HTTP_DEFAULT, defaultListSize = 100)
            .elements.associateBy { it.path }
        listOf(
            "state.cards",
            "state.items",
            "state.nested",
            "state.nested.cards",
            "state.mixedNested.cards",
            "state.phones",
            "state.credentials",
        ).forEach { path ->
            elements.getValue(path).aggregate.assert().describedAs(path).isFalse()
        }
        listOf("state.payments", "state.mixedNested", "state.lines").forEach { path ->
            elements.getValue(path).aggregate.assert().describedAs(path).isTrue()
        }
    }

    @Test
    fun `purely numeric property names inside protected containers do not fail admission or description`() {
        val numericSchema = boundSchemaFixture(
            objectFixture(
                "deleted" to scalarFixture(QueryValueType.BOOLEAN),
                "state" to objectFixture(
                    "numericSensitive" to arrayFixture(objectFixture("0" to string(idCard))),
                    "numericMixed" to arrayFixture(objectFixture("0" to scalarFixture(), "secret" to string(idCard))),
                ),
            ),
        )
        val count = listOf(AggregationMetric.Count("count"))
        val sensitive = QueryField("state.numericSensitive")
        val mixed = QueryField("state.numericMixed")

        assertThrows<QuerySchemaValidationException> {
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(elements = listOf(AggregationElement(sensitive)), metrics = count),
                numericSchema,
            )
        }.violation.assert().isEqualTo(QueryViolation.ProtectedAggregation(sensitive))

        QueryAdmission.Trusted.aggregate(
            AggregationQuery(elements = listOf(AggregationElement(mixed)), metrics = count),
            numericSchema,
        ).query.elements.assert().hasSize(1)

        val elements = numericSchema.describe(QueryBudget.HTTP_DEFAULT, defaultListSize = 100)
            .elements.associateBy { it.path }
        elements.getValue(sensitive.path).aggregate.assert().isFalse()
        elements.getValue(mixed.path).aggregate.assert().isTrue()
    }

    private fun edgeContainerSchema(): QueryModelSchema {
        val base = boundSchemaFixture(
            objectFixture(
                "deleted" to scalarFixture(QueryValueType.BOOLEAN),
                "state" to objectFixture(
                    "allSensitiveUnion" to arrayFixture(
                        union(objectFixture("a" to string(idCard)), objectFixture("b" to string(idCard))),
                    ),
                    "nullableSensitive" to arrayFixture(
                        union(objectFixture("number" to string(idCard)), QueryValueSchema(QueryValueKind.NULL)),
                    ),
                    "partiallySensitivePath" to arrayFixture(
                        union(objectFixture("ssn" to string(idCard)), objectFixture("ssn" to scalarFixture())),
                    ),
                    "withWriteOnly" to arrayFixture(
                        openObject(mapOf("number" to string(idCard)), removedNames = setOf("pin")),
                    ),
                    "mixedUnion" to arrayFixture(
                        union(objectFixture("number" to string(idCard)), objectFixture("label" to scalarFixture())),
                    ),
                    "openPublic" to arrayFixture(
                        openObject(mapOf("probe" to string(idCard)), additionalProperties = scalarFixture()),
                    ),
                    "openRemovedProbe" to arrayFixture(
                        openObject(
                            mapOf("secret" to string(idCard)),
                            additionalProperties = scalarFixture(),
                            removedNames = setOf("probe"),
                        ),
                    ),
                    "openUnionPublic" to arrayFixture(
                        union(
                            objectFixture("probe" to string(idCard)),
                            openObject(additionalProperties = scalarFixture()),
                            QueryValueSchema(QueryValueKind.NULL),
                        ),
                    ),
                    "openSensitive" to arrayFixture(
                        openObject(mapOf("secret" to string(idCard)), additionalProperties = string(idCard)),
                    ),
                    "withUnknown" to arrayFixture(
                        objectFixture("secret" to string(idCard), "extra" to QueryValueSchema(QueryValueKind.UNKNOWN)),
                    ),
                    "cards" to arrayFixture(objectFixture("number" to string(idCard))),
                    "aliasedCards" to arrayFixture(objectFixture("number" to scalarFixture())),
                ),
            ),
        )
        val aliasedNumber = itemFieldPath("aliasedCards", "number")
        val cardsPhysical = base.bindings.getValue(itemFieldPath("cards", "number"))
        return QueryModelSchema(
            base.model,
            base.capabilities,
            base.definition,
            base.bindings + (aliasedNumber to cardsPhysical),
            profile = base.profile,
        )
    }

    private fun openObject(
        properties: Map<String, QueryValueSchema> = emptyMap(),
        additionalProperties: QueryValueSchema? = null,
        removedNames: Set<String> = emptySet(),
    ) = QueryValueSchema(
        QueryValueKind.OBJECT,
        properties = properties,
        additionalProperties = additionalProperties,
        removedNames = removedNames,
    )

    private fun itemFieldPath(container: String, field: String) = QueryPathTemplate.of(
        QueryPathSegment.Property("state"),
        QueryPathSegment.Property(container),
        QueryPathSegment.Item,
        QueryPathSegment.Property(field),
    )

    private fun union(vararg alternatives: QueryValueSchema) =
        QueryValueSchema(QueryValueKind.UNION, alternatives = alternatives.toList())

    private fun string(rule: MaskRule) =
        QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.STRING), maskRule = rule)
}
