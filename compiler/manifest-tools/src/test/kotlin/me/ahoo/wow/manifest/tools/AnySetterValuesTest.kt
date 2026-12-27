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
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.TreeNode
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.KeyDeserializer
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.node.StringNode
import tools.jackson.databind.ser.std.StdSerializer
import tools.jackson.databind.util.StdConverter
import java.math.BigDecimal
import java.time.Instant
import java.util.Date
import java.util.Optional
import kotlin.time.Duration

/**
 * An event's or decided command's `@JsonAnySetter` is written as `additionalProperties: true` in the Manifest, so its
 * value type is neither compared nor recorded: only `JsonNode` or nullable `Any?` entry values (plus direct
 * `JsonNode`/`ObjectNode` container fields or creator parameters, with `String`/`Any?` keys and no custom deserializer,
 * type id, or key filter) may stand there (#11115).
 */
class AnySetterValuesTest {
    class DummyState {
        var id: String = ""
            private set
    }

    /** Exact shapes from #11115: constructor-param and method any-setters holding a bean whose field is lost or computed. */
    data class Pack(val id: String, val qty: Int)

    data class PackWithoutQty(val id: String)

    data class PackComputedQty(val id: String) {
        val qty: Int get() = 1
    }

    data class NotedByParam(val id: String, @JsonAnySetter val more: Map<String, Pack> = emptyMap()) {
        @JsonAnyGetter
        fun entries(): Map<String, Pack> = more
    }

    data class NotedLostQty(val id: String, @JsonAnySetter val more: Map<String, PackWithoutQty> = emptyMap()) {
        @JsonAnyGetter
        fun entries(): Map<String, PackWithoutQty> = more
    }

    class NotedComputedQty(val id: String) {
        private val held = LinkedHashMap<String, PackComputedQty>()

        @JsonAnyGetter
        fun more(): Map<String, PackComputedQty> = held

        @JsonAnySetter
        fun put(name: String, value: PackComputedQty) {
            held[name] = value
        }
    }

    /** Field `@JsonAnySetter`. */
    class NotedByField(val id: String) {
        @field:JsonAnySetter
        @get:JsonAnyGetter
        var more: MutableMap<String, Pack> = LinkedHashMap()
    }

    /** `@JsonCreator` factory parameter `@JsonAnySetter`. */
    class NotedByFactory private constructor(val id: String, private val held: Map<String, Pack>) {
        @JsonAnyGetter
        fun more(): Map<String, Pack> = held

        companion object {
            @JvmStatic
            @JsonCreator
            fun create(
                @JsonProperty("id") id: String,
                @JsonAnySetter more: Map<String, Pack>,
            ): NotedByFactory = NotedByFactory(id, more)
        }
    }

    /** `@JsonDeserialize(builder = ...)` whose builder has `@JsonAnySetter`. */
    @JsonDeserialize(builder = NotedByBuilder.Builder::class)
    class NotedByBuilder(val id: String, private val held: Map<String, Pack>) {
        @JsonAnyGetter
        fun entries(): Map<String, Pack> = held

        @JsonPOJOBuilder(withPrefix = "")
        class Builder {
            var id: String = ""
            private val held = LinkedHashMap<String, Pack>()

            @JsonAnySetter
            fun put(name: String, value: Pack): Builder {
                held[name] = value
                return this
            }

            fun build(): NotedByBuilder = NotedByBuilder(id, held)
        }
    }

    /** Generic holder bound to a concrete type parameter. */
    open class GenericAny<T>(val id: String) {
        private val held = LinkedHashMap<String, T>()

        @JsonAnyGetter
        fun more(): Map<String, T> = held

        @JsonAnySetter
        fun put(name: String, value: T) {
            held[name] = value
        }
    }

    data class EventWithGenericPack(val id: String, val holder: GenericAny<Pack>)

    data class EventWithGenericJsonNode(val id: String, val holder: GenericAny<JsonNode>)

    /** Nested reachability: List, Optional, Map, @JsonUnwrapped, @JvmInline value class, polymorphic subtype. */
    data class EventWithListPackAny(val id: String, val items: List<NotedByParam>)

    data class EventWithOptionalPackAny(val id: String, val opt: Optional<NotedByParam>)

    data class EventWithMapOfNoted(val id: String, val nested: Map<String, NotedByParam>)

    data class EventWithUnwrappedPackAny(val outerId: String, @get:JsonUnwrapped val inner: NotedByParam)

    @JvmInline
    value class WrapNoted(val noted: NotedByParam)

