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

import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.CaseFolding
import java.security.MessageDigest
import java.util.HexFormat

/** What compiling a dataset's definition gives: its [Compiled] artifact, or why it does not compile. */
sealed interface DatasetCompilation {
    data class Compiled(val artifact: DatasetArtifact) : DatasetCompilation

    /**
     * Why it does not compile; [absent] when nothing is wrong but a source gone or under review, or a value its source no
     * longer has, so a version of it may go on being served. Anything else (a source the catalog may not read at all, a
     * value too sensitive now for where it is read, a join that no longer keeps the tenants apart) ends that, whatever
     * its view still gives. [sourceColumns] are the columns its sources have now, named as [DatasetArtifact.sourceColumns].
     */
    @ConsistentCopyVisibility
    data class Invalid internal constructor(
        val problems: List<String>,
        val absent: Boolean = false,
        val sourceColumns: List<SourceColumn> = emptyList(),
        internal val typedReads: List<SourceColumn> = emptyList(),
        internal val protection: DatasetProtection = DatasetProtection.NONE,
    ) : DatasetCompilation
}

/**
 * Compiles a checked definition ([BoundDataset]) into one ClickHouse view of one version (-2), a
 * pure function: the view [viewOf] the dataset, the version and its query, of [database] (`wow_datasets` by default), the DDL that
 * creates it, and what its queries are served by ([DatasetArtifact]): the dataset's scope, its fields and their
 * protection, its lineage.
 *
 * The view reads each source as its rows are now: a source whose engine merges rows (`ReplacingMergeTree` and the
 * others that collapse, aggregate or sum), or a `Distributed` table over a merging local engine whose sharding key
 * names columns of the local sorting key only, through `FINAL`, selecting the columns the dataset reads of it by name,
 * so that a column the table computes (`MATERIALIZED`, which `SELECT *` leaves out) is read as any other; a left join
 * keeps empty right sides `NULL` (`join_use_nulls`); a value inside a JSON text column through `JSONExtract`, `NULL`
 * where the text has none, inside a `JSON` column through its subcolumn; and no `SELECT` with two `ARRAY JOIN`s
 * ([DatasetUnnestPlan]). Every name is quoted and every text literal escaped, so nothing of a definition is spliced in.
 */
object DatasetCompiler {
    /** The database the views are created in unless the service names another. */
    const val DEFAULT_DATABASE: String = "wow_datasets"

    private val UNSAFE = Regex("[^a-z0-9_]")

    /** 128 bits: no one finds two queries, or two ids, that share a view by trying. */
    private const val DIGEST_LENGTH = 32

    /** What is kept of a context or a name, so that a view's name stays under the 255 bytes a file name may have. */
    private const val MAX_READABLE_LENGTH = 64

