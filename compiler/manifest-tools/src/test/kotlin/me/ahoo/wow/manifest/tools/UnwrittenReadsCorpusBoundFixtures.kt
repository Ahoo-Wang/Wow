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
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer

// The comparison corpus's axes of UnwrittenReadsCorpusBoundTest: where the walk below a value read `as` another class
// stops, the declared type writing a type of its own class again. A recursive abstract type read as one class, held
// directly or in a list (its first entry a union, not a declared type's value). A generic type whose arguments grow
// through what its reader reads only, which `main`'s walk of what is written finished, against one whose arguments grow
// through what its writer writes (`UcGrowFace`), which `main`'s did not: each held directly, in a list, and below another
// declared type (`UcHoldsGrowPair`). One whose arguments grow through a getter written by a serializer of its own and
// ignored for reading, which the model's analysis of growing types does not see. A generic type written over a fixed
// argument that holds its own argument and another class, which grows no further.
// `Knock` reads a constructor parameter (`pin`) no getter writes, `Plain` one too.

/** A recursive abstract type read as one class. */
@JsonDeserialize(`as` = UcChainImpl::class)
interface UcChain {
    val next: UcChain?
    val value: UnwrittenReadsTest.Knock
}

class UcChainImpl(override val next: UcChain?, override val value: UnwrittenReadsTest.Knock) : UcChain

class UcHoldsChain(val sku: String, val held: UcChain)

class UcHoldsChains(val sku: String, val held: List<UcChain>)

/** The fixtures' generic link (`UcLinkFace`) held directly, over the argument its getter writes it over. */
class UcHoldsLinkDirect(val sku: String, val held: UcLinkFace<UnwrittenReadsTest.Plain>)

/**
 * A generic interface whose arguments grow through what its reader reads (`deeper`, a getter its reader keeps), which
 * its writer leaves out, read as a class that does not grow; its getter writes it over a fixed other argument.
 */
@JsonDeserialize(`as` = UcReadGrowCard::class)
@JsonIgnoreProperties(value = ["deeper"], allowSetters = true)
interface UcReadGrowFace<T> {
    val value: T
    val next: UcReadGrowFace<UnwrittenReadsTest.Plain>?
    val deeper: UcReadGrowFace<List<T>>?
}

@JsonIgnoreProperties("deeper")
class UcReadGrowCard<T>(override val value: T, override val next: UcReadGrowFace<UnwrittenReadsTest.Plain>?) :
    UcReadGrowFace<T> {
    override val deeper: UcReadGrowFace<List<T>>?
        get() = null
}

class UcHoldsReadGrow(val sku: String, val held: UcReadGrowFace<UnwrittenReadsTest.Knock>)

class UcHoldsReadGrows(val sku: String, val held: List<UcReadGrowFace<UnwrittenReadsTest.Knock>>)

@JsonDeserialize(`as` = UcReadGrowOuterImpl::class)
abstract class UcReadGrowOuter {
    abstract val link: UcReadGrowFace<UnwrittenReadsTest.Knock>
}

class UcReadGrowOuterImpl(override val link: UcReadGrowFace<UnwrittenReadsTest.Knock>) : UcReadGrowOuter()

class UcHoldsReadGrowOuter(val sku: String, val held: UcReadGrowOuter)

/** The fixtures' type whose arguments grow through what its writer writes (`UcGrowFace`), held directly, in a list. */
class UcHoldsGrowFace(val sku: String, val held: UcGrowFace<UnwrittenReadsTest.Knock>)

class UcHoldsGrowFaces(val sku: String, val held: List<UcGrowFace<UnwrittenReadsTest.Knock>>)

/**
 * An abstract class whose arguments grow through a getter written by a serializer of its own and ignored for reading:
 * the model's analysis of growing types follows neither, the walk of what the class writes follows the getter's type.
 */
@JsonDeserialize(`as` = UcSpinCard::class)
@JsonIgnoreProperties(value = ["deeper"], allowGetters = true)
abstract class UcSpinFace<T> {
    abstract val value: T

    @get:JsonSerialize(using = ToStringSerializer::class)
    open val deeper: UcSpinFace<List<T>>?
        get() = null
}

class UcSpinCard<T>(override val value: T) : UcSpinFace<T>()

class UcHoldsSpin(val sku: String, val held: UcSpinFace<UnwrittenReadsTest.Knock>)

/** Two values of two classes. */
class UcDuo<A, B>(val first: A, val second: B)

/** A generic interface whose getter writes it over a fixed argument that holds its holder's argument and `Plain`. */
@JsonDeserialize(`as` = UcDuoLinkCard::class)
interface UcDuoLinkFace<T> {
    val value: T
    val next: UcDuoLinkFace<UcDuo<UnwrittenReadsTest.Knock, UnwrittenReadsTest.Plain>>?
}

class UcDuoLinkCard<T>(
    override val value: T,
    override val next: UcDuoLinkFace<UcDuo<UnwrittenReadsTest.Knock, UnwrittenReadsTest.Plain>>?,
) : UcDuoLinkFace<T>

class UcHoldsDuoLink(val sku: String, val held: UcDuoLinkFace<UnwrittenReadsTest.Knock>)
