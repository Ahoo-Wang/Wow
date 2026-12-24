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
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import org.bson.Document
import tools.jackson.databind.JsonNode
import java.security.MessageDigest
import java.sql.ResultSet
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/** A reserved key identified by its [scope] and its [digest] in it ([ReservationScope.digestOf]). */
internal data class ReservationKeyRef(val scope: ReservationScope, val digest: String)

/** A confirmed reservation to write for [owner] under [scope] and [digest]. */
internal data class ReservationConfirm(val scope: ReservationScope, val digest: String, val owner: AggregateRef)

/**
 * Page-level batch read and confirm over a V10 [ReservationStore] (#7954):
 * - [findAll] looks up every live reservation in [keys] of [type] in one round trip where supported;
 * - [confirmAll] confirms every entry in [entries] of [type] at [ReservationStore.UNVERSIONED] in one batch write,
 *   returning one [ConfirmOutcome] per entry in input order.
 */
internal interface ReservationBatchOps {
    suspend fun findAll(type: AggregateType, keys: List<ReservationKeyRef>): Map<ReservationKeyRef, Reservation>

    suspend fun confirmAll(type: AggregateType, entries: List<ReservationConfirm>): List<ConfirmOutcome>
}

/**
 * Fallback [ReservationBatchOps] over any [ReservationStore] (used by in-memory stores and test doubles):
 * delegates to [ReservationStore.find] and [ReservationStore.confirm] with at most [concurrency] calls in flight.
 */
internal class FallbackReservationBatchOps(
    private val store: ReservationStore,
    private val concurrency: Int,
) : ReservationBatchOps {
    override suspend fun findAll(
        type: AggregateType,
        keys: List<ReservationKeyRef>,
    ): Map<ReservationKeyRef, Reservation> {
        val distinct = keys.distinct()
        if (distinct.isEmpty()) {
            return emptyMap()
        }
        val permits = Semaphore(concurrency)
        val found = coroutineScope {
            distinct.map { ref -> async { permits.withPermit { ref to store.find(ref.scope, ref.digest) } } }.awaitAll()
        }
        return buildMap(found.size) {
            for ((ref, reservation) in found) {
                if (reservation != null) {
                    put(ref, reservation)
                }
            }
        }
    }

    override suspend fun confirmAll(
        type: AggregateType,
        entries: List<ReservationConfirm>,
    ): List<ConfirmOutcome> {
        if (entries.isEmpty()) {
            return emptyList()
        }
        val permits = Semaphore(concurrency)
        return coroutineScope {
            entries.map { entry ->
                async {
                    permits.withPermit {
                        store.confirm(entry.scope, entry.digest, entry.owner, ReservationStore.UNVERSIONED)
                    }
                }
            }.awaitAll()
        }
    }
}

/**
 * MongoDB batch reservation operations matching `MongoReservationStore`'s storage layout byte for byte (#7954):
 * - Ensures the type's collection, format record and sharding once via [store];
 * - [findAll] reads all live reservations of a page in one `_id: { $in: [...] }` query;
 * - [confirmAll] inserts confirmed documents in one unordered `bulkWrite`, falling back to [ReservationStore.confirm]
 *   only for indices that hit a duplicate-key error (an expired pending reservation, an own pending reservation, or a
 *   key already held by another owner).
 */
