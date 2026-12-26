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
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.Filters
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.migrate.NineXMongoFields.AGGREGATE_ID
import me.ahoo.wow.migrate.NineXMongoFields.AGGREGATE_NAME
import me.ahoo.wow.migrate.NineXMongoFields.BODY
import me.ahoo.wow.migrate.NineXMongoFields.CONTEXT_NAME
import me.ahoo.wow.migrate.NineXMongoFields.EVENT_NAME
import me.ahoo.wow.migrate.NineXMongoFields.EVENT_REVISION
import me.ahoo.wow.migrate.NineXMongoFields.HEADER
import me.ahoo.wow.migrate.NineXMongoFields.TENANT_ID
import me.ahoo.wow.migrate.NineXMongoFields.VERSION
import org.bson.Document
import org.bson.conversions.Bson

/**
 * What the mapping check and `draft-map` count of a 9.x MongoDB event store ([MongoNineXEventSource.inventory]), one
 * collection of [database] at a time: events by type, commands, streams without a command, the sets of event types
 * streams hold, the instances whose id V10 refuses, those that record no tenant, the instances in each tenant, those
 * whose streams are not every version from 1 to their last, the ids that are no text, and streams by the headers they
 * record.
 */
internal class MongoNineXInventory(private val database: MongoDatabase) {
    fun inventoryOf(collectionName: String): List<NineXInventory> {
        val collection = database.getCollection(collectionName)
        val events = collection.aggregate(
            listOf(
                Aggregates.match(Filters.expr(Document("\$isArray", "\$$BODY"))),
                Aggregates.unwind("\$$BODY"),
                Document(
                    "\$group",
                    Document(
                        "_id",
                        Document("context", "\$$CONTEXT_NAME").append("aggregate", "\$$AGGREGATE_NAME")
                            .append("name", "\$$BODY.$EVENT_NAME").append("revision", "\$$BODY.$EVENT_REVISION"),
                    ).append("count", Document("\$sum", 1)),
                ),
            ),
        ).map { it.get("_id", Document::class.java) to it.count() }.toList()
        val grouped = commandsOf(collection)
        val commands = grouped.map { it.get("_id", Document::class.java) to it.count() }
        commands.forEach { (group, _) -> requireAggregate(collection, group) }
        val shapes = streamEventTypesOf(collection)
        val refused = refusedIdsOf(collection)
        val tenantless = tenantlessOf(collection)
        val tenants = instancesByTenantOf(collection)
        val broken = MongoNineXHistories(collection).broken()
        val unseen = if (grouped.all { it["unseen"] == 0 }) emptyMap() else unseenIdsOf(collection)
        return (events.map { it.first.aggregate() } + commands.map { it.first.aggregate() }).distinct().map { aggregate ->
            val ofAggregate = commands.filter { it.first.aggregate() == aggregate }
            NineXInventory(
                aggregate = aggregate,
                streams = ofAggregate.sumOf { it.second },
                // An event without a name that is a text is its stream's to refuse, by the stream's name.
                events = events.filter { it.first.aggregate() == aggregate && it.first.textOrNull(EVENT_NAME) != null }
                    .associate { (id, count) -> id.eventType() to count },
                commands = ofAggregate.mapNotNull { (id, count) ->
                    id.commandName()?.takeIf { it.isNotBlank() }?.let { it to count }
                }.summed(),
                streamsWithoutCommand = ofAggregate.filter { it.first.commandName()?.isBlank() == true }
                    .sumOf { it.second },
                streamEventTypes = shapes.getValue(aggregate),
                refusedIds = refused[aggregate].orEmpty(),
                tenantless = tenantless[aggregate].orEmpty(),
                instancesByTenant = tenants[aggregate].orEmpty(),
                broken = broken[aggregate].orEmpty(),
                unseenIds = unseen[aggregate].orEmpty(),
                strayIn = collectionName.takeIf { it != aggregate.name + MongoNineXEventSource.SUFFIX },
                headers = ofAggregate.flatMap { (id, count) ->
                    id.getList("headers", String::class.java).filterNot(NineXHeaders::isFramework).map { it to count }
                }.summed(),
            )
        }
    }

