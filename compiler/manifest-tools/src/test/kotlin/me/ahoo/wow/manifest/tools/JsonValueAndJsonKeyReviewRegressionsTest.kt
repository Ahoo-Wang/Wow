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

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonKey
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.JsonValueAndJsonKeyRoundTripRefusalsTest.Done
import me.ahoo.wow.manifest.tools.JsonValueAndJsonKeyRoundTripRefusalsTest.Item
import me.ahoo.wow.manifest.tools.JsonValueAndJsonKeyRoundTripRefusalsTest.Payment
import me.ahoo.wow.manifest.tools.JsonValueAndJsonKeyRoundTripRefusalsTest.PrefixedKey
import me.ahoo.wow.manifest.tools.JsonValueAndJsonKeyRoundTripRefusalsTest.Res
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.ValueClassPayloads.ANY_OBJECT
import me.ahoo.wow.manifest.tools.ValueClassPayloads.outcomeOf
import me.ahoo.wow.manifest.tools.ValueClassPayloads.readsBack
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.KeyDeserializer
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.deser.ContextualKeyDeserializer
import tools.jackson.databind.deser.SettableBeanProperty
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.util.StdConverter
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Edge-case and regression tests for #11159 covering R1 blind review findings (PJV-1..3, JK-1..9, TST-1).
 */
