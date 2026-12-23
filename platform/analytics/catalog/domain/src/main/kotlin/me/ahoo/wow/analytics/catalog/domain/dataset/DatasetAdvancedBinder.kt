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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetricKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import java.time.format.DateTimeFormatter
import java.util.Currency

/** A bound JSON array unnest expanding [parentAlias].[column].[path] into row alias [alias]. */
internal data class BoundUnnest(
    val alias: String,
    val parentAlias: String,
    val rootSourceAlias: String,
    val column: String,
    val path: List<String>,
    val parentPath: List<String>,
) {
    /** Expands a reference against this unnest alias (`<alias>.<field>[.<rest>]`) into a reference on [rootSourceAlias]. */
    fun expand(ref: DatasetExpression.Ref): DatasetExpression.Ref =
        DatasetExpression.Ref(rootSourceAlias, column, path + ref.column + ref.path)
}

/** One bound grouping key of a [BoundRollup]. */
internal data class BoundRollupKey(
    val name: String,
    val ref: DatasetExpression.Ref,
    val sensitiveRefs: List<String>,
)

/** One bound aggregated metric of a [BoundRollup]. */
internal data class BoundRollupMetric(
    val name: String,
    val function: DatasetRollupFunction,
    val ref: DatasetExpression.Ref?,
    val sensitivity: DatasetSensitivity?,
    val sensitiveRefs: List<String>,
)

/** A bound pre-aggregated 1:N rollup subquery joined onto the primary table under [source.alias]. */
internal data class BoundRollup(
    val source: BoundSource,
    val groupBy: List<BoundRollupKey>,
    val metrics: List<BoundRollupMetric>,
    val filters: List<DatasetExpression>,
) {
    val alias: String get() = source.alias

    val outputNames: Set<String> get() = (groupBy.map { it.name } + metrics.map { it.name }).toSet()

    fun keyByName(name: String): BoundRollupKey? = groupBy.firstOrNull { it.name == name }

    fun metricByName(name: String): BoundRollupMetric? = metrics.firstOrNull { it.name == name }

    /** The value the output [name] is null for want of, its key's or its metric's; none for a count, never null. */
    fun nullFrom(name: String): DatasetExpression.Ref? = keyByName(name)?.ref
        ?: metricByName(name)?.takeIf { it.function != DatasetRollupFunction.COUNT }?.ref

    /** The rollup's output key column holding its source's tenant column, or null when tenantless. */
    fun tenantKeyName(): String? {
        val tenantCol = source.state.tenantColumn ?: return null
        return groupBy.firstOrNull { it.ref.column == tenantCol && it.ref.path.isEmpty() }?.name
    }

    /** Every underlying reference on [source] read by this rollup (group keys, metrics, filters). */
    fun allRefs(): List<DatasetExpression.Ref> =
        groupBy.map { it.ref } + metrics.mapNotNull { it.ref } + filters.flatMap { it.refs() }

    /**
     * Why grouping by a sensitive value takes an approver, whether the dataset shows the key or not: each of its values
     * is a row of its own. A key of [joinedOn] its join names already, unless the key has another name than its value.
     */
    fun keyApprovals(joinedOn: Set<String>): List<String> =
        groupBy.filter { it.sensitiveRefs.isNotEmpty() }
            .filterNot { it.name in joinedOn && it.ref == DatasetExpression.Ref(alias, it.name) }
            .map { "The rollup $alias groupBy ${it.name} reads the sensitive values ${it.sensitiveRefs}." }
}

/**
 * Binds and validates advanced wide-table features (`unnests`, `rollups`, column semantic metadata, and KPI `metrics`)
 * as pure helpers for [DatasetBinder].
 */
internal object DatasetAdvancedBinder {
    private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
    private val TIME_UNITS = setOf("nanoseconds", "microseconds", "milliseconds", "seconds", "minutes", "hours", "days")
    private const val MAX_SCALE = 34

