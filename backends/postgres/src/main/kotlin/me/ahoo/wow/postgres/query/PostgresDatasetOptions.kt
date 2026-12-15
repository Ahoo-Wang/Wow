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

package me.ahoo.wow.postgres.query

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.dataset.QueryDataset
import java.time.Duration

/**
 * Where a PostgreSQL dataset's records live, read from its [storage][QueryDataset.storage] binding:
 *
 * ```json
 * "storage": { "table": "analytics.orders_view" }
 * ```
 *
 * `table` is `schema.table`, or a table/view of the default schema ([PostgresDatasetOptions.schema]).
 */
internal data class PostgresDatasetStorage(
    val schema: String,
    val table: String,
) {
    companion object {
        const val TABLE: String = "table"
        private val KNOWN = setOf(TABLE)

        /**
         * The binding of [dataset], a table or view of [defaultSchema] when it names no schema; a binding this backend
         * cannot serve fails with an [IllegalArgumentException].
         */
        @JvmStatic
        @Suppress("ThrowsCount")
        fun of(dataset: QueryDataset, defaultSchema: String): PostgresDatasetStorage {
            fun fail(message: String) = IllegalArgumentException("Dataset [${dataset.name}] $message.")
            val binding = dataset.storage
            val unknown = binding.propertyNames().filterNot(KNOWN::contains)
            if (unknown.isNotEmpty()) throw fail("has unknown PostgreSQL storage properties $unknown")
            val table = binding.get(TABLE)?.takeIf { it.isString }?.stringValue()?.takeIf(String::isNotBlank)
                ?: throw fail("must name its PostgreSQL [$TABLE]")
            val parts = table.split('.')
            if (parts.size > 2 || parts.any(String::isBlank)) throw fail("names an invalid table [$table]")
            return PostgresDatasetStorage(
                schema = if (parts.size == 2) parts[0] else defaultSchema,
                table = parts.last(),
            )
        }
    }
}

/**
 * How a [PostgresDatasetBindings] reaches and runs its read-only datasets.
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal to Wow.
 */
@ExperimentalWowApi
class PostgresDatasetOptions @InternalWowApi constructor(
    /** The default PostgreSQL schema of a dataset whose `table` names none: `public` by default. */
    val schema: String = DEFAULT_SCHEMA,
    /** How long a table or view's columns are reused before `pg_catalog` is read again. */
    val metadataTtl: Duration = Duration.ofMinutes(1),
    /**
     * The furthest record an offset page may reach (`offset + limit`): [DEFAULT_MAX_OFFSET_WINDOW] by default;
     * `null` removes the storage bound so only the query budget applies.
     */
    val maxOffsetWindow: Int? = DEFAULT_MAX_OFFSET_WINDOW,
    /** How many rows a streamed list fetches at a time from JDBC. */
    val fetchSize: Int = PostgresQueryOptions.DEFAULT_FETCH_SIZE,
) {
    init {
        require(schema.isNotBlank()) { "schema must not be blank." }
        require(!metadataTtl.isNegative) { "metadataTtl must not be negative." }
        require(maxOffsetWindow == null || maxOffsetWindow >= 1) { "maxOffsetWindow must be greater than 0." }
        require(fetchSize >= 1) { "fetchSize must be at least 1." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is PostgresDatasetOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "PostgresDatasetOptions(schema=$schema, metadataTtl=$metadataTtl, " +
            "maxOffsetWindow=$maxOffsetWindow, fetchSize=$fetchSize)"

    private fun valueFields(): List<Any?> = listOf(schema, metadataTtl, maxOffsetWindow, fetchSize)

    companion object {
        /** The default PostgreSQL schema for unqualified dataset tables and views. */
        const val DEFAULT_SCHEMA: String = "public"

        /** The default maximum offset page window (`offset + limit`). */
        const val DEFAULT_MAX_OFFSET_WINDOW: Int = 10_000
    }
}
