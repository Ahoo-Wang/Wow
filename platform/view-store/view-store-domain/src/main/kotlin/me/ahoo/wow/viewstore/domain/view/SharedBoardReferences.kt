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

package me.ahoo.wow.viewstore.domain.view

/**
 * Answers which dashboards every reader sees reference a view, a claim's check: the view store's own snapshot query,
 * kept behind this port so the domain does not depend on the query stack. The service binds it. A stored system
 * dashboard counts as a shared one: every tenant of its application reads it.
 */
fun interface SharedBoardReferences {
    /**
     * The shared dashboards (owner `(shared)`) of [tenantId] and [appId], and the stored system dashboards (owner
     * `(system)` of the tenant `(platform)`) of [appId], not deleted, whose panels reference [viewId] at any of
     * [ViewConfigs.PANEL_REFERENCES], [viewId] itself never among them. Each counts, whatever its space: [spaceId], the
     * space the caller names (null for none), decides only which of them the answer may name.
     */
    suspend fun referencingBoards(tenantId: String, appId: String, viewId: String, spaceId: String?): BoardReferences
}

/**
 * The dashboards that reference a view, as far as the caller may know of them. [visible] holds only the ones the caller
 * may read: the shared dashboards of the space the caller names, or of every space and of none for a caller that names
 * none, and the stored system dashboards, which are every reader's. [hasHidden] is true when at least one shared
 * dashboard outside the caller's space references the view: what a caller may not read is answered as if it did not
 * exist, so no id, title or number of those is told.
 */
data class BoardReferences(
    val visible: List<BoardReference> = emptyList(),
    val hasHidden: Boolean = false,
) {
    /** Whether no dashboard references the view, neither one the caller may read nor another. */
    val isEmpty: Boolean get() = visible.isEmpty() && !hasHidden

    /** Whether a dashboard references the view, one the caller may read or another. */
    val isNotEmpty: Boolean get() = !isEmpty
}

/** A shared or a stored system dashboard: its id and its title. */
data class BoardReference(val id: String, val title: String)
