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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import java.time.format.DateTimeFormatter
import java.util.Currency

/** A bound JSON array unnest expanding [parentAlias].[column].[path] into row alias [alias] at array nesting [depth]. */
internal data class BoundUnnest(
    val alias: String,
    val parentAlias: String,
    val rootSourceAlias: String,
    val column: String,
    val path: List<String>,
    val parentPath: List<String>,
    val depth: Int = 1,
) {
    /** Expands a reference against this unnest alias (`<alias>.<field>[.<rest>]`) into a reference on [rootSourceAlias]. */
    fun expand(ref: DatasetExpression.Ref): DatasetExpression.Ref =
        DatasetExpression.Ref(rootSourceAlias, column, path + ref.column + ref.path)
}

/**
 * Binds and validates advanced wide-table features (`unnests`, right-hand pre-unnest closure, column semantic
 * metadata, and KPI `metrics`) as pure helpers for [DatasetBinder]. Rollups live in [DatasetRollupBinder].
 */
internal object DatasetAdvancedBinder {
    private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
    private val TIME_UNITS = setOf("nanoseconds", "microseconds", "milliseconds", "seconds", "minutes", "hours", "days")
    private const val MAX_SCALE = 34

    @Suppress("CyclomaticComplexMethod", "LongParameterList")
    fun bindUnnests(
        unnests: List<DatasetUnnest>,
        definition: DatasetDefinition,
        aliases: Map<String, BoundSource>,
        rollups: Map<String, BoundRollup>,
        usedGlobalAliases: MutableSet<String>,
        problems: DatasetProblems,
        approvals: MutableList<String>,
    ): Map<String, BoundUnnest> {
        val bound = linkedMapOf<String, BoundUnnest>()
        val earlierAliases = HashSet<String>()
        unnests.forEach { unnest ->
            val what = "The unnest ${unnest.alias}"
            when {
                !NAME.matches(unnest.alias) -> problems += "$what is not a name: letters, digits and _."
                unnest.alias in DatasetBinder.SCOPE ->
                    problems += "$what uses the reserved scope name ${unnest.alias}."
                unnest.alias.startsWith(DatasetBinder.HIDDEN_ACCESS_PREFIX) ->
                    problems += "$what uses the reserved prefix ${DatasetBinder.HIDDEN_ACCESS_PREFIX}."
                unnest.alias.startsWith(DatasetBinder.HIDDEN_UNNEST_PREFIX) ->
                    problems += "$what uses the reserved prefix ${DatasetBinder.HIDDEN_UNNEST_PREFIX}."
                !usedGlobalAliases.add(unnest.alias) ->
                    problems += "The alias ${unnest.alias} names one source or unnest only."
                else -> {
                    bindSingleUnnest(
                        unnest,
                        definition,
                        aliases,
                        rollups,
                        bound,
                        earlierAliases,
                        problems,
                        approvals,
                    )
                    earlierAliases += unnest.alias
                }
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
        earlierAliases: Set<String>,
        problems: DatasetProblems,
        approvals: MutableList<String>,
    ) {
        val what = "The unnest ${unnest.alias}"
        val expr = parseUnnestRef(unnest.from, what, problems) ?: return
        if (expr.alias in rollups) {
            problems += "$what reads rollup ${expr.alias}: unnest applies to a JSON source column, not a rollup."
            return
        }
        val parentUnnest = bound[expr.alias]
        val rootSource = if (parentUnnest != null) aliases[parentUnnest.rootSourceAlias] else aliases[expr.alias]
        if (rootSource == null) {
            if (definition.sources.none { it.alias == expr.alias } && expr.alias !in earlierAliases) {
                problems += "$what reads $expr: must reference a source or an earlier unnest."
            }
            return
        }
        bindUnnestOnSource(unnest.alias, expr, parentUnnest, rootSource, what, problems, approvals)?.let { (u, _) ->
            bound[unnest.alias] = u
        }
    }

    private fun parseUnnestRef(from: String, what: String, problems: MutableList<String>): DatasetExpression.Ref? {
        val expr = try {
            DatasetExpression.parse(from)
        } catch (error: DatasetExpressionException) {
            problems += "$what: ${error.message}"
            return null
        }
        if (expr !is DatasetExpression.Ref) {
            problems += "$what is $from: a reference <alias>.<column>[.<path>]."
            return null
        }
        return expr
    }

    @Suppress("LongParameterList")
    private fun bindUnnestOnSource(
        alias: String,
        expr: DatasetExpression.Ref,
        parentUnnest: BoundUnnest?,
        rootSource: BoundSource,
        what: String,
        problems: DatasetProblems,
        approvals: MutableList<String>,
    ): Pair<BoundUnnest, Boolean>? {
        if (rootSource.state.columns.any { it.name == alias }) {
            problems += "$what shadows physical column $alias on " +
                "${rootSource.state.database}.${rootSource.state.table}; choose a different unnest alias."
            return null
        }
        val canonicalRef = parentUnnest?.expand(expr) ?: expr
        val col = rootSource.state.columns.firstOrNull { it.name == canonicalRef.column }
        if (col == null) {
            problems.absent(
                "$what reads $expr: ${canonicalRef.column} is not a column of " +
                    "${rootSource.state.database}.${rootSource.state.table}.",
            )
            return null
        }
        if (!DatasetLineage.isJsonColumn(col.type)) {
            problems.absent("$what reads $expr: ${canonicalRef.column} is ${col.type}, not a JSON column.")
            return null
        }
        if (DatasetLineage.recordProblem(problems, rootSource.state, canonicalRef, "$what reads $expr")) {
            return null
        }
        val parentDepth = parentUnnest?.depth ?: 0
        DatasetPathTypes.unnestProblem(rootSource.state, canonicalRef, parentDepth, what, expr)?.let {
            problems += it
            return null
        }
        var sensitive = false
        DatasetLineage.arrayLevel(rootSource.state, canonicalRef)?.let { level ->
            approvals += "$what expands the sensitive values [$canonicalRef ($level)]."
            sensitive = true
        }
        val parentPath = if (parentUnnest != null) listOf(expr.column) + expr.path else expr.path
        return BoundUnnest(
            alias = alias,
            parentAlias = expr.alias,
            rootSourceAlias = rootSource.alias,
            column = canonicalRef.column,
            path = canonicalRef.path,
            parentPath = parentPath,
            depth = parentDepth + 1,
        ) to sensitive
    }

    /**
     * Computes the ordered ancestor closure of right-hand unnest aliases used in a join's `ON` keys, validating that no
     * synthetic `__unnest_<alias>` projection collides with a physical column on [source].
     */
    fun preUnnestedFor(
        joinAlias: String,
        keys: List<Pair<DatasetExpression.Ref, DatasetExpression.Ref>>,
        unnests: Map<String, BoundUnnest>,
        source: BoundSource,
        problems: MutableList<String>,
    ): List<String> {
        val direct = keys.map { it.second.alias }.filter { it != joinAlias && it in unnests }.toSet()
        if (direct.isEmpty()) return emptyList()
        val closure = LinkedHashSet<String>()
        direct.forEach { start ->
            var current: String? = start
            while (current != null && current in unnests) {
                closure.add(current)
                current = unnests[current]?.parentAlias
            }
        }
        val ordered = unnests.values.filter { it.alias in closure }.map { it.alias }
        val physicalNames = source.state.columns.mapTo(HashSet()) { it.name }
        ordered.forEach { alias ->
            val projected = "${DatasetBinder.HIDDEN_UNNEST_PREFIX}$alias"
            if (projected in physicalNames) {
                problems += "The join of $joinAlias pre-unnest column $projected collides with physical column " +
                    "$projected on ${source.state.database}.${source.state.table}."
            }
        }
        return ordered
    }

    /** Checks for hidden `__access_<a>_<attr>` column name collisions across governed sources. */
    fun checkHiddenAccessCollisions(
        subject: BoundSource?,
        joins: List<BoundJoin>,
        rollups: Set<String>,
        problems: MutableList<String>,
    ) {
        val seen = HashMap<String, String>()
        val governedSources = buildList {
            if (subject != null && DatasetBinder.governs(subject.state)) add(subject)
            joins.filter { it.accessMode != JoinAccessMode.REFERENCE_ONLY && DatasetBinder.governs(it.source.state) }
                .forEach { add(it.source) }
        }
        governedSources.forEach { bound ->
            val names = listOf("${DatasetBinder.HIDDEN_ACCESS_PREFIX}${bound.alias}__raw") +
                listOfNotNull(DatasetCompilerSql.recordsColumn(bound.alias).takeIf { bound.alias in rollups }) +
                bound.state.enrichment?.accessAttributes.orEmpty()
                    .map { "${DatasetBinder.HIDDEN_ACCESS_PREFIX}${bound.alias}_${it.name}" }
            names.forEach { name ->
                seen.put(name, bound.alias)?.let { prev ->
                    problems += "Hidden access column $name collides between aliases $prev and ${bound.alias}."
                }
            }
        }
    }

    /**
     * Why the governed Wow source [id] ([state]) cannot be bound into a catalog-hosted dataset:
     * distinguishes missing `wow_catalog.access_attributes` metadata or missing physical `access`/`access_*` columns
     * from sources without usable row-level policy projection metadata.
     */
    fun governedProblem(id: String, state: SourceState): String {
        if (state.governedUntrusted()) {
            return "The source $id is read by no dataset while that holds: ${state.policyClaims().joinToString(" ")}"
        }
        val enrichment = state.enrichment
        val aggregate = enrichment?.let { "${it.context}.${it.aggregate}" } ?: "its aggregate"
        if (enrichment?.access == "policy") {
            val columnNames = state.columns.mapTo(HashSet()) { it.name }
            if (enrichment.accessAttributes.isNotEmpty()) {
                val attrs = enrichment.accessAttributes.map { "access_${it.name}" }
                return DatasetLineage.accessColumnProblem(id, state, aggregate, attrs)
            }
            val hasPhysicalAccess = "access" in columnNames || columnNames.any { it.startsWith("access_") }
            if (hasPhysicalAccess) {
                return "The source $id cannot be compiled into a catalog-hosted dataset yet: the access policy of " +
                    "$aggregate decides its rows and physical access columns exist, but its wow_catalog row has no " +
                    "access_attributes metadata yet. Upgrade the owning service's ClickHouse Sink so it syncs " +
                    "wow_catalog.access_attributes and re-sync the source in the catalog, or serve this dataset " +
                    "from that service with a dataset file bound to $aggregate (scope.access)."
            }
        }
        val why = if (enrichment?.access.isNullOrEmpty()) {
            "its wow_catalog row does not say whether an access policy decides the rows of $aggregate, which reads " +
                "as one does: that service's Sink says so when its node runs the query engine"
        } else {
            "the access policy of $aggregate decides its rows"
        }
        return "The source $id cannot be read by the catalog's datasets: $why, and only the service that owns " +
            "$aggregate can evaluate the policy. Serve this dataset from that service instead: a dataset file bound " +
            "to $aggregate (scope.access)."
    }

    /** Binds and validates [unnests] scoped strictly to a single [BoundRollup] [source]. */
    @Suppress("CyclomaticComplexMethod", "LongParameterList")
    fun bindRollupUnnests(
        unnests: List<DatasetUnnest>,
        source: BoundSource,
        usedGlobalAliases: MutableSet<String>,
        rollupWhat: String,
        problems: DatasetProblems,
        approvals: MutableList<String>,
    ): Triple<Map<String, BoundUnnest>, Boolean, Boolean> {
        val bound = linkedMapOf<String, BoundUnnest>()
        val earlierAliases = HashSet<String>()
        var valid = true
        var sensitive = false
        unnests.forEach { unnest ->
            val what = "$rollupWhat unnest ${unnest.alias}"
            when {
                !NAME.matches(unnest.alias) -> {
                    problems += "$what is not a name: letters, digits and _."
                    valid = false
                }
                unnest.alias in DatasetBinder.SCOPE -> {
                    problems += "$what uses the reserved scope name ${unnest.alias}."
                    valid = false
                }
                unnest.alias.startsWith(DatasetBinder.HIDDEN_ACCESS_PREFIX) -> {
                    problems += "$what uses the reserved prefix ${DatasetBinder.HIDDEN_ACCESS_PREFIX}."
                    valid = false
                }
                unnest.alias.startsWith(DatasetBinder.HIDDEN_UNNEST_PREFIX) -> {
                    problems += "$what uses the reserved prefix ${DatasetBinder.HIDDEN_UNNEST_PREFIX}."
                    valid = false
                }
                !usedGlobalAliases.add(unnest.alias) -> {
                    problems += "The alias ${unnest.alias} names one source or unnest only."
                    valid = false
                }
                else -> {
                    val result = bindSingleRollupUnnest(
                        unnest,
                        source,
                        bound,
                        earlierAliases,
                        what,
                        problems,
                        approvals,
                    )
                    earlierAliases += unnest.alias
                    if (result == null) {
                        valid = false
                    } else {
                        bound[unnest.alias] = result.first
                        if (result.second) sensitive = true
                    }
                }
            }
        }
        return Triple(bound, valid, sensitive)
    }

    @Suppress("LongParameterList")
    private fun bindSingleRollupUnnest(
        unnest: DatasetUnnest,
        source: BoundSource,
        bound: Map<String, BoundUnnest>,
        earlierAliases: Set<String>,
        what: String,
        problems: DatasetProblems,
        approvals: MutableList<String>,
    ): Pair<BoundUnnest, Boolean>? {
        val expr = parseUnnestRef(unnest.from, what, problems) ?: return null
        val parentUnnest = bound[expr.alias]
        if (parentUnnest == null && expr.alias != source.alias) {
            if (expr.alias !in earlierAliases) {
                problems += "$what reads $expr: must reference ${source.alias} or an earlier unnest of ${source.alias}."
            }
            return null
        }
        return bindUnnestOnSource(unnest.alias, expr, parentUnnest, source, what, problems, approvals)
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
                metric.name.startsWith(DatasetBinder.HIDDEN_UNNEST_PREFIX) ->
                    problems += "$what uses the reserved prefix ${DatasetBinder.HIDDEN_UNNEST_PREFIX}."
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
