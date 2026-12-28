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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotWrites
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.QueryCardinality
import me.ahoo.wow.query.store.QueryIndexNames
import org.bson.Document

/**
 * A planned query index of [aggregate] in [context]: its [name], unique within its [collection], and its [keys] in
 * order, each ascending unless listed in [descending], over the documents its [partial] filter keeps: on the snapshot
 * collection, the snapshots that are not deleted; on the log collection ([MongoQueryIndexes.planLog]), the streams. A
 * [sparse] one has no partial filter and holds the documents that have its key: a built-in access attribute's
 * tenant-scoped key on a log.
 */
@InternalWowApi
data class MongoQueryIndex(
    val context: String,
    val aggregate: String,
    val name: String,
    val keys: List<String>,
    /** The collection the index is on: the aggregate's snapshot collection by default. */
    val collection: String = MongoSnapshotStore.collectionName(context, aggregate),
    private val partial: Document? = MongoSnapshotStore.notDeleted(),
    /** Whether the index holds only the documents that have its key, with no partial filter. */
    val sparse: Boolean = false,
    /** The keys in [keys] ordered descending (`-1`); every other key is ascending (`1`). */
    val descending: Set<String> = emptySet(),
) {
    init {
        require(!sparse || partial == null) { "Index [$name] is sparse or partial, not both." }
        require(descending.all { it in keys }) { "Index [$name] has descending keys not in its keys." }
    }

    /** The key document of the index: `{tenant_id: 1, <key>: 1 | -1, ...}`. */
    fun keyDocument(): Document = Document().also { document ->
        keys.forEach { document[it] = if (it in descending) -1 else 1 }
    }

    /**
     * The partial filter of the index: `{deleted: false}` on the snapshots, `{version: {$exists: true}}` on a log; none
     * for a [sparse] one.
     */
    fun partialFilter(): Document? = partial?.let(::Document)

    /** The `createIndexes` specification of the index, as `listIndexes` reports it. */
    override fun toString(): String = "$collection.$name ${definition()}"

    /** Everything that decides what the index answers, as one canonical text: its keys, and its filter or sparse. */
    fun definition(): String =
        "${keyDocument().toJson()} " + (partialFilter()?.let { "partialFilterExpression ${it.toJson()}" } ?: "sparse")

    internal companion object {
        /** The index [declared] of a plan, named after its definition ([QueryIndexNames]): a managed index. */
        fun managed(
            context: String,
            aggregate: String,
            declared: String,
            keys: List<String>,
            collection: String = MongoSnapshotStore.collectionName(context, aggregate),
            partial: Document? = MongoSnapshotStore.notDeleted(),
            sparse: Boolean = false,
            descending: Set<String> = emptySet(),
        ): MongoQueryIndex {
            val spec = MongoQueryIndex(context, aggregate, declared, keys, collection, partial, sparse, descending)
            val name = QueryIndexNames.managed("", declared, "$collection ${spec.definition()}", declared)
            return spec.copy(name = name)
        }
    }
}

/**
 * The query indexes of an aggregate type's snapshot collection:
 *
 * ```
 * <name>__wq_<fingerprint>: {tenant_id: 1, <key>: 1, ..., _id: 1}, partialFilterExpression: {deleted: false}
 * ```
 *
 * one for each x-wow-index entry.
 *
 * Every index leads with the tenant, which admission adds to every query, and is partial on the snapshots that are not
 * deleted, its default scope: a query whose filter holds `deleted: false` can use it. A key is the document path the
 * filter, sort and aggregation compilers read for it ([MongoSnapshotDocuments]), so the planner matches the two.
 * A declared index ends with the tie-breakers every snapshot sort ends with ([MongoSnapshotDocuments.tieBreakers],
 * `_id`) in the direction of its last key. A declared `aggregateId` key behind another non-tenant key expands to
 * `_id` followed by `aggregate_id` in its declared direction so pinned-tenant sorts rewritten to `_id`
 * ([MongoSnapshotDocuments.keyed]) read the index in order without colliding with an index that omits `aggregateId`;
 * a leading `aggregateId` stays `aggregate_id` so range and prefix filters still seek it. Every sort ends with the
 * tie-breaker in the direction of its last field ([me.ahoo.wow.query.backend.tieBreakerDirection]).
 *
 * MongoDB names indexes per collection; a planned index's name is its declared one, then the fingerprint of its
 * definition ([QueryIndexNames]): a changed definition is another index, built beside the one it replaces
 * ([MongoQueryIndexManagement]). The two scope indexes (`owner_ix`, `space_ix`) are the snapshot store's: it creates
 * them with the collection and checks them under `validate` ([MongoSnapshotStore.ensure]), and no plan holds them.
 */
