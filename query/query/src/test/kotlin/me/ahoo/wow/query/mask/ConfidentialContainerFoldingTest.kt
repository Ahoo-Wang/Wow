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

package me.ahoo.wow.query.mask

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.MaskRule
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.arrayFixture
import me.ahoo.wow.query.schema.boundSchemaFixture
import me.ahoo.wow.query.schema.mapFixture
import me.ahoo.wow.query.schema.objectFixture
import me.ahoo.wow.query.schema.scalarFixture
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/**
 * Purely `CONFIDENTIAL` array and map containers fold to `[]` / `{}` across reads and writers (#8800), while mixed
 * containers (holding public or `DISPLAY` leaves) keep their elements and mask confidential leaves.
 */
class ConfidentialContainerFoldingTest {
    private val phone = MaskRule(SensitivityLevel.DISPLAY)
    private val idCard = MaskRule(SensitivityLevel.CONFIDENTIAL)

    private fun string(rule: MaskRule) =
        QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.STRING), maskRule = rule)

    private fun union(vararg alternatives: QueryValueSchema) =
        QueryValueSchema(QueryValueKind.UNION, alternatives = alternatives.toList())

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

    @Test
    fun `revealing DISPLAY still folds purely confidential containers while revealing DISPLAY leaves`() {
        val schema = boundSchemaFixture(
            objectFixture(
                "deleted" to scalarFixture(QueryValueType.BOOLEAN),
                "state" to objectFixture(
                    "phoneBook" to mapFixture(string(phone)),
                    "idBook" to mapFixture(string(idCard)),
                    "cards" to arrayFixture(objectFixture("number" to string(idCard))),
                    "credentials" to arrayFixture(objectFixture("number" to string(idCard), "phone" to string(phone))),
                ),
            ),
        )
        val record = WowJson.mapper.readTree(
            """{"state":{"phoneBook":{"home":"123456"},"idBook":{"main":"ab12"},"cards":[{"number":"4111"}],
                "credentials":[{"number":"4111","phone":"13800001111"}]}}"""
        ) as ObjectNode
        val masked = SchemaMasker.create(schema, revealsDisplay = true)!!.mask(record).path("state")
        masked.path("phoneBook").path("home").stringValue().assert().isEqualTo("123456")
        masked.path("idBook").isObject.assert().isTrue()
        masked.path("idBook").isEmpty.assert().isTrue()
        masked.path("cards").isArray.assert().isTrue()
        masked.path("cards").isEmpty.assert().isTrue()
        masked.path("credentials").size().assert().isEqualTo(1)
        masked.path("credentials").path(0).path("number").stringValue().assert().isEqualTo("****")
        masked.path("credentials").path(0).path("phone").stringValue().assert().isEqualTo("13800001111")
    }

    private fun edgeSchema(): QueryModelSchema {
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
                    "openSensitive" to arrayFixture(
                        openObject(mapOf("secret" to string(idCard)), additionalProperties = string(idCard)),
                    ),
                    "mixedUnion" to arrayFixture(
                        union(objectFixture("number" to string(idCard)), objectFixture("label" to scalarFixture())),
                    ),
                    "openPublic" to arrayFixture(
                        openObject(mapOf("probe" to string(idCard)), additionalProperties = scalarFixture()),
                    ),
                    "withUnknown" to arrayFixture(
                        objectFixture("secret" to string(idCard), "extra" to QueryValueSchema(QueryValueKind.UNKNOWN)),
                    ),
                    "cards" to arrayFixture(objectFixture("number" to string(idCard))),
                    "aliasedCards" to arrayFixture(objectFixture("number" to scalarFixture())),
                ),
            ),
        )
        return QueryModelSchema(
            base.model,
            base.capabilities,
            base.definition,
            base.bindings + (itemFieldPath("aliasedCards", "number") to base.bindings.getValue(itemFieldPath("cards", "number"))),
            profile = base.profile,
        )
    }

    @Test
    fun `unions, write-only siblings, open maps and physical aliases follow shape-based confidentiality`() {
        val schema = edgeSchema()
        val record = WowJson.mapper.readTree(
            """{"state":{
                "allSensitiveUnion":[{"a":"s1"},{"b":"s2"}],
                "nullableSensitive":[{"number":"s1"},null],
                "partiallySensitivePath":[{"ssn":"s1"}],
                "withWriteOnly":[{"number":"s1","pin":"9999"}],
                "openSensitive":[{"secret":"s1","k1":"s2"}],
                "aliasedCards":[{"number":"s1"}],
                "mixedUnion":[{"number":"s1"},{"label":"pub"}],
                "openPublic":[{"probe":"s1","k1":"pub"}],
                "withUnknown":[{"secret":"s1","extra":{"any":1}}],
                "cards":[]
            }}"""
        ) as ObjectNode
        val state = SchemaMasker.create(schema)!!.mask(record).path("state")
        listOf(
            "allSensitiveUnion",
            "nullableSensitive",
            "partiallySensitivePath",
            "withWriteOnly",
            "openSensitive",
            "aliasedCards",
            "cards",
        ).forEach { name ->
            state.path(name).isArray.assert().describedAs(name).isTrue()
            state.path(name).isEmpty.assert().describedAs(name).isTrue()
        }
        state.path("mixedUnion").size().assert().isEqualTo(2)
        state.path("mixedUnion").path(0).path("number").stringValue().assert().isEqualTo("**")
        state.path("mixedUnion").path(1).path("label").stringValue().assert().isEqualTo("pub")
        state.path("openPublic").size().assert().isEqualTo(1)
        state.path("openPublic").path(0).path("k1").stringValue().assert().isEqualTo("pub")
        state.path("withUnknown").size().assert().isEqualTo(1)
    }

    @Test
    fun `open maps, empty objects, unions and non-string scalars fold only when purely confidential`() {
        val closedEmpty = QueryValueSchema(QueryValueKind.OBJECT, declaredNames = emptySet())
        val freeEmpty = QueryValueSchema(QueryValueKind.OBJECT)
        val root = objectFixture(
            "deleted" to scalarFixture(QueryValueType.BOOLEAN),
            "state" to objectFixture(
                "secretMap" to openObject(mapOf("secret" to string(idCard)), additionalProperties = string(idCard)),
                "mixedMap" to openObject(mapOf("label" to scalarFixture()), additionalProperties = string(idCard)),
                "closedEmptySibling" to arrayFixture(objectFixture("empty" to closedEmpty, "secret" to string(idCard))),
                "freeEmptySibling" to arrayFixture(objectFixture("empty" to freeEmpty, "secret" to string(idCard))),
                "nullableMap" to union(mapFixture(string(idCard)), QueryValueSchema(QueryValueKind.NULL)),
                "mapOrClosed" to union(mapFixture(string(idCard)), objectFixture("secret" to string(idCard))),
                "intOrSecret" to arrayFixture(union(string(idCard), scalarFixture(QueryValueType.INTEGER))),
            ),
        )
        val masker = SchemaMasker.create(boundSchemaFixture(root))!!
        val state = masker.mask(
            WowJson.mapper.readTree(
                """{"state":{
                    "secretMap":{"secret":"s1","k":"s2"},
                    "mixedMap":{"label":"pub","k":"s2"},
                    "closedEmptySibling":[{"empty":{},"secret":"s1"}],
                    "freeEmptySibling":[{"empty":{"x":1},"secret":"s1"}],
                    "nullableMap":{"k":"s1"},
                    "mapOrClosed":{"secret":"s1"},
                    "intOrSecret":["s1",7]
                }}"""
            ) as ObjectNode,
        ).path("state")
        state.path("secretMap").isEmpty.assert().isTrue()
        state.path("mixedMap").path("label").stringValue().assert().isEqualTo("pub")
        state.path("mixedMap").path("k").stringValue().assert().isEqualTo("**")
        state.path("closedEmptySibling").isEmpty.assert().isTrue()
        state.path("freeEmptySibling").size().assert().isEqualTo(1)
        state.path("nullableMap").isEmpty.assert().isTrue()
        state.path("mapOrClosed").path("secret").stringValue().assert().isEqualTo("**")
        state.path("intOrSecret").size().assert().isEqualTo(2)
        state.path("intOrSecret").path(1).intValue().assert().isEqualTo(7)

        val empty = masker.mask(
            WowJson.mapper.readTree("""{"state":{"secretMap":{},"nullableMap":null}}""") as ObjectNode,
        ).path("state")
        empty.path("secretMap").isEmpty.assert().isTrue()
        empty.path("nullableMap").isNull.assert().isTrue()
    }

    @Test
    fun `nested public collections, empty unions and aliased sensitivity levels behave consistently`() {
        val closedEmpty = QueryValueSchema(QueryValueKind.OBJECT, declaredNames = emptySet())
        val base = boundSchemaFixture(
            objectFixture(
                "deleted" to scalarFixture(QueryValueType.BOOLEAN),
                "state" to objectFixture(
                    "withPublicContainers" to arrayFixture(
                        objectFixture(
                            "secret" to string(idCard),
                            "tags" to arrayFixture(scalarFixture()),
                            "meta" to mapFixture(scalarFixture()),
                            "onlyNulls" to arrayFixture(union(closedEmpty, QueryValueSchema(QueryValueKind.NULL))),
                        ),
                    ),
                    "displayCards" to arrayFixture(objectFixture("phone" to string(phone))),
                    "aliasedDisplay" to arrayFixture(objectFixture("phone" to scalarFixture())),
                    "unionSecret" to arrayFixture(
                        objectFixture("code" to union(string(idCard), QueryValueSchema(QueryValueKind.NULL))),
                    ),
                    "aliasedUnionSecret" to arrayFixture(objectFixture("code" to scalarFixture())),
                ),
            ),
        )
        val aliased = QueryModelSchema(
            base.model,
            base.capabilities,
            base.definition,
            base.bindings +
                (itemFieldPath("aliasedDisplay", "phone") to base.bindings.getValue(itemFieldPath("displayCards", "phone"))) +
                (itemFieldPath("aliasedUnionSecret", "code") to base.bindings.getValue(itemFieldPath("unionSecret", "code"))),
            profile = base.profile,
        )
        val state = SchemaMasker.create(aliased)!!.mask(
            WowJson.mapper.readTree(
                """{"state":{
                    "withPublicContainers":[{"secret":"s1","tags":["a"],"meta":{"k":"v"},"onlyNulls":[null]}],
                    "aliasedDisplay":[{"phone":"138000"}],
                    "aliasedUnionSecret":[{"code":"s1"}]
                }}"""
            ) as ObjectNode,
        ).path("state")
        state.path("withPublicContainers").size().assert().isEqualTo(1)
        state.path("withPublicContainers").path(0).path("tags").path(0).stringValue().assert().isEqualTo("a")
        state.path("aliasedDisplay").size().assert().isEqualTo(1)
        state.path("aliasedDisplay").path(0).path("phone").stringValue().assert().isEqualTo("******")
        state.path("aliasedUnionSecret").isEmpty.assert().isTrue()
    }

    @Test
    fun `unflattened union of confidential array and plain string folds only the inner array`() {
        val unflattened = QueryModelSchema(
            QueryModel.SNAPSHOT,
            emptySet(),
            LogicalQuerySchema(
                objectFixture(
                    "state" to objectFixture(
                        "secretOrPlain" to arrayFixture(
                            union(
                                QueryValueSchema(QueryValueKind.ARRAY, items = scalarFixture(), maskRule = idCard),
                                scalarFixture(),
                            ),
                        ),
                    ),
                ),
            ),
            emptyMap(),
        )
        val mixed = SchemaMasker.create(unflattened)!!.mask(
            WowJson.mapper.readTree("""{"state":{"secretOrPlain":[["s1"],"pub"]}}""") as ObjectNode,
        ).path("state").path("secretOrPlain")
        mixed.size().assert().isEqualTo(2)
        mixed.path(0).isArray.assert().isTrue()
        mixed.path(0).isEmpty.assert().isTrue()
        mixed.path(1).stringValue().assert().isEqualTo("pub")
    }
}
