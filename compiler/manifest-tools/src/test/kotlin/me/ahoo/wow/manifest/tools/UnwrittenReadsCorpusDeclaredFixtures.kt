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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer
import tools.jackson.databind.util.Converter
import tools.jackson.databind.util.StdConverter

// The comparison corpus's axes of UnwrittenReadsCorpusAxesTest (from the order the declared type's listing is walked
// in on, of UnwrittenReadsCorpusDeclaredTest) below a value read `as` another class that
// `UnwrittenReadsCorpusReadAsFixtures.kt` does not cross, each walked as what the declared type writes: where an
// unwrapped value is declared (by the class read as only, by the declared type only, by both); how the class read as
// overrides a getter the declared type writes (with a converter, with a serializer of its own, renamed, adding a
// subtype listing; ignored and plain: `UcHoldsKnockIgnored`, `UcHoldsKnockAbstract`), and the declared type's listing
// where the class read as ignores the getter, and on its containers; the order the listing is walked in against the
// listed property's type; how the declared type is written as another object; how the declared type itself reads a
// property no member of the class read as reads; the declared type's own generic values, by their type's arguments.
// `Knock` reads a constructor parameter (`pin`) no getter writes, `Plain` one too.

/** A box of a `Knock`, unwrapped where a class holds it so: its `knock` written in that class's place. */
class UcKnockWrap(val knock: UnwrittenReadsTest.Knock)

// Where an unwrapped value is declared: by the class read as only, beside the declared type's getters, or over a getter
// the declared type writes as an object; by the declared type only, the class read as turning the unwrapping off or
// ignoring the getter; by both.

/** The class read as unwraps a value of its own, which the declared type does not declare. */
@JsonDeserialize(`as` = UcExtraFaceImpl::class)
interface UcExtraFace {
    val note: String
}

class UcExtraFaceImpl(
    override val note: String,
    @get:JsonUnwrapped @param:JsonUnwrapped val extra: UcKnockWrap,
) : UcExtraFace

class UcHoldsExtraFace(val sku: String, val held: UcExtraFace)

/** The class read as unwraps the value of a getter the declared type writes as an object, a bean below it. */
@JsonDeserialize(`as` = UcWrapUnwrappedImpl::class)
abstract class UcWrapUnwrapped {
    abstract val wrap: UcKnockWrap
}

class UcWrapUnwrappedImpl(@get:JsonUnwrapped @param:JsonUnwrapped override val wrap: UcKnockWrap) : UcWrapUnwrapped()

class UcHoldsWrapUnwrapped(val sku: String, val held: UcWrapUnwrapped)

/** The declared type unwraps its getter's value, which the class read as's override writes as an object. */
@JsonDeserialize(`as` = UcWrapOffImpl::class)
abstract class UcWrapOff {
    @get:JsonUnwrapped
    abstract val wrap: UcKnockWrap
}

class UcWrapOffImpl(@get:JsonUnwrapped(enabled = false) override val wrap: UcKnockWrap) : UcWrapOff()

class UcHoldsWrapOff(val sku: String, val held: UcWrapOff)

/** The declared type unwraps its getter's value, which the class read as ignores. */
@JsonDeserialize(`as` = UcWrapIgnoredImpl::class)
abstract class UcWrapIgnored {
    @get:JsonUnwrapped
    abstract val wrap: UcKnockWrap
}

@JsonIgnoreProperties("wrap")
class UcWrapIgnoredImpl(val number: String) : UcWrapIgnored() {
    override val wrap: UcKnockWrap get() = UcKnockWrap(UnwrittenReadsTest.Knock(number, null))
}

class UcHoldsWrapIgnored(val sku: String, val held: UcWrapIgnored)

/** Both unwrap the getter's value, a bean below it. */
@JsonDeserialize(`as` = UcWrapFlatImpl::class)
abstract class UcWrapFlat {
    @get:JsonUnwrapped
    abstract val wrap: UcKnockWrap
}

class UcWrapFlatImpl(@get:JsonUnwrapped @param:JsonUnwrapped override val wrap: UcKnockWrap) : UcWrapFlat()

class UcHoldsWrapFlat(val sku: String, val held: UcWrapFlat)

// How the class read as overrides a getter the declared type writes: with a converter, with a serializer of its own,
// renamed, adding a subtype listing the declared type's getter does not have; and the declared type's own listing,
// where the class read as ignores the getter, and of a list's elements and a map's values.

