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
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonKey
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.ValueClassPayloads.ANY_OBJECT
import me.ahoo.wow.manifest.tools.ValueClassPayloads.outcomeOf
import me.ahoo.wow.manifest.tools.ValueClassPayloads.readsBack
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.KeyDeserializer
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.deser.ContextualKeyDeserializer
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.ser.std.StdSerializer
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies #11159:
 * 1. Non-value-class polymorphic subtypes whose `@JsonValue` member returns another polymorphic type, a nullable type,
 *    or an `Optional`/`AtomicReference` reference are refused at Manifest build time, while non-colliding `@JsonValue`
 *    subtypes continue to build and round-trip.
 * 2. Map key types with a `@JsonKey` member whose deserialization disagrees with what `@JsonKey` writes are refused at
 *    build time, while matching `@JsonKey` readers (`@JsonCreator`, `KeyDeserializer`, identity constructor) pass.
 */
class JsonValueAndJsonKeyRoundTripRefusalsTest {
    data class Item(val sku: String)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Payment

    @JsonTypeName("card")
    data class Card(val number: String) : Payment

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Res<out T>

    @JsonTypeName("done")
    data class Done<T>
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: T) : Res<T>

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    sealed interface ArrayRes<out T>

    @JsonTypeName("done")
    data class ArrayDone<T>
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: T) : ArrayRes<T>

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface ObjectRes<out T>

    @JsonTypeName("done")
    data class ObjectDone<T>
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: T) : ObjectRes<T>

    /** Non-polymorphic wrapper written via `@JsonValue`. */
    data class Given<T>
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: T)

    data class MaybeGiven
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: Item?)

    abstract class Gives<T>(@get:JsonValue val value: T) {
        override fun equals(other: Any?): Boolean =
            other is Gives<*> && other.javaClass == javaClass && other.value == value

        override fun hashCode(): Int = value.hashCode()
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface InheritedMaybeRes

    @JsonTypeName("sub")
    class InheritedMaybeSub(value: Item?) : Gives<Item?>(value), InheritedMaybeRes {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(value: Item?): InheritedMaybeSub = InheritedMaybeSub(value)
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface NullEnumRes

    @JsonTypeName("flag")
    enum class NullValuedEnum(@get:JsonValue val wire: String?) : NullEnumRes {
        SET("set"),
        EMPTY(null),
    }

    /** Untyped sealed hierarchy whose subtype delegates to a polymorphic type via `@JsonValue`. */
    sealed interface OpenGiven

    data class SubGivenPayment
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val payment: Payment) : OpenGiven

    enum class StandaloneNullEnum(@get:JsonValue val wire: String?) {
        SET("set"),
        EMPTY(null),
    }

    enum class PlainEnum { A, B }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface CustomSerRes

    class CustomSerSubWriter : StdSerializer<CustomSerSub>(CustomSerSub::class.java) {
        override fun serialize(value: CustomSerSub, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writePOJOProperty("payment", value.payment)
            gen.writeEndObject()
        }

        override fun serializeWithType(
            value: CustomSerSub,
            gen: JsonGenerator,
            ctxt: SerializationContext,
            typeSer: TypeSerializer,
        ) {
            val typeId = typeSer.writeTypePrefix(
                gen,
                ctxt,
                typeSer.typeId(value, tools.jackson.core.JsonToken.START_OBJECT),
            )
            gen.writePOJOProperty("payment", value.payment)
            typeSer.writeTypeSuffix(gen, ctxt, typeId)
        }
    }

    class CustomSerSubReader : StdDeserializer<CustomSerSub>(CustomSerSub::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomSerSub {
            val tree = ctxt.readTree(p)
            val payment = ctxt.readTreeAsValue(tree.get("payment"), Payment::class.java)
            return CustomSerSub(payment)
        }
    }

    @JsonTypeName("custom")
    @JsonSerialize(using = CustomSerSubWriter::class)
    @JsonDeserialize(using = CustomSerSubReader::class)
    data class CustomSerSub(@get:JsonValue val payment: Payment) : CustomSerRes

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface UntypedRes<out T>

    @JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
    data class UntypedDone<T>
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: T) : UntypedRes<T>

    @Target(AnnotationTarget.FIELD)
    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes(JsonSubTypes.Type(Given::class, name = "given"))
    annotation class ListsGiven

    @Target(AnnotationTarget.FIELD)
    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "t")
    @JsonSubTypes(JsonSubTypes.Type(MaybeGiven::class, name = "maybe"))
    annotation class ListsMaybeGiven

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Settled

    @JsonTypeName("paid")
    data class PaidPayment(private val payment: Payment) : Settled {
        @JsonValue
        fun json(): Payment = payment

        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(payment: Payment): PaidPayment = PaidPayment(payment)
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface MaybeScalarRes

    @JsonTypeName("maybe")
    data class MaybeScalar
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: String?) : MaybeScalarRes

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface MaybeItemRes

    @JsonTypeName("maybe")
    data class MaybeItem
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: Item?) : MaybeItemRes

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface OptItemRes

    @JsonTypeName("opt")
    data class OptItem
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: Optional<Item>) : OptItemRes

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface RefItemRes

    @JsonTypeName("ref")
    data class RefItem
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(@get:JsonValue val value: AtomicReference<Item>) : RefItemRes

    // Gap 1 payload holders — bad shapes.
    data class OfPaymentRes(val v: Res<Payment>)
    data class OfPaymentDone(val v: Done<Payment>)
    data class OfCardRes(val v: Res<Card>)
    data class OfPaidPayment(val v: Settled)
    data class OfGivenPaymentRes(val v: Res<Given<Payment>>)
    data class OfDoneItemRes(val v: Res<Done<Item>>)
    data class OfPropertyTypedGivenPayment(@field:ListsGiven val v: Given<Payment>)
    data class OfArrayPaymentRes(val v: ArrayRes<Payment>)
    data class OfObjectPaymentRes(val v: ObjectRes<Payment>)
    data class OfNullableItemRes(val v: Res<Item?>)
    data class OfNullableItemListRes(val v: List<Res<Item?>>)
    data class OfNullableItemMapRes(val v: Map<String, Res<Item?>>)
    data class OfNullableItemDone(val v: Done<Item?>)
    data class OfNullableStringRes(val v: Res<String?>)
    data class OfMaybeScalar(val v: MaybeScalarRes)
    data class OfMaybeItem(val v: MaybeItemRes)
    data class OfInheritedMaybe(val v: InheritedMaybeRes)
    data class OfNullEnumRes(val v: NullEnumRes)
    data class OfDoneStandaloneNullEnumRes(val v: Res<StandaloneNullEnum>)
    data class OfDonePlainEnumRes(val v: Res<PlainEnum>)
    data class OfJavaNullablePoly(val v: JavaKeys.JavaPoly)
    data class OfDoneOpenGivenRes(val v: Res<OpenGiven>)
    data class OfOptionalResPayment(val v: Optional<Res<Payment>>)
    data class OfMaybeGivenRes(val v: Res<MaybeGiven>)
    data class OfGivenNullableRes(val v: Res<Given<Item?>>)
    data class OfPropertyTypedMaybeGiven(@field:ListsMaybeGiven val v: MaybeGiven)
    data class OfOptionalItemRes(val v: Res<Optional<Item>>)
    data class OfOptItem(val v: OptItemRes)
    data class OfRefItem(val v: RefItemRes)
    data class OfAtomicRefRes(val v: Res<AtomicReference<Item>>)
    data class OfGivenOptionalRes(val v: Res<Given<Optional<Item>>>)
    data class WriteOnlyBadRes(
        val id: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val secret: Res<Payment>,
    )

    // Gap 1 payload holders — valid shapes that MUST pass.
    data class OfItemRes(val v: Res<Item>)
    data class OfStringRes(val v: Res<String>)
    data class OfIntRes(val v: Res<Int>)
    data class OfListPaymentRes(val v: Res<List<Payment>>)
    data class OfMapPaymentRes(val v: Res<Map<String, Payment>>)
    data class OfGivenItemRes(val v: Res<Given<Item>>)
    data class OfUntypedGivenPayment(val v: Given<Payment>)
    data class OfUntypedMaybeGiven(val v: MaybeGiven)
    data class OfUntypedOptionalGiven(val v: Given<Optional<Item>>)
    data class OfCustomSerRes(val v: CustomSerRes)
    data class OfUntypedDonePayment(val v: UntypedDone<Payment>)

    // Gap 2 map-key shapes — mismatched (must be refused).
    data class PrefixedKey(val code: String) {
        @JsonKey
        fun wireKey(): String = "k:$code"
    }

    data class UpperKey(val code: String) {
        @JsonKey
        fun wireKey(): String = code.uppercase()
    }

    data class ConstantKey(val code: String) {
        @Suppress("FunctionOnlyReturningConstant")
        @JsonKey
        fun wireKey(): String = "fixed"
    }

    data class ConstantMultiKey(val code: String, val active: Boolean = true) {
        @Suppress("FunctionOnlyReturningConstant")
        @JsonKey
        fun wireKey(): String = "fixed"

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(key: String): ConstantMultiKey = ConstantMultiKey(key, active = true)
        }
    }

    data class MultiUpperKey(val code: String, val label: String) {
        @JsonKey
        fun wireKey(): String = code.uppercase()

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(key: String): MultiUpperKey = MultiUpperKey(key, "")
        }
    }

    data class ValidatedPrefixedKey(val code: String) {
        init {
            require(':' !in code) { "colon forbidden: $code" }
        }

        @JsonKey
        fun wireKey(): String = "k:$code"
    }

    data class BadIsoKey(val code: String) {
        init {
            require(code.length == 2) { "iso code must be 2 chars: $code" }
        }

        @JsonKey
        fun wireKey(): String = "iso:$code"
    }

    data class MismatchedCreatorKey(val code: String, val tag: String = "") {
        @JsonKey
        fun wireKey(): String = "a:$code"

        companion object {
            @JvmStatic
            @JsonCreator
            fun parse(key: String): MismatchedCreatorKey = MismatchedCreatorKey(key.removePrefix("b:"))
        }
    }

    data class LengthKey(val raw: String) {
        @JsonKey
        fun wireKey(): Int = raw.length
    }

    @JvmInline
    value class PrefixedValueKey(val code: String) {
        @JsonKey
        fun wireKey(): String = "v:$code"
    }

    class BadKeyDeserializer : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = BadDeserKey(key)
    }

    @JsonDeserialize(keyUsing = BadKeyDeserializer::class)
    data class BadDeserKey(val code: String) {
        @JsonKey
        fun wireKey(): String = "d:$code"
    }

    enum class MismatchedKeyedEnum(val wire: String) {
        ALPHA("a-1"),
        BETA("b-2"),
        ;

        @JsonKey
        fun wireKey(): String = wire
    }

    class WrongEnumKeyDeserializer : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = WrongReadEnum.BETA
    }

    @JsonDeserialize(keyUsing = WrongEnumKeyDeserializer::class)
    enum class WrongReadEnum(val wire: String) {
        ALPHA("a-1"),
        BETA("b-2"),
        ;

        @JsonKey
        fun wireKey(): String = wire
    }

    enum class ThrowingKeyedEnum {
        ALPHA,
        ;

        @JsonKey
        fun wireKey(): String = error("broken enum key")
    }

    data class ThrowingKey(val code: String) {
        @JsonKey
        fun wireKey(): String = error("broken key serializer: $code")
    }

    class NullReturningKeyDeserializer : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any? = null
    }

    @JsonDeserialize(keyUsing = NullReturningKeyDeserializer::class)
    data class NullReadKey(val code: String) {
        @JsonKey
        fun wireKey(): String = code
    }

    data class ReWriteFailKey(val code: String) {
        @JsonKey
        fun wireKey(): String {
            check(!code.startsWith("bad:")) { "cannot re-serialize $code" }
            return "bad:$code"
        }
    }

    data class UnconstructibleKey(val code: String) {
        init {
            require(code.startsWith("tok_strict_")) { "strict format: $code" }
        }

        @JsonKey
        fun wireKey(): String = code
    }

    class StringValueReader : ValueDeserializer<String>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String = p.string
    }

    // Gap 2 map-key shapes — valid (must pass).
    data class DirectPropKey(@get:JsonKey val code: String)

    data class IdentityFnKey(val code: String) {
        @JsonKey
        fun asKey(): String = code
    }

    data class IsoKey(val code: String) {
        init {
            require(code.length == 2) { "iso code must be 2 chars: $code" }
        }

        @JsonKey
        fun wireKey(): String = code
    }

    class CanonicalKey(raw: String) {
        val code: String = raw.trim().lowercase()

        @JsonKey
        fun wireKey(): String = code

        override fun equals(other: Any?): Boolean = other is CanonicalKey && other.code == code

        override fun hashCode(): Int = code.hashCode()
    }

    data class MatchingCreatorKey(val code: String) {
        @JsonKey
        fun wireKey(): String = "k:$code"

        companion object {
            @JvmStatic
            @JsonCreator
            fun fromKey(key: String): MatchingCreatorKey = MatchingCreatorKey(key.removePrefix("k:"))
        }
    }

    class MatchingKeyDeserializer : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any =
            MatchingDeserKey(key.removePrefix("m:"))
    }

    @JsonDeserialize(keyUsing = MatchingKeyDeserializer::class)
    data class MatchingDeserKey(val code: String) {
        @JsonKey
        fun wireKey(): String = "m:$code"
    }

    enum class MatchingKeyedEnum(@get:JsonValue val wire: String) {
        ALPHA("a-1"),
        BETA("b-2"),
        ;

        @JsonKey
        fun wireKey(): String = wire
    }

    class MatchingPropertyKeyDeserializer : KeyDeserializer(), ContextualKeyDeserializer {
        override fun createContextual(ctxt: DeserializationContext, property: BeanProperty?): KeyDeserializer = this

        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any =
            PrefixedKey(key.removePrefix("k:"))
    }

    class CustomMapElementReader : ValueDeserializer<Map<PrefixedKey, String>>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Map<PrefixedKey, String> {
            p.skipChildren()
            return emptyMap()
        }
    }

    class PrivateKey private constructor(val code: String) {
        @JsonKey
        fun wireKey(): String = code

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(key: String): PrivateKey = PrivateKey(key)
        }
    }

    data class StateWithPrivateKey(val entries: Map<PrivateKey, String>)

    data class StateWithCustomElementListOfMaps(
        @param:JsonDeserialize(contentUsing = CustomMapElementReader::class)
        val groups: List<Map<PrefixedKey, String>>,
    )

    class CustomKeySer : ValueSerializer<PrefixedKey>() {
        override fun serialize(value: PrefixedKey, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeName("p:${value.code}")
        }
    }

    class CustomKeyDeser : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any =
            PrefixedKey(key.removePrefix("p:"))
    }

    class CustomOwnerReader : StdDeserializer<CustomOwnerWithBadKey>(CustomOwnerWithBadKey::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomOwnerWithBadKey {
            p.skipChildren()
            return CustomOwnerWithBadKey(emptyMap())
        }
    }

    @JsonDeserialize(using = CustomOwnerReader::class)
    data class CustomOwnerWithBadKey(val entries: Map<PrefixedKey, String>)

    data class StateWithPrefixedKey(val entries: Map<PrefixedKey, String>)
    data class StateWithNestedPrefixedKey(val groups: List<Map<PrefixedKey, String>>)
    data class StateWithOuterKeyUsingAndInnerBadKey(
        @param:JsonDeserialize(keyUsing = MatchingKeyDeserializer::class)
        val nested: Map<MatchingDeserKey, Map<PrefixedKey, String>>,
    )
    data class StateWithContentUsingAndBadKey(
        @param:JsonDeserialize(contentUsing = StringValueReader::class)
        val entries: Map<PrefixedKey, String>,
    )
    data class StateWithUpperKey(val entries: Map<UpperKey, String>)
    data class StateWithConstantKey(val entries: Map<ConstantKey, String>)
    data class StateWithConstantMultiKey(val entries: Map<ConstantMultiKey, String>)
    data class StateWithMultiUpperKey(val entries: Map<MultiUpperKey, String>)
    data class StateWithValidatedPrefixedKey(val entries: Map<ValidatedPrefixedKey, String>)
    data class StateWithBadIsoKey(val entries: Map<BadIsoKey, String>)
    data class StateWithMismatchedCreatorKey(val entries: Map<MismatchedCreatorKey, String>)
    data class StateWithLengthKey(val entries: Map<LengthKey, String>)
    data class StateWithPrefixedValueKey(val entries: Map<PrefixedValueKey, String>)
    data class StateWithBadDeserKey(val entries: Map<BadDeserKey, String>)
    data class StateWithMismatchedEnumKey(val entries: Map<MismatchedKeyedEnum, String>)
    data class StateWithWrongReadEnumKey(val entries: Map<WrongReadEnum, String>)
    data class StateWithThrowingEnumKey(val entries: Map<ThrowingKeyedEnum, String>)
    data class StateWithThrowingKey(val entries: Map<ThrowingKey, String>)
    data class StateWithNullReadKey(val entries: Map<NullReadKey, String>)
    data class StateWithReWriteFailKey(val entries: Map<ReWriteFailKey, String>)
    data class StateWithMismatchedJavaKey(val entries: Map<JavaKeys.MismatchedOnMethod, String>)
    data class StateWithConstantJavaKey(val entries: Map<JavaKeys.ConstantMulti, String>)
    data class StateWithUnconstructibleKey(val entries: Map<UnconstructibleKey, String>)
    data class StateWithComputedPrefixedKey(val id: String) {
        val computed: Map<PrefixedKey, String> get() = emptyMap()
    }

    data class StateWithDirectPropKey(val entries: Map<DirectPropKey, String>)
    data class StateWithIdentityFnKey(val entries: Map<IdentityFnKey, String>)
    data class StateWithIsoKey(val entries: Map<IsoKey, String>)
    data class StateWithCanonicalKey(val entries: Map<CanonicalKey, String>)
    data class StateWithMatchingCreatorKey(val entries: Map<MatchingCreatorKey, String>)
    data class StateWithMatchingDeserKey(val entries: Map<MatchingDeserKey, String>)
    data class StateWithMatchingEnumKey(val entries: Map<MatchingKeyedEnum, String>)
    data class StateWithPropertyKeyDeserializer(
        @param:JsonDeserialize(keyUsing = MatchingPropertyKeyDeserializer::class)
        val entries: Map<PrefixedKey, String>,
    )
    data class StateWithCustomKeyPair(
        @get:JsonSerialize(keyUsing = CustomKeySer::class)
        @param:JsonDeserialize(keyUsing = CustomKeyDeser::class)
        val entries: Map<PrefixedKey, String>,
    )

    @Test
    fun `Jackson round-trip ground truth for Gap 1 and Gap 2`() {
        // Gap 1 ground truth: colliding / nullable / reference @JsonValue on polymorphic subtypes fail round-trip.
        readsBack(OfPaymentRes(Done(Card("4111")))).assert().isFalse()
        readsBack(OfPaymentDone(Done(Card("4111")))).assert().isFalse()
        readsBack(OfCardRes(Done(Card("4111")))).assert().isFalse()
        readsBack(OfPaidPayment(PaidPayment(Card("4111")))).assert().isFalse()
        readsBack(OfGivenPaymentRes(Done(Given(Card("4111"))))).assert().isFalse()
        readsBack(OfDoneItemRes(Done(Done(Item("s"))))).assert().isFalse()
        readsBack(OfPropertyTypedGivenPayment(Given(Card("4111")))).assert().isFalse()
        readsBack(OfArrayPaymentRes(ArrayDone(Card("4111")))).assert().isFalse()
        readsBack(OfObjectPaymentRes(ObjectDone(Card("4111")))).assert().isFalse()
        readsBack(OfNullableItemRes(Done(null))).assert().isFalse()
        readsBack(OfNullableItemDone(Done(null))).assert().isFalse()
        readsBack(OfNullableStringRes(Done(null))).assert().isFalse()
        readsBack(OfMaybeScalar(MaybeScalar(null))).assert().isFalse()
        readsBack(OfMaybeItem(MaybeItem(null))).assert().isFalse()
        readsBack(OfInheritedMaybe(InheritedMaybeSub(null))).assert().isFalse()
        readsBack(OfNullEnumRes(NullValuedEnum.EMPTY)).assert().isFalse()
        readsBack(OfMaybeGivenRes(Done(MaybeGiven(null)))).assert().isFalse()
        readsBack(OfGivenNullableRes(Done(Given(null)))).assert().isFalse()
        readsBack(OfPropertyTypedMaybeGiven(MaybeGiven(null))).assert().isFalse()
        readsBack(OfOptionalItemRes(Done(Optional.empty()))).assert().isFalse()
        readsBack(OfOptItem(OptItem(Optional.empty()))).assert().isFalse()
        readsBack(OfRefItem(RefItem(AtomicReference(null)))).assert().isFalse()
        readsBack(OfAtomicRefRes(Done(AtomicReference(null)))).assert().isFalse()
        readsBack(OfGivenOptionalRes(Done(Given(Optional.empty())))).assert().isFalse()

        // Gap 1 valid shapes round-trip cleanly.
        readsBack(OfItemRes(Done(Item("s")))).assert().isTrue()
        readsBack(OfStringRes(Done("a"))).assert().isTrue()
        readsBack(OfIntRes(Done(7))).assert().isTrue()
        readsBack(OfListPaymentRes(Done(listOf(Card("4111"))))).assert().isTrue()
        readsBack(OfMapPaymentRes(Done(mapOf("a" to Card("4111"))))).assert().isTrue()
        readsBack(OfGivenItemRes(Done(Given(Item("s"))))).assert().isTrue()
        readsBack(OfUntypedGivenPayment(Given(Card("4111")))).assert().isTrue()
        readsBack(OfUntypedMaybeGiven(MaybeGiven(Item("s")))).assert().isTrue()
        readsBack(OfUntypedOptionalGiven(Given(Optional.of(Item("s"))))).assert().isTrue()
        readsBack(OfCustomSerRes(CustomSerSub(Card("4111")))).assert().isTrue()
        readsBack(OfUntypedDonePayment(UntypedDone(Card("4111")))).assert().isTrue()

        // Gap 2 ground truth: mismatched @JsonKey fails round-trip; matching ones succeed.
        readsBack(StateWithPrefixedKey(mapOf(PrefixedKey("abc") to "v"))).assert().isFalse()
        readsBack(StateWithUpperKey(mapOf(UpperKey("abc") to "v"))).assert().isFalse()
        readsBack(StateWithConstantKey(mapOf(ConstantKey("abc") to "v"))).assert().isFalse()
        readsBack(StateWithConstantMultiKey(mapOf(ConstantMultiKey("abc", true) to "v"))).assert().isFalse()
        readsBack(StateWithMultiUpperKey(mapOf(MultiUpperKey("abc", "lbl") to "v"))).assert().isFalse()
        readsBack(StateWithValidatedPrefixedKey(mapOf(ValidatedPrefixedKey("abc") to "v"))).assert().isFalse()
        readsBack(StateWithBadIsoKey(mapOf(BadIsoKey("US") to "v"))).assert().isFalse()
        readsBack(StateWithMismatchedCreatorKey(mapOf(MismatchedCreatorKey("abc") to "v"))).assert().isFalse()
        readsBack(StateWithLengthKey(mapOf(LengthKey("abc") to "v"))).assert().isFalse()
        readsBack(StateWithPrefixedValueKey(mapOf(PrefixedValueKey("abc") to "v"))).assert().isFalse()
        readsBack(StateWithBadDeserKey(mapOf(BadDeserKey("abc") to "v"))).assert().isFalse()
        readsBack(StateWithMismatchedEnumKey(mapOf(MismatchedKeyedEnum.ALPHA to "v"))).assert().isFalse()

        readsBack(StateWithDirectPropKey(mapOf(DirectPropKey("abc") to "v"))).assert().isTrue()
        readsBack(StateWithIdentityFnKey(mapOf(IdentityFnKey("abc") to "v"))).assert().isTrue()
        readsBack(StateWithIsoKey(mapOf(IsoKey("US") to "v"))).assert().isTrue()
        readsBack(StateWithCanonicalKey(mapOf(CanonicalKey("  AbC  ") to "v"))).assert().isTrue()
        readsBack(StateWithMatchingCreatorKey(mapOf(MatchingCreatorKey("abc") to "v"))).assert().isTrue()
        readsBack(StateWithMatchingDeserKey(mapOf(MatchingDeserKey("abc") to "v"))).assert().isTrue()
        readsBack(StateWithMatchingEnumKey(mapOf(MatchingKeyedEnum.ALPHA to "v"))).assert().isTrue()
        readsBack(StateWithPropertyKeyDeserializer(mapOf(PrefixedKey("abc") to "v"))).assert().isTrue()
        readsBack(StateWithCustomKeyPair(mapOf(PrefixedKey("abc") to "v"))).assert().isTrue()
    }

    @Test
    fun `Gap 1 - colliding or nullable or reference JsonValue on polymorphic subtype is refused across payloads`() {
        val doneOverrides = mapOf(Done::class.java.name to ANY_OBJECT)
        val givenOverrides = mapOf(Done::class.java.name to ANY_OBJECT, Given::class.java.name to ANY_OBJECT)
        val cases = listOf(
            OfPaymentRes::class.java to doneOverrides,
            OfPaymentRes::class.java to emptyMap(),
            OfPaymentDone::class.java to doneOverrides,
            OfCardRes::class.java to doneOverrides,
            OfPaidPayment::class.java to mapOf(PaidPayment::class.java.name to ANY_OBJECT),
            OfGivenPaymentRes::class.java to givenOverrides,
            OfDoneItemRes::class.java to doneOverrides,
            OfPropertyTypedGivenPayment::class.java to mapOf(Given::class.java.name to ANY_OBJECT),
            OfArrayPaymentRes::class.java to mapOf(ArrayDone::class.java.name to ANY_OBJECT),
            OfObjectPaymentRes::class.java to mapOf(ObjectDone::class.java.name to ANY_OBJECT),
            OfNullableItemRes::class.java to doneOverrides,
            OfNullableItemListRes::class.java to doneOverrides,
            OfNullableItemMapRes::class.java to doneOverrides,
            OfNullableItemDone::class.java to doneOverrides,
            OfNullableStringRes::class.java to doneOverrides,
            OfMaybeScalar::class.java to emptyMap(),
            OfMaybeItem::class.java to mapOf(MaybeItem::class.java.name to ANY_OBJECT),
            OfInheritedMaybe::class.java to mapOf(InheritedMaybeSub::class.java.name to ANY_OBJECT),
            OfNullEnumRes::class.java to emptyMap(),
            OfDoneStandaloneNullEnumRes::class.java to doneOverrides,
            OfJavaNullablePoly::class.java to emptyMap(),
            OfDoneOpenGivenRes::class.java to doneOverrides,
            OfOptionalResPayment::class.java to doneOverrides,
            OfMaybeGivenRes::class.java to mapOf(
                Done::class.java.name to ANY_OBJECT,
                MaybeGiven::class.java.name to ANY_OBJECT,
            ),
            OfGivenNullableRes::class.java to givenOverrides,
            OfPropertyTypedMaybeGiven::class.java to mapOf(MaybeGiven::class.java.name to ANY_OBJECT),
            OfOptionalItemRes::class.java to doneOverrides,
            OfOptItem::class.java to mapOf(OptItem::class.java.name to ANY_OBJECT),
            OfRefItem::class.java to mapOf(RefItem::class.java.name to ANY_OBJECT),
            OfAtomicRefRes::class.java to doneOverrides,
            OfGivenOptionalRes::class.java to givenOverrides,
        )
        val missed = buildList {
            for ((holder, overrides) in cases) {
                for (payload in ValueClassPayload.entries) {
                    val error = outcomeOf(holder, payload, overrides)
                    if (error == null || "Polymorphic subtypes whose @JsonValue" !in error) {
                        add("${holder.simpleName}:$payload (${error ?: "passed"})")
                    }
                }
            }
        }
        missed.assert().isEmpty()
        outcomeOf(WriteOnlyBadRes::class.java, ValueClassPayload.COMMAND, doneOverrides)
            .orEmpty().assert().contains("Polymorphic subtypes whose @JsonValue")
    }

    @Test
    fun `Gap 1 - non-colliding JsonValue on polymorphic subtype passes`() {
        val doneOverrides = mapOf(Done::class.java.name to ANY_OBJECT)
        val givenOverrides = mapOf(Done::class.java.name to ANY_OBJECT, Given::class.java.name to ANY_OBJECT)
        val valid = listOf(
            OfItemRes::class.java to doneOverrides,
            OfDonePlainEnumRes::class.java to doneOverrides,
            OfStringRes::class.java to doneOverrides,
            OfIntRes::class.java to doneOverrides,
            OfListPaymentRes::class.java to doneOverrides,
            OfMapPaymentRes::class.java to doneOverrides,
            OfGivenItemRes::class.java to givenOverrides,
            OfUntypedGivenPayment::class.java to mapOf(Given::class.java.name to ANY_OBJECT),
            OfUntypedMaybeGiven::class.java to mapOf(MaybeGiven::class.java.name to ANY_OBJECT),
            OfUntypedOptionalGiven::class.java to mapOf(Given::class.java.name to ANY_OBJECT),
            OfCustomSerRes::class.java to mapOf(CustomSerSub::class.java.name to ANY_OBJECT),
            OfUntypedDonePayment::class.java to mapOf(UntypedDone::class.java.name to ANY_OBJECT),
        )
        for ((holder, overrides) in valid) {
            for (payload in ValueClassPayload.entries) {
                outcomeOf(holder, payload, overrides)
                    .assert()
                    .describedAs("${holder.simpleName} as $payload")
                    .isNull()
            }
        }
    }

    @Test
    fun `Gap 2 - mismatched JsonKey map-key readers are refused on readable payloads`() {
        val mismatched = listOf(
            StateWithPrefixedKey::class.java,
            StateWithNestedPrefixedKey::class.java,
            StateWithOuterKeyUsingAndInnerBadKey::class.java,
            StateWithContentUsingAndBadKey::class.java,
            StateWithUpperKey::class.java,
            StateWithConstantKey::class.java,
            StateWithConstantMultiKey::class.java,
            StateWithMultiUpperKey::class.java,
            StateWithValidatedPrefixedKey::class.java,
            StateWithBadIsoKey::class.java,
            StateWithMismatchedCreatorKey::class.java,
            StateWithLengthKey::class.java,
            StateWithPrefixedValueKey::class.java,
            StateWithBadDeserKey::class.java,
            StateWithMismatchedEnumKey::class.java,
            StateWithWrongReadEnumKey::class.java,
            StateWithThrowingEnumKey::class.java,
            StateWithThrowingKey::class.java,
            StateWithNullReadKey::class.java,
            StateWithReWriteFailKey::class.java,
            StateWithMismatchedJavaKey::class.java,
            StateWithConstantJavaKey::class.java,
        )
        val readPayloads = listOf(
            ValueClassPayload.STATE,
            ValueClassPayload.EVENT,
            ValueClassPayload.COMMAND,
            ValueClassPayload.REQUEST,
        )
        val missed = buildList {
            for (holder in mismatched) {
                for (payload in readPayloads) {
                    val error = outcomeOf(holder, payload)
                    if (error == null || "@JsonKey" !in error) {
                        add("${holder.simpleName}:$payload (${error ?: "passed"})")
                    }
                }
            }
        }
        missed.assert().isEmpty()
        // Write-only response, computed getter, and custom owner deserializer remain allowed.
        outcomeOf(StateWithPrefixedKey::class.java, ValueClassPayload.RESPONSE).assert().isNull()
        outcomeOf(StateWithComputedPrefixedKey::class.java, ValueClassPayload.STATE).assert().isNull()
        outcomeOf(CustomOwnerWithBadKey::class.java, ValueClassPayload.STATE).assert().isNull()
    }

    @Test
    fun `Gap 2 - matching JsonKey map-key readers pass`() {
        val valid = listOf(
            StateWithDirectPropKey::class.java,
            StateWithIdentityFnKey::class.java,
            StateWithIsoKey::class.java,
            StateWithCanonicalKey::class.java,
            StateWithMatchingCreatorKey::class.java,
            StateWithMatchingDeserKey::class.java,
            StateWithMatchingEnumKey::class.java,
            StateWithPropertyKeyDeserializer::class.java,
            StateWithCustomKeyPair::class.java,
            StateWithPrivateKey::class.java,
            StateWithCustomElementListOfMaps::class.java,
            StateWithUnconstructibleKey::class.java,
        )
        for (holder in valid) {
            for (payload in ValueClassPayload.entries) {
                outcomeOf(holder, payload)
                    .assert()
                    .describedAs("${holder.simpleName} as $payload")
                    .isNull()
            }
        }
    }
}
