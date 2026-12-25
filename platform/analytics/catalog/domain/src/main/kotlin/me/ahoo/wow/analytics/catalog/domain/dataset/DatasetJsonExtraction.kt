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
 * Typed JSON extraction SQL rendering and join-key empty-string guards (`nullIf(..., '')`) over a [RelationScope].
 */
internal object DatasetJsonExtraction {
    /** Container SQL for an unnest alias: `` `root`.`__unnest_<alias>` `` when pre-unnested, else `` `<alias>` ``. */
    fun unnestContainer(unnest: BoundUnnest, scope: RelationScope): String =
        if (scope.isPreUnnested(unnest.alias)) {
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

    /** Renders [ref] in [scope], forcing `JSONExtractString` text extraction when [forceText] is true. */
    fun refSql(ref: DatasetExpression.Ref, scope: RelationScope, forceText: Boolean = false): String {
        val rel = checkNotNull(scope.relationOf(ref.alias))
        if (rel is Relation.Elements) {
            val container = unnestContainer(rel.unnest, scope)
            val keys = listOf(ref.column) + ref.path
            val effectiveType = if (forceText) DatasetPathTypes.CH_STRING else scope[ref].type
            return extract(container, keys, effectiveType)
        }
        val base = "${DatasetCompiler.quote(ref.alias)}.${DatasetCompiler.quote(ref.column)}"
        if (ref.path.isEmpty()) return base
        val columnType = scope.physicalType(rel.source, ref.column)
        if (DatasetValueTypes.isJson(columnType)) {
            return (listOf(base) + ref.path.map(DatasetCompiler::quote)).joinToString(".")
        }
        val effectiveType = if (forceText) DatasetPathTypes.CH_STRING else scope[ref].type
        return extract(base, ref.path, effectiveType)
    }

    /**
     * If [call] is `length(ref)` and `ref` points to a declared JSON array (`path_types` `kind == "array"`) inside a
     * JSON text column or unnest element, renders `JSONLength(<container>, <keys...>)` so `length(o.state.items)`
     * returns the JSON array element count rather than raw string length; returns null otherwise.
     */
    fun jsonLengthSql(call: DatasetExpression.Call, scope: RelationScope): String? {
        if (call.function != "length" || call.arguments.size != 1) return null
        val ref = call.arguments[0] as? DatasetExpression.Ref ?: return null
        val resolved = scope[ref]
        return when (val rel = resolved.relation) {
            is Relation.Elements -> {
                val entry = DatasetPathTypes.lookup(rel.source.state, resolved.origins.single().ref) ?: return null
                if (entry.kind != SourcePathType.ARRAY) return null
                val keys = (listOf(ref.column) + ref.path).joinToString(", ") { DatasetCompiler.literal(it) }
                "JSONLength(${unnestContainer(rel.unnest, scope)}, $keys)"
            }
            is Relation.Table -> {
                if (ref.path.isEmpty()) return null
                if (DatasetValueTypes.isJson(scope.physicalType(rel.source, ref.column))) return null
                val entry = DatasetPathTypes.lookup(rel.source.state, ref) ?: return null
                if (entry.kind != SourcePathType.ARRAY) return null
                val base = "${DatasetCompiler.quote(ref.alias)}.${DatasetCompiler.quote(ref.column)}"
                val keys = ref.path.joinToString(", ") { DatasetCompiler.literal(it) }
                "JSONLength($base, $keys)"
            }
            is Relation.Totals -> null
        }
    }

    /**
     * Renders one join key comparison `left = right`:
     * - Uses typed extraction ONLY when both sides are integer;
     * - Otherwise keeps JSON text extraction and wraps any JSON-text-backed side (including rollup keys sourced from
     *   JSON text, converting non-text typed rollup keys via `toString(...)`) in `nullIf(..., '')` so missing JSON keys
     *   never false-match on `'' = ''`.
     */
    fun joinKeySql(left: DatasetExpression.Ref, right: DatasetExpression.Ref, scope: RelationScope): String {
        val bothInteger = DatasetValueTypes.isIntegerType(scope[left].type) &&
            DatasetValueTypes.isIntegerType(scope[right].type)
        val leftSql = joinSideSql(left, scope, bothInteger, rendersAsText(right, scope, bothInteger))
        val rightSql = joinSideSql(right, scope, bothInteger, rendersAsText(left, scope, bothInteger))
        return "$leftSql = $rightSql"
    }

    private fun rendersAsText(ref: DatasetExpression.Ref, scope: RelationScope, bothInteger: Boolean): Boolean = when {
        bothInteger -> false
        scope[ref].relation is Relation.Totals -> DatasetValueTypes.isTextType(scope[ref].type)
        isJsonTextBacked(ref, scope) -> true
        else -> DatasetValueTypes.isTextType(scope[ref].type)
    }

    private fun joinSideSql(
        ref: DatasetExpression.Ref,
        scope: RelationScope,
        bothInteger: Boolean,
        otherRendersAsText: Boolean,
    ): String {
        if (bothInteger) return refSql(ref, scope, forceText = false)
        val resolved = scope[ref]
        val rel = resolved.relation
        if (rel is Relation.Totals) {
            val sql = refSql(ref, scope, forceText = false)
            val keyRef = rel.rollup.keyByName(ref.column)?.ref
            if (keyRef != null && isJsonTextBacked(keyRef, rel.rollup.innerScope)) {
                return when {
                    DatasetValueTypes.isTextType(resolved.type) -> "nullIf($sql, '')"
                    otherRendersAsText -> "nullIf(toString($sql), '')"
                    else -> sql
                }
            }
            return sql
        }
        return if (isJsonTextBacked(ref, scope)) {
            "nullIf(${refSql(ref, scope, forceText = true)}, '')"
        } else {
            refSql(ref, scope, forceText = false)
        }
    }

    /** Whether [ref] extracts its value from a JSON text (`String`) column or an unnested JSON element. */
    fun isJsonTextBacked(ref: DatasetExpression.Ref, scope: RelationScope): Boolean =
        when (val rel = scope.relationOf(ref.alias)) {
            is Relation.Elements -> true
            is Relation.Table -> ref.path.isNotEmpty() && !DatasetValueTypes.isJson(scope.physicalType(rel.source, ref.column))
            is Relation.Totals, null -> false
        }

    /** Delegates to [DatasetTypedReads.allDeclaredPathColumnsOf]. */
    fun allDeclaredPathColumnsOf(id: String, state: SourceState?): List<SourceColumn> =
        DatasetTypedReads.allDeclaredPathColumnsOf(id, state)
}
