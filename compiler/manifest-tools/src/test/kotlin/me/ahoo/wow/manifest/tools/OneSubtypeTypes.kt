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
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName

/*
 * Polymorphic types that grow from one subtype to two, keeping the first one's type id (#8960): each form of type id the
 * generator accepts, with and without a `defaultImpl`, and the types the gate's rows hold beside them. `GrowXOne` and
 * `GrowXTwo` stand for one type before and after its second subtype: the same type id, `card`, in both.
 */

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowPropertyOne {
    @JsonTypeName("card")
    data class Card(val number: String) : GrowPropertyOne
}

data class GrowPropertyOneHolder(val payment: GrowPropertyOne)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowPropertyTwo {
    @JsonTypeName("card")
    data class Card(val number: String) : GrowPropertyTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowPropertyTwo
}

data class GrowPropertyTwoHolder(val payment: GrowPropertyTwo)

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.PROPERTY,
    property = "kind",
    defaultImpl = GrowPropertyDefaultOne.Card::class
)
sealed interface GrowPropertyDefaultOne {
    @JsonTypeName("card")
    data class Card(val number: String) : GrowPropertyDefaultOne
}

data class GrowPropertyDefaultOneHolder(val payment: GrowPropertyDefaultOne)

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.PROPERTY,
    property = "kind",
    defaultImpl = GrowPropertyDefaultTwo.Card::class
)
sealed interface GrowPropertyDefaultTwo {
    @JsonTypeName("card")
    data class Card(val number: String) : GrowPropertyDefaultTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowPropertyDefaultTwo
}

data class GrowPropertyDefaultTwoHolder(val payment: GrowPropertyDefaultTwo)

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.EXISTING_PROPERTY,
    property = "kind",
    visible = true,
)
sealed interface GrowExistingOne {
    @JsonTypeName("card")
    data class Card(val number: String, val kind: String = "card") : GrowExistingOne
}

data class GrowExistingOneHolder(val payment: GrowExistingOne)

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.EXISTING_PROPERTY,
    property = "kind",
    visible = true,
)
sealed interface GrowExistingTwo {
    @JsonTypeName("card")
    data class Card(val number: String, val kind: String = "card") : GrowExistingTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String, val kind: String = "bank") : GrowExistingTwo
}

data class GrowExistingTwoHolder(val payment: GrowExistingTwo)

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.EXISTING_PROPERTY,
    property = "kind",
    visible = true,
    defaultImpl = GrowExistingDefaultOne.Card::class
)
sealed interface GrowExistingDefaultOne {
    @JsonTypeName("card")
    data class Card(val number: String, val kind: String = "card") : GrowExistingDefaultOne
}

data class GrowExistingDefaultOneHolder(val payment: GrowExistingDefaultOne)

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.EXISTING_PROPERTY,
    property = "kind",
    visible = true,
    defaultImpl = GrowExistingDefaultTwo.Card::class
)
sealed interface GrowExistingDefaultTwo {
    @JsonTypeName("card")
    data class Card(val number: String, val kind: String = "card") : GrowExistingDefaultTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String, val kind: String = "bank") : GrowExistingDefaultTwo
}

data class GrowExistingDefaultTwoHolder(val payment: GrowExistingDefaultTwo)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
sealed interface GrowArrayOne {
    @JsonTypeName("card")
    data class Card(val number: String) : GrowArrayOne
}

data class GrowArrayOneHolder(val payment: GrowArrayOne)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
sealed interface GrowArrayTwo {
    @JsonTypeName("card")
    data class Card(val number: String) : GrowArrayTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowArrayTwo
}

data class GrowArrayTwoHolder(val payment: GrowArrayTwo)

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.WRAPPER_ARRAY,
    defaultImpl = GrowArrayDefaultOne.Card::class
)
sealed interface GrowArrayDefaultOne {
    @JsonTypeName("card")
    data class Card(val number: String) : GrowArrayDefaultOne
}

