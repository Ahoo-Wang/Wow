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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetAccessRole
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource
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
     * its view still gives.
     */
    data class Invalid(val problems: List<String>, val absent: Boolean = false) : DatasetCompilation
}

/**
 * Compiles a checked definition ([BoundDataset]) into one ClickHouse view of one version (-2), a
 * pure function: the view [viewOf] the dataset and the version, of [database] (`wow_datasets` by default), the DDL that
 * creates it, and what its queries are served by ([DatasetArtifact]): the dataset's scope, its fields and their
 * protection, its lineage.
 *
 * The view reads each source as its rows are now: a source whose engine merges rows (`ReplacingMergeTree` and the
 * others that collapse, aggregate or sum) through `FINAL`, selecting the columns the dataset reads of it by name, so
 * that a column the table computes (`MATERIALIZED`, which `SELECT *` leaves out) is read as any other; a left join keeps empty right sides `NULL`
 * (`join_use_nulls`); a value inside a JSON text column through `JSONExtractString`, inside a `JSON` column through
 * its subcolumn. Every name is quoted and every text literal escaped, so nothing of a definition is spliced in.
 */
object DatasetCompiler {
    /** The database the views are created in unless the service names another. */
    const val DEFAULT_DATABASE: String = "wow_datasets"

    private val MERGING = Regex("(Replacing|Collapsing|VersionedCollapsing|Aggregating|Summing|Coalescing)MergeTree")
    private val UNSAFE = Regex("[^a-z0-9_]")
    private const val DIGEST_LENGTH = 10

