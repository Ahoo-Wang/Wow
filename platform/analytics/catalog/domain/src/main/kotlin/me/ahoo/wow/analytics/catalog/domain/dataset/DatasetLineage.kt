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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.domain.source.SourceSensitivity
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.query.annotation.SensitivityLevel

/** The protection a dataset's value inherits from the sources it reads. */
internal object DatasetLineage {
    /** The column of a Wow table that holds its aggregate's id (the Sink's `aggregate_id`). */
    const val AGGREGATE_ID: String = "aggregate_id"

    /** The placeholder segment a `wow_catalog` mark uses for any key of a map's values (`additionalProperties`). */
    private const val KEY_SEGMENT = "{key}"

    /** The types a value with a path inside is read from: JSON text, or a `JSON` column. */
    private val JSON = Regex("(Nullable\\()?(LowCardinality\\()?(Nullable\\()?(String|JSON.*|Object\\(.*)\\)*")

    internal fun isJsonColumn(type: String): Boolean = JSON.matches(type)

    /**
     * The aggregate the value [ref] reads is the id of, or null when it is no id: a value the [source] declares a
     * reference to a known aggregate (matching `{key}` map-value marks), or a Wow table's `aggregate_id`, the id of
     * the aggregate the table is of.
     */
    fun referenceOf(source: SourceState, ref: DatasetExpression.Ref): DatasetReference? {
        source.references.firstOrNull { names(it.path, ref) }
            ?.let { return DatasetReference(it.context, it.aggregate) }
        val enrichment = source.enrichment.takeIf { source.kind == SourceKind.WOW } ?: return null
        return DatasetReference(enrichment.context, enrichment.aggregate)
            .takeIf { ref.path.isEmpty() && ref.column == AGGREGATE_ID }
    }

    /** Whether [column] is listed by the adopted `wow_catalog` row with its current warehouse type. */
    fun isDescribed(source: SourceState, column: String): Boolean {
        if (source.kind != SourceKind.WOW) return true
        val actual = source.columns.firstOrNull { it.name == column } ?: return false
        return source.describedColumns.any { it.name == actual.name && it.type == actual.type }
    }

    /** Problems for any physical scope column on a Wow [source] that is not listed by its adopted `wow_catalog` row. */
    fun scopeProblems(source: SourceState): List<String> {
        if (source.kind != SourceKind.WOW) return emptyList()
        val owner = source.enrichment?.let { "${it.context}.${it.aggregate}" } ?: "${source.database}.${source.table}"
        return listOfNotNull(
            source.tenantColumn.takeUnless { source.tenantless },
            source.ownerColumn,
            source.spaceColumn,
        ).filter { col -> source.columns.any { it.name == col } && !isDescribed(source, col) }
            .map { col -> "The scope column $col is not listed by the adopted wow_catalog row of $owner." }
    }

    /** Whether [source] has physical `access` and `access_<attr>` columns listed by its adopted `wow_catalog` row. */
    fun hasDescribedAccessColumns(source: SourceState, attributes: List<String>): Boolean {
        val names = source.columns.mapTo(HashSet()) { it.name }
        if ("access" !in names || !isDescribed(source, "access")) return false
        return attributes.all { col -> col in names && isDescribed(source, col) }
    }

    /**
     * Explains why [source]'s physical or `wow_catalog`-listed access columns prevent compiling a catalog-hosted
     * dataset for [aggregate], naming missing physical columns separately from unlisted ones.
     */
    fun accessColumnProblem(
        id: String,
        source: SourceState,
        aggregate: String,
        attributes: List<String>,
    ): String {
        val columnNames = source.columns.mapTo(HashSet()) { it.name }
        val required = listOf("access") + attributes
        val missing = required.filter { it !in columnNames }
        if (missing.isNotEmpty()) {
            return "The source $id cannot be compiled into a catalog-hosted dataset yet: the access policy of " +
                "$aggregate requires physical columns ${missing.joinToString(", ")}, which are missing from " +
                "the ClickHouse table. Sync the owning service's ClickHouse Sink table schema and re-sync the " +
                "source in the catalog, or serve this dataset from that service with a dataset file bound to " +
                "$aggregate (scope.access)."
        }
        val unlisted = required.filter { !isDescribed(source, it) }
        return "The source $id cannot be compiled into a catalog-hosted dataset yet: the access policy of " +
            "$aggregate requires columns ${unlisted.joinToString(", ")}, which are not listed by the adopted " +
            "wow_catalog row. Sync the owning service's ClickHouse Sink and re-sync the source in the catalog, " +
            "or serve this dataset from that service with a dataset file bound to $aggregate (scope.access)."
    }