    /**
     * The number of streams of each instance whose id V10 refuses ([RefusedIds]), per aggregate: an absent or null id
     * read as the empty one, as [NineXStream.parse] reads it. The store matches each of [REFUSED_CANDIDATES], ids
     * that may be refused, on 9.x's `(aggregateId, version)` index, and [RefusedIds.reasonOf] decides each: the rule
     * is admission's, never a copy of it in a query.
     */
    private fun refusedIdsOf(collection: MongoCollection<Document>): Map<NineXAggregate, Map<NineXAggregateId, Long>> =
        REFUSED_CANDIDATES.flatMap { refusedOf(collection, Filters.and(it, Filters.expr(TEXT_ID))) }
            .filter { (id, _) -> RefusedIds.reasonOf(id.getString("id")) != null }
            .groupBy({ it.first.aggregate() }) { (id, count) ->
                NineXAggregateId(id.getString("id"), id.tenant("tenant")) to count
            }
            // The empty id comes from both matches: "" from the pattern, none at all and null from the other.
            .mapValues { (_, instances) -> instances.groupBy({ it.first }) { it.second }.mapValues { it.value.sum() } }

    /** The number of streams of each instance [candidates] matches, by its aggregate, id and tenant. */
    private fun refusedOf(collection: MongoCollection<Document>, candidates: Bson): List<Pair<Document, Long>> =
        collection.aggregate(
            listOf(
                Aggregates.match(candidates),
                Document(
                    "\$group",
                    Document(
                        "_id",
                        Document("context", "\$$CONTEXT_NAME").append("aggregate", "\$$AGGREGATE_NAME")
                            .append("id", Document("\$ifNull", listOf("\$$AGGREGATE_ID", "")))
                            .append("tenant", "\$$TENANT_ID"),
                    ).append("count", Document("\$sum", 1)),
                ),
            ),
        ).map { it.get("_id", Document::class.java) to it.count() }.toList()

    /**
     * The number of streams by the set of event types each holds, per aggregate: grouped by the store on the set
     * `$setUnion` makes, whose order MongoDB does not fix, so equal sets are merged here.
     */
    private fun streamEventTypesOf(
        collection: MongoCollection<Document>,
    ): Map<NineXAggregate, Map<Set<NineXEventType>, Long>> {
        val types = Document(
            "\$setUnion",
            listOf(
                Document(
                    "\$map",
                    Document(
                        "input",
                        Document("\$cond", listOf(Document("\$isArray", "\$$BODY"), "\$$BODY", emptyList<Any>())),
                    ).append(
                        "in",
                        Document("name", "\$\$this.$EVENT_NAME").append("revision", "\$\$this.$EVENT_REVISION"),
                    ),
                ),
            ),
        )
        return collection.aggregate(
            listOf(
                Document(
                    "\$group",
                    Document(
                        "_id",
                        Document("context", "\$$CONTEXT_NAME").append("aggregate", "\$$AGGREGATE_NAME")
                            .append("types", types),
                    ).append("count", Document("\$sum", 1)),
                ),
            ),
        ).map { it.get("_id", Document::class.java) to it.count() }.toList()
            .groupBy({ it.first.aggregate() }) { (id, count) ->
                id.getList("types", Document::class.java).orEmpty().map { it.eventType() }.toSet() to count
            }
            .mapValues { (_, shapes) -> shapes.groupBy({ it.first }) { it.second }.mapValues { it.value.sum() } }
    }

    /** The number of streams of each 9.x aggregate id that record no tenant, or a blank one, per aggregate. */
    private fun tenantlessOf(collection: MongoCollection<Document>): Map<NineXAggregate, Map<String, Long>> =
        collection.aggregate(
            listOf(
                Aggregates.match(Filters.or(Filters.eq(TENANT_ID, null), Filters.regex(TENANT_ID, "^\\s*$"))),
                Aggregates.match(Filters.expr(TEXT_ID)),
                Document(
                    "\$group",
                    Document(
                        "_id",
                        Document("context", "\$$CONTEXT_NAME").append("aggregate", "\$$AGGREGATE_NAME")
                            .append("id", Document("\$ifNull", listOf("\$$AGGREGATE_ID", ""))),
                    ).append("count", Document("\$sum", 1)),
                ),
            ),
        ).map { it.get("_id", Document::class.java) to it.count() }.toList()
            .groupBy({ it.first.aggregate() }) { (id, count) -> id.getString("id") to count }
            .mapValues { (_, ids) -> ids.toMap() }

