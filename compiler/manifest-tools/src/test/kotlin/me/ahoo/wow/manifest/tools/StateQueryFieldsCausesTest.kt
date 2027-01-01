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
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SnapshotProperties
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.StateQueryFields
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.JsonNode
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonNaming
import tools.jackson.databind.annotation.JsonSerialize
import java.io.File
import java.util.function.Consumer

// Values a module declares the schema of, each written as a JSON value of another kind than an object.
class CausesText(private val raw: String) {
    @JsonValue
    fun text(): String = raw
}

class CausesCount(private val raw: Int) {
    @JsonValue
    fun count(): Int = raw
}

class CausesRatio(private val raw: Double) {
    @JsonValue
    fun ratio(): Double = raw
}

class CausesFlag(private val raw: Boolean) {
    @JsonValue
    fun flag(): Boolean = raw
}

class CausesList(private val raw: List<String>) {
    @JsonValue
    fun list(): List<String> = raw
}

// A property Jackson writes through its getter while @JsonIgnoreProperties drops it from the schema.
@JsonIgnoreProperties(value = ["memo"], allowGetters = true)
class CausesLine(val code: String) {
    val memo: String = "m"
}

// A nested class, whose binary name holds a `$`, written as a string.
class CausesOuter {
    class Code(private val raw: String) {
        @JsonValue
        fun text(): String = raw
    }
}

// A bean that a property's own serializer writes as a string.
@tools.jackson.databind.annotation.JsonDeserialize(using = CausesSpotDeserializer::class)
class CausesSpot(val x: String)

class CausesSpotSerializer : ValueSerializer<CausesSpot>() {
    override fun serialize(value: CausesSpot, gen: JsonGenerator, ctxt: SerializationContext) {
        gen.writeString(value.x)
    }
}

class CausesSpotDeserializer : tools.jackson.databind.ValueDeserializer<CausesSpot>() {
    override fun deserialize(
        p: tools.jackson.core.JsonParser,
        ctxt: tools.jackson.databind.DeserializationContext,
    ): CausesSpot = CausesSpot(p.valueAsString)
}

// A class whose properties Jackson writes among its owner's.
class CausesPlace(val city: String)

// Properties a subclass inherits, which it writes renamed or not at all, and does not read either.
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
open class CausesParent {
    var fullName: String = "f"
    val gone: String = "g"
}

@JsonIgnoreProperties("gone")
class CausesKid : CausesParent()

// A state and the constants a compiler that knew none of these shapes would have generated for it.
class CausesState(val id: String) {
    var text: CausesText = CausesText("t")
    var count: CausesCount = CausesCount(1)
    var ratio: CausesRatio = CausesRatio(0.5)
    var flag: CausesFlag = CausesFlag(true)
    var list: CausesList = CausesList(listOf("a"))
    var tags: Map<String, Int> = emptyMap()
    var tree: JsonNode? = null
    var lines: List<CausesLine> = emptyList()

    @get:JsonProperty("label")
    var title: String = "t"

    @JsonIgnore
    val hidden: String = "h"

    var code: CausesOuter.Code = CausesOuter.Code("c")

    @get:JsonSerialize(using = CausesSpotSerializer::class)
    @set:tools.jackson.databind.annotation.JsonDeserialize(using = CausesSpotDeserializer::class)
    var spot: CausesSpot = CausesSpot("s")

    // Written through its field, the name the remedy keys the property by.
    @JvmField
    @field:JsonSerialize(using = CausesSpotSerializer::class)
    @field:tools.jackson.databind.annotation.JsonDeserialize(using = CausesSpotDeserializer::class)
    var pinned: CausesSpot = CausesSpot("p")

    @JsonUnwrapped
    var place: CausesPlace = CausesPlace("c")

    // Declared names a property query leaf keys them by, which no bean name gives.
    @Suppress("VariableNaming")
    @get:JsonSerialize(using = CausesSpotSerializer::class)
    @set:tools.jackson.databind.annotation.JsonDeserialize(using = CausesSpotDeserializer::class)
    var URL: CausesSpot = CausesSpot("u")

