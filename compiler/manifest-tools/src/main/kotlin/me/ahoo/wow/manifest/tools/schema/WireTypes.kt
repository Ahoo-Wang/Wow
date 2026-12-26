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

package me.ahoo.wow.manifest.tools.schema

import com.github.victools.jsonschema.generator.CustomDefinition
import com.github.victools.jsonschema.generator.CustomPropertyDefinition
import com.github.victools.jsonschema.generator.CustomPropertyDefinitionProvider
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.impl.module.SimpleTypeModule
import me.ahoo.wow.manifest.tools.codegen.StateViewSources
import me.ahoo.wow.manifest.tools.model.KotlinMembers
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * How a schema names the JVM type of a value, in both directions: [SchemaIntrospector] writes a schema's `format` and
 * `x-wow-class` from a class, and [StateViewSources] reads the Kotlin type of a view's field back from them.
 *
 * - A platform value class written as a scalar has the JSON type and format [SCALARS] gives it.
 * - A `format` names a value a plain JSON type does not tell apart ([FORMATS]): a 32-bit or a 64-bit integer, a
 *   float, a big integer, an exact decimal, an instant, a date, a time with its offset, a duration, a UUID, a URI,
 *   Base64 bytes.
 *   Each format reads back as one type ([TYPES]): `date-time` as an `Instant`, say.
 * - `x-wow-class` ([CLASS_KEYWORD]) names the class, by its JVM binary name, whenever the JSON type and the format do not
 *   ([isNamed]): an application's class (an object, an enumeration, a polymorphic type) and a platform value class
 *   that is not the one its format reads back as (a `Short`, an `OffsetDateTime`, a `LocalDateTime`). A
 *   parameterized class is named with its arguments, as the definitions' keys are: `a.b.Page(a.b.Item)`.
 * - A `Set` is an array of `uniqueItems` ([UNIQUE_ITEMS]), read back as a `Set`.
 */
internal object WireTypes {
    const val CLASS_KEYWORD = me.ahoo.wow.manifest.CLASS_KEYWORD
    const val FORMAT = "format"
    const val UNIQUE_ITEMS = "uniqueItems"

    private const val INT32 = "int32"
    private const val INT64 = "int64"
    private const val FLOAT = "float"
    private const val BIGINT = "bigint"
    private const val DECIMAL = "decimal"

    /** The width formats that tell an `integer` schema's range (`int32`, `int64`, `bigint`). */
    val INTEGER_FORMATS: Set<String> = setOf(INT32, INT64, BIGINT)

    /** The range of a `Double`, a `number` of no format ([rangeOf]); as a format, OpenAPI's name of the same range. */
    private const val DOUBLE = "double"

    /** The ranges of a `Byte`, a `Short` and a `Year`, which a schema writes as an `int32` ([NARROWER]). */
    private const val INT8 = "int8"
    private const val INT16 = "int16"
    private const val YEAR = "year"

    /**
     * The ranges of Kotlin's unsigned numbers, which a schema writes as the narrowest signed format that holds them,
     * with their class and their bounds ([NARROWER], [BOUNDS]): a `UByte` and a `UShort` an `int32`, a `UInt` an
     * `int64`, a `ULong` a `bigint` (#7679).
     */
    private const val UINT8 = "uint8"
    private const val UINT16 = "uint16"
    private const val UINT32 = "uint32"
    private const val UINT64 = "uint64"
    private const val TYPE = "type"
    private const val NULL_TYPE = "null"
    private const val DATE_TIME = "date-time"
    private const val DATE = "date"
    private const val TIME = "time"
    private const val DURATION = "duration"
    private const val UUID = "uuid"
    private const val URI = "uri"
    private const val BYTE = "byte"

    /** A schema's JSON type of a scalar value. */
    enum class JsonType(val keyword: String) {
        STRING("string"),
        INTEGER("integer"),
        NUMBER("number"),
        BOOLEAN("boolean"),
    }

    /** How Wow's JSON writes a value of a platform class: a scalar of [type], told apart by its [format] if any. */
    data class Scalar(val type: JsonType, val format: String? = null)

