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

package me.ahoo.wow.clickhouse.sink

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.clickhouse.ClickHouseServerVersion
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.policy.GovernedAccessPolicy
import me.ahoo.wow.query.policy.GovernedAggregates
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.sink.SinkCheckpoints
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

/**
 * The ClickHouse Sinks of a service: [sinkOf] gives the [ClickHouseSink] of an aggregate the
 * [manifest] declares, its tables in [options]' database, its flat view's columns from the aggregate's state schema
 * in the Manifest's `$defs` ([FlatColumns]).
 *
 * The runtime assembles them as the published streams' sinks, `PublishedSinks(published, processorOf(generation),
 * masks = null) { context, stream -> sinks.sinkOf(context, stream.aggregate) }`, so each is a sink subscription named
 * `wow.clickhouse-sink@2.<aggregate>` in the default generation ([processorOf]), writing the values as committed: a
 * read of the tables masks what it returns.
 */
@InternalWowApi
class ClickHouseSinks internal constructor(
    /** The statements the Sinks run: over a client-v2 client, [ClientStatements], which stays the caller's to close. */
    private val statements: ClickHouseStatements,
    manifest: Manifest,
    val options: ClickHouseSinkOptions = ClickHouseSinkOptions(),
    /** Which aggregates an access policy governs, which `wow_catalog` records; null: unknown, empty in each row. */
    private val governed: GovernedAggregates? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val catalogRefreshEvery: Duration = ClickHouseSink.DEFAULT_CATALOG_REFRESH,
    /** The subscription processor name of this sink's generation. */
    private val processor: String = processorOf(ClickHouseSinkProvider.DEFAULT_GENERATION),
    /** Host checkpoint lookup, used to refuse recreating tables or views removed under an advanced checkpoint. */
    private val sinkCheckpoints: SinkCheckpoints? = null,
    /** The name of the sink's configuration, which names it to [observer]. */
    private val sinkName: String = ClickHouseSinkProvider.TYPE,
    /** The node's observer, told when the server's version cannot be read. */
    private val observer: Observer = Observer.NONE,
) : AutoCloseable {
    private val tables = SinkTables(manifest, options)
    private val versionChecked = AtomicBoolean(false)
    private val instances = ConcurrentHashMap<AggregateType, ClickHouseSink>()

    /** What the inserts of every Sink take turns by ([ClickHouseSinkOptions.maxConcurrentInserts]); null for no bound. */
    private val insertPermits: Semaphore? = options.maxConcurrentInserts.takeIf { it > 0 }?.let { Semaphore(it) }
    private val refreshLock = Any()
    private var ownedRefreshScope: CoroutineScope? = null
    private var refreshJob: Job? = null

    /** The Sink of [aggregate] of [context], cached per aggregate type so startup preparation and writes share state. */
    fun sinkOf(context: String, aggregate: String): ClickHouseSink {
        val type = AggregateType(context, aggregate)
        return instances.computeIfAbsent(type) {
            val schema = schemaOf(type)
            // The entries are asked for when the Sink describes its tables: whether a policy governs the aggregate is the
            // query engine's to say, which the node assembling its sinks has not built yet.
            ClickHouseSink(
                schema,
                statements,
                options.ddl,
                options.batchSize,
                options.insertInterval,
                catalog = { catalogOf(schema) },
                clock = clock,
                maxBatchBytes = options.maxBatchBytes,
                checkServerVersion = {
                    ClickHouseServerVersion.checkOnce(versionChecked, sinkName, observer, statements::serverVersion)
                },
                includeClientFacts = options.includeClientFacts,
                catalogRefreshEvery = catalogRefreshEvery,
                processor = processor,
                sinkCheckpoints = sinkCheckpoints,
                insertPermits = insertPermits,
            )
        }
    }

    /**
     * Periodically prepares opened sinks so idle aggregates still refresh their `wow_catalog` rows while running.
     * Stopped cleanly by [close].
     */
    internal fun startCatalogRefresh(
        interval: Duration = catalogRefreshEvery,
        scope: CoroutineScope? = null,
    ) {
        require(interval.isPositive()) { "The catalog refresh interval is positive." }
        synchronized(refreshLock) {
            if (refreshJob != null) return
            val targetScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO).also {
                ownedRefreshScope = it
            }
            refreshJob = targetScope.launch {
                while (isActive) {
                    delay(interval)
                    refreshOpenedSinks()
                }
            }
        }
    }

    /** Prepares each opened Sink once; one that fails says so in its health issues until a preparation succeeds. */
    internal suspend fun refreshOpenedSinks() {
        for (sink in instances.values) {
            try {
                sink.refresh()
                sink.clearRefreshFailure()
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                sink.recordRefreshFailure(cancelled)
                logger.warn {
                    "Periodic catalog refresh for ${sink.schema.type} in ${sink.schema.database} was cancelled " +
                        "(${cancelled.javaClass.simpleName})."
                }
            } catch (
                @Suppress("TooGenericExceptionCaught") // A periodic refresh failure never stops other sinks.
                failure: Exception,
            ) {
                sink.recordRefreshFailure(failure)
                Fatals.fatalIn(failure)?.let { throw it }
                logger.warn(failure) {
                    "Periodic catalog refresh for ${sink.schema.type} in ${sink.schema.database} failed."
                }
            }
        }
    }

    override fun close() {
        synchronized(refreshLock) {
            refreshJob?.cancel()
            refreshJob = null
            ownedRefreshScope?.cancel()
            ownedRefreshScope = null
        }
    }

    /** The `wow_catalog` entries of [type]'s tables. */
    fun catalogOf(type: AggregateType): List<CatalogEntry> = catalogOf(schemaOf(type))

    private fun catalogOf(schema: ClickHouseSinkSchema): List<CatalogEntry> =
        tables.catalogOf(schema, accessOf(schema.type), governed?.policyOf(schema.type))

    /** [type]'s [CatalogEntry.access]: whether its policy decides its rows, empty when [governed] is unknown. */
    private fun accessOf(type: AggregateType): String = when {
        governed == null -> ""
        governed.governs(type) -> ClickHouseCatalog.ACCESS_POLICY
        else -> ClickHouseCatalog.ACCESS_DEFAULT
    }

    /** The tables and views of [type]. */
    fun schemaOf(type: AggregateType): ClickHouseSinkSchema = tables.schemaOf(type)

    override fun toString(): String = "ClickHouseSinks(${options.database})"

    @InternalWowApi
    companion object {
        /** The processor name of the first generation's subscriptions, `wow.clickhouse-sink.<aggregate>`. */
        const val PROCESSOR: String = "wow.clickhouse-sink"
        private val logger = KotlinLogging.logger {}

        /**
         * The processor name of the Sink's subscriptions in [generation] (`sink.generation`): [PROCESSOR] in the first,
         * a release candidate's unless raised, and `wow.clickhouse-sink@<generation>` from the second on, the default
         * ([ClickHouseSinkProvider.DEFAULT_GENERATION]), new subscriptions that write the warehouse again from the
         * beginning of the log (#7097).
         */
        @JvmStatic
        fun processorOf(generation: Int): String {
            require(generation >= 1) { "A sink generation is 1 or more, not $generation." }
            return if (generation == 1) PROCESSOR else "$PROCESSOR@$generation"
        }
    }
}