    @get:JsonSerialize(using = CausesSpotSerializer::class)
    @set:tools.jackson.databind.annotation.JsonDeserialize(using = CausesSpotDeserializer::class)
    var isPrimary: CausesSpot = CausesSpot("i")

    var kid: CausesKid = CausesKid()
}

// A property Jackson reads and does not write, whose path the schema does not hold, in a state with an any-getter: the
// state's own rule cannot tell what such a class writes, so it does not look into it (see #9180).
@JsonIgnoreProperties(value = ["pin"], allowSetters = true)
class CausesOpenSecretState(val id: String) {
    var pin: String = "p"

    private val extras = LinkedHashMap<String, String>()

    @JsonAnyGetter
    fun extras(): Map<String, String> = extras

    @JsonAnySetter
    fun put(key: String, value: String) {
        extras[key] = value
    }
}

object CausesOpenSecretStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
    val STATE__PIN: QueryField<String> = QueryField.of("state.pin")
}

// A state whose explicit schema override omits a property Wow's JSON writes, exercising the root-state fallback.
class CausesOmittedNoteState(val id: String, val note: String = "n")

object CausesOmittedNoteStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
    val STATE__NOTE: QueryField<String> = QueryField.of("state.note")
}

object CausesStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
    val STATE__TEXT__RAW: QueryField<String> = QueryField.of("state.text.raw")
    val STATE__COUNT__RAW: QueryField<Int> = QueryField.of("state.count.raw")
    val STATE__RATIO__RAW: QueryField<Double> = QueryField.of("state.ratio.raw")
    val STATE__FLAG__RAW: QueryField<Boolean> = QueryField.of("state.flag.raw")
    val STATE__LIST__RAW: QueryField<String> = QueryField.of("state.list.raw")
    val STATE__TAGS__SIZE: QueryField<Int> = QueryField.of("state.tags.size")
    val STATE__TREE__X: QueryField<String> = QueryField.of("state.tree.x")
    val STATE__LINES__MEMO: QueryField<String> = QueryField.of("state.lines.memo")
    val STATE__TITLE: QueryField<String> = QueryField.of("state.title")
    val STATE__HIDDEN: QueryField<String> = QueryField.of("state.hidden")
    val STATE__LINES__GHOST: QueryField<String> = QueryField.of("state.lines.ghost")
    val STATE__CODE__RAW: QueryField<String> = QueryField.of("state.code.raw")
    val STATE__SPOT__X: QueryField<String> = QueryField.of("state.spot.x")
    val STATE__PINNED__X: QueryField<String> = QueryField.of("state.pinned.x")
    val STATE__PLACE__CITY: QueryField<String> = QueryField.of("state.place.city")
    val STATE__URL__X: QueryField<String> = QueryField.of("state.URL.x")
    val STATE__IS_PRIMARY__X: QueryField<String> = QueryField.of("state.isPrimary.x")
    val STATE__KID__FULL_NAME: QueryField<String> = QueryField.of("state.kid.fullName")
    val STATE__KID__GONE: QueryField<String> = QueryField.of("state.kid.gone")
}

/**
 * The completion's failure names, for each constant whose path the state's schema does not hold, why Wow's JSON writes
 * no such path, by cause, and the remedy for that cause: a class it writes as a JSON value of another kind than an
 * object, by the kind it writes; a path it writes that the schema does not describe, at the class of the last path
 * the schema holds.
 */
