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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.domain.source.SourceState

/** Collects typed JSON text sub-paths and JSON array length paths read by a dataset for `DatasetArtifact.sourceColumns`. */
internal object DatasetTypedReads {
    private data class UnnestPath(val rootAlias: String, val column: String, val path: List<String>) {
        fun expand(ref: DatasetExpression.Ref): DatasetExpression.Ref =
            DatasetExpression.Ref(rootAlias, column, path + ref.column + ref.path)
    }

    /**
     * Records every typed (non-`String`) JSON text sub-path and `length(array)` path read by [dataset] as
     * `<sourceId>/<column>.<path>` -> effective ClickHouse type for `DatasetArtifact.sourceColumns` and
     * [DatasetExposure.retyped].
     */
    fun of(dataset: BoundDataset): List<SourceColumn> {
        val result = LinkedHashSet<SourceColumn>()
        val scope = dataset.scope
        val outerExpressions = dataset.columns.map { it.expression } + dataset.filters
        val outerRefs = outerExpressions.flatMap { it.refs() } +
            dataset.joins.flatMap { join -> join.on.flatMap { listOf(it.first, it.second) } }
        outerRefs.forEach { ref ->
            val resolved = scope[ref]
            if (resolved.relation !is Relation.Totals) {
                resolved.origins.forEach { origin -> record(origin.source.id, origin.source.state, origin.ref, result) }
            }
        }
        recordLengthArrays(outerExpressions, scope, result)
        dataset.rollups.forEach { rollup ->
            rollup.allRefs().forEach { expanded -> record(rollup.source.id, rollup.source.state, expanded, result) }
            recordLengthArrays(
                rollup.metrics.mapNotNull { it.expression } + rollup.filters,
                rollup.innerScope,
                result,
            )
        }
        return result.toList()
    }

    /**
     * Records every typed (non-`String`) JSON text sub-path and `length(array)` path read by [definition] across
     * every source with a non-null [SourceState] in [sources] (including sources currently under review), covering
     * columns, filters, join keys, unnests, and rollups for partial-compile [DatasetExposure.retyped].
     */
    fun of(definition: DatasetDefinition, sources: Map<String, SourceState?>): List<SourceColumn> {
        val result = LinkedHashSet<SourceColumn>()
        val rollupAliases = definition.rollups.mapTo(HashSet()) { it.alias }
        val sourceByAlias = LinkedHashMap<String, Pair<String, SourceState>>()
        definition.sources.forEach { src ->
            sources[src.sourceId]?.let { state -> sourceByAlias.putIfAbsent(src.alias, src.sourceId to state) }
        }
        val topUnnests = buildUnnests(definition.unnests, rollupAliases)
        val outerExpressions = buildList {
            definition.columns.forEach { col ->
                col.from?.let(::parsed)?.let(::add)
                col.expression?.let(::parsed)?.let(::add)
            }
            definition.filters.mapNotNullTo(this, ::parsed)
        }
        val outerRefs = outerExpressions.flatMap { it.refs() } +
            definition.joins.flatMap { join -> join.on.flatMap { listOfNotNull(parsed(it.left), parsed(it.right)) } }
                .flatMap { it.refs() }
        outerRefs.forEach { ref ->
            if (ref.alias !in rollupAliases) {
                val expanded = topUnnests[ref.alias]?.expand(ref) ?: ref
                sourceByAlias[expanded.alias]?.let { (id, state) -> record(id, state, expanded, result) }
            }
        }
        recordRawLengthArrays(outerExpressions, topUnnests, rollupAliases, sourceByAlias, result)
        definition.rollups.forEach { rollup ->
            val state = sources[rollup.sourceId] ?: return@forEach
            val innerUnnests = buildUnnests(rollup.unnests, emptySet())
            val innerExprs = rollup.metrics.mapNotNull { it.expression?.let(::parsed) } +
                rollup.filters.mapNotNull(::parsed)
            val innerRefs = rollup.groupBy.mapNotNull { parsed(it.from) }.flatMap { it.refs() } +
                rollup.metrics.mapNotNull { it.from?.let(::parsed) }.flatMap { it.refs() } +
                innerExprs.flatMap { it.refs() }
            innerRefs.forEach { ref ->
                val expanded = innerUnnests[ref.alias]?.expand(ref) ?: ref
                if (expanded.alias == rollup.alias) record(rollup.sourceId, state, expanded, result)
            }
            recordRawLengthArrays(
                innerExprs,
                innerUnnests,
                emptySet(),
                mapOf(rollup.alias to (rollup.sourceId to state)),
                result,
            )
        }
        return result.toList()
    }

