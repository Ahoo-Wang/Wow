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

package me.ahoo.wow.spi.json

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.json.JsonReadFailure.Reason
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.core.StreamReadFeature
import tools.jackson.core.TokenStreamContext
import tools.jackson.core.exc.InputCoercionException
import tools.jackson.core.exc.StreamReadException
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.DatabindException
import tools.jackson.databind.DeserializationConfig
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.deser.ValueDeserializerModifier
import tools.jackson.databind.deser.std.DelegatingDeserializer
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.exc.PropertyBindingException
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.node.MissingNode
import java.lang.reflect.Type
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URI
import java.net.URL
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.Month
import java.time.MonthDay
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.time.Period
import java.time.Year
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Calendar
import java.util.Currency
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Why a JSON value did not read as its type, in Wow's words: the property, by its [path] in the JSON
 * (`items[0].quantity`, `tags.{key}` for a name that no type declares; empty for the value itself), and one [reason]
 * of a small set with its [message]. Never Jackson's message, which can name a class of the application.
 */
@InternalWowApi
class JsonReadFailure(val path: String, val reason: Reason, val message: String) {
    /** Why a value does not read, each with the [code] a violation carries. */
    @InternalWowApi
    enum class Reason(val code: String) {
        /** The value is of another JSON kind than its type's: a string for a number, say. */
        WRONG_KIND("wrong-kind"),

        /** A number beyond its type's range. */
        OUT_OF_RANGE("out-of-range"),

        /** A value of the right kind that is not a valid value of its format: a text that is no date, say. */
        INVALID_FORMAT("invalid-format"),

        /** A text that is not one of its enumeration's values. */
        NOT_IN_ENUMERATION("not-in-enumeration"),

        /** A property given more than once in one object, of which a reader would keep one silently. */
        DUPLICATE_PROPERTY("duplicate-property"),

        /** A property its type does not have, where the reader refuses one (a command's body). */
        UNKNOWN_PROPERTY("unknown-property"),
    }
}

/** A step of a path in JSON: a [name], [JsonReadFailures.MAP_KEY] for one not shown, or an element's [index]. */
@InternalWowApi
class JsonStep internal constructor(val name: String?, val index: Int)

/**
 * Describes the failures of [mapper]'s reads ([JsonReadFailure]). A number out of range, which Jackson reports with no
 * path, is located by reading the value again, on this error path only, with readers that name the path.
 */
@InternalWowApi
class JsonReadFailures(private val mapper: JsonMapper) {
    private val located: JsonMapper by lazy { mapper.rebuild().addModule(LOCATED_NUMBERS).build() }

    /** [mapper] capped at Jackson's default 1,000-digit number limit, for external request bodies. */
    private val requestMapper: JsonMapper =
        WowJson.withRequestReadConstraints(mapper).rebuild().addModule(GivenUpNames).build()

