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

package me.ahoo.wow.manifest.tools.probe

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.JavaDeclaredRecord
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.exc.InvalidDefinitionException
import tools.jackson.databind.exc.InvalidFormatException
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.util.StdConverter
import java.math.BigDecimal
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

/** Focused unit tests for internal edge cases of the declared-type probe helpers (#10389). */
class DeclaredTypeProbeInternalTest {
    private val tf = StateJson.mapper.typeFactory

    enum class PairEnum { ONE, TWO }

    enum class SingleEnum { ONLY }

    object SingletonMarker

    class Unbuildable private constructor(val x: String) {
        companion object {
            fun sample(): Unbuildable = Unbuildable("x")
        }
    }

    sealed interface UnbuildableSealed {
        class Hidden private constructor(val x: String) : UnbuildableSealed
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(PolyVarSub::class, name = "sub"))
    sealed interface PolyVarBase {
        var note: String
    }

    class PolyVarSub(override var note: String = "n") : PolyVarBase {
        @JsonValue
        fun wire(): Map<String, String> = mapOf("kind" to "sub", "note" to note)
    }

    class PlainOwner(val id: String = "i", val tag: String = "t")

    class SingleEnumOwner(val id: String = "i", val only: SingleEnum = SingleEnum.ONLY)

    class HolderWithSynthetics(val nested: String)

    class StringToHolderConverter : StdConverter<String, ConvertedValue>() {
        override fun convert(value: String): ConvertedValue = ConvertedValue(value)
    }

    class HolderToStringConverter : StdConverter<ConvertedValue, String>() {
        override fun convert(value: ConvertedValue): String = value.raw
    }

    @JsonSerialize(converter = HolderToStringConverter::class)
    @JsonDeserialize(converter = StringToHolderConverter::class)
    data class ConvertedValue(val raw: String)

