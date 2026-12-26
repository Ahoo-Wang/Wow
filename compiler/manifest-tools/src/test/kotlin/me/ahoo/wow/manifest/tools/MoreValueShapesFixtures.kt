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
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import java.util.Optional

// More shapes of ValueShapesTest (#7819): what the rule does not stop (a disabled `@JsonValue`, a bounded generic value
// class, value classes over a scalar, a sealed type or a list), and what it reaches beyond the issue (a value class
// with a `@JsonValue` function, an enumeration whose `@JsonValue` returns a class, the forms of a `@JsonValue` and of a
// generic value class), then each held at each position, one class each (`<Shape><Position>`).

/** A class whose `@JsonValue` is disabled: Jackson writes it as a bean. */
class VsDisabled(@get:JsonValue(false) val card: ExtraCard, val name: String)

/** A class written by its `@JsonValue` getter, which returns a card, open to a subclass. */
open class VsEnabledBase(@get:JsonValue open val card: ExtraCard)

/** A subclass that disables the `@JsonValue` it inherits: a bean. */
class VsDisabledSub(@get:JsonValue(false) override val card: ExtraCard, val name: String) : VsEnabledBase(card)

/** A subclass that inherits its `@JsonValue` getter, beside a property of its own Jackson does not write. */
class VsValuedSub(card: ExtraCard, val name: String) : VsEnabledBase(card)

/** A generic value class bounded by the card: the JVM holds a property of it as the card. */
@JvmInline
value class VsBound<T : ExtraCard>(val value: T)

/** A sensitive value class over a string. */
@JvmInline
@Sensitive(SensitivityLevel.CONFIDENTIAL)
value class VsCode(val value: String)

/** A value class over a sealed type, one subtype of which holds a card. */
@JvmInline
value class VsMediumHolder(val medium: ExtraMedium)

/** A sealed type of a type id, one subtype of which is a value class over a card. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
sealed interface VsSealedValue

/** The value-class subtype. */
@JvmInline
value class VsSealedCard(val card: ExtraCard) : VsSealedValue

/** A subtype of nothing sensitive. */
data class VsSealedPlain(val pages: Int) : VsSealedValue

/** A generic value class over a list of its type parameter: Kotlin holds it with the argument. */
@JvmInline
value class VsIds<T>(val ids: List<T>)

/** A generic value class of two parameters, its value of the second. */
@JvmInline
value class VsPair<A, B>(val value: B)

/** A generic value class of a covariant parameter. */
@JvmInline
value class VsOut<out T>(val value: T)

/** A value class with a `@JsonValue` function, which returns a card: Jackson writes the card, not the string. */
@JvmInline
value class VsRawValued(val raw: String) {
    @JsonValue
    fun card(): ExtraCard = ExtraCard(raw, SENSITIVE)

    companion object {
        @JvmStatic
        @JsonCreator
        fun of(card: ExtraCard): VsRawValued = VsRawValued(card.holder)
    }
}

/** An enumeration whose `@JsonValue` returns a card. */
enum class VsCardKind(@get:JsonValue val card: ExtraCard) {
    ONE(ExtraCard("h", SENSITIVE)),
    ;

    companion object {
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun of(card: ExtraCard): VsCardKind = entries.firstOrNull { it.card == card } ?: ONE
    }
}

/** An enumeration whose `@JsonValue` returns a string: written as the string. */
enum class VsWordKind(@get:JsonValue val word: String) { ONE("one") }

/** A class written by its `@JsonValue` getter beside a property Jackson does not write. */
class VsValuedBeside(@get:JsonValue val card: ExtraCard, val name: String)

/** A class written by its `@JsonValue` getter, which returns any value. */
class VsValuedAny(@get:JsonValue val value: Any)

/** A class written by its `@JsonValue` getter, which returns an interface. */
class VsValuedMedium(@get:JsonValue val medium: ExtraMedium)

/** A class written by its `@JsonValue` getter, which returns its type parameter. */
class VsValuedT<T>(@get:JsonValue val value: T)

/** Value types unwrapped: Jackson writes each under the property's name. */
class VsUnwrappedHolder(val sku: String, @field:JsonUnwrapped val v: VsHolder)

/** Only written: a property that is read is refused for the argument the JVM does not keep (#11049). */
class VsUnwrappedBox(val sku: String) {
    @get:JsonUnwrapped
    val v: VsBox<ExtraCard> get() = VsBox(vsCard())
}

class VsUnwrappedValued(val sku: String, @field:JsonUnwrapped val v: VsValued)

