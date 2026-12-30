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

package me.ahoo.wow.viewstore.api

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * One view a caller reads by id, whatever its audience, as `GET /view-store/views/{id}` answers it: a personal view
 * of the caller, a shared view of its tenant, or a system view ([SystemView]) of its tenant and application.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 *
 * @property id a saved view's aggregate id, or a configured system view's own.
 * @property definitionId the definition it is a view of.
 * @property title its title.
 * @property kind its config's kind.
 * @property scope its audience.
 * @property revision what a client compares to see that the view changed: a saved view's [version] as text, a system
 *   view's content hash.
 * @property config the engine's `ViewConfig`.
 * @property version the aggregate version a write of the view expects (`If-Match`); null for a configured system view,
 *   which is no aggregate.
 * @property source where a system view comes from; null for a personal or shared view.
 */
class ViewEntry @InternalWowApi constructor(
    val id: String,
    val definitionId: String,
    val title: String,
    val kind: ViewKind,
    val scope: ViewAudience,
    val revision: String,
    val config: Map<String, Any?>,
    val version: Int? = null,
    val source: SystemViewSource? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is ViewEntry && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "ViewEntry(id=$id, definitionId=$definitionId, title=$title, kind=$kind, scope=$scope, " +
            "revision=$revision, config=$config, version=$version, source=$source)"

    private fun valueFields(): List<Any?> =
        listOf(id, definitionId, title, kind, scope, revision, config, version, source)

    companion object {
        /** A [ViewEntry] of the given fields; parameters added later come last, with a default. */
        @OptIn(InternalWowApi::class)
        @JvmStatic
        @JvmOverloads
        fun of(
            id: String,
            definitionId: String,
            title: String,
            kind: ViewKind,
            scope: ViewAudience,
            revision: String,
            config: Map<String, Any?>,
            version: Int? = null,
            source: SystemViewSource? = null,
        ): ViewEntry = ViewEntry(id, definitionId, title, kind, scope, revision, config, version, source)
    }
}