    /**
     * The name of [version]'s view of the dataset [name] of [context]: `ds_<context>_<name>_<digest>_v<version>`, the
     * context and the name lower-cased with every other character than a letter, a digit or `_` written `_`, so an
     * operator recognizes the dataset, and the digest the first 10 hex digits of the SHA-256 of its exact id
     * ([AnalyticsCatalogContext.datasetIdOf]), so ids that differ only by case, `-`, `_` or where the context ends get
     * views of their own.
     */
    fun viewOf(context: String, name: String, version: Int): String {
        val id = AnalyticsCatalogContext.datasetIdOf(context, name).toByteArray(Charsets.UTF_8)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(id)).take(DIGEST_LENGTH)
        return "ds_${readable(context)}_${readable(name)}_${digest}_v$version"
    }

    private fun readable(part: String): String = part.lowercase().replace(UNSAFE, "_")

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
        is DatasetBinder.Result.Invalid -> DatasetCompilation.Invalid(bound.problems, bound.absent)
        is DatasetBinder.Result.Bound ->
            DatasetCompilation.Compiled(compile(bound.dataset, context, name, version, database, title))
    }

    internal fun compile(
        dataset: BoundDataset,
        context: String,
        name: String,
        version: Int,
        database: String = DEFAULT_DATABASE,
        title: String? = null,
    ): DatasetArtifact {
        require(version > 0) { "A version is 1 or more." }
        val view = viewOf(context, name, version)
        val scope = scopeOf(dataset)
        val accessSources = accessSourcesOf(dataset)
        val read = readOf(dataset, scope, accessSources)
        val select = buildSelect(dataset, scope, accessSources, read)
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
                    inputs = column.expression.refs().map { inputOf(it, dataset) }.distinct(),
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
        )
    }

    private fun buildSelect(
        dataset: BoundDataset,
        scope: Scope,
        accessSources: List<PublishedDatasetAccessSource>,
        read: Map<String, List<String>>,
    ): String {
        val accessByAlias = accessSources.associateBy { it.alias }
        val rollupsByAlias = dataset.rollupsByAlias
        val source = { bound: BoundSource -> source(bound, read[bound.alias].orEmpty()) }
        val hiddenAccess = hiddenAccessColumnsOf(accessSources, rollupsByAlias.keys)
        val emittedUnnests = HashSet<String>()
        fun StringBuilder.appendUnnestsFor(parentAlias: String) {
            dataset.unnests.filter { it.parentAlias == parentAlias && emittedUnnests.add(it.alias) }.forEach { unnest ->
                append('\n').append(DatasetCompilerSql.unnestClause(unnest, dataset))
                appendUnnestsFor(unnest.alias)
            }
        }
        return buildString {
            append("SELECT\n")
            val sensitive = scope.protected.mapTo(HashSet()) { it.name }
            val columns = scope.columns.map { (name, ref) ->
                "${shown(ref, name in sensitive, dataset)} AS ${quote(name)}"
            } +
                dataset.columns.map { "${column(it, dataset)} AS ${quote(it.name)}" } +
                hiddenAccess
            append(columns.joinToString(",\n") { "    $it" })
            append("\nFROM ").append(source(dataset.subject))
            appendUnnestsFor(dataset.subject.alias)
            dataset.joins.forEach { join ->
                append('\n').append(if (join.kind == DatasetJoinKind.LEFT) "LEFT JOIN " else "INNER JOIN ")
                val rollup = rollupsByAlias[join.source.alias]
                if (rollup != null) {
                    append(
                        DatasetCompilerSql.rollupSource(
                            rollup = rollup,
                            read = read[rollup.alias].orEmpty(),
                            access = accessByAlias[rollup.alias],
                            sourceSql = ::source,
                            exprSql = ::expression,
                        ),
                    )
                } else {
                    append(source(join.source))
                }
                append(" ON ")
                append(
                    join.on.joinToString(" AND ") { (left, right) ->
                        "${expression(left, dataset)} = ${expression(right, dataset)}"
                    },
                )
                appendUnnestsFor(join.source.alias)
            }
            if (dataset.filters.isNotEmpty()) {
                append("\nWHERE ").append(dataset.filters.joinToString(" AND ") { "(${expression(it, dataset)})" })
            }
            if (dataset.joins.any { it.kind == DatasetJoinKind.LEFT }) {
                append("\nSETTINGS join_use_nulls = 1")
            }
        }
    }

    private class Scope(
        val value: DatasetScope,
        val columns: List<Pair<String, DatasetExpression.Ref>>,
        /** The columns the subject's source marks sensitive, as fields protected as any column read from them is. */
        val protected: List<DatasetField>,
    )

    /**
     * The subject's scope: its tenant, owner and space columns, as `tenant_id`, `owner_id`, `space_id`. A caller's scope
     * compares them as they are stored; what a query returns of one, or compares it with, follows its source's mark.
     */
    private fun scopeOf(dataset: BoundDataset): Scope {
        val subject = dataset.subject
        val state = subject.state
        val columns = listOfNotNull(
            state.tenantColumn.takeUnless { state.tenantless }?.let { DatasetBinder.TENANT to it },
            state.ownerColumn?.let { DatasetBinder.OWNER to it },
            state.spaceColumn?.let { DatasetBinder.SPACE to it },
        ).map { (name, column) -> name to DatasetExpression.Ref(subject.alias, column) }
        val names = columns.map { it.first }.toSet()
        return Scope(
            DatasetScope(
                tenant = DatasetBinder.TENANT.takeIf { it in names },
                owner = DatasetBinder.OWNER.takeIf { it in names },
                space = DatasetBinder.SPACE.takeIf { it in names },
                tenantless = dataset.tenantless,
            ),
            columns,
            columns.mapNotNull { (name, ref) ->
                DatasetLineage.of(ref, mapOf(subject.alias to subject), keepMask = true)?.let {
                    DatasetField(name = name, sensitivity = it, inputs = listOf(inputOf(ref, dataset)))
                }
            },
        )
    }

    /** [ref]'s value as the lineage names it: `<source id>/<column>[.<path>]`. */
    private fun inputOf(ref: DatasetExpression.Ref, dataset: BoundDataset): String {
        val unnest = dataset.unnestsByAlias[ref.alias]
        if (unnest != null) {
            val expanded = unnest.expand(ref)
            val id = dataset.sources.first { it.alias == expanded.alias }.id
            return "$id/${(listOf(expanded.column) + expanded.path).joinToString(".")}"
        }
        val rollup = dataset.rollupsByAlias[ref.alias]
        if (rollup != null) {
            val underlying = rollup.keyByName(ref.column)?.ref ?: rollup.metricByName(ref.column)?.ref
            return if (underlying != null) {
                "${rollup.source.id}/${(listOf(underlying.column) + underlying.path).joinToString(".")}"
            } else {
                "${rollup.source.id}/*"
            }
        }
        val id = dataset.sources.first { it.alias == ref.alias }.id
        return "$id/${(listOf(ref.column) + ref.path).joinToString(".")}"
    }

    /**
     * Governed source bindings compiled from [dataset]'s subject and joins, capturing each governed alias's join mode,
     * hidden `__access_<a>_` column prefix, attributes, dependent exposed columns, and Layer 1 policy metadata.
     */
    private fun accessSourcesOf(dataset: BoundDataset): List<PublishedDatasetAccessSource> {
        val unnestsByAlias = dataset.unnestsByAlias
        fun dependentColumns(alias: String): List<String> = dataset.columns
            .filter { col -> col.expression.refs().any { (unnestsByAlias[it.alias]?.rootSourceAlias ?: it.alias) == alias } }
            .map { it.name }

        fun entryOf(
            bound: BoundSource,
            role: DatasetAccessRole,
            joinKind: DatasetJoinKind,
            mode: JoinAccessMode,
            allowUnmatched: Boolean,
        ): PublishedDatasetAccessSource? {
            if (!DatasetBinder.governs(bound.state)) return null
            val enrichment = bound.state.enrichment ?: return null
            val exempt = mode == JoinAccessMode.REFERENCE_ONLY
            val prefix = if (exempt) null else "${DatasetBinder.HIDDEN_ACCESS_PREFIX}${bound.alias}_"
            val raw = if (exempt) null else "${DatasetBinder.HIDDEN_ACCESS_PREFIX}${bound.alias}__raw"
            return PublishedDatasetAccessSource(
                alias = bound.alias,
                context = enrichment.context,
                aggregate = enrichment.aggregate,
                joinKind = joinKind,
                role = role,
                accessMode = mode,
                allowUnmatched = allowUnmatched,
                accessColumnPrefix = prefix,
                rawAccessColumn = raw,
                attributes = if (exempt) emptyList() else enrichment.accessAttributes,
                dependentColumns = dependentColumns(bound.alias),
                ownership = enrichment.ownership,
                policyMode = enrichment.accessPolicyMode,
                policyDigest = enrichment.accessPolicyDigest,
                policyRule = enrichment.accessPolicyRule,
                service = enrichment.service,
            )
        }

        return buildList {
            entryOf(
                dataset.subject,
                role = DatasetAccessRole.PRIMARY,
                joinKind = DatasetJoinKind.INNER,
                mode = JoinAccessMode.RESTRICT,
                allowUnmatched = false,
            )?.let(::add)
            dataset.joins.forEach { join ->
                val role = if (join.kind == DatasetJoinKind.LEFT) DatasetAccessRole.LEFT else DatasetAccessRole.INNER
                entryOf(
                    join.source,
                    role = role,
                    joinKind = join.kind,
                    mode = join.accessMode,
                    allowUnmatched = join.allowUnmatched,
                )?.let(::add)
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

    /**
     * The columns the dataset reads of each source, by its alias: the scope's, the columns', the filters', the join
     * keys', and the inlined access columns of governed sources, in the order of the source's own columns.
     */
    private fun readOf(
        dataset: BoundDataset,
        scope: Scope,
        accessSources: List<PublishedDatasetAccessSource>,
    ): Map<String, List<String>> {
        val unnestsByAlias = dataset.unnestsByAlias
        val rollupsByAlias = dataset.rollupsByAlias
        val directRefs = scope.columns.map { it.second } +
            (dataset.columns.map { it.expression } + dataset.filters).flatMap { it.refs() } +
            dataset.joins.flatMap { join -> join.on.flatMap { listOf(it.first, it.second) } }
        val expandedRefs = directRefs.map { ref -> unnestsByAlias[ref.alias]?.expand(ref) ?: ref } +
            dataset.unnests.map { DatasetExpression.Ref(it.rootSourceAlias, it.column) } +
            dataset.rollups.flatMap { it.allRefs() }
        val byAlias = expandedRefs.filter { it.alias !in rollupsByAlias || it in dataset.rollups.flatMap { r -> r.allRefs() } }
            .groupBy({ it.alias }, { it.column })
        val accessByAlias = accessSources.associate { it.alias to DatasetCompilerSql.accessColumns(it).keys }
        return dataset.sources.associate { source ->
            val names = byAlias[source.alias].orEmpty().toSet() + accessByAlias[source.alias].orEmpty()
            source.alias to source.state.columns.map { it.name }.filter { it in names }
        }
    }

    private fun source(source: BoundSource, read: List<String>): String {
        val table = "${quote(source.state.database)}.${quote(source.state.table)}"
        return if (MERGING.containsMatchIn(source.state.tableEngine)) {
            val columns = read.takeIf { it.isNotEmpty() }?.joinToString(", ") { quote(it) } ?: "*"
            "(SELECT $columns FROM $table FINAL) AS ${quote(source.alias)}"
        } else {
            "$table AS ${quote(source.alias)}"
        }
    }

    private fun ref(ref: DatasetExpression.Ref): String = "${quote(ref.alias)}.${quote(ref.column)}"

    @Suppress("CyclomaticComplexMethod") // One branch per kind of expression.
    private fun expression(expression: DatasetExpression, dataset: BoundDataset): String = when (expression) {
        is DatasetExpression.Ref -> {
            val unnest = dataset.unnestsByAlias[expression.alias]
            when {
                unnest != null -> {
                    val keys = (listOf(expression.column) + expression.path).joinToString(", ") { literal(it) }
                    "JSONExtractString(${quote(expression.alias)}, $keys)"
                }

                expression.path.isEmpty() -> ref(expression)

                else -> {
                    val type = DatasetCompilerSql.typeOf(expression.alias, expression.column, dataset)
                    if (JSON_TYPE.containsMatchIn(type)) {
                        (listOf(ref(expression)) + expression.path.map(::quote)).joinToString(".")
                    } else {
                        "JSONExtractString(${ref(expression)}, ${expression.path.joinToString(", ") { literal(it) }})"
                    }
                }
            }
        }

        is DatasetExpression.Literal -> when (expression.kind) {
            DatasetExpression.Literal.Kind.STRING -> literal(expression.text)
            DatasetExpression.Literal.Kind.NULL -> "NULL"
            else -> expression.text
        }

        is DatasetExpression.Call -> call(expression, dataset)

        // A NOR of one, as the query protocol's: an operand that is null does not hold, so NOT holds for it. In
        // parentheses, as NOT binds looser than a comparison, arithmetic and IS NULL, which it can be an operand of.
        is DatasetExpression.Unary -> if (expression.operator == "NOT") {
            "(NOT ifNull(${value(expression.operand, dataset)}, 0))"
        } else {
            "-(${value(expression.operand, dataset)})"
        }

        is DatasetExpression.Binary -> binary(expression, dataset)

        is DatasetExpression.In -> {
            val operand = value(expression.operand, dataset)
            val values = expression.values.joinToString(", ") { value(it, dataset) }
            if (expression.negated) {
                keepingNull(expression.operand, "$operand NOT IN ($values)", dataset)
            } else {
                "$operand IN ($values)"
            }
        }

        is DatasetExpression.Between -> "(${value(expression.operand, dataset)} BETWEEN " +
            "${operand(expression.lower, dataset)} AND ${operand(expression.upper, dataset)})"

        is DatasetExpression.IsNull ->
            "${expression(expression.operand, dataset)} ${if (expression.negated) "IS NOT NULL" else "IS NULL"}"
    }

    private fun value(read: DatasetExpression, dataset: BoundDataset): String =
        DatasetCompilerSql.value(read, expression(read, dataset), dataset)

    /**
     * [expression] on the right of a comparison, beside arithmetic or as a bound of `BETWEEN`, where ClickHouse can take
     * part of a bare `IS NULL` or `IN` for its neighbour's operand: these two stand in parentheses there. Elsewhere it
     * reads them as meant and they stay bare, as a published view's text is compared with this one. Only `position(x IN`
     * it takes for the start of its own `position(needle IN haystack)`: with a second argument it refuses the text, and
     * alone the call answers as that form does.
     */
    private fun operand(expression: DatasetExpression, dataset: BoundDataset): String {
        val sql = value(expression, dataset)
        val bare = when (expression) {
            is DatasetExpression.IsNull -> true
            is DatasetExpression.In -> !expression.negated || !isNullable(expression.operand, dataset)
            is DatasetExpression.Binary -> expression.asIsNull() != null
            else -> false
        }
        return if (bare) "($sql)" else sql
    }

    private val ARITHMETIC = setOf("+", "-", "*", "/", "%")
    private val LOGIC = setOf("AND", "OR")

    /** The types a null can stand in, a state of an aggregating table's (`SimpleAggregateFunction(f, T)`) by its `T`. */
    private val NULLABLE_TYPE =
        Regex("^(SimpleAggregateFunction\\(\\w+, ?)?(LowCardinality\\()?(Nullable\\(|Dynamic|Variant\\()")
    private val JSON_TYPE = Regex("^(Nullable\\()?(JSON|Object\\()")

    /** The text types: `String` and `FixedString`, maybe `Nullable` or `LowCardinality`. */
    private val TEXT_TYPE = Regex("^(LowCardinality\\()?(Nullable\\()?(String|FixedString\\(\\d+\\))\\)*$")

    /**
     * [column]'s value in the view: a sensitive value is masked as text, so one that is not text already (a number, a
     * date, a value computed or inside a `JSON` column) is shown by its text, `toString(...)`.
     */
    private fun column(column: BoundColumn, dataset: BoundDataset): String =
        shown(column.expression, column.sensitivity != null, dataset)

    private fun shown(expression: DatasetExpression, sensitive: Boolean, dataset: BoundDataset): String {
        val sql = expression(expression, dataset)
        return if (!sensitive || text(expression, dataset)) sql else "toString($sql)"
    }

    /** Whether [expression] is text already: a column of a text type, or a value read out of JSON text. */
    private fun text(expression: DatasetExpression, dataset: BoundDataset): Boolean {
        val ref = expression as? DatasetExpression.Ref ?: return false
        if (ref.alias in dataset.unnestsByAlias) return true
        val rollup = dataset.rollupsByAlias[ref.alias]
        if (rollup != null) {
            val keyRef = rollup.keyByName(ref.column)?.ref ?: return false
            val type = rollup.source.state.columns.first { it.name == keyRef.column }.type
            return if (keyRef.path.isEmpty()) TEXT_TYPE.matches(type) else !JSON_TYPE.containsMatchIn(type)
        }
        val type = DatasetCompilerSql.typeOf(ref.alias, ref.column, dataset)
        return if (ref.path.isEmpty()) TEXT_TYPE.matches(type) else !JSON_TYPE.containsMatchIn(type)
    }

    /**
     * A comparison as the query protocol means it (`FilterExpression`): `= null` / `null =` is `IS NULL`,
     * `!= null` / `null !=` is `IS NOT NULL`, and `!=` keeps the rows where either operand is null (but not both).
     */
    private fun binary(expression: DatasetExpression.Binary, dataset: BoundDataset): String {
        val operator = expression.operator
        expression.asIsNull()?.let { return expression(it, dataset) }
        val left = expression.left.let { if (operator in ARITHMETIC) operand(it, dataset) else value(it, dataset) }
        val right = expression.right.let { if (operator in LOGIC) value(it, dataset) else operand(it, dataset) }
        val sql = "($left $operator $right)"
        return if (operator == "!=") keepingNotEqual(expression, left, right, sql, dataset) else sql
    }

    private fun keepingNotEqual(
        expression: DatasetExpression.Binary,
        left: String,
        right: String,
        predicate: String,
        dataset: BoundDataset,
    ): String {
        val leftNullable = isNullable(expression.left, dataset)
        val rightNullable = isNullable(expression.right, dataset)
        return when {
            leftNullable && rightNullable -> "ifNull($predicate, (isNull($left) != isNull($right)))"
            leftNullable -> orNull(expression.left, left, predicate)
            rightNullable -> orNull(expression.right, right, predicate)
            else -> predicate
        }
    }

    /** [predicate] of [operand], also true where [operand] is null, as `NE` and `NOT_IN` are. */
    private fun keepingNull(operand: DatasetExpression, predicate: String, dataset: BoundDataset): String =
        if (isNullable(operand, dataset)) orNull(operand, expression(operand, dataset), predicate) else predicate

    /**
     * [predicate], which is null where [operand] is and nowhere else, true there. What is computed is written once, not
     * again as its [sql]: the text would double with each `!=` inside another.
     */
    private fun orNull(operand: DatasetExpression, sql: String, predicate: String): String =
        if (operand is DatasetExpression.Ref) "($predicate OR isNull($sql))" else "ifNull($predicate, 1)"

    /**
     * Whether [operand] may be null: any value of a source or a rollup a left join brings in (`join_use_nulls`), a
     * column of a type a null can stand in ([NULLABLE_TYPE]), a value inside a `JSON` column, a rollup's key or
     * metric that reads one of these (a count is never null), and whatever is computed: a call, arithmetic or a
     * comparison is null where what it reads is, or where the function says so. A `not` and an `is null` never are.
     */
    private fun isNullable(operand: DatasetExpression, dataset: BoundDataset): Boolean = when (operand) {
        is DatasetExpression.Ref -> isNullable(operand, dataset)
        is DatasetExpression.Literal -> operand.isNull
        is DatasetExpression.IsNull -> false
        is DatasetExpression.Unary -> operand.operator != "NOT" && isNullable(operand.operand, dataset)
        else -> true
    }

    private fun isNullable(ref: DatasetExpression.Ref, dataset: BoundDataset): Boolean {
        val unnest = dataset.unnestsByAlias[ref.alias]
        val source = unnest?.rootSourceAlias ?: ref.alias
        if (dataset.joins.any { it.kind == DatasetJoinKind.LEFT && it.source.alias == source }) return true
        if (unnest != null) return false
        val rollup = dataset.rollupsByAlias[ref.alias]
        val read = if (rollup == null) ref else rollup.nullFrom(ref.column) ?: return false
        val type = DatasetCompilerSql.typeOf(source, read.column, dataset)
        return NULLABLE_TYPE.containsMatchIn(type) || read.path.isNotEmpty() && JSON_TYPE.containsMatchIn(type)
    }

    /**
     * A call; the query protocol's text tests as its ClickHouse compiler writes them. An `…IgnoreCase` test, whose second
     * operand is a literal text (the parser holds it), matches the core's pattern of the texts that fold equal to it
     * ([CaseFolding.pattern]), case-sensitively, anchored as the test says: no store's own case functions decide it, as
     * none decides the query protocol's (#7071).
     */
    @OptIn(WowSpi::class)
    private fun call(call: DatasetExpression.Call, dataset: BoundDataset): String {
        val arguments = call.arguments.map { if (call.converts) expression(it, dataset) else value(it, dataset) }
        if (call.function.endsWith(DatasetExpression.IGNORE_CASE)) {
            val pattern = CaseFolding.pattern((call.arguments[1] as DatasetExpression.Literal).text)
            val anchored = when (call.function.removeSuffix(DatasetExpression.IGNORE_CASE)) {
                "startsWith" -> "^$pattern"
                "endsWith" -> "$pattern$"
                else -> pattern
            }
            return "match(${arguments[0]}, ${literal(anchored)})"
        }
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