// VsDisabled
class VsDisabledProperty(val sku: String, val v: VsDisabled)
class VsDisabledNullable(val sku: String, val v: VsDisabled?)
class VsDisabledComputed(val sku: String) {
    val v: VsDisabled get() = VsDisabled(vsCard(), "n")
}
class VsDisabledList(val sku: String, val v: List<VsDisabled>)
class VsDisabledSet(val sku: String, val v: Set<VsDisabled>)
class VsDisabledArray(val sku: String, val v: Array<VsDisabled>)
class VsDisabledMapValue(val sku: String, val v: Map<String, VsDisabled>)
class VsDisabledNullableElement(val sku: String, val v: List<VsDisabled?>)
class VsDisabledTypeArgument(val sku: String, val v: Page<VsDisabled>)
class VsDisabledReference(val sku: String, val v: Optional<VsDisabled>)
class VsDisabledExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsDisabled> get() = mapOf("a" to VsDisabled(vsCard(), "n"))
}

// VsDisabledSub
class VsDisabledSubProperty(val sku: String, val v: VsDisabledSub)
class VsDisabledSubNullable(val sku: String, val v: VsDisabledSub?)
class VsDisabledSubComputed(val sku: String) {
    val v: VsDisabledSub get() = VsDisabledSub(vsCard(), "n")
}
class VsDisabledSubList(val sku: String, val v: List<VsDisabledSub>)
class VsDisabledSubSet(val sku: String, val v: Set<VsDisabledSub>)
class VsDisabledSubArray(val sku: String, val v: Array<VsDisabledSub>)
class VsDisabledSubMapValue(val sku: String, val v: Map<String, VsDisabledSub>)
class VsDisabledSubNullableElement(val sku: String, val v: List<VsDisabledSub?>)
class VsDisabledSubTypeArgument(val sku: String, val v: Page<VsDisabledSub>)
class VsDisabledSubReference(val sku: String, val v: Optional<VsDisabledSub>)
class VsDisabledSubExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsDisabledSub> get() = mapOf("a" to VsDisabledSub(vsCard(), "n"))
}

// VsBound<ExtraCard>
class VsBoundProperty(val sku: String, val v: VsBound<ExtraCard>)
class VsBoundNullable(val sku: String, val v: VsBound<ExtraCard>?)
class VsBoundComputed(val sku: String) {
    val v: VsBound<ExtraCard> get() = VsBound(vsCard())
}
class VsBoundList(val sku: String, val v: List<VsBound<ExtraCard>>)
class VsBoundSet(val sku: String, val v: Set<VsBound<ExtraCard>>)
class VsBoundArray(val sku: String, val v: Array<VsBound<ExtraCard>>)
class VsBoundMapValue(val sku: String, val v: Map<String, VsBound<ExtraCard>>)
class VsBoundNullableElement(val sku: String, val v: List<VsBound<ExtraCard>?>)
class VsBoundTypeArgument(val sku: String, val v: Page<VsBound<ExtraCard>>)
class VsBoundReference(val sku: String, val v: Optional<VsBound<ExtraCard>>)
class VsBoundExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsBound<ExtraCard>> get() = mapOf("a" to VsBound(vsCard()))
}

// VsCode
class VsCodeProperty(val sku: String, val v: VsCode)
class VsCodeNullable(val sku: String, val v: VsCode?)
class VsCodeComputed(val sku: String) {
    val v: VsCode get() = VsCode(SENSITIVE)
}
class VsCodeList(val sku: String, val v: List<VsCode>)
class VsCodeSet(val sku: String, val v: Set<VsCode>)
class VsCodeArray(val sku: String, val v: Array<VsCode>)
class VsCodeMapValue(val sku: String, val v: Map<String, VsCode>)
class VsCodeNullableElement(val sku: String, val v: List<VsCode?>)
class VsCodeTypeArgument(val sku: String, val v: Page<VsCode>)
class VsCodeReference(val sku: String, val v: Optional<VsCode>)
class VsCodeExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsCode> get() = mapOf("a" to VsCode(SENSITIVE))
}

