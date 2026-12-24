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
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName

/*
 * The types of `OneSubtypeTombstonesTest`'s releases beside those of `OneSubtypeTypes.kt` (#8960): `number` a string
 * in the first, gone in the second, back as an object ([GrowNote]) in the third, in a type with one subtype (`GrowField…`),
 * two (`GrowPair…`) or none (`GrowPlain…`); and the same of `x` in a type inside an alternative and its list (`GrowOuter…`).
 */

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowPairOne {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String) : GrowPairOne

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowPairOne
}

data class GrowPairOneHolder(val payment: GrowPairOne)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowPairLess {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String) : GrowPairLess

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowPairLess
}

data class GrowPairLessHolder(val payment: GrowPairLess)

/** [GrowFieldBack] read with no type id as its one subtype. */
@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.PROPERTY,
    property = "kind",
    defaultImpl = GrowFieldDefaultBack.Card::class
)
sealed interface GrowFieldDefaultBack {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: GrowNote?) : GrowFieldDefaultBack
}

data class GrowFieldDefaultBackHolder(val payment: GrowFieldDefaultBack)

data class GrowPlainFieldCard(val holder: String, val number: String)

data class GrowPlainFieldHolder(val payment: GrowPlainFieldCard)

data class GrowNullablePlainFieldHolder(val payment: GrowPlainFieldCard?)

data class GrowNullableFieldBackHolder(val payment: GrowFieldBack?)

data class GrowNullableFieldBankTwoHolder(val payment: GrowFieldBankTwo?)

data class GrowNullablePlainBackHolder(val payment: GrowPlainBackCard?)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowInnerBack {
    @JsonTypeName("i")
    data class I(val y: String, val x: GrowNote?) : GrowInnerBack
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowInnerPairOne {
    @JsonTypeName("i")
    data class I(val y: String, val x: String) : GrowInnerPairOne

    @JsonTypeName("j")
    data class J(val z: String) : GrowInnerPairOne
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowInnerPairLess {
    @JsonTypeName("i")
    @JsonIgnoreProperties("x")
    data class I(val y: String) : GrowInnerPairLess

    @JsonTypeName("j")
    data class J(val z: String) : GrowInnerPairLess
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowInnerPairBack {
    @JsonTypeName("i")
    data class I(val y: String, val x: GrowNote?) : GrowInnerPairBack

    @JsonTypeName("j")
    data class J(val z: String) : GrowInnerPairBack
}

/** `x` back in the other subtype, `j`, which never held it. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowInnerPairJBack {
    @JsonTypeName("i")
    @JsonIgnoreProperties("x")
    data class I(val y: String) : GrowInnerPairJBack

    @JsonTypeName("j")
    data class J(val z: String, val x: GrowNote?) : GrowInnerPairJBack
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowOuterBack {
    @JsonTypeName("card")
    data class Card(val inner: GrowInnerBack, val inners: List<GrowInnerBack>) : GrowOuterBack

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowOuterBack
}

data class GrowOuterBackHolder(val payment: GrowOuterBack)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowOuterPairOne {
    @JsonTypeName("card")
    data class Card(val inner: GrowInnerPairOne, val inners: List<GrowInnerPairOne>) : GrowOuterPairOne

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowOuterPairOne
}

data class GrowOuterPairOneHolder(val payment: GrowOuterPairOne)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowOuterPairLess {
    @JsonTypeName("card")
    data class Card(val inner: GrowInnerPairLess, val inners: List<GrowInnerPairLess>) : GrowOuterPairLess

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowOuterPairLess
}

data class GrowOuterPairLessHolder(val payment: GrowOuterPairLess)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowOuterPairBack {
    @JsonTypeName("card")
    data class Card(val inner: GrowInnerPairBack, val inners: List<GrowInnerPairBack>) : GrowOuterPairBack

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowOuterPairBack
}

data class GrowOuterPairBackHolder(val payment: GrowOuterPairBack)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowOuterPairJBack {
    @JsonTypeName("card")
    data class Card(val inner: GrowInnerPairJBack, val inners: List<GrowInnerPairJBack>) : GrowOuterPairJBack

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowOuterPairJBack
}

data class GrowOuterPairJBackHolder(val payment: GrowOuterPairJBack)
