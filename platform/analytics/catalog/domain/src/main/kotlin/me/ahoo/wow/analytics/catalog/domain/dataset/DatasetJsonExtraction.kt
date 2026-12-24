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

/**
 * Typed JSON extraction SQL rendering, join-key empty-string guards (`nullIf(..., '')`), and typed JSON sub-path
 * column recording for [DatasetCompiler].
 */
internal object DatasetJsonExtraction {
    /** Container SQL for an unnest alias: `` `root`.`__unnest_<alias>` `` when pre-unnested, else `` `<alias>` ``. */
    fun unnestContainer(unnest: BoundUnnest, dataset: BoundDataset): String =
        if (unnest.alias in dataset.preUnnestedAliases) {
            "${DatasetCompiler.quote(unnest.rootSourceAlias)}." +
                DatasetCompiler.quote("${DatasetBinder.HIDDEN_UNNEST_PREFIX}${unnest.alias}")
        } else {
            DatasetCompiler.quote(unnest.alias)
        }

    /** Renders a ClickHouse extraction expression for JSON keys [keys] inside [containerSql] at [effectiveType]. */
    fun extract(containerSql: String, keys: List<String>, effectiveType: String): String {
        val keyArgs = keys.joinToString(", ") { DatasetCompiler.literal(it) }
        return when (effectiveType) {
            DatasetPathTypes.CH_INT64 -> "JSONExtract($containerSql, $keyArgs, 'Nullable(Int64)')"
            DatasetPathTypes.CH_INT256 -> "toInt256OrNull(JSONExtractString($containerSql, $keyArgs))"
            DatasetPathTypes.CH_DECIMAL -> "toDecimal256OrNull(JSONExtractString($containerSql, $keyArgs), 38)"
            DatasetPathTypes.CH_FLOAT64 -> "JSONExtract($containerSql, $keyArgs, 'Nullable(Float64)')"
            DatasetPathTypes.CH_BOOL -> "JSONExtract($containerSql, $keyArgs, 'Nullable(Bool)')"
            else -> "JSONExtractString($containerSql, $keyArgs)"
        }
    }

    /** Renders [ref] in [dataset], forcing `JSONExtractString` text extraction when [forceText] is true. */
    fun refSql(ref: DatasetExpression.Ref, dataset: BoundDataset, forceText: Boolean = false): String {
        val unnest = dataset.unnestsByAlias[ref.alias]
        if (unnest != null) {
            val container = unnestContainer(unnest, dataset)
            val keys = listOf(ref.column) + ref.path
            val effectiveType = if (forceText) DatasetPathTypes.CH_STRING else DatasetValueTypes.typeOf(ref, dataset)
            return extract(container, keys, effectiveType)
        }
        val base = "${DatasetCompiler.quote(ref.alias)}.${DatasetCompiler.quote(ref.column)}"
        if (ref.path.isEmpty()) return base
        val columnType = DatasetValueTypes.of(ref.alias, ref.column, dataset)
        if (DatasetValueTypes.isJson(columnType)) {
            return (listOf(base) + ref.path.map(DatasetCompiler::quote)).joinToString(".")
        }
        val effectiveType = if (forceText) DatasetPathTypes.CH_STRING else DatasetValueTypes.typeOf(ref, dataset)
        return extract(base, ref.path, effectiveType)
    }

    /**
     * If [call] is `length(ref)` and `ref` points to a declared JSON array (`path_types` `kind == "array"`) inside a
     * JSON text column or unnest element, renders `JSONLength(<container>, <keys...>)` so `length(o.state.items)`
     * returns the JSON array element count rather than raw string length; returns null otherwise.
     */
    fun jsonLengthSql(call: DatasetExpression.Call, dataset: BoundDataset): String? {
        if (call.function != "length" || call.arguments.size != 1) return null
        val ref = call.arguments[0] as? DatasetExpression.Ref ?: return null
        val unnest = dataset.unnestsByAlias[ref.alias]
        if (unnest != null) {
            val source = dataset.sources.first { it.alias == unnest.rootSourceAlias }
            val entry = DatasetPathTypes.lookup(source.state, unnest.expand(ref)) ?: return null
            if (entry.kind != SourcePathType.ARRAY) return null
            val keys = (listOf(ref.column) + ref.path).joinToString(", ") { DatasetCompiler.literal(it) }
            return "JSONLength(${unnestContainer(unnest, dataset)}, $keys)"
        }
        if (ref.path.isEmpty() || ref.alias in dataset.rollupsByAlias) return null
        val colType = DatasetValueTypes.of(ref.alias, ref.column, dataset)
        if (DatasetValueTypes.isJson(colType)) return null
        val source = dataset.sources.first { it.alias == ref.alias }
        val entry = DatasetPathTypes.lookup(source.state, ref) ?: return null
        if (entry.kind != SourcePathType.ARRAY) return null
        val base = "${DatasetCompiler.quote(ref.alias)}.${DatasetCompiler.quote(ref.column)}"
        val keys = ref.path.joinToString(", ") { DatasetCompiler.literal(it) }
        return "JSONLength($base, $keys)"
    }

