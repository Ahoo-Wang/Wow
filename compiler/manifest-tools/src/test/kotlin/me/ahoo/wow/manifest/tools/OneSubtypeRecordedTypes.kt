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
 * Fixtures for one-subtype `defaultImpl` and wrapper-array growth tests (`OneSubtypeTombstonesTest`).
 */

/** The value `number` holds in `bank`: an object, which a stored string does not read as. */
data class GrowHeldNote(val text: String)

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
