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

package me.ahoo.wow.clickhouse.query

import com.clickhouse.client.api.Client
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.clickhouse.ClickHouseClients
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.dataset.AggregateLogPresence
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetConfig
import me.ahoo.wow.query.dataset.QueryDatasetProvider
import me.ahoo.wow.query.dataset.QueryDatasetSources
import me.ahoo.wow.spi.Closing
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.sink.SinkCheckpoints
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}

/**
 * The ClickHouse dataset backend (`wow.clickhouse.*`), found by `ServiceLoader`: the [ClickHouseDatasetBindings] over
 * the client the Sink's rule gives ([ClickHouseClients.clientOf]): the application's client-v2 [Client] when it has
 * one, which it never closes, else one of `endpoint` and the credentials, which the bindings close when the host
 * closes them. It is available when
 * either is there and `wow.clickhouse.dataset.enabled` is not `false`. A dataset's bare `table` is in
 * `wow.clickhouse.database`, where the Sink writes; its statements run under `wow.clickhouse.dataset.settings.*`.
 *
 * Its bindings tell the engine what the Sink's tables of the node's Manifest (a resource of the application, as the
 * Sink takes it) hold, so a dataset over one inherits its state's protection ([ClickHouseDatasetSources]). Without a
 * Manifest they know no table's source.
 */
internal class ClickHouseDatasetProvider : QueryDatasetProvider {
    override val type: String = TYPE

    override val options: List<ProviderOption<*>> = listOf(
        ClickHouseClients.ENDPOINT,
        ClickHouseClients.USERNAME,
        ClickHouseClients.PASSWORD,
        ClickHouseClients.DATABASE,
        ClickHouseClients.OPERATION_TIMEOUT,
        ClickHouseClients.KEEP_ALIVE_TIMEOUT,
        ClickHouseClients.CONNECTION_TTL,
        ENABLED,
        METADATA_TTL,
        MAX_OFFSET_WINDOW,
        SETTINGS,
    )

    override fun available(config: QueryDatasetConfig): Boolean = config.settings.option(ENABLED) &&
        (config.resources.has(Client::class.java) || config.settings.option(ClickHouseClients.ENDPOINT) != null)

    override fun open(config: QueryDatasetConfig): QueryBindings<QueryDataset> =
        open(config) { ClickHouseClients.clientOf(config.resources, config.settings, "The ClickHouse datasets") }

    internal fun open(
        config: QueryDatasetConfig,
        clientOf: () -> ClickHouseClients.OwnedClient,
    ): QueryBindings<QueryDataset> {
        val client = clientOf()
        return Closing.onFailure(listOf(client)) {
            val options = optionsOf(config)
            val sinkCheckpoints = SinkCheckpoints::class.java.takeIf(config.resources::has)
                ?.let { config.resources.resource(it, null, config.key) }
            val bindings = ClickHouseDatasetBindings(
                client.client,
                options,
                sourcesOf(config, options),
                logsOf(config),
                sinkCheckpoints,
            )
            if (client.owned) OwnedClientBindings(bindings, client) else bindings
        }
    }

    /**
     * What the Sink's tables of the node's Manifest hold, in [options]' database; none known without a Manifest, which
     * is logged once: a dataset over a Sink table is then served as declared, unchecked.
     */
    private fun sourcesOf(config: QueryDatasetConfig, options: ClickHouseDatasetOptions): QueryDatasetSources =
        if (config.resources.has(Manifest::class.java)) {
            val manifest = config.resources.resource(Manifest::class.java, null, config.key)
            ClickHouseDatasetSources(manifest, options.database)
        } else {
            logger.warn {
                "The ClickHouse datasets of ${config.key} have no Manifest: they cannot tell what the Sink's tables " +
                    "hold, so a dataset of \"lineage\": \"none\" over one is served as declared, unchecked against " +
                    "its table, and any other is unavailable."
            }
            QueryDatasetSources.NONE
        }

    private fun logsOf(config: QueryDatasetConfig): AggregateLogPresence =
        if (config.resources.has(AggregateLogPresence::class.java)) {
            config.resources.resource(AggregateLogPresence::class.java, null, config.key)
        } else {
            AggregateLogPresence.NONE
        }

    /** The dataset options [config] gives: its database, metadata TTL, offset window bound and statements' settings. */
    fun optionsOf(config: QueryDatasetConfig): ClickHouseDatasetOptions {
        val maxOffsetWindow = config.settings.option(MAX_OFFSET_WINDOW)
        configCheck(
            maxOffsetWindow >= 0,
            "${config.key}.${MAX_OFFSET_WINDOW.key}",
            maxOffsetWindow,
            "Set it to 0 for no storage bound or a positive integer.",
        ) { "The maximum offset window of ClickHouse datasets cannot be $maxOffsetWindow." }
        return ClickHouseDatasetOptions(
            database = config.settings.option(ClickHouseClients.DATABASE),
            metadataTtl = config.settings.option(METADATA_TTL).toJavaDuration(),
            settings = config.settings.options(SETTINGS),
            maxOffsetWindow = maxOffsetWindow.takeIf { it > 0 },
        )
    }

    /** [bindings] over a [client] of their own, which closing them closes. */
    private class OwnedClientBindings(
        private val bindings: ClickHouseDatasetBindings,
        private val client: ClickHouseClients.OwnedClient,
    ) : QueryBindings<QueryDataset> by bindings, QueryDatasetSources by bindings, AutoCloseable {
        override fun close() = client.close()
    }

    companion object {
        const val TYPE: String = "clickhouse"

        /** Whether the datasets are served over ClickHouse. */
        val ENABLED: ProviderOption.Defaulted<Boolean> = ProviderOption.boolean(
            "dataset.enabled",
            "whether the datasets are served over ClickHouse when the endpoint is set or the application has a " +
                "ClickHouse client.",
            true,
        )

        /** How long a table's columns and engine are reused before `system.columns` is read again. */
        val METADATA_TTL: ProviderOption.Defaulted<kotlin.time.Duration> = ProviderOption.duration(
            "dataset.metadata-ttl",
            "how long a dataset table's columns and engine are reused before system.columns is read again.",
            1.minutes,
        )

        /**
         * The furthest record an offset page may reach (`offset + limit`), `10_000` by default; `0` removes the
         * storage bound so only the query budget applies.
         */
        val MAX_OFFSET_WINDOW: ProviderOption.Defaulted<Int> = ProviderOption.int(
            "dataset.max-offset-window",
            "the furthest record an offset page may reach (offset + limit); 0 removes the storage bound so only the " +
                "query budget applies.",
            ClickHouseDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW,
        )

        /** The resource settings every dataset statement runs under ([ClickHouseDatasetOptions.settings]). */
        val SETTINGS: ProviderOption<Map<String, String>> = ProviderOption.map(
            "dataset.settings",
            "resource settings every dataset query runs under, such as max_memory_usage, of those the ClickHouse page " +
                "lists; any other is refused, and the execution time comes from each query's budget " +
                "(wow.query.budgets.http.timeout).",
        )
    }
}