    /**
     * Renders one join key comparison `left = right`:
     * - Uses typed extraction ONLY when both sides are integer;
     * - Otherwise keeps JSON text extraction and wraps any JSON-text-backed side (including rollup keys sourced from
     *   JSON text, converting non-text typed rollup keys via `toString(...)`) in `nullIf(..., '')` so missing JSON keys
     *   never false-match on `'' = ''`.
     */
    fun joinKeySql(left: DatasetExpression.Ref, right: DatasetExpression.Ref, dataset: BoundDataset): String {
        val bothInteger = DatasetValueTypes.isIntegerType(DatasetValueTypes.typeOf(left, dataset)) &&
            DatasetValueTypes.isIntegerType(DatasetValueTypes.typeOf(right, dataset))
        val leftSql = joinSideSql(left, dataset, bothInteger, rendersAsText(right, dataset, bothInteger))
        val rightSql = joinSideSql(right, dataset, bothInteger, rendersAsText(left, dataset, bothInteger))
        return "$leftSql = $rightSql"
    }

    private fun rendersAsText(ref: DatasetExpression.Ref, dataset: BoundDataset, bothInteger: Boolean): Boolean = when {
        bothInteger -> false
        ref.alias in dataset.rollupsByAlias -> DatasetValueTypes.isTextType(DatasetValueTypes.typeOf(ref, dataset))
        isJsonTextBacked(ref, dataset) -> true
        else -> DatasetValueTypes.isTextType(DatasetValueTypes.typeOf(ref, dataset))
    }

    private fun joinSideSql(
        ref: DatasetExpression.Ref,
        dataset: BoundDataset,
        bothInteger: Boolean,
        otherRendersAsText: Boolean,
    ): String {
        if (bothInteger) return refSql(ref, dataset, forceText = false)
        val rollup = dataset.rollupsByAlias[ref.alias]
        if (rollup != null) {
            val sql = refSql(ref, dataset, forceText = false)
            val keyRef = rollup.keyByName(ref.column)?.ref
            if (keyRef != null && isJsonTextBacked(keyRef, rollup.innerDataset())) {
                val keyType = DatasetValueTypes.typeOf(ref, dataset)
                return when {
                    DatasetValueTypes.isTextType(keyType) -> "nullIf($sql, '')"
                    otherRendersAsText -> "nullIf(toString($sql), '')"
                    else -> sql
                }
            }
            return sql
        }
        return if (isJsonTextBacked(ref, dataset)) {
            "nullIf(${refSql(ref, dataset, forceText = true)}, '')"
        } else {
            refSql(ref, dataset, forceText = false)
        }
    }

    /** Whether [ref] extracts its value from a JSON text (`String`) column or an unnested JSON element. */
    fun isJsonTextBacked(ref: DatasetExpression.Ref, dataset: BoundDataset): Boolean {
        if (ref.alias in dataset.unnestsByAlias) return true
        if (ref.path.isEmpty()) return false
        return !DatasetValueTypes.isJson(DatasetValueTypes.of(ref.alias, ref.column, dataset))
    }

