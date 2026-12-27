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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode

/**
 * Tracks transitive `MASK_COLUMNS` lineage across `LEFT` joins, unnests, and rollups:
 * `maskedBy(B) = {B if B masks} ∪ maskedBy(root of every left join key)`.
 *
 * Built from definition text in join order so an unrelated absent source does not hide row-dropping or
 * masked-key refusals, and carried onto [BoundDataset] so binding and compilation share one source of truth.
 */
internal class DatasetMaskLineage private constructor(
    private val roots: Map<String, String>,
    private val masked: Map<String, Set<String>>,
) {
    /** Root source/rollup alias behind [alias] (unwrapping nested unnests), or [alias] itself. */
    fun rootOf(alias: String): String = roots[alias] ?: alias

    /**
     * Masking source aliases (`LEFT` + `MASK_COLUMNS` joins of a source held to its own access,
     * [DatasetRowAccess.ofJoined]) whose columns [alias] depends on.
     */
    fun maskedBy(alias: String): Set<String> = masked[rootOf(alias)].orEmpty()

    /**
     * Refuses any row-dropping join (`INNER` in any mode, or a `LEFT + RESTRICT` of a source held to its own access)
     * whose left join keys read a masked relation.
     */
    fun joinProblem(join: DatasetJoin, source: BoundSource?): String? {
        val governedRestrict = join.kind == DatasetJoinKind.LEFT &&
            effectiveMode(join) == JoinAccessMode.RESTRICT &&
            source != null &&
            DatasetRowAccess.ofJoined(source.state) != null
        if (join.kind != DatasetJoinKind.INNER && !governedRestrict) return null
        val sources = join.on.flatMap { parsed(it.left)?.refs().orEmpty() }
            .flatMapTo(LinkedHashSet()) { maskedBy(it.alias) }
            .toList()
        if (sources.isEmpty()) return null
        val fix = if (governedRestrict) {
            "join ${join.alias} with accessMode MASK_COLUMNS"
        } else {
            "join ${join.alias} as LEFT"
        }
        return "The join of ${join.alias} keys on $sources, whose columns a LEFT join masks from callers its " +
            "access policy denies, and drops the rows it does not match: MASK_COLUMNS keeps every row of the " +
            "subject. Join ${sources.joinToString(", ")} with accessMode RESTRICT or as INNER, or $fix."
    }

    /** Refuses a definition `WHERE` filter reading any masked relation. */
    fun filterProblem(what: String, filter: DatasetExpression): String? {
        val sources = filter.refs().flatMapTo(LinkedHashSet()) { maskedBy(it.alias) }.toList()
        if (sources.isEmpty()) return null
        return "$what reads $sources, whose columns a LEFT join masks from callers its access policy denies, and " +
            "drops rows: MASK_COLUMNS keeps every row of the subject. Join ${sources.joinToString(", ")} with " +
            "accessMode RESTRICT or as INNER, or filter in the query."
    }

    /** Refuses an `identity` column reading any masked relation, naming transitive hops as `i (through c)`. */
    fun identityProblem(identity: String, refs: List<DatasetExpression.Ref>): String? {
        val labels = maskedLabels(refs)
        if (labels.isEmpty()) return null
        return "The identity column $identity reads $labels, whose columns a LEFT join masks from " +
            "callers its access policy denies: masked, the key is null, and pages repeat or miss rows. Join it " +
            "as INNER, or with accessMode RESTRICT and a key that is never null (ifNull), or drop identity."
    }

    /** Refuses an `eventTime` column reading any masked relation, naming transitive hops as `i (through c)`. */
    fun eventTimeProblem(eventTime: String, refs: List<DatasetExpression.Ref>): String? {
        val labels = maskedLabels(refs)
        if (labels.isEmpty()) return null
        return "The eventTime column $eventTime reads $labels, whose columns a LEFT join masks from " +
            "callers its access policy denies: masked, the timestamp is null, and time-ordered aggregations skip " +
            "masked rows. Join it as INNER, or with accessMode RESTRICT, or drop eventTime."
    }

    private fun maskedLabels(refs: List<DatasetExpression.Ref>): List<String> {
        val labels = LinkedHashSet<String>()
        refs.forEach { ref ->
            val root = rootOf(ref.alias)
            maskedBy(ref.alias).forEach { source ->
                labels += if (source == root) source else "$source (through $root)"
            }
        }
        return labels.toList()
    }

    companion object {
        /** Effective [JoinAccessMode] for a join of [kind] with explicit [accessMode] (defaulting `LEFT` to `MASK_COLUMNS`). */
        fun effectiveMode(kind: DatasetJoinKind, accessMode: JoinAccessMode? = null): JoinAccessMode =
            accessMode ?: if (kind == DatasetJoinKind.LEFT) JoinAccessMode.MASK_COLUMNS else JoinAccessMode.RESTRICT

        fun effectiveMode(join: DatasetJoin): JoinAccessMode = effectiveMode(join.kind, join.accessMode)

        fun of(definition: DatasetDefinition, bound: Map<String, BoundSource>): DatasetMaskLineage {
            val declaredRelations = buildSet {
                definition.sources.forEach { add(it.alias) }
                definition.rollups.forEach { add(it.alias) }
            }
            val roots = HashMap<String, String>()
            definition.unnests.forEach { unnest ->
                if (unnest.alias !in declaredRelations) {
                    (parsed(unnest.from) as? DatasetExpression.Ref)
                        ?.let { roots.putIfAbsent(unnest.alias, roots[it.alias] ?: it.alias) }
                }
            }
            val masked = HashMap<String, Set<String>>()
            definition.joins.filter { it.alias != definition.subject && it.alias !in masked }.forEach { join ->
                val by = join.on.flatMap { parsed(it.left)?.refs().orEmpty() }
                    .flatMapTo(LinkedHashSet()) { masked[roots[it.alias] ?: it.alias].orEmpty() }
                if (masks(join, bound[join.alias])) by += join.alias
                masked.putIfAbsent(join.alias, by)
            }
            return DatasetMaskLineage(roots, masked)
        }

        private fun masks(join: DatasetJoin, source: BoundSource?): Boolean =
            join.kind == DatasetJoinKind.LEFT &&
                effectiveMode(join) == JoinAccessMode.MASK_COLUMNS &&
                source != null &&
                DatasetRowAccess.ofJoined(source.state) != null

        private fun parsed(text: String): DatasetExpression? = try {
            DatasetExpression.parse(text)
        } catch (_: DatasetExpressionException) {
            null
        }
    }
}
