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
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder
import tools.jackson.module.kotlin.KotlinInvalidNullException

/**
 * A payload's class reads only what its writer writes (#7684, #7702): the body a node writes for a command, which Wow
 * writes again on every hop, and Wow's JSON for an event, which the log holds. A value the class reads and its writer
 * leaves out is lost there, so the Manifest's generation refuses it, asking Jackson's description of the class and the
 * writer itself. One rule, two writers: a write-only property travels on a command and is refused on an event.
 */
class UnwrittenReadsTest {
    data class Account(val balance: Int)

    /** A: a constructor parameter no property holds, write-only (#7684's `Knock`). */
    class Knock(val note: String, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) pin: String?) {
        val hasPin: Boolean = pin != null
    }

    /** B: a constructor parameter no property holds, required. */
    class Plain(val note: String, pin: String) {
        init {
            require(pin.isNotEmpty())
        }
    }

    /** C: a `private val` that is not write-only. */
    class Hidden(val note: String, private val pin: String) {
        fun pinLength(): Int = pin.length
    }

    /** D: a setter with no getter. */
    class SetOnly {
        var note: String = ""
        private var secret: String = ""

        fun setPin(value: String) {
            secret = value
        }

        fun pinLength(): Int = secret.length
    }

    /** E: a builder that reads a property the built class keeps no getter of. */
    @JsonDeserialize(builder = Built.Builder::class)
    class Built private constructor(val note: String, private val pin: String) {
        fun pinLength(): Int = pin.length

        @JsonPOJOBuilder(withPrefix = "with")
        class Builder {
            private var note: String = ""
            private var pin: String = ""

            fun withNote(value: String): Builder = apply { note = value }

            fun withPin(value: String): Builder = apply { pin = value }

            fun build(): Built = Built(note, pin)
        }
    }

    /** F: an any-setter with no any-getter, its entries kept in a map the class writes as a property. */
    class Bag(val note: String) {
        val extra: MutableMap<String, Any?> = mutableMapOf()

        @JsonAnySetter
        fun put(key: String, value: Any?) {
            extra[key] = value
        }
    }

    /** G: values that hold A, twice. */
    data class Holder(val knock: Knock, val knocks: List<Knock> = emptyList())

    /** G: a list of A. */
    data class Batch(val knocks: List<Knock>)

    /** A public field the class reads and lets no writer write (`allowSetters`). */
    @JsonIgnoreProperties(value = ["code"], allowSetters = true)
    class FieldRead(val note: String) {
        @JvmField
        var code: String = ""
    }

    /** F, held by another value. */
    data class Bagged(val bag: Bag)

    /** Read through a delegating creator, which no writer can see into. */
    class Delegated
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(val note: String)

    /** A parameter its class ignores by name, with the default its class gives. */
    @JsonIgnoreProperties("trace")
    data class Listed(val note: String, val trace: String = "")

    /** A write-only property: the body a node writes holds it, and Wow's JSON leaves it out. */
    data class Pinned(val note: String, @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String)

    /** Entries an any-getter gives and an any-setter reads. */
    class Entries(val note: String) {
        private val entries: MutableMap<String, Any?> = mutableMapOf()

        @JsonAnySetter
        fun put(key: String, value: Any?) {
            entries[key] = value
        }

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = entries
    }

    /** Read by a deserializer of its own, which no writer can see into. */
    @JsonDeserialize(using = CodedReader::class)
    class Coded(val note: String, code: String?) {
        val coded: Boolean = code != null
    }

    class CodedReader : ValueDeserializer<Coded>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Coded {
            val tree = ctxt.readTree(p)
            return Coded(tree.get("note").asString(), tree.get("code")?.asString())
        }
    }

    /** Neither read nor written: ignored, with the default its class gives. */
    data class Ignored(val note: String, @JsonIgnore val trace: String = "")

    /** A computed property: written, and read into nothing. */
    data class Computed(val note: String) {
        val length: Int get() = note.length
    }

    /** Unwritten read inside a write-only property of an `@JsonUnwrapped` inner class on commands (#9294). */
    class DeepSecret(private val secret: String) {
        val ok: String = "ok"
    }

    data class ReadablePayload(val ok: String = "ok")

    class CmdLeaf {
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var deep: DeepSecret = DeepSecret("s")
    }

    class CmdUnwrapsLeaf(val note: String) {
        @field:JsonUnwrapped
        var leaf: CmdLeaf = CmdLeaf()
    }

    class CmdMidWithShown {
        var shown: String = "x"

        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var deep: DeepSecret = DeepSecret("s")
    }

    class CmdUnwrapsMid(val note: String) {
        @field:JsonUnwrapped
        var mid: CmdMidWithShown = CmdMidWithShown()
    }

    class CmdUnwrapsPrefixed(val note: String) {
        @field:JsonUnwrapped(prefix = "p_", suffix = "_s")
        var leaf: CmdLeaf = CmdLeaf()
    }

    class CmdNestedUnwrapMiddle {
        @field:JsonUnwrapped
        var leaf: CmdLeaf = CmdLeaf()
    }

    class CmdNestedUnwrapOuter(val note: String) {
        @field:JsonUnwrapped
        var middle: CmdNestedUnwrapMiddle = CmdNestedUnwrapMiddle()
    }

    class CmdValidWriteOnlyLeaf {
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var secret: ReadablePayload = ReadablePayload("ok")
    }

    class CmdUnwrapsValidWriteOnly(val note: String) {
        @field:JsonUnwrapped(prefix = "p_", suffix = "_s")
        var leaf: CmdValidWriteOnlyLeaf = CmdValidWriteOnlyLeaf()
    }

    class CmdRenamedWriteOnlyLeaf {
        @JsonProperty(value = "wire_sec", access = JsonProperty.Access.WRITE_ONLY)
        var secret: ReadablePayload = ReadablePayload("ok")
    }

    class CmdUnwrapsRenamedWriteOnly(val note: String) {
        @field:JsonUnwrapped(prefix = "p_", suffix = "_s")
        var leaf: CmdRenamedWriteOnlyLeaf = CmdRenamedWriteOnlyLeaf()
    }

    class CmdNestedUnwrapPrefixedMiddle {
        @field:JsonUnwrapped(prefix = "i_", suffix = "_2")
        var leaf: CmdLeaf = CmdLeaf()
    }

    class CmdNestedUnwrapPrefixedOuter(val note: String) {
        @field:JsonUnwrapped
        var middle: CmdNestedUnwrapPrefixedMiddle = CmdNestedUnwrapPrefixedMiddle()
    }

    class CmdHoldsUnwrapsLeaf(val wrapped: CmdUnwrapsLeaf)

    companion object {
        private const val COMMANDS = "Commands whose classes read a value the body a node writes leaves out"
        private const val EVENTS = "Events whose classes read a value Wow's JSON leaves out"

        private fun row(type: Class<*>, vararg lines: String) = Arguments.of(type.simpleName, type, lines.toList())

        private fun name(type: Class<*>) = type.name

        /** Each shape the probe of #7684 found, refused alike on a command and on an event, each line as named. */
        @JvmStatic
        fun shapes(): List<Arguments> = listOf(
            row(Knock::class.java, "pin, a constructor parameter of ${name(Knock::class.java)}"),
            row(Plain::class.java, "pin, a constructor parameter of ${name(Plain::class.java)}"),
            row(Hidden::class.java, "pin, a constructor parameter of ${name(Hidden::class.java)}"),
            row(SetOnly::class.java, "pin, a setter of ${name(SetOnly::class.java)}"),
            row(Built::class.java, "pin, a property of its builder ${name(Built.Builder::class.java)}"),
            row(Bag::class.java, "the entries the @JsonAnySetter of ${name(Bag::class.java)} reads"),
            // A class is named once, at the first path that reaches it: fixing it fixes every other.
            row(Holder::class.java, "knock.pin, a constructor parameter of ${name(Knock::class.java)}"),
            row(Batch::class.java, "knocks[].pin, a constructor parameter of ${name(Knock::class.java)}"),
            row(FieldRead::class.java, "code, a field of ${name(FieldRead::class.java)}"),
            row(Bagged::class.java, "bag, the entries the @JsonAnySetter of ${name(Bag::class.java)} reads"),
        )
    }

    private fun reserve(type: Class<*>) = CommandManifest("Reserve", schema = schemaRef(type.name))

    private fun reserved(type: Class<*>) = EventManifest("Reserved", schema = schemaRef(type.name))

    private fun fragment(command: Class<*>? = null, event: Class<*>? = null) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "stock",
                        state = StateManifest(schemaRef(Account::class.java.name)),
                        commands = listOfNotNull(command).map(::reserve),
                        events = listOfNotNull(event).map(::reserved),
                    ),
                ),
            ),
        ),
    )

    private fun complete(fragment: Manifest): Manifest = SchemaIntrospector(javaClass.classLoader).complete(fragment)

    private fun refusal(fragment: Manifest): String =
        assertThrows<IllegalStateException> { complete(fragment) }.message.orEmpty()

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun `a command whose class reads a value the body a node writes leaves out should fail the generation`(
        name: String,
        type: Class<*>,
        lines: List<String>,
    ) {
        val label = "shop.stock command Reserve (${type.name})"
        refusal(fragment(command = type)).assert().describedAs(name)
            .contains(COMMANDS)
            .contains(lines.map { "$label: $it" })
            .contains(
                "Wow writes a command again from its object on every hop it makes",
                "a val, write-only if it is a secret",
            )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun `an event whose class reads a value Wow's JSON leaves out should fail the generation`(
        name: String,
        type: Class<*>,
        lines: List<String>,
    ) {
        val label = "shop.stock event Reserved (${type.name})"
        refusal(fragment(event = type)).assert().describedAs(name)
            .contains(EVENTS)
            .contains(lines.map { "$label: $it" })
            .contains("The log holds what Wow's JSON writes of an event, and a write-only value is in none of it")
    }

    @Test
    fun `a write-only property should travel on a command and be refused on an event, by the same rule`() {
        complete(fragment(command = Pinned::class.java)).defs.assert().containsKey("shop.stock.Reserve")
        refusal(fragment(event = Pinned::class.java)).assert().contains(
            "shop.stock event Reserved (${Pinned::class.java.name}): pin, a constructor parameter of " +
                Pinned::class.java.name,
        )
    }

    @Test
    fun `what a writer writes whole, what is ignored and what is computed should pass, on a command and an event`() {
        listOf(
            Entries::class.java,
            Coded::class.java,
            Computed::class.java,
        ).forEach { type ->
            complete(fragment(command = type, event = type)).defs.assert().describedAs(type.name)
                .containsKeys("shop.stock.Reserve", "shop.stock.Reserved")
        }
        // Ignored constructor parameters with defaults pass on commands, while on events #9188 refuses them.
        listOf(
            Ignored::class.java,
            Listed::class.java,
        ).forEach { type ->
            complete(fragment(command = type)).defs.assert().describedAs("${type.name} command")
                .containsKey("shop.stock.Reserve")
            UnwrittenReads.problems("x", type, UnwrittenReads.Writer.WOW_JSON, WrittenModels()).assert().isEmpty()
            refusal(fragment(event = type)).assert().describedAs("${type.name} event")
                .contains(
                    "Events whose classes hold a value given at construction or assigned after it that Wow's JSON " +
                        "does not write and read back",
                )
        }
        // Delegated is read whole so UnwrittenReads accepts it, while #7959 refuses it end-to-end on round-tripped payloads.
        UnwrittenReads.problems(
            "x",
            Delegated::class.java,
            UnwrittenReads.Writer.WOW_JSON,
            WrittenModels()
        ).assert().isEmpty()
        refusal(fragment(command = Delegated::class.java, event = Delegated::class.java)).assert()
            .contains("Payloads whose JSON Wow's state/command mappers write cannot be read back")
            .doesNotContain("#7959")
    }

    @Test
    fun `commands unwrapping write-only properties holding unwritten reads are refused at any depth and with prefix or suffix`() {
        val leafJson = CommandBodyJson.text(CmdUnwrapsLeaf("n"))
        leafJson.assert().isEqualTo("""{"note":"n","deep":{"ok":"ok"}}""")
        assertThrows<KotlinInvalidNullException> {
            WowJson.mapper.readValue(leafJson, CmdUnwrapsLeaf::class.java)
        }
        val midJson = CommandBodyJson.text(CmdUnwrapsMid("n"))
        assertThrows<KotlinInvalidNullException> {
            WowJson.mapper.readValue(midJson, CmdUnwrapsMid::class.java)
        }
        val prefixedJson = CommandBodyJson.text(CmdUnwrapsPrefixed("n"))
        prefixedJson.assert().isEqualTo("""{"note":"n","p_deep_s":{"ok":"ok"}}""")
        assertThrows<KotlinInvalidNullException> {
            WowJson.mapper.readValue(prefixedJson, CmdUnwrapsPrefixed::class.java)
        }

        val secretSite = "a constructor parameter of ${DeepSecret::class.java.name}"
        refusal(fragment(command = CmdUnwrapsLeaf::class.java)).assert()
            .contains(COMMANDS, "deep.secret, $secretSite")
        refusal(fragment(command = CmdUnwrapsMid::class.java)).assert()
            .contains(COMMANDS, "deep.secret, $secretSite")
        refusal(fragment(command = CmdUnwrapsPrefixed::class.java)).assert()
            .contains(COMMANDS, "p_deep_s.secret, $secretSite")
        refusal(fragment(command = CmdNestedUnwrapOuter::class.java)).assert()
            .contains(COMMANDS, "deep.secret, $secretSite")
        refusal(fragment(command = CmdNestedUnwrapPrefixedOuter::class.java)).assert()
            .contains(COMMANDS, "i_deep_2.secret, $secretSite")
        refusal(fragment(command = CmdHoldsUnwrapsLeaf::class.java)).assert()
            .contains(COMMANDS, "wrapped.deep.secret, $secretSite")

        // A write-only property inside a prefixed/suffixed @JsonUnwrapped pointing to a fully readable value passes.
        val validJson = CommandBodyJson.text(CmdUnwrapsValidWriteOnly("n"))
        validJson.assert().isEqualTo("""{"note":"n","p_secret_s":{"ok":"ok"}}""")
        val validBack = WowJson.mapper.readValue(validJson, CmdUnwrapsValidWriteOnly::class.java)
        validBack.leaf.secret.ok.assert().isEqualTo("ok")
        complete(fragment(command = CmdUnwrapsValidWriteOnly::class.java)).defs.assert()
            .containsKey("shop.stock.Reserve")

        // A renamed write-only property inside a prefixed/suffixed @JsonUnwrapped is carried by its wire name.
        val renamedJson = CommandBodyJson.text(CmdUnwrapsRenamedWriteOnly("n"))
        renamedJson.assert().isEqualTo("""{"note":"n","p_wire_sec_s":{"ok":"ok"}}""")
        val renamedBack = WowJson.mapper.readValue(renamedJson, CmdUnwrapsRenamedWriteOnly::class.java)
        renamedBack.leaf.secret.ok.assert().isEqualTo("ok")
        UnwrittenReads.problems(
            "c",
            CmdUnwrapsRenamedWriteOnly::class.java,
            UnwrittenReads.Writer.COMMAND_BODY,
            WrittenModels(),
        ).assert().isEmpty()
    }
}