    /**
     * The reader of a request's body: [mapper]'s, keeping Jackson's default 1,000-digit number limit and refusing a
     * property given more than once in one object, which Jackson would read as its last value ([duplicateIn] names it).
     * A name a class gives up, for the events stored with it, is one it does not have ([GivenUpNames]).
     */
    val requestReader: ObjectReader = requestMapper.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)

    private val names = JsonNames(requestMapper)

    /**
     * The steps to what [failure] could not read or write: a name where the class that has it declares it, for reading
     * or for writing, else [MAP_KEY], as in an object whose class [failure] does not tell. The unknown property that
     * [failure] refuses keeps the name it was given, so that a typing error can be found. A blank name in no known
     * object is no step at all.
     */
    fun stepsOf(failure: JacksonException): List<JsonStep> {
        val unknown: String? = (failure as? PropertyBindingException)?.propertyName
        val context: DeserializationContext? =
            (failure.processor() as? JsonParser)?.objectReadContext() as? DeserializationContext
        return failure.path.mapIndexed { at, reference ->
            val owner: Any? = reference.from()
            val name: String? = reference.propertyName?.takeUnless { owner == null && it.isBlank() }
            val isUnknown = name == unknown && at == failure.path.lastIndex
            val isShown = name == null || isUnknown || isDeclared(name, owner, context)
            JsonStep(if (isShown) name else MAP_KEY, reference.index)
        }
    }

    /** Whether [owner], a class or a value of one, declares [name] for reading or for writing, in any letter case. */
    private fun isDeclared(name: String, owner: Any?, context: DeserializationContext?): Boolean {
        val type = owner as? Class<*> ?: owner?.javaClass ?: return false
        val key = name.lowercase(Locale.ROOT)
        val read = if (context == null) names.of(type) else names.of(type, context)
        return key in read || key in names.writtenOf(type)
    }

    /** [steps] as one path: `items[0].quantity`, `tags.{key}`; empty for none. */
    fun format(steps: List<JsonStep>): String =
        steps.joinToString("") { if (it.name == null) "[${it.index}]" else ".${it.name}" }.removePrefix(".")

    /**
     * Why [json] did not read as [type], given the [failure] of reading it; null when [failure] is not about a value,
     * a JSON syntax error when it was text, say.
     */
    fun of(json: JsonNode, type: Class<*>, failure: JacksonException): JsonReadFailure? {
        val databind = when (failure) {
            is DatabindException -> failure
            is InputCoercionException -> relocated(json, type) ?: return JsonReadFailure("", Reason.OUT_OF_RANGE, RANGE)
            else -> return null
        }
        val (reason, message) = describe(json, databind)
        return JsonReadFailure(format(stepsOf(databind)), reason, message)
    }

    /**
     * The reason and message of [failure]: the kind expected only where it is known, for a scalar class Wow's JSON
     * describes or an enumeration; for any other class, a value class or one read by a reader of its own, say, the kind
     * given alone.
     */
    private fun describe(json: JsonNode, failure: DatabindException): Pair<Reason, String> {
        if (failure is OutOfRange) {
            return Reason.OUT_OF_RANGE to rangeOf(failure.targetType)
        }
        if (failure is PropertyBindingException) {
            return Reason.UNKNOWN_PROPERTY to "Not a property of its type."
        }
        val given = kindOf(nodeAt(json, failure))
        if (given == Kind.NONE || given == Kind.NULL) {
            return Reason.WRONG_KIND to "A value is required, given ${given.words}."
        }
        val target = (failure as? MismatchedInputException)?.targetType
        val enumeration = target?.isEnum == true
        val expected = target?.let { KINDS[it] } ?: STRING.takeIf { enumeration }
        return when {
            expected == null -> Reason.INVALID_FORMAT to "Not a valid value of its type, given ${given.words}."
            given !in expected -> Reason.WRONG_KIND to "Expected ${expected.first().words}, given ${given.words}."
            enumeration -> Reason.NOT_IN_ENUMERATION to "Not one of the values of its enumeration."
            else -> Reason.INVALID_FORMAT to "Not a valid value of its format."
        }
    }

    /**
     * Reads [json] with [reader], turning a raw [NumberFormatException] thrown when Jackson's `TokenBuffer.Parser`
     * replays a buffered numeric literal with an overflowing exponent (e.g. `1e2147483648`) into a custom
     * `ValueDeserializer` into a [StreamReadException] (#11151). When [json] itself reads cleanly as a tree under
     * `USE_BIG_DECIMAL_FOR_FLOATS`, a root deserializer's own [NumberFormatException] is rethrown rather than masked
     * as malformed JSON.
     */
    fun <T> readRequest(reader: ObjectReader, json: ByteArray): T = try {
        reader.readValue(json)
    } catch (invalid: NumberFormatException) {
        try {
            requestMapper.reader(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(json)
        } catch (malformed: JacksonException) {
            malformed.addSuppressed(invalid)
            throw malformed
        }
        throw invalid
    }

    /**
     * [json] read as a tree under the request reader's 1,000-digit limit (lenient on duplicate properties so error
     * diagnostics can still locate failures), or null when it is not valid request JSON.
     */
    fun readRequestTree(json: ByteArray): JsonNode? = try {
        requestMapper.readTree(json)
    } catch (_: JacksonException) {
        null
    }

    /**
     * The first property [json] gives more than once in one object, by its path; null when it gives none, or is not
     * JSON. The [requestReader] refuses one, and the reader that caught it asks this where it is.
     *
     * The path shows a name where [type], which [json] is read as, declares it, and [MAP_KEY] for every other, that of
     * a property the type does not have too. Without a [type] it shows none.
     */
    fun duplicateIn(json: ByteArray, type: Type? = null): JsonReadFailure? = duplicateIn(json, listOfNotNull(type))

    /**
     * As with one type, for [json] that may be read as any of [types]: a name that one of them declares is shown, and
     * so is one of [extraNames].
     */
    fun duplicateIn(
        json: ByteArray,
        types: Collection<Type>,
        extraNames: Set<String> = emptySet(),
    ): JsonReadFailure? {
        if (readRequestTree(json) == null) {
            return null
        }
        return requestReader.createParser(json).use { parser ->
            try {
                generateSequence { parser.nextToken() }.count()
                null
            } catch (_: StreamReadException) {
                // JSON that reads leniently fails strictly only on a name its object took twice: its current name.
                val declared = types.flatMapTo(HashSet(), names::of) + extraNames.map { it.lowercase(Locale.ROOT) }
                val path = format(stepsTo(parser.streamReadContext(), declared))
                JsonReadFailure(path, Reason.DUPLICATE_PROPERTY, DUPLICATE)
            }
        }
    }

    /** The failure of reading [json] as [type] again with readers that locate a number out of range. */
    private fun relocated(json: JsonNode, type: Class<*>): DatabindException? =
        runCatching { located.treeToValue(json, type) }.exceptionOrNull() as? DatabindException

    /** A JSON kind, by the words a message gives it; not an enumeration, which would be a wire name. */
    private class Kind private constructor(val words: String) {
        companion object {
            val OBJECT = Kind("an object")
            val ARRAY = Kind("an array")
            val STRING = Kind("a string")
            val INTEGER = Kind("an integer")
            val NUMBER = Kind("a number")
            val BOOLEAN = Kind("a boolean")
            val NULL = Kind("null")
            val NONE = Kind("none")
        }
    }

    @InternalWowApi
    companion object {
        /** What a path or a message has in place of a name that no type declares, a map's key say. */
        const val MAP_KEY: String = "{key}"

        private const val RANGE = "Out of the range of its type."
        private const val DUPLICATE = "Given more than once in its object."

        private val INTEGER = setOf(Kind.INTEGER)
        private val NUMBER = setOf(Kind.NUMBER, Kind.INTEGER)
        private val STRING = setOf(Kind.STRING)

        /**
         * The kinds each scalar class Wow's JSON describes reads, the first the one Wow writes; the others, forms
         * written before 9.0, or a month's number.
         */
        private val KINDS: Map<Class<*>, Set<Kind>> = buildMap {
            put(Boolean::class.javaPrimitiveType!!, setOf(Kind.BOOLEAN))
            put(Boolean::class.javaObjectType, setOf(Kind.BOOLEAN))
            listOf(Byte::class, Short::class, Int::class, Long::class).forEach {
                put(it.javaPrimitiveType!!, INTEGER)
                put(it.javaObjectType, INTEGER)
            }
            put(BigInteger::class.java, INTEGER)
            listOf(UByte::class.java, UShort::class.java, UInt::class.java, ULong::class.java)
                .forEach { put(it, INTEGER) }
            put(Number::class.java, NUMBER)
            put(Year::class.java, INTEGER)
            listOf(Float::class, Double::class).forEach {
                put(it.javaPrimitiveType!!, NUMBER)
                put(it.javaObjectType, NUMBER)
            }
            put(BigDecimal::class.java, NUMBER)
            listOf(
                String::class.java,
                Char::class.javaPrimitiveType!!,
                Char::class.javaObjectType,
                ByteArray::class.java,
                Period::class.java,
                MonthDay::class.java,
                ZoneId::class.java,
                ZoneOffset::class.java,
                TimeZone::class.java,
                Locale::class.java,
                Currency::class.java,
                UUID::class.java,
                URI::class.java,
                URL::class.java,
                kotlin.time.Duration::class.java,
            ).forEach { put(it, STRING) }
            put(Month::class.java, setOf(Kind.STRING, Kind.INTEGER))
            listOf(Instant::class.java, OffsetDateTime::class.java, ZonedDateTime::class.java, Duration::class.java)
                .forEach { put(it, setOf(Kind.STRING, Kind.NUMBER, Kind.INTEGER)) }
            listOf(Date::class.java, Calendar::class.java).forEach { put(it, setOf(Kind.STRING, Kind.INTEGER)) }
            listOf(
                LocalDateTime::class.java,
                LocalDate::class.java,
                YearMonth::class.java,
                LocalTime::class.java,
                OffsetTime::class.java,
            ).forEach { put(it, setOf(Kind.STRING, Kind.ARRAY)) }
        }

        private val LOCATED_NUMBERS: SimpleModule = SimpleModule("wow-located-numbers").setDeserializerModifier(
            object : ValueDeserializerModifier() {
                override fun modifyDeserializer(
                    config: DeserializationConfig,
                    beanDesc: BeanDescription.Supplier,
                    deserializer: ValueDeserializer<*>,
                ): ValueDeserializer<*> = if (KINDS[beanDesc.beanClass] == INTEGER) {
                    Located(deserializer, beanDesc.beanClass)
                } else {
                    deserializer
                }
            },
        )

        private fun kindOf(node: JsonNode): Kind = when {
            node.isMissingNode -> Kind.NONE
            node.isNull -> Kind.NULL
            node.isObject -> Kind.OBJECT
            node.isArray -> Kind.ARRAY
            node.isString -> Kind.STRING
            node.isIntegralNumber -> Kind.INTEGER
            node.isNumber -> Kind.NUMBER
            // What parsed JSON holds besides: a tree read from text holds no binary or POJO node.
            else -> Kind.BOOLEAN
        }

        /** [name] where [declared], names in lower case, has it in any case of its letters; else [MAP_KEY]. */
        private fun shown(name: String, declared: Set<String>): String =
            if (name.lowercase(Locale.ROOT) in declared) name else MAP_KEY

        /** The steps to the current value of [context]: its name in an object, its index in an array. */
        private fun stepsTo(context: TokenStreamContext, declared: Set<String>): List<JsonStep> =
            generateSequence(context) { it.parent }.toList().asReversed().filterNot { it.inRoot() }
                .map { JsonStep(if (it.inArray()) null else shown(it.currentName(), declared), it.currentIndex) }

        /** What [json] holds where [failure] is, by the names [json] has: a path of [stepsOf] finds no map's entry. */
        private fun nodeAt(json: JsonNode, failure: DatabindException): JsonNode =
            failure.path.fold(json) { node, reference ->
                val name = reference.propertyName
                (if (name != null) node.get(name) else node.get(reference.index)) ?: return MissingNode.getInstance()
            }

        /**
         * The range of an integer [type], boxed or not, or of one of Kotlin's unsigned numbers; an `int`'s for a
         * `Year`, which Jackson reads as one.
         */
        private fun rangeOf(type: Class<*>): String = when (type.kotlin.javaPrimitiveType ?: type) {
            Byte::class.javaPrimitiveType -> "Out of range: -128 to 127."
            UByte::class.java -> "Out of range: 0 to 255."
            UShort::class.java -> "Out of range: 0 to 65535."
            UInt::class.java -> "Out of range: 0 to 4294967295."
            ULong::class.java -> "Out of range: 0 to 18446744073709551615."
            Short::class.javaPrimitiveType -> "Out of range: -32768 to 32767."
            Long::class.javaPrimitiveType -> "Out of range: -9223372036854775808 to 9223372036854775807."
            else -> "Out of range: -2147483648 to 2147483647."
        }
    }

    /** An integer's reader that reports an out-of-range number as [OutOfRange], which a bean prefixes with its path. */
    private class Located(delegate: ValueDeserializer<*>, private val type: Class<*>) :
        DelegatingDeserializer(delegate) {
        override fun newDelegatingInstance(newDelegatee: ValueDeserializer<*>): ValueDeserializer<*> =
            Located(newDelegatee, type)

        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Any? = try {
            super.deserialize(p, ctxt)
        } catch (outOfRange: InputCoercionException) {
            throw OutOfRange(p, outOfRange.originalMessage, null, type)
        }
    }
}
