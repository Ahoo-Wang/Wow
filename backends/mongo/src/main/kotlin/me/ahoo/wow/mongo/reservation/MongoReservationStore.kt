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
import com.mongodb.client.model.Updates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
import org.bson.conversions.Bson
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The [ReservationStore] on MongoDB (documentation/designs/01-programming-model.md §7): one collection
 * per aggregate type, `wow_reservation__<context>__<aggregate>` (the type is the unit of placement, so
 * its reservations follow its log's store), created with its format record on the type's first use. One
 * document per reserved key, `{_id: {t: tenant_id, n: namespace, k: key}, tenant_id, key, aggregate: {tenant_id, id},
 * expires_at, holds, version}`: the key is the `_id` (the system tenant is the empty string), its tenant and key also
 * plain fields, the shard key's; the owner is of the collection's type. A null `expires_at` marks a confirmed
 * reservation, `version` the owner's fact that last confirmed it; a pending one expires at that epoch millisecond and
 * is held by the attempts in `holds`, without a version. Every operation finds a reservation by its key, so the
 * collection has no index but the `_id`'s (and the shard key's when sharded). The layout is format [FORMAT].
 *
 * **Sharded cluster**: with [MongoSharding.AUTO] on a mongos, each collection is sharded by
 * `(tenant_id, hashed key)`, as the snapshots are. Every write's filter names the `_id` and the shard key's two fields,
 * so it routes to the one shard a key lives on, and the `_id`'s uniqueness on that shard holds the key unique across the
 * cluster.
 *
 * A reserve is a conditional upsert (see [conditionalUpsert]) whose filter admits only the key's owner: its pipeline
 * update adds the hold to the owner's reservation, confirmed (which stays confirmed) or pending, live or expired;
 * another owner's reservation, live or expired, is read and reported, never changed ([takeOver] replaces exactly the
 * expired one it names, its holds included). A confirm is a conditional upsert whose filter admits the key's owner or
 * an expired pending reservation (a null expiry never passes `$lte`). Of concurrent reservations of a free key exactly
 * one inserts it; the others hit the `_id` and then find it held. An abandon pulls its hold, then deletes the
 * reservation only while it is pending, the owner's and without holds, so a hold added between the two keeps it. A
 * release is one update, which keeps the holds of later attempts or marks the reservation without holds pending and
 * expired, then the same delete. A hold is a subdocument of its fields, `{attempt, request_id, version, expires_at}`.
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

    /**
     * In-flight single-flight deduplication for concurrent [confirm] and [release] calls of the exact same
     * `(scope, key, owner, version, kind)`: eliminates the in-process race where `AttemptScope.afterAppend()` and
     * `ReservationSubscription.apply()` simultaneously send identical `findOneAndUpdate`/`updateOne` writes to the
     * same `_id` under `w: majority`.
     */
    private val inFlightConfirms = ConcurrentHashMap<OperationKey, CompletableDeferred<ConfirmOutcome>>()
    private val inFlightReleases = ConcurrentHashMap<OperationKey, CompletableDeferred<Boolean>>()

    /**
     * Short-lived bounded cache of keys recently confirmed or released by this store instance, invalidated immediately
     * on any local mutation ([reserve], [takeOver], [abandon], [confirm], [release]) of `(scope, key)`. Guarded by
     * striped monotonic mutation [stamps] so an in-flight `confirm`/`release` can never repopulate a stale entry after
     * a concurrent `reserve`/`takeOver`/`abandon`/newer `release` invalidated the key.
     */
    private val settled = ConcurrentHashMap<CacheKey, Settled>()
    private val stamps = AtomicLongArray(STAMP_STRIPES)

    /** Monotonic time source for [settled] expiration; replaceable in unit tests. */
    @Volatile
    internal var timeSource: TimeSource = TimeSource.Monotonic

    /** Bounded jittered backoff between contention retries; replaceable in unit tests. */
    @Volatile
    internal var retryBackoff: suspend (Int) -> Unit = { attempt ->
        delay(jitteredBackoffMillis(attempt))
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
            if (sharded) {
                // Sharded by tenant, then the key's hash, so the keys of a tenant spread over the shards.
                MongoShards.shardReservations(client, database, collection)
            } else if (ddl.checks) {
                MongoShards.checkReservations(database, collection)
            }
        }
    }

    override suspend fun reserve(
        scope: ReservationScope,
        key: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
        ttl: Duration,
    ): ReserveOutcome {
        require(ttl.isPositive()) { "A reservation's time to live is positive." }
        requireOwnType(scope, owner)
        val cacheKey = CacheKey(scope, key)
        invalidateSettled(cacheKey)
        return try {
            dispatcher.mongo {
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
                            Filters.and(keyFilter(scope, key), ownerFilter(owner)),
                            take,
                            options.upsert(upsert),
                        )?.let { reservationOf(scope, key, it) }
                    }
                    if (taken != null) {
                        return@mongo ReserveOutcome.Reserved(taken)
                    }
                    val holder = reservations.find(keyFilter(scope, key)).first()?.let { reservationOf(scope, key, it) }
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
        } finally {
            invalidateSettled(cacheKey)
        }
    }

    override suspend fun takeOver(
        scope: ReservationScope,
        key: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
        ttl: Duration,
        expired: Reservation,
    ): Reservation? {
        require(ttl.isPositive()) { "A reservation's time to live is positive." }
        requireOwnType(scope, owner)
        val expiresAt = expired.expiresAt ?: return null
        val cacheKey = CacheKey(scope, key)
        invalidateSettled(cacheKey)
        return try {
            dispatcher.mongo {
                val now = clock.millis()
                if (expiresAt > now) {
                    return@mongo null
                }
                // Match the reservation [expired] read on its owner, expiry and the four known fields of each hold
                // (ignoring any extra fields a later version added to a hold).
                val stillExpired = Filters.and(
                    keyFilter(scope, key),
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
                )?.let { reservationOf(scope, key, it) }
            }
        } finally {
            invalidateSettled(cacheKey)
        }
    }

    /**
     * Pipeline update for [takeOver]: another owner replaces `aggregate` and `holds` with its own; the same owner
     * leaves `aggregate` and every existing hold's extra fields untouched, merging the renewed hold's known fields into
     * its existing element or appending it when not present.
     */
    private fun takeOverPipeline(owner: AggregateRef, expired: Reservation, hold: ReservationHold): List<Document> {
        if (owner != expired.owner) {
            return listOf(
                Document(
                    "\$set",
                    Document(OWNER, ownerDocument(owner))
                        .append(EXPIRES_AT, hold.expiresAt)
                        .append(HOLDS, listOf(holdLiteral(hold)))
                        .append(VERSION, ReservationStore.UNVERSIONED),
                ),
            )
        }
        val earlierHolds = Document("\$ifNull", listOf("$$HOLDS", emptyList<Any>()))
        val attemptId = literal(hold.attempt.id)
        val holding = Document(
            "\$in",
            listOf(attemptId, Document("\$map", Document("input", earlierHolds).append("in", "\$\$this.$ATTEMPT"))),
        )
        val renewed = Document(
            "\$map",
            Document("input", earlierHolds).append(
                "in",
                cond(
                    Document("\$eq", listOf("\$\$this.$ATTEMPT", attemptId)),
                    Document("\$mergeObjects", listOf("\$\$this", holdLiteral(hold))),
                    "\$\$this",
                ),
            ),
        )
        val added = Document("\$concatArrays", listOf(earlierHolds, listOf(holdLiteral(hold))))
        return listOf(
            Document(
                "\$set",
                Document(EXPIRES_AT, hold.expiresAt)
                    .append(HOLDS, cond(holding, renewed, added))
                    .append(VERSION, ReservationStore.UNVERSIONED),
            ),
        )
    }

    private fun takePipeline(owner: AggregateRef, hold: ReservationHold): List<Document> {
        val sameOwner = sameOwner(owner)
        val confirmedBySame = Document("\$and", listOf(sameOwner, Document("\$eq", listOf("$$EXPIRES_AT", null))))
        val earlierHolds = Document("\$ifNull", listOf("$$HOLDS", emptyList<Any>()))
        val attemptId = literal(hold.attempt.id)
        val holding =
            Document(
                "\$in",
                listOf(attemptId, Document("\$map", Document("input", earlierHolds).append("in", "\$\$this.$ATTEMPT")))
            )
        // An attempt that holds the key already keeps its place, with the later of its expiries.
        val renewed = Document(
            "\$map",
            Document("input", earlierHolds).append(
                "in",
                cond(
                    Document("\$eq", listOf("\$\$this.$ATTEMPT", attemptId)),
                    Document(
                        "\$mergeObjects",
                        listOf(
                            "\$\$this",
                            Document(EXPIRES_AT, Document("\$max", listOf("\$\$this.$EXPIRES_AT", hold.expiresAt)))
                        ),
                    ),
                    "\$\$this",
                ),
            ),
        )
        val added = Document("\$concatArrays", listOf(earlierHolds, listOf(holdLiteral(hold))))
        return listOf(
            Document(
                "\$set",
                Document(OWNER, ownerDocument(owner))
                    .append(
                        EXPIRES_AT,
                        cond(
                            confirmedBySame,
                            null,
                            // The owner's pending one, live or expired, keeps the later expiry; a new one has none.
                            Document("\$max", listOf("$$EXPIRES_AT", hold.expiresAt)),
                        ),
                    )
                    // The owner's reservation, confirmed or pending, keeps its earlier holds and gains this one: an
                    // earlier attempt may have committed with the key, and a release by an earlier fact leaves the key
                    // to a later attempt; a new one has none.
                    .append(HOLDS, cond(holding, renewed, added)),
            ),
        )
    }

    override suspend fun abandon(
        scope: ReservationScope,
        key: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
    ): Boolean {
        val cacheKey = CacheKey(scope, key)
        invalidateSettled(cacheKey)
        return try {
            dispatcher.mongo {
                val reservations = reservationsOf(scope.type)
                val ofOwner = Filters.and(keyFilter(scope, key), ownerFilter(owner))
                val pulled = reservations.updateOne(
                    Filters.and(ofOwner, Filters.eq(HOLD_ATTEMPT, attempt.id)),
                    Updates.pull(HOLDS, Filters.eq(ATTEMPT, attempt.id)),
                ).modifiedCount == 1L
                if (pulled) {
                    // A pending reservation left without holds is freed; a confirmed one stays.
                    reservations.deleteOne(Filters.and(ofOwner, Filters.ne(EXPIRES_AT, null), Filters.size(HOLDS, 0)))
                }
                pulled
            }
        } finally {
            invalidateSettled(cacheKey)
        }
    }

    override suspend fun confirm(
        scope: ReservationScope,
        key: String,
        owner: AggregateRef,
        version: Int,
    ): ConfirmOutcome {
        requireOwnType(scope, owner)
        val cacheKey = CacheKey(scope, key)
        if (isSettled(cacheKey, SettledKind.CONFIRM, owner, version)) {
            return ConfirmOutcome.Confirmed
        }
        val opKey = OperationKey(scope, key, owner, version)
        while (true) {
            inFlightConfirms[opKey]?.let { existing ->
                try {
                    return existing.await()
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            val flight = CompletableDeferred<ConfirmOutcome>()
            if (inFlightConfirms.putIfAbsent(opKey, flight) != null) {
                continue
            }
            val stamp = stampOf(cacheKey)
            @Suppress("TooGenericExceptionCaught")
            return try {
                val outcome = confirmNow(scope, key, owner, version)
                if (outcome is ConfirmOutcome.Confirmed) {
                    recordSettledIfUnchanged(cacheKey, stamp, SettledKind.CONFIRM, owner, version)
                } else {
                    invalidateSettled(cacheKey)
                }
                inFlightConfirms.remove(opKey, flight)
                flight.complete(outcome)
                outcome
            } catch (failure: Throwable) {
                invalidateSettled(cacheKey)
                inFlightConfirms.remove(opKey, flight)
                flight.completeExceptionally(failure)
                throw failure
            } finally {
                inFlightConfirms.remove(opKey, flight)
            }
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
        key: String,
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
            val needsConfirm = needsConfirmFilter(scope, key, owner, version, now)
            if (reservations.findOneAndUpdate(needsConfirm, confirm, noUpsert) != null) {
                return@mongo ConfirmOutcome.Confirmed
            }
            val holder = reservations.find(keyFilter(scope, key)).first()?.let { reservationOf(scope, key, it) }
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
                Filters.and(keyFilter(scope, key), Filters.or(ownerFilter(owner), Filters.lte(EXPIRES_AT, now)))
            val inserted = conditionalUpsert { upsert ->
                val options = FindOneAndUpdateOptions().upsert(upsert).returnDocument(ReturnDocument.AFTER)
                reservations.findOneAndUpdate(confirmable, confirm, options)
            }
            if (inserted != null) {
                return@mongo ConfirmOutcome.Confirmed
            }
        }
        error("Confirming $key in $scope for $owner kept racing other writers.")
    }

    /**
     * Filter matching only a document that [confirm] must actually modify: the owner's document while pending, at a
     * lower/missing version, or still holding attempts at `<= version`; or another owner's expired pending document.
     */
    private fun needsConfirmFilter(
        scope: ReservationScope,
        key: String,
        owner: AggregateRef,
        version: Int,
        now: Long,
    ): Bson = Filters.and(
        keyFilter(scope, key),
        Filters.or(
            Filters.and(
                ownerFilter(owner),
                Filters.or(
                    Filters.ne(EXPIRES_AT, null),
                    Filters.lt(VERSION, version),
                    Filters.eq(VERSION, null),
                    Filters.elemMatch(HOLDS, Filters.lte(VERSION, version)),
                ),
            ),
            Filters.lte(EXPIRES_AT, now),
        ),
    )

    private fun Reservation.alreadyConfirmed(owner: AggregateRef, version: Int): Boolean =
        this.owner == owner &&
            confirmed &&
            this.version >= version &&
            holds.none { it.attempt.version <= version }

    /**
     * The owner's reservation confirmed at the greater of its version and [version]: of the owner's own, the holds of
     * attempts at later versions stay; another owner's expired pending one is taken without holds.
     */
    private fun confirmPipeline(owner: AggregateRef, version: Int): List<Document> {
        val later = Document(
            "\$filter",
            Document("input", Document("\$ifNull", listOf("$$HOLDS", emptyList<Any>())))
                .append("cond", Document("\$gt", listOf("\$\$this.$VERSION", version))),
        )
        return listOf(
            Document(
                "\$set",
                Document(OWNER, ownerDocument(owner))
                    .append(EXPIRES_AT, null)
                    .append(HOLDS, cond(sameOwner(owner), later, emptyList<Any>()))
                    // A pending reservation has none, so only the owner's own confirmed one keeps a greater version.
                    .append(VERSION, Document("\$max", listOf(Document("\$ifNull", listOf("$$VERSION", 0)), version))),
            ),
        )
    }

    override suspend fun release(scope: ReservationScope, key: String, owner: AggregateRef, version: Int): Boolean {
        val cacheKey = CacheKey(scope, key)
        if (version != ReservationStore.ANY_VERSION && isSettled(cacheKey, SettledKind.RELEASE, owner, version)) {
            return false
        }
        val opKey = OperationKey(scope, key, owner, version)
        while (true) {
            inFlightReleases[opKey]?.let { existing ->
                // Coalesce with the concurrent release; at most one caller reports true for the same release.
                try {
                    existing.await()
                    return false
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            val flight = CompletableDeferred<Boolean>()
            if (inFlightReleases.putIfAbsent(opKey, flight) != null) {
                continue
            }
            // Bump stamp before releasing so any concurrent older confirm cannot overwrite this release's cache state.
            val stamp = invalidateSettled(cacheKey)
            @Suppress("TooGenericExceptionCaught")
            return try {
                val released = releaseNow(scope, key, owner, version)
                if (released && version != ReservationStore.ANY_VERSION) {
                    recordSettledIfUnchanged(cacheKey, stamp, SettledKind.RELEASE, owner, version)
                } else {
                    invalidateSettled(cacheKey)
                }
                inFlightReleases.remove(opKey, flight)
                flight.complete(released)
                released
            } catch (failure: Throwable) {
                invalidateSettled(cacheKey)
                inFlightReleases.remove(opKey, flight)
                flight.completeExceptionally(failure)
                throw failure
            } finally {
                inFlightReleases.remove(opKey, flight)
            }
        }
    }

    private suspend fun releaseNow(scope: ReservationScope, key: String, owner: AggregateRef, version: Int): Boolean =
        dispatcher.mongo {
            val reservations = reservationsOf(scope.type)
            val ofOwner = Filters.and(keyFilter(scope, key), ownerFilter(owner))
            // The owner's reservation pending, or confirmed at the version or below, that this release gives something
            // up of: its confirmation, or a hold of an attempt at the version or before.
            val releasable = Filters.and(
                ofOwner,
                Filters.or(Filters.ne(EXPIRES_AT, null), Filters.lte(VERSION, version)),
                Filters.or(Filters.eq(EXPIRES_AT, null), Filters.elemMatch(HOLDS, Filters.lte(VERSION, version))),
            )
            val later = Document(
                "\$filter",
                Document("input", Document("\$ifNull", listOf("$$HOLDS", emptyList<Any>())))
                    .append("cond", Document("\$gt", listOf("\$\$this.$VERSION", version))),
            )
            // One update, so that an abandon of a later hold lands before or after it, never between two writes: the
            // holds of later attempts are kept, pending (a confirmed one expiring when the latest of them does), and a
            // reservation left without any is marked pending and expired, then deleted.
            val keep = listOf(
                Document("\$set", Document(HOLDS, later)),
                Document(
                    "\$set",
                    Document(
                        EXPIRES_AT,
                        cond(
                            Document("\$eq", listOf(Document("\$size", "$$HOLDS"), 0)),
                            RELEASED,
                            Document("\$ifNull", listOf("$$EXPIRES_AT", Document("\$max", "$$HOLDS.$EXPIRES_AT"))),
                        ),
                    ).append(VERSION, ReservationStore.UNVERSIONED),
                ),
            )
            val released = reservations.updateOne(releasable, keep).modifiedCount == 1L
            if (released) {
                reservations.deleteOne(Filters.and(ofOwner, Filters.ne(EXPIRES_AT, null), Filters.size(HOLDS, 0)))
            }
            released
        }

    private fun stripeOf(key: CacheKey): Int = key.hashCode() and (STAMP_STRIPES - 1)

    private fun stampOf(key: CacheKey): Long = stamps.get(stripeOf(key))

    private fun invalidateSettled(key: CacheKey): Long {
        val next = stamps.incrementAndGet(stripeOf(key))
        settled.remove(key)
        return next
    }

    private fun isSettled(key: CacheKey, kind: SettledKind, owner: AggregateRef, version: Int): Boolean {
        val cached = settled[key] ?: return false
        if (cached.at.elapsedNow() >= SETTLED_TTL) {
            settled.remove(key, cached)
            return false
        }
        return cached.kind == kind && cached.owner == owner && cached.version >= version
    }

    private fun recordSettledIfUnchanged(
        key: CacheKey,
        expectedStamp: Long,
        kind: SettledKind,
        owner: AggregateRef,
        version: Int,
    ) {
        if (stampOf(key) != expectedStamp) {
            return
        }
        if (settled.size >= MAX_SETTLED) {
            settled.entries.removeIf { it.value.at.elapsedNow() >= SETTLED_TTL }
            if (settled.size >= MAX_SETTLED) {
                settled.clear()
            }
        }
        settled.compute(key) { _, _ ->
            if (stampOf(key) == expectedStamp) Settled(kind, owner, version, timeSource.markNow()) else null
        }
    }

    private enum class SettledKind { CONFIRM, RELEASE }

    private data class CacheKey(val scope: ReservationScope, val key: String)

    private data class OperationKey(
        val scope: ReservationScope,
        val key: String,
        val owner: AggregateRef,
        val version: Int,
    )

    private class Settled(
        val kind: SettledKind,
        val owner: AggregateRef,
        val version: Int,
        val at: TimeMark,
    )

    override suspend fun find(scope: ReservationScope, key: String): Reservation? = dispatcher.mongo {
        reservationsOf(scope.type).find(
            Filters.and(
                keyFilter(scope, key),
                Filters.or(Filters.eq(EXPIRES_AT, null), Filters.gt(EXPIRES_AT, clock.millis())),
            ),
        ).first()?.let { reservationOf(scope, key, it) }
    }

    override suspend fun lookup(scope: ReservationScope, key: String): ReservationLookup = dispatcher.mongo {
        val now = clock.millis()
        val held = reservationsOf(scope.type).find(keyFilter(scope, key)).first()
            ?.let { reservationOf(scope, key, it) }
            ?: return@mongo ReservationLookup.Absent
        if (held.isLive(now)) ReservationLookup.Live(held) else ReservationLookup.Expired(held)
    }

    /**
     * The key's document: its `_id`, and the shard key's tenant and key, so a write routes to one shard and an upsert
     * inserts all three.
     */
    private fun keyFilter(scope: ReservationScope, key: String): Bson = Filters.and(
        Filters.eq(ID_FIELD, Document(T, scope.tenantId).append(N, scope.namespace).append(K, key)),
        Filters.eq(TENANT_ID, scope.tenantId),
        Filters.eq(KEY, key),
    )

    private fun ownerFilter(owner: AggregateRef): Bson = Filters.and(
        Filters.eq(OWNER_TENANT_ID, owner.tenantId),
        Filters.eq(OWNER_ID, owner.id),
    )

    private fun reservationOf(scope: ReservationScope, key: String, document: Document): Reservation {
        val owner = document.get(OWNER, Document::class.java)
        return Reservation(
            scope = scope,
            key = key,
            owner = scope.type.ref(owner.getString(TENANT_ID), owner.getString(ID)),
            expiresAt = document.getLong(EXPIRES_AT),
            holds = document.getList(HOLDS, Document::class.java).orEmpty().map(::holdOf),
            version = document.getInteger(VERSION) ?: ReservationStore.UNVERSIONED,
        )
    }

    private companion object {
        /** The version of this layout: the collection has no owner index. */
        const val FORMAT = 1
        const val WRITE_ATTEMPTS = 8
        const val MAX_SETTLED = 16_384
        val SETTLED_TTL: Duration = 10.seconds
        const val STAMP_STRIPES = 1_024
        const val MAX_BACKOFF_MILLIS = 25L

        /** Exponential backoff with full jitter in `[base, base * 2]`, bounded to `[1, 50]` ms. */
        fun jitteredBackoffMillis(retry: Int): Long {
            val base = (1L shl (retry - 1).coerceAtMost(5)).coerceAtMost(MAX_BACKOFF_MILLIS)
            return base + ThreadLocalRandom.current().nextLong(base + 1)
        }
        const val PREFIX = "wow_reservation"
        const val ID_FIELD = "_id"
        const val T = "t"
        const val N = "n"
        const val K = "k"
        const val TENANT_ID = "tenant_id"
        const val KEY = "key"

        /** The aggregate holding the key, `{tenant_id, id}`. */
        const val OWNER = "aggregate"
        const val ID = "id"
        const val OWNER_TENANT_ID = "$OWNER.$TENANT_ID"
        const val OWNER_ID = "$OWNER.$ID"
        const val EXPIRES_AT = "expires_at"
        const val HOLDS = "holds"
        const val ATTEMPT = "attempt"
        const val REQUEST_ID = "request_id"
        const val HOLD_ATTEMPT = "$HOLDS.$ATTEMPT"

        /** The expiry of a reservation a release left without holds, about to be deleted: pending and expired. */
        const val RELEASED = 0L
        const val VERSION = "version"

        fun requireOwnType(scope: ReservationScope, owner: AggregateRef) =
            require(owner.type == scope.type) { "$owner reserves keys of its own aggregate type only." }

        /** A string in a pipeline that is never read as a field path, whatever it starts with. */
        fun literal(value: String) = Document("\$literal", value)

        /** The owner's fields in a pipeline, literal whatever they start with. */
        fun ownerDocument(owner: AggregateRef) = Document(TENANT_ID, literal(owner.tenantId))
            .append(ID, literal(owner.id))

        fun cond(condition: Any, then: Any?, otherwise: Any?) = Document("\$cond", listOf(condition, then, otherwise))

        /** Whether the document is [owner]'s, in a pipeline. */
        fun sameOwner(owner: AggregateRef) = Document(
            "\$and",
            listOf(
                Document("\$eq", listOf("$$OWNER_TENANT_ID", literal(owner.tenantId))),
                Document("\$eq", listOf("$$OWNER_ID", literal(owner.id))),
            ),
        )

        /**
         * Matches `holds` projected to the four fields this version knows (`attempt`, `request_id`, `version`,
         * `expires_at`), in order, so extra fields a later version added to a hold do not break CAS matching.
         */
        fun knownHoldsFilter(expected: List<ReservationHold>): Bson {
            val projected = Document(
                "\$map",
                Document("input", Document("\$ifNull", listOf("$$HOLDS", emptyList<Any>())))
                    .append(
                        "in",
                        Document(ATTEMPT, "\$\$this.$ATTEMPT")
                            .append(REQUEST_ID, "\$\$this.$REQUEST_ID")
                            .append(VERSION, "\$\$this.$VERSION")
                            .append(EXPIRES_AT, "\$\$this.$EXPIRES_AT"),
                    ),
            )
            return Filters.expr(Document("\$eq", listOf(projected, expected.map(::holdLiteral))))
        }

        /** [hold]'s subdocument in a pipeline, its strings literal whatever they start with. */
        fun holdLiteral(hold: ReservationHold) = Document(ATTEMPT, literal(hold.attempt.id))
            .append(REQUEST_ID, literal(hold.attempt.requestId))
            .append(VERSION, hold.attempt.version)
            .append(EXPIRES_AT, hold.expiresAt)

        fun holdOf(document: Document) = ReservationHold(
            ReservationAttempt(
                document.getString(ATTEMPT),
                document.getString(REQUEST_ID),
                document.getInteger(VERSION)
            ),
            document.getLong(EXPIRES_AT),
        )
    }
}
