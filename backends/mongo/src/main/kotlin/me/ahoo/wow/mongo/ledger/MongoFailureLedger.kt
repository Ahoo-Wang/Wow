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

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.CountOptions
import com.mongodb.client.model.Filters
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.ReturnDocument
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
import me.ahoo.wow.mongo.UnknownStoredValues
import me.ahoo.wow.mongo.conditionalUpsert
import me.ahoo.wow.mongo.mapClosing
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.FailureLedgerBatch
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAmendment
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.amendByRevision
import me.ahoo.wow.spi.ledger.asAdopted
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.bson.Document
import org.bson.conversions.Bson
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The [FailureLedger] of one service on MongoDB (documentation/designs/04-subscriptions.md §2), in the service's
 * own database: one document per parked (subscription, aggregate), keyed by a unique index on (service, subscription
 * context, subscription, context, aggregate name, tenant, id). The key starts with [service], the service the ledger
 * is of, then the subscription's context and name ([SubscriptionId]): services that share a database, and
 * subscriptions of one name in two contexts, see and resolve only their own entries. The collection's layout is
 * recorded as format [FORMAT] ([MongoFormat]); a collection of another format is refused, not converted.
 *
 * Every write is one single-document operation. A park is a conditional upsert (see [conditionalUpsert]) whose filter
 * admits only a later stored from version, so concurrent or replayed parks converge on the earliest
 * without a transaction (under `ddl: none` the first park of a process first makes sure of the key,
 * [MongoUniqueKeys]); a repark is one `updateOne` without upsert, both setting the source position of a
 * Kafka-sourced subscription's entry, null for the log's; a resolve is one `findOneAndDelete`. A park
 * writes the retry state only when it inserts the document, at revision 0 (one pipeline update); an amendment with an
 * update of its own is one `findOneAndUpdate` returning the amended document at the next revision, its filter carrying
 * the revision read when it claims, takes or schedules, and any other one ([amendByRevision]) a read and an
 * `updateOne` of the whole entry whose filter carries the revision it read. No collation is set: MongoDB then
 * compares strings by their UTF-8 bytes, which is code point order, so [list] pages in the order the contract asks for.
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
) : FailureLedger, FailureLedgerBatch {
    private val database = MongoDatabases.of(client, databaseName, operationTimeout)
    private val ledger: MongoCollection<Document> = database.getCollection(collection)

    /** The key a park stands on, made sure of before the first park under `ddl: none`. */
    private val keys = MongoUniqueKeys(INDEXES, ddl)

    /**
     * Claims the collection's format ([MongoFormat]) and creates its indexes when missing: the key index, which also
     * serves [list]'s order and [count], [TENANT_INDEX] for a tenant's [list], and [DUE_INDEX] for [due].
     */
    fun createSchema() {
        MongoFormat.claim(database, collection, FORMAT, ddl)
        INDEXES.forEach { MongoFormat.index(ledger, it, ddl) }
    }

    /**
     * One pipeline update, so that a document it inserts takes [entry]'s retry state at revision 0, and one it
     * replaces keeps its retry state, takes the next revision and is no longer scheduled: a document is inserted when
     * it has no [RECOVERABLE], which every stored entry has.
     */
    override suspend fun park(entry: ParkedAggregate): Boolean = dispatcher.mongo {
        keys.beforeWrite(ledger)
        val earlier = Filters.and(keyFilter(entry.subscription, entry.ref), Filters.gt(FROM_VERSION, entry.fromVersion))
        val inserting = Document("\$eq", listOf(Document("\$type", "\$$RECOVERABLE"), "missing"))
        fun either(onInsert: Any?, onReplace: Any?) = Document("\$cond", listOf(inserting, onInsert, onReplace))
        fun kept(field: String, onInsert: Any?) = either(literal(onInsert), "\$$field")
        val placed = Document()
            .append(PARTITION, literal(entry.partition))
            .append(FROM_VERSION, literal(entry.fromVersion))
            .append(REASON, literal(entry.reason))
            .append(
                FAILED_AT,
                either(
                    literal(entry.failedAt),
                    Document(
                        "\$cond",
                        listOf(
                            Document("\$eq", listOf("\$$FAILED_AT", literal(entry.failedAt))),
                            Document("\$add", listOf("\$$FAILED_AT", 1L)),
                            literal(entry.failedAt),
                        ),
                    ),
                ),
            )
            .append(FROM_POSITION, literal(entry.fromPosition))
            .append(SKIP_ONLY, literal(entry.skipOnly))
            .append(FROM_INCARNATION, incarnationOf(entry))
            .append(RETRIES, kept(RETRIES, entry.retries))
            .append(LAST_RETRY_AT, kept(LAST_RETRY_AT, entry.lastRetryAt))
            .append(RETRY_SPEC, kept(RETRY_SPEC, specOf(entry.retrySpec)))
            .append(RECOVERABLE, kept(RECOVERABLE, WireNames.of(entry.recoverable)))
            // Merging an earlier version always replaces the standing parking, clearing any request left for it (#8988).
            .append(
                REQUEST,
                either(
                    literal(entry.request?.let(WireNames::of) ?: entry.unknownRequest),
                    null,
                ),
            )
            .append(NEXT_ATTEMPT_AT, either(literal(entry.nextAttemptAt), null))
            .append(REVISION, either(0L, Document("\$add", listOf(STORED_REVISION, 1L))))
        keys.hinted(ledger) {
            conditionalUpsert { upsert ->
                val options = UpdateOptions().upsert(upsert).hintString(LEDGER_KEY)
                val result = ledger.updateOne(earlier, listOf(Document("\$set", placed)), options)
                result.matchedCount > 0 || result.upsertedId != null
            }
        }
    }

    override suspend fun adopt(entry: ParkedAggregate): Boolean = dispatcher.mongo {
        keys.beforeWrite(ledger)
        val adopted = entry.asAdopted()
        val incomingRequest = adopted.request?.let(WireNames::of) ?: adopted.unknownRequest
        val incomingSpec = specOf(adopted.retrySpec)
        val filter = adoptFilter(adopted, incomingRequest, incomingSpec)
        val merged = adoptDocument(adopted, incomingRequest, incomingSpec)
        keys.hinted(ledger) {
            conditionalUpsert { upsert ->
                val options = UpdateOptions().upsert(upsert).hintString(LEDGER_KEY)
                val result = ledger.updateOne(filter, listOf(Document("\$set", merged)), options)
                result.matchedCount > 0 || result.upsertedId != null
            }
        }
    }

    private fun adoptFilter(adopted: ParkedAggregate, incomingRequest: String?, incomingSpec: Document?): Bson {
        val guards = ArrayList<Bson>(4)
        guards += Filters.gt(FROM_VERSION, adopted.fromVersion)
        if (incomingRequest != null) {
            guards += Filters.eq(REQUEST, null)
        }
        if (adopted.recoverable != Recoverable.UNKNOWN) {
            guards += Filters.eq(RECOVERABLE, UNKNOWN_RECOVERABLE)
        }
        if (incomingSpec != null) {
            guards += Filters.eq(RETRY_SPEC, null)
        }
        val guard = if (guards.size == 1) guards.single() else Filters.or(guards)
        return Filters.and(keyFilter(adopted.subscription, adopted.ref), guard)
    }

    private fun adoptDocument(adopted: ParkedAggregate, incomingRequest: String?, incomingSpec: Document?): Document {
        val inserting = Document("\$eq", listOf(Document("\$type", "\$$RECOVERABLE"), "missing"))
        val earlier = Document("\$gt", listOf("\$$FROM_VERSION", literal(adopted.fromVersion)))
        val takeIncoming = Document("\$or", listOf(inserting, earlier))
        fun place(field: String, incoming: Any?) = cond(takeIncoming, incoming, "\$$field")
        return Document()
            .append(PARTITION, place(PARTITION, literal(adopted.partition)))
            .append(FROM_VERSION, place(FROM_VERSION, literal(adopted.fromVersion)))
            .append(REASON, place(REASON, literal(adopted.reason)))
            .append(FAILED_AT, adoptedFailedAt(inserting, earlier, adopted.failedAt))
            .append(FROM_POSITION, place(FROM_POSITION, literal(adopted.fromPosition)))
            .append(SKIP_ONLY, place(SKIP_ONLY, literal(adopted.skipOnly)))
            .append(FROM_INCARNATION, place(FROM_INCARNATION, incarnationOf(adopted)))
            .append(RETRIES, place(RETRIES, literal(adopted.retries)))
            .append(LAST_RETRY_AT, place(LAST_RETRY_AT, literal(adopted.lastRetryAt)))
            .appendAdoptedOperatorState(adopted, incomingRequest, incomingSpec, inserting, earlier, takeIncoming)
            .append(REVISION, cond(inserting, 0L, Document("\$add", listOf(STORED_REVISION, 1L))))
    }

    private fun adoptedFailedAt(inserting: Document, earlier: Document, failedAt: Long): Document = cond(
        inserting,
        literal(failedAt),
        cond(
            earlier,
            cond(
                Document("\$eq", listOf("\$$FAILED_AT", literal(failedAt))),
                Document("\$add", listOf("\$$FAILED_AT", 1L)),
                literal(failedAt),
            ),
            "\$$FAILED_AT",
        ),
    )

    private fun Document.appendAdoptedOperatorState(
        adopted: ParkedAggregate,
        incomingRequest: String?,
        incomingSpec: Document?,
        inserting: Document,
        earlier: Document,
        takeIncoming: Document,
    ): Document {
        val incomingRecoverable = WireNames.of(adopted.recoverable)
        val storedHasRequest = Document("\$ne", listOf(Document("\$ifNull", listOf("\$$REQUEST", null)), null))
        val storedHasSpec = Document("\$ne", listOf(Document("\$ifNull", listOf("\$$RETRY_SPEC", null)), null))
        val earlierSpec = if (incomingSpec != null) literal(incomingSpec) else "\$$RETRY_SPEC"
        val earlierRecoverable =
            if (adopted.recoverable != Recoverable.UNKNOWN) literal(incomingRecoverable) else "\$$RECOVERABLE"
        val mergedNext = if (incomingRequest != null) literal(adopted.nextAttemptAt) else literal(null)
        return append(
            RETRY_SPEC,
            cond(
                inserting,
                literal(incomingSpec),
                cond(earlier, earlierSpec, cond(storedHasSpec, "\$$RETRY_SPEC", literal(incomingSpec))),
            ),
        ).append(
            RECOVERABLE,
            cond(
                inserting,
                literal(incomingRecoverable),
                cond(
                    earlier,
                    earlierRecoverable,
                    cond(
                        Document("\$eq", listOf("\$$RECOVERABLE", UNKNOWN_RECOVERABLE)),
                        literal(incomingRecoverable),
                        "\$$RECOVERABLE",
                    ),
                ),
            ),
        ).append(
            REQUEST,
            cond(
                takeIncoming,
                literal(incomingRequest),
                cond(storedHasRequest, "\$$REQUEST", literal(incomingRequest))
            ),
        ).append(
            NEXT_ATTEMPT_AT,
            cond(
                takeIncoming,
                literal(adopted.nextAttemptAt),
                cond(storedHasRequest, "\$$NEXT_ATTEMPT_AT", mergedNext)
            ),
        )
    }

    private fun cond(condition: Any, onTrue: Any?, onFalse: Any?): Document =
        Document("\$cond", listOf(condition, onTrue, onFalse))

    override suspend fun repark(entry: ParkedAggregate, from: Int, parking: Long?): Boolean = dispatcher.mongo {
        // A pipeline, so the request is kept only while the failure time is: one stage reads the entry as stored.
        val placed = Document()
            .append(PARTITION, literal(entry.partition))
            .append(FROM_VERSION, literal(entry.fromVersion))
            .append(REASON, literal(entry.reason))
            .append(FAILED_AT, literal(entry.failedAt))
            .append(FROM_POSITION, literal(entry.fromPosition))
            .append(SKIP_ONLY, literal(entry.skipOnly))
            .append(FROM_INCARNATION, incarnationOf(entry))
            .append(REQUEST, sameParking(entry.failedAt, "\$$REQUEST"))
            .append(NEXT_ATTEMPT_AT, null)
            .append(REVISION, Document("\$add", listOf(STORED_REVISION, 1L)))
        val filter = ofParking(inPartition(keyFilter(entry.subscription, entry.ref), from), parking)
        ledger.updateOne(filter, listOf(Document("\$set", placed))).matchedCount > 0
    }

    override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? = dispatcher.mongo {
        ledger.find(keyFilter(subscription, ref)).first()?.let { entryOf(it) }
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
        listOfNotNull(tenantId?.let { Filters.eq(TENANT_ID, it) })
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
        val filter = dueFilter(subscription, sorted, now, after) ?: return emptyList()
        return dispatcher.mongo {
            ledger.find(filter)
                .sort(DUE_SORT)
                .limit(limit)
                .mapClosing { entryOf(it) }
        }
    }

    /**
     * Prefix filter over [DUE_INDEX] for [subscription]'s due entries in [sorted] partitions up to [now] after
     * [after]; `null` when no partition in [sorted] can hold an entry after [after]. When [now] is
     * [ParkedAggregate.NEVER] and [after] is null, every `next_attempt_at` matches so the filter collapses to a single
     * tight prefix equality/in scan with no `$or`; otherwise every `$or` branch is a tight prefix equality + range
     * scan on [DUE_INDEX], so MongoDB merges them in [DUE_SORT] order with no blocking sort.
     */
    private fun dueFilter(
        subscription: SubscriptionId,
        sorted: List<Int>,
        now: Long,
        after: DueCursor?,
    ): Bson? {
        val prefix = of(subscription)
        val branches = if (after == null) {
            fullPartitionBranches(prefix, sorted, now)
        } else {
            samePartitionBranches(prefix, sorted, now, after) +
                fullPartitionBranches(prefix, sorted.filter { it > after.partition }, now)
        }
        return when (branches.size) {
            0 -> null
            1 -> branches.single()
            else -> Filters.or(branches)
        }
    }

    private fun fullPartitionBranches(prefix: List<Bson>, partitions: List<Int>, now: Long): List<Bson> {
        if (partitions.isEmpty()) {
            return emptyList()
        }
        val inParts = if (partitions.size == 1) {
            Filters.eq(PARTITION, partitions.single())
        } else {
            Filters.`in`(PARTITION, partitions)
        }
        if (now == ParkedAggregate.NEVER) {
            return listOf(Filters.and(prefix + inParts))
        }
        return listOf(
            Filters.and(prefix + listOf(inParts, Filters.eq(NEXT_ATTEMPT_AT, null))),
            Filters.and(prefix + listOf(inParts, Filters.lte(NEXT_ATTEMPT_AT, now))),
        )
    }

    private fun samePartitionBranches(
        prefix: List<Bson>,
        sorted: List<Int>,
        now: Long,
        after: DueCursor,
    ): List<Bson> {
        val at = after.nextAttemptAt
        if (after.partition !in sorted || at != null && at > now) {
            return emptyList()
        }
        val inSame = prefix + Filters.eq(PARTITION, after.partition)
        if (at == null) {
            val unscheduled = inSame + Filters.eq(NEXT_ATTEMPT_AT, null)
            return afterBranches(after.ref).map { Filters.and(unscheduled + it) } +
                Filters.and(inSame + Filters.lte(NEXT_ATTEMPT_AT, now))
        }
        val atTime = inSame + Filters.eq(NEXT_ATTEMPT_AT, at)
        val afterRef = afterBranches(after.ref).map { Filters.and(atTime + it) }
        return if (at < now) {
            val later = if (now == ParkedAggregate.NEVER) {
                listOf(Filters.gt(NEXT_ATTEMPT_AT, at))
            } else {
                listOf(Filters.gt(NEXT_ATTEMPT_AT, at), Filters.lte(NEXT_ATTEMPT_AT, now))
            }
            afterRef + Filters.and(inSame + later)
        } else {
            afterRef
        }
    }

    override suspend fun count(subscription: SubscriptionId, max: Int): Int {
        require(max >= 1) { "At least one parked entry is counted." }
        return dispatcher.mongo {
            ledger.countDocuments(Filters.and(of(subscription)), CountOptions().limit(max)).toInt()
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

    override suspend fun resolveAnywhere(
        subscription: SubscriptionId,
        ref: AggregateRef,
        parking: Long?,
    ): ParkedAggregate? =
        dispatcher.mongo {
            ledger.findOneAndDelete(ofParking(keyFilter(subscription, ref), parking))?.let { entryOf(it) }
        }

    override suspend fun resolve(
        subscription: SubscriptionId,
        ref: AggregateRef,
        partition: Int,
        parking: Long?,
        revision: Long?,
    ): ParkedAggregate? = dispatcher.mongo {
        val key = inPartition(keyFilter(subscription, ref), partition)
        ledger.findOneAndDelete(ofParking(revision?.let { at(key, it) } ?: key, parking))?.let { entryOf(it) }
    }

    /** [key] while its entry is parked in [partition]. */
    private fun inPartition(key: Bson, partition: Int): Bson = Filters.and(key, Filters.eq(PARTITION, partition))

    override suspend fun amend(
        subscription: SubscriptionId,
        ref: AggregateRef,
        amendment: ParkedAmendment,
    ): ParkedAggregate? {
        val key = keyFilter(subscription, ref)
        val (filter, update) = when (amendment) {
            is ParkedAmendment.ClaimRetry -> ofParking(at(key, amendment.revision), amendment.failedAt) to
                Updates.combine(Updates.inc(RETRIES, 1), Updates.set(LAST_RETRY_AT, amendment.at), UNSCHEDULED)

            is ParkedAmendment.MarkRecoverable -> ofParking(key, amendment.failedAt) to
                Updates.combine(Updates.set(RECOVERABLE, WireNames.of(amendment.recoverable)), UNSCHEDULED)

            is ParkedAmendment.Request -> ofParking(key, amendment.failedAt) to
                Updates.combine(Updates.set(REQUEST, WireNames.of(amendment.request)), UNSCHEDULED)
            is ParkedAmendment.Schedule -> ofParking(at(key, amendment.revision), amendment.failedAt) to
                Updates.set(NEXT_ATTEMPT_AT, amendment.at)
            // A claim schedules the entry for when it ends: the request stays, for what it asks to settle.
            is ParkedAmendment.ClaimRequest -> ofParking(at(key, amendment.revision), amendment.failedAt) to
                Updates.set(NEXT_ATTEMPT_AT, amendment.until)
            is ParkedAmendment.TakeRequest -> ofParking(at(key, amendment.revision), amendment.failedAt) to
                Updates.set(REQUEST, null)
            // The caller's statement of the entry's new state: its mark written as given, as a MarkRecoverable's.
            is ParkedAmendment.Restate -> ofParking(at(key, amendment.revision), amendment.parking) to Updates.combine(
                Updates.set(REASON, amendment.reason),
                Updates.set(FAILED_AT, amendment.failedAt),
                Updates.set(RETRIES, amendment.retries),
                Updates.set(LAST_RETRY_AT, amendment.lastRetryAt),
                Updates.set(RETRY_SPEC, specOf(amendment.retrySpec)),
                Updates.set(RECOVERABLE, WireNames.of(amendment.recoverable)),
                UNSCHEDULED,
            )
            // An operator's retry spec, sent for one entry at a time, and any amendment a later version adds.
            else -> return amendByRevision(amendment, { parked(subscription, ref) }, ::replace)
        }
        return dispatcher.mongo {
            ledger.findOneAndUpdate(
                filter,
                Updates.combine(update, NEXT_REVISION),
                FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER),
            )?.let { entryOf(it) }
        }
    }

    /**
     * Stores [amended]'s retry state while the stored entry is still [current] (its revision and failure time): the
     * generic path's write (#8969). Never overwrites where the entry is parked or why. One pipeline update, so that a
     * `recoverable` or a `request` a later version stored, which this one read as `unknown` or as an unknown request,
     * and any extra fields inside `retry_spec`, are kept ([keptRecoverable], [keptRequest], [keptRetrySpec]).
     */
    private suspend fun replace(amended: ParkedAggregate, current: ParkedAggregate): Boolean = dispatcher.mongo {
        val replaced = Document()
            .append(RETRIES, literal(amended.retries))
            .append(LAST_RETRY_AT, literal(amended.lastRetryAt))
            .append(RETRY_SPEC, keptRetrySpec(specOf(amended.retrySpec)))
            .append(RECOVERABLE, keptRecoverable(WireNames.of(amended.recoverable)))
            .append(REQUEST, keptRequest(amended.request?.let(WireNames::of) ?: amended.unknownRequest))
            .append(NEXT_ATTEMPT_AT, literal(amended.nextAttemptAt))
            .append(REVISION, literal(amended.revision))
        val filter = Filters.and(
            at(keyFilter(amended.subscription, amended.ref), current.revision),
            Filters.eq(FAILED_AT, current.failedAt),
        )
        ledger.updateOne(filter, listOf(Document("\$set", replaced))).matchedCount > 0
    }

    /** [key] at [revision]. */
    private fun at(key: Bson, revision: Long): Bson = Filters.and(key, Filters.eq(REVISION, revision))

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

    /** The aggregates ordered after [ref]: the row comparison (context, name, tenant, id) > ref's, spelled out. */
    private fun after(ref: AggregateRef): Bson = Filters.or(afterBranches(ref))

    /** The four disjoint prefix-equality + strict-greater branches of `(context, aggregate, tenant, id) > ref`. */
    private fun afterBranches(ref: AggregateRef): List<Bson> {
        val key = listOf(
            CONTEXT to ref.type.context,
            AGGREGATE_NAME to ref.type.name,
            TENANT_ID to ref.tenantId,
            AGGREGATE_ID to ref.id,
        )
        return key.indices.map { index ->
            val (field, value) = key[index]
            Filters.and(key.take(index).map { (equal, same) -> Filters.eq(equal, same) } + Filters.gt(field, value))
        }
    }

    private fun entryOf(document: Document): ParkedAggregate {
        val storedRequest = document.getString(REQUEST)
        val request = storedRequest?.let { stored ->
            WireNames.entryOf<LedgerRequest>(stored).also { if (it == null) unknown.warn(REQUEST, stored) }
        }
        return ParkedAggregate(
            subscription = SubscriptionId(document.getString(SUBSCRIPTION_CONTEXT), document.getString(SUBSCRIPTION)),
            ref = AggregateType(document.getString(CONTEXT), document.getString(AGGREGATE_NAME))
                .ref(document.getString(TENANT_ID), document.getString(AGGREGATE_ID)),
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
            // By their wire names; one this node does not know (a later version's) keeps the entry, read as nobody
            // said and as an unknown request (null in request, raw wire name in unknownRequest), kept as it is by the
            // write of the whole entry that writes back what was read (replace: keptRecoverable, keptRequest), and
            // warned of once.
            recoverable = document.getString(RECOVERABLE).let { stored ->
                WireNames.entryOf<Recoverable>(stored)
                    ?: Recoverable.UNKNOWN.also { unknown.warn(RECOVERABLE, stored) }
            },
            request = request,
            nextAttemptAt = document.getLong(NEXT_ATTEMPT_AT),
            revision = document.getLong(REVISION),
            unknownRequest = storedRequest?.takeIf { request == null },
        )
    }

    /** [spec] as a document: its retries and its durations in milliseconds; null for the subscription's. */
    private fun specOf(spec: ParkedRetrySpec?): Document? = spec?.let {
        Document(MAX_RETRIES, it.maxRetries)
            .append(INITIAL_BACKOFF, it.initialBackoff.inWholeMilliseconds)
            .append(CLAIM_TTL, it.claimTtl.inWholeMilliseconds)
    }

    internal companion object {
        const val DEFAULT_COLLECTION = "wow_failure_ledger"

        /** The values of a later version this JVM's ledgers read, each warned of once. */
        internal val unknown = UnknownStoredValues("the failure ledger")

        /** The service of a ledger built without one: a database of one service. */
        const val DEFAULT_SERVICE = ""

        /**
         * The layout version of the collection: an entry is keyed by service and by its subscription's context and
         * name (`subscription_context`), in the key and both indexes; it holds its partition, its next attempt and its
         * revision; an applied spec's claim TTL is `claim_ttl_millis`, an operator's request to retry `RETRY`;
         * `skip_only` is whether the source no longer holds what the entry is parked from.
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

        /** The entry's revision ([ParkedAggregate.revision]), a long. */
        const val REVISION = "revision"

        /** Clears the schedule: the owner looks at the entry again on its next scan. */
        val UNSCHEDULED: Bson = Updates.set(NEXT_ATTEMPT_AT, null)

        /** Gives the entry the next revision. */
        val NEXT_REVISION: Bson = Updates.inc(REVISION, 1L)

        /** Wire name of [Recoverable.UNKNOWN], the unset recoverability mark. */
        val UNKNOWN_RECOVERABLE: String = WireNames.of(Recoverable.UNKNOWN)

        /** In a pipeline update, the revision stored. */
        const val STORED_REVISION: String = "\$$REVISION"

        /** [value] as a pipeline update takes it as it is, never as an expression or a field path. */
        fun literal(value: Any?): Document = Document("\$literal", value)

        /** [entry]'s incarnation, or the removal of the field in a pipeline's `$set` when it has none. */
        fun incarnationOf(entry: ParkedAggregate): Any = entry.fromIncarnation?.let(::literal) ?: "\$\$REMOVE"

        /** In a pipeline update, [stored] while the entry stored fails at [failedAt], else null. */
        fun sameParking(failedAt: Long, stored: String): Document =
            Document("\$cond", listOf(Document("\$eq", listOf("\$$FAILED_AT", failedAt)), stored, null))

        /**
         * In a pipeline update, [spec] merged over any stored `retry_spec` document so fields a later version added
         * inside `retry_spec` survive a generic amendment; null clears the spec.
         */
        fun keptRetrySpec(spec: Document?): Document =
            if (spec == null) {
                literal(null)
            } else {
                Document(
                    "\$cond",
                    listOf(
                        Document("\$eq", listOf(Document("\$type", "\$$RETRY_SPEC"), "object")),
                        Document("\$mergeObjects", listOf("\$$RETRY_SPEC", literal(spec))),
                        literal(spec),
                    ),
                )
            }

        /**
         * In a pipeline update, [value] in place of the stored `recoverable` only when this version knows the stored
         * one: a later version's, which this one reads as `unknown`, is kept rather than written back as `unknown`.
         */
        fun keptRecoverable(value: String): Document = Document(
            "\$cond",
            listOf(
                Document("\$in", listOf("\$$RECOVERABLE", WireNames.namesOf<Recoverable>())),
                literal(value),
                "\$$RECOVERABLE",
            ),
        )

        /**
         * In a pipeline update, [value] in place of the stored `request` only when there is none or this version
         * knows it: a later version's, which this one reads as none, is kept rather than written back as none.
         */
        fun keptRequest(value: String?): Document = Document(
            "\$cond",
            listOf(
                Document(
                    "\$in",
                    listOf(Document("\$ifNull", listOf("\$$REQUEST", null)), WireNames.namesOf<LedgerRequest>() + null),
                ),
                literal(value),
                "\$$REQUEST",
            ),
        )

        /** [key], narrowed to the parking a write names by its failure time; any parking for null. */
        fun ofParking(key: Bson, failedAt: Long?): Bson =
            failedAt?.let { Filters.and(key, Filters.eq(FAILED_AT, it)) } ?: key
    }
}
