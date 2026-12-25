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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetEnumValue
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.api.source.SourceStatus
import me.ahoo.wow.analytics.catalog.domain.source.SourceSensitivity
import me.ahoo.wow.analytics.catalog.domain.source.SourceState

/** A source of a definition, under its [alias]: the catalog's source [id] as it is now ([state]). */
internal data class BoundSource(val alias: String, val id: String, val state: SourceState)

/** A join of a definition: [source] brought in by [kind], each key pairing a column before it with one of its own. */
internal data class BoundJoin(
    val source: BoundSource,
    val kind: DatasetJoinKind,
    val on: List<Pair<DatasetExpression.Ref, DatasetExpression.Ref>>,
    val accessMode: JoinAccessMode = if (kind == DatasetJoinKind.LEFT) JoinAccessMode.MASK_COLUMNS else JoinAccessMode.RESTRICT,
    val allowUnmatched: Boolean = kind == DatasetJoinKind.LEFT,
    val preUnnested: List<String> = emptyList(),
)

/**
 * A column of a definition: the [expression] it shows (a [DatasetExpression.Ref] unless [computed]), the
 * [sensitivity] its lineage, or the definition, gives it (null when it is not sensitive), and the aggregate its value
 * is the id of ([reference]).
 */
internal data class BoundColumn(
    val name: String,
    val expression: DatasetExpression,
    val computed: Boolean,
    val title: String?,
    val sensitivity: DatasetSensitivity?,
    val reference: DatasetReference? = null,
    val description: String? = null,
    val group: String? = null,
    val semantic: DatasetColumnSemantic? = null,
    val enumValues: List<DatasetEnumValue> = emptyList(),
    val exactNumber: Boolean? = null,
)

/**
 * A definition checked against the catalog: its [subject], [joins], [unnests], [rollups], [columns], [filters], and
 * [metrics], with every reference resolved; [approvals] says why publishing it takes an approver, empty when none.
 */