    private val INT32_SCALAR = Scalar(JsonType.INTEGER, INT32)
    private val INT64_SCALAR = Scalar(JsonType.INTEGER, INT64)
    private val BIGINT_SCALAR = Scalar(JsonType.INTEGER, BIGINT)
    private val STRING_SCALAR = Scalar(JsonType.STRING)
    private val BOOLEAN_SCALAR = Scalar(JsonType.BOOLEAN)

    /**
     * The platform classes a state, a command or an event holds as a scalar, as Wow's JSON (`WowJson`) writes them,
     * with their schema's type and format: the one place both come from. [SchemaIntrospector] describes each by it
     * ([module]), ahead of the schema generator's own list, which describes some of them as objects (a `YearMonth` as
     * `{year, month}`, written `"2026-01"`), and a `Byte` as a string. A class matches by itself, not by a subclass.
     * `WireScalarsTest` writes a value of each with `WowJson` and compares, so an entry without a value there fails
     * it, and so does a class written otherwise. Every entry is part of the contract: another platform class written
     * as a scalar (a `Charset`, an `AtomicLong`, a `Path`) has no entry, and a property holding it is refused
     * ([SchemaOverrides]), naming it.
     */
    val SCALARS: Map<Class<*>, Scalar> = mapOf(
        Boolean::class.javaPrimitiveType!! to BOOLEAN_SCALAR,
        java.lang.Boolean::class.java to BOOLEAN_SCALAR,
        Int::class.javaPrimitiveType!! to INT32_SCALAR,
        java.lang.Integer::class.java to INT32_SCALAR,
        Short::class.javaPrimitiveType!! to INT32_SCALAR,
        java.lang.Short::class.java to INT32_SCALAR,
        Byte::class.javaPrimitiveType!! to INT32_SCALAR,
        java.lang.Byte::class.java to INT32_SCALAR,
        java.time.Year::class.java to INT32_SCALAR,
        Long::class.javaPrimitiveType!! to INT64_SCALAR,
        java.lang.Long::class.java to INT64_SCALAR,
        java.math.BigInteger::class.java to BIGINT_SCALAR,
        // Kotlin's unsigned numbers, as Wow's JSON writes and reads them: unsigned, each its range ([BOUNDS]).
        UByte::class.java to INT32_SCALAR,
        UShort::class.java to INT32_SCALAR,
        UInt::class.java to INT64_SCALAR,
        ULong::class.java to BIGINT_SCALAR,
        Float::class.javaPrimitiveType!! to Scalar(JsonType.NUMBER, FLOAT),
        java.lang.Float::class.java to Scalar(JsonType.NUMBER, FLOAT),
        Double::class.javaPrimitiveType!! to Scalar(JsonType.NUMBER),
        java.lang.Double::class.java to Scalar(JsonType.NUMBER),
        java.math.BigDecimal::class.java to Scalar(JsonType.NUMBER, DECIMAL),
        // A Number, which Wow's JSON reads exactly (a Long, a BigInteger or a BigDecimal), as a BigDecimal holds it.
        Number::class.java to Scalar(JsonType.NUMBER, DECIMAL),
        java.time.Instant::class.java to Scalar(JsonType.STRING, DATE_TIME),
        java.time.OffsetDateTime::class.java to Scalar(JsonType.STRING, DATE_TIME),
        java.time.ZonedDateTime::class.java to Scalar(JsonType.STRING, DATE_TIME),
        java.util.Date::class.java to Scalar(JsonType.STRING, DATE_TIME),
        java.util.Calendar::class.java to Scalar(JsonType.STRING, DATE_TIME),
        java.time.LocalDate::class.java to Scalar(JsonType.STRING, DATE),
        java.time.LocalTime::class.java to Scalar(JsonType.STRING, TIME),
        java.time.OffsetTime::class.java to Scalar(JsonType.STRING, TIME),
        java.time.Duration::class.java to Scalar(JsonType.STRING, DURATION),
        java.time.Period::class.java to Scalar(JsonType.STRING, DURATION),
        // As a `java.time.Duration` is, held as a class: nullable, an element, a map's value ([kotlinDurations]).
        kotlin.time.Duration::class.java to Scalar(JsonType.STRING, DURATION),
        java.util.UUID::class.java to Scalar(JsonType.STRING, UUID),
        java.net.URI::class.java to Scalar(JsonType.STRING, URI),
        java.net.URL::class.java to Scalar(JsonType.STRING, URI),
        // A byte array is written as its Base64 text.
        ByteArray::class.java to Scalar(JsonType.STRING, BYTE),
    ) + listOf(
        String::class.java,
        Char::class.javaPrimitiveType!!,
        java.lang.Character::class.java,
        java.time.LocalDateTime::class.java,
        java.time.YearMonth::class.java,
        java.time.MonthDay::class.java,
        java.time.ZoneId::class.java,
        java.time.ZoneOffset::class.java,
        java.util.TimeZone::class.java,
        java.util.Locale::class.java,
        java.util.Currency::class.java,
    ).associateWith { STRING_SCALAR }

