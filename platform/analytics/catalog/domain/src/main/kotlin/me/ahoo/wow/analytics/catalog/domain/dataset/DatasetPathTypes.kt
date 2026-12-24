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

import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.domain.source.SourceState

/**
 * Type lookup, array-depth validation, expression type-mismatch guardrails, and unnest Cartesian-product checks
 * driven by `wow_catalog.path_types` ([SourceState.pathTypes]).
 */
internal object DatasetPathTypes {
    const val CH_INT64: String = "Nullable(Int64)"
    const val CH_INT256: String = "Nullable(Int256)"
    const val CH_DECIMAL: String = "Nullable(Decimal(76, 38))"
    const val CH_FLOAT64: String = "Nullable(Float64)"
    const val CH_BOOL: String = "Nullable(Bool)"
    const val CH_STRING: String = "String"
    const val CH_ARRAY: String = "Array"

    private const val KEY_SEGMENT = "{key}"
    private const val DECIMAL_FORMAT = "decimal"
    private val INT64_FORMATS = setOf("int32", "int64")
    private val COMPARISONS = setOf("=", "!=", "<", "<=", ">", ">=")

    /**
     * Looks up the declared [SourcePathType] matching [ref] on [source] (honoring `{key}` map-value wildcards),
     * preferring the most specific match (fewest `{key}` segments). Returns null when [ref] is a whole column or
     * [source] has no matching `path_types` entry.
     */
    fun lookup(source: SourceState, ref: DatasetExpression.Ref): SourcePathType? {
        if (ref.path.isEmpty() || source.pathTypes.isEmpty()) return null
        return source.pathTypes
            .filter { DatasetLineage.names(it.path, ref) }
            .minByOrNull { entry -> entry.path.split('.').count { it == KEY_SEGMENT } }
    }

    /** Effective ClickHouse type extracted for a JSON text sub-path described by [entry], aligning with `FlatColumns`. */
    fun clickHouseTypeOf(entry: SourcePathType?): String {
        if (entry == null || entry.kind != SourcePathType.SCALAR) return CH_STRING
        return when (entry.valueType) {
            "integer" -> if (entry.format in INT64_FORMATS) CH_INT64 else CH_INT256
            "number" -> if (entry.format == DECIMAL_FORMAT) CH_DECIMAL else CH_FLOAT64
            "boolean" -> CH_BOOL
            else -> CH_STRING
        }
    }

    /** Effective ClickHouse type extracted for JSON text sub-path [ref] on [source]. */
    fun clickHouseTypeOf(source: SourceState, ref: DatasetExpression.Ref): String =
        clickHouseTypeOf(lookup(source, ref))

    /**
     * Validates that [canonicalRef] on [source] is an array directly at [parentDepth] when `path_types` metadata is
     * present. Conflicting union entries (`kind == "unknown"`) skip the check.
     */
    fun unnestProblem(
        source: SourceState,
        canonicalRef: DatasetExpression.Ref,
        parentDepth: Int,
        what: String,
        shown: DatasetExpression.Ref,
    ): String? {
        if (source.pathTypes.isEmpty()) return null
        val entry = lookup(source, canonicalRef) ?: return null
        if (entry.kind == SourcePathType.UNKNOWN) return null
        val path = (listOf(canonicalRef.column) + canonicalRef.path).joinToString(".")
        return when {
            entry.kind != SourcePathType.ARRAY -> "$what reads $shown: $path is ${entry.kind}, not an array."
            entry.arrayDepth != parentDepth ->
                "$what reads $shown: $path is inside an enclosing array that must be unnested first."
            else -> null
        }
    }

    /**
     * Rejects references crossing through an un-unnested array (`arrayDepth != enclosingDepth`), while allowing
     * references to the array container itself (e.g. `o.state.items` has `arrayDepth == 0` at root depth `0`).
     */
    fun refDepthProblem(
        source: SourceState,
        canonicalRef: DatasetExpression.Ref,
        enclosingDepth: Int,
        what: String,
        shown: DatasetExpression.Ref,
    ): String? {
        if (canonicalRef.path.isEmpty() || source.pathTypes.isEmpty()) return null
        val entry = lookup(source, canonicalRef) ?: return null
        if (entry.kind == SourcePathType.UNKNOWN) return null
        if (entry.arrayDepth != enclosingDepth) {
            val path = (listOf(canonicalRef.column) + canonicalRef.path).joinToString(".")
            return "$what reads $shown: $path crosses an array without unnesting it; " +
                "declare an unnest for the enclosing array first."
        }
        return null
    }

