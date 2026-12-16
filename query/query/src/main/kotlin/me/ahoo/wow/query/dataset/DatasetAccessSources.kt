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

import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * How a governed joined source's access policy composes with a wide-table dataset's rows.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@ExperimentalWowApi
enum class DatasetJoinAccessMode {
    /**
     * Default for `LEFT JOIN`: outer `WHERE` retains the left/subject policy so main-table metrics stay intact,
     * while columns sourced from or computed from this joined alias are masked to `NULL` for unauthorized rows.
     */
    MASK_COLUMNS,

    /**
     * Filters rows by the joined source's policy (`allowUnmatched = true` preserves unmatched left rows while dropping
     * matched unauthorized rows; `allowUnmatched = false` drops unmatched rows too).
     */
    RESTRICT,

    /**
     * Exempts row-level access policy on an approved reference dimension; only non-sensitive columns may be projected.
     */
    REFERENCE_ONLY,
}

/**
 * Role a governed aggregate source plays in a wide-table dataset.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@ExperimentalWowApi
enum class DatasetAccessSourceRole {
    /** Principal subject table of the dataset. */
    PRIMARY,

    /** Joined via `INNER JOIN`. */
    INNER,

    /** Joined via `LEFT JOIN`. */
    LEFT,
}

/**
 * Governed aggregate source participating in a wide-table dataset, carrying its join role, access mode, hidden
 * `__access_<a>_` column prefix and raw column name inlined in the compiled view, dependent exposed dataset columns,
 * and optional declarative Layer 1 [accessRule] IR for zero-RPC local evaluation.
 */
@ExperimentalWowApi
class QueryDatasetAccessSource @InternalWowApi constructor(
    val alias: String,
    val aggregate: AggregateType,
    val role: DatasetAccessSourceRole = DatasetAccessSourceRole.PRIMARY,
    val mode: DatasetJoinAccessMode = DatasetJoinAccessMode.RESTRICT,
    val allowUnmatched: Boolean = false,
    val accessColumnPrefix: String? = null,
    val rawAccessColumn: String? = null,
    val dependentColumns: Set<String> = emptySet(),
    val accessRule: AccessRule? = null,
    val ownership: Ownership = Ownership.OWNER,
    val service: String? = null,
) {
    init {
        require(alias.isNotBlank()) { "Access source alias must not be blank." }
        require(role != DatasetAccessSourceRole.INNER || mode != DatasetJoinAccessMode.MASK_COLUMNS) {
            "MASK_COLUMNS is only allowed on LEFT JOIN access sources, not INNER [$alias]."
        }
        require(role != DatasetAccessSourceRole.PRIMARY || mode == DatasetJoinAccessMode.RESTRICT) {
            "PRIMARY access source [$alias] must use RESTRICT mode."
        }
        if (mode != DatasetJoinAccessMode.REFERENCE_ONLY) {
            require(!accessColumnPrefix.isNullOrBlank() && !rawAccessColumn.isNullOrBlank()) {
                "Governed access source [$alias] must specify accessColumnPrefix and rawAccessColumn."
            }
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is QueryDatasetAccessSource && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "QueryDatasetAccessSource(alias=$alias, aggregate=$aggregate, role=$role, mode=$mode, " +
            "allowUnmatched=$allowUnmatched, accessColumnPrefix=$accessColumnPrefix, " +
            "rawAccessColumn=$rawAccessColumn, dependentColumns=$dependentColumns, " +
            "accessRule=$accessRule, ownership=$ownership, service=$service)"

    private fun valueFields(): List<Any?> = listOf(
        alias,
        aggregate,
        role,
        mode,
        allowUnmatched,
        accessColumnPrefix,
        rawAccessColumn,
        dependentColumns,
        accessRule,
        ownership,
        service,
    )

    companion object {
        /** A [QueryDatasetAccessSource] of the given values. */
        @JvmStatic
        @JvmOverloads
        fun of(
            alias: String,
            aggregate: AggregateType,
            role: DatasetAccessSourceRole = DatasetAccessSourceRole.PRIMARY,
            mode: DatasetJoinAccessMode = DatasetJoinAccessMode.RESTRICT,
            allowUnmatched: Boolean = false,
            accessColumnPrefix: String? = null,
            rawAccessColumn: String? = null,
            dependentColumns: Set<String> = emptySet(),
            accessRule: AccessRule? = null,
            ownership: Ownership = Ownership.OWNER,
            service: String? = null,
        ): QueryDatasetAccessSource = QueryDatasetAccessSource(
            alias = alias,
            aggregate = aggregate,
            role = role,
            mode = mode,
            allowUnmatched = allowUnmatched,
            accessColumnPrefix = accessColumnPrefix,
            rawAccessColumn = rawAccessColumn,
            dependentColumns = dependentColumns.toSet(),
            accessRule = accessRule,
            ownership = ownership,
            service = service?.takeIf(String::isNotBlank),
        )
    }
}
