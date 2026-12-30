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

/**
 * Typed JSON extraction SQL rendering and join-key empty-string guards (`nullIf(..., '')`) over a [RelationScope].
 */
internal object DatasetJsonExtraction {
    /**
     * Container SQL for an unnest alias: `` `<alias>` `` where the same `SELECT` expands it, else the
     * `` `root`.`__unnest_<alias>` `` a subquery of its source projects. A `LEFT JOIN` without a match leaves that one
     * `NULL`: read as `''` for an unnest that keeps empty arrays, the value and the type a `LEFT ARRAY JOIN` after the
     * join gives it, and as it is for one the join keys on.
     */
    fun unnestContainer(unnest: BoundUnnest, scope: RelationScope): String {
        val step = scope.expandedStep(unnest.alias) ?: return DatasetCompiler.quote(unnest.alias)
        val projected = "${DatasetCompiler.quote(
            unnest.rootSourceAlias
        )}.${DatasetCompiler.quote(unnest.projectedName)}"
        return if (step.keepsEmpty && scope.isLeftJoined(unnest.rootSourceAlias)) "ifNull($projected, '')" else projected
    }

    /**
     * The type [extract] reads a join key's text at: `''` where the JSON has none, which `nullIf(…, '')` around it makes
     * `NULL`. A value itself is read as [DatasetPathTypes.CH_STRING], `NULL` there already.
     */
    private const val JOIN_TEXT = "String"

    /** Renders a ClickHouse extraction expression for JSON keys [keys] inside [containerSql] at [effectiveType]. */
    fun extract(containerSql: String, keys: List<String>, effectiveType: String): String {
        val keyArgs = keys.joinToString(", ") { DatasetCompiler.literal(it) }
        return when (effectiveType) {
            DatasetPathTypes.CH_INT64 -> "JSONExtract($containerSql, $keyArgs, 'Nullable(Int64)')"
            DatasetPathTypes.CH_INT256 -> "toInt256OrNull(JSONExtractString($containerSql, $keyArgs))"
            DatasetPathTypes.CH_DECIMAL -> "toDecimal256OrNull(JSONExtractString($containerSql, $keyArgs), 38)"
            DatasetPathTypes.CH_FLOAT64 -> "JSONExtract($containerSql, $keyArgs, 'Nullable(Float64)')"
            DatasetPathTypes.CH_BOOL -> "JSONExtract($containerSql, $keyArgs, 'Nullable(Bool)')"
            DatasetPathTypes.CH_STRING -> "JSONExtract($containerSql, $keyArgs, 'Nullable(String)')"
            else -> "JSONExtractString($containerSql, $keyArgs)"
        }
    }

    /** Renders [ref] in [scope], forcing `JSONExtractString` text extraction when [forceText] is true. */
    fun refSql(ref: DatasetExpression.Ref, scope: RelationScope, forceText: Boolean = false): String {
        val mode = if (forceText) ExtractionMode.TEXT else ExtractionMode.VALUE
        scope.extractedColumn(ref, mode)?.let { return extractedSql(it, scope) }
        val rel = checkNotNull(scope.relationOf(ref.alias))
        if (rel is Relation.Elements) {
            val container = unnestContainer(rel.unnest, scope)
            val keys = listOf(ref.column) + ref.path
            val effectiveType = if (forceText) JOIN_TEXT else scope[ref].type
            return extract(container, keys, effectiveType)
        }
        val base = "${DatasetCompiler.quote(ref.alias)}.${DatasetCompiler.quote(ref.column)}"
        if (ref.path.isEmpty()) return base
        val columnType = scope.physicalType(rel.source, ref.column)
        if (DatasetValueTypes.isJson(columnType)) {
            return (listOf(base) + ref.path.map(DatasetCompiler::quote)).joinToString(".")
        }
        val effectiveType = if (forceText) JOIN_TEXT else scope[ref].type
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
        scope.extractedColumn(ref, ExtractionMode.LENGTH)?.let { return extractedSql(it, scope) }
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
     * Whether the `JSONLength` that [jsonLengthSql] renders [call] as has a type that holds no null: it holds one only
     * where its container's type does, whatever the path. Null when [call] is no length of a JSON array.
     */
    fun jsonLengthNeverNull(call: DatasetExpression.Call, scope: RelationScope): Boolean? {
        if (jsonLengthSql(call, scope) == null) return null
        val ref = call.arguments[0] as DatasetExpression.Ref
        val rel = checkNotNull(scope.relationOf(ref.alias))
        val leftJoined = scope.isLeftJoined(rel.source.alias)
        return if (rel is Relation.Elements) {
            // An element is a text; one a subquery projects is read by an `ifNull` where its unnest keeps empty arrays.
            val step = scope.expandedStep(ref.alias)
            !leftJoined || step == null || step.keepsEmpty
        } else {
            !leftJoined && !DatasetValueTypes.isNullableType(scope.physicalType(rel.source, ref.column))
        }
    }

    /**
     * Reads an extracted leaf column from an expanded source's subquery, preserving exact `LEFT JOIN` defaults for the
     * outputs of `LEFT ARRAY JOIN` (`keepsEmpty`) unnests that are not nullable: a join key's text and an array's length.
     * A value is `NULL` there, as one its element does not have.
     */
    private fun extractedSql(extraction: ProjectedExtraction, scope: RelationScope): String {
        val projected =
            "${DatasetCompiler.quote(extraction.rootSourceAlias)}.${DatasetCompiler.quote(extraction.columnName)}"
        if (!extraction.keepsEmpty || !scope.isLeftJoined(extraction.rootSourceAlias)) return projected
        return when (extraction.key.mode) {
            ExtractionMode.LENGTH -> "ifNull($projected, toUInt64(0))"
            ExtractionMode.TEXT -> "ifNull($projected, '')"
            ExtractionMode.VALUE -> projected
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
}
