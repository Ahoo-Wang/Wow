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

package me.ahoo.wow.mongo.ledger

import com.mongodb.MongoException
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.CountOptions
import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.Sorts
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.Updates
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoIndexDefinition
import me.ahoo.wow.mongo.MongoTimeouts
import me.ahoo.wow.mongo.MongoUniqueKeys
import me.ahoo.wow.mongo.isDuplicateKey
import me.ahoo.wow.mongo.mapClosing
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.store.UnknownStoredValues
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.bson.Document
import org.bson.conversions.Bson
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The [FailureLedger] of one service on MongoDB (documentation/designs/04-subscriptions.md §2), in the service's
 * own database: one document per (subscription, aggregate) that is parked, or whose parking left something behind
 * ([MongoLedgerRemains]), keyed by a unique index on (service, subscription context, subscription, context, aggregate
 * name, tenant, id). The key starts with [service], the service the ledger is of, then the subscription's context and
 * name ([SubscriptionId]): services that share a database, and subscriptions of one name in two contexts, see and
 * modify only their own entries. The collection's layout is recorded as format [FORMAT] ([MongoFormat]); a collection
 * of another format is refused, not converted.
 *
 * Every write is one single-document operation: [replace] inserts if absent via a hinted `$setOnInsert` upsert
 * (under `ddl: none` the first insert makes sure of the key, [MongoUniqueKeys]), deletes under the two-field guard
 * `(parking_id, revision)`, or updates only the fields that changed between `before` and `after` under that same guard
 * (never touching `retry_spec` when unchanged, and updating known sub-fields in place when both specs are non-null so
 * unrecognized sub-fields written by a later minor survive); [hold] increments `revision` and raises `held_through` in
 * one `updateOne`. No collation is set: MongoDB then compares strings by their UTF-8 bytes, which is code point order,
 * so [list] pages in the order the contract asks for.
 *
 * Besides the key index, [TENANT_INDEX] on (service, subscription, tenant, then the key) answers a tenant's [list] in
 * its order, and [DUE_INDEX] on (service, subscription, partition, next attempt, then the key) answers [due] in its
 * order (partition ascending, next attempt ascending with `null` first, then the key), reading only due entries of the
 * requested partitions with no blocking sort, a subscription being its context and name.
 *
 * Calls run on [dispatcher], virtual threads by default.
 */
