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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.DeclaredTypeProbeWrapperAndFidelityTest.PreservedCtorVar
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
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end behavioral tests through [SchemaIntrospector.complete] for constructor-guarded owners,
 * non-storing mutable properties, write-only any-setters, and Java multi-constructor fallback (#10389).
 */
class DeclaredTypeProbeEdgeCasesTest {
    private val stringSchema = """{"type":"string"}"""

    class OptStrWriter : ValueSerializer<Optional<String>>() {
        override fun serialize(value: Optional<String>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.orElse(""))
        }
    }

    class OptStrReader : ValueDeserializer<Optional<String>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Optional<String> =
            Optional.ofNullable(p.string.takeIf { it.isNotEmpty() })
    }

    class RequiredOptOwner(
        val id: String,
        @field:JsonSerialize(using = OptStrWriter::class)
        @param:JsonDeserialize(using = OptStrReader::class)
        val opt: Optional<String>,
    ) {
        init {
            require(opt.isPresent) { "opt required" }
        }
    }

    class ImpossibleOwner(
        val id: String,
        @field:JsonSerialize(using = OptStrWriter::class)
        @param:JsonDeserialize(using = OptStrReader::class)
        val opt: Optional<String>,
    ) {
        init {
            require(id == "impossible-sentinel") { "impossible" }
        }
    }

    class NullableStrWriter : ValueSerializer<String?>() {
        override fun serialize(value: String?, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.orEmpty())
        }
    }

    class NullableStrReader : ValueDeserializer<String?>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String = p.string
    }

    class NoOpNullVarState(val id: String) {
        @field:JsonSerialize(using = NullableStrWriter::class)
        @field:JsonDeserialize(using = NullableStrReader::class)
        var note: String? = null
            set(@Suppress("UNUSED_PARAMETER") value) = Unit
    }

    class MapValueDeclaredState(val id: String, val items: Map<String, PreservedCtorVar>)

    class UnbuildableElement(val x: String) {
        init {
            error("unbuildable")
        }
    }

    class UnbuildableOptWriter : ValueSerializer<Optional<UnbuildableElement>>() {
        override fun serialize(value: Optional<UnbuildableElement>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("")
        }
    }

    class UnbuildableArrWriter : ValueSerializer<Array<UnbuildableElement>>() {
        override fun serialize(value: Array<UnbuildableElement>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("")
        }
    }

    class UnbuildableListWriter : ValueSerializer<List<UnbuildableElement>>() {
        override fun serialize(value: List<UnbuildableElement>, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("")
        }
    }

    class UnbuildableContainersState(
        val id: String,
        @field:JsonSerialize(using = UnbuildableOptWriter::class)
        val opt: Optional<UnbuildableElement>,
        @field:JsonSerialize(using = UnbuildableArrWriter::class)
        val arr: Array<UnbuildableElement>,
        @field:JsonSerialize(using = UnbuildableListWriter::class)
        val list: List<UnbuildableElement>,
    )

    @Test
    fun `owner requiring non-empty optional and map holding declared value pass`() {
        val warnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${RequiredOptOwner::class.java.name}#opt" to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(RequiredOptOwner::class.java))
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(PreservedCtorVar::class.java.name to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(MapValueDeclaredState::class.java))
        warnings.assert().isEmpty()
    }

    @Test
    fun `unbuildable containers warn when no non-empty element sample can be made`() {
        val warnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                "${UnbuildableContainersState::class.java.name}#opt" to stringSchema,
                "${UnbuildableContainersState::class.java.name}#arr" to stringSchema,
                "${UnbuildableContainersState::class.java.name}#list" to stringSchema,
            ),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(UnbuildableContainersState::class.java))
        warnings.any { "#opt" in it }.assert().isTrue()
        warnings.any { "#arr" in it }.assert().isTrue()
        warnings.any { "#list" in it }.assert().isTrue()
    }

    class ThrowingCmdWriter : ValueSerializer<ThrowingCmdVal>() {
        override fun serialize(value: ThrowingCmdVal, gen: JsonGenerator, ctxt: SerializationContext) {
            error("write failure")
        }
    }

    @JsonSerialize(using = ThrowingCmdWriter::class)
    class ThrowingCmdVal(val count: Int)

    class ThrowingCmd(val id: String, val item: ThrowingCmdVal)

    @JsonSerialize(using = NullWritingOptInlineWriter::class)
    @JsonDeserialize(using = NullReadingOptInlineReader::class)
    @JvmInline
    value class NullWritingOptInline(val inner: Optional<String>)

    class NullWritingOptInlineWriter : ValueSerializer<NullWritingOptInline>() {
        override fun serialize(value: NullWritingOptInline, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNull()
        }
    }

    class NullReadingOptInlineReader : ValueDeserializer<NullWritingOptInline>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NullWritingOptInline =
            NullWritingOptInline(Optional.empty())
    }

    class NullWritingOptInlineState(val id: String, val code: NullWritingOptInline)

    @JsonSerialize(using = NullWritingAtomicInlineWriter::class)
    @JsonDeserialize(using = NullReadingAtomicInlineReader::class)
    @JvmInline
    value class NullWritingAtomicInline(val inner: AtomicReference<String>)

    class NullWritingAtomicInlineWriter : ValueSerializer<NullWritingAtomicInline>() {
        override fun serialize(value: NullWritingAtomicInline, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNull()
        }
    }

    class NullReadingAtomicInlineReader : ValueDeserializer<NullWritingAtomicInline>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NullWritingAtomicInline =
            NullWritingAtomicInline(AtomicReference(""))
    }

    class NullWritingAtomicInlineState(val id: String, val code: NullWritingAtomicInline)

    @JsonSerialize(using = NullWritingAbsentInlineWriter::class)
    @JsonDeserialize(using = NullReadingAbsentInlineReader::class)
    @JvmInline
    value class NullWritingAbsentInline(val inner: UnbuildableElement?)

    class NullWritingAbsentInlineWriter : ValueSerializer<NullWritingAbsentInline>() {
        override fun serialize(value: NullWritingAbsentInline, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNull()
        }
    }

    class NullReadingAbsentInlineReader : ValueDeserializer<NullWritingAbsentInline>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NullWritingAbsentInline =
            NullWritingAbsentInline(null)
    }

    class NullWritingAbsentInlineState(val id: String, val code: NullWritingAbsentInline)

    @JsonSerialize(using = NullWritingEmptyOptWriter::class)
    @JsonDeserialize(using = NullReadingEmptyOptReader::class)
    @JvmInline
    value class NullWritingEmptyOpt(val inner: Optional<UnbuildableElement>)

    class NullWritingEmptyOptWriter : ValueSerializer<NullWritingEmptyOpt>() {
        override fun serialize(value: NullWritingEmptyOpt, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNull()
        }
    }

    class NullReadingEmptyOptReader : ValueDeserializer<NullWritingEmptyOpt>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NullWritingEmptyOpt =
            NullWritingEmptyOpt(Optional.empty())
    }

    class NullWritingEmptyOptState(val id: String, val code: NullWritingEmptyOpt)

    @JsonSerialize(using = NullWritingEmptyAtomicWriter::class)
    @JsonDeserialize(using = NullReadingEmptyAtomicReader::class)
    @JvmInline
    value class NullWritingEmptyAtomic(val inner: AtomicReference<UnbuildableElement>)

    class NullWritingEmptyAtomicWriter : ValueSerializer<NullWritingEmptyAtomic>() {
        override fun serialize(value: NullWritingEmptyAtomic, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeNull()
        }
    }

    class NullReadingEmptyAtomicReader : ValueDeserializer<NullWritingEmptyAtomic>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NullWritingEmptyAtomic =
            NullWritingEmptyAtomic(AtomicReference(null))
    }

    class NullWritingEmptyAtomicState(val id: String, val code: NullWritingEmptyAtomic)

    @Test
    fun `absent inline wrappers serialized as JSON null do not refuse and warn on member verification`() {
        val warnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(NullWritingAbsentInline::class.java.name to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(NullWritingAbsentInlineState::class.java))
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(NullWritingEmptyOpt::class.java.name to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(NullWritingEmptyOptState::class.java))
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf(NullWritingEmptyAtomic::class.java.name to stringSchema),
            WrittenModels(),
            warnings::add,
        ).complete(stateFragment(NullWritingEmptyAtomicState::class.java))
        // Each unboxed value class warns once for unprobed member verification and once because the generator ignores
        // type-level overrides on unboxed value-class properties.
        warnings.filter { "its base sample could not be round-tripped for member verification" in it }
            .assert().hasSize(3)
        warnings.filter { "never applied in this module" in it }
            .assert().hasSize(3)
        warnings.size.assert().isEqualTo(6)
    }

    @Test
    fun `throwing command writer and null-writing non-empty inline wrappers refuse`() {
        assertThrows<IllegalStateException>("ThrowingCmd") {
            SchemaIntrospector(javaClass.classLoader, mapOf(ThrowingCmdVal::class.java.name to stringSchema))
                .complete(commandFragment(ThrowingCmd::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")

        assertThrows<IllegalStateException>("NullWritingOptInlineState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(NullWritingOptInline::class.java.name to stringSchema),
            ).complete(stateFragment(NullWritingOptInlineState::class.java))
        }.message.assert().contains("read back null")

        assertThrows<IllegalStateException>("NullWritingAtomicInlineState") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf(NullWritingAtomicInline::class.java.name to stringSchema),
            ).complete(stateFragment(NullWritingAtomicInlineState::class.java))
        }.message.assert().contains("read back null")
    }

    @Test
    fun `unbuildable owner and no-op nullable var warn while Java skip-ctor holder refuses`() {
        val impossibleWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${ImpossibleOwner::class.java.name}#opt" to stringSchema),
            WrittenModels(),
            impossibleWarnings::add,
        ).complete(stateFragment(ImpossibleOwner::class.java))
        impossibleWarnings.any { "constructor fails" in it }.assert().isTrue()

        val noOpWarnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            mapOf("${NoOpNullVarState::class.java.name}#note" to stringSchema),
            WrittenModels(),
            noOpWarnings::add,
        ).complete(stateFragment(NoOpNullVarState::class.java))
        noOpWarnings.any { "no non-null, non-empty sample" in it }.assert().isTrue()

        assertThrows<IllegalStateException>("JavaOneArgSkipEnumHolder") {
            SchemaIntrospector(
                javaClass.classLoader,
                mapOf("${JavaDeclaredRecord.JavaOneArgSkipEnumHolder::class.java.name}#severity" to stringSchema),
            ).complete(stateFragment(JavaDeclaredRecord.JavaOneArgSkipEnumHolder::class.java))
        }.message.assert().contains("Declared types whose JSON Wow's JSON cannot write and read back")
    }
}
