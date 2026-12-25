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

package me.ahoo.wow.elasticsearch.query

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.Conflicts
import co.elastic.clients.elasticsearch._types.SlicesCalculation
import co.elastic.clients.elasticsearch._types.mapping.Property
import co.elastic.clients.elasticsearch.indices.PutMappingRequest
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Job
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.alternativesOrSelf
import me.ahoo.wow.query.schema.isFreeObject
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.EventFields
import me.ahoo.wow.spi.json.query.EventStreamFields
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.io.StringReader
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeSource

/**
 * The mapping of the fields of a payload whose index does not map it dynamically (a snapshot's `state`, an event's
 * `body`), from the payload's logical schema, the Manifest's: Elasticsearch indexes a field only once its index maps
 * it, so these are its query indexes. The access attributes, which the index maps dynamically as it meets their
 * values, are mapped so too, up front ([ElasticsearchPayload.Access]).
 *
 * Each value maps by its logical type: a string to a `keyword` (capped at [ElasticsearchSnapshotIndex.KEYWORD_LIMIT]),
 * with a `text` field for full-text search when its schema marks it as prose ([QueryValueSchema.text]), a date string
 * to a `date`, an integer (an epoch included) to a `long`, a
 * decimal to a `double`, a boolean to a `boolean`, an object to its properties, an array of objects to a `nested`
 * field (so a predicate matches one element and an aggregation expands them), a map (an object of any keys) to a
 * `flattened` field, an array to its items' mapping. A value of several types, or of none known, is not mapped: it
 * stays in `_source`, unindexed.
 *
 * [manage] adds the fields an index lacks and reports those it maps otherwise (a field's type cannot change), and adds
 * the `text` field to a string the index maps as a `keyword` once its schema marks it; once it added some, it indexes
 * the documents written before them again ([rewrite]), so they are found by the new fields too. A field the index maps
 * already is otherwise left as it is: a `text` field whose marker was removed stays, and is no longer searched.
 *
 * The rewrite reads the index as last refreshed, so the index is refreshed first, and until its task has ended clean
 * the index owes it: [follow], which each query of the index calls, runs it again when it did not end so
 * ([ElasticsearchRewrites], #8953). The owed fields are persisted in the index mapping's `_meta`
 * ([ElasticsearchIndices.META_REWRITE]) alongside `wow_index` and `wow_format` when the fields are mapped and removed
 * once the rewrite ends, so another node or a restarted one resumes an unfinished rewrite instead of recording the
 * index as managed (#8958).
 */
