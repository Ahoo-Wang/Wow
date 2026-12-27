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
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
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
import me.ahoo.wow.manifest.tools.probe.UnprobedClasses
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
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
import tools.jackson.databind.ser.std.ToStringSerializer
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

/**
 * Edge-case verification for unreadable-value refusals and declared-type round-trip probing (#10389):
 * contained scalar/open-union/abstract-container unreadable types, body-var property population, private-constructor
 * synthetic warning vs missing-reader refusal, lossy custom reader/member fidelity, generic/polymorphic WRITE_ONLY
 * commands, property-level `@JsonTypeInfo`/`@JsonSubTypes`, any-getter/setter entries, route requests,
 * `NotImplementedError` readers, and sealed unbuildable subtype diagnostics.
 */
class DeclaredTypeProbeEdgesTest {
    private val stringSchema = """{"type":"string"}"""
    private val objectSchema = """{"type":"object"}"""

    @JsonSerialize(using = ToStringSerializer::class)
    interface ToStringRef

    class ContainedToStringState(val id: String, val refs: List<ToStringRef>)

    sealed interface UntypedSealed {
        data class One(val v: String) : UntypedSealed
    }

    class ContainedUntypedSealedState(val id: String, val items: List<UntypedSealed>)

    abstract class AbstractStringList : AbstractList<String>()

    class ContainedAbstractListState(val id: String, val items: List<AbstractStringList>)

    class NoReaderPriceWriter : ValueSerializer<NoReaderPrice>() {
        override fun serialize(value: NoReaderPrice, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("${value.cents}")
        }
    }

    @JsonSerialize(using = NoReaderPriceWriter::class)
    class NoReaderPrice(val cents: Long)

    class BodyVarLedger(val id: String = "") {
        var price: NoReaderPrice? = null
            private set
    }

    class EmptyAbstractListState(val id: String = "") {
        var tokens: List<DeclaredTypeProbeTest.AbstractToken> = emptyList()
            private set
    }

