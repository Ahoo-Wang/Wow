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
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.commandFragment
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
import tools.jackson.databind.util.StdConverter
import java.math.BigDecimal
import java.time.LocalDate
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end behavioral tests through [SchemaIntrospector.complete] for nested absent wrappers,
 * preserved constructor vars, stamped/nested member fidelity, mixed sensitivity, and custom converter delegates (#10389).
 */
class DeclaredTypeProbeWrapperAndFidelityTest {
    private val stringSchema = """{"type":"string"}"""

    class EqualPair(val a: Int, val b: Int) {
        init {
            require(a == b) { "a != b" }
        }
    }

    class NestedAbsentOptWriter : ValueSerializer<Optional<Optional<String>>>() {
        override fun serialize(value: Optional<Optional<String>>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.flatMap { it }.orElse(""))
        }
    }

    class NestedAbsentOptReader : ValueDeserializer<Optional<Optional<String>>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Optional<Optional<String>> {
            p.string
            return Optional.of(Optional.empty())
        }
    }

    class NestedAbsentOptState(
        val id: String,
        @field:JsonSerialize(using = NestedAbsentOptWriter::class)
        @param:JsonDeserialize(using = NestedAbsentOptReader::class)
        val nested: Optional<Optional<String>>,
    )

    class AtomicAbsentOptWriter : ValueSerializer<AtomicReference<Optional<String>>>() {
        override fun serialize(
            value: AtomicReference<Optional<String>>,
            gen: JsonGenerator,
            ctxt: SerializationContext,
        ) {
            gen.writeString(value.get()?.orElse("") ?: "")
        }
    }

    class AtomicAbsentOptReader : ValueDeserializer<AtomicReference<Optional<String>>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): AtomicReference<Optional<String>> {
            p.string
            return AtomicReference(Optional.empty())
        }
    }

    class AtomicAbsentOptState(
        val id: String,
        @field:JsonSerialize(using = AtomicAbsentOptWriter::class)
        @param:JsonDeserialize(using = AtomicAbsentOptReader::class)
        val ref: AtomicReference<Optional<String>>,
    )

    @JvmInline
    value class InlineAbsentOpt(val inner: Optional<String>)

    class InlineAbsentOptWriter : ValueSerializer<InlineAbsentOpt>() {
        override fun serialize(value: InlineAbsentOpt, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.inner.orElse(""))
        }
    }

    class InlineAbsentOptReader : ValueDeserializer<InlineAbsentOpt>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): InlineAbsentOpt {
            p.string
            return InlineAbsentOpt(Optional.empty())
        }
    }

    class InlineAbsentOptState(
        val id: String,
        @field:JsonSerialize(using = InlineAbsentOptWriter::class)
        @field:JsonDeserialize(using = InlineAbsentOptReader::class)
        val code: InlineAbsentOpt,
    )

    class PreservedCtorVar(val id: String, var note: String) {
        @JsonValue
        fun wire(): String = "$id:$note"

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): PreservedCtorVar {
                val (a, b) = raw.split(':')
                return PreservedCtorVar(a, b)
            }
        }
    }

    class PreservedCtorVarState(val id: String, val item: PreservedCtorVar)

    data class NestedBox(val x: String)

    class MutableNestedLossy(val id: String) {
        var box: NestedBox = NestedBox("a")

        @JsonValue
        fun wire(): String = id

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): MutableNestedLossy = MutableNestedLossy(raw)
        }
    }

    class MutableNestedLossyState(val id: String, val item: MutableNestedLossy)

    class StampedLossy(val a: String, val b: String) {
        val stamp: Int = next++

        @JsonValue
        fun wire(): String = a

        companion object {
            private var next: Int = 0

            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): StampedLossy = StampedLossy(raw, "fixed")
        }
    }

    class StampedLossyState(val id: String, val item: StampedLossy)

    class DecimalFixed(val amount: BigDecimal) {
        @JsonValue
        fun wire(): String = amount.toPlainString()

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(@Suppress("UNUSED_PARAMETER") raw: String): DecimalFixed = DecimalFixed(BigDecimal("999.0"))
        }
    }

    class DecimalFixedState(val id: String, val item: DecimalFixed)

    class MixedSensitivityProp(val a: String, val pair: EqualPair)

    class MixedSensitivityWriter : ValueSerializer<MixedSensitivityProp>() {
        override fun serialize(value: MixedSensitivityProp, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("${value.a}:${value.pair.a.coerceAtLeast(100)}")
        }
    }

    class MixedSensitivityReader : ValueDeserializer<MixedSensitivityProp>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): MixedSensitivityProp {
            val (a, n) = p.string.split(':')
            val v = n.toInt()
            return MixedSensitivityProp(a, EqualPair(v, v))
        }
    }

    class MixedSensitivityState(
        val id: String,
        @field:JsonSerialize(using = MixedSensitivityWriter::class)
        @param:JsonDeserialize(using = MixedSensitivityReader::class)
        val prop: MixedSensitivityProp,
    )

    @JsonSerialize(using = CustomDelegateBoxWriter::class)
    @JsonDeserialize(using = CustomDelegateBoxReader::class)
    data class CustomDelegateBox(val raw: String)

    class CustomDelegateBoxWriter : ValueSerializer<CustomDelegateBox>() {
        override fun serialize(value: CustomDelegateBox, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.raw)
        }
    }

    class CustomDelegateBoxReader : ValueDeserializer<CustomDelegateBox>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomDelegateBox {
            val raw = p.string
            if (!raw.startsWith("D-")) {
                ctxt.reportInputMismatch<CustomDelegateBox>(CustomDelegateBox::class.java, "need D- in %s", raw)
            }
            return CustomDelegateBox(raw)
        }
    }

    class IdentityBoxConverter : StdConverter<CustomDelegateBox, CustomDelegateBox>() {
        override fun convert(value: CustomDelegateBox): CustomDelegateBox = value
    }

    class CustomDelegateConverterState(
        val id: String,
        @param:JsonDeserialize(converter = IdentityBoxConverter::class)
        val box: CustomDelegateBox,
    )

    class SealedContactUncheckedReader : ValueDeserializer<SealedContactUnchecked>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): SealedContactUnchecked {
            val raw = p.string
            require('@' in raw) { "need @" }
            return SealedContactUnchecked.Email(raw)
        }
    }

    class SealedContactUncheckedWriter : ValueSerializer<SealedContactUnchecked>() {
        override fun serialize(value: SealedContactUnchecked, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString((value as SealedContactUnchecked.Email).address)
        }
    }

    @JsonSerialize(using = SealedContactUncheckedWriter::class)
    @JsonDeserialize(using = SealedContactUncheckedReader::class)
    sealed interface SealedContactUnchecked {
        @JsonDeserialize(using = ValueDeserializer.None::class)
        data class Email(val address: String) : SealedContactUnchecked
    }

    class SealedContactUncheckedState(val id: String, val contact: SealedContactUnchecked)

    @Test
    fun `nested absent wrappers nested mutable loss stamped loss and fixed decimals refuse`() {
        assertThrows<IllegalStateException>("NestedAbsentOptState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${NestedAbsentOptState::class.java.name}#nested" to stringSchema),
            ).complete(stateFragment(NestedAbsentOptState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("AtomicAbsentOptState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${AtomicAbsentOptState::class.java.name}#ref" to stringSchema),
            ).complete(stateFragment(AtomicAbsentOptState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("InlineAbsentOptState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${InlineAbsentOptState::class.java.name}#code" to stringSchema),
            ).complete(stateFragment(InlineAbsentOptState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("MutableNestedLossyState") {
            SchemaIntrospector(javaClass.classLoader, mapOf(MutableNestedLossy::class.java.name to stringSchema))
                .complete(stateFragment(MutableNestedLossyState::class.java))
        }.message.assert().contains("does not preserve mutable member box.x")

        assertThrows<IllegalStateException>("StampedLossyState") {
            SchemaIntrospector(javaClass.classLoader, mapOf(StampedLossy::class.java.name to stringSchema))
                .complete(stateFragment(StampedLossyState::class.java))
        }.message.assert().contains("does not preserve member b")

        assertThrows<IllegalStateException>("DecimalFixedState") {
            SchemaIntrospector(javaClass.classLoader, mapOf(DecimalFixed::class.java.name to stringSchema))
                .complete(stateFragment(DecimalFixedState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")
    }

    @Test
    fun `preserved ctor vars pass while mixed sensitivity custom converter delegates and unchecked sealed base readers warn`() {
        val preservedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(PreservedCtorVar::class.java.name to stringSchema),
            WrittenModels(),
            preservedWarnings::add,
        ).complete(stateFragment(PreservedCtorVarState::class.java))
        preservedWarnings.assert().isEmpty()

        val mixedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${MixedSensitivityState::class.java.name}#prop" to stringSchema),
            WrittenModels(),
            mixedWarnings::add,
        ).complete(stateFragment(MixedSensitivityState::class.java))
        mixedWarnings.any { "prop" in it }.assert().isTrue()

        val delegateWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${CustomDelegateConverterState::class.java.name}#box" to stringSchema,
                CustomDelegateBox::class.java.name to stringSchema,
            ),
            WrittenModels(),
            delegateWarnings::add,
        ).complete(stateFragment(CustomDelegateConverterState::class.java))
        delegateWarnings.any { "box" in it }.assert().isTrue()

        val sealedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(SealedContactUnchecked::class.java.name to stringSchema),
            WrittenModels(),
            sealedWarnings::add,
        ).complete(stateFragment(SealedContactUncheckedState::class.java))
        sealedWarnings.any { SealedContactUnchecked::class.java.name in it }.assert().isTrue()
    }

    enum class TwoFlag { ON, OFF }

    class TwoFlagArrayWriter : ValueSerializer<Array<TwoFlag>>() {
        override fun serialize(value: Array<TwoFlag>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.joinToString(",") { it.name })
        }
    }

    class TwoFlagArrayReader : ValueDeserializer<Array<TwoFlag>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Array<TwoFlag> =
            p.string.split(',').map(TwoFlag::valueOf).toTypedArray()
    }

    class TwoFlagAtomicWriter : ValueSerializer<AtomicReference<TwoFlag>>() {
        override fun serialize(value: AtomicReference<TwoFlag>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.get().name)
        }
    }

    class TwoFlagAtomicReader : ValueDeserializer<AtomicReference<TwoFlag>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): AtomicReference<TwoFlag> =
            AtomicReference(TwoFlag.valueOf(p.string))
    }

    class TwoFlagMapWriter : ValueSerializer<Map<String, TwoFlag>>() {
        override fun serialize(value: Map<String, TwoFlag>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.entries.joinToString(",") { "${it.key}=${it.value.name}" })
        }
    }

    class TwoFlagMapReader : ValueDeserializer<Map<String, TwoFlag>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Map<String, TwoFlag> =
            p.string.split(',').associate { entry ->
                val (k, v) = entry.split('=')
                k to TwoFlag.valueOf(v)
            }
    }

    class TwoFlagIterWriter : ValueSerializer<Iterable<TwoFlag>>() {
        override fun serialize(value: Iterable<TwoFlag>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.joinToString(",") { it.name })
        }
    }

    class TwoFlagIterReader : ValueDeserializer<Iterable<TwoFlag>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Iterable<TwoFlag> =
            p.string.split(',').map(TwoFlag::valueOf)
    }

    class DiscreteContainerState(
        val id: String,
        @field:JsonSerialize(using = TwoFlagArrayWriter::class)
        @param:JsonDeserialize(using = TwoFlagArrayReader::class)
        val arr: Array<TwoFlag>,
        @field:JsonSerialize(using = TwoFlagAtomicWriter::class)
        @param:JsonDeserialize(using = TwoFlagAtomicReader::class)
        val ref: AtomicReference<TwoFlag>,
        @field:JsonSerialize(using = TwoFlagMapWriter::class)
        @param:JsonDeserialize(using = TwoFlagMapReader::class)
        val map: Map<String, TwoFlag>,
        @field:JsonSerialize(using = TwoFlagIterWriter::class)
        @param:JsonDeserialize(using = TwoFlagIterReader::class)
        val iter: Iterable<TwoFlag>,
    )

    class PreservedCommand(val id: String, val item: PreservedCtorVar)

    class LossyCommand(val id: String, val item: DecimalFixed)

    class DeclaredLocalDateState(val id: String, val day: LocalDate)

    class FieldAnySetterState(val id: String) {
        @field:JsonAnySetter
        private val extras: MutableMap<String, PreservedCtorVar> = linkedMapOf()

        @JsonAnyGetter
        fun extrasMap(): Map<String, PreservedCtorVar> = extras
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
    @JsonSubTypes(JsonSubTypes.Type(AnyUnion.Wrapped::class, name = "w"))
    sealed interface AnyUnion {
        data class Wrapped(val item: PreservedCtorVar) : AnyUnion
    }

    class UnionAnySetterState(val id: String) {
        private val extras: MutableMap<String, AnyUnion> = linkedMapOf()

        @JsonAnySetter
        fun putExtra(key: String, value: AnyUnion) {
            extras[key] = value
        }

        @JsonAnyGetter
        fun extrasMap(): Map<String, AnyUnion> = extras
    }

    class NoOpSetterValue(val id: String) {
        var fixed: String = "fixed"
            set(@Suppress("UNUSED_PARAMETER") value) = Unit

        @JsonValue
        fun wire(): String = id

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): NoOpSetterValue = NoOpSetterValue(raw)
        }
    }

    class NoOpSetterState(val id: String, val item: NoOpSetterValue)

    class ContainerMembersValue(
        val opt: Optional<String>,
        val ref: AtomicReference<String>,
        val arr: Array<String>,
    ) {
        var extraTags: List<String> = emptyList()
        var extraOpt: Optional<String> = Optional.empty()

        @JsonValue
        fun wire(): String = listOf(
            opt.orElse(""),
            ref.get().orEmpty(),
            arr.joinToString(";"),
            extraTags.joinToString(";"),
            extraOpt.orElse(""),
        ).joinToString("|")

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): ContainerMembersValue {
                val parts = raw.split('|')
                val optVal = parts[0].takeIf { it.isNotEmpty() }
                val refVal = parts[1]
                val arrVal = if (parts[2].isEmpty()) emptyArray() else parts[2].split(';').toTypedArray()
                return ContainerMembersValue(Optional.ofNullable(optVal), AtomicReference(refVal), arrVal).apply {
                    extraTags = if (parts[3].isEmpty()) emptyList() else parts[3].split(';')
                    extraOpt = Optional.ofNullable(parts[4].takeIf { it.isNotEmpty() })
                }
            }
        }
    }

    class ContainerMembersState(val id: String, val item: ContainerMembersValue)

    @JsonIgnoreProperties("hidden")
    class IgnoredMutableState(val id: String) {
        var hidden: String = ""
    }

    @Test
    fun `commands discrete containers field any-setters declared platform types and no-op setters pass`() {
        val warnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${DiscreteContainerState::class.java.name}#arr" to stringSchema,
                "${DiscreteContainerState::class.java.name}#ref" to stringSchema,
                "${DiscreteContainerState::class.java.name}#map" to stringSchema,
                "${DiscreteContainerState::class.java.name}#iter" to stringSchema,
            ),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(DiscreteContainerState::class.java))
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(PreservedCtorVar::class.java.name to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(commandFragment(PreservedCommand::class.java))
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(LocalDate::class.java.name to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(DeclaredLocalDateState::class.java))
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(PreservedCtorVar::class.java.name to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(FieldAnySetterState::class.java))
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(PreservedCtorVar::class.java.name to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(UnionAnySetterState::class.java))
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(NoOpSetterValue::class.java.name to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(NoOpSetterState::class.java))
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(ContainerMembersValue::class.java.name to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(ContainerMembersState::class.java))
        warnings.assert().isEmpty()
    }

    @Test
    fun `lossy commands and class-ignored mutable members refuse`() {
        assertThrows<IllegalStateException>("LossyCommand") {
            SchemaIntrospector(javaClass.classLoader, mapOf(DecimalFixed::class.java.name to stringSchema))
                .complete(commandFragment(LossyCommand::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("IgnoredMutableState") {
            SchemaIntrospector(javaClass.classLoader)
                .complete(stateFragment(IgnoredMutableState::class.java))
        }.message.assert().contains("hidden")
    }
}