internal class ElasticsearchStateMappings(
    private val client: ElasticsearchAsyncClient,
    private val mappingResolver: ElasticsearchIndexMappingResolver,
    /** Where the payload lies in each document. */
    private val payload: ElasticsearchPayload,
    /** How many documents a second [rewrite] indexes again, `-1` for no limit. */
    private val rewriteRate: Int = DEFAULT_REWRITE_RATE,
    /** Times the looks at a rewrite's task ([ElasticsearchRewrites]); a test passes one it moves. */
    timeSource: TimeSource = TimeSource.Monotonic,
    /** Page size of the paged fallback rewrite ([ElasticsearchPagedRewrite]); tests may lower it to force paging. */
    rewritePageSize: Int = ElasticsearchPagedRewrite.DEFAULT_PAGE_SIZE,
) {
    /** The logical schemas each index was found to map already, so a load maps nothing twice. */
    private val managed = ConcurrentHashMap<String, LogicalQuerySchema>()

    /** The indices [warnUnmappedAccess] warned of, each once. */
    private val warned = ConcurrentHashMap.newKeySet<String>()

    private val pagedRewrite = ElasticsearchPagedRewrite(
        client = client,
        rewriteRate = rewriteRate,
        pageSize = rewritePageSize,
        timeSource = timeSource,
    )

    /** The rewrites the indices owe, until their tasks end clean ([follow]). */
    private val rewrites = ElasticsearchRewrites(
        client = client,
        rewrite = ::rewrite,
        mapped = ::mapsAny,
        timeSource = timeSource,
        clear = ::clearOwed,
        rewritePaged = { index, _, active -> pagedRewrite.rewrite(index, active) },
    )

    /**
     * Maps the payload fields of [schema] that [index] lacks, when [create] (`auto`), else only reports them
     * (`validate`): the fields it created, and those it found missing or mapped otherwise. When [create] and the
     * index's mapping `_meta` persists an unfinished rewrite ([ElasticsearchIndices.META_REWRITE]), it is resumed even
     * if no new fields are created (#8958).
     */
    suspend fun manage(index: String, schema: LogicalQuerySchema, create: Boolean = true): ElasticsearchMappingReport {
        if (managed[index] === schema) return ElasticsearchMappingReport()
        val payloadValue = payload.value(schema) ?: return ElasticsearchMappingReport()
        val existing = mappingResolver.refresh(index)
        if (existing.provisional) return ElasticsearchMappingReport()
        val plan = Plan(existing, payload.mergesVariants, payload.keywordLimit)
        val properties = plan.properties(payload.path, payloadValue, ignoreFreeRoot = payload.mergesVariants)
        val persistedOwed = if (payload.rewrites) existing.owedRewrites else emptyList()
        if (plan.created.isEmpty() || !create) {
            return reportExisting(index, schema, plan, create, persistedOwed)
        }
        val mapping = payload.mapping(properties)
        val owedFields = if (payload.rewrites) (persistedOwed + plan.created).distinct() else plan.created.toList()
        val put: suspend () -> Boolean = if (payload.rewrites) {
            { putMappingWithRewrites(index, mapping, plan.created) }
        } else {
            { putMapping(index, mapping) }
        }
        // The rewrite is owed before the mapping is put: a mapping applied whose call failed owes it too.
        if (payload.rewrites) rewrites.owe(index, owedFields, put) else put()
        managed[index] = schema
        return ElasticsearchMappingReport(created = plan.created, invalid = plan.invalid)
    }

    private suspend fun reportExisting(
        index: String,
        schema: LogicalQuerySchema,
        plan: Plan,
        create: Boolean,
        persistedOwed: List<String>,
    ): ElasticsearchMappingReport {
        if (create && persistedOwed.isNotEmpty()) {
            rewrites.resume(index, persistedOwed)
        }
        val fullyManaged = plan.invalid.isEmpty() && plan.created.isEmpty()
        if (fullyManaged && (create || persistedOwed.isEmpty())) {
            managed[index] = schema
        }
        return ElasticsearchMappingReport(missing = plan.created, invalid = plan.invalid)
    }

    /**
     * Writes [mapping] with `_meta.wow_rewrite` merged from the latest cluster mapping, then reconciles the stored
     * `_meta` after the write lands so a concurrent mapping write on another node never loses rewrite debt (#9416).
     */
    private suspend fun putMappingWithRewrites(
        index: String,
        mapping: ObjectNode,
        created: List<String>,
    ): Boolean {
        val fresh = mappingResolver.refresh(index)
        if (fresh.provisional) return false
        val initialOwed = (fresh.owedRewrites + created).distinct()
        val body = mapping.deepCopy().also {
            it.set("_meta", ElasticsearchIndexMapping.metaWithRewrites(fresh.meta, initialOwed))
        }
        if (!putMapping(index, body)) return false
        return reconcileOwed(
            index = index,
            initialFields = fresh.fields.keys,
            mustKeep = created.toSet(),
            excluded = emptySet(),
            requiredFields = created,
        )
    }

    /**
     * Verifies `_meta.wow_rewrite` after a write that set `_meta`: if another node concurrently mapped payload fields
     * or replaced `_meta` while the write was in flight, re-merges [mustKeep] and any concurrently mapped payload
     * fields (outside [excluded]) into `_meta.wow_rewrite` (#9416).
     */
    private suspend fun reconcileOwed(
        index: String,
        initialFields: Set<String>,
        mustKeep: Set<String>,
        excluded: Set<String>,
        requiredFields: List<String>,
    ): Boolean {
        var beforeFields = initialFields
        var kept = mustKeep
        repeat(MAX_META_MERGE_ATTEMPTS) {
            val after = mappingResolver.refresh(index)
            if (after.provisional || !requiredFields.all { it in after.fields }) return true
            val concurrentFields = after.concurrentlyMapped(payload.path, beforeFields, excluded + kept)
            kept = kept + concurrentFields
            val needed = (after.owedRewrites + kept).distinct()
            if (needed.size == after.owedRewrites.size) return true
            val repair = nodes.objectNode().also {
                it.set("_meta", ElasticsearchIndexMapping.metaWithRewrites(after.meta, needed))
            }
            if (!putMapping(index, repair)) return false
            beforeFields = after.fields.keys
        }
        return true
    }

    /**
     * Payload fields mapped in `this` under [payloadPath] that were absent in [beforeFields] and are not in
     * [excluded], omitting multi-fields whose newly mapped parent already carries the rewrite debt.
     */
    private fun ElasticsearchIndexMapping.concurrentlyMapped(
        payloadPath: String,
        beforeFields: Set<String>,
        excluded: Set<String>,
    ): List<String> {
        val prefix = "$payloadPath."
        val newlyMapped = fields.entries
            .filter { (path, field) ->
                path.startsWith(prefix) && field.kind != Property.Kind.Object && path !in beforeFields
            }
            .mapTo(linkedSetOf()) { it.key }
        val coveredMultiFields = newlyMapped.flatMapTo(hashSetOf()) { path ->
            fields.getValue(path).multiFields
        }
        return newlyMapped.filterNot { it in excluded || it in coveredMultiFields }
    }

    private suspend fun putMapping(index: String, body: ObjectNode): Boolean {
        val response = client.indices().putMapping(
            PutMappingRequest.of {
                it.index(index).withJson(StringReader(WowJson.mapper.writeValueAsString(body)))
            },
        ).awaitElasticsearch()
        mappingResolver.evict(index)
        return response.acknowledged()
    }

    /**
     * Where the store's `ddl` maps nothing and no start check refuses what an index lacks (an events index under
     * `validate` and `none`, a snapshot index under `none`): warns once per index of the access attributes [schema]
     * declares and an existing [index] does not map. A policy that compares one refuses every [model] query it governs
     * until the index maps it, and nothing else would tell the operator.
     */
    suspend fun warnUnmappedAccess(index: String, schema: LogicalQuerySchema, model: String) {
        if (index in warned) return
        val missing = manage(index, schema, create = false).missing
        if (missing.isEmpty() || !warned.add(index)) return
        log.warn {
            "Elasticsearch index [$index] does not map the access attributes $missing, and its store's ddl maps " +
                "none: a policy that compares one of them refuses every $model query it governs until the index " +
                "maps it. Map each by its declared kind, as ddl auto does: a string as a keyword, an integer as a " +
                "long, a boolean as a boolean."
        }
    }

    /**
     * Indexes again, in the background, the documents of [index] written before [fields] were mapped, so that they are
     * found by them too: `_update_by_query` without a script, which keeps each `_source` as it is. It runs at
     * [rewriteRate] documents a second, in as many slices as the index has shards, so that a large index is not
     * rewritten at full speed beside its writes and queries (ES-5); a search of the new fields misses those documents
     * until the task ends. Returns the task's id: `GET _tasks/<id>` follows it, `POST _update_by_query/<id>/_rethrottle`
     * changes its rate. The client is told nothing of the task's end without polling it, so only its start is logged.
     */
    internal suspend fun rewrite(index: String, fields: List<String>): String {
        val task = client.updateByQuery {
            it.index(index)
                .conflicts(Conflicts.Proceed)
                .waitForCompletion(false)
                .requestsPerSecond(rewriteRate.toFloat())
                .slices { slices -> slices.computed(SlicesCalculation.Auto) }
        }.awaitElasticsearch().task()
        checkNotNull(task) { "Elasticsearch answered no task for the rewrite of [$index]." }
        log.info {
            "Elasticsearch index [$index] mapped $fields: its earlier documents are indexed again at " +
                "${if (rewriteRate < 0) "no limit" else "$rewriteRate a second"}, task [$task]; a search of these " +
                "fields misses them until the task ends."
        }
        return task
    }

    /**
     * Has the rewrite [index] owes looked at, apart from the caller, if any is due ([ElasticsearchRewrites.follow]):
     * each query of the index calls it. Returns the look launched, or null.
     */
    fun follow(index: String): Job? = rewrites.follow(index)

    /** Whether [index] maps any of [fields] now, read again from the cluster. */
    private suspend fun mapsAny(index: String, fields: List<String>): Boolean {
        val mapped = mappingResolver.refresh(index).fields
        return fields.any { it in mapped }
    }

    /**
     * Removes [fields] from the persisted rewrite debt in [index]'s mapping `_meta`, preserving every other `_meta`
     * entry (`wow_index`, `wow_format`, ...) and any field added concurrently by another node (#8958, #9416).
     */
    private suspend fun clearOwed(index: String, fields: List<String>) {
        val existing = mappingResolver.refresh(index)
        if (existing.provisional) return
        val current = existing.owedRewrites
        val remaining = current.filterNot { it in fields }
        if (remaining.size == current.size) return
        val body = nodes.objectNode().also {
            it.set("_meta", ElasticsearchIndexMapping.metaWithRewrites(existing.meta, remaining))
        }
        check(putMapping(index, body)) {
            "Elasticsearch did not acknowledge clearing the rewrite debt of [$index]."
        }
        check(
            reconcileOwed(
                index = index,
                initialFields = existing.fields.keys,
                mustKeep = emptySet(),
                excluded = fields.toSet(),
                requiredFields = emptyList(),
            ),
        ) {
            "Elasticsearch did not acknowledge preserving concurrent rewrite debt of [$index]."
        }
    }

    /** Whether [index] owes a rewrite of its earlier documents. */
    internal fun owes(index: String): Boolean = rewrites.owes(index)

    /** One walk of a payload's schema against an index's existing mapping. */
    private class Plan(
        private val existing: ElasticsearchIndexMapping,
        private val mergesVariants: Boolean,
        private val keywordLimit: Int?,
    ) {
        val created = mutableListOf<String>()
        val invalid = mutableListOf<String>()

        /** The mapping of [value] at [path], with only what the index lacks. */
        fun properties(path: String, value: QueryValueSchema, ignoreFreeRoot: Boolean = false): ObjectNode {
            val properties = nodes.objectNode()
            objectProperties(value, ignoreFreeRoot)
                ?.forEach { (name, child) -> field("$path.$name", child)?.let { properties.set(name, it) } }
            return nodes.objectNode().also { it.set("properties", properties) }
        }

        /** The mapping of the field [path] of [value], or null when the index has it all or it maps nothing. */
        private fun field(path: String, value: QueryValueSchema): ObjectNode? {
            val single = value.mappable(mergesVariants) ?: return null
            return when {
                single.kind == QueryValueKind.OBJECT && single.additionalProperties != null -> leaf(
                    path,
                    FLATTENED,
                    flattened()
                )
                single.kind == QueryValueKind.OBJECT -> container(path, Property.Kind.Object, single)
                single.kind == QueryValueKind.ARRAY -> {
                    val items = checkNotNull(single.items).mappable(mergesVariants) ?: return null
                    if (items.kind == QueryValueKind.OBJECT && items.additionalProperties == null) {
                        container(path, Property.Kind.Nested, items)
                    } else {
                        field(path, items)
                    }
                }
                single.kind == QueryValueKind.SCALAR -> scalar(path, single)
                else -> null
            }
        }

        private fun container(path: String, kind: Property.Kind, value: QueryValueSchema): ObjectNode? {
            val mapped = existing.fields[path]
            if (mapped != null && mapped.kind != kind) {
                invalid += path
                // Elasticsearch maps no object over a value: it would refuse the request, every other field with it.
                if (mapped.kind !in CONTAINERS) return null
            }
            val children = properties(path, value)
            val hasChildren = !children.path("properties").isEmpty
            return when {
                mapped != null && !hasChildren -> null
                mapped != null -> children.also { if (mapped.kind == Property.Kind.Nested) it.put("type", "nested") }
                else -> {
                    if (kind == Property.Kind.Nested) created += path
                    children.also { if (kind == Property.Kind.Nested) it.put("type", "nested") }
                        .takeIf { hasChildren || kind == Property.Kind.Nested }
                }
            }
        }

        private fun scalar(path: String, value: QueryValueSchema): ObjectNode? {
            val types = value.valueTypes
            return when {
                value.semanticType == Temporal.Date && types == setOf(QueryValueType.STRING) -> leaf(
                    path,
                    Property.Kind.Date,
                    date()
                )
                types == setOf(QueryValueType.STRING) -> keywordLeaf(path, value.text)
                types == setOf(QueryValueType.INTEGER) -> leaf(path, Property.Kind.Long, typed("long"))
                types == setOf(QueryValueType.DECIMAL) || types == NUMBERS -> leaf(
                    path,
                    Property.Kind.Double,
                    typed("double")
                )
                types == setOf(QueryValueType.BOOLEAN) -> leaf(path, Property.Kind.Boolean, typed("boolean"))
                else -> null
            }
        }

        private fun leaf(path: String, kind: Property.Kind, mapping: ObjectNode): ObjectNode? {
            val mapped = existing.fields[path]
            if (mapped == null) {
                created += path
                return mapping
            }
            if (mapped.kind != kind) invalid += path
            return null
        }

        /**
         * A string at [path]: a `keyword`, with its `text` field when [text]. An index that maps it as a `keyword`
         * without the `text` field gets the field added, its `ignore_above` restated as found; one that maps the `text`
         * field as anything but `text` reports it.
         */
        private fun keywordLeaf(path: String, text: Boolean): ObjectNode? {
            val mapped = existing.fields[path] ?: return keyword(text, keywordLimit).also { created += path }
            if (mapped.kind != Property.Kind.Keyword) {
                invalid += path
                return null
            }
            if (!text) return null
            val textPath = "$path.$TEXT_FIELD"
            val mappedText = existing.fields[textPath] ?: return keyword(true, mapped.ignoreAbove).also {
                created += textPath
            }
            if (mappedText.kind != Property.Kind.Text) invalid += textPath
            return null
        }

        private fun objectProperties(value: QueryValueSchema, ignoreFreeRoot: Boolean): Map<String, QueryValueSchema>? =
            value.mappable(mergesVariants, ignoreFreeRoot)?.takeIf { it.kind == QueryValueKind.OBJECT }?.properties
    }

    internal companion object {
        /** How many documents a second a rewrite indexes again by default (`reindex-requests-per-second`). */
        const val DEFAULT_REWRITE_RATE = 1000
        private const val MAX_META_MERGE_ATTEMPTS = 3

        private val log = KotlinLogging.logger {}
        private val nodes: JsonNodeFactory = JsonNodeFactory.instance
        private val NUMBERS = setOf(QueryValueType.INTEGER, QueryValueType.DECIMAL)
        private val FLATTENED: Property.Kind = Property.Kind.Flattened
        private val CONTAINERS = setOf(Property.Kind.Object, Property.Kind.Nested)

        private fun typed(type: String): ObjectNode = nodes.objectNode().put("type", type)

        /** The `text` field of a string marked as prose; full-text searches bind it by this name. */
        const val TEXT_FIELD = "text"

        /** A `keyword` capped at [ignoreAbove] when it is set, with a `text` field when [text]. */
        private fun keyword(text: Boolean, ignoreAbove: Int?): ObjectNode = typed("keyword").also { keyword ->
            ignoreAbove?.let { keyword.put("ignore_above", it) }
            if (text) keyword.putObject("fields").set(TEXT_FIELD, typed("text"))
        }

        /**
         * A `date`, which keeps milliseconds: a filter compares a date at its millisecond on every store, and a sort
         * takes two instants within one as equal. Not a `date_nanos`, which holds about 1970 to 2262 only: any other
         * date would lose its index without an error, as the indices ignore what a field cannot hold.
         */
        private fun date(): ObjectNode = typed("date").put("format", "strict_date_optional_time||epoch_millis")

        private fun flattened(): ObjectNode = typed(
            "flattened"
        ).put("ignore_above", ElasticsearchSnapshotIndex.KEYWORD_LIMIT)
    }
}

