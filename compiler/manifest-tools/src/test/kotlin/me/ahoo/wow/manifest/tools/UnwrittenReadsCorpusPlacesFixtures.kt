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
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer
import tools.jackson.databind.util.StdConverter

// The comparison corpus's places of one rule (below a value read `as` another class, the check answers what the
// declared type writes, by the descents `main`'s walk of what is written makes): each descent of that walk at each
// place the corpus had no fixture of. With no value read `as` another class (the control); in the declared type of a
// value read `as` another class; one level below it, in a type the declared type holds; and inside a type whose
// arguments grow at each level, read `as` a class that does not grow, the growth passing through the descent, or, where
// the descent fixes its own type so that no growth passes it (a class's converter, a serializer of its own), in the
// growing type's argument. Each is a class walked as a root and held by a plain holder (`UpHolds…`), and
// UnwrittenReadsMainDifferentialTest compares every one on both writers. `Knock` reads a constructor parameter (`pin`)
// no getter writes.

/** Writes any value as its text. */
class UpToText : StdConverter<Any, String>() {
    override fun convert(value: Any): String = value.toString()
}

// The control: each descent with no value read `as` another class.

/** Written as a box of its `Knock` (a bean) by its class's converter. */
@JsonSerialize(converter = UpBoxing::class)
class UpClassConverted(val knock: UnwrittenReadsTest.Knock)

class UpBoxing : StdConverter<UpClassConverted, UcKnockWrap>() {
    override fun convert(value: UpClassConverted): UcKnockWrap = UcKnockWrap(value.knock)
}

class UpHoldsClassConverted(val sku: String, val held: UpClassConverted)

/** A list whose elements its getter's content converter writes as their note. */
class UpContentConverted(
    val sku: String,
    @get:JsonSerialize(contentConverter = UcKnockNote::class) val knocks: List<UnwrittenReadsTest.Knock>,
)

class UpHoldsContentConverted(val sku: String, val held: UpContentConverted)

/** A `Knock` its getter writes by a serializer of its own. */
class UpGetterStringed(
    val sku: String,
    @get:JsonSerialize(using = ToStringSerializer::class) val knock: UnwrittenReadsTest.Knock,
)

class UpHoldsGetterStringed(val sku: String, val held: UpGetterStringed)

/** Written by a serializer of its class's own. */
@JsonSerialize(using = ToStringSerializer::class)
class UpClassStringed(val knock: UnwrittenReadsTest.Knock)

class UpHoldsClassStringed(val sku: String, val held: UpClassStringed)

class UpKnockArray(val sku: String, val knocks: Array<UnwrittenReadsTest.Knock>)

class UpHoldsKnockArray(val sku: String, val held: UpKnockArray)

class UpKnockList(val sku: String, val knocks: List<UnwrittenReadsTest.Knock>)

class UpHoldsKnockList(val sku: String, val held: UpKnockList)

class UpKnockMap(val sku: String, val knocks: Map<String, UnwrittenReadsTest.Knock>)

class UpHoldsKnockMap(val sku: String, val held: UpKnockMap)

/** Writes `Knock`s as an `@JsonAnyGetter`'s entries beside its `sku`. */
class UpKnockBag(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, UnwrittenReadsTest.Knock> = emptyMap()
}

class UpHoldsKnockBag(val sku: String, val held: UpKnockBag)

// In the declared type of a value read `as` another class: the type's own getter, or its class, makes the descent,
// and the class read as overrides the getter plainly.

@JsonDeserialize(`as` = UpAtGetterConvertedImpl::class)
abstract class UpAtGetterConverted {
    @get:JsonSerialize(converter = UcKnockNote::class)
    abstract val knock: UnwrittenReadsTest.Knock
}

class UpAtGetterConvertedImpl(override val knock: UnwrittenReadsTest.Knock) : UpAtGetterConverted()

class UpHoldsAtGetterConverted(val sku: String, val held: UpAtGetterConverted)

