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

package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/**
 * Verifies the typed [Schemas] / [Schema] view covers every non-document keyword in [SchemaDialect.KEYWORDS] and
 * resolves references, layers, cycles, and `x-wow-*` variants cleanly (#8862).
 */
class SchemasTest {
    @Test
    fun `every non-document keyword in SchemaDialect has a typed accessor on Schema`() {
        val schemas = Schemas(mapOf("Target" to mapOf("type" to "object"), "Sample" to allKeywordsDef()))
        val s = checkNotNull(schemas["Sample"])
        val typedChecks = typedAccessors(s)
        val documentKeywords = SchemaDialect.keywords(SchemaDialect.Role.DOCUMENT).toSet()
        documentKeywords.assert().containsExactlyInAnyOrder("\$schema", "\$id", "\$defs")
        typedChecks.keys.assert().isEqualTo(SchemaDialect.KEYWORDS.keys - documentKeywords)
        typedChecks.forEach { (keyword, read) -> read().assert().describedAs(keyword).isNotNull() }

        s.refKey.assert().isEqualTo("Target")
        checkNotNull(s.target).types.assert().containsExactly(JsonType.OBJECT)
        s.types.assert().containsExactlyInAnyOrder(JsonType.STRING, JsonType.NULL)
        s.values.assert().containsExactly("A")
        s.words.hasDefault.assert().isTrue()
        s.additional.assert().isInstanceOf(Additional.Of::class.java)
        s.wow.sensitive.assert().isEqualTo(WowSensitive("confidential"))
        s.wow.mask.assert().isEqualTo(WowMask.Keep(2, 4))
        s.wow.temporal.assert().isEqualTo(WowTemporal.Epoch("milliseconds"))
        s.wow.decimal.assert().isEqualTo(WowDecimal(2))
        s.wow.money.assert().isEqualTo(WowMoney("USD", null, 2))
        s.wow.duration.assert().isEqualTo(WowDuration("seconds"))
        s.wow.reference.assert().isEqualTo(WowReference("customer", "crm", "tid"))
        s.wow.indexes.assert().containsExactly(WowIndex("by_name", listOf("state.name", "state.id"), setOf("state.id")))
    }

    private fun allKeywordsDef(): Map<String, Any?> = mapOf(
        "\$ref" to Manifest.schemaRef("Target"),
        "type" to listOf("string", "null"),
        "enum" to listOf("A", "B"),
        "const" to "A",
        "properties" to mapOf("name" to mapOf("type" to "string")),
        "items" to mapOf("type" to "integer"),
        "additionalProperties" to mapOf("type" to "boolean"),
        "propertyNames" to mapOf("type" to "string"),
        "prefixItems" to listOf(mapOf("const" to "tag")),
        "allOf" to listOf(mapOf("type" to "object")),
        "anyOf" to listOf(mapOf("type" to "null"), mapOf("type" to "string")),
        "oneOf" to listOf(mapOf("type" to "integer")),
        "required" to listOf("name"),
        "\$comment" to "note",
        "title" to "Order",
        "description" to "An order",
        SchemaDialect.ENUM_DESCRIPTIONS to mapOf("A" to "Active"),
        "default" to "A",
        "examples" to listOf("A"),
        "deprecated" to true,
        "readOnly" to true,
        "writeOnly" to true,
        "minLength" to 1,
        "minItems" to 2,
        "minProperties" to 3,
        "minimum" to 0,
        "exclusiveMinimum" to 1,
        "maxLength" to 10,
        "maxItems" to 20,
        "maxProperties" to 30,
        "maximum" to 100,
        "exclusiveMaximum" to 99,
        "pattern" to "^[A-Z]+$",
        "multipleOf" to 5,
        "format" to "date-time",
        "uniqueItems" to true,
        SchemaDialect.CLASS to "com.example.Order",
        SchemaDialect.GIVEN_UP to listOf("legacy"),
        SchemaDialect.JSON_ALIAS to mapOf("name" to listOf("oldName")),
        SchemaDialect.JSON_READER to "own",
        SchemaDialect.SENSITIVE to mapOf("level" to "confidential"),
        SchemaDialect.MASK to mapOf("keepPrefix" to 2, "keepSuffix" to 4),
        SchemaDialect.TEMPORAL to mapOf("unit" to "milliseconds"),
        SchemaDialect.DECIMAL to mapOf("scale" to 2),
        SchemaDialect.MONEY to mapOf("currency" to "USD", "scale" to 2),
        SchemaDialect.DURATION to mapOf("unit" to "seconds"),
        SchemaDialect.REFERENCE to mapOf("aggregate" to "customer", "context" to "crm", "tenantField" to "tid"),
        SchemaDialect.ALIAS to listOf("state.old"),
        SchemaDialect.TEXT to emptyMap<String, Any?>(),
        SchemaDialect.INDEX to listOf(
            mapOf("name" to "by_name", "keys" to listOf("state.name", "state.id"), "descending" to listOf("state.id")),
        ),
    )

