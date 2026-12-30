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

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/**
 * What an index's mapping records of the rewrite of its earlier documents, its `_meta.wow_rewrite`
 * ([me.ahoo.wow.elasticsearch.ElasticsearchIndices.META_REWRITE], #10755): the one place the nodes of a service learn
 * from which rewrite the index owes and which of them runs it.
 *
 * ```json
 * { "fields": ["state.a", "state.b"], "covers": ["state.a"], "claim": "<opaque>" }
 * { "fields": ["state.a"] }
 * ```
 *
 * A 10.0 release candidate may have named a task of the server where the claim stands (`"task": "node:123"`): it is
 * read as the run of another node ([run]), and never written.
 *
 * An index that owes nothing has no such entry. Any other shape is read as far as it makes sense ([read]): the array of
 * fields a 10.0 release candidate wrote is no record at all, and a run that does not say what it covers is no run.
 */
internal data class RewriteMeta(
    /** Every field that owes a rewrite now, the ones the run covers among them. */
    val fields: List<String>,
    /** The fields the run settles once it ends: a field mapped while it runs is not among them, and owes the next. */
    val covers: List<String> = emptyList(),
    /** The task of the server a 10.0 release candidate started for the run: read only. */
    val task: String? = null,
    /** The token of the node that rewrites the index, or is about to. */
    val claim: String? = null,
) {
    /** What names the run, whichever version recorded it; null when none is recorded. */
    val run: String? get() = task ?: claim

    /** This record with [claim] on a run of every field it owes. */
    fun claimed(claim: String): RewriteMeta = RewriteMeta(fields, covers = fields, claim = claim)

    /** This record with its claim renewed as [claim], for the same run. */
    fun renewed(claim: String): RewriteMeta = copy(task = null, claim = claim)

    /** This record with no run: what it owes waits for the next one. */
    fun stopped(): RewriteMeta = RewriteMeta(fields)

    /** This record owing [more] too, its claim as it is. */
    fun owing(more: Collection<String>): RewriteMeta = copy(fields = (fields + more).distinct())

    /**
     * This record once a run of [done] ended: null when nothing is left to rewrite. The run it names is over with it,
     * unless it covers more than [done] did, and so is another one, started since.
     */
    fun settled(done: Collection<String>): RewriteMeta? {
        val left = copy(fields = fields - done.toSet())
        return (if (done.containsAll(covers)) left.stopped() else left).normalized()
    }

    /**
     * This record as it is compared: no field twice, and a run only when it names either a task or a claim, not both,
     * and what it covers. Null when it owes nothing: then the entry is left out.
     */
    fun normalized(): RewriteMeta? {
        val owed = fields.distinct()
        if (owed.isEmpty()) return null
        val runs = covers.isNotEmpty() && (task == null) != (claim == null)
        return if (runs) RewriteMeta(owed, covers.distinct(), task, claim) else RewriteMeta(owed)
    }

    /** This record as an index is given it: [normalized], its run only where a [claim] names it, never a [task]. */
    fun written(): RewriteMeta? = (if (claim == null) stopped() else this).normalized()

    /** This record as an entry of a mapping's `_meta`, its run as it was read. */
    fun toJson(): ObjectNode = JsonNodeFactory.instance.objectNode().also { node ->
        node.putArray(FIELDS).also { array -> fields.forEach(array::add) }
        run?.let { run ->
            node.putArray(COVERS).also { array -> covers.forEach(array::add) }
            node.put(if (task != null) TASK else CLAIM, run)
        }
    }

    companion object {
        private const val FIELDS = "fields"
        private const val COVERS = "covers"
        private const val TASK = "task"
        private const val CLAIM = "claim"

        /** The record [node] holds; null when it is absent, of another shape, or owes nothing. */
        fun read(node: JsonNode?): RewriteMeta? {
            if (node == null || !node.isObject) return null
            return RewriteMeta(node.names(FIELDS), node.names(COVERS), node.text(TASK), node.text(CLAIM)).normalized()
        }

        /**
         * The one record of a name several physical indices stand behind: what any of them owes, and the run one of them
         * names, a task before a claim. A request on the name writes it to every one of them.
         */
        fun merged(records: Collection<RewriteMeta>): RewriteMeta? {
            val run = records.firstOrNull { it.task != null } ?: records.firstOrNull { it.claim != null }
            return RewriteMeta(
                records.flatMap { it.fields },
                run?.covers.orEmpty(),
                run?.task,
                run?.claim,
            ).normalized()
        }

        private fun JsonNode.names(name: String): List<String> = get(name)
            ?.takeIf { it.isArray }
            ?.mapNotNull { it.takeIf(JsonNode::isString)?.stringValue() }
            .orEmpty()

        private fun JsonNode.text(name: String): String? =
            get(name)?.takeIf(JsonNode::isString)?.stringValue()?.takeIf(String::isNotBlank)
    }
}