// VsMediumHolder
class VsMediumHolderProperty(val sku: String, val v: VsMediumHolder)
class VsMediumHolderNullable(val sku: String, val v: VsMediumHolder?)
class VsMediumHolderComputed(val sku: String) {
    val v: VsMediumHolder get() = VsMediumHolder(ExtraMedium.Wired(vsCard()))
}
class VsMediumHolderList(val sku: String, val v: List<VsMediumHolder>)
class VsMediumHolderSet(val sku: String, val v: Set<VsMediumHolder>)
class VsMediumHolderArray(val sku: String, val v: Array<VsMediumHolder>)
class VsMediumHolderMapValue(val sku: String, val v: Map<String, VsMediumHolder>)
class VsMediumHolderNullableElement(val sku: String, val v: List<VsMediumHolder?>)
class VsMediumHolderTypeArgument(val sku: String, val v: Page<VsMediumHolder>)
class VsMediumHolderReference(val sku: String, val v: Optional<VsMediumHolder>)
class VsMediumHolderExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsMediumHolder> get() = mapOf("a" to VsMediumHolder(ExtraMedium.Wired(vsCard())))
}

// VsSealedValue
class VsSealedValueProperty(val sku: String, val v: VsSealedValue)
class VsSealedValueNullable(val sku: String, val v: VsSealedValue?)
class VsSealedValueComputed(val sku: String) {
    val v: VsSealedValue get() = VsSealedCard(vsCard())
}
class VsSealedValueList(val sku: String, val v: List<VsSealedValue>)
class VsSealedValueSet(val sku: String, val v: Set<VsSealedValue>)
class VsSealedValueArray(val sku: String, val v: Array<VsSealedValue>)
class VsSealedValueMapValue(val sku: String, val v: Map<String, VsSealedValue>)
class VsSealedValueNullableElement(val sku: String, val v: List<VsSealedValue?>)
class VsSealedValueTypeArgument(val sku: String, val v: Page<VsSealedValue>)
class VsSealedValueReference(val sku: String, val v: Optional<VsSealedValue>)
class VsSealedValueExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsSealedValue> get() = mapOf("a" to VsSealedCard(vsCard()))
}

// VsIds<ExtraCard>
class VsIdsProperty(val sku: String, val v: VsIds<ExtraCard>)
class VsIdsNullable(val sku: String, val v: VsIds<ExtraCard>?)
class VsIdsComputed(val sku: String) {
    val v: VsIds<ExtraCard> get() = VsIds(listOf(vsCard()))
}
class VsIdsList(val sku: String, val v: List<VsIds<ExtraCard>>)
class VsIdsSet(val sku: String, val v: Set<VsIds<ExtraCard>>)
class VsIdsArray(val sku: String, val v: Array<VsIds<ExtraCard>>)
class VsIdsMapValue(val sku: String, val v: Map<String, VsIds<ExtraCard>>)
class VsIdsNullableElement(val sku: String, val v: List<VsIds<ExtraCard>?>)
class VsIdsTypeArgument(val sku: String, val v: Page<VsIds<ExtraCard>>)
class VsIdsReference(val sku: String, val v: Optional<VsIds<ExtraCard>>)
class VsIdsExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsIds<ExtraCard>> get() = mapOf("a" to VsIds(listOf(vsCard())))
}

// VsPair<String, ExtraCard>
class VsPairProperty(val sku: String, val v: VsPair<String, ExtraCard>)
class VsPairNullable(val sku: String, val v: VsPair<String, ExtraCard>?)
class VsPairComputed(val sku: String) {
    val v: VsPair<String, ExtraCard> get() = VsPair<String, ExtraCard>(vsCard())
}
class VsPairList(val sku: String, val v: List<VsPair<String, ExtraCard>>)
class VsPairSet(val sku: String, val v: Set<VsPair<String, ExtraCard>>)
class VsPairArray(val sku: String, val v: Array<VsPair<String, ExtraCard>>)
class VsPairMapValue(val sku: String, val v: Map<String, VsPair<String, ExtraCard>>)
class VsPairNullableElement(val sku: String, val v: List<VsPair<String, ExtraCard>?>)
class VsPairTypeArgument(val sku: String, val v: Page<VsPair<String, ExtraCard>>)
class VsPairReference(val sku: String, val v: Optional<VsPair<String, ExtraCard>>)
class VsPairExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsPair<String, ExtraCard>> get() = mapOf("a" to VsPair<String, ExtraCard>(vsCard()))
}