    /** Resolves effective numeric ClickHouse type if [ref] is a typed numeric JSON text path or unnest field. */
    fun typedNumericOf(
        ref: DatasetExpression.Ref,
        aliases: Map<String, BoundSource>,
        unnests: Map<String, BoundUnnest>,
        rollups: Map<String, BoundRollup>,
    ): String? {
        val unnest = unnests[ref.alias]
        if (unnest != null) {
            val root = aliases[unnest.rootSourceAlias] ?: return null
            return clickHouseTypeOf(root.state, unnest.expand(ref)).takeIf(DatasetValueTypes::isNumericType)
        }
        if (ref.path.isEmpty() || ref.alias in rollups) return null
        val source = aliases[ref.alias] ?: return null
        val col = source.state.columns.firstOrNull { it.name == ref.column } ?: return null
        if (DatasetValueTypes.isJson(col.type)) return null
        return clickHouseTypeOf(source.state, ref).takeIf(DatasetValueTypes::isNumericType)
    }

    /**
     * Reports clear binder errors when a typed numeric JSON path is compared with non-numeric text (such as `''`) or
     * passed to `nullIf(num, '...')`, instead of letting ClickHouse fail at view-describe time.
     */
    @Suppress("CyclomaticComplexMethod")
    fun checkTypeMismatches(
        expression: DatasetExpression,
        what: String,
        typedNumericOf: (DatasetExpression.Ref) -> String?,
        problems: MutableList<String>,
    ) {
        fun checkComparison(left: DatasetExpression, right: DatasetExpression) {
            val ref = left as? DatasetExpression.Ref ?: return
            val literal = right as? DatasetExpression.Literal ?: return
            if (literal.kind != DatasetExpression.Literal.Kind.STRING) return
            val type = typedNumericOf(ref) ?: return
            if (literal.text.toBigDecimalOrNull() == null) {
                problems += "$what compares numeric path $ref ($type) with non-numeric text '${literal.text}'. " +
                    "Compare with a numeric value or check IS NULL (for fixed-scale decimals, use toDecimal64($ref, 2))."
            }
        }
        when (expression) {
            is DatasetExpression.Binary -> {
                if (expression.operator in COMPARISONS && expression.asIsNull() == null) {
                    checkComparison(expression.left, expression.right)
                    checkComparison(expression.right, expression.left)
                }
                checkTypeMismatches(expression.left, what, typedNumericOf, problems)
                checkTypeMismatches(expression.right, what, typedNumericOf, problems)
            }

            is DatasetExpression.In -> {
                expression.values.forEach { checkComparison(expression.operand, it) }
                checkTypeMismatches(expression.operand, what, typedNumericOf, problems)
                expression.values.forEach { checkTypeMismatches(it, what, typedNumericOf, problems) }
            }

            is DatasetExpression.Between -> {
                checkComparison(expression.operand, expression.lower)
                checkComparison(expression.operand, expression.upper)
                checkTypeMismatches(expression.operand, what, typedNumericOf, problems)
                checkTypeMismatches(expression.lower, what, typedNumericOf, problems)
                checkTypeMismatches(expression.upper, what, typedNumericOf, problems)
            }

            is DatasetExpression.Call -> {
                if (expression.function == "nullIf" && expression.arguments.size == 2) {
                    val ref = expression.arguments[0] as? DatasetExpression.Ref
                    val literal = expression.arguments[1] as? DatasetExpression.Literal
                    if (ref != null && literal != null && literal.kind == DatasetExpression.Literal.Kind.STRING) {
                        val type = typedNumericOf(ref)
                        if (type != null) {
                            problems += "$what calls nullIf($ref, '${literal.text}') on numeric path $ref ($type): " +
                                "missing JSON numbers already read as NULL. Remove nullIf or compare with a numeric " +
                                "value (for fixed-scale decimals, use toDecimal64($ref, 2))."
                        }
                    }
                }
                expression.arguments.forEach { checkTypeMismatches(it, what, typedNumericOf, problems) }
            }

            is DatasetExpression.Unary -> checkTypeMismatches(expression.operand, what, typedNumericOf, problems)
            is DatasetExpression.IsNull -> checkTypeMismatches(expression.operand, what, typedNumericOf, problems)
            is DatasetExpression.Ref, is DatasetExpression.Literal -> Unit
        }
    }

    /**
     * Checks pairwise `parentAlias` ancestry across all [unnests]: any pair that is neither ancestor/descendant nor
     * linked (with at least one endpoint at the unnest itself or its descendant, treating joined sources as virtual
     * parents when a join's left key is an unnest) would multiply into a Cartesian product and is refused.
     */
    fun checkUnnestCartesian(
        unnests: List<BoundUnnest>,
        joins: List<BoundJoin>,
        filters: List<DatasetExpression>,
        whatPrefix: String,
        problems: MutableList<String>,
    ) {
        if (unnests.size < 2) return
        val byAlias = unnests.associateBy { it.alias }
        val joinedSources = joins.mapTo(HashSet()) { it.source.alias }
        val linked = buildLinkGraph(byAlias, joins, filters)
        for (i in unnests.indices) {
            for (j in i + 1 until unnests.size) {
                val a = unnests[i]
                val b = unnests[j]
                if (!isAncestor(a.alias, b.alias, byAlias) &&
                    !isAncestor(b.alias, a.alias, byAlias) &&
                    !linkedUnnests(a.alias, b.alias, byAlias, joinedSources, linked)
                ) {
                    problems += "${whatPrefix}unnests ${a.alias} and ${b.alias} are unrelated arrays and would form " +
                        "a Cartesian product; link them with a join key or top-level equality filter, or move one " +
                        "into a rollup."
                }
            }
        }
    }

