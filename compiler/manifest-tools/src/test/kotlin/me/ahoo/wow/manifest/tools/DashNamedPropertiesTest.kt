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

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnore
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
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.DashNamedProperties
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.util.StdConverter
import java.util.Optional

/**
 * A Kotlin property named with a dash (#9077): jackson-module-kotlin names its getter `getCard-id` by the name cut at
 * the dash, so Wow's JSON writes it as `card`, which the class does not read back. The generation refuses such a
 * property, wherever a command, an event, a state or a service route reaches its class, unless `@get:JsonProperty`
 * names the getter; each refused row's JSON does not round-trip, and each accepted row's does.
 */
@Suppress("ConstructorParameterNaming", "VariableNaming")
class DashNamedPropertiesTest {
    @JvmInline
    value class Code(val value: String)

    data class Plain(val id: String)

    data class CtorVal(val `card-id`: String)

    data class ValueTyped(val `card-id`: Code)

    data class SeveralDashes(val `a-b-c`: String)

    data class Defaulted(val `card-id`: String = "none")

    data class BodyVar(val id: String) {
        var `card-id`: String = "none"
    }

    data class Computed(val id: String) {
        val `card-id`: String get() = "c-$id"
    }

    data class OnParam(@JsonProperty("card-id") val `card-id`: String)

    data class OnField(@field:JsonProperty("card-id") val `card-id`: String)

    data class OnGetterUnnamed(@get:JsonProperty(required = true) val `card-id`: String)

    data class OnGetter(@get:JsonProperty("card-id") val `card-id`: String)

    /** Its getter named otherwise than its field and parameter, which keep `card-id`. */
    data class OnGetterOther(@get:JsonProperty("cardId") val `card-id`: String)

    data class OnGetterValue(@get:JsonProperty("card-id") val `card-id`: Code)

    data class ComputedNamed(val id: String) {
        @get:JsonProperty("card-id")
        val `card-id`: String get() = "c-$id"
    }

    data class Renamed(@JsonProperty("card-id") val cardId: String)

    /**
     * Its parameter named as Jackson names its getter: one property, `card`, whose getter Jackson names by the
     * parameter's annotation, merged into it. It round-trips and its generated schema matches what Jackson writes
     * (`card`, #8862).
     */
    data class ParamNamedAsGetter(@JsonProperty("card") val `card-id`: String)

    data class JvmFieldDash(@JvmField val `card-id`: String)

    data class Mangled(val dept: Code)

    /** A getter Jackson does not write, beside the same property named without a dash. */
    data class IgnoredGetter(val id: String, @get:JsonIgnore val `card-id`: String = "none")

    data class IgnoredGetterPlain(val id: String, @get:JsonIgnore val cardId: String = "none")

    /** A state that unwraps a dash-named class: its properties are written as the state's. */
    data class Wallet(val id: String, @JsonUnwrapped val card: CtorVal)

    /** An enumeration, written by its name. */
    enum class Level(val `display-name`: String) { LOW("low") }

    data class Leveled(val id: String, val level: Level)

    /** A value class, written as the value it holds. */
    @JvmInline
    value class CardNo(val `card-no`: String)

    /** Held boxed, as a list's element, where Wow's JSON visits the value class itself. */
    data class Numbered(val id: String, val nos: List<CardNo>)