@JsonDeserialize(`as` = UpAtContentConvertedImpl::class)
abstract class UpAtContentConverted {
    @get:JsonSerialize(contentConverter = UcKnockNote::class)
    abstract val knocks: List<UnwrittenReadsTest.Knock>
}

class UpAtContentConvertedImpl(override val knocks: List<UnwrittenReadsTest.Knock>) : UpAtContentConverted()

class UpHoldsAtContentConverted(val sku: String, val held: UpAtContentConverted)

@JsonDeserialize(`as` = UpAtGetterStringedImpl::class)
abstract class UpAtGetterStringed {
    @get:JsonSerialize(using = ToStringSerializer::class)
    abstract val knock: UnwrittenReadsTest.Knock
}

class UpAtGetterStringedImpl(override val knock: UnwrittenReadsTest.Knock) : UpAtGetterStringed()

class UpHoldsAtGetterStringed(val sku: String, val held: UpAtGetterStringed)

/** Written by a serializer of its class's own, which the class read as inherits. */
@JsonDeserialize(`as` = UpAtClassStringedImpl::class)
@JsonSerialize(using = ToStringSerializer::class)
abstract class UpAtClassStringed {
    abstract val knock: UnwrittenReadsTest.Knock
}

class UpAtClassStringedImpl(override val knock: UnwrittenReadsTest.Knock) : UpAtClassStringed()

class UpHoldsAtClassStringed(val sku: String, val held: UpAtClassStringed)

/** A sealed type read as one of its leaves; its other leaf holds a `Knock`. */
@JsonDeserialize(`as` = UpAtSealedLeaf::class)
sealed class UpAtSealed {
    abstract val note: String
}

class UpAtSealedLeaf(override val note: String) : UpAtSealed()

class UpAtSealedKnock(override val note: String, val knock: UnwrittenReadsTest.Knock) : UpAtSealed()

class UpHoldsAtSealed(val sku: String, val held: UpAtSealed)

@JsonDeserialize(`as` = UpAtKeyedImpl::class)
abstract class UpAtKeyed {
    abstract val byKnock: Map<UnwrittenReadsTest.Knock, String>
}

class UpAtKeyedImpl(override val byKnock: Map<UnwrittenReadsTest.Knock, String>) : UpAtKeyed()

class UpHoldsAtKeyed(val sku: String, val held: UpAtKeyed)

@JsonDeserialize(`as` = UpAtPairImpl::class)
abstract class UpAtPair {
    abstract val pair: Pair<String, UnwrittenReadsTest.Knock>
}

class UpAtPairImpl(override val pair: Pair<String, UnwrittenReadsTest.Knock>) : UpAtPair()

class UpHoldsAtPair(val sku: String, val held: UpAtPair)

// One level below a value read `as` another class: the declared type holds a type that makes the descent, each the
// control's (or an existing fixture's: `UrUnwrapped`, `UrValued`, `UrHoldsConverted`, `UrHoldsListedNote`, `UrOuter`,
// `UrKeyed`, `UrPair`), the class read as overriding the getter plainly.

@JsonDeserialize(`as` = UpBelowUnwrappedImpl::class)
abstract class UpBelowUnwrapped {
    abstract val box: UrUnwrapped
}

class UpBelowUnwrappedImpl(override val box: UrUnwrapped) : UpBelowUnwrapped()

class UpHoldsBelowUnwrapped(val sku: String, val held: UpBelowUnwrapped)

@JsonDeserialize(`as` = UpBelowValuedImpl::class)
abstract class UpBelowValued {
    abstract val box: UrValued
}

class UpBelowValuedImpl(override val box: UrValued) : UpBelowValued()

class UpHoldsBelowValued(val sku: String, val held: UpBelowValued)

@JsonDeserialize(`as` = UpBelowClassConvertedImpl::class)
abstract class UpBelowClassConverted {
    abstract val box: UpClassConverted
}

class UpBelowClassConvertedImpl(override val box: UpClassConverted) : UpBelowClassConverted()

class UpHoldsBelowClassConverted(val sku: String, val held: UpBelowClassConverted)

