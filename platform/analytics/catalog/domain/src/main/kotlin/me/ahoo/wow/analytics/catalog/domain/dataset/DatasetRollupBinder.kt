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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReadUse
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitiveValue
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.domain.source.SourceState

/** One bound grouping key of a [BoundRollup], holding both the local [ref] and root-expanded [expandedRef]. */
internal data class BoundRollupKey(
    val name: String,
    val ref: DatasetExpression.Ref,
    val expandedRef: DatasetExpression.Ref,
    val sensitiveRefs: List<DatasetSensitiveValue>,
)

/**
 * One bound aggregated metric of a [BoundRollup], holding either a single [ref] or scalar [expression], plus all
 * root-expanded references [expandedRefs] for lineage, sensitivity, and `readOf` column pruning.
 */
internal data class BoundRollupMetric(
    val name: String,
    val function: DatasetRollupFunction,
    val ref: DatasetExpression.Ref?,
    val expression: DatasetExpression?,
    val expandedRefs: List<DatasetExpression.Ref>,
    val sensitivity: DatasetSensitivity?,
    val sensitiveRefs: List<DatasetSensitiveValue>,
)

/** A bound pre-aggregated 1:N rollup subquery joined onto the primary table under [source.alias]. */
internal data class BoundRollup(
    val source: BoundSource,
    val groupBy: List<BoundRollupKey>,
    val metrics: List<BoundRollupMetric>,
    val filters: List<DatasetExpression>,
    val unnests: List<BoundUnnest>,
    val complete: Boolean = true,
) {
    val alias: String get() = source.alias

    val outputNames: Set<String> get() = (groupBy.map { it.name } + metrics.map { it.name }).toSet()

    val unnestsByAlias: Map<String, BoundUnnest> get() = unnests.associateBy { it.alias }

    fun keyByName(name: String): BoundRollupKey? = groupBy.firstOrNull { it.name == name }

    fun metricByName(name: String): BoundRollupMetric? = metrics.firstOrNull { it.name == name }

    /** The unnests a subquery of [source] expands before this rollup's own `SELECT` reads them ([DatasetUnnestPlan]). */
    val expansion: List<UnnestStep> by lazy { DatasetUnnestPlan.ofRollup(unnests) }

    /** Inner [RelationScope] representing this rollup's subquery scope (`source` + `unnests`). */
    val innerScope: RelationScope by lazy { RelationScope.of(source, unnests, expanded = expansion) }

    /** The rollup's output key column holding its source's tenant column, or null when tenantless. */
    fun tenantKeyName(): String? {
        val tenantCol = source.state.tenantColumn ?: return null
        return groupBy.firstOrNull { it.expandedRef.column == tenantCol && it.expandedRef.path.isEmpty() }?.name
    }

    /** Every reference this rollup's own `SELECT` reads, as written: of [source] or of one of [unnests]. */
    fun ownRefs(): List<DatasetExpression.Ref> = groupBy.map { it.ref } +
        metrics.flatMap { listOfNotNull(it.ref) + it.expression?.refs().orEmpty() } +
        filters.flatMap { it.refs() }

    /** Every root-expanded reference on [source] read by this rollup (group keys, metrics, filters, unnests). */
    fun allRefs(): List<DatasetExpression.Ref> {
        val byAlias = unnestsByAlias
        fun expand(ref: DatasetExpression.Ref): DatasetExpression.Ref = byAlias[ref.alias]?.expand(ref) ?: ref
        return groupBy.map { it.expandedRef } +
            metrics.flatMap { it.expandedRefs } +
            filters.flatMap { it.refs() }.map(::expand) +
            unnests.map { DatasetExpression.Ref(alias, it.column) }
    }

    /**
     * Why grouping by a sensitive value takes an approver, whether the dataset shows the key or not: each of its values
     * is a row of its own. A key of [joinedOn] its join names already, unless the key has another name than its value.
     */
    fun keyApprovals(joinedOn: Set<String>): List<DatasetApproval> =
        groupBy.filter { it.sensitiveRefs.isNotEmpty() }
            .filterNot { it.name in joinedOn && it.expandedRef == DatasetExpression.Ref(alias, it.name) }
            .map {
                DatasetApproval.SensitiveRead(
                    use = DatasetReadUse.GROUP_KEY,
                    name = it.name,
                    rollup = alias,
                    values = it.sensitiveRefs,
                )
            }
}