    /**
     * The [rollups] that bind, by alias; [onSensitive] is told of each whose group keys, metrics or filters read a
     * sensitive value of its source, whether it binds or not.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList")
    fun bindRollups(
        rollups: List<DatasetRollup>,
        sources: Map<String, SourceState?>,
        aliases: MutableMap<String, BoundSource>,
        approvedOnly: Boolean,
        problems: DatasetProblems,
        approvals: MutableList<String>,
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
                rollup.alias in aliases -> problems += "The alias ${rollup.alias} names one source only."
                else -> {
                    val state = sources[rollup.sourceId]
                    if (state != null) onForbidden(state)
                    val bad = unusable(rollup.sourceId, state, approvedOnly)
                    if (bad != null) {
                        problems.absent(bad)
                    } else {
                        val boundSource = BoundSource(rollup.alias, rollup.sourceId, state!!)
                        aliases[rollup.alias] = boundSource
                        bindRollupBody(
                            rollup,
                            boundSource,
                            problems,
                            approvals,
                            onSensitive
                        )?.let { bound[rollup.alias] = it }
                    }
                }
            }
        }
        return bound
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun bindRollupBody(
        rollup: DatasetRollup,
        source: BoundSource,
        problems: DatasetProblems,
        approvals: MutableList<String>,
        onSensitive: (String) -> Unit,
    ): BoundRollup? {
        val what = "The rollup ${rollup.alias}"
        val singleAlias = mapOf(source.alias to source)
        val usedOutputs = HashSet<String>()
        var valid = true

        if (rollup.groupBy.isEmpty()) {
            problems += "$what declares one groupBy key at least."
            valid = false
        }
        val keys = rollup.groupBy.mapNotNull { key ->
            val keyWhat = "$what groupBy ${key.name}"
            if (!checkOutputName(key.name, keyWhat, usedOutputs, problems)) valid = false
            val ref = parseRollupRef(key.from, source, keyWhat, problems)
            if (ref == null) {
                valid = false
                null
            } else {
                BoundRollupKey(key.name, ref, sensitiveRefs(ref, singleAlias))
            }
        }
        if (!source.state.tenantless) {
            val tenantCol = source.state.tenantColumn
            if (tenantCol == null || keys.none { it.ref.column == tenantCol && it.ref.path.isEmpty() }) {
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
            if (!checkOutputName(metric.name, metricWhat, usedOutputs, problems)) valid = false
            val metricFrom = metric.from
            val ref = if (metricFrom == null) {
                if (metric.function != DatasetRollupFunction.COUNT) {
                    problems += "$metricWhat (${metric.function}) requires a source column."
                    valid = false
                }
                null
            } else {
                parseRollupRef(metricFrom, source, metricWhat, problems).also {
                    if (it == null) valid = false
                }
            }
            val sensitivity = ref?.let { DatasetLineage.of(it, singleAlias, keepMask = false) }
            val sensitiveRefs = ref?.let { sensitiveRefs(it, singleAlias) }.orEmpty()
            if (sensitiveRefs.isNotEmpty()) {
                approvals += "$metricWhat aggregates sensitive values $sensitiveRefs."
            }
            BoundRollupMetric(metric.name, metric.function, ref, sensitivity, sensitiveRefs)
        }

        val filterSensitive = mutableListOf<String>()
        val filters = rollup.filters.mapIndexedNotNull { index, text ->
            val filterWhat = "$what filter ${index + 1}"
            val expr = try {
                DatasetExpression.parse(text)
            } catch (error: DatasetExpressionException) {
                problems += "$filterWhat: ${error.message}"
                valid = false
                return@mapIndexedNotNull null
            }
            var ok = true
            expr.refs().forEach { ref ->
                if (ref.alias != source.alias) {
                    problems += "$filterWhat reads $ref: a rollup filter may only read ${source.alias}."
                    ok = false
                } else {
                    DatasetLineage.problem(source.state, ref)?.let {
                        problems.absent("$filterWhat reads $ref: $it")
                        ok = false
                    }
                }
            }
            if (!ok) {
                valid = false
                return@mapIndexedNotNull null
            }
            val sens = expr.refs().distinct().flatMap { sensitiveRefs(it, singleAlias) }
            if (sens.isNotEmpty()) {
                filterSensitive += sens
                approvals += "$filterWhat reads the sensitive values $sens."
            }
            expr
        }

        if ((filterSensitive + (keys.flatMap { it.sensitiveRefs } + metrics.flatMap { it.sensitiveRefs })).isNotEmpty()) {
            onSensitive(rollup.alias)
        }
        return if (valid) BoundRollup(source, keys, metrics, filters) else null
    }

    /** [ref] with its level when what it reads is sensitive, else none. */
    private fun sensitiveRefs(ref: DatasetExpression.Ref, aliases: Map<String, BoundSource>): List<String> =
        listOfNotNull(DatasetLineage.of(ref, aliases, keepMask = false)?.level?.let { "$ref ($it)" })