// VsOut<ExtraCard>
class VsOutProperty(val sku: String, val v: VsOut<ExtraCard>)
class VsOutNullable(val sku: String, val v: VsOut<ExtraCard>?)
class VsOutComputed(val sku: String) {
    val v: VsOut<ExtraCard> get() = VsOut(vsCard())
}
class VsOutList(val sku: String, val v: List<VsOut<ExtraCard>>)
class VsOutSet(val sku: String, val v: Set<VsOut<ExtraCard>>)
class VsOutArray(val sku: String, val v: Array<VsOut<ExtraCard>>)
class VsOutMapValue(val sku: String, val v: Map<String, VsOut<ExtraCard>>)
class VsOutNullableElement(val sku: String, val v: List<VsOut<ExtraCard>?>)
class VsOutTypeArgument(val sku: String, val v: Page<VsOut<ExtraCard>>)
class VsOutReference(val sku: String, val v: Optional<VsOut<ExtraCard>>)
class VsOutExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsOut<ExtraCard>> get() = mapOf("a" to VsOut(vsCard()))
}

// VsBox<VsBox<ExtraCard>>
class VsNestedBoxProperty(val sku: String, val v: VsBox<VsBox<ExtraCard>>)
class VsNestedBoxNullable(val sku: String, val v: VsBox<VsBox<ExtraCard>>?)
class VsNestedBoxComputed(val sku: String) {
    val v: VsBox<VsBox<ExtraCard>> get() = VsBox(VsBox(vsCard()))
}
class VsNestedBoxList(val sku: String, val v: List<VsBox<VsBox<ExtraCard>>>)
class VsNestedBoxSet(val sku: String, val v: Set<VsBox<VsBox<ExtraCard>>>)
class VsNestedBoxArray(val sku: String, val v: Array<VsBox<VsBox<ExtraCard>>>)
class VsNestedBoxMapValue(val sku: String, val v: Map<String, VsBox<VsBox<ExtraCard>>>)
class VsNestedBoxNullableElement(val sku: String, val v: List<VsBox<VsBox<ExtraCard>>?>)
class VsNestedBoxTypeArgument(val sku: String, val v: Page<VsBox<VsBox<ExtraCard>>>)
class VsNestedBoxReference(val sku: String, val v: Optional<VsBox<VsBox<ExtraCard>>>)
class VsNestedBoxExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsBox<VsBox<ExtraCard>>> get() = mapOf("a" to VsBox(VsBox(vsCard())))
}

// VsRawValued
class VsRawValuedProperty(val sku: String, val v: VsRawValued)
class VsRawValuedNullable(val sku: String, val v: VsRawValued?)
class VsRawValuedComputed(val sku: String) {
    val v: VsRawValued get() = VsRawValued("h")
}
class VsRawValuedList(val sku: String, val v: List<VsRawValued>)
class VsRawValuedSet(val sku: String, val v: Set<VsRawValued>)
class VsRawValuedArray(val sku: String, val v: Array<VsRawValued>)
class VsRawValuedMapValue(val sku: String, val v: Map<String, VsRawValued>)
class VsRawValuedNullableElement(val sku: String, val v: List<VsRawValued?>)
class VsRawValuedTypeArgument(val sku: String, val v: Page<VsRawValued>)
class VsRawValuedReference(val sku: String, val v: Optional<VsRawValued>)
class VsRawValuedExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsRawValued> get() = mapOf("a" to VsRawValued("h"))
}

// VsCardKind
class VsCardKindProperty(val sku: String, val v: VsCardKind)
class VsCardKindNullable(val sku: String, val v: VsCardKind?)
class VsCardKindComputed(val sku: String) {
    val v: VsCardKind get() = VsCardKind.ONE
}
class VsCardKindList(val sku: String, val v: List<VsCardKind>)
class VsCardKindSet(val sku: String, val v: Set<VsCardKind>)
class VsCardKindArray(val sku: String, val v: Array<VsCardKind>)
class VsCardKindMapValue(val sku: String, val v: Map<String, VsCardKind>)
class VsCardKindNullableElement(val sku: String, val v: List<VsCardKind?>)
class VsCardKindTypeArgument(val sku: String, val v: Page<VsCardKind>)
class VsCardKindReference(val sku: String, val v: Optional<VsCardKind>)
class VsCardKindExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsCardKind> get() = mapOf("a" to VsCardKind.ONE)
}

// VsWordKind
class VsWordKindProperty(val sku: String, val v: VsWordKind)
class VsWordKindNullable(val sku: String, val v: VsWordKind?)
class VsWordKindComputed(val sku: String) {
    val v: VsWordKind get() = VsWordKind.ONE
}
class VsWordKindList(val sku: String, val v: List<VsWordKind>)
class VsWordKindSet(val sku: String, val v: Set<VsWordKind>)
class VsWordKindArray(val sku: String, val v: Array<VsWordKind>)
class VsWordKindMapValue(val sku: String, val v: Map<String, VsWordKind>)
class VsWordKindNullableElement(val sku: String, val v: List<VsWordKind?>)
class VsWordKindTypeArgument(val sku: String, val v: Page<VsWordKind>)
class VsWordKindReference(val sku: String, val v: Optional<VsWordKind>)
class VsWordKindExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsWordKind> get() = mapOf("a" to VsWordKind.ONE)

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