class StateQueryFieldsCausesTest {
    @Test
    fun `a property Jackson reads and does not write is named with the way to have it written`(@TempDir dir: File) {
        val fragment = File(dir, "fragment.json")
        ManifestJson.write(SchemaIntrospectorFixtures.stateFragment(CausesOpenSecretState::class.java), fragment)
        // Since #9180 UnwrittenReads refuses the unwritten property inside an @JsonAnyGetter state during completion.
        assertThrows<IllegalStateException> { describe(fragment, File(dir, "completed.json")) }
            .message.assert().contains("States whose classes read a value Wow's JSON leaves out", "pin, a setter of")

        // StateQueryFields' own remedy for a property Jackson reads and does not write still names having it written.
        val manifest = SchemaIntrospectorFixtures.stateFragment(CausesOpenSecretState::class.java).copyWith(
            defs = mapOf(
                CausesOpenSecretState::class.java.name to mapOf(
                    "type" to "object",
                    "properties" to mapOf("id" to mapOf("type" to "string")),
                    "x-wow-class" to CausesOpenSecretState::class.java.name,
                ),
            ),
        )
        StateQueryFields.problem(StateQueryFields.problems(manifest, javaClass.classLoader)).assert().contains(
            "names state.pin, a property Wow's JSON does not write",
            "have Wow's JSON write ${name("OpenSecretState")}'s property pin, which it reads, under that name: a " +
                "state's snapshot holds no value Wow's JSON does not write",
        ).doesNotContain("WRITE_ONLY")
    }

    @Test
    fun `each refused constant names its cause and its remedy`(@TempDir dir: File) {
        val fragment = File(dir, "fragment.json")
        ManifestJson.write(SchemaIntrospectorFixtures.stateFragment(CausesState::class.java), fragment)
        val refused = assertThrows<IllegalStateException> { describe(fragment, File(dir, "completed.json")) }
        val state = CausesState::class.java.name
        val line = CausesLine::class.java.name
        val message = refused.message.orEmpty()
        listOf(
            "names state.text.raw, below state.text, which Wow's JSON writes as a string, of ${name("Text")}",
            "names state.count.raw, below state.count, which Wow's JSON writes as an integer, of ${name("Count")}",
            "names state.ratio.raw, below state.ratio, which Wow's JSON writes as a number, of ${name("Ratio")}",
            "names state.flag.raw, below state.flag, which Wow's JSON writes as a boolean, of ${name("Flag")}",
            "names state.list.raw, below state.list, which Wow's JSON writes as an array, of ${name("List")}",
            "names state.tags.size, below state.tags, which Wow's JSON writes as a map, of java.util.Map",
            "names state.tree.x, below state.tree, which Wow's JSON writes as any JSON value, of " +
                JsonNode::class.java.name,
            "names state.lines.memo, which Wow's JSON writes but the state's schema does not describe",
            "end the paths at ${name("Text")} with wow { queryLeaves.add(\"${name("Text")}\") }, which changes " +
                "nothing Wow's JSON writes or reads",
            "end the paths at $line with wow { queryLeaves.add(\"$line\") }, which changes nothing",
            "end the paths at $state with wow { queryLeaves.add(\"$state\") }, which leaves the state no constant " +
                "of its own and changes nothing",
            "names state.title, a property Wow's JSON writes as label",
            "name $state's property title @JsonProperty(\"label\") where the compiler reads a name, on the " +
                "property, its getter or its constructor parameter, which changes nothing Wow's JSON writes or reads",
            "names state.hidden, a property Wow's JSON does not write",
            "mark $state's property hidden @JsonIgnore where the compiler reads the mark, on the property or its " +
                "getter, which changes nothing Wow's JSON writes or reads, as it reads none either",
            "names state.lines.ghost, a name no property of $line goes by, which Wow's JSON does not write",
            "names state.code.raw, below state.code, which Wow's JSON writes as a string, of ${name("Outer")}\$Code",
            // A nested class's binary name, as a build script's string reads it.
            """queryLeaves.add("${name("Outer")}\${'$'}Code")""",
            "names state.spot.x, below state.spot, which Wow's JSON writes by the property's own serializer, " +
                "${name("SpotSerializer")}, not as ${name("Spot")} writes its properties",
            "end the paths at $state#spot with wow { queryLeaves.add(\"$state#spot\") }, which keeps its " +
                "constant and changes nothing Wow's JSON writes or reads",
            "names state.pinned.x, below state.pinned, which Wow's JSON writes by the property's own serializer",
            "end the paths at $state#pinned with wow { queryLeaves.add(\"$state#pinned\") }",
            "names state.place.city, a property Wow's JSON writes unwrapped, its properties among $state's and no " +
                "key of its own",
            "end the paths at $state#URL with wow { queryLeaves.add(\"$state#URL\") }",
            "end the paths at $state#isPrimary with wow { queryLeaves.add(\"$state#isPrimary\") }",
            // A property the written class inherits is marked where its class declares it, which that class follows.
            "names state.kid.fullName, a property Wow's JSON writes as full_name",
            "name ${name("Parent")}'s property fullName @JsonProperty(\"full_name\") where the compiler reads a name, " +
                "on the property or its getter, which applies wherever ${name("Parent")} is written, or end the " +
                "paths at ${name("Kid")}",
            "names state.kid.gone, a property Wow's JSON does not write",
            "mark ${name("Parent")}'s property gone @JsonIgnore where the compiler reads the mark, on the property or " +
                "its getter, which applies wherever ${name("Parent")} is written, as it reads none either",
        ).forEach { expected -> message.assert().contains(expected) }
        message.assert().doesNotContain("property ghost @JsonIgnore")
        message.assert().doesNotContain("state.id,")
    }