class JsonValueAndJsonKeyReviewRegressionsTest {
    // PJV-1: Recursive untyped @JsonValue hierarchy must not StackOverflowError.
    sealed interface Expr
    data class Lit(val n: Int) : Expr
    data class Group
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val of: Expr) : Expr

    data class OfExprRes(val v: Res<Expr>)

    // PJV-2: Kotlin @JsonValue function with inferred Java platform return type (String!).
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Slot

    @JsonTypeName("day")
    data class Day(private val date: LocalDate) : Slot {
        @JsonValue
        fun json() = date.format(DateTimeFormatter.ISO_LOCAL_DATE)

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(text: String): Day = Day(LocalDate.parse(text))
        }
    }

    data class OfSlot(val v: Slot)

    // PJV-3: Java generic @JsonValue subtype held with nullable vs non-null Kotlin type argument.
    data class OfJavaNullableDone(val v: JavaKeys.JavaRes<Item?>)
    data class OfJavaNonNullDone(val v: JavaKeys.JavaRes<Item>)

    // TST-1: @JsonAnyGetter / @JsonAnySetter holding Res<Payment>, plus AtomicReference<BareBox> value-class check.
    class AnyMapRes {
        private val entries = LinkedHashMap<String, Res<Payment>>()

        @JsonAnyGetter
        fun all(): Map<String, Res<Payment>> = entries

        @JsonAnySetter
        fun put(name: String, value: Res<Payment>) {
            entries[name] = value
        }
    }

    @JvmInline
    value class BareBox(val item: Item)

    data class OfAtomicBareBoxRes(val v: Res<AtomicReference<BareBox>>)

    // JK-1: Case-independent & whitespace/truncation/separator transforms.
    data class LowerKey(val code: String) {
        @JsonKey
        fun wireKey(): String = code.lowercase()
    }

    data class TrimKey(val code: String) {
        @JsonKey
        fun wireKey(): String = code.trim()
    }

    data class TakeKey(val code: String) {
        @JsonKey
        fun wireKey(): String = code.take(16)
    }

    data class StripDashKey(val code: String) {
        @JsonKey
        fun wireKey(): String = code.replace("-", "")
    }

    data class PublicNormalizingLowerKey(val code: String) {
        @JsonKey
        fun wireKey(): String = code

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): PublicNormalizingLowerKey = PublicNormalizingLowerKey(raw.trim().lowercase())
        }
    }

    data class PublicNormalizingUpperKey(val code: String) {
        @JsonKey
        fun wireKey(): String = code

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): PublicNormalizingUpperKey = PublicNormalizingUpperKey(raw.uppercase())
        }
    }

    // JK-2: Valid @JsonCreator validating format (digits / UUID / strict custom prefix).
    data class PhoneKey(val number: String) {
        @JsonKey
        fun wireKey(): String = number

        companion object {
            @JvmStatic
            @JsonCreator
            fun parse(raw: String): PhoneKey {
                require(raw.isNotEmpty() && raw.all(Char::isDigit)) { "digits only: $raw" }
                return PhoneKey(raw)
            }
        }
    }

    data class UuidCreatorKey(val id: String) {
        @JsonKey
        fun wireKey(): String = id

        companion object {
            @JvmStatic
            @JsonCreator
            fun parse(raw: String): UuidCreatorKey = UuidCreatorKey(UUID.fromString(raw).toString())
        }
    }

    data class StrictCreatorKey(val code: String) {
        @JsonKey
        fun wireKey(): String = code

        companion object {
            @JvmStatic
            @JsonCreator
            fun parse(raw: String): StrictCreatorKey {
                require(raw.startsWith("PH-")) { "prefix required: $raw" }
                return StrictCreatorKey(raw)
            }
        }
    }

    // JK-3: Multi-field key with idempotent transform on key field and matching non-key field.
    data class RegionKey(val code: String, val active: Boolean = true) {
        @JsonKey
        fun wireKey(): String = code.uppercase()

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(key: String): RegionKey = RegionKey(key)
        }
    }

    // JK-4: Nested object holding mismatched map under computed getter / custom reader vs readable property.
    data class KeyedView(val entries: Map<PrefixedKey, String>)

    data class ComputedViewState(val id: String) {
        val view: KeyedView get() = KeyedView(emptyMap())
    }

    class KeyedViewReader : StdDeserializer<KeyedView>(KeyedView::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): KeyedView {
            p.skipChildren()
            return KeyedView(emptyMap())
        }
    }

    data class CustomReadViewState(
        @param:JsonDeserialize(using = KeyedViewReader::class)
        val view: KeyedView,
    )

    class CustomOuterOwnerReader : StdDeserializer<CustomOuterOwnerState>(CustomOuterOwnerState::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomOuterOwnerState {
            p.skipChildren()
            return CustomOuterOwnerState(KeyedView(emptyMap()))
        }
    }

    @JsonDeserialize(using = CustomOuterOwnerReader::class)
    data class CustomOuterOwnerState(val view: KeyedView)

    data class ComputedThenReadableViewState(val readable: KeyedView) {
        val computed: KeyedView get() = KeyedView(emptyMap())
    }

    // JK-5: Map subclass with class-level @JsonDeserialize(using).
    class PrefixedBagReader : StdDeserializer<PrefixedBag>(PrefixedBag::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PrefixedBag {
            val tree = ctxt.readTree(p)
            val bag = PrefixedBag()
            tree.properties().forEach { (k, v) -> bag[PrefixedKey(k.removePrefix("k:"))] = v.asString() }
            return bag
        }
    }

    @JsonDeserialize(using = PrefixedBagReader::class)
    class PrefixedBag : LinkedHashMap<PrefixedKey, String>()

    class PrefixedBagConverter : StdConverter<Map<String, String>, ConvertedPrefixedBag>() {
        override fun convert(value: Map<String, String>): ConvertedPrefixedBag = ConvertedPrefixedBag().apply {
            value.forEach { (k, v) -> put(PrefixedKey(k.removePrefix("k:")), v) }
        }
    }

    @JsonDeserialize(converter = PrefixedBagConverter::class)
    class ConvertedPrefixedBag : LinkedHashMap<PrefixedKey, String>()

    data class StateWithPrefixedBag(val bag: PrefixedBag)
    data class StateWithConvertedPrefixedBag(val bag: ConvertedPrefixedBag)
    data class StateWithPrefixedBagList(val bags: List<PrefixedBag>)

    // JK-6: Property-level contextual KeyDeserializer reading an annotation from BeanProperty, plus throwing contextualizer.
    @Target(AnnotationTarget.FIELD, AnnotationTarget.VALUE_PARAMETER)
    @Retention(AnnotationRetention.RUNTIME)
    annotation class KeyPrefix(val value: String)

    class AnnotationPrefixKeyDeserializer(
        private val prefix: String = "",
    ) : KeyDeserializer(), ContextualKeyDeserializer {
        override fun createContextual(ctxt: DeserializationContext, property: BeanProperty?): KeyDeserializer {
            val ann = checkNotNull(property?.getAnnotation(KeyPrefix::class.java)) { "missing @KeyPrefix" }
            return AnnotationPrefixKeyDeserializer(ann.value)
        }

        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any =
            PrefixedKey(key.removePrefix(prefix))
    }

    data class StateWithContextualAnnotatedKeyDeser(
        @field:KeyPrefix("k:")
        @param:JsonDeserialize(keyUsing = AnnotationPrefixKeyDeserializer::class)
        val entries: Map<PrefixedKey, String>,
    )

    data class StateWithParamAnnotatedKeyDeser(
        @param:KeyPrefix("k:")
        @param:JsonDeserialize(keyUsing = AnnotationPrefixKeyDeserializer::class)
        val entries: Map<PrefixedKey, String>,
    )

    class FailingContextualKeyDeserializer : KeyDeserializer(), ContextualKeyDeserializer {
        override fun createContextual(ctxt: DeserializationContext, property: BeanProperty?): KeyDeserializer {
            if (property !is SettableBeanProperty) error("contextualization requires SettableBeanProperty")
            return this
        }

        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = PrefixedKey(key)
    }

    data class StateWithUncontextualizableKeyDeser(
        @param:JsonDeserialize(keyUsing = FailingContextualKeyDeserializer::class)
        val entries: Map<PrefixedKey, String>,
    )

    class FailingContextualKeySerializer : ValueSerializer<PrefixedKey>() {
        override fun createContextual(ctxt: SerializationContext, property: BeanProperty?): ValueSerializer<*> {
            if (property !is BeanPropertyWriter) error("key serializer contextualization requires BeanPropertyWriter")
            return this
        }

        override fun serialize(value: PrefixedKey, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeName(value.wireKey())
        }
    }

    data class StateWithUncontextualizableKeySer(
        @get:JsonSerialize(keyUsing = FailingContextualKeySerializer::class)
        val entries: Map<PrefixedKey, String>,
    )

    // JK-7: Sealed interface @JsonKey type with two concrete subtypes.
    class LossyPartyKeyReader : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = LossyUserKey(key)
    }

    @JsonDeserialize(keyUsing = LossyPartyKeyReader::class)
    sealed interface LossyPartyKey {
        @get:JsonKey
        val id: String
    }

    data class LossyUserKey(override val id: String) : LossyPartyKey
    data class LossyOrgKey(override val id: String) : LossyPartyKey
    data class StateWithLossyPartyKey(val entries: Map<LossyPartyKey, String>)

    class ExactPartyKeyReader : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any =
            if (key.startsWith("org:")) {
                ExactOrgKey(key.removePrefix("org:"))
            } else {
                ExactUserKey(key.removePrefix("usr:"))
            }
    }

    @JsonDeserialize(keyUsing = ExactPartyKeyReader::class)
    sealed interface ExactPartyKey {
        @JsonKey
        fun wireKey(): String
    }

    data class ExactUserKey(val id: String) : ExactPartyKey {
        override fun wireKey(): String = "usr:$id"
    }

    data class ExactOrgKey(val id: String) : ExactPartyKey {
        override fun wireKey(): String = "org:$id"
    }

    data class StateWithExactPartyKey(val entries: Map<ExactPartyKey, String>)

    // JK-9: Key whose toString() throws.
    class SecretToStringKey(val code: String) {
        @JsonKey
        fun wireKey(): String = code.uppercase()

        override fun equals(other: Any?): Boolean = other is SecretToStringKey && other.code == code
        override fun hashCode(): Int = code.hashCode()
        override fun toString(): String = error("keys must not be printed")
    }

    data class StateWithSecretToStringKey(val entries: Map<SecretToStringKey, String>)

    // Multi-field Kotlin & Java record keys plus partial-unconstructible sealed key and @JsonCreator constructor key.
    data class KotlinConstantMultiKey(val code: String, val tag: Int = 1, val note: String? = null) {
        @Suppress("FunctionOnlyReturningConstant")
        @JsonKey
        fun wireKey(): String = "fixed"

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): KotlinConstantMultiKey = KotlinConstantMultiKey(raw, 0, null)
        }
    }

    data class KotlinMultiFieldValidKey(val code: String, val tag: Int = 1, val note: String? = null) {
        @JsonKey
        fun wireKey(): String = code

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): KotlinMultiFieldValidKey = KotlinMultiFieldValidKey(raw, 0, null)
        }
    }

    class PartialSealedKeyReader : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = PartialValidLeaf(key)
    }

    @JsonDeserialize(keyUsing = PartialSealedKeyReader::class)
    sealed interface PartialSealedKey {
        @get:JsonKey
        val id: String
    }

    data class PartialValidLeaf(override val id: String) : PartialSealedKey
    class PartialPrivateLeaf private constructor(override val id: String, private val guard: Any) : PartialSealedKey {
        init {
            require(guard === Unit) { "unconstructible leaf" }
        }
    }

    data class CtorCreatorStrictKey(val code: String, val tag: Int) {
        @JsonCreator
        constructor(raw: String) : this(
            raw.also { require(it.startsWith("CK-")) { "prefix required" } },
            0,
        )

        @JsonKey
        fun wireKey(): String = code
    }

    data class StateWithKotlinConstantMultiKey(val entries: Map<KotlinConstantMultiKey, String>)
    data class StateWithKotlinMultiFieldValidKey(val entries: Map<KotlinMultiFieldValidKey, String>)
    data class StateWithJavaRecordKey(val entries: Map<JavaKeys.RecordKey, String>)
    data class StateWithJavaConstantRecordKey(val entries: Map<JavaKeys.ConstantRecordKey, String>)
    data class StateWithPartialSealedKey(val entries: Map<PartialSealedKey, String>)
    data class StateWithCtorCreatorStrictKey(val entries: Map<CtorCreatorStrictKey, String>)

    // Abstract key, untrusted private-ctor keys, optional/nullable param key, empty-field key, Java field poly.
    @JsonDeserialize(keyUsing = AbstractKeyReader::class)
    abstract class AbstractKey {
        @get:JsonKey
        abstract val id: String
    }

    class AbstractKeyReader : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = ConcreteAbstractKey(key)
    }

    data class ConcreteAbstractKey(override val id: String) : AbstractKey()

    class Opaque private constructor(private val marker: Any) {
        init {
            require(marker === Unit) { "unconstructible" }
        }
    }

    data class KeyWithOptionalOpaque(val code: String, val opt: Opaque? = null) {
        @JsonKey
        fun wireKey(): String = code

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): KeyWithOptionalOpaque = KeyWithOptionalOpaque(raw)
        }
    }

    data class KeyWithNullableOpaque(val code: String, val opt: Opaque?) {
        @JsonKey
        fun wireKey(): String = code

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): KeyWithNullableOpaque = KeyWithNullableOpaque(raw, null)
        }
    }

    class AnyGetterNestedMismatchedMap {
        private val entries = LinkedHashMap<String, Map<PrefixedKey, String>>()

        @JsonAnyGetter
        fun all(): Map<String, Map<PrefixedKey, String>> = entries

        @JsonAnySetter
        fun put(name: String, value: Map<PrefixedKey, String>) {
            entries[name] = value
        }
    }

    class NullReturningEnumKeyReader : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any? = null
    }

    @JsonDeserialize(keyUsing = NullReturningEnumKeyReader::class)
    enum class NullReadEnumKey(@get:JsonKey val code: String) {
        ALPHA("a"),
    }

    class StringReturningEnumKeyReader : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = key
    }

    @JsonDeserialize(keyUsing = StringReturningEnumKeyReader::class)
    enum class WrongTypeEnumKey(@get:JsonKey val code: String) {
        ALPHA("a"),
    }

    data class KeyWithRequiredOpaque(val code: String, val opt: Opaque) {
        @JsonKey
        fun wireKey(): String = code

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): KeyWithRequiredOpaque = error("factory: $raw")
        }
    }

    data class StateWithNullReadEnumKey(val entries: Map<NullReadEnumKey, String>)
    data class StateWithWrongTypeEnumKey(val entries: Map<WrongTypeEnumKey, String>)
    data class StateWithNullableOpaqueKey(val entries: Map<KeyWithNullableOpaque, String>)
    data class StateWithRequiredOpaqueKey(val entries: Map<KeyWithRequiredOpaque, String>)

    class UntrustedWriteKeyReader : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any =
            UntrustedThrowingWriteKey.create(key)
    }

    @JsonDeserialize(keyUsing = UntrustedWriteKeyReader::class)
    class UntrustedThrowingWriteKey private constructor(val code: String) {
        @JsonKey
        fun wireKey(): String = error("write failed")

        companion object {
            fun create(raw: String): UntrustedThrowingWriteKey = UntrustedThrowingWriteKey(raw)
        }
    }

    class UntrustedReadKeyReader : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = error("read failed: $key")
    }

    @JsonDeserialize(keyUsing = UntrustedReadKeyReader::class)
    class UntrustedThrowingReadKey private constructor(val code: String) {
        @JsonKey
        fun wireKey(): String = code
    }

    class UntrustedValidKeyReader : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = UntrustedValidKey.create(key)
    }

    @JsonDeserialize(keyUsing = UntrustedValidKeyReader::class)
    class UntrustedValidKey private constructor(val code: String) {
        @JsonKey
        fun wireKey(): String = code

        companion object {
            fun create(raw: String): UntrustedValidKey = UntrustedValidKey(raw)
        }
    }

    class EmptyFieldKey {
        @Suppress("FunctionOnlyReturningConstant")
        @JsonKey
        fun wireKey(): String = "only"

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): EmptyFieldKey {
                require(raw == "only") { "bad: $raw" }
                return EmptyFieldKey()
            }
        }
    }

    class PlainPrefixedBag : LinkedHashMap<PrefixedKey, String>()

    class PlainPrefixedBagReader : StdDeserializer<PlainPrefixedBag>(PlainPrefixedBag::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PlainPrefixedBag {
            val tree = ctxt.readTree(p)
            val bag = PlainPrefixedBag()
            tree.properties().forEach { (k, v) -> bag[PrefixedKey(k.removePrefix("k:"))] = v.asString() }
            return bag
        }
    }

    data class StateWithAbstractKey(val entries: Map<AbstractKey, String>)
    data class StateWithOptionalOpaqueKey(val entries: Map<KeyWithOptionalOpaque, String>)
    data class StateWithIntOnlyJavaKey(val entries: Map<JavaKeys.IntOnlyKey, String>)
    data class StateWithUntrustedWriteKey(val entries: Map<UntrustedThrowingWriteKey, String>)
    data class StateWithUntrustedReadKey(val entries: Map<UntrustedThrowingReadKey, String>)
    data class StateWithUntrustedValidKey(val entries: Map<UntrustedValidKey, String>)
    data class StateWithEmptyFieldKey(val entries: Map<EmptyFieldKey, String>)
    data class StateWithJavaFieldPoly(val v: JavaKeys.JavaFieldPoly)
    data class StateWithConvertedMapList(
        @param:JsonDeserialize(contentUsing = PlainPrefixedBagReader::class)
        val bags: List<PlainPrefixedBag>,
    )

    data class StateWithLowerKey(val entries: Map<LowerKey, String>)
    data class StateWithTrimKey(val entries: Map<TrimKey, String>)
    data class StateWithTakeKey(val entries: Map<TakeKey, String>)
    data class StateWithStripDashKey(val entries: Map<StripDashKey, String>)
    data class StateWithPublicNormalizingLowerKey(val entries: Map<PublicNormalizingLowerKey, String>)
    data class StateWithPublicNormalizingUpperKey(val entries: Map<PublicNormalizingUpperKey, String>)
    data class StateWithPhoneKey(val entries: Map<PhoneKey, String>)
    data class StateWithUuidCreatorKey(val entries: Map<UuidCreatorKey, String>)
    data class StateWithStrictCreatorKey(val entries: Map<StrictCreatorKey, String>)
    data class StateWithRegionKey(val entries: Map<RegionKey, String>)

    @Test
    fun `PJV-1 PJV-2 PJV-3 and TST-1 - recursive untyped hierarchy, platform return type, Java generic nullable, any-getter, AtomicReference`() {
        // PJV-1: Must terminate without StackOverflowError (fails normally on undescribed Expr/Group, not SOE).
        val exprOutcome =
            outcomeOf(OfExprRes::class.java, ValueClassPayload.STATE, mapOf(Done::class.java.name to ANY_OBJECT))
        exprOutcome.orEmpty().assert().doesNotContain("StackOverflow")

        // PJV-2: Platform return type String! on Kotlin @JsonValue passes and round-trips.
        readsBack(OfSlot(Day(LocalDate.of(2026, 5, 1)))).assert().isTrue()
        outcomeOf(OfSlot::class.java, ValueClassPayload.STATE).assert().isNull()

        // PJV-3: Java generic @JsonValue subtype with nullable Kotlin arg is refused; non-null passes.
        val javaDoneOverrides = mapOf(JavaKeys.JavaDone::class.java.name to ANY_OBJECT)
        outcomeOf(OfJavaNullableDone::class.java, ValueClassPayload.STATE, javaDoneOverrides)
            .orEmpty().assert().contains("Polymorphic subtypes whose @JsonValue")
        outcomeOf(OfJavaNonNullDone::class.java, ValueClassPayload.STATE, javaDoneOverrides).assert().isNull()

        // TST-1: @JsonAnyGetter / @JsonAnySetter holding Res<Payment> is refused.
        outcomeOf(AnyMapRes::class.java, ValueClassPayload.STATE, mapOf(Done::class.java.name to ANY_OBJECT))
            .orEmpty().assert().contains("Polymorphic subtypes whose @JsonValue")

        // TST-1: AtomicReference<BareBox> under Done is refused as writing bare null when empty.
        outcomeOf(OfAtomicBareBoxRes::class.java, ValueClassPayload.STATE, mapOf(Done::class.java.name to ANY_OBJECT))
            .orEmpty().assert().contains("writes bare null when empty")
    }

    @Test
    fun `JK-1 JK-3 JK-7 JK-9 - diverse text battery, multi-field key field check, sealed key subtypes, and safe error formatting`() {
        // Ground truth with mixed-case / whitespace / long / hyphenated / second-leaf values.
        readsBack(StateWithLowerKey(mapOf(LowerKey("ABC") to "v"))).assert().isFalse()
        readsBack(StateWithTrimKey(mapOf(TrimKey("  abc  ") to "v"))).assert().isFalse()
        readsBack(StateWithTakeKey(mapOf(TakeKey("12345678901234567890") to "v"))).assert().isFalse()
        readsBack(StateWithStripDashKey(mapOf(StripDashKey("a-b") to "v"))).assert().isFalse()
        readsBack(StateWithPublicNormalizingLowerKey(mapOf(PublicNormalizingLowerKey("ABC") to "v"))).assert().isFalse()
        readsBack(StateWithPublicNormalizingUpperKey(mapOf(PublicNormalizingUpperKey("abc") to "v"))).assert().isFalse()
        readsBack(StateWithRegionKey(mapOf(RegionKey("eu", true) to "v"))).assert().isFalse()
        readsBack(StateWithLossyPartyKey(mapOf(LossyOrgKey("o1") to "v"))).assert().isFalse()
        readsBack(StateWithExactPartyKey(mapOf(ExactUserKey("u1") to "a", ExactOrgKey("o1") to "b"))).assert().isTrue()

        val refused = listOf(
            StateWithLowerKey::class.java,
            StateWithTrimKey::class.java,
            StateWithTakeKey::class.java,
            StateWithStripDashKey::class.java,
            StateWithPublicNormalizingLowerKey::class.java,
            StateWithPublicNormalizingUpperKey::class.java,
            StateWithRegionKey::class.java,
            StateWithLossyPartyKey::class.java,
            StateWithSecretToStringKey::class.java,
        )
        val missed = refused.mapNotNull { holder ->
            val err = outcomeOf(holder, ValueClassPayload.STATE)
            if (err == null || "@JsonKey" !in err) "${holder.simpleName} (${err ?: "passed"})" else null
        }
        missed.assert().isEmpty()

        // Valid multi-leaf sealed key passes.
        outcomeOf(StateWithExactPartyKey::class.java, ValueClassPayload.STATE).assert().isNull()
    }

    @Test
    fun `JK-2 JK-4 JK-5 JK-6 JK-8 - format-validating creators, nested non-read owners, Map subclass, contextual keyUsing, and warnings`() {
        // JK-2: Format-validating creators (digits, UUID) pass with zero warnings.
        readsBack(StateWithPhoneKey(mapOf(PhoneKey("12345") to "v"))).assert().isTrue()
        readsBack(StateWithUuidCreatorKey(mapOf(UuidCreatorKey("00000000-0000-0000-0000-000000000001") to "v")))
            .assert().isTrue()
        val phoneWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), phoneWarnings::add)
            .complete(stateFragment(StateWithPhoneKey::class.java))
        phoneWarnings.assert().isEmpty()
        outcomeOf(StateWithUuidCreatorKey::class.java, ValueClassPayload.STATE).assert().isNull()

        // JK-2 + JK-8: Explicit creator rejecting all synthetic text warns instead of false-refusing.
        val strictWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), strictWarnings::add)
            .complete(stateFragment(StateWithStrictCreatorKey::class.java))
        strictWarnings.any { StrictCreatorKey::class.java.name in it && "@JsonKey" in it }.assert().isTrue()

        // JK-8: Unconstructible key warns once instead of silently passing.
        val unbuiltWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), unbuiltWarnings::add)
            .complete(stateFragment(JsonValueAndJsonKeyRoundTripRefusalsTest.StateWithUnconstructibleKey::class.java))
        unbuiltWarnings.any { "UnconstructibleKey" in it && "@JsonKey" in it }.assert().isTrue()

        // JK-4: Nested non-read owners pass; mixed computed + readable is still refused.
        outcomeOf(ComputedViewState::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(CustomReadViewState::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(CustomOuterOwnerState::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(ComputedThenReadableViewState::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("@JsonKey")

        // JK-5: Map subclass with class-level @JsonDeserialize(using/converter) passes.
        outcomeOf(StateWithPrefixedBag::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(StateWithConvertedPrefixedBag::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(StateWithPrefixedBagList::class.java, ValueClassPayload.STATE).assert().isNull()

        // JK-6: Contextual KeyDeserializer reading @KeyPrefix from merged BeanProperty passes; uncontextualizable warns.
        outcomeOf(StateWithContextualAnnotatedKeyDeser::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(StateWithParamAnnotatedKeyDeser::class.java, ValueClassPayload.STATE).assert().isNull()
        val ctxDeserWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), ctxDeserWarnings::add)
            .complete(stateFragment(StateWithUncontextualizableKeyDeser::class.java))
        ctxDeserWarnings.any { "contextualized" in it }.assert().isTrue()
        val ctxSerWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), ctxSerWarnings::add)
            .complete(stateFragment(StateWithUncontextualizableKeySer::class.java))
        ctxSerWarnings.any { "contextualized" in it }.assert().isTrue()
    }

    @Test
    fun `multi-field Kotlin and Java record keys, abstract keys, untrusted keys, and Java field nullability`() {
        // Multi-field Kotlin & Java record keys, partial-unconstructible sealed key, and @JsonCreator constructor key.
        outcomeOf(StateWithKotlinConstantMultiKey::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("same wire key")
        outcomeOf(StateWithKotlinMultiFieldValidKey::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(StateWithJavaRecordKey::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(StateWithJavaConstantRecordKey::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("same wire key")
        val partialWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), partialWarnings::add)
            .complete(stateFragment(StateWithPartialSealedKey::class.java))
        partialWarnings.any { "PartialPrivateLeaf" in it && "@JsonKey" in it }.assert().isTrue()
        val ctorWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), ctorWarnings::add)
            .complete(stateFragment(StateWithCtorCreatorStrictKey::class.java))
        ctorWarnings.any { "CtorCreatorStrictKey" in it && "@JsonKey" in it }.assert().isTrue()

        // Abstract key, int-only Java key, optional param, untrusted keys, empty key, Java @Nullable field.
        outcomeOf(StateWithAbstractKey::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(StateWithOptionalOpaqueKey::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(StateWithNullableOpaqueKey::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(AnyGetterNestedMismatchedMap::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("@JsonKey")
        outcomeOf(StateWithNullReadEnumKey::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("reads back as null")
        outcomeOf(StateWithWrongTypeEnumKey::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("reads back as java.lang.String")
        val requiredOpaqueWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), requiredOpaqueWarnings::add)
            .complete(stateFragment(StateWithRequiredOpaqueKey::class.java))
        requiredOpaqueWarnings.any { "KeyWithRequiredOpaque" in it }.assert().isTrue()
        outcomeOf(StateWithIntOnlyJavaKey::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(StateWithUntrustedValidKey::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(StateWithEmptyFieldKey::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(StateWithConvertedMapList::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(StateWithJavaFieldPoly::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("Polymorphic subtypes whose @JsonValue")
        val untrustedWriteWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), untrustedWriteWarnings::add)
            .complete(stateFragment(StateWithUntrustedWriteKey::class.java))
        untrustedWriteWarnings.any { "UntrustedThrowingWriteKey" in it }.assert().isTrue()
        val untrustedReadWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), untrustedReadWarnings::add)
            .complete(stateFragment(StateWithUntrustedReadKey::class.java))
        untrustedReadWarnings.any { "UntrustedThrowingReadKey" in it }.assert().isTrue()
    }

    // R2 JK-4: Property-level converter & contentConverter skipping vs pass-through converter carrying KeyedView.
    class KeyedViewConverter : StdConverter<String, KeyedView>() {
        override fun convert(value: String): KeyedView = KeyedView(mapOf(PrefixedKey(value) to value))
    }

    class PassThroughKeyedViewConverter : StdConverter<KeyedView, KeyedView>() {
        override fun convert(value: KeyedView): KeyedView = value
    }

    data class ConvertedViewState(
        @param:JsonDeserialize(converter = KeyedViewConverter::class)
        val view: KeyedView,
    )

    data class ContentConvertedViewListState(
        @param:JsonDeserialize(contentConverter = KeyedViewConverter::class)
        val views: List<KeyedView>,
    )

    data class PassThroughConvertedViewState(
        @param:JsonDeserialize(converter = PassThroughKeyedViewConverter::class)
        val view: KeyedView,
    )

    // R2 JK-10: Length-limited and date-parsing @JsonKey functions pass when at least one battery text writes & reads.
    data class LengthLimitedKey(val code: String) {
        @JsonKey
        fun wireKey(): String {
            require(code.length <= 16) { "too long" }
            return code
        }
    }

    data class DayKey(val day: String) {
        @JsonKey
        fun wireKey(): String = LocalDate.parse(day).format(DateTimeFormatter.BASIC_ISO_DATE)

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): DayKey = DayKey(LocalDate.parse(raw, DateTimeFormatter.BASIC_ISO_DATE).toString())
        }
    }

    data class StateWithLengthLimitedKey(val entries: Map<LengthLimitedKey, String>)
    data class StateWithDayKey(val entries: Map<DayKey, String>)

    // R2 JK-11: Private-ctor factory key, @JvmInline value class wrapped key, and mixed String + wrapped key.
    class PrivateEmailKey private constructor(val value: String) {
        @JsonKey
        fun wireKey(): String = value.lowercase()

        override fun equals(other: Any?): Boolean = other is PrivateEmailKey && other.value == value
        override fun hashCode(): Int = value.hashCode()

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): PrivateEmailKey = PrivateEmailKey(raw)
        }
    }

    @JvmInline
    value class SkuText(val value: String)

    data class WrappedSkuKey(val sku: SkuText) {
        @JsonKey
        fun wireKey(): String = sku.value.lowercase()

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): WrappedSkuKey = WrappedSkuKey(SkuText(raw))
        }
    }

    data class MixedWrappedSkuKey(val tag: String, val sku: SkuText) {
        @JsonKey
        fun wireKey(): String = "$tag:${sku.value.lowercase()}"

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): MixedWrappedSkuKey {
                val idx = raw.indexOf(':')
                return MixedWrappedSkuKey(raw.substring(0, idx), SkuText(raw.substring(idx + 1)))
            }
        }
    }

    data class StateWithPrivateEmailKey(val entries: Map<PrivateEmailKey, String>)
    data class StateWithWrappedSkuKey(val entries: Map<WrappedSkuKey, String>)
    data class StateWithMixedWrappedSkuKey(val entries: Map<MixedWrappedSkuKey, String>)

    // R2 JK-12: Validated multi-field key (CountryKey) refused via battery variation; unvaried changed field warns.
    data class CountryKey(val code: String, val active: Boolean = true) {
        init {
            require(code.length == 2) { "2-char country code required" }
        }

        @JsonKey
        fun wireKey(): String = code.lowercase()

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(key: String): CountryKey = CountryKey(key)
        }
    }

    data class UnvariedCountryKey(val code: String, val active: Boolean = true) {
        init {
            require(code == "US" || code == "us") { "only US allowed" }
        }

        @JsonKey
        fun wireKey(): String = code.lowercase()

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(key: String): UnvariedCountryKey = UnvariedCountryKey(key)
        }
    }

    data class WrappedMultiFieldKey(val sku: SkuText, val active: Boolean = true) {
        @JsonKey
        fun wireKey(): String = sku.value.lowercase()

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(key: String): WrappedMultiFieldKey = WrappedMultiFieldKey(SkuText(key))
        }
    }

    data class StateWithCountryKey(val entries: Map<CountryKey, String>)
    data class StateWithUnvariedCountryKey(val entries: Map<UnvariedCountryKey, String>)
    data class StateWithWrappedMultiFieldKey(val entries: Map<WrappedMultiFieldKey, String>)

    // R2 JK-13: Single-String constructor takes precedence over unannotated fromString in Jackson.
    data class RefKey(val code: String) {
        init {
            require(':' !in code) { "colon not allowed" }
        }

        @JsonKey
        fun wireKey(): String = "ref:$code"

        companion object {
            @JvmStatic
            fun fromString(text: String): RefKey = RefKey(text.removePrefix("ref:"))
        }
    }

    data class StateWithRefKey(val entries: Map<RefKey, String>)

    // R2 JK-13: DISABLED / PROPERTIES @JsonCreator and non-matching static helpers do not override valueOf(String).
    data class PropertiesAndValueOfKey
    @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
    constructor(val code: String, val tag: Int) {
        @JsonCreator(mode = JsonCreator.Mode.DISABLED)
        constructor(raw: String) : this(raw, 0)

        @JsonKey
        fun wireKey(): String = code

        companion object {
            @JvmStatic
            fun helper(n: Int): String = n.toString()

            @JvmStatic
            fun helperStr(raw: String): String = raw

            @JvmStatic
            fun parseCustom(raw: String): PropertiesAndValueOfKey = PropertiesAndValueOfKey(raw, 0)

            @JvmStatic
            @JsonCreator
            fun fromInt(n: Int): PropertiesAndValueOfKey = PropertiesAndValueOfKey("PV-$n", n)

            @Suppress("UnusedPrivateMember")
            @JvmStatic
            private fun hidden(raw: String): PropertiesAndValueOfKey = PropertiesAndValueOfKey(raw, 0)

            @JvmStatic
            fun valueOf(raw: String): PropertiesAndValueOfKey {
                require(raw.startsWith("PV-")) { "prefix required" }
                return PropertiesAndValueOfKey(raw, 0)
            }
        }
    }

    data class StateWithPropertiesAndValueOfKey(val entries: Map<PropertiesAndValueOfKey, String>)

    @Test
    fun `R2 regressions JK-4 JK-10 JK-11 JK-12 JK-13 and MSG-1`() {
        // JK-4: Property converter & contentConverter skipping KeyedView pass; pass-through converter stays refused.
        outcomeOf(ConvertedViewState::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(ContentConvertedViewListState::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(PassThroughConvertedViewState::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("@JsonKey")

        // JK-10: Validating/parsing @JsonKey functions pass with zero warnings.
        readsBack(StateWithLengthLimitedKey(mapOf(LengthLimitedKey("SKU-1") to "v"))).assert().isTrue()
        readsBack(StateWithDayKey(mapOf(DayKey("2025-01-02") to "v"))).assert().isTrue()
        val jk10Warnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), jk10Warnings::add)
            .complete(stateFragment(StateWithLengthLimitedKey::class.java))
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), jk10Warnings::add)
            .complete(stateFragment(StateWithDayKey::class.java))
        jk10Warnings.assert().isEmpty()

        // JK-11: Private-ctor factory, value-class wrapped, and mixed keys are refused; fallback-only text key warns.
        readsBack(StateWithPrivateEmailKey(mapOf(PrivateEmailKey.of("ABC") to "v"))).assert().isFalse()
        readsBack(StateWithWrappedSkuKey(mapOf(WrappedSkuKey(SkuText("ABC")) to "v"))).assert().isFalse()
        outcomeOf(StateWithPrivateEmailKey::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("@JsonKey sample key")
        outcomeOf(StateWithWrappedSkuKey::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("@JsonKey sample key")
        outcomeOf(StateWithMixedWrappedSkuKey::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("@JsonKey sample key")
        val fallbackWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), fallbackWarnings::add)
            .complete(stateFragment(StateWithUntrustedValidKey::class.java))
        fallbackWarnings.any { "UntrustedValidKey" in it && "fallback sample" in it }.assert().isTrue()

        // JK-12: CountryKey & WrappedMultiFieldKey refused; truly unvaried changed field warns instead of passing.
        readsBack(StateWithCountryKey(mapOf(CountryKey("US") to "v"))).assert().isFalse()
        outcomeOf(StateWithCountryKey::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("without preserving key field 'code'")
        outcomeOf(StateWithWrappedMultiFieldKey::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("without preserving key field 'sku'")
        val unvariedWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), unvariedWarnings::add)
            .complete(stateFragment(StateWithUnvariedCountryKey::class.java))
        unvariedWarnings.any { "UnvariedCountryKey" in it && "could not be varied" in it }.assert().isTrue()

        // JK-13 + MSG-1: Jackson uses single-String ctor before unannotated fromString, so RefKey fails and is refused.
        readsBack(StateWithRefKey(mapOf(RefKey("abc") to "v"))).assert().isFalse()
        outcomeOf(StateWithRefKey::class.java, ValueClassPayload.STATE).orEmpty().assert()
            .contains("@JsonKey sample key", "normalizing/validating in the key's constructor")
        val valueOfWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), valueOfWarnings::add)
            .complete(stateFragment(StateWithPropertiesAndValueOfKey::class.java))
        valueOfWarnings.any { "PropertiesAndValueOfKey" in it && "@JsonKey" in it }.assert().isTrue()
    }

    // Java record @JsonValue subtypes, inherited Java generic @JsonValue, star projection, and Id.NONE unions.
    data class OfJavaRecordPoly(val v: JavaKeys.JavaRecordPoly)
    data class OfNullableJavaRecordPoly(val v: JavaKeys.NullableJavaRecordPoly)
    data class OfJavaInheritedNullableDone(val v: JavaKeys.JavaInheritedRes<Item?>)
    data class OfJavaInheritedNonNullDone(val v: JavaKeys.JavaInheritedRes<Item>)
    data class OfJavaStarDone(val v: JavaKeys.JavaRes<*>)

    class NoneTypedUnionReader : StdDeserializer<NoneTypedUnion>(NoneTypedUnion::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NoneTypedUnion =
            NoneTypedPaymentSub(ctxt.readValue(p, Payment::class.java))
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
    @JsonDeserialize(using = NoneTypedUnionReader::class)
    sealed interface NoneTypedUnion

    data class NoneTypedPaymentSub
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val payment: Payment) : NoneTypedUnion

    data class OfNoneTypedUnion(val v: NoneTypedUnion)
    data class OfResNoneTypedUnion(val v: Res<NoneTypedUnion>)

    // Meta-annotated @JsonKey, contentConverter on List<Map>, optional contextual annotation, CharSequence & 2-arg creators.
    @Target(AnnotationTarget.FUNCTION)
    @Retention(AnnotationRetention.RUNTIME)
    @JacksonAnnotationsInside
    @JsonKey
    annotation class MetaJsonKey

    data class MetaPrefixedKey(val code: String) {
        @MetaJsonKey
        fun wireKey(): String = "m:$code"
    }

    class MetaPrefixedKeySer : ValueSerializer<MetaPrefixedKey>() {
        override fun serialize(value: MetaPrefixedKey, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeName(value.wireKey())
        }
    }

    data class StateWithMetaPrefixedKey(
        @get:JsonSerialize(keyUsing = MetaPrefixedKeySer::class)
        val entries: Map<MetaPrefixedKey, String>,
    )

    class MapElementConverter : StdConverter<JsonNode, PlainPrefixedBag>() {
        override fun convert(value: JsonNode): PlainPrefixedBag = PlainPrefixedBag().apply {
            value.properties().forEach { (k, v) -> put(PrefixedKey(k.removePrefix("k:")), v.asString()) }
        }
    }

    data class StateWithContentConvertedMapList(
        @param:JsonDeserialize(contentConverter = MapElementConverter::class)
        val groups: List<PlainPrefixedBag>,
    )

    class OptionalPrefixKeyDeserializer(
        private val prefix: String = "k:",
    ) : KeyDeserializer(), ContextualKeyDeserializer {
        override fun createContextual(ctxt: DeserializationContext, property: BeanProperty?): KeyDeserializer {
            val resolved = property?.getAnnotation(KeyPrefix::class.java)?.value ?: "k:"
            return OptionalPrefixKeyDeserializer(resolved)
        }

        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any =
            PrefixedKey(key.removePrefix(prefix))
    }

    data class StateWithDefaultContextualKeyDeser(
        @param:JsonDeserialize(keyUsing = OptionalPrefixKeyDeserializer::class)
        val entries: Map<PrefixedKey, String>,
    )

    data class TwoArgCreatorWithValueOfKey
    @JsonCreator
    constructor(val code: String, val tag: Int) {
        @JsonKey
        fun wireKey(): String = code

        companion object {
            @JvmStatic
            fun valueOf(raw: String): TwoArgCreatorWithValueOfKey {
                require(raw.startsWith("TV-")) { "prefix required" }
                return TwoArgCreatorWithValueOfKey(raw, 0)
            }
        }
    }

    data class StateWithTwoArgCreatorValueOfKey(val entries: Map<TwoArgCreatorWithValueOfKey, String>)

    // JsonKeySamples edge cases: mixed sealed leaves, body-declared fields, validated/unvaried wrapped fields,
    // JDK-field rejection, private-ctor factory nesting & priority, LocalDate fallback, deep wrappers, Java ctors.
    class MixedSealedKeyReader : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any =
            if (key.startsWith("n:")) {
                IntSealedLeaf(key.removePrefix("n:").toInt())
            } else {
                TextSealedLeaf(key.removePrefix("t:"))
            }
    }

    @JsonDeserialize(keyUsing = MixedSealedKeyReader::class)
    sealed interface MixedSealedKey {
        @JsonKey
        fun wireKey(): String
    }

    data class TextSealedLeaf(val id: String) : MixedSealedKey {
        override fun wireKey(): String = "t:$id"
    }

    data class IntSealedLeaf(val n: Int) : MixedSealedKey {
        override fun wireKey(): String = "n:$n"
    }

    data class StateWithMixedSealedKey(val entries: Map<MixedSealedKey, String>)

    class BodyFieldKey(val code: String) {
        var tag: String = "init"

        @JsonKey
        fun wireKey(): String = code

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): BodyFieldKey = BodyFieldKey(raw).apply { tag = "parsed" }
        }
    }

    data class StateWithBodyFieldKey(val entries: Map<BodyFieldKey, String>)

    @JvmInline
    value class IsoSku(val value: String) {
        init {
            require(value.length == 2) { "2-char iso sku required" }
        }
    }

    data class MultiFieldIsoSkuKey(val sku: IsoSku, val active: Boolean = true) {
        @JsonKey
        fun wireKey(): String = sku.value.lowercase()

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): MultiFieldIsoSkuKey = MultiFieldIsoSkuKey(IsoSku(raw))
        }
    }

    @JvmInline
    value class OnlyUsSku(val value: String) {
        init {
            require(value == "US" || value == "us") { "only US allowed" }
        }
    }

    data class UnvariedWrappedKey(val sku: OnlyUsSku, val active: Boolean = true) {
        @JsonKey
        fun wireKey(): String = sku.value.lowercase()

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): UnvariedWrappedKey = UnvariedWrappedKey(OnlyUsSku(raw))
        }
    }

    data class RestrictedIntMultiKey(val code: String, val seq: Int = 23) {
        init {
            require(seq == 23 || seq == 99) { "seq must be 23 or 99" }
        }

        @JsonKey
        fun wireKey(): String = code

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): RestrictedIntMultiKey = RestrictedIntMultiKey(raw, 99)
        }
    }

    class PrivateFactorySku private constructor(val raw: String) {
        override fun equals(other: Any?): Boolean = other is PrivateFactorySku && other.raw == raw
        override fun hashCode(): Int = raw.hashCode()

        companion object {
            @JvmStatic
            fun fromString(text: String): PrivateFactorySku = PrivateFactorySku(text)
        }
    }

    data class OuterPrivateSkuKey(val sku: PrivateFactorySku) {
        @JsonKey
        fun wireKey(): String = sku.raw.lowercase()

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): OuterPrivateSkuKey = OuterPrivateSkuKey(PrivateFactorySku.fromString(raw))
        }
    }

    data class LocalDateKey(val date: LocalDate) {
        @JsonKey
        fun wireKey(): String = date.toString()

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): LocalDateKey = LocalDateKey(LocalDate.parse(raw))
        }
    }

    data class DeepWrap1(val inner: String)
    data class DeepWrap2(val inner: DeepWrap1)
    data class DeepWrap3(val inner: DeepWrap2)
    data class DeepWrap4(val inner: DeepWrap3)

    data class DeepWrappedKey(val w: DeepWrap4) {
        @JsonKey
        fun wireKey(): String = w.inner.inner.inner.inner

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): DeepWrappedKey = DeepWrappedKey(DeepWrap4(DeepWrap3(DeepWrap2(DeepWrap1(raw)))))
        }
    }

    class PrivateFromStringKey private constructor(val code: String) {
        @JsonKey
        fun wireKey(): String = code.lowercase()

        override fun equals(other: Any?): Boolean = other is PrivateFromStringKey && other.code == code
        override fun hashCode(): Int = code.hashCode()

        companion object {
            @JvmStatic
            fun helperInt(n: Int): PrivateFromStringKey = PrivateFromStringKey(n.toString())

            @JvmStatic
            fun helperStr(raw: String): String = raw

            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DISABLED)
            fun disabled(raw: String): PrivateFromStringKey = PrivateFromStringKey(raw)

            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
            fun props(raw: String): PrivateFromStringKey = PrivateFromStringKey(raw)

            @JvmStatic
            fun parseCustom(raw: String): PrivateFromStringKey = PrivateFromStringKey(raw)

            @JvmStatic
            fun fromString(raw: String): PrivateFromStringKey = PrivateFromStringKey(raw)
        }
    }

    class PrivateNonFactoryKeyReader : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any =
            PrivateNonFactoryKey.parseCustom(key)
    }

    @JsonDeserialize(keyUsing = PrivateNonFactoryKeyReader::class)
    class PrivateNonFactoryKey private constructor(val code: String) {
        @JsonKey
        fun wireKey(): String = code

        companion object {
            @JvmStatic
            fun parseCustom(raw: String): PrivateNonFactoryKey = PrivateNonFactoryKey(raw)
        }
    }

    data class KeyWithUntrustedJavaHolder(val code: String, val holder: JavaKeys.OverloadedNullFieldKey) {
        @JsonKey
        fun wireKey(): String = code

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(raw: String): KeyWithUntrustedJavaHolder =
                KeyWithUntrustedJavaHolder(raw, JavaKeys.OverloadedNullFieldKey(raw))
        }
    }

    data class StateWithMultiFieldIsoSkuKey(val entries: Map<MultiFieldIsoSkuKey, String>)
    data class StateWithUnvariedWrappedKey(val entries: Map<UnvariedWrappedKey, String>)
    data class StateWithRestrictedIntMultiKey(val entries: Map<RestrictedIntMultiKey, String>)
    data class StateWithOuterPrivateSkuKey(val entries: Map<OuterPrivateSkuKey, String>)
    data class StateWithLocalDateKey(val entries: Map<LocalDateKey, String>)
    data class StateWithDeepWrappedKey(val entries: Map<DeepWrappedKey, String>)
    data class StateWithPrivateFromStringKey(val entries: Map<PrivateFromStringKey, String>)
    data class StateWithPrivateNonFactoryKey(val entries: Map<PrivateNonFactoryKey, String>)
    data class StateWithKeyWithUntrustedJavaHolder(val entries: Map<KeyWithUntrustedJavaHolder, String>)
    data class StateWithJavaValidatingIsoKey(val entries: Map<JavaKeys.ValidatingIsoKey, String>)
    data class StateWithJavaOverloadedNullFieldKey(val entries: Map<JavaKeys.OverloadedNullFieldKey, String>)
    data class StateWithJavaRenamedCtorParamKey(val entries: Map<JavaKeys.RenamedCtorParamKey, String>)

    @Test
    fun `Java record JsonValue subtypes, inherited Java generics, star projection, and Id NONE unions`() {
        // Non-null Java record @JsonValue subtype passes and round-trips; @Nullable record subtype is refused.
        readsBack(OfJavaRecordPoly(JavaKeys.NonNullJavaRecordSub("ok"))).assert().isTrue()
        outcomeOf(OfJavaRecordPoly::class.java, ValueClassPayload.STATE).assert().isNull()
        readsBack(OfNullableJavaRecordPoly(JavaKeys.NullableJavaRecordSub(null))).assert().isFalse()
        outcomeOf(OfNullableJavaRecordPoly::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("Polymorphic subtypes whose @JsonValue")

        // Inherited Java generic @JsonValue resolves Kotlin use-site nullability on superclass type parameter.
        val childOverrides = mapOf(JavaKeys.JavaChildDone::class.java.name to ANY_OBJECT)
        outcomeOf(OfJavaInheritedNullableDone::class.java, ValueClassPayload.STATE, childOverrides)
            .orEmpty().assert().contains("Polymorphic subtypes whose @JsonValue")
        outcomeOf(OfJavaInheritedNonNullDone::class.java, ValueClassPayload.STATE, childOverrides).assert().isNull()

        // Star-projected Java generic @JsonValue: unknown argument is currently not judged as nullable (known limit).
        readsBack(OfJavaStarDone(JavaKeys.JavaDone(null))).assert().isFalse()
        val javaDoneOverrides = mapOf(JavaKeys.JavaDone::class.java.name to ANY_OBJECT)
        outcomeOf(OfJavaStarDone::class.java, ValueClassPayload.STATE, javaDoneOverrides).assert().isNull()

        // @JsonTypeInfo(use = NONE) has no outer type id directly, but still collides when nested under a typed union.
        outcomeOf(
            OfNoneTypedUnion::class.java,
            ValueClassPayload.STATE,
            mapOf(
                NoneTypedUnion::class.java.name to ANY_OBJECT,
                NoneTypedPaymentSub::class.java.name to ANY_OBJECT,
            ),
        ).assert().isNull()
        outcomeOf(
            OfResNoneTypedUnion::class.java,
            ValueClassPayload.STATE,
            mapOf(
                Done::class.java.name to ANY_OBJECT,
                NoneTypedUnion::class.java.name to ANY_OBJECT,
                NoneTypedPaymentSub::class.java.name to ANY_OBJECT,
            ),
        ).orEmpty().assert().contains("Polymorphic subtypes whose @JsonValue")
    }

    @Test
    fun `meta-annotated JsonKey, contentConverter map lists, optional contextual annotations, and creator shapes`() {
        // Meta-annotated @JsonKey via @JacksonAnnotationsInside is detected by JsonKeyProbe via Jackson's introspector
        // (property-level keyUsing lifts MapKeys's text-key gate so the probe itself runs and refuses the mismatch).
        readsBack(StateWithMetaPrefixedKey(mapOf(MetaPrefixedKey("abc") to "v"))).assert().isFalse()
        outcomeOf(StateWithMetaPrefixedKey::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("@JsonKey sample key")

        // List<PlainPrefixedBag> read by contentConverter skips probing the converted map's key.
        val convertedBag = PlainPrefixedBag().apply { put(PrefixedKey("abc"), "v") }
        readsBack(StateWithContentConvertedMapList(listOf(convertedBag))).assert().isTrue()
        outcomeOf(StateWithContentConvertedMapList::class.java, ValueClassPayload.STATE).assert().isNull()

        // Contextual KeyDeserializer reading an optional absent annotation falls back cleanly and passes.
        readsBack(StateWithDefaultContextualKeyDeser(mapOf(PrefixedKey("abc") to "v"))).assert().isTrue()
        outcomeOf(StateWithDefaultContextualKeyDeser::class.java, ValueClassPayload.STATE).assert().isNull()

        // 2-arg @JsonCreator + valueOf(String) handles static factory inspection cleanly.
        val twoArgWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), twoArgWarnings::add)
            .complete(stateFragment(StateWithTwoArgCreatorValueOfKey::class.java))
        twoArgWarnings.any { "TwoArgCreatorWithValueOfKey" in it && "@JsonKey" in it }.assert().isTrue()
    }

    @Test
    fun `JsonKeySamples edge cases for mixed sealed leaves, wrapped fields, private factories, and Java constructors`() {
        // Sealed key with non-text leaf uses fallback sample without warnings.
        readsBack(StateWithMixedSealedKey(mapOf(TextSealedLeaf("a") to "1", IntSealedLeaf(7) to "2")))
            .assert().isTrue()
        val mixedWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), mixedWarnings::add)
            .complete(stateFragment(StateWithMixedSealedKey::class.java))
        mixedWarnings.assert().isEmpty()

        // Body-declared field mutated by creator emits variation warning; validated wrapped, private-factory, and fromString keys are refused.
        val bodyFieldWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), bodyFieldWarnings::add)
            .complete(stateFragment(StateWithBodyFieldKey::class.java))
        bodyFieldWarnings.any { "BodyFieldKey" in it && "could not be varied" in it }.assert().isTrue()
        readsBack(StateWithMultiFieldIsoSkuKey(mapOf(MultiFieldIsoSkuKey(IsoSku("US")) to "v"))).assert().isFalse()
        outcomeOf(StateWithMultiFieldIsoSkuKey::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("without preserving key field 'sku'")
        readsBack(StateWithOuterPrivateSkuKey(mapOf(OuterPrivateSkuKey(PrivateFactorySku.fromString("ABC")) to "v")))
            .assert().isFalse()
        outcomeOf(StateWithOuterPrivateSkuKey::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("@JsonKey sample key")
        readsBack(StateWithPrivateFromStringKey(mapOf(PrivateFromStringKey.fromString("ABC") to "v")))
            .assert().isFalse()
        outcomeOf(StateWithPrivateFromStringKey::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("@JsonKey sample key")

        // Unvaried wrapped field & restricted JDK int field emit variation warnings instead of silently passing.
        val unvariedWrappedWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), unvariedWrappedWarnings::add)
            .complete(stateFragment(StateWithUnvariedWrappedKey::class.java))
        unvariedWrappedWarnings.any { "UnvariedWrappedKey" in it && "could not be varied" in it }.assert().isTrue()

        val restrictedIntWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), restrictedIntWarnings::add)
            .complete(stateFragment(StateWithRestrictedIntMultiKey::class.java))
        restrictedIntWarnings.any { "RestrictedIntMultiKey" in it && "could not be varied" in it }.assert().isTrue()

        // LocalDate non-text fallback key passes with zero warnings; deep 4-level wrapper passes cleanly.
        readsBack(StateWithLocalDateKey(mapOf(LocalDateKey(LocalDate.of(2026, 5, 1)) to "v"))).assert().isTrue()
        val localDateWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), localDateWarnings::add)
            .complete(stateFragment(StateWithLocalDateKey::class.java))
        localDateWarnings.assert().isEmpty()
        val deepKey = DeepWrappedKey(DeepWrap4(DeepWrap3(DeepWrap2(DeepWrap1("a")))))
        readsBack(StateWithDeepWrappedKey(mapOf(deepKey to "v"))).assert().isTrue()
        outcomeOf(StateWithDeepWrappedKey::class.java, ValueClassPayload.STATE).assert().isNull()

        // Private key with only non-factory static helper warns on partial fallback.
        val nonFactoryWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), nonFactoryWarnings::add)
            .complete(stateFragment(StateWithPrivateNonFactoryKey::class.java))
        nonFactoryWarnings.any { "PrivateNonFactoryKey" in it && "fallback sample" in it }.assert().isTrue()

        // Java keys: validating constructor, overloaded unconstructible + null field, untrusted nested holder, and
        // renamed constructor param (known limit under -parameters: falls back to variation warning instead of refusal).
        readsBack(StateWithJavaValidatingIsoKey(mapOf(JavaKeys.ValidatingIsoKey("US") to "v"))).assert().isFalse()
        outcomeOf(StateWithJavaValidatingIsoKey::class.java, ValueClassPayload.STATE)
            .orEmpty().assert().contains("@JsonKey sample key")
        readsBack(StateWithJavaOverloadedNullFieldKey(mapOf(JavaKeys.OverloadedNullFieldKey("abc") to "v")))
            .assert().isTrue()
        outcomeOf(StateWithJavaOverloadedNullFieldKey::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(StateWithKeyWithUntrustedJavaHolder::class.java, ValueClassPayload.STATE).assert().isNull()
        readsBack(StateWithJavaRenamedCtorParamKey(mapOf(JavaKeys.RenamedCtorParamKey("ABC", 1) to "v")))
            .assert().isFalse()
        val renamedWarnings = mutableListOf<String>()
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels(), renamedWarnings::add)
            .complete(stateFragment(StateWithJavaRenamedCtorParamKey::class.java))
        renamedWarnings.any { "RenamedCtorParamKey" in it && "could not be varied" in it }.assert().isTrue()
    }
}
