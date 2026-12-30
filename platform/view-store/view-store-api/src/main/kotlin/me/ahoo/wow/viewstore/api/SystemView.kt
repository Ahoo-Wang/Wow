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

import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * A view every user of a tenant's application reads, as `GET /view-store/system-views` answers it: one the service
 * configures ([SystemViewSource.CONFIGURED], read-only), or one stored as a view of the tenant `(platform)` under the
 * owner `(system)` ([SystemViewSource.STORED]), global to every tenant. Its revision is a hash of its content, whatever
 * its source; a stored one also has the aggregate [version] its writes expect (`If-Match`).
 *
 * Its [id] is a configured view's own or a stored view's aggregate id. An id that starts with `system:` is kept for the
 * views a host declares in code: neither the configuration nor a creation takes one, so a stored view has one only when
 * an import brought it, and the view engine drops it from its lists. Its [config] is the engine's `ViewConfig`. A stored
 * view is served as it is stored, whatever the checks of a write would say of it today.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
class SystemView @InternalWowApi constructor(
    val id: String,
    val definitionId: String,
    val title: String,
    val kind: ViewKind,
    val revision: String,
    val config: Map<String, Any?>,
    val source: SystemViewSource = SystemViewSource.CONFIGURED,
    val version: Int? = null,
) {
    /** Always [ViewAudience.SYSTEM], `system` on the wire: the engine reads the scope from it. */
    val scope: ViewAudience = ViewAudience.SYSTEM

    override fun equals(other: Any?): Boolean =
        this === other || other is SystemView && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "SystemView(id=$id, definitionId=$definitionId, title=$title, kind=$kind, revision=$revision, " +
            "config=$config, source=$source, version=$version)"

    private fun valueFields(): List<Any?> =
        listOf(id, definitionId, title, kind, revision, config, source, version)

    companion object {
        /** The id prefix kept for the system views a host declares in code. */
        const val CODE_SYSTEM_VIEW_PREFIX: String = "system:"

        /** A [SystemView] of the given fields; parameters added later come last, with a default. */
        @OptIn(InternalWowApi::class)
        @JvmStatic
        @JvmOverloads
        fun of(
            id: String,
            definitionId: String,
            title: String,
            kind: ViewKind,
            revision: String,
            config: Map<String, Any?>,
            source: SystemViewSource = SystemViewSource.CONFIGURED,
            version: Int? = null,
        ): SystemView = SystemView(id, definitionId, title, kind, revision, config, source, version)
    }
}

/**
 * Where a [SystemView] comes from.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class SystemViewSource(@get:JsonValue val value: String) {
    /** `wow.view-store.system-views`: read-only. */
    CONFIGURED("configured"),

    /** A view stored under the tenant `(platform)` and the owner `(system)`, written through the view routes. */
    STORED("stored"),
}

/**
 * What `GET /view-store/system-views` answers: every system view of the caller's tenant and application.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
class SystemViewList @InternalWowApi constructor(
    val views: List<SystemView>,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is SystemViewList && views == other.views

    override fun hashCode(): Int = views.hashCode()

    override fun toString(): String = "SystemViewList(views=$views)"

    companion object {
        /** A [SystemViewList] of [views]. */
        @OptIn(InternalWowApi::class)
        @JvmStatic
        fun of(views: List<SystemView>): SystemViewList = SystemViewList(views.toList())
    }
}
