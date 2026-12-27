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

import me.ahoo.wow.manifest.SchemaDialect.Role
import me.ahoo.wow.manifest.SchemaDialectValues.AnyArray
import me.ahoo.wow.manifest.SchemaDialectValues.AnyBoolean
import me.ahoo.wow.manifest.SchemaDialectValues.AnyInteger
import me.ahoo.wow.manifest.SchemaDialectValues.AnyNumber
import me.ahoo.wow.manifest.SchemaDialectValues.AnyString
import me.ahoo.wow.manifest.SchemaDialectValues.Anything
import me.ahoo.wow.manifest.SchemaDialectValues.ArrayOf
import me.ahoo.wow.manifest.SchemaDialectValues.ClosedObject
import me.ahoo.wow.manifest.SchemaDialectValues.ConstTrue
import me.ahoo.wow.manifest.SchemaDialectValues.Count
import me.ahoo.wow.manifest.SchemaDialectValues.DocumentOnly
import me.ahoo.wow.manifest.SchemaDialectValues.EmptyObject
import me.ahoo.wow.manifest.SchemaDialectValues.MapOfValues
import me.ahoo.wow.manifest.SchemaDialectValues.NonEmptyString
import me.ahoo.wow.manifest.SchemaDialectValues.OneOfObjects
import me.ahoo.wow.manifest.SchemaDialectValues.Position
import me.ahoo.wow.manifest.SchemaDialectValues.PositiveNumber
import me.ahoo.wow.manifest.SchemaDialectValues.SchemaList
import me.ahoo.wow.manifest.SchemaDialectValues.SchemaMap
import me.ahoo.wow.manifest.SchemaDialectValues.SchemaObject
import me.ahoo.wow.manifest.SchemaDialectValues.SchemaOrBoolean
import me.ahoo.wow.manifest.SchemaDialectValues.SchemaOrFalse
import me.ahoo.wow.manifest.SchemaDialectValues.StringArray
import me.ahoo.wow.manifest.SchemaDialectValues.StringEnum
import me.ahoo.wow.manifest.SchemaDialectValues.StringMatching
import me.ahoo.wow.manifest.SchemaDialectValues.TypeNameOrList
import me.ahoo.wow.manifest.SchemaDialectValues.Value

/**
 * The single rule of the Manifest's `$defs` JSON Schema dialect (#10490): one keyword table both validates a runtime
 * schema tree ([problems]) and builds the JSON Schema definition published in [ManifestSchema] ([definition]), so the
 * code and the published schema cannot drift.
 */
internal object SchemaDialectCheck {
    internal const val DOC_REF = "see https://wow.ahoo.me/reference/schema-and-serialization#declaring-schemaoverrides"
    private const val WOW_PREFIX = SchemaDialect.WOW_PREFIX
    private val REF_PATTERN = Regex("^#/\\\$defs/")
    private val TIME_UNITS = listOf(
        "nanoseconds",
        "microseconds",
        "milliseconds",
        "seconds",
        "minutes",
        "hours",
        "days",
    )
    private val SENSITIVE_LEVELS = listOf("display", "confidential")
    private val JSON_READERS = listOf("own", "partial", "unwrapped")
    private val TYPE_ID_WRAPPERS = listOf("object", "array")

    /** One keyword of the dialect: its [role], how its value is checked and published ([value]). */
    class Keyword(val role: Role, val value: Value)