@InternalWowApi
class MongoFailureLedger(
    client: MongoClient,
    databaseName: String,
    private val collection: String = DEFAULT_COLLECTION,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** The service whose ledger this is: its entries alone are seen. */
    private val service: String = DEFAULT_SERVICE,
    /** How the store's collections and indexes are managed: created when missing by default. */
    private val ddl: Ddl = Ddl.AUTO,
    /** How long each of its calls may take (`wow.mongo.operation-timeout`, [MongoTimeouts]). */
    operationTimeout: Duration = MongoTimeouts.OPERATION,
) : FailureLedger {
    private val database = MongoDatabases.of(client, databaseName, operationTimeout)
    private val ledger: MongoCollection<Document> = database.getCollection(collection)

    /** The key an insert stands on, made sure of before the first insert under `ddl: none` or after a drop. */
    private val keys = MongoUniqueKeys(INDEXES, ddl)

    /**
     * Claims the collection's format ([MongoFormat]) and creates its indexes when missing: the key index, which also
     * serves [list]'s order and [count], [TENANT_INDEX] for a tenant's [list], and [DUE_INDEX] for [due].
     */
    fun createSchema() {
        MongoFormat.claim(database, collection, FORMAT, ddl)
        INDEXES.forEach { MongoFormat.index(ledger, it, ddl) }
    }

    override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? = dispatcher.mongo {
        ledger.find(keyFilter(subscription, ref)).first()?.let { entryOf(it) }
    }

    override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
        require(before != null || after != null) {
            "A replace names the entry it expects, the one it stores, or both."
        }
        if (before != null && after != null) {
            require(before.subscription == after.subscription && before.ref == after.ref) {
                "A replace cannot move a parked entry from (${before.subscription}, ${before.ref}) " +
                    "to (${after.subscription}, ${after.ref})."
            }
        }
        return when {
            before == null -> insert(after!!)
            after == null -> delete(before)
            else -> update(before, after)
        }
    }

    private suspend fun insert(after: ParkedAggregate): Boolean = dispatcher.mongo {
        keys.beforeWrite(ledger)
        val filter = keyFilter(after.subscription, after.ref)
        val fields = Document()
            .append(PARKING_ID, after.parkingId)
            .append(PARTITION, after.partition)
            .append(FROM_VERSION, after.fromVersion)
            .append(REASON, after.reason)
            .append(FAILED_AT, after.failedAt)
            .append(FROM_POSITION, after.fromPosition)
            .append(SKIP_ONLY, after.skipOnly)
            .append(RETRIES, after.retries)
            .append(LAST_RETRY_AT, after.lastRetryAt)
            .append(RETRY_SPEC, specOf(after.retrySpec))
            .append(RECOVERABLE, storedRecoverableOf(after))
            .append(REQUEST, storedRequestOf(after))
            .append(NEXT_ATTEMPT_AT, after.nextAttemptAt)
            .append(REVISION, after.revision)
        after.fromIncarnation?.let { fields.append(FROM_INCARNATION, it) }
        MongoLedgerRemains.appendTo(fields, after)
        val options = UpdateOptions().upsert(true).hintString(LEDGER_KEY)
        keys.hinted(ledger) {
            try {
                ledger.updateOne(filter, Document("\$setOnInsert", fields), options).upsertedId != null
            } catch (failure: MongoException) {
                if (!failure.isDuplicateKey()) throw failure
                false
            }
        }
    }

    private suspend fun delete(before: ParkedAggregate): Boolean = dispatcher.mongo {
        ledger.deleteOne(guardedKeyFilter(before)).deletedCount == 1L
    }

    private suspend fun update(before: ParkedAggregate, after: ParkedAggregate): Boolean {
        val updates = ArrayList<Bson>()
        appendPlacementUpdates(updates, before, after)
        appendRetryAndOperatorUpdates(updates, before, after)
        updates += MongoLedgerRemains.updates(before, after)
        if (before.revision != after.revision || updates.isEmpty()) {
            updates += Updates.set(REVISION, after.revision)
        }
        return dispatcher.mongo {
            ledger.updateOne(guardedKeyFilter(before), Updates.combine(updates)).matchedCount == 1L
        }
    }

    private fun appendPlacementUpdates(updates: MutableList<Bson>, before: ParkedAggregate, after: ParkedAggregate) {
        if (before.parkingId != after.parkingId) updates += Updates.set(PARKING_ID, after.parkingId)
        if (before.partition != after.partition) updates += Updates.set(PARTITION, after.partition)
        if (before.fromVersion != after.fromVersion) updates += Updates.set(FROM_VERSION, after.fromVersion)
        if (before.reason != after.reason) updates += Updates.set(REASON, after.reason)
        if (before.failedAt != after.failedAt) updates += Updates.set(FAILED_AT, after.failedAt)
        if (before.fromPosition != after.fromPosition) updates += Updates.set(FROM_POSITION, after.fromPosition)
        if (before.skipOnly != after.skipOnly) updates += Updates.set(SKIP_ONLY, after.skipOnly)
        if (before.fromIncarnation != after.fromIncarnation) {
            updates += after.fromIncarnation?.let { Updates.set(FROM_INCARNATION, it) }
                ?: Updates.unset(FROM_INCARNATION)
        }
    }

    private fun appendRetryAndOperatorUpdates(
        updates: MutableList<Bson>,
        before: ParkedAggregate,
        after: ParkedAggregate,
    ) {
        if (before.retries != after.retries) updates += Updates.set(RETRIES, after.retries)
        if (before.lastRetryAt != after.lastRetryAt) updates += Updates.set(LAST_RETRY_AT, after.lastRetryAt)
        if (before.retrySpec != after.retrySpec) appendRetrySpecUpdates(updates, before.retrySpec, after.retrySpec)
        if (before.recoverable != after.recoverable || before.unknownRecoverable != after.unknownRecoverable) {
            updates += Updates.set(RECOVERABLE, storedRecoverableOf(after))
        }
        if (before.request != after.request || before.unknownRequest != after.unknownRequest) {
            updates += Updates.set(REQUEST, storedRequestOf(after))
        }
        if (before.nextAttemptAt != after.nextAttemptAt) updates += Updates.set(NEXT_ATTEMPT_AT, after.nextAttemptAt)
    }

    private fun appendRetrySpecUpdates(
        updates: MutableList<Bson>,
        before: ParkedRetrySpec?,
        after: ParkedRetrySpec?,
    ) {
        when {
            after == null -> updates += Updates.set(RETRY_SPEC, null)
            before == null -> updates += Updates.set(RETRY_SPEC, specOf(after))
            else -> {
                // Dotted updates keep any unrecognized sub-fields written by a newer minor inside retry_spec.
                updates += Updates.set("$RETRY_SPEC.$MAX_RETRIES", after.maxRetries)
                updates += Updates.set("$RETRY_SPEC.$INITIAL_BACKOFF", after.initialBackoff.inWholeMilliseconds)
                updates += Updates.set("$RETRY_SPEC.$CLAIM_TTL", after.claimTtl.inWholeMilliseconds)
            }
        }
    }

    override suspend fun hold(subscription: SubscriptionId, ref: AggregateRef, through: Long): Boolean {
        require(through >= 0) { "A partition's sequence is never negative: $through." }
        val held = Updates.combine(Updates.inc(REVISION, 1L), MongoLedgerRemains.heldThrough(through))
        return dispatcher.mongo {
            val parking = Filters.and(keyFilter(subscription, ref), MongoLedgerRemains.IS_PARKED)
            ledger.updateOne(parking, held).matchedCount == 1L
        }
    }

    override suspend fun list(
        subscription: SubscriptionId,
        after: AggregateRef?,
        limit: Int,
        tenantId: String?,
    ): List<ParkedAggregate> = page(
        subscription,
        after,
        limit,
        listOfNotNull(tenantId?.let { Filters.eq(TENANT_ID, it) }, MongoLedgerRemains.IS_PARKED),
    )

    override suspend fun parkedSubscriptions(subscriptions: Collection<SubscriptionId>): Set<SubscriptionId> {
        if (subscriptions.isEmpty()) {
            return emptySet()
        }
        val byContext = subscriptions.groupBy({ it.context }, { it.name })
        return dispatcher.mongo {
            buildSet {
                byContext.forEach { (context, names) ->
                    val requested = names.toSet()
                    val filter = Filters.and(
                        Filters.eq(SERVICE, service),
                        Filters.eq(SUBSCRIPTION_CONTEXT, context),
                    )
                    ledger.distinct(SUBSCRIPTION, filter, String::class.java).forEach { name ->
                        if (name in requested) {
                            add(SubscriptionId(context, name))
                        }
                    }
                }
            }
        }
    }

    override suspend fun due(
        subscription: SubscriptionId,
        partitions: Collection<Int>,
        now: Long,
        after: DueCursor?,
        limit: Int,
    ): List<ParkedAggregate> {
        require(limit >= 1) { "A page holds at least one entry." }
        val sorted = partitions.asSequence().distinct().sorted().toList()
        if (sorted.isEmpty()) {
            return emptyList()
        }
        val filter = dueFilter(of(subscription), sorted, now, after) ?: return emptyList()
        return dispatcher.mongo {
            ledger.find(filter)
                .sort(DUE_SORT)
                .limit(limit)
                .mapClosing { entryOf(it) }
        }
    }

    override suspend fun count(subscription: SubscriptionId, max: Int): Int {
        require(max >= 1) { "At least one parked entry is counted." }
        return dispatcher.mongo {
            val parked = Filters.and(of(subscription) + MongoLedgerRemains.IS_PARKED)
            ledger.countDocuments(parked, CountOptions().limit(max)).toInt()
        }
    }

    /** Up to [limit] of [subscription]'s entries after [after] that [conditions] admit, in the ledger's order. */
    private suspend fun page(
        subscription: SubscriptionId,
        after: AggregateRef?,
        limit: Int,
        conditions: List<Bson>,
    ): List<ParkedAggregate> {
        require(limit >= 1) { "A page holds at least one entry." }
        val filter = Filters.and(
            of(subscription) +
                conditions +
                listOfNotNull(after?.let(::after)),
        )
        return dispatcher.mongo {
            ledger.find(filter)
                .sort(Sorts.ascending(CONTEXT, AGGREGATE_NAME, TENANT_ID, AGGREGATE_ID))
                .limit(limit)
                .mapClosing { entryOf(it) }
        }
    }

    /** The entries of the service's [subscription]: its context and its name. */
    private fun of(subscription: SubscriptionId): List<Bson> = listOf(
        Filters.eq(SERVICE, service),
        Filters.eq(SUBSCRIPTION_CONTEXT, subscription.context),
        Filters.eq(SUBSCRIPTION, subscription.name),
    )

    private fun keyFilter(subscription: SubscriptionId, ref: AggregateRef): Bson = Filters.and(
        of(subscription) + listOf(
            Filters.eq(CONTEXT, ref.type.context),
            Filters.eq(AGGREGATE_NAME, ref.type.name),
            Filters.eq(TENANT_ID, ref.tenantId),
            Filters.eq(AGGREGATE_ID, ref.id),
        ),
    )

    private fun guardedKeyFilter(before: ParkedAggregate): Bson = Filters.and(
        keyFilter(before.subscription, before.ref),
        Filters.eq(PARKING_ID, before.parkingId),
        Filters.eq(REVISION, before.revision),
    )

    /** The aggregates ordered after [ref]: the row comparison (context, name, tenant, id) > ref's, spelled out. */
    private fun after(ref: AggregateRef): Bson = Filters.or(afterBranches(ref))

    private fun entryOf(document: Document): ParkedAggregate {
        val storedRequest = document.getString(REQUEST)
        val request = storedRequest?.let { stored ->
            WireNames.entryOf<LedgerRequest>(stored).also { if (it == null) unknown.warn(REQUEST, stored) }
        }
        val storedRecoverable = document.getString(RECOVERABLE)
        val knownRecoverable = WireNames.entryOf<Recoverable>(storedRecoverable)
        val recoverable = knownRecoverable
            ?: Recoverable.UNKNOWN.also { unknown.warn(RECOVERABLE, storedRecoverable) }
        return ParkedAggregate(
            subscription = SubscriptionId(document.getString(SUBSCRIPTION_CONTEXT), document.getString(SUBSCRIPTION)),
            ref = AggregateType(document.getString(CONTEXT), document.getString(AGGREGATE_NAME))
                .ref(document.getString(TENANT_ID), document.getString(AGGREGATE_ID)),
            parkingId = document.getString(PARKING_ID),
            partition = document.getInteger(PARTITION),
            fromVersion = document.getInteger(FROM_VERSION),
            reason = document.getString(REASON),
            failedAt = document.getLong(FAILED_AT),
            fromPosition = document.getLong(FROM_POSITION),
            skipOnly = document.getBoolean(SKIP_ONLY),
            fromIncarnation = document.getString(FROM_INCARNATION),
            retries = document.getInteger(RETRIES),
            lastRetryAt = document.getLong(LAST_RETRY_AT),
            retrySpec = document.get(RETRY_SPEC, Document::class.java)?.let { spec ->
                ParkedRetrySpec(
                    maxRetries = spec.getInteger(MAX_RETRIES),
                    initialBackoff = spec.getLong(INITIAL_BACKOFF).milliseconds,
                    claimTtl = spec.getLong(CLAIM_TTL).milliseconds,
                )
            },
            recoverable = recoverable,
            request = request,
            nextAttemptAt = document.getLong(NEXT_ATTEMPT_AT),
            revision = document.getLong(REVISION),
            unknownRequest = storedRequest?.takeIf { request == null },
            unknownRecoverable = storedRecoverable.takeIf { knownRecoverable == null },
            parked = document.getBoolean(MongoLedgerRemains.PARKED),
            skipped = MongoLedgerRemains.skippedOf(document),
            awaited = MongoLedgerRemains.awaitedOf(document),
            heldThrough = document.getLong(MongoLedgerRemains.HELD_THROUGH),
        )
    }

    /** [spec] as a document: its retries and its durations in milliseconds; null for the subscription's. */
    private fun specOf(spec: ParkedRetrySpec?): Document? = spec?.let {
        Document(MAX_RETRIES, it.maxRetries)
            .append(INITIAL_BACKOFF, it.initialBackoff.inWholeMilliseconds)
            .append(CLAIM_TTL, it.claimTtl.inWholeMilliseconds)
    }

    private fun storedRecoverableOf(entry: ParkedAggregate): String =
        entry.unknownRecoverable ?: WireNames.of(entry.recoverable)

    private fun storedRequestOf(entry: ParkedAggregate): String? =
        entry.request?.let(WireNames::of) ?: entry.unknownRequest

    internal companion object {
        const val DEFAULT_COLLECTION = "wow_failure_ledger"

        /** The values of a later version this JVM's ledgers read, each warned of once. */
        internal val unknown = UnknownStoredValues(
            "the failure ledger",
            LoggerFactory.getLogger(UnknownStoredValues::class.java)::warn,
        )

        /** The service of a ledger built without one: a database of one service. */
        const val DEFAULT_SERVICE = ""

        /**
         * The layout version of the collection: an entry is keyed by service and by its subscription's context and
         * name (`subscription_context`), in the key and both indexes; it holds its partition, its next attempt and its
         * revision; an applied spec's claim TTL is `claim_ttl_millis`, an operator's request to retry `RETRY`;
         * `skip_only` is whether the source no longer holds what the entry is parked from; `parked` is whether it holds
         * its aggregate back, `held_through` how far, `skipped` and `awaited` what it keeps besides
         * ([MongoLedgerRemains]).
         */
        const val FORMAT = 1
        const val LEDGER_KEY = "ledger_key"
        const val TENANT_INDEX = "ledger_tenant"
        const val DUE_INDEX = "ledger_due"
        const val SERVICE = "service"
        const val SUBSCRIPTION_CONTEXT = "subscription_context"
        const val SUBSCRIPTION = "subscription"
        const val CONTEXT = "context"
        const val AGGREGATE_NAME = "aggregate"
        const val TENANT_ID = "tenant_id"
        const val AGGREGATE_ID = "aggregate_id"

        /** The parking instance's unique token ([ParkedAggregate.parkingId]). */
        const val PARKING_ID = "parking_id"
        const val FROM_VERSION = "from_version"
        const val REASON = "reason"
        const val FAILED_AT = "failed_at"
        const val FROM_POSITION = "from_position"

        /** The incarnation of the topic whose offset [FROM_POSITION] is: left out of an entry that has none. */
        const val FROM_INCARNATION = "from_incarnation"

        /** Whether the source no longer holds what the entry is parked from, a boolean every document has. */
        const val SKIP_ONLY = "skip_only"
        const val RETRIES = "retries"
        const val LAST_RETRY_AT = "last_retry_at"
        const val RETRY_SPEC = "retry_spec"
        const val MAX_RETRIES = "max_retries"
        const val INITIAL_BACKOFF = "initial_backoff_millis"
        const val CLAIM_TTL = "claim_ttl_millis"
        const val RECOVERABLE = "recoverable"
        const val REQUEST = "request"
        const val PARTITION = "partition"
        const val NEXT_ATTEMPT_AT = "next_attempt_at"

        /** The entry's revision ([ParkedAggregate.revision]), a long. */
        const val REVISION = "revision"

        /** The due scan's sort order: partition ascending, next attempt ascending (null first), then aggregate order. */
        private val DUE_SORT: Bson = Sorts.ascending(
            PARTITION,
            NEXT_ATTEMPT_AT,
            CONTEXT,
            AGGREGATE_NAME,
            TENANT_ID,
            AGGREGATE_ID,
        )

        /**
         * The collection's indexes: the key (one entry a subscription and aggregate), which also serves [list]'s
         * order and [count], [TENANT_INDEX] for a tenant's [list], and [DUE_INDEX] for [due].
         */
        val INDEXES = listOf(
            MongoIndexDefinition(
                Indexes.ascending(
                    SERVICE,
                    SUBSCRIPTION_CONTEXT,
                    SUBSCRIPTION,
                    CONTEXT,
                    AGGREGATE_NAME,
                    TENANT_ID,
                    AGGREGATE_ID,
                ),
                IndexOptions().unique(true).name(LEDGER_KEY),
            ),
            MongoIndexDefinition(
                Indexes.ascending(
                    SERVICE,
                    SUBSCRIPTION_CONTEXT,
                    SUBSCRIPTION,
                    TENANT_ID,
                    CONTEXT,
                    AGGREGATE_NAME,
                    AGGREGATE_ID,
                ),
                IndexOptions().name(TENANT_INDEX),
            ),
            MongoIndexDefinition(
                Indexes.ascending(
                    SERVICE,
                    SUBSCRIPTION_CONTEXT,
                    SUBSCRIPTION,
                    PARTITION,
                    NEXT_ATTEMPT_AT,
                    CONTEXT,
                    AGGREGATE_NAME,
                    TENANT_ID,
                    AGGREGATE_ID,
                ),
                IndexOptions().name(DUE_INDEX),
            ),
        )
    }
}