@InternalWowApi
object MongoQueryIndexes {
    /** The name of the partial multikey index over snapshots' declared-nulls marker (#7425). */
    const val ACCESS_NULL_INDEX = "access_null_marker"

    /** The declared names the store keeps for itself. */
    private val RESERVED = setOf(ACCESS_NULL_INDEX)

    /** The prefix of every access attribute's physical path on a log stream. */
    private const val ACCESS_PREFIX = "${MongoEventLog.ACCESS}."

    /**
     * The indexes of the snapshot collection of [aggregate] in [context], those of [plan], keyed by its keys'
     * document paths. Fails on a second multi-valued key (MongoDB cannot index parallel arrays) and on a declared name
     * another declaration or the store uses.
     */
    fun plan(context: String, aggregate: String, plan: QueryIndexPlan): List<MongoQueryIndex> {
        val names = mutableSetOf<String>()
        val declared = plan.indexes.map { index ->
            require(index.name !in RESERVED && names.add(index.name)) {
                "Index [${index.name}] of $context.$aggregate reuses a name the collection already has."
            }
            require(index.keys.count { it.cardinality != QueryCardinality.SINGLE } <= 1) {
                "Index [${index.name}] has more than one key with many values: MongoDB cannot index parallel arrays."
            }
            // Ended by the tie-breakers the snapshot documents end a sort with, in the last key's direction: a sort by
            // the keys in their declared directions (or all reversed) is the index's order, forward or backward.
            // A non-leading `aggregateId` expands to `(_id, aggregate_id)` in its declared direction so pinned-tenant
            // sorts rewritten to `_id` read the index in order while keeping distinct index definitions from declarations
            // without `aggregateId`; a leading `aggregateId` stays `aggregate_id` for range/prefix filters.
            val tieDirection = index.keys.last().direction
            val declaredKeys = buildList {
                var nonTenantSeen = false
                for (key in index.keys) {
                    // A planned key, not an admitted query: no admission resolved it, so its physical field is read directly.
                    val physical = key.physicalField
                    val path = MongoSnapshotDocuments.checked(physical.path)
                    if (path == MongoSnapshotDocuments.AGGREGATE_ID && nonTenantSeen) {
                        add(MongoSnapshotDocuments.ID to key.direction)
                    }
                    add(path to key.direction)
                    if (path != MongoSnapshotDocuments.TENANT_ID) nonTenantSeen = true
                }
            }
            val ordered = (
                listOf(MongoSnapshotDocuments.TENANT_ID to Sort.Direction.ASC) +
                    declaredKeys +
                    MongoSnapshotDocuments.tieBreakers.map { it to tieDirection }
                ).distinctBy { it.first }
            val paths = ordered.map { it.first }
            val descending = ordered.filter { it.second == Sort.Direction.DESC }.mapTo(LinkedHashSet()) { it.first }
            MongoQueryIndex.managed(context, aggregate, index.name, paths, descending = descending)
        }
        return declared + markerOf(context, aggregate, plan)
    }

