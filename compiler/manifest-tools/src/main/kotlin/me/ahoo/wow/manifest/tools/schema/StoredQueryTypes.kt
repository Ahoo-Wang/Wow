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

package me.ahoo.wow.manifest.tools.schema

import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenPlaces
import me.ahoo.wow.spi.json.StateJson

/**
 * The types of Wow's query protocol (the classes of `me.ahoo.wow.api.query`: a filter, a sort, a projection, a field)
 * that a command, an event, a state or a service route holds, anywhere in what Wow's state mapper writes of it
 * ([StateJson.mapper], [WrittenPlaces]): its properties, the elements, keys and values of its containers, the type
 * arguments of a platform type, and the subtypes of a sealed or `@JsonSubTypes` type. They are wire types, which
 * evolve with Wow, and Wow's command/state JSON registers no query-protocol codec to read them back, so domain
 * payloads hold types of their own instead.
 * The package's `annotation` subpackage is not the protocol: a domain may hold the level of a field's sensitivity
 * ([me.ahoo.wow.api.query.annotation.SensitivityLevel]), a plain enumeration.
 */
internal object StoredQueryTypes {
    /** One place a payload holds a query type: the [path] to it from the class, and the [type]. */
    data class Held(val path: String, val type: Class<*>) {
        override fun toString(): String = "$path (${type.name})"
    }

    /** Where [root], a payload class, holds a query type; empty when it holds none. */
    fun of(root: Class<*>, models: WrittenModels): List<Held> = buildList {
        WrittenPlaces(models) { step ->
            isQueryType(step.type).also { query -> if (query) add(Held(step.path, step.type)) }
        }.walk(root)
    }

    /** Whether [type] is of Wow's query protocol, which domain payloads hold none of. */
    fun isQueryType(type: Class<*>): Boolean = type.packageName == QUERY_PACKAGE

    /** The failure of [held], the query types domain payloads hold, naming each and what to do instead. */
    fun problem(held: List<Held>): String =
        "Contract payloads hold types of Wow's query protocol: ${held.joinToString("; ")}. They are wire types that " +
            "evolve with Wow, which Wow's JSON does not read back in commands, events, states, or service routes: " +
            "hold a type of your own instead, and upgrade a 9.x event or state that held one into it with an " +
            "@Upgrade function ($MIGRATE_GUIDE)."

    private const val QUERY_PACKAGE = "me.ahoo.wow.api.query"
    private const val MIGRATE_GUIDE = "https://wow.ahoo.me/migrate/source#events-and-state"
}