    private fun checkOutputName(
        name: String,
        what: String,
        used: MutableSet<String>,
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
        !used.add(name) -> {
            problems += "$what is declared once only."
            false
        }
        else -> true
    }

    private fun parseRollupRef(
        text: String,
        source: BoundSource,
        what: String,
        problems: DatasetProblems,
    ): DatasetExpression.Ref? {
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
        if (expr.alias != source.alias) {
            problems += "$what reads $expr: must reference ${source.alias}."
            return null
        }
        DatasetLineage.problem(source.state, expr)?.let {
            problems.absent("$what reads $expr: $it")
            return null
        }
        return expr
    }

    @Suppress("CyclomaticComplexMethod", "LongParameterList")
    fun bindUnnests(
        unnests: List<DatasetUnnest>,
        definition: DatasetDefinition,
        aliases: Map<String, BoundSource>,
        rollups: Map<String, BoundRollup>,
        problems: DatasetProblems,
        approvals: MutableList<String>,
    ): Map<String, BoundUnnest> {
        val bound = linkedMapOf<String, BoundUnnest>()
        unnests.forEach { unnest ->
            val what = "The unnest ${unnest.alias}"
            when {
                !NAME.matches(unnest.alias) -> problems += "$what is not a name: letters, digits and _."
                unnest.alias.startsWith(DatasetBinder.HIDDEN_ACCESS_PREFIX) ->
                    problems += "$what uses the reserved prefix ${DatasetBinder.HIDDEN_ACCESS_PREFIX}."
                unnest.alias in aliases || unnest.alias in bound ->
                    problems += "The alias ${unnest.alias} names one source or unnest only."
                else -> bindSingleUnnest(unnest, definition, aliases, rollups, bound, problems, approvals)
            }
        }
        return bound
    }

