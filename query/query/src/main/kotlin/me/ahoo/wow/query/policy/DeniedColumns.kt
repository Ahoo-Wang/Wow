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

package me.ahoo.wow.query.policy

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.schema.NumericFormat
import me.ahoo.wow.query.schema.QuerySemanticType
import me.ahoo.wow.query.schema.Reference

/** The columns of a dataset its policy denies one caller, by a column's name or an alias of it, those below it too. */
@InternalWowApi
fun interface DeniedColumns {
    operator fun contains(column: String): Boolean

    /** Whether the field [name] beside [column] is denied, as a semantic type names a sibling. */
    fun containsBeside(column: String, name: String): Boolean {
        val parent = column.substringBeforeLast('.', missingDelimiterValue = "")
        return (if (parent.isEmpty()) name else "$parent.$name") in this
    }

    @InternalWowApi
    companion object {
        @JvmField
        val NONE: DeniedColumns = DeniedColumns { false }
    }
}

/**
 * What the values of [column] mean, naming no column of [denied]: an amount whose currency is not told is a number of
 * its scale, and a reference that does not say what it refers to is none.
 */
internal fun QuerySemanticType.without(denied: DeniedColumns, column: String): QuerySemanticType? {
    fun String?.hidden() = this != null && denied.containsBeside(column, this)
    return when (this) {
        is NumericFormat.Money -> if (currencyField.hidden()) NumericFormat.Decimal(scale) else this
        is Reference -> when {
            contextNameField.hidden() || aggregateNameField.hidden() -> null
            tenantField.hidden() -> copy(tenantField = null)
            else -> this
        }
        else -> this
    }
}
