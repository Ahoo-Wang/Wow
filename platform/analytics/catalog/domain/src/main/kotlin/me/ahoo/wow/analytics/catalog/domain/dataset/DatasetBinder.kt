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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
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
)

/**
 * A definition checked against the catalog: its [subject], [joins], [columns] and [filters], with every reference
 * resolved; [approvals] says why publishing it takes an approver (-2), empty when it does not.
 */
internal data class BoundDataset(
    val subject: BoundSource,
    val joins: List<BoundJoin>,
    val columns: List<BoundColumn>,
    val filters: List<DatasetExpression>,
    val identity: String?,
    val eventTime: String?,
    val approvals: List<String>,
) {
    /** Whether the dataset has no tenant column: its subject is a shared dimension, and it is the default tenant's. */
    val tenantless: Boolean get() = subject.state.tenantless

    val sources: List<BoundSource> get() = listOf(subject) + joins.map { it.source }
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
    private const val POLICY_RULE = "policy"
    private const val ACCESS_COLUMN = "access"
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

        /** Why it does not bind; [forbidden] when a source it reads is one the catalog may not read at all. */
        data class Invalid(val problems: List<String>, val forbidden: Boolean = false) : Result
    }

    /** [definition] over [sources], each source it names by id as the catalog has it now, or null when it has none. */
    @Suppress("CyclomaticComplexMethod", "LongMethod") // One check after another, each adding its problem.
    fun bind(definition: DatasetDefinition, sources: Map<String, SourceState?>, approvedOnly: Boolean = false): Result {
        val problems = mutableListOf<String>()
        var forbidden = false
        val aliases = linkedMapOf<String, BoundSource>()
        definition.sources.forEach { source ->
            if (!NAME.matches(source.alias)) {
                problems += "The alias ${source.alias} is not a name: letters, digits and _."
            } else if (source.alias in aliases) {
                problems += "The alias ${source.alias} names one source only."
            } else {
                val state = sources[source.sourceId]
                forbidden = forbidden || state != null && unbindableGoverned(state)
                val unusable = unusable(source.sourceId, state, approvedOnly)
                if (unusable != null) problems += unusable else aliases[source.alias] = BoundSource(source.alias, source.sourceId, state!!)
            }
        }
        if (definition.sources.isEmpty()) problems += "A dataset reads one source at least."
        val warehouses = aliases.values.map { it.state.connection to it.state.engine }.distinct()
        if (warehouses.size > 1) problems += "A dataset reads one warehouse only, not $warehouses."
        val subject = aliases[definition.subject]
        if (subject == null && definition.sources.none { it.alias == definition.subject }) {
            problems += "The subject ${definition.subject} is not an alias of the sources."
            // Every join and reference is read from the subject on: without it, nothing else can be checked.
            return Result.Invalid(problems, forbidden)
        }

        fun parse(text: String, what: String): DatasetExpression? = try {
            DatasetExpression.parse(text)
        } catch (error: DatasetExpressionException) {
            problems += "$what: ${error.message}"
            null
        }

        /** [expression] when each reference it reads names a column of a source in [scope], else null. */
        fun resolve(
            expression: DatasetExpression,
            scope: Set<String>,
            what: String,
            checkDeclared: Boolean = true,
        ): DatasetExpression? {
            var resolved = true
            expression.refs().forEach { ref ->
                val source = aliases[ref.alias]
                when {
                    source == null && definition.sources.none { it.alias == ref.alias } -> {
                        problems += "$what reads $ref: ${ref.alias} is not an alias of the sources."
                        resolved = false
                    }

                    source == null -> resolved = false
                    ref.alias !in scope -> {
                        problems += "$what reads $ref before ${ref.alias} is joined."
                        resolved = false
                    }

                    else -> DatasetLineage.problem(source.state, ref, checkDeclared)?.let {
                        problems += "$what reads $ref: $it"
                        resolved = false
                    }
                }
            }
            return expression.takeIf { resolved }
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

        // The joins, in order: each brings one source in, keyed on what is joined before it.
        val approvals = mutableListOf<String>()
        val joined = linkedSetOf(definition.subject)
        val joins = mutableListOf<BoundJoin>()
        definition.joins.forEach { join ->
            val what = "The join of ${join.alias}"
            when {
                join.alias == definition.subject -> problems += "$what: the subject is not joined."
                join.alias in joined -> problems += "$what: a source is joined once."
                definition.sources.none { it.alias == join.alias } ->
                    problems += "$what: ${join.alias} is not an alias of the sources."
            }
            if (join.on.isEmpty()) problems += "$what has no key."
            val keys = join.on.mapNotNull { key ->
                val left = ref(key.left, joined, "$what", checkDeclared = false)
                val right = ref(key.right, setOf(join.alias), "$what", checkDeclared = false)
                val path = listOfNotNull(left, right).any { it.path.isNotEmpty() }
                if (path) {
                    problems += "$what keys on ${key.left} = ${key.right}: a key is a whole column."
                    null
                } else if (left != null && right != null) {
                    left to right
                } else {
                    null
                }
            }
            val source = aliases[join.alias]
            val effectiveMode = join.accessMode ?: if (join.kind == DatasetJoinKind.LEFT) {
                JoinAccessMode.MASK_COLUMNS
            } else {
                JoinAccessMode.RESTRICT
            }
            if (join.kind == DatasetJoinKind.INNER && effectiveMode == JoinAccessMode.MASK_COLUMNS) {
                problems += "$what uses MASK_COLUMNS, which is only allowed on a LEFT JOIN."
            }
            val effectiveAllowUnmatched = join.kind == DatasetJoinKind.LEFT && join.allowUnmatched
            if (source != null && keys.size == join.on.size && subject != null) {
                tenantProblem(source, keys, aliases, subject)?.let { problems += "$what $it" }
                val sensitive = sensitiveRefs(keys.flatMap { listOf(it.first, it.second) }, aliases)
                if (effectiveMode == JoinAccessMode.REFERENCE_ONLY) {
                    val rightSensitive = sensitiveRefs(keys.map { it.second }, aliases)
                    if (rightSensitive.isNotEmpty()) {
                        problems += "$what uses REFERENCE_ONLY and cannot key on sensitive values $rightSensitive."
                    }
                    val aggregate = source.state.enrichment?.let { "${it.context}.${it.aggregate}" } ?: source.id
                    approvals += "$what exempts row-level access policy (REFERENCE_ONLY) on $aggregate."
                } else if (sensitive.isNotEmpty()) {
                    approvals += "$what keys on the sensitive values $sensitive."
                }
                joins += BoundJoin(source, join.kind, keys, effectiveMode, effectiveAllowUnmatched)
            }
            joined += join.alias
        }
        definition.sources.map { it.alias }.filter { it !in joined }.distinct().forEach {
            problems += "The source $it is never joined."
        }

        val referenceOnlyAliases = joins.filter { it.accessMode == JoinAccessMode.REFERENCE_ONLY }
            .mapTo(HashSet()) { it.source.alias }
        // Check for hidden __access_<a>_<attr> column name collisions across governed sources.
        checkHiddenAccessCollisions(subject, joins, problems)

        // The columns: each from a source's value or computed from them, its protection from its lineage.
        val columns = mutableListOf<BoundColumn>()
        val names = HashSet<String>()
        if (definition.columns.isEmpty()) problems += "A dataset shows one column at least."
        definition.columns.forEach { column ->
            val what = "The column ${column.name}"
            when {
                !NAME.matches(column.name) -> problems += "$what is not a name: letters, digits and _."
                column.name.startsWith(HIDDEN_ACCESS_PREFIX) ->
                    problems += "$what uses the reserved prefix $HIDDEN_ACCESS_PREFIX."
                column.name in SCOPE -> problems += "$what is the subject's scope column, which the dataset has already."
                !names.add(column.name) -> problems += "$what is declared once only."
            }
            column.sensitivity?.let {
                if (it.keepPrefix < 0 || it.keepSuffix < 0) problems += "$what keeps no negative number of characters."
            }
            val expression = when {
                (column.from == null) == (column.expression == null) -> {
                    problems += "$what is either from a source's value or an expression."
                    null
                }

                column.from != null -> ref(column.from!!, joined, what)
                else -> parse(column.expression!!, what)?.let { resolve(it, joined, what) }
            } ?: return@forEach
            val computed = column.from == null
            val lineage = DatasetLineage.of(expression, aliases, keepMask = !computed)
            val sensitive = sensitiveRefs(expression.refs(), aliases)
            val refOnlySensitive = expression.refs().filter { it.alias in referenceOnlyAliases }
                .filter { DatasetLineage.of(it, aliases, keepMask = false) != null }
            if (refOnlySensitive.isNotEmpty() ||
                (column.sensitivity?.level != null && expression.refs().any { it.alias in referenceOnlyAliases })
            ) {
                problems += "$what reads a REFERENCE_ONLY source and cannot project sensitive value ${column.name}."
            }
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
            columns += BoundColumn(
                name = column.name,
                expression = expression,
                computed = computed,
                title = column.title,
                sensitivity = given?.takeUnless { it.level == null } ?: lineage.takeIf { given == null },
                reference = (expression as? DatasetExpression.Ref)?.let {
                    DatasetLineage.referenceOf(aliases.getValue(it.alias).state, it)
                },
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

        // The filters every row passes; one reading a sensitive value asks an approver, as a computed column does.
        val filters = definition.filters.mapIndexedNotNull { index, filter ->
            val what = "The filter ${index + 1}"
            parse(filter, what)?.let { resolve(it, joined, what) }?.also { expression ->
                val refOnlySensitive = expression.refs().filter { it.alias in referenceOnlyAliases }
                    .filter { DatasetLineage.of(it, aliases, keepMask = false) != null }
                if (refOnlySensitive.isNotEmpty()) {
                    problems += "$what uses a REFERENCE_ONLY source and cannot filter on sensitive values $refOnlySensitive."
                }
                val sensitive = sensitiveRefs(expression.refs(), aliases)
                if (sensitive.isNotEmpty()) {
                    approvals += "$what reads the sensitive values $sensitive."
                }
            }
        }
        if (problems.isNotEmpty() || subject == null) return Result.Invalid(problems.distinct(), forbidden)
        return Result.Bound(
            BoundDataset(
                subject = subject,
                joins = joins,
                columns = columns,
                filters = filters,
                identity = definition.identity,
                eventTime = definition.eventTime,
                approvals = approvals,
            ),
        )
    }

    /** Sensitive references among [refs] formatted with their level, so tightening DISPLAY to CONFIDENTIAL asks again. */
    private fun sensitiveRefs(
        refs: Iterable<DatasetExpression.Ref>,
        aliases: Map<String, BoundSource>,
    ): List<String> = refs.distinct().mapNotNull { ref ->
        DatasetLineage.of(ref, aliases, keepMask = false)?.level?.let { level -> "$ref ($level)" }
    }

    /**
     * Why the catalog's source [id] ([state]) is not one a dataset reads, or null when it is; with [approvedOnly], one
     * an approver has not approved is not either.
     */
    private fun unusable(id: String, state: SourceState?, approvedOnly: Boolean): String? = when {
        state == null || !state.exists -> "The catalog has no source $id."
        state.missing -> "The source $id's table is gone."
        state.status == SourceStatus.DRAFT -> "The source $id is a draft: it is reviewed first."
        approvedOnly && !state.approved -> "The source $id awaits an approver's approval."
        unbindableGoverned(state) -> governed(id, state)
        else -> null
    }

    /**
     * Whether [state] is a Wow table whose aggregate's rows an access policy decides: only its service says an
     * aggregate is read by the default rule, so a row that does not say reads as a policy's.
     */
    internal fun governs(state: SourceState): Boolean =
        state.exists && state.kind == SourceKind.WOW && state.enrichment?.access != DEFAULT_RULE

    /** Whether a governed Wow source lacks usable `access_attributes` metadata or physical `access`/`access_*` columns. */
    private fun unbindableGoverned(state: SourceState): Boolean {
        if (!governs(state)) return false
        val enrichment = state.enrichment ?: return true
        if (enrichment.access != POLICY_RULE) return true
        if (enrichment.accessAttributes.isEmpty()) return true
        val columnNames = state.columns.mapTo(HashSet()) { it.name }
        if (ACCESS_COLUMN !in columnNames) return true
        return enrichment.accessAttributes.any { "$ACCESS_ATTR_PREFIX${it.name}" !in columnNames }
    }

    private fun checkHiddenAccessCollisions(
        subject: BoundSource?,
        joins: List<BoundJoin>,
        problems: MutableList<String>,
    ) {
        val seen = HashMap<String, String>()
        val governedSources = buildList {
            if (subject != null && governs(subject.state)) add(subject)
            joins.filter { it.accessMode != JoinAccessMode.REFERENCE_ONLY && governs(it.source.state) }
                .forEach { add(it.source) }
        }
        governedSources.forEach { bound ->
            val rawName = "${HIDDEN_ACCESS_PREFIX}${bound.alias}__raw"
            seen.put(rawName, bound.alias)?.let { prev ->
                problems += "Hidden access column $rawName collides between aliases $prev and ${bound.alias}."
            }
            bound.state.enrichment?.accessAttributes.orEmpty().forEach { attr ->
                val attrCol = "${HIDDEN_ACCESS_PREFIX}${bound.alias}_${attr.name}"
                seen.put(attrCol, bound.alias)?.let { prev ->
                    problems += "Hidden access column $attrCol collides between aliases $prev and ${bound.alias}."
                }
            }
        }
    }

    /**
     * Why the Wow source [id] ([state]) is not one a dataset of the catalog reads: its aggregate's rows are read by
     * an access policy of its own, or its `wow_catalog` row does not say they are not, and only the service that has
     * the policy can evaluate it.
     */
    private fun governed(id: String, state: SourceState): String {
        val enrichment = state.enrichment
        val aggregate = enrichment?.let { "${it.context}.${it.aggregate}" } ?: "its aggregate"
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

    /**
     * Why the join of [source] by [keys] does not keep each tenant's rows apart, or null when it does: one key pairs
     * the tenant columns of a source before it and of [source], unless [source] is a shared dimension; a dataset
     * whose [subject] is one joins shared dimensions only.
     */
    private fun tenantProblem(
        source: BoundSource,
        keys: List<Pair<DatasetExpression.Ref, DatasetExpression.Ref>>,
        aliases: Map<String, BoundSource>,
        subject: BoundSource,
    ): String? {
        if (source.state.tenantless) return null
        if (subject.state.tenantless) {
            return "brings a tenant's rows into a shared dimension's dataset, which has no tenant column to keep them apart."
        }
        val tenant = keys.any { (left, right) ->
            val before = aliases.getValue(left.alias).state
            !before.tenantless && left.column == before.tenantColumn && right.column == source.state.tenantColumn
        }
        return if (tenant) {
            null
        } else {
            "keys on no tenant: one key pairs the tenant columns, unless ${source.alias} is an approved shared dimension."
        }
    }
}

/** The protection a dataset's value inherits from the sources it reads. */
internal object DatasetLineage {
    /** The column of a Wow table that holds its aggregate's id (the Sink's `aggregate_id`). */
    const val AGGREGATE_ID: String = "aggregate_id"

    /** The placeholder segment a `wow_catalog` mark uses for any key of a map's values (`additionalProperties`). */
    private const val KEY_SEGMENT = "{key}"

    /**
     * The aggregate the value [ref] reads is the id of, or null when it is no id: a value the [source] declares a
     * reference to a known aggregate (matching `{key}` map-value marks), or a Wow table's `aggregate_id`, the id of
     * the aggregate the table is of.
     */
    fun referenceOf(source: SourceState, ref: DatasetExpression.Ref): DatasetReference? {
        val refSegments = listOf(ref.column) + ref.path
        source.references.firstOrNull { reference ->
            val markSegments = reference.path.split('.')
            markSegments.size == refSegments.size && matches(markSegments, refSegments)
        }?.let { return DatasetReference(it.context, it.aggregate) }
        val enrichment = source.enrichment.takeIf { source.kind == SourceKind.WOW } ?: return null
        return DatasetReference(enrichment.context, enrichment.aggregate)
            .takeIf { ref.path.isEmpty() && ref.column == AGGREGATE_ID }
    }

    /** The types a value with a path inside is read from: JSON text, or a `JSON` column. */
    private val JSON = Regex("(Nullable\\()?(LowCardinality\\()?(Nullable\\()?(String|JSON.*|Object\\(.*)\\)*")

    /** Why [ref] names no value of [source], or null when it does. */
    fun problem(source: SourceState, ref: DatasetExpression.Ref, checkDeclared: Boolean = true): String? {
        val column = source.columns.firstOrNull { it.name == ref.column }
            ?: return "${ref.column} is not a column of ${source.database}.${source.table}."
        if (ref.path.isEmpty()) return null
        if (!JSON.matches(column.type)) {
            return "${ref.column} is ${column.type}, not a JSON value with a path inside."
        }
        // A Wow table holds JSON as stored; a sub-path its schema does not declare is not known to be safe (#7829).
        if (checkDeclared && source.kind == SourceKind.WOW && !isDeclared(source, ref)) {
            val path = (listOf(ref.column) + ref.path).joinToString(".")
            val owner = source.enrichment?.let { "${it.context}.${it.aggregate}" }
                ?: "${source.database}.${source.table}"
            return "$path is not declared by the schema of $owner."
        }
        return null
    }

    /** Whether [source]'s schema declares the sub-path [ref] reads, with `{key}` matching any single segment. */
    private fun isDeclared(source: SourceState, ref: DatasetExpression.Ref): Boolean {
        val refSegments = listOf(ref.column) + ref.path
        return source.declaredPaths.any { declared ->
            val declaredSegments = declared.split('.')
            declaredSegments.size == refSegments.size && matches(declaredSegments, refSegments)
        }
    }

    /**
     * The protection of [expression]'s value, or null when none of what it reads is sensitive: the highest level of
     * its references; with the mask of the one value it reads when [keepMask] and it reads one value marked at that
     * level, and a full mask otherwise.
     */
    fun of(
        expression: DatasetExpression,
        aliases: Map<String, BoundSource>,
        keepMask: Boolean,
    ): DatasetSensitivity? {
        val marks = expression.refs().flatMap { marks(aliases.getValue(it.alias).state, it) }
        val maxRank = marks.maxOfOrNull { SourceSensitivity.rank(it.second.level) } ?: return null
        val highest = marks.filter { SourceSensitivity.rank(it.second.level) == maxRank }
        val level = highest.first().second.level
        val keep = keepMask && highest.all { (whole, mark) -> whole && mark.strategy == null }
        val masks = highest.map { (_, mark) -> mark.keepPrefix to mark.keepSuffix }.distinct()
        return if (keep && masks.size == 1) {
            DatasetSensitivity(level, masks.single().first, masks.single().second)
        } else {
            DatasetSensitivity(level)
        }
    }

    /**
     * The sensitive marks of [source] on the value [ref] reads: a mark of that value or of one that holds it
     * (`true`: its mask applies to the whole value), or of a value inside it (`false`). A `{key}` segment in a mark
     * matches any concrete map key at that position. A JSON column's synthetic column-level rollup
     * ([SourceSensitivity.claimed], at the highest level of the values inside it) applies only when the whole column is
     * read, never to unrelated sub-paths; an explicit whole-column review ([SourceState.reviewedColumns], whether from
     * `ReviewSourceSensitivity` on a Wow source or an analyst source later adopted as Wow) applies to every sub-path
     * even when a sub-path carries the same sensitivity level.
     */
    private fun marks(source: SourceState, ref: DatasetExpression.Ref): List<Pair<Boolean, FieldSensitivity>> {
        val refSegments = listOf(ref.column) + ref.path
        return source.sensitivity.filter { it.level != null }.mapNotNull { mark ->
            if (ref.path.isNotEmpty() && mark.path == ref.column && source.isSyntheticRollup(mark)) {
                return@mapNotNull null
            }
            val markSegments = mark.path.split('.')
            if (!matches(markSegments, refSegments)) {
                null
            } else if (markSegments.size <= refSegments.size) {
                true to mark
            } else {
                false to mark
            }
        }
    }

    /** Whether [mark] and [ref] agree across their common prefix, with `{key}` in [mark] matching any segment. */
    private fun matches(mark: List<String>, ref: List<String>): Boolean {
        val common = minOf(mark.size, ref.size)
        return (0 until common).all { index -> mark[index] == KEY_SEGMENT || mark[index] == ref[index] }
    }
}