    @Suppress("LongParameterList")
    private fun bindSingleUnnest(
        unnest: DatasetUnnest,
        definition: DatasetDefinition,
        aliases: Map<String, BoundSource>,
        rollups: Map<String, BoundRollup>,
        bound: MutableMap<String, BoundUnnest>,
        problems: DatasetProblems,
        approvals: MutableList<String>,
    ) {
        val what = "The unnest ${unnest.alias}"
        val expr = try {
            DatasetExpression.parse(unnest.from)
        } catch (error: DatasetExpressionException) {
            problems += "$what: ${error.message}"
            return
        }
        if (expr !is DatasetExpression.Ref) {
            problems += "$what is ${unnest.from}: a reference <alias>.<column>[.<path>]."
            return
        }
        if (expr.alias in rollups) {
            problems += "$what reads rollup ${expr.alias}: unnest applies to a JSON source column, not a rollup."
            return
        }
        val parentUnnest = bound[expr.alias]
        val rootSource = if (parentUnnest != null) {
            aliases[parentUnnest.rootSourceAlias]
        } else {
            aliases[expr.alias]
        }
        if (rootSource == null) {
            // Another unnest that is not bound says itself why.
            if (definition.sources.none { it.alias == expr.alias } && definition.unnests.none { it.alias == expr.alias }) {
                problems += "$what reads $expr: ${expr.alias} is not an alias of the sources."
            }
            return
        }
        val canonicalRef = parentUnnest?.expand(expr) ?: expr
        val col = rootSource.state.columns.firstOrNull { it.name == canonicalRef.column }
        if (col == null) {
            problems.absent(
                "$what reads $expr: ${canonicalRef.column} is not a column of " +
                    "${rootSource.state.database}.${rootSource.state.table}."
            )
            return
        }
        if (!DatasetLineage.isJsonColumn(col.type)) {
            problems.absent("$what reads $expr: ${canonicalRef.column} is ${col.type}, not a JSON column.")
            return
        }
        DatasetLineage.problem(rootSource.state, canonicalRef)?.let {
            problems.absent("$what reads $expr: $it")
            return
        }
        DatasetLineage.arrayLevel(rootSource.state, canonicalRef)?.let { level ->
            approvals += "$what expands the sensitive values [$canonicalRef ($level)]."
        }
        val parentPath = if (parentUnnest != null) listOf(expr.column) + expr.path else expr.path
        bound[unnest.alias] = BoundUnnest(
            alias = unnest.alias,
            parentAlias = expr.alias,
            rootSourceAlias = rootSource.alias,
            column = canonicalRef.column,
            path = canonicalRef.path,
            parentPath = parentPath,
        )
    }

    fun validateColumnMetadata(column: DatasetColumn, problems: MutableList<String>) {
        val what = "The column ${column.name}"
        val columnGroup = column.group
        if (columnGroup != null && columnGroup.isBlank()) {
            problems += "$what group must not be blank."
        }
        column.semantic?.let { validateSemantic(it, "$what semantic", problems) }
        val seenValues = HashSet<String>()
        column.enumValues.forEach { entry ->
            if (!seenValues.add(entry.value)) {
                problems += "$what declares duplicate enum value [${entry.value}]."
            }
        }
    }

    /** Checks [metrics] against the columns, of which [names] are declared and [boundByName] read something there is. */
    @Suppress("CyclomaticComplexMethod")
    fun validateMetrics(
        metrics: List<DatasetMetric>,
        names: Set<String>,
        boundByName: Map<String, BoundColumn>,
        problems: DatasetProblems,
    ) {
        fun unbound(field: String, problem: String) {
            if (field in names) problems.absent(problem) else problems += problem
        }
        val seen = HashSet<String>()
        metrics.forEach { metric ->
            val what = "The metric ${metric.name}"
            when {
                !NAME.matches(metric.name) -> problems += "$what is not a name: letters, digits and _."
                metric.name.startsWith(DatasetBinder.HIDDEN_ACCESS_PREFIX) ->
                    problems += "$what uses the reserved prefix ${DatasetBinder.HIDDEN_ACCESS_PREFIX}."
                !seen.add(metric.name) -> problems += "$what is declared once only."
            }
            val metricGroup = metric.group
            if (metricGroup != null && metricGroup.isBlank()) {
                problems += "$what group must not be blank."
            }
            if (metric.kind == DatasetMetricKind.COUNT) {
                if (metric.field != null) {
                    problems += "$what (COUNT) does not take a field."
                }
            } else {
                val field = metric.field
                if (field == null) {
                    problems += "$what (${metric.kind}) requires a column field."
                } else {
                    val col = boundByName[field]
                    when {
                        col == null -> unbound(field, "$what references unknown column [$field].")
                        col.sensitivity != null ->
                            problems += "$what cannot aggregate sensitive column [$field]."
                    }
                }
            }
            if (metric.kind == DatasetMetricKind.PERCENTILE) {
                val validQuantile = metric.quantile?.let { it.isFinite() && it > 0.0 && it < 1.0 } == true
                if (!validQuantile) {
                    problems += "$what (PERCENTILE) requires quantile strictly between 0 and 1."
                }
            } else if (metric.quantile != null) {
                problems += "$what (${metric.kind}) does not accept quantile."
            }
            metric.filter?.let { filter ->
                val col = boundByName[filter.field]
                when {
                    col == null ->
                        unbound(filter.field, "$what filter references unknown column [${filter.field}].")
                    col.sensitivity != null ->
                        problems += "$what filter cannot reference sensitive column [${filter.field}]."
                }
                val hasValue = filter.value != null
                val hasValues = filter.values.isNotEmpty()
                if (hasValue == hasValues) {
                    problems += "$what filter must specify either value or values."
                }
            }
            metric.semantic?.let { validateSemantic(it, "$what semantic", problems) }
        }
    }

