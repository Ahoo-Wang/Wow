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

package me.ahoo.wow.query.backend

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.resolve.withinStoredDigits
import java.math.BigDecimal

/**
 * A HAVING operand as a store meets it with a metric it computes exactly (#9037): the number its text spells, so a sum
 * of 2^53 + 1 equals `9007199254740993`. An operand a double holds exactly is its double's shortest decimal text, as a
 * double operand always was, so the store is sent what it was sent before; one with more digits than any store's
 * exact decimal holds ([withinStoredDigits]) is its double's too, compared as it always was rather than refused.
 * Admission keeps every operand within a double's range.
 */
@InternalWowApi
fun BigDecimal.exactHavingOperand(): BigDecimal {
    val shortest = BigDecimal.valueOf(toDouble())
    return if (shortest.compareTo(this) == 0 || !withinStoredDigits()) shortest else this
}
