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

package me.ahoo.wow.query.dataset

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter

/**
 * Explicit access decision for one governed source of a dataset.
 *
 * An access plan compiles only when every governed source carries a [SourceGrant]; a missing decision is refused
 * rather than treated as unrestricted.
 */
@InternalWowApi
sealed interface SourceGrant {
    /** Every row of the source is admitted without attribute filtering. */
    @InternalWowApi
    data object Trusted : SourceGrant

    /** Only rows whose access record satisfies [predicate] are admitted. */
    @InternalWowApi
    class Restricted(val predicate: FilterExpression) : SourceGrant {
        init {
            require(predicate !== MatchAllFilter && predicate !== MatchNoneFilter) {
                "Use SourceGrant.Trusted or SourceGrant.Denied instead of [${predicate.javaClass.simpleName}]."
            }
        }

        override fun equals(other: Any?): Boolean = other is Restricted && predicate == other.predicate

        override fun hashCode(): Int = predicate.hashCode()

        override fun toString(): String = "SourceGrant.Restricted($predicate)"
    }

    /** No row of the source is admitted. */
    @InternalWowApi
    data object Denied : SourceGrant

    /** Conjoins two grants for the same source: the stricter decision holds. */
    infix fun and(other: SourceGrant): SourceGrant = when {
        this is Denied || other is Denied -> Denied
        this is Trusted -> other
        other is Trusted -> this
        else -> Restricted(AndFilter(listOf((this as Restricted).predicate, (other as Restricted).predicate)))
    }

    @InternalWowApi
    companion object {
        /** Converts a compiled access predicate in the [DatasetAccess] vocabulary to its explicit [SourceGrant]. */
        fun of(predicate: FilterExpression): SourceGrant = when (predicate) {
            MatchAllFilter -> Trusted
            MatchNoneFilter -> Denied
            else -> Restricted(DatasetAccess.requireComparisons(predicate))
        }
    }
}