    data class EventWithValueClassPackAny(val id: String, val wrapped: WrapNoted)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(value = PolyPlain::class, name = "plain"),
        JsonSubTypes.Type(value = PolyPackAny::class, name = "pack"),
    )
    sealed interface Poly

    data class PolyPlain(val id: String) : Poly

    data class PolyPackAny(val id: String, @JsonAnySetter val more: Map<String, Pack> = emptyMap()) : Poly {
        @JsonAnyGetter
        fun entries(): Map<String, Pack> = more
    }

    data class EventWithPolyPackAny(val id: String, val poly: Poly)

    /** Typed scalars, containers, value classes, and lossy types — all refused so no narrowing can go unseen. */
    enum class Flag { A, B }

    @JvmInline
    value class Code(val raw: String)

    class AnyString(val id: String) {
        private val held = LinkedHashMap<String, String>()

        @JsonAnyGetter
        fun more(): Map<String, String> = held

        @JsonAnySetter
        fun put(name: String, value: String) {
            held[name] = value
        }
    }

    class AnyNullableInt(val id: String) {
        private val held = LinkedHashMap<String, Int?>()

        @JsonAnyGetter
        fun more(): Map<String, Int?> = held

        @JsonAnySetter
        fun put(name: String, value: Int?) {
            held[name] = value
        }
    }

    class AnyBigDecimal(val id: String) {
        private val held = LinkedHashMap<String, BigDecimal>()

        @JsonAnyGetter
        fun more(): Map<String, BigDecimal> = held

        @JsonAnySetter
        fun put(name: String, value: BigDecimal) {
            held[name] = value
        }
    }

    class AnyListOfString(val id: String) {
        private val held = LinkedHashMap<String, List<String>>()

        @JsonAnyGetter
        fun more(): Map<String, List<String>> = held

        @JsonAnySetter
        fun put(name: String, value: List<String>) {
            held[name] = value
        }
    }

    class AnyMapOfAny(val id: String) {
        private val held = LinkedHashMap<String, Map<String, Any?>>()

        @JsonAnyGetter
        fun more(): Map<String, Map<String, Any?>> = held

        @JsonAnySetter
        fun put(name: String, value: Map<String, Any?>) {
            held[name] = value
        }
    }

    class AnySet(val id: String) {
        private val held = LinkedHashMap<String, Set<String>>()

        @JsonAnyGetter
        fun more(): Map<String, Set<String>> = held

        @JsonAnySetter
        fun put(name: String, value: Set<String>) {
            held[name] = value
        }
    }

    class AnyDouble(val id: String) {
        private val held = LinkedHashMap<String, Double>()

        @JsonAnyGetter
        fun more(): Map<String, Double> = held

        @JsonAnySetter
        fun put(name: String, value: Double) {
            held[name] = value
        }
    }

    class AnyDate(val id: String) {
        private val held = LinkedHashMap<String, Date>()

        @JsonAnyGetter
        fun more(): Map<String, Date> = held

        @JsonAnySetter
        fun put(name: String, value: Date) {
            held[name] = value
        }
    }

    class AnyInstant(val id: String) {
        private val held = LinkedHashMap<String, Instant>()

        @JsonAnyGetter
        fun more(): Map<String, Instant> = held

        @JsonAnySetter
        fun put(name: String, value: Instant) {
            held[name] = value
        }
    }

    class AnyDuration(val id: String) {
        @field:JsonAnySetter
        @get:JsonAnyGetter
        var more: Map<String, Duration> = emptyMap()
    }

    class AnyEnum(val id: String) {
        private val held = LinkedHashMap<String, Flag>()

        @JsonAnyGetter
        fun more(): Map<String, Flag> = held

        @JsonAnySetter
        fun put(name: String, value: Flag) {
            held[name] = value
        }
    }

    class AnyByteArray(val id: String) {
        private val held = LinkedHashMap<String, ByteArray>()

        @JsonAnyGetter
        fun more(): Map<String, ByteArray> = held

        @JsonAnySetter
        fun put(name: String, value: ByteArray) {
            held[name] = value
        }
    }

    class AnyCode(val id: String) {
        @field:JsonAnySetter
        @get:JsonAnyGetter
        var more: Map<String, Code> = emptyMap()
    }

    class AnyNonStringKey(val id: String) {
        @field:JsonAnySetter
        @get:JsonAnyGetter
        var more: MutableMap<Int, Any?> = LinkedHashMap()
    }

    /** Custom deserializers, converters, type info, subtypes, and key filters directly on `@JsonAnySetter`. */
    class AnyContentAsPack(val id: String) {
        @field:JsonAnySetter
        @field:JsonDeserialize(contentAs = Pack::class)
        val more: MutableMap<String, Any?> = LinkedHashMap()

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more
    }

    class CustomAnyDeser : StdDeserializer<Any>(Any::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Any = p.string
    }

    class CustomKeyDeser : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = key
    }

    class IdentityAnyConverter : StdConverter<Any?, Any?>() {
        override fun convert(value: Any?): Any? = value
    }

    class AnyUsingDeser(val id: String) {
        private val held = LinkedHashMap<String, Any?>()

        @JsonAnyGetter
        fun more(): Map<String, Any?> = held

        @JsonAnySetter
        @JsonDeserialize(using = CustomAnyDeser::class)
        fun put(name: String, value: Any?) {
            held[name] = value
        }
    }

    class AnyContentUsingDeser(val id: String) {
        @field:JsonAnySetter
        @field:JsonDeserialize(contentUsing = CustomAnyDeser::class)
        val more: MutableMap<String, Any?> = LinkedHashMap()

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more
    }

    class AnyKeyUsingDeser(val id: String) {
        @field:JsonAnySetter
        @field:JsonDeserialize(keyUsing = CustomKeyDeser::class)
        val more: MutableMap<String, Any?> = LinkedHashMap()

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more
    }

    class AnyConverterMethod(val id: String) {
        private val held = LinkedHashMap<String, Any?>()

        @JsonAnyGetter
        fun more(): Map<String, Any?> = held

        @JsonAnySetter
        @JsonDeserialize(converter = IdentityAnyConverter::class)
        fun put(name: String, value: Any?) {
            held[name] = value
        }
    }

    class AnyContentConverterField(val id: String) {
        @field:JsonAnySetter
        @field:JsonDeserialize(contentConverter = IdentityAnyConverter::class)
        val more: MutableMap<String, Any?> = LinkedHashMap()

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more
    }

    class AnyTypeInfoOnly(val id: String) {
        private val held = LinkedHashMap<String, Any?>()

        @JsonAnyGetter
        fun more(): Map<String, Any?> = held

        @JsonAnySetter
        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        fun put(name: String, value: Any?) {
            held[name] = value
        }
    }

    class AnySubTypesOnly(val id: String) {
        private val held = LinkedHashMap<String, Any?>()

        @JsonAnyGetter
        fun more(): Map<String, Any?> = held

        @JsonAnySetter
        @JsonSubTypes(JsonSubTypes.Type(value = Pack::class, name = "pack"))
        fun put(name: String, value: Any?) {
            held[name] = value
        }
    }

    class AnyIncludePropertiesOnSetter(val id: String) {
        @field:JsonAnySetter
        @field:JsonIncludeProperties("id")
        val more: MutableMap<String, Any?> = LinkedHashMap()

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more
    }

    class AnyIgnorePropertiesOnSetter(val id: String) {
        @field:JsonAnySetter
        @field:JsonIgnoreProperties("qty")
        val more: MutableMap<String, Any?> = LinkedHashMap()

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more
    }

    /** Creator parameter `@JsonAnySetter` takes precedence over a method `@JsonAnySetter` in Jackson. */
    class AnyParamBeatsMethod(val id: String, @param:JsonAnySetter val more: Map<String, Pack> = emptyMap()) {
        @JsonAnyGetter
        fun entries(): Map<String, Pack> = more

        @JsonAnySetter
        @Suppress("UNUSED_PARAMETER")
        fun put(name: String, value: Any?) = Unit
    }

    /** Property-level `@JsonDeserialize(as / contentAs / converter)` and narrower creator param reaching an any-setter. */
    data class EventWithDeserializeAs(val id: String, @param:JsonDeserialize(`as` = NotedByParam::class) val box: Any)

    data class EventWithDeserializeContentAs(
        val id: String,
        @param:JsonDeserialize(contentAs = NotedByParam::class) val items: List<Any>,
    )

    class EventWithNarrowParam(val id: String, body: NotedByParam) {
        val body: Any = body
    }

    /** Non-sealed polymorphic base whose unlisted `defaultImpl` carries a typed `@JsonAnySetter`. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind", defaultImpl = UnlistedDefaultNoted::class)
    @JsonSubTypes(JsonSubTypes.Type(value = ListedPlain::class, name = "plain"))
    interface OpenShape

    data class ListedPlain(val id: String) : OpenShape

    data class UnlistedDefaultNoted(
        val id: String,
        @JsonAnySetter val more: Map<String, Pack> = emptyMap(),
    ) : OpenShape {
        @JsonAnyGetter
        fun entries(): Map<String, Pack> = more
    }

    data class EventWithDefaultImplAny(val id: String, val shape: OpenShape)

    /** Class-level and property-level deserialization converters reaching beans with typed `@JsonAnySetter`. */
    class NotedConverter : StdConverter<NotedByParam, ConvertedEvent>() {
        override fun convert(value: NotedByParam): ConvertedEvent = ConvertedEvent(value.id)
    }

    @JsonDeserialize(converter = NotedConverter::class)
    data class ConvertedEvent(val id: String)

    class MapNotedConverter : StdConverter<Map<String, NotedByParam>, ConvertedMapEvent>() {
        override fun convert(value: Map<String, NotedByParam>): ConvertedMapEvent =
            ConvertedMapEvent(value.keys.firstOrNull().orEmpty())
    }

    @JsonDeserialize(converter = MapNotedConverter::class)
    data class ConvertedMapEvent(val id: String)

    class NotedToStringConverter : StdConverter<NotedByParam, String>() {
        override fun convert(value: NotedByParam): String = value.id
    }

    data class EventWithPropertyConverter(
        val id: String,
        @param:JsonDeserialize(converter = NotedToStringConverter::class) val tag: String,
    )

    class CommandWithWriteOnlyConverter(val id: String) {
        @set:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @set:JsonDeserialize(converter = NotedToStringConverter::class)
        var secret: String? = null
    }

    /** `@JsonDeserialize(as = ...)` on a base class redirecting to a concrete subclass with a Pack `@JsonAnySetter`. */
    @JsonDeserialize(`as` = SubWithPackAny::class)
    open class BaseRedirectedToAny(open val id: String) {
        protected val held = LinkedHashMap<String, Pack>()

        @JsonAnyGetter
        fun entries(): Map<String, Pack> = held
    }

    class SubWithPackAny(override val id: String) : BaseRedirectedToAny(id) {
        @JsonAnySetter
        fun put(name: String, value: Pack) {
            held[name] = value
        }
    }

    /** Custom-written (`@JsonValue`, `@JsonSerialize(using/converter)`) classes read property-by-property or via creator. */
    class DelegatingJsonValueHolder
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(private val noted: NotedByParam) {
        @JsonValue
        fun json(): Map<String, Any?> = mapOf("id" to noted.id) + noted.more
    }

    data class EventWithDelegatingJsonValue(val id: String, val holder: DelegatingJsonValueHolder)

    class PropertiesJsonValueAny
    @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
    constructor(
        @param:JsonProperty("id") val id: String,
        @param:JsonAnySetter val more: Map<String, Pack> = emptyMap(),
    ) {
        @JsonValue
        fun json(): Map<String, Any?> = mapOf("id" to id) + more
    }

    data class EventWithPropertiesJsonValueAny(val id: String, val holder: PropertiesJsonValueAny)

    class CustomWrittenAnySerializer : StdSerializer<CustomWrittenAny>(CustomWrittenAny::class.java) {
        override fun serialize(value: CustomWrittenAny, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeStringProperty("id", value.id)
            value.more.forEach { (k, v) -> gen.writePOJOProperty(k, v) }
            gen.writeEndObject()
        }
    }

    @JsonSerialize(using = CustomWrittenAnySerializer::class)
    data class CustomWrittenAny(val id: String, @JsonAnySetter val more: Map<String, Pack> = emptyMap())

    data class EventWithCustomWrittenAny(val id: String, val holder: CustomWrittenAny)

    class CustomConvertedAnyWriter : StdConverter<CustomConvertedAny, Map<String, Any?>>() {
        override fun convert(value: CustomConvertedAny): Map<String, Any?> = mapOf("id" to value.id) + value.more
    }

    @JsonSerialize(converter = CustomConvertedAnyWriter::class)
    data class CustomConvertedAny(val id: String, @JsonAnySetter val more: Map<String, Pack> = emptyMap())

    data class EventWithCustomConvertedAny(val id: String, val holder: CustomConvertedAny)

    /** Narrowed `TreeNode`/`JsonNode` subclasses and non-null `Any` entry values — all refused (F1, F8, F9). */
    class AnyObjectNodeMethod(val id: String) {
        private val held = LinkedHashMap<String, ObjectNode>()

        @JsonAnyGetter
        fun more(): Map<String, ObjectNode> = held

        @JsonAnySetter
        fun put(name: String, value: ObjectNode) {
            held[name] = value
        }
    }

    class AnyStringNodeMethod(val id: String) {
        private val held = LinkedHashMap<String, StringNode>()

        @JsonAnyGetter
        fun more(): Map<String, StringNode> = held

        @JsonAnySetter
        fun put(name: String, value: StringNode) {
            held[name] = value
        }
    }

    class AnyMapOfObjectNode(val id: String) {
        @field:JsonAnySetter
        @get:JsonAnyGetter
        var more: Map<String, ObjectNode> = emptyMap()
    }

    class AnyNonNullMethod(val id: String) {
        private val held = LinkedHashMap<String, Any>()

        @JsonAnyGetter
        fun more(): Map<String, Any> = held

        @JsonAnySetter
        fun put(name: String, value: Any) {
            held[name] = value
        }
    }

    data class AnyNonNullParam(val id: String, @JsonAnySetter val more: Map<String, Any> = emptyMap()) {
        @JsonAnyGetter
        fun entries(): Map<String, Any> = more
    }

    class AnyNonNullField(val id: String) {
        @field:JsonAnySetter
        @get:JsonAnyGetter
        var more: Map<String, Any> = emptyMap()
    }

    class BoundedGenericAny<T : Any>(val id: String) {
        private val held = LinkedHashMap<String, T>()

        @JsonAnyGetter
        fun more(): Map<String, T> = held

        @JsonAnySetter
        fun put(name: String, value: T) {
            held[name] = value
        }
    }

    data class EventWithBoundedGenericAny(val id: String, val holder: BoundedGenericAny<Any>)

    /** F10(a): write-only command properties read via custom deserializer or String converter are NOT falsely refused. */
    class CustomNotedDeser : StdDeserializer<NotedByParam>(NotedByParam::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NotedByParam = NotedByParam(p.string)
    }

    class StringToNotedConverter : StdConverter<String, NotedByParam>() {
        override fun convert(value: String): NotedByParam = NotedByParam(value)
    }

    class CommandWithWriteOnlyCustomDeser(val id: String) {
        @set:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @set:JsonDeserialize(using = CustomNotedDeser::class)
        var secret: NotedByParam? = null
    }

    class CommandWithWriteOnlyStringConverter(val id: String) {
        @set:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @set:JsonDeserialize(converter = StringToNotedConverter::class)
        var secret: NotedByParam? = null
    }

    /** F10(b): custom-written class whose property uses a converter or setter-based `@JsonUnwrapped` reaching Pack. */
    class CustomWrittenPropConverterSer : StdSerializer<CustomWrittenPropConverter>(
        CustomWrittenPropConverter::class.java,
    ) {
        override fun serialize(value: CustomWrittenPropConverter, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeName("tag")
            gen.writeStartObject()
            gen.writeStringProperty("id", value.tag)
            gen.writeEndObject()
            gen.writeEndObject()
        }
    }

    @JsonSerialize(using = CustomWrittenPropConverterSer::class)
    data class CustomWrittenPropConverter(
        @param:JsonDeserialize(converter = NotedToStringConverter::class) val tag: String,
    )

    data class EventWithCustomWrittenPropConverter(val id: String, val holder: CustomWrittenPropConverter)

    class CustomWrittenUnwrappedSer : StdSerializer<CustomWrittenUnwrapped>(CustomWrittenUnwrapped::class.java) {
        override fun serialize(value: CustomWrittenUnwrapped, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeStringProperty("id", value.inner.id)
            gen.writeEndObject()
        }
    }

    @JsonSerialize(using = CustomWrittenUnwrappedSer::class)
    class CustomWrittenUnwrapped {
        @set:JsonUnwrapped
        var inner: NotedByParam = NotedByParam("")
    }

    data class EventWithCustomWrittenUnwrapped(val id: String, val holder: CustomWrittenUnwrapped)

    class CustomWrittenDeserializeAsSer : StdSerializer<CustomWrittenDeserializeAs>(
        CustomWrittenDeserializeAs::class.java,
    ) {
        override fun serialize(value: CustomWrittenDeserializeAs, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeName("holder")
            gen.writeStartObject()
            gen.writeStringProperty("id", (value.holder as? NotedByParam)?.id ?: value.holder.toString())
            gen.writeEndObject()
            gen.writeEndObject()
        }
    }

    @JsonSerialize(using = CustomWrittenDeserializeAsSer::class)
    data class CustomWrittenDeserializeAs(@param:JsonDeserialize(`as` = NotedByParam::class) val holder: Any)

    data class EventWithCustomWrittenDeserializeAs(val id: String, val holder: CustomWrittenDeserializeAs)

    class CustomWrittenIgnoredSer : StdSerializer<CustomWrittenIgnoredAndComputed>(
        CustomWrittenIgnoredAndComputed::class.java,
    ) {
        override fun serialize(value: CustomWrittenIgnoredAndComputed, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeStringProperty("id", value.id)
            gen.writeEndObject()
        }
    }

    @JsonSerialize(using = CustomWrittenIgnoredSer::class)
    @JsonIgnoreProperties("hidden")
    class CustomWrittenIgnoredAndComputed(val id: String) {
        fun setHidden(@Suppress("UNUSED_PARAMETER") hidden: NotedByParam?) = Unit
        val computed: NotedByParam
            get() = NotedByParam(id)
    }

    data class EventWithCustomWrittenIgnoredAndComputed(val id: String, val holder: CustomWrittenIgnoredAndComputed)

    /** F10(c): custom-written generic class whose recursive property uses `@JsonDeserialize(using)` terminates cleanly. */
    class GrowingLoopSer : StdSerializer<GrowingLoop<*>>(GrowingLoop::class.java) {
        override fun serialize(value: GrowingLoop<*>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            value.value?.let { gen.writePOJOProperty("value", it) }
            value.next?.let { gen.writePOJOProperty("next", it) }
            gen.writeEndObject()
        }
    }

    class GrowingLoopNextDeser : StdDeserializer<GrowingLoop<*>>(GrowingLoop::class.java) {
        private fun decode(node: JsonNode?): Any? = when {
            node == null || node.isNull -> null
            node.isArray -> (0 until node.size()).map { decode(node.get(it)) }
            node.isString -> node.asString()
            else -> null
        }

        private fun decodeLoop(node: JsonNode?): GrowingLoop<Any>? {
            if (node == null || node.isNull || !node.isObject) return null
            @Suppress("UNCHECKED_CAST")
            return GrowingLoop(decode(node.get("value")), decodeLoop(node.get("next")) as GrowingLoop<List<Any>>?)
        }

        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): GrowingLoop<*> =
            decodeLoop(ctxt.readTree(p)) ?: GrowingLoop<Any>(null, null)
    }

    @JsonSerialize(using = GrowingLoopSer::class)
    class GrowingLoop<T>(
        val value: T?,
        @param:JsonDeserialize(using = GrowingLoopNextDeser::class) val next: GrowingLoop<List<T>>?,
    )

    data class EventWithGrowingLoop(val id: String, val loop: GrowingLoop<String>)

    /** Allowed untyped `@JsonAnySetter` shapes: `JsonNode` or nullable `Any?` entries (plus `ObjectNode` container). */
    data class AnyJsonNode(val id: String, @JsonAnySetter val more: Map<String, JsonNode> = emptyMap()) {
        @JsonAnyGetter
        fun entries(): Map<String, JsonNode> = more
    }

    class AnyObjectNodeField(val id: String) {
        @field:JsonAnySetter
        val more: ObjectNode = StateJson.mapper.createObjectNode()

        @JsonAnyGetter
        fun entries(): Map<String, JsonNode> = more.properties().associate { it.key to it.value }
    }

    class AnyObjectNodeParam(val id: String, @JsonAnySetter val more: ObjectNode) {
        @JsonAnyGetter
        fun entries(): Map<String, JsonNode> = more.properties().associate { it.key to it.value }
    }

    class AnyJsonNodeField(val id: String) {
        @field:JsonAnySetter
        val more: JsonNode = StateJson.mapper.createObjectNode()

        @JsonAnyGetter
        fun entries(): Map<String, JsonNode> = more.properties().associate { it.key to it.value }
    }

    data class AnyStarMap(val id: String, @JsonAnySetter val more: Map<String, *> = emptyMap<String, Any?>()) {
        @JsonAnyGetter
        fun entries(): Map<String, *> = more
    }

    data class EventWithGenericAny(val id: String, val holder: GenericAny<Any?>)

    class AnyTreeNodeMethod(val id: String) {
        private val held = LinkedHashMap<String, JsonNode>()

        @JsonAnyGetter
        fun more(): Map<String, JsonNode> = held

        @JsonAnySetter
        fun put(name: String, value: TreeNode) {
            held[name] = value as JsonNode
        }
    }

    data class AnyObject(val id: String, @JsonAnySetter val more: Map<String, Any?> = emptyMap()) {
        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more
    }

    class AnyAnyKey(val id: String) {
        private val held = LinkedHashMap<String, Any?>()

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = held

        @JsonAnySetter
        fun put(name: Any?, value: Any?) {
            held[name.toString()] = value
        }
    }

    /** Computed getter returning a bean with an any-setter is never read back by Jackson. */
    data class EventWithComputedAny(val id: String) {
        val computed: NotedByParam get() = NotedByParam(id)
    }

    /** Ordinary `Map<String, Pack>` property — the documented way out whose values ARE compared. */
    data class EventWithMapV1(val id: String, val more: Map<String, Pack>)

    data class EventWithMapV2Lost(val id: String, val more: Map<String, PackWithoutQty>)

    data class EventWithMapV2Computed(val id: String, val more: Map<String, PackComputedQty>)

    private fun introspect(manifest: Manifest, overrides: Map<String, String> = emptyMap()): Manifest =
        SchemaIntrospector(javaClass.classLoader, schemaOverrides = overrides).complete(manifest)

    private fun eventManifest(type: Class<*>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "order",
                        state = StateManifest(Manifest.schemaRef(DummyState::class.java.name)),
                        events = listOf(EventManifest("Noted", schema = Manifest.schemaRef(type.name))),
                    ),
                ),
            ),
        ),
    )

    private fun commandManifest(
        type: Class<*>,
        mounted: Boolean = false,
        system: Boolean = false,
    ): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "order",
                        state = StateManifest(Manifest.schemaRef(DummyState::class.java.name)),
                        commands = listOf(
                            CommandManifest(
                                "Note",
                                schema = Manifest.schemaRef(type.name),
                                mounted = mounted,
                                system = system,
                            ),
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun contextJobCommandManifest(type: Class<*>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "order",
                        state = StateManifest(Manifest.schemaRef(DummyState::class.java.name)),
                    ),
                ),
                commands = listOf(CommandManifest("Sweep", schema = Manifest.schemaRef(type.name))),
            ),
        ),
    )

    private fun stateManifest(type: Class<*>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(AggregateManifest("order", state = StateManifest(Manifest.schemaRef(type.name)))),
            ),
        ),
    )

    private fun routeManifest(request: Class<*>? = null, response: Class<*>? = null): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                routes = listOf(
                    ServiceRouteManifest(
                        name = "note",
                        route = RouteManifest("POST", "/shop/note"),
                        request = request?.let { mapOf("\$ref" to Manifest.schemaRef(it.name)) },
                        response = response?.let { mapOf("\$ref" to Manifest.schemaRef(it.name)) },
                    ),
                ),
            ),
        ),
    )

    private data class RefusalCase(val name: String, val type: Class<*>, val expectedDetail: String)

    private val refusalOverrides = mapOf(
        Code::class.java.name to """{"type":"string"}""",
        Duration::class.java.name to """{"type":"string"}""",
        DelegatingJsonValueHolder::class.java.name to """{"type":"object","additionalProperties":true}""",
        PropertiesJsonValueAny::class.java.name to """{"type":"object","additionalProperties":true}""",
        CustomWrittenAny::class.java.name to """{"type":"object","additionalProperties":true}""",
        CustomConvertedAny::class.java.name to """{"type":"object","additionalProperties":true}""",
        CustomWrittenPropConverter::class.java.name to """{"type":"object","properties":{"tag":{"type":"string"}}}""",
        CustomWrittenUnwrapped::class.java.name to """{"type":"object","properties":{"id":{"type":"string"}}}""",
        CustomWrittenDeserializeAs::class.java.name to """{"type":"object"}""",
        CustomWrittenIgnoredAndComputed::class.java.name to """{"type":"object","properties":{"id":{"type":"string"}}}""",
    )

    private fun eventRefusalTests(cases: List<RefusalCase>): List<DynamicTest> = cases.map { case ->
        dynamicTest(case.name) {
            val message = assertThrows<IllegalStateException> {
                introspect(eventManifest(case.type), refusalOverrides)
            }.message.orEmpty()
            message.assert().contains(
                "shop.order event Noted (${case.type.name}): ${case.expectedDetail}",
                "read the entries as JsonNode",
                "Map<String, V>",
            )
        }
    }

    private fun takes(owner: Class<*>, typeName: String): String = "@JsonAnySetter of ${owner.name} takes $typeName"

    private fun packCase(name: String, type: Class<*>, owner: Class<*> = type): RefusalCase =
        RefusalCase(name, type, takes(owner, Pack::class.java.name))

    private fun takesCase(name: String, type: Class<*>, valueType: String): RefusalCase =
        RefusalCase(name, type, takes(type, valueType))

    private fun customCase(name: String, type: Class<*>): RefusalCase =
        RefusalCase(name, type, "@JsonAnySetter of ${type.name} uses a custom deserializer")

    private fun filterCase(name: String, type: Class<*>): RefusalCase =
        RefusalCase(name, type, "@JsonAnySetter of ${type.name} filters entry keys")

    @TestFactory
    fun `event any-setter member forms and nested reachability paths are refused`(): List<DynamicTest> =
        eventRefusalTests(
            listOf(
                packCase("constructor param Pack (#11115)", NotedByParam::class.java),
                takesCase("param PackWithoutQty", NotedLostQty::class.java, PackWithoutQty::class.java.name),
                takesCase("method PackComputedQty", NotedComputedQty::class.java, PackComputedQty::class.java.name),
                packCase("field Pack", NotedByField::class.java),
                packCase("@JsonCreator factory param", NotedByFactory::class.java),
                packCase("builder any-setter", NotedByBuilder::class.java, NotedByBuilder.Builder::class.java),
                packCase("generic holder bound to Pack", EventWithGenericPack::class.java, GenericAny::class.java),
                packCase("nested in List", EventWithListPackAny::class.java, NotedByParam::class.java),
                packCase("nested in Optional", EventWithOptionalPackAny::class.java, NotedByParam::class.java),
                packCase("nested in Map", EventWithMapOfNoted::class.java, NotedByParam::class.java),
                packCase("nested in @JsonUnwrapped", EventWithUnwrappedPackAny::class.java, NotedByParam::class.java),
                packCase("nested in value class", EventWithValueClassPackAny::class.java, NotedByParam::class.java),
                packCase("nested in polymorphic subtype", EventWithPolyPackAny::class.java, PolyPackAny::class.java),
                packCase("creator param beats method", AnyParamBeatsMethod::class.java),
                packCase("property @JsonDeserialize(as)", EventWithDeserializeAs::class.java, NotedByParam::class.java),
                packCase("property contentAs", EventWithDeserializeContentAs::class.java, NotedByParam::class.java),
                packCase("narrower creator param", EventWithNarrowParam::class.java, NotedByParam::class.java),
                packCase("unlisted defaultImpl", EventWithDefaultImplAny::class.java, UnlistedDefaultNoted::class.java),
                packCase("class @JsonDeserialize(as)", BaseRedirectedToAny::class.java, SubWithPackAny::class.java),
            ),
        )

    @TestFactory
    fun `event any-setter typed scalars, containers, value classes, and non-String keys are refused`():
        List<DynamicTest> = eventRefusalTests(
        listOf(
            takesCase("String", AnyString::class.java, "java.lang.String"),
            takesCase("nullable Int", AnyNullableInt::class.java, "java.lang.Integer"),
            takesCase("BigDecimal", AnyBigDecimal::class.java, "java.math.BigDecimal"),
            takesCase("List<String>", AnyListOfString::class.java, "java.util.List<java.lang.String>"),
            takesCase("Map<String, Any?>", AnyMapOfAny::class.java, "java.util.Map<java.lang.String,java.lang.Object>"),
            takesCase("Set<String>", AnySet::class.java, "java.util.Set<java.lang.String>"),
            takesCase("Double", AnyDouble::class.java, "double"),
            takesCase("Date", AnyDate::class.java, "java.util.Date"),
            takesCase("Instant", AnyInstant::class.java, "java.time.Instant"),
            takesCase("Duration", AnyDuration::class.java, "kotlin.time.Duration"),
            takesCase("Enum", AnyEnum::class.java, Flag::class.java.name),
            takesCase("ByteArray", AnyByteArray::class.java, "[B"),
            takesCase("plain value class Code", AnyCode::class.java, Code::class.java.name),
            takesCase("method ObjectNode", AnyObjectNodeMethod::class.java, ObjectNode::class.java.name),
            takesCase("method StringNode", AnyStringNodeMethod::class.java, StringNode::class.java.name),
            takesCase("Map<String, ObjectNode>", AnyMapOfObjectNode::class.java, ObjectNode::class.java.name),
            takesCase("method TreeNode", AnyTreeNodeMethod::class.java, TreeNode::class.java.name),
            takesCase("non-null Any method", AnyNonNullMethod::class.java, "non-null kotlin.Any"),
            takesCase("non-null Any param", AnyNonNullParam::class.java, "non-null kotlin.Any"),
            takesCase("non-null Any field", AnyNonNullField::class.java, "non-null kotlin.Any"),
            RefusalCase(
                "bounded generic T : Any",
                EventWithBoundedGenericAny::class.java,
                takes(BoundedGenericAny::class.java, "non-null kotlin.Any"),
            ),
            RefusalCase(
                "non-String key",
                AnyNonStringKey::class.java,
                "@JsonAnySetter of ${AnyNonStringKey::class.java.name} takes key type java.lang.Integer",
            ),
        ),
    )

    @TestFactory
    fun `event any-setter custom deserializers, key filters, converters, and custom writers are refused`():
        List<DynamicTest> = eventRefusalTests(
        listOf(
            packCase("@JsonDeserialize(contentAs = Pack)", AnyContentAsPack::class.java),
            customCase("@JsonDeserialize(using)", AnyUsingDeser::class.java),
            customCase("@JsonDeserialize(contentUsing)", AnyContentUsingDeser::class.java),
            customCase("@JsonDeserialize(keyUsing)", AnyKeyUsingDeser::class.java),
            customCase("@JsonDeserialize(converter)", AnyConverterMethod::class.java),
            customCase("@JsonDeserialize(contentConverter)", AnyContentConverterField::class.java),
            customCase("@JsonTypeInfo alone", AnyTypeInfoOnly::class.java),
            customCase("@JsonSubTypes alone", AnySubTypesOnly::class.java),
            filterCase("@JsonIncludeProperties on setter", AnyIncludePropertiesOnSetter::class.java),
            filterCase("@JsonIgnoreProperties on setter", AnyIgnorePropertiesOnSetter::class.java),
            packCase("class converter NotedByParam", ConvertedEvent::class.java, NotedByParam::class.java),
            packCase("class converter Map<NotedByParam>", ConvertedMapEvent::class.java, NotedByParam::class.java),
            packCase("property converter", EventWithPropertyConverter::class.java, NotedByParam::class.java),
            packCase("@JsonValue delegating", EventWithDelegatingJsonValue::class.java, NotedByParam::class.java),
            packCase(
                "@JsonValue properties",
                EventWithPropertiesJsonValueAny::class.java,
                PropertiesJsonValueAny::class.java,
            ),
            packCase("@JsonSerialize(using)", EventWithCustomWrittenAny::class.java, CustomWrittenAny::class.java),
            packCase(
                "@JsonSerialize(converter)",
                EventWithCustomConvertedAny::class.java,
                CustomConvertedAny::class.java,
            ),
            packCase(
                "@JsonSerialize(using) prop converter",
                EventWithCustomWrittenPropConverter::class.java,
                NotedByParam::class.java,
            ),
            packCase(
                "@JsonSerialize(using) setter @JsonUnwrapped",
                EventWithCustomWrittenUnwrapped::class.java,
                NotedByParam::class.java,
            ),
            packCase(
                "@JsonSerialize(using) property @JsonDeserialize(as)",
                EventWithCustomWrittenDeserializeAs::class.java,
                NotedByParam::class.java,
            ),
        ),
    )

    @TestFactory
    fun `a decided command any-setter reading typed values is refused at build`(): List<DynamicTest> {
        val pack = Pack::class.java.name
        return listOf(
            Triple(
                "aggregate command with constructor parameter Pack",
                commandManifest(NotedByParam::class.java),
                "shop.order command Note (${NotedByParam::class.java.name}): " +
                    "@JsonAnySetter of ${NotedByParam::class.java.name} takes $pack",
            ),
            Triple(
                "aggregate command with computed Pack",
                commandManifest(NotedComputedQty::class.java),
                "shop.order command Note (${NotedComputedQty::class.java.name}): " +
                    "@JsonAnySetter of ${NotedComputedQty::class.java.name} takes ${PackComputedQty::class.java.name}",
            ),
            Triple(
                "aggregate command with typed String",
                commandManifest(AnyString::class.java),
                "shop.order command Note (${AnyString::class.java.name}): " +
                    "@JsonAnySetter of ${AnyString::class.java.name} takes java.lang.String",
            ),
            Triple(
                "aggregate command write-only property converter reading NotedByParam",
                commandManifest(CommandWithWriteOnlyConverter::class.java),
                "shop.order command Note (${CommandWithWriteOnlyConverter::class.java.name}): " +
                    "@JsonAnySetter of ${NotedByParam::class.java.name} takes $pack",
            ),
            Triple(
                "context job command with Pack",
                contextJobCommandManifest(NotedByParam::class.java),
                "shop command Sweep (${NotedByParam::class.java.name}): " +
                    "@JsonAnySetter of ${NotedByParam::class.java.name} takes $pack",
            ),
        ).map { (name, manifest, expected) ->
            dynamicTest(name) {
                assertThrows<IllegalStateException> { introspect(manifest) }
                    .message.orEmpty().assert()
                    .contains(expected, "read the entries as JsonNode", "Map<String, V>")
            }
        }
    }

    @TestFactory
    fun `JsonNode and Any any-setter types on events and commands build and round-trip cleanly`(): List<DynamicTest> {
        val sampleJson = """{"id":"i","obj":{"a":1},"num":5,"nil":null}"""
        val genericJson = """{"id":"i","holder":{"id":"h","obj":{"a":1},"num":5,"nil":null}}"""
        val cases = listOf(
            Triple("JsonNode", AnyJsonNode::class.java, sampleJson),
            Triple("JsonNode field", AnyJsonNodeField::class.java, sampleJson),
            Triple("ObjectNode field", AnyObjectNodeField::class.java, sampleJson),
            Triple("ObjectNode creator param", AnyObjectNodeParam::class.java, sampleJson),
            Triple("Any?", AnyObject::class.java, sampleJson),
            Triple("Map<String, *>", AnyStarMap::class.java, sampleJson),
            Triple("Java Object", JavaAnyObjectEvent::class.java, sampleJson),
            Triple("Any? key with Any? value", AnyAnyKey::class.java, sampleJson),
            Triple("generic holder bound to JsonNode", EventWithGenericJsonNode::class.java, genericJson),
            Triple("generic holder bound to Any?", EventWithGenericAny::class.java, genericJson),
        )
        return cases.flatMap { (name, type, json) ->
            listOf(
                dynamicTest("event: $name") {
                    introspect(eventManifest(type))
                    val decoded = StateJson.mapper.readValue(json, type)
                    val tree = StateJson.mapper.readTree(StateJson.mapper.writeValueAsString(decoded))
                    val target = if (tree.has("holder")) tree.get("holder") else tree
                    target.path("obj").path("a").intValue().assert().isEqualTo(1)
                    target.path("num").intValue().assert().isEqualTo(5)
                    target.has("nil").assert().isTrue()
                    target.get("nil").isNull.assert().isTrue()
                },
                dynamicTest("command: $name") { introspect(commandManifest(type)) },
            )
        } + listOf(
            dynamicTest("event: computed getter returning NotedByParam") {
                introspect(eventManifest(EventWithComputedAny::class.java))
            },
            dynamicTest("command: write-only property custom deserializer") {
                introspect(commandManifest(CommandWithWriteOnlyCustomDeser::class.java))
            },
            dynamicTest("command: write-only property String converter") {
                introspect(commandManifest(CommandWithWriteOnlyStringConverter::class.java))
            },
            dynamicTest("event: custom-written growing generic loop terminates cleanly") {
                val overrides = mapOf(GrowingLoop::class.java.name to """{"type":"object"}""")
                introspect(eventManifest(EventWithGrowingLoop::class.java), overrides)
            },
            dynamicTest("event: custom-written ignored and computed properties are not refused") {
                introspect(eventManifest(EventWithCustomWrittenIgnoredAndComputed::class.java), refusalOverrides)
            },
        )
    }

    @TestFactory
    fun `states, route payloads, mounted commands, and system commands with typed any-setters still build`():
        List<DynamicTest> = listOf(
        "state" to stateManifest(NotedByParam::class.java),
        "route request" to routeManifest(request = NotedByParam::class.java),
        "route response" to routeManifest(response = NotedByParam::class.java),
        "mounted command" to commandManifest(NotedByParam::class.java, mounted = true),
        "system command" to commandManifest(NotedByParam::class.java, system = true),
    ).map { (name, manifest) ->
        dynamicTest(name) { introspect(manifest) }
    }

    @Test
    fun `ordinary Map property way out builds and catches both lost and newly computed fields`() {
        val before = introspect(eventManifest(EventWithMapV1::class.java))
        val lost = introspect(eventManifest(EventWithMapV2Lost::class.java))
        val computed = introspect(eventManifest(EventWithMapV2Computed::class.java))
        ManifestCompatibility.compare(before, lost).unreadable.map { it.path }.assert()
            .contains("contexts[shop].aggregates[order].events[Noted].schema.more{}.qty")
        ManifestCompatibility.compare(before, computed).unreadable.map { it.path }.assert()
            .contains("contexts[shop].aggregates[order].events[Noted].schema.more{}.qty")
    }

    @Test
    fun `StateJson mapper proves why typed any-setters lose data silently while JsonNode keeps it`() {
        val dropped = StateJson.mapper.readValue("""{"id":"i","k":{"id":"p","qty":7}}""", NotedLostQty::class.java)
        dropped.more["k"].assert().isEqualTo(PackWithoutQty("p"))

        val computed = StateJson.mapper.readValue("""{"id":"i","k":{"id":"p","qty":7}}""", NotedComputedQty::class.java)
        computed.more()["k"]!!.qty.assert().isEqualTo(1)

        // Narrowing Map<String, String> -> Map<String, Int?> silently turns stored "" into null without throwing.
        val coerced = StateJson.mapper.readValue("""{"id":"i","k":""}""", AnyNullableInt::class.java)
        coerced.more().containsKey("k").assert().isTrue()
        coerced.more()["k"].assert().isNull()

        val set = StateJson.mapper.readValue("""{"id":"i","k":["a","a","b"]}""", AnySet::class.java)
        set.more()["k"].assert().containsExactlyInAnyOrder("a", "b")

        val rounded = StateJson.mapper.readValue("""{"id":"i","k":9007199254740993}""", AnyDouble::class.java)
        rounded.more()["k"]!!.toLong().assert().isEqualTo(9007199254740992L)

        val kept = StateJson.mapper.readValue("""{"id":"i","k":{"id":"p","qty":7}}""", AnyJsonNode::class.java)
        kept.more["k"]!!.path("qty").intValue().assert().isEqualTo(7)

        val propJsonValue = StateJson.mapper.readValue(
            """{"id":"i","k":{"id":"p","qty":7}}""",
            PropertiesJsonValueAny::class.java,
        )
        propJsonValue.more["k"].assert().isEqualTo(Pack("p", 7))
    }
}