    private fun typedAccessors(s: Schema): Map<String, () -> Any?> = linkedMapOf(
        "\$ref" to { s.ref },
        "type" to { s.types },
        "enum" to { s.enumValues },
        "const" to { s.constValue },
        "properties" to { s.properties },
        "items" to { s.items },
        "additionalProperties" to { s.additional },
        "propertyNames" to { s.propertyNames },
        "prefixItems" to { s.prefixItems },
        "allOf" to { s.parts },
        "anyOf" to { s.anyOf },
        "oneOf" to { s.oneOf },
        "required" to { s.required },
        "\$comment" to { s.words.comment },
        "title" to { s.words.title },
        "description" to { s.words.description },
        SchemaDialect.ENUM_DESCRIPTIONS to { s.words.enumDescriptions },
        "default" to { s.words.defaultValue },
        "examples" to { s.words.examples },
        "deprecated" to { s.words.deprecated },
        "readOnly" to { s.words.readOnly },
        "writeOnly" to { s.words.writeOnly },
        "minLength" to { s.bounds.minLength },
        "minItems" to { s.bounds.minItems },
        "minProperties" to { s.bounds.minProperties },
        "minimum" to { s.bounds.minimum },
        "exclusiveMinimum" to { s.bounds.exclusiveMinimum },
        "maxLength" to { s.bounds.maxLength },
        "maxItems" to { s.bounds.maxItems },
        "maxProperties" to { s.bounds.maxProperties },
        "maximum" to { s.bounds.maximum },
        "exclusiveMaximum" to { s.bounds.exclusiveMaximum },
        "pattern" to { s.bounds.pattern },
        "multipleOf" to { s.bounds.multipleOf },
        "format" to { s.format },
        "uniqueItems" to { s.uniqueItems },
        SchemaDialect.CLASS to { s.wow.className },
        SchemaDialect.GIVEN_UP to { s.wow.givenUp },
        SchemaDialect.JSON_ALIAS to { s.wow.jsonAliases },
        SchemaDialect.JSON_READER to { s.wow.jsonReader },
        SchemaDialect.SENSITIVE to { s.wow.sensitive },
        SchemaDialect.MASK to { s.wow.mask },
        SchemaDialect.TEMPORAL to { s.wow.temporal },
        SchemaDialect.DECIMAL to { s.wow.decimal },
        SchemaDialect.MONEY to { s.wow.money },
        SchemaDialect.DURATION to { s.wow.duration },
        SchemaDialect.REFERENCE to { s.wow.reference },
        SchemaDialect.ALIAS to { s.wow.aliases },
        SchemaDialect.TEXT to { s.wow.text },
        SchemaDialect.INDEX to { s.wow.indexes },
    )

    @Test
    fun `resolves mask variants, temporal variants, additionalProperties modes, cycles, and lazy Manifest view`() {
        val defs = mapOf<String, Any?>(
            "Node" to mapOf(
                "type" to "object",
                "properties" to mapOf("next" to mapOf("\$ref" to Manifest.schemaRef("Node"))),
                "additionalProperties" to false,
            ),
            "Open" to mapOf("type" to "object", "additionalProperties" to true),
            "Tuple" to mapOf("type" to "array", "prefixItems" to listOf(mapOf("type" to "string")), "items" to false),
            "Variants" to mapOf(
                SchemaDialect.MASK to mapOf("redact" to true),
                SchemaDialect.TEMPORAL to mapOf("pattern" to "yyyy-MM-dd"),
            ),
            "StrategyMask" to mapOf(SchemaDialect.MASK to mapOf("strategy" to "custom.Mask")),
        )
        val manifest = Manifest(defs = defs)
        val same = Manifest(defs = defs)
        manifest.assert().isEqualTo(same)
        manifest.schemas.assert().isSameAs(manifest.schemas)

        val node = checkNotNull(manifest.schemas.at(Manifest.schemaRef("Node")))
        node.additional.assert().isEqualTo(Additional.Closed)
        node.closes.assert().isTrue()
        node.layers().assert().hasSize(1)
        checkNotNull(node.properties["next"]).layers().map { it.refKey }.assert().containsExactly("Node", null)

        checkNotNull(manifest.schemas["Open"]).additional.assert().isEqualTo(Additional.Open)
        checkNotNull(manifest.schemas["Open"]).closes.assert().isFalse()
        checkNotNull(manifest.schemas["Tuple"]).itemsClosed.assert().isTrue()
        checkNotNull(manifest.schemas["Variants"]).wow.mask.assert().isEqualTo(WowMask.Redact)
        checkNotNull(manifest.schemas["Variants"]).wow.temporal.assert().isEqualTo(WowTemporal.Formatted("yyyy-MM-dd"))
        checkNotNull(manifest.schemas["StrategyMask"]).wow.mask.assert().isEqualTo(WowMask.Strategy("custom.Mask"))
        manifest.schemas.at("not-a-ref").assert().isNull()
        manifest.schemas.classNameAt("not-a-ref").assert().isNull()
        manifest.schemas.classNameOf("Missing").assert().isNull()
    }

