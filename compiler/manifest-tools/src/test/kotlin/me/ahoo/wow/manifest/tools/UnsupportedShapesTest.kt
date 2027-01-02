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
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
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
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import java.io.File
import java.nio.file.Path
import java.util.Optional
import java.util.OptionalDouble
import java.util.OptionalInt
import java.util.OptionalLong
import java.util.concurrent.atomic.AtomicReference
import java.util.stream.IntStream
import java.util.stream.Stream

/**
 * The shapes a build lets no state, event or command hold: a flattened member, an open object and a reference wrapper,
 * wherever they stand, each refused with what to write instead. A service route's payload may hold each of them.
 */
class UnsupportedShapesTest {
    @TempDir
    lateinit var directory: File

    data class PlainState(val id: String)

    data class Home(val street: String)

    data class Flat(val note: String, @field:JsonUnwrapped val home: Home)

    /** The mark on the constructor's parameter alone: written under its name, and read from its owner's place. */
    data class ParameterFlat(val note: String, @param:JsonUnwrapped val home: Home)

    class Open(val id: String) {
        @JsonAnyGetter
        @JsonAnySetter
        val extra: MutableMap<String, JsonNode> = linkedMapOf()
    }

    /** Takes names it does not declare, and writes none of them. */
    class LoneSetter(val id: String) {
        @Suppress("UnusedParameter")
        @JsonAnySetter
        fun put(key: String, value: JsonNode) = Unit
    }

    @JsonAppend(attrs = [JsonAppend.Attr(value = "source")])
    data class Appended(val id: String)

    data class Maybe(val note: Optional<String>)
    data class MaybeInt(val count: OptionalInt)
    data class MaybeLong(val count: OptionalLong)
    data class MaybeDouble(val rate: OptionalDouble)
    data class Atomic(val note: AtomicReference<String>)
    class Ref : AtomicReference<String>()
    data class WithRef(val note: Ref)

    /** One of each group, which the places below hold. */
    data class Held(val flat: Flat, val open: Open, val maybe: Maybe)
    data class Nested(val held: Held)
    data class Listed(val held: List<Held>)
    data class Mapped(val held: Map<String, Held>)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Choice
    data class Chosen(val held: Held) : Choice
    data class Other(val note: String) : Choice
    data class Polymorphic(val choice: Choice)

    @JvmInline
    value class Many(val all: List<Held>)
    data class InValueClass(val many: Many)

