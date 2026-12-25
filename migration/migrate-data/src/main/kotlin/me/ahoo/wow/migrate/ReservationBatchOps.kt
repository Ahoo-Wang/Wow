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

package me.ahoo.wow.migrate

import com.mongodb.ErrorCategory
import com.mongodb.MongoBulkWriteException
import com.mongodb.client.MongoClient
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.Filters
import com.mongodb.client.model.InsertOneModel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.postgres.PostgresConnections
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationRows
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import org.bson.Document
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/** A reserved key identified by its [scope] and its [digest] in it ([ReservationScope.digestOf]). */
internal data class ReservationKeyRef(val scope: ReservationScope, val digest: String)

/** A [key] to give to [owner]. */
internal data class ReservationImport(val key: ReservationKeyRef, val owner: AggregateRef)

/**
 * Page-level batch read and import over a V10 [ReservationStore] (#7954):
 * - [findAll] reads the row of every key in [keys] of [type] that has one, in one round trip where supported;
 * - [importAll] gives every key in [entries] of [type] to its owner in one batch write, as [ReservationRows.import]
 *   does one, and answers who has each key then, in input order: its owner, or the other aggregate that holds it.
 */
internal interface ReservationBatchOps {
    suspend fun findAll(type: AggregateType, keys: List<ReservationKeyRef>): Map<ReservationKeyRef, ReservationRow>

    suspend fun importAll(type: AggregateType, entries: List<ReservationImport>): List<AggregateRef>
}

/**
 * Fallback [ReservationBatchOps] over any [ReservationStore] (used by in-memory stores and test doubles): one key at a
 * time, with at most [concurrency] in flight.
 */
internal class FallbackReservationBatchOps(store: ReservationStore, concurrency: Int) : ReservationBatchOps {
    private val rows = ReservationRows(store)
    private val permits = Semaphore(concurrency)

    override suspend fun findAll(
        type: AggregateType,
        keys: List<ReservationKeyRef>,
    ): Map<ReservationKeyRef, ReservationRow> = buildMap {
        eachOf(keys.distinct()) { key -> rows.read(key.scope, key.digest)?.let { key to it } }
            .filterNotNull().toMap(this)
    }

    override suspend fun importAll(type: AggregateType, entries: List<ReservationImport>): List<AggregateRef> =
        eachOf(entries) { rows.import(it.key.scope, it.key.digest, it.owner) }

    private suspend fun <T, R> eachOf(items: List<T>, op: suspend (T) -> R): List<R> = coroutineScope {
        items.map { async { permits.withPermit { op(it) } } }.awaitAll()
    }
}

/**
 * [ReservationBatchOps] in a database, over the table or collection [store] keeps a type's rows in: [store] makes it,
 * and checks its format, before the first batch of a type. A key that has a row already when [importAll] inserts its own
 * is imported alone ([ReservationRows.import]): it may be the owner's already, or by its pending attempts, or another's.
 */
internal abstract class StoredReservationBatchOps(private val store: ReservationStore) : ReservationBatchOps {
    private val rows = ReservationRows(store)
    private val ensured = ConcurrentHashMap.newKeySet<AggregateType>()

    /** The texts of the rows [storage] has of [keys]. */
    protected abstract fun read(storage: String, keys: List<ReservationKeyRef>): List<Pair<ReservationKeyRef, String>>

    /** Inserts the rows of [entries] whose key has none in [storage]; the indices of the others. */
    protected abstract fun insert(storage: String, entries: List<ReservationImport>): Set<Int>

    override suspend fun findAll(
        type: AggregateType,
        keys: List<ReservationKeyRef>,
    ): Map<ReservationKeyRef, ReservationRow> {
        val distinct = keys.distinct()
        if (distinct.isEmpty()) {
            return emptyMap()
        }
        val storage = storageOf(type)
        return blocking { read(storage, distinct) }
            .associate { (key, text) -> key to ReservationRow.of(key.scope, text) }
    }

    override suspend fun importAll(type: AggregateType, entries: List<ReservationImport>): List<AggregateRef> {
        if (entries.isEmpty()) {
            return emptyList()
        }
        val storage = storageOf(type)
        val present = blocking { insert(storage, entries) }
        return entries.mapIndexed { index, entry ->
            if (index in present) rows.import(entry.key.scope, entry.key.digest, entry.owner) else entry.owner
        }
    }

    /** Where the rows of [type] are, made and checked by [store] once. */
    private suspend fun storageOf(type: AggregateType): String {
        if (type !in ensured) {
            val scope = ReservationScope.of(type, ReservationScope.SYSTEM_TENANT, ENSURE_NAMESPACE)
            store.read(scope, scope.digestOf(ENSURE_KEY))
            ensured += type
        }
        return reservationStorageName(type)
    }

    private companion object {
        const val ENSURE_NAMESPACE = "_ensure"
        const val ENSURE_KEY = "_"
    }
}

/**
 * [StoredReservationBatchOps] on MongoDB, in the documents of `MongoReservationStore`: a page is one `$in` read, and
 * one unordered `bulkWrite` of inserts, whose duplicate keys are the ones that have a row.
 */