internal class MongoReservationBatchOps(
    client: MongoClient,
    databaseName: String,
    private val store: ReservationStore,
    private val clock: () -> Long = System::currentTimeMillis,
) : ReservationBatchOps {
    private val database = MongoDatabases.of(client, databaseName)
    private val ensured = ConcurrentHashMap.newKeySet<AggregateType>()

    override suspend fun findAll(
        type: AggregateType,
        keys: List<ReservationKeyRef>,
    ): Map<ReservationKeyRef, Reservation> {
        val distinct = keys.distinct()
        if (distinct.isEmpty()) {
            return emptyMap()
        }
        ensureType(type)
        val collectionName = reservationStorageName(type)
        val now = clock()
        val ids = distinct.map { idDocument(it.scope, it.digest) }
        val filter = Filters.and(
            Filters.`in`(ID_FIELD, ids),
            Filters.or(Filters.eq(EXPIRES_AT, null), Filters.gt(EXPIRES_AT, now)),
        )
        return blocking {
            val found = HashMap<ReservationKeyRef, Reservation>(distinct.size)
            database.getCollection(collectionName).find(filter).cursor().use { cursor ->
                while (cursor.hasNext()) {
                    val reservation = reservationOf(type, cursor.next())
                    found[ReservationKeyRef(reservation.scope, reservation.digest)] = reservation
                }
            }
            found
        }
    }

    override suspend fun confirmAll(
        type: AggregateType,
        entries: List<ReservationConfirm>,
    ): List<ConfirmOutcome> {
        if (entries.isEmpty()) {
            return emptyList()
        }
        ensureType(type)
        val collectionName = reservationStorageName(type)
        val models = entries.map { InsertOneModel(confirmDocument(it)) }
        val conflicted = blocking {
            val duplicates = LinkedHashSet<Int>()
            try {
                database.getCollection(collectionName).bulkWrite(models, BulkWriteOptions().ordered(false))
            } catch (bulk: MongoBulkWriteException) {
                if (bulk.writeConcernError != null ||
                    bulk.writeErrors.any { ErrorCategory.fromErrorCode(it.code) != ErrorCategory.DUPLICATE_KEY }
                ) {
                    throw bulk
                }
                bulk.writeErrors.forEach { duplicates += it.index }
            }
            duplicates
        }
        if (conflicted.isEmpty()) {
            return List(entries.size) { ConfirmOutcome.Confirmed }
        }
        return entries.mapIndexed { index, entry ->
            if (index !in conflicted) {
                ConfirmOutcome.Confirmed
            } else {
                store.confirm(entry.scope, entry.digest, entry.owner, ReservationStore.UNVERSIONED)
            }
        }
    }

    /** Ensures [type]'s collection, format record and sharding once through [store]. */
    private suspend fun ensureType(type: AggregateType) {
        if (type !in ensured) {
            val scope = ReservationScope.of(type, ReservationScope.SYSTEM_TENANT, ENSURE_NAMESPACE)
            store.find(scope, scope.digestOf(ENSURE_KEY))
            ensured += type
        }
    }

    private companion object {
        const val ID_FIELD = "_id"
        const val T = "t"
        const val N = "n"
        const val K = "k"
        const val TENANT_ID = "tenant_id"
        const val KEY_DIGEST = "key_digest"
        const val OWNER = "aggregate"
        const val ID = "id"
        const val EXPIRES_AT = "expires_at"
        const val HOLDS = "holds"
        const val ATTEMPT = "attempt"
        const val REQUEST_ID = "request_id"
        const val VERSION = "version"

        fun idDocument(scope: ReservationScope, digest: String): Document =
            Document(T, scope.tenantId).append(N, scope.namespace).append(K, digest)

        fun confirmDocument(entry: ReservationConfirm): Document = Document(
            ID_FIELD,
            idDocument(entry.scope, entry.digest)
        )
            .append(TENANT_ID, entry.scope.tenantId)
            .append(KEY_DIGEST, entry.digest)
            .append(OWNER, Document(TENANT_ID, entry.owner.tenantId).append(ID, entry.owner.id))
            .append(EXPIRES_AT, null)
            .append(HOLDS, emptyList<Any>())
            .append(VERSION, ReservationStore.UNVERSIONED)

        fun reservationOf(type: AggregateType, document: Document): Reservation {
            val id = document.get(ID_FIELD, Document::class.java)
            val scope = ReservationScope.of(type, id.getString(T), id.getString(N))
            val digest = id.getString(K)
            val owner = document.get(OWNER, Document::class.java)
            val holds = document.getList(HOLDS, Document::class.java).orEmpty().map { hold ->
                ReservationHold.of(
                    ReservationAttempt.of(
                        hold.getString(ATTEMPT),
                        hold.getString(REQUEST_ID),
                        hold.getInteger(VERSION),
                    ),
                    hold.getLong(EXPIRES_AT),
                )
            }
            return Reservation.of(
                scope = scope,
                digest = digest,
                owner = type.ref(owner.getString(TENANT_ID), owner.getString(ID)),
                expiresAt = document.getLong(EXPIRES_AT),
                holds = holds,
                version = document.getInteger(VERSION) ?: ReservationStore.UNVERSIONED,
            )
        }
    }
}

/**
 * PostgreSQL batch reservation operations matching `PostgresReservationStore`'s table layout byte for byte (#7954):
 * - Ensures the type's table and format record once via [store];
 * - [findAll] reads all live reservations of a page in one `JOIN unnest(...)` query;
 * - [confirmAll] inserts confirmed rows in one `INSERT ... ON CONFLICT DO NOTHING` JDBC batch, falling back to
 *   [ReservationStore.confirm] only for entries that did not insert (already existing or conflicting).
 */