/** Writes a `Knock` as its note alone. */
class UcKnockNote : StdConverter<UnwrittenReadsTest.Knock, Map<String, String>>() {
    override fun convert(value: UnwrittenReadsTest.Knock): Map<String, String> = mapOf("note" to value.note)
}

@JsonDeserialize(`as` = UcKnockConvertedImpl::class)
abstract class UcKnockConverted {
    abstract val knock: UnwrittenReadsTest.Knock
}

class UcKnockConvertedImpl(
    @get:JsonSerialize(converter = UcKnockNote::class) override val knock: UnwrittenReadsTest.Knock,
) : UcKnockConverted()

class UcHoldsKnockConverted(val sku: String, val held: UcKnockConverted)

@JsonDeserialize(`as` = UcKnockStringedImpl::class)
abstract class UcKnockStringed {
    abstract val knock: UnwrittenReadsTest.Knock
}

class UcKnockStringedImpl(
    @get:JsonSerialize(using = ToStringSerializer::class) override val knock: UnwrittenReadsTest.Knock,
) : UcKnockStringed()

class UcHoldsKnockStringed(val sku: String, val held: UcKnockStringed)

@JsonDeserialize(`as` = UcKnockRenamedImpl::class)
abstract class UcKnockRenamed {
    abstract val knock: UnwrittenReadsTest.Knock
}

class UcKnockRenamedImpl(
    @get:JsonProperty("code") @param:JsonProperty("code") override val knock: UnwrittenReadsTest.Knock,
) : UcKnockRenamed()

class UcHoldsKnockRenamed(val sku: String, val held: UcKnockRenamed)

/** The class read as's override lists a subtype the declared type's getter does not. */
@JsonDeserialize(`as` = UcPurseOwnListedImpl::class)
abstract class UcPurseOwnListed {
    abstract val purse: UrPurse
}

class UcPurseOwnListedImpl(@get:JsonSubTypes(JsonSubTypes.Type(UrNote::class)) override val purse: UrPurse) :
    UcPurseOwnListed()

class UcHoldsPurseOwnListed(val sku: String, val held: UcPurseOwnListed)

/** The declared type's getter lists a subtype its type does not, and the class read as ignores the getter. */
@JsonDeserialize(`as` = UcPurseIgnoredImpl::class)
abstract class UcPurseIgnored {
    @get:JsonSubTypes(JsonSubTypes.Type(UrNote::class))
    abstract val purse: UrPurse
}

@JsonIgnoreProperties("purse")
class UcPurseIgnoredImpl(val number: Int) : UcPurseIgnored() {
    override val purse: UrPurse get() = UrCoin(number)
}

class UcHoldsPurseIgnored(val sku: String, val held: UcPurseIgnored)

/** A polymorphic type that names no subtype itself, each of whose subtypes holds a value of another class. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
abstract class UcPouch

class UcPouchKnock(val knock: UnwrittenReadsTest.Knock) : UcPouch()

class UcPouchPlain(val plain: UnwrittenReadsTest.Plain) : UcPouch()

/** The declared type's getters list a subtype each, of a list's elements and of a map's values. */
@JsonDeserialize(`as` = UcPouchesImpl::class)
abstract class UcPouches {
    @get:JsonSubTypes(JsonSubTypes.Type(UcPouchKnock::class))
    abstract val list: List<UcPouch>

    @get:JsonSubTypes(JsonSubTypes.Type(UcPouchPlain::class))
    abstract val map: Map<String, UcPouch>
}

class UcPouchesImpl(override val list: List<UcPouch>, override val map: Map<String, UcPouch>) : UcPouches()

class UcHoldsPouches(val sku: String, val held: UcPouches)

/** The same listing of an array's elements. */
@JsonDeserialize(`as` = UcPouchArrayImpl::class)
abstract class UcPouchArray {
    @get:JsonSubTypes(JsonSubTypes.Type(UcPouchKnock::class))
    abstract val array: Array<UcPouch>
}

class UcPouchArrayImpl(override val array: Array<UcPouch>) : UcPouchArray()

class UcHoldsPouchArray(val sku: String, val held: UcPouchArray)

/** The declared type's getter lists a class that is no subtype of its type (`Knock`) before one that is. */
@JsonDeserialize(`as` = UcStrayListedImpl::class)
abstract class UcStrayListed {
    @get:JsonSubTypes(JsonSubTypes.Type(UnwrittenReadsTest.Knock::class), JsonSubTypes.Type(UrNote::class))
    abstract val purse: UrPurse
}