/**
 * The value one field maps: the one non-null alternative of this value; with [merge], the alternatives of the variants
 * of a union taken together when they map alike (objects as one object of all their properties, scalars of one type as
 * that scalar, arrays as an array of their items); null when they do not, or there is none. A free object
 * (`{"type": "object"}`, open with no declared properties) may hold values of any JSON type under any name, so it is
 * never merged with typed objects (#10196), unless it is a direct alternative at the payload root when
 * [ignoreFreeRoot] holds (an undescribed or system event's body).
 */
internal fun QueryValueSchema.mappable(merge: Boolean, ignoreFreeRoot: Boolean = false): QueryValueSchema? {
    val raw = if (ignoreFreeRoot && kind == QueryValueKind.UNION) {
        alternatives.filterNot { it.isFreeObject }
    } else {
        listOf(this)
    }
    val branches = raw.flatMap { it.alternativesOrSelf() }.filter { it.kind != QueryValueKind.NULL }
    branches.singleOrNull()?.let { return it }
    if (!merge || branches.isEmpty()) return null
    val first = branches.first()
    return when {
        branches.all { it.isMergeableObject } ->
            QueryValueSchema(
                QueryValueKind.OBJECT,
                properties = branches.flatMap { it.properties.keys }.distinct().associateWith { name ->
                    unionOf(branches.mapNotNull { it.properties[name] })
                },
            )
        // One field for every variant: prose only when every variant says so.
        branches.all {
            it.kind == QueryValueKind.SCALAR && it.valueTypes == first.valueTypes &&
                it.semanticType == first.semanticType
        } -> branches.firstOrNull { !it.text } ?: first
        branches.all { it.kind == QueryValueKind.ARRAY } ->
            QueryValueSchema(QueryValueKind.ARRAY, items = unionOf(branches.map { checkNotNull(it.items) }))
        else -> null
    }
}

