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
import com.fasterxml.jackson.annotation.JsonKey
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.KeyDeserializer
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import java.util.Optional
import java.util.UUID

// The shapes of HolderShapesTest (#7833): each declared type that does not say what Wow's JSON writes of the value it
// holds, and those that do, then each held at each position, one class each (`<Type><Position>`); the sensitive value
// written being SENSITIVE.

/** An interface a sensitive value type implements: Jackson writes the value held, a string. */
interface HsCode

/** A sensitive value type over a string, held as [HsCode]. */
@Sensitive(SensitivityLevel.CONFIDENTIAL)
@JvmInline
value class HsSecret(val value: String) : HsCode

/** An interface of fewer properties than the class held. */
interface HsCardish {
    val holder: String
}

/** A card, held as [HsCardish]: its number is written at a name the interface does not declare. */
data class HsCard(override val holder: String, @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String) :
    HsCardish

/** An abstract class of fewer properties than the class held. */
abstract class HsBase {
    abstract val holder: String
}

/** A card, held as [HsBase]. */
data class HsBaseCard(override val holder: String, @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String) :
    HsBase()

/** A sealed type with no type id, one subclass of which adds a sensitive property. */
sealed interface HsSealed {
    val holder: String

    /** A card. */
    data class Card(override val holder: String, @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String) :
        HsSealed

    /** Paper: nothing more. */
    data class Paper(override val holder: String) : HsSealed
}

/** An interface Jackson is told to write as [HsAsCard]. */
@JsonSerialize(`as` = HsAsCard::class)
interface HsAs {
    val holder: String
}

/** A card, held as [HsAs]. */
data class HsAsCard(
    override val holder: String,
    @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String
) : HsAs

/** An interface Jackson is told to read as [HsReadCard]; written as the class held. */
@JsonDeserialize(`as` = HsReadCard::class)
interface HsRead {
    val holder: String
}

/** A card, held as [HsRead]. */
data class HsReadCard(override val holder: String, @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String) :
    HsRead

/** An interface whose type id writes none (`use = NONE`). */
@JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
interface HsUntyped {
    val holder: String
}

/** A card, held as [HsUntyped]. */
data class HsUntypedCard(
    override val holder: String,
    @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String
) :
    HsUntyped

/** An interface of a type id that lists its subtypes: described by them. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes(JsonSubTypes.Type(HsTypedCard::class))
interface HsTyped {
    val holder: String
}

/** A card, held as [HsTyped]. */
data class HsTypedCard(
    override val holder: String,
    @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String
) :
    HsTyped

/** A sealed type of a type id: described by its subclasses. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
sealed interface HsSealedTyped {
    /** A card. */
    data class Card(
        val holder: String,
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String
    ) : HsSealedTyped
}

/** An open class held as itself: described by its own properties (what a subclass adds is #7836's). */
open class HsOpenCard(val holder: String, @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String)

// HsCode
class HsCodeProperty(val sku: String, val v: HsCode)
class HsCodeNullable(val sku: String, val v: HsCode?)
class HsCodeComputed(val sku: String) {
    val v: HsCode get() = HsSecret(SENSITIVE)
}
class HsCodeList(val sku: String, val v: List<HsCode>)
class HsCodeSet(val sku: String, val v: Set<HsCode>)
class HsCodeArray(val sku: String, val v: Array<HsCode>)
class HsCodeMapValue(val sku: String, val v: Map<String, HsCode>)
class HsCodeMapKey(val sku: String, val v: Map<HsCode, String>)
class HsCodeNullableElement(val sku: String, val v: List<HsCode?>)
class HsCodeTypeArgument(val sku: String, val v: Page<HsCode>)
class HsCodeReference(val sku: String, val v: Optional<HsCode>)
class HsCodeExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, HsCode> get() = mapOf("a" to HsSecret(SENSITIVE))
}

// HsCardish
class HsCardishProperty(val sku: String, val v: HsCardish)
class HsCardishNullable(val sku: String, val v: HsCardish?)
class HsCardishComputed(val sku: String) {
    val v: HsCardish get() = HsCard("h", SENSITIVE)
}
class HsCardishList(val sku: String, val v: List<HsCardish>)
class HsCardishSet(val sku: String, val v: Set<HsCardish>)
class HsCardishArray(val sku: String, val v: Array<HsCardish>)
class HsCardishMapValue(val sku: String, val v: Map<String, HsCardish>)
class HsCardishMapKey(val sku: String, val v: Map<HsCardish, String>)
class HsCardishNullableElement(val sku: String, val v: List<HsCardish?>)
class HsCardishTypeArgument(val sku: String, val v: Page<HsCardish>)
class HsCardishReference(val sku: String, val v: Optional<HsCardish>)
class HsCardishExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, HsCardish> get() = mapOf("a" to HsCard("h", SENSITIVE))
}

