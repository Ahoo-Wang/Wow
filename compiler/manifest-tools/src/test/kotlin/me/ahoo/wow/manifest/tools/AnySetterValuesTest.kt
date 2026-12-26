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

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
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
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.ser.std.StdSerializer
import tools.jackson.databind.util.StdConverter
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.util.Date
import java.util.Optional
import kotlin.time.Duration

/**
 * An event's or decided command's `@JsonAnySetter` is written as `additionalProperties: true` in the Manifest, so its
 * value type is neither compared nor recorded: only lossless JSON shapes may stand there (#11115).
 */
class AnySetterValuesTest {
    class DummyState {
        var id: String = ""
            private set
    }

    data class Pack(val id: String, val qty: Int = 0)

    data class PackWithoutQty(val id: String)

    data class PackComputedQty(val id: String) {
        val qty: Int get() = 1
    }

    /** Constructor-parameter any-setter — the exact shape reported in #11115. */
    data class NotedByParam(val id: String, @JsonAnySetter val more: Map<String, Pack> = emptyMap()) {
        @JsonAnyGetter
        fun entries(): Map<String, Pack> = more
    }

    /** Constructor-parameter any-setter whose value type dropped `qty`. */
    data class NotedLostQty(val id: String, @JsonAnySetter val more: Map<String, PackWithoutQty> = emptyMap()) {
        @JsonAnyGetter
        fun entries(): Map<String, PackWithoutQty> = more
    }

    /** Method any-setter whose value type computes `qty`. */
    class NotedComputedQty(val id: String) {
        private val held = LinkedHashMap<String, PackComputedQty>()

        @JsonAnyGetter
        fun more(): Map<String, PackComputedQty> = held

        @JsonAnySetter
        fun put(name: String, value: PackComputedQty) {
            held[name] = value
        }
    }

    /** Field any-setter paired with any-getter. */
    class NotedByField(val id: String) {
        @field:JsonAnySetter
        val more: MutableMap<String, Pack> = LinkedHashMap()

        @JsonAnyGetter
        fun entries(): Map<String, Pack> = more
    }

