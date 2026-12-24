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
import com.fasterxml.jackson.annotation.JsonBackReference
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonFilter
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIdentityInfo
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonManagedReference
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.annotation.JsonView
import com.fasterxml.jackson.annotation.ObjectIdGenerators
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import me.ahoo.wow.manifest.tools.probe.WrittenModelRefusals
import me.ahoo.wow.manifest.tools.probe.WrittenModels
import me.ahoo.wow.manifest.tools.probe.WrittenSchemaParity
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.util.StdConverter

// Fixtures for D504 Step 4 (#7850, #7959, #7862 item 7, #7812).

class S4State(val id: String)

// #7850 item 1: getter-only collection marked WRITE_ONLY (Kotlin).
class S4WriteOnlyTagsEvent(val id: String) {
    @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    val tags: MutableList<String> = mutableListOf()
}

// #7850 item 2: write-only property inside @JsonUnwrapped.
class S4UnwrappedPin(val label: String, @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String)

class S4UnwrappedPinEvent(val id: String, @field:JsonUnwrapped val inner: S4UnwrappedPin)

// #7850 item 3: @JsonInclude(CUSTOM, valueFilter = ...) always excluding.
class S4AlwaysExclude {
    override fun equals(other: Any?): Boolean = other != null

    override fun hashCode(): Int = 0
}

class S4CustomIncludeEvent(
    val id: String,
    @get:JsonInclude(value = JsonInclude.Include.CUSTOM, valueFilter = S4AlwaysExclude::class)
    var pin: String = "",
)

// #7850 item 4: holder property @JsonIgnoreProperties(allowSetters = true).
class S4Card(val last4: String, val pin: String)

class S4HolderIgnoredPinEvent(
    val id: String,
    @field:JsonIgnoreProperties(value = ["pin"], allowSetters = true)
    var card: S4Card,
)

// #7850 item 5: state with @JsonSerialize(as = View::class) where View lacks a property.
interface S4StateView {
    val id: String
}

@JsonSerialize(`as` = S4StateView::class)
class S4ViewState(override val id: String, val hidden: String) : S4StateView

// #7850 false refusal & #7862 item 7: @JsonIncludeProperties excludes a WRITE_ONLY property (plain & builder).
@JsonIncludeProperties("sku")
class S4IncludeOnlyEvent(
    val sku: String,
    @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String = ""
)

@JsonIncludeProperties("sku")
@JsonDeserialize(builder = S4IncludeOnlyBuilt.Builder::class)
class S4IncludeOnlyBuilt(val sku: String, val pin: String) {
    @JsonIncludeProperties("sku")
    @JsonPOJOBuilder(withPrefix = "")
    class Builder {
        private var sku: String = ""
        private var pin: String = ""

        fun sku(v: String) = apply { sku = v }

        fun pin(v: String) = apply { pin = v }

        fun build() = S4IncludeOnlyBuilt(sku, pin)
    }
}

// #7959 row 1: delegating creator over String written as an object.
class S4DelegatingOnly
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(val s: String)

class S4DelegatingValued
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@JsonValue val s: String)

// #7959 row 2: enum with class-level @JsonFormat(shape = OBJECT).
@JsonFormat(shape = JsonFormat.Shape.OBJECT)
enum class S4ObjectEnum(val code: Int) {
    ONE(1),
    TWO(2),
}

class S4HoldsObjectEnum(val level: S4ObjectEnum)

// #7959 row 3: @JsonAnyGetter without @JsonAnySetter (backing property & computed), vs paired & custom reader.
class S4UnpairedAnyGetterProp(val id: String, @get:JsonAnyGetter val extra: Map<String, Int>)

class S4UnpairedAnyGetterComputed(val id: String) {
    @JsonAnyGetter
    fun extra(): Map<String, Int> = emptyMap()
}

class S4PairedAnyGetter(val id: String) {
    private val map = linkedMapOf<String, Int>()

    @JsonAnyGetter
    fun extra(): Map<String, Int> = map

    @JsonAnySetter
    fun put(key: String, value: Int) {
        map[key] = value
    }
}