private val QueryValueSchema.isMergeableObject: Boolean
    get() = kind == QueryValueKind.OBJECT && additionalProperties == null && !isFreeObject

private fun unionOf(values: List<QueryValueSchema>): QueryValueSchema =
    values.distinct().singleOrNull() ?: QueryValueSchema(QueryValueKind.UNION, alternatives = values.distinct())

/**
 * Where the payload whose fields [ElasticsearchStateMappings] maps lies in a document: its dotted [path], its logical
 * [value] in a model's schema, and the mapping request that adds [properties][mapping] to it.
 */
internal interface ElasticsearchPayload {
    val path: String

    /** Whether the variants of a union payload (the events' bodies) map together, each field once. */
    val mergesVariants: Boolean

    /** The `ignore_above` of the payload's strings, null for none: a longer string is kept unindexed. */
    val keywordLimit: Int? get() = ElasticsearchSnapshotIndex.KEYWORD_LIMIT

    /**
     * Whether the documents written before a field was mapped may hold values of it, and are indexed again once it is
     * ([ElasticsearchStateMappings.rewrite]): those of a payload the index does not map dynamically do.
     */
    val rewrites: Boolean get() = true

    fun value(schema: LogicalQuerySchema): QueryValueSchema?

    fun mapping(properties: ObjectNode): ObjectNode