    /** Factory `@JsonCreator` parameter any-setter. */
    class NotedByFactory private constructor(val id: String, private val held: Map<String, Pack>) {
        @JsonAnyGetter
        fun more(): Map<String, Pack> = held

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(id: String, @JsonAnySetter more: Map<String, Pack>): NotedByFactory = NotedByFactory(id, more)
        }
    }

    /** Builder-read class whose builder has an any-setter taking `Pack`. */
    @JsonDeserialize(builder = NotedByBuilder.Builder::class)
    class NotedByBuilder(val id: String, private val held: Map<String, Pack>) {
        @JsonAnyGetter
        fun more(): Map<String, Pack> = held

        @JsonPOJOBuilder(withPrefix = "with")
        class Builder {
            var id: String = ""
            private val held = LinkedHashMap<String, Pack>()

            fun withId(id: String): Builder = apply { this.id = id }

            @JsonAnySetter
            fun put(name: String, value: Pack) {
                held[name] = value
            }

            fun build(): NotedByBuilder = NotedByBuilder(id, held)
        }
    }

    /** Generic holder whose any-setter takes its type parameter `T`. */
    data class GenericAny<T>(val id: String, @JsonAnySetter val more: Map<String, T> = emptyMap()) {
        @JsonAnyGetter
        fun entries(): Map<String, T> = more
    }

    data class EventWithGenericPack(val box: GenericAny<Pack>)

    data class EventWithGenericString(val box: GenericAny<String>)

    data class EventWithListPackAny(val boxes: List<NotedByParam>)

    data class EventWithOptionalPackAny(val box: Optional<NotedByParam>)

    data class EventWithUnwrappedPackAny(val tag: String, @field:JsonUnwrapped val box: NotedByParam)

    @JvmInline
    value class WrappedPackAny(val box: NotedByParam)

    data class EventWithValueClassPackAny(val wrapped: WrappedPackAny)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(Poly.WithAny::class, name = "any"),
        JsonSubTypes.Type(Poly.Plain::class, name = "plain"),
    )
    sealed interface Poly {
        data class WithAny(val box: NotedByParam) : Poly
        data class Plain(val id: String) : Poly
    }

    data class EventWithPolyPackAny(val poly: Poly)

    enum class Flag { A, B }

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

    class AnyNonStringKey(val id: String) {
        @field:JsonAnySetter
        @get:JsonAnyGetter
        var more: MutableMap<Int, String> = LinkedHashMap()
    }

    class AnyNestedLossy(val id: String) {
        private val held = LinkedHashMap<String, List<Set<String>>>()

        @JsonAnyGetter
        fun more(): Map<String, List<Set<String>>> = held

        @JsonAnySetter
        fun put(name: String, value: List<Set<String>>) {
            held[name] = value
        }
    }

    /** `@JsonDeserialize(contentAs = Pack::class)` narrows `Any?` entries to `Pack` on deserialization. */
    class AnyContentAsPack(val id: String) {
        @field:JsonAnySetter
        @field:JsonDeserialize(contentAs = Pack::class)
        val more: MutableMap<String, Any?> = LinkedHashMap()

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more
    }

    class CustomValueDeser : StdDeserializer<String>(String::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String = p.string
    }

    class AnyCustomValueDeser(val id: String) {
        private val held = LinkedHashMap<String, String>()

        @JsonAnyGetter
        fun more(): Map<String, String> = held

        @JsonAnySetter
        @JsonDeserialize(using = CustomValueDeser::class)
        fun put(name: String, value: String) {
            held[name] = value
        }
    }

    @JvmInline
    value class FormattedCode(val raw: String) {
        @JsonValue
        fun json(): String = "c-$raw"

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: String): FormattedCode = FormattedCode(json.removePrefix("c-"))
        }
    }

    class AnyFormattedCode(val id: String) {
        @field:JsonAnySetter
        @get:JsonAnyGetter
        var more: Map<String, FormattedCode> = emptyMap()
    }

    class NotedConverter : StdConverter<NotedByParam, ConvertedEvent>() {
        override fun convert(value: NotedByParam): ConvertedEvent = ConvertedEvent(value.id)
    }

    @JsonDeserialize(converter = NotedConverter::class)
    data class ConvertedEvent(val id: String)

    /** `@JsonTypeInfo` on the `@JsonAnySetter` itself turns `Any?` entries into polymorphic beans (`Pack`). */
    class AnyPolymorphicMethod(val id: String) {
        private val held = LinkedHashMap<String, Any?>()

        @JsonAnyGetter
        fun more(): Map<String, Any?> = held

        @JsonAnySetter
        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @JsonSubTypes(JsonSubTypes.Type(value = Pack::class, name = "pack"))
        fun put(name: String, value: Any?) {
            held[name] = value
        }
    }

    /** Creator parameter `@JsonAnySetter` takes precedence over a method `@JsonAnySetter` in Jackson. */
    class AnyParamBeatsMethod(val id: String, @param:JsonAnySetter val more: Map<String, Pack> = emptyMap()) {
        @JsonAnyGetter
        fun entries(): Map<String, Pack> = more

        @JsonAnySetter
        @Suppress("UNUSED_PARAMETER")
        fun put(name: String, value: Any?) = Unit
    }

    class PrefixCodeSer : StdSerializer<SerializedCode>(SerializedCode::class.java) {
        override fun serialize(value: SerializedCode, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("c-${value.raw}")
        }
    }

    @JsonSerialize(using = PrefixCodeSer::class)
    @JvmInline
    value class SerializedCode(val raw: String)

    class AnySerializedCode(val id: String) {
        @field:JsonAnySetter
        @get:JsonAnyGetter
        var more: Map<String, SerializedCode> = emptyMap()
    }

    class TruncatingCodeDeser : StdDeserializer<BundledCode>(BundledCode::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): BundledCode =
            BundledCode(p.string.take(1))
    }

    @Retention(AnnotationRetention.RUNTIME)
    @JacksonAnnotationsInside
    @JsonDeserialize(using = TruncatingCodeDeser::class)
    annotation class BundledDeser

    @BundledDeser
    @JvmInline
    value class BundledCode(val raw: String)

    class AnyBundledCode(val id: String) {
        @field:JsonAnySetter
        @get:JsonAnyGetter
        var more: Map<String, BundledCode> = emptyMap()
    }

    class InterfaceCodeDeser : StdDeserializer<InterfaceCoded>(InterfaceCoded::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): InterfaceCoded =
            InterfaceCoded(p.string.take(1))
    }

    @JsonDeserialize(using = InterfaceCodeDeser::class)
    interface CodedMarker

    @JvmInline
    value class InterfaceCoded(val raw: String) : CodedMarker

    class AnyInterfaceCoded(val id: String) {
        @field:JsonAnySetter
        @get:JsonAnyGetter
        var more: Map<String, InterfaceCoded> = emptyMap()
    }

    class AnyDuration(val id: String) {
        @field:JsonAnySetter
        @get:JsonAnyGetter
        var more: Map<String, Duration> = emptyMap()
    }

    /** Property-level `@JsonDeserialize(as = ...)` and `contentAs = ...` reaching a bean with an any-setter. */
    data class EventWithDeserializeAs(val id: String, @param:JsonDeserialize(`as` = NotedByParam::class) val box: Any)

    data class EventWithDeserializeContentAs(
        val id: String,
        @param:JsonDeserialize(contentAs = NotedByParam::class) val items: List<Any>,
    )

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

    /** Class-level converter whose input is a container holding a bean with a typed `@JsonAnySetter`. */
    class MapNotedConverter : StdConverter<Map<String, NotedByParam>, ConvertedMapEvent>() {
        override fun convert(value: Map<String, NotedByParam>): ConvertedMapEvent =
            ConvertedMapEvent(value.keys.firstOrNull().orEmpty())
    }

    @JsonDeserialize(converter = MapNotedConverter::class)
    data class ConvertedMapEvent(val id: String)

    /** `@JsonValue` returning a map beside a delegating creator that reads `NotedByParam`. */
    class DelegatingJsonValueHolder
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(private val noted: NotedByParam) {
        @JsonValue
        fun json(): Map<String, Any?> = mapOf("id" to noted.id) + noted.more
    }

    data class EventWithDelegatingJsonValue(val id: String, val holder: DelegatingJsonValueHolder)

    /** Ordinary `Map<String, NotedByParam>` reaching a bean with a typed `@JsonAnySetter`. */
    data class EventWithMapOfNoted(val id: String, val nested: Map<String, NotedByParam>)

    /** Constructor parameter typed `NotedByParam` while getter exposes `Any`. */
    class EventWithNarrowParam(val id: String, body: NotedByParam) {
        val body: Any = body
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

    class AnyAnyKey(val id: String) {
        private val held = LinkedHashMap<String, String>()

        @JsonAnyGetter
        fun entries(): Map<String, String> = held

        @JsonAnySetter
        fun put(name: Any?, value: String) {
            held[name.toString()] = value
        }
    }

    /** Allowed lossless value types. */
    data class AnyObject(val id: String, @JsonAnySetter val more: Map<String, Any?> = emptyMap()) {
        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more
    }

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

    @JvmInline
    value class Code(val raw: String)

    data class AnyScalarsAndContainers(
        val id: String,
        @JsonAnySetter @get:JsonAnyGetter val more: Map<String, List<Map<String, BigDecimal>>> = emptyMap(),
    )

    class AnyCode(val id: String) {
        @field:JsonAnySetter
        @get:JsonAnyGetter
        var more: Map<String, Code> = emptyMap()
    }

    class AnyStringArray(val id: String) {
        private val held = LinkedHashMap<String, Array<String>>()

        @JsonAnyGetter
        fun more(): Map<String, Array<String>> = held

        @JsonAnySetter
        fun put(name: String, value: Array<String>) {
            held[name] = value
        }
    }

    class AnyBigInt(val id: String) {
        private val held = LinkedHashMap<String, BigInteger>()

        @JsonAnyGetter
        fun more(): Map<String, BigInteger> = held

        @JsonAnySetter
        fun put(name: String, value: BigInteger) {
            held[name] = value
        }
    }

    class AnyCollection(val id: String) {
        private val held = LinkedHashMap<String, Collection<String>>()

        @JsonAnyGetter
        fun more(): Map<String, Collection<String>> = held

        @JsonAnySetter
        fun put(name: String, value: Collection<String>) {
            held[name] = value
        }
    }

    class AnyUInt(val id: String) {
        @field:JsonAnySetter
        @get:JsonAnyGetter
        var more: Map<String, UInt> = emptyMap()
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

    private fun commandManifest(type: Class<*>, mounted: Boolean = false): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "order",
                        state = StateManifest(Manifest.schemaRef(DummyState::class.java.name)),
                        commands = listOf(
                            CommandManifest("Note", schema = Manifest.schemaRef(type.name), mounted = mounted),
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

    @TestFactory
    fun `an event any-setter with a lossy or fielded value type is refused at build`(): List<DynamicTest> = listOf(
        "constructor parameter with Pack (#11115)" to NotedByParam::class.java,
        "constructor parameter whose Pack dropped qty (#11115)" to NotedLostQty::class.java,
        "method any-setter whose Pack computes qty (#11115)" to NotedComputedQty::class.java,
        "field any-setter with Pack" to NotedByField::class.java,
        "@JsonCreator factory parameter any-setter" to NotedByFactory::class.java,
        "builder any-setter" to NotedByBuilder::class.java,
        "generic holder bound to Pack" to EventWithGenericPack::class.java,
        "nested in List" to EventWithListPackAny::class.java,
        "nested in Optional" to EventWithOptionalPackAny::class.java,
        "nested in @JsonUnwrapped" to EventWithUnwrappedPackAny::class.java,
        "nested in @JvmInline value class" to EventWithValueClassPackAny::class.java,
        "nested in polymorphic subtype" to EventWithPolyPackAny::class.java,
        "Set<String> drops duplicates silently" to AnySet::class.java,
        "Double rounds decimals silently" to AnyDouble::class.java,
        "Date truncates nanoseconds silently" to AnyDate::class.java,
        "Instant parsed temporal" to AnyInstant::class.java,
        "Enum" to AnyEnum::class.java,
        "ByteArray" to AnyByteArray::class.java,
        "non-String key" to AnyNonStringKey::class.java,
        "List<Set<String>> nested lossy" to AnyNestedLossy::class.java,
        "@JsonDeserialize(contentAs = Pack::class)" to AnyContentAsPack::class.java,
        "@JsonDeserialize(using = ...) on any-setter" to AnyCustomValueDeser::class.java,
        "value class with custom @JsonValue/@JsonCreator" to AnyFormattedCode::class.java,
        "@JsonDeserialize(converter = ...) reading a bean with Pack any-setter" to ConvertedEvent::class.java,
        "@JsonTypeInfo/@JsonSubTypes on any-setter method" to AnyPolymorphicMethod::class.java,
        "creator param any-setter beats method any-setter" to AnyParamBeatsMethod::class.java,
        "value class with @JsonSerialize(using = ...)" to AnySerializedCode::class.java,
        "value class with @JacksonAnnotationsInside @JsonDeserialize" to AnyBundledCode::class.java,
        "value class inheriting interface @JsonDeserialize" to AnyInterfaceCoded::class.java,
        "kotlin.time.Duration value class" to AnyDuration::class.java,
        "property @JsonDeserialize(as = NotedByParam)" to EventWithDeserializeAs::class.java,
        "property @JsonDeserialize(contentAs = NotedByParam)" to EventWithDeserializeContentAs::class.java,
        "unlisted @JsonTypeInfo(defaultImpl = ...) with Pack any-setter" to EventWithDefaultImplAny::class.java,
        "class converter reading Map<String, NotedByParam>" to ConvertedMapEvent::class.java,
        "@JsonValue with delegating creator reading NotedByParam" to EventWithDelegatingJsonValue::class.java,
        "nested in ordinary Map<String, NotedByParam>" to EventWithMapOfNoted::class.java,
        "constructor param typed NotedByParam with Any getter" to EventWithNarrowParam::class.java,
        "class-level @JsonDeserialize(as = SubWithPackAny)" to BaseRedirectedToAny::class.java,
    ).map { (name, type) ->
        dynamicTest(name) {
            val overrides = mapOf(
                FormattedCode::class.java.name to """{"type":"string"}""",
                SerializedCode::class.java.name to """{"type":"string"}""",
                BundledCode::class.java.name to """{"type":"string"}""",
                InterfaceCoded::class.java.name to """{"type":"string"}""",
                Duration::class.java.name to """{"type":"string"}""",
                DelegatingJsonValueHolder::class.java.name to """{"type":"object","additionalProperties":true}""",
            )
            assertThrows<IllegalStateException> { introspect(eventManifest(type), overrides) }
                .message.assert().contains("@JsonAnySetter", "Any? or JsonNode", "Map<String,")
        }
    }

    @TestFactory
    fun `a decided command any-setter with a lossy or fielded value type is refused at build`(): List<DynamicTest> =
        listOf(
            "aggregate command with constructor parameter Pack" to commandManifest(NotedByParam::class.java),
            "aggregate command with computed Pack" to commandManifest(NotedComputedQty::class.java),
            "aggregate command with Set<String>" to commandManifest(AnySet::class.java),
            "context job command with Pack" to contextJobCommandManifest(NotedByParam::class.java),
        ).map { (name, manifest) ->
            dynamicTest(name) {
                assertThrows<IllegalStateException> { introspect(manifest) }
                    .message.assert().contains("@JsonAnySetter", "Any? or JsonNode", "Map<String,")
            }
        }

    @TestFactory
    fun `lossless any-setter types on events and commands build cleanly`(): List<DynamicTest> {
        val overrides = mapOf(
            Code::class.java.name to """{"type":"string"}""",
            UInt::class.java.name to """{"type":"integer","format":"int64"}""",
        )
        return listOf(
            "Any?" to AnyObject::class.java,
            "JsonNode" to AnyJsonNode::class.java,
            "ObjectNode field" to AnyObjectNodeField::class.java,
            "List<Map<String, BigDecimal>>" to AnyScalarsAndContainers::class.java,
            "plain @JvmInline value class of String" to AnyCode::class.java,
            "Array<String>" to AnyStringArray::class.java,
            "BigInteger" to AnyBigInt::class.java,
            "Collection<String>" to AnyCollection::class.java,
            "UInt" to AnyUInt::class.java,
            "Map<Any?, String> keys" to AnyAnyKey::class.java,
            "generic holder bound to String" to EventWithGenericString::class.java,
            "computed getter returning NotedByParam" to EventWithComputedAny::class.java,
        ).flatMap { (name, type) ->
            listOf(
                dynamicTest("event: $name") { introspect(eventManifest(type), overrides) },
                dynamicTest("command: $name") { introspect(commandManifest(type), overrides) },
            )
        }
    }

    @TestFactory
    fun `states, route payloads, and mounted commands with typed any-setters still build`(): List<DynamicTest> = listOf(
        "state" to stateManifest(NotedByParam::class.java),
        "route request" to routeManifest(request = NotedByParam::class.java),
        "route response" to routeManifest(response = NotedByParam::class.java),
        "mounted command" to commandManifest(NotedByParam::class.java, mounted = true),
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
    fun `StateJson mapper proves why Pack, Set, and Double lose data while Any and JsonNode keep it`() {
        val dropped = StateJson.mapper.readValue("""{"id":"i","k":{"id":"p","qty":7}}""", NotedLostQty::class.java)
        dropped.more["k"].assert().isEqualTo(PackWithoutQty("p"))

        val computed = StateJson.mapper.readValue("""{"id":"i","k":{"id":"p","qty":7}}""", NotedComputedQty::class.java)
        computed.more()["k"]!!.qty.assert().isEqualTo(1)

        val set = StateJson.mapper.readValue("""{"id":"i","k":["a","a","b"]}""", AnySet::class.java)
        set.more()["k"].assert().containsExactlyInAnyOrder("a", "b")

        val rounded = StateJson.mapper.readValue("""{"id":"i","k":9007199254740993}""", AnyDouble::class.java)
        rounded.more()["k"]!!.toLong().assert().isEqualTo(9007199254740992L)

        val kept = StateJson.mapper.readValue("""{"id":"i","k":{"id":"p","qty":7}}""", AnyJsonNode::class.java)
        kept.more["k"]!!.path("qty").intValue().assert().isEqualTo(7)
    }
}