class S4CustomAnyGetterDeserializer : ValueDeserializer<S4CustomReadAnyGetter>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): S4CustomReadAnyGetter {
        p.skipChildren()
        return S4CustomReadAnyGetter("ok")
    }
}

@JsonDeserialize(using = S4CustomAnyGetterDeserializer::class)
class S4CustomReadAnyGetter(val id: String) {
    @JsonAnyGetter
    fun extra(): Map<String, Int> = emptyMap()
}

// #10399: a property that passes over what the class it holds does not know, itself, in a container or as a subtype.
class S4Line(val sku: String)

class S4ListsLine(@field:JsonIncludeProperties("sku") val line: S4Line?)

class S4ListsLines(@get:JsonIncludeProperties("sku") val lines: List<S4Line>)

class S4ListsNamedLines(@field:JsonIncludeProperties("sku") val lines: Map<String, S4Line>)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes(JsonSubTypes.Type(S4Cash::class, name = "cash"))
sealed interface S4Payment

class S4Cash(val amount: Int) : S4Payment

class S4ListsPayment(@field:JsonIncludeProperties("amount") val payment: S4Payment)

class S4IgnoresInLine(@field:JsonIgnoreProperties(ignoreUnknown = true) val line: S4Line)

class S4IgnoresInLines(@get:JsonIgnoreProperties(ignoreUnknown = true) val lines: List<S4Line>)

@JsonDeserialize(converter = S4LineConverter::class)
class S4ConvertedLine(val sku: String)

class S4LineConverter : StdConverter<S4Line, S4ConvertedLine>() {
    override fun convert(value: S4Line): S4ConvertedLine = S4ConvertedLine(value.sku)
}

class S4ListsConvertedLine(@field:JsonIncludeProperties("sku") val line: S4ConvertedLine)

@JsonDeserialize(using = S4LineReader::class)
class S4OwnReadLine(val sku: String)

class S4LineReader : ValueDeserializer<S4OwnReadLine>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): S4OwnReadLine =
        S4OwnReadLine(p.readValueAsTree<JsonNode>()["sku"].stringValue())
}

class S4ListsOwnReadLine(@field:JsonIncludeProperties("sku") val line: S4OwnReadLine)

// The same marks where nothing reads the value: on a computed property, and in a class only one holds.
class S4ListsComputed(val sku: String) {
    @get:JsonIncludeProperties("sku")
    val line: S4Line get() = S4Line(sku)

    @get:JsonIgnoreProperties(ignoreUnknown = true)
    val lines: List<S4Line> get() = listOf(line)
    val held: S4ListsLine get() = S4ListsLine(line)
}

class S4ListsBoth(val stored: S4ListsLine) {
    val computed: S4ListsLine get() = stored
}

// D504 Q1/Q2 shapes: view, filter, managed/back reference, query-protocol CUSTOM exemption.
class S4ViewMarker

class S4ViewedPayload(@JsonView(S4ViewMarker::class) val a: String)

@JsonFilter("s4")
class S4FilteredPayload(val a: String)

class S4BackChild(@JsonBackReference val parent: S4ManagedParent?)

class S4ManagedParent(@JsonManagedReference val child: S4BackChild?)

class S4QueryCommand(val query: AggregationQuery)

// #7812: parity fixtures (sensitive leaf, class-level sensitive, write-only, appended, external type id, containers, tree).
class S4SensitiveState(val id: String, @Sensitive(SensitivityLevel.CONFIDENTIAL) val secret: String)

@Sensitive(SensitivityLevel.CONFIDENTIAL)
class S4SensitiveToken(val raw: String)

class S4HoldsSensitiveToken(val token: S4SensitiveToken)

class S4WriteOnlyCommand(
    val id: String,
    @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) var pin: String = "",
)

@JsonAppend(attrs = [JsonAppend.Attr(value = "tenant")])
class S4AppendedBean(val id: String)

@JsonSubTypes(JsonSubTypes.Type(S4ExtSub::class, name = "sub"))
sealed interface S4ExtBase

