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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonKey
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.KeyDeserializer
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer
import tools.jackson.databind.util.StdConverter
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A value class over an unsigned Kotlin number (#7724): its property's JVM type is the signed carrier, so Wow's JSON
 * writes `UInt.MAX_VALUE` as `-1`, and its nullable form does not read back. The Manifest's generation refuses such a
 * property, nullable or not, wherever a command, an event or a state reaches its class, before any schema override is
 * consulted, naming the class, the property and the width.
 */
class UnsignedValueClassesTest {
    @JvmInline
    value class Units(val value: UInt)

    @JvmInline
    value class Totals(val value: ULong)

    @JvmInline
    value class Shorts(val value: UShort)

    @JvmInline
    value class Bytes(val value: UByte)

    @JvmInline
    value class Cents(val value: Long)

    data class Account(val balance: Int)

    data class OfUInt(val count: Units)

    data class OfNullableUInt(val count: Units? = null)

    data class OfULong(val count: Totals)

    data class OfNullableULong(val count: Totals? = null)

    data class OfUShort(val count: Shorts)

    data class OfNullableUShort(val count: Shorts? = null)

    data class OfUByte(val count: Bytes)

    data class OfNullableUByte(val count: Bytes? = null)

    /** A value that holds one, which the payload reaches. */
    data class Holder(val of: OfUInt)

    /** A generic holder, whose argument the property names. */
    data class Page<T>(val item: T)

    data class InList(val items: List<Units>)

    data class InMap(val items: Map<String, Units>)

    class InArray(val items: Array<Units>)

    data class InPage(val page: Page<Units>)

    data class InNestedList(val items: List<List<Units>>)

    data class InNestedMap(val items: Map<String, List<Totals>>)

    /** A map's key. */
    data class InMapKey(val items: Map<Units, String>)

    /** An abstract class whose property is its type parameter: Kotlin declares `T`, Jackson resolves the argument. */
    abstract class PagedBase<T>(val item: T)

    class PagedUnits(item: Units) : PagedBase<Units>(item)

    /** An interface's property of its type parameter, implemented by a generic base. */
    interface Holding<T> {
        val item: T
    }

    open class HoldingBase<T>(override val item: T) : Holding<T>

    class HeldUnits(item: Units) : HoldingBase<Units>(item)

    /** The argument bound by the supertype, itself holding the value class. */
    class PagedList(item: List<Units>) : PagedBase<List<Units>>(item)

    /** Read and not written: its read is as wrong as its writing. */
    data class WriteOnly(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val count: Units)

    /** Written and not read: the mark on its getter. */
    data class ReadOnly(@get:JsonProperty(access = JsonProperty.Access.READ_ONLY) val count: Units = Units(0u))

    /** The unsigned number itself, which Wow's JSON writes and reads as unsigned. */
    data class PlainUInt(val count: UInt)

    /** A value class over a signed number. */
    data class OfCents(val count: Cents)

    /** Ignored, with the default its class gives: neither written nor read. */
    data class Ignored(val note: String, @JsonIgnore val count: Units = Units(0u))

    // `@JsonValue` members returning UInt, ULong, UShort, UByte, or kotlin.time.Duration (#10531).
    class JsonValueUInt(@get:JsonValue val code: UInt)

    class JsonValueULong(@get:JsonValue val code: ULong)

    class JsonValueUShort(@get:JsonValue val code: UShort)

    class JsonValueUByte(@get:JsonValue val code: UByte)

    class JsonValueDuration(@get:JsonValue val span: Duration)

    class JsonValueFieldUInt(@field:JsonValue val code: UInt)

    class JsonValueMethodUInt(private val code: UInt) {
        @JsonValue
        fun raw(): UInt = code
    }

    class JsonValueMethodDuration(private val span: Duration) {
        @JsonValue
        fun raw(): Duration = span
    }

    enum class JsonValueEnumUInt(@get:JsonValue val code: UInt) {
        MAX(UInt.MAX_VALUE),
    }

    enum class JsonValueChainedEnum(@get:JsonValue val inner: JsonValueEnumUInt) {
        OUTER(JsonValueEnumUInt.MAX),
    }

    class JsonValueTimeoutsList(private val n: Int) {
        @JsonValue
        fun json(): List<Timeout> = listOf(Timeout(n.seconds))
    }

    class JsonValueBoxedUIntList(private val n: UInt) {
        @JsonValue
        fun json(): List<UInt> = listOf(n)

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(values: List<UInt>): JsonValueBoxedUIntList = JsonValueBoxedUIntList(values.first())
        }
    }

    class JsonValueBoxedDurationMap(private val span: Duration) {
        @JsonValue
        fun json(): Map<String, Duration> = mapOf("d" to span)

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(values: Map<String, Duration>): JsonValueBoxedDurationMap =
                JsonValueBoxedDurationMap(values.getValue("d"))
        }
    }

    class JsonKeyedUInt(@get:JsonValue val code: UInt) {
        @JsonKey
        fun key(): String = code.toString()

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(text: String): JsonKeyedUInt = JsonKeyedUInt(text.toUInt())
        }
    }

    class CustomUIntKeySerializer : ValueSerializer<JsonValueUInt>() {
        override fun serialize(value: JsonValueUInt, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeName(value.code.toString())
        }
    }

    class CustomUIntKeyDeserializer : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = JsonValueUInt(key.toUInt())
    }

    data class HoldsJsonKeyedUIntMap(val items: Map<JsonKeyedUInt, String>)

    data class HoldsKeyUsingUIntMap(
        @get:JsonSerialize(keyUsing = CustomUIntKeySerializer::class)
        @param:JsonDeserialize(keyUsing = CustomUIntKeyDeserializer::class)
        val items: Map<JsonValueUInt, String>,
    )

    class MemberCustomSerializedUInt(
        @get:JsonValue
        @get:JsonSerialize(using = ToStringSerializer::class)
        val code: UInt,
    ) {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(text: String): MemberCustomSerializedUInt = MemberCustomSerializedUInt(text.toUInt())
        }
    }

    data class HoldsMemberCustomSerializedUInt(val code: MemberCustomSerializedUInt)

    data class HoldsJsonValueChainedEnum(val code: JsonValueChainedEnum)

    data class HoldsJsonValueTimeoutsList(val v: JsonValueTimeoutsList)

    data class HoldsJsonValueBoxedUIntList(val v: JsonValueBoxedUIntList)

    data class HoldsJsonValueBoxedDurationMap(val v: JsonValueBoxedDurationMap)

    @JvmInline
    value class JsonValueFunUInt(val raw: Int) {
        @JsonValue
        fun code(): UInt = raw.toUInt()
    }

    @JvmInline
    value class JsonValueFunDuration(val seconds: Long) {
        @JsonValue
        fun span(): Duration = seconds.seconds
    }

    @JvmInline
    value class Timeout(val value: Duration)

    class JsonValueWrappedUnits(@get:JsonValue val units: Units)

    class JsonValueMaybeUnits(private val n: Int) {
        @JsonValue
        fun json(): Units? = Units(n.toUInt())
    }

    class JsonValueMaybeTimeout(private val n: Int) {
        @JsonValue
        fun json(): Timeout? = Timeout(n.seconds)
    }

    class JsonValueUnitsList(private val n: Int) {
        @JsonValue
        fun json(): List<Units> = listOf(Units(n.toUInt()))
    }

    data class BeanHoldingJsonValue(val code: JsonValueUInt)

    data class HoldsWriteOnlyNestedBean(
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val inner: BeanHoldingJsonValue,
    )

    class HoldsAnyGetterNestedBean(val id: String) {
        private val map = linkedMapOf<String, BeanHoldingJsonValue>()

        @JsonAnyGetter
        fun extra(): Map<String, BeanHoldingJsonValue> = map

        @JsonAnySetter
        fun put(key: String, value: BeanHoldingJsonValue) {
            map[key] = value
        }
    }

    class JsonValueReturningBeanList(private val n: UInt) {
        @JsonValue
        fun json(): List<BeanHoldingJsonValue> = listOf(BeanHoldingJsonValue(JsonValueUInt(n)))

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(items: List<BeanHoldingJsonValue>): JsonValueReturningBeanList =
                JsonValueReturningBeanList(items.first().code.code)
        }
    }

    @JvmInline
    value class ValueClassFunReturningBean(val n: Int) {
        @JsonValue
        fun json(): BeanHoldingJsonValue = BeanHoldingJsonValue(JsonValueUInt(n.toUInt()))

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(bean: BeanHoldingJsonValue): ValueClassFunReturningBean =
                ValueClassFunReturningBean(bean.code.code.toInt())
        }
    }

    data class ConvertSrc(val n: Int)

    class SrcToBeanConverter : StdConverter<ConvertSrc, BeanHoldingJsonValue>() {
        override fun convert(value: ConvertSrc): BeanHoldingJsonValue =
            BeanHoldingJsonValue(JsonValueUInt(value.n.toUInt()))
    }

    class BeanToSrcConverter : StdConverter<BeanHoldingJsonValue, ConvertSrc>() {
        override fun convert(value: BeanHoldingJsonValue): ConvertSrc = ConvertSrc(value.code.code.toInt())
    }

    data class HoldsConvertedNestedBean(
        @get:JsonSerialize(converter = SrcToBeanConverter::class)
        @param:JsonDeserialize(converter = BeanToSrcConverter::class)
        val src: ConvertSrc,
    )

    @JvmInline
    value class OuterOverFunUInt(val inner: JsonValueFunUInt)

    data class HoldsOuterOverFunUInt(val wrapped: OuterOverFunUInt)

    class CustomJvUIntSerializer : ValueSerializer<JsonValueUInt>() {
        override fun serialize(value: JsonValueUInt, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.code.toString())
        }
    }

    class CustomJvUIntDeserializer : ValueDeserializer<JsonValueUInt>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): JsonValueUInt =
            JsonValueUInt(p.string.toUInt())
    }

    data class HoldsPropCustomSerializedJv(
        @get:JsonSerialize(using = CustomJvUIntSerializer::class)
        @param:JsonDeserialize(using = CustomJvUIntDeserializer::class)
        val code: JsonValueUInt,
    )

    data class HoldsJsonValueMaybeUnits(val v: JsonValueMaybeUnits)

    data class HoldsJsonValueMaybeTimeout(val v: JsonValueMaybeTimeout)

    data class HoldsJsonValueUnitsList(val v: JsonValueUnitsList)

    data class HoldsJsonValueReturningBeanList(val v: JsonValueReturningBeanList)

    data class HoldsValueClassFunReturningBean(val v: ValueClassFunReturningBean)

    class JsonValueBox<T>(@get:JsonValue val value: T)

    data class JsonValueNullableUInt(@get:JsonValue val code: UInt?)

    data class JsonValueNullableULong(@get:JsonValue val code: ULong?)

    data class JsonValueNullableUShort(@get:JsonValue val code: UShort?)

    data class JsonValueNullableUByte(@get:JsonValue val code: UByte?)

    data class JsonValueNullableDuration(@get:JsonValue val span: Duration?)

    @JsonSerialize(using = ToStringSerializer::class)
    data class JsonValueCustomSerialized(@get:JsonValue val code: UInt) {
        override fun toString(): String = code.toString()

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): JsonValueCustomSerialized = JsonValueCustomSerialized(raw.toUInt())
        }
    }

    class JsonValueDisabled(@get:JsonValue(false) val code: UInt, val label: String)

    open class JsonValueSuper(@get:JsonValue val code: UInt)

    class JsonValueSub(code: UInt) : JsonValueSuper(code)

    interface JsonValueInterface {
        @JsonValue
        fun raw(): UInt
    }

    class JsonValueInterfaceImpl(private val code: UInt) : JsonValueInterface {
        override fun raw(): UInt = code
    }

    data class HoldsJsonValueUInt(val code: JsonValueUInt)

    data class HoldsJsonValueULong(val code: JsonValueULong)

    data class HoldsJsonValueUShort(val code: JsonValueUShort)

    data class HoldsJsonValueUByte(val code: JsonValueUByte)

    data class HoldsJsonValueDuration(val span: JsonValueDuration)

    data class HoldsJsonValueField(val code: JsonValueFieldUInt)

    data class HoldsJsonValueMethod(val code: JsonValueMethodUInt)

    data class HoldsJsonValueMethodDuration(val span: JsonValueMethodDuration)

    data class HoldsJsonValueEnum(val code: JsonValueEnumUInt)

    data class HoldsJsonValueFunUInt(val code: JsonValueFunUInt)

    data class HoldsJsonValueFunDuration(val span: JsonValueFunDuration)

    data class HoldsJsonValueWrappedUnits(val units: JsonValueWrappedUnits)

    data class HoldsJsonValueSub(val code: JsonValueSub)

    data class HoldsJsonValueInterfaceImpl(val code: JsonValueInterfaceImpl)

    data class HoldsJsonValueInList(val items: List<JsonValueUInt>)

    data class HoldsJsonValueInMapKey(val items: Map<JsonValueUInt, String>)

    data class HoldsJsonValueInMapValue(val items: Map<String, JsonValueDuration>)

    data class HoldsJsonValueWriteOnly(
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val code: JsonValueUInt,
    )

    data class HoldsJsonValueReadOnly(
        @get:JsonProperty(access = JsonProperty.Access.READ_ONLY) val code: JsonValueUInt = JsonValueUInt(0u),
    )

    class HoldsJsonValueInAnyGetter(val id: String) {
        @JsonAnyGetter
        fun extra(): Map<String, JsonValueUInt> = emptyMap()
    }

    data class HoldsJsonValueIgnored(val note: String, @JsonIgnore val code: JsonValueUInt = JsonValueUInt(0u))

    data class HoldsJsonValueBoxUInt(val code: JsonValueBox<UInt>)

    data class HoldsJsonValueBoxDuration(val span: JsonValueBox<Duration>)

    data class HoldsJsonValueCustomSerialized(val code: JsonValueCustomSerialized)

    data class HoldsJsonValueDisabled(val code: JsonValueDisabled)

    data class HoldsJsonValueNullable(
        val uInt: JsonValueNullableUInt,
        val uLong: JsonValueNullableULong,
        val uShort: JsonValueNullableUShort,
        val uByte: JsonValueNullableUByte,
        val duration: JsonValueNullableDuration,
    )

    private fun reserve(type: Class<*>) = CommandManifest("Reserve", schema = schemaRef(type.name))

    private fun reserved(type: Class<*>) = EventManifest("Reserved", schema = schemaRef(type.name))

    private fun fragment(
        command: Class<*>? = null,
        event: Class<*>? = null,
        state: Class<*> = Account::class.java,
        response: Class<*>? = null,
    ) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "stock",
                        state = StateManifest(schemaRef(state.name)),
                        commands = listOfNotNull(command).map(::reserve),
                        events = listOfNotNull(event).map(::reserved),
                    ),
                ),
                routes = listOfNotNull(response).map {
                    ServiceRouteManifest(
                        name = "show",
                        route = RouteManifest("GET", "/show"),
                        response = mapOf("\$ref" to schemaRef(it.name)),
                    )
                },
            ),
        ),
    )

    private fun refusal(fragment: Manifest, overrides: Map<String, String> = emptyMap()): String =
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, overrides).complete(fragment)
        }.message.orEmpty()

    companion object {
        private const val REFUSED = "Properties whose type is a value class over an unsigned number"
        private const val JSON_VALUE_REFUSED = "Members marked @JsonValue whose type is an unsigned number or"

        @JvmStatic
        fun widths(): List<Arguments> = listOf(
            Arguments.of(OfUInt::class.java, "UInt"),
            Arguments.of(OfNullableUInt::class.java, "UInt"),
            Arguments.of(OfULong::class.java, "ULong"),
            Arguments.of(OfNullableULong::class.java, "ULong"),
            Arguments.of(OfUShort::class.java, "UShort"),
            Arguments.of(OfNullableUShort::class.java, "UShort"),
            Arguments.of(OfUByte::class.java, "UByte"),
            Arguments.of(OfNullableUByte::class.java, "UByte"),
        )

        @JvmStatic
        fun jsonValueTypes(): List<Arguments> = listOf(
            Arguments.of(HoldsJsonValueUInt::class.java, "${JsonValueUInt::class.java.name}.code", "UInt"),
            Arguments.of(HoldsJsonValueULong::class.java, "${JsonValueULong::class.java.name}.code", "ULong"),
            Arguments.of(HoldsJsonValueUShort::class.java, "${JsonValueUShort::class.java.name}.code", "UShort"),
            Arguments.of(HoldsJsonValueUByte::class.java, "${JsonValueUByte::class.java.name}.code", "UByte"),
            Arguments.of(
                HoldsJsonValueDuration::class.java,
                "${JsonValueDuration::class.java.name}.span",
                "kotlin.time.Duration",
            ),
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("widths")
    fun `a value class over an unsigned number should fail the generation in a command, an event and a state`(
        type: Class<*>,
        width: String,
    ) {
        val line = "${type.name}#count, a value class over $width"
        listOf(fragment(command = type), fragment(event = type), fragment(state = type)).forEach { fragment ->
            refusal(fragment).assert().describedAs(type.name).contains(
                REFUSED,
                line,
                "Hold the unsigned number itself, or a value class over a Long or a String",
            )
        }
    }

    @Test
    fun `an element or a type argument should fail the generation, through nested ones`() {
        val units = Units::class.qualifiedName
        listOf(
            Triple(InList::class.java, "items", "kotlin.collections.List<$units>"),
            Triple(InMap::class.java, "items", "kotlin.collections.Map<kotlin.String, $units>"),
            Triple(InArray::class.java, "items", "kotlin.Array<$units>"),
            Triple(InPage::class.java, "page", "${Page::class.qualifiedName}<$units>"),
            Triple(InNestedList::class.java, "items", "kotlin.collections.List<kotlin.collections.List<$units>>"),
        ).forEach { (type, property, declared) ->
            refusal(fragment(command = type)).assert().describedAs(type.name)
                .contains(REFUSED, "${type.name}#$property, a value class over UInt in its type $declared")
        }
        refusal(fragment(event = InNestedMap::class.java)).assert().contains(
            "${InNestedMap::class.java.name}#items, a value class over ULong in its type",
        )
    }

    @Test
    fun `a map's key, and a type argument a supertype binds, should fail the generation too`() {
        refusal(fragment(command = InMapKey::class.java)).assert()
            .contains(REFUSED, "${InMapKey::class.java.name}#items, a value class over UInt in its type")
        // Kotlin reflection gives a subclass's inherited property its bound type; a Java subclass has no Kotlin
        // metadata, and Jackson resolves it.
        listOf(
            PagedUnits::class.java,
            HeldUnits::class.java,
            PagedList::class.java,
            JavaPagedUnits::class.java
        ).forEach { type ->
            refusal(fragment(command = type)).assert().describedAs(type.name)
                .contains(REFUSED, "${type.name}#item, a value class over UInt")
        }
    }

    @Test
    fun `a property only read or only written should fail the generation too`() {
        listOf(WriteOnly::class.java, ReadOnly::class.java).forEach { type ->
            refusal(fragment(command = type)).assert().describedAs(type.name)
                .contains(REFUSED, "${type.name}#count, a value class over UInt")
        }
    }

    @Test
    fun `a schema override should not let it through, nor a value that holds it`() {
        val override = mapOf(Units::class.java.name to """{"type":"integer","format":"int32"}""")
        refusal(fragment(command = OfUInt::class.java), override).assert()
            .contains(REFUSED, "${OfUInt::class.java.name}#count, a value class over UInt")
        refusal(fragment(command = Holder::class.java), override).assert()
            .contains("${OfUInt::class.java.name}#count, a value class over UInt")
    }

    @Test
    fun `the unsigned number itself, a value class over a signed one and an ignored property should pass`() {
        listOf(PlainUInt::class.java, OfCents::class.java, Ignored::class.java).forEach { type ->
            val completed = SchemaIntrospector(javaClass.classLoader).complete(fragment(command = type))
            SchemaIntrospectorFixtures.defOf(completed, type).assert().describedAs(type.name).isNotEmpty()
        }
    }

    @Test
    fun `live serialization proves non-null @JsonValue unsigned and Duration write raw JVM values while nullable ones write properly`() {
        val mapper = StateJson.mapper
        // Non-null @JsonValue members write raw JVM signed/internal primitives (not unsigned or ISO-8601).
        mapper.writeValueAsString(JsonValueUInt(UInt.MAX_VALUE)).assert().isEqualTo("-1")
        mapper.writeValueAsString(JsonValueULong(ULong.MAX_VALUE)).assert().isEqualTo("-1")
        mapper.writeValueAsString(JsonValueUShort(UShort.MAX_VALUE)).assert().isEqualTo("-1")
        mapper.writeValueAsString(JsonValueUByte(UByte.MAX_VALUE)).assert().isEqualTo("-1")
        val rawDuration = mapper.writeValueAsString(JsonValueDuration(5.seconds))
        rawDuration.assert().doesNotContain("PT5S")
        mapper.writeValueAsString(JsonValueFieldUInt(UInt.MAX_VALUE)).assert().isEqualTo("-1")
        mapper.writeValueAsString(JsonValueMethodUInt(UInt.MAX_VALUE)).assert().isEqualTo("-1")
        mapper.writeValueAsString(JsonValueMethodDuration(5.seconds)).assert().isEqualTo(rawDuration)
        mapper.writeValueAsString(JsonValueEnumUInt.MAX).assert().isEqualTo("-1")
        mapper.writeValueAsString(JsonValueChainedEnum.OUTER).assert().isEqualTo("-1")
        mapper.writeValueAsString(JsonValueWrappedUnits(Units(UInt.MAX_VALUE))).assert().isEqualTo("-1")
        mapper.writeValueAsString(JsonValueMaybeUnits(-1)).assert().isEqualTo("-1")
        mapper.writeValueAsString(JsonValueMaybeTimeout(5)).assert().isEqualTo(rawDuration)
        // @JvmInline value class @JsonValue functions write raw primitives; generic Box<T> boxes as Object.
        mapper.writeValueAsString(JsonValueFunUInt(-1)).assert().isEqualTo("-1")
        mapper.writeValueAsString(JsonValueFunDuration(5)).assert().isEqualTo(rawDuration)
        mapper.writeValueAsString(JsonValueBox(UInt.MAX_VALUE)).assert().isEqualTo("4294967295")
        mapper.writeValueAsString(JsonValueBox(5.seconds)).assert().isEqualTo("\"PT5S\"")
        // Reading raw values back as UInt / Duration fails under Wow's JSON.
        assertThrows<JacksonException> { mapper.readValue("-1", UInt::class.java) }
        assertThrows<JacksonException> { mapper.readValue(rawDuration, Duration::class.java) }
        // Nullable @JsonValue members are boxed on the JVM and write/read properly.
        mapper.writeValueAsString(JsonValueNullableUInt(UInt.MAX_VALUE)).assert().isEqualTo("4294967295")
        mapper.writeValueAsString(JsonValueNullableULong(ULong.MAX_VALUE)).assert().isEqualTo("18446744073709551615")
        mapper.writeValueAsString(JsonValueNullableUShort(UShort.MAX_VALUE)).assert().isEqualTo("65535")
        mapper.writeValueAsString(JsonValueNullableUByte(UByte.MAX_VALUE)).assert().isEqualTo("255")
        mapper.writeValueAsString(JsonValueNullableDuration(5.seconds)).assert().isEqualTo("\"PT5S\"")
        mapper.readValue("4294967295", JsonValueNullableUInt::class.java).assert()
            .isEqualTo(JsonValueNullableUInt(UInt.MAX_VALUE))
        mapper.readValue("\"PT5S\"", JsonValueNullableDuration::class.java).assert()
            .isEqualTo(JsonValueNullableDuration(5.seconds))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("jsonValueTypes")
    fun `a non-null @JsonValue member of an unsigned number or Duration should fail the generation`(
        type: Class<*>,
        member: String,
        kind: String,
    ) {
        val override = mapOf(
            member.substringBeforeLast('.') to """{"type":"string"}""",
        )
        listOf(
            fragment(command = type),
            fragment(event = type),
            fragment(state = type),
            fragment(response = type),
        ).forEach { fragment ->
            refusal(fragment, override).assert().describedAs(type.name).contains(
                JSON_VALUE_REFUSED,
                member,
                kind,
                "no schema override lets it through",
            )
        }
    }

    @Test
    fun `a non-null @JsonValue member should be refused across fields, methods, enums, value classes, containers, and map keys`() {
        listOf(
            HoldsJsonValueField::class.java to "${JsonValueFieldUInt::class.java.name}.code",
            HoldsJsonValueMethod::class.java to "${JsonValueMethodUInt::class.java.name}.raw()",
            HoldsJsonValueMethodDuration::class.java to "${JsonValueMethodDuration::class.java.name}.raw()",
            HoldsJsonValueEnum::class.java to "${JsonValueEnumUInt::class.java.name}.code",
            HoldsJsonValueChainedEnum::class.java to "${JsonValueEnumUInt::class.java.name}.code",
            HoldsJsonValueTimeoutsList::class.java to "${JsonValueTimeoutsList::class.java.name}.json()",
            HoldsJsonValueFunUInt::class.java to "${JsonValueFunUInt::class.java.name}.code()",
            HoldsJsonValueFunDuration::class.java to "${JsonValueFunDuration::class.java.name}.span()",
            HoldsJsonValueWrappedUnits::class.java to "${JsonValueWrappedUnits::class.java.name}.units",
            HoldsJsonValueMaybeUnits::class.java to "${JsonValueMaybeUnits::class.java.name}.json()",
            HoldsJsonValueMaybeTimeout::class.java to "${JsonValueMaybeTimeout::class.java.name}.json()",
            HoldsJsonValueUnitsList::class.java to "${JsonValueUnitsList::class.java.name}.json()",
            HoldsWriteOnlyNestedBean::class.java to "${JsonValueUInt::class.java.name}.code",
            HoldsAnyGetterNestedBean::class.java to "${JsonValueUInt::class.java.name}.code",
            HoldsJsonValueReturningBeanList::class.java to "${JsonValueUInt::class.java.name}.code",
            HoldsValueClassFunReturningBean::class.java to "${JsonValueUInt::class.java.name}.code",
            HoldsConvertedNestedBean::class.java to "${JsonValueUInt::class.java.name}.code",
            HoldsJsonValueSub::class.java to "${JsonValueSuper::class.java.name}.code",
            HoldsJsonValueInterfaceImpl::class.java to "${JsonValueInterfaceImpl::class.java.name}.raw()",
            HoldsJsonValueInList::class.java to "${JsonValueUInt::class.java.name}.code",
            HoldsJsonValueInMapKey::class.java to "${JsonValueUInt::class.java.name}.code",
            HoldsJsonValueInMapValue::class.java to "${JsonValueDuration::class.java.name}.span",
            HoldsJsonValueWriteOnly::class.java to "${JsonValueUInt::class.java.name}.code",
            HoldsJsonValueReadOnly::class.java to "${JsonValueUInt::class.java.name}.code",
            HoldsJsonValueInAnyGetter::class.java to "${JsonValueUInt::class.java.name}.code",
            JsonValueUInt::class.java to "${JsonValueUInt::class.java.name}.code",
        ).forEach { (type, member) ->
            refusal(fragment(command = type)).assert().describedAs(type.name).contains(
                JSON_VALUE_REFUSED,
                member,
                "no schema override lets it through",
            )
        }
    }

    @Test
    fun `a nullable, generic, disabled, custom-serialized, or ignored @JsonValue member should keep building`() {
        val nullable = SchemaIntrospector(javaClass.classLoader)
            .complete(fragment(command = HoldsJsonValueNullable::class.java))
        SchemaIntrospectorFixtures.defOf(nullable, HoldsJsonValueNullable::class.java).assert().isNotEmpty()

        listOf(
            HoldsJsonValueIgnored::class.java to emptyMap(),
            HoldsJsonValueDisabled::class.java to emptyMap(),
            HoldsOuterOverFunUInt::class.java to emptyMap(),
            HoldsPropCustomSerializedJv::class.java to
                mapOf("${HoldsPropCustomSerializedJv::class.java.name}#code" to """{"type":"string"}"""),
            HoldsMemberCustomSerializedUInt::class.java to
                mapOf(MemberCustomSerializedUInt::class.java.name to """{"type":"string"}"""),
            HoldsJsonKeyedUIntMap::class.java to emptyMap(),
            HoldsKeyUsingUIntMap::class.java to emptyMap(),
            HoldsJsonValueBoxedUIntList::class.java to
                mapOf(
                    JsonValueBoxedUIntList::class.java.name to
                        """{"type":"array","items":{"type":"integer","format":"int64"}}""",
                ),
            HoldsJsonValueBoxedDurationMap::class.java to
                mapOf(
                    JsonValueBoxedDurationMap::class.java.name to
                        """{"type":"object","additionalProperties":{"type":"string","format":"duration"}}""",
                ),
            HoldsJsonValueCustomSerialized::class.java to
                mapOf(JsonValueCustomSerialized::class.java.name to """{"type":"string"}"""),
            HoldsJsonValueBoxUInt::class.java to
                mapOf(JsonValueBox::class.java.name to """{"type":"integer","format":"int64"}"""),
            HoldsJsonValueBoxDuration::class.java to
                mapOf(JsonValueBox::class.java.name to """{"type":"string","format":"duration"}"""),
        ).forEach { (type, overrides) ->
            val completed = SchemaIntrospector(javaClass.classLoader, overrides).complete(fragment(command = type))
            SchemaIntrospectorFixtures.defOf(completed, type).assert().describedAs(type.name).isNotEmpty()
        }
    }
}
