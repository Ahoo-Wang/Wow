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

package me.ahoo.wow.elasticsearch.query

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.ElasticsearchStore
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider
import me.ahoo.wow.elasticsearch.maxConnectionsPerRoute
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapter
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotTables
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryBindings
import me.ahoo.wow.query.store.StoreQueryIndexes
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.store.StorePool
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

/**
 * The queries of an Elasticsearch store, its [StoreQueries] facet: its snapshot indices, each aggregate type's state
 * fields mapped from its state schema and its access attributes by their declared kinds ([ElasticsearchStateMappings])
 * as the store's `ddl` says, and its events indices ([ElasticsearchEventQueries]).
 */
internal class ElasticsearchQueries(private val store: ElasticsearchStore) : StoreQueries {
    private val warnedTimeouts = AtomicBoolean(false)

    override fun snapshots(options: StoreQueryOptions): StoreQueryBindings {
        warnQueryTimeouts(options)
        return ElasticsearchSnapshotQueries(
            store.queryClient,
            store.names,
            options.indexDdl,
            store.rewriteRate,
            store.name,
            store.config.ddl,
        )
    }

    /**
     * The `events` queries of the store: over the events indices its event search Sink writes, for the aggregate types
     * whose `events` queries the host routes to it (`wow.aggregates.[<context>.<aggregate>].query.events.store`); its
     * logs are elsewhere.
     */
    override fun events(options: StoreQueryOptions): StoreQueryBindings {
        warnQueryTimeouts(options)
        return ElasticsearchEventQueries(
            store.queryClient,
            store.names,
            options.indexDdl,
            store.rewriteRate,
            store.name,
            store.sinkCheckpoints,
        )
    }

    override suspend fun readsReplica(): Boolean = false

    /**
     * Warns once per store when any host query timeout is unbounded (`0`) or strictly above this store's
     * `operation-timeout`, since every Elasticsearch request ends at `operation-timeout` (#10440).
     */
    private fun warnQueryTimeouts(options: StoreQueryOptions) {
        if (options.timeouts.isEmpty()) return
        val limit = store.operationTimeout.toJavaDuration()
        val exceeding = options.timeouts.entries.filter { (_, value) -> value.isZero || value > limit }
        if (exceeding.isEmpty() || !warnedTimeouts.compareAndSet(false, true)) return
        val listed = exceeding.joinToString(", ") { (key, value) ->
            "$key=${if (value.isZero) "0 (unbounded)" else value}"
        }
        logger.warn {
            "Elasticsearch store ${store.name} ends each query request at " +
                "wow.stores.${store.name}.operation-timeout=$limit, below configured query timeout(s): $listed. " +
                "Raise wow.stores.${store.name}.operation-timeout (and the client's response timeout) for longer " +
                "single-request queries."
        }
    }
}

private val logger = KotlinLogging.logger {}

/**
 * The HTTP pool of an Elasticsearch store, its [StorePool] facet: the per-route connections of the pool its queries
 * use (`query-client`'s, else the writes'), which the writes share unless the queries have a client of their own.
 * With the default wait `SNAPSHOT` a command waits for its snapshot's write, so the queries' bound keeps the writes'
 * connections ([me.ahoo.wow.query.store.StoreQueryBounds]). The low-level client counts no waiters.
 */
internal class ElasticsearchPool(private val store: ElasticsearchStore) : StorePool {
    override val queryConnections: Int?
        get() = (store.queryRestClient ?: store.restClient).maxConnectionsPerRoute().takeIf { it > 0 }

    override val sharedWithAppends: Boolean get() = store.queriesShareWrites

    override fun waitingForConnection(): Int? = null
}

/**
 * The snapshot queries of one Elasticsearch store: each aggregate type's backend over its snapshot index, and the
 * mapping of its state fields and of its declared access attributes ([ElasticsearchPayload.Access]). Under `auto` an
 * index's fields are mapped as its schema is first loaded, and at startup ([StoreQueryIndexes.manage]), which also
 * creates a missing index ([StoreQueryIndexes.prepare]), and fields the index has no room for fail the load, and so
 * the start ([ElasticsearchFieldBudget]); under `validate` the missing ones are reported. Under both, a field the index
 * maps otherwise is reported and logged on every node. Under `none` nothing is touched, and a load warns once of the
 * access attributes an index lacks ([ElasticsearchStateMappings.warnUnmappedAccess]).
 */
