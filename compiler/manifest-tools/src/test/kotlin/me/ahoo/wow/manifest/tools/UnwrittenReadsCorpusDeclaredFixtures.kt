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
import com.fasterxml.jackson.annotation.JsonUnwrapped
import tools.jackson.databind.annotation.JsonDeserialize

// The comparison corpus's axes of UnwrittenReadsCorpusAxesTest below a value read `as` another class that
// `UnwrittenReadsCorpusReadAsFixtures.kt` does not cross, each walked as what the declared type writes: where an
// unwrapped value is declared (by the class read as only, by the declared type only, by both). `Knock` reads a
// constructor parameter (`pin`) no getter writes.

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
