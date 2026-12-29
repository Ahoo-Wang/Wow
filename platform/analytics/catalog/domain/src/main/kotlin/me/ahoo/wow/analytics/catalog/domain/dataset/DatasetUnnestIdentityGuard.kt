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

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest

/**
 * Guards a dataset's top-level `unnests` against an `identity` that leaves one of them out: every element is a row of
 * its own, so an identity that reads nothing of an unnest names all of its rows at once, and a cursor or a stream that
 * goes on after one of them skips the others (#11665).
 *
 * The rule is necessary, not sufficient: elements that repeat a value within one array, and the rows a plain 1:N join
 * repeats, still share an identity that reads every unnest. The query runtime refuses those as it reads them, when two
 * records of a keyset page share a cursor position.
 */
internal object DatasetUnnestIdentityGuard {
    /**
     * Why the column [identity], whose expression reads [refs], does not tell the rows of [unnests] apart, or null when
     * it reads a value of each. [unnests] are the declared ones, bound or not: a source that is absent for now does not
     * hide what is wrong with the definition itself. When [maskLineage] masks an unread one, the advice names the join
     * to change first, as an identity may not read a masked column.
     */
    fun problem(
        identity: String,
        refs: List<DatasetExpression.Ref>,
        unnests: List<DatasetUnnest>,
        maskLineage: DatasetMaskLineage,
    ): String? {
        val read = refs.mapTo(HashSet()) { it.alias }
        val unread = unnests.map { it.alias }.distinct().filterNot { it in read }
        if (unread.isEmpty()) return null
        val masking = unread.flatMapTo(LinkedHashSet()) { maskLineage.maskedBy(it) }.toList()
        val join = if (masking.isEmpty()) "" else "join $masking as INNER or with accessMode RESTRICT, and "
        return "The identity column $identity reads nothing of the unnests $unread, whose every element is a row " +
            "of its own, so it names several rows: ${join}include in $identity a value of each that is never " +
            "null, such as ifNull(toString(${unread.first()}.id), ''), or drop identity."
    }
}