@JsonDeserialize(`as` = UpBelowGetterConvertedImpl::class)
abstract class UpBelowGetterConverted {
    abstract val box: UrHoldsConverted
}

class UpBelowGetterConvertedImpl(override val box: UrHoldsConverted) : UpBelowGetterConverted()

class UpHoldsBelowGetterConverted(val sku: String, val held: UpBelowGetterConverted)

@JsonDeserialize(`as` = UpBelowContentConvertedImpl::class)
abstract class UpBelowContentConverted {
    abstract val box: UpContentConverted
}

class UpBelowContentConvertedImpl(override val box: UpContentConverted) : UpBelowContentConverted()

class UpHoldsBelowContentConverted(val sku: String, val held: UpBelowContentConverted)

@JsonDeserialize(`as` = UpBelowGetterStringedImpl::class)
abstract class UpBelowGetterStringed {
    abstract val box: UpGetterStringed
}

class UpBelowGetterStringedImpl(override val box: UpGetterStringed) : UpBelowGetterStringed()

class UpHoldsBelowGetterStringed(val sku: String, val held: UpBelowGetterStringed)

@JsonDeserialize(`as` = UpBelowClassStringedImpl::class)
abstract class UpBelowClassStringed {
    abstract val box: UpClassStringed
}

class UpBelowClassStringedImpl(override val box: UpClassStringed) : UpBelowClassStringed()

class UpHoldsBelowClassStringed(val sku: String, val held: UpBelowClassStringed)

@JsonDeserialize(`as` = UpBelowListedImpl::class)
abstract class UpBelowListed {
    abstract val box: UrHoldsListedNote
}

class UpBelowListedImpl(override val box: UrHoldsListedNote) : UpBelowListed()

class UpHoldsBelowListed(val sku: String, val held: UpBelowListed)

@JsonDeserialize(`as` = UpBelowSealedImpl::class)
abstract class UpBelowSealed {
    abstract val box: UrOuter
}

class UpBelowSealedImpl(override val box: UrOuter) : UpBelowSealed()

class UpHoldsBelowSealed(val sku: String, val held: UpBelowSealed)

@JsonDeserialize(`as` = UpBelowArrayImpl::class)
abstract class UpBelowArray {
    abstract val box: UpKnockArray
}

class UpBelowArrayImpl(override val box: UpKnockArray) : UpBelowArray()

class UpHoldsBelowArray(val sku: String, val held: UpBelowArray)

@JsonDeserialize(`as` = UpBelowListImpl::class)
abstract class UpBelowList {
    abstract val box: UpKnockList
}

class UpBelowListImpl(override val box: UpKnockList) : UpBelowList()

class UpHoldsBelowList(val sku: String, val held: UpBelowList)

@JsonDeserialize(`as` = UpBelowMapImpl::class)
abstract class UpBelowMap {
    abstract val box: UpKnockMap
}

class UpBelowMapImpl(override val box: UpKnockMap) : UpBelowMap()

class UpHoldsBelowMap(val sku: String, val held: UpBelowMap)

@JsonDeserialize(`as` = UpBelowKeyedImpl::class)
abstract class UpBelowKeyed {
    abstract val box: UrKeyed
}

class UpBelowKeyedImpl(override val box: UrKeyed) : UpBelowKeyed()

class UpHoldsBelowKeyed(val sku: String, val held: UpBelowKeyed)

@JsonDeserialize(`as` = UpBelowPairImpl::class)
abstract class UpBelowPair {
    abstract val box: UrPair
}

class UpBelowPairImpl(override val box: UrPair) : UpBelowPair()

class UpHoldsBelowPair(val sku: String, val held: UpBelowPair)

@JsonDeserialize(`as` = UpBelowBagImpl::class)
abstract class UpBelowBag {
    abstract val box: UpKnockBag
}

class UpBelowBagImpl(override val box: UpKnockBag) : UpBelowBag()

class UpHoldsBelowBag(val sku: String, val held: UpBelowBag)