    class ValidatedSku private constructor(private val raw: String) {
        @JsonValue
        fun wire(): String = raw

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun parse(raw: String): ValidatedSku {
                require(raw.startsWith("SKU-")) { "SKU must start with SKU-" }
                return ValidatedSku(raw)
            }
        }
    }

    class ValidatedSkuState(val id: String, val sku: ValidatedSku)

    class PrivateNoReader private constructor(val cents: Long) {
        @JsonValue
        fun wire(): String = "$cents"
    }

    class PrivateNoReaderState(val id: String, val code: PrivateNoReader)

    class LossyConstWriter : ValueSerializer<LossyConst>() {
        override fun serialize(value: LossyConst, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.raw)
        }
    }

    class LossyConstReader : ValueDeserializer<LossyConst>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): LossyConst {
            p.string
            return LossyConst("CONSTANT")
        }
    }

    @JsonSerialize(using = LossyConstWriter::class)
    @JsonDeserialize(using = LossyConstReader::class)
    data class LossyConst(val raw: String)

    class LossyConstState(val id: String, val value: LossyConst)

    class CustomDropsVarWriter : ValueSerializer<CustomDropsVar>() {
        override fun serialize(value: CustomDropsVar, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeStringProperty("name", value.name)
            gen.writeEndObject()
        }
    }

    class CustomDropsVarReader : ValueDeserializer<CustomDropsVar>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomDropsVar =
            CustomDropsVar(ctxt.readTree(p).path("name").asString(""))
    }

    @JsonSerialize(using = CustomDropsVarWriter::class)
    @JsonDeserialize(using = CustomDropsVarReader::class)
    class CustomDropsVar(val name: String = "n") {
        var dropped: Int = 0
    }

    class CustomDropsVarState(val id: String, val item: CustomDropsVar)

    data class GenericWriteOnlyCommand<T>(
        val id: String,
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val secret: T,
    )

    class GenericWriteOnlyHost(val cmd: GenericWriteOnlyCommand<DeclaredTypeProbeTest.SecretWord>)

    interface PropTypedShape
    data class PropTypedCircle(val r: Int) : PropTypedShape

    class PropTypedOwner(
        val id: String,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @field:JsonSubTypes(JsonSubTypes.Type(PropTypedCircle::class, name = "circle"))
        val shape: PropTypedShape,
    )

    class AnyEntryBrokenState(val id: String = "i") {
        private val extra = linkedMapOf<String, DeclaredTypeProbeTest.ReadBroken>()

        @JsonAnyGetter
        fun extra(): Map<String, DeclaredTypeProbeTest.ReadBroken> = extra

        @JsonAnySetter
        fun put(name: String, value: DeclaredTypeProbeTest.ReadBroken) {
            extra[name] = value
        }
    }

    class AnyEntryUnreadableState(val id: String = "i") {
        private val extra = linkedMapOf<String, ToStringRef>()

        @JsonAnyGetter
        fun extra(): Map<String, ToStringRef> = extra

        @JsonAnySetter
        fun put(name: String, value: ToStringRef) {
            extra[name] = value
        }
    }

    class TodoWriter : ValueSerializer<TodoRead>() {
        override fun serialize(value: TodoRead, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.raw)
        }
    }

    class TodoReader : ValueDeserializer<TodoRead>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): TodoRead = TODO("not implemented")
    }

    @JsonSerialize(using = TodoWriter::class)
    @JsonDeserialize(using = TodoReader::class)
    class TodoRead(val raw: String)

    class TodoReadState(val id: String, val value: TodoRead)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface UnbuiltSealed {
        class Only(val code: UpCode) : UnbuiltSealed
    }

    class UnbuiltSealedState(val id: String, val sealed: UnbuiltSealed)

    class OptionalValLedger(val id: String = "", val min: Int = 100, val price: NoReaderPrice? = null) {
        init {
            require(min >= 100) { "min must be >= 100" }
        }
    }

    class UnbuiltPropOwner(val code: UpCode, val tag: String)

    class EmptyContainersState(val id: String = "") {
        var opt: Optional<DeclaredTypeProbeTest.AbstractToken> = Optional.empty()
            private set
        var ref: AtomicReference<DeclaredTypeProbeTest.AbstractToken> = AtomicReference(null)
            private set
        var byKey: Map<String, DeclaredTypeProbeTest.AbstractToken> = emptyMap()
            private set
        var arr: Array<DeclaredTypeProbeTest.AbstractToken> = emptyArray()
            private set
    }

    class PrivateMismatchWriter : ValueSerializer<PrivateMismatch>() {
        override fun serialize(value: PrivateMismatch, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.raw)
        }
    }

    class PrivateMismatchReader : ValueDeserializer<PrivateMismatch>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PrivateMismatch {
            p.string
            return PrivateMismatch.FIXED
        }
    }

    @JsonSerialize(using = PrivateMismatchWriter::class)
    @JsonDeserialize(using = PrivateMismatchReader::class)
    class PrivateMismatch private constructor(val raw: String) {
        companion object {
            internal val FIXED = PrivateMismatch("FIXED")
        }
    }

    class PrivateMismatchState(val id: String, val item: PrivateMismatch)

    class NullReturningWriter : ValueSerializer<NullReturning>() {
        override fun serialize(value: NullReturning, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.raw)
        }
    }

    class NullReturningReader : ValueDeserializer<NullReturning>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NullReturning? {
            p.string
            return null
        }
    }

    @JsonSerialize(using = NullReturningWriter::class)
    @JsonDeserialize(using = NullReturningReader::class)
    class NullReturning(val raw: String)

    class NullReturningState(val id: String, val value: NullReturning)

    class WrongDecimalReader : ValueDeserializer<Long>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Long = p.valueAsString.toLong()
    }

    class BrokenHexState(
        val id: String,
        @field:JsonFormat(shape = JsonFormat.Shape.STRING, radix = 16)
        @param:JsonDeserialize(using = WrongDecimalReader::class)
        val value: Long,
    )

    class ConstantToken private constructor(val code: String) {
        @JsonValue
        fun wire(): String = code

        companion object {
            @JvmField
            val DEFAULT = ConstantToken("OPEN")

            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(code: String): ConstantToken {
                require(code == "OPEN") { "only OPEN" }
                return DEFAULT
            }
        }
    }

    class ConstantTokenState(val id: String, val token: ConstantToken)

    class JavaProtectedNullState(val id: String, val held: JavaProtectedNull.OnlyProtected)

    class LinkageReader : ValueDeserializer<LinkageBroken>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): LinkageBroken {
            throw LinkageError("missing class")
        }
    }

    @JsonDeserialize(using = LinkageReader::class)
    class LinkageBroken(val id: String = "i")

    private fun requestFragment(type: Class<*>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                routes = listOf(
                    ServiceRouteManifest(
                        name = "send",
                        route = RouteManifest("POST", "/send"),
                        request = Manifest.refSchema(type.name),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `contained scalar, untyped sealed union, and abstract container without readers are refused even when declared`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(ToStringRef::class.java.name to stringSchema))
                .complete(stateFragment(ContainedToStringState::class.java))
        }.message.assert().contains("has no reader for", ToStringRef::class.java.name)

        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(UntypedSealed::class.java.name to objectSchema))
                .complete(stateFragment(ContainedUntypedSealedState::class.java))
        }.message.assert().contains("has no reader for", UntypedSealed::class.java.name)

        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(AbstractStringList::class.java.name to """{"type":"array","items":{"type":"string"}}"""),
            ).complete(stateFragment(ContainedAbstractListState::class.java))
        }.message.assert().contains("has no reader for", AbstractStringList::class.java.name)
    }

    @Test
    fun `declared property on a nullable private-set body var is populated and refused, and empty unbuildable list warns`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(
                    "${BodyVarLedger::class.java.name}#price" to stringSchema,
                    NoReaderPrice::class.java.name to stringSchema,
                ),
            ).complete(stateFragment(BodyVarLedger::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        val warnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${EmptyAbstractListState::class.java.name}#tokens" to """{"type":"array","items":{"type":"string"}}""",
                DeclaredTypeProbeTest.AbstractToken::class.java.name to stringSchema,
            ),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(EmptyAbstractListState::class.java))
        warnings.any { it.contains("${EmptyAbstractListState::class.java.name}#tokens") }.assert().isTrue()
    }

    @Test
    fun `private constructor with validating creator warns instead of false refusal, while missing reader still refuses`() {
        val warnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(ValidatedSku::class.java.name to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(ValidatedSkuState::class.java))
        warnings.assert().hasSize(1)
        warnings.single().assert().contains(ValidatedSku::class.java.name, "SKU must start with SKU-")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(PrivateNoReader::class.java.name to stringSchema))
                .complete(stateFragment(PrivateNoReaderState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")
    }

    @Test
    fun `lossy custom reader returning constant or dropping mutable var is refused, and TODO reader is refused cleanly`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(LossyConst::class.java.name to stringSchema))
                .complete(stateFragment(LossyConstState::class.java))
        }.message.assert().contains("read back a different value than it wrote")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(CustomDropsVar::class.java.name to objectSchema))
                .complete(stateFragment(CustomDropsVarState::class.java))
        }.message.assert().contains("does not preserve mutable member dropped")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(TodoRead::class.java.name to stringSchema))
                .complete(stateFragment(TodoReadState::class.java))
        }.message.assert().contains("NotImplementedError")
    }

    @Test
    fun `generic WRITE_ONLY command and property-level JsonTypeInfo declared interface build cleanly`() {
        val cmdOverrides = mapOf(
            GenericWriteOnlyCommand::class.java.name to objectSchema,
            DeclaredTypeProbeTest.SecretWord::class.java.name to stringSchema,
        )
        SchemaIntrospector(javaClass.classLoader, cmdOverrides)
            .complete(commandFragment(GenericWriteOnlyHost::class.java))
            .defs.assert().isNotEmpty()

        val propTypeWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(PropTypedShape::class.java.name to objectSchema),
            WrittenModels(),
            propTypeWarnings::add,
        ).complete(stateFragment(PropTypedOwner::class.java))
        // The property is written as the subtypes it lists itself, so no schema is written by the interface's override.
        propTypeWarnings.single().assert().contains(PropTypedShape::class.java.name, "never applied in this module")
    }

    @Test
    fun `any-getter entries, route requests, and unbuildable sealed hierarchies are checked`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(DeclaredTypeProbeTest.ReadBroken::class.java.name to stringSchema),
            ).complete(stateFragment(AnyEntryBrokenState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(ToStringRef::class.java.name to stringSchema))
                .complete(eventFragment(AnyEntryUnreadableState::class.java))
        }.message.assert().contains("has no reader for", ToStringRef::class.java.name)

        // Service route payloads (both requests and responses) keep the schemaOverrides escape hatch.
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(DeclaredTypeProbeTest.ReadBroken::class.java.name to stringSchema),
        ).complete(requestFragment(DeclaredTypeProbeTest.ReadBrokenPayload::class.java)).defs.assert().isNotEmpty()

        val sealedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(UnbuiltSealed::class.java.name to objectSchema),
            WrittenModels(),
            sealedWarnings::add,
        ).complete(stateFragment(UnbuiltSealedState::class.java))
        sealedWarnings.assert().hasSize(1)
        sealedWarnings.single().assert().contains(UnbuiltSealed.Only::class.java.name, "code")
    }

    @Test
    fun `nullable ctor val property, null-returning reader, wrong-radix property, static constant, and protected Java no-arg are handled`() {
        assertThrows<IllegalStateException> {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${OptionalValLedger::class.java.name}#price" to stringSchema),
            ).complete(stateFragment(OptionalValLedger::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(NullReturning::class.java.name to stringSchema))
                .complete(stateFragment(NullReturningState::class.java))
        }.message.assert().contains("Wow's JSON read back null for what it wrote of it")

        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf("${BrokenHexState::class.java.name}#value" to stringSchema))
                .complete(stateFragment(BrokenHexState::class.java))
        }.message.assert().contains("read back a different value than it wrote")

        val constantWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(ConstantToken::class.java.name to stringSchema),
            WrittenModels(),
            constantWarnings::add,
        ).complete(stateFragment(ConstantTokenState::class.java))
        constantWarnings.assert().isEmpty()

        val javaWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(JavaProtectedNull.OnlyProtected::class.java.name to stringSchema),
            WrittenModels(),
            javaWarnings::add,
        ).complete(stateFragment(JavaProtectedNullState::class.java))
        javaWarnings.assert().hasSize(1)
        javaWarnings.single().assert().contains(
            JavaProtectedNull.OnlyProtected::class.java.name,
            "NullPointerException",
        )

        UnprobedClasses.reasonOf(StateJson.mapper.constructType(DeclaredTypeProbeTest.StackBroken::class.java))
            .assert().isNotNull().contains("overflowed the stack while writing")
        UnprobedClasses.reasonOf(StateJson.mapper.constructType(DeclaredTypeProbeTest.ReadStackBroken::class.java))
            .assert().isNotNull().contains("overflowed the stack while reading back")
        UnprobedClasses.reasonOf(StateJson.mapper.constructType(LinkageBroken::class.java))
            .assert().isNotNull().contains("LinkageError")
    }

    @Test
    fun `unbuildable owner properties, empty containers, Java final fields, and untrusted mismatches are handled`() {
        val edgeWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${UnbuiltPropOwner::class.java.name}#tag" to stringSchema),
            WrittenModels(),
            edgeWarnings::add,
        ).complete(stateFragment(UnbuiltPropOwner::class.java))
        edgeWarnings.any { it.contains("${UnbuiltPropOwner::class.java.name}#tag") }.assert().isTrue()

        val containerWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${EmptyContainersState::class.java.name}#opt" to stringSchema,
                "${EmptyContainersState::class.java.name}#ref" to stringSchema,
                "${EmptyContainersState::class.java.name}#byKey" to objectSchema,
                "${EmptyContainersState::class.java.name}#arr" to """{"type":"array","items":{"type":"string"}}""",
                DeclaredTypeProbeTest.AbstractToken::class.java.name to stringSchema,
            ),
            WrittenModels(),
            containerWarnings::add,
        ).complete(stateFragment(EmptyContainersState::class.java))
        containerWarnings.any { it.contains("#opt") }.assert().isTrue()
        containerWarnings.any { it.contains("#ref") }.assert().isTrue()
        containerWarnings.any { it.contains("#byKey") }.assert().isTrue()
        containerWarnings.any { it.contains("#arr") }.assert().isTrue()

        val javaPropWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${JavaProtectedNull.FinalFieldHolder::class.java.name}#tag" to stringSchema),
            WrittenModels(),
            javaPropWarnings::add,
        ).complete(stateFragment(JavaProtectedNull.FinalFieldHolder::class.java))
        javaPropWarnings.assert().isEmpty()

        val mismatchWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(PrivateMismatch::class.java.name to stringSchema),
            WrittenModels(),
            mismatchWarnings::add,
        ).complete(stateFragment(PrivateMismatchState::class.java))
        mismatchWarnings.assert().hasSize(1)
        mismatchWarnings.single().assert().contains(PrivateMismatch::class.java.name, "synthetic sample")
    }
}