class UcStrayListedImpl(override val purse: UrPurse) : UcStrayListed()

class UcHoldsStrayListed(val sku: String, val held: UcStrayListed)

/** An open class with two getters under one name: Jackson builds its serializer only to write a value of it. */
open class UcOpenConflicting {
    @get:JsonProperty("a")
    val x: Int = 1

    @get:JsonProperty("a")
    val y: Int = 2
}

/** The declared type unwraps a value of that open class, whose serializer Jackson refuses to build. */
@JsonDeserialize(`as` = UcFlatConflictImpl::class)
abstract class UcFlatConflict {
    @get:JsonUnwrapped
    abstract val inner: UcOpenConflicting
}

class UcFlatConflictImpl(override val inner: UcOpenConflicting) : UcFlatConflict()

class UcHoldsFlatConflict(val sku: String, val held: UcFlatConflict)

// The order the declared type's listing is walked in, against its type's own object: a concrete type and the subclass
// its getter lists, of the value, of a list's elements and of a map's values; a concrete polymorphic type and its
// subclass; a listing of the getter's own type.

/** A concrete class that reads a value no getter writes, and its subclass, which reads one of its own. */
open class UcBase(val note: String, pin: String?) {
    val hasPin: Boolean = pin != null
}

class UcSub(note: String, pin: String?) : UcBase(note, pin)

/** The declared type's getter lists the subclass of its concrete type. */
@JsonDeserialize(`as` = UcBaseListedImpl::class)
abstract class UcBaseListed {
    @get:JsonSubTypes(JsonSubTypes.Type(UcSub::class))
    abstract val base: UcBase
}

class UcBaseListedImpl(override val base: UcBase) : UcBaseListed()

class UcHoldsBaseListed(val sku: String, val held: UcBaseListed)

/** The same listing of a list's elements. */
@JsonDeserialize(`as` = UcBasesListedImpl::class)
abstract class UcBasesListed {
    @get:JsonSubTypes(JsonSubTypes.Type(UcSub::class))
    abstract val bases: List<UcBase>
}

class UcBasesListedImpl(override val bases: List<UcBase>) : UcBasesListed()

class UcHoldsBasesListed(val sku: String, val held: UcBasesListed)

/** The same listing of a map's values. */
@JsonDeserialize(`as` = UcBaseMapListedImpl::class)
abstract class UcBaseMapListed {
    @get:JsonSubTypes(JsonSubTypes.Type(UcSub::class))
    abstract val bases: Map<String, UcBase>
}

class UcBaseMapListedImpl(override val bases: Map<String, UcBase>) : UcBaseMapListed()

class UcHoldsBaseMapListed(val sku: String, val held: UcBaseMapListed)

/** A concrete polymorphic class that reads a value no getter writes, and its subclass, which reads one of its own. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
open class UcTagged(val note: String, pin: String?) {
    val hasPin: Boolean = pin != null
}

class UcTaggedSub(note: String, pin: String?) : UcTagged(note, pin)

/** The same listing of the polymorphic class's subclass, which the class names nowhere itself. */
@JsonDeserialize(`as` = UcTaggedListedImpl::class)
abstract class UcTaggedListed {
    @get:JsonSubTypes(JsonSubTypes.Type(UcTaggedSub::class))
    abstract val tagged: UcTagged
}

class UcTaggedListedImpl(override val tagged: UcTagged) : UcTaggedListed()

class UcHoldsTaggedListed(val sku: String, val held: UcTaggedListed)

/** The declared type's getter lists its own type. */
@JsonDeserialize(`as` = UcSelfListedImpl::class)
abstract class UcSelfListed {
    @get:JsonSubTypes(JsonSubTypes.Type(UnwrittenReadsTest.Knock::class))
    abstract val knock: UnwrittenReadsTest.Knock
}

class UcSelfListedImpl(override val knock: UnwrittenReadsTest.Knock) : UcSelfListed()

class UcHoldsSelfListed(val sku: String, val held: UcSelfListed)

// How the declared type is written as another object, which the class read as turns off: by its `@JsonValue`, a bean;
// by its class's converter, to a bean (`UcHoldsValued`: by its `@JsonValue`, a text).