    /**
     * The number of instances in each tenant, per aggregate: their version-1 streams, one per instance, those that
     * record no tenant or a blank one left out ([tenantlessOf] counts them).
     */
    private fun instancesByTenantOf(collection: MongoCollection<Document>): Map<NineXAggregate, Map<String, Long>> =
        collection.aggregate(
            listOf(
                Aggregates.match(Filters.and(Filters.eq(VERSION, 1), NineXMongoFields.A_TENANT)),
                Document(
                    "\$group",
                    Document(
                        "_id",
                        Document("context", "\$$CONTEXT_NAME").append("aggregate", "\$$AGGREGATE_NAME")
                            .append("tenant", "\$$TENANT_ID"),
                    ).append("count", Document("\$sum", 1)),
                ),
            ),
        ).map { it.get("_id", Document::class.java) to it.count() }.toList()
            .groupBy({ it.first.aggregate() }) { (id, count) -> id.getString("tenant") to count }
            .mapValues { (_, tenants) -> tenants.toMap() }

    /**
     * The number of streams of each 9.x command, and of those that record none, by the names of the headers they record
     * (`headers`), per aggregate, with how many of them are of an id that is no text (`unseen`): a scan of the whole
     * collection.
     */
    private fun commandsOf(collection: MongoCollection<Document>): List<Document> = collection.aggregate(
        listOf(
            Document(
                "\$group",
                Document(
                    "_id",
                    Document("context", "\$$CONTEXT_NAME").append("aggregate", "\$$AGGREGATE_NAME")
                        .append("command", COMMAND_OF_STREAM).append("headers", HEADERS_OF_STREAM),
                ).append("count", Document("\$sum", 1))
                    .append("unseen", Document("\$sum", Document("\$cond", listOf(TEXT_ID, 0, 1)))),
            ),
        ),
    ).toList()

    /** The number of streams of each aggregate id that is no text, with its type, per aggregate: asked when a scan made anyway counts one. */
    private fun unseenIdsOf(collection: MongoCollection<Document>): Map<NineXAggregate, Map<String, Long>> =
        refusedOf(collection, Filters.expr(Document("\$not", listOf(TEXT_ID))))
            .groupBy({ it.first.aggregate() }) { (group, count) ->
                // As MongoDB's shell takes it: a binary one has no text of its own in Java.
                val id = Document("id", group["id"]).toJson().removeSurrounding("{\"id\": ", "}")
                "$id (${group["id"]?.javaClass?.simpleName})" to count
            }
            .mapValues { (_, ids) -> ids.groupBy({ it.first }) { it.second }.mapValues { it.value.sum() } }

    /**
     * Refuses [group], streams whose context or aggregate name is none, blank or no text, naming the first: the walk
     * filters by [CONTEXT_NAME] alone, so a stream without one is never read, and one without an [AGGREGATE_NAME]
     * stops the import when it reads it.
     */
    private fun requireAggregate(collection: MongoCollection<Document>, group: Document) {
        val (key, field) = listOf("context" to CONTEXT_NAME, "aggregate" to AGGREGATE_NAME)
            .firstOrNull { (key, _) -> group.textOrNull(key).isNullOrBlank() } ?: return
        val stream = collection.find(Filters.eq(field, group[key])).projection(Document(NineXMongoFields.ID, 1)).first()
        val effect =
            if (field == CONTEXT_NAME) "so the import would never read it" else "and the import would stop at it"
        throw MigrationException(
            "9.x stream ${stream?.get(NineXMongoFields.ID)} of ${collection.namespace.collectionName} has no $field " +
                "that is a text, $effect; correct it in the 9.x store, or remove the stream.",
        )
    }

    /**
     * The command a group of streams records: a string, or a number or boolean as its text, matching [NineXStream];
     * empty when it records none; null for an object, array, date, binary or other non-scalar, left to the stream's own
     * check or skipped when the instance is excluded.
     */
    private fun Document.commandName(): String? = when (val value = get("command")) {
        null -> ""
        is String -> value
        is Number, is Boolean -> value.toString()
        else -> null
    }

    private fun Document.aggregate(): NineXAggregate = NineXAggregate(getString("context"), getString("aggregate"))

    private fun Document.count(): Long = (get("count") as Number).toLong()

    /** The counts of each name, added up. */
    private fun List<Pair<String, Long>>.summed(): Map<String, Long> =
        groupBy({ it.first }) { it.second }.mapValues { it.value.sum() }

