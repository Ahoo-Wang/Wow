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
import co.elastic.clients.elasticsearch._types.mapping.Property
import co.elastic.clients.elasticsearch.indices.PutMappingRequest
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.io.StringReader

/** The records of the rewrites the indices owe ([RewriteMeta]), as [ElasticsearchRewrites] reads and writes them. */
internal interface RewriteRecords {
    /** What [index] records now, read from the cluster; null when it owes nothing or does not exist. */
    suspend fun read(index: String): RewriteMeta?

    /**
     * Replaces what [index] records, as read now, by what [change] makes of it, and answers what stands once written,
     * read back. Nothing is written when [change] leaves it as it is, or when nothing is recorded: then the answer is
     * what was read. [settled] names the fields whose rewrite ended, which a repair must not owe again.
     *
     * Elasticsearch replaces a mapping's `_meta` whole and compares nothing, so of two nodes that write at once the
     * last one stands: who needs to know reads again ([ElasticsearchRewrites] waits before it trusts its claim).
     */
    suspend fun change(
        index: String,
        settled: Collection<String> = emptyList(),
        change: (RewriteMeta) -> RewriteMeta?,
    ): RewriteMeta?

    /**
     * Records that [index] owes a rewrite for [fields] too, those it maps, beside what it records now and also when it
     * records nothing: answers what stands then, as [change] does.
     */
    suspend fun owe(index: String, fields: Collection<String>): RewriteMeta?
}

/**
 * The records as the index mappings hold them, in `_meta.wow_rewrite`: every write keeps the other `_meta` entries
 * (`wow_index`, `wow_format`, ...), and then reads the mapping back, so that a field another node mapped while the
 * write was in flight never loses its debt (#9416).
 */
internal class ElasticsearchRewriteRecords(
    private val client: ElasticsearchAsyncClient,
    private val mappingResolver: ElasticsearchIndexMappingResolver,
    /** Below which paths a field newly mapped owes a rewrite of the earlier documents: `state.`, say. */
    private val rewritten: List<String>,
) : RewriteRecords {
    override suspend fun read(index: String): RewriteMeta? = mappingResolver.refresh(index).rewriteMeta

    override suspend fun change(
        index: String,
        settled: Collection<String>,
        change: (RewriteMeta) -> RewriteMeta?,
    ): RewriteMeta? = replace(index, settled) { it.rewriteMeta?.let(change) }

    override suspend fun owe(index: String, fields: Collection<String>): RewriteMeta? =
        replace(index, settled = emptyList()) { mapping ->
            (mapping.rewriteMeta ?: RewriteMeta(emptyList())).owing(fields.filter { it in mapping.fields })
        }

    /** Records on [index] what [record] makes of its mapping as read now, and answers what stands once written. */
    private suspend fun replace(
        index: String,
        settled: Collection<String>,
        record: (ElasticsearchIndexMapping) -> RewriteMeta?,
    ): RewriteMeta? {
        val existing = mappingResolver.refresh(index)
        if (existing.provisional) return null
        val current = existing.rewriteMeta
        val next = record(existing)?.normalized()
        if (next == current) return current
        val acknowledged = putMapping(index, metaOf(existing, next))
        // Even an unacknowledged mapping PUT was applied on the cluster and can have dropped a concurrent field's debt:
        // reconcile before checking acknowledgement (#9416).
        val reconciled = reconcileOwed(
            index = index,
            initialFields = existing.fields.keys,
            mustKeep = emptySet(),
            excluded = settled.toSet(),
            requiredFields = emptyList(),
        )
        check(acknowledged) {
            "Elasticsearch did not acknowledge the rewrite record of [$index]."
        }
        check(reconciled.acknowledged) {
            "Elasticsearch did not acknowledge preserving concurrent rewrite debt of [$index]."
        }
        return reconciled.record
    }

    /**
     * Puts [mapping], which maps [created], with those fields added to what [index] owes as read now: a run another
     * node claimed or started stays as it is, and does not cover them (#9416). Whether every node acknowledged it.
     */
    suspend fun putOwing(index: String, mapping: ObjectNode, created: List<String>): Boolean {
        val fresh = mappingResolver.refresh(index)
        if (fresh.provisional) return false
        val owing = fresh.rewriteMeta?.owing(created) ?: RewriteMeta(created)
        val body = mapping.deepCopy().also {
            it.set("_meta", ElasticsearchIndexMapping.metaWithRewrite(fresh.meta, owing))
        }
        val acknowledged = putMapping(index, body)
        // Even an unacknowledged mapping PUT was applied on the cluster: reconcile concurrent `_meta` debt before
        // reporting the unacknowledged status (#9416).
        val reconciled = reconcileOwed(
            index = index,
            initialFields = fresh.fields.keys,
            mustKeep = created.toSet(),
            excluded = emptySet(),
            requiredFields = created,
        )
        return acknowledged && reconciled.acknowledged
    }

    /** Puts [body] on [index], and has its mapping read again: whether every node acknowledged it. */
    suspend fun putMapping(index: String, body: ObjectNode): Boolean {
        val response = client.indices().putMapping(
            PutMappingRequest.of {
                it.index(index).withJson(StringReader(WowJson.mapper.writeValueAsString(body)))
            },
        ).awaitElasticsearch()
        mappingResolver.evict(index)
        return response.acknowledged()
    }

    /**
     * Verifies `_meta.wow_rewrite` after a write that set `_meta`: if another node concurrently mapped payload fields
     * or replaced `_meta` while the write was in flight, re-merges [mustKeep] and any concurrently mapped payload
     * fields (outside [excluded]) into the fields owed, beside the run recorded then (#9416).
     */
    private suspend fun reconcileOwed(
        index: String,
        initialFields: Set<String>,
        mustKeep: Set<String>,
        excluded: Set<String>,
        requiredFields: List<String>,
    ): Reconciled {
        var beforeFields = initialFields
        var kept = mustKeep
        var record: RewriteMeta? = null
        repeat(MAX_META_MERGE_ATTEMPTS) {
            val after = mappingResolver.refresh(index)
            val stored = after.rewriteMeta
            if (after.provisional || !requiredFields.all { it in after.fields }) return Reconciled(true, stored)
            kept = kept + after.concurrentlyMapped(beforeFields, excluded + kept)
            val needed = stored?.owing(kept) ?: RewriteMeta(kept.toList()).normalized()
            if (needed == stored) return Reconciled(true, stored)
            if (!putMapping(index, metaOf(after, needed))) return Reconciled(false, needed)
            record = needed
            beforeFields = after.fields.keys
        }
        return Reconciled(true, record)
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

    /** A mapping request that sets nothing but `_meta`: [existing]'s, with [rewrite] as its record. */
    private fun metaOf(existing: ElasticsearchIndexMapping, rewrite: RewriteMeta?): ObjectNode =
        JsonNodeFactory.instance.objectNode().also {
            it.set("_meta", ElasticsearchIndexMapping.metaWithRewrite(existing.meta, rewrite))
        }

    /** What a write left behind: whether every node took its repairs too, and the [record] that stands. */
    private class Reconciled(val acknowledged: Boolean, val record: RewriteMeta?)

    private companion object {
        const val MAX_META_MERGE_ATTEMPTS = 3
    }
}