// VsValuedBeside
class VsValuedBesideProperty(val sku: String, val v: VsValuedBeside)
class VsValuedBesideNullable(val sku: String, val v: VsValuedBeside?)
class VsValuedBesideComputed(val sku: String) {
    val v: VsValuedBeside get() = VsValuedBeside(vsCard(), "n")
}
class VsValuedBesideList(val sku: String, val v: List<VsValuedBeside>)
class VsValuedBesideSet(val sku: String, val v: Set<VsValuedBeside>)
class VsValuedBesideArray(val sku: String, val v: Array<VsValuedBeside>)
class VsValuedBesideMapValue(val sku: String, val v: Map<String, VsValuedBeside>)
class VsValuedBesideNullableElement(val sku: String, val v: List<VsValuedBeside?>)
class VsValuedBesideTypeArgument(val sku: String, val v: Page<VsValuedBeside>)
class VsValuedBesideReference(val sku: String, val v: Optional<VsValuedBeside>)
class VsValuedBesideExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsValuedBeside> get() = mapOf("a" to VsValuedBeside(vsCard(), "n"))
}

// VsValuedSub
class VsValuedSubProperty(val sku: String, val v: VsValuedSub)
class VsValuedSubNullable(val sku: String, val v: VsValuedSub?)
class VsValuedSubComputed(val sku: String) {
    val v: VsValuedSub get() = VsValuedSub(vsCard(), "n")
}
class VsValuedSubList(val sku: String, val v: List<VsValuedSub>)
class VsValuedSubSet(val sku: String, val v: Set<VsValuedSub>)
class VsValuedSubArray(val sku: String, val v: Array<VsValuedSub>)
class VsValuedSubMapValue(val sku: String, val v: Map<String, VsValuedSub>)
class VsValuedSubNullableElement(val sku: String, val v: List<VsValuedSub?>)
class VsValuedSubTypeArgument(val sku: String, val v: Page<VsValuedSub>)
class VsValuedSubReference(val sku: String, val v: Optional<VsValuedSub>)
class VsValuedSubExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsValuedSub> get() = mapOf("a" to VsValuedSub(vsCard(), "n"))
}

// JavaCardRecord
class JavaCardRecordProperty(val sku: String, val v: JavaCardRecord)
class JavaCardRecordNullable(val sku: String, val v: JavaCardRecord?)
class JavaCardRecordComputed(val sku: String) {
    val v: JavaCardRecord get() = JavaCardRecord(vsCard())
}
class JavaCardRecordList(val sku: String, val v: List<JavaCardRecord>)
class JavaCardRecordSet(val sku: String, val v: Set<JavaCardRecord>)
class JavaCardRecordArray(val sku: String, val v: Array<JavaCardRecord>)
class JavaCardRecordMapValue(val sku: String, val v: Map<String, JavaCardRecord>)
class JavaCardRecordNullableElement(val sku: String, val v: List<JavaCardRecord?>)
class JavaCardRecordTypeArgument(val sku: String, val v: Page<JavaCardRecord>)
class JavaCardRecordReference(val sku: String, val v: Optional<JavaCardRecord>)
class JavaCardRecordExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, JavaCardRecord> get() = mapOf("a" to JavaCardRecord(vsCard()))
}

// VsValuedAny
class VsValuedAnyProperty(val sku: String, val v: VsValuedAny)
class VsValuedAnyNullable(val sku: String, val v: VsValuedAny?)
class VsValuedAnyComputed(val sku: String) {
    val v: VsValuedAny get() = VsValuedAny(vsCard())
}
class VsValuedAnyList(val sku: String, val v: List<VsValuedAny>)
class VsValuedAnySet(val sku: String, val v: Set<VsValuedAny>)
class VsValuedAnyArray(val sku: String, val v: Array<VsValuedAny>)
class VsValuedAnyMapValue(val sku: String, val v: Map<String, VsValuedAny>)
class VsValuedAnyNullableElement(val sku: String, val v: List<VsValuedAny?>)
class VsValuedAnyTypeArgument(val sku: String, val v: Page<VsValuedAny>)
class VsValuedAnyReference(val sku: String, val v: Optional<VsValuedAny>)
class VsValuedAnyExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsValuedAny> get() = mapOf("a" to VsValuedAny(vsCard()))
}