    /** The least and the greatest value of a class narrower than its format, which its schema states ([BOUNDS]). */
    data class Bounds(val minimum: Number, val maximum: Number)

    /** The bounds of Kotlin's unsigned numbers: their schemas state them, for a client that validates (#7679). */
    val BOUNDS: Map<Class<*>, Bounds> = mapOf(
        UByte::class.java to Bounds(0, UByte.MAX_VALUE.toInt()),
        UShort::class.java to Bounds(0, UShort.MAX_VALUE.toInt()),
        UInt::class.java to Bounds(0, UInt.MAX_VALUE.toLong()),
        ULong::class.java to Bounds(0, java.math.BigInteger(ULong.MAX_VALUE.toString())),
    )

    /** The format of each class whose values a plain JSON type does not tell apart, as [SCALARS] gives it. */
    val FORMATS: Map<Class<*>, String> = SCALARS.mapNotNull { (type, scalar) -> scalar.format?.let { type to it } }.toMap()

    /**
     * The schema of a property Kotlin declares as a value class the JVM holds as a primitive, as Wow's JSON writes it:
     * a `kotlin.time.Duration` ([kotlinDurations]) or an unsigned number ([kotlinUnsigned]). None for any other.
     */
    fun <M : MemberScope<*, *>> kotlinValues(): CustomPropertyDefinitionProvider<M> {
        val durations = kotlinDurations<M>()
        val unsigned = kotlinUnsigned<M>()
        return CustomPropertyDefinitionProvider { member, context ->
            durations.provideCustomSchemaDefinition(member, context)
                ?: unsigned.provideCustomSchemaDefinition(member, context)
        }
    }

    /**
     * The schema of a property Kotlin declares as a `kotlin.time.Duration`, which the JVM holds as a `long`: the
     * ISO-8601 text Wow's JSON writes, as [SCALARS] describes a `Duration` it holds as a class. None for any other.
     */
    private fun <M : MemberScope<*, *>> kotlinDurations(): CustomPropertyDefinitionProvider<M> =
        CustomPropertyDefinitionProvider { member, context ->
            val unboxed = member.type.erasedType.isPrimitive
            if (!unboxed || KotlinMembers.typeOf(member)?.classifier != kotlin.time.Duration::class) {
                null
            } else {
                val schema = context.generatorConfig.createObjectNode()
                    .put("type", JsonType.STRING.keyword)
                    .put(FORMAT, DURATION)
                    .put(CLASS_KEYWORD, kotlin.time.Duration::class.java.name)
                CustomPropertyDefinition(schema, CustomDefinition.AttributeInclusion.YES)
            }
        }

    /**
     * The schema of a property Kotlin declares as an unsigned number, which the JVM holds as its signed primitive: the
     * unsigned class's ([SCALARS], [BOUNDS]), as Wow's JSON writes it, not the primitive's (#7679). None for any other.
     */
    private fun <M : MemberScope<*, *>> kotlinUnsigned(): CustomPropertyDefinitionProvider<M> =
        CustomPropertyDefinitionProvider { member, context ->
            val declared = (KotlinMembers.typeOf(member)?.classifier as? kotlin.reflect.KClass<*>)?.java
            val bounds = declared?.let(BOUNDS::get)
            if (!member.type.erasedType.isPrimitive || bounds == null) {
                null
            } else {
                val scalar = SCALARS.getValue(declared)
                val schema = context.generatorConfig.createObjectNode()
                    .put("type", scalar.type.keyword)
                    .put(FORMAT, scalar.format)
                    .put(CLASS_KEYWORD, declared.name)
                putBounds(schema, bounds)
                CustomPropertyDefinition(schema, CustomDefinition.AttributeInclusion.YES)
            }
        }