class S4ExtSub(val v: String) : S4ExtBase

class S4HoldsExternal(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXTERNAL_PROPERTY, property = "kind")
    val payload: S4ExtBase,
)

class S4ContainersAndTree(
    val items: List<String>,
    val labels: Map<String, Int>,
    val raw: JsonNode,
    val count: Int,
)

@JsonIdentityInfo(generator = ObjectIdGenerators.PropertyGenerator::class, property = "id")
class S4IdentityBean(val id: String)

@JsonFormat(shape = JsonFormat.Shape.ARRAY)
class S4ArrayBean(val a: String, val b: Int)

class S4FreeShapeCommand(val anyValue: Any, val chars: CharSequence)

class ContractShapesStep4Test {
    private fun fragment(
        state: Class<*> = S4State::class.java,
        command: Class<*>? = null,
        event: Class<*>? = null,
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

    private fun complete(
        state: Class<*> = S4State::class.java,
        command: Class<*>? = null,
        event: Class<*>? = null,
        response: Class<*>? = null,
        overrides: Map<String, String> = emptyMap(),
    ): Manifest = try {
        SchemaIntrospector(javaClass.classLoader, overrides, WrittenModels())
            .complete(fragment(state, command, event, response))
    } finally {
        mappers.forEach { it.clearCaches() }
    }

    @Test
    fun `refuses unsupported #7850 shapes and accepts @JsonInclude(CUSTOM) and @JsonIncludeProperties false refusals`() {
        // 1. Getter-only collection marked WRITE_ONLY
        assertThrows<IllegalStateException> { complete(event = S4WriteOnlyTagsEvent::class.java) }
            .message.orEmpty().assert().contains("tags")
        // 2. Write-only property inside @JsonUnwrapped
        assertThrows<IllegalStateException> { complete(event = S4UnwrappedPinEvent::class.java) }
            .message.orEmpty().assert().contains("pin")
        // 3. @JsonInclude(CUSTOM) only controls omission, not wire type: accepted and kept optional
        val customInclude = SchemaIntrospectorFixtures.defOf(
            complete(event = S4CustomIncludeEvent::class.java),
            S4CustomIncludeEvent::class.java,
        )
        (customInclude["required"] as List<*>).assert().containsExactly("id")
        // 4. Holder property @JsonIgnoreProperties(allowSetters = true)
        assertThrows<IllegalStateException> { complete(event = S4HolderIgnoredPinEvent::class.java) }
            .message.orEmpty().assert().contains("card.pin")
        // 5. State with @JsonSerialize(as = View::class) where View lacks a property
        assertThrows<IllegalStateException> { complete(state = S4ViewState::class.java) }
            .message.orEmpty().assert().contains("hidden")

        // False refusals (#7850 + #7862 item 7): @JsonIncludeProperties excludes WRITE_ONLY on plain & builder classes
        // from UnwrittenReads; on events, #10175 refuses the excluded constructor val `pin` as unheld on replay.
        UnwrittenReads.problems("e", S4IncludeOnlyEvent::class.java, UnwrittenReads.Writer.WOW_JSON, WrittenModels())
            .assert().isEmpty()
        UnwrittenReads.problems("e", S4IncludeOnlyBuilt::class.java, UnwrittenReads.Writer.WOW_JSON, WrittenModels())
            .assert().isEmpty()
        complete(command = S4IncludeOnlyEvent::class.java)
        complete(command = S4IncludeOnlyBuilt::class.java)
        assertThrows<IllegalStateException> { complete(event = S4IncludeOnlyEvent::class.java) }
            .message.orEmpty().assert().contains("pin")
        assertThrows<IllegalStateException> { complete(event = S4IncludeOnlyBuilt::class.java) }
            .message.orEmpty().assert().contains("pin")
    }

    private fun assertRoundTripRefused(type: Class<*>, overrides: Map<String, String> = emptyMap()) {
        assertThrows<IllegalStateException> { complete(state = type, overrides = overrides) }
        assertThrows<IllegalStateException> { complete(event = type, overrides = overrides) }
        assertThrows<IllegalStateException> { complete(command = type, overrides = overrides) }
    }

    @Test
    fun `refuses all three #7959 round-trip shapes on states, events, and commands while exempting write-only responses`() {
        // Row 1: delegating creator written as object — refused even with schemaOverrides on state/event/command
        val delegatingOverride =
            mapOf(S4DelegatingOnly::class.java.name to """{"type":"object","properties":{"s":{"type":"string"}}}""")
        assertRoundTripRefused(S4DelegatingOnly::class.java, delegatingOverride)
        complete(response = S4DelegatingOnly::class.java)
        complete(
            state = S4DelegatingValued::class.java,
            overrides = mapOf(S4DelegatingValued::class.java.name to """{"type":"string"}"""),
        )

        // Row 2: enum with class-level @JsonFormat(shape = OBJECT) — refused even with schemaOverrides on round-tripped payloads
        val enumOverride =
            mapOf(S4ObjectEnum::class.java.name to """{"type":"object","properties":{"code":{"type":"integer"}}}""")
        assertRoundTripRefused(S4HoldsObjectEnum::class.java, enumOverride)
        complete(response = S4HoldsObjectEnum::class.java, overrides = enumOverride)

        // Row 3: @JsonAnyGetter without @JsonAnySetter — refused on state/event/command (both backing prop and computed)
        assertRoundTripRefused(S4UnpairedAnyGetterProp::class.java)
        assertRoundTripRefused(S4UnpairedAnyGetterComputed::class.java)
        complete(
            state = S4PairedAnyGetter::class.java,
            event = S4PairedAnyGetter::class.java,
            command = S4PairedAnyGetter::class.java,
        )
        complete(response = S4UnpairedAnyGetterProp::class.java)
        complete(response = S4UnpairedAnyGetterComputed::class.java)
        complete(state = S4CustomReadAnyGetter::class.java, event = S4CustomReadAnyGetter::class.java)
    }

    /** Each builds without the check, which leaves a field a later release adds there unread and untold (#10399). */
    @Test
    fun `refuses a property that passes over what the class it holds does not know, where a node reads it`() {
        mapOf(
            S4ListsLine::class.java to "line (${S4Line::class.java.name})",
            S4ListsLines::class.java to "lines[] (${S4Line::class.java.name})",
            S4ListsNamedLines::class.java to "lines{} (${S4Line::class.java.name})",
            S4ListsPayment::class.java to "payment<S4Cash> (${S4Cash::class.java.name})",
            S4ListsBoth::class.java to "stored.line (${S4Line::class.java.name})",
            S4ListsConvertedLine::class.java to "line (${S4ConvertedLine::class.java.name})",
        ).forEach { (type, place) ->
            listOf(
                { complete(state = type) },
                { complete(event = type) },
                { complete(command = type) },
            ).forEach { build ->
                assertThrows<IllegalStateException> { build() }.message.orEmpty().assert()
                    .contains("Properties that pass over what the class they hold does not know: ${type.name}.$place. ")
            }
            complete(response = type)
        }
        // Only a command's reader takes this mark.
        val ignoring = mapOf(S4IgnoresInLine::class.java to "line", S4IgnoresInLines::class.java to "lines[]")
        ignoring.forEach { (type, place) ->
            assertThrows<IllegalStateException> { complete(command = type) }.message.orEmpty().assert()
                .contains("${type.name}.$place (${S4Line::class.java.name})")
            complete(state = type, event = type, response = type)
        }
        // Nothing reads the value, or a reader of the application's own does, which no mark reaches.
        listOf(S4ListsComputed::class.java, S4ListsOwnReadLine::class.java).forEach {
            complete(state = it, event = it, command = it)
        }
    }

    @Test
    fun `refuses D504 Q1 and Q2 shapes with schemaOverrides escape hatch and exempts Wow query protocol mix-ins`() {
        assertThrows<IllegalStateException> { complete(state = S4ViewedPayload::class.java) }
            .message.orEmpty().assert().contains("JsonView")
        complete(
            state = S4ViewedPayload::class.java,
            overrides = mapOf(
                S4ViewedPayload::class.java.name to """{"type":"object","properties":{"a":{"type":"string"}}}"""
            ),
        )

        assertThrows<IllegalStateException> { complete(response = S4FilteredPayload::class.java) }
            .message.orEmpty().assert().contains("JsonFilter")
        complete(
            response = S4FilteredPayload::class.java,
            overrides = mapOf(
                S4FilteredPayload::class.java.name to """{"type":"object","properties":{"a":{"type":"string"}}}"""
            ),
        )

        assertThrows<IllegalStateException> { complete(state = S4ManagedParent::class.java) }
            .message.orEmpty().assert().contains("ManagedReference")
        complete(
            state = S4ManagedParent::class.java,
            overrides = mapOf(S4ManagedParent::class.java.name to """{"type":"object"}"""),
        )

        // Commands holding query protocol types (AggregationQuery) are now refused by StoredQueryTypes (#7840).
        assertThrows<IllegalStateException> { complete(command = S4QueryCommand::class.java) }
            .message.orEmpty().assert().contains("Contract payloads hold types of Wow's query protocol:")

        // Free-shape platform types (Any, CharSequence) are NOT refused by WrittenModelRefusals.
        complete(command = S4FreeShapeCommand::class.java)

        // Defense-in-depth Q2 checks in requireSupported (object identity and bean-as-array shape format).
        val models = WrittenModels()
        assertThrows<IllegalStateException> {
            WrittenModelRefusals.requireSupported(
                all = listOf(S4IdentityBean::class.java),
                statesAndEvents = emptyList(),
                commands = emptyList(),
                declared = emptySet(),
                models = models,
            )
        }.message.orEmpty().assert().contains("object identity")
        assertThrows<IllegalStateException> {
            WrittenModelRefusals.requireSupported(
                all = listOf(S4ArrayBean::class.java),
                statesAndEvents = emptyList(),
                commands = emptyList(),
                declared = emptySet(),
                models = models,
            )
        }.message.orEmpty().assert().contains("shape-changing @JsonFormat")
    }

    private fun parityProblems(
        root: Class<*>,
        schema: Map<String, Any?>,
        declared: Set<String> = emptySet(),
    ): List<String> = WrittenSchemaParity.problems(
        roots = mapOf(root.name to root),
        defs = mapOf(root.name to schema),
        declared = declared,
        models = WrittenModels(),
    )

    @Test
    fun `WrittenSchemaParity detects sensitive, writeOnly, and property divergences (#7812)`() {
        // 1. @Sensitive property missing x-wow-sensitive, or missing from schema altogether.
        parityProblems(
            S4SensitiveState::class.java,
            mapOf(
                "type" to "object",
                "properties" to mapOf("id" to mapOf("type" to "string"), "secret" to mapOf("type" to "string")),
            ),
        ).single().assert().contains("@Sensitive property 'secret'", "x-wow-sensitive")

        parityProblems(
            S4SensitiveState::class.java,
            mapOf("type" to "object", "properties" to mapOf("id" to mapOf("type" to "string"))),
        ).single().assert().contains("@Sensitive property 'secret'", "missing from schema")

        // Class-level @Sensitive type written without x-wow-sensitive (direct root & held property).
        parityProblems(
            S4SensitiveToken::class.java,
            mapOf("type" to "object", "properties" to mapOf("raw" to mapOf("type" to "string"))),
        ).single().assert().contains("@Sensitive type is written without x-wow-sensitive")
        parityProblems(
            S4HoldsSensitiveToken::class.java,
            mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "token" to mapOf("type" to "object", "properties" to mapOf("raw" to mapOf("type" to "string"))),
                ),
            ),
        ).any { it.contains("@Sensitive type is written without x-wow-sensitive") }.assert().isTrue()