// HsBase
class HsBaseProperty(val sku: String, val v: HsBase)
class HsBaseNullable(val sku: String, val v: HsBase?)
class HsBaseComputed(val sku: String) {
    val v: HsBase get() = HsBaseCard("h", SENSITIVE)
}
class HsBaseList(val sku: String, val v: List<HsBase>)
class HsBaseSet(val sku: String, val v: Set<HsBase>)
class HsBaseArray(val sku: String, val v: Array<HsBase>)
class HsBaseMapValue(val sku: String, val v: Map<String, HsBase>)
class HsBaseMapKey(val sku: String, val v: Map<HsBase, String>)
class HsBaseNullableElement(val sku: String, val v: List<HsBase?>)
class HsBaseTypeArgument(val sku: String, val v: Page<HsBase>)
class HsBaseReference(val sku: String, val v: Optional<HsBase>)
class HsBaseExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, HsBase> get() = mapOf("a" to HsBaseCard("h", SENSITIVE))
}

// HsSealed
class HsSealedProperty(val sku: String, val v: HsSealed)
class HsSealedNullable(val sku: String, val v: HsSealed?)
class HsSealedComputed(val sku: String) {
    val v: HsSealed get() = HsSealed.Card("h", SENSITIVE)
}
class HsSealedList(val sku: String, val v: List<HsSealed>)
class HsSealedSet(val sku: String, val v: Set<HsSealed>)
class HsSealedArray(val sku: String, val v: Array<HsSealed>)
class HsSealedMapValue(val sku: String, val v: Map<String, HsSealed>)
class HsSealedMapKey(val sku: String, val v: Map<HsSealed, String>)
class HsSealedNullableElement(val sku: String, val v: List<HsSealed?>)
class HsSealedTypeArgument(val sku: String, val v: Page<HsSealed>)
class HsSealedReference(val sku: String, val v: Optional<HsSealed>)
class HsSealedExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, HsSealed> get() = mapOf("a" to HsSealed.Card("h", SENSITIVE))
}

// HsAs
class HsAsProperty(val sku: String, val v: HsAs)
class HsAsNullable(val sku: String, val v: HsAs?)
class HsAsComputed(val sku: String) {
    val v: HsAs get() = HsAsCard("h", SENSITIVE)
}
class HsAsList(val sku: String, val v: List<HsAs>)
class HsAsSet(val sku: String, val v: Set<HsAs>)
class HsAsArray(val sku: String, val v: Array<HsAs>)
class HsAsMapValue(val sku: String, val v: Map<String, HsAs>)
class HsAsMapKey(val sku: String, val v: Map<HsAs, String>)
class HsAsNullableElement(val sku: String, val v: List<HsAs?>)
class HsAsTypeArgument(val sku: String, val v: Page<HsAs>)
class HsAsReference(val sku: String, val v: Optional<HsAs>)
class HsAsExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, HsAs> get() = mapOf("a" to HsAsCard("h", SENSITIVE))
}

// HsRead
class HsReadProperty(val sku: String, val v: HsRead)
class HsReadNullable(val sku: String, val v: HsRead?)
class HsReadComputed(val sku: String) {
    val v: HsRead get() = HsReadCard("h", SENSITIVE)
}
class HsReadList(val sku: String, val v: List<HsRead>)
class HsReadSet(val sku: String, val v: Set<HsRead>)
class HsReadArray(val sku: String, val v: Array<HsRead>)
class HsReadMapValue(val sku: String, val v: Map<String, HsRead>)
class HsReadMapKey(val sku: String, val v: Map<HsRead, String>)
class HsReadNullableElement(val sku: String, val v: List<HsRead?>)
class HsReadTypeArgument(val sku: String, val v: Page<HsRead>)
class HsReadReference(val sku: String, val v: Optional<HsRead>)
class HsReadExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, HsRead> get() = mapOf("a" to HsReadCard("h", SENSITIVE))
}