    @Test
    fun `empty schema resolves typed accessors to null or empty defaults`() {
        val schemas = Schemas(mapOf("BadDef" to "not-a-map"))
        schemas["BadDef"].assert().isNull()
        val empty = schemas.of(emptyMap<String, Any?>())
        listOf(
            empty.bounds.minLength, empty.bounds.maxLength, empty.bounds.minItems, empty.bounds.maxItems,
            empty.bounds.minProperties, empty.bounds.maxProperties, empty.bounds.minimum, empty.bounds.exclusiveMinimum,
            empty.bounds.maximum, empty.bounds.exclusiveMaximum, empty.bounds.pattern, empty.bounds.multipleOf,
            empty.words.comment, empty.words.title, empty.words.description, empty.words.defaultValue,
            empty.wow.className, empty.wow.jsonReader, empty.wow.sensitive, empty.wow.mask, empty.wow.temporal,
            empty.wow.decimal, empty.wow.money, empty.wow.duration, empty.wow.reference, empty.items,
            empty.propertyNames, empty.ref, empty.refKey, empty.target, empty.format, empty.values,
        ).forEach { it.assert().isNull() }
        empty.words.enumDescriptions.assert().isEmpty()
        empty.words.examples.assert().isEmpty()
        empty.wow.givenUp.assert().isEmpty()
        empty.wow.jsonAliases.assert().isEmpty()
        empty.wow.aliases.assert().isEmpty()
        empty.wow.indexes.assert().isEmpty()
        empty.wow.text.assert().isFalse()
        SchemaProperties.layersOf(mapOf("type" to "string"), emptyMap()).assert().hasSize(1)
        SensitiveSchemas.removalBelowUnion(mapOf("type" to "object"), emptyMap(), "state").assert().isNull()
    }

    @Test
    fun `malformed schema keywords fall back cleanly on typed accessors`() {
        val schemas = Schemas(emptyMap())
        val malformed = schemas.of(
            mapOf(
                1 to "non-string-key",
                "type" to listOf(42, "unknown"),
                SchemaDialect.CLASS to "",
                SchemaDialect.JSON_READER to "",
                SchemaDialect.JSON_ALIAS to mapOf("a" to "not-a-list"),
                SchemaDialect.ENUM_DESCRIPTIONS to mapOf("A" to 123),
                SchemaDialect.SENSITIVE to mapOf("level" to ""),
                SchemaDialect.MASK to mapOf("redact" to true, "strategy" to "x"),
                SchemaDialect.TEMPORAL to mapOf("unit" to "seconds", "pattern" to "yyyy"),
                SchemaDialect.DECIMAL to mapOf("scale" to "bad"),
                SchemaDialect.MONEY to mapOf("scale" to 2),
                SchemaDialect.DURATION to mapOf("unit" to ""),
                SchemaDialect.REFERENCE to mapOf("aggregate" to ""),
                SchemaDialect.INDEX to listOf(
                    "not-a-map",
                    mapOf("name" to "", "keys" to listOf("a")),
                    mapOf("name" to "i", "keys" to emptyList<String>()),
                    mapOf("name" to "i", "keys" to listOf("a"), "descending" to "bad"),
                    mapOf("name" to "i", "keys" to listOf("a"), "descending" to listOf(1)),
                    mapOf("name" to "i", "keys" to listOf("a"), "descending" to listOf("a", "a")),
                    mapOf("name" to "ok", "keys" to listOf("a")),
                ),
            ),
        )
        malformed.types.assert().isEmpty()
        malformed.words.enumDescriptions.assert().isEmpty()
        malformed.wow.className.assert().isNull()
        malformed.wow.jsonReader.assert().isNull()
        malformed.wow.jsonAliases["a"].assert().isEmpty()
        malformed.wow.sensitive.assert().isNull()
        malformed.wow.mask.assert().isNull()
        malformed.wow.temporal.assert().isNull()
        malformed.wow.decimal.assert().isNull()
        malformed.wow.money.assert().isNull()
        malformed.wow.duration.assert().isNull()
        malformed.wow.reference.assert().isNull()
        malformed.wow.indexes.assert().containsExactly(WowIndex("ok", listOf("a"), emptySet()))
        schemas.of(mapOf(SchemaDialect.MASK to mapOf("keepPrefix" to -1))).wow.mask.assert().isNull()
        schemas.of(mapOf(SchemaDialect.MASK to mapOf("keepPrefix" to 2))).wow.mask
            .assert().isEqualTo(WowMask.Keep(2, 0))
        schemas.of(mapOf(SchemaDialect.MASK to mapOf("keepSuffix" to 3))).wow.mask
            .assert().isEqualTo(WowMask.Keep(0, 3))
        schemas.of(mapOf(SchemaDialect.MASK to emptyMap<String, Any?>())).wow.mask.assert().isNull()
        schemas.of(mapOf(SchemaDialect.MONEY to mapOf("currencyField" to "ccy"))).wow.money
            .assert().isEqualTo(WowMoney(null, "ccy", null))
        schemas.of(mapOf("type" to 42)).types.assert().isEmpty()
    }
}
