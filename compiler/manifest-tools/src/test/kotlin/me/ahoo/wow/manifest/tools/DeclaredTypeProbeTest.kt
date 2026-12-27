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
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.commandFragment
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.eventFragment
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

/**
 * Round-trip probe behavior for types and properties declared in `wow { schemaOverrides }` (#10389): write failures,
 * read failures, stack overflows, uninstantiable warnings (empty enum, abstract class, throwing constructor),
 * command `WRITE_ONLY` properties, optional-default fallback, and write-only route response exemption.
 */
class DeclaredTypeProbeTest {
    private val stringSchema = """{"type":"string"}"""
    private val objectSchema = """{"type":"object"}"""

    class ThrowingWriter : ValueSerializer<WriteBroken>() {
        override fun serialize(value: WriteBroken, gen: JsonGenerator, ctxt: SerializationContext) {
            throw IllegalStateException("broken serializer")
        }
    }

    class PassReader : ValueDeserializer<WriteBroken>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WriteBroken = WriteBroken(p.intValue)
    }

    @JsonSerialize(using = ThrowingWriter::class)
    @JsonDeserialize(using = PassReader::class)
    class WriteBroken(val count: Int)

    class WriteBrokenState(val id: String, val value: WriteBroken)

    class OverflowWriter : ValueSerializer<StackBroken>() {
        override fun serialize(value: StackBroken, gen: JsonGenerator, ctxt: SerializationContext) {
            throw StackOverflowError("write cycle")
        }
    }

    class StackBrokenReader : ValueDeserializer<StackBroken>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): StackBroken = StackBroken(p.string)
    }

    @JsonSerialize(using = OverflowWriter::class)
    @JsonDeserialize(using = StackBrokenReader::class)
    class StackBroken(val text: String)

    class StackBrokenState(val id: String, val value: StackBroken)

    class ReadOverflowWriter : ValueSerializer<ReadStackBroken>() {
        override fun serialize(value: ReadStackBroken, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.text)
        }
    }

    class ReadOverflowReader : ValueDeserializer<ReadStackBroken>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): ReadStackBroken {
            throw StackOverflowError("read cycle")
        }
    }

    @JsonSerialize(using = ReadOverflowWriter::class)
    @JsonDeserialize(using = ReadOverflowReader::class)
    class ReadStackBroken(val text: String)

    class ReadStackBrokenState(val id: String, val value: ReadStackBroken)

    class ThrowingReader : ValueDeserializer<ReadBroken>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): ReadBroken {
            throw IllegalArgumentException("broken reader")
        }
    }

    class GoodWriter : ValueSerializer<ReadBroken>() {
        override fun serialize(value: ReadBroken, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNumber(value.count)
        }
    }

    @JsonSerialize(using = GoodWriter::class)
    @JsonDeserialize(using = ThrowingReader::class)
    class ReadBroken(val count: Int)

    class ReadBrokenPayload(val id: String, val value: ReadBroken)

    class EmptyEnumWriter : ValueSerializer<EmptyKind>() {
        override fun serialize(value: EmptyKind, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.name)
        }
    }

    class EmptyEnumReader : ValueDeserializer<EmptyKind>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): EmptyKind {
            error("no constants")
        }
    }

    @JsonSerialize(using = EmptyEnumWriter::class)
    @JsonDeserialize(using = EmptyEnumReader::class)
    enum class EmptyKind

    class EmptyKindState(val id: String, val kind: EmptyKind)

    class AbstractWriter : ValueSerializer<AbstractToken>() {
        override fun serialize(value: AbstractToken, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.raw)
        }
    }

    class AbstractReader : ValueDeserializer<AbstractToken>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): AbstractToken {
            error("abstract")
        }
    }

    @JsonSerialize(using = AbstractWriter::class)
    @JsonDeserialize(using = AbstractReader::class)
    abstract class AbstractToken(val raw: String)

    class AbstractTokenState(val id: String, val token: AbstractToken)

    data class SecretWord(val raw: String) {
        @JsonValue
        fun wire(): String = raw

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): SecretWord = SecretWord(raw)
        }
    }

    class WriteOnlySecretCommand(
        val id: String,
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val secret: SecretWord,
    )

    data class GuardedDefault(val id: String, val min: Int = 10) {
        init {
            require(min >= 10) { "min must be at least 10" }
        }
    }

    class GuardedDefaultState(val id: String, val cfg: GuardedDefault)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface ProbeLeaf {
        data class Text(val value: String) : ProbeLeaf
    }

    class RichDeclared(
        val opt: Optional<String>,
        val ref: AtomicReference<String>,
        val arr: Array<String>,
        val emptyArr: Array<AbstractToken>,
        val list: List<String>,
        val map: Map<String, String>,
        val leaf: ProbeLeaf,
    )

    class RichDeclaredState(val id: String, val rich: RichDeclared, val leaf: ProbeLeaf)

    class NoReaderInterfaceWriter : ValueSerializer<NoReaderInterface>() {
        override fun serialize(value: NoReaderInterface, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("ok")
        }
    }

    @JsonSerialize(using = NoReaderInterfaceWriter::class)
    interface NoReaderInterface

    class NoReaderListState(val id: String, val items: List<NoReaderInterface>)

    private fun responseFragment(type: Class<*>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                routes = listOf(
                    ServiceRouteManifest(
                        name = "view",
                        route = RouteManifest("GET", "/view"),
                        response = Manifest.refSchema(type.name),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `refuses declared types whose serializer fails or overflows the stack on write or read`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(WriteBroken::class.java.name to stringSchema))
                .complete(stateFragment(WriteBrokenState::class.java))
        }.message.assert().contains(
            "Declared types whose JSON Wow's JSON cannot write and read back",
            "Wow's JSON could not write an instance of it",
            "broken serializer",
        )

        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(StackBroken::class.java.name to stringSchema))
                .complete(stateFragment(StackBrokenState::class.java))
        }.message.assert().contains(
            "Declared types whose JSON Wow's JSON cannot write and read back",
            "overflowed the stack while writing",
        )

        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(ReadStackBroken::class.java.name to stringSchema))
                .complete(stateFragment(ReadStackBrokenState::class.java))
        }.message.assert().contains(
            "Declared types whose JSON Wow's JSON cannot write and read back",
            "overflowed the stack while reading back",
        )
    }

    @Test
    fun `refuses broken declared reader on state, event, and command, while exempting write-only route responses`() {
        val overrides = mapOf(ReadBroken::class.java.name to stringSchema)
        listOf(
            "state" to stateFragment(ReadBrokenPayload::class.java),
            "event" to eventFragment(ReadBrokenPayload::class.java),
            "command" to commandFragment(ReadBrokenPayload::class.java),
        ).forEach { (kind, fragment) ->
            assertThrows<IllegalStateException>(kind) {
                SchemaIntrospector(javaClass.classLoader, overrides).complete(fragment)
            }.message.assert().describedAs(kind).contains(
                "Declared types whose JSON Wow's JSON cannot write and read back",
                "Wow's JSON could not read back what it wrote of it",
                "broken reader",
            )
        }
        SchemaIntrospector(javaClass.classLoader, overrides)
            .complete(responseFragment(ReadBrokenPayload::class.java))
            .defs.assert().isNotEmpty()
    }

    @Test
    fun `warns once when a declared empty enum or abstract class cannot be instantiated for round-trip probing`() {
        val enumWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(EmptyKind::class.java.name to stringSchema),
            WrittenModels(),
            enumWarnings::add,
        ).complete(stateFragment(EmptyKindState::class.java))
        enumWarnings.assert().hasSize(1)
        enumWarnings.single().assert().contains(EmptyKind::class.java.name, "it has no constants")

        val abstractWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(AbstractToken::class.java.name to stringSchema),
            WrittenModels(),
            abstractWarnings::add,
        ).complete(stateFragment(AbstractTokenState::class.java))
        abstractWarnings.assert().hasSize(1)
        abstractWarnings.single().assert().contains(AbstractToken::class.java.name, "it is an abstract class")
    }

    @Test
    fun `command WRITE_ONLY declared property and guarded optional default both round-trip cleanly`() {
        val commandOverrides = mapOf(
            "${WriteOnlySecretCommand::class.java.name}#secret" to stringSchema,
            SecretWord::class.java.name to stringSchema,
        )
        SchemaIntrospector(javaClass.classLoader, commandOverrides)
            .complete(commandFragment(WriteOnlySecretCommand::class.java))
            .defs.assert().isNotEmpty()

        val defaultWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(GuardedDefault::class.java.name to objectSchema),
            WrittenModels(),
            defaultWarnings::add,
        ).complete(stateFragment(GuardedDefaultState::class.java))
        defaultWarnings.assert().isEmpty()
    }

    @Test
    fun `declared types holding containers, references, and polymorphic subtypes probe cleanly and unreadable list elements are refused`() {
        val warnings = mutableListOf<String>()
        val richOverrides = mapOf(
            RichDeclared::class.java.name to objectSchema,
            ProbeLeaf.Text::class.java.name to objectSchema,
            AbstractToken::class.java.name to stringSchema,
        )
        SchemaIntrospector(
            javaClass.classLoader,
            richOverrides,
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(RichDeclaredState::class.java))
        warnings.assert().hasSize(2)
        warnings.first().assert().contains(AbstractToken::class.java.name, "it is an abstract class")
        // Read back inside a value that is declared too, whose schema stands for all it holds: its own is not applied.
        warnings.last().assert().contains(AbstractToken::class.java.name, "never applied in this module")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(NoReaderInterface::class.java.name to stringSchema),
            ).complete(stateFragment(NoReaderListState::class.java))
        }.message.assert().contains(
            "Payloads whose classes read a value Wow's JSON has no reader for",
            NoReaderInterface::class.java.name,
        )
    }
}