    internal companion object {
        /**
         * Whether a stream's aggregate id is a text, or null or none at all, which read as the empty one
         * ([RefusedIds]): the type itself, as a pattern or a range matches the members of an array too.
         */
        private val TEXT_ID: Document = Document(
            "\$in",
            listOf(Document("\$type", "\$$AGGREGATE_ID"), listOf("string", "null", "missing")),
        )

        /**
         * The characters an id V10 refuses may begin or end with, more than it refuses: every control character and
         * every Unicode white space (`Zs`, `Zl`, `Zp`, and their neighbours), and the `.` of `.` and `..`.
         */
        private const val ENDS = "\\x{0}-\\x{20}\\x{7f}-\\x{a0}\\x{1680}\\x{180e}\\x{2000}-\\x{200f}" +
            "\\x{2028}-\\x{202f}\\x{205f}-\\x{206f}\\x{3000}\\x{feff}."

        /**
         * The ids that may be refused ([RefusedIds]): the empty one, one beginning or ending with one of
         * [ENDS], one holding a control character, one of 129 code points or more, as an id longer than admission
         * takes (256 UTF-16 units) or of more than its 512 bytes in UTF-8 has (a code point is at most 4 of them),
         * and one holding `/`, `;` or `\`; then none at all, and [AggregateRef.UNASSIGNED]. Two matches on 9.x's
         * `(aggregateId, version)` index, each fetching only the streams it matches: the regular expression alone is
         * matched against the index's keys, and one match of it and of null would fetch every stream to tell a null.
         */
        val REFUSED_CANDIDATES: List<Bson> = listOf(
            Filters.regex(
                AGGREGATE_ID,
                "^$|^[$ENDS]|[$ENDS]$|[\\x{0}-\\x{1f}\\x{7f}-\\x{9f}]|^.{129}|[/;\\\\]",
                "s",
            ),
            Filters.`in`(AGGREGATE_ID, null, AggregateRef.UNASSIGNED),
        )

        /** Whether a stream's `header` is a document, or absent/null (as opposed to a stray scalar or array). */
        private val HEADER_OBJECT: Document = Document("\$eq", listOf(Document("\$type", "\$$HEADER"), "object"))
        private val HEADER_ABSENT: Document =
            Document("\$in", listOf(Document("\$type", "\$$HEADER"), listOf("null", "missing", "undefined")))

        /** A stream's headers as pairs, none when it records no document: a field name with a dot is no path. */
        private val HEADER_PAIRS: Document = Document(
            "\$objectToArray",
            Document("\$cond", listOf(HEADER_OBJECT, "\$$HEADER", Document())),
        )

        /** The names of a stream's headers, as it records them. */
        private val HEADERS_OF_STREAM: Document =
            Document("\$map", Document("input", HEADER_PAIRS).append("in", "\$\$this.k"))

        /** The headers naming a stream's command, the first one written winning. */
        private val COMMAND_HEADERS =
            listOf(NineXHeaders.UPSTREAM_NAME, NineXHeaders.DOTTED_UPSTREAM_NAME, NineXHeaders.COMMAND_NAME)

        /**
         * A stream's command name, as [NineXStream.commandName] reads it: `upstream_name`, else an older 9.x's
         * `upstream.name`, else its `command.name`; missing or null when it names none; an empty document when
         * `header` is neither a document nor absent/null/undefined so [commandName] skips it without counting it as
         * lacking a command.
         */
        private val COMMAND_OF_STREAM: Document = Document(
            "\$cond",
            listOf(
                HEADER_OBJECT,
                Document(
                    "\$let",
                    Document(
                        "vars",
                        Document("pairs", HEADER_PAIRS),
                    ).append(
                        "in",
                        Document(
                            "\$arrayElemAt",
                            listOf(
                                Document(
                                    "\$concatArrays",
                                    COMMAND_HEADERS.map { key ->
                                        Document(
                                            "\$map",
                                            Document(
                                                "input",
                                                Document(
                                                    "\$filter",
                                                    Document("input", "\$\$pairs")
                                                        .append("cond", Document("\$eq", listOf("\$\$this.k", key))),
                                                ),
                                            ).append("in", "\$\$this.v"),
                                        )
                                    },
                                ),
                                0,
                            ),
                        ),
                    ),
                ),
                Document("\$cond", listOf(HEADER_ABSENT, null, Document())),
            ),
        )
    }
}
