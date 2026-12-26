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

package me.ahoo.wow.elasticsearch.snapshot

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.FieldValue
import co.elastic.clients.elasticsearch._types.Refresh
import co.elastic.clients.elasticsearch._types.SortOptions
import co.elastic.clients.elasticsearch._types.SortOrder
import co.elastic.clients.elasticsearch.core.SearchRequest
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.elasticsearch.ElasticsearchBulk
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider
import me.ahoo.wow.elasticsearch.ElasticsearchTimeouts
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.query.requireComplete
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.AGGREGATE_ID
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.LAST_EVENT_TIME
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.TENANT_ID
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.VERSION
import me.ahoo.wow.elasticsearch.whenShardReady
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRebuildContext
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * The [SnapshotStore] of one bounded context on Elasticsearch (documentation/designs/03-log-and-snapshot.md §3).
 *
 * Each aggregate type has its own index, `wow_snapshot__<context>__<aggregate>` ([ElasticsearchNames]),
 * holding one document per aggregate, its id the tenant and the aggregate id ([ElasticsearchNames.documentId]), laid
 * out as [ElasticsearchSnapshotDocuments] and [ElasticsearchSnapshotIndex] say. An aggregate type's index is an alias
 * of one concrete index ([ElasticsearchIndices]), made sure of the first time this store touches the type, as [ddl]
 * says ([ElasticsearchSnapshotIndexes]). Every write carries `require_alias`: a write to a missing alias is refused,
 * naming it, instead of having Elasticsearch create an index with a mapping it guesses. Under `auto` the next use
 * creates the pair again while its table has no record; one missing under its record was removed, and the store
 * serves it no more ([SnapshotRebuildStore]'s **A table removed under its record**).
 *
 * Every write is a whole document, guarded by the sequence number of the one it replaces (`if_seq_no`,
 * `if_primary_term`), or created only when there is none (`op_type=create`): the store reads the document in real
 * time, decides as the contract says (version, state revision, stale mark), and writes; a write another one beat is
 * refused by Elasticsearch and decided again. Concurrent saves therefore leave the highest version, and no write is a
 * partial update, which would have Elasticsearch rewrite the `_source` and lose the state's exact numbers.
 *
 * The claimed state revision of each index is a document of the snapshot table index ([ElasticsearchNames.snapshotTables]),
 * keyed by the snapshot index, guarded the same way and written over the record as read, so that a field a later
 * version added is kept ([ElasticsearchSnapshotTables.document]). Snapshot writes become visible to searches as
 * [refresh] says: within the index's refresh interval by default, or, with `wait_for`, once the write returns.
 * Internal `wow_snapshot_table` and `markStale` writes never refresh, and background rebuild [rewrite]s running under
 * [SnapshotRebuildContext] skip `wait_for` (live subscription rewrites keep [refresh]).
 */
@InternalWowApi
class ElasticsearchSnapshotStore internal constructor(
    private val client: ElasticsearchAsyncClient,
    private val names: ElasticsearchNames,
    private val context: String,
    private val ddl: Ddl = Ddl.AUTO,
    private val refresh: Refresh = Refresh.False,
    /** The store's configured name, which its warnings name. */
    private val store: String = ElasticsearchStoreProvider.TYPE,
    /** The target UTF-8 byte ceiling of one `_bulk` request; a single larger snapshot runs alone (#10754). */
    private val maxBulkBytes: Int = ElasticsearchBulk.DEFAULT_MAX_BYTES,
    /** Store operation timeout; [outdated] uses at least [OUTDATED_CLIENT_TIMEOUT] via [outdatedClient]. */
    private val operationTimeout: Duration = ElasticsearchTimeouts.OPERATION,
    /** Client used for [outdated] background scans, bounded at [OUTDATED_CLIENT_TIMEOUT] or [operationTimeout]. */
    private val outdatedClient: ElasticsearchAsyncClient = client,
) : SnapshotStore, SnapshotRebuildStore {
    init {
        require(maxBulkBytes >= 1) { "maxBulkBytes must be at least 1, was $maxBulkBytes." }
    }

    /** This store rewrites its snapshots in place: it is its own rebuild control plane. */
    override val rebuilds: SnapshotRebuildStore get() = this

    /**
     * Four with `refresh: wait_for`, whose every write returns only once the next refresh makes it visible: the
     * subscription then writes at most four batches a refresh interval, whatever the load, so it keeps as many in flight
     * as it did before the calls were merged across partitions. Otherwise a write returns once indexed, and the default
     * holds.
     */
    override val writesInFlight: Int
        get() = if (refresh == Refresh.WaitFor) WAIT_FOR_WRITES_IN_FLIGHT else SnapshotStore.DEFAULT_WRITES_IN_FLIGHT

    private val indexes =
        ElasticsearchSnapshotIndexes(ElasticsearchIndices(client), names, context, ddl, store, ::removedUnder)
    private val documents = ElasticsearchGuardedDocuments(client, refresh, indexes::forget)
    private val writer = ElasticsearchSnapshotWriter(client, documents, refresh, maxBulkBytes, indexes::forget)

    /**
     * Nothing to create up front: each aggregate type's index is created on its first use, since the store does not
     * know the context's aggregate types. Kept for the host, which calls it at startup.
     */
    fun createSchema() = Unit

    /** Makes sure of [aggregate]'s snapshot index, as the store's DDL mode says. */
    suspend fun createIndex(aggregate: String) {
        indexes.of(aggregate)
    }

    /** The refusal of a write to [index], whose alias does not exist. */
    private fun missingAlias(index: String) = MissingAliasException(index)

    /**
     * [write]'s answer, or [removed] when its write missed [aggregate]'s index and its table has a record ([missed]):
     * what the write would have written is the log's, which a refill from it writes again.
     */
    private suspend inline fun <T> unlessRemoved(aggregate: String, removed: T, write: () -> T): T = try {
        write()
    } catch (missing: MissingAliasException) {
        if (missed(aggregate)) removed else throw missing
    }

    /**
     * Whether [aggregate]'s index, which a call missed, was removed under its table's record, then served no more;
     * creating nothing, so that one with no record is created by its next use, as before. A store whose structures it
     * does not manage (`none`) does not ask, and its miss fails as it did. Told once, here.
     */
    private suspend fun missed(aggregate: String): Boolean {
        if (!ddl.checks) return false
        val removed = removedUnder(aggregate)
        val alias = names.snapshots(context, aggregate)
        if (removed) {
            indexes.removed(aggregate)
        } else if (ElasticsearchIndices(client).exists(alias)) {
            // Made again since the call missed it: by another node's renewal of the table, or its first claim.
            logger.info {
                "The Elasticsearch alias [$alias] of the store $store, which a call missed, was made again meanwhile by " +
                    "another node: it is served, and the call's failure stands."
            }
        } else if (ddl.creates) {
            logger.warn {
                "The Elasticsearch alias [$alias] of the store $store is missing, its index deleted under a running " +
                    "node: ddl auto creates it again at the next use, empty."
            }
        }
        return removed
    }

    /**
     * Whether [aggregate]'s table was removed under its record, which its record says from now on
     * ([SnapshotTable.removed]): the record read first, then the index, in the order
     * [ElasticsearchSnapshotTables.removedUnder] gives the reason for. The store reads the record itself, so that the mark
     * is written guarded by the very read that was checked: it lands only on that record. Beaten by another write of it
     * (a renewal, which makes the index before it resets the record, or another node's mark), it checks again, up to
     * [MAX_ATTEMPTS] times (#7956).
     */
    internal suspend fun removedUnder(aggregate: String): Boolean {
        val index = names.snapshotTables
        val alias = names.snapshots(context, aggregate)
        repeat(MAX_ATTEMPTS) {
            val checked = documents.read(index, alias) ?: return false
            val table = ElasticsearchSnapshotTables.tableOf(checked.source, alias, index, store)
            if (table.removed) return true
            if (ElasticsearchIndices(client).exists(alias)) return false
            val marked = ElasticsearchSnapshotTables.document(checked, table.copyWith(removed = true))
            if (documents.write(index, alias, marked, checked, refresh = Refresh.False)) {
                logger.warn {
                    "The Elasticsearch alias [$alias] of the store $store is missing under its table's record in " +
                        "[$index]: the snapshots it held were removed, and the store serves it no more."
                }
                return true
            }
        }
        error("The record [$alias] of [$index] kept changing over $MAX_ATTEMPTS attempts to mark it removed.")
    }

    override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
        checkContext(snapshot.ref)
        val aggregate = snapshot.ref.type.name
        val index = indexes.of(aggregate) ?: return SnapshotSaveOutcome.Refused
        val id = ElasticsearchNames.documentId(snapshot.ref)
        return unlessRemoved(aggregate, SnapshotSaveOutcome.Refused) {
            writer.saveOne(index, id, snapshot)
        }
    }

    /**
     * Saves [snapshots]: in the rounds [SnapshotSaveOutcome.rounds] gives, each round's snapshots read head metadata
     * via real-time `_mget` (reloading full `_source` only for the rare stale-mark case), decide each as [save]
     * decides, and write across aggregate types together in byte-bounded `_bulk` requests (normally one, split at
     * [maxBulkBytes]; earlier chunks may already be written if a later chunk fails, and a retry is idempotent by
     * version guard), each write guarded as [save] guards one (`if_seq_no`, `if_primary_term`, or `create`). The writes
     * another one beat (`409`) are read, decided and written again together. A write Elasticsearch refuses alone is
     * [SnapshotSaveOutcome.Failed]: refused as a value (`400`, `413`) with an [IllegalArgumentException], as a save
     * would throw, and one the cluster cannot take now (`429`, `503`) with a
     * [me.ahoo.wow.spi.StorageUnavailableException]. A type whose index cannot be made sure of (missing under
     * `ddl: validate`, a mapping the store does not hold) fails its own snapshots, each as its [save] would; the
     * cluster unavailable or at its capacity is thrown for the whole call.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever making sure of one type's schema throws is that type's (typeOwn).
    override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
        snapshots.forEach { checkContext(it.ref) }
        val outcomes = arrayOfNulls<SnapshotSaveOutcome>(snapshots.size)
        val refused = HashMap<String, Exception>()
        SnapshotSaveOutcome.rounds(snapshots).forEach { round ->
            val entries = ArrayList<ElasticsearchSnapshotWriter.PendingWrite>(round.size)
            round.groupBy { snapshots[it].ref.type.name }.forEach { (aggregate, positions) ->
                // A type whose index this call could not make sure of fails alone, as its save would.
                val index = try {
                    refused[aggregate]?.let { throw it }
                    indexes.of(aggregate)
                } catch (failure: Exception) {
                    refused[aggregate] = typeOwn(failure)
                    positions.forEach { outcomes[it] = SnapshotSaveOutcome.Failed(failure) }
                    return@forEach
                }
                if (index == null) {
                    positions.forEach { outcomes[it] = SnapshotSaveOutcome.Refused }
                } else {
                    positions.forEach { position ->
                        entries += ElasticsearchSnapshotWriter.PendingWrite(
                            position,
                            index,
                            ElasticsearchNames.documentId(snapshots[position].ref),
                        )
                    }
                }
            }
            if (entries.isNotEmpty()) {
                writer.saveRound(entries, snapshots, outcomes)
            }
        }
        // A write that missed its index, found removed under its table's record, wrote nothing the log does not hold.
        snapshots.indices.filter { (outcomes[it] as? SnapshotSaveOutcome.Failed)?.cause is MissingAliasException }
            .filter { snapshots[it].ref.type.name !in refused }
            .groupBy { snapshots[it].ref.type.name }
            .forEach { (aggregate, positions) ->
                if (missed(aggregate)) positions.forEach { outcomes[it] = SnapshotSaveOutcome.Refused }
            }
        return outcomes.map { checkNotNull(it) }
    }

    /**
     * [failure], making sure of one aggregate type's index in a batch ([saveAll]), as that type's own: a schema the
     * store refuses (a missing index under `ddl: validate`, a mapping it does not hold) fails the type's snapshots, as
     * each one's [save] would. The cluster unavailable or at its capacity fails the whole call instead, thrown as
     * [ElasticsearchFailures.translate] names it.
     */
    private fun typeOwn(failure: Exception): Exception {
        if (failure is CancellationException) throw failure
        val translated = ElasticsearchFailures.translate(failure)
        if (translated is StorageUnavailableException) throw translated
        return failure
    }

    override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
        checkContext(snapshot.ref)
        if (snapshot.version < before.version || before.epoch > snapshot.epoch) {
            return false
        }
        val aggregate = snapshot.ref.type.name
        val index = indexes.of(aggregate) ?: return false
        val id = ElasticsearchNames.documentId(snapshot.ref)
        return unlessRemoved(aggregate, false) {
            val stored = documents.read(index, id) ?: return@unlessRemoved false
            if (ElasticsearchSnapshotDocuments.tagOf(stored.source) != before) {
                return@unlessRemoved false
            }
            // Background rebuild scans explicitly refresh before scanning pending snapshots; skip wait-for stalls only
            // when called under SnapshotRebuildContext so live subscription mismatch rewrites still honor wait-for.
            val inBackgroundRebuild = currentCoroutineContext()[SnapshotRebuildContext.Key] != null
            val rewriteRefresh = if (refresh == Refresh.WaitFor && inBackgroundRebuild) Refresh.False else refresh
            documents.write(
                index,
                id,
                ElasticsearchSnapshotDocuments.written(snapshot, stored.source),
                stored,
                refresh = rewriteRefresh,
            )
        }
    }

    override suspend fun markStale(ref: AggregateRef): Boolean {
        checkContext(ref)
        val index = indexes.of(ref.type.name) ?: return false
        return unlessRemoved(ref.type.name, false) {
            documents.decide(
                index,
                ElasticsearchNames.documentId(ref),
                refresh = Refresh.False,
                decide = ElasticsearchSnapshotDecisions::markStaleOver,
            )
        }
    }

    override suspend fun load(ref: AggregateRef): SnapshotRecord? {
        checkContext(ref)
        val index = indexes.of(ref.type.name) ?: return null
        val stored = documents.read(index, ElasticsearchNames.documentId(ref)) ?: return null
        return ElasticsearchSnapshotDocuments.snapshot(ref.type, stored.source)
    }

    /**
     * Loads [refs] in real time: per aggregate type, one `GET` for a single ref or real-time `_mget` (normally one,
     * chunked/bisected when too large) for multiple refs, sequentially across types to bound connection usage.
     */
    override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> {
        if (refs.isEmpty()) return emptyMap()
        refs.forEach { checkContext(it) }
        val distinct = LinkedHashSet(refs)
        val found = LinkedHashMap<AggregateRef, SnapshotRecord>(distinct.size)
        distinct.groupBy { it.type }.forEach { (type, theirs) ->
            val index = indexes.of(type.name) ?: return@forEach
            val docs = if (theirs.size == 1) {
                listOf(documents.read(index, ElasticsearchNames.documentId(theirs.single())))
            } else {
                documents.readAll(index, theirs.map(ElasticsearchNames::documentId))
            }
            theirs.forEachIndexed { at, ref ->
                docs[at]?.let { ElasticsearchSnapshotDocuments.snapshot(type, it.source) }?.let { found[ref] = it }
            }
        }
        return found
    }

    /**
     * A search, which sees a write once a refresh made it searchable: a scan from the first (no [after]) refreshes the
     * index before it reads, so it lists every write that returned before it, and its pages after read what that refresh
     * made searchable at least ([SnapshotRebuildStore.pending]). It refreshes whatever this store's own `refresh`: the
     * writes it must see may be another node's, at another `refresh` (a rolling upgrade that sets `wait-for` with a
     * raised revision). The refresh needs the index privilege `maintenance` (or `manage`): refused, it fails naming the
     * index and the privilege. A refresh with a failed shard copy or a search that a shard did not answer fails too:
     * its page would end the scan.
     */
    override suspend fun pending(
        type: AggregateType,
        epoch: Int,
        after: AggregateRef?,
        limit: Int,
    ): List<PendingSnapshot> {
        require(type.context == context) { "$type is not in context $context." }
        require(limit >= 1) { "A page holds at least one ref." }
        val index = indexes.of(type.name) ?: return emptyList()
        val request = SearchRequest.of { search ->
            search.index(index)
                .query(ElasticsearchSnapshotDecisions.pendingAt(epoch))
                .size(limit)
                .allowPartialSearchResults(false)
                .trackTotalHits { it.enabled(false) }
                .source { it.filter { filter -> filter.includes(ElasticsearchSnapshotDecisions.PENDING_FIELDS) } }
                .sort(sort(TENANT_ID, SortOrder.Asc), sort(AGGREGATE_ID, SortOrder.Asc))
            after?.let { search.searchAfter(FieldValue.of(it.tenantId), FieldValue.of(it.id)) }
            search
        }
        val hits = unlessRemoved(type.name, emptyList()) {
            try {
                if (after == null) {
                    refreshed(index)
                }
                whenShardReady { client.search(request, ObjectNode::class.java).awaitElasticsearch() }
                    .requireComplete(timeout = null).hits().hits()
            } catch (failure: ElasticsearchException) {
                if (!ElasticsearchFailures.isIndexNotFound(failure)) throw failure
                indexes.forget(index)
                throw missingAlias(index)
            }
        }
        return hits.mapNotNull { it.source() }.map { ElasticsearchSnapshotDecisions.pendingOf(type, it) }
    }

    /** Refreshes [index], so a search sees every write that returned; a refusal for want of the privilege says so. */
    private suspend fun refreshed(index: String) {
        try {
            whenShardReady { client.indices().refresh { it.index(index) }.awaitElasticsearch() }.requireComplete(index)
        } catch (refused: ElasticsearchException) {
            if (!ElasticsearchFailures.hasStatus(refused, ElasticsearchFailures.FORBIDDEN)) throw refused
            throw StorageRefusedException(
                "Elasticsearch refused to refresh the snapshot index $index (${refused.error().type()}): an in-place " +
                    "rebuild refreshes it before each scan of its pending snapshots from the first at refresh: none, " +
                    "which needs the index privilege maintenance (or manage) on it. Grant it to the store's account.",
                refused,
            )
        }
    }

    override suspend fun table(type: AggregateType): SnapshotTable? {
        require(type.context == context) { "$type is not in context $context." }
        val index = indexes.tables()
        val id = names.snapshots(context, type.name)
        val stored = documents.read(index, id) ?: return null
        val table = ElasticsearchSnapshotTables.tableOf(stored.source, id, index, store)
        // A record says removed whatever is behind the alias now: an index put back is not served.
        if (table.removed) {
            indexes.removed(type.name)
            return table
        }
        // Renewed, by this node or another: served again.
        indexes.served(type.name)
        // Its index is made sure of once it has a record: one found missing records it removed, but not under `none`.
        val asked = ddl.checks && !indexes.ensured(type.name)
        if (indexes.of(type.name) == null) return table.copyWith(removed = true)
        // The alias asked, a removal mark that lost to a renewal meanwhile leaves the renewed record: read again.
        return if (asked) table(type) else table
    }

    override suspend fun prepare(type: AggregateType) {
        require(type.context == context) { "$type is not in context $context." }
        indexes.make(type.name)
    }

    override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean {
        require(type.context == context) { "$type is not in context $context." }
        val index = indexes.tables()
        val id = names.snapshots(context, type.name)
        val stored = documents.read(index, id)
        val current = stored?.source?.let { ElasticsearchSnapshotTables.tableOf(it, id, index, store) }
        if (current != before) {
            return false
        }
        val written = documents.write(
            index,
            id,
            ElasticsearchSnapshotTables.document(stored, after),
            stored,
            refresh = Refresh.False,
        )
        if (written) {
            if (after.removed) {
                indexes.removed(type.name)
            } else {
                indexes.served(type.name)
            }
        }
        return written
    }

    override suspend fun newest(type: AggregateType): SnapshotNewest {
        require(type.context == context) { "$type is not in context $context." }
        val index = names.snapshots(context, type.name)
        if (isRemovedPersisted(type.name, index)) {
            return SnapshotNewest.None
        }
        val request = SearchRequest.of { search ->
            search.index(index)
                .size(1)
                .allowPartialSearchResults(false)
                .trackTotalHits { it.enabled(false) }
                .sort(sort(LAST_EVENT_TIME, SortOrder.Desc), sort(VERSION, SortOrder.Desc))
        }
        val response = try {
            refreshForNewest(index)
            whenShardReady { client.search(request, ObjectNode::class.java).awaitElasticsearch() }
        } catch (failure: ElasticsearchException) {
            if (ElasticsearchFailures.isIndexNotFound(failure)) {
                return SnapshotNewest.None
            }
            throw failure
        }
        val failedShards = response.shards().failed().toInt()
        if (response.timedOut() || failedShards > 0) {
            throw StorageUnavailableException(
                "Newest snapshot search of [$index] was incomplete " +
                    "(timedOut=${response.timedOut()}, failedShards=$failedShards).",
            )
        }
        val source = response.hits().hits().firstOrNull()?.source() ?: return SnapshotNewest.None
        return SnapshotNewest.Found(ElasticsearchSnapshotDocuments.newestSnapshot(type, source))
    }

    override suspend fun outdated(type: AggregateType, fingerprint: String): Boolean {
        require(type.context == context) { "$type is not in context $context." }
        require(fingerprint.isNotBlank() && SnapshotRecord.WITHOUT !in fingerprint) {
            "A schema fingerprint is non-blank and carries no '${SnapshotRecord.WITHOUT}' suffix."
        }
        val index = names.snapshots(context, type.name)
        if (isRemovedPersisted(type.name, index)) {
            return false
        }
        val serverTimeoutMs = maxOf(
            OUTDATED_SERVER_TIMEOUT_MS,
            operationTimeout.inWholeMilliseconds - OUTDATED_TIMEOUT_MARGIN_MS,
        )
        val request = ElasticsearchSnapshotDecisions.outdatedSearch(index, fingerprint, serverTimeoutMs)
        val response = try {
            refreshForNewest(index)
            whenShardReady { outdatedClient.search(request, ObjectNode::class.java).awaitElasticsearch() }
        } catch (failure: ElasticsearchException) {
            if (ElasticsearchFailures.isIndexNotFound(failure)) {
                return false
            }
            throw failure
        }
        val failedShards = response.shards().failed().toInt()
        if (response.timedOut() || failedShards > 0) {
            throw StorageUnavailableException(
                "Outdated snapshot shape search of [$index] was incomplete " +
                    "(timedOut=${response.timedOut()}, failedShards=$failedShards).",
            )
        }
        return response.hits().hits().isNotEmpty()
    }

    /**
     * Whether [aggregate]'s table is recorded removed — in memory or in the persisted `wow_snapshot_table` registry —
     * read-only, without creating the registry index when missing.
     */
    private suspend fun isRemovedPersisted(aggregate: String, index: String): Boolean {
        if (indexes.isRemoved(aggregate)) {
            return true
        }
        val stored = documents.read(names.snapshotTables, index) ?: return false
        val table = ElasticsearchSnapshotTables.tableOf(stored.source, index, names.snapshotTables, store)
        if (table.removed) {
            indexes.removed(aggregate)
            return true
        }
        return false
    }

    /** Refreshes [index] before reading [newest]; ignores `403 FORBIDDEN` so read-only accounts still search. */
    private suspend fun refreshForNewest(index: String) {
        try {
            whenShardReady { client.indices().refresh { it.index(index) }.awaitElasticsearch() }.requireComplete(index)
        } catch (refused: ElasticsearchException) {
            if (ElasticsearchFailures.hasStatus(refused, ElasticsearchFailures.FORBIDDEN)) return
            throw refused
        }
    }

    private fun sort(field: String, order: SortOrder): SortOptions = SortOptions.of {
        it.field { sort -> sort.field(field).order(order) }
    }

    private fun checkContext(ref: AggregateRef) =
        require(ref.type.context == context) { "$ref is not in context $context." }

    internal companion object {
        /** [writesInFlight] with `refresh: wait_for`. */
        const val WAIT_FOR_WRITES_IN_FLIGHT = 4

        /** How many times a write is decided again before the store gives up: each retry means another write landed. */
        const val MAX_ATTEMPTS = 128

        /** Client timeout bound for background [outdated] shape scans (matching PG and MongoDB's 2 minutes). */
        val OUTDATED_CLIENT_TIMEOUT: Duration = 2.minutes

        private const val OUTDATED_SERVER_TIMEOUT_MS = 115_000L
        private const val OUTDATED_TIMEOUT_MARGIN_MS = 2_000L
    }
}

private val logger = KotlinLogging.logger {}

/** A write to [index], whose alias does not exist. */
internal class MissingAliasException(index: String) : IllegalStateException(ElasticsearchIndices.missingAlias(index))