    /** Why [ref] names no value of [source], or null when it does. */
    fun problem(source: SourceState, ref: DatasetExpression.Ref, checkDeclared: Boolean = true): String? {
        val column = source.columns.firstOrNull { it.name == ref.column }
            ?: return "${ref.column} is not a column of ${source.database}.${source.table}."
        if (source.kind == SourceKind.WOW && !isDescribed(source, ref.column)) {
            val owner = source.enrichment?.let { "${it.context}.${it.aggregate}" }
                ?: "${source.database}.${source.table}"
            return "${ref.column} is not listed by the adopted wow_catalog row of $owner."
        }
        if (ref.path.isEmpty()) return null
        if (!JSON.matches(column.type)) {
            return "${ref.column} is ${column.type}, not a JSON value with a path inside."
        }
        // A Wow table holds JSON as stored; a sub-path its schema does not declare is not known to be safe.
        if (checkDeclared && source.kind == SourceKind.WOW && !isDeclared(source, ref)) {
            val path = (listOf(ref.column) + ref.path).joinToString(".")
            val owner = source.enrichment?.let { "${it.context}.${it.aggregate}" }
                ?: "${source.database}.${source.table}"
            return "$path is not declared by the schema of $owner."
        }
        return null
    }

    /**
     * Checks [ref] against [source] and records any problem into [problems]. A column physically present on a Wow
     * table but not listed by its adopted `wow_catalog` row is recorded as a hard refusal (not an absence) so an
     * existing dataset reading that column stops serving immediately.
     */
    fun recordProblem(
        problems: DatasetProblems,
        source: SourceState,
        ref: DatasetExpression.Ref,
        prefix: String,
        checkDeclared: Boolean = true,
    ): Boolean {
        val message = problem(source, ref, checkDeclared) ?: return false
        val present = source.columns.any { it.name == ref.column }
        if (present && source.kind == SourceKind.WOW && !isDescribed(source, ref.column)) {
            problems += "$prefix: $message"
        } else {
            problems.absent("$prefix: $message")
        }
        return true
    }

    /** Whether [source]'s schema declares the sub-path [ref] reads, with `{key}` matching any single segment. */
    private fun isDeclared(source: SourceState, ref: DatasetExpression.Ref): Boolean =
        source.declaredPaths.any { names(it, ref) }