/**
 * Binds and validates [DatasetRollup] definitions, including inner `unnests`, scalar metric `expression`s,
 * `SUM` numeric guards, array-depth checks, Cartesian guards, and full sensitivity/reference lineage.
 */
internal object DatasetRollupBinder {
    private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

    /**
     * The [rollups] that bind, by alias; [onSensitive] is told of each whose unnests, group keys, metrics or filters
     * read a sensitive value of its source, whether it binds or not.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList")
    fun bindRollups(
        rollups: List<DatasetRollup>,
        sources: Map<String, SourceState?>,
        aliases: MutableMap<String, BoundSource>,
        usedGlobalAliases: MutableSet<String>,
        approvedOnly: Boolean,
        problems: DatasetProblems,
        approvals: MutableList<DatasetApproval>,
        unusable: (String, SourceState?, Boolean) -> String?,
        onSensitive: (String) -> Unit,
        onForbidden: (SourceState) -> Unit,
    ): Map<String, BoundRollup> {
        val bound = linkedMapOf<String, BoundRollup>()
        rollups.forEach { rollup ->
            val what = "The rollup ${rollup.alias}"
            when {
                !NAME.matches(rollup.alias) -> problems += "$what is not a name: letters, digits and _."
                rollup.alias.startsWith(DatasetBinder.HIDDEN_ACCESS_PREFIX) ->
                    problems += "$what uses the reserved prefix ${DatasetBinder.HIDDEN_ACCESS_PREFIX}."
                rollup.alias.startsWith(DatasetBinder.HIDDEN_UNNEST_PREFIX) ->
                    problems += "$what uses the reserved prefix ${DatasetBinder.HIDDEN_UNNEST_PREFIX}."
                rollup.alias in aliases || rollup.alias in usedGlobalAliases ->
                    problems += "The alias ${rollup.alias} names one source only."
                else -> {
                    val state = sources[rollup.sourceId]
                    if (state != null) onForbidden(state)
                    val bad = unusable(rollup.sourceId, state, approvedOnly)
                    if (bad != null) {
                        problems.absent(bad)
                    } else {
                        val boundSource = BoundSource(rollup.alias, rollup.sourceId, state!!)
                        aliases[rollup.alias] = boundSource
                        usedGlobalAliases += rollup.alias
                        bound[rollup.alias] = bindRollupBody(
                            rollup = rollup,
                            source = boundSource,
                            usedGlobalAliases = usedGlobalAliases,
                            problems = problems,
                            approvals = approvals,
                            onSensitive = onSensitive,
                        )
                    }
                }
            }
        }
        return bound
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList")
    private fun bindRollupBody(
        rollup: DatasetRollup,
        source: BoundSource,
        usedGlobalAliases: MutableSet<String>,
        problems: DatasetProblems,
        approvals: MutableList<DatasetApproval>,
        onSensitive: (String) -> Unit,
    ): BoundRollup {
        val what = "The rollup ${rollup.alias}"
        val usedOutputs = HashSet<String>()
        var valid = true
        var sensitive = false

        val declaredUnnestAliases = rollup.unnests.mapTo(HashSet()) { it.alias }
        val (rollupUnnests, unnestsValid, unnestSensitive) = DatasetAdvancedBinder.bindRollupUnnests(
            rollup.unnests,
            source,
            usedGlobalAliases,
            what,
            problems,
            approvals,
        )
        if (!unnestsValid) valid = false
        if (unnestSensitive) sensitive = true
        val steps = DatasetUnnestPlan.ofRollup(rollupUnnests.values)
        if (!DatasetAdvancedBinder.checkProjectedNames(source, steps, problems)) valid = false

        val innerScope = RelationScope.of(
            source = source,
            unnests = rollupUnnests.values.toList(),
            declared = setOf(source.alias) + declaredUnnestAliases,
        )
        val innerVisible = setOf(source.alias) + rollupUnnests.keys
        fun expand(ref: DatasetExpression.Ref): DatasetExpression.Ref =
            rollupUnnests[ref.alias]?.expand(ref) ?: ref

        fun typedNumericOf(ref: DatasetExpression.Ref): String? =
            DatasetValueTypes.typedNumericJsonTypeOf(ref, innerScope)

        if (rollup.groupBy.isEmpty()) {
            problems += "$what declares one groupBy key at least."
            valid = false
        }
        val keys = rollup.groupBy.mapNotNull { key ->
            val keyWhat = "$what groupBy ${key.name}"
            if (!checkOutputName(key.name, keyWhat, usedOutputs, declaredUnnestAliases, problems)) valid = false
            val parsed =
                parseRollupRef(key.from, source, innerScope, innerVisible, declaredUnnestAliases, keyWhat, problems)
            if (parsed == null) {
                valid = false
                null
            } else {
                val (ref, resolved) = parsed
                if (!resolved) valid = false
                val sens = innerScope.sensitive(listOf(ref))
                if (sens.isNotEmpty()) sensitive = true
                if (resolved || innerScope.known(listOf(ref)).isNotEmpty()) {
                    BoundRollupKey(key.name, ref, expand(ref), sens)
                } else {
                    null
                }
            }
        }
        if (!source.state.tenantless) {
            val tenantCol = source.state.tenantColumn
            if (tenantCol == null || keys.none { it.expandedRef.column == tenantCol && it.expandedRef.path.isEmpty() }) {
                problems += "$what must include its tenant column $tenantCol in groupBy."
                valid = false
            }
        }

        if (rollup.metrics.isEmpty()) {
            problems += "$what declares one metric at least."
            valid = false
        }
        val metrics = rollup.metrics.mapNotNull { metric ->
            val metricWhat = "$what metric ${metric.name}"
            if (!checkOutputName(metric.name, metricWhat, usedOutputs, declaredUnnestAliases, problems)) valid = false
            val boundMetric = bindRollupMetric(
                metric = metric,
                source = source,
                rollupUnnests = rollupUnnests,
                declaredUnnestAliases = declaredUnnestAliases,
                innerScope = innerScope,
                innerVisible = innerVisible,
                typedNumericOf = ::typedNumericOf,
                metricWhat = metricWhat,
                problems = problems,
                approvals = approvals,
                markSensitive = { sensitive = true },
                markInvalid = { valid = false },
            )
            if (boundMetric == null) {
                valid = false
                null
            } else {
                if (boundMetric.sensitiveRefs.isNotEmpty()) sensitive = true
                boundMetric
            }
        }

        val filters = rollup.filters.mapIndexedNotNull { index, text ->
            val filterWhat = "$what filter ${index + 1}"
            val expr = try {
                DatasetExpression.parse(text)
            } catch (error: DatasetExpressionException) {
                problems += "$filterWhat: ${error.message}"
                valid = false
                return@mapIndexedNotNull null
            }
            val sens = innerScope.sensitive(expr.refs())
            if (sens.isNotEmpty()) {
                sensitive = true
                approvals += DatasetApproval.SensitiveRead(
                    use = DatasetReadUse.FILTER,
                    name = "${index + 1}",
                    rollup = rollup.alias,
                    values = sens,
                )
            }
            val resolved = resolveRollupExpression(
                expr = expr,
                source = source,
                rollupUnnests = rollupUnnests,
                innerScope = innerScope,
                innerVisible = innerVisible,
                declaredUnnestAliases = declaredUnnestAliases,
                what = filterWhat,
                problems = problems,
            )
            if (!resolved) {
                valid = false
                return@mapIndexedNotNull null
            }
            val before = problems.size
            DatasetPathTypes.checkTypeMismatches(expr, filterWhat, ::typedNumericOf, problems)
            if (problems.size > before) {
                valid = false
                return@mapIndexedNotNull null
            }
            expr
        }

        val beforeCartesian = problems.size
        DatasetPathTypes.checkUnnestCartesian(
            unnests = rollupUnnests.values.filter { it.complete },
            joins = emptyList(),
            filters = filters,
            whatPrefix = "$what ",
            problems = problems,
        )
        if (problems.size > beforeCartesian) valid = false

        if (sensitive) onSensitive(rollup.alias)
        return BoundRollup(source, keys, metrics, filters, rollupUnnests.values.toList(), complete = valid)
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList")
    private fun bindRollupMetric(
        metric: me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric,
        source: BoundSource,
        rollupUnnests: Map<String, BoundUnnest>,
        declaredUnnestAliases: Set<String>,
        innerScope: RelationScope,
        innerVisible: Set<String>,
        typedNumericOf: (DatasetExpression.Ref) -> String?,
        metricWhat: String,
        problems: DatasetProblems,
        approvals: MutableList<DatasetApproval>,
        markSensitive: () -> Unit,
        markInvalid: () -> Unit,
    ): BoundRollupMetric? {
        val hasFrom = metric.from != null
        val hasExpr = metric.expression != null
        if (hasFrom && hasExpr) {
            problems += "$metricWhat specifies both from and expression; set at most one."
            return null
        }
        if (!hasFrom && !hasExpr) {
            if (metric.function != DatasetRollupFunction.COUNT) {
                problems += "$metricWhat (${metric.function}) requires from or expression."
                return null
            }
            return BoundRollupMetric(
                name = metric.name,
                function = metric.function,
                ref = null,
                expression = null,
                expandedRefs = emptyList(),
                sensitivity = null,
                sensitiveRefs = emptyList(),
            )
        }
        fun expand(ref: DatasetExpression.Ref): DatasetExpression.Ref =
            rollupUnnests[ref.alias]?.expand(ref) ?: ref

        if (hasFrom) {
            val (ref, resolved) = parseRollupRef(
                metric.from!!,
                source,
                innerScope,
                innerVisible,
                declaredUnnestAliases,
                metricWhat,
                problems,
            ) ?: return null
            val sensRefs = innerScope.sensitive(listOf(ref))
            if (sensRefs.isNotEmpty()) {
                markSensitive()
                approvals += DatasetApproval.SensitiveRead(
                    use = DatasetReadUse.METRIC,
                    name = metric.name,
                    rollup = source.alias,
                    values = sensRefs,
                )
            }
            if (!resolved) {
                markInvalid()
                val known = innerScope.known(listOf(ref))
                if (known.isEmpty()) return null
                return BoundRollupMetric(
                    name = metric.name,
                    function = metric.function,
                    ref = ref,
                    expression = null,
                    expandedRefs = listOf(expand(ref)),
                    sensitivity = DatasetLineage.sensitivityOf(known.flatMap { it.origins }, keepMask = false),
                    sensitiveRefs = sensRefs,
                )
            }
            if (metric.function == DatasetRollupFunction.SUM) {
                val type = innerScope[ref].type
                if (!DatasetValueTypes.isNumericType(type)) {
                    problems += "$metricWhat (SUM) requires a numeric value, but ${metric.from} is $type."
                    return null
                }
            }
            val sensitivity = innerScope.sensitivityOf(listOf(ref), keepMask = false)
            return BoundRollupMetric(
                name = metric.name,
                function = metric.function,
                ref = ref,
                expression = null,
                expandedRefs = listOf(expand(ref)),
                sensitivity = sensitivity,
                sensitiveRefs = sensRefs,
            )
        }
        val expr = try {
            DatasetExpression.parse(metric.expression!!)
        } catch (error: DatasetExpressionException) {
            problems += "$metricWhat: ${error.message}"
            return null
        }
        val sensRefs = innerScope.sensitive(expr.refs())
        if (sensRefs.isNotEmpty()) {
            markSensitive()
            approvals += DatasetApproval.SensitiveRead(
                use = DatasetReadUse.METRIC,
                name = metric.name,
                rollup = source.alias,
                values = sensRefs,
            )
        }
        val resolved = resolveRollupExpression(
            expr = expr,
            source = source,
            rollupUnnests = rollupUnnests,
            innerScope = innerScope,
            innerVisible = innerVisible,
            declaredUnnestAliases = declaredUnnestAliases,
            what = metricWhat,
            problems = problems,
        )
        if (!resolved) return null
        val before = problems.size
        DatasetPathTypes.checkTypeMismatches(expr, metricWhat, typedNumericOf, problems)
        if (problems.size > before) return null
        if (metric.function == DatasetRollupFunction.SUM && !DatasetValueTypes.isNumericExpression(expr, innerScope)) {
            problems += "$metricWhat (SUM) requires a numeric expression."
            return null
        }
        val refs = expr.refs()
        val sensitivity = innerScope.sensitivityOf(refs, keepMask = false)
        return BoundRollupMetric(
            name = metric.name,
            function = metric.function,
            ref = null,
            expression = expr,
            expandedRefs = refs.map(::expand),
            sensitivity = sensitivity,
            sensitiveRefs = sensRefs,
        )
    }

    @Suppress("LongParameterList")
    private fun resolveRollupExpression(
        expr: DatasetExpression,
        source: BoundSource,
        rollupUnnests: Map<String, BoundUnnest>,
        innerScope: RelationScope,
        innerVisible: Set<String>,
        declaredUnnestAliases: Set<String>,
        what: String,
        problems: DatasetProblems,
    ): Boolean {
        var ok = true
        expr.refs().forEach { ref ->
            when {
                innerScope.relationOf(ref.alias) != null -> {
                    when (val outcome = innerScope.resolve(ref, innerVisible, what)) {
                        Resolution.Value -> Unit
                        is Resolution.Refused -> {
                            problems.record(outcome)
                            ok = false
                        }
                        Resolution.Unbound -> ok = false
                    }
                }
                ref.alias in declaredUnnestAliases -> ok = false
                else -> {
                    val scopeHint = if (rollupUnnests.isEmpty()) {
                        source.alias
                    } else {
                        "${source.alias} or an unnest of ${source.alias}"
                    }
                    problems += "$what reads $ref: a rollup may only read $scopeHint."
                    ok = false
                }
            }
        }
        return ok
    }

    @Suppress("LongParameterList")
    private fun parseRollupRef(
        text: String,
        source: BoundSource,
        innerScope: RelationScope,
        innerVisible: Set<String>,
        declaredUnnestAliases: Set<String>,
        what: String,
        problems: DatasetProblems,
    ): Pair<DatasetExpression.Ref, Boolean>? {
        val expr = try {
            DatasetExpression.parse(text)
        } catch (error: DatasetExpressionException) {
            problems += "$what: ${error.message}"
            return null
        }
        if (expr !is DatasetExpression.Ref) {
            problems += "$what is $text: a reference ${source.alias}.<column>."
            return null
        }
        if (innerScope.relationOf(expr.alias) == null) {
            if (expr.alias !in declaredUnnestAliases) {
                problems += "$what reads $expr: must reference ${source.alias}."
            }
            return null
        }
        return when (val outcome = innerScope.resolve(expr, innerVisible, what)) {
            Resolution.Value -> expr to true
            is Resolution.Refused -> {
                problems.record(outcome)
                expr to false
            }
            Resolution.Unbound -> expr to false
        }
    }

    private fun checkOutputName(
        name: String,
        what: String,
        used: MutableSet<String>,
        unnestAliases: Set<String>,
        problems: MutableList<String>,
    ): Boolean = when {
        !NAME.matches(name) -> {
            problems += "$what is not a name: letters, digits and _."
            false
        }
        name.startsWith(DatasetBinder.HIDDEN_ACCESS_PREFIX) -> {
            problems += "$what uses the reserved prefix ${DatasetBinder.HIDDEN_ACCESS_PREFIX}."
            false
        }
        name.startsWith(DatasetBinder.HIDDEN_UNNEST_PREFIX) -> {
            problems += "$what uses the reserved prefix ${DatasetBinder.HIDDEN_UNNEST_PREFIX}."
            false
        }
        name in unnestAliases -> {
            problems += "$what shadows rollup unnest alias $name; choose a different output name."
            false
        }
        !used.add(name) -> {
            problems += "$what is declared once only."
            false
        }
        else -> true
    }
}