    @Suppress("CyclomaticComplexMethod")
    fun validateSemantic(semantic: DatasetColumnSemantic, what: String, problems: MutableList<String>) {
        when (semantic.type.uppercase()) {
            DatasetColumnSemantic.TEMPORAL_DATE -> Unit
            DatasetColumnSemantic.TEMPORAL_EPOCH -> {
                val unit = semantic.timeUnit?.lowercase()
                if (unit != null && unit !in TIME_UNITS) {
                    problems += "$what has unsupported timeUnit [${semantic.timeUnit}]."
                }
            }
            DatasetColumnSemantic.TEMPORAL_FORMATTED -> validateFormattedPattern(semantic.pattern, what, problems)
            DatasetColumnSemantic.DECIMAL -> {
                val scale = semantic.scale
                if (scale == null || scale !in 0..MAX_SCALE) {
                    problems += "$what (DECIMAL) requires scale in 0..$MAX_SCALE."
                }
            }
            DatasetColumnSemantic.MONEY -> validateMoneySemantic(semantic, what, problems)
            DatasetColumnSemantic.DURATION -> {
                val unit = semantic.timeUnit?.lowercase()
                if (unit == null || unit !in TIME_UNITS) {
                    problems += "$what (DURATION) requires a valid timeUnit."
                }
            }
            DatasetColumnSemantic.REFERENCE -> {
                if (semantic.contextName.isNullOrBlank() || semantic.aggregateName.isNullOrBlank()) {
                    problems += "$what (REFERENCE) requires non-blank contextName and aggregateName."
                }
                val tenantField = semantic.tenantField
                if (tenantField != null && tenantField.isBlank()) {
                    problems += "$what (REFERENCE) tenantField must not be blank."
                }
            }
            else -> problems += "$what has unsupported semantic type [${semantic.type}]."
        }
    }

    private fun validateFormattedPattern(pattern: String?, what: String, problems: MutableList<String>) {
        if (pattern.isNullOrBlank()) {
            problems += "$what (TEMPORAL_FORMATTED) requires a non-blank pattern."
        } else {
            try {
                DateTimeFormatter.ofPattern(pattern)
            } catch (error: IllegalArgumentException) {
                problems += "$what has invalid date pattern [$pattern]: ${error.message}"
            }
        }
    }

    private fun validateMoneySemantic(semantic: DatasetColumnSemantic, what: String, problems: MutableList<String>) {
        val hasCurrency = !semantic.currency.isNullOrBlank()
        val hasCurrencyField = !semantic.currencyField.isNullOrBlank()
        if (hasCurrency == hasCurrencyField) {
            problems += "$what (MONEY) requires exactly one of currency or currencyField."
        }
        if (hasCurrency) {
            val valid = runCatching { Currency.getInstance(semantic.currency).currencyCode == semantic.currency }
                .getOrDefault(false)
            if (!valid) problems += "$what has invalid ISO 4217 currency [${semantic.currency}]."
        }
        if (hasCurrencyField && semantic.scale == null) {
            problems += "$what (MONEY with currencyField) requires scale."
        }
        if (semantic.scale != null && semantic.scale !in 0..MAX_SCALE) {
            problems += "$what (MONEY) scale must be in 0..$MAX_SCALE."
        }
    }
}