    /**
     * The name of [version]'s view of the dataset [name] of [context]: `ds_<context>_<name>_<digest>_v<version>`, the
     * context and the name lower-cased with every other character than a letter, a digit or `_` written `_` and cut to
     * 64 characters each, so an operator recognizes the dataset, and the digest the first 32 hex digits of the SHA-256 of
     * its exact id ([AnalyticsCatalogContext.datasetIdOf]) and of the view's [select], a zero byte between them. So ids
     * that differ only by case, `-`, `_`, where the context ends or past what is cut get views of their own, and so do two
     * publications under way at once of one version: a view is made before its publication is committed, and the one that
     * loses must not have put its query under the name the other's columns and protection are published with.
     */
    fun viewOf(context: String, name: String, version: Int, select: String): String {
        val content = "${AnalyticsCatalogContext.datasetIdOf(context, name)}\u0000$select".toByteArray(Charsets.UTF_8)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)).take(DIGEST_LENGTH)
        return "ds_${readable(context)}_${readable(name)}_${digest}_v$version"
    }

    private fun readable(part: String): String = part.lowercase().replace(UNSAFE, "_").take(MAX_READABLE_LENGTH)

    /**
     * Whether a view's [column] is one of its hidden access columns, which a query node tests its policies on: no field
     * of a dataset, whose names never start as theirs do, and so of any type.
     */
    fun isHiddenAccess(column: String): Boolean = column.startsWith(DatasetBinder.HIDDEN_ACCESS_PREFIX)

    /**
     * [version] of the dataset [name] of [context] from [definition], checked against the catalog's [sources] as they
     * are now ([DatasetBinder]), its view in [database]; with [approvedOnly], only of sources an approver approved.
     */
    fun compile(
        definition: DatasetDefinition,
        sources: Map<String, SourceState?>,
        context: String,
        name: String,
        version: Int,
        database: String = DEFAULT_DATABASE,
        title: String? = null,
        approvedOnly: Boolean = false,
    ): DatasetCompilation = when (val bound = DatasetBinder.bind(definition, sources, approvedOnly)) {
        is DatasetBinder.Result.Invalid -> {
            val columns = sources.flatMap { (id, state) ->
                columnsOf(id, state) + DatasetTypedReads.allDeclaredPathColumnsOf(id, state)
            }
            DatasetCompilation.Invalid(
                problems = bound.problems,
                absent = bound.absent,
                sourceColumns = columns,
                typedReads = DatasetTypedReads.of(definition, sources),
                protection = bound.protection,
            )
        }

        is DatasetBinder.Result.Bound ->
            DatasetCompilation.Compiled(compile(bound.dataset, context, name, version, database, title))
    }

    /** The columns the source [id] has now, those [of] it, each named `<source id>/<column>`. */
    private fun columnsOf(id: String, state: SourceState?, of: (String) -> Boolean = { true }): List<SourceColumn> =
        state?.columns.orEmpty().filter { of(it.name) }.map { SourceColumn("$id/${it.name}", it.type) }

    internal fun compile(
        dataset: BoundDataset,
        context: String,
        name: String,
        version: Int,
        database: String = DEFAULT_DATABASE,
        title: String? = null,
    ): DatasetArtifact {
        require(version > 0) { "A version is 1 or more." }
        val scope = DatasetProtection.scopeOf(dataset)
        val accessSources = DatasetProtection.accessSourcesOf(dataset)
        val read = readOf(dataset, scope, accessSources)
        val select = buildSelect(dataset, scope, accessSources, read)
        val view = viewOf(context, name, version, select)
        return DatasetArtifact(
            context = context,
            name = name,
            version = version,
            database = database,
            view = view,
            ddl = "CREATE OR REPLACE VIEW ${quote(database)}.${quote(view)} AS\n$select",
            select = select,
            title = title,
            scope = scope.value,
            fields = scope.protected + dataset.columns.map { column ->
                DatasetField(
                    name = column.name,
                    title = column.title,
                    sensitivity = column.sensitivity,
                    inputs = column.expression.refs().flatMap { dataset.scope.inputsOf(it) }.distinct(),
                    computed = column.computed,
                    reference = column.reference,
                    description = column.description,
                    group = column.group,
                    semantic = column.semantic,
                    enumValues = column.enumValues,
                    exactNumber = column.exactNumber,
                )
            },
            identity = dataset.identity,
            eventTime = dataset.eventTime,
            sources = dataset.sources.map { it.id }.distinct(),
            approvals = dataset.approvals,
            accessSources = accessSources,
            description = dataset.description,
            metrics = dataset.metrics,
            sourceColumns = (
                dataset.sources.flatMap { columnsOf(it.id, it.state, read.getValue(it.alias)::contains) } +
                    dataset.typedReads
                ).distinct().sortedBy { it.name },
        )
    }

    private fun buildSelect(
        dataset: BoundDataset,
        scope: CompiledScope,
        accessSources: List<PublishedDatasetAccessSource>,
        read: Map<String, List<String>>,
    ): String {
        val accessByAlias = accessSources.associateBy { it.alias }
        val rollupsByAlias = dataset.rollupsByAlias
        val relationScope = dataset.scope
        val hiddenAccess = hiddenAccessColumnsOf(accessSources, rollupsByAlias.keys)
        // One at most: where this SELECT would expand more, a subquery of their source does ([DatasetUnnestPlan]).
        val ownUnnests = dataset.unnests.filter { relationScope.expandedStep(it.alias) == null }
        val plans = DatasetUnnestPlan.planExtractions(
            sources = dataset.sources.associateBy { it.alias },
            expansions = dataset.expansions,
            scope = relationScope,
            expressions = scope.columns.map { it.second } + dataset.columns.map { it.expression } + dataset.filters,
            joinKeys = dataset.joins.flatMap { it.on },
            ownUnnests = ownUnnests,
        )
        val renderScope = relationScope.withExtracted(plans.values.flatMap { it.extractions }.associateBy { it.key })
        fun StringBuilder.appendSource(bound: BoundSource) {
            val columns = read[bound.alias].orEmpty()
            val access = accessByAlias[bound.alias]
            val rollup = rollupsByAlias[bound.alias]
            append(
                if (rollup != null) {
                    DatasetCompilerSql.rollupSource(rollup, columns, access, ::source, ::expression, ::condition)
                } else {
                    val steps = dataset.expansions[bound.alias].orEmpty()
                    val plan = plans[bound.alias] ?: SourceExpansionPlan()
                    DatasetCompilerSql.expandedSource(bound, steps, columns, plan, access, ::source)
                },
            )
        }
        fun StringBuilder.appendUnnestOf(bound: BoundSource) {
            ownUnnests.filter { it.rootSourceAlias == bound.alias }.forEach { unnest ->
                append('\n').append(DatasetCompilerSql.unnestClause(unnest, relationScope))
            }
        }
        return buildString {
            append("SELECT\n")
            val sensitive = scope.protected.mapTo(HashSet()) { it.name }
            val columns = scope.columns.map { (name, ref) ->
                "${shown(ref, name in sensitive, renderScope)} AS ${quote(name)}"
            } +
                dataset.columns.map { "${column(it, renderScope)} AS ${quote(it.name)}" } +
                hiddenAccess
            append(columns.joinToString(",\n") { "    $it" })
            append("\nFROM ")
            appendSource(dataset.subject)
            appendUnnestOf(dataset.subject)
            dataset.joins.forEach { join ->
                append('\n').append(DatasetCompilerSql.joinKeyword(join.kind))
                appendSource(join.source)
                append(" ON ")
                append(
                    join.on.joinToString(" AND ") { (left, right) ->
                        DatasetJsonExtraction.joinKeySql(left, right, renderScope)
                    },
                )
                appendUnnestOf(join.source)
            }
            if (dataset.filters.isNotEmpty()) {
                val where = dataset.filters.joinToString(" AND ") { "(${condition(it, renderScope)})" }
                append("\nWHERE ").append(where)
            }
            if (dataset.joins.any { it.kind == DatasetJoinKind.LEFT }) {
                append("\nSETTINGS join_use_nulls = 1")
            }
        }
    }

    /**
     * Hidden projections appended to the compiled view `SELECT`: `__access_<a>__raw` and `__access_<a>_<attr>` of a
     * source, and the one `__access_<a>__records` of a rollup among [rollups], which holds them of each row it adds up.
     */
    private fun hiddenAccessColumnsOf(
        accessSources: List<PublishedDatasetAccessSource>,
        rollups: Set<String>,
    ): List<String> = accessSources.flatMap { source ->
        val hidden = DatasetCompilerSql.accessColumns(source)
        val columns = if (hidden.isNotEmpty() && source.alias in rollups) {
            DatasetCompilerSql.recordsColumn(source.alias).let { mapOf(it to it) }
        } else {
            hidden
        }
        columns.map { (column, name) -> "${quote(source.alias)}.${quote(column)} AS ${quote(name)}" }
    }

    /** Every reference the view's own `SELECT` reads, as written: the scope's, the columns', the filters', the join keys'. */
    private fun directRefsOf(dataset: BoundDataset, scope: CompiledScope): List<DatasetExpression.Ref> =
        scope.columns.map { it.second } +
            (dataset.columns.map { it.expression } + dataset.filters).flatMap { it.refs() } +
            dataset.joins.flatMap { join -> join.on.flatMap { listOf(it.first, it.second) } }

    /**
     * The columns the dataset reads of each source, by its alias: the scope's, the columns', the filters', the join
     * keys', and the inlined access columns of governed sources, in the order of the source's own columns.
     */
    private fun readOf(
        dataset: BoundDataset,
        scope: CompiledScope,
        accessSources: List<PublishedDatasetAccessSource>,
    ): Map<String, List<String>> {
        val expandedRefs = directRefsOf(dataset, scope).flatMap { ref ->
            if (dataset.scope.relationOf(ref.alias) is Relation.Totals) {
                emptyList()
            } else {
                dataset.scope.originsOf(ref).map { it.ref }
            }
        } +
            dataset.unnests.map { DatasetExpression.Ref(it.rootSourceAlias, it.column) } +
            dataset.rollups.flatMap { it.allRefs() }
        val byAlias = expandedRefs.groupBy({ it.alias }, { it.column })
        val accessByAlias = accessSources.associate { it.alias to DatasetCompilerSql.accessColumns(it).keys }
        return dataset.sources.associate { source ->
            val names = byAlias[source.alias].orEmpty().toSet() + accessByAlias[source.alias].orEmpty()
            source.alias to source.state.columns.map { it.name }.filter { it in names }
        }
    }

    private fun source(source: BoundSource, read: List<String>): String {
        val table = "${quote(source.state.database)}.${quote(source.state.table)}"
        return if (source.state.tableReadMode == TableReadMode.FINAL) {
            val columns = read.takeIf { it.isNotEmpty() }?.joinToString(", ") { quote(it) } ?: "*"
            "(SELECT $columns FROM $table FINAL) AS ${quote(source.alias)}"
        } else {
            "$table AS ${quote(source.alias)}"
        }
    }

    /** The text of [expression], a whole one of the definition, its integers as wide as they need ([DatasetSums]). */
    private fun expression(expression: DatasetExpression, scope: RelationScope): String =
        render(DatasetSums.widened(expression, scope), scope, 0)

    /** The text of [expression], a filter of the definition, as [expression] and as ClickHouse filters by it. */
    private fun condition(expression: DatasetExpression, scope: RelationScope): String =
        render(DatasetSums.condition(expression, scope), scope, 0)

    @Suppress("CyclomaticComplexMethod") // One branch per kind of expression.
    private fun render(expression: DatasetExpression, scope: RelationScope, lambdaDepth: Int): String =
        when (expression) {
            is DatasetExpression.Ref -> DatasetJsonExtraction.refSql(expression, scope)
            is DatasetExpression.Literal -> when (expression.kind) {
                DatasetExpression.Literal.Kind.STRING -> literal(expression.text)
                DatasetExpression.Literal.Kind.NULL -> "NULL"
                else -> expression.text
            }
            is DatasetExpression.Call -> call(expression, scope, lambdaDepth)
            // A NOR of one, as the query protocol's: an operand that is null does not hold, so NOT holds for it. In
            // parentheses, as NOT binds looser than a comparison, arithmetic and IS NULL, which it can be an operand of.
            is DatasetExpression.Unary -> if (expression.operator == "NOT") {
                "(NOT ifNull(${value(expression.operand, scope, lambdaDepth)}, 0))"
            } else {
                "-(${value(expression.operand, scope, lambdaDepth)})"
            }
            is DatasetExpression.Binary -> binary(expression, scope, lambdaDepth)
            is DatasetExpression.In -> compileIn(expression, scope, lambdaDepth)
            is DatasetExpression.Between -> "(${value(expression.operand, scope, lambdaDepth)} BETWEEN " +
                "${operand(expression.lower, scope, lambdaDepth)} AND ${operand(expression.upper, scope, lambdaDepth)})"
            is DatasetExpression.IsNull -> {
                val target = render(expression.operand, scope, lambdaDepth)
                "$target ${if (expression.negated) "IS NOT NULL" else "IS NULL"}"
            }
        }

    private fun compileIn(expression: DatasetExpression.In, scope: RelationScope, lambdaDepth: Int): String {
        if (DatasetValueTypes.isDynamic(expression.operand, scope)) {
            val nextDepth = lambdaDepth + 1
            return DatasetCompilerSql.dynamicIn(
                operand = value(expression.operand, scope, nextDepth),
                values = expression.values.map { operand(it, scope, nextDepth) },
                negated = expression.negated,
                lambdaDepth = lambdaDepth,
            )
        }
        val operand = value(expression.operand, scope, lambdaDepth)
        val values = expression.values.joinToString(", ") { value(it, scope, lambdaDepth) }
        return if (expression.negated) {
            keepingNull(expression.operand, "$operand NOT IN ($values)", scope, lambdaDepth)
        } else {
            "$operand IN ($values)"
        }
    }

    private fun value(read: DatasetExpression, scope: RelationScope, lambdaDepth: Int): String =
        DatasetCompilerSql.value(read, render(read, scope, lambdaDepth), scope)

    /**
     * [expression] on the right of a comparison, beside arithmetic or as a bound of `BETWEEN`, where ClickHouse can take
     * part of a bare `IS NULL` or `IN` for its neighbour's operand: these two stand in parentheses there. Elsewhere it
     * reads them as meant and they stay bare, as a published view's text is compared with this one. Only `position(x IN`
     * it takes for the start of its own `position(needle IN haystack)`: with a second argument it refuses the text, and
     * alone the call answers as that form does.
     */
    private fun operand(expression: DatasetExpression, scope: RelationScope, lambdaDepth: Int): String {
        val sql = value(expression, scope, lambdaDepth)
        val bare = when (expression) {
            is DatasetExpression.IsNull -> true
            is DatasetExpression.In -> !DatasetValueTypes.isDynamic(expression.operand, scope) &&
                (!expression.negated || !DatasetValueTypes.isNullable(expression.operand, scope))
            is DatasetExpression.Binary -> expression.asIsNull() != null
            else -> false
        }
        return if (bare) "($sql)" else sql
    }

    private val ARITHMETIC = setOf("+", "-", "*", "/", "%")
    private val LOGIC = setOf("AND", "OR")

    /**
     * [column]'s value in the view: a sensitive value is masked as text, so one that is not text already (a number, a
     * date, a value computed or inside a `JSON` column) is shown by its text, `toString(...)`.
     */
    private fun column(column: BoundColumn, scope: RelationScope): String =
        shown(column.expression, column.sensitivity != null, scope)

    private fun shown(expression: DatasetExpression, sensitive: Boolean, scope: RelationScope): String {
        val sql = expression(expression, scope)
        return if (!sensitive || DatasetValueTypes.isText(expression, scope)) sql else "toString($sql)"
    }

    /**
     * A comparison as the query protocol means it (`FilterExpression`): `= null` / `null =` is `IS NULL`,
     * `!= null` / `null !=` is `IS NOT NULL`, and `!=` keeps the rows where either operand is null (but not both).
     */
    private fun binary(expression: DatasetExpression.Binary, scope: RelationScope, lambdaDepth: Int): String {
        val operator = expression.operator
        expression.asIsNull()?.let { return render(it, scope, lambdaDepth) }
        val left = expression.left.let {
            if (operator in ARITHMETIC) operand(it, scope, lambdaDepth) else value(it, scope, lambdaDepth)
        }
        val right = expression.right.let {
            if (operator in LOGIC) value(it, scope, lambdaDepth) else operand(it, scope, lambdaDepth)
        }
        val sql = "($left $operator $right)"
        return if (operator == "!=") keepingNotEqual(expression, left, right, sql, scope) else sql
    }

    private fun keepingNotEqual(
        expression: DatasetExpression.Binary,
        left: String,
        right: String,
        predicate: String,
        scope: RelationScope,
    ): String {
        val leftNullable = DatasetValueTypes.isNullable(expression.left, scope)
        val rightNullable = DatasetValueTypes.isNullable(expression.right, scope)
        return when {
            leftNullable && rightNullable -> "ifNull($predicate, (isNull($left) != isNull($right)))"
            leftNullable -> orNull(expression.left, left, predicate)
            rightNullable -> orNull(expression.right, right, predicate)
            else -> predicate
        }
    }

    /** [predicate] of [operand], also true where [operand] is null, as `NE` and `NOT_IN` are. */
    private fun keepingNull(
        operand: DatasetExpression,
        predicate: String,
        scope: RelationScope,
        lambdaDepth: Int,
    ): String = if (DatasetValueTypes.isNullable(operand, scope)) {
        orNull(operand, render(operand, scope, lambdaDepth), predicate)
    } else {
        predicate
    }

    /**
     * [predicate], which is null where [operand] is and nowhere else, true there. What is computed is written once, not
     * again as its [sql]: the text would double with each `!=` inside another.
     */
    private fun orNull(operand: DatasetExpression, sql: String, predicate: String): String =
        if (operand is DatasetExpression.Ref) "($predicate OR isNull($sql))" else "ifNull($predicate, 1)"

    /**
     * A call; the query protocol's text tests as its ClickHouse compiler writes them. An `…IgnoreCase` test, whose second
     * operand is a literal text (the parser holds it), matches the core's pattern of the texts that fold equal to it
     * ([CaseFolding.pattern]), case-sensitively, anchored as the test says: no store's own case functions decide it, as
     * none decides the query protocol's (#7071).
     */
    @OptIn(WowSpi::class)
    private fun call(call: DatasetExpression.Call, scope: RelationScope, lambdaDepth: Int): String {
        val exact = when {
            call.converts -> call.arguments
            DatasetValueTypes.wideScale(call, scope) != null -> call.choices
            else -> emptyList()
        }
        val arguments = call.arguments.map {
            if (it in exact) render(it, scope, lambdaDepth) else value(it, scope, lambdaDepth)
        }
        if (call.function.endsWith(DatasetExpression.IGNORE_CASE)) {
            val pattern = CaseFolding.pattern((call.arguments[1] as DatasetExpression.Literal).text)
            val anchored = when (call.function.removeSuffix(DatasetExpression.IGNORE_CASE)) {
                "startsWith" -> "^$pattern"
                "endsWith" -> "$pattern$"
                else -> pattern
            }
            return "match(${arguments[0]}, ${literal(anchored)})"
        }
        DatasetJsonExtraction.jsonLengthSql(call, scope)?.let { return it }
        return when (call.function) {
            "contains" -> "(position(${arguments.joinToString(", ")}) > 0)"
            "startsWith" -> "startsWith(${arguments.joinToString(", ")})"
            "endsWith" -> "endsWith(${arguments.joinToString(", ")})"
            else -> "${call.function}(${arguments.joinToString(", ")})"
        }
    }

    /** [name] as a ClickHouse identifier, in backquotes. */
    internal fun quote(name: String): String = "`${name.replace("\\", "\\\\").replace("`", "\\`")}`"

    /** [text] as a ClickHouse string literal. */
    internal fun literal(text: String): String = "'${text.replace("\\", "\\\\").replace("'", "\\'")}'"
}