    private fun buildLinkGraph(
        byAlias: Map<String, BoundUnnest>,
        joins: List<BoundJoin>,
        filters: List<DatasetExpression>,
    ): Map<String, Set<String>> {
        val linked = HashMap<String, MutableSet<String>>()
        fun link(a: String, b: String) {
            if (a != b && a in byAlias && b in byAlias) {
                linked.getOrPut(a) { HashSet() }.add(b)
                linked.getOrPut(b) { HashSet() }.add(a)
            }
        }
        joins.forEach { join ->
            join.on.forEach { (left, right) ->
                if (left.alias in byAlias && right.alias in byAlias) {
                    link(left.alias, right.alias)
                } else if (left.alias in byAlias && right.alias == join.source.alias) {
                    // Virtual parent link: left unnest constrains the joined source (and thus unnests under it),
                    // without allowing traversal out of the virtual source node to unrelated left unnests.
                    linked.getOrPut(left.alias) { HashSet() }.add(right.alias)
                }
            }
        }
        topLevelAndEqualities(filters).forEach { (left, right) ->
            val leftAliases = left.refs().map { it.alias }.filter { it in byAlias }.distinct()
            val rightAliases = right.refs().map { it.alias }.filter { it in byAlias }.distinct()
            if (leftAliases.size == 1 && rightAliases.size == 1) {
                link(leftAliases.single(), rightAliases.single())
            }
        }
        return linked
    }

    private fun isAncestor(candidate: String, alias: String, byAlias: Map<String, BoundUnnest>): Boolean {
        var current = byAlias[alias]?.parentAlias
        while (current != null) {
            if (current == candidate) return true
            current = byAlias[current]?.parentAlias
        }
        return false
    }

    private fun ancestorsOrSelf(
        alias: String,
        byAlias: Map<String, BoundUnnest>,
        joinedSources: Set<String>,
    ): Set<String> {
        val result = LinkedHashSet<String>()
        var current: String? = alias
        while (current != null && current in byAlias) {
            result.add(current)
            current = byAlias[current]?.parentAlias
        }
        if (current != null && current in joinedSources) {
            result.add(current)
        }
        return result
    }

    private fun descendants(alias: String, byAlias: Map<String, BoundUnnest>): Set<String> {
        val result = LinkedHashSet<String>()
        val queue = ArrayDeque(listOf(alias))
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            byAlias.values.filter { it.parentAlias == current }.forEach { child ->
                if (result.add(child.alias)) queue.addLast(child.alias)
            }
        }
        return result
    }

    private fun linkedUnnests(
        a: String,
        b: String,
        byAlias: Map<String, BoundUnnest>,
        joinedSources: Set<String>,
        linked: Map<String, Set<String>>,
    ): Boolean = linked.isNotEmpty() && (
        reach(a, b, byAlias, joinedSources, linked) || reach(b, a, byAlias, joinedSources, linked)
        )

    private fun reach(
        from: String,
        to: String,
        byAlias: Map<String, BoundUnnest>,
        joinedSources: Set<String>,
        linked: Map<String, Set<String>>,
    ): Boolean {
        val fromAncestors = ancestorsOrSelf(from, byAlias, joinedSources)
        val toAncestors = ancestorsOrSelf(to, byAlias, joinedSources)
        // Require the starting endpoint to be `from` itself or its descendant (never a strict ancestor),
        // preventing parent-only links (p.id = q.id) from clearing unlinked child arrays (p.items[] x q.costs[]).
        val starts = (setOf(from) + descendants(from, byAlias)) - toAncestors
        val targets = (toAncestors + descendants(to, byAlias)) - fromAncestors
        val visited = HashSet<String>()
        val queue = ArrayDeque<String>()
        starts.forEach { start ->
            linked[start].orEmpty().forEach { neighbor ->
                if (visited.add(neighbor)) queue.addLast(neighbor)
            }
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (current in targets) return true
            if (current in byAlias) {
                linked[current].orEmpty().forEach { neighbor ->
                    if (visited.add(neighbor)) queue.addLast(neighbor)
                }
            }
        }
        return false
    }

    private fun topLevelAndEqualities(filters: List<DatasetExpression>): List<Pair<DatasetExpression, DatasetExpression>> {
        val pairs = mutableListOf<Pair<DatasetExpression, DatasetExpression>>()
        fun visit(expr: DatasetExpression) {
            if (expr is DatasetExpression.Binary) {
                when (expr.operator) {
                    "AND" -> {
                        visit(expr.left)
                        visit(expr.right)
                    }
                    "=" -> if (expr.asIsNull() == null) pairs += expr.left to expr.right
                }
            }
        }
        filters.forEach(::visit)
        return pairs
    }
}
