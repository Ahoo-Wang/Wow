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

package me.ahoo.wow.viewstore.server

import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.viewstore.api.SystemView
import me.ahoo.wow.viewstore.api.ViewAudience
import me.ahoo.wow.viewstore.api.ViewEntry
import me.ahoo.wow.viewstore.api.ViewKind
import me.ahoo.wow.viewstore.domain.view.ViewReads
import me.ahoo.wow.viewstore.server.system.StoredSystemViews
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.atomic.AtomicReference

/**
 * The view reads of the view store's routes: the system views from [systemViews], the saved views from the view
 * snapshots. The snapshots are read as trusted code, the view store's own, which no access policy restricts, so each
 * read keeps to its application and space here as the views' access policy does for a caller's query
 * ([ViewStoreConfiguration]). A read that cannot tell whether a view is there fails as a store that is unavailable
 * ([ViewSnapshots]).
 */
class QueriedViewReads(
    private val systemViews: StoredSystemViews,
    queries: () -> NodeQueryApi?,
) : ViewReads {
    private val snapshots = ViewSnapshots(queries)

    override suspend fun systemViews(
        tenantId: String,
        appId: String,
        definitionId: String?,
        freshness: FreshnessListener,
    ): List<SystemView> = systemViews.systemViews(tenantId, appId, definitionId, freshness)

    override suspend fun systemView(
        tenantId: String,
        appId: String,
        id: String,
        freshness: FreshnessListener,
    ): SystemView? = systemViews.systemView(tenantId, appId, id, freshness)

    override suspend fun savedViews(
        tenantId: String,
        appId: String,
        id: String,
        owners: Set<String>,
        spaceId: String?,
        freshness: FreshnessListener,
    ): List<ViewEntry> {
        val query = listQuery {
            filter {
                tenantId(tenantId)
                id(id)
                or { owners.forEach { ownerId(it) } }
                if (spaceId != null) {
                    spaceId(spaceId)
                }
                APP_ID eq appId
            }
            limit(owners.size)
        }
        // A system view opens though the snapshots are behind. For any other id, a view the caller may not see and one
        // that is not there are refused alike. What that check read is told too, for the answer rests on it, but only
        // once the read is answered: a refusal tells nothing.
        val fallbackFreshness = AtomicReference<ReadFreshness?>(null)
        val saved = snapshots.found(
            allowEmpty = {
                val systemView = systemViews.systemView(tenantId, appId, id) { told ->
                    fallbackFreshness.updateAndGet { current -> current?.worse(told) ?: told }
                }
                systemView != null
            },
            freshness = freshness,
        ) {
            list(query).toList().map { it.toEntry() }
        }
        fallbackFreshness.get()?.let(freshness::read)
        return saved
    }

    @Suppress("UNCHECKED_CAST")
    private fun ObjectNode.toEntry(): ViewEntry {
        val state = this["state"]
        val version = this["version"].asInt()
        return ViewEntry.of(
            id = this["aggregateId"].asString(),
            definitionId = state["definitionId"].asString(),
            title = state["title"].asString(),
            kind = ViewKind.fromWire(state["kind"].asString()),
            scope = ViewAudience.ofOwner(this["ownerId"].asString()),
            revision = version.toString(),
            config = WowJson.mapper.convertValue(state["config"], Map::class.java) as Map<String, Any?>,
            version = version,
        )
    }
}

/** The snapshot field every view keeps its application in. */
private const val APP_ID: String = "state.appId"