/**
 * The tables the ClickHouse Sink writes for the aggregates of [manifest] in [options]' database, read without a
 * client: each one's [schemaOf] (names, flat columns) and the `wow_catalog` entries of its tables ([catalogOf]). The
 * Sink writes by them; the dataset backend tells by them what a Sink's table holds (`ClickHouseDatasetSources`).
 */
internal class SinkTables(private val manifest: Manifest, private val options: ClickHouseSinkOptions) {
    /** The aggregate types of [manifest]. */
    val types: List<AggregateType> = manifest.contexts.flatMap { context ->
        context.aggregates.map { AggregateType(context.name, it.name) }
    }

    /** The `wow_catalog` entries of [schema]'s tables, their rows read as [access] says ([CatalogEntry.access]). */
    fun catalogOf(
        schema: ClickHouseSinkSchema,
        access: String = "",
        policy: GovernedAccessPolicy? = null,
    ): List<CatalogEntry> = CatalogEntries.of(manifest, aggregateOf(schema.type), schema, access, policy)

    /** The paths in [type]'s state of what protects the `state_numbers` of its tables; empty when nothing does. */
    fun protectedNumbersOf(type: AggregateType): List<String> =
        CatalogEntries.protectedNumbersOf(manifest, aggregateOf(type), type.context)

    fun aggregateOf(type: AggregateType): AggregateManifest {
        val aggregate = manifest.contexts.firstOrNull { it.name == type.context }
            ?.aggregates?.firstOrNull { it.name == type.name }
        return requireNotNull(aggregate) { "The Manifest declares no aggregate $type." }
    }

    /** The tables and views of [type]. */
    fun schemaOf(type: AggregateType): ClickHouseSinkSchema {
        val aggregate = aggregateOf(type)

        @Suppress("UNCHECKED_CAST")
        val schema = manifest.defs[Manifest.schemaKey(aggregate.state.schema)] as? Map<String, Any?>
        return ClickHouseSinkSchema(
            type = type,
            database = options.database,
            aggregate = options.aggregate(type),
            flatColumns = FlatColumns.of(schema, manifest.defs),
            deduplicationWindow = options.deduplicationWindow,
            accessColumns = AccessColumns.of(aggregate.access),
        )
    }
}
