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
        val typedChecks = typedExpectations(s)
        val documentKeywords = SchemaDialect.keywords(SchemaDialect.Role.DOCUMENT).toSet()
        documentKeywords.assert().containsExactlyInAnyOrder("\$schema", "\$id", "\$defs")
        typedChecks.keys.assert().isEqualTo(SchemaDialect.KEYWORDS.keys - documentKeywords)
        typedChecks.forEach { (keyword, pair) ->
            val (actual, expected) = pair
            actual.assert().describedAs(keyword).isEqualTo(expected)
        }

        s.refKey.assert().isEqualTo("Target")
        checkNotNull(s.target).types.assert().containsExactly(JsonType.OBJECT)
        s.values.assert().containsExactly("A")
        s.words.hasDefault.assert().isTrue()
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
        "maxLength" to 2_147_483_648L,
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
        SchemaDialect.TYPE_ID to mapOf("property" to "kind", "default" to "card"),
    )

    private fun typedExpectations(s: Schema): Map<String, Pair<Any?, Any?>> = linkedMapOf(
        "\$ref" to (s.ref to Manifest.schemaRef("Target")),
        "type" to (s.types to setOf(JsonType.STRING, JsonType.NULL)),
        "enum" to (s.enumValues to listOf("A", "B")),
        "const" to (s.constValue to "A"),
        "properties" to (s.properties.mapValues { it.value.tree } to mapOf("name" to mapOf("type" to "string"))),
        "items" to (s.items?.tree to mapOf("type" to "integer")),
        "additionalProperties" to ((s.additional as? Additional.Of)?.schema?.tree to mapOf("type" to "boolean")),
        "propertyNames" to (s.propertyNames?.tree to mapOf("type" to "string")),
        "prefixItems" to (s.prefixItems.map { it.tree } to listOf(mapOf("const" to "tag"))),
        "allOf" to (s.parts.map { it.tree } to listOf(mapOf("type" to "object"))),
        "anyOf" to (s.anyOf.map { it.tree } to listOf(mapOf("type" to "null"), mapOf("type" to "string"))),
        "oneOf" to (s.oneOf.map { it.tree } to listOf(mapOf("type" to "integer"))),
        "required" to (s.required to setOf("name")),
        "\$comment" to (s.words.comment to "note"),
        "title" to (s.words.title to "Order"),
        "description" to (s.words.description to "An order"),
        SchemaDialect.ENUM_DESCRIPTIONS to (s.words.enumDescriptions to mapOf("A" to "Active")),
        "default" to (s.words.defaultValue to "A"),
        "examples" to (s.words.examples to listOf("A")),
        "deprecated" to (s.words.deprecated to true),
        "readOnly" to (s.words.readOnly to true),
        "writeOnly" to (s.words.writeOnly to true),
        "minLength" to (s.bounds.minLength to 1L),
        "minItems" to (s.bounds.minItems to 2L),
        "minProperties" to (s.bounds.minProperties to 3L),
        "minimum" to (s.bounds.minimum to 0),
        "exclusiveMinimum" to (s.bounds.exclusiveMinimum to 1),
        "maxLength" to (s.bounds.maxLength to 2_147_483_648L),
        "maxItems" to (s.bounds.maxItems to 20L),
        "maxProperties" to (s.bounds.maxProperties to 30L),
        "maximum" to (s.bounds.maximum to 100),
        "exclusiveMaximum" to (s.bounds.exclusiveMaximum to 99),
        "pattern" to (s.bounds.pattern to "^[A-Z]+$"),
        "multipleOf" to (s.bounds.multipleOf to 5),
        "format" to (s.format to "date-time"),
        "uniqueItems" to (s.uniqueItems to true),
        SchemaDialect.CLASS to (s.wow.className to "com.example.Order"),
        SchemaDialect.GIVEN_UP to (s.wow.givenUp to setOf("legacy")),
        SchemaDialect.JSON_ALIAS to (s.wow.jsonAliases to mapOf("name" to listOf("oldName"))),
        SchemaDialect.JSON_READER to (s.wow.jsonReader to "own"),
        SchemaDialect.SENSITIVE to (s.wow.sensitive to WowSensitive("confidential")),
        SchemaDialect.MASK to (s.wow.mask to WowMask.Keep(2, 4)),
        SchemaDialect.TEMPORAL to (s.wow.temporal to WowTemporal.Epoch("milliseconds")),
        SchemaDialect.DECIMAL to (s.wow.decimal to WowDecimal(2)),
        SchemaDialect.MONEY to (s.wow.money to WowMoney("USD", null, 2)),
        SchemaDialect.DURATION to (s.wow.duration to WowDuration("seconds")),
        SchemaDialect.REFERENCE to (s.wow.reference to WowReference("customer", "crm", "tid")),
        SchemaDialect.ALIAS to (s.wow.aliases to listOf("state.old")),
        SchemaDialect.TEXT to (s.wow.text to true),
        SchemaDialect.INDEX to (
            s.wow.indexes to listOf(WowIndex("by_name", listOf("state.name", "state.id"), setOf("state.id")))
            ),
        SchemaDialect.TYPE_ID to (s.wow.typeId to WowTypeId.Property("kind", "card")),
    )

    @Test
    fun `parses x-wow-type-id property and wrapper variants and ignores malformed shapes`() {
        val defs = mapOf<String, Any?>(
            "Prop" to mapOf(SchemaDialect.TYPE_ID to mapOf("property" to "kind")),
            "PropDefault" to mapOf(SchemaDialect.TYPE_ID to mapOf("property" to "kind", "default" to "card")),
            "WrapObj" to mapOf(SchemaDialect.TYPE_ID to mapOf("wrapper" to "object")),
            "WrapArr" to mapOf(SchemaDialect.TYPE_ID to mapOf("wrapper" to "array", "default" to "only")),
            "Absent" to mapOf("type" to "object"),
            "NotMap" to mapOf(SchemaDialect.TYPE_ID to "kind"),
            "Both" to mapOf(SchemaDialect.TYPE_ID to mapOf("property" to "kind", "wrapper" to "object")),
            "Neither" to mapOf(SchemaDialect.TYPE_ID to mapOf("default" to "card")),
            "BadWrap" to mapOf(SchemaDialect.TYPE_ID to mapOf("wrapper" to "xml")),
            "EmptyProp" to mapOf(SchemaDialect.TYPE_ID to mapOf("property" to "")),
            "BadDefault" to mapOf(SchemaDialect.TYPE_ID to mapOf("property" to "kind", "default" to "")),
            "NonStringDefault" to mapOf(SchemaDialect.TYPE_ID to mapOf("property" to "kind", "default" to 1)),
        )
        val schemas = Schemas(defs)
        schemas["Prop"]!!.wow.typeId.assert().isEqualTo(WowTypeId.Property("kind", null))
        val propDefault = schemas["PropDefault"]!!.wow.typeId as WowTypeId.Property
        propDefault.name.assert().isEqualTo("kind")
        propDefault.defaultId.assert().isEqualTo("card")
        val wrapObj = schemas["WrapObj"]!!.wow.typeId as WowTypeId.Wrapper
        wrapObj.kind.assert().isEqualTo("object")
        wrapObj.defaultId.assert().isNull()
        val wrapArr = schemas["WrapArr"]!!.wow.typeId as WowTypeId.Wrapper
        wrapArr.kind.assert().isEqualTo("array")
        wrapArr.defaultId.assert().isEqualTo("only")
        listOf(
            "Absent",
            "NotMap",
            "Both",
            "Neither",
            "BadWrap",
            "EmptyProp",
            "BadDefault",
            "NonStringDefault"
        ).forEach {
            schemas[it]!!.wow.typeId.assert().describedAs(it).isNull()
        }
    }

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
        Schemas.EMPTY.keys.assert().isEmpty()
        Schemas.EMPTY["Missing"].assert().isNull()
        SensitiveSchemas.isNullAlternative(mapOf("type" to "null")).assert().isTrue()
        SensitiveSchemas.isNullAlternative(mapOf("type" to "string")).assert().isFalse()
        SensitiveSchemas.isNullAlternative("not-a-map").assert().isFalse()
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
        schemas.of(mapOf(SchemaDialect.MASK to mapOf("keepPrefix" to "bad"))).wow.mask.assert().isNull()
        schemas.of(mapOf(SchemaDialect.MASK to mapOf("redact" to false))).wow.mask.assert().isNull()
        schemas.of(mapOf(SchemaDialect.MASK to mapOf("redact" to false, "keepPrefix" to 3))).wow.mask.assert().isNull()
        schemas.of(mapOf(SchemaDialect.MASK to mapOf("strategy" to "", "keepPrefix" to 3))).wow.mask.assert().isNull()
        schemas.of(mapOf(SchemaDialect.MASK to mapOf("redact" to true, "strategy" to 5))).wow.mask.assert().isNull()
        schemas.of(mapOf(SchemaDialect.TEMPORAL to mapOf("unit" to "days", "pattern" to ""))).wow.temporal
            .assert().isNull()
        schemas.of(mapOf(SchemaDialect.MASK to mapOf("keepPrefix" to 2))).wow.mask
            .assert().isEqualTo(WowMask.Keep(2, 0))
        schemas.of(mapOf(SchemaDialect.MASK to mapOf("keepSuffix" to 3))).wow.mask
            .assert().isEqualTo(WowMask.Keep(0, 3))
        schemas.of(mapOf(SchemaDialect.MASK to emptyMap<String, Any?>())).wow.mask.assert().isNull()
        schemas.of(mapOf(SchemaDialect.MONEY to mapOf("currencyField" to "ccy"))).wow.money
            .assert().isEqualTo(WowMoney(null, "ccy", null))
        schemas.of(mapOf("type" to 42)).types.assert().isEmpty()
    }

    @Test
    fun `children enumerates every walked subschema child and guards against ref cycles`() {
        val schemas = Schemas(
            mapOf(
                "Target" to mapOf("type" to "string"),
                "Composite" to mapOf(
                    "\$ref" to Manifest.schemaRef("Target"),
                    "allOf" to listOf(mapOf("type" to "object")),
                    "anyOf" to listOf(mapOf("type" to "null")),
                    "oneOf" to listOf(mapOf("type" to "integer")),
                    "properties" to mapOf("code" to mapOf("type" to "string")),
                    "items" to mapOf("type" to "boolean"),
                    "prefixItems" to listOf(mapOf("type" to "number")),
                    "additionalProperties" to mapOf("type" to "string"),
                ),
            ),
        )
        val composite = checkNotNull(schemas["Composite"])
        val children = composite.children()
        children.map { it::class.simpleName to it.pathFrom("root") }.assert().containsExactly(
            "Ref" to "root",
            "Part" to "root",
            "Alternative" to "root",
            "Alternative" to "root",
            "Property" to "root.code",
            "Item" to "root[]",
            "Item" to "root[]",
            "MapValue" to "root{}",
        )
        children.first().resolvingFrom(emptySet()).assert().containsExactly("Target")
        children.last().resolvingFrom(setOf("A")).assert().containsExactly("A")
        children.first { it is SchemaChild.Property }.pathFrom("").assert().isEqualTo("code")
        composite.children(resolving = setOf("Target")).none { it is SchemaChild.Ref }.assert().isTrue()
    }
}
