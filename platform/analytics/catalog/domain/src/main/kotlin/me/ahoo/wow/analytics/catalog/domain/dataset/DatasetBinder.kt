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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReadUse
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.domain.source.SourceState

/**
 * Checks a dataset's definition against the catalog's sources as they are now (-2),
 * a pure function of both: the sources are reviewed or adopted, on the table they describe and on one warehouse; each
 * source but the subject is joined once, after the sources its keys read, on the tenant unless it is an approved
 * shared dimension; the references name the sources' columns; the expressions parse and call only the allowed
 * functions; and each column's protection follows its lineage.
 */
internal object DatasetBinder {
    /** The names the dataset's scope columns take: the subject's tenant, owner and space. */
    const val TENANT: String = "tenant_id"
    const val OWNER: String = "owner_id"
    const val SPACE: String = "space_id"
    val SCOPE: Set<String> = setOf(TENANT, OWNER, SPACE)

    /** Reserved column-name prefix for hidden access columns inlined into compiled wide-table views. */
    const val HIDDEN_ACCESS_PREFIX: String = "__access_"

    /** Reserved prefix for the elements of the unnests that a subquery of their source expands ([DatasetUnnestPlan]). */
    const val HIDDEN_UNNEST_PREFIX: String = "__unnest_"

    private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

    sealed interface Result {
        data class Bound(val dataset: BoundDataset) : Result

        /**
         * Why it does not bind; [absent] when all that is wrong is what is not there for now ([DatasetProblems]), and no
         * source it reads is one the catalog may not read at all.
         */
        data class Invalid(
            val problems: List<String>,
            val absent: Boolean = false,
            val protection: DatasetProtection = DatasetProtection.NONE,
        ) : Result
    }