    /** [bounds] as the `minimum` and `maximum` of [schema]. */
    fun putBounds(schema: ObjectNode, bounds: Bounds) {
        listOf(MINIMUM to bounds.minimum, MAXIMUM to bounds.maximum).forEach { (keyword, value) ->
            when (value) {
                is java.math.BigInteger -> schema.put(keyword, value)
                is Long -> schema.put(keyword, value)
                else -> schema.put(keyword, value.toInt())
            }
        }
    }

    private const val MINIMUM = "minimum"
    private const val MAXIMUM = "maximum"

    /** The schema generator's description of each of [SCALARS], by its JSON type alone; its format is [FORMATS]'. */
    fun module(): SimpleTypeModule = SimpleTypeModule().also { module ->
        SCALARS.forEach { (type, scalar) ->
            when (scalar.type) {
                JsonType.STRING -> module.withStringType(type)
                JsonType.INTEGER -> module.withIntegerType(type)
                JsonType.NUMBER -> module.withNumberType(type)
                JsonType.BOOLEAN -> module.withBooleanType(type)
            }
        }
    }

    /**
     * The numbers each range holds exactly, by the ranges within it, itself included, as Wow's JSON writes and reads
     * them ([SCALARS]): each numeric format's, a `Double`'s (a `number` of no format, [DOUBLE]), any integer's (an
     * `integer` of none, as a `bigint` is), and those of the classes written in a format that holds more than they
     * read ([NARROWER]): a `Byte`, a `Short` and a `Year` (±999,999,999), and the unsigned numbers.
     * - The integers nest: a `Byte` within a `Short`, within a `Year`, within an `int32`, an `int64`, a `bigint`, and
     *   each within a `decimal`.
     * - The unsigned ones nest: a `UByte` within a `UShort`, a `UInt` and a `ULong`. Each is within the signed ranges
     *   that hold its maximum (a `UByte` within a `Short`, a `UShort` within a `Year`, a `UInt` within an `int64`, a
     *   `ULong` within a `bigint`) and a `decimal`, and holds no signed range, whose negatives it refuses.
     * - A `Float` holds a `Byte`, a `Short`, a `UByte` and a `UShort`, not a `Year` or an `int32`: an integer past
     *   2^24 reads rounded.
     * - A `Double` holds an `int32`, a `UInt` and a `float`, not an `int64`: a `Long` past 2^53 reads rounded.
     * - Neither a `float` nor a `Double` is within a `decimal`: Wow's JSON writes their `NaN` and infinities as strings,
     *   which no `BigDecimal` reads; and a `decimal` is within neither, which rounds its digits and reads one past its
     *   range as an infinity.
     */
    private val WITHIN: Map<String, Set<String>> = mapOf(
        INT8 to setOf(INT8),
        INT16 to setOf(INT8, INT16, UINT8),
        YEAR to setOf(INT8, INT16, YEAR, UINT8, UINT16),
        INT32 to setOf(INT8, INT16, YEAR, INT32, UINT8, UINT16),
        INT64 to setOf(INT8, INT16, YEAR, INT32, INT64, UINT8, UINT16, UINT32),
        BIGINT to setOf(INT8, INT16, YEAR, INT32, INT64, BIGINT, UINT8, UINT16, UINT32, UINT64),
        UINT8 to setOf(UINT8),
        UINT16 to setOf(UINT8, UINT16),
        UINT32 to setOf(UINT8, UINT16, UINT32),
        UINT64 to setOf(UINT8, UINT16, UINT32, UINT64),
        FLOAT to setOf(INT8, INT16, UINT8, UINT16, FLOAT),
        DOUBLE to setOf(INT8, INT16, YEAR, INT32, UINT8, UINT16, UINT32, FLOAT, DOUBLE),
        DECIMAL to setOf(INT8, INT16, YEAR, INT32, INT64, BIGINT, UINT8, UINT16, UINT32, UINT64, DECIMAL),
    )