    /** The single source of truth for every dialect keyword, its [Role], and its value shape. */
    val TABLE: Map<String, Keyword> = linkedMapOf(
        "\$ref" to Keyword(Role.REFERENCE, StringMatching(REF_PATTERN, "a #/\$defs/<key> reference")),
        "type" to Keyword(Role.SHAPE, TypeNameOrList),
        "enum" to Keyword(Role.SHAPE, AnyArray(minItems = 1)),
        "const" to Keyword(Role.SHAPE, Anything),
        "properties" to Keyword(Role.SHAPE, SchemaMap),
        "items" to Keyword(Role.SHAPE, SchemaOrFalse),
        "additionalProperties" to Keyword(Role.SHAPE, SchemaOrBoolean),
        "propertyNames" to Keyword(Role.SHAPE, SchemaObject),
        "prefixItems" to Keyword(Role.POSITION, SchemaList),
        "allOf" to Keyword(Role.PART, SchemaList),
        "anyOf" to Keyword(Role.ALTERNATIVE, SchemaList),
        "oneOf" to Keyword(Role.ALTERNATIVE, SchemaList),
        "required" to Keyword(Role.STRUCTURE, StringArray(unique = true)),
        SchemaDialect.TYPE_ID to Keyword(
            Role.STRUCTURE,
            OneOfObjects(
                listOf(
                    ClosedObject(
                        mapOf("property" to NonEmptyString, "default" to NonEmptyString),
                        required = listOf("property"),
                    ),
                    ClosedObject(
                        mapOf("wrapper" to StringEnum(TYPE_ID_WRAPPERS), "default" to NonEmptyString),
                        required = listOf("wrapper"),
                    ),
                ),
                shapesDescription = "{property, default?} or {wrapper, default?}",
            ),
        ),
        "\$comment" to Keyword(Role.ANNOTATION, AnyString),
        "title" to Keyword(Role.ANNOTATION, AnyString),
        "description" to Keyword(Role.ANNOTATION, AnyString),
        SchemaDialect.ENUM_DESCRIPTIONS to Keyword(Role.ANNOTATION, MapOfValues(NonEmptyString, minProperties = 1)),
        "default" to Keyword(Role.ANNOTATION, Anything),
        "examples" to Keyword(Role.ANNOTATION, AnyArray(minItems = 0)),
        "deprecated" to Keyword(Role.ANNOTATION, AnyBoolean),
        "readOnly" to Keyword(Role.ANNOTATION, AnyBoolean),
        "writeOnly" to Keyword(Role.ANNOTATION, AnyBoolean),
        "minLength" to Keyword(Role.LOWER_BOUND, Count),
        "minItems" to Keyword(Role.LOWER_BOUND, Count),
        "minProperties" to Keyword(Role.LOWER_BOUND, Count),
        "minimum" to Keyword(Role.LOWER_BOUND, AnyNumber),
        "exclusiveMinimum" to Keyword(Role.LOWER_BOUND, AnyNumber),
        "maxLength" to Keyword(Role.UPPER_BOUND, Count),
        "maxItems" to Keyword(Role.UPPER_BOUND, Count),
        "maxProperties" to Keyword(Role.UPPER_BOUND, Count),
        "maximum" to Keyword(Role.UPPER_BOUND, AnyNumber),
        "exclusiveMaximum" to Keyword(Role.UPPER_BOUND, AnyNumber),
        "pattern" to Keyword(Role.CONSTRAINT, AnyString),
        "multipleOf" to Keyword(Role.CONSTRAINT, PositiveNumber),
        "format" to Keyword(Role.FORMAT, AnyString),
        "uniqueItems" to Keyword(Role.UNIQUE, AnyBoolean),
        SchemaDialect.CLASS to Keyword(Role.WOW_CLASS, NonEmptyString),
        SchemaDialect.GIVEN_UP to Keyword(Role.WOW_CLASS, StringArray(minItems = 1, unique = true)),
        SchemaDialect.JSON_ALIAS to Keyword(
            Role.WOW_CLASS,
            MapOfValues(StringArray(minItems = 1, unique = true), minProperties = 1),
        ),
        SchemaDialect.JSON_READER to Keyword(Role.WOW_CLASS, StringEnum(JSON_READERS)),
        SchemaDialect.SENSITIVE to Keyword(
            Role.WOW_VALUE,
            ClosedObject(mapOf("level" to StringEnum(SENSITIVE_LEVELS)), required = listOf("level")),
        ),
        SchemaDialect.MASK to Keyword(
            Role.WOW_VALUE,
            OneOfObjects(
                listOf(
                    ClosedObject(
                        mapOf("keepPrefix" to Count, "keepSuffix" to Count),
                        minProperties = 1,
                    ),
                    ClosedObject(mapOf("redact" to ConstTrue), required = listOf("redact")),
                    ClosedObject(mapOf("strategy" to NonEmptyString), required = listOf("strategy")),
                ),
                shapesDescription = "{keepPrefix, keepSuffix}, {redact: true}, or {strategy}",
            ),
        ),
        SchemaDialect.TEMPORAL to Keyword(
            Role.WOW_VALUE,
            OneOfObjects(
                listOf(
                    ClosedObject(mapOf("unit" to StringEnum(TIME_UNITS)), required = listOf("unit")),
                    ClosedObject(mapOf("pattern" to NonEmptyString), required = listOf("pattern")),
                ),
                shapesDescription = "{unit} or {pattern}",
            ),
        ),
        SchemaDialect.DECIMAL to Keyword(
            Role.WOW_VALUE,
            ClosedObject(mapOf("scale" to AnyInteger), required = listOf("scale")),
        ),
        SchemaDialect.MONEY to Keyword(
            Role.WOW_VALUE,
            ClosedObject(
                mapOf("currency" to AnyString, "currencyField" to AnyString, "scale" to AnyInteger),
                oneOfRequired = listOf("currency", "currencyField"),
            ),
        ),
        SchemaDialect.DURATION to Keyword(
            Role.WOW_VALUE,
            ClosedObject(mapOf("unit" to StringEnum(TIME_UNITS)), required = listOf("unit")),
        ),
        SchemaDialect.REFERENCE to Keyword(
            Role.WOW_VALUE,
            ClosedObject(
                mapOf(
                    "aggregate" to NonEmptyString,
                    "context" to NonEmptyString,
                    "tenantField" to NonEmptyString,
                ),
                required = listOf("aggregate"),
            ),
        ),
        SchemaDialect.ALIAS to Keyword(Role.WOW_QUERY, StringArray(minItems = 1, nonEmptyItems = true)),
        SchemaDialect.TEXT to Keyword(Role.WOW_QUERY, EmptyObject),
        SchemaDialect.INDEX to Keyword(
            Role.WOW_QUERY,
            ArrayOf(
                ClosedObject(
                    mapOf(
                        "name" to NonEmptyString,
                        "keys" to StringArray(minItems = 1, nonEmptyItems = true),
                        "descending" to StringArray(minItems = 1, unique = true, nonEmptyItems = true),
                    ),
                    required = listOf("name", "keys"),
                ),
            ),
        ),
        "\$schema" to Keyword(Role.DOCUMENT, DocumentOnly),
        "\$id" to Keyword(Role.DOCUMENT, DocumentOnly),
        "\$defs" to Keyword(Role.DOCUMENT, DocumentOnly),
    )

