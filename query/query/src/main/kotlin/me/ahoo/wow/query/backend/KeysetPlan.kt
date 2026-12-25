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
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.error.QueryExecutionException

/**
 * Backend-agnostic keyset pagination plan: the disjunction of [branches] selecting every row that sorts strictly after
 * a cursor position under the protocol's total order (`NULLS FIRST` ascending, `NULLS LAST` descending).
 *
 * Each [Branch] fixes a prefix of [Branch.ties] on earlier sort keys and advances on one key via [Branch.step]. An
 * empty [branches] list matches no rows (for example, after a `NULL` on every descending key). Backends only print
 * the plan in their native query language.
 */
@InternalWowApi
class KeysetPlan(val branches: List<Branch>) {
    /** One disjunct: every key in [ties] equals its cursor value and [step] advances strictly past the cursor. */
    @InternalWowApi
    class Branch(val ties: List<Tie>, val step: Step)

    /** An equality condition on sort key [key], matching `NULL` when [isNull] is true. */
    @InternalWowApi
    class Tie(val key: Int, val isNull: Boolean)

    /** Strict advancement past the cursor value on sort key [key]. */
    @InternalWowApi
    sealed interface Step {
        /** Key [key] advances past a non-null cursor value; [orNull] is true for a nullable descending key (`NULLS LAST`). */
        @InternalWowApi
        class After(val key: Int, val orNull: Boolean) : Step

        /** Key [key] advances past a `NULL` cursor value in ascending order (`NULLS FIRST`). */
        @InternalWowApi
        class NotNull(val key: Int) : Step
    }

    /** Sort key metadata required to plan keyset advancement. */
    @InternalWowApi
    class Key(val direction: Sort.Direction, val mayHoldNull: Boolean)

    @InternalWowApi
    companion object {
        /**
         * Plans the keyset predicate after [position] for [keys], validating position length and rejecting `null` on
         * keys that cannot hold `NULL`.
         */
        fun of(keys: List<Key>, position: List<Any?>): KeysetPlan {
            if (position.size != keys.size) {
                throw QueryExecutionException("Cursor does not match its sort.")
            }
            keys.forEachIndexed { index, key ->
                if (position[index] == null && !key.mayHoldNull) {
                    throw QueryExecutionException("Cursor position holds a null value.")
                }
            }
            val branches = keys.indices.mapNotNull { index ->
                val key = keys[index]
                val step = when {
                    position[index] != null -> Step.After(
                        key = index,
                        orNull = key.direction == Sort.Direction.DESC && key.mayHoldNull,
                    )
                    key.direction == Sort.Direction.ASC -> Step.NotNull(index)
                    // Nothing sorts after a NULL in descending order (NULLS LAST).
                    else -> return@mapNotNull null
                }
                Branch(
                    ties = List(index) { tie -> Tie(tie, position[tie] == null) },
                    step = step,
                )
            }
            return KeysetPlan(branches)
        }
    }
}