    /**
     * The classes written in a format that holds more numbers than they read ([SCALARS]), by the name `x-wow-class`
     * gives them: a `Byte`, a `Short` and a `Year` (an `int32`), and the unsigned numbers (the narrowest signed format
     * that holds each).
     */
    private val NARROWER: Map<String, String> = mapOf(
        java.lang.Byte::class.java.name to INT8,
        java.lang.Short::class.java.name to INT16,
        java.time.Year::class.java.name to YEAR,
        UByte::class.java.name to UINT8,
        UShort::class.java.name to UINT16,
        UInt::class.java.name to UINT32,
        ULong::class.java.name to UINT64,
    )

    /** The numeric formats: each a range of the numbers of its type ([WITHIN]), `double` a `Double`'s. */
    private val NUMERIC = setOf(INT32, INT64, BIGINT, FLOAT, DOUBLE, DECIMAL)

    /** Whether [format] is a numeric format: a range of the numbers of its type ([holds]). */
    fun isNumeric(format: Any?): Boolean = format in NUMERIC

    /**
     * Whether [schema] describes numbers: a type of `integer` or `number`, or a numeric format of no type ([rangeOf]).
     * A string's numeric format (`int64`) describes a string.
     */
    fun isNumber(schema: Map<*, *>): Boolean {
        val types = typesOf(schema)
        return types.any { it == JsonType.INTEGER.keyword || it == JsonType.NUMBER.keyword } ||
            types.isEmpty() && isNumeric(schema[FORMAT])
    }

    /**
     * The range of the numbers [schema] describes: the one of the class it reads back as, when that holds fewer than
     * its format ([NARROWER]); else its numeric format's; else, with none, a `Double`'s for a `number` and any
     * integer's for an `integer`; null for a value of no type, any value.
     */
    fun rangeOf(schema: Map<*, *>): String? {
        NARROWER[schema[CLASS_KEYWORD]]?.let { return it }
        (schema[FORMAT] as? String)?.takeIf(::isNumeric)?.let { return it }
        val types = typesOf(schema)
        return when {
            JsonType.NUMBER.keyword in types -> DOUBLE
            JsonType.INTEGER.keyword in types -> BIGINT
            else -> null
        }
    }

    /**
     * How a description names the range of [schema] ([rangeOf]): its numeric format, or `no format` or `no type`, and
     * what it reads back as: `int64 (a Long)`, `no format (a Double)`, `int32 (a Short)`, `no format (a BigInteger)`,
     * an `integer` of no format, any integer, by the one name a loss gives it too ([lossOf]).
     */
    fun describe(schema: Map<*, *>): String {
        val range = rangeOf(schema)
        val format = (schema[FORMAT] as? String)?.takeIf(::isNumeric)
        val written = format ?: if (range == null) "no type" else "no format"
        // A Number holds a decimal's range, and reads an integer as the narrowest class that holds it: named as itself.
        val name = if (schema[CLASS_KEYWORD] == Number::class.java.name) "a Number" else named(range)
        return "$written ($name)"
    }

    /** Whether every value of the numeric range [narrower] is one of [wider], exactly ([WITHIN]); null is any value. */
    fun holds(wider: String?, narrower: String?): Boolean =
        wider == null || narrower != null && narrower in WITHIN.getValue(wider)

    /**
     * What a reader of the numeric range [reader] refuses or reads as another value of what [writer] writes, when it
     * does not hold it ([holds]): the reason a description of the change gives.
     */
    fun lossOf(reader: String?, writer: String?): String {
        val read = named(reader)
        val written = named(writer)
        return when {
            writer == null -> "$read cannot hold every value of no type"
            writer in FLOATS && reader == DECIMAL ->
                "Wow's JSON writes $written's NaN and infinities as strings, which no BigDecimal reads"
            // An integer reader refuses every number written with a point or an exponent, `1.0` included.
            reader in INTEGERS && writer in FLOATS ->
                "$read reads no ${CLASSES[writer]}, which Wow's JSON always writes with a point or an exponent"
            reader in INTEGERS && writer !in INTEGERS ->
                "$read reads no ${CLASSES[writer]} written with a point or an exponent, 1.0 included"
            reader in FLOATS && writer !in INTEGERS ->
                "$read rounds $written's digits, and reads one past its range as an infinity"
            reader == FLOAT -> "$read rounds $written past 2^24"
            reader == DOUBLE -> "$read rounds $written past 2^53"
            else -> "$read cannot hold every ${CLASSES[writer]}"
        }
    }

