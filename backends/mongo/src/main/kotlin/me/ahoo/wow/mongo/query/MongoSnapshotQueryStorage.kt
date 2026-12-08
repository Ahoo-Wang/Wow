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

package me.ahoo.wow.mongo.query

import com.mongodb.ReadPreference
import com.mongodb.client.MongoClient
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoTimeouts
import me.ahoo.wow.mongo.snapshot.MongoAccessNullBackfill
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotTables
import me.ahoo.wow.query.backend.CachedQueryBindings
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The snapshot query storage of one bounded context on MongoDB: the [MongoSnapshotQueryBackend] of each of its
 * aggregate types, over that aggregate's own snapshot collection, which `MongoSnapshotStore` writes,
 * with the facts [MongoQuerySchemaAdapter] reads from the collection; and the management of its query indexes
 * ([manageIndexes]). [readPreference] moves the queries off the primary (`secondaryPreferred`, say),
 * at the cost of reading snapshots a little behind the ones a command's default wait waited for; the
 * primary's by default. The indexes are managed through the database as the stores read and write it
 * ([MongoDatabases]), whatever the client's own read preference and write concern.
 *
 * The queries read at the client's read concern (`local` by default), where the `events` queries read what a majority
 * has committed ([me.ahoo.wow.mongo.log.committed]): a snapshot is folded from committed entries, so the worst a
 * failover shows of one is an older state, never an entry that was not.
 */