    /**
     * Records every typed (non-`String`) JSON text sub-path read by [dataset] as `<sourceId>/<column>.<path>` ->
     * effective ClickHouse type for `DatasetArtifact.sourceColumns` and `DatasetExposure.retyped`.
     */
    fun typedSourceColumnsOf(dataset: BoundDataset): List<SourceColumn> {
        val sourcesByAlias = dataset.sources.associateBy { it.alias }
        val unnestsByAlias = dataset.unnestsByAlias
        val rollupsByAlias = dataset.rollupsByAlias
        val result = LinkedHashSet<SourceColumn>()

        fun record(source: BoundSource, canonicalRef: DatasetExpression.Ref) {
            if (canonicalRef.path.isEmpty()) return
            val col = source.state.columns.firstOrNull { it.name == canonicalRef.column } ?: return
            if (DatasetValueTypes.isJson(col.type)) return
            val chType = DatasetPathTypes.clickHouseTypeOf(source.state, canonicalRef)
            if (chType != DatasetPathTypes.CH_STRING) {
                val path = (listOf(canonicalRef.column) + canonicalRef.path).joinToString(".")
                result += SourceColumn("${source.id}/$path", chType)
            }
        }

        val outerExpressions = dataset.columns.map { it.expression } + dataset.filters
        val outerRefs = outerExpressions.flatMap { it.refs() } +
            dataset.joins.flatMap { join -> join.on.flatMap { listOf(it.first, it.second) } }
        outerRefs.forEach { ref ->
            val unnest = unnestsByAlias[ref.alias]
            when {
                unnest != null -> record(sourcesByAlias.getValue(unnest.rootSourceAlias), unnest.expand(ref))
                ref.alias in rollupsByAlias -> Unit
                else -> record(sourcesByAlias.getValue(ref.alias), ref)
            }
        }
        recordLengthArrays(outerExpressions, dataset, result)
        dataset.rollups.forEach { rollup ->
            rollup.allRefs().forEach { expanded -> record(rollup.source, expanded) }
            recordLengthArrays(
                rollup.metrics.mapNotNull { it.expression } + rollup.filters,
                rollup.innerDataset(),
                result,
            )
        }
        return result.toList()
    }

    private fun recordLengthArrays(
        expressions: List<DatasetExpression>,
        scope: BoundDataset,
        result: MutableSet<SourceColumn>,
    ) {
        expressions.flatMap { it.calls() }.forEach { call ->
            if (jsonLengthSql(call, scope) != null) {
                val ref = call.arguments[0] as DatasetExpression.Ref
                val unnest = scope.unnestsByAlias[ref.alias]
                val (source, canonical) = if (unnest != null) {
                    scope.sources.first { it.alias == unnest.rootSourceAlias } to unnest.expand(ref)
                } else {
                    scope.sources.first { it.alias == ref.alias } to ref
                }
                val path = (listOf(canonical.column) + canonical.path).joinToString(".")
                result += SourceColumn("${source.id}/$path", DatasetPathTypes.CH_ARRAY)
            }
        }
    }

    /** [ref]'s underlying values as the lineage names them: `<source id>/<column>[.<path>]`. */
    fun inputsOf(ref: DatasetExpression.Ref, dataset: BoundDataset): List<String> {
        val unnest = dataset.unnestsByAlias[ref.alias]
        if (unnest != null) {
            val expanded = unnest.expand(ref)
            val id = dataset.sources.first { it.alias == expanded.alias }.id
            return listOf("$id/${(listOf(expanded.column) + expanded.path).joinToString(".")}")
        }
        val rollup = dataset.rollupsByAlias[ref.alias]
        if (rollup != null) {
            rollup.keyByName(ref.column)?.let { key ->
                val u = key.expandedRef
                return listOf("${rollup.source.id}/${(listOf(u.column) + u.path).joinToString(".")}")
            }
            val metric = rollup.metricByName(ref.column)
            if (metric != null && metric.expandedRefs.isNotEmpty()) {
                return metric.expandedRefs.map { u ->
                    "${rollup.source.id}/${(listOf(u.column) + u.path).joinToString(".")}"
                }.distinct()
            }
            return listOf("${rollup.source.id}/*")
        }
        val id = dataset.sources.first { it.alias == ref.alias }.id
        return listOf("$id/${(listOf(ref.column) + ref.path).joinToString(".")}")
    }

    /**
     * Every declared JSON sub-path on [state] with its effective ClickHouse type (`String` included), used on
     * `DatasetCompilation.Invalid` so disappeared paths are distinguished from paths still declared as `String` and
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
}