/** The declared type is written as a bean by its `@JsonValue`, which the class read as turns off. */
@JsonDeserialize(`as` = UcValuedBoxImpl::class)
abstract class UcValuedBox {
    @JsonValue
    open fun box(): UcKnockWrap = UcKnockWrap(UnwrittenReadsTest.Knock("k", null))
}

class UcValuedBoxImpl(val note: String) : UcValuedBox() {
    @JsonValue(false)
    override fun box(): UcKnockWrap = UcKnockWrap(UnwrittenReadsTest.Knock(note, null))
}

class UcHoldsValuedBox(val sku: String, val held: UcValuedBox)

/** Writes a box as a box of a `Knock`. */
class UcBoxWrapping : StdConverter<UcConvertedBox, UcKnockWrap>() {
    override fun convert(value: UcConvertedBox): UcKnockWrap = UcKnockWrap(UnwrittenReadsTest.Knock("k", null))
}

/** The declared type is written as a bean by its class's converter, which the class read as turns off. */
@JsonDeserialize(`as` = UcConvertedBoxImpl::class)
@JsonSerialize(converter = UcBoxWrapping::class)
abstract class UcConvertedBox

@JsonSerialize(converter = Converter.None::class)
class UcConvertedBoxImpl(val note: String) : UcConvertedBox()

class UcHoldsConvertedBox(val sku: String, val held: UcConvertedBox)

// How the declared type itself reads `extra`, which no getter writes and the class read as's own value instantiator
// reads with no member: by its builder (`UcHoldsJavaInstantiated`: by its creator).

class UcHoldsBuiltInstantiated(val sku: String, val held: UcBuiltInstantiatedHeld)

// The declared type's own generic values, by their type's arguments: one generic interface held over two arguments and
// read `as` a class of none, so each holds the same object; one that writes itself over another, fixed, argument, below
// where another declared type writes it; one whose arguments grow at each level, written twice beside itself.

/** Read `as` a class of no type argument: a value of it over any argument is an object of that one class. */
@JsonDeserialize(`as` = UcAnyBox::class)
interface UcLooseBox<T> {
    val value: T
}

class UcAnyBox(override val value: Any?) : UcLooseBox<Any?>

class UcHoldsLooseBoxes(
    val first: UcLooseBox<UnwrittenReadsTest.Knock>,
    val second: UcLooseBox<UnwrittenReadsTest.Plain>,
)

/** A generic interface whose getter writes it over another, fixed, argument. */
@JsonDeserialize(`as` = UcLinkCard::class)
interface UcLinkFace<T> {
    val value: T
    val next: UcLinkFace<UnwrittenReadsTest.Plain>?
}

class UcLinkCard<T>(override val value: T, override val next: UcLinkFace<UnwrittenReadsTest.Plain>?) : UcLinkFace<T>

@JsonDeserialize(`as` = UcLinkOuterImpl::class)
abstract class UcLinkOuter {
    abstract val link: UcLinkFace<UnwrittenReadsTest.Knock>
}

class UcLinkOuterImpl(override val link: UcLinkFace<UnwrittenReadsTest.Knock>) : UcLinkOuter()

class UcHoldsLinkOuter(val sku: String, val held: UcLinkOuter)

/**
 * An abstract class whose own getter writes it over a list of its argument, a type whose arguments grow at each level,
 * read `as` a class that ignores that getter (Jackson's reader of it does not grow).
 */
@JsonDeserialize(`as` = UcGrowCard::class)
abstract class UcGrowFace<T> {
    abstract val value: T
    open val next: UcGrowFace<List<T>>?
        get() = null
}

class UcGrowCard<T>(override val value: T) : UcGrowFace<T>() {
    @get:JsonIgnore
    override val next: UcGrowFace<List<T>>?
        get() = null
}

/** The declared type writes the growing type twice, beside itself, over two arguments. */
@JsonDeserialize(`as` = UcGrowPairImpl::class)
abstract class UcGrowPair {
    abstract val first: UcGrowFace<UnwrittenReadsTest.Knock>
    abstract val second: UcGrowFace<UnwrittenReadsTest.Plain>
}

class UcGrowPairImpl(
    override val first: UcGrowFace<UnwrittenReadsTest.Knock>,
    override val second: UcGrowFace<UnwrittenReadsTest.Plain>,
) : UcGrowPair()

class UcHoldsGrowPair(val sku: String, val held: UcGrowPair)