data class GrowArrayDefaultOneHolder(val payment: GrowArrayDefaultOne)

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.WRAPPER_ARRAY,
    defaultImpl = GrowArrayDefaultTwo.Card::class
)
sealed interface GrowArrayDefaultTwo {
    @JsonTypeName("card")
    data class Card(val number: String) : GrowArrayDefaultTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowArrayDefaultTwo
}

data class GrowArrayDefaultTwoHolder(val payment: GrowArrayDefaultTwo)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
sealed interface GrowObjectOne {
    @JsonTypeName("card")
    data class Card(val number: String) : GrowObjectOne
}

data class GrowObjectOneHolder(val payment: GrowObjectOne)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
sealed interface GrowObjectTwo {
    @JsonTypeName("card")
    data class Card(val number: String) : GrowObjectTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowObjectTwo
}

data class GrowObjectTwoHolder(val payment: GrowObjectTwo)

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.WRAPPER_OBJECT,
    defaultImpl = GrowObjectDefaultOne.Card::class
)
sealed interface GrowObjectDefaultOne {
    @JsonTypeName("card")
    data class Card(val number: String) : GrowObjectDefaultOne
}

data class GrowObjectDefaultOneHolder(val payment: GrowObjectDefaultOne)

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.WRAPPER_OBJECT,
    defaultImpl = GrowObjectDefaultTwo.Card::class
)
sealed interface GrowObjectDefaultTwo {
    @JsonTypeName("card")
    data class Card(val number: String) : GrowObjectDefaultTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowObjectDefaultTwo
}

data class GrowObjectDefaultTwoHolder(val payment: GrowObjectDefaultTwo)

@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.PROPERTY, property = "@class")
sealed interface GrowClassOne {
    data class Card(val number: String) : GrowClassOne
}

data class GrowClassOneHolder(val payment: GrowClassOne)

@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.PROPERTY, property = "@class")
sealed interface GrowClassTwo {
    data class Card(val number: String) : GrowClassTwo

    data class Bank(val iban: String) : GrowClassTwo
}

data class GrowClassTwoHolder(val payment: GrowClassTwo)

/** A one-subtype type whose `card` loses `number`, keeping `holder`: the release between [GrowFieldOne] and [GrowFieldTwo]. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowFieldLess {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String) : GrowFieldLess
}

data class GrowFieldLessHolder(val payment: GrowFieldLess)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowFieldOne {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String) : GrowFieldOne
}

data class GrowFieldOneHolder(val payment: GrowFieldOne)

/** The value `number` comes back as: an object, which a stored string does not read as. */
data class GrowNote(val text: String)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowFieldTwo {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: GrowNote?) : GrowFieldTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowFieldTwo
}

data class GrowFieldTwoHolder(val payment: GrowFieldTwo)

/** The one-subtype type back at the shape it lost: `number` an object, while the type still has one subtype. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowFieldBack {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: GrowNote?) : GrowFieldBack
}

data class GrowFieldBackHolder(val payment: GrowFieldBack)

/** A second subtype added while the first one's type id changes: a stored `card` no longer reads. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowRenamedTwo {
    @JsonTypeName("credit")
    data class Card(val number: String) : GrowRenamedTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowRenamedTwo
}

data class GrowRenamedTwoHolder(val payment: GrowRenamedTwo)

/** A class with no type id: what it stored carries none. */
data class GrowPlainCard(val number: String)

data class GrowPlainHolder(val payment: GrowPlainCard)

data class GrowNullableOneHolder(val payment: GrowPropertyOne?)

data class GrowNullableTwoHolder(val payment: GrowPropertyTwo?)

data class GrowNullableObjectOneHolder(val payment: GrowObjectOne?)

data class GrowNullableObjectTwoHolder(val payment: GrowObjectTwo?)

data class GrowNullableArrayOneHolder(val payment: GrowArrayOne?)

data class GrowNullableArrayTwoHolder(val payment: GrowArrayTwo?)

data class GrowNullableFieldOneHolder(val payment: GrowFieldOne?)

data class GrowNullableFieldLessHolder(val payment: GrowFieldLess?)

data class GrowNullableFieldTwoHolder(val payment: GrowFieldTwo?)

/** The card of [GrowFieldOne] no longer polymorphic: no type id, and `holder` alone. */
@JsonIgnoreProperties("number")
data class GrowPlainHolderCard(val holder: String)

