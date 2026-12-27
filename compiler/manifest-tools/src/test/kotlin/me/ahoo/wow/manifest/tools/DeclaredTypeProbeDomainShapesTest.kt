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
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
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
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end behavioral tests through [SchemaIntrospector.complete] covering Java classes, container/reference
 * leaf preservation, discrete identities, converter mismatches, and polymorphic/any-setter domain shapes (#10389).
 */
class DeclaredTypeProbeDomainShapesTest {
    private val stringSchema = """{"type":"string"}"""

    // --- 1. Java class codecs (country retry, static constant, private changed, invariant range, canonical, ignored param, typed enum) ---
    class JavaShapesPassState(
        val id: String,
        val country: JavaDeclaredRecord.JavaCountryCode,
        val status: JavaDeclaredRecord.JavaConstantStatus,
        val canonical: JavaDeclaredRecord.JavaCanonicalString,
        val ignored: JavaDeclaredRecord.JavaIgnoredParam,
    )

    class JavaPrivateChangedState(val id: String, val item: JavaDeclaredRecord.JavaPrivateChanged)

    class JavaInvariantRangeState(val id: String, val range: JavaDeclaredRecord.JavaInvariantRange)

    @Test
    fun `java declared classes retry country codes accept static constants and canonical codecs and warn on private or invariant changes`() {
        val passWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                JavaDeclaredRecord.JavaCountryCode::class.java.name to stringSchema,
                JavaDeclaredRecord.JavaConstantStatus::class.java.name to stringSchema,
                JavaDeclaredRecord.JavaCanonicalString::class.java.name to stringSchema,
                JavaDeclaredRecord.JavaIgnoredParam::class.java.name to stringSchema,
            ),
            WrittenModels(),
            passWarnings::add,
        ).complete(stateFragment(JavaShapesPassState::class.java))
        passWarnings.assert().isEmpty()

        val privateWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(JavaDeclaredRecord.JavaPrivateChanged::class.java.name to stringSchema),
            WrittenModels(),
            privateWarnings::add,
        ).complete(stateFragment(JavaPrivateChangedState::class.java))
        privateWarnings.any { JavaDeclaredRecord.JavaPrivateChanged::class.java.name in it }.assert().isTrue()

        val rangeWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(JavaDeclaredRecord.JavaInvariantRange::class.java.name to stringSchema),
            WrittenModels(),
            rangeWarnings::add,
        ).complete(stateFragment(JavaInvariantRangeState::class.java))
        rangeWarnings.any { JavaDeclaredRecord.JavaInvariantRange::class.java.name in it }.assert().isTrue()

        assertThrows<IllegalStateException>("JavaTypedEnumHolder") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${JavaDeclaredRecord.JavaTypedEnumHolder::class.java.name}#severity" to stringSchema),
            ).complete(stateFragment(JavaDeclaredRecord.JavaTypedEnumHolder::class.java))
        }.message.assert().contains("enum constant HIGH")
    }

    // --- 2. Container & reference variants of enum/sealed properties ---
    class LevelContainerState(
        val id: String,
        @field:JsonSerialize(contentUsing = JavaDeclaredRecord.LevelWriter::class)
        @param:JsonDeserialize(contentUsing = JavaDeclaredRecord.BrokenLevelReader::class)
        val opt: Optional<JavaDeclaredRecord.Level>,
    )

    class LevelAtomicState(
        val id: String,
        @field:JsonSerialize(contentUsing = JavaDeclaredRecord.LevelWriter::class)
        @param:JsonDeserialize(contentUsing = JavaDeclaredRecord.BrokenLevelReader::class)
        val ref: AtomicReference<JavaDeclaredRecord.Level>,
    )

    class LevelArrayState(
        val id: String,
        @field:JsonSerialize(contentUsing = JavaDeclaredRecord.LevelWriter::class)
        @param:JsonDeserialize(contentUsing = JavaDeclaredRecord.BrokenLevelReader::class)
        val items: Array<JavaDeclaredRecord.Level>,
    )

    class LevelMapState(
        val id: String,
        @field:JsonSerialize(contentUsing = JavaDeclaredRecord.LevelWriter::class)
        @param:JsonDeserialize(contentUsing = JavaDeclaredRecord.BrokenLevelReader::class)
        val map: Map<String, JavaDeclaredRecord.Level>,
    )

    class LevelIterableState(
        val id: String,
        @field:JsonSerialize(contentUsing = JavaDeclaredRecord.LevelWriter::class)
        @param:JsonDeserialize(contentUsing = JavaDeclaredRecord.BrokenLevelReader::class)
        val iter: Iterable<JavaDeclaredRecord.Level>,
    )

    @Test
    fun `container and reference properties probe every enum constant inside Optional AtomicReference Array Map and Iterable`() {
        assertThrows<IllegalStateException>("Optional<Level>") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${LevelContainerState::class.java.name}#opt" to stringSchema),
            ).complete(stateFragment(LevelContainerState::class.java))
        }.message.assert().contains("enum constant HIGH")

        assertThrows<IllegalStateException>("AtomicReference<Level>") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${LevelAtomicState::class.java.name}#ref" to stringSchema),
            ).complete(stateFragment(LevelAtomicState::class.java))
        }.message.assert().contains("enum constant HIGH")

        assertThrows<IllegalStateException>("Array<Level>") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${LevelArrayState::class.java.name}#items" to """{"type":"array","items":{"type":"string"}}"""),
            ).complete(stateFragment(LevelArrayState::class.java))
        }.message.assert().contains("enum constant HIGH")

        assertThrows<IllegalStateException>("Map<String, Level>") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(
                    "${LevelMapState::class.java.name}#map" to
                        """{"type":"object","additionalProperties":{"type":"string"}}""",
                ),
            ).complete(stateFragment(LevelMapState::class.java))
        }.message.assert().contains("enum constant HIGH")

        assertThrows<IllegalStateException>("Iterable<Level>") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(
                    "${LevelIterableState::class.java.name}#iter" to
                        """{"type":"array","items":{"type":"string"}}""",
                ),
            ).complete(stateFragment(LevelIterableState::class.java))
        }.message.assert().contains("enum constant LOW")
    }

    // --- 3. Leaf-variant preservation through Optional, AtomicReference, Array, Map (keys & values), and BigDecimal ---
    class LossyOptionalHolder(val code: String, val note: Optional<String>) {
        @JsonValue
        fun wire(): String = code

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): LossyOptionalHolder = LossyOptionalHolder(raw, Optional.of("fixed"))
        }
    }

    class LossyAtomicHolder(val code: String, val ref: AtomicReference<String>) {
        @JsonValue
        fun wire(): String = code

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): LossyAtomicHolder = LossyAtomicHolder(raw, AtomicReference("fixed"))
        }
    }

    class LossyArrayHolder(val code: String, val tags: Array<String>) {
        @JsonValue
        fun wire(): String = code

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): LossyArrayHolder = LossyArrayHolder(raw, arrayOf("fixed"))
        }
    }

    class LossyMapKeyHolder(val entries: Map<String, Int>) {
        @JsonValue
        fun wire(): String = entries.values.firstOrNull()?.toString() ?: "0"

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): LossyMapKeyHolder = LossyMapKeyHolder(mapOf("fixed" to raw.toInt()))
        }
    }

    class LossyMapValueHolder(val entries: Map<String, Int>) {
        @JsonValue
        fun wire(): String = entries.keys.firstOrNull() ?: ""

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): LossyMapValueHolder = LossyMapValueHolder(mapOf(raw to 0))
        }
    }

    class DecimalCanonical(val amount: BigDecimal) {
        @JsonValue
        fun wire(): String = amount.stripTrailingZeros().toPlainString()

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): DecimalCanonical = DecimalCanonical(BigDecimal(raw))
        }
    }

    class LossyOptionalState(val id: String, val item: LossyOptionalHolder)
    class LossyAtomicState(val id: String, val item: LossyAtomicHolder)
    class LossyArrayState(val id: String, val item: LossyArrayHolder)
    class LossyMapKeyState(val id: String, val item: LossyMapKeyHolder)
    class LossyMapValueState(val id: String, val item: LossyMapValueHolder)
    class DecimalCanonicalState(val id: String, val item: DecimalCanonical)

    @Test
    fun `leaf fidelity catches dropped leaves inside Optional AtomicReference Array and Map keys or values while accepting canonical BigDecimal`() {
        assertThrows<IllegalStateException>("LossyOptionalHolder") {
            SchemaIntrospector(javaClass.classLoader, mapOf(LossyOptionalHolder::class.java.name to stringSchema))
                .complete(stateFragment(LossyOptionalState::class.java))
        }.message.assert().contains("does not preserve member note")

        assertThrows<IllegalStateException>("LossyAtomicHolder") {
            SchemaIntrospector(javaClass.classLoader, mapOf(LossyAtomicHolder::class.java.name to stringSchema))
                .complete(stateFragment(LossyAtomicState::class.java))
        }.message.assert().contains("does not preserve member ref")

        assertThrows<IllegalStateException>("LossyArrayHolder") {
            SchemaIntrospector(javaClass.classLoader, mapOf(LossyArrayHolder::class.java.name to stringSchema))
                .complete(stateFragment(LossyArrayState::class.java))
        }.message.assert().contains("does not preserve member tags")

        assertThrows<IllegalStateException>("LossyMapKeyHolder") {
            SchemaIntrospector(javaClass.classLoader, mapOf(LossyMapKeyHolder::class.java.name to stringSchema))
                .complete(stateFragment(LossyMapKeyState::class.java))
        }.message.assert().contains("does not preserve member entries")

        assertThrows<IllegalStateException>("LossyMapValueHolder") {
            SchemaIntrospector(javaClass.classLoader, mapOf(LossyMapValueHolder::class.java.name to stringSchema))
                .complete(stateFragment(LossyMapValueState::class.java))
        }.message.assert().contains("does not preserve member entries")

        val decimalWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(DecimalCanonical::class.java.name to stringSchema),
            WrittenModels(),
            decimalWarnings::add,
        ).complete(stateFragment(DecimalCanonicalState::class.java))
        decimalWarnings.assert().isEmpty()
    }

    // --- 4. Unbuildable sealed subtypes, empty enum, mutable undecided var, converter shape mismatch, absent AtomicReference, discrete identity ---
    class UnbuildableSealedWriter : ValueSerializer<UnbuildableSealed>() {
        override fun serialize(value: UnbuildableSealed, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("sealed")
        }
    }

    class UnbuildableSealedReader : ValueDeserializer<UnbuildableSealed>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UnbuildableSealed =
            error("unreadable")
    }

    @JsonSerialize(using = UnbuildableSealedWriter::class)
    @JsonDeserialize(using = UnbuildableSealedReader::class)
    sealed interface UnbuildableSealed {
        class Hidden private constructor(val x: String) : UnbuildableSealed
    }

    class UnbuildableSealedState(val id: String, val item: UnbuildableSealed)

    enum class EmptyEnum

    class EmptyEnumState(val id: String, val kind: EmptyEnum)

    class EqualPair(val a: Int, val b: Int) {
        init {
            require(a == b) { "a != b" }
        }
    }

    class MutableUndecided {
        var pair: EqualPair = EqualPair(23, 23)

        @JsonValue
        fun wire(): String = pair.a.coerceAtLeast(100).toString()

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): MutableUndecided = MutableUndecided().also {
                val n = raw.toInt()
                it.pair = EqualPair(n, n)
            }
        }
    }

    class MutableUndecidedState(val id: String, val item: MutableUndecided)

    class IntToCodeConverter : StdConverter<Int, ConvertedCode>() {
        override fun convert(value: Int): ConvertedCode = ConvertedCode(value.toString())
    }

    class CodeToStringWriter : ValueSerializer<ConvertedCode>() {
        override fun serialize(value: ConvertedCode, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.raw)
        }
    }

    @JsonSerialize(using = CodeToStringWriter::class)
    @JsonDeserialize(converter = IntToCodeConverter::class)
    data class ConvertedCode(val raw: String)

    class ConvertedCodeState(val id: String, val code: ConvertedCode)

    class NullAtomicWriter : ValueSerializer<AtomicReference<String>>() {
        override fun serialize(value: AtomicReference<String>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.get() ?: "")
        }
    }

    class NullAtomicReader : ValueDeserializer<AtomicReference<String>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): AtomicReference<String> {
            p.string
            return AtomicReference(null)
        }
    }

    class AbsentAtomicState(
        val id: String,
        @field:JsonSerialize(using = NullAtomicWriter::class)
        @param:JsonDeserialize(using = NullAtomicReader::class)
        val ref: AtomicReference<String>,
    )

    class FixedArrayLevelReader : ValueDeserializer<Array<JavaDeclaredRecord.Level>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Array<JavaDeclaredRecord.Level> {
            p.readValueAsTree<tools.jackson.databind.JsonNode>()
            return arrayOf(JavaDeclaredRecord.Level.LOW)
        }
    }

    class ArrayLevelWriter : ValueSerializer<Array<JavaDeclaredRecord.Level>>() {
        override fun serialize(value: Array<JavaDeclaredRecord.Level>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartArray()
            value.forEach { gen.writeString(it.name.lowercase()) }
            gen.writeEndArray()
        }
    }

    class FixedArrayLevelState(
        val id: String,
        @field:JsonSerialize(using = ArrayLevelWriter::class)
        @param:JsonDeserialize(using = FixedArrayLevelReader::class)
        val levels: Array<JavaDeclaredRecord.Level>,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(UnionAnyEntry.Leaf::class, name = "leaf"))
    sealed interface UnionAnyEntry {
        data class Leaf(val code: ConvertedCode) : UnionAnyEntry
    }

    class AnySetterUnionState(val id: String = "i") {
        private val entries = LinkedHashMap<String, UnionAnyEntry>()

        @JsonAnyGetter
        fun all(): Map<String, UnionAnyEntry> = entries

        @JsonAnySetter
        fun put(name: String, value: UnionAnyEntry) {
            entries[name] = value
        }
    }

    @Test
    fun `unbuildable sealed subtypes empty enums and undecided mutable vars warn while converter mismatches absent refs and dropped discrete arrays refuse`() {
        val sealedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(UnbuildableSealed::class.java.name to stringSchema),
            WrittenModels(),
            sealedWarnings::add,
        ).complete(stateFragment(UnbuildableSealedState::class.java))
        sealedWarnings.any { "Hidden" in it }.assert().isTrue()

        val emptyEnumWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(EmptyEnum::class.java.name to stringSchema),
            WrittenModels(),
            emptyEnumWarnings::add,
        ).complete(stateFragment(EmptyEnumState::class.java))
        emptyEnumWarnings.any { EmptyEnum::class.java.name in it }.assert().isTrue()

        val mutableWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(MutableUndecided::class.java.name to stringSchema),
            WrittenModels(),
            mutableWarnings::add,
        ).complete(stateFragment(MutableUndecidedState::class.java))
        mutableWarnings.any { MutableUndecided::class.java.name in it }.assert().isTrue()

        assertThrows<IllegalStateException>("ConvertedCode") {
            SchemaIntrospector(javaClass.classLoader, mapOf(ConvertedCode::class.java.name to stringSchema))
                .complete(stateFragment(ConvertedCodeState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("AbsentAtomicState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${AbsentAtomicState::class.java.name}#ref" to stringSchema),
            ).complete(stateFragment(AbsentAtomicState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("FixedArrayLevelState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(
                    "${FixedArrayLevelState::class.java.name}#levels" to
                        """{"type":"array","items":{"type":"string"}}""",
                ),
            ).complete(stateFragment(FixedArrayLevelState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("AnySetterUnionState") {
            SchemaIntrospector(javaClass.classLoader, mapOf(ConvertedCode::class.java.name to stringSchema))
                .complete(stateFragment(AnySetterUnionState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")
    }

    // --- 5. Restricted installs, multi-ctor Java, populated mutable lists, discrete singletons, polymorphic mutable vars, nested unbuildable sealed ---
    class RestrictedEnumState(
        val id: String = "i",
        @field:JsonSerialize(using = JavaDeclaredRecord.LevelWriter::class)
        @param:JsonDeserialize(using = JavaDeclaredRecord.BrokenLevelReader::class)
        val level: JavaDeclaredRecord.Level = JavaDeclaredRecord.Level.LOW,
    ) {
        init {
            require(level == JavaDeclaredRecord.Level.LOW) { "only LOW" }
        }
    }

    class DropsEnumListState(
        val id: String = "i",
        @field:JsonSerialize(contentUsing = JavaDeclaredRecord.LevelWriter::class)
        @JsonDeserialize(contentUsing = JavaDeclaredRecord.BrokenLevelReader::class)
        levels: List<JavaDeclaredRecord.Level> = emptyList(),
    ) {
        val levels: List<JavaDeclaredRecord.Level> = if (levels.size > 10) levels else emptyList()
    }

    class JavaMultiCtorState(val id: String, val item: JavaDeclaredRecord.JavaMultiCtor)

    class UpperStringWriter : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.uppercase())
        }
    }

    class LowerStringReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String = p.string.lowercase()
    }

    class MutableTagsState(val id: String = "i") {
        @field:JsonSerialize(contentUsing = UpperStringWriter::class)
        @set:JsonDeserialize(contentUsing = LowerStringReader::class)
        var tags: List<String> = listOf("wowprobe1")
    }

    class RawStringReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String = p.string
    }

    class RestrictedStringState(
        val id: String = "i",
        @field:JsonSerialize(using = UpperStringWriter::class)
        @param:JsonDeserialize(using = RawStringReader::class)
        val code: String = "only",
    ) {
        init {
            require(code == "only" || code == "ONLY") { "fixed" }
        }
    }

    object SingletonMarker {
        @JsonValue
        fun wire(): String = javaClass.simpleName
    }

    class BrokenSingletonReader : ValueDeserializer<SingletonMarker>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): SingletonMarker {
            p.string
            throw IllegalStateException("broken singleton")
        }
    }

    class SingletonState(
        val id: String,
        @param:JsonDeserialize(using = BrokenSingletonReader::class)
        val marker: SingletonMarker,
    )

    class FixedOptionalLevelReader : ValueDeserializer<Optional<JavaDeclaredRecord.Level>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Optional<JavaDeclaredRecord.Level> {
            p.string
            return Optional.of(JavaDeclaredRecord.Level.LOW)
        }
    }

    class OptionalLevelWriter : ValueSerializer<Optional<JavaDeclaredRecord.Level>>() {
        override fun serialize(
            value: Optional<JavaDeclaredRecord.Level>,
            gen: JsonGenerator,
            ctxt: SerializationContext,
        ) {
            gen.writeString(value.map { it.name.lowercase() }.orElse(""))
        }
    }

    class FixedOptionalLevelState(
        val id: String,
        @field:JsonSerialize(using = OptionalLevelWriter::class)
        @param:JsonDeserialize(using = FixedOptionalLevelReader::class)
        val opt: Optional<JavaDeclaredRecord.Level>,
    )

    class FixedListLevelReader : ValueDeserializer<List<JavaDeclaredRecord.Level>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): List<JavaDeclaredRecord.Level> {
            p.readValueAsTree<tools.jackson.databind.JsonNode>()
            return listOf(JavaDeclaredRecord.Level.LOW)
        }
    }

    class ListLevelWriter : ValueSerializer<List<JavaDeclaredRecord.Level>>() {
        override fun serialize(
            value: List<JavaDeclaredRecord.Level>,
            gen: JsonGenerator,
            ctxt: SerializationContext,
        ) {
            gen.writeStartArray()
            value.forEach { gen.writeString(it.name.lowercase()) }
            gen.writeEndArray()
        }
    }

    class FixedListLevelState(
        val id: String,
        @field:JsonSerialize(using = ListLevelWriter::class)
        @param:JsonDeserialize(using = FixedListLevelReader::class)
        val items: List<JavaDeclaredRecord.Level>,
    )

    class FixedMapLevelReader : ValueDeserializer<Map<String, JavaDeclaredRecord.Level>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Map<String, JavaDeclaredRecord.Level> {
            val node = p.readValueAsTree<tools.jackson.databind.JsonNode>()
            return node.propertyNames().associateWith { JavaDeclaredRecord.Level.LOW }
        }
    }

    class MapLevelWriter : ValueSerializer<Map<String, JavaDeclaredRecord.Level>>() {
        override fun serialize(
            value: Map<String, JavaDeclaredRecord.Level>,
            gen: JsonGenerator,
            ctxt: SerializationContext,
        ) {
            gen.writeStartObject()
            value.forEach { (k, v) -> gen.writeStringProperty(k, v.name.lowercase()) }
            gen.writeEndObject()
        }
    }

    class FixedMapLevelState(
        val id: String,
        @field:JsonSerialize(using = MapLevelWriter::class)
        @param:JsonDeserialize(using = FixedMapLevelReader::class)
        val map: Map<String, JavaDeclaredRecord.Level>,
    )

    class LossyPolyVarSubWriter : ValueSerializer<LossyPolyVar.Sub>() {
        override fun serialize(value: LossyPolyVar.Sub, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeStringProperty("id", value.id)
            gen.writeEndObject()
        }

        override fun serializeWithType(
            value: LossyPolyVar.Sub,
            gen: JsonGenerator,
            ctxt: SerializationContext,
            typeSer: tools.jackson.databind.jsontype.TypeSerializer,
        ) {
            gen.writeStartObject()
            gen.writeStringProperty("kind", "sub")
            gen.writeStringProperty("id", value.id)
            gen.writeEndObject()
        }
    }

    class LossyPolyVarSubReader : ValueDeserializer<LossyPolyVar.Sub>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): LossyPolyVar.Sub {
            val node = p.readValueAsTree<tools.jackson.databind.JsonNode>()
            return LossyPolyVar.Sub(node.get("id").stringValue())
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(LossyPolyVar.Sub::class, name = "sub"))
    sealed interface LossyPolyVar {
        @JsonSerialize(using = LossyPolyVarSubWriter::class)
        @JsonDeserialize(using = LossyPolyVarSubReader::class)
        class Sub(val id: String) : LossyPolyVar {
            var note: String = "n"
        }
    }

    class LossyPolyVarState(val id: String, val item: LossyPolyVar)

    class HolderOfUnbuildableSealed(val inner: UnbuildableSealed) {
        @JsonValue
        fun wire(): String = inner.toString()

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): HolderOfUnbuildableSealed = error("cannot read $raw")
        }
    }

    class HolderOfUnbuildableSealedState(val id: String, val holder: HolderOfUnbuildableSealed)

    @Test
    fun `restricted constructors unpopulated enum lists java multi-ctor and populated mutable lists behave cleanly`() {
        val restrictedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${RestrictedEnumState::class.java.name}#level" to stringSchema),
            WrittenModels(),
            restrictedWarnings::add,
        ).complete(stateFragment(RestrictedEnumState::class.java))
        restrictedWarnings.any { "${RestrictedEnumState::class.java.name}#level" in it }.assert().isTrue()

        val javaRestrictedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${JavaDeclaredRecord.JavaRestrictedEnumHolder::class.java.name}#severity" to stringSchema),
            WrittenModels(),
            javaRestrictedWarnings::add,
        ).complete(stateFragment(JavaDeclaredRecord.JavaRestrictedEnumHolder::class.java))
        javaRestrictedWarnings.any { "severity" in it }.assert().isTrue()

        val dropWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${DropsEnumListState::class.java.name}#levels" to
                    """{"type":"array","items":{"type":"string"}}""",
            ),
            WrittenModels(),
            dropWarnings::add,
        ).complete(stateFragment(DropsEnumListState::class.java))
        dropWarnings.any { "levels" in it }.assert().isTrue()

        val multiWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(JavaDeclaredRecord.JavaMultiCtor::class.java.name to stringSchema),
            WrittenModels(),
            multiWarnings::add,
        ).complete(stateFragment(JavaMultiCtorState::class.java))
        multiWarnings.assert().isEmpty()

        val mutableWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${MutableTagsState::class.java.name}#tags" to
                    """{"type":"array","items":{"type":"string"}}""",
            ),
            WrittenModels(),
            mutableWarnings::add,
        ).complete(stateFragment(MutableTagsState::class.java))
        mutableWarnings.assert().isEmpty()

        val restrictedStringWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${RestrictedStringState::class.java.name}#code" to stringSchema),
            WrittenModels(),
            restrictedStringWarnings::add,
        ).complete(stateFragment(RestrictedStringState::class.java))
        restrictedStringWarnings.any { "code" in it }.assert().isTrue()
    }

    @Test
    fun `discrete identities polymorphic mutable vars and nested unbuildable sealed types are enforced`() {
        assertThrows<IllegalStateException>("SingletonState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(SingletonMarker::class.java.name to stringSchema),
            ).complete(stateFragment(SingletonState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("FixedOptionalLevelState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${FixedOptionalLevelState::class.java.name}#opt" to stringSchema),
            ).complete(stateFragment(FixedOptionalLevelState::class.java))
        }.message.assert().contains("enum constant HIGH")

        assertThrows<IllegalStateException>("FixedListLevelState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(
                    "${FixedListLevelState::class.java.name}#items" to
                        """{"type":"array","items":{"type":"string"}}""",
                ),
            ).complete(stateFragment(FixedListLevelState::class.java))
        }.message.assert().contains("enum constant HIGH")

        assertThrows<IllegalStateException>("FixedMapLevelState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(
                    "${FixedMapLevelState::class.java.name}#map" to
                        """{"type":"object","additionalProperties":{"type":"string"}}""",
                ),
            ).complete(stateFragment(FixedMapLevelState::class.java))
        }.message.assert().contains("enum constant HIGH")

        assertThrows<IllegalStateException>("LossyPolyVarState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(LossyPolyVar.Sub::class.java.name to """{"type":"object"}"""),
            ).complete(stateFragment(LossyPolyVarState::class.java))
        }.message.assert().contains("does not preserve mutable member note")

        val nestedSealedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(HolderOfUnbuildableSealed::class.java.name to stringSchema),
            WrittenModels(),
            nestedSealedWarnings::add,
        ).complete(stateFragment(HolderOfUnbuildableSealedState::class.java))
        nestedSealedWarnings.any { "Hidden" in it }.assert().isTrue()
    }

    // --- 6. Converter shape mismatch, class-level element readers in List/Optional, non-deterministic writer, polymorphic leaf drop ---
    class MapToConvertedObj : StdConverter<Map<String, String>, ConvertedObj>() {
        override fun convert(value: Map<String, String>): ConvertedObj = ConvertedObj(value["k"].orEmpty())
    }

    class ConvertedObjWriter : ValueSerializer<ConvertedObj>() {
        override fun serialize(value: ConvertedObj, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.raw)
        }
    }

    @JsonSerialize(using = ConvertedObjWriter::class)
    @JsonDeserialize(converter = MapToConvertedObj::class)
    data class ConvertedObj(val raw: String)

    class ConvertedObjState(val id: String, val item: ConvertedObj)

    class ClassElemWriter : ValueSerializer<ClassElem>() {
        override fun serialize(value: ClassElem, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.code)
        }
    }

    class ClassElemReader : ValueDeserializer<ClassElem>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): ClassElem {
            val raw = p.string
            require(raw.startsWith("OK-")) { "need OK-" }
            return ClassElem(raw)
        }
    }

    @JsonSerialize(using = ClassElemWriter::class)
    @JsonDeserialize(using = ClassElemReader::class)
    data class ClassElem(val code: String)

    class ClassElemContainersState(
        val id: String,
        val list: List<ClassElem>,
        val opt: Optional<ClassElem>,
    )

    class NonDetWriter : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("$value-${seq++}")
        }

        companion object {
            var seq: Int = 0
        }
    }

    class NonDetPropertyState(
        val id: String,
        @field:JsonSerialize(using = NonDetWriter::class)
        @param:JsonDeserialize(using = RawStringReader::class)
        val tag: String,
    )

    class FailSecondWriteWriter : ValueSerializer<FailSecondWrite>() {
        override fun serialize(value: FailSecondWrite, gen: JsonGenerator, ctxt: SerializationContext) {
            if (calls++ > 0) error("second write failed")
            gen.writeString(value.n.toString())
        }

        companion object {
            var calls: Int = 0
        }
    }

    class FailSecondWriteReader : ValueDeserializer<FailSecondWrite>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): FailSecondWrite =
            FailSecondWrite(p.string.toInt())
    }

    @JsonSerialize(using = FailSecondWriteWriter::class)
    @JsonDeserialize(using = FailSecondWriteReader::class)
    data class FailSecondWrite(val n: Int)

    class FailSecondWriteState(val id: String, val item: FailSecondWrite)

    class FixedCtorVal(tag: String) {
        val tag: String = if (tag == "keep") tag else "fixed"

        @JsonValue
        fun wire(): String = tag

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): FixedCtorVal = FixedCtorVal(raw)
        }
    }

    class FixedCtorValState(val id: String, val item: FixedCtorVal)

    class StrictAltReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String {
            val raw = p.string
            require(raw == "US") { "need US" }
            return raw
        }
    }

    class StrictAltUninstallableState(
        val id: String = "i",
        @field:JsonSerialize(using = UpperStringWriter::class)
        @param:JsonDeserialize(using = StrictAltReader::class)
        val code: String = "wowprobe1",
    ) {
        init {
            require(code == "wowprobe1") { "locked" }
        }
    }

    sealed interface PolyLeaf {
        data class Concrete(val a: String, val b: String) : PolyLeaf
    }

    class LossyPolyLeafHolder(val leaf: PolyLeaf) {
        @JsonValue
        fun wire(): String = (leaf as PolyLeaf.Concrete).a

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): LossyPolyLeafHolder = LossyPolyLeafHolder(PolyLeaf.Concrete(raw, "fixed"))
        }
    }

    class LossyPolyLeafState(val id: String, val holder: LossyPolyLeafHolder)

    class UnbuildableArrayState(
        val id: String,
        val items: Array<UnbuildableSealed>,
    )

    class SelfMap : LinkedHashMap<String, SelfMap>()

    class SelfMapWriter : ValueSerializer<SelfMap>() {
        override fun serialize(value: SelfMap, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeEndObject()
        }
    }

    class SelfMapReader : ValueDeserializer<SelfMap>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): SelfMap {
            p.readValueAsTree<tools.jackson.databind.JsonNode>()
            return SelfMap()
        }
    }

    class SelfMapState(
        val id: String,
        @field:JsonSerialize(using = SelfMapWriter::class)
        @param:JsonDeserialize(using = SelfMapReader::class)
        val tree: SelfMap,
    )

    @Test
    fun `converter shape mismatches class-level element containers non-deterministic writes and polymorphic leaf drops behave cleanly`() {
        assertThrows<IllegalStateException>("ConvertedObj") {
            SchemaIntrospector(javaClass.classLoader, mapOf(ConvertedObj::class.java.name to stringSchema))
                .complete(stateFragment(ConvertedObjState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        val elemWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${ClassElemContainersState::class.java.name}#list" to """{"type":"array","items":{"type":"string"}}""",
                "${ClassElemContainersState::class.java.name}#opt" to stringSchema,
                ClassElem::class.java.name to stringSchema,
            ),
            WrittenModels(),
            elemWarnings::add,
        ).complete(stateFragment(ClassElemContainersState::class.java))
        elemWarnings.any { "${ClassElemContainersState::class.java.name}#list" in it }.assert().isTrue()
        elemWarnings.any { "${ClassElemContainersState::class.java.name}#opt" in it }.assert().isTrue()

        NonDetWriter.seq = 0
        val nonDetWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${NonDetPropertyState::class.java.name}#tag" to stringSchema),
            WrittenModels(),
            nonDetWarnings::add,
        ).complete(stateFragment(NonDetPropertyState::class.java))
        nonDetWarnings.any { "non-deterministic" in it }.assert().isTrue()

        FailSecondWriteWriter.calls = 0
        val failSecondWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(FailSecondWrite::class.java.name to stringSchema),
            WrittenModels(),
            failSecondWarnings::add,
        ).complete(stateFragment(FailSecondWriteState::class.java))
        failSecondWarnings.any { "could not be round-tripped" in it }.assert().isTrue()
    }

    @Test
    fun `fixed ctor vals locked retry owners polymorphic leaf drops empty unbuildable arrays and self maps behave cleanly`() {
        val fixedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(FixedCtorVal::class.java.name to stringSchema),
            WrittenModels(),
            fixedWarnings::add,
        ).complete(stateFragment(FixedCtorValState::class.java))
        fixedWarnings.assert().isEmpty()

        val lockedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${StrictAltUninstallableState::class.java.name}#code" to stringSchema),
            WrittenModels(),
            lockedWarnings::add,
        ).complete(stateFragment(StrictAltUninstallableState::class.java))
        lockedWarnings.any { "code" in it }.assert().isTrue()

        assertThrows<IllegalStateException>("LossyPolyLeafHolder") {
            SchemaIntrospector(javaClass.classLoader, mapOf(LossyPolyLeafHolder::class.java.name to stringSchema))
                .complete(stateFragment(LossyPolyLeafState::class.java))
        }.message.assert().contains("does not preserve member leaf.b")

        val arrayWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${UnbuildableArrayState::class.java.name}#items" to """{"type":"array","items":{"type":"string"}}""",
                UnbuildableSealed::class.java.name to stringSchema,
            ),
            WrittenModels(),
            arrayWarnings::add,
        ).complete(stateFragment(UnbuildableArrayState::class.java))
        arrayWarnings.any { "items" in it }.assert().isTrue()

        val selfMapWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${SelfMapState::class.java.name}#tree" to """{"type":"object"}""",
                SelfMap::class.java.name to """{"type":"object"}""",
            ),
            WrittenModels(),
            selfMapWarnings::add,
        ).complete(stateFragment(SelfMapState::class.java))
        selfMapWarnings.any { "tree" in it }.assert().isTrue()
    }

    // --- 7. Converter same-type shape mismatch, unbuilt property-level sealed subtype, preset read-only enum, idempotent second-write failure, union dropping type id ---
    class IdentityIntConverter : StdConverter<Int, Int>() {
        override fun convert(value: Int): Int = value
    }

    class ObjectForIntWriter : ValueSerializer<Int>() {
        override fun serialize(value: Int, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeEndObject()
        }
    }

    class ConverterIntShapeMismatchState(
        val id: String,
        @field:JsonSerialize(using = ObjectForIntWriter::class)
        @param:JsonDeserialize(converter = IdentityIntConverter::class)
        val count: Int,
    )

    class PresetReadOnlyEnumState {
        val id: String = "i"

        @field:JsonSerialize(using = JavaDeclaredRecord.LevelWriter::class)
        @get:JsonDeserialize(using = JavaDeclaredRecord.BrokenLevelReader::class)
        val level: JavaDeclaredRecord.Level = JavaDeclaredRecord.Level.LOW
    }

    class NonDataSecondWriteWriter : ValueSerializer<NonDataSecondWrite>() {
        override fun serialize(value: NonDataSecondWrite, gen: JsonGenerator, ctxt: SerializationContext) {
            if (calls++ > 0) error("second write boom")
            gen.writeString(value.n.toString())
        }

        companion object {
            var calls: Int = 0
        }
    }

    class NonDataSecondWriteReader : ValueDeserializer<NonDataSecondWrite>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NonDataSecondWrite =
            NonDataSecondWrite(p.string.toInt())
    }

    @JsonSerialize(using = NonDataSecondWriteWriter::class)
    @JsonDeserialize(using = NonDataSecondWriteReader::class)
    class NonDataSecondWrite(val n: Int)

    class NonDataSecondWriteState(val id: String, val item: NonDataSecondWrite)

    class DropTypeIdWriter : ValueSerializer<DropTypeIdUnion.Leaf>() {
        override fun serialize(value: DropTypeIdUnion.Leaf, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeStringProperty("code", value.code)
            gen.writeEndObject()
        }

        override fun serializeWithType(
            value: DropTypeIdUnion.Leaf,
            gen: JsonGenerator,
            ctxt: SerializationContext,
            typeSer: tools.jackson.databind.jsontype.TypeSerializer,
        ) {
            serialize(value, gen, ctxt)
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(DropTypeIdUnion.Leaf::class, name = "leaf"))
    sealed interface DropTypeIdUnion {
        @JsonSerialize(using = DropTypeIdWriter::class)
        data class Leaf(val code: String) : DropTypeIdUnion
    }

    class DropTypeIdUnionState(val id: String, val item: DropTypeIdUnion)

    class AlteredOptionalStringReader : ValueDeserializer<Optional<String>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Optional<String> =
            Optional.of("${p.string}-changed")
    }

    class OptionalStringWriter : ValueSerializer<Optional<String>>() {
        override fun serialize(value: Optional<String>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.orElse(""))
        }
    }

    class AlteredOptionalStringState(
        val id: String,
        @field:JsonSerialize(using = OptionalStringWriter::class)
        @param:JsonDeserialize(using = AlteredOptionalStringReader::class)
        val note: Optional<String>,
    )

    class AlteredListStringReader : ValueDeserializer<List<String>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): List<String> {
            p.readValueAsTree<tools.jackson.databind.JsonNode>()
            return listOf("other")
        }
    }

    class ListStringWriter : ValueSerializer<List<String>>() {
        override fun serialize(value: List<String>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartArray()
            value.forEach { gen.writeString(it) }
            gen.writeEndArray()
        }
    }

    class AlteredListStringState(
        val id: String,
        @field:JsonSerialize(using = ListStringWriter::class)
        @param:JsonDeserialize(using = AlteredListStringReader::class)
        val tags: List<String>,
    )

    class AlteredMapStringReader : ValueDeserializer<Map<String, String>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Map<String, String> {
            val node = p.readValueAsTree<tools.jackson.databind.JsonNode>()
            return node.propertyNames().associateWith { "other" }
        }
    }

    class MapStringWriter : ValueSerializer<Map<String, String>>() {
        override fun serialize(value: Map<String, String>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            value.forEach { (k, v) -> gen.writeStringProperty(k, v) }
            gen.writeEndObject()
        }
    }

    class AlteredMapStringState(
        val id: String,
        @field:JsonSerialize(using = MapStringWriter::class)
        @param:JsonDeserialize(using = AlteredMapStringReader::class)
        val attrs: Map<String, String>,
    )

    @Test
    fun `converter delegate shape mismatch union dropping type id second-write failure and altered containers refuse cleanly`() {
        assertThrows<IllegalStateException>("ConverterIntShapeMismatchState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${ConverterIntShapeMismatchState::class.java.name}#count" to """{"type":"object"}"""),
            ).complete(stateFragment(ConverterIntShapeMismatchState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("DropTypeIdUnionState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(DropTypeIdUnion.Leaf::class.java.name to """{"type":"object"}"""),
            ).complete(stateFragment(DropTypeIdUnionState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        NonDataSecondWriteWriter.calls = 0
        assertThrows<IllegalStateException>("NonDataSecondWriteState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(NonDataSecondWrite::class.java.name to stringSchema),
            ).complete(stateFragment(NonDataSecondWriteState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("AlteredOptionalStringState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${AlteredOptionalStringState::class.java.name}#note" to stringSchema),
            ).complete(stateFragment(AlteredOptionalStringState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("AlteredListStringState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(
                    "${AlteredListStringState::class.java.name}#tags" to
                        """{"type":"array","items":{"type":"string"}}""",
                ),
            ).complete(stateFragment(AlteredListStringState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("AlteredMapStringState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(
                    "${AlteredMapStringState::class.java.name}#attrs" to
                        """{"type":"object","additionalProperties":{"type":"string"}}""",
                ),
            ).complete(stateFragment(AlteredMapStringState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")
    }

    @Test
    fun `property-level unbuildable sealed subtype preset read-only enum and java fallback ctor behave cleanly`() {
        val sealedPropWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${UnbuildableSealedState::class.java.name}#item" to stringSchema,
                UnbuildableSealed::class.java.name to stringSchema,
            ),
            WrittenModels(),
            sealedPropWarnings::add,
        ).complete(stateFragment(UnbuildableSealedState::class.java))
        sealedPropWarnings.any { "Hidden" in it }.assert().isTrue()

        val presetWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${PresetReadOnlyEnumState::class.java.name}#level" to stringSchema),
            WrittenModels(),
            presetWarnings::add,
        ).complete(stateFragment(PresetReadOnlyEnumState::class.java))
        presetWarnings.assert().isEmpty()

        assertThrows<IllegalStateException>("JavaFallbackCtorEnumHolder") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${JavaDeclaredRecord.JavaFallbackCtorEnumHolder::class.java.name}#severity" to stringSchema),
            ).complete(stateFragment(JavaDeclaredRecord.JavaFallbackCtorEnumHolder::class.java))
        }.message.assert().contains("enum constant HIGH")
    }

    // --- 8. String converter shape mismatch, contentConverter, any-setter mismatch, canonicalizing sensitivity, ctor var, property-level @JsonTypeInfo, abstract subtype reason ---
    class IdentityStringConverter : StdConverter<String, String>() {
        override fun convert(value: String): String = value
    }

    class ObjectForStringWriter : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeEndObject()
        }
    }

    class ConverterStringShapeMismatchState(
        val id: String,
        @field:JsonSerialize(using = ObjectForStringWriter::class)
        @param:JsonDeserialize(converter = IdentityStringConverter::class)
        val code: String,
    )

    class StrictPrefixConverter : StdConverter<String, String>() {
        override fun convert(value: String): String {
            require(value.startsWith("P-")) { "need P-" }
            return value
        }
    }

    class ContentConverterListState(
        val id: String,
        @field:JsonSerialize(contentUsing = UpperStringWriter::class)
        @param:JsonDeserialize(contentConverter = StrictPrefixConverter::class)
        val codes: List<String>,
    )

    data class AnyMismatchBadge(val raw: String)

    class AnyMismatchBadgeWriter : ValueSerializer<AnyMismatchBadge>() {
        override fun serialize(value: AnyMismatchBadge, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.raw)
        }
    }

    class AnyMismatchBadgeReader : ValueDeserializer<AnyMismatchBadge>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): AnyMismatchBadge {
            val raw = p.string
            if (!raw.startsWith("ANY-")) {
                ctxt.reportInputMismatch<AnyMismatchBadge>(AnyMismatchBadge::class.java, "need ANY- in %s", raw)
            }
            return AnyMismatchBadge(raw)
        }
    }

    class MismatchAnyEntryState(val id: String = "i") {
        private val extras = LinkedHashMap<String, AnyMismatchBadge>()

        @JsonAnyGetter
        @JsonSerialize(contentUsing = AnyMismatchBadgeWriter::class)
        fun all(): Map<String, AnyMismatchBadge> = extras

        @JsonAnySetter
        @JsonDeserialize(contentUsing = AnyMismatchBadgeReader::class)
        fun put(name: String, value: AnyMismatchBadge) {
            extras[name] = value
        }
    }

    class CanonicalUpperReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String = p.string.uppercase()
    }

    class CanonicalLowerWriter : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.lowercase())
        }
    }

    class CanonicalizingPropertyState(
        val id: String,
        @field:JsonSerialize(using = CanonicalLowerWriter::class)
        @param:JsonDeserialize(using = CanonicalUpperReader::class)
        val code: String,
    )

    class LossyCtorVar(val id: String, var note: String) {
        @JsonValue
        fun wire(): String = id

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): LossyCtorVar = LossyCtorVar(raw, "fixed")
        }
    }

    class LossyCtorVarState(val id: String, val item: LossyCtorVar)

    class DecimalPairLossy(val a: BigDecimal, val b: BigDecimal) {
        @JsonValue
        fun wire(): String = a.toPlainString()

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): DecimalPairLossy = DecimalPairLossy(BigDecimal(raw), BigDecimal("999.0"))
        }
    }

    class DecimalPairLossyState(val id: String, val pair: DecimalPairLossy)

    class HardRefuseOnRetryReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String {
            val raw = p.string
            require(raw != "wowprobe1") { "bad probe" }
            throw NotImplementedError("unimplemented reader")
        }
    }

    class HardRefuseOnRetryState(
        val id: String,
        @field:JsonSerialize(using = CanonicalLowerWriter::class)
        @param:JsonDeserialize(using = HardRefuseOnRetryReader::class)
        val code: String,
    )

    class UnbuildableAbstractWriter : ValueSerializer<UnbuildableAbstract>() {
        override fun serialize(value: UnbuildableAbstract, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("abs")
        }
    }

    class UnbuildableAbstractReader : ValueDeserializer<UnbuildableAbstract>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UnbuildableAbstract =
            error("unreadable")
    }

    @JsonSubTypes(JsonSubTypes.Type(UnbuildableAbstract.Hidden::class, name = "hidden"))
    @JsonSerialize(using = UnbuildableAbstractWriter::class)
    @JsonDeserialize(using = UnbuildableAbstractReader::class)
    abstract class UnbuildableAbstract {
        class Hidden private constructor(val x: String) : UnbuildableAbstract()
    }

    class UnbuildableAbstractPropState(val id: String, val item: UnbuildableAbstract)

    @JsonSubTypes(JsonSubTypes.Type(PropTypedUnion.Leaf::class, name = "leaf"))
    sealed interface PropTypedUnion {
        data class Leaf(val code: String) : PropTypedUnion
    }

    class PropTypedUnionWriter : ValueSerializer<PropTypedUnion>() {
        override fun serialize(value: PropTypedUnion, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString((value as PropTypedUnion.Leaf).code)
        }

        override fun serializeWithType(
            value: PropTypedUnion,
            gen: JsonGenerator,
            ctxt: SerializationContext,
            typeSer: tools.jackson.databind.jsontype.TypeSerializer,
        ) {
            serialize(value, gen, ctxt)
        }
    }

    class PropTypedUnionReader : ValueDeserializer<PropTypedUnion>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PropTypedUnion =
            PropTypedUnion.Leaf(p.string)

        override fun deserializeWithType(
            p: JsonParser,
            ctxt: DeserializationContext,
            typeDeserializer: tools.jackson.databind.jsontype.TypeDeserializer,
        ): PropTypedUnion = deserialize(p, ctxt)
    }

    class PropTypedUnionState(
        val id: String,
        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @field:JsonSerialize(using = PropTypedUnionWriter::class)
        @param:JsonDeserialize(using = PropTypedUnionReader::class)
        val item: PropTypedUnion,
    )

    @JvmInline
    value class NullableInline(val raw: String?)

    class NullableInlineWriter : ValueSerializer<NullableInline>() {
        override fun serialize(value: NullableInline, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.raw ?: "")
        }
    }

    class NullableInlineReader : ValueDeserializer<NullableInline>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NullableInline {
            p.string
            return NullableInline(null)
        }
    }

    class NullableInlineState(
        val id: String,
        @field:JsonSerialize(using = NullableInlineWriter::class)
        @field:JsonDeserialize(using = NullableInlineReader::class)
        val code: NullableInline,
    )

    @Test
    fun `string converter mismatch contentConverter any-setter mismatch canonical property and retry hard-refusal behave cleanly`() {
        assertThrows<IllegalStateException>("ConverterStringShapeMismatchState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${ConverterStringShapeMismatchState::class.java.name}#code" to """{"type":"object"}"""),
            ).complete(stateFragment(ConverterStringShapeMismatchState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        val contentConvWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${ContentConverterListState::class.java.name}#codes" to
                    """{"type":"array","items":{"type":"string"}}""",
            ),
            WrittenModels(),
            contentConvWarnings::add,
        ).complete(stateFragment(ContentConverterListState::class.java))
        contentConvWarnings.any { "codes" in it }.assert().isTrue()

        val anyWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(AnyMismatchBadge::class.java.name to stringSchema),
            WrittenModels(),
            anyWarnings::add,
        ).complete(stateFragment(MismatchAnyEntryState::class.java))
        anyWarnings.any { MismatchAnyEntryState::class.java.name in it }.assert().isTrue()

        val canonWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${CanonicalizingPropertyState::class.java.name}#code" to stringSchema),
            WrittenModels(),
            canonWarnings::add,
        ).complete(stateFragment(CanonicalizingPropertyState::class.java))
        canonWarnings.assert().isEmpty()

        assertThrows<IllegalStateException>("HardRefuseOnRetryState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${HardRefuseOnRetryState::class.java.name}#code" to stringSchema),
            ).complete(stateFragment(HardRefuseOnRetryState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")
    }

    @Test
    fun `ctor vars decimal drops abstract unbuildable subtypes property-level type info and absent value classes behave cleanly`() {
        assertThrows<IllegalStateException>("LossyCtorVarState") {
            SchemaIntrospector(javaClass.classLoader, mapOf(LossyCtorVar::class.java.name to stringSchema))
                .complete(stateFragment(LossyCtorVarState::class.java))
        }.message.assert().contains("does not preserve mutable member note")

        assertThrows<IllegalStateException>("DecimalPairLossyState") {
            SchemaIntrospector(javaClass.classLoader, mapOf(DecimalPairLossy::class.java.name to stringSchema))
                .complete(stateFragment(DecimalPairLossyState::class.java))
        }.message.assert().contains("does not preserve member b")

        val abstractWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${UnbuildableAbstractPropState::class.java.name}#item" to stringSchema,
                UnbuildableAbstract::class.java.name to stringSchema,
            ),
            WrittenModels(),
            abstractWarnings::add,
        ).complete(stateFragment(UnbuildableAbstractPropState::class.java))
        abstractWarnings.any { "Hidden" in it }.assert().isTrue()

        val propTypedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${PropTypedUnionState::class.java.name}#item" to stringSchema,
                PropTypedUnion::class.java.name to stringSchema,
            ),
            WrittenModels(),
            propTypedWarnings::add,
        ).complete(stateFragment(PropTypedUnionState::class.java))
        // Nothing of the round trip; the type's key is not applied, since the property's stands before it.
        propTypedWarnings.single().assert().contains(PropTypedUnion::class.java.name, "never applied in this module")

        assertThrows<IllegalStateException>("NullableInlineState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${NullableInlineState::class.java.name}#code" to stringSchema),
            ).complete(stateFragment(NullableInlineState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")
    }

    // --- 9. Empty discrete containers, non-idempotent property, non-null wrappers, custom MapDeserializer, and non-Jackson exception ---
    class EmptyOptionalLevelReader : ValueDeserializer<Optional<JavaDeclaredRecord.Level>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Optional<JavaDeclaredRecord.Level> {
            p.string
            return Optional.empty()
        }
    }

    class EmptyOptionalLevelState(
        val id: String,
        @field:JsonSerialize(using = OptionalLevelWriter::class)
        @param:JsonDeserialize(using = EmptyOptionalLevelReader::class)
        val opt: Optional<JavaDeclaredRecord.Level>,
    )

    class EmptyListLevelReader : ValueDeserializer<List<JavaDeclaredRecord.Level>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): List<JavaDeclaredRecord.Level> {
            p.readValueAsTree<tools.jackson.databind.JsonNode>()
            return emptyList()
        }
    }

    class EmptyListLevelState(
        val id: String,
        @field:JsonSerialize(using = ListLevelWriter::class)
        @param:JsonDeserialize(using = EmptyListLevelReader::class)
        val items: List<JavaDeclaredRecord.Level>,
    )

    class EmptyMapLevelReader : ValueDeserializer<Map<String, JavaDeclaredRecord.Level>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Map<String, JavaDeclaredRecord.Level> {
            p.readValueAsTree<tools.jackson.databind.JsonNode>()
            return emptyMap()
        }
    }

    class EmptyMapLevelState(
        val id: String,
        @field:JsonSerialize(using = MapLevelWriter::class)
        @param:JsonDeserialize(using = EmptyMapLevelReader::class)
        val map: Map<String, JavaDeclaredRecord.Level>,
    )

    class EmptyArrayLevelReader : ValueDeserializer<Array<JavaDeclaredRecord.Level>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Array<JavaDeclaredRecord.Level> {
            p.readValueAsTree<tools.jackson.databind.JsonNode>()
            return emptyArray()
        }
    }

    class EmptyArrayLevelState(
        val id: String,
        @field:JsonSerialize(using = ArrayLevelWriter::class)
        @param:JsonDeserialize(using = EmptyArrayLevelReader::class)
        val levels: Array<JavaDeclaredRecord.Level>,
    )

    class AlteredAtomicReader : ValueDeserializer<AtomicReference<String>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): AtomicReference<String> =
            AtomicReference("${p.string}-other")
    }

    class AlteredAtomicState(
        val id: String,
        @field:JsonSerialize(using = NullAtomicWriter::class)
        @param:JsonDeserialize(using = AlteredAtomicReader::class)
        val ref: AtomicReference<String>,
    )

    @JvmInline
    value class NonNullInline(val raw: String)

    class NonNullInlineWriter : ValueSerializer<NonNullInline>() {
        override fun serialize(value: NonNullInline, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.raw)
        }
    }

    class NonNullInlineReader : ValueDeserializer<NonNullInline>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NonNullInline =
            NonNullInline("${p.string}-other")
    }

    class NonNullInlineState(
        val id: String,
        @field:JsonSerialize(using = NonNullInlineWriter::class)
        @field:JsonDeserialize(using = NonNullInlineReader::class)
        val code: NonNullInline,
    )

    class AppendingWriter : ValueSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("$value!")
        }
    }

    class NonIdempotentPropertyState(
        val id: String,
        @field:JsonSerialize(using = AppendingWriter::class)
        @param:JsonDeserialize(using = RawStringReader::class)
        val tag: String,
    )

    class CustomWholeMapReader : ValueDeserializer<Map<String, String>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Map<String, String> {
            val node = p.readValueAsTree<tools.jackson.databind.JsonNode>()
            val firstKey = node.propertyNames().firstOrNull().orEmpty()
            require(firstKey.startsWith("K-")) { "need K-" }
            return mapOf(firstKey to node.get(firstKey).stringValue())
        }
    }

    class CustomWholeMapState(
        val id: String,
        @field:JsonSerialize(using = MapStringWriter::class)
        @param:JsonDeserialize(using = CustomWholeMapReader::class)
        val attrs: Map<String, String>,
    )

    class PlainCausedMismatchReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String {
            val raw = p.string
            throw tools.jackson.databind.exc.MismatchedInputException.from(p, String::class.java, "bad $raw")
                .apply { initCause(IllegalArgumentException("root")) }
        }
    }

    class PlainCausedMismatchState(
        val id: String,
        @field:JsonSerialize(using = CanonicalLowerWriter::class)
        @param:JsonDeserialize(using = PlainCausedMismatchReader::class)
        val code: String,
    )

    class UncheckedFailureReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String {
            p.string
            throw IllegalStateException("plain unchecked failure")
        }
    }

    class UncheckedFailureState(
        val id: String,
        @field:JsonSerialize(using = CanonicalLowerWriter::class)
        @param:JsonDeserialize(using = UncheckedFailureReader::class)
        val code: String,
    )

    @Test
    fun `empty discrete containers altered non-null wrappers and non-idempotent property writers refuse cleanly`() {
        assertThrows<IllegalStateException>("EmptyOptionalLevelState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${EmptyOptionalLevelState::class.java.name}#opt" to stringSchema),
            ).complete(stateFragment(EmptyOptionalLevelState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("EmptyListLevelState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(
                    "${EmptyListLevelState::class.java.name}#items" to
                        """{"type":"array","items":{"type":"string"}}""",
                ),
            ).complete(stateFragment(EmptyListLevelState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("EmptyMapLevelState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(
                    "${EmptyMapLevelState::class.java.name}#map" to
                        """{"type":"object","additionalProperties":{"type":"string"}}""",
                ),
            ).complete(stateFragment(EmptyMapLevelState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("EmptyArrayLevelState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(
                    "${EmptyArrayLevelState::class.java.name}#levels" to
                        """{"type":"array","items":{"type":"string"}}""",
                ),
            ).complete(stateFragment(EmptyArrayLevelState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("AlteredAtomicState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${AlteredAtomicState::class.java.name}#ref" to stringSchema),
            ).complete(stateFragment(AlteredAtomicState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("NonNullInlineState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${NonNullInlineState::class.java.name}#code" to stringSchema),
            ).complete(stateFragment(NonNullInlineState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")
    }

    @Test
    fun `non-idempotent properties refuse while custom whole-map readers caused mismatches and unchecked custom rejections warn cleanly`() {
        assertThrows<IllegalStateException>("NonIdempotentPropertyState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${NonIdempotentPropertyState::class.java.name}#tag" to stringSchema),
            ).complete(stateFragment(NonIdempotentPropertyState::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        val wholeMapWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${CustomWholeMapState::class.java.name}#attrs" to
                    """{"type":"object","additionalProperties":{"type":"string"}}""",
            ),
            WrittenModels(),
            wholeMapWarnings::add,
        ).complete(stateFragment(CustomWholeMapState::class.java))
        wholeMapWarnings.any { "attrs" in it }.assert().isTrue()

        val causedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${PlainCausedMismatchState::class.java.name}#code" to stringSchema),
            WrittenModels(),
            causedWarnings::add,
        ).complete(stateFragment(PlainCausedMismatchState::class.java))
        causedWarnings.any { "code" in it }.assert().isTrue()

        val uncheckedWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${UncheckedFailureState::class.java.name}#code" to stringSchema),
            WrittenModels(),
            uncheckedWarnings::add,
        ).complete(stateFragment(UncheckedFailureState::class.java))
        uncheckedWarnings.any { "code" in it }.assert().isTrue()
    }
}