// Inside a type whose arguments grow at each level, read `as` a class that does not grow (as `UcGrowFace`, which grows
// through a list's elements): the growth passing through an unwrapped value, a `@JsonValue`, a getter's converter, a
// getter's content converter, a subtype the getter lists, the type's own sealed subtype, an array's elements, a map's
// values, a map's keys, a platform type's argument (`Pair`), an `@JsonAnyGetter`'s values; a class's converter and a
// serializer of its own fix their type, so the growing type's argument makes those.

/** A level of `UpGrowFlat`: its value, and the next level over a list of its argument. */
class UpFlatStep<T>(val value: T, val next: UpGrowFlat<List<T>>?)

/** Grows through an unwrapped value, each level's step written in its place. */
@JsonDeserialize(`as` = UpGrowFlatCard::class)
abstract class UpGrowFlat<T> {
    abstract val note: String

    @get:JsonUnwrapped
    open val step: UpFlatStep<T>?
        get() = null
}

class UpGrowFlatCard<T>(override val note: String) : UpGrowFlat<T>() {
    @get:JsonIgnore
    override val step: UpFlatStep<T>?
        get() = null
}

class UpHoldsGrowFlat(val sku: String, val held: UpGrowFlat<UnwrittenReadsTest.Knock>)

/** A level of `UpGrowValued`: its value, and the next level over a list of its argument. */
class UpValuedStep<T>(val value: T, val next: UpGrowValued<List<T>>?)

/** Grows through its `@JsonValue`, a bean, which the class read as turns off. */
@JsonDeserialize(`as` = UpGrowValuedCard::class)
abstract class UpGrowValued<T> {
    abstract val note: String

    @JsonValue
    open fun step(): UpValuedStep<T>? = null
}

class UpGrowValuedCard<T>(override val note: String) : UpGrowValued<T>() {
    @JsonValue(false)
    override fun step(): UpValuedStep<T>? = null
}

class UpHoldsGrowValued(val sku: String, val held: UpGrowValued<UnwrittenReadsTest.Knock>)

/** Grows through a getter its converter writes as a text. */
@JsonDeserialize(`as` = UpGrowConvertedCard::class)
abstract class UpGrowConverted<T> {
    abstract val value: T

    @get:JsonSerialize(converter = UpToText::class)
    open val next: UpGrowConverted<List<T>>?
        get() = null
}

class UpGrowConvertedCard<T>(override val value: T) : UpGrowConverted<T>() {
    @get:JsonIgnore
    override val next: UpGrowConverted<List<T>>?
        get() = null
}

class UpHoldsGrowConverted(val sku: String, val held: UpGrowConverted<UnwrittenReadsTest.Knock>)

/** Grows through a list whose elements its getter's content converter writes as a text. */
@JsonDeserialize(`as` = UpGrowContentCard::class)
abstract class UpGrowContent<T> {
    abstract val value: T

    @get:JsonSerialize(contentConverter = UpToText::class)
    open val next: List<UpGrowContent<List<T>>>?
        get() = null
}

class UpGrowContentCard<T>(override val value: T) : UpGrowContent<T>() {
    @get:JsonIgnore
    override val next: List<UpGrowContent<List<T>>>?
        get() = null
}

class UpHoldsGrowContent(val sku: String, val held: UpGrowContent<UnwrittenReadsTest.Knock>)

/** Grows through a getter that lists a subtype, which writes the next level again. */
@JsonDeserialize(`as` = UpGrowListedCard::class)
abstract class UpGrowListed<T> {
    abstract val value: T

    @get:JsonSubTypes(JsonSubTypes.Type(UpGrowListedLeaf::class))
    open val next: UpGrowListed<List<T>>?
        get() = null
}

class UpGrowListedCard<T>(override val value: T) : UpGrowListed<T>() {
    @get:JsonIgnore
    override val next: UpGrowListed<List<T>>?
        get() = null
}

class UpGrowListedLeaf<T>(override val value: T) : UpGrowListed<T>()

class UpHoldsGrowListed(val sku: String, val held: UpGrowListed<UnwrittenReadsTest.Knock>)

