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

package me.ahoo.wow.manifest.tools

import com.fasterxml.jackson.annotation.JsonFormat
import me.ahoo.wow.manifest.tools.WireTypes.JsonType

/**
 * The values a `@JsonFormat` makes Wow's JSON write otherwise than their schemas describe them (#7524): the generator
 * describes a platform value by its class ([WireTypes.SCALARS]) and an enumeration by its names, and reads no
 * `@JsonFormat`, so a shape that writes another JSON type (an `Instant` as a number, a `BigDecimal` or a `Long` as a
 * string, an enumeration as its index) or a pattern that writes a temporal value or a number in its own text would make
 * the schema state what no writer writes, which the views, the clients and the queries read. The build refuses such a
 * value, naming its path, as it refuses the other shapes it cannot describe. A shape that writes what the schema says
 * (a string as a string, a number as a number) and a pattern on text are what the schema describes, and pass.
 */
internal object FormatShapes {
    /** The shapes Jackson writes as a JSON number. */
    private val NUMBERS = setOf(JsonFormat.Shape.NUMBER, JsonFormat.Shape.NUMBER_INT, JsonFormat.Shape.NUMBER_FLOAT)

    /** The JSON a shape writes a value as, in a message; null for a shape that leaves the value as it is. */
    private fun writtenAs(shape: JsonFormat.Shape): String? = when (shape) {
        in NUMBERS -> "a number"
        JsonFormat.Shape.STRING -> "a string"
        JsonFormat.Shape.BOOLEAN -> "a boolean"
        JsonFormat.Shape.ARRAY -> "an array"
        JsonFormat.Shape.OBJECT, JsonFormat.Shape.POJO -> "an object"
        else -> null
    }

    /** What the schema of a scalar of the JSON [type] describes it as, in a message. */
    private fun describedAs(type: JsonType): String = when (type) {
        JsonType.INTEGER, JsonType.NUMBER -> "a number"
        JsonType.STRING -> "a string"
        JsonType.BOOLEAN -> "a boolean"
    }

    /** Why Wow's JSON writes a value of [type] in [format] otherwise than its schema describes it; null when it does not. */
    fun problemOf(type: Class<*>, format: JsonFormat.Value): String? {
        val shape = format.shape
        val written = writtenAs(shape)
        if (type.isEnum) {
            return written?.takeIf { shape != JsonFormat.Shape.STRING }?.let {
                "@JsonFormat(shape = $shape) writes it as $it, which its schema describes by its names"
            }
        }
        val scalar = WireTypes.SCALARS[type] ?: return objectProblemOf(type, shape, written)
        val described = describedAs(scalar.type)
        if (written != null && written != described) {
            return "@JsonFormat(shape = $shape) writes it as $written, which its schema describes as $described"
        }
        val formatted = scalar.format != null || scalar.type != JsonType.STRING || isTemporal(type)
        return if (format.hasPattern() && formatted) {
            "@JsonFormat(pattern = \"${format.pattern}\") writes it in its own text, which its schema does not describe"
        } else {
            null
        }
    }

    /**
     * Why a value of the class [type], which its schema describes as an object, is written as [written] in [shape]:
     * a bean of `shape = ARRAY`, its properties' values in an array, say. A container is its elements' (a list's
     * `@JsonFormat` is its elements'), and a platform class's own schema is its own.
     */
    private fun objectProblemOf(type: Class<*>, shape: JsonFormat.Shape, written: String?): String? {
        val described = !type.isArray && !Collection::class.java.isAssignableFrom(type) &&
            !Map::class.java.isAssignableFrom(type) && !WireTypes.isPlatform(type)
        return if (described && written != null && written != "an object") {
            "@JsonFormat(shape = $shape) writes it as $written, which its schema describes as an object"
        } else {
            null
        }
    }

    /** The `@JsonFormat` the class [type] declares, which Jackson writes it in wherever it is held; null for none. */
    private fun classFormatOf(type: Class<*>): JsonFormat.Value? =
        type.getAnnotation(JsonFormat::class.java)?.let(JsonFormat.Value::from)
            ?.takeIf { it.shape != JsonFormat.Shape.ANY || it.hasPattern() }

    /**
     * Whether [type] is a date or a time of no format of its own (a `LocalDateTime`, a `YearMonth`), which a pattern
     * writes in another text than the one its class reads; a `Date` or a `Calendar` has its format, `date-time`.
     */
    private fun isTemporal(type: Class<*>): Boolean = type.name.startsWith("java.time.")

    /**
     * Where the [roots], the classes a fragment refers to, hold a value a `@JsonFormat` writes otherwise than its schema
     * describes it ([problemOf]), each named by its path and its class; a class or a property whose schema the module
     * declares ([declared], the keys of `wow { schemaOverrides }`) is not looked into.
     */
    fun problems(roots: Collection<Class<*>>, declared: Set<String>): List<String> = buildList {
        val walk = WrittenTypes { step ->
            (step.type.name in declared || step.property in declared).also { skipped ->
                val format = step.format ?: classFormatOf(step.type)
                val problem = format?.takeUnless { skipped }?.let { problemOf(step.type, it) }
                problem?.let { add("${step.path} (${step.type.name}): $it") }
            }
        }
        roots.distinct().forEach(walk::walk)
    }.distinct()

    /** The failure of [problems], naming each and the two ways out. */
    fun problem(problems: List<String>): String =
        "Values a @JsonFormat writes otherwise than their schemas describe them: ${problems.joinToString("; ")}. " +
            "Remove the @JsonFormat, so Wow's JSON writes the value as its schema says, or declare the property's " +
            "schema as it is written in wow { schemaOverrides.put(\"<the class's binary name>#<the property>\", " +
            "\"<JSON Schema>\") }."
}
