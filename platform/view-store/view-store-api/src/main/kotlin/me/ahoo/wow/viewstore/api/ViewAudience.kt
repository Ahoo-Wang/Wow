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

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.wow.viewstore.api.ViewStoreContext.SHARED_OWNER_ID
import me.ahoo.wow.viewstore.api.ViewStoreContext.SYSTEM_OWNER_ID

/**
 * Who a saved view is for. It follows the view's owner: [SHARED_OWNER_ID] is shared, [SYSTEM_OWNER_ID] a stored
 * system view, any other owner personal. A system view never moves audience.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 *
 * The view store's events carry its audience. An older node that reads an audience it does not know decodes it as
 * [UNKNOWN] ([fromWire]) rather than failing the event stream, and refuses to move a view of [UNKNOWN] audience; no
 * command names an audience, since it follows the owner ([ofOwner]). An older view engine shows any audience but
 * `personal` as shared.
 */
enum class ViewAudience(@get:JsonValue val value: String) {
    PERSONAL("personal"),
    SHARED("shared"),
    SYSTEM("system"),

    /** An audience written by a newer release that this version does not know. */
    UNKNOWN("unknown"),
    ;

    companion object {
        /** The audience of a view owned by [ownerId]. */
        fun ofOwner(ownerId: String): ViewAudience = when (ownerId) {
            SHARED_OWNER_ID -> SHARED
            SYSTEM_OWNER_ID -> SYSTEM
            else -> PERSONAL
        }

        /** The audience named [value] on the wire, or [UNKNOWN] when this version does not know [value]. */
        fun fromWire(value: String): ViewAudience =
            entries.firstOrNull { it != UNKNOWN && it.value == value } ?: UNKNOWN

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        @JvmStatic
        @Suppress("UnusedPrivateMember") // Invoked by Jackson via @JsonCreator to reject non-string tokens.
        private fun decode(value: Any): ViewAudience {
            require(value is String) { "A ViewAudience wire value must be a string, not ${value::class.simpleName}." }
            return fromWire(value)
        }
    }
}