/** A sealed type that grows, read as one leaf; its other leaf writes the next level again. */
@JsonDeserialize(`as` = UpGrowSealedCard::class)
sealed class UpGrowSealed<T> {
    abstract val value: T

    open val next: UpGrowSealed<List<T>>?
        get() = null
}

class UpGrowSealedCard<T>(override val value: T) : UpGrowSealed<T>() {
    @get:JsonIgnore
    override val next: UpGrowSealed<List<T>>?
        get() = null
}

class UpGrowSealedLeaf<T>(override val value: T) : UpGrowSealed<T>()

class UpHoldsGrowSealed(val sku: String, val held: UpGrowSealed<UnwrittenReadsTest.Knock>)

/** Grows through an array of its argument. */
@JsonDeserialize(`as` = UpGrowArrayCard::class)
abstract class UpGrowArray<T> {
    abstract val value: T

    open val next: UpGrowArray<Array<T>>?
        get() = null
}

class UpGrowArrayCard<T>(override val value: T) : UpGrowArray<T>() {
    @get:JsonIgnore
    override val next: UpGrowArray<Array<T>>?
        get() = null
}

class UpHoldsGrowArray(val sku: String, val held: UpGrowArray<UnwrittenReadsTest.Knock>)

/** Grows through a map's values. */
@JsonDeserialize(`as` = UpGrowMapCard::class)
abstract class UpGrowMap<T> {
    abstract val value: T

    open val next: UpGrowMap<Map<String, T>>?
        get() = null
}

class UpGrowMapCard<T>(override val value: T) : UpGrowMap<T>() {
    @get:JsonIgnore
    override val next: UpGrowMap<Map<String, T>>?
        get() = null
}

class UpHoldsGrowMap(val sku: String, val held: UpGrowMap<UnwrittenReadsTest.Knock>)

/** Grows through a map's keys. */
@JsonDeserialize(`as` = UpGrowKeyedCard::class)
abstract class UpGrowKeyed<T> {
    abstract val value: T

    open val next: UpGrowKeyed<Map<T, String>>?
        get() = null
}

class UpGrowKeyedCard<T>(override val value: T) : UpGrowKeyed<T>() {
    @get:JsonIgnore
    override val next: UpGrowKeyed<Map<T, String>>?
        get() = null
}

class UpHoldsGrowKeyed(val sku: String, val held: UpGrowKeyed<UnwrittenReadsTest.Knock>)

/** Grows through a platform type's argument (`Pair`). */
@JsonDeserialize(`as` = UpGrowPairCard::class)
abstract class UpGrowPair<T> {
    abstract val value: T

    open val next: UpGrowPair<Pair<String, T>>?
        get() = null
}

class UpGrowPairCard<T>(override val value: T) : UpGrowPair<T>() {
    @get:JsonIgnore
    override val next: UpGrowPair<Pair<String, T>>?
        get() = null
}

class UpHoldsGrowPair(val sku: String, val held: UpGrowPair<UnwrittenReadsTest.Knock>)

/** Grows through an `@JsonAnyGetter`'s values. */
@JsonDeserialize(`as` = UpGrowBagCard::class)
abstract class UpGrowBag<T> {
    abstract val value: T

    @get:JsonAnyGetter
    open val extras: Map<String, UpGrowBag<List<T>>>
        get() = emptyMap()
}

class UpGrowBagCard<T>(override val value: T) : UpGrowBag<T>() {
    @get:JsonAnyGetter(enabled = false)
    @get:JsonIgnore
    override val extras: Map<String, UpGrowBag<List<T>>>
        get() = emptyMap()
}

class UpHoldsGrowBag(val sku: String, val held: UpGrowBag<UnwrittenReadsTest.Knock>)

/** The fixtures' growing type over a value its class's converter writes as a box of a `Knock`. */
class UpHoldsGrowOverClassConverted(val sku: String, val held: UcGrowFace<UpClassConverted>)

/** The fixtures' growing type over a value a serializer of its class's own writes. */
class UpHoldsGrowOverClassStringed(val sku: String, val held: UcGrowFace<UpClassStringed>)
