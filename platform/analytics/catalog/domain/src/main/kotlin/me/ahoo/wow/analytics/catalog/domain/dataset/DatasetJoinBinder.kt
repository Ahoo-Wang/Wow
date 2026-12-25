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

/** Output of [DatasetJoinBinder.bindJoins]: bound joins, visible joined aliases, and masked source aliases. */
internal data class BoundJoins(
    val joins: List<BoundJoin>,
    val joined: Set<String>,
    val maskedAliases: Set<String>,
)

/** Binds dataset joins in declaration order, enforcing tenant isolation, rollup key coverage, and join access modes. */
internal object DatasetJoinBinder {
    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList")
    fun bindJoins(
        definition: DatasetDefinition,
        subject: BoundSource?,
        aliases: Map<String, BoundSource>,
        unnests: Map<String, BoundUnnest>,
        rollups: Map<String, BoundRollup>,
        sensitiveRollups: Set<String>,
        scope: RelationScope,
        problems: DatasetProblems,
        approvals: MutableList<String>,
    ): BoundJoins {
        val joined = linkedSetOf(definition.subject)
        unnests.values.filter { it.rootSourceAlias == definition.subject }.forEach { joined += it.alias }
        val joins = mutableListOf<BoundJoin>()
        val maskedAliases = HashSet<String>()
        definition.joins.forEach { join ->
            val what = "The join of ${join.alias}"
            val knownTarget = definition.sources.any { it.alias == join.alias } ||
                definition.rollups.any { it.alias == join.alias }
            when {
                join.alias == definition.subject -> problems += "$what: the subject is not joined."
                join.alias in joined -> problems += "$what: a source is joined once."
                !knownTarget -> problems += "$what: ${join.alias} is not an alias of the sources."
            }
            if (join.on.isEmpty()) problems += "$what has no key."
            val rightScope = if (join.alias in rollups) {
                setOf(join.alias)
            } else {
                setOf(join.alias) + unnests.values.filter { it.rootSourceAlias == join.alias }.map { it.alias }
            }
            val rollup = rollups[join.alias]
            var badRollupKeyFound = false
            val rights = mutableListOf<DatasetExpression.Ref>()
            val keys = join.on.mapNotNull { key ->
                val left = scope.parseRef(key.left, joined, what, problems)
                val right = scope.parseRef(key.right, rightScope, what, problems)?.also { rights += it }
                val badRollupKey = right != null && rollup != null && rollup.keyByName(right.column) == null
                if (badRollupKey) {
                    badRollupKeyFound = true
                    problems += "$what keys on ${key.right}: a rollup join key must be a groupBy key."
                    null
                } else if (left != null && right != null) {
                    left to right
                } else {
                    null
                }
            }
            val source = aliases[join.alias]
            val effectiveMode = join.accessMode
                ?: if (join.kind == DatasetJoinKind.LEFT) JoinAccessMode.MASK_COLUMNS else JoinAccessMode.RESTRICT
            if (join.kind == DatasetJoinKind.INNER && effectiveMode == JoinAccessMode.MASK_COLUMNS) {
                problems += "$what uses MASK_COLUMNS, which is only allowed on a LEFT JOIN."
            }
            // Held whatever is there of the other side: what the joined source protects now is known.
            if (effectiveMode == JoinAccessMode.REFERENCE_ONLY) {
                val rightSensitive = scope.sensitive(rights)
                if (rightSensitive.isNotEmpty()) {
                    problems += "$what uses REFERENCE_ONLY and cannot key on sensitive values $rightSensitive."
                }
                if (join.alias in sensitiveRollups) {
                    problems += "$what uses REFERENCE_ONLY and its rollup cannot read sensitive values."
                }
            }
            val effectiveAllowUnmatched = join.kind == DatasetJoinKind.LEFT && join.allowUnmatched
            val joinBound = subject != null && source != null && keys.size == join.on.size
            if (join.alias !in joined) {
                val masked = DatasetKeys.recordMaskedJoin(join, effectiveMode, source, maskedAliases)
                val check = DatasetRollupJoinGuard.Context(
                    what = what,
                    rollup = rollup,
                    join = join,
                    definition = definition,
                    rights = rights,
                    badRollupKeyFound = badRollupKeyFound,
                    joinBound = joinBound,
                    masked = masked,
                )
                DatasetRollupJoinGuard.checkJoinKeys(check, problems, approvals)
            }
            if (joinBound) {
                tenantProblem(source, keys, scope, rollups, subject)?.let { problems += "$what $it" }
                val sensitive = scope.sensitive(keys.flatMap { listOf(it.first, it.second) })
                if (effectiveMode == JoinAccessMode.REFERENCE_ONLY) {
                    val aggregate = source.state.enrichment?.let { "${it.context}.${it.aggregate}" } ?: source.id
                    approvals += "$what exempts row-level access policy (REFERENCE_ONLY) on $aggregate."
                }
                // Whatever the mode: a shown key of the joined source gives the left value it equals.
                if (sensitive.isNotEmpty()) approvals += "$what keys on the sensitive values $sensitive."
                val preUnnested = DatasetAdvancedBinder.preUnnestedFor(join.alias, keys, unnests, source, problems)
                joins += BoundJoin(source, join.kind, keys, effectiveMode, effectiveAllowUnmatched, preUnnested)
            } else if (source != null && keysOnNoTenant(join, source, definition, rollups)) {
                // The subject or a key is not there for now: what the joined source says of its tenants still is.
                problems += "$what ${noTenantKey(source)}"
            }
            joined += join.alias
            unnests.values.filter { it.rootSourceAlias == join.alias }.forEach { joined += it.alias }
        }
        rollups.values.forEach { rollup ->
            val keys = joins.filter { it.source.alias == rollup.alias }
                .flatMap { join -> join.on.map { it.second.column } }
            approvals += rollup.keyApprovals(keys.toSet())
        }
        (definition.sources.map { it.alias } + definition.rollups.map { it.alias })
            .filter { it !in joined }
            .distinct()
            .forEach { problems += "The source $it is never joined." }
        return BoundJoins(joins, joined, maskedAliases)
    }