// HsUntyped
class HsUntypedProperty(val sku: String, val v: HsUntyped)
class HsUntypedNullable(val sku: String, val v: HsUntyped?)
class HsUntypedComputed(val sku: String) {
    val v: HsUntyped get() = HsUntypedCard("h", SENSITIVE)
}
class HsUntypedList(val sku: String, val v: List<HsUntyped>)
class HsUntypedSet(val sku: String, val v: Set<HsUntyped>)
class HsUntypedArray(val sku: String, val v: Array<HsUntyped>)
class HsUntypedMapValue(val sku: String, val v: Map<String, HsUntyped>)
class HsUntypedMapKey(val sku: String, val v: Map<HsUntyped, String>)
class HsUntypedNullableElement(val sku: String, val v: List<HsUntyped?>)
class HsUntypedTypeArgument(val sku: String, val v: Page<HsUntyped>)
class HsUntypedReference(val sku: String, val v: Optional<HsUntyped>)
class HsUntypedExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, HsUntyped> get() = mapOf("a" to HsUntypedCard("h", SENSITIVE))
}

// HsTyped
class HsTypedProperty(val sku: String, val v: HsTyped)
class HsTypedNullable(val sku: String, val v: HsTyped?)
class HsTypedComputed(val sku: String) {
    val v: HsTyped get() = HsTypedCard("h", SENSITIVE)
}
class HsTypedList(val sku: String, val v: List<HsTyped>)
class HsTypedSet(val sku: String, val v: Set<HsTyped>)
class HsTypedArray(val sku: String, val v: Array<HsTyped>)
class HsTypedMapValue(val sku: String, val v: Map<String, HsTyped>)
class HsTypedMapKey(val sku: String, val v: Map<HsTyped, String>)
class HsTypedNullableElement(val sku: String, val v: List<HsTyped?>)
class HsTypedTypeArgument(val sku: String, val v: Page<HsTyped>)
class HsTypedReference(val sku: String, val v: Optional<HsTyped>)
class HsTypedExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, HsTyped> get() = mapOf("a" to HsTypedCard("h", SENSITIVE))
}

// HsSealedTyped
class HsSealedTypedProperty(val sku: String, val v: HsSealedTyped)
class HsSealedTypedNullable(val sku: String, val v: HsSealedTyped?)
class HsSealedTypedComputed(val sku: String) {
    val v: HsSealedTyped get() = HsSealedTyped.Card("h", SENSITIVE)
}
class HsSealedTypedList(val sku: String, val v: List<HsSealedTyped>)
class HsSealedTypedSet(val sku: String, val v: Set<HsSealedTyped>)
class HsSealedTypedArray(val sku: String, val v: Array<HsSealedTyped>)
class HsSealedTypedMapValue(val sku: String, val v: Map<String, HsSealedTyped>)
class HsSealedTypedMapKey(val sku: String, val v: Map<HsSealedTyped, String>)
class HsSealedTypedNullableElement(val sku: String, val v: List<HsSealedTyped?>)
class HsSealedTypedTypeArgument(val sku: String, val v: Page<HsSealedTyped>)
class HsSealedTypedReference(val sku: String, val v: Optional<HsSealedTyped>)
class HsSealedTypedExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, HsSealedTyped> get() = mapOf("a" to HsSealedTyped.Card("h", SENSITIVE))
}

// HsOpenCard
class HsOpenCardProperty(val sku: String, val v: HsOpenCard)
class HsOpenCardNullable(val sku: String, val v: HsOpenCard?)
class HsOpenCardComputed(val sku: String) {
    val v: HsOpenCard get() = HsOpenCard("h", SENSITIVE)
}
class HsOpenCardList(val sku: String, val v: List<HsOpenCard>)
class HsOpenCardSet(val sku: String, val v: Set<HsOpenCard>)
class HsOpenCardArray(val sku: String, val v: Array<HsOpenCard>)
class HsOpenCardMapValue(val sku: String, val v: Map<String, HsOpenCard>)
class HsOpenCardMapKey(val sku: String, val v: Map<HsOpenCard, String>)
class HsOpenCardNullableElement(val sku: String, val v: List<HsOpenCard?>)
class HsOpenCardTypeArgument(val sku: String, val v: Page<HsOpenCard>)
class HsOpenCardReference(val sku: String, val v: Optional<HsOpenCard>)
class HsOpenCardExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, HsOpenCard> get() = mapOf("a" to HsOpenCard("h", SENSITIVE))
}

// The keys of HolderShapesTest's key table: each class a map is keyed by, at each position a key is met
// (`Hk<Key><Position>`).

/** A value class over a card, a key Jackson writes by the card's toString. */
@JvmInline
value class HkCardHolder(val card: HsCard)