internal data class BoundDataset(
    val subject: BoundSource,
    val joins: List<BoundJoin>,
    val columns: List<BoundColumn>,
    val filters: List<DatasetExpression>,
    val identity: String?,
    val eventTime: String?,
    val approvals: List<String>,
    val unnests: List<BoundUnnest> = emptyList(),
    val rollups: List<BoundRollup> = emptyList(),
    val metrics: List<DatasetMetric> = emptyList(),
    val description: String? = null,
) {
    /** Whether the dataset has no tenant column: its subject is a shared dimension, and it is the default tenant's. */
    val tenantless: Boolean get() = subject.state.tenantless

    val sources: List<BoundSource> get() = listOf(subject) + joins.map { it.source }

    val unnestsByAlias: Map<String, BoundUnnest> get() = unnests.associateBy { it.alias }

    val rollupsByAlias: Map<String, BoundRollup> get() = rollups.associateBy { it.alias }

    val preUnnestedAliases: Set<String> get() = joins.flatMap { it.preUnnested }.toSet()
}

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

    /** Reserved prefix for pre-unnest projections in right-hand join subqueries. */
    const val HIDDEN_UNNEST_PREFIX: String = "__unnest_"
    private const val POLICY_RULE = "policy"
    private const val ACCESS_ATTR_PREFIX = "access_"

    private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

    /**
     * A Wow source's `access` when its service says the default rule reads its aggregate's rows (`wow_catalog`): the
     * one value that does. Any other, unknown or misspelled, a pre-release row's `DEFAULT` among them, reads as a
     * policy's ([governs]).
     */
    private const val DEFAULT_RULE = "default"

    sealed interface Result {
        data class Bound(val dataset: BoundDataset) : Result

        /**
         * Why it does not bind; [absent] when all that is wrong is what is not there for now ([DatasetProblems]), and no
         * source it reads is one the catalog may not read at all.
         */
        data class Invalid(val problems: List<String>, val absent: Boolean = false) : Result
    }

    /** [definition] over [sources], each source it names by id as the catalog has it now, or null when it has none. */
    @Suppress("CyclomaticComplexMethod", "LongMethod") // One check after another, each adding its problem.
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
                forbidden = forbidden || state != null && unbindable(state)
                val unusable = unusable(source.sourceId, state, approvedOnly)
                if (unusable != null) {
                    problems.absent(unusable)
                } else {
                    aliases[source.alias] = BoundSource(source.alias, source.sourceId, state!!)
                }
            }
        }
        if (definition.sources.isEmpty()) problems += "A dataset reads one source at least."
        val approvals = mutableListOf<String>()
        val sensitiveRollups = HashSet<String>()
        val rollups = DatasetRollupBinder.bindRollups(
            definition.rollups,
            sources,
            aliases,
            usedGlobalAliases,
            approvedOnly,
            problems,
            approvals,
            ::unusable,
            onSensitive = sensitiveRollups::add,
        ) { state -> forbidden = forbidden || unbindable(state) }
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

        fun parse(text: String, what: String): DatasetExpression? = try {
            DatasetExpression.parse(text)
        } catch (error: DatasetExpressionException) {
            problems += "$what: ${error.message}"
            null
        }

        /** [expression] when each reference it reads names a column of a source/rollup/unnest in [scope], else null. */
        fun resolve(
            expression: DatasetExpression,
            scope: Set<String>,
            what: String,
            checkDeclared: Boolean = true,
        ): DatasetExpression? {
            var resolved = true
            fun check(src: SourceState, target: DatasetExpression.Ref, shown: DatasetExpression.Ref, depth: Int) {
                if (DatasetLineage.recordProblem(problems, src, target, "$what reads $shown", checkDeclared)) {
                    resolved = false
                } else {
                    DatasetPathTypes.refDepthProblem(src, target, depth, what, shown)?.let {
                        problems += it
                        resolved = false
                    }
                }
            }
            expression.refs().forEach { ref ->
                val unnest = unnests[ref.alias]
                val rollup = rollups[ref.alias]
                val source = aliases[ref.alias]
                when {
                    unnest != null -> {
                        if (ref.alias !in scope) {
                            problems += "$what reads $ref before ${ref.alias} is joined."
                            resolved = false
                        } else {
                            check(aliases.getValue(unnest.rootSourceAlias).state, unnest.expand(ref), ref, unnest.depth)
                        }
                    }

                    rollup != null -> {
                        when {
                            ref.alias !in scope -> {
                                problems += "$what reads $ref before ${ref.alias} is joined."
                                resolved = false
                            }

                            ref.path.isNotEmpty() -> {
                                problems += "$what reads $ref: rollup column ${ref.column} has no sub-path."
                                resolved = false
                            }

                            ref.column !in rollup.outputNames -> {
                                problems += "$what reads $ref: ${ref.column} is not an output of rollup ${rollup.alias}."
                                resolved = false
                            }
                        }
                    }

                    source == null && definition.sources.none { it.alias == ref.alias } &&
                        definition.rollups.none { it.alias == ref.alias } &&
                        definition.unnests.none { it.alias == ref.alias } -> {
                        problems += "$what reads $ref: ${ref.alias} is not an alias of the sources."
                        resolved = false
                    }

                    // A source or a rollup that did not bind says itself why; a rollup's names are not its source's.
                    source == null || definition.rollups.any { it.alias == ref.alias } -> resolved = false
                    ref.alias !in scope -> {
                        problems += "$what reads $ref before ${ref.alias} is joined."
                        resolved = false
                    }

                    else -> check(source.state, ref, ref, 0)
                }
            }
            return expression.takeIf { resolved }
        }

        fun typedNumericOf(ref: DatasetExpression.Ref): String? =
            DatasetPathTypes.typedNumericOf(ref, aliases, unnests, rollups)

        val referenceOnlyAliases = definition.joins.filter { it.accessMode == JoinAccessMode.REFERENCE_ONLY }
            .mapTo(HashSet()) { it.alias }

        /**
         * The references of [expression] to a source joined without its access policy, those that name a value of it:
         * what it protects now is known, whatever is not there of the other sources beside it.
         */
        fun exempt(expression: DatasetExpression): List<DatasetExpression.Ref> = expression.refs().filter { ref ->
            val unnest = unnests[ref.alias]
            val rollup = rollups[ref.alias]
            rootAlias(ref.alias, unnests) in referenceOnlyAliases && when {
                unnest != null -> DatasetLineage.problem(aliases.getValue(unnest.rootSourceAlias).state, unnest.expand(ref)) == null
                definition.rollups.any { it.alias == ref.alias } -> rollup != null && ref.column in rollup.outputNames
                else -> aliases[ref.alias]?.let { DatasetLineage.problem(it.state, ref) == null } == true
            }
        }

        fun ref(
            text: String,
            scope: Set<String>,
            what: String,
            checkDeclared: Boolean = true,
        ): DatasetExpression.Ref? {
            val expression = parse(text, what) ?: return null
            if (expression !is DatasetExpression.Ref) {
                problems += "$what is $text: a reference <alias>.<column>."
                return null
            }
            return resolve(expression, scope, what, checkDeclared) as DatasetExpression.Ref?
        }

        // The joins, in order: each brings one source or rollup in, keyed on what is joined (or unnested) before it.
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
                val left = ref(key.left, joined, what)
                val right = ref(key.right, rightScope, what)?.also { rights += it }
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
                val rightSensitive = sensitiveRefs(rights, aliases, unnests, rollups)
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
                tenantProblem(source, keys, aliases, rollups, subject)?.let { problems += "$what $it" }
                val sensitive = sensitiveRefs(keys.flatMap { listOf(it.first, it.second) }, aliases, unnests, rollups)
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
            val keys = joins.filter { it.source.alias == rollup.alias }.flatMap { join -> join.on.map { it.second.column } }
            approvals += rollup.keyApprovals(keys.toSet())
        }
        (definition.sources.map { it.alias } + definition.rollups.map { it.alias })
            .filter { it !in joined }
            .distinct()
            .forEach { problems += "The source $it is never joined." }

        // Verify scope columns of a Wow subject are listed by its adopted wow_catalog row.
        subject?.let { problems += DatasetLineage.scopeProblems(it.state) }

        // Check for hidden __access_<a>_<attr> column name collisions across governed sources.
        DatasetAdvancedBinder.checkHiddenAccessCollisions(subject, joins, rollups.keys, problems)

        // The columns: each from a source's value or computed from them, its protection from its lineage.
        val columns = mutableListOf<BoundColumn>()
        val names = HashSet<String>()
        val identityRefs = mutableListOf<DatasetExpression.Ref>()
        if (definition.columns.isEmpty()) problems += "A dataset shows one column at least."
        definition.columns.forEach { column ->
            val what = "The column ${column.name}"
            when {
                !NAME.matches(column.name) -> problems += "$what is not a name: letters, digits and _."
                column.name.startsWith(HIDDEN_ACCESS_PREFIX) ->
                    problems += "$what uses the reserved prefix $HIDDEN_ACCESS_PREFIX."
                column.name.startsWith(HIDDEN_UNNEST_PREFIX) ->
                    problems += "$what uses the reserved prefix $HIDDEN_UNNEST_PREFIX."
                column.name in unnests ->
                    problems += "$what shadows unnest alias ${column.name}; choose a different column name."
                column.name in SCOPE -> problems += "$what is the subject's scope column, which the dataset has already."
                !names.add(column.name) -> problems += "$what is declared once only."
            }
            column.sensitivity?.let {
                if (it.keepPrefix < 0 || it.keepSuffix < 0) problems += "$what keeps no negative number of characters."
            }
            DatasetAdvancedBinder.validateColumnMetadata(column, problems)
            val read = mutableListOf<DatasetExpression>()
            val expression = when {
                (column.from == null) == (column.expression == null) -> {
                    problems += "$what is either from a source's value or an expression."
                    null
                }

                column.from != null -> ref(column.from!!, joined, what)?.also { read += it }
                else -> parse(column.expression!!, what)?.also { read += it }?.let { resolve(it, joined, what) }
            }
            val exempt = read.flatMap(::exempt)
            if (exempt.isNotEmpty() &&
                (column.sensitivity?.level != null || sensitiveRefs(exempt, aliases, unnests, rollups).isNotEmpty())
            ) {
                problems += "$what reads a REFERENCE_ONLY source and cannot project sensitive value ${column.name}."
            }
            if (column.name == definition.identity) identityRefs += read.flatMap { it.refs() }
            expression ?: return@forEach
            val computed = column.from == null
            if (computed) DatasetPathTypes.checkTypeMismatches(expression, what, ::typedNumericOf, problems)
            val lineage = DatasetLineage.of(
                expression,
                aliases,
                keepMask = !computed,
                unnests = unnests,
                rollups = rollups
            )
            val sensitive = sensitiveRefs(expression.refs(), aliases, unnests, rollups)
            if (computed && sensitive.isNotEmpty()) {
                approvals += "$what computes from the sensitive values $sensitive."
            }
            val given = column.sensitivity
            if (given != null && lineage != null) {
                val givenRank = SourceSensitivity.rank(given.level)
                val lineageRank = SourceSensitivity.rank(lineage.level)
                if (givenRank < lineageRank) {
                    approvals += "$what is given ${given.level ?: "no protection"}, lower than its lineage's ${lineage.level}."
                } else if (given.keepPrefix > lineage.keepPrefix || given.keepSuffix > lineage.keepSuffix) {
                    approvals += "$what keeps more characters (${given.keepPrefix}/${given.keepSuffix}) " +
                        "than its lineage's (${lineage.keepPrefix}/${lineage.keepSuffix})."
                }
            }
            val explicitReference = column.semantic
                ?.takeIf { it.type.equals(DatasetColumnSemantic.REFERENCE, ignoreCase = true) }
                ?.let { sem ->
                    val ctx = sem.contextName
                    val agg = sem.aggregateName
                    if (!ctx.isNullOrBlank() && !agg.isNullOrBlank()) {
                        DatasetReference(
                            ctx,
                            agg,
                            sem.tenantField
                        )
                    } else {
                        null
                    }
                }
            columns += BoundColumn(
                name = column.name,
                expression = expression,
                computed = computed,
                title = column.title,
                sensitivity = given?.takeUnless { it.level == null } ?: lineage.takeIf { given == null },
                reference = explicitReference ?: (expression as? DatasetExpression.Ref)?.let {
                    referenceFor(it, aliases, unnests, rollups)
                },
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
                    boundByName[name]?.sensitivity != null -> problems += "The $role column $name cannot be sensitive."
                }
            }
        }
        val identityAliases = identityRefs.map { rootAlias(it.alias, unnests) }
        DatasetKeys.checkMaskedIdentity(definition.identity, identityAliases, maskedAliases, problems)
        DatasetAdvancedBinder.validateMetrics(definition.metrics, names, boundByName, problems)

        // The filters every row passes; one reading a sensitive value asks an approver, as a computed column does.
        val filters = definition.filters.mapIndexedNotNull { index, filter ->
            val what = "The filter ${index + 1}"
            val parsed = parse(filter, what) ?: return@mapIndexedNotNull null
            val exempt = exempt(parsed)
                .filter { DatasetLineage.of(it, aliases, keepMask = false, unnests = unnests, rollups = rollups) != null }
            if (exempt.isNotEmpty()) {
                problems += "$what uses a REFERENCE_ONLY source and cannot filter on sensitive values $exempt."
            }
            resolve(parsed, joined, what)?.also { expression ->
                DatasetPathTypes.checkTypeMismatches(expression, what, ::typedNumericOf, problems)
                val sensitive = sensitiveRefs(expression.refs(), aliases, unnests, rollups)
                if (sensitive.isNotEmpty()) {
                    approvals += "$what reads the sensitive values $sensitive."
                }
            }
        }
        DatasetPathTypes.checkUnnestCartesian(unnests.values.toList(), joins, filters, "", problems)
        if (problems.isEmpty() && !boundCompletely(definition, unnests, rollups, joins, columns, filters)) {
            problems += "The dataset definition did not bind completely."
        }
        if (problems.isNotEmpty() || subject == null) {
            return Result.Invalid(problems.distinct(), absent = !forbidden && problems.absentOnly)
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
            ),
        )
    }

    @Suppress("LongParameterList")
    private fun boundCompletely(
        definition: DatasetDefinition,
        unnests: Map<String, BoundUnnest>,
        rollups: Map<String, BoundRollup>,
        joins: List<BoundJoin>,
        columns: List<BoundColumn>,
        filters: List<DatasetExpression>,
    ): Boolean = unnests.size == definition.unnests.size &&
        rollups.size == definition.rollups.size &&
        joins.size == definition.joins.size &&
        columns.size == definition.columns.size &&
        filters.size == definition.filters.size

    private fun rootAlias(alias: String, unnests: Map<String, BoundUnnest>): String =
        unnests[alias]?.rootSourceAlias ?: alias

    private fun referenceFor(
        ref: DatasetExpression.Ref,
        aliases: Map<String, BoundSource>,
        unnests: Map<String, BoundUnnest>,
        rollups: Map<String, BoundRollup>,
    ): DatasetReference? {
        unnests[ref.alias]?.let { unnest ->
            return DatasetLineage.referenceOf(aliases.getValue(unnest.rootSourceAlias).state, unnest.expand(ref))
        }
        rollups[ref.alias]?.let { rollup ->
            val keyRef = rollup.keyByName(ref.column)?.expandedRef ?: return null
            return DatasetLineage.referenceOf(rollup.source.state, keyRef)
        }
        return DatasetLineage.referenceOf(aliases.getValue(ref.alias).state, ref)
    }

    /** Sensitive references among [refs] formatted with their level, so tightening DISPLAY to CONFIDENTIAL asks again. */
    private fun sensitiveRefs(
        refs: Iterable<DatasetExpression.Ref>,
        aliases: Map<String, BoundSource>,
        unnests: Map<String, BoundUnnest> = emptyMap(),
        rollups: Map<String, BoundRollup> = emptyMap(),
    ): List<String> = refs.distinct().mapNotNull { ref ->
        DatasetLineage.of(ref, aliases, keepMask = false, unnests = unnests, rollups = rollups)?.level?.let { level ->
            "$ref ($level)"
        }
    }

    /**
     * Why the catalog's source [id] ([state]) is not one a dataset reads, or null when it is; with [approvedOnly], one
     * an approver has not approved is not either.
     */
    private fun unusable(id: String, state: SourceState?, approvedOnly: Boolean): String? = when {
        state == null || !state.exists -> "The catalog has no source $id."
        state.missing -> "The source $id's table is gone."
        state.governedUntrusted() -> DatasetAdvancedBinder.governedProblem(id, state)
        state.unsupportedReadProblem(id) != null -> state.unsupportedReadProblem(id)
        state.status == SourceStatus.DRAFT -> "The source $id is a draft: it is reviewed first."
        approvedOnly && !state.approved -> "The source $id awaits an approver's approval."
        unbindableGoverned(state) -> DatasetAdvancedBinder.governedProblem(id, state)
        else -> null
    }

    /** Whether [state] is a Wow table whose aggregate's rows an access policy decides. */
    internal fun governs(state: SourceState): Boolean =
        state.exists && state.kind == SourceKind.WOW && state.enrichment?.access != DEFAULT_RULE

    private fun unbindable(state: SourceState): Boolean =
        state.unsupportedReadProblem("") != null || unbindableGoverned(state)

    private fun unbindableGoverned(state: SourceState): Boolean {
        if (state.governedUntrusted()) return true
        if (!governs(state)) return false
        val enrichment = state.enrichment ?: return true
        if (enrichment.access != POLICY_RULE) return true
        if (enrichment.accessAttributes.isEmpty()) return true
        val attrs = enrichment.accessAttributes.map { "$ACCESS_ATTR_PREFIX${it.name}" }
        return !DatasetLineage.hasDescribedAccessColumns(state, attrs)
    }

    /**
     * Why the join of [source] by [keys] does not keep each tenant's rows apart, or null when it does: one key pairs
     * the tenant columns of a source before it and of [source], unless [source] is a shared dimension; a dataset
     * whose [subject] is one joins shared dimensions only.
     */
    private fun tenantProblem(
        source: BoundSource,
        keys: List<Pair<DatasetExpression.Ref, DatasetExpression.Ref>>,
        aliases: Map<String, BoundSource>,
        rollups: Map<String, BoundRollup>,
        subject: BoundSource,
    ): String? {
        if (source.state.tenantless) return null
        if (subject.state.tenantless) {
            return "brings a tenant's rows into a shared dimension's dataset, which has no tenant column to keep them apart."
        }
        val rightTenant = rollups[source.alias]?.tenantKeyName() ?: source.state.tenantColumn
        val tenant = keys.any { (left, right) ->
            val before = aliases[left.alias]?.state ?: return@any false
            val leftTenant = rollups[left.alias]?.tenantKeyName() ?: before.tenantColumn
            !before.tenantless &&
                left.path.isEmpty() &&
                right.alias == source.alias &&
                right.path.isEmpty() &&
                left.column == leftTenant &&
                right.column == rightTenant
        }
        return if (tenant) {
            null
        } else {
            noTenantKey(source)
        }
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
            rollup?.tenantKeyName() ?: source.state.tenantColumn ?: return true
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