internal class ElasticsearchSnapshotQueries(
    private val client: ElasticsearchAsyncClient,
    private val names: ElasticsearchNames,
    private val indexDdl: Ddl = Ddl.AUTO,
    /** How many documents a second a mapping's rewrite indexes again ([ElasticsearchStateMappings.rewrite]). */
    rewriteRate: Int = ElasticsearchStateMappings.DEFAULT_REWRITE_RATE,
    /** The store's name, which the refusal of a removed index names; its type's when none is given. */
    private val store: String = ElasticsearchStoreProvider.TYPE,
    /** How the store manages its snapshot indices: where it makes none (`none`), the refusal's log says what to make. */
    private val storeDdl: Ddl = Ddl.AUTO,
    /** Times the looks at a rewrite's task ([ElasticsearchStateMappings]); a test passes one it moves. */
    timeSource: TimeSource = TimeSource.Monotonic,
    /** Waits out this node's claim on a rewrite ([ElasticsearchStateMappings]); a test passes one that does not wait. */
    rewritePause: suspend (Duration) -> Unit = { delay(it) },
) : StoreQueryBindings {
    private val mappingResolver = ElasticsearchIndexMappingResolver(
        client,
        expectedLayout = ElasticsearchSnapshotIndex.KIND to ElasticsearchSnapshotIndex.FORMAT,
    ) { ElasticsearchSnapshotIndex.typeMapping() }
    private val mappings = ElasticsearchStateMappings(
        client,
        mappingResolver,
        ElasticsearchPayload.Root(SnapshotFields.STATE),
        ElasticsearchPayload.Access(SnapshotFields.ACCESS),
        rewriteRate = rewriteRate,
        timeSource = timeSource,
        rewritePause = rewritePause,
    )
    private val bindings = ConcurrentHashMap<AggregateType, QueryBackendBinding<QueryBackend>>()

    override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend> = bindings.computeIfAbsent(key, ::bind)

    private fun bind(type: AggregateType): QueryBackendBinding<QueryBackend> {
        val index = names.snapshots(type.context, type.name)
        return QueryBackendBinding(
            ElasticsearchQueryBackend(
                QueryModelRef.Snapshot(type),
                client,
                index,
                SnapshotDocuments,
                before = { mappings.follow(index) },
                freshness = { mappings.freshness(index).also { if (it != null) mappings.follow(index) } },
            ) {
                // An index missing under its table's record was removed: refused under every ddl, never answered as
                // empty, the record only read. One with no record does not exist yet.
                if (ElasticsearchSnapshotTables.removedUnder(client, names, type.context, type.name)) {
                    val unmade = "the index ${ElasticsearchIndices.concreteOf(index)} behind its alias $index"
                    throw QueryDatasetUnavailableException.snapshotsRemoved(
                        type,
                        store,
                        unmade.takeUnless { storeDdl.checks },
                    )
                }
            },
            ElasticsearchQuerySchemaAdapter(index, mappingResolver, QueryModel.SNAPSHOT) { logical ->
                if (indexDdl.checks) {
                    mappings.load(index, logical, indexDdl.creates)
                } else {
                    mappings.warnUnmappedAccess(index, logical, QueryModel.SNAPSHOT.toString())
                    mappings.observe(index)
                }
            },
        )
    }

    override val indexes: StoreQueryIndexes = object : StoreQueryIndexes {
        override fun prepare(type: AggregateType) {
            if (!indexDdl.creates) return
            runBlocking {
                // One missing under its table's record was removed: it is not created again (the store finds it so).
                ElasticsearchIndices(client).ensure(
                    names.snapshots(type.context, type.name),
                    ElasticsearchSnapshotIndex.KIND,
                    ElasticsearchSnapshotIndex.FORMAT,
                    ElasticsearchSnapshotIndex.DEFINITION,
                    indexDdl,
                ) { ElasticsearchSnapshotTables.removedUnder(client, names, type.context, type.name) }
            }
        }

        // Elasticsearch maps the model's values rather than indexing keys: the plan's logical definition is what it reads.
        override fun manage(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
            report(type, plan, indexDdl.creates)

        override fun inspect(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
            report(type, plan, create = false)

        // A field once mapped stays mapped: Elasticsearch drops no field of an index, and nothing here is unplanned.
        override fun dropUnplanned(type: AggregateType, plan: QueryIndexPlan): List<String> = emptyList()
    }

    /**
     * The plan as the mapping of [type]'s index holds it, mapping what it lacks when [create]: the payload fields and
     * the access attributes it mapped, and those it found missing (those it mapped among them) or mapped otherwise, by
     * their paths. A field is mapped at once: none builds.
     */
    private fun report(type: AggregateType, plan: QueryIndexPlan, create: Boolean): QueryIndexReport {
        if (!indexDdl.checks) return QueryIndexReport.NONE
        return runBlocking {
            val found = mappings.manage(names.snapshots(type.context, type.name), plan.logical, create)
            QueryIndexReport(
                created = found.created,
                // What it mapped was missing, as every store reports what it built.
                missing = found.created + found.missing,
                invalid = found.invalid,
                building = emptyList(),
                unplanned = emptyList(),
            )
        }
    }

    /** The snapshot documents as snapshot records. */
    private object SnapshotDocuments : ElasticsearchQueryDocuments {
        override val payload: String = ElasticsearchSnapshotDocuments.STATE

        override fun record(source: ObjectNode): ObjectNode = ElasticsearchSnapshotDocuments.record(source)
    }
}
