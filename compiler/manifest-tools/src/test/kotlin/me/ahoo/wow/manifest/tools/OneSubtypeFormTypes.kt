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
 * The types of `OneSubtypeTombstonesTest`'s rows in the other forms of type id and places (#8960): a wrapper array, a
 * wrapper object, the values of a map; a lone subtype whose class holds one `const`; a nullable one made plain.
 */

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
sealed interface GrowArrayFieldOne {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String) : GrowArrayFieldOne
}

data class GrowArrayFieldOneHolder(val payment: GrowArrayFieldOne)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
sealed interface GrowArrayFieldLess {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String) : GrowArrayFieldLess
}

data class GrowArrayFieldLessHolder(val payment: GrowArrayFieldLess)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
sealed interface GrowArrayFieldBack {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: GrowNote?) : GrowArrayFieldBack
}

data class GrowArrayFieldBackHolder(val payment: GrowArrayFieldBack)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
sealed interface GrowArrayFieldTwo {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: GrowNote?) : GrowArrayFieldTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowArrayFieldTwo
}

data class GrowArrayFieldTwoHolder(val payment: GrowArrayFieldTwo)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
sealed interface GrowArrayFieldPairOne {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String) : GrowArrayFieldPairOne

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowArrayFieldPairOne
}

data class GrowArrayFieldPairOneHolder(val payment: GrowArrayFieldPairOne)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
sealed interface GrowArrayFieldPairLess {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String) : GrowArrayFieldPairLess

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowArrayFieldPairLess
}

data class GrowArrayFieldPairLessHolder(val payment: GrowArrayFieldPairLess)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
sealed interface GrowObjectFieldOne {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String) : GrowObjectFieldOne
}

data class GrowObjectFieldOneHolder(val payment: GrowObjectFieldOne)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
sealed interface GrowObjectFieldLess {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String) : GrowObjectFieldLess
}

data class GrowObjectFieldLessHolder(val payment: GrowObjectFieldLess)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
sealed interface GrowObjectFieldTwo {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: GrowNote?) : GrowObjectFieldTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowObjectFieldTwo
}

data class GrowObjectFieldTwoHolder(val payment: GrowObjectFieldTwo)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
sealed interface GrowObjectFieldPairOne {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String) : GrowObjectFieldPairOne

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowObjectFieldPairOne
}

data class GrowObjectFieldPairOneHolder(val payment: GrowObjectFieldPairOne)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
sealed interface GrowObjectFieldPairLess {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String) : GrowObjectFieldPairLess

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowObjectFieldPairLess
}

data class GrowObjectFieldPairLessHolder(val payment: GrowObjectFieldPairLess)

data class GrowMapOneHolder(val payment: Map<String, GrowFieldOne>)

data class GrowMapLessHolder(val payment: Map<String, GrowFieldLess>)

data class GrowMapTwoHolder(val payment: Map<String, GrowFieldTwo>)

data class GrowMapPairLessHolder(val payment: Map<String, GrowPairLess>)

/** A lone subtype whose class holds one property, a one-value enum, which the generator writes as a `const`. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowLoneEnumOne {
    @JsonTypeName("card")
    data class Card(val scheme: GrowScheme) : GrowLoneEnumOne
}

data class GrowLoneEnumOneHolder(val payment: GrowLoneEnumOne)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowLoneEnumTwo {
    @JsonTypeName("card")
    data class Card(val scheme: GrowScheme) : GrowLoneEnumTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowLoneEnumTwo
}

data class GrowLoneEnumTwoHolder(val payment: GrowLoneEnumTwo)

data class GrowNullablePlainLessHolder(val payment: GrowPlainHolderCard?)

/** A one-value enum of another value under the same name as [GrowScheme]'s field, which the generator writes as a `const`. */
enum class GrowBankScheme { SWIFT }

/**
 * [GrowSchemeOne] grown by a subtype holding `scheme` too, of another value: two places hold a value of their own in
 * each subtype, `kind` and `scheme`, so the walk cannot tell which is the type id and does not enter the union.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowSchemeBothTwo {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: GrowNote?, val scheme: GrowScheme) : GrowSchemeBothTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String, val scheme: GrowBankScheme) : GrowSchemeBothTwo
}

data class GrowSchemeBothTwoHolder(val payment: GrowSchemeBothTwo)

/** A plain nested object, no type id, held nullable: `zip` a string, gone, then back as an object. */
data class GrowAddressOne(val street: String, val zip: String)

@JsonIgnoreProperties("zip")
data class GrowAddressLess(val street: String)

data class GrowAddressBack(val street: String, val zip: GrowNote?)

data class GrowNullableAddressOneHolder(val payment: GrowAddressOne?)

data class GrowNullableAddressLessHolder(val payment: GrowAddressLess?)

data class GrowNullableAddressBackHolder(val payment: GrowAddressBack?)

data class GrowNullableAddressesOneHolder(val payment: List<GrowAddressOne>?)

data class GrowNullableAddressesLessHolder(val payment: List<GrowAddressLess>?)

data class GrowNullableAddressesBackHolder(val payment: List<GrowAddressBack>?)

data class GrowNullableSchemeHolder(val payment: GrowScheme?)
