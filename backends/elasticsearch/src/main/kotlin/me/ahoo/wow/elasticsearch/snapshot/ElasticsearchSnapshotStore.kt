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
import co.elastic.clients.elasticsearch._types.query_dsl.Query
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.ElasticsearchIndexSettings
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.AGGREGATE_ID
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.STALE_VERSION
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.STATE_REVISION
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.TENANT_ID
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.VERSION
import me.ahoo.wow.elasticsearch.whenShardReady
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import tools.jackson.databind.node.ObjectNode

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
 * version added is kept ([ElasticsearchSnapshotTables.document]). Writes become visible to searches as [refresh] says: within the
 * index's refresh interval by default, or, with `wait_for`, once the write returns.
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
    private val indexSettings: ElasticsearchIndexSettings = ElasticsearchIndexSettings.DEFAULT,
) : SnapshotStore, SnapshotRebuildStore {
    /** This store rewrites its snapshots in place: it is its own rebuild control plane. */
    override val rebuilds: SnapshotRebuildStore get() = this

    /**
     * Refresh for background maintenance writes (`rewrite`, `markStale`): never waits on `wait_for`, while keeping
     * `immediate` (`Refresh.True`) for tests that read back via search immediately.
     */
    private val maintenanceRefresh: Refresh
        get() = if (refresh == Refresh.True) Refresh.True else Refresh.False

    /**
     * Four with `refresh: wait_for`, whose every write returns only once the next refresh makes it visible: the
     * subscription then writes at most four batches a refresh interval, whatever the load, so it keeps as many in flight
     * as it did before the calls were merged across partitions. Otherwise a write returns once indexed, and the default
     * holds.
     */
    override val writesInFlight: Int
        get() = if (refresh == Refresh.WaitFor) WAIT_FOR_WRITES_IN_FLIGHT else SnapshotStore.DEFAULT_WRITES_IN_FLIGHT

    private val indexes = ElasticsearchSnapshotIndexes(
        ElasticsearchIndices(client, indexSettings),
        names,
        context,
        ddl,
        store,
        tableSettings = indexSettings.copy(numberOfShards = null),
        removedUnder = ::removedUnder,
    )
    private val documents = ElasticsearchGuardedDocuments(client, refresh, indexes::forget)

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
     * does not manage (`none`) cannot tell, and its miss fails as it did. Told once, here.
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

    override suspend fun save(snapshot: SnapshotRecord): Boolean {
        checkContext(snapshot.ref)
        val aggregate = snapshot.ref.type.name
        val index = indexes.of(aggregate) ?: return false
        val id = ElasticsearchNames.documentId(snapshot.ref)
        return unlessRemoved(aggregate, false) { documents.decide(index, id) { stored -> saveOver(snapshot, stored) } }
    }

    /** What a save of [snapshot] decides over [stored]: the version guard, a stale mark for a higher state revision. */
    private fun saveOver(snapshot: SnapshotRecord, stored: Stored?): Decision = when {
        stored == null -> Decision.Write(ElasticsearchSnapshotDocuments.document(snapshot), true)
        ElasticsearchSnapshotDocuments.versionOf(stored.source) >= snapshot.version -> Decision.Keep(false)
        ElasticsearchSnapshotDocuments.stateRevisionOf(stored.source) > snapshot.stateRevision -> {
            // Refused: the stored snapshot is of a higher state revision, so the log has moved past it.
            val stale = ElasticsearchSnapshotDocuments.staleVersionOf(stored.source)
            if (stale != null && stale >= snapshot.version) {
                Decision.Keep(false)
            } else {
                Decision.Write(
                    stored.source.deepCopy().put(ElasticsearchSnapshotDocuments.STALE_VERSION, snapshot.version),
                    false
                )
            }
        }
        else -> Decision.Write(replacement(snapshot, stored.source), true)
    }

    /**
     * Saves [snapshots]: in the rounds [SnapshotSaveOutcome.rounds] gives, each round's snapshots across all aggregate
     * types are read with one multi-index real-time `_mget` (fetching only version/revision/stale metadata, falling
     * back to a targeted full `GET` only on the rare rolling-upgrade downgrade branch), decided each as [save] decides,
     * and written with one multi-index `_bulk` request, each write guarded as [save] guards one (`if_seq_no`,
     * `if_primary_term`, or `create`) and carrying `require_alias`: two round trips per round across all types instead
     * of two per aggregate type or per snapshot. The writes another one beat (`409`) are read, decided and written
     * again together. A write Elasticsearch refuses alone is [SnapshotSaveOutcome.Failed]: refused as a value (`400`)
     * with an [IllegalArgumentException], as a save would throw, and one the cluster cannot take now (`429`, `503`)
     * with a [me.ahoo.wow.spi.StorageUnavailableException]. A type whose index cannot be made sure of (missing under
     * `ddl: validate`, a mapping the store does not hold) fails its own snapshots, each as its [save] would; the cluster
     * unavailable or at its capacity is thrown for the whole call.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever making sure of one type's schema throws is that type's (typeOwn).
    override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
        snapshots.forEach { checkContext(it.ref) }
        val outcomes = arrayOfNulls<SnapshotSaveOutcome>(snapshots.size)
        val refused = HashMap<String, Exception>()
        SnapshotSaveOutcome.rounds(snapshots).forEach { round ->
            val active = ArrayList<IndexedPosition>(round.size)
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
                    positions.forEach { outcomes[it] = SnapshotSaveOutcome.of(false) }
                } else {
                    positions.forEach { position -> active += IndexedPosition(position, index) }
                }
            }
            if (active.isNotEmpty()) {
                saveRound(active, snapshots, outcomes)
            }
        }
        // A write that missed its index, found removed under its table's record, wrote nothing the log does not hold.
        snapshots.indices.filter { (outcomes[it] as? SnapshotSaveOutcome.Failed)?.cause is MissingAliasException }
            .filter { snapshots[it].ref.type.name !in refused }
            .groupBy { snapshots[it].ref.type.name }
            .forEach { (aggregate, positions) ->
                if (missed(aggregate)) positions.forEach { outcomes[it] = SnapshotSaveOutcome.of(false) }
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

    /** Whether deciding [snapshot] over metadata-only [stored] needs the full `_source` to preserve it with a stale mark. */
    private fun needsFullSource(snapshot: SnapshotRecord, stored: Stored?): Boolean {
        if (stored == null) return false
        if (ElasticsearchSnapshotDocuments.versionOf(stored.source) >= snapshot.version) return false
        if (ElasticsearchSnapshotDocuments.stateRevisionOf(stored.source) <= snapshot.stateRevision) return false
        val stale = ElasticsearchSnapshotDocuments.staleVersionOf(stored.source)
        return stale == null || stale < snapshot.version
    }

    /** Saves [entries] of [batch], of distinct refs across their target indices, into [outcomes]. */
    private suspend fun saveRound(
        entries: List<IndexedPosition>,
        batch: List<SnapshotRecord>,
        outcomes: Array<SnapshotSaveOutcome?>,
    ) {
        var pending = entries
        repeat(MAX_ATTEMPTS) {
            val ids = pending.map { ElasticsearchNames.documentId(batch[it.position].ref) }
            val docs = pending.mapIndexed { at, entry -> entry.index to ids[at] }
            val stored = documents.readAll(docs, sourceIncludes = SAVE_METADATA_FIELDS)
            val writes = ArrayList<BulkWrite>(pending.size)
            pending.forEachIndexed { at, entry ->
                val snapshot = batch[entry.position]
                val current = if (needsFullSource(snapshot, stored[at])) {
                    documents.read(entry.index, ids[at])
                } else {
                    stored[at]
                }
                when (val decision = saveOver(snapshot, current)) {
                    is Decision.Keep -> outcomes[entry.position] = SnapshotSaveOutcome.of(decision.result)
                    is Decision.Write -> writes += BulkWrite(entry, ids[at], decision, current)
                }
            }
            if (writes.isEmpty()) {
                return
            }
            val beaten = writeAll(writes, outcomes)
            if (beaten.isEmpty()) {
                return
            }
            pending = beaten
        }
        val failedIndices = pending.map { it.index }.distinct().sorted().joinToString(", ")
        throw IllegalStateException(
            "The documents of [$failedIndices] kept changing over $MAX_ATTEMPTS attempts to write them."
        )
    }

    /** One snapshot in a round: its [position] in the caller's batch and its target [index] alias. */
    private class IndexedPosition(val position: Int, val index: String)

    /** One write of a batch: its [entry], its document [id], what was decided over [stored]. */
    private class BulkWrite(
        val entry: IndexedPosition,
        val id: String,
        val decision: Decision.Write,
        val stored: Stored?,
    )

    /**
     * Writes [writes] with one multi-index `_bulk` request, their outcomes into [outcomes]; returns the entries of
     * those another write beat.
     */
    private suspend fun writeAll(
        writes: List<BulkWrite>,
        outcomes: Array<SnapshotSaveOutcome?>,
    ): List<IndexedPosition> {
        val request = BulkRequest.of { bulk ->
            bulk.requireAlias(true).refresh(refresh).operations(writes.map(::operationOf))
        }
        val items = whenShardReady { client.bulk(request).awaitElasticsearch() }.items()
        val beaten = ArrayList<IndexedPosition>()
        items.forEachIndexed { at, item ->
            val write = writes[at]
            val index = write.entry.index
            val error = item.error()
            when {
                error == null -> outcomes[write.entry.position] = SnapshotSaveOutcome.of(write.decision.result)
                item.status() == ElasticsearchFailures.CONFLICT -> beaten += write.entry
                ElasticsearchFailures.isMissingAlias(item.status(), error.type()) -> {
                    indexes.forget(index)
                    outcomes[write.entry.position] = SnapshotSaveOutcome.Failed(missingAlias(index))
                }
                else -> outcomes[write.entry.position] = SnapshotSaveOutcome.Failed(
                    ElasticsearchFailures.itemFailure(item.status(), "the document [${write.id}] of [$index]", error.type()),
                )
            }
        }
        return beaten
    }

    private fun operationOf(write: BulkWrite): BulkOperation = BulkOperation.of { operation ->
        val stored = write.stored
        if (stored == null) {
            operation.create<ObjectNode> {
                it.index(write.entry.index).requireAlias(true).id(write.id).document(write.decision.document)
            }
        } else {
            operation.index<ObjectNode> {
                it.index(write.entry.index)
                    .requireAlias(true)
                    .id(write.id)
                    .document(write.decision.document)
                    .ifSeqNo(stored.seqNo)
                    .ifPrimaryTerm(stored.primaryTerm)
            }
        }
    }

    override suspend fun rewrite(snapshot: SnapshotRecord): Boolean {
        checkContext(snapshot.ref)
        val aggregate = snapshot.ref.type.name
        val index = indexes.of(aggregate) ?: return false
        val id = ElasticsearchNames.documentId(snapshot.ref)
        return unlessRemoved(aggregate, false) {
            documents.decide(index, id, refresh = maintenanceRefresh) { stored ->
                when {
                    stored == null -> Decision.Write(ElasticsearchSnapshotDocuments.document(snapshot), true)
                    ElasticsearchSnapshotDocuments.versionOf(stored.source) > snapshot.version -> Decision.Keep(false)
                    else -> Decision.Write(replacement(snapshot, stored.source), true)
                }
            }
        }
    }

    /** The document of [snapshot] in place of [stored]: a stale mark of a version above [snapshot]'s stays. */
    private fun replacement(snapshot: SnapshotRecord, stored: ObjectNode): ObjectNode {
        val stale = ElasticsearchSnapshotDocuments.staleVersionOf(stored)?.takeIf { it > snapshot.version }
        return ElasticsearchSnapshotDocuments.document(snapshot, stale)
    }

    override suspend fun markStale(ref: AggregateRef): Boolean {
        checkContext(ref)
        val index = indexes.of(ref.type.name) ?: return false
        return unlessRemoved(ref.type.name, false) { markStaleIn(index, ref) }
    }

    private suspend fun markStaleIn(index: String, ref: AggregateRef): Boolean {
        return documents.decide(index, ElasticsearchNames.documentId(ref), refresh = maintenanceRefresh) { stored ->
            if (stored == null) {
                Decision.Keep(false)
            } else {
                val version = ElasticsearchSnapshotDocuments.versionOf(stored.source)
                val stale = maxOf(ElasticsearchSnapshotDocuments.staleVersionOf(stored.source) ?: 0, version)
                Decision.Write(stored.source.deepCopy().put(ElasticsearchSnapshotDocuments.STALE_VERSION, stale), true)
            }
        }
    }

    override suspend fun load(ref: AggregateRef): SnapshotRecord? {
        checkContext(ref)
        val index = indexes.of(ref.type.name) ?: return null
        val stored = documents.read(index, ElasticsearchNames.documentId(ref)) ?: return null
        return ElasticsearchSnapshotDocuments.snapshot(ref.type, stored.source)
    }

    override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> {
        if (refs.isEmpty()) return emptyMap()
        val distinct = LinkedHashSet<AggregateRef>(refs.size)
        refs.forEach { ref ->
            checkContext(ref)
            distinct += ref
        }
        val indexByAggregate = HashMap<String, String?>()
        val readable = ArrayList<Pair<AggregateRef, String>>(distinct.size)
        distinct.forEach { ref ->
            val aggregate = ref.type.name
            val index = if (aggregate in indexByAggregate) {
                indexByAggregate[aggregate]
            } else {
                indexes.of(aggregate).also { indexByAggregate[aggregate] = it }
            }
            if (index != null) {
                readable += ref to index
            }
        }
        if (readable.isEmpty()) return emptyMap()
        val docs = readable.map { (ref, index) -> index to ElasticsearchNames.documentId(ref) }
        val stored = documents.readAll(docs)
        val found = LinkedHashMap<AggregateRef, SnapshotRecord>(readable.size)
        readable.forEachIndexed { at, (ref, _) ->
            val record = stored[at]?.let { ElasticsearchSnapshotDocuments.snapshot(ref.type, it.source) }
            if (record != null) {
                found[ref] = record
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
     * index and the privilege.
     */
    override suspend fun pending(
        type: AggregateType,
        revision: Int,
        after: AggregateRef?,
        limit: Int,
    ): List<AggregateRef> {
        require(type.context == context) { "$type is not in context $context." }
        require(limit >= 1) { "A page holds at least one ref." }
        val index = indexes.of(type.name) ?: return emptyList()
        val request = SearchRequest.of { search ->
            search.index(index)
                .query(pendingAt(revision))
                .size(limit)
                .trackTotalHits { it.enabled(false) }
                .source { it.filter { filter -> filter.includes(TENANT_ID, AGGREGATE_ID) } }
                .sort(ascending(TENANT_ID), ascending(AGGREGATE_ID))
            after?.let { search.searchAfter(FieldValue.of(it.tenantId), FieldValue.of(it.id)) }
            search
        }
        val hits = unlessRemoved(type.name, emptyList()) {
            try {
                if (after == null) {
                    refreshed(index)
                }
                whenShardReady { client.search(request, ObjectNode::class.java).awaitElasticsearch() }.hits().hits()
            } catch (failure: ElasticsearchException) {
                if (!ElasticsearchFailures.isIndexNotFound(failure)) throw failure
                indexes.forget(index)
                throw missingAlias(index)
            }
        }
        return hits.mapNotNull { it.source() }.map { source ->
            type.ref(
                source.path(TENANT_ID).stringValue(),
                source.path(AGGREGATE_ID).stringValue(),
            )
        }
    }

    /** Refreshes [index], so a search sees every write that returned; a refusal for want of the privilege says so. */
    private suspend fun refreshed(index: String) {
        try {
            whenShardReady { client.indices().refresh { it.index(index) }.awaitElasticsearch() }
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
        // Its index is made sure of once it has a record: one found missing records it removed.
        val asked = !indexes.ensured(type.name)
        if (indexes.of(type.name) == null) return table.copyWith(removed = true)
        // The alias asked, a removal mark that lost to a renewal meanwhile leaves the renewed record: read again.
        return if (asked) table(type) else table
    }

    override suspend fun claim(type: AggregateType, revision: Int, fill: SnapshotFill, lower: Boolean): SnapshotTable {
        require(type.context == context) { "$type is not in context $context." }
        require(revision >= 1) { "A state revision starts at 1." }
        // The index before the record: an index missing under a record was removed, not yet created.
        indexes.of(type.name)
        val index = indexes.tables()
        val id = names.snapshots(context, type.name)
        documents.decide(index, id, refresh = Refresh.False) { stored ->
            when {
                stored == null -> {
                    val created = SnapshotTable(revision, rebuilding = revision != 1, backfilled = false, fill = fill)
                    Decision.Write(ElasticsearchSnapshotTables.document(stored, created), true)
                }
                else -> {
                    val claimed = ElasticsearchSnapshotTables.tableOf(stored.source, id, index, store)
                    val changes = if (lower) claimed.revision != revision else claimed.revision < revision
                    if (changes) {
                        val raised = claimed.copyWith(revision = revision, rebuilding = true)
                        Decision.Write(ElasticsearchSnapshotTables.document(stored, raised), true)
                    } else {
                        Decision.Keep(true)
                    }
                }
            }
        }
        return ElasticsearchSnapshotTables.tableOf(checkNotNull(documents.read(index, id)).source, id, index, store)
    }

    /**
     * Makes [type]'s index when it is missing, then resets its record while its generation is below [generation]
     * (`SnapshotRebuildStore.renew`), guarded by the read as every write of the registry is; the record after, or null
     * when it has none.
     */
    override suspend fun renew(type: AggregateType, generation: Int): SnapshotTable? {
        require(type.context == context) { "$type is not in context $context." }
        val index = indexes.tables()
        val id = names.snapshots(context, type.name)
        val recorded = documents.read(index, id)?.source?.let {
            ElasticsearchSnapshotTables.tableOf(it, id, index, store)
        } ?: return null
        if (recorded.generation >= generation) {
            return recorded
        }
        // The index before the record, as at a first claim: a reset record never stands over a missing index.
        indexes.make(type.name)
        documents.decide(index, id, refresh = Refresh.False) { stored ->
            val table = stored?.source?.let { ElasticsearchSnapshotTables.tableOf(it, id, index, store) }
            if (table == null || table.generation >= generation) {
                Decision.Keep(true)
            } else {
                val renewed = table.copyWith(
                    backfilled = false,
                    fill = SnapshotFill.BACKFILL,
                    removed = false,
                    generation = generation,
                )
                Decision.Write(ElasticsearchSnapshotTables.document(stored, renewed), true)
            }
        }
        indexes.served(type.name)
        return ElasticsearchSnapshotTables.tableOf(checkNotNull(documents.read(index, id)).source, id, index, store)
    }

    /** Marks [type]'s table backfilled while its record is at [revision] and [generation], guarded by the read. */
    override suspend fun markBackfilled(type: AggregateType, revision: Int, generation: Int): SnapshotTable? {
        require(type.context == context) { "$type is not in context $context." }
        val index = indexes.tables()
        val id = names.snapshots(context, type.name)
        var marked: SnapshotTable? = null
        documents.decide(index, id, refresh = Refresh.False) { stored ->
            val claimed = stored?.source?.let { ElasticsearchSnapshotTables.tableOf(it, id, index, store) }
            val changed = claimed?.takeIf { it.revision == revision && it.generation == generation }
                ?.copyWith(backfilled = true)
            marked = changed
            when {
                changed == null -> Decision.Keep(false)
                changed == claimed -> Decision.Keep(true)
                else -> Decision.Write(ElasticsearchSnapshotTables.document(stored, changed), true)
            }
        }
        return marked
    }

    override suspend fun mark(
        type: AggregateType,
        revision: Int,
        rebuilding: Boolean?,
        backfilled: Boolean?,
    ): SnapshotTable? {
        require(type.context == context) { "$type is not in context $context." }
        val index = indexes.tables()
        val id = names.snapshots(context, type.name)
        var marked: SnapshotTable? = null
        documents.decide(index, id, refresh = Refresh.False) { stored ->
            val claimed = stored?.source?.let { ElasticsearchSnapshotTables.tableOf(it, id, index, store) }
            if (claimed == null || claimed.revision != revision) {
                marked = null
                Decision.Keep(false)
            } else {
                val changed = claimed.copyWith(
                    rebuilding = rebuilding ?: claimed.rebuilding,
                    backfilled = backfilled ?: claimed.backfilled,
                )
                marked = changed
                if (changed == claimed) {
                    Decision.Keep(true)
                } else {
                    Decision.Write(ElasticsearchSnapshotTables.document(stored, changed), true)
                }
            }
        }
        return marked
    }

    /** The snapshots a rebuild at state [revision] has to rewrite: of another state revision, or marked stale. */
    private fun pendingAt(revision: Int): Query = Query.of { query ->
        query.bool { bool ->
            bool.should(
                Query.of { other ->
                    other.bool {
                        it.mustNot(
                            Query.of { term -> term.term { it.field(STATE_REVISION).value(revision.toLong()) } }
                        )
                    }
                },
                Query.of { stale -> stale.exists { it.field(STALE_VERSION) } },
            ).minimumShouldMatch("1")
        }
    }

    private fun ascending(field: String): SortOptions = SortOptions.of {
        it.field { sort -> sort.field(field).order(SortOrder.Asc) }
    }

    private fun checkContext(ref: AggregateRef) {
        require(ref.type.context == context) { "$ref is not in context $context." }
    }

    internal companion object {
        /** [writesInFlight] with `refresh: wait_for`. */
        const val WAIT_FOR_WRITES_IN_FLIGHT = 4

        /** How many times a write is decided again before the store gives up: each retry means another write landed. */
        const val MAX_ATTEMPTS = 128

        /** Fields fetched by `saveAll`'s `_mget` to decide version, revision, and stale-version guards without full `_source`. */
        val SAVE_METADATA_FIELDS: List<String> = listOf(VERSION, STATE_REVISION, STALE_VERSION)
    }
}

private val logger = KotlinLogging.logger {}

/** A write to [index], whose alias does not exist. */
internal class MissingAliasException(index: String) : IllegalStateException(ElasticsearchIndices.missingAlias(index))