        // 2. Written property marked writeOnly, write-only property lacking writeOnly, missing & extra properties.
        val propProblems = parityProblems(
            S4WriteOnlyCommand::class.java,
            mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "id" to mapOf("type" to "string", "writeOnly" to true),
                    "pin" to mapOf("type" to "string"),
                    "ghost" to mapOf("type" to "string"),
                ),
            ),
        )
        propProblems.any { it.contains("marks it writeOnly") }.assert().isTrue()
        propProblems.any { it.contains("lacks writeOnly: true") }.assert().isTrue()
        propProblems.any { it.contains("schema declares 'ghost'") }.assert().isTrue()

        // Missing written property in closed schema vs skipped by property override.
        parityProblems(
            S4State::class.java,
            mapOf("type" to "object", "properties" to emptyMap<String, Any?>()),
        ).single().assert().contains("Jackson writes 'id', which schema does not declare")
        parityProblems(
            S4State::class.java,
            mapOf("type" to "object", "properties" to emptyMap<String, Any?>()),
            declared = setOf("${S4State::class.java.name}#id"),
        ).assert().isEmpty()
    }

    @Test
    fun `WrittenSchemaParity detects open-object, external-id, and kind divergences (#7812)`() {
        val models = WrittenModels()
        // 3. Open object (@JsonAnyGetter) closed schema, @JsonAppend missing, external type id missing.
        parityProblems(
            S4PairedAnyGetter::class.java,
            mapOf("type" to "object", "properties" to mapOf("id" to mapOf("type" to "string"))),
        ).single().assert().contains("@JsonAnyGetter writes dynamic properties, but schema is closed")

        parityProblems(
            S4AppendedBean::class.java,
            mapOf("type" to "object", "properties" to mapOf("id" to mapOf("type" to "string"))),
        ).single().assert().contains("@JsonAppend writes 'tenant'")

        parityProblems(
            S4HoldsExternal::class.java,
            mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "payload" to mapOf("type" to "object", "properties" to mapOf("v" to mapOf("type" to "string"))),
                ),
            ),
        ).single().assert().contains("external type id 'kind'")

        // 4. Kind mismatches: object-as-string, array-as-string, map-as-string, scalar-as-object, tree-with-properties.
        parityProblems(S4State::class.java, mapOf("type" to "string"))
            .single().assert().contains("written as a JSON object, but schema describes string")

        val kindProblems = parityProblems(
            S4ContainersAndTree::class.java,
            mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "items" to mapOf("type" to "string"),
                    "labels" to mapOf("type" to "string"),
                    "raw" to mapOf("type" to "object", "properties" to mapOf("a" to mapOf("type" to "string"))),
                    "count" to mapOf("type" to "object", "properties" to mapOf("n" to mapOf("type" to "integer"))),
                ),
            ),
        )
        kindProblems.any { it.contains("written as a JSON array") }.assert().isTrue()
        kindProblems.any { it.contains("written as a JSON object map") }.assert().isTrue()
        kindProblems.any { it.contains("Jackson tree is described with bean properties") }.assert().isTrue()
        kindProblems.any { it.contains("written as a scalar/enum, but schema describes an object") }.assert().isTrue()

        // 5. WrittenSchemaParity.require throws a diagnostic message without internal issue ids and skips overrides.
        assertThrows<IllegalStateException> {
            WrittenSchemaParity.require(
                roots = mapOf(S4State::class.java.name to S4State::class.java),
                defs = mapOf(S4State::class.java.name to mapOf("type" to "string")),
                declared = emptySet(),
                models = models,
            )
        }.message.orEmpty().assert()
            .contains("Generated schemas disagree with what Wow's JSON writes")
            .doesNotContain("#7812")

        WrittenSchemaParity.require(
            roots = mapOf(S4State::class.java.name to S4State::class.java),
            defs = mapOf(S4State::class.java.name to mapOf("type" to "string")),
            declared = setOf(S4State::class.java.name),
            models = models,
        )
    }

    companion object {
        private val mappers: List<JsonMapper> = listOf(StateJson.mapper, WowJson.mapper) +
            listOf("mapper", "whole", "wholeWithTypeId").map { name ->
                CommandBodyJson::class.java.getDeclaredField(name).apply { isAccessible = true }.get(null) as JsonMapper
            }
    }
}