    /**
     * The partial multikey index over [MongoSnapshotWrites.ACCESS_NULL] for a type that declares access attributes:
     * a policy's `IS_NULL` of any declared attribute compiles to an equality on the marker and answers index-only via
     * `COUNT_SCAN` (#7425).
     */
    private fun markerOf(context: String, aggregate: String, plan: QueryIndexPlan): List<MongoQueryIndex> {
        val declares = plan.indexes.any { index ->
            index.name.startsWith(QueryIndexDeclaration.ACCESS_PREFIX) &&
                index.keys.singleOrNull()?.physicalField?.path?.startsWith("access.") == true
        }
        if (!declares) return emptyList()
        val keys = listOf(MongoSnapshotDocuments.TENANT_ID, MongoSnapshotWrites.ACCESS_NULL) +
            MongoSnapshotDocuments.tieBreakers
        val partial = MongoSnapshotStore.notDeleted()
            .append(MongoSnapshotWrites.ACCESS_NULL, Document("\$exists", true))
        return listOf(MongoQueryIndex.managed(context, aggregate, ACCESS_NULL_INDEX, keys, partial = partial))
    }

    /**
     * The indexes of [plan], the access attributes of [aggregate] in [context], on its log collection.
     *
     * Every access attribute's index — built-in (`owner`, `space`) and user-declared alike — is the sparse single-field
     * index of its tenant-scoped key (`access_key.<name>`, [me.ahoo.wow.mongo.MongoAccess.keys], #8919): a stream
     * whose attribute is null or empty (`[]`), or not stamped, adds no entry; equality, `$in`, prefix and membership
     * predicates the compiler maps to the key read the tenant's entries alone, and an `$or` branch can use it, which a
     * partial index whose filter only the branch implies cannot. Negation, `isNull` and `isEmpty` read `access.<name>`
     * directly, with no index of their own. Any other planned log index leads with the tenant and is partial on the
     * streams (`{version: {$exists: true}}`), which excludes placeholders.
     */
    fun planLog(context: String, aggregate: String, plan: QueryIndexPlan): List<MongoQueryIndex> {
        val collection = logCollection(context, aggregate)
        val streams = Document(MongoEventLog.VERSION, Document("\$exists", true))
        return plan.indexes.map { index ->
            require(index.keys.count { it.cardinality != QueryCardinality.SINGLE } <= 1) {
                "Index [${index.name}] has more than one key with many values: MongoDB cannot index parallel arrays."
            }
            val keyEntries = index.keys.map { key ->
                // A planned key, not an admitted query: no admission resolved it, so its physical field is read directly.
                val physical = key.physicalField
                MongoSnapshotDocuments.checked(physical.path) to key.direction
            }
            // Every access attribute's log index is its tenant-scoped key's, sparse: an `$or` branch can use it, its
            // bounds stay in the tenant, and a stream whose attribute is null or `[]` adds no entry (#8919).
            keyEntries.singleOrNull()?.let { accessAttributeName(it.first) }?.let { attribute ->
                val key = "${MongoEventLog.ACCESS_KEY}.$attribute"
                return@map MongoQueryIndex.managed(
                    context,
                    aggregate,
                    index.name,
                    listOf(key),
                    collection,
                    null,
                    sparse = true,
                )
            }
            val ordered = (listOf(MongoEventLog.TENANT_ID to Sort.Direction.ASC) + keyEntries).distinctBy { it.first }
            val paths = ordered.map { it.first }
            val descending = ordered.filter { it.second == Sort.Direction.DESC }.mapTo(LinkedHashSet()) { it.first }
            MongoQueryIndex.managed(context, aggregate, index.name, paths, collection, streams, descending = descending)
        }
    }

    private fun accessAttributeName(path: String): String? {
        val name = path.removePrefix(ACCESS_PREFIX)
        return name.takeIf { it != path && it.isNotEmpty() && '.' !in it }
    }

    /** The log collection of [aggregate] in [context]: the collection [planLog]'s indexes are on. */
    fun logCollection(context: String, aggregate: String): String = MongoNames.of(
        MongoEventLog.PREFIX,
        context,
        aggregate
    )
}