    /**
     * Every declared JSON sub-path on [state] with its effective ClickHouse type (`String` included), used on
     * [DatasetCompilation.Invalid] so disappeared paths are distinguished from paths still declared as `String` and
     * explicit text paths beside typed `{key}` wildcards keep their exact `String` type.
     */
    fun allDeclaredPathColumnsOf(id: String, state: SourceState?): List<SourceColumn> {
        if (state == null) return emptyList()
        val byPath = LinkedHashMap<String, String>()
        state.pathTypes.forEach { entry ->
            byPath[entry.path] = if (entry.kind == SourcePathType.ARRAY) {
                DatasetPathTypes.CH_ARRAY
            } else {
                DatasetPathTypes.clickHouseTypeOf(entry)
            }
        }
        state.declaredPaths.forEach { path ->
            byPath.putIfAbsent(path, DatasetPathTypes.CH_STRING)
        }
        return byPath.map { (path, chType) -> SourceColumn("$id/$path", chType) }
    }

    private fun buildUnnests(unnests: List<DatasetUnnest>, skipAliases: Set<String>): Map<String, UnnestPath> {
        val map = LinkedHashMap<String, UnnestPath>()
        unnests.forEach { unnest ->
            val expr = parsed(unnest.from) as? DatasetExpression.Ref ?: return@forEach
            if (expr.alias in skipAliases) return@forEach
            val expanded = map[expr.alias]?.expand(expr) ?: expr
            map.putIfAbsent(unnest.alias, UnnestPath(expanded.alias, expanded.column, expanded.path))
        }
        return map
    }

    private fun record(
        sourceId: String,
        state: SourceState,
        canonicalRef: DatasetExpression.Ref,
        result: MutableSet<SourceColumn>,
    ) {
        if (canonicalRef.path.isEmpty()) return
        val col = state.columns.firstOrNull { it.name == canonicalRef.column } ?: return
        if (DatasetValueTypes.isJson(col.type)) return
        val chType = DatasetPathTypes.clickHouseTypeOf(state, canonicalRef)
        if (chType != DatasetPathTypes.CH_STRING) {
            val path = (listOf(canonicalRef.column) + canonicalRef.path).joinToString(".")
            result += SourceColumn("$sourceId/$path", chType)
        }
    }

    private fun recordLengthArrays(
        expressions: List<DatasetExpression>,
        scope: RelationScope,
        result: MutableSet<SourceColumn>,
    ) {
        expressions.flatMap { it.calls() }.forEach { call ->
            if (DatasetJsonExtraction.jsonLengthSql(call, scope) != null) {
                val ref = call.arguments[0] as DatasetExpression.Ref
                val origin = scope[ref].origins.single()
                val path = (listOf(origin.ref.column) + origin.ref.path).joinToString(".")
                result += SourceColumn("${origin.source.id}/$path", DatasetPathTypes.CH_ARRAY)
            }
        }
    }

    private fun recordRawLengthArrays(
        expressions: List<DatasetExpression>,
        unnests: Map<String, UnnestPath>,
        skipAliases: Set<String>,
        sourceByAlias: Map<String, Pair<String, SourceState>>,
        result: MutableSet<SourceColumn>,
    ) {
        expressions.flatMap { it.calls() }.forEach { call ->
            if (call.function != "length" || call.arguments.size != 1) return@forEach
            val ref = call.arguments[0] as? DatasetExpression.Ref ?: return@forEach
            if (ref.alias in skipAliases) return@forEach
            val unnest = unnests[ref.alias]
            val expanded = unnest?.expand(ref) ?: ref
            if (expanded.path.isEmpty()) return@forEach
            val (sourceId, state) = sourceByAlias[expanded.alias] ?: return@forEach
            val col = state.columns.firstOrNull { it.name == expanded.column } ?: return@forEach
            if (unnest == null && DatasetValueTypes.isJson(col.type)) return@forEach
            val entry = DatasetPathTypes.lookup(state, expanded) ?: return@forEach
            if (entry.kind == SourcePathType.ARRAY) {
                val path = (listOf(expanded.column) + expanded.path).joinToString(".")
                result += SourceColumn("$sourceId/$path", DatasetPathTypes.CH_ARRAY)
            }
        }
    }

    private fun parsed(text: String): DatasetExpression? = try {
        DatasetExpression.parse(text)
    } catch (_: DatasetExpressionException) {
        null
    }
}