    /** A payload at the root of each document: a snapshot's `state`. */
    open class Root(override val path: String) : ElasticsearchPayload {
        override val mergesVariants: Boolean get() = false

        override fun value(schema: LogicalQuerySchema): QueryValueSchema? = schema.root.properties[path]

        override fun mapping(properties: ObjectNode): ObjectNode = JsonNodeFactory.instance.objectNode().also { root ->
            root.putObject("properties").set(path, properties)
        }
    }

    /**
     * The access attributes at the root of each document, `access`, as its model declares them, an event stream's
     * built-in owner and space among them (#7475). The index maps `access` dynamically, so it maps an attribute only
     * once a document holds a value of it: until then a comparison of the attribute binds no field, and a policy's
     * filter that compares it refuses the whole query. Mapped up front by their declared kinds, as the dynamic
     * templates map their values: a string a `keyword` none dropped as over-long (so an attribute's presence is exact),
     * an integer a `long`, a boolean a `boolean`, a multiple attribute as its items. No document is indexed again: one
     * that held a value of an attribute would have mapped it.
     */
    class Access(path: String) : Root(path) {
        override val keywordLimit: Int? get() = null

        override val rewrites: Boolean get() = false
    }

    /**
     * The bodies of a stream's events, `body` in each element of the nested `events`: one union of every event's body,
     * each field mapped once for all the events that declare it alike; a field two events declare
     * with different types is not mapped.
     */
    object EventBodies : ElasticsearchPayload {
        private val TEMPLATE = QueryPathTemplate(
            listOf(
                QueryPathSegment.Property(EventStreamFields.EVENTS),
                QueryPathSegment.Item,
                QueryPathSegment.Property(EventFields.BODY),
            ),
        )

        override val path: String = "${EventStreamFields.EVENTS}.${EventFields.BODY}"

        override val mergesVariants: Boolean get() = true

        override fun value(schema: LogicalQuerySchema): QueryValueSchema? = schema.values[TEMPLATE]

        override fun mapping(properties: ObjectNode): ObjectNode = JsonNodeFactory.instance.objectNode().also { root ->
            root.putObject("properties").putObject(EventStreamFields.EVENTS)
                .put("type", "nested")
                .putObject("properties").set(EventFields.BODY, properties)
        }
    }
}

/** What [ElasticsearchStateMappings.manage] did: the fields it mapped, and those it found missing or mapped otherwise. */
internal data class ElasticsearchMappingReport(
    val created: List<String> = emptyList(),
    val missing: List<String> = emptyList(),
    val invalid: List<String> = emptyList(),
)
