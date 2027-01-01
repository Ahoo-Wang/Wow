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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.viewstore.server

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.api.read.dynamic
import me.ahoo.wow.query.read.QueryNotServedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.viewstore.api.ViewStoreContract
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.atomic.AtomicReference

/**
 * The views' snapshots as the view store reads them for itself: as stored, their configs being free-form, and as
 * trusted code, which no access policy restricts, so each reader keeps to its application and space.
 *
 * What cannot be read is refused as a store that is unavailable, which a caller may retry, and never passed off as no
 * view: on a node without snapshot queries ([rows], and [requireServed] at startup), and where none is found while the
 * snapshots are known to miss some ([found]).
 */
internal class ViewSnapshots(private val queries: () -> NodeQueryApi?) {
    /** The queries of the views' snapshots, each answer's freshness told to [listener]. */
    fun rows(listener: FreshnessListener = FreshnessListener { }): RowQueries<ObjectNode> {
        val api = queries() ?: throw StorageUnavailableException("No snapshot query API is available for $VIEW.")
        return try {
            api.trusted().observing(listener).snapshots(VIEW).dynamic<ObjectNode>()
        } catch (unserved: QueryNotServedException) {
            throw StorageUnavailableException("No snapshot query serves $VIEW.", unserved)
        }
    }

    /**
     * What [read] finds, in one query or several. Nothing found while the snapshots are rebuilding or behind may be
     * there all the same, so it is refused, unless [allowEmpty] says that the caller has another answer. What is found
     * is answered however fresh it is, and so is nothing where the node cannot tell ([ReadFreshness.UNKNOWN]).
     *
     * [freshness] is told once of an answered read, the worst of its queries' ([ReadFreshness.worse]), which may run in
     * parallel; of a refused one, or one that queried nothing, it is told nothing.
     */
    suspend fun <R> found(
        allowEmpty: suspend () -> Boolean = { false },
        freshness: FreshnessListener = FreshnessListener { },
        read: suspend RowQueries<ObjectNode>.() -> List<R>,
    ): List<R> {
        val worst = AtomicReference<ReadFreshness?>(null)
        val result = rows { told -> worst.updateAndGet { current -> current?.worse(told) ?: told } }.read()
        val observed = worst.get() ?: return result
        val missing = observed == ReadFreshness.REBUILDING || observed == ReadFreshness.BEHIND
        if (result.isEmpty() && missing && !allowEmpty()) {
            throw StorageUnavailableException("View snapshots are ${observed.wire}; retry once caught up.")
        }
        freshness.read(observed)
        return result
    }

    /**
     * Refuses to start a node that serves no snapshot query of an aggregate of the view store, whose reads and claims
     * would all be refused; [memoryBackend] says whether its stores are in memory, whose queries are a switch.
     */
    fun requireServed(memoryBackend: Boolean) {
        val trusted = queries()?.trusted() ?: throw WowConfigurationException(
            QUERY_ENABLED,
            null,
            "The view store reads the views through the node's queries, and the node has none.",
            "Leave $QUERY_ENABLED on.",
        )
        val unserved = SERVED.filter { type ->
            try {
                trusted.snapshots(type)
                false
            } catch (_: QueryNotServedException) {
                true
            }
        }
        val first = unserved.firstOrNull() ?: return
        throw WowConfigurationException(
            if (memoryBackend) MEMORY_QUERIES else "wow.aggregates.[${first.context}.${first.name}].query.snapshot.store",
            null,
            "The view store reads the snapshots of $unserved, and no query backend of the node serves them.",
            if (memoryBackend) {
                "Leave $MEMORY_QUERIES on: the memory backend serves them then."
            } else {
                "Keep them on a store whose snapshots are queried, or give the node a QueryBindings<AggregateType> bean."
            },
        )
    }

    private companion object {
        val VIEW = ViewStoreContract.View.TYPE
        val SERVED: List<AggregateType> =
            listOf(VIEW, ViewStoreContract.ViewPreferences.TYPE, ViewStoreContract.DatasetWording.TYPE)

        const val QUERY_ENABLED = "wow.query.enabled"
        const val MEMORY_QUERIES = "wow.query.memory.enabled"
    }
}