/** An enumeration: a key written by its constant's name. */
enum class HkKind { ONE }

/** A value class over a string: a key written as the string. */
@JvmInline
value class HkId(val value: String)

/** A class written by its `@JsonValue` getter, a string: a key written as the string. */
class HkNamed(@get:JsonValue val name: String)

/** A card that says what it is written as as a key: its holder (`@JsonKey`), with a matching key deserializer. */
@JsonDeserialize(keyUsing = HkKeyedDeserializer::class)
data class HkKeyed(val holder: String, @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String) {
    @JsonKey
    fun key(): String = holder
}

class HkKeyedDeserializer : KeyDeserializer() {
    override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = HkKeyed(key, "")
}

/** A card whose class gives it a key serializer and matching key deserializer, which writes its holder. */
@JsonSerialize(keyUsing = HkHolderKeys::class)
@JsonDeserialize(keyUsing = HkSerializedDeserializer::class)
data class HkSerialized(val holder: String, @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String)

class HkSerializedDeserializer : KeyDeserializer() {
    override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = HkSerialized(key, "")
}

class HkCardKeyDeserializer : KeyDeserializer() {
    override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = HsCard(key, "")
}

/** A key serializer that writes a card's holder. */
class HkHolderKeys : ValueSerializer<Any>() {
    override fun serialize(value: Any, gen: JsonGenerator, ctxt: SerializationContext) {
        gen.writeName(
            when (value) {
                is HsCard -> value.holder
                is HkSerialized -> value.holder
                else -> value.toString()
            },
        )
    }
}

/** A map keyed by a card, whose property's key serializer writes the holder: the author's word. */
class HkUsingProperty(
    val sku: String,
    @field:JsonSerialize(keyUsing = HkHolderKeys::class)
    @field:JsonDeserialize(keyUsing = HkCardKeyDeserializer::class)
    val v: Map<HsCard, String>,
)

// Keyed by HsCard
class HkCardProperty(val sku: String, val v: Map<HsCard, String>)
class HkCardNullable(val sku: String, val v: Map<HsCard, String>?)
class HkCardList(val sku: String, val v: List<Map<HsCard, String>>)
class HkCardMapValue(val sku: String, val v: Map<String, Map<HsCard, String>>)
class HkCardTypeArgument(val sku: String, val v: Page<Map<HsCard, String>>)
class HkCardExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<HsCard, String> get() = mapOf(HsCard("h", SENSITIVE) to "x")
}

// Keyed by HkCardHolder
class HkCardHolderProperty(val sku: String, val v: Map<HkCardHolder, String>)
class HkCardHolderNullable(val sku: String, val v: Map<HkCardHolder, String>?)
class HkCardHolderList(val sku: String, val v: List<Map<HkCardHolder, String>>)
class HkCardHolderMapValue(val sku: String, val v: Map<String, Map<HkCardHolder, String>>)
class HkCardHolderTypeArgument(val sku: String, val v: Page<Map<HkCardHolder, String>>)
class HkCardHolderExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<HkCardHolder, String> get() = mapOf(HkCardHolder(HsCard("h", SENSITIVE)) to "x")
}

// Keyed by Any
class HkAnyProperty(val sku: String, val v: Map<Any, String>)
class HkAnyNullable(val sku: String, val v: Map<Any, String>?)
class HkAnyList(val sku: String, val v: List<Map<Any, String>>)
class HkAnyMapValue(val sku: String, val v: Map<String, Map<Any, String>>)
class HkAnyTypeArgument(val sku: String, val v: Page<Map<Any, String>>)
class HkAnyExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<Any, String> get() = mapOf(HsCard("h", SENSITIVE) to "x")
}

