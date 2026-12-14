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

/**
 * The kind of a saved view: the `kind` of its config, as the view engine writes it.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 *
 * The view store's events and snapshots carry its kind. An older node that reads a kind it does not know decodes it as
 * [UNKNOWN] ([fromWire]) rather than failing the event stream, while writes still refuse unknown kinds ([of] finds
 * none, including [UNKNOWN]). An older view engine does not check the kind: it reads one that is neither `record` nor
 * `dashboard` as an analysis.
 */
enum class ViewKind(@get:JsonValue val value: String) {
    RECORD("record"),
    ANALYSIS("analysis"),
    DASHBOARD("dashboard"),

    /** A kind written by a newer release that this version does not know. */
    UNKNOWN("unknown"),
    ;

    companion object {
        /** The known kind named [value], or `null` when no known kind has that name (including [UNKNOWN]). */
        fun of(value: Any?): ViewKind? = entries.firstOrNull { it != UNKNOWN && it.value == value }

        /** The kind named [value] on the wire, or [UNKNOWN] when this version does not know [value]. */
        fun fromWire(value: String): ViewKind = of(value) ?: UNKNOWN

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        @JvmStatic
        @Suppress("UnusedPrivateMember") // Invoked by Jackson via @JsonCreator to reject non-string tokens.
        private fun decode(value: Any): ViewKind {
            require(value is String) { "A ViewKind wire value must be a string, not ${value::class.simpleName}." }
            return fromWire(value)
        }
    }
}