    /** The JSON types [schema] names, `null` aside: none for a schema of no type. */
    private fun typesOf(schema: Map<*, *>): List<Any?> =
        (schema[TYPE] as? List<*> ?: listOfNotNull(schema[TYPE])).filter { it != NULL_TYPE }

    /** The class a numeric range reads back as, with its article: `an Int`, `a Double`. */
    private fun named(range: String?): String =
        CLASSES[range]?.let { if (it.first() in "AEIO") "an $it" else "a $it" } ?: "any value"

    /** The class each numeric range reads back as ([SCALARS]); an `integer` of no format, any integer, a BigInteger. */
    private val CLASSES = mapOf(
        INT8 to "Byte",
        INT16 to "Short",
        YEAR to "Year",
        INT32 to "Int",
        INT64 to "Long",
        BIGINT to "BigInteger",
        FLOAT to "Float",
        DOUBLE to "Double",
        DECIMAL to "BigDecimal",
        UINT8 to "UByte",
        UINT16 to "UShort",
        UINT32 to "UInt",
        UINT64 to "ULong",
    )
    private val INTEGERS = setOf(INT8, INT16, YEAR, INT32, INT64, BIGINT, UINT8, UINT16, UINT32, UINT64)
    private val FLOATS = setOf(FLOAT, DOUBLE)

    /** The Kotlin type each format reads back as, by its qualified name, as generated code names it. */
    val TYPES: Map<String, String> = mapOf(
        INT32 to "kotlin.Int",
        INT64 to "kotlin.Long",
        FLOAT to "kotlin.Float",
        BIGINT to "java.math.BigInteger",
        DECIMAL to "java.math.BigDecimal",
        DATE_TIME to "java.time.Instant",
        DATE to "java.time.LocalDate",
        TIME to "java.time.OffsetTime",
        DURATION to "java.time.Duration",
        UUID to "java.util.UUID",
        URI to "java.net.URI",
        BYTE to "kotlin.ByteArray",
    )

    /**
     * The platform class a string [schema] is parsed into when it is read, by its name: its `x-wow-class`, else the
     * class its format reads back as ([TYPES]); null for a `String`, which reads any string, and an application's
     * class.
     */
    fun parsedOf(schema: Map<*, *>): String? {
        val parsed = schema[CLASS_KEYWORD] as? String ?: (schema[FORMAT] as? String)?.let { TYPES[it] }
        return parsed?.takeIf { name -> name !in TEXT && PLATFORM_PACKAGES.any { name.startsWith(it) } }
    }

    private val TEXT = setOf("java.lang.String", "kotlin.String")

    /** The Kotlin types of the JVM's boxed classes, as `x-wow-class` names them, by their qualified names. */
    val KOTLIN_TYPES: Map<String, String> = mapOf(
        "java.lang.String" to "kotlin.String",
        "java.lang.Boolean" to "kotlin.Boolean",
        "java.lang.Integer" to "kotlin.Int",
        "java.lang.Short" to "kotlin.Short",
        "java.lang.Byte" to "kotlin.Byte",
        "java.lang.Long" to "kotlin.Long",
        "java.lang.Float" to "kotlin.Float",
        "java.lang.Double" to "kotlin.Double",
        "java.lang.Character" to "kotlin.Char",
        "java.lang.Number" to "kotlin.Number",
        // Kotlin's unsigned numbers, which no format reads back as (#7679).
        "kotlin.UByte" to "kotlin.UByte",
        "kotlin.UShort" to "kotlin.UShort",
        "kotlin.UInt" to "kotlin.UInt",
        "kotlin.ULong" to "kotlin.ULong",
    )

    /** Whether another class of [SCALARS] is written in the format of [type], which so does not tell it. */
    fun sharesFormat(type: Class<*>): Boolean =
        FORMATS[type]?.let { format -> FORMATS.values.count { it == format } > 1 } == true