// Keyed by String
class HkTextProperty(val sku: String, val v: Map<String, String>)
class HkTextNullable(val sku: String, val v: Map<String, String>?)
class HkTextList(val sku: String, val v: List<Map<String, String>>)
class HkTextMapValue(val sku: String, val v: Map<String, Map<String, String>>)
class HkTextTypeArgument(val sku: String, val v: Page<Map<String, String>>)
interface HkAnySetter {
    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

class HkTextExtras(val sku: String) : HkAnySetter {
    @get:JsonAnyGetter
    val extras: Map<String, String> get() = mapOf("k" to "x")
}

// Keyed by HkKind
class HkKindProperty(val sku: String, val v: Map<HkKind, String>)
class HkKindNullable(val sku: String, val v: Map<HkKind, String>?)
class HkKindList(val sku: String, val v: List<Map<HkKind, String>>)
class HkKindMapValue(val sku: String, val v: Map<String, Map<HkKind, String>>)
class HkKindTypeArgument(val sku: String, val v: Page<Map<HkKind, String>>)
class HkKindExtras(val sku: String) : HkAnySetter {
    @get:JsonAnyGetter
    val extras: Map<HkKind, String> get() = mapOf(HkKind.ONE to "x")
}

// Keyed by HkId
class HkIdProperty(val sku: String, val v: Map<HkId, String>)
class HkIdNullable(val sku: String, val v: Map<HkId, String>?)
class HkIdList(val sku: String, val v: List<Map<HkId, String>>)
class HkIdMapValue(val sku: String, val v: Map<String, Map<HkId, String>>)
class HkIdTypeArgument(val sku: String, val v: Page<Map<HkId, String>>)
class HkIdExtras(val sku: String) : HkAnySetter {
    @get:JsonAnyGetter
    val extras: Map<HkId, String> get() = mapOf(HkId("k") to "x")
}

// Keyed by HkNamed
class HkNamedProperty(val sku: String, val v: Map<HkNamed, String>)
class HkNamedNullable(val sku: String, val v: Map<HkNamed, String>?)
class HkNamedList(val sku: String, val v: List<Map<HkNamed, String>>)
class HkNamedMapValue(val sku: String, val v: Map<String, Map<HkNamed, String>>)
class HkNamedTypeArgument(val sku: String, val v: Page<Map<HkNamed, String>>)
class HkNamedExtras(val sku: String) : HkAnySetter {
    @get:JsonAnyGetter
    val extras: Map<HkNamed, String> get() = mapOf(HkNamed("k") to "x")
}

// Keyed by UUID
class HkUuidProperty(val sku: String, val v: Map<UUID, String>)
class HkUuidNullable(val sku: String, val v: Map<UUID, String>?)
class HkUuidList(val sku: String, val v: List<Map<UUID, String>>)
class HkUuidMapValue(val sku: String, val v: Map<String, Map<UUID, String>>)
class HkUuidTypeArgument(val sku: String, val v: Page<Map<UUID, String>>)
class HkUuidExtras(val sku: String) : HkAnySetter {
    @get:JsonAnyGetter
    val extras: Map<UUID, String> get() = mapOf(UUID(1, 2) to "x")
}

// Keyed by HkKeyed
class HkKeyedProperty(val sku: String, val v: Map<HkKeyed, String>)
class HkKeyedNullable(val sku: String, val v: Map<HkKeyed, String>?)
class HkKeyedList(val sku: String, val v: List<Map<HkKeyed, String>>)
class HkKeyedMapValue(val sku: String, val v: Map<String, Map<HkKeyed, String>>)
class HkKeyedTypeArgument(val sku: String, val v: Page<Map<HkKeyed, String>>)
class HkKeyedExtras(val sku: String) : HkAnySetter {
    @get:JsonAnyGetter
    val extras: Map<HkKeyed, String> get() = mapOf(HkKeyed("h", SENSITIVE) to "x")
}

// Keyed by HkSerialized
class HkSerializedProperty(val sku: String, val v: Map<HkSerialized, String>)
class HkSerializedNullable(val sku: String, val v: Map<HkSerialized, String>?)
class HkSerializedList(val sku: String, val v: List<Map<HkSerialized, String>>)
class HkSerializedMapValue(val sku: String, val v: Map<String, Map<HkSerialized, String>>)
class HkSerializedTypeArgument(val sku: String, val v: Page<Map<HkSerialized, String>>)
class HkSerializedExtras(val sku: String) : HkAnySetter {
    @get:JsonAnyGetter
    val extras: Map<HkSerialized, String> get() = mapOf(HkSerialized("h", SENSITIVE) to "x")
}

/** The platform's interfaces and abstract classes the generator describes already: no stop. */
class HsPlatformProperty(
    val sku: String,
    val text: CharSequence,
    val number: Number,
    val any: Any,
    val items: Collection<String>,
    val iterable: Iterable<String>,
    val byKey: Map<String, String>,
)

/** A Java sealed interface held as a value. */
class HsJavaSealedProperty(val sku: String, val v: JavaSealedHeld)

/** A value class over a number: a key written as the number. */
@JvmInline
value class HkCount(val value: Int)

/** A class whose `@JsonSerialize` names no key serializer: a key Jackson writes by its toString. */
@JsonSerialize(typing = JsonSerialize.Typing.STATIC)
data class HkTyped(val holder: String)

class HkCountProperty(val sku: String, val v: Map<HkCount, String>)
class HkTypedProperty(val sku: String, val v: Map<HkTyped, String>)

/** A Java interface held as a value. */
class HsJavaHeldProperty(val sku: String, val v: JavaHeld)

/** A class whose `@JsonKey` member is disabled (`@JsonKey(false)`): a key Jackson writes by its toString. */
data class HkUnkeyed(val holder: String) {
    @JsonKey(false)
    fun key(): String = holder
}

class HkUnkeyedProperty(val sku: String, val v: Map<HkUnkeyed, String>)

// The review of 9e48469f05.

/** A card keyed by its sensitive number (`@JsonKey` on a `@Sensitive` field): a key no mask reaches. */
data class HkSensitiveKeyed(
    val holder: String,
    @field:JsonKey @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String
)

/** A card keyed by a sensitive value type (`@JsonKey` returning a `@Sensitive` value class). */
data class HkSecretKeyed(val holder: String, val secret: HsSecret) {
    @JsonKey
    fun key(): HsSecret = secret
}

/** An interface of Wow's, not of its query protocol, held as a value. */
class HsIdsProperty(val sku: String, val v: me.ahoo.wow.api.id.Ids)

/** An any-getter keyed by a card, whose key serializer writes the holder: the author's word. */
class HkUsingExtras(val sku: String) : HkAnySetter {
    @get:JsonAnyGetter
    @get:JsonSerialize(keyUsing = HkHolderKeys::class)
    val extras: Map<HsCard, String> get() = mapOf(HsCard("h", SENSITIVE) to "x")
}

/** A map keyed by a card, its key serializer on the constructor parameter, which Jackson merges into the property. */
class HkParamUsingProperty(
    val sku: String,
    @param:JsonSerialize(keyUsing = HkHolderKeys::class)
    @param:JsonDeserialize(keyUsing = HkCardKeyDeserializer::class)
    val v: Map<HsCard, String>,
)

/** A map keyed by a platform class, which an author cannot give a `@JsonKey` member. */
class HkPairProperty(val sku: String, val v: Map<Pair<String, String>, String>)

// Keyed by HkSensitiveKeyed
class HkSensitiveKeyedProperty(val sku: String, val v: Map<HkSensitiveKeyed, String>)
class HkSensitiveKeyedNullable(val sku: String, val v: Map<HkSensitiveKeyed, String>?)
class HkSensitiveKeyedList(val sku: String, val v: List<Map<HkSensitiveKeyed, String>>)
class HkSensitiveKeyedMapValue(val sku: String, val v: Map<String, Map<HkSensitiveKeyed, String>>)
class HkSensitiveKeyedTypeArgument(val sku: String, val v: Page<Map<HkSensitiveKeyed, String>>)
class HkSensitiveKeyedExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<HkSensitiveKeyed, String> get() = mapOf(HkSensitiveKeyed("h", SENSITIVE) to "x")
}