    /**
     * Why the join of [source] by [keys] does not keep each tenant's rows apart, or null when it does: one key pairs
     * the tenant columns of a source before it and of [source], unless [source] is a shared dimension; a dataset
     * whose [subject] is one joins shared dimensions only.
     */
    private fun tenantProblem(
        source: BoundSource,
        keys: List<Pair<DatasetExpression.Ref, DatasetExpression.Ref>>,
        scope: RelationScope,
        rollups: Map<String, BoundRollup>,
        subject: BoundSource,
    ): String? {
        if (source.state.tenantless) return null
        if (subject.state.tenantless) {
            return "brings a tenant's rows into a shared dimension's dataset, which has no tenant column to keep them apart."
        }
        val rightTenant = rollups[source.alias]?.tenantKeyName() ?: source.state.tenantColumn
        val tenant = keys.any { (left, right) ->
            val (before, leftTenant) = when (val rel = scope.relationOf(left.alias)) {
                is Relation.Table -> rel.source.state to rel.source.state.tenantColumn
                is Relation.Totals -> rel.rollup.source.state to rel.rollup.tenantKeyName()
                is Relation.Elements, null -> return@any false
            }
            !before.tenantless &&
                left.path.isEmpty() &&
                right.alias == source.alias &&
                right.path.isEmpty() &&
                left.column == leftTenant &&
                right.column == rightTenant
        }
        return if (tenant) null else noTenantKey(source)
    }

    private fun noTenantKey(source: BoundSource): String =
        "keys on no tenant: one key pairs the tenant columns, unless ${source.alias} is an approved shared dimension."

    /** Whether no key of [join], as it is written, names the tenant column of its [source], which is no shared dimension. */
    private fun keysOnNoTenant(
        join: DatasetJoin,
        source: BoundSource,
        definition: DatasetDefinition,
        rollups: Map<String, BoundRollup>,
    ): Boolean {
        if (source.state.tenantless) return false
        val rollup = rollups[source.alias]
        // A rollup that is not bound says itself why.
        if (rollup == null && definition.rollups.any { it.alias == source.alias }) return false
        val tenant = DatasetExpression.Ref(
            source.alias,
            rollup?.tenantKeyName() ?: source.state.tenantColumn ?: return true,
        )
        return join.on.none { key ->
            try {
                DatasetExpression.parse(key.right) == tenant
            } catch (_: DatasetExpressionException) {
                false
            }
        }
    }
}