    /** What puts [schema] outside the dialect at [place]; empty when valid. */
    fun problems(schema: Any?, place: String, later: ((String) -> Unit)?): List<String> {
        val out = mutableListOf<String>()
        checkSchema(schema, place, Position.ROOT, later, out)
        return out
    }

    /** The published JSON Schema definition of one payload schema (`ManifestSchema.SCHEMA`). */
    fun definition(): Map<String, Any?> {
        val properties = linkedMapOf<String, Any?>()
        TABLE.forEach { (name, keyword) ->
            if (keyword.role != Role.DOCUMENT) {
                properties[name] = keyword.value.toSchema()
            }
        }
        return linkedMapOf(
            "type" to "object",
            "description" to "A payload schema in Wow's closed JSON Schema 2020-12 dialect.",
            "properties" to properties,
            "patternProperties" to linkedMapOf("^$WOW_PREFIX" to linkedMapOf<String, Any?>()),
            "additionalProperties" to false,
        )
    }

    /** Single-subschema keywords of the dialect (`items`, `additionalProperties`, `propertyNames`). */
    fun singleSubschemaKeywords(): Set<String> = TABLE.entries
        .filter { (_, kw) -> kw.role != Role.DOCUMENT && kw.value.childShape == "one" }
        .mapTo(LinkedHashSet()) { it.key }

    /** Child-schema multiplicity of every non-document dialect keyword (`one`, `list`, `named`, `value`). */
    fun childShapes(): Map<String, String> = TABLE.entries
        .filter { (_, kw) -> kw.role != Role.DOCUMENT }
        .associate { (name, kw) -> name to kw.value.childShape }

    fun checkSchema(
        schema: Any?,
        place: String,
        position: Position,
        later: ((String) -> Unit)?,
        out: MutableList<String>,
    ) {
        if (schema == true) {
            out += "${prefix(place)}is true, where a schema object belongs: write {}"
            return
        }
        if (schema == false) {
            out += "${prefix(place)}is false, where a schema object belongs: ${noValueRemedy(position)}"
            return
        }
        if (schema !is Map<*, *>) {
            out += "${prefix(place)}is ${SchemaDialectValues.describe(schema)}, where a schema object belongs"
            return
        }
        if (isNegatedEmptySchema(schema)) {
            out += "${prefix(place)}uses {\"not\": {}}, which is outside the Manifest's schema dialect: " +
                noValueRemedy(position)
            return
        }
        schema.forEach { (rawKey, value) ->
            val key = rawKey.toString()
            val entryPlace = if (place.isEmpty()) key else "$place.$key"
            val spec = TABLE[key]
            when {
                spec != null -> spec.value.check(value, entryPlace, later, out)
                key.startsWith(WOW_PREFIX) -> {
                    val message = "$entryPlace: unknown Wow keyword '$key' is not in this version's schema dialect"
                    if (later != null) later(message) else out += "$message ($DOC_REF)"
                }

                else -> out += "$entryPlace: '$key' is no keyword of the Manifest's schema dialect ($DOC_REF)"
            }
        }
    }

    private fun isNegatedEmptySchema(schema: Map<*, *>): Boolean =
        schema.size == 1 && schema["not"].let { it is Map<*, *> && it.isEmpty() }

    private fun noValueRemedy(position: Position): String = when (position) {
        Position.PROPERTY -> "leave the property out"
        Position.LIST_ENTRY -> "leave that entry out"
        Position.ITEMS, Position.ADDITIONAL_PROPERTIES -> "write false"
        Position.ROOT, Position.SINGLE_OBJECT -> "omit the unreachable branch or write a schema object"
    }

    private fun prefix(place: String): String = if (place.isEmpty()) "" else "$place "
}