    @Test
    fun `root state omitted property names the state as its fallback remedy`(@TempDir dir: File) {
        val omittedFragment = File(dir, "omitted-note-fragment.json")
        val stateFragment = SchemaIntrospectorFixtures.stateFragment(CausesOmittedNoteState::class.java)
        ManifestJson.write(stateFragment, omittedFragment)
        val override = """{"type":"object","properties":{"id":{"type":"string"}}}"""
        val omittedRefused = assertThrows<IllegalStateException> {
            ManifestTools.completeFragment(
                omittedFragment,
                File(dir, "omitted-note-completed.json"),
                mapOf(CausesOmittedNoteState::class.java.name to override),
            )
        }
        val omittedState = CausesOmittedNoteState::class.java.name
        omittedRefused.message.orEmpty().assert().contains(
            "names state.note, which Wow's JSON writes but the state's schema does not describe",
            "end the paths at $omittedState with wow { queryLeaves.add(\"$omittedState\") }, " +
                "which leaves the state no constant of its own and changes nothing",
        )
    }

    /**
     * Completes [fragment] without the refusal a build asks first (`UnsupportedShapesTest`): its states hold an
     * any-getter or an unwrapped member, which a build lets no state hold, and the cause of each is still told here.
     */
    private fun describe(fragment: File, output: File) =
        ManifestTools.completeFragment(fragment, output, OVERRIDES, Consumer {}, SchemaIntrospector::complete)

    private fun name(value: String): String = "me.ahoo.wow.manifest.tools.Causes$value"

    private companion object {
        val OVERRIDES = mapOf(
            "me.ahoo.wow.manifest.tools.CausesText" to """{"type":"string"}""",
            "me.ahoo.wow.manifest.tools.CausesCount" to """{"type":"integer","format":"int32"}""",
            "me.ahoo.wow.manifest.tools.CausesRatio" to """{"type":"number"}""",
            "me.ahoo.wow.manifest.tools.CausesFlag" to """{"type":"boolean"}""",
            "me.ahoo.wow.manifest.tools.CausesList" to """{"type":"array","items":{"type":"string"}}""",
            "me.ahoo.wow.manifest.tools.CausesOuter\$Code" to """{"type":"string"}""",
            "me.ahoo.wow.manifest.tools.CausesState#spot" to """{"type":"string"}""",
            "me.ahoo.wow.manifest.tools.CausesState#pinned" to """{"type":"string"}""",
            "me.ahoo.wow.manifest.tools.CausesState#URL" to """{"type":"string"}""",
            "me.ahoo.wow.manifest.tools.CausesState#isPrimary" to """{"type":"string"}""",
            // Explicit override omitting a Jackson-written property so StateQueryFields' fallback is exercised.
            "me.ahoo.wow.manifest.tools.CausesLine" to """{"type":"object","properties":{"code":{"type":"string"}}}""",
        )
    }
}