// Keyed by HkSecretKeyed
class HkSecretKeyedProperty(val sku: String, val v: Map<HkSecretKeyed, String>)
class HkSecretKeyedNullable(val sku: String, val v: Map<HkSecretKeyed, String>?)
class HkSecretKeyedList(val sku: String, val v: List<Map<HkSecretKeyed, String>>)
class HkSecretKeyedMapValue(val sku: String, val v: Map<String, Map<HkSecretKeyed, String>>)
class HkSecretKeyedTypeArgument(val sku: String, val v: Page<Map<HkSecretKeyed, String>>)
class HkSecretKeyedExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<HkSecretKeyed, String> get() = mapOf(HkSecretKeyed("h", HsSecret(SENSITIVE)) to "x")
}

/** An annotation class that carries `@Sensitive`. */
@Sensitive(SensitivityLevel.CONFIDENTIAL)
@Target(AnnotationTarget.FIELD)
annotation class HkPersonal

/** A card keyed by its number, sensitive through an annotation class. */
data class HkPersonalKeyed(val holder: String, @field:JsonKey @field:HkPersonal val number: String)

class HkPersonalKeyedProperty(val sku: String, val v: Map<HkPersonalKeyed, String>)
class HkJavaFieldProperty(val sku: String, val v: Map<JavaKeys.OnField, String>)
class HkJavaMethodProperty(val sku: String, val v: Map<JavaKeys.OnMethod, String>)