    data class Wrapper
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val held: Held)
    data class InJsonValue(val wrapper: Wrapper)

    /** The plain equivalent of each. */
    data class Plain(val home: Home, val extra: Map<String, String>, val note: String?)

    private fun fragment(
        state: Class<*> = PlainState::class.java,
        event: Class<*>? = null,
        command: Class<*>? = null,
        request: Class<*>? = null,
        response: Class<*>? = null,
    ) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "stock",
                        state = StateManifest(schemaRef(state.name)),
                        commands = listOfNotNull(command).map { CommandManifest("Do", schema = schemaRef(it.name)) },
                        events = listOfNotNull(event).map { EventManifest("Done", schema = schemaRef(it.name)) },
                    ),
                ),
                routes = if (request == null && response == null) {
                    emptyList()
                } else {
                    listOf(
                        ServiceRouteManifest(
                            name = "show",
                            route = RouteManifest("POST", "/show"),
                            request = request?.let { mapOf("\$ref" to schemaRef(it.name)) },
                            response = response?.let { mapOf("\$ref" to schemaRef(it.name)) },
                        ),
                    )
                },
            ),
        ),
    )

    /** Completes [fragment] as a build does, through what the Gradle plugin's worker calls. */
    private fun build(fragment: Manifest, overrides: Map<String, String> = emptyMap()) {
        val input = File(directory, "fragment.json").also { ManifestJson.write(fragment, it) }
        ManifestTools.completeFragment(input, File(directory, "completed.json"), overrides)
    }

    private fun refusal(fragment: Manifest, overrides: Map<String, String> = emptyMap()): String =
        assertThrows<IllegalStateException> { build(fragment, overrides) }.message.orEmpty()

    /** What the build asks first, alone: what else a declared schema must satisfy is not this test's. */
    private fun ask(fragment: Manifest, overrides: Map<String, String> = emptyMap()) =
        SchemaIntrospector(javaClass.classLoader, overrides, WrittenModels()).requireSupportedShapes(fragment)

    /** Asserts that [type] is refused as a state, an event and a command, each message holding every one of [said]. */
    private fun assertRefused(type: Class<*>, vararg said: String) {
        listOf(fragment(state = type), fragment(event = type), fragment(command = type)).forEach { fragment ->
            refusal(fragment).assert().describedAs(type.simpleName)
                .contains("States, events and commands hold shapes Wow does not support there", *said)
        }
    }

    @Test
    fun `a flattened member should be refused, by the mark of any member Jackson holds for it`() {
        listOf(Flat::class.java, ParameterFlat::class.java).forEach { type ->
            assertRefused(
                type,
                "${type.name}.home (${type.name}#home) $FLATTENED",
                "Hold a flattened member as a nested object",
            )
        }
    }

    @Test
    fun `an object open to undeclared names should be refused, one that only reads them too`() {
        listOf(Open::class.java, LoneSetter::class.java, Appended::class.java).forEach { type ->
            assertRefused(type, "${type.name} (${type.name}) $OPEN", "in a Map property of their own")
        }
    }

    @Test
    fun `a reference wrapper should be refused, a number's and a subclass of one too`() {
        mapOf(
            Maybe::class.java to Optional::class.java,
            MaybeInt::class.java to OptionalInt::class.java,
            MaybeLong::class.java to OptionalLong::class.java,
            MaybeDouble::class.java to OptionalDouble::class.java,
            Atomic::class.java to AtomicReference::class.java,
            WithRef::class.java to Ref::class.java,
        ).forEach { (type, wrapper) ->
            assertRefused(type, "(${wrapper.name}) $REFERENCE", "as a nullable value (T?)")
        }
    }

    class NoteWriter : ValueSerializer<Optional<String>>() {
        override fun serialize(value: Optional<String>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.orElse(""))
        }
    }

    data class OwnWritten(@get:JsonSerialize(using = NoteWriter::class) val note: Optional<String>)

    @Test
    fun `a reference wrapper a serializer of its own writes should be refused, but where its schema is declared`() {
        assertThrows<IllegalStateException> { ask(fragment(event = OwnWritten::class.java)) }.message.orEmpty().assert()
            .contains("${OwnWritten::class.java.name}.note (${Optional::class.java.name}) $REFERENCE")
        ask(fragment(event = OwnWritten::class.java), mapOf("${OwnWritten::class.java.name}#note" to TEXT))
    }

    @Test
    fun `each shape should be refused wherever a payload holds it, by its path`() {
        mapOf(
            Nested::class.java to ".held",
            Listed::class.java to ".held[]",
            Mapped::class.java to ".held{}",
            Polymorphic::class.java to ".choice<Chosen>.held",
            InValueClass::class.java to ".many[]",
            InJsonValue::class.java to ".wrapper",
        ).forEach { (type, place) ->
            val held = "${type.name}$place"
            assertRefused(
                type,
                "$held.flat.home (${Flat::class.java.name}#home) $FLATTENED",
                "$held.open (${Open::class.java.name}) $OPEN",
                "$held.maybe.note (${Optional::class.java.name}) $REFERENCE",
            )
        }
    }

    @Test
    fun `a service route's payload may hold each shape`() {
        listOf(
            Flat::class.java,
            Open::class.java,
            LoneSetter::class.java,
            Appended::class.java,
            Maybe::class.java,
            MaybeInt::class.java,
            Atomic::class.java,
            Nested::class.java,
        ).forEach { type ->
            ask(fragment(request = type))
            ask(fragment(response = type))
        }
        build(fragment(response = Open::class.java))
    }

    @Test
    fun `the plain equivalents should build`() {
        build(fragment(state = Plain::class.java, event = Plain::class.java, command = Plain::class.java))
    }

    @Test
    fun `a schema declared of the class or the property that holds a shape should excuse it`() {
        ask(fragment(event = Open::class.java), mapOf(Open::class.java.name to ANY_OBJECT))
        ask(fragment(event = Flat::class.java), mapOf(Flat::class.java.name to ANY_OBJECT))
        ask(fragment(event = Maybe::class.java), mapOf("${Maybe::class.java.name}#note" to TEXT))
        ask(fragment(event = Nested::class.java), mapOf(Held::class.java.name to ANY_OBJECT))
        ask(fragment(event = Nested::class.java), mapOf("${Nested::class.java.name}#held" to ANY_OBJECT))
        ask(fragment(event = InValueClass::class.java), mapOf(Many::class.java.name to ANY_OBJECT))
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @com.fasterxml.jackson.annotation.JsonSubTypes(
        com.fasterxml.jackson.annotation.JsonSubTypes.Type(OpenBase::class, name = "base"),
        com.fasterxml.jackson.annotation.JsonSubTypes.Type(OpenSub::class, name = "sub"),
    )
    open class OpenBase(val id: String)
    class OpenSub(id: String, val note: String) : OpenBase(id)
    data class OpenPoly(val item: OpenBase)

    data class DisabledUnwrapped(@field:JsonUnwrapped(enabled = false) val home: Home)
    data class RecursivePlain(val id: String, val child: RecursivePlain? = null)
    data class SequenceHolder(val id: String) {
        val items: Sequence<String> get() = sequenceOf(id)
    }

    class AlwaysBlankFilter {
        override fun equals(other: Any?): Boolean = other == ""
        override fun hashCode(): Int = 0
    }

    data class WithCustomInclude(
        val id: String,
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = AlwaysBlankFilter::class)
        val label: String = "",
    )

    data class WithCustomContentInclude(
        val id: String,
        @get:JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = AlwaysBlankFilter::class)
        val tags: Map<String, String> = emptyMap(),
    )

    @JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = AlwaysBlankFilter::class)
    data class WithClassCustomInclude(val id: String, val label: String = "")

    data class WithWriteOnlyCustomInclude(
        val id: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = AlwaysBlankFilter::class)
        val secret: String = "",
    )

    @JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = AlwaysBlankFilter::class)
    class CustomMapSubclass : LinkedHashMap<String, String>()

    data class WithCustomMapSubclass(val id: String, val notes: CustomMapSubclass = CustomMapSubclass())

    data class PlainLabel(val label: String = "keep")

    data class UnwrappedCustomResponse(
        @get:JsonUnwrapped(prefix = "p_")
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = AlwaysBlankFilter::class)
        val inner: PlainLabel = PlainLabel("keep"),
    )

    class CustomIterable(private val backing: List<String>) : Iterable<String> by backing

    /** Non-collection Iterable with a public property, serialized by Jackson as a bean rather than an array. */
    class BeanIterable(val items: List<String>) : Iterable<String> by items

    class BagSerializer : ValueSerializer<CodecBag>() {
        override fun serialize(value: CodecBag, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartArray()
            value.forEach { gen.writeString(it) }
            gen.writeEndArray()
        }
    }

    class BagDeserializer : ValueDeserializer<CodecBag>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CodecBag {
            val node = p.readValueAsTree<JsonNode>()
            return CodecBag(node.values().map { it.asString() })
        }
    }

    @JsonSerialize(using = BagSerializer::class)
    @JsonDeserialize(using = BagDeserializer::class)
    data class CodecBag(private val backing: List<String>) : Iterable<String> by backing

    data class SeqLine(val items: Sequence<String>)
    data class LegacyAndCurrent(val legacy: SeqLine, val current: SeqLine)
    data class CurrentAndLegacy(val current: SeqLine, val legacy: SeqLine)

    data class WithCodecBag(val id: String, val bag: CodecBag)
    data class WithBeanIterable(val id: String, val bag: BeanIterable)
    data class WithRawIterable(val id: String, val items: Iterable<String>)
    data class WithCustomIterable(val id: String, val items: CustomIterable)
    data class WithSequence(val id: String, val items: Sequence<String>)
    data class WithIterator(val id: String, val items: Iterator<String>)
    data class WithStream(val id: String, val items: Stream<String>)
    data class WithIntStream(val id: String, val items: IntStream)

    data class StandardCollections(
        val collection: Collection<String>,
        val list: List<String>,
        val set: Set<String>,
        val node: JsonNode,
        val path: Path,
    )

    @Test
    fun `disabled unwrapped, open base unions, standard collections, and recursive plain types pass`() {
        build(fragment(event = DisabledUnwrapped::class.java))
        build(fragment(event = RecursivePlain::class.java))
        ask(fragment(event = OpenPoly::class.java))
        ask(
            fragment(
                state = StandardCollections::class.java,
                event = StandardCollections::class.java,
                command = StandardCollections::class.java,
            ),
        )
    }

    @Test
    fun `custom @JsonInclude(CUSTOM) filters should be refused on states, events, and commands even with schemaOverrides while service routes stay exempt`() {
        listOf(
            WithCustomInclude::class.java to "${WithCustomInclude::class.java.name}#label",
            WithCustomContentInclude::class.java to "${WithCustomContentInclude::class.java.name}#tags",
            WithClassCustomInclude::class.java to WithClassCustomInclude::class.java.name,
            WithCustomMapSubclass::class.java to CustomMapSubclass::class.java.name,
        ).forEach { (type, place) ->
            assertRefused(type, place, CUSTOM_INCLUDE)
        }
        val onlyCustomError = assertThrows<IllegalStateException> {
            ask(fragment(command = WithWriteOnlyCustomInclude::class.java))
        }.message.orEmpty()
        onlyCustomError.assert()
            .contains("${WithWriteOnlyCustomInclude::class.java.name}#secret", CUSTOM_INCLUDE)
            .doesNotContain("schemaOverrides.put")

        // schemaOverrides cannot excuse @JsonInclude(CUSTOM) because runtime serialization unconditionally refuses it.
        listOf(
            mapOf("${WithCustomInclude::class.java.name}#label" to TEXT),
            mapOf(WithCustomInclude::class.java.name to ANY_OBJECT),
        ).forEach { overrides ->
            assertThrows<IllegalStateException> { build(fragment(event = WithCustomInclude::class.java), overrides) }
                .message.orEmpty().assert().contains(CUSTOM_INCLUDE)
        }

        // Service routes remain exempt and keep @JsonUnwrapped metadata matching HttpJson (p_label).
        ask(fragment(request = WithCustomInclude::class.java))
        ask(fragment(response = WithCustomInclude::class.java))
        val completed = SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels())
            .complete(fragment(response = UnwrappedCustomResponse::class.java))
        val schema = SchemaIntrospectorFixtures.defOf(completed, UnwrappedCustomResponse::class.java)
        val props = schema["properties"] as Map<*, *>
        props.keys.assert().containsExactly("p_label")
    }

    @Test
    fun `single-pass iterables, sequences, iterators, and streams should be refused unless overridden`() {
        listOf(
            SequenceHolder::class.java,
            WithRawIterable::class.java,
            WithCustomIterable::class.java,
            WithBeanIterable::class.java,
            WithSequence::class.java,
            WithIterator::class.java,
            WithStream::class.java,
            WithIntStream::class.java,
        ).forEach { type ->
            listOf(fragment(state = type), fragment(event = type), fragment(command = type)).forEach { frag ->
                assertThrows<IllegalStateException> { ask(frag) }.message.orEmpty()
                    .assert().describedAs(type.simpleName)
                    .contains("States, events and commands hold shapes Wow does not support there", SINGLE_PASS)
            }
        }
        // Overriding one property holding SeqLine must not hide an unoverridden occurrence of SeqLine in either order.
        assertThrows<IllegalStateException> {
            ask(
                fragment(event = LegacyAndCurrent::class.java),
                mapOf("${LegacyAndCurrent::class.java.name}#legacy" to ANY_OBJECT),
            )
        }.message.orEmpty().assert().contains("current.items", SINGLE_PASS)
        assertThrows<IllegalStateException> {
            ask(
                fragment(event = CurrentAndLegacy::class.java),
                mapOf("${CurrentAndLegacy::class.java.name}#legacy" to ANY_OBJECT),
            )
        }.message.orEmpty().assert().contains("current.items", SINGLE_PASS)

        // Single-pass types with a custom codec + schemaOverrides build end-to-end through completeFragment.
        build(
            fragment(event = WithCodecBag::class.java),
            mapOf(CodecBag::class.java.name to """{"type":"array","items":{"type":"string"}}"""),
        )
        ask(
            fragment(event = WithSequence::class.java),
            mapOf("${WithSequence::class.java.name}#items" to """{"type":"array","items":{"type":"string"}}"""),
        )
        ask(
            fragment(event = WithRawIterable::class.java),
            mapOf("${WithRawIterable::class.java.name}#items" to """{"type":"array","items":{"type":"string"}}"""),
        )
        ask(fragment(response = WithSequence::class.java))
        ask(fragment(response = WithRawIterable::class.java))
    }

    @Test
    fun `a schema declared of a flattened member, or of its class, should excuse nothing`() {
        listOf(Home::class.java.name, "${Flat::class.java.name}#home").forEach { key ->
            assertThrows<IllegalStateException> { ask(fragment(event = Flat::class.java), mapOf(key to ANY_OBJECT)) }
                .message.orEmpty().assert().describedAs(key).contains("${Flat::class.java.name}#home", FLATTENED)
        }
    }

    private companion object {
        const val FLATTENED = "is a member flattened into its owner by @JsonUnwrapped"
        const val OPEN = "is an object open to names its class does not declare"
        const val REFERENCE = "is a reference wrapper"
        const val CUSTOM_INCLUDE = "@JsonInclude(CUSTOM)"
        const val SINGLE_PASS = "single-pass"
        const val ANY_OBJECT = """{"type":"object"}"""
        const val TEXT = """{"type":"string"}"""
    }
}
