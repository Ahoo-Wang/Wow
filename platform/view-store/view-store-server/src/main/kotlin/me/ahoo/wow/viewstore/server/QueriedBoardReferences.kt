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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.query.dsl.cursorQuery
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.api.read.dynamic
import me.ahoo.wow.query.read.QueryNotServedException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.viewstore.api.ViewKind
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.api.ViewStoreContract
import me.ahoo.wow.viewstore.domain.view.BoardReference
import me.ahoo.wow.viewstore.domain.view.BoardReferences
import me.ahoo.wow.viewstore.domain.view.SharedBoardReferences
import me.ahoo.wow.viewstore.domain.view.ViewConfigs
import tools.jackson.databind.node.ObjectNode

/**
 * The dashboards every reader sees that reference a view, from the view snapshots: every shared dashboard of the
 * tenant and the application, then every stored system dashboard of the application (the tenant
 * [ViewStoreContext.SYSTEM_TENANT_ID] under the owner [ViewStoreContext.SYSTEM_OWNER_ID], which every tenant reads), a
 * keyset page of [PAGE] at a time, each read only for its id, its space, its title and its config (the schema
 * projects nothing deeper in it), whose panels' references are then matched here (no dashboard past a
 * bound is missed, and a claim holds one page of configs in memory, never every dashboard's). 9.x matched the panels
 * in the query; the query protocol has no element match into a free-form config, so the panels are read instead.
 *
 * The dashboards are read as trusted code, the view store's own: a claim checks every shared dashboard of the tenant
 * and every stored system dashboard of the application, whoever claims. No access policy restricts that read, so what
 * is answered of it keeps to the caller's space here, as the views' access policy does for a caller's query
 * ([ViewStoreConfiguration]): a caller that names a space is told of a shared dashboard of another space, or of none,
 * only that there is one ([BoardReferences.hasHidden]). A stored system dashboard is every reader's, whatever the
 * caller's space.
 *
 * A configured system view is the deployment's, not a snapshot, so it is not checked. A node whose backend serves no
 * snapshot query ([QueryNotServedException]: the memory backend with `wow.query.memory.enabled` false, say) knows of no
 * reference, and says so in its log.
 */
class QueriedBoardReferences(private val queries: () -> NodeQueryApi) : SharedBoardReferences {
    override suspend fun referencingBoards(
        tenantId: String,
        appId: String,
        viewId: String,
        spaceId: String?,
    ): BoardReferences {
        val views = views() ?: return none()
        val (visible, hidden) = views.boards(tenantId, ViewStoreContext.SHARED_OWNER_ID, appId, viewId)
            .partition { spaceId == null || it.spaceId == spaceId }
        val system = views.boards(ViewStoreContext.SYSTEM_TENANT_ID, ViewStoreContext.SYSTEM_OWNER_ID, appId, viewId)
        return BoardReferences((visible + system).map { it.reference }, hasHidden = hidden.isNotEmpty())
    }

    /** A dashboard found to reference the view, and the space it is of; null for one of none. */
    private class Found(val reference: BoardReference, val spaceId: String?)

    /**
     * The dashboards of [ownerId] in [tenantId] and [appId] that reference [viewId], of whatever space, read a page at
     * a time; none is the view itself, whose own reference never holds it shared.
     */
    private suspend fun RowQueries<ObjectNode>.boards(
        tenantId: String,
        ownerId: String,
        appId: String,
        viewId: String,
    ): List<Found> {
        val references = mutableListOf<Found>()
        var cursor: String? = null
        do {
            val after = cursor
            val page = this.cursor(
                cursorQuery {
                    filter {
                        tenantId(tenantId)
                        ownerId(ownerId)
                        "state.appId" eq appId
                        "state.kind" eq ViewKind.DASHBOARD.value
                    }
                    projection { include(AGGREGATE_ID, SPACE_ID, TITLE, PANELS) }
                    size(PAGE)
                    cursor(after)
                },
            )
            page.list.filter { it.idOf() != viewId && viewId in ViewConfigs.referencedViews(it.configOf()) }
                .mapTo(references) { Found(BoardReference(it.idOf(), it["state"]["title"].asString()), it.spaceOf()) }
            cursor = page.nextCursor
        } while (cursor != null)
        return references
    }

    /** The views' snapshots as stored (their configs are free-form), or null when no backend serves them. */
    private fun views(): RowQueries<ObjectNode>? = try {
        queries().trusted().snapshots(VIEW).dynamic<ObjectNode>()
    } catch (_: QueryNotServedException) {
        null
    }

    private fun none(): BoardReferences {
        logger.warn { "No snapshot query serves $VIEW: a claim checks no shared or system dashboard." }
        return BoardReferences()
    }

    private fun ObjectNode.idOf(): String = this[AGGREGATE_ID].asString()

    /** The space the dashboard is of; null for one of none, whose row holds a null there or no such field. */
    private fun ObjectNode.spaceOf(): String? = path(SPACE_ID).takeIf { it.isString }?.asString()

    @Suppress("UNCHECKED_CAST")
    private fun ObjectNode.configOf(): Map<String, Any?> =
        this["state"]?.get("config")?.let { WowJson.mapper.convertValue(it, Map::class.java) as Map<String, Any?> }
            ?: emptyMap()

    companion object {
        /** The shared dashboards a claim reads at a time. */
        const val PAGE: Int = 50
        private const val AGGREGATE_ID = "aggregateId"
        private const val SPACE_ID = "spaceId"
        private const val TITLE = "state.title"
        private const val PANELS = "state.config"
        private val VIEW = ViewStoreContract.View.TYPE
        private val logger = KotlinLogging.logger {}
    }
}
