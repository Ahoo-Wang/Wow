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

import java.math.BigDecimal

/**
 * Value-shape rules shared by [SchemaDialectCheck] for runtime validation and JSON Schema generation (#10490).
 */
internal object SchemaDialectValues {
    private const val SCHEMA_REF = "#/\$defs/${ManifestSchema.SCHEMA}"
    private val TYPE_NAMES = listOf("null", "boolean", "object", "array", "number", "integer", "string")
    private val TYPE_NAME_SET = TYPE_NAMES.toSet()

    /** Where a schema sits, deciding what remedy to suggest for `false` or `{"not": {}}`. */
    enum class Position {
        ROOT,
        PROPERTY,
        LIST_ENTRY,
        SINGLE_OBJECT,
        ITEMS,
        ADDITIONAL_PROPERTIES,
    }

    /** A keyword value's shape: validates a runtime tree AND emits its JSON Schema 2020-12 description. */
    sealed interface Value {
        /** Child-schema multiplicity for `TypeScriptManifestDefinitionsTest`: `"one"`, `"list"`, `"named"`, `"value"`. */
        val childShape: String get() = "value"

        /** JSON Schema 2020-12 describing valid values of this keyword. */
        fun toSchema(): Map<String, Any?>

        /** Appends problems for [value] at [place] to [out], telling unknown `x-wow-*` keywords to [later] when non-null. */
        fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>)
    }

    data object Anything : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf()
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) = Unit
    }

    data object AnyString : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf("type" to "string")
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (value !is String) out += "$place must be a string, got ${typeOf(value)}"
        }
    }

    data object NonEmptyString : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf("type" to "string", "minLength" to 1)
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (value !is String || value.isEmpty()) out += "$place must be a non-empty string, got ${typeOf(value)}"
        }
    }

    class StringMatching(private val pattern: Regex, private val label: String) : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf("type" to "string", "pattern" to pattern.pattern)
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (value !is String || !pattern.containsMatchIn(value)) {
                out += "$place must be $label, got ${describe(value)}"
            }
        }
    }

    data object AnyBoolean : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf("type" to "boolean")
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (value !is Boolean) out += "$place must be a boolean, got ${typeOf(value)}"
        }
    }

    data object ConstTrue : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf("const" to true)
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (value != true) out += "$place must be true, got ${describe(value)}"
        }
    }

    data object AnyNumber : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf("type" to "number")
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (finiteNumber(value) == null) out += "$place must be a number, got ${typeOf(value)}"
        }
    }

    data object PositiveNumber : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf("type" to "number", "exclusiveMinimum" to 0)
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            val number = finiteNumber(value)
            if (number == null || number.signum() <= 0) {
                out += "$place must be a number greater than 0, got ${describe(value)}"
            }
        }
    }

    data object AnyInteger : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf("type" to "integer")
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (integralNumber(value) == null) out += "$place must be an integer, got ${describe(value)}"
        }
    }

    data object Count : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf("type" to "integer", "minimum" to 0)
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            val n = integralNumber(value)
            if (n == null || n.signum() < 0) {
                out += "$place must be a non-negative integer, got ${describe(value)}"
            }
        }
    }

    class StringEnum(private val allowed: List<String>) : Value {
        private val set = allowed.toSet()
        override fun toSchema(): Map<String, Any?> = linkedMapOf("enum" to allowed)
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            when {
                value !is String -> out += "$place must be one of ${allowed.joinToString(", ")}, got ${describe(value)}"
                value !in set && later != null -> later(
                    "$place: unknown value \"$value\" (known: ${allowed.joinToString(", ")})",
                )
                value !in set -> out += "$place must be one of ${allowed.joinToString(", ")}, got \"$value\""
            }
        }
    }

    data object TypeNameOrList : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf(
            "anyOf" to listOf(
                linkedMapOf("enum" to TYPE_NAMES),
                linkedMapOf(
                    "type" to "array",
                    "items" to linkedMapOf("enum" to TYPE_NAMES),
                    "minItems" to 1,
                    "uniqueItems" to true,
                ),
            ),
        )

        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            when (value) {
                is String -> if (value !in TYPE_NAME_SET) {
                    out += "$place must be one of ${TYPE_NAMES.joinToString(", ")}, got \"$value\""
                }

                is List<*> -> {
                    if (value.isEmpty()) {
                        out += "$place must not be empty"
                        return
                    }
                    val seen = hashSetOf<String>()
                    value.forEachIndexed { i, item ->
                        if (item !is String || item !in TYPE_NAME_SET) {
                            out += "$place[$i] must be one of ${TYPE_NAMES.joinToString(", ")}, got ${describe(item)}"
                        } else if (!seen.add(item)) {
                            out += "$place[$i] repeats type \"$item\""
                        }
                    }
                }

                else -> out += "$place must be a JSON type name or array of type names, got ${typeOf(value)}"
            }
        }
    }

    class AnyArray(private val minItems: Int) : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf<String, Any?>("type" to "array").apply {
            if (minItems > 0) put("minItems", minItems)
        }

        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (value !is List<*>) {
                out += "$place must be an array, got ${typeOf(value)}"
            } else if (value.size < minItems) {
                out += "$place must have at least $minItems item(s)"
            }
        }
    }

    class StringArray(
        private val minItems: Int = 0,
        private val unique: Boolean = false,
        private val nonEmptyItems: Boolean = false,
    ) : Value {
        override fun toSchema(): Map<String, Any?> {
            val item = linkedMapOf<String, Any?>("type" to "string").apply {
                if (nonEmptyItems) put("minLength", 1)
            }
            return linkedMapOf<String, Any?>("type" to "array", "items" to item).apply {
                if (minItems > 0) put("minItems", minItems)
                if (unique) put("uniqueItems", true)
            }
        }

        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (value !is List<*>) {
                out += "$place must be an array of strings, got ${typeOf(value)}"
                return
            }
            if (value.size < minItems) out += "$place must have at least $minItems item(s)"
            val seen = hashSetOf<String>()
            value.forEachIndexed { i, item ->
                if (item !is String || (nonEmptyItems && item.isEmpty())) {
                    val kind = if (nonEmptyItems) "non-empty string" else "string"
                    out += "$place[$i] must be a $kind, got ${describe(item)}"
                } else if (unique && !seen.add(item)) {
                    out += "$place[$i] repeats \"$item\""
                }
            }
        }
    }

    class MapOfValues(
        private val entry: Value,
        private val minProperties: Int = 0,
    ) : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf<String, Any?>(
            "type" to "object",
            "additionalProperties" to entry.toSchema(),
        ).apply {
            if (minProperties > 0) put("minProperties", minProperties)
        }

        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (value !is Map<*, *>) {
                out += "$place must be an object, got ${typeOf(value)}"
                return
            }
            if (value.size < minProperties) out += "$place must have at least $minProperties entry(s)"
            value.forEach { (k, v) -> entry.check(v, "$place.$k", later, out) }
        }
    }

    data object EmptyObject : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf("type" to "object", "maxProperties" to 0)
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            when {
                value !is Map<*, *> -> out += "$place must be an empty object {}, got ${describe(value)}"
                value.isNotEmpty() && later != null -> later(
                    "$place: unknown properties ${value.keys.joinToString(", ")}",
                )
                value.isNotEmpty() -> out += "$place must be an empty object {}, got ${describe(value)}"
            }
        }
    }

    class ClosedObject(
        internal val properties: Map<String, Value>,
        private val required: List<String> = emptyList(),
        private val oneOfRequired: List<String> = emptyList(),
        private val minProperties: Int = 0,
    ) : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf<String, Any?>(
            "type" to "object",
            "properties" to properties.mapValuesTo(LinkedHashMap()) { it.value.toSchema() },
        ).apply {
            if (required.isNotEmpty()) put("required", required)
            if (oneOfRequired.isNotEmpty()) {
                put("oneOf", oneOfRequired.map { linkedMapOf("required" to listOf(it)) })
            }
            if (minProperties > 0) put("minProperties", minProperties)
            put("additionalProperties", false)
        }

        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (value !is Map<*, *>) {
                out += "$place must be an object, got ${typeOf(value)}"
                return
            }
            if (minProperties > 0 && value.keys.count { it.toString() in properties } < minProperties) {
                out += "$place must set at least $minProperties property(s) of ${properties.keys.joinToString(", ")}"
            }
            required.filter { it !in value }.forEach { out += "$place is missing required property \"$it\"" }
            if (oneOfRequired.isNotEmpty() && oneOfRequired.count { it in value } != 1) {
                out += "$place must set exactly one of ${oneOfRequired.joinToString(", ")}"
            }
            value.forEach { (k, v) ->
                val name = k.toString()
                val spec = properties[name]
                when {
                    spec != null -> spec.check(v, "$place.$name", later, out)
                    later != null -> later("$place: unknown property \"$name\"")
                    else -> out += "$place has unknown property \"$name\""
                }
            }
        }
    }

    class OneOfObjects(
        private val branches: List<ClosedObject>,
        private val shapesDescription: String,
    ) : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf("oneOf" to branches.map { it.toSchema() })
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (value !is Map<*, *>) {
                out += "$place must be an object, got ${typeOf(value)}"
                return
            }
            val matched = branches.mapNotNull { branch ->
                val branchWarnings = mutableListOf<String>()
                val branchErrors = mutableListOf<String>()
                branch.check(value, place, later?.let { { msg -> branchWarnings += msg } }, branchErrors)
                branchWarnings.takeIf { branchErrors.isEmpty() }
            }
            if (matched.size == 1) {
                matched.single().forEach { later?.invoke(it) }
                return
            }
            if (matched.isEmpty() && later != null && isFutureVariant(value, place, later)) {
                later("$place: unrecognized shape (known: $shapesDescription)")
                return
            }
            out += "$place must match one of $shapesDescription"
        }

        private fun isFutureVariant(value: Map<*, *>, place: String, later: (String) -> Unit): Boolean =
            value.isNotEmpty() && knownKeysValid(value, place, later)

        private fun knownKeysValid(value: Map<*, *>, place: String, later: (String) -> Unit): Boolean {
            val allKnown = branches.flatMap { it.properties.entries }.associate { it.key to it.value }
            return value.entries.all { (k, v) ->
                val spec = allKnown[k.toString()] ?: return@all true
                val errs = mutableListOf<String>()
                spec.check(v, "$place.$k", later, errs)
                errs.isEmpty()
            }
        }
    }

    class ArrayOf(private val item: Value) : Value {
        override fun toSchema(): Map<String, Any?> = linkedMapOf("type" to "array", "items" to item.toSchema())
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (value !is List<*>) {
                out += "$place must be an array, got ${typeOf(value)}"
                return
            }
            value.forEachIndexed { i, elem -> item.check(elem, "$place[$i]", later, out) }
        }
    }

    data object SchemaObject : Value {
        override val childShape: String = "one"
        override fun toSchema(): Map<String, Any?> = linkedMapOf("\$ref" to SCHEMA_REF)
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) =
            SchemaDialectCheck.checkSchema(value, place, Position.SINGLE_OBJECT, later, out)
    }

    data object SchemaOrFalse : Value {
        override val childShape: String = "one"
        override fun toSchema(): Map<String, Any?> = linkedMapOf(
            "anyOf" to listOf(linkedMapOf("\$ref" to SCHEMA_REF), linkedMapOf("const" to false)),
        )

        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (value == false) return
            if (value == true) {
                out += "$place is true: leave items out"
                return
            }
            SchemaDialectCheck.checkSchema(value, place, Position.ITEMS, later, out)
        }
    }

    data object SchemaOrBoolean : Value {
        override val childShape: String = "one"
        override fun toSchema(): Map<String, Any?> = linkedMapOf(
            "anyOf" to listOf(linkedMapOf("\$ref" to SCHEMA_REF), linkedMapOf("type" to "boolean")),
        )

        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (value is Boolean) return
            SchemaDialectCheck.checkSchema(value, place, Position.ADDITIONAL_PROPERTIES, later, out)
        }
    }

    data object SchemaMap : Value {
        override val childShape: String = "named"
        override fun toSchema(): Map<String, Any?> = linkedMapOf(
            "type" to "object",
            "additionalProperties" to linkedMapOf("\$ref" to SCHEMA_REF),
        )

        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (value !is Map<*, *>) {
                out += "$place must be an object of property schemas, got ${typeOf(value)}"
                return
            }
            value.forEach { (k, v) -> SchemaDialectCheck.checkSchema(v, "$place.$k", Position.PROPERTY, later, out) }
        }
    }

    data object SchemaList : Value {
        override val childShape: String = "list"
        override fun toSchema(): Map<String, Any?> = linkedMapOf(
            "type" to "array",
            "items" to linkedMapOf("\$ref" to SCHEMA_REF),
            "minItems" to 1,
        )

        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            if (value !is List<*>) {
                out += "$place must be an array of schema objects, got ${typeOf(value)}"
                return
            }
            if (value.isEmpty()) {
                out += "$place must not be empty"
                return
            }
            value.forEachIndexed { i, child ->
                SchemaDialectCheck.checkSchema(child, "$place[$i]", Position.LIST_ENTRY, later, out)
            }
        }
    }

    data object DocumentOnly : Value {
        override fun toSchema(): Map<String, Any?> = error("Document keywords do not belong in a definition schema")
        override fun check(value: Any?, place: String, later: ((String) -> Unit)?, out: MutableList<String>) {
            out += "$place is a document keyword, not allowed inside a definition (${SchemaDialectCheck.DOC_REF})"
        }
    }

    fun finiteNumber(value: Any?): BigDecimal? = when (value) {
        is BigDecimal -> value
        is Int -> BigDecimal.valueOf(value.toLong())
        is Long -> BigDecimal.valueOf(value)
        is Short -> BigDecimal.valueOf(value.toLong())
        is Byte -> BigDecimal.valueOf(value.toLong())
        is Double -> if (value.isFinite()) BigDecimal.valueOf(value) else null
        is Float -> if (value.isFinite()) BigDecimal.valueOf(value.toDouble()) else null
        is Number -> runCatching { BigDecimal(value.toString()) }.getOrNull()
        else -> null
    }

    fun integralNumber(value: Any?): BigDecimal? =
        finiteNumber(value)?.takeIf { it.stripTrailingZeros().scale() <= 0 }

    fun typeOf(value: Any?): String = when (value) {
        null -> "null"
        is Boolean -> "boolean"
        is Double -> if (value.isFinite()) "number" else "non-finite number ($value)"
        is Float -> if (value.isFinite()) "number" else "non-finite number ($value)"
        is Number -> "number"
        is String -> "string"
        is List<*> -> "array"
        is Map<*, *> -> "object"
        else -> value.javaClass.simpleName
    }

    fun describe(value: Any?): String = when (value) {
        is String -> "\"$value\""
        is Boolean, is Number, null -> value.toString()
        else -> typeOf(value)
    }
}