data class GrowPlainHolderOfHolder(val payment: GrowPlainHolderCard)

/** The card of [GrowFieldOne] no longer polymorphic, with `number` back as an object. */
data class GrowPlainBackCard(val holder: String, val number: GrowNote?)

data class GrowPlainBackHolder(val payment: GrowPlainBackCard)

/** A one-value enum, which the generator writes as an `enum` of one beside the type id's `const`. */
enum class GrowScheme { VISA }

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowSchemeOne {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String, val scheme: GrowScheme) : GrowSchemeOne
}

data class GrowSchemeOneHolder(val payment: GrowSchemeOne)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowSchemeLess {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String, val scheme: GrowScheme) : GrowSchemeLess
}

data class GrowSchemeLessHolder(val payment: GrowSchemeLess)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowSchemeTwo {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: GrowNote?, val scheme: GrowScheme) : GrowSchemeTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowSchemeTwo
}

data class GrowSchemeTwoHolder(val payment: GrowSchemeTwo)

/** [GrowSchemeOne] back with `number` an object, still one subtype. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowSchemeBack {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: GrowNote?, val scheme: GrowScheme) : GrowSchemeBack
}

data class GrowNullableSchemeBackHolder(val payment: GrowSchemeBack?)

/** [GrowSchemeLess] grown by a subtype that holds `number` at another shape: `card` never held it again. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowSchemeBankTwo {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String, val scheme: GrowScheme) : GrowSchemeBankTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String, val number: GrowNote?) : GrowSchemeBankTwo
}

data class GrowSchemeBankTwoHolder(val payment: GrowSchemeBankTwo)

/** [GrowFieldLess] grown by a subtype that holds `number` at another shape. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowFieldBankTwo {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String) : GrowFieldBankTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String, val number: GrowNote?) : GrowFieldBankTwo
}

data class GrowFieldBankTwoHolder(val payment: GrowFieldBankTwo)

/*
 * A one-subtype type inside an alternative of another (`inner`), and in a list there (`inners`), which loses `x`
 * and then is no longer polymorphic with `x` back as an object.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowInnerOne {
    @JsonTypeName("i")
    data class I(val y: String, val x: String) : GrowInnerOne
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowInnerLess {
    @JsonTypeName("i")
    @JsonIgnoreProperties("x")
    data class I(val y: String) : GrowInnerLess
}

data class GrowInnerPlain(val y: String, val x: GrowNote?)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowOuterOne {
    @JsonTypeName("card")
    data class Card(val inner: GrowInnerOne, val inners: List<GrowInnerOne>) : GrowOuterOne

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowOuterOne
}

data class GrowOuterOneHolder(val payment: GrowOuterOne)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowOuterLess {
    @JsonTypeName("card")
    data class Card(val inner: GrowInnerLess, val inners: List<GrowInnerLess>) : GrowOuterLess

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowOuterLess
}

data class GrowOuterLessHolder(val payment: GrowOuterLess)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowOuterPlain {
    @JsonTypeName("card")
    data class Card(val inner: GrowInnerPlain, val inners: List<GrowInnerPlain>) : GrowOuterPlain

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowOuterPlain
}

data class GrowOuterPlainHolder(val payment: GrowOuterPlain)

/** A type that lists its subtypes (`@JsonSubTypes`) rather than sealing them: one, then two. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
@JsonSubTypes(JsonSubTypes.Type(GrowListedOneCard::class, name = "card"))
interface GrowListedOne

data class GrowListedOneCard(val number: String) : GrowListedOne

data class GrowListedOneHolder(val payment: GrowListedOne)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
@JsonSubTypes(
    JsonSubTypes.Type(GrowListedTwoCard::class, name = "card"),
    JsonSubTypes.Type(GrowListedTwoBank::class, name = "bank"),
)
interface GrowListedTwo

data class GrowListedTwoCard(val number: String) : GrowListedTwo

data class GrowListedTwoBank(val iban: String) : GrowListedTwo

data class GrowListedTwoHolder(val payment: GrowListedTwo)
