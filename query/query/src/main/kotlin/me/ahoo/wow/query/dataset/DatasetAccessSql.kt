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

package me.ahoo.wow.query.dataset

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.query.schema.QueryViolation

/**
 * SQL dialect tokens shared by dataset access plan compilers (PostgreSQL and ClickHouse).
 */
@InternalWowApi
class SqlAccessDialect(
    val trueLiteral: String,
    val falseLiteral: String,
    val notEmptyOperator: String,
    private val isNullExpr: (String) -> String,
    private val isNotNullExpr: (String) -> String,
) {
    fun isNull(quotedColumn: String): String = isNullExpr(quotedColumn)

    fun isNotNull(quotedColumn: String): String = isNotNullExpr(quotedColumn)

    fun notEmpty(quotedColumn: String): String = "$quotedColumn $notEmptyOperator ''"

    @InternalWowApi
    companion object {
        val POSTGRES: SqlAccessDialect = SqlAccessDialect(
            trueLiteral = "TRUE",
            falseLiteral = "FALSE",
            notEmptyOperator = "<>",
            isNullExpr = { "$it IS NULL" },
            isNotNullExpr = { "$it IS NOT NULL" },
        )

        val CLICKHOUSE: SqlAccessDialect = SqlAccessDialect(
            trueLiteral = "1",
            falseLiteral = "0",
            notEmptyOperator = "!=",
            isNullExpr = { "isNull($it)" },
            isNotNullExpr = { "isNotNull($it)" },
        )
    }
}

/**
 * Shared SQL access-plan helpers for backends compiling wide-table datasets with inlined hidden `__access_*` columns.
 */
@InternalWowApi
object DatasetAccessSql {
    /** Whether [source] masks right-side columns instead of filtering rows. */
    fun isMaskSource(source: QueryDatasetAccessSource): Boolean =
        source.role == DatasetAccessSourceRole.LEFT && source.mode == DatasetJoinAccessMode.MASK_COLUMNS

    /**
     * Separates per-alias synthetic `@access.<alias>` predicates from [filter], returning the extracted predicates by
     * alias and the remaining caller filter.
     */
    fun extractSourceRestrictions(
        filter: FilterExpression,
    ): Pair<Map<String, FilterExpression>, FilterExpression> {
        val byAlias = linkedMapOf<String, FilterExpression>()
        fun extract(node: FilterExpression): FilterExpression = when (node) {
            is ElementMatchFilter -> {
                val pair = DatasetAccess.sourcePredicateOf(node)
                if (pair != null) {
                    val existing = byAlias[pair.first]
                    byAlias[pair.first] = if (existing == null) {
                        pair.second
                    } else {
                        AndFilter(listOf(existing, pair.second))
                    }
                    MatchAllFilter
                } else {
                    node
                }
            }
            is AndFilter -> {
                val kept = node.operands.map(::extract).filter { it !== MatchAllFilter }
                when (kept.size) {
                    0 -> MatchAllFilter
                    1 -> kept.single()
                    else -> AndFilter(kept)
                }
            }
            else -> node
        }
        val remaining = extract(filter)
        return byAlias to remaining
    }

    /** Combines SQL boolean predicates with `AND`, short-circuiting on [SqlAccessDialect.falseLiteral]. */
    fun combineAnd(parts: List<String>, dialect: SqlAccessDialect): String {
        if (parts.any { it == dialect.falseLiteral }) return dialect.falseLiteral
        val meaningful = parts.filter { it != dialect.trueLiteral }
        return when (meaningful.size) {
            0 -> dialect.trueLiteral
            1 -> meaningful.single()
            else -> meaningful.joinToString(" AND ", "(", ")")
        }
    }

    /** SQL predicate asserting that an inlined raw access column is present and non-empty. */
    fun presenceOf(rawNullable: Boolean, quotedRaw: String, dialect: SqlAccessDialect): String =
        if (rawNullable) {
            "${dialect.isNotNull(quotedRaw)} AND ${dialect.notEmpty(quotedRaw)}"
        } else {
            dialect.notEmpty(quotedRaw)
        }

    /**
     * SQL guard expression for a `LEFT + MASK_COLUMNS` source, or `null` when [grant] allows all rows without masking.
     */
    fun maskGuardOf(
        grant: SourceGrant,
        rawNullable: Boolean,
        quotedRaw: String,
        compiledPredicate: String?,
        dialect: SqlAccessDialect,
    ): String? = when (grant) {
        SourceGrant.Trusted -> null
        SourceGrant.Denied -> dialect.falseLiteral
        is SourceGrant.Restricted -> "(${presenceOf(rawNullable, quotedRaw, dialect)} AND ($compiledPredicate))"
    }

    /** SQL row-filtering condition for a non-masking governed source under [grant]. */
    fun rowConditionOf(
        source: QueryDatasetAccessSource,
        grant: SourceGrant,
        rawNullable: Boolean,
        quotedRaw: String,
        compiledPredicate: String?,
        dialect: SqlAccessDialect,
    ): String {
        if (source.role == DatasetAccessSourceRole.LEFT && source.allowUnmatched) {
            return when (grant) {
                SourceGrant.Trusted -> dialect.trueLiteral
                SourceGrant.Denied -> dialect.isNull(quotedRaw)
                is SourceGrant.Restricted ->
                    "(${dialect.isNull(quotedRaw)} OR (${dialect.notEmpty(quotedRaw)} AND ($compiledPredicate)))"
            }
        }
        return when (grant) {
            SourceGrant.Trusted -> if (source.role == DatasetAccessSourceRole.LEFT) {
                dialect.isNotNull(quotedRaw)
            } else {
                dialect.trueLiteral
            }
            SourceGrant.Denied -> dialect.falseLiteral
            is SourceGrant.Restricted -> "(${presenceOf(rawNullable, quotedRaw, dialect)} AND ($compiledPredicate))"
        }
    }

    /** Builds the client-visible rejection thrown when a compiled dataset view lacks a declared hidden access column. */
    fun missingAccessColumn(qualifiedTableName: String, alias: String, name: String): RuntimeException =
        QueryViolation.StorageUnsupported(
            "the hidden access column [$name] for alias [$alias], which $qualifiedTableName lacks",
        ).rejection()
}
