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
import me.ahoo.wow.api.query.annotation.MaskStrategy
import me.ahoo.wow.api.query.annotation.SensitiveValue
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.MaskRule
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryFieldBindingTemplate
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QuerySchemaConflictException
import me.ahoo.wow.query.schema.QueryValueBindings
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.isFieldProtected
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

class SchemaMaskerTest {
    @Test
    fun `schema without masked values uses fast path`() {
        // A payload of no known structure masks and leaves out nothing. One that states a structure is walked for the
        // kinds it admits (#7827), as a writer's mask walks it too.
        SchemaMasker.create(schema(QueryValueSchema(QueryValueKind.UNKNOWN))).assert().isNull()
        SchemaMasker.create(schema(obj())).assert().isNotNull()
    }

    @Test
    fun `typed map and array traversal masks dotted response keys once`() {
        val contacts = QueryValueSchema(
            QueryValueKind.OBJECT,
            additionalProperties = array(obj("secret" to string(fullMaskRule())))
        )
        val masker = SchemaMasker.create(schema(obj("contacts" to contacts)))!!
        val node = json("""{"state":{"contacts":{"odd.key":[{"secret":"hello"}],"other":[{"secret":null}]}}}""")
        masker.mask(node).assert().isSameAs(node)
        node.path("state").path("contacts").path("odd.key").path(0).path("secret").stringValue()
            .assert().isEqualTo("*****")
        node.path("state").path("contacts").path("other").path(0).path("secret").isNull.assert().isTrue()
    }

    @Test
    fun `sparse masked values read shared branch once`() {
        val masker = SchemaMasker.create(
            schema(obj(*(0 until 64).map { "secret$it" to string(fullMaskRule()) }.toTypedArray()))
        )!!
        val state = CountingObjectNode().also { it.put("secret63", "value") }
        val node = CountingObjectNode().also { it.set("state", state) }
        masker.mask(node)
        node.getCalls.assert().isOne()
        state.getCalls.assert().isZero()
        state.path("secret63").stringValue().assert().isEqualTo("*****")
    }

    @Test
    fun `array mask applies once to recursive string members`() {
        val nested = QueryValueSchema(QueryValueKind.ARRAY, items = array(string()), maskRule = fullMaskRule())
        val masker = SchemaMasker.create(schema(obj("secret" to nested)))!!
        val node = json("""{"state":{"secret":[["abc",null,""]]}}""")
        masker.mask(node)
        node.path("state").path("secret").path(0).path(0).stringValue().assert().isEqualTo("***")
    }

    @Test
    fun `keep mask retains the declared prefix and suffix code points`() {
        val rule = MaskRule(SensitivityLevel.DISPLAY, QueryMask.Keep(1, 2))
        val masker = SchemaMasker.create(schema(obj("secret" to string(rule))))!!
        masker.mask(json("""{"state":{"secret":"abcdef"}}""")).path("state").path("secret").stringValue()
            .assert().isEqualTo("a***ef")
        masker.mask(json("""{"state":{"secret":"ab"}}""")).path("state").path("secret").stringValue()
            .assert().isEqualTo("**")
    }

