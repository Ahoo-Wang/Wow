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
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName

/*
 * The types of #8980's tests. `GrowHeld…`: the releases a Wow before #8960 recorded across a one-subtype type's growth
 * with discardHistory (the baselines in `recorded-growths/`), and what a later build holds. `GrowLoneDefault…`: a
 * one-subtype type whose subtype is its `defaultImpl`, grown into a union whose `defaultImpl` is another. `GrowKind…`: a
 * class with no type id that holds the type id's property, as a one-value enum (`GrowKindCard`) or an integer.
 */

/** The value `number` holds in `bank`: an object, which a stored string does not read as. */
data class GrowHeldNote(val text: String)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowHeldOne {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String) : GrowHeldOne
}

data class GrowHeldOneHolder(val payment: GrowHeldOne)

/** [GrowHeldOne] grown: `bank` holds `number` at another shape. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowHeldTwo {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String) : GrowHeldTwo

    @JsonTypeName("bank")
    data class Bank(val holder: String, val number: GrowHeldNote?) : GrowHeldTwo
}

data class GrowHeldTwoHolder(val payment: GrowHeldTwo)

/** [GrowHeldTwo] with `bank` its `defaultImpl`: a value with no type id reads as a `bank`. */
@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.PROPERTY,
    property = "kind",
    defaultImpl = GrowHeldDefaultTwo.Bank::class,
)
sealed interface GrowHeldDefaultTwo {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String) : GrowHeldDefaultTwo

    @JsonTypeName("bank")
    data class Bank(val holder: String, val number: GrowHeldNote?) : GrowHeldDefaultTwo
}

data class GrowHeldDefaultTwoHolder(val payment: GrowHeldDefaultTwo)

/** [GrowHeldOne] less `number`. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowHeldLess {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String) : GrowHeldLess
}

data class GrowHeldLessHolder(val payment: GrowHeldLess)

/** [GrowHeldLess] grown, `number` in neither subtype. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowHeldLessTwo {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String) : GrowHeldLessTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowHeldLessTwo
}

data class GrowHeldLessTwoHolder(val payment: GrowHeldLessTwo)

/** A class with no type id, the fields of [GrowHeldOne]'s card. */
data class GrowHeldPlain(val holder: String, val number: String)

data class GrowHeldPlainHolder(val payment: GrowHeldPlain)

/** [GrowHeldLessTwo] with `number` back in `bank`, at a shape a stored string does not read as. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowHeldBankBack {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String) : GrowHeldBankBack

    @JsonTypeName("bank")
    data class Bank(val iban: String, val number: GrowHeldNote?) : GrowHeldBankBack
}

data class GrowHeldBankBackHolder(val payment: GrowHeldBankBack)

/** [GrowHeldLessTwo] with `number` back in `card`, at a shape a stored string does not read as. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowHeldCardBack {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: GrowHeldNote?) : GrowHeldCardBack

    @JsonTypeName("bank")
    data class Bank(val iban: String) : GrowHeldCardBack
}

data class GrowHeldCardBackHolder(val payment: GrowHeldCardBack)

/** [GrowHeldLess] grown: `card` holds `number` again, as it was, and `bank` holds it at another shape. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface GrowHeldAgain {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String?) : GrowHeldAgain

    @JsonTypeName("bank")
    data class Bank(val holder: String, val number: GrowHeldNote?) : GrowHeldAgain
}

data class GrowHeldAgainHolder(val payment: GrowHeldAgain)

data class GrowNullableHeldOneHolder(val payment: GrowHeldOne?)

data class GrowNullableHeldLessHolder(val payment: GrowHeldLess?)

data class GrowNullableHeldLessTwoHolder(val payment: GrowHeldLessTwo?)

data class GrowNullableHeldBankBackHolder(val payment: GrowHeldBankBack?)

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.PROPERTY,
    property = "kind",
    defaultImpl = GrowLoneDefaultOne.Card::class,
)
sealed interface GrowLoneDefaultOne {
    @JsonTypeName("card")
    data class Card(val holder: String, val number: String) : GrowLoneDefaultOne
}

data class GrowLoneDefaultOneHolder(val payment: GrowLoneDefaultOne)

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.PROPERTY,
    property = "kind",
    defaultImpl = GrowLoneDefaultLess.Card::class,
)
sealed interface GrowLoneDefaultLess {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String) : GrowLoneDefaultLess
}

data class GrowLoneDefaultLessHolder(val payment: GrowLoneDefaultLess)

/** `number` back in `bank`, the union's `defaultImpl`: a value with no type id reads as a `bank`. */
@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.PROPERTY,
    property = "kind",
    defaultImpl = GrowBankDefaultBack.Bank::class,
)
sealed interface GrowBankDefaultBack {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String) : GrowBankDefaultBack

    @JsonTypeName("bank")
    data class Bank(val iban: String, val number: GrowHeldNote?) : GrowBankDefaultBack
}

data class GrowBankDefaultBackHolder(val payment: GrowBankDefaultBack)

/** `number` back in `bank`, `card` still the `defaultImpl`. */
@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.PROPERTY,
    property = "kind",
    defaultImpl = GrowCardDefaultBack.Card::class,
)
sealed interface GrowCardDefaultBack {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String) : GrowCardDefaultBack

    @JsonTypeName("bank")
    data class Bank(val iban: String, val number: GrowHeldNote?) : GrowCardDefaultBack
}

data class GrowCardDefaultBackHolder(val payment: GrowCardDefaultBack)

/** A one-value enum, its one value `card`'s type id. */
enum class GrowKindCard {
    @JsonProperty("card")
    CARD,
}

data class GrowKindPlain(val kind: GrowKindCard, val holder: String, val number: String)

data class GrowKindPlainHolder(val payment: GrowKindPlain)

@JsonIgnoreProperties("number")
data class GrowKindPlainLess(val kind: GrowKindCard, val holder: String)

data class GrowKindPlainLessHolder(val payment: GrowKindPlainLess)

data class GrowIntKindPlain(val kind: Int, val holder: String)

data class GrowIntKindPlainHolder(val payment: GrowIntKindPlain)

@JsonIgnoreProperties("kind")
data class GrowIntKindPlainLess(val holder: String)

data class GrowIntKindPlainLessHolder(val payment: GrowIntKindPlainLess)

/** A wrapper array's one subtype grown: `number` back in `bank`, at the same position as `card`'s value. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
sealed interface GrowArrayFieldBankTwo {
    @JsonTypeName("card")
    @JsonIgnoreProperties("number")
    data class Card(val holder: String) : GrowArrayFieldBankTwo

    @JsonTypeName("bank")
    data class Bank(val iban: String, val number: GrowHeldNote?) : GrowArrayFieldBankTwo
}

data class GrowArrayFieldBankTwoHolder(val payment: GrowArrayFieldBankTwo)

/** [GrowKindPlain] whose `kind` it does not require: a value with none is read as the union's `defaultImpl`. */
data class GrowKindOptionalPlain(val kind: GrowKindCard?, val holder: String, val number: String)

data class GrowKindOptionalPlainHolder(val payment: GrowKindOptionalPlain)

@JsonIgnoreProperties("number")
data class GrowKindOptionalPlainLess(val kind: GrowKindCard?, val holder: String)

data class GrowKindOptionalPlainLessHolder(val payment: GrowKindOptionalPlainLess)