internal class PostgresReservationBatchOps(
    private val dataSource: DataSource,
    private val store: ReservationStore,
    private val clock: () -> Long = System::currentTimeMillis,
) : ReservationBatchOps {
    private val ensured = ConcurrentHashMap.newKeySet<AggregateType>()

    override suspend fun findAll(
        type: AggregateType,
        keys: List<ReservationKeyRef>,
    ): Map<ReservationKeyRef, Reservation> {
        val distinct = keys.distinct()
        if (distinct.isEmpty()) {
            return emptyMap()
        }
        ensureType(type)
        val table = "\"${reservationStorageName(type)}\""
        val now = clock()
        val sql = """
            SELECT r.tenant_id, r.namespace, r.key_digest, r.aggregate_tenant_id, r.aggregate_id, r.expires_at, r.holds, r.version
            FROM $table r
            JOIN unnest(?::text[], ?::text[], ?::text[]) AS k(tenant_id, namespace, key_digest)
              ON r.tenant_id = k.tenant_id AND r.namespace = k.namespace AND r.key_digest = k.key_digest
            WHERE r.expires_at IS NULL OR r.expires_at > ?
        """.trimIndent()
        return blocking {
            val found = HashMap<ReservationKeyRef, Reservation>(distinct.size)
            PostgresConnections.use(dataSource) { connection ->
                val tenants = connection.createArrayOf("text", distinct.map { it.scope.tenantId }.toTypedArray())
                val namespaces = connection.createArrayOf("text", distinct.map { it.scope.namespace }.toTypedArray())
                val digests = connection.createArrayOf("text", distinct.map { it.digest }.toTypedArray())
                connection.prepareStatement(sql).use { query ->
                    query.setArray(1, tenants)
                    query.setArray(2, namespaces)
                    query.setArray(3, digests)
                    query.setLong(4, now)
                    query.executeQuery().use { rows ->
                        while (rows.next()) {
                            val reservation = reservationOf(type, rows)
                            found[ReservationKeyRef(reservation.scope, reservation.digest)] = reservation
                        }
                    }
                }
            }
            found
        }
    }

    override suspend fun confirmAll(
        type: AggregateType,
        entries: List<ReservationConfirm>,
    ): List<ConfirmOutcome> {
        if (entries.isEmpty()) {
            return emptyList()
        }
        ensureType(type)
        val table = "\"${reservationStorageName(type)}\""
        val sql = """
            INSERT INTO $table
                (tenant_id, namespace, key_digest, aggregate_tenant_id, aggregate_id, expires_at, holds, version)
            VALUES (?, ?, ?, ?, ?, NULL, '[]'::jsonb, 0)
            ON CONFLICT (tenant_id, namespace, key_digest) DO NOTHING
        """.trimIndent()
        val counts = blocking {
            PostgresConnections.use(dataSource) { connection ->
                connection.prepareStatement(sql).use { insert ->
                    entries.forEach { entry ->
                        insert.setString(1, entry.scope.tenantId)
                        insert.setString(2, entry.scope.namespace)
                        insert.setString(3, entry.digest)
                        insert.setString(4, entry.owner.tenantId)
                        insert.setString(5, entry.owner.id)
                        insert.addBatch()
                    }
                    insert.executeBatch()
                }
            }
        }
        return entries.mapIndexed { index, entry ->
            if (counts.getOrElse(index) { 0 } == 1) {
                ConfirmOutcome.Confirmed
            } else {
                store.confirm(entry.scope, entry.digest, entry.owner, ReservationStore.UNVERSIONED)
            }
        }
    }

    /** Ensures [type]'s table and format record once through [store]. */
    private suspend fun ensureType(type: AggregateType) {
        if (type !in ensured) {
            val scope = ReservationScope.of(type, ReservationScope.SYSTEM_TENANT, ENSURE_NAMESPACE)
            store.find(scope, scope.digestOf(ENSURE_KEY))
            ensured += type
        }
    }

    private companion object {
        const val ATTEMPT = "attempt"
        const val REQUEST_ID = "request_id"
        const val VERSION = "version"
        const val EXPIRES_AT = "expires_at"

        fun holdsOf(text: String): List<ReservationHold> {
            val holds = WowJson.mapper.readTree(text)
            return (0 until holds.size()).map { at -> holdOf(holds.get(at)) }
        }

        fun holdOf(hold: JsonNode): ReservationHold = ReservationHold.of(
            ReservationAttempt.of(
                hold.required(ATTEMPT).asString(),
                hold.required(REQUEST_ID).asString(),
                hold.required(VERSION).asInt(),
            ),
            hold.required(EXPIRES_AT).asLong(),
        )

        fun reservationOf(type: AggregateType, row: ResultSet): Reservation {
            val scope = ReservationScope.of(type, row.getString("tenant_id"), row.getString("namespace"))
            val digest = row.getString("key_digest")
            return Reservation.of(
                scope = scope,
                digest = digest,
                owner = type.ref(row.getString("aggregate_tenant_id"), row.getString("aggregate_id")),
                expiresAt = row.getObject("expires_at") as Long?,
                holds = holdsOf(row.getString("holds")),
                version = row.getInt("version"),
            )
        }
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
private const val ENSURE_NAMESPACE = "_ensure"
private const val ENSURE_KEY = "_"