    class IntReader : ValueDeserializer<Int>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Int = p.string.toInt()
    }

    class IntWriter : ValueSerializer<Int>() {
        override fun serialize(value: Int, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString(value.toString())
        }
    }

    class CustomContainerOwner(
        @param:JsonDeserialize(contentUsing = IntReader::class)
        @field:JsonSerialize(contentUsing = IntWriter::class)
        val nums: List<Int>,
        @param:JsonDeserialize(contentUsing = IntReader::class)
        @field:JsonSerialize(contentUsing = IntWriter::class)
        val opt: Optional<Int>,
        val conv: ConvertedValue,
    )

    class DecimalCanonical(val amount: BigDecimal) {
        @JsonValue
        fun wire(): String = amount.stripTrailingZeros().toPlainString()

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(raw: String): DecimalCanonical = DecimalCanonical(BigDecimal(raw))
        }
    }

    @Test
    fun `variants handle discrete identities synthetic text containers and java rebuild edge cases`() {
        DeclaredTypeVariants.distinctCleanScalar(
            PairEnum::class.java,
            null,
            preferAlt = true
        ).assert().isEqualTo(PairEnum.TWO)
        DeclaredTypeVariants.distinctCleanScalar(
            PairEnum::class.java,
            PairEnum.ONE,
            preferAlt = false
        ).assert().isEqualTo(PairEnum.TWO)
        DeclaredTypeVariants.distinctCleanScalar(
            SingleEnum::class.java,
            SingleEnum.ONLY,
            preferAlt = false
        ).assert().isNull()

        DeclaredTypeVariants.isDiscreteIdentity(null).assert().isFalse()
        DeclaredTypeVariants.isDiscreteIdentity(Optional.empty<PairEnum>()).assert().isFalse()
        DeclaredTypeVariants.isDiscreteIdentity(Optional.of(PairEnum.ONE)).assert().isTrue()
        DeclaredTypeVariants.isDiscreteIdentity(emptyList<PairEnum>()).assert().isFalse()
        DeclaredTypeVariants.isDiscreteIdentity(listOf(PairEnum.ONE)).assert().isTrue()
        DeclaredTypeVariants.isDiscreteIdentity(emptyMap<String, PairEnum>()).assert().isFalse()
        DeclaredTypeVariants.isDiscreteIdentity(mapOf("k" to PairEnum.ONE)).assert().isTrue()
        DeclaredTypeVariants.isDiscreteIdentity(emptyArray<PairEnum>()).assert().isFalse()
        DeclaredTypeVariants.isDiscreteIdentity(arrayOf(PairEnum.ONE)).assert().isTrue()
        DeclaredTypeVariants.isDiscreteIdentity(SingletonMarker).assert().isTrue()
        DeclaredTypeVariants.isDiscreteIdentity("plain").assert().isFalse()

        DeclaredTypeVariants.valueContainsSyntheticText(Optional.empty<String>()).assert().isFalse()
        DeclaredTypeVariants.valueContainsSyntheticText(Optional.of("wowprobe1")).assert().isTrue()
        DeclaredTypeVariants.valueContainsSyntheticText(AtomicReference("wowprobe2")).assert().isTrue()
        DeclaredTypeVariants.valueContainsSyntheticText(arrayOf("x", "a-wow-probe")).assert().isTrue()
        DeclaredTypeVariants.valueContainsSyntheticText(mapOf("__wow_probe__" to 1)).assert().isTrue()
        DeclaredTypeVariants.valueContainsSyntheticText(mapOf("k" to "wowprobe1")).assert().isTrue()
        DeclaredTypeVariants.valueContainsSyntheticText(HolderWithSynthetics("wowprobe1")).assert().isTrue()
    }

    @Test
    fun `variants container wrapping alt strings java rebuild and missing any accessors`() {
        val strType = tf.constructType(String::class.java)
        val iterType = tf.constructParametricType(Iterable::class.java, String::class.java)
        val optType = tf.constructParametricType(Optional::class.java, String::class.java)
        val refType = tf.constructParametricType(AtomicReference::class.java, String::class.java)
        val arrType = tf.constructArrayType(String::class.java)
        val mapType = tf.constructMapType(Map::class.java, String::class.java, Int::class.javaObjectType)

        DeclaredTypeVariants.containerInnerType(strType).assert().isNull()
        DeclaredTypeVariants.containerInnerType(iterType).assert().isEqualTo(strType)
        DeclaredTypeVariants.wrapContainer(strType, DeclaredTypeSamples.Sample("a", true)).assert().isNull()
        DeclaredTypeVariants.wrapContainer(optType, DeclaredTypeSamples.Sample("a", true)).assert().isNotNull()
        DeclaredTypeVariants.wrapContainer(refType, DeclaredTypeSamples.Sample("a", true)).assert().isNotNull()
        DeclaredTypeVariants.wrapContainer(arrType, DeclaredTypeSamples.Sample("a", true)).assert().isNotNull()
        DeclaredTypeVariants.wrapContainer(iterType, DeclaredTypeSamples.Sample("a", true)).assert().isNotNull()
        DeclaredTypeVariants.wrapContainer(mapType, DeclaredTypeSamples.Sample(1, true)).assert().isNotNull()

        val javaStrings = DeclaredTypeVariants.altStringTypeSamples(
            tf.constructType(JavaDeclaredRecord.JavaStringCode::class.java)
        )
        javaStrings.assert().isNotEmpty()
        DeclaredTypeVariants.altStringTypeSamples(tf.constructType(PlainOwner::class.java)).assert().isEmpty()

        val twoType = tf.constructType(JavaDeclaredRecord.JavaTwoStrings::class.java)
        DeclaredTypeVariants.rebuildJavaWith(twoType, "missing", "v").assert().isNull()
        val recType = tf.constructType(JavaDeclaredRecord::class.java)
        DeclaredTypeVariants.rebuildJavaWith(recType, "missing", "v").assert().isNull()
        DeclaredTypeVariants.rebuildJavaWith(tf.constructType(PlainOwner::class.java), "id", "v").assert().isNull()

        val plainType = tf.constructType(PlainOwner::class.java)
        DeclaredTypeVariants.installAnyEntry(plainType, "k", DeclaredTypeSamples.Sample("v", true)).assert().isNull()
        DeclaredTypeVariants.readAnyEntry(PlainOwner(), "k").assert().isNull()
        val unbuilt = DeclaredTypeVariants.allPropertySamples(plainType, "missing", strType, null, emptyList())
        (unbuilt.single().sample is DeclaredTypeSamples.PropertySample.Unbuilt).assert().isTrue()
    }

    @Test
    fun `leaf variants and samples handle containers polymorphic values and java constants`() {
        val optType = tf.constructParametricType(Optional::class.java, String::class.java)
        val refType = tf.constructParametricType(AtomicReference::class.java, String::class.java)
        val arrType = tf.constructArrayType(String::class.java)
        val mapType = tf.constructMapType(Map::class.java, String::class.java, Int::class.javaObjectType)

        DeclaredTypeLeafVariants.leafVariants(optType, Optional.of("wowprobe1"), 0).variants.assert().isNotEmpty()
        DeclaredTypeLeafVariants.leafVariants(optType, Optional.empty<String>(), 0).variants.assert().isNotEmpty()
        DeclaredTypeLeafVariants.leafVariants(refType, AtomicReference("wowprobe1"), 0).variants.assert().isNotEmpty()
        DeclaredTypeLeafVariants.leafVariants(arrType, arrayOf("wowprobe1"), 0).variants.assert().isNotEmpty()
        DeclaredTypeLeafVariants.leafVariants(mapType, mapOf("wowprobe1" to 23), 0).variants.size.assert().isEqualTo(2)
        DeclaredTypeLeafVariants.leafVariants(
            tf.constructType(PolyVarBase::class.java),
            PolyVarSub("wowprobe1"),
            0,
        ).variants.assert().isNotEmpty()

        DeclaredTypeSamples.sample(tf.constructType(JavaDeclaredRecord.JavaConstantHolder::class.java))?.value
            .assert().isEqualTo(JavaDeclaredRecord.JavaConstantHolder.DEFAULT)
        DeclaredTypeSamples.sample(tf.constructArrayType(Unbuildable::class.java)).assert().isNotNull()
        DeclaredTypeSamples.sample(
            tf.constructParametricType(Iterable::class.java, String::class.java)
        ).assert().isNotNull()
        DeclaredTypeSamples.populateProperty(
            tf.constructType(PlainOwner::class.java),
            "missing",
            tf.constructType(String::class.java),
            null,
        )
            .let { (it is DeclaredTypeSamples.PropertySample.Unbuilt).assert().isTrue() }
        DeclaredTypeSamples.rebuildKotlinWith(
            tf.constructType(JavaDeclaredRecord::class.java),
            "code",
            "x"
        ).assert().isNull()
        DeclaredTypeSamples.rebuildKotlinWith(
            tf.constructType(PlainOwner::class.java),
            "missing",
            "x"
        ).assert().isNull()

        val reason = UnprobedClasses.unbuiltReason(tf.constructType(UnbuildableSealed::class.java))
        reason.assert().contains("Hidden")
    }

    @Test
    fun `fidelity handles java edge cases decimals polymorphic vars and unvaried subtrees`() {
        val mapper = StateJson.mapper
        val privType = tf.constructType(JavaDeclaredRecord.JavaPrivateChanged::class.java)
        val privSample = DeclaredTypeSamples.sample(privType)!!
        val privRes = DeclaredTypeFidelity.checkCustomMembers(privType, privType, false, mapper, privSample)
        (privRes is DeclaredTypeFidelity.MemberResult.Unprobed).assert().isTrue()

        val invType = tf.constructType(JavaDeclaredRecord.JavaInvariantRange::class.java)
        val invSample = DeclaredTypeSamples.Sample(JavaDeclaredRecord.JavaInvariantRange(23, 23), true)
        val invRes = DeclaredTypeFidelity.checkCustomMembers(invType, invType, false, mapper, invSample)
        (invRes is DeclaredTypeFidelity.MemberResult.Unprobed).assert().isTrue()

        val decType = tf.constructType(DecimalCanonical::class.java)
        val decSample = DeclaredTypeSamples.Sample(DecimalCanonical(BigDecimal("1.00")), true)
        val decRes = DeclaredTypeFidelity.checkCustomMembers(decType, decType, false, mapper, decSample)
        (decRes is DeclaredTypeFidelity.MemberResult.Preserved).assert().isTrue()

        val singleOwner = tf.constructType(SingleEnumOwner::class.java)
        val ownerVal = SingleEnumOwner()
        val propSens = DeclaredTypeFidelity.verifyPropertySubtree(
            command = false,
            ownerType = singleOwner,
            ownerInstance = ownerVal,
            internalName = "only",
            wireName = "only",
            propType = tf.constructType(SingleEnum::class.java),
            expectedValue = SingleEnum.ONLY,
            writtenJson = mapper.writeValueAsString(ownerVal),
            actualOwner = ownerVal,
            reader = mapper,
            trusted = true,
            unprobedKey = "k",
            unprobedLabel = "l",
        )
        (propSens is DeclaredTypeProbe.Outcome.Unprobed).assert().isTrue()

        val polyBase = tf.constructType(PolyVarBase::class.java)
        val polySub = tf.constructType(PolyVarSub::class.java)
        val polySample = DeclaredTypeSamples.Sample(PolyVarSub("wowprobe1"), true)
        val polyRes = DeclaredTypeFidelity.checkCustomMembers(polySub, polyBase, false, mapper, polySample)
        (polyRes is DeclaredTypeFidelity.MemberResult.Preserved || polyRes is DeclaredTypeFidelity.MemberResult.Unprobed)
            .assert().isTrue()
    }

    @Test
    fun `failure classifier detects custom container reference and converter readers`() {
        val mapper = StateJson.mapper
        val ownerType: JavaType = tf.constructType(CustomContainerOwner::class.java)
        val intMismatch = MismatchedInputException.from(null, Int::class.javaObjectType, "mismatch")
        val convMismatch = MismatchedInputException.from(null, ConvertedValue::class.java, "mismatch")
        val foreignMismatch = MismatchedInputException.from(null, BigDecimal::class.java, "foreign")
        DeclaredTypeFailures.isCustomReader(
            ownerType,
            mapper,
            "nums",
            tf.constructCollectionType(List::class.java, Int::class.javaObjectType),
            null,
            isAnyEntry = false,
            failure = intMismatch,
        ).assert().isTrue()
        DeclaredTypeFailures.isCustomReader(
            ownerType,
            mapper,
            "opt",
            tf.constructParametricType(Optional::class.java, Int::class.javaObjectType),
            null,
            isAnyEntry = false,
            failure = intMismatch,
        ).assert().isFalse()
        DeclaredTypeFailures.isCustomReader(
            ownerType,
            mapper,
            "opt",
            tf.constructParametricType(Optional::class.java, ConvertedValue::class.java),
            null,
            isAnyEntry = false,
            failure = convMismatch,
        ).assert().isFalse()
        DeclaredTypeFailures.isCustomReader(
            ownerType,
            mapper,
            "conv",
            tf.constructType(ConvertedValue::class.java),
            null,
            isAnyEntry = false,
            failure = convMismatch,
        ).assert().isFalse()
        DeclaredTypeFailures.isCustomReader(
            ownerType,
            mapper,
            "nums",
            tf.constructCollectionType(List::class.java, Int::class.javaObjectType),
            null,
            isAnyEntry = false,
            failure = foreignMismatch,
        ).assert().isFalse()
        DeclaredTypeFailures.isPathlessOwnerFailure(convMismatch).assert().isTrue()
        DeclaredTypeFailures.isPathlessOwnerFailure(IllegalArgumentException("plain")).assert().isFalse()
    }

    enum class EmptyEnum

    @JvmInline
    value class InlineCode(val raw: String)

    class SelfMap : LinkedHashMap<String, SelfMap>()

    class ListOwner(val id: String = "i", val tags: List<String> = emptyList())

    class RestrictedEnumOwner(val id: String = "i", val pair: PairEnum = PairEnum.ONE) {
        init {
            require(pair == PairEnum.ONE) { "only ONE" }
        }
    }

    class RestrictedStringOwner(val id: String = "i", val code: String = "only") {
        init {
            require(code == "only") { "fixed code" }
        }
    }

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

    class ThrowingWire {
        @JsonValue
        fun wire(): String = error("boom")
    }

    class MapPropertyOwner(val items: Map<Int, String>)

    @Test
    fun `samples and variants cover empty enum self map java ctors and failing installs`() {
        DeclaredTypeSamples.sample(tf.constructType(EmptyEnum::class.java)).assert().isNull()
        DeclaredTypeSamples.sample(tf.constructType(SelfMap::class.java)).assert().isNotNull()
        DeclaredTypeSamples.sample(tf.constructType(JavaDeclaredRecord.JavaMultiCtor::class.java)).assert().isNotNull()
        DeclaredTypeSamples.populateProperty(
            tf.constructType(ListOwner::class.java),
            "tags",
            tf.constructCollectionType(List::class.java, String::class.java),
            null,
        ).let { (it is DeclaredTypeSamples.PropertySample.Ready).assert().isTrue() }
        DeclaredTypeSamples.rebuildKotlinFrom(
            tf.constructType(PlainOwner::class.java),
            PlainOwner("keep-id", "t1"),
            "tag",
            "t2",
        ).let { (it as? PlainOwner)?.id.assert().isEqualTo("keep-id") }

        val restrictedType = tf.constructType(RestrictedEnumOwner::class.java)
        val enumSamples = DeclaredTypeVariants.allPropertySamples(
            restrictedType,
            "pair",
            tf.constructType(PairEnum::class.java),
            null,
            emptyList(),
        )
        enumSamples.any { it.sample is DeclaredTypeSamples.PropertySample.Unbuilt }.assert().isTrue()

        val strRestricted = tf.constructType(RestrictedStringOwner::class.java)
        DeclaredTypeVariants.altStringPropertySamples(
            strRestricted,
            "code",
            tf.constructType(String::class.java),
        ) { (it as RestrictedStringOwner).code }.assert().isEmpty()

        DeclaredTypeVariants.installAnyEntry(
            tf.constructType(Unbuildable::class.java),
            "k",
            DeclaredTypeSamples.Sample("v", true),
        ).assert().isNull()
        val singleInt = DeclaredTypeVariants.rebuildJavaWith(
            tf.constructType(JavaDeclaredRecord.JavaSingleInt::class.java),
            "other",
            99,
        )
        (singleInt?.value as? JavaDeclaredRecord.JavaSingleInt)?.count.assert().isEqualTo(99)
        DeclaredTypeVariants.rebuildJavaWith(
            tf.constructType(JavaDeclaredRecord.JavaThrowingCtor::class.java),
            "raw",
            "x",
        ).assert().isNull()
    }

    @Test
    fun `fidelity leaf variants and failures cover canonical java undecided mutable and map keys`() {
        val mapper = StateJson.mapper
        val canonType = tf.constructType(JavaDeclaredRecord.JavaCanonicalString::class.java)
        val canonSample = DeclaredTypeSamples.Sample(JavaDeclaredRecord.JavaCanonicalString("abc"), true)
        val canonRes = DeclaredTypeFidelity.checkCustomMembers(canonType, canonType, false, mapper, canonSample)
        (canonRes is DeclaredTypeFidelity.MemberResult.Preserved).assert().isTrue()

        val ignType = tf.constructType(JavaDeclaredRecord.JavaIgnoredParam::class.java)
        val ignSample = DeclaredTypeSamples.sample(ignType)!!
        val ignRes = DeclaredTypeFidelity.checkCustomMembers(ignType, ignType, false, mapper, ignSample)
        (ignRes is DeclaredTypeFidelity.MemberResult.Preserved).assert().isTrue()

        val mutType = tf.constructType(MutableUndecided::class.java)
        val mutSample = DeclaredTypeSamples.Sample(MutableUndecided(), true)
        val mutRes = DeclaredTypeFidelity.checkCustomMembers(mutType, mutType, false, mapper, mutSample)
        (mutRes is DeclaredTypeFidelity.MemberResult.Unprobed).assert().isTrue()

        val throwType = tf.constructType(ThrowingWire::class.java)
        val throwSample = DeclaredTypeSamples.Sample(ThrowingWire(), true)
        val throwRes = DeclaredTypeFidelity.checkCustomMembers(throwType, throwType, false, mapper, throwSample)
        (throwRes is DeclaredTypeFidelity.MemberResult.Unprobed).assert().isTrue()

        val strRestricted = tf.constructType(RestrictedStringOwner::class.java)
        val strVal = RestrictedStringOwner()
        val unbuiltAlt = DeclaredTypeFidelity.verifyPropertySubtree(
            command = false,
            ownerType = strRestricted,
            ownerInstance = strVal,
            internalName = "code",
            wireName = "code",
            propType = tf.constructType(String::class.java),
            expectedValue = "only",
            writtenJson = mapper.writeValueAsString(strVal),
            actualOwner = strVal,
            reader = mapper,
            trusted = true,
            unprobedKey = "k",
            unprobedLabel = "l",
        )
        (unbuiltAlt is DeclaredTypeProbe.Outcome.Unprobed).assert().isTrue()
    }

    @Test
    fun `leaf variants and failure classifiers cover unbuildable raw maps and value classes`() {
        val mapper = StateJson.mapper
        DeclaredTypeLeafVariants.leafVariants(tf.constructType(Unbuildable::class.java), null, 0)
            .hadUnvaried.assert().isTrue()
        DeclaredTypeLeafVariants.leafVariants(tf.constructArrayType(String::class.java), emptyArray<String>(), 0)
            .variants.assert().isNotEmpty()
        DeclaredTypeLeafVariants.leafVariants(tf.constructType(Map::class.java), mapOf("k" to "v"), 0)
            .variants.assert().isNotEmpty()
        DeclaredTypeLeafVariants.publicKotlinCtor(JavaDeclaredRecord::class.java).assert().isNull()

        val inlineType = tf.constructType(InlineCode::class.java)
        DeclaredTypeFailures.isCustomReader(
            inlineType,
            mapper,
            null,
            inlineType,
            null,
            isAnyEntry = false,
            failure = IllegalStateException("bad inline"),
        ).assert().isTrue()
        DeclaredTypeFailures.isCustomReader(
            inlineType,
            mapper,
            null,
            tf.constructType(String::class.java),
            null,
            isAnyEntry = true,
            failure = MismatchedInputException.from(null, String::class.java, "m"),
        ).assert().isTrue()
    }

    @Test
    fun `failure classifiers handle map keys synthetic text and missing reader exceptions`() {
        val mapper = StateJson.mapper
        val mapOwner = tf.constructType(MapPropertyOwner::class.java)
        val mapType = tf.constructMapType(Map::class.java, Int::class.javaObjectType, String::class.java)
        DeclaredTypeFailures.isCustomReader(
            mapOwner,
            mapper,
            "items",
            mapType,
            null,
            isAnyEntry = false,
            failure = MismatchedInputException.from(null, Int::class.javaObjectType, "key"),
        ).assert().isFalse()
        DeclaredTypeFailures.hasSyntheticTextForCodec(
            mapOf("__wow_probe__" to "plain"),
            mapOwner,
            mapper,
            "items",
            null,
            writing = false,
        ).assert().isFalse()

        val plainType = tf.constructType(PlainOwner::class.java)
        DeclaredTypeFailures.isMissingReaderFailure(NotImplementedError(), plainType, mapper, null, false)
            .assert().isTrue()
        DeclaredTypeFailures.isMissingReaderFailure(
            InvalidDefinitionException.from(null as JsonParser?, "def", plainType),
            plainType,
            mapper,
            null,
            false,
        ).assert().isTrue()
        DeclaredTypeFailures.isMissingReaderFailure(
            InvalidFormatException.from(null, "fmt", "x", Int::class.java),
            plainType,
            mapper,
            null,
            false,
        ).assert().isFalse()
        DeclaredTypeFailures.isMissingReaderFailure(
            MismatchedInputException.from(null, PlainOwner::class.java, "m"),
            plainType,
            mapper,
            null,
            isAnyEntry = true,
        ).assert().isFalse()
        DeclaredTypeFailures.isMissingReaderFailure(
            MismatchedInputException.from(null, PlainOwner::class.java, "m"),
            plainType,
            mapper,
            null,
            isAnyEntry = false,
        ).assert().isTrue()
    }

    class NonEmptyListOwner(val id: String = "i", var tags: List<String> = listOf("a"))

    class DropsEnumListOwner(val id: String = "i", pairs: List<PairEnum> = emptyList()) {
        val pairs: List<PairEnum> = if (pairs.size > 10) pairs else emptyList()
    }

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

    @Test
    fun `extra coverage for container distinct unpopulated install unchanged ctor val and leaf fallback`() {
        val mapper = StateJson.mapper
        DeclaredTypeVariants.distinctCleanScalar(PairEnum::class.java, PairEnum.TWO, false)
            .assert().isEqualTo(PairEnum.ONE)
        DeclaredTypeVariants.distinctCleanScalar(String::class.java, "other", false)
            .assert().isEqualTo("wowprobe1")
        DeclaredTypeVariants.isDiscreteIdentity(arrayOf("plain")).assert().isFalse()
        DeclaredTypeVariants.valueContainsSyntheticText(mapOf("k" to "plain")).assert().isFalse()
        DeclaredTypeVariants.valueContainsSyntheticText("plain").assert().isFalse()

        DeclaredTypeSamples.populateProperty(
            tf.constructType(NonEmptyListOwner::class.java),
            "tags",
            tf.constructCollectionType(List::class.java, String::class.java),
            null,
        ).let { (it is DeclaredTypeSamples.PropertySample.Ready).assert().isTrue() }

        val dropSamples = DeclaredTypeVariants.allPropertySamples(
            tf.constructType(DropsEnumListOwner::class.java),
            "pairs",
            tf.constructCollectionType(List::class.java, PairEnum::class.java),
            null,
            emptyList(),
        )
        dropSamples.all { it.sample is DeclaredTypeSamples.PropertySample.Unbuilt }.assert().isTrue()

        val fixedType = tf.constructType(FixedCtorVal::class.java)
        val fixedSample = DeclaredTypeSamples.Sample(FixedCtorVal("x"), true)
        val fixedRes = DeclaredTypeFidelity.checkCustomMembers(fixedType, fixedType, false, mapper, fixedSample)
        (fixedRes is DeclaredTypeFidelity.MemberResult.Preserved).assert().isTrue()

        DeclaredTypeLeafVariants.leafVariants(
            tf.constructCollectionType(List::class.java, String::class.java),
            "not-a-list",
            0,
        ).variants.assert().isNotEmpty()
        DeclaredTypeLeafVariants.leafVariants(
            tf.constructType(Unbuildable::class.java),
            Unbuildable.sample(),
            0,
        ).hadUnvaried.assert().isTrue()
    }
}
