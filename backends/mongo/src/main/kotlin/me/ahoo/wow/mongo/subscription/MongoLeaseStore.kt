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

package me.ahoo.wow.mongo.subscription

import com.mongodb.MongoException
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.ReturnDocument
import com.mongodb.client.model.Sorts
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.Updates
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoIndexDefinition
import me.ahoo.wow.mongo.MongoTimeouts
import me.ahoo.wow.mongo.MongoUniqueKeys
import me.ahoo.wow.mongo.conditionalUpsert
import me.ahoo.wow.mongo.mapClosing
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.ExpiredMembers
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import me.ahoo.wow.spi.subscription.WowVersion
import org.bson.Document
import org.bson.conversions.Bson
import org.slf4j.LoggerFactory
import java.time.Clock
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The [LeaseStore] on MongoDB: one document per (service, group, partition) in `wow_lease`, the group's service and
 * name each a field of its own, and one per (service, membership, node), with the node's internal address and the
 * names of the lease groups it serves, in `wow_lease_member`, `membership` `''` for the service's own, each keyed by a
 * unique index.
 *
 * Every operation is one single-document write. An acquisition is a conditional upsert (see [conditionalUpsert])
 * whose filter admits only an expired lease or the acquirer's own, and whose pipeline update keeps the epoch when the
 * acquirer still holds the lease live and adds one otherwise. MongoDB re-evaluates the filter after a write conflict,
 * so concurrent acquisitions have exactly one winner. A release keeps the document with expiry 0, so the next
 * acquisition continues its epoch.
 *
 * Times come from [clock], so they are the calling node's: keep the TTL well above the nodes' clock skew. Calls run on
 * [dispatcher], virtual threads by default.
 *
 * An acquisition, a renewal and a heartbeat take at most the TTL they are given, never more than [operationTimeout]
 * ([LeaseStore]'s time bound): each of their round trips carries what is left of it as the driver's client-side
 * timeout, which, when it passes, closes the connection and fails the call as transient; the server may still apply
 * the write. Under `ddl: none` the first acquisition and the first heartbeat of a process first make sure of their
 * collection's key ([MongoUniqueKeys]), within the same bound: the listing, and a wait on another call's, take what is
 * left of it, and the expiry the call writes still counts from its start.
 *
 * A heartbeat also deletes the member records of its membership long expired ([LeaseStore.heartbeat],
 * [ExpiredMembers]): one `deleteMany` on the key's service and membership, at most once per TTL.
 */
@InternalWowApi
class MongoLeaseStore(
    client: MongoClient,
    databaseName: String,
    private val clock: Clock = Clock.systemUTC(),
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** How the store's collections and indexes are managed: created when missing by default. */
    private val ddl: Ddl = Ddl.AUTO,
    /** How long each of its calls may take (`wow.mongo.operation-timeout`, [MongoTimeouts]). */
    private val operationTimeout: Duration = MongoTimeouts.OPERATION,
    /** The version of Wow the member records carry: this node's ([WowVersion.CURRENT]); a test's own. */
    private val wowVersion: String? = WowVersion.CURRENT,
    /** The node's observer, told when the member records long expired cannot be deleted. */
    private val observer: Observer = Observer.NONE,
) : LeaseStore {
    private val database = MongoDatabases.of(client, databaseName, operationTimeout)
    private val leases: MongoCollection<Document> = database.getCollection(LEASES)
    private val members: MongoCollection<Document> = database.getCollection(MEMBERS)
    private val expired = ExpiredMembers(clock)

    /** The keys an acquisition and a heartbeat stand on, made sure of before their first write under `ddl: none`. */
    private val leaseKeys = MongoUniqueKeys(listOf(LEASE_INDEX), ddl)
    private val memberKeys = MongoUniqueKeys(listOf(MEMBER_INDEX), ddl)

    /** Creates the key indexes when missing. */
    fun createSchema() {
        MongoFormat.claim(database, LEASES, FORMAT, ddl)
        MongoFormat.claim(database, MEMBERS, FORMAT, ddl)
        MongoFormat.index(leases, LEASE_INDEX, ddl)
        MongoFormat.index(members, MEMBER_INDEX, ddl)
    }

    override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? =
        dispatcher.mongo {
            val deadline = Deadline(ttl)
            leaseKeys.beforeWrite(deadline.of(leases), deadline.left())
            // Liveness is read after the wait, so a lease that expired meanwhile is taken; the expiry stays the call's.
            val now = clock.millis()
            val takeable = Filters.and(
                leaseFilter(group, partition),
                Filters.or(Filters.lte(EXPIRES_AT, now), Filters.eq(OWNER, owner)),
            )
            val stillHeld = Document(
                "\$and",
                listOf(
                    Document("\$eq", listOf("$$OWNER", literal(owner))),
                    Document("\$gt", listOf("$$EXPIRES_AT", now)),
                ),
            )
            val nextEpoch = Document("\$add", listOf(Document("\$ifNull", listOf("$$EPOCH", 0L)), 1L))
            val take = listOf(
                Document(
                    "\$set",
                    Document(OWNER, literal(owner))
                        .append(EPOCH, Document("\$cond", listOf(stillHeld, "$$EPOCH", nextEpoch)))
                        .append(EXPIRES_AT, deadline.expiresAt),
                ),
            )
            leaseKeys.hinted(leases) {
                conditionalUpsert { upsert ->
                    deadline.of(leases).findOneAndUpdate(takeable, take, returnAfter(upsert))?.let { leaseOf(it) }
                }
            }
        }

    /**
     * Two round trips for every partition: the live leases [owner] holds are extended to one expiry,
     * then the leases at that expiry are read back. A node renews its leases one round at a time, so no other call of
     * [owner] sets the same expiry in between.
     */
    override suspend fun renew(
        group: LeaseGroup,
        partitions: Collection<Int>,
        owner: String,
        ttl: Duration
    ): List<Lease> {
        if (partitions.isEmpty()) {
            return emptyList()
        }
        return dispatcher.mongo {
            val deadline = Deadline(ttl)
            // No key check comes first: the call's start decides liveness too, as it did. A lease that expires while
            // the write waits for a connection is still counted live, on the side of keeping it.
            val now = deadline.startedAt
            val expiresAt = deadline.expiresAt
            val held = Filters.and(
                Filters.eq(SERVICE, group.service),
                Filters.eq(GROUP, group.name),
                Filters.`in`(PARTITION, partitions),
                Filters.eq(OWNER, owner)
            )
            deadline.of(leases)
                .updateMany(Filters.and(held, Filters.gt(EXPIRES_AT, now)), Updates.set(EXPIRES_AT, expiresAt))
            deadline.of(leases).find(Filters.and(held, Filters.eq(EXPIRES_AT, expiresAt)))
                .sort(Sorts.ascending(PARTITION))
                .mapClosing { leaseOf(it) }
        }
    }

    override suspend fun release(group: LeaseGroup, partition: Int, owner: String): Boolean = dispatcher.mongo {
        leases.updateOne(liveLeaseOf(group, partition, owner, clock.millis()), Updates.set(EXPIRES_AT, 0L))
            .matchedCount == 1L
    }

    override suspend fun owners(group: LeaseGroup): List<Lease> = dispatcher.mongo {
        leases.find(Filters.and(groupFilter(group), Filters.gt(EXPIRES_AT, clock.millis())))
            .sort(Sorts.ascending(PARTITION))
            .mapClosing { leaseOf(it) }
    }

    override suspend fun heartbeat(
        service: String,
        node: String,
        address: String,
        ttl: Duration,
        groups: Set<String>,
        membership: String,
    ): Member = dispatcher.mongo {
        val deadline = Deadline(ttl)
        memberKeys.beforeWrite(deadline.of(members), deadline.left())
        val expiresAt = deadline.expiresAt
        val sorted = groups.toSortedSet()
        memberKeys.hinted(members) {
            conditionalUpsert { upsert ->
                deadline.of(members).updateOne(
                    memberFilter(service, membership, node),
                    Updates.combine(
                        Updates.set(ADDRESS, address),
                        Updates.set(EXPIRES_AT, expiresAt),
                        Updates.set(GROUPS, sorted.toList()),
                        // A null is left out, as everywhere in Wow's documents.
                        wowVersion?.let { Updates.set(WOW_VERSION, it) } ?: Updates.unset(WOW_VERSION),
                    ),
                    UpdateOptions().upsert(upsert).hintString(MEMBER_KEY),
                )
            }
        }
        expired.due(service, membership, ttl)?.let { before ->
            deleteExpired(service, membership, before, deadline.of(members, expired.deleteBound(ttl)))
        }
        Member(service, node, address, expiresAt, sorted, wowVersion, membership)
    }

    /**
     * Deletes the member records of [membership] of [service] that expired before [before] ([LeaseStore.heartbeat]),
     * on [timed], within what is left of the heartbeat's bound and at most a quarter of its TTL. A delete that fails or
     * times out is given up, told to [observer] and logged at DEBUG: the heartbeat has written its record, and the next
     * due heartbeat deletes them.
     */
    private fun deleteExpired(service: String, membership: String, before: Long, timed: MongoCollection<Document>) {
        try {
            timed.deleteMany(Filters.and(membershipFilter(service, membership), Filters.lt(EXPIRES_AT, before)))
        } catch (failure: MongoException) {
            Fatals.fatalIn(failure)?.let { throw it }
            val target = if (membership.isEmpty()) service else "$service/$membership"
            observer.observed(NodeStepFailed.of(NodeStepFailed.Step.LEASE_CLEANUP, target, failure))
            log.debug(
                "Deleting the member records of {} [{}] expired before {} failed; a later heartbeat will.",
                service,
                membership,
                before,
                failure,
            )
        }
    }

    override suspend fun members(service: String, membership: String): List<Member> = dispatcher.mongo {
        // MongoDB compares strings by their UTF-8 bytes when no collation is set: node order is code point order.
        members.find(Filters.and(membershipFilter(service, membership), Filters.gt(EXPIRES_AT, clock.millis())))
            .sort(Sorts.ascending(NODE))
            .mapClosing {
                Member(
                    it.getString(SERVICE),
                    it.getString(NODE),
                    it.getString(ADDRESS),
                    it.getLong(EXPIRES_AT),
                    it.getList(GROUPS, String::class.java).orEmpty().toSortedSet(),
                    it.getString(WOW_VERSION),
                    it.getString(MEMBERSHIP),
                )
            }
    }

    override suspend fun leave(service: String, node: String, membership: String) {
        dispatcher.mongo { members.deleteOne(memberFilter(service, membership, node)) }
    }

    /**
     * The start of a lease call of [ttl] and its end: [ttl] from now, at most the store's operation timeout. Each round
     * trip of the call takes what is left of it ([of]), so a call of two round trips, or an upsert tried again, keeps
     * to it too.
     *
     * The expiry the call writes, [expiresAt], is counted from the call's start, read here on [clock] once, before
     * anything the call waits for (the key check under `ddl: none`): a lease or a member record that comes back after
     * a wait has that much less left, as [LeaseStore] states, and one that comes back after its TTL is expired on
     * arrival. What decides liveness (an expired lease to take, the caller's own still held) reads the clock after the
     * wait, so a lease that expired during it is taken.
     */
    private inner class Deadline(ttl: Duration) {
        private val bound = minOf(ttl, operationTimeout)
        private val started: TimeMark = TimeSource.Monotonic.markNow()

        /** The call's start on [clock], read once with [started]. */
        val startedAt: Long = clock.millis()

        /** The expiry the call writes: [ttl] from its start, whatever it waits for before its write. */
        val expiresAt: Long = startedAt + ttl.inWholeMilliseconds

        /**
         * [collection] whose next operation times out when this deadline passes; a deadline passed leaves it a
         * millisecond, which no round trip fits in.
         */
        fun <T : Any> of(collection: MongoCollection<T>): MongoCollection<T> {
            val left = (bound - started.elapsedNow()).inWholeMilliseconds
            return collection.withTimeout(left.coerceAtLeast(1), TimeUnit.MILLISECONDS)
        }

        /** What is left of this deadline: at least a millisecond, which no round trip fits in, once it passed. */
        fun left(): Duration = (bound - started.elapsedNow()).coerceAtLeast(1.milliseconds)

        /** [of], its operation also bounded by [cap]: a heartbeat's delete ([ExpiredMembers.deleteBound]). */
        fun <T : Any> of(collection: MongoCollection<T>, cap: Duration): MongoCollection<T> {
            val left = minOf(bound - started.elapsedNow(), cap).inWholeMilliseconds
            return collection.withTimeout(left.coerceAtLeast(1), TimeUnit.MILLISECONDS)
        }
    }

    private fun groupFilter(group: LeaseGroup): Bson =
        Filters.and(Filters.eq(SERVICE, group.service), Filters.eq(GROUP, group.name))

    private fun leaseFilter(group: LeaseGroup, partition: Int): Bson =
        Filters.and(groupFilter(group), Filters.eq(PARTITION, partition))

    private fun liveLeaseOf(group: LeaseGroup, partition: Int, owner: String, now: Long): Bson = Filters.and(
        leaseFilter(group, partition),
        Filters.eq(OWNER, owner),
        Filters.gt(EXPIRES_AT, now),
    )

    private fun membershipFilter(service: String, membership: String): Bson =
        Filters.and(Filters.eq(SERVICE, service), Filters.eq(MEMBERSHIP, membership))

    private fun memberFilter(service: String, membership: String, node: String): Bson =
        Filters.and(membershipFilter(service, membership), Filters.eq(NODE, node))

    private fun returnAfter(upsert: Boolean) =
        FindOneAndUpdateOptions().upsert(upsert).returnDocument(ReturnDocument.AFTER).hintString(LEASE_KEY)

    private fun leaseOf(document: Document) = Lease(
        group = LeaseGroup(document.getString(SERVICE), document.getString(GROUP)),
        partition = document.getInteger(PARTITION),
        owner = document.getString(OWNER),
        epoch = document.getLong(EPOCH),
        expiresAt = document.getLong(EXPIRES_AT),
    )

    private companion object {
        val log = LoggerFactory.getLogger(MongoLeaseStore::class.java)
        const val LEASES = "wow_lease"

        /** The layout version of both collections. */
        const val FORMAT = 1
        const val MEMBERS = "wow_lease_member"
        const val LEASE_KEY = "lease_key"
        const val MEMBER_KEY = "member_key"
        const val GROUP = "lease_group"

        /** A lease's service, a key field with its group and partition; a member's, with its membership and node. */
        const val SERVICE = "service"

        /** A member's membership within its service, a key field: `''` for the service's own ([Member.membership]). */
        const val MEMBERSHIP = "membership"

        /** A member's lease groups, each by its name within the member's service. */
        const val GROUPS = "groups"

        /** The member's version of Wow ([Member.wowVersion]), left out when none. */
        const val WOW_VERSION = "wow_version"
        const val PARTITION = "partition"
        const val OWNER = "owner"
        const val EPOCH = "epoch"
        const val EXPIRES_AT = "expires_at"
        const val NODE = "node"
        const val ADDRESS = "address"

        /**
         * The leases' key: one lease a (service, group, partition), so acquisitions of a free one have one winner.
         */
        val LEASE_INDEX = MongoIndexDefinition(
            Indexes.ascending(SERVICE, GROUP, PARTITION),
            IndexOptions().unique(true).name(LEASE_KEY),
        )

        /** The members' key: one record a (service, membership, node). */
        val MEMBER_INDEX = MongoIndexDefinition(
            Indexes.ascending(SERVICE, MEMBERSHIP, NODE),
            IndexOptions().unique(true).name(MEMBER_KEY),
        )

        /** A string in a pipeline that is never read as a field path, whatever it starts with. */
        fun literal(value: String) = Document("\$literal", value)
    }
}