    /**
     * The protection of [expression]'s value, or null when none of what it reads is sensitive: the highest level of
     * its references; with the mask of the one value it reads when [keepMask] and it reads one value marked at that
     * level, and a full mask otherwise.
     */
    fun of(
        expression: DatasetExpression,
        aliases: Map<String, BoundSource>,
        keepMask: Boolean,
        unnests: Map<String, BoundUnnest> = emptyMap(),
        rollups: Map<String, BoundRollup> = emptyMap(),
    ): DatasetSensitivity? {
        val marks = expression.refs().flatMap { ref ->
            val unnest = unnests[ref.alias]
            val rollup = rollups[ref.alias]
            when {
                unnest != null -> marks(aliases.getValue(unnest.rootSourceAlias).state, unnest.expand(ref))
                rollup != null -> {
                    val keyRef = rollup.keyByName(ref.column)?.ref
                    val metricRef = rollup.metricByName(ref.column)?.ref
                    val underlying = keyRef ?: metricRef
                    if (underlying != null) {
                        marks(
                            rollup.source.state,
                            underlying
                        ).map { (whole, mark) -> (whole && keyRef != null) to mark }
                    } else {
                        emptyList()
                    }
                }
                else -> marks(aliases.getValue(ref.alias).state, ref)
            }
        }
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
     * The level at which the number of elements of the array [ref] names is protected, or null when it is not: that of
     * the array's own mark or of a value that holds it, or `CONFIDENTIAL` when every value its elements declare is, as a
     * query folds such an array to an empty one ([SensitivityLevel.CONFIDENTIAL]). Any other mark inside says nothing
     * of the number.
     */
    fun arrayLevel(source: SourceState, ref: DatasetExpression.Ref): SensitivityLevel? {
        val array = ref.path
        val inside = source.declaredPaths.mapNotNull { below(ref.column, it) }
            .filter { it.size > array.size && matches(it, array) }
        val values = inside.filter { path -> inside.none { it.size > path.size && it.subList(0, path.size) == path } }
        val folded = values.isNotEmpty() && values.all { path ->
            // Below the array as the definition names it: a mark may name a map's key too.
            val value = ref.copy(path = array + path.drop(array.size))
            levelOf(source, value) == SensitivityLevel.CONFIDENTIAL
        }
        return if (folded) SensitivityLevel.CONFIDENTIAL else levelOf(source, ref)
    }

    /** The highest level of the marks of the value [ref] reads and of those that hold it, or null for none. */
    private fun levelOf(source: SourceState, ref: DatasetExpression.Ref): SensitivityLevel? = marks(source, ref)
        .filter { (whole, mark) -> whole && !source.isSyntheticRollup(mark) }
        .map { (_, mark) -> checkNotNull(mark.level) }
        .maxOrNull()

    /**
     * The sensitive marks of [source] on the value [ref] reads: a mark of that value or of one that holds it
     * (`true`: its mask applies to the whole value), or of a value inside it (`false`). A `{key}` segment in a mark
     * matches any concrete map key at that position. A JSON column's synthetic column-level rollup
     * ([SourceSensitivity.claimed], at the highest level of the values inside it) applies only when the whole column is
     * read, never to unrelated sub-paths; an explicit whole-column review ([SourceState.reviewedColumns]) applies to
     * every sub-path even when a sub-path carries the same sensitivity level.
     */
    private fun marks(source: SourceState, ref: DatasetExpression.Ref): List<Pair<Boolean, FieldSensitivity>> =
        source.sensitivity.filter { it.level != null }.mapNotNull { mark ->
            if (ref.path.isNotEmpty() && mark.path == ref.column && source.isSyntheticRollup(mark)) {
                return@mapNotNull null
            }
            below(ref.column, mark.path)?.takeIf { matches(it, ref.path) }?.let { (it.size <= ref.path.size) to mark }
        }

    /** Whether [path] is the one [ref] reads, a `{key}` in it matching any segment. */
    private fun names(path: String, ref: DatasetExpression.Ref): Boolean =
        below(ref.column, path)?.let { it.size == ref.path.size && matches(it, ref.path) } == true

    /**
     * The segments of [path] below [column], none for the column itself; null when it is below another. A path starts
     * with its column's whole name, which may hold a dot: a flat column's is its property's, and that of a `Nested`
     * column's field holds one. Only what follows is split.
     */
    private fun below(column: String, path: String): List<String>? = when {
        path == column -> emptyList()
        path.startsWith("$column.") -> path.substring(column.length + 1).split('.')
        else -> null
    }

    /** Whether [mark] and [ref] agree across their common prefix, with `{key}` in [mark] matching any segment. */
    private fun matches(mark: List<String>, ref: List<String>): Boolean {
        val common = minOf(mark.size, ref.size)
        return (0 until common).all { index -> mark[index] == KEY_SEGMENT || mark[index] == ref[index] }
    }
}
