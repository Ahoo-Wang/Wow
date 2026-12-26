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

package me.ahoo.wow.spi.access

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The walks of a log's history ([AccessStamps] it also is): a walk of an aggregate type stamps each of its aggregates'
 * streams with the attributes of its current state, for the streams no commit stamped with the type's current access
 * schema (written before the log kept attributes, imported, or before the model declared what it declares now).
 *
 * The log pages the type's aggregates ([aggregates]) and keeps each type's walk beside the type in its registry
 * ([walk]): the access schema it is of, its monotonic claim epoch, the log's heads when it was claimed, how far it is,
 * and how many crossings of another schema have been recorded against it. Updates are whole-record compare-and-set
 * ([replace]), so concurrent claims and advances serialize cleanly.
 *
 * None of these creates the store of a type's history (its collection, its table): a type the log holds none of
 * ([holds]) has nothing to walk, and its first append creates its store as it would without walks. The step that
 * creates it records the walk completed for the schema the log [serve] for the type, if any.
 */
@InternalWowApi
interface AccessWalks : AccessStamps {
    /**
     * Whether the log holds a store of [type]'s history: one its first append created, or one created up front. A
     * type it holds none of has no walk, and claims none.
     */
    suspend fun holds(type: AggregateType): Boolean

    /**
     * At most [limit] aggregates of [type], in the log's own key order, after the page whose [AggregatePage.next] is
     * [after] (null: from the first); none of a type the log [holds] no store of.
     */
    suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage

    /** Linearizable read of [type]'s recorded walk; null before any first claim ([replace] from null). */
    suspend fun walk(type: AggregateType): AccessWalk?

    /**
     * Atomically replaces [type]'s recorded walk with [after] when every field of the recorded walk equals [before]
     * (or inserts [after] when [before] is null and none is recorded); returns whether it did. Records nothing and
     * returns false for a type the log [holds] no store of.
     */
    suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean

    /**
     * Tells the log the access schema its node serves for each type of [schemas], before it creates any of their
     * stores: the step that creates a type's store, an append or a table made up front, records the type's walk
     * completed for that schema in the same write ([AccessWalk.created]). Every stream a store this version created
     * holds was committed with its attributes, so there is nothing to walk. A store that exists keeps its walk, and a
     * log no node told (an importer's, a tool's) records none: its types' walks are claimed as before. Without this
     * call a log records none.
     */
    fun serve(schemas: Map<AggregateType, String>)

    /**
     * Runs [block] with a [ClaimedLog] bound to a linearizable claim read of [type]: every read through that handle is
     * causally ordered at or after the claim read.
     */
    suspend fun <T> afterClaim(type: AggregateType, block: suspend (ClaimedLog) -> T): T
}

/** A page of a type's aggregates ([AccessWalks.aggregates]), and the cursor of the next one; null after the last. */
@InternalWowApi
data class AggregatePage(val refs: List<AggregateRef>, val next: String?) {
    @InternalWowApi
    companion object {
        /** The page of [refs], at most [limit] of them: its cursor is the last one's ([cursorOf]) when it is full. */
        fun of(refs: List<AggregateRef>, limit: Int): AggregatePage =
            AggregatePage(refs, refs.takeIf { it.size >= limit }?.last()?.let(::cursorOf))

        /** The cursor after [ref] in a log ordered by id, then tenant: the id's length, the id, the tenant. */
        fun cursorOf(ref: AggregateRef): String = "${ref.id.length}:${ref.id}${ref.tenantId}"

        /** The aggregate id and the tenant of [cursor] ([cursorOf]). */
        fun keyOf(cursor: String): Pair<String, String> {
            val colon = cursor.indexOf(':')
            require(colon > 0) { "Not a cursor of aggregates: $cursor" }
            val start = colon + 1
            val end = start + cursor.substring(0, colon).toInt()
            return cursor.substring(start, end) to cursor.substring(end)
        }
    }
}

/**
 * The walk of one aggregate type, as its log records it ([AccessWalks.walk]): [schema], the type's access schema it
 * stamps with; [epoch], its monotonic claim epoch starting at 1; [heads], each partition's frontier when it was
 * claimed ([me.ahoo.wow.spi.log.EventLog.frontier]), which bound the streams it stamps (later ones are the follower's);
 * [cursor], the page of aggregates it is past (null: none yet); [walked], the aggregates it stamped; whether it is
 * [completed]; and [crossings], joins of another schema since this claim (above 0, it is claimed again once foreign
 * members have left).
 */
@InternalWowApi
data class AccessWalk(
    val schema: String,
    val epoch: Int,
    val heads: Map<Int, Long>,
    val cursor: String? = null,
    val walked: Long = 0,
    val completed: Boolean = false,
    /** Joins of another schema since this claim: above 0, it is claimed again once they have left. */
    val crossings: Int = 0,
) {
    init {
        require(epoch >= 1) { "An access walk's claim epoch starts at 1." }
        require(walked >= 0) { "Walked count is never negative." }
        require(crossings >= 0) { "Crossings count is never negative." }
    }

    /** Claims a new walk for [schema] over [heads], raising [epoch] by 1 and resetting progress and [crossings]. */
    fun claimed(schema: String, heads: Map<Int, Long>, completed: Boolean = false): AccessWalk =
        AccessWalk(schema, Math.addExact(epoch, 1), heads, completed = completed)

    /** Records a join of another schema against this claim, raising [crossings] by 1. */
    fun joined(): AccessWalk = copy(crossings = crossings + 1)

    @InternalWowApi
    companion object {
        /**
         * The [schema] of a walk an import claimed once the type's first streams were in: no node serves it, so the
         * nodes take it over as an unfinished walk of another schema and walk the type, unless the import's snapshot
         * step stamps the history and completes the walk in its place.
         */
        const val IMPORTING: String = "wow.import"

        /** The first walk claimed for [schema] over [heads], at epoch 1. */
        fun first(schema: String, heads: Map<Int, Long>, completed: Boolean = false): AccessWalk =
            AccessWalk(schema, epoch = 1, heads = heads, completed = completed)

        /**
         * The walk the creation of a type's store records for [schema], the one its log [AccessWalks.serve]:
         * epoch 1, completed, with nothing walked and no heads.
         */
        fun created(schema: String): AccessWalk = AccessWalk(schema, epoch = 1, heads = emptyMap(), completed = true)
    }
}