    /**
     * The classes whose text as a map's key ([MapKeys.schemaOf]) another class's key reads as the same key, by the
     * class that reads. A key is written by its class's `toString`, not as its value is: an `OffsetDateTime` on a whole
     * minute has no seconds, which an `Instant`'s key reader asks for, and a `Date` or a `Calendar` drops what is below
     * a millisecond. `MapKeySchemasTest` holds the table to what Wow's JSON reads.
     */
    val KEY_READS: Map<String, Set<String>> = run {
        fun names(vararg types: Class<*>) = types.mapTo(LinkedHashSet()) { it.name }
        val dates = arrayOf(java.util.Date::class.java, java.util.Calendar::class.java)
        val small = arrayOf(java.lang.Byte::class.java, java.lang.Short::class.java)
        val ints = arrayOf(*small, java.time.Year::class.java, java.lang.Integer::class.java)
        val integers = arrayOf(*ints, java.lang.Long::class.java, java.math.BigInteger::class.java)
        mapOf(
            java.lang.Short::class.java to names(java.lang.Byte::class.java),
            java.time.Year::class.java to names(*small),
            java.lang.Integer::class.java to names(*ints),
            java.lang.Long::class.java to names(*ints),
            java.math.BigInteger::class.java to names(*integers),
            java.math.BigDecimal::class.java to names(*integers),
            java.lang.Float::class.java to names(*small),
            java.lang.Double::class.java to names(*ints, java.lang.Float::class.java),
            java.time.Instant::class.java to names(java.time.ZonedDateTime::class.java, *dates),
            java.time.OffsetDateTime::class.java to
                names(java.time.Instant::class.java, java.time.ZonedDateTime::class.java, *dates),
            java.time.ZonedDateTime::class.java to
                names(java.time.Instant::class.java, java.time.OffsetDateTime::class.java, *dates),
            java.util.Date::class.java to names(*dates),
            java.util.Calendar::class.java to names(*dates),
        ).mapKeys { (type, _) -> type.name }
    }

    /** The classes a plain JSON type reads back as: a string, a boolean, a number. */
    private val PLAIN: Set<Class<*>> = setOf(
        String::class.java,
        Boolean::class.javaPrimitiveType!!,
        java.lang.Boolean::class.java,
        Double::class.javaPrimitiveType!!,
        java.lang.Double::class.java,
        Any::class.java,
    )

    private val PLATFORM_PACKAGES = WrittenShapes.PLATFORM_PACKAGES

    /** The classes each format reads back as, as the JVM names them. */
    private val READ_BACK: Set<Class<*>> = setOf(
        Int::class.javaPrimitiveType!!,
        java.lang.Integer::class.java,
        Long::class.javaPrimitiveType!!,
        java.lang.Long::class.java,
        Float::class.javaPrimitiveType!!,
        java.lang.Float::class.java,
        java.math.BigInteger::class.java,
        java.math.BigDecimal::class.java,
        java.time.Instant::class.java,
        java.time.LocalDate::class.java,
        java.time.OffsetTime::class.java,
        java.time.Duration::class.java,
        java.util.UUID::class.java,
        java.net.URI::class.java,
    )

    /** Whether [type] is the platform's (Java's or Kotlin's) rather than an application's. */
    fun isPlatform(type: Class<*>): Boolean = type.isPrimitive || PLATFORM_PACKAGES.any { type.name.startsWith(it) }

    /**
     * Whether a schema names [type] by its class: an application's class, and a platform value class that its JSON
     * type and format do not read back as. Arrays, collections and maps are named by their items, and a Jackson tree
     * by nothing: it is written as the JSON it holds, a free shape.
     */
    fun isNamed(type: Class<*>): Boolean = when {
        type.isArray || Collection::class.java.isAssignableFrom(type) || Map::class.java.isAssignableFrom(type) -> false
        JsonNode::class.java.isAssignableFrom(type) -> false
        !isPlatform(type) -> true
        else -> type !in PLAIN && type !in READ_BACK
    }

    /** The binary name `x-wow-class` gives a value of [type]: a primitive's boxed class. */
    fun binaryName(type: Class<*>): String = (if (type.isPrimitive) BOXED.getValue(type) else type).name

    private val BOXED: Map<Class<*>, Class<*>> = mapOf(
        Short::class.javaPrimitiveType!! to java.lang.Short::class.java,
        Byte::class.javaPrimitiveType!! to java.lang.Byte::class.java,
        Char::class.javaPrimitiveType!! to java.lang.Character::class.java,
    )
}
