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

import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetConfig
import me.ahoo.wow.query.dataset.QueryDatasetProvider
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.config.configCheck
import javax.sql.DataSource
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

/**
 * The read-only PostgreSQL dataset backend (`wow.postgres.dataset.*`), discovered by `ServiceLoader`: opens
 * [PostgresDatasetBindings] over the application's [DataSource] named by `dataset.data-source` (or the sole
 * `DataSource` bean when unset).
 *
 * Opt-in (`wow.postgres.dataset.enabled: false` by default) so services using PostgreSQL for event sourcing and
 * ClickHouse for analytical datasets do not conflict on startup.
 */
internal class PostgresDatasetProvider : QueryDatasetProvider {
    override val type: String = TYPE

    override val options: List<ProviderOption<*>> = listOf(
        ENABLED,
        DATA_SOURCE,
        SCHEMA,
        METADATA_TTL,
        MAX_OFFSET_WINDOW,
        FETCH_SIZE,
        PostgresStoreProvider.OPERATION_TIMEOUT,
    )

    override fun available(config: QueryDatasetConfig): Boolean =
        config.settings.option(ENABLED) && config.resources.has(DataSource::class.java)

    override fun open(config: QueryDatasetConfig): QueryBindings<QueryDataset> {
        val dataSource = config.resources.resource(
            DataSource::class.java,
            config.settings.option(DATA_SOURCE),
            "${config.key}.${DATA_SOURCE.key}",
        )
        val timeout = config.settings.option(PostgresStoreProvider.OPERATION_TIMEOUT)
        configCheck(
            timeout.inWholeMilliseconds in 1..Int.MAX_VALUE,
            "${config.key}.${PostgresStoreProvider.OPERATION_TIMEOUT.key}",
            timeout,
            "Set it (or wow.$TYPE.${PostgresStoreProvider.OPERATION_TIMEOUT.key}) to at least a millisecond and at " +
                "most ${Int.MAX_VALUE.milliseconds}.",
        ) { "The operation timeout of PostgreSQL datasets cannot be $timeout." }
        return PostgresDatasetBindings(dataSource, optionsOf(config)).withOperationTimeout(timeout)
    }

    fun optionsOf(config: QueryDatasetConfig): PostgresDatasetOptions {
        val schema = config.settings.option(SCHEMA)
        val ttl = config.settings.option(METADATA_TTL)
        configCheck(
            !ttl.isNegative(),
            "${config.key}.${METADATA_TTL.key}",
            ttl,
            "Set it to 0 to reload metadata on every read, or a positive duration.",
        ) { "The metadata TTL of PostgreSQL datasets cannot be $ttl." }

        val maxOffsetWindow = config.settings.option(MAX_OFFSET_WINDOW)
        configCheck(
            maxOffsetWindow >= 0,
            "${config.key}.${MAX_OFFSET_WINDOW.key}",
            maxOffsetWindow,
            "Set it to 0 for no storage bound or a positive integer.",
        ) { "The maximum offset window of PostgreSQL datasets cannot be $maxOffsetWindow." }

        val fetchSize = config.settings.option(FETCH_SIZE)
        configCheck(
            fetchSize >= 1,
            "${config.key}.${FETCH_SIZE.key}",
            fetchSize,
            "Set it to a positive integer.",
        ) { "The fetch size of PostgreSQL datasets cannot be $fetchSize." }

        return PostgresDatasetOptions(
            schema = schema,
            metadataTtl = ttl.toJavaDuration(),
            maxOffsetWindow = maxOffsetWindow.takeIf { it > 0 },
            fetchSize = fetchSize,
        )
    }

    companion object {
        const val TYPE: String = "postgres"

        /** Whether read-only datasets are served over PostgreSQL (`false` by default; opt-in). */
        val ENABLED: ProviderOption.Defaulted<Boolean> = ProviderOption.boolean(
            "dataset.enabled",
            "whether read-only datasets are served over PostgreSQL when a DataSource bean is available.",
            false,
        )

        /** The `DataSource` bean name for read-only PostgreSQL datasets; uses the sole bean when unset. */
        val DATA_SOURCE: ProviderOption<String> = ProviderOption.string(
            "dataset.data-source",
            "the name of the DataSource bean PostgreSQL datasets read through; the only DataSource when not set.",
        )

        /** The default PostgreSQL schema for dataset tables and views whose binding omits a schema. */
        val SCHEMA: ProviderOption.Defaulted<String> = ProviderOption.string(
            "dataset.schema",
            "the default PostgreSQL schema of a dataset table or view whose storage binding omits one.",
            PostgresDatasetOptions.DEFAULT_SCHEMA,
        )

        /** How long a table or view's columns are reused before `pg_catalog` is read again. */
        val METADATA_TTL: ProviderOption.Defaulted<kotlin.time.Duration> = ProviderOption.duration(
            "dataset.metadata-ttl",
            "how long a PostgreSQL dataset relation's columns are reused before pg_catalog is read again.",
            1.minutes,
        )

        /** The furthest record an offset page may reach (`offset + limit`); `0` removes the storage bound. */
        val MAX_OFFSET_WINDOW: ProviderOption.Defaulted<Int> = ProviderOption.int(
            "dataset.max-offset-window",
            "the furthest record an offset page may reach (offset + limit); 0 removes the storage bound so only " +
                "the query budget applies.",
            PostgresDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW,
        )

        /** How many rows a streamed list fetches from JDBC per round trip. */
        val FETCH_SIZE: ProviderOption.Defaulted<Int> = ProviderOption.int(
            "dataset.fetch-size",
            "how many rows a streamed PostgreSQL dataset list fetches at a time.",
            PostgresQueryOptions.DEFAULT_FETCH_SIZE,
        )
    }
}