    /** [definition] over [sources], each source it names by id as the catalog has it now, or null when it has none. */
    @Suppress("CyclomaticComplexMethod", "LongMethod") // One phase after another, each recording its problems.
    fun bind(definition: DatasetDefinition, sources: Map<String, SourceState?>, approvedOnly: Boolean = false): Result {
        val problems = DatasetProblems()
        var forbidden = false
        val aliases = linkedMapOf<String, BoundSource>()
        val usedGlobalAliases = HashSet<String>()
        definition.sources.forEach { source ->
            if (!NAME.matches(source.alias)) {
                problems += "The alias ${source.alias} is not a name: letters, digits and _."
            } else if (source.alias.startsWith(HIDDEN_UNNEST_PREFIX)) {
                problems += "The alias ${source.alias} uses the reserved prefix $HIDDEN_UNNEST_PREFIX."
            } else if (source.alias in aliases) {
                problems += "The alias ${source.alias} names one source only."
            } else {
                usedGlobalAliases += source.alias
                val state = sources[source.sourceId]
                forbidden = forbidden || state != null && DatasetSourceChecks.unbindable(state)
                val unusable = DatasetSourceChecks.unusable(source.sourceId, state, approvedOnly)
                if (unusable != null) {
                    problems.absent(unusable)
                } else {
                    aliases[source.alias] = BoundSource(source.alias, source.sourceId, state!!)
                }
            }
        }
        if (definition.sources.isEmpty()) problems += "A dataset reads one source at least."
        val approvals = mutableListOf<DatasetApproval>()
        val sensitiveRollups = HashSet<String>()
        val rollups = DatasetRollupBinder.bindRollups(
            definition.rollups,
            sources,
            aliases,
            usedGlobalAliases,
            approvedOnly,
            problems,
            approvals,
            DatasetSourceChecks::unusable,
            onSensitive = sensitiveRollups::add,
        ) { state -> forbidden = forbidden || DatasetSourceChecks.unbindable(state) }
        val warehouses = aliases.values.map { it.state.connection to it.state.engine }.distinct()
        if (warehouses.size > 1) problems += "A dataset reads one warehouse only, not $warehouses."
        val subject = aliases[definition.subject]
        if (definition.sources.none { it.alias == definition.subject }) {
            // A rollup has an alias too, but only a join reads its groups: its rows are no subject's.
            problems += if (definition.rollups.any { it.alias == definition.subject }) {
                "The subject ${definition.subject} is a rollup: the subject is one of the sources, which a rollup joins."
            } else {
                "The subject ${definition.subject} is not an alias of the sources."
            }
            // Every join and reference is read from the subject on: without it, nothing else can be checked.
            return Result.Invalid(problems)
        }
        val unnests = DatasetAdvancedBinder.bindUnnests(
            definition.unnests,
            definition,
            aliases,
            rollups,
            usedGlobalAliases,
            problems,
            approvals,
        )
        val scope = RelationScope.of(definition, aliases, unnests, rollups)
        val maskLineage = DatasetMaskLineage.of(definition, aliases)
        val (joins, joined) = DatasetJoinBinder.bindJoins(
            definition = definition,
            subject = subject,
            aliases = aliases,
            unnests = unnests,
            rollups = rollups,
            sensitiveRollups = sensitiveRollups,
            scope = scope,
            maskLineage = maskLineage,
            problems = problems,
            approvals = approvals,
        )

        // Verify scope columns of a Wow subject are listed by its adopted wow_catalog row.
        subject?.let { problems += DatasetLineage.scopeProblems(it.state) }

        // Check for hidden __access_<a>_<attr> column name collisions across governed sources.
        DatasetAdvancedBinder.checkHiddenAccessCollisions(subject, joins, rollups.keys, problems)

        // Check for __unnest_<alias> collisions with physical columns, wherever a source's subquery expands an unnest.
        DatasetUnnestPlan.of(definition.subject, joins, unnests.values).forEach { (alias, steps) ->
            DatasetAdvancedBinder.checkProjectedNames(aliases.getValue(alias), steps, problems)
        }

        val referenceOnlyAliases = definition.joins.filter { it.accessMode == JoinAccessMode.REFERENCE_ONLY }
            .mapTo(HashSet()) { it.alias }

        fun parse(text: String, what: String): DatasetExpression? = try {
            DatasetExpression.parse(text)
        } catch (error: DatasetExpressionException) {
            problems += "$what: ${error.message}"
            null
        }

        fun typedNumericOf(ref: DatasetExpression.Ref): String? =
            DatasetValueTypes.typedNumericJsonTypeOf(ref, scope)

        /** References of [expression] to a source joined without its access policy that name a known value. */
        fun exempt(expression: DatasetExpression): List<ResolvedRef> =
            scope.known(expression.refs()).filter { it.relation.source.alias in referenceOnlyAliases }

        // The columns: each from a source's value or computed from them, its protection from its lineage.
        val columns = mutableListOf<BoundColumn>()
        val columnExpressions = mutableListOf<Pair<String, DatasetExpression>>()
        val columnSensitivities = LinkedHashMap<String, DatasetSensitivity>()
        val names = HashSet<String>()
        val identityRefs = mutableListOf<DatasetExpression.Ref>()
        val eventTimeRefs = mutableListOf<DatasetExpression.Ref>()
        if (definition.columns.isEmpty()) problems += "A dataset shows one column at least."
        definition.columns.forEach { column ->
            val what = "The column ${column.name}"
            when {
                !NAME.matches(column.name) -> problems += "$what is not a name: letters, digits and _."
                column.name.startsWith(HIDDEN_ACCESS_PREFIX) ->
                    problems += "$what uses the reserved prefix $HIDDEN_ACCESS_PREFIX."
                column.name.startsWith(HIDDEN_UNNEST_PREFIX) ->
                    problems += "$what uses the reserved prefix $HIDDEN_UNNEST_PREFIX."
                unnests[column.name]?.complete == true ->
                    problems += "$what shadows unnest alias ${column.name}; choose a different column name."
                column.name in SCOPE -> problems += "$what is the subject's scope column, which the dataset has already."
                !names.add(column.name) -> problems += "$what is declared once only."
            }
            column.sensitivity?.let {
                if (it.keepPrefix < 0 || it.keepSuffix < 0) problems += "$what keeps no negative number of characters."
                if (it.redact && maxOf(it.keepPrefix, it.keepSuffix) > 0) {
                    problems += "$what is redacted: it keeps no characters."
                }
                if (it.redact && it.level == null) {
                    problems += "$what is redacted: name the level it is sensitive at."
                }
            }
            DatasetAdvancedBinder.validateColumnMetadata(column, problems)
            val read = mutableListOf<DatasetExpression>()
            val expression = when {
                (column.from == null) == (column.expression == null) -> {
                    problems += "$what is either from a source's value or an expression."
                    null
                }

                column.from != null -> {
                    val parsed = parse(column.from!!, what)
                    when {
                        parsed == null -> null
                        parsed !is DatasetExpression.Ref -> {
                            problems += "$what is ${column.from}: a reference <alias>.<column>."
                            null
                        }
                        else -> {
                            read += parsed
                            scope.resolve(parsed, joined, what, problems)
                        }
                    }
                }
                else -> parse(column.expression!!, what)
                    ?.also { read += it }
                    ?.let { scope.resolve(it, joined, what, problems) }
            }
            val parsedExpr = read.singleOrNull()
            if (parsedExpr != null) columnExpressions += column.name to parsedExpr
            val exempt = read.flatMap(::exempt)
            if (exempt.isNotEmpty() && (column.sensitivity?.level != null || exempt.any { it.sensitivity != null })) {
                problems += "$what reads a REFERENCE_ONLY source and cannot project sensitive value ${column.name}."
            }
            if (column.name == definition.identity) identityRefs += read.flatMap { it.refs() }
            if (column.name == definition.eventTime) eventTimeRefs += read.flatMap { it.refs() }
            val computed = column.from == null
            val sensitivity = parsedExpr?.let { parsed ->
                DatasetProtection.columnSensitivity(
                    column = column.name,
                    expression = parsed,
                    computed = computed,
                    given = column.sensitivity,
                    scope = scope,
                    approvals = approvals,
                )
            }
            if (sensitivity != null) columnSensitivities[column.name] = sensitivity
            expression ?: return@forEach
            if (computed) DatasetPathTypes.checkTypeMismatches(expression, what, ::typedNumericOf, problems)
            val explicitReference = explicitReferenceOf(column.semantic)
            columns += BoundColumn(
                name = column.name,
                expression = expression,
                computed = computed,
                title = column.title,
                sensitivity = sensitivity,
                reference = explicitReference ?: (expression as? DatasetExpression.Ref)?.let { scope[it].reference },
                description = column.description,
                group = column.group,
                semantic = column.semantic,
                enumValues = column.enumValues,
                exactNumber = column.exactNumber,
            )
        }
        val boundByName = columns.associateBy { it.name }
        listOf("identity" to definition.identity, "eventTime" to definition.eventTime).forEach { (role, name) ->
            if (name != null) {
                when {
                    name !in names -> problems += "$name is not a column of the dataset."
                    columnSensitivities[name] != null -> problems += "The $role column $name cannot be sensitive."
                }
            }
        }
        definition.identity?.let { identity ->
            maskLineage.identityProblem(identity, identityRefs)?.let { problems += it }
            // A column that does not parse has said so already: what it leaves out is not known.
            columnExpressions.firstOrNull { it.first == identity }?.let { (_, read) ->
                DatasetUnnestIdentityGuard.problem(identity, read.refs(), definition.unnests, maskLineage)
                    ?.let { problems += it }
            }
        }
        definition.eventTime?.let { eventTime ->
            maskLineage.eventTimeProblem(eventTime, eventTimeRefs)?.let { problems += it }
        }
        DatasetAdvancedBinder.validateMetrics(definition.metrics, names, boundByName, problems)

        // The filters every row passes; one reading a sensitive value asks an approver, as a computed column does.
        val filters = definition.filters.mapIndexedNotNull { index, filter ->
            val what = "The filter ${index + 1}"
            val parsed = parse(filter, what) ?: return@mapIndexedNotNull null
            maskLineage.filterProblem(what, parsed)?.let { problems += it }
            val exempt = exempt(parsed).filter { it.sensitivity != null }.map { it.ref }
            if (exempt.isNotEmpty()) {
                problems += "$what uses a REFERENCE_ONLY source and cannot filter on sensitive values $exempt."
            }
            val sensitive = scope.sensitive(parsed.refs())
            if (sensitive.isNotEmpty()) {
                approvals += DatasetApproval.SensitiveRead(
                    use = DatasetReadUse.FILTER,
                    name = "${index + 1}",
                    values = sensitive,
                )
            }
            scope.resolve(parsed, joined, what, problems)?.also { expression ->
                DatasetPathTypes.checkTypeMismatches(expression, what, ::typedNumericOf, problems)
            }
        }
        DatasetPathTypes.checkUnnestCartesian(unnests.values.filter { it.complete }, joins, filters, "", problems)
        if (problems.isEmpty() && !boundCompletely(definition, unnests, rollups, joins, columns, filters)) {
            problems += "The dataset definition did not bind completely."
        }
        if (problems.isNotEmpty() || subject == null) {
            return Result.Invalid(
                problems = problems.distinct(),
                absent = !forbidden && problems.absentOnly,
                protection = DatasetProtection.partial(
                    definition = definition,
                    subject = subject,
                    aliases = aliases,
                    maskLineage = maskLineage,
                    columnExpressions = columnExpressions,
                    columnSensitivities = columnSensitivities,
                    approvals = approvals,
                ),
            )
        }
        return Result.Bound(
            BoundDataset(
                subject = subject,
                joins = joins,
                columns = columns,
                filters = filters,
                identity = definition.identity,
                eventTime = definition.eventTime,
                approvals = approvals,
                unnests = unnests.values.toList(),
                rollups = rollups.values.toList(),
                metrics = definition.metrics,
                description = definition.description,
                maskLineage = maskLineage,
            ),
        )
    }

    private fun explicitReferenceOf(semantic: DatasetColumnSemantic?): DatasetReference? = semantic
        ?.takeIf { it.type.equals(DatasetColumnSemantic.REFERENCE, ignoreCase = true) }
        ?.let { sem ->
            val ctx = sem.contextName
            val agg = sem.aggregateName
            if (!ctx.isNullOrBlank() && !agg.isNullOrBlank()) {
                DatasetReference(ctx, agg, sem.tenantField)
            } else {
                null
            }
        }

    @Suppress("LongParameterList")
    private fun boundCompletely(
        definition: DatasetDefinition,
        unnests: Map<String, BoundUnnest>,
        rollups: Map<String, BoundRollup>,
        joins: List<BoundJoin>,
        columns: List<BoundColumn>,
        filters: List<DatasetExpression>,
    ): Boolean = unnests.values.count { it.complete } == definition.unnests.size &&
        rollups.values.count { it.complete } == definition.rollups.size &&
        joins.size == definition.joins.size &&
        columns.size == definition.columns.size &&
        filters.size == definition.filters.size
}