internal class MongoReservationBatchOps(client: MongoClient, databaseName: String, store: ReservationStore) :
    StoredReservationBatchOps(store) {
    private val database = MongoDatabases.of(client, databaseName)

    override fun read(storage: String, keys: List<ReservationKeyRef>): List<Pair<ReservationKeyRef, String>> {
        val byId = keys.associateBy { idOf(it) }
        return database.getCollection(storage).find(Filters.`in`(ID, byId.keys)).cursor().use { rows ->
            rows.asSequence()
                .map { byId.getValue(it.get(ID, Document::class.java)) to it.getString(RESERVATION) }
                .toList()
        }
    }

    override fun insert(storage: String, entries: List<ReservationImport>): Set<Int> {
        val inserts = entries.map { (key, owner) ->
            InsertOneModel(
                Document(ID, idOf(key))
                    .append("tenant_id", key.scope.tenantId)
                    .append("key_digest", key.digest)
                    .append(RESERVATION, ReservationRow.imported(owner)),
            )
        }
        try {
            database.getCollection(storage).bulkWrite(inserts, BulkWriteOptions().ordered(false))
        } catch (bulk: MongoBulkWriteException) {
            if (bulk.writeConcernError != null ||
                bulk.writeErrors.any { ErrorCategory.fromErrorCode(it.code) != ErrorCategory.DUPLICATE_KEY }
            ) {
                throw bulk
            }
            return bulk.writeErrors.mapTo(HashSet()) { it.index }
        }
        return emptySet()
    }

    private fun idOf(key: ReservationKeyRef): Document =
        Document("t", key.scope.tenantId).append("n", key.scope.namespace).append("k", key.digest)

    private companion object {
        const val ID = "_id"
        const val RESERVATION = "reservation"
    }
}

/**
 * [StoredReservationBatchOps] on PostgreSQL, in the rows of `PostgresReservationStore`: a page is one `JOIN unnest(...)`
 * read, and one `INSERT ... ON CONFLICT DO NOTHING` batch, where a key that has a row inserts none.
 */
internal class PostgresReservationBatchOps(private val dataSource: DataSource, store: ReservationStore) :
    StoredReservationBatchOps(store) {
    override fun read(storage: String, keys: List<ReservationKeyRef>): List<Pair<ReservationKeyRef, String>> {
        val sql = """
            SELECT k.at, r.reservation
            FROM "$storage" r
            JOIN unnest(?::text[], ?::text[], ?::text[]) WITH ORDINALITY AS k(tenant_id, namespace, key_digest, at)
              ON r.tenant_id = k.tenant_id AND r.namespace = k.namespace AND r.key_digest = k.key_digest
        """.trimIndent()
        return PostgresConnections.use(dataSource) { connection ->
            connection.prepareStatement(sql).use { query ->
                listOf<(ReservationKeyRef) -> String>({ it.scope.tenantId }, { it.scope.namespace }, { it.digest })
                    .forEachIndexed { index, column ->
                        query.setArray(index + 1, connection.createArrayOf("text", keys.map(column).toTypedArray()))
                    }
                query.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            add(keys[rows.getInt(1) - 1] to rows.getString(2))
                        }
                    }
                }
            }
        }
    }

    override fun insert(storage: String, entries: List<ReservationImport>): Set<Int> {
        val sql = """
            INSERT INTO "$storage" (tenant_id, namespace, key_digest, reservation)
            VALUES (?, ?, ?, ?)
            ON CONFLICT (tenant_id, namespace, key_digest) DO NOTHING
        """.trimIndent()
        val counts = PostgresConnections.use(dataSource) { connection ->
            connection.prepareStatement(sql).use { insert ->
                entries.forEach { (key, owner) ->
                    insert.setString(1, key.scope.tenantId)
                    insert.setString(2, key.scope.namespace)
                    insert.setString(3, key.digest)
                    insert.setString(4, ReservationRow.imported(owner))
                    insert.addBatch()
                }
                insert.executeBatch()
            }
        }
        return entries.indices.filterTo(HashSet()) { counts[it] != 1 }
    }
}

/**
 * The MongoDB collection name and PostgreSQL table name of [type]'s reservations, matching `MongoNames.of` and
 * `PostgresIdentifiers.of` (`wow_reservation__<context>__<aggregate>`, cut and SHA-256 hashed at 63 chars).
 */
internal fun reservationStorageName(type: AggregateType): String {
    val raw = "$RESERVATION_PREFIX${NameRules.storagePart(type.context)}__${NameRules.storagePart(type.name)}"
    if (raw.length <= MAX_STORAGE_NAME_LENGTH) {
        return raw
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
    val hash = digest.joinToString("") { "%02x".format(Locale.ROOT, it) }.take(HASH_LENGTH)
    return raw.take(MAX_STORAGE_NAME_LENGTH - HASH_LENGTH - 1).trimEnd('_') + "_" + hash
}

private const val RESERVATION_PREFIX = "wow_reservation__"
private const val MAX_STORAGE_NAME_LENGTH = 63
private const val HASH_LENGTH = 8
