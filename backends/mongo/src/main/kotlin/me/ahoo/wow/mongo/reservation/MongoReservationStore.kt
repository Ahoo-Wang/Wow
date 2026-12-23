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

package me.ahoo.wow.mongo.reservation

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.ReturnDocument
import com.mongodb.client.model.Sorts
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.mongo.MongoShards
import me.ahoo.wow.mongo.MongoTimeouts
import me.ahoo.wow.mongo.conditionalUpsert
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.EXPIRES_AT
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.HOLDS
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.HOLD_ATTEMPT
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.KEY_DIGEST
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.KEY_TEXT
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.NATURAL
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.PREFIX
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.VERSION
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.abandonPipeline
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.alreadyConfirmed
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.confirmPipeline
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.keyFilter
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.knownHoldsFilter
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.needsConfirmFilter
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.ownerFilter
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.releasePipeline
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.requireOwnType
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.reservationOf
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.takeOverPipeline
import me.ahoo.wow.mongo.reservation.MongoReservationQueries.takePipeline
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationLookup
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import me.ahoo.wow.spi.schema.EnsuredOnce
import org.bson.Document
import java.time.Clock
import kotlin.time.Duration

/**
 * The [ReservationStore] on MongoDB (documentation/designs/01-programming-model.md §7): one collection
 * per aggregate type, `wow_reservation__<context>__<aggregate>` (the type is the unit of placement, so
 * its reservations follow its log's store), created with its format record on the type's first use. One
 * document per reserved key, `{_id: {t: tenant_id, n: namespace, k: key_digest}, tenant_id, key_digest,
 * aggregate: {tenant_id, id}, expires_at, holds, version}`: the key, by its digest ([ReservationScope.digestOf]), is the
 * `_id` (the system tenant is the empty string), its tenant and digest also plain fields, the shard key's; the owner is
 * of the collection's type. A null `expires_at` marks a confirmed reservation, `version` the owner's fact that last
 * confirmed it; a pending one expires at that epoch millisecond and is held by the attempts in `holds`, without a
 * version. Every operation finds a reservation by its key, so the collection has no index but the `_id`'s (and the
 * shard key's when sharded). The layout is format [FORMAT].
 *
 * **Sharded cluster**: with [MongoSharding.AUTO] on a mongos, each collection is sharded by
 * `(tenant_id, hashed key_digest)`, as the snapshots are. Every write's filter names the `_id` and the shard key's two fields,
 * so it routes to the one shard a key lives on, and the `_id`'s uniqueness on that shard holds the key unique across the
 * cluster.
 *
 * A reserve is a conditional upsert (see [conditionalUpsert]) whose filter admits only the key's owner: its pipeline
 * update adds the hold to the owner's reservation, confirmed (which stays confirmed) or pending, live or expired;
 * another owner's reservation, live or expired, is read and reported, never changed ([takeOver] replaces exactly the
 * expired one it names, its holds included). A confirm is a conditional upsert whose filter admits the key's owner or
 * an expired pending reservation (a null expiry never passes `$lte`). Of concurrent reservations of a free key exactly
 * one inserts it; the others hit the `_id` and then find it held. An abandon removes its hold in one update, which puts
 * a pending reservation's expiry back to that of the holds left, then deletes the reservation only while it is pending,
 * the owner's and without holds, so a hold added between the two keeps it. A release is one update, which keeps the
 * holds of later attempts or marks the reservation without holds pending and expired, then the same delete. A hold is a
 * subdocument of its fields, `{attempt, request_id, version, expires_at}`.
 * Expiry is judged by [clock], not by the database's clock, so it behaves the same in memory and here.
 *
 * Calls run on [dispatcher], virtual threads by default.
 */
