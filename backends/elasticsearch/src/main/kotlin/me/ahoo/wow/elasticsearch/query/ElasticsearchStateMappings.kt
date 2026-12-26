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
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.SlicesCalculation
import co.elastic.clients.elasticsearch._types.mapping.Property
import co.elastic.clients.elasticsearch.indices.PutMappingRequest
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Job
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.io.StringReader
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeSource

/**
 * The mapping of the fields of the payloads whose index does not map them dynamically (a snapshot's `state`, an
 * event's `body`), from the payload's logical schema, the Manifest's: Elasticsearch indexes a field only once its index
 * maps it, so these are its query indexes. The access attributes, which the index maps dynamically as it meets their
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
 * What an index lacks and what it maps otherwise is one plan of its mapping as read ([ElasticsearchIndexStatePlanner]),
 * which the load of a schema ([load]), its management and its inspection ([manage]) share. Mapping puts the plan in one
 * request and plans again on the mapping read back, so what is answered, and remembered, is what the index holds,
 * never what was asked of it: an index that maps a field otherwise (a field's kind cannot change) is never remembered
 * as settled (#10756), and is logged once with the remedy. A plan the index has no room for is refused before anything
 * is written ([ElasticsearchFieldBudget], #10757).
 *
 * [manage] also adds the `text` field to a string the index maps as a `keyword` once its schema marks it; once it added
 * some, it indexes the documents written before them again ([rewrite]), so they are found by the new fields too. A
 * field the index maps already is otherwise left as it is: a `text` field whose marker was removed stays, and is no
 * longer searched.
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
    /** Where each payload lies in a document: one index's payloads are mapped together, in one request. */
    vararg payloads: ElasticsearchPayload,
    /** How many documents a second [rewrite] indexes again, `-1` for no limit. */
    private val rewriteRate: Int = DEFAULT_REWRITE_RATE,
    /** Times the looks at a rewrite's task ([ElasticsearchRewrites]); a test passes one it moves. */
    timeSource: TimeSource = TimeSource.Monotonic,
    /** Page size of the paged fallback rewrite ([ElasticsearchPagedRewrite]); tests may lower it to force paging. */
    rewritePageSize: Int = ElasticsearchPagedRewrite.DEFAULT_PAGE_SIZE,
) {
    private val payloads: List<ElasticsearchPayload> = payloads.toList()

    /** Below which paths a field newly mapped owes a rewrite of the earlier documents. */
    private val rewritten: List<String> = this.payloads.filter { it.rewrites }.map { "${it.path}." }

    /** The plan each index was read to hold whole, so a load maps nothing twice; no other plan is remembered. */
    private val managed = ConcurrentHashMap<String, IndexStatePlan>()

    /** The indices [warnUnmappedAccess] warned of, each once. */
    private val warned = ConcurrentHashMap.newKeySet<String>()

    /** What each index was last logged to map otherwise ([reportInvalid]). */
    private val reported = ConcurrentHashMap<String, Set<InvalidField>>()

    /** The budget each index was last logged to have no room for ([refusal]). */
    private val refused = ConcurrentHashMap<String, FieldBudget>()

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
     * (`validate`): the fields it created, and those the index still lacks or maps otherwise, as read back. When
     * [create] and the index's mapping `_meta` persists an unfinished rewrite ([ElasticsearchIndices.META_REWRITE]),
     * it is resumed even if no new fields are created (#8958). Fails with an [IllegalStateException] that says how to
     * raise the index's field limit when the fields do not fit it (#10757).
     */
    suspend fun manage(index: String, schema: LogicalQuerySchema, create: Boolean = true): ElasticsearchMappingReport {
        val settled = settle(index, schema, create) ?: return ElasticsearchMappingReport()
        val plan = settled.plan
        if (plan.stored.provisional) return ElasticsearchMappingReport()
        // A field another node mapped otherwise meanwhile was lacking, and was not created: it is invalid.
        val absent = (plan.missing + plan.invalidPaths).toSet()
        return ElasticsearchMappingReport(
            created = settled.lacking.filterNot { it in absent },
            missing = plan.missing,
            invalid = plan.invalidPaths,
        )
    }

    /**
     * The mapping of [index] a load of [schema] binds its fields to, once [manage]d the same way: the very mapping its
     * plan judged. Null when [schema] holds none of the payloads: nothing was read.
     */
    suspend fun load(index: String, schema: LogicalQuerySchema, create: Boolean): ElasticsearchIndexMapping? =
        settle(index, schema, create)?.plan?.stored

    /** The plan [index] is left with, once what it lacked is mapped when [create]; null when [schema] maps nothing. */
    private suspend fun settle(index: String, schema: LogicalQuerySchema, create: Boolean): Settled? {
        managed[index]?.takeIf { it.schema === schema }?.let { return Settled(emptyList(), it) }
        if (payloads.all { it.value(schema) == null }) return null
        val first = read(index, schema)
        // An index that does not exist yet lacks nothing: it is created, then mapped by a later load.
        if (first.stored.provisional) return Settled(emptyList(), first)
        val last = when {
            !create -> first
            first.missing.isEmpty() -> first.also { rewrites.resume(index, it.owed) }
            else -> map(index, first)
        }
        if (create) refused.remove(index)
        // Without [create] an owed rewrite was not resumed: a later call that may resume it must find it.
        if (last.ready && (create || last.owed.isEmpty())) managed[index] = last
        return Settled(first.missing, last)
    }

    /** The plan of [schema] on [index]'s mapping, read from the cluster now. */
    private suspend fun read(index: String, schema: LogicalQuerySchema): IndexStatePlan =
        ElasticsearchIndexStatePlanner.plan(schema, mappingResolver.refresh(index), payloads)
            .also { reportInvalid(index, it.invalid) }

    /**
     * Maps what [first] found missing on [index], and answers the plan of the mapping read back. A request that is
     * refused because another node mapped one of its fields otherwise meanwhile maps none of them, so it is planned
     * again on the mapping as it is now, at most [MAX_REPLANS] times: that field is then invalid, and the others are
     * mapped. A refusal the mapping read back does not explain is thrown.
     */
    private suspend fun map(index: String, first: IndexStatePlan): IndexStatePlan {
        var plan = first
        var replans = 0
        while (true) {
            requireRoom(index, plan.budget)
            val failure = put(index, plan)
            val next = read(index, plan.schema)
            if (failure == null || next.stored.provisional || next.missing.isEmpty()) return next
            if (ElasticsearchFailures.isFieldLimit(failure)) throw refusal(index, next.budget, failure)
            if (replans++ == MAX_REPLANS || next.mapping == plan.mapping) throw failure
            plan = next
        }
    }

    /** Before the request, and before any rewrite is recorded as owed: a refused plan leaves nothing behind. */
    private fun requireRoom(index: String, budget: FieldBudget) {
        if (budget.exceeded) throw refusal(index, budget)
    }

    /** Puts [plan]'s mapping on [index]: null once put, or Elasticsearch's refusal of the request as it stands. */
    private suspend fun put(index: String, plan: IndexStatePlan): ElasticsearchException? = try {
        val mapping = checkNotNull(plan.mapping) { "The plan of [$index] maps nothing." }
        if (plan.rewriting.isEmpty()) {
            rewrites.resume(index, plan.owed)
            putMapping(index, mapping)
        } else {
            // The rewrite is owed before the mapping is put: a mapping applied whose call failed owes it too.
            rewrites.owe(index, plan.owed) { putMappingWithRewrites(index, mapping, plan.rewriting) }
        }
        null
    } catch (failure: ElasticsearchException) {
        if (!ElasticsearchFailures.hasStatus(failure, ElasticsearchFailures.BAD_REQUEST)) throw failure
        failure
    }

    /**
     * The refusal of fields [index] has no room for, logged once for each [budget] so the operator sees how to raise
     * the limit. Thrown as an [IllegalStateException] so startup surfaces the remedy directly while query schema loads
     * ([me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapter]) wrap it in a client-safe
     * `QuerySchemaUnavailableException` that keeps cluster paths and settings out of HTTP responses.
     */
    private fun refusal(
        index: String,
        budget: FieldBudget,
        cause: ElasticsearchException? = null,
    ): IllegalStateException {
        val message = ElasticsearchFieldBudget.refusal(index, budget)
        if (refused.put(index, budget) != budget) log.error { message }
        return IllegalStateException(message, cause)
    }

    /**
     * Logs the fields [index] maps otherwise than declared, with the remedy: once for each set of them, however often
     * the index is read, and again when the set changes or comes back after the index held none.
     */
    private fun reportInvalid(index: String, invalid: List<InvalidField>) {
        val fields = invalid.toSet()
        if (fields.isEmpty()) {
            reported.remove(index)
            return
        }
        if (reported.put(index, fields) == fields) return
        log.error {
            "Elasticsearch index [$index] maps fields otherwise than their schema declares: " +
                fields.joinToString { "${it.path} is mapped as ${it.mapped} and declared ${it.declared}" } +
                ". Elasticsearch cannot change a field's kind in place, so no query filters, sorts or groups them by " +
                "their declared kind until the index is rebuilt; its other fields are queried as before. " +
                "It holds nothing the log does not: delete [${ElasticsearchIndices.concreteOf(index)}] and " +
                "${ElasticsearchIndices.REBUILD}; ddl auto then creates it as declared."
        }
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
            val concurrentFields = after.concurrentlyMapped(beforeFields, excluded + kept)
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
     * Payload fields mapped in `this` below a [rewritten] payload that were absent in [beforeFields] and are not in
     * [excluded], omitting multi-fields whose newly mapped parent already carries the rewrite debt.
     */
    private fun ElasticsearchIndexMapping.concurrentlyMapped(
        beforeFields: Set<String>,
        excluded: Set<String>,
    ): List<String> {
        val newlyMapped = fields.entries
            .filter { (path, field) ->
                rewritten.any { path.startsWith(it) } && field.kind != Property.Kind.Object && path !in beforeFields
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
        val access = payloads.filterIsInstance<ElasticsearchPayload.Access>()
        if (index in warned || access.all { it.value(schema) == null }) return
        val stored = mappingResolver.currentOrLoad(index)
        if (stored.provisional) return
        val missing = ElasticsearchIndexStatePlanner.plan(schema, stored, access).missing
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

    /** What an index was found [lacking] at first, and the [plan] it is left with. */
    private class Settled(val lacking: List<String>, val plan: IndexStatePlan)

    internal companion object {
        /** How many documents a second a rewrite indexes again by default (`reindex-requests-per-second`). */
        const val DEFAULT_REWRITE_RATE = 1000
        private const val MAX_META_MERGE_ATTEMPTS = 3

        /** How often a mapping request that lost a race is planned again. */
        private const val MAX_REPLANS = 3

        private val log = KotlinLogging.logger {}
        private val nodes: JsonNodeFactory = JsonNodeFactory.instance
    }
}

/** What [ElasticsearchStateMappings.manage] did: the fields it mapped, and those it found missing or mapped otherwise. */
internal data class ElasticsearchMappingReport(
    val created: List<String> = emptyList(),
    val missing: List<String> = emptyList(),
    val invalid: List<String> = emptyList(),
)
