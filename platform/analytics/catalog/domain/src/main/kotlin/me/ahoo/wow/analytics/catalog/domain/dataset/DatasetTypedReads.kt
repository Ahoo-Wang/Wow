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

import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.domain.source.SourceState

/** Collects typed JSON text sub-paths and JSON array length paths read by a dataset for `DatasetArtifact.sourceColumns`. */
internal object DatasetTypedReads {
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
                resolved.origins.forEach { origin -> record(origin.source, origin.ref, result) }
            }
        }
        recordLengthArrays(outerExpressions, scope, result)
        dataset.rollups.forEach { rollup ->
            rollup.allRefs().forEach { expanded -> record(rollup.source, expanded, result) }
            recordLengthArrays(
                rollup.metrics.mapNotNull { it.expression } + rollup.filters,
                rollup.innerScope,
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

    private fun record(source: BoundSource, canonicalRef: DatasetExpression.Ref, result: MutableSet<SourceColumn>) {
        if (canonicalRef.path.isEmpty()) return
        val col = source.state.columns.firstOrNull { it.name == canonicalRef.column } ?: return
        if (DatasetValueTypes.isJson(col.type)) return
        val chType = DatasetPathTypes.clickHouseTypeOf(source.state, canonicalRef)
        if (chType != DatasetPathTypes.CH_STRING) {
            val path = (listOf(canonicalRef.column) + canonicalRef.path).joinToString(".")
            result += SourceColumn("${source.id}/$path", chType)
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
}
