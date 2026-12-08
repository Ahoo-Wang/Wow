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
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotWrites
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.QueryCardinality
import me.ahoo.wow.query.store.QueryIndexNames
import me.ahoo.wow.spi.access.AccessValues
import org.bson.Document

/**
 * A planned query index of [aggregate] in [context]: its [name], unique within its [collection], and its [keys] in
 * order, each ascending, over the documents its [partial] filter keeps: on the snapshot collection, the snapshots that
 * are not deleted; on the log collection ([MongoQueryIndexes.planLog]), the streams. A [sparse] one has no partial
 * filter and holds the documents that have its key: a built-in access attribute's tenant-scoped key on a log.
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
) {
    init {
        require(!sparse || partial == null) { "Index [$name] is sparse or partial, not both." }
    }

    /** The key document of the index: `{tenant_id: 1, <key>: 1, ...}`. */
    fun keyDocument(): Document = Document().also { document -> keys.forEach { document[it] = 1 } }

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
        ): MongoQueryIndex {
            val spec = MongoQueryIndex(context, aggregate, declared, keys, collection, partial, sparse)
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
 * `_id`), so a sort by its keys under the tenant's equality whose tie-breaker runs in the same direction is the index's
 * order, forward or backward, with no sort stage: every sort ends with the tie-breaker in the direction of its last
 * field ([me.ahoo.wow.query.backend.tieBreakerDirection]): a sort by the keys in one direction is read in index order.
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

    /** The paths of the built-in access attributes in a log stream, which a stream leaves out without a value. */
    private val BUILT_IN_ACCESS = listOf(AccessValues.OWNER, AccessValues.SPACE).map { "${MongoEventLog.ACCESS}.$it" }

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
            // Ended by the tie-breakers the snapshot documents end a sort with: a sort by the keys whose tie-breaker
            // runs in the same direction is the index's order, forward or backward.
            val paths = listOf(MongoSnapshotDocuments.TENANT_ID) + index.keys.map { key ->
                // A planned key, not an admitted query: no admission resolved it, so its physical field is read directly.
                val physical = key.physicalField
                MongoSnapshotDocuments.checked(physical.path)
            } + MongoSnapshotDocuments.tieBreakers
            MongoQueryIndex.managed(context, aggregate, index.name, paths.distinct())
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
     * The indexes of [plan], the access attributes of [aggregate] in [context], on its log collection: led by the
     * tenant, each attribute's document path (multikey for a multiple one), partial on the streams
     * (`{version: {$exists: true}}`), which every `events` query asks for, so it can use them; the log's placeholders
     * hold no version. No tie-breaker ends them: they narrow the streams an access policy lets a reader see, and are not
     * read for an order, which for an `events` query ends with the stream key (tenant, aggregate, version).
     *
     * A built-in attribute's index (`owner`, `space`) is instead the sparse index of its tenant-scoped key
     * (`access_key.owner`, [me.ahoo.wow.mongo.MongoAccess.keys]): a stream without the attribute adds no
     * entry, an equality or an `$in` the compiler maps to the key reads the tenant's entries alone, and an `$or` branch
     * can use it, which a partial index whose filter only the branch implies it cannot. A negation and `isNull` read
     * the attribute itself, by no index of its own.
     */
    fun planLog(context: String, aggregate: String, plan: QueryIndexPlan): List<MongoQueryIndex> {
        val collection = logCollection(context, aggregate)
        val streams = Document(MongoEventLog.VERSION, Document("\$exists", true))
        return plan.indexes.map { index ->
            require(index.keys.count { it.cardinality != QueryCardinality.SINGLE } <= 1) {
                "Index [${index.name}] has more than one key with many values: MongoDB cannot index parallel arrays."
            }
            val paths = listOf(MongoEventLog.TENANT_ID) + index.keys.map { key ->
                // A planned key, not an admitted query: no admission resolved it, so its physical field is read directly.
                val physical = key.physicalField
                MongoSnapshotDocuments.checked(physical.path)
            }
            // A built-in attribute's index is its tenant-scoped key's, sparse: an `$or` branch can use it, its
            // bounds stay in the tenant, and a stream without the attribute adds no entry.
            paths.singleOrNull { it in BUILT_IN_ACCESS }?.let { path ->
                val key = MongoEventLog.ACCESS_KEY + "." + path.substringAfter('.')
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
            MongoQueryIndex.managed(context, aggregate, index.name, paths.distinct(), collection, streams)
        }
    }

    /** The log collection of [aggregate] in [context]: the collection [planLog]'s indexes are on. */
    fun logCollection(context: String, aggregate: String): String = MongoNames.of(
        MongoEventLog.PREFIX,
        context,
        aggregate
    )
}