    /** A class written as its `@JsonValue`. */
    data class Tag(val `tag-text`: String) {
        @JsonValue
        fun text(): String = `tag-text`

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(text: String) = Tag(text)
        }
    }

    data class Tagged(val id: String, val tag: Tag)

    /** A state that holds a dash-named class: the refusal names the held class. */
    data class Holder(val id: String, val card: CtorVal)

    /** Written by a serializer of its own, read by its creator (#9179). */
    @JsonSerialize(using = OwnSerializedSerializer::class)
    data class OwnSerialized(val `card-id`: String)

    class OwnSerializedSerializer : ValueSerializer<OwnSerialized>() {
        override fun serialize(value: OwnSerialized, generator: JsonGenerator, context: SerializationContext) {
            generator.writeStartObject()
            generator.writeStringProperty("card-id", value.`card-id`)
            generator.writeEndObject()
        }
    }

    /** Written and read by a serializer and a deserializer of its own (#9179). */
    @JsonSerialize(using = OwnBothSerializer::class)
    @JsonDeserialize(using = OwnBothDeserializer::class)
    data class OwnBoth(val `card-id`: String)

    class OwnBothSerializer : ValueSerializer<OwnBoth>() {
        override fun serialize(value: OwnBoth, generator: JsonGenerator, context: SerializationContext) {
            generator.writeStartObject()
            generator.writeStringProperty("card-id", value.`card-id`)
            generator.writeEndObject()
        }
    }

    class OwnBothDeserializer : ValueDeserializer<OwnBoth>() {
        override fun deserialize(parser: JsonParser, context: DeserializationContext): OwnBoth {
            var card = ""
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken() == JsonToken.VALUE_STRING && parser.currentName() == "card-id") {
                    card = parser.string
                }
            }
            return OwnBoth(card)
        }
    }

    /** Written by its getters, read by a deserializer of its own: Wow's JSON still writes `card` (#9179). */
    @JsonDeserialize(using = OwnDeserializedDeserializer::class)
    data class OwnDeserialized(val `card-id`: String)

    class OwnDeserializedDeserializer : ValueDeserializer<OwnDeserialized>() {
        override fun deserialize(parser: JsonParser, context: DeserializationContext): OwnDeserialized {
            var card = ""
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken() == JsonToken.VALUE_STRING && parser.currentName() == "card-id") {
                    card = parser.string
                }
            }
            return OwnDeserialized(card)
        }
    }

    /** Plain dash-named class reused with property-level serializers, containers, unions, and WRITE_ONLY (#9322). */
    data class PlainDash(val `card-id`: String)

    class PlainDashSerializer : ValueSerializer<PlainDash>() {
        override fun serialize(value: PlainDash, generator: JsonGenerator, context: SerializationContext) {
            generator.writeStartObject()
            generator.writeStringProperty("card-id", value.`card-id`)
            generator.writeEndObject()
        }
    }

    class PlainDashDeserializer : ValueDeserializer<PlainDash>() {
        override fun deserialize(parser: JsonParser, context: DeserializationContext): PlainDash {
            var card = ""
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken() == JsonToken.VALUE_STRING && parser.currentName() == "card-id") {
                    card = parser.string
                }
            }
            return PlainDash(card)
        }
    }

    class PlainDashToStringConverter : StdConverter<PlainDash, String>() {
        override fun convert(value: PlainDash): String = value.`card-id`
    }

    class StringToPlainDashConverter : StdConverter<String, PlainDash>() {
        override fun convert(value: String): PlainDash = PlainDash(value)
    }

    data class HolderWithPropSerializer(
        val id: String,
        @field:JsonSerialize(using = PlainDashSerializer::class)
        @field:JsonDeserialize(using = PlainDashDeserializer::class)
        val card: PlainDash,
    )

    data class HolderWithListContentSerializer(
        val id: String,
        @field:JsonSerialize(contentUsing = PlainDashSerializer::class)
        @field:JsonDeserialize(contentUsing = PlainDashDeserializer::class)
        val cards: List<PlainDash>,
    )

    data class HolderWithMapContentSerializer(
        val id: String,
        @field:JsonSerialize(contentUsing = PlainDashSerializer::class)
        @field:JsonDeserialize(contentUsing = PlainDashDeserializer::class)
        val cards: Map<String, PlainDash>,
    )

    data class HolderWithRefContentSerializer(
        val id: String,
        @field:JsonSerialize(contentUsing = PlainDashSerializer::class)
        @field:JsonDeserialize(contentUsing = PlainDashDeserializer::class)
        val card: Optional<PlainDash>,
    )

    data class HolderWithPropConverter(
        val id: String,
        @field:JsonSerialize(converter = PlainDashToStringConverter::class)
        @field:JsonDeserialize(converter = StringToPlainDashConverter::class)
        val card: PlainDash,
    )

    data class ResponseWithWriteOnlyDash(
        val id: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val card: PlainDash = PlainDash("k"),
    )

    data class HolderWithPlainList(val id: String, val cards: List<PlainDash>)

    data class HolderWithPlainMap(val id: String, val cards: Map<String, PlainDash>)

    data class HolderWithPlainRef(val id: String, val card: Optional<PlainDash>)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = DashBranch::class, name = "dash"))
    sealed interface CardChoice

    data class DashBranch(val `card-id`: String) : CardChoice

    data class HolderWithUnion(val id: String, val choice: CardChoice)

    data class CyclicPlain(val id: String, val next: CyclicPlain? = null)

    data class CyclicWithDash(val id: String, val next: CyclicWithDash? = null, val card: PlainDash? = null)

    data class HolderWithUnwrappedAndNested(
        val id: String,
        val direct: PlainDash,
        @JsonUnwrapped(prefix = "u_")
        val unwrapped: PlainDash,
    )

    @JsonFormat(shape = JsonFormat.Shape.OBJECT)
    enum class ObjectShapedDashEnum(val `display-name`: String) { LOW("low") }

    private fun fragment(
        state: Class<*> = Plain::class.java,
        command: Class<*>? = null,
        event: Class<*>? = null,
        response: Class<*>? = null,
        request: Class<*>? = null,
    ) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "card",
                        state = StateManifest(schemaRef(state.name)),
                        commands = listOfNotNull(command).map { CommandManifest("Issue", schema = schemaRef(it.name)) },
                        events = listOfNotNull(event).map { EventManifest("Issued", schema = schemaRef(it.name)) },
                    ),
                ),
                routes = listOfNotNull(
                    ServiceRouteManifest(
                        name = "show",
                        route = RouteManifest("POST", "/show"),
                        request = request?.let { mapOf("\$ref" to schemaRef(it.name)) },
                        response = response?.let { mapOf("\$ref" to schemaRef(it.name)) },
                    ).takeIf { request != null || response != null },
                ),
            ),
        ),
    )

    private fun complete(
        state: Class<*> = Plain::class.java,
        command: Class<*>? = null,
        event: Class<*>? = null,
        response: Class<*>? = null,
        request: Class<*>? = null,
        overrides: Map<String, String> = emptyMap(),
    ): Manifest = SchemaIntrospector(javaClass.classLoader, overrides, WrittenModels())
        .complete(fragment(state, command, event, response, request))

    private fun refusal(
        state: Class<*> = Plain::class.java,
        command: Class<*>? = null,
        event: Class<*>? = null,
        response: Class<*>? = null,
        request: Class<*>? = null,
    ): String =
        assertThrows<IllegalStateException> { complete(state, command, event, response, request) }.message.orEmpty()

    /**
     * Whether Wow's JSON writes [value] under [names] alone and reads that JSON back as an equal value, which writes the
     * same JSON again.
     */
    private fun roundTrips(value: Any, names: Set<String>): Boolean {
        val json = StateJson.mapper.writeValueAsString(value)
        val keys = StateJson.mapper.readTree(json).propertyNames().toSet()
        val back = runCatching { StateJson.mapper.readValue(json, value.javaClass) }.getOrNull() ?: return false
        return keys == names && back == value && StateJson.mapper.writeValueAsString(back) == json
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refused")
    fun `a dash-named property whose getter no @get-JsonProperty names is refused, naming the cause`(
        row: String,
        value: Any,
        names: Set<String>,
        written: String,
    ) {
        val type = value.javaClass
        val property = names.single { '-' in it }
        roundTrips(value, names).assert().describedAs("$row: Wow's JSON does not round-trip").isFalse()
        refusal(state = type).assert().startsWith("Kotlin properties named with a dash")
            .contains("${type.name}#$property (written as '$written')", "@get:JsonProperty(\"$property\")")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("accepted")
    fun `a dash-named property whose getter is named, and a name without a dash, are accepted`(
        row: String,
        value: Any,
        names: Set<String>,
    ) {
        roundTrips(value, names).assert().describedAs("$row: Wow's JSON round-trips").isTrue()
        val completed = complete(state = value.javaClass)
        val schema = SchemaIntrospectorFixtures.defOf(completed, value.javaClass)
        (schema["properties"] as Map<*, *>).keys.assert().describedAs(row).isEqualTo(names)
    }

    @Test
    fun `each payload kind and a class it holds is refused, with this refusal alone`() {
        val property = "${CtorVal::class.java.name}#card-id (written as 'card')"
        val refusals = mapOf(
            "event" to refusal(event = CtorVal::class.java),
            "command" to refusal(command = CtorVal::class.java),
            "route response" to refusal(response = CtorVal::class.java),
            "state" to refusal(state = CtorVal::class.java),
            "held by a state" to refusal(state = Holder::class.java),
            "unwrapped by a state" to refusal(state = Wallet::class.java),
            "a route's request and response" to refusal(request = CtorVal::class.java, response = CtorVal::class.java),
        )
        refusals.forEach { (kind, message) ->
            message.assert().describedAs(kind).startsWith("Kotlin properties named with a dash").contains(property)
        }
        roundTrips(Holder("h", CtorVal("k")), setOf("id", "card")).assert()
            .describedAs("its held value does not").isFalse()
        roundTrips(CtorVal("k"), setOf("card-id")).assert().isFalse()
        roundTrips(Wallet("w", CtorVal("k")), setOf("id", "card-id")).assert().describedAs("unwrapped").isFalse()
    }

    @Test
    fun `a value class held boxed is written as its value, and left to the check that asks for its schema, as on main`() {
        roundTrips(Numbered("i", listOf(CardNo("k"))), setOf("id", "nos")).assert().isTrue()
        refusal(state = Numbered::class.java).assert()
            .doesNotContain("Kotlin properties named with a dash")
            .startsWith("Jackson does not write ${CardNo::class.java.name} as an object")
    }

    @Test
    fun `a class only a route reads, as its request, is read by its own names and is not refused`() {
        StateJson.mapper.readValue("""{"card-id":"k"}""", CtorVal::class.java).assert().isEqualTo(CtorVal("k"))
        complete(request = CtorVal::class.java).defs.values.filterIsInstance<Map<*, *>>()
            .any { it["x-wow-class"] == CtorVal::class.java.name }.assert().isTrue()
    }

    @Test
    fun `a dash-named property whose parameter is named as its getter round-trips and matches its generated schema`() {
        roundTrips(ParamNamedAsGetter("k"), setOf("card")).assert().describedAs("one property, card").isTrue()
        val def = complete(state = ParamNamedAsGetter::class.java).defs.values.filterIsInstance<Map<*, *>>()
            .single { it["x-wow-class"] == ParamNamedAsGetter::class.java.name }
        (def["properties"] as Map<*, *>).keys.assert().isEqualTo(setOf("card"))
    }

    @Test
    fun `a getter Jackson does not write is not this check's, the state's own rule answering what is still read`() {
        fun answer(type: Class<*>) = runCatching { complete(state = type) }.exceptionOrNull()?.message
        // The ignored getter is `card`, so the creator still reads `card-id`, which Wow's JSON writes under no name: a
        // snapshot loses it (#9143). Without a dash the property is ignored whole, read by none.
        answer(IgnoredGetter::class.java).orEmpty().assert()
            .doesNotContain("Kotlin properties named with a dash")
            .contains(
                "States whose classes read a value Wow's JSON leaves out",
                "card-id, a constructor parameter of ${IgnoredGetter::class.java.name}",
            )
        answer(IgnoredGetterPlain::class.java).assert().isNull()
    }

    @Test
    fun `a class written by a serializer of its own is not refused for its dash-named property, while a deserializer alone still is`() {
        val ownSchema =
            """{"type":"object","properties":{"card-id":{"type":"string"}},"required":["card-id"],"additionalProperties":false}"""
        listOf(OwnSerialized("k"), OwnBoth("k")).forEach { value ->
            val type = value.javaClass
            roundTrips(value, setOf("card-id")).assert().describedAs(type.simpleName).isTrue()
            refusal(state = type).assert().describedAs("${type.simpleName} without declared schema")
                .doesNotContain("Kotlin properties named with a dash")
                .startsWith("Jackson does not write ${type.name} as an object")
            complete(state = type, overrides = mapOf(type.name to ownSchema)).defs.values
                .filterIsInstance<Map<*, *>>()
                .any { (it["properties"] as? Map<*, *>)?.containsKey("card-id") == true }
                .assert().describedAs("${type.simpleName} with declared schema").isTrue()
        }
        roundTrips(OwnDeserialized("k"), setOf("card-id")).assert().isFalse()
        refusal(state = OwnDeserialized::class.java).assert()
            .startsWith("Kotlin properties named with a dash")
            .contains("${OwnDeserialized::class.java.name}#card-id (written as 'card')")
    }

    @Test
    fun `property-level JsonSerialize using, contentUsing, and converter on a dash-named class are accepted when schemas are declared (#9322)`() {
        val cardSchema =
            """{"type":"object","properties":{"card-id":{"type":"string"}},"required":["card-id"],"additionalProperties":false}"""
        val cardsArraySchema = """{"type":"array","items":$cardSchema}"""
        val cardsMapSchema = """{"type":"object","additionalProperties":$cardSchema}"""

        val propHolder = HolderWithPropSerializer("i", PlainDash("k"))
        StateJson.mapper.writeValueAsString(propHolder).assert().isEqualTo("""{"id":"i","card":{"card-id":"k"}}""")
        StateJson.mapper.readValue("""{"id":"i","card":{"card-id":"k"}}""", HolderWithPropSerializer::class.java)
            .assert().isEqualTo(propHolder)
        complete(
            state = HolderWithPropSerializer::class.java,
            overrides = mapOf("${HolderWithPropSerializer::class.java.name}#card" to cardSchema),
        ).defs.assert().isNotEmpty()

        val listHolder = HolderWithListContentSerializer("i", listOf(PlainDash("k")))
        StateJson.mapper.writeValueAsString(listHolder).assert().isEqualTo("""{"id":"i","cards":[{"card-id":"k"}]}""")
        StateJson.mapper.readValue(
            """{"id":"i","cards":[{"card-id":"k"}]}""",
            HolderWithListContentSerializer::class.java,
        ).assert().isEqualTo(listHolder)
        complete(
            state = HolderWithListContentSerializer::class.java,
            overrides = mapOf("${HolderWithListContentSerializer::class.java.name}#cards" to cardsArraySchema),
        ).defs.assert().isNotEmpty()

        val mapHolder = HolderWithMapContentSerializer("i", mapOf("a" to PlainDash("k")))
        StateJson.mapper.writeValueAsString(mapHolder).assert()
            .isEqualTo("""{"id":"i","cards":{"a":{"card-id":"k"}}}""")
        StateJson.mapper.readValue(
            """{"id":"i","cards":{"a":{"card-id":"k"}}}""",
            HolderWithMapContentSerializer::class.java,
        ).assert().isEqualTo(mapHolder)
        complete(
            state = HolderWithMapContentSerializer::class.java,
            overrides = mapOf("${HolderWithMapContentSerializer::class.java.name}#cards" to cardsMapSchema),
        ).defs.assert().isNotEmpty()

        val refHolder = HolderWithRefContentSerializer("i", Optional.of(PlainDash("k")))
        StateJson.mapper.writeValueAsString(refHolder).assert().isEqualTo("""{"id":"i","card":{"card-id":"k"}}""")
        StateJson.mapper.readValue("""{"id":"i","card":{"card-id":"k"}}""", HolderWithRefContentSerializer::class.java)
            .assert().isEqualTo(refHolder)
        val nullableCardSchema = """{"anyOf":[{"type":"null"},$cardSchema]}"""
        complete(
            state = HolderWithRefContentSerializer::class.java,
            overrides = mapOf("${HolderWithRefContentSerializer::class.java.name}#card" to nullableCardSchema),
        ).defs.assert().isNotEmpty()

        val converterHolder = HolderWithPropConverter("i", PlainDash("k"))
        StateJson.mapper.writeValueAsString(converterHolder).assert().isEqualTo("""{"id":"i","card":"k"}""")
        StateJson.mapper.readValue("""{"id":"i","card":"k"}""", HolderWithPropConverter::class.java)
            .assert().isEqualTo(converterHolder)
        complete(
            state = HolderWithPropConverter::class.java,
            overrides = mapOf("${HolderWithPropConverter::class.java.name}#card" to """{"type":"string"}"""),
        ).defs.assert().isNotEmpty()
    }

    @Test
    fun `a WRITE_ONLY property holding a dash-named class is not falsely refused (#9322)`() {
        val read = WowJson.mapper.readValue(
            """{"id":"i","card":{"card-id":"k"}}""",
            ResponseWithWriteOnlyDash::class.java,
        )
        read.assert().isEqualTo(ResponseWithWriteOnlyDash("i", PlainDash("k")))
        StateJson.mapper.writeValueAsString(read).assert().isEqualTo("""{"id":"i"}""")

        DashNamedProperties.problems(listOf(ResponseWithWriteOnlyDash::class.java)).assert().isEmpty()
        complete(response = ResponseWithWriteOnlyDash::class.java).defs.assert().isNotEmpty()
    }

    @Test
    fun `normal dash-named classes inside lists, maps, references, unions, and cycles are still refused`() {
        val plainProperty = "${PlainDash::class.java.name}#card-id (written as 'card')"
        listOf(
            "list" to refusal(state = HolderWithPlainList::class.java),
            "map" to refusal(state = HolderWithPlainMap::class.java),
            "optional" to refusal(state = HolderWithPlainRef::class.java),
            "cyclic" to refusal(state = CyclicWithDash::class.java),
            "direct and unwrapped" to refusal(state = HolderWithUnwrappedAndNested::class.java),
        ).forEach { (kind, message) ->
            message.assert().describedAs(kind)
                .startsWith("Kotlin properties named with a dash")
                .contains(plainProperty)
        }
        refusal(state = HolderWithUnion::class.java).assert()
            .startsWith("Kotlin properties named with a dash")
            .contains("${DashBranch::class.java.name}#card-id (written as 'card')")
        DashNamedProperties.problems(listOf(CyclicPlain::class.java)).assert().isEmpty()
        DashNamedProperties.problems(listOf(ObjectShapedDashEnum::class.java)).assert().isEmpty()
    }

    @Test
    fun `non-Kotlin classes and classes whose serializer cannot be resolved are skipped for other checks`() {
        DashNamedProperties.problems(listOf(JavaUnheldEvent::class.java)).assert().isEmpty()
        DashNamedProperties.problems(listOf(WoConflicting::class.java)).assert().isEmpty()
        DashNamedProperties.problems(listOf(WmDeep::class.java)).assert().isEmpty()
    }

    @Test
    fun `the message says why the property is written under another name, and how to name it`() {
        val message = refusal(state = SeveralDashes::class.java)
        message.assert().isEqualTo(
            "Kotlin properties named with a dash, which Jackson names after their getter cut at the dash: " +
                "${SeveralDashes::class.java.name}#a-b-c (written as 'a'). jackson-module-kotlin takes a getter's " +
                "implicit name up to its first dash (as it strips a value class accessor's suffix), so Wow's JSON " +
                "writes 'a' where the class reads 'a-b-c', and a payload holding it does not read back. Name the " +
                "getter: @get:JsonProperty(\"a-b-c\"), or give the property a name without a dash and " +
                "@JsonProperty(\"a-b-c\").",
        )
    }

    companion object {
        @JvmStatic
        fun refused(): List<Arguments> = listOf(
            Arguments.of("a constructor val", CtorVal("k"), setOf("card-id"), "card"),
            Arguments.of("a value-class-typed property", ValueTyped(Code("k")), setOf("card-id"), "card"),
            Arguments.of("several dashes", SeveralDashes("k"), setOf("a-b-c"), "a"),
            Arguments.of("a defaulted parameter", Defaulted("k"), setOf("card-id"), "card"),
            Arguments.of("a body var", BodyVar("i").apply { `card-id` = "k" }, setOf("id", "card-id"), "card"),
            Arguments.of("a computed property", Computed("i"), setOf("id", "card-id"), "card"),
            Arguments.of("@JsonProperty on the parameter", OnParam("k"), setOf("card-id"), "card"),
            Arguments.of("@field:JsonProperty", OnField("k"), setOf("card-id"), "card"),
            Arguments.of("@get:JsonProperty naming nothing", OnGetterUnnamed("k"), setOf("card-id"), "card"),
            Arguments.of("@get:JsonProperty naming it otherwise", OnGetterOther("k"), setOf("card-id"), "cardId"),
        )

        @JvmStatic
        fun accepted(): List<Arguments> = listOf(
            Arguments.of("@get:JsonProperty", OnGetter("k"), setOf("card-id")),
            Arguments.of(
                "@get:JsonProperty on a value-class-typed property",
                OnGetterValue(Code("k")),
                setOf("card-id"),
            ),
            Arguments.of("@get:JsonProperty on a computed property", ComputedNamed("i"), setOf("id", "card-id")),
            Arguments.of("a renamed property with @JsonProperty", Renamed("k"), setOf("card-id")),
            Arguments.of("a @JvmField property", JvmFieldDash("k"), setOf("card-id")),
            Arguments.of("a value class's mangled accessor, no dash", Mangled(Code("k")), setOf("dept")),
            Arguments.of(
                "an enumeration's property, written by its name",
                Leveled("i", Level.LOW),
                setOf("id", "level"),
            ),
            Arguments.of("a property behind a @JsonValue", Tagged("i", Tag("t")), setOf("id", "tag")),
        )
    }
}
