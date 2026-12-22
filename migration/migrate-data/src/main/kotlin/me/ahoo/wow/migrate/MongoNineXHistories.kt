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

import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import com.mongodb.client.model.Sorts
import me.ahoo.wow.migrate.NineXMongoFields.AGGREGATE_ID
import me.ahoo.wow.migrate.NineXMongoFields.AGGREGATE_NAME
import me.ahoo.wow.migrate.NineXMongoFields.CONTEXT_NAME
import me.ahoo.wow.migrate.NineXMongoFields.ID
import me.ahoo.wow.migrate.NineXMongoFields.TENANT_ID
import me.ahoo.wow.migrate.NineXMongoFields.VERSION
import org.bson.Document
import org.bson.conversions.Bson

/**
 * The instances of a 9.x event stream [collection] whose streams are not every version from 1 to their last, as a V10
 * log holds them ([NineXInventory.broken]). The store counts the versions of every instance, as no index of 9.x tells
 * a broken history apart; the streams of those it finds are then read in order, [idsPerRead] ids at a time, to name
 * where each breaks ([NineXHistory]).
 */
internal class MongoNineXHistories(
    private val collection: MongoCollection<Document>,
    private val idsPerRead: Int = IDS_PER_READ,
) {
    /**
     * Each broken instance, per aggregate, those whose streams record no tenant or a blank one left out
     * ([NineXInventory.tenantless] counts them). One 9.x completed between the two reads is whole and left out, and one
     * with no id is [NineXInventory.refusedIds]'s alone.
     */
    fun broken(): Map<NineXAggregate, Map<NineXAggregateId, NineXBreak>> {
        val counted = counted()
        val breaks = counted.keys.map { (_, id) -> id.id }.distinct().chunked(idsPerRead).flatMap { ids ->
            val histories = mutableMapOf<Pair<NineXAggregate, NineXAggregateId>, NineXHistory>()
            versionsOf(ids).forEach { stream ->
                val instance = instanceOf(stream)
                if (instance in counted) {
                    histories.getOrPut(instance, ::NineXHistory).add(stream)
                }
            }
            histories.mapNotNull { (instance, history) ->
                history.breakOf(counted.getValue(instance))?.let { instance to it }
            }
        }
        return breaks.groupBy({ it.first.first }) { (instance, at) -> instance.second to at }
            .mapValues { (_, instances) -> instances.toMap() }
    }

    /** Adds [stream]; a version of a type 9.x writes no number or text in is named by that type. */
    private fun NineXHistory.add(stream: Document) {
        val version = stream[VERSION]
        val json = version.takeIf { it == null || it is Number || it is String }?.let(NineXBson::toNode)
        add(stream[ID].toString(), json?.wholeOrNull(), json?.toString() ?: version?.javaClass?.simpleName ?: "null")
    }

    /**
     * The number of streams of each instance whose versions are not 1 to that number: n versions, no two the same and
     * each a whole number, are 1 to n exactly when the lowest is 1 and the highest n. 9.x's unique index keeps them
     * apart; in a store without it, one version held twice counts once. The groups may outgrow the memory a stage has,
     * so they may spill to the disk.
     */
    private fun counted(): Map<Pair<NineXAggregate, NineXAggregateId>, Long> {
        val groups = if (holdsVersionsOnce()) {
            listOf(versionsOfInstance(INSTANCE, "\$$VERSION", streams = 1))
        } else {
            val versions = Document(ID, Document("instance", INSTANCE).append(VERSION, "\$$VERSION"))
                .append("streams", Document("\$sum", 1))
            listOf(
                Document("\$group", versions),
                versionsOfInstance("\$$ID.instance", "\$$ID.$VERSION", streams = "\$streams"),
            )
        }
        return collection.aggregate(
            listOf(Aggregates.match(Filters.regex(TENANT_ID, "\\S"))) + groups + Aggregates.match(Filters.expr(BROKEN)),
        ).allowDiskUse(true).associate { group ->
            instanceOf(group.get(ID, Document::class.java)) to (group["streams"] as Number).toLong()
        }
    }

    private fun holdsVersionsOnce(): Boolean = collection.listIndexes().any(::isUniqueVersions)

    /** The versions of the streams of [ids], in every tenant, each instance's in order. */
    private fun versionsOf(ids: List<String>): Iterable<Document> = collection.aggregate(
        listOf(
            Aggregates.match(Filters.and(Filters.`in`(AGGREGATE_ID, ids), Filters.regex(TENANT_ID, "\\S"))),
            Aggregates.sort(Sorts.ascending(AGGREGATE_ID, VERSION)),
            Aggregates.project(Projections.include(CONTEXT_NAME, AGGREGATE_NAME, AGGREGATE_ID, TENANT_ID, VERSION)),
        ),
    ).allowDiskUse(true)

    private fun instanceOf(fields: Document): Pair<NineXAggregate, NineXAggregateId> =
        NineXAggregate(fields.getString(CONTEXT_NAME), fields.getString(AGGREGATE_NAME)) to
            NineXAggregateId(idOf(fields[AGGREGATE_ID]), fields.getString(TENANT_ID))

    private fun idOf(id: Any?): String = id as? String ?: throw MigrationException(
        "The 9.x collection ${collection.namespace.collectionName} holds streams of the aggregate id $id " +
            "(${id?.javaClass?.simpleName}), not a text, as 9.x writes it: correct it in the 9.x store.",
    )

    companion object {
        /**
         * Whether [index], as `listIndexes` gives it, holds each version of an id once, as 9.x's unique `{aggregateId: 1,
         * version: 1}` does; one that covers some documents alone does not.
         */
        fun isUniqueVersions(index: Document): Boolean =
            index.getBoolean("unique", false) && "partialFilterExpression" !in index &&
                index.get("key", Document::class.java)?.keys?.toList() == listOf(AGGREGATE_ID, VERSION)

        /** The ids one read names, so that its filter stays small. */
        private const val IDS_PER_READ = 1000

        private val INSTANCE: Document = Document(CONTEXT_NAME, "\$$CONTEXT_NAME")
            .append(AGGREGATE_NAME, "\$$AGGREGATE_NAME")
            .append(AGGREGATE_ID, Document("\$ifNull", listOf("\$$AGGREGATE_ID", "")))
            .append(TENANT_ID, "\$$TENANT_ID")

        /** The stage that groups by [instance]: its [streams], how many have a whole [version], the lowest and highest. */
        private fun versionsOfInstance(instance: Any, version: String, streams: Any): Document {
            val types = listOf("int", "long", "double", "decimal")
            val number = Document("\$in", listOf(Document("\$type", version), types))
            val whole = Document("\$eq", listOf(version, Document("\$trunc", version)))
            val one = Document("\$cond", listOf(number, Document("\$cond", listOf(whole, 1, 0)), 0))
            val versions = Document(ID, instance)
                .append("streams", Document("\$sum", streams))
                .append("whole", Document("\$sum", one))
                .append("first", Document("\$min", version))
                .append("last", Document("\$max", version))
            return Document("\$group", versions)
        }

        /** Whether the versions [versionsOfInstance] counts are not 1 to the number of the instance's streams. */
        private val BROKEN: Bson = Document(
            "\$or",
            listOf(
                Document("\$ne", listOf("\$first", 1)),
                Document("\$ne", listOf("\$last", "\$streams")),
                Document("\$ne", listOf("\$whole", "\$streams")),
            ),
        )
    }
}
