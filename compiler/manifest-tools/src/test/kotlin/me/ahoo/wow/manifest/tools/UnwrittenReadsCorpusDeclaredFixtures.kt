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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonUnwrapped
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer
import tools.jackson.databind.util.StdConverter

// The comparison corpus's axes of UnwrittenReadsCorpusAxesTest below a value read `as` another class that
// `UnwrittenReadsCorpusReadAsFixtures.kt` does not cross, each walked as what the declared type writes: where an
// unwrapped value is declared (by the class read as only, by the declared type only, by both); how the class read as
// overrides a getter the declared type writes (with a converter, with a serializer of its own, renamed, adding a
// subtype listing; ignored and plain: `UcHoldsKnockIgnored`, `UcHoldsKnockAbstract`), and the declared type's listing
// where the class read as ignores the getter; the declared type's own generic values, by their type's arguments.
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
// where the class read as ignores the getter.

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

// The declared type's own generic values, by their type's arguments: one generic interface held over two arguments and
// read `as` a class of none, so each holds the same object; one that writes itself over another, fixed, argument, below
// where another declared type writes it.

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