// VsValuedMedium
class VsValuedMediumProperty(val sku: String, val v: VsValuedMedium)
class VsValuedMediumNullable(val sku: String, val v: VsValuedMedium?)
class VsValuedMediumComputed(val sku: String) {
    val v: VsValuedMedium get() = VsValuedMedium(ExtraMedium.Wired(vsCard()))
}
class VsValuedMediumList(val sku: String, val v: List<VsValuedMedium>)
class VsValuedMediumSet(val sku: String, val v: Set<VsValuedMedium>)
class VsValuedMediumArray(val sku: String, val v: Array<VsValuedMedium>)
class VsValuedMediumMapValue(val sku: String, val v: Map<String, VsValuedMedium>)
class VsValuedMediumNullableElement(val sku: String, val v: List<VsValuedMedium?>)
class VsValuedMediumTypeArgument(val sku: String, val v: Page<VsValuedMedium>)
class VsValuedMediumReference(val sku: String, val v: Optional<VsValuedMedium>)
class VsValuedMediumExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsValuedMedium> get() = mapOf("a" to VsValuedMedium(ExtraMedium.Wired(vsCard())))
}

// VsValuedT<ExtraCard>
class VsValuedTProperty(val sku: String, val v: VsValuedT<ExtraCard>)
class VsValuedTNullable(val sku: String, val v: VsValuedT<ExtraCard>?)
class VsValuedTComputed(val sku: String) {
    val v: VsValuedT<ExtraCard> get() = VsValuedT(vsCard())
}
class VsValuedTList(val sku: String, val v: List<VsValuedT<ExtraCard>>)
class VsValuedTSet(val sku: String, val v: Set<VsValuedT<ExtraCard>>)
class VsValuedTArray(val sku: String, val v: Array<VsValuedT<ExtraCard>>)
class VsValuedTMapValue(val sku: String, val v: Map<String, VsValuedT<ExtraCard>>)
class VsValuedTNullableElement(val sku: String, val v: List<VsValuedT<ExtraCard>?>)
class VsValuedTTypeArgument(val sku: String, val v: Page<VsValuedT<ExtraCard>>)
class VsValuedTReference(val sku: String, val v: Optional<VsValuedT<ExtraCard>>)
class VsValuedTExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsValuedT<ExtraCard>> get() = mapOf("a" to VsValuedT(vsCard()))
}

// Beside the table: the branches of the rule that one shape each holds.

/** An enumeration whose `@JsonValue` writes a number, and one whose `@JsonValue` writes another enumeration: scalars. */
enum class VsCountKind(@get:JsonValue val count: Int) { ONE(1) }

enum class VsKindKind(@get:JsonValue val kind: VsWordKind) { ONE(VsWordKind.ONE) }

/** A value class whose `@JsonValue` function writes its property's own type: described as the JVM holds it. */
@JvmInline
value class VsTextValued(val raw: String) {
    @JsonValue
    fun text(): String = raw.uppercase()

    companion object {
        @JvmStatic
        @JsonCreator
        fun of(text: String): VsTextValued = VsTextValued(text.lowercase())
    }
}

/** A class whose `@JsonValue` field is disabled, and one disabling the `@JsonValue` getter of an interface: beans. */
class VsFieldDisabled(@field:JsonValue(false) val card: ExtraCard, val name: String)

class VsModelDisabled(@get:JsonValue(false) override val card: ExtraCard, val name: String) : VsValuedModel

/** An enumeration of numbers held, which the Jackson module describes by its values as strings (Found, not fixed). */
class VsCountKindProperty(val sku: String, val count: VsCountKind)

class VsScalarsProperty(
    val sku: String,
    val kind: VsKindKind,
    val text: VsTextValued,
    val field: VsFieldDisabled,
    val model: VsModelDisabled,
)

/** A generic value class over a Java value type, which writes a card. */
class VsBoxJavaProperty(val sku: String, val v: VsBox<JavaCardValue>)

/** A class that unwraps a member of its type parameter, held with a value type. */
class VsUnwrappedPage<T>(val sku: String, @field:JsonUnwrapped val v: T)

class VsUnwrappedPageProperty(val sku: String, val page: VsUnwrappedPage<VsValued>)

/** A value type unwrapped by its getter. */
class VsUnwrappedGetter(val sku: String, @get:JsonUnwrapped val v: VsValued)
