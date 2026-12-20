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

package me.ahoo.wow.api.query

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko

@Poko
class IsEmptyFilter @InternalWowApi constructor(override val field: QueryField<*>) : FieldPredicate {
    override val operator: FilterOperator = FilterOperator.IS_EMPTY

    override fun withField(field: QueryField<*>): IsEmptyFilter = IsEmptyFilter(field)

    companion object {
        /** A [IsEmptyFilter] of the given values. */
        @JvmStatic
        fun of(field: QueryField<*>): IsEmptyFilter = IsEmptyFilter(field)
    }
}

@Poko
class IsEmptyStringFilter @InternalWowApi constructor(override val field: QueryField<*>) : FieldPredicate {
    override val operator: FilterOperator = FilterOperator.IS_EMPTY_STRING

    override fun withField(field: QueryField<*>): IsEmptyStringFilter = IsEmptyStringFilter(field)

    companion object {
        /** A [IsEmptyStringFilter] of the given values. */
        @JvmStatic
        fun of(field: QueryField<*>): IsEmptyStringFilter = IsEmptyStringFilter(field)
    }
}

@Poko
class IsNotEmptyStringFilter @InternalWowApi constructor(override val field: QueryField<*>) : FieldPredicate {
    override val operator: FilterOperator = FilterOperator.IS_NOT_EMPTY_STRING

    override fun withField(field: QueryField<*>): IsNotEmptyStringFilter = IsNotEmptyStringFilter(field)

    companion object {
        /** A [IsNotEmptyStringFilter] of the given values. */
        @JvmStatic
        fun of(field: QueryField<*>): IsNotEmptyStringFilter = IsNotEmptyStringFilter(field)
    }
}

@Poko
class IsNullFilter @InternalWowApi constructor(override val field: QueryField<*>) : FieldPredicate {
    override val operator: FilterOperator = FilterOperator.IS_NULL

    override fun withField(field: QueryField<*>): IsNullFilter = IsNullFilter(field)

    companion object {
        /** A [IsNullFilter] of the given values. */
        @JvmStatic
        fun of(field: QueryField<*>): IsNullFilter = IsNullFilter(field)
    }
}

@Poko
class IsNotNullFilter @InternalWowApi constructor(override val field: QueryField<*>) : FieldPredicate {
    override val operator: FilterOperator = FilterOperator.IS_NOT_NULL

    override fun withField(field: QueryField<*>): IsNotNullFilter = IsNotNullFilter(field)

    companion object {
        /** A [IsNotNullFilter] of the given values. */
        @JvmStatic
        fun of(field: QueryField<*>): IsNotNullFilter = IsNotNullFilter(field)
    }
}

@Poko
class ExistsFilter @InternalWowApi constructor(override val field: QueryField<*>) : FieldPredicate {
    override val operator: FilterOperator = FilterOperator.EXISTS

    override fun withField(field: QueryField<*>): ExistsFilter = ExistsFilter(field)

    companion object {
        /** A [ExistsFilter] of the given values. */
        @JvmStatic
        fun of(field: QueryField<*>): ExistsFilter = ExistsFilter(field)
    }
}

@Poko
class NotExistsFilter @InternalWowApi constructor(override val field: QueryField<*>) : FieldPredicate {
    override val operator: FilterOperator = FilterOperator.NOT_EXISTS

    override fun withField(field: QueryField<*>): NotExistsFilter = NotExistsFilter(field)

    companion object {
        /** A [NotExistsFilter] of the given values. */
        @JvmStatic
        fun of(field: QueryField<*>): NotExistsFilter = NotExistsFilter(field)
    }
}