@InternalWowApi
class MongoSnapshotQueryStorage @JvmOverloads constructor(
    client: MongoClient,
    databaseName: String,
    val context: String,
    val options: MongoQueryOptions = MongoQueryOptions(),
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    private val readPreference: ReadPreference? = null,
    /**
     * How the store manages its snapshot collections: one that does not (`none`) cannot tell a removed collection,
     * and its collections are indexed whatever their owner index.
     */
    private val storeDdl: Ddl = Ddl.AUTO,
    /**
     * How long each call of the index management may take but an index build, the store's
     * (`wow.mongo.operation-timeout`).
     */
    operationTimeout: Duration = MongoTimeouts.OPERATION,
) : CachedQueryBindings<AggregateType>({ it }) {
    private val database = client.getDatabase(databaseName)

    /**
     * The database as the stores read and write it: primary reads, majority writes, each call within the store's
     * timeout. The index management reads the snapshot tables' records and makes the collections through it, as the
     * snapshot store does: a record read from a secondary that does not hold it yet would take a collection removed
     * under it for one never made, and make it again.
     */
    private val stores = MongoDatabases.of(client, databaseName, operationTimeout)

    /**
     * [stores] without its bound, for the query indexes' listings and builds: a build over a large collection outlasts
     * any one call's bound, and is waited for as long as it takes, as it always was.
     */
    private val builds = stores.withTimeout(0, TimeUnit.MILLISECONDS)

    /** Collections confirmed to hold `accessNull` on every snapshot (monotonic once `true`, #7425). */
    private val markedNulls = ConcurrentHashMap<String, Boolean>()

    /** Last timestamp (nanos) a pre-backfill table was seen unmarked, throttling re-reads of `wow_snapshot_table`. */
    private val lastUnmarkedCheck = ConcurrentHashMap<String, Long>()

    /** The snapshot collection of [aggregateName]. */
    fun collection(aggregateName: String): String = MongoSnapshotStore.collectionName(context, aggregateName)

    override fun createBinding(key: AggregateType): QueryBackendBinding<MongoSnapshotQueryBackend> {
        require(key.context == context) { "$key is not in context $context." }
        val collection = collection(key.name)
        val documents = database.getCollection(collection)
        val read = readPreference?.let(documents::withReadPreference) ?: documents
        return QueryBackendBinding(
            MongoSnapshotQueryBackend(key, read, options, dispatcher, nullsMarked = { isNullsMarked(collection) }),
            MongoQuerySchemaAdapter(database, collection, dispatcher),
        )
    }

    /**
     * Whether [collection] has completed its `accessNull` backfill (#7425): `true` once confirmed (cached permanently),
     * or when `wow_snapshot_table` holds no record for it (fresh/standalone store). When an existing table record lacks
     * `nulls_marked: true`, queries fall back to `$exists` + `null` and re-check periodically until backfill completes.
     */
    private fun isNullsMarked(collection: String): Boolean {
        if (markedNulls[collection] == true) return true
        val now = System.nanoTime()
        lastUnmarkedCheck[collection]?.let { last ->
            if (now - last < NULLS_MARKED_RECHECK_NS) return false
        }
        val marked = MongoSnapshotTables.nullsMarked(stores, collection) != false
        if (marked) {
            markedNulls[collection] = true
            lastUnmarkedCheck.remove(collection)
        } else {
            lastUnmarkedCheck[collection] = now
        }
        return marked
    }

    /**
     * Manages [indexes] (planned by [MongoQueryIndexes.plan] for aggregates of this context) as
     * [MongoQueryOptions.indexDdl] says. Blocking: a host calls it once at startup. `auto` makes sure of a missing
     * collection as the snapshot store does (its format record and key) before it indexes it, and runs the one-time
     * `accessNull` backfill gated by `wow_snapshot_table.nulls_marked` before creating `access_null_marker` (#7425).
     */
    fun manageIndexes(indexes: List<MongoQueryIndex>): MongoQueryIndexReport {
        indexes.forEach {
            require(
                it.context == context
            ) { "${it.collection} is not a snapshot collection of context $context." }
        }
        // A collection removed under its table's record is not created again, nor indexed.
        val kept = indexes.filterNot { MongoSnapshotTables.removedUnder(stores, it.collection, storeDdl) }
        if (options.indexDdl.creates) {
            kept.filter { it.name == MongoQueryIndexes.ACCESS_NULL_INDEX }
                .map { it.collection }.distinct()
                .forEach(::backfillAccessNullsIfNeeded)
        }
        return MongoQueryIndexes.manage(builds, options.indexDdl, kept) { index ->
            MongoSnapshotStore.ensure(stores, context, index.aggregate)
        }
    }

    /**
     * [indexes] as they stand, changing nothing: what [manageIndexes] would report under `validate`. A collection
     * removed under its record is not marked so here: its indexes are missing.
     */
    fun inspectIndexes(indexes: List<MongoQueryIndex>): MongoQueryIndexReport =
        MongoQueryIndexes.manage(builds, options.indexDdl, indexes, create = false) { }

    /**
     * Runs [MongoAccessNullBackfill.backfill] once for a pre-marker collection before creating `access_null_marker`:
     * skipped whenever `wow_snapshot_table.nulls_marked` is already `true` (so restarts never re-scan snapshots with
     * no declared null). For an existing collection without a table record, backfills only when `access_null_marker`
     * is not present yet.
     */
    private fun backfillAccessNullsIfNeeded(collection: String) {
        val state = MongoSnapshotTables.nullsMarked(stores, collection)
        if (state == true) {
            markedNulls[collection] = true
            return
        }
        val exists = builds.listCollectionNames().into(ArrayList()).contains(collection)
        val needsBackfill = exists && (
            state == false ||
                !builds.getCollection(collection).listIndexes()
                    .any { it.getString("name") == MongoQueryIndexes.ACCESS_NULL_INDEX }
            )
        if (needsBackfill) {
            val marked = MongoAccessNullBackfill.backfill(builds.getCollection(collection))
            log.info("Backfilled accessNull on {} snapshot(s) in {}.", marked, collection)
        }
        if (state == false) {
            MongoSnapshotTables.markNullsMarked(stores, collection)
            markedNulls[collection] = true
            lastUnmarkedCheck.remove(collection)
        }
    }

    private companion object {
        private val log = LoggerFactory.getLogger(MongoSnapshotQueryStorage::class.java)
        private val NULLS_MARKED_RECHECK_NS = 5.seconds.inWholeNanoseconds
    }
}