    @Test
    fun `masked union string preserves explicitly declared integer branch`() {
        val value = QueryValueSchema(
            QueryValueKind.UNION,
            alternatives = listOf(
                string(fullMaskRule()),
                QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.INTEGER))
            )
        )
        val masker = SchemaMasker.create(schema(obj("value" to value)))!!
        masker.mask(json("""{"state":{"value":42}}""")).path("state").path("value").intValue()
            .assert().isEqualTo(42)
        masker.mask(json("""{"state":{"value":"abc"}}""")).path("state").path("value").stringValue()
            .assert().isEqualTo("***")
        assertThrows<QueryExecutionException> { masker.mask(json("""{"state":{"value":true}}""")) }
    }

    @Test
    fun `same physical source aliases are both masked and equal response is masked once`() {
        val rule = customRule(BracketMaskStrategy)
        val root = obj("secret" to string(rule), "alias" to string())
        val shared = path("stored.secret")
        val bindings = listOf("secret", "alias").associate { name ->
            path("state.$name") to QueryValueBindings(
                mapOf(QueryCapability.EXACT_MATCH to QueryFieldBindingTemplate(shared, null)),
                responsePath = path("state.$name"),
            )
        }
        val masker = SchemaMasker.create(schema(root, bindings))!!
        val node = json("""{"state":{"secret":"abc","alias":"abc"}}""")
        masker.mask(node)
        node.path("state").path("secret").stringValue().assert().isEqualTo("[abc]")
        node.path("state").path("alias").stringValue().assert().isEqualTo("[abc]")
    }

    @Test
    fun `invalid string and ancestor wire shapes fail closed`() {
        val masker = SchemaMasker.create(schema(obj("secret" to string(fullMaskRule()))))!!
        listOf("""{"state":{"secret":2}}""", """{"state":2}""", """{"state":{"secret":["abc"]}}""").forEach {
            assertThrows<QueryExecutionException> { masker.mask(json(it)) }
        }
    }

    @Test
    fun `invalid mask publication and response destination fail before execution`() {
        assertThrows<QuerySchemaConflictException> {
            schema(obj("secret" to QueryValueSchema(QueryValueKind.UNKNOWN, maskRule = fullMaskRule())))
        }
        assertThrows<QuerySchemaConflictException> {
            schema(
                obj("secret" to string(fullMaskRule())),
                mapOf(path("state.secret") to QueryValueBindings(responsePath = path("outside")))
            )
        }
    }

    @Test
    fun `an unregistered custom strategy fails the rule instead of leaving the value unmasked`() {
        assertThrows<QuerySchemaConflictException> {
            MaskRule(SensitivityLevel.DISPLAY, QueryMask.Strategy("unregistered"))
        }
    }

    @Test
    fun `a custom strategy sees the raw value and the level its field declares`() {
        val root = obj(
            "shown" to string(customRule(LevelMaskStrategy, SensitivityLevel.DISPLAY)),
            "secret" to string(customRule(LevelMaskStrategy, SensitivityLevel.CONFIDENTIAL)),
        )
        val node = json("""{"state":{"shown":"abc","secret":"xyz"}}""")
        SchemaMasker.create(schema(root))!!.mask(node)
        node.path("state").path("shown").stringValue().assert().isEqualTo("DISPLAY:abc")
        node.path("state").path("secret").stringValue().assert().isEqualTo("CONFIDENTIAL:xyz")
    }

    @Test
    fun `custom mask failures are contained while fatal errors propagate`() {
        listOf(NullMaskStrategy, FailingMaskStrategy).forEach { strategy ->
            val masker = SchemaMasker.create(schema(obj("secret" to string(customRule(strategy)))))!!
            assertThrows<QueryExecutionException> { masker.mask(json("""{"state":{"secret":"abc"}}""")) }
        }
        val masker = SchemaMasker.create(schema(obj("secret" to string(customRule(FatalMaskStrategy)))))!!
        assertThrows<LinkageError> { masker.mask(json("""{"state":{"secret":"abc"}}""")) }
    }

    @Test
    fun `named map values shadow the protected additional value`() {
        val map = QueryValueSchema(
            QueryValueKind.OBJECT,
            properties = mapOf(
                "public" to string(),
                "number" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.INTEGER)),
            ),
            additionalProperties = string(fullMaskRule())
        )
        val schema = schema(obj("map" to map))
        isFieldProtected(schema, path("state.map.public")).assert().isFalse()
        val node = json("""{"state":{"map":{"public":"visible","number":42,"other":"secret"}}}""")
        SchemaMasker.create(schema)!!.mask(node)
        node.path("state").path("map").path("public").stringValue().assert().isEqualTo("visible")
        node.path("state").path("map").path("number").intValue().assert().isEqualTo(42)
        node.path("state").path("map").path("other").stringValue().assert().isEqualTo("******")
    }

    @Test
    fun `container source alias retains mask across physical array flattening`() {
        val state = obj("orders" to array(obj("secret" to string(fullMaskRule()))), "alias" to array(string()))
        val schema = schema(state, orderAliasBindings())
        isFieldProtected(schema, path("state.alias")).assert().isTrue()
        val node = json("""{"state":{"orders":[{"secret":"leak"}],"alias":["leak"]}}""")
        SchemaMasker.create(schema)!!.mask(node)
        node.path("state").path("alias").path(0).stringValue().assert().isEqualTo("****")
    }

    @Test
    fun `unknown alternate wire shape cannot bypass declared mask`() {
        assertThrows<QuerySchemaConflictException> {
            schema(
                obj(
                    "value" to QueryValueSchema(
                        QueryValueKind.UNION,
                        alternatives = listOf(string(fullMaskRule()), QueryValueSchema(QueryValueKind.UNKNOWN))
                    )
                )
            )
        }
    }

    @Test
    fun `array aliases retain mixed member domains and every array layer`() {
        val integer = QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.INTEGER))
        val mixed = QueryValueSchema(QueryValueKind.UNION, alternatives = listOf(string(fullMaskRule()), integer))
        val cases = listOf(
            Triple(
                mixed,
                array(QueryValueSchema(QueryValueKind.UNION, alternatives = listOf(string(), integer))),
                "[\"leak\",42]"
            ),
            Triple(
                QueryValueSchema(QueryValueKind.ARRAY, items = string(), maskRule = fullMaskRule()),
                array(array(string())),
                "[[\"leak\"]]"
            ),
        )
        cases.forEach { (source, alias, value) ->
            val state = obj("orders" to array(obj("secret" to source)), "alias" to alias)
            val node = json("{\"state\":{\"alias\":$value}}")
            SchemaMasker.create(schema(state, orderAliasBindings()))!!.mask(node)
            node.toString().assert().doesNotContain("leak").contains("****")
            if (value.contains("42")) node.toString().assert().contains("42")
        }
    }

    private fun orderAliasBindings() = mapOf(
        path("state.orders") to QueryValueBindings(
            mapOf(QueryCapability.PRESENCE to QueryFieldBindingTemplate(path("stored.orders"), null)),
            responsePath = path("state.orders")
        ),
        path("state.alias") to QueryValueBindings(
            mapOf(QueryCapability.PRESENCE to QueryFieldBindingTemplate(path("stored.orders.secret"), null)),
            responsePath = path("state.alias")
        ),
    )

    private fun schema(state: QueryValueSchema, bindings: Map<QueryPathTemplate, QueryValueBindings> = emptyMap()) =
        QueryModelSchema(QueryModel.SNAPSHOT, emptySet(), LogicalQuerySchema(obj("state" to state)), bindings)

    private fun obj(vararg properties: Pair<String, QueryValueSchema>) =
        QueryValueSchema(QueryValueKind.OBJECT, properties = mapOf(*properties))

    private fun array(items: QueryValueSchema) = QueryValueSchema(QueryValueKind.ARRAY, items = items)

    private fun string(rule: MaskRule? = null) =
        QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.STRING), maskRule = rule)

    private fun path(value: String) = QueryPathTemplate(value.split('.').map(QueryPathSegment::Property))

    private fun json(text: String): ObjectNode = WowJson.mapper.readTree(text) as ObjectNode

    private fun fullMaskRule(): MaskRule = MaskRule(SensitivityLevel.DISPLAY)

    private fun customRule(strategy: MaskStrategy, level: SensitivityLevel = SensitivityLevel.DISPLAY): MaskRule {
        val name = strategy::class.java.name
        return MaskRule(
            level,
            QueryMask.Strategy(name),
            MaskStrategyResolver.of(mapOf(name to strategy)),
        )
    }

    private class CountingObjectNode : ObjectNode(JsonNodeFactory.instance) {
        var getCalls: Int = 0

        override fun get(propertyName: String): JsonNode? {
            getCalls++
            return super.get(propertyName)
        }
    }
}

internal object LevelMaskStrategy : MaskStrategy {
    override fun mask(value: SensitiveValue): String = "${value.level}:${value.value}"
}

internal object BracketMaskStrategy : MaskStrategy {
    override fun mask(value: SensitiveValue): String = "[${value.value}]"
}

/** Breaks the non-null contract the way a Java strategy could. */
internal object NullMaskStrategy : MaskStrategy {
    override fun mask(value: SensitiveValue): String = unsafeNull()

    @Suppress("UNCHECKED_CAST")
    private fun <T> unsafeNull(): T = null as T
}

internal object FailingMaskStrategy : MaskStrategy {
    override fun mask(value: SensitiveValue): String = throw IllegalStateException("sensitive")
}

internal object FatalMaskStrategy : MaskStrategy {
    override fun mask(value: SensitiveValue): String = throw LinkageError("fatal")
}
