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

/**
 * An [unnest] that a subquery of its source expands and projects as [BoundUnnest.projectedName]: by a
 * `LEFT ARRAY JOIN` when it [keepsEmpty], so a row whose array is empty stays, else by an `ARRAY JOIN`, which drops it.
 */
internal data class UnnestStep(val unnest: BoundUnnest, val keepsEmpty: Boolean)

/**
 * Which unnests a subquery of their source expands, one `ARRAY JOIN` to each `SELECT` of it: ClickHouse's former
 * analyzer (`enable_analyzer = 0`) refuses a `SELECT` with two (#11664). An unnest that is the only one of its `SELECT`
 * stays there, so the text of a view that never had two is what it was.
 */
internal object DatasetUnnestPlan {
    /**
     * The steps of each source of a dataset, by its alias, a parent before its children. A joined source always expands
     * the unnests its `ON` reads ([BoundJoin.preUnnested]), dropping empty arrays. Its others follow once the view's own
     * `SELECT` would expand two, and keep empty arrays whatever the join's kind: a row that matched stays.
     */
    fun of(subject: String, joins: List<BoundJoin>, unnests: Collection<BoundUnnest>): Map<String, List<UnnestStep>> {
        val byAlias = unnests.associateBy { it.alias }
        val joinKeys = joins.flatMapTo(HashSet()) { it.preUnnested }
        val others = unnests.filter { it.alias !in joinKeys }
        fun othersOf(source: String): List<UnnestStep> =
            others.filter { it.rootSourceAlias == source }.map { UnnestStep(it, keepsEmpty = true) }
        return buildMap {
            othersOf(subject).takeIf { it.size > 1 }?.let { put(subject, it) }
            joins.forEach { join ->
                val keys = join.preUnnested.map { UnnestStep(byAlias.getValue(it), keepsEmpty = false) }
                val steps = if (others.size > 1) keys + othersOf(join.source.alias) else keys
                if (steps.isNotEmpty()) put(join.source.alias, steps)
            }
        }
    }

    /** The steps of a rollup's source, which drop empty arrays; none when the rollup's own `SELECT` expands its only one. */
    fun ofRollup(unnests: Collection<BoundUnnest>): List<UnnestStep> =
        if (unnests.size > 1) unnests.map { UnnestStep(it, keepsEmpty = false) } else emptyList()
}