@InternalWowApi
class MongoReservationStore(
    private val client: MongoClient,
    databaseName: String,
    private val clock: Clock = Clock.systemUTC(),
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** How the store's collections and indexes are managed: created when missing by default. */
    private val ddl: Ddl = Ddl.AUTO,
    /** Whether the store shards its collections on a sharded cluster. */
    sharding: MongoSharding = MongoSharding.AUTO,
    /** How long each of its calls may take (`wow.mongo.operation-timeout`, [MongoTimeouts]). */
    operationTimeout: Duration = MongoTimeouts.OPERATION,
) : ReservationStore {
    private val database = MongoDatabases.of(client, databaseName, operationTimeout)

    /**
     * Whether this store shards its collections: asked of the server once, as the store is built when its port opens,
     * so a server that cannot answer fails the start, and no first write waits on the round trip under a lock.
     */
    private val sharded: Boolean = sharding.shards(client, ddl)

    /** The collections whose format and indexes this store has made sure of, by aggregate type, each once. */
    private val ensured = EnsuredOnce<String, MongoCollection<Document>>()

    internal val coalescer = MongoReservationCoalescer()

    /** Bounded jittered backoff between contention retries; replaceable in unit tests. */
    @Volatile
    internal var retryBackoff: suspend (Int) -> Unit = { attempt ->
        delay(MongoReservationCoalescer.jitteredBackoffMillis(attempt))
    }

    /**
     * Nothing to create up front: each aggregate type's collection is created on its first use, since the store does
     * not know the aggregate types. Kept for the host, which calls it at startup.
     */
    fun createSchema() = Unit

    /** The collection of [type]'s reservations, its format claimed on first use. */
    private fun reservationsOf(type: AggregateType): MongoCollection<Document> = ensured.get(type.toString()) {
        val name = MongoNames.of(PREFIX, type.context, type.name)
        MongoFormat.claim(database, name, FORMAT, ddl)
        database.getCollection(name).also { collection ->
            refuseKeysAsText(collection)
            if (sharded) {
                // Sharded by tenant, then the hash of the key's digest, so the keys of a tenant spread over the shards.
                MongoShards.shardReservations(client, database, collection)
            } else if (ddl.checks) {
                MongoShards.checkReservations(database, collection)
            }
        }
    }

    /**
     * Refuses reservations a release candidate of Wow 10 wrote, in this format's number, with their keys as text: none
     * is found by its digest, so a key held there would be given to another. The oldest document tells, the first in
     * natural order, so the read costs the same however many there are.
     */
    private fun refuseKeysAsText(reservations: MongoCollection<Document>) {
        val oldest = reservations.find().sort(Sorts.ascending(NATURAL)).first() ?: return
        check(KEY_TEXT !in oldest || KEY_DIGEST in oldest) {
            "${reservations.namespace.collectionName} holds reserved keys as text, as a release candidate of Wow 10 " +
                "wrote them. This version finds a key by its digest, so a key held there would look free. What a " +
                "release candidate stored is not carried over: start from an empty database."
        }
    }

    override suspend fun reserve(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
        ttl: Duration,
    ): ReserveOutcome {
        require(ttl.isPositive()) { "A reservation's time to live is positive." }
        requireOwnType(scope, owner)
        return dispatcher.mongo {
            val reservations = reservationsOf(scope.type)
            val options = FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)
            // Refused without upsert because an abandon, release or confirm changed the key in between: reserve again.
            repeat(WRITE_ATTEMPTS) { retry ->
                if (retry > 0) {
                    retryBackoff(retry)
                }
                val now = clock.millis()
                val take = takePipeline(owner, ReservationHold(attempt, now + ttl.inWholeMilliseconds))
                val taken = conditionalUpsert { upsert ->
                    reservations.findOneAndUpdate(
                        Filters.and(keyFilter(scope, digest), ownerFilter(owner)),
                        take,
                        options.upsert(upsert),
                    )?.let { reservationOf(scope, digest, it) }
                }
                if (taken != null) {
                    return@mongo ReserveOutcome.Reserved(taken)
                }
                val holder = reservations.find(keyFilter(scope, digest)).first()
                    ?.let { reservationOf(scope, digest, it) }
                if (holder != null && holder.owner != owner) {
                    val outcome = if (holder.isLive(now)) {
                        ReserveOutcome.Held(holder)
                    } else {
                        ReserveOutcome.Expired(holder)
                    }
                    return@mongo outcome
                }
            }
            error("Reserving a key in $scope for $owner kept racing other writers.")
        }
    }

    override suspend fun takeOver(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
        ttl: Duration,
        expired: Reservation,
    ): Reservation? {
        require(ttl.isPositive()) { "A reservation's time to live is positive." }
        requireOwnType(scope, owner)
        val expiresAt = expired.expiresAt ?: return null
        return dispatcher.mongo {
            val now = clock.millis()
            if (expiresAt > now) {
                return@mongo null
            }
            // Match the reservation [expired] read on its owner, expiry and the four known fields of each hold
            // (ignoring any extra fields a later version added to a hold).
            val stillExpired = Filters.and(
                keyFilter(scope, digest),
                ownerFilter(expired.owner),
                Filters.eq(EXPIRES_AT, expiresAt),
                knownHoldsFilter(expired.holds),
            )
            val hold = ReservationHold(attempt, now + ttl.inWholeMilliseconds)
            val take = takeOverPipeline(owner, expired, hold)
            reservationsOf(scope.type).findOneAndUpdate(
                stillExpired,
                take,
                FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER),
            )?.let { reservationOf(scope, digest, it) }
        }
    }

    override suspend fun abandon(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
    ): Boolean = dispatcher.mongo {
        val reservations = reservationsOf(scope.type)
        val ofOwner = Filters.and(keyFilter(scope, digest), ownerFilter(owner))
        // One update, so that no hold is added between the removal and the expiry: a pending reservation expires
        // when the latest of the holds left does; a confirmed one has no expiry, and one without holds goes next.
        val removed = reservations.updateOne(
            Filters.and(ofOwner, Filters.eq(HOLD_ATTEMPT, attempt.id)),
            abandonPipeline(attempt),
        ).modifiedCount == 1L
        if (removed) {
            // A pending reservation left without holds is freed; a confirmed one stays.
            reservations.deleteOne(Filters.and(ofOwner, Filters.ne(EXPIRES_AT, null), Filters.size(HOLDS, 0)))
        }
        removed
    }

    override suspend fun confirm(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        version: Int,
    ): ConfirmOutcome {
        requireOwnType(scope, owner)
        return coalescer.confirm(scope, digest, owner, version) {
            confirmNow(scope, digest, owner, version)
        }
    }

    /**
     * Runs [confirm] against MongoDB without writing on an already-confirmed document:
     * 1. `findOneAndUpdate(needsConfirm, upsert = false)` updates pending, lower-version, hold-bearing, or expired
     *    another-owner documents in one round trip with no `DuplicateKeyError`.
     * 2. When nothing matched, reads the document: an already-confirmed owner at `>= version` with no holds at
     *    `<= version` answers [ConfirmOutcome.Confirmed] with zero writes and zero oplog entries; another owner's live
     *    reservation answers [ConfirmOutcome.Taken].
     * 3. Only when the document is absent (never reserved, or deleted concurrently) does it fall back to
     *    [conditionalUpsert] with `upsert = true`.
     */
    private suspend fun confirmNow(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        version: Int,
    ): ConfirmOutcome = dispatcher.mongo {
        val reservations = reservationsOf(scope.type)
        val confirm = confirmPipeline(owner, version)
        val noUpsert = FindOneAndUpdateOptions().upsert(false).returnDocument(ReturnDocument.AFTER)
        // A holder that went away between the update and the read is retried with bounded jittered backoff.
        repeat(WRITE_ATTEMPTS) { retry ->
            if (retry > 0) {
                retryBackoff(retry)
            }
            val now = clock.millis()
            val needsConfirm = needsConfirmFilter(scope, digest, owner, version, now)
            if (reservations.findOneAndUpdate(needsConfirm, confirm, noUpsert) != null) {
                return@mongo ConfirmOutcome.Confirmed
            }
            val holder = reservations.find(keyFilter(scope, digest)).first()?.let { reservationOf(scope, digest, it) }
            if (holder != null) {
                if (holder.alreadyConfirmed(owner, version)) {
                    return@mongo ConfirmOutcome.Confirmed
                }
                if (holder.owner != owner && holder.isLive(now)) {
                    return@mongo ConfirmOutcome.Taken(holder)
                }
                // Same owner changed in between or expired another-owner doc appeared: loop and update.
                return@repeat
            }
            val confirmable =
                Filters.and(keyFilter(scope, digest), Filters.or(ownerFilter(owner), Filters.lte(EXPIRES_AT, now)))
            val inserted = conditionalUpsert { upsert ->
                val options = FindOneAndUpdateOptions().upsert(upsert).returnDocument(ReturnDocument.AFTER)
                reservations.findOneAndUpdate(confirmable, confirm, options)
            }
            if (inserted != null) {
                return@mongo ConfirmOutcome.Confirmed
            }
        }
        error("Confirming a key in $scope for $owner kept racing other writers.")
    }

    override suspend fun release(scope: ReservationScope, digest: String, owner: AggregateRef, version: Int): Boolean =
        coalescer.release(scope, digest, owner, version) {
            releaseNow(scope, digest, owner, version)
        }

    private suspend fun releaseNow(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        version: Int,
    ): Boolean =
        dispatcher.mongo {
            val reservations = reservationsOf(scope.type)
            val ofOwner = Filters.and(keyFilter(scope, digest), ownerFilter(owner))
            // The owner's reservation pending, or confirmed at the version or below, that this release gives something
            // up of: its confirmation, or a hold of an attempt at the version or before.
            val releasable = Filters.and(
                ofOwner,
                Filters.or(Filters.ne(EXPIRES_AT, null), Filters.lte(VERSION, version)),
                Filters.or(Filters.eq(EXPIRES_AT, null), Filters.elemMatch(HOLDS, Filters.lte(VERSION, version))),
            )
            val released = reservations.updateOne(releasable, releasePipeline(version)).modifiedCount == 1L
            if (released) {
                reservations.deleteOne(Filters.and(ofOwner, Filters.ne(EXPIRES_AT, null), Filters.size(HOLDS, 0)))
            }
            released
        }

    override suspend fun find(scope: ReservationScope, digest: String): Reservation? = dispatcher.mongo {
        reservationsOf(scope.type).find(
            Filters.and(
                keyFilter(scope, digest),
                Filters.or(Filters.eq(EXPIRES_AT, null), Filters.gt(EXPIRES_AT, clock.millis())),
            ),
        ).first()?.let { reservationOf(scope, digest, it) }
    }

    override suspend fun lookup(scope: ReservationScope, digest: String): ReservationLookup = dispatcher.mongo {
        val now = clock.millis()
        val held = reservationsOf(scope.type).find(keyFilter(scope, digest)).first()
            ?.let { reservationOf(scope, digest, it) }
            ?: return@mongo ReservationLookup.Absent
        if (held.isLive(now)) ReservationLookup.Live(held) else ReservationLookup.Expired(held)
    }

    private companion object {
        /** The version of this layout: the collection has no owner index. */
        const val FORMAT = 1
        const val WRITE_ATTEMPTS = 8
    }
}
