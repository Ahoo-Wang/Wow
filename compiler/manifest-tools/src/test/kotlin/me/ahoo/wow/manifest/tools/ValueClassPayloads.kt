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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.core.JacksonException

/** What a payload is: each reaches its class by another way, and each is written or read by Wow's JSON. */
internal enum class ValueClassPayload { STATE, EVENT, COMMAND, REQUEST, RESPONSE }

/** What the generation of a Manifest makes of a class as each payload, for the tests of value classes (#11049). */
internal object ValueClassPayloads {
    /** What the refusal says, as that of a value class over an unsigned number does ([UnsignedValueClassesTest]). */
    const val NOT_OVERRIDABLE = "no schema override lets it through"
    const val ANY_OBJECT = """{"type":"object"}"""

    private class Plain(val id: String = "")

    /** What the generation of [type] as [payload] stops with, or null when it does not. */
    fun outcomeOf(type: Class<*>, payload: ValueClassPayload, overrides: Map<String, String> = emptyMap()): String? =
        try {
            complete(type, payload, overrides)
            null
        } catch (stopped: IllegalStateException) {
            stopped.message.orEmpty()
        }

    /** The schema that the generation gives each property of [type], a state, or of a class [held] within it. */
    @Suppress("UNCHECKED_CAST")
    fun propertiesOf(type: Class<*>, held: Class<*> = type): Map<String, Any?> =
        complete(type, ValueClassPayload.STATE)
            .let { SchemaIntrospectorFixtures.defOf(it, held)["properties"] as Map<String, Any?> }

    private fun complete(type: Class<*>, payload: ValueClassPayload, overrides: Map<String, String> = emptyMap()) =
        SchemaIntrospector(type.classLoader, overrides).complete(fragment(type, payload))

    /** Asserts that [value], written by Wow's JSON as a state is, reads back as itself. */
    fun requireReadBack(value: Any) {
        val written = StateJson.mapper.writeValueAsString(value)
        val read = try {
            StateJson.mapper.readValue(written, value.javaClass)
        } catch (failure: JacksonException) {
            throw AssertionError("$written does not read back", failure)
        }
        Differences.between(value, read).assert().describedAs("read back from $written").isNull()
    }

    /** Whether [value], written by Wow's JSON as a state is, reads back as itself; false too where it is not written. */
    fun readsBack(value: Any): Boolean = try {
        requireReadBack(value)
        true
    } catch (_: JacksonException) {
        false
    } catch (_: AssertionError) {
        false
    }

    private fun fragment(type: Class<*>, payload: ValueClassPayload): Manifest {
        val schema = schemaRef(type.name)
        val state = if (payload == ValueClassPayload.STATE) type else Plain::class.java
        val reference = mapOf("\$ref" to schema)
        val route = ServiceRouteManifest(
            name = "note",
            route = RouteManifest("POST", "/note"),
            request = reference.takeIf { payload == ValueClassPayload.REQUEST },
            response = reference.takeIf { payload == ValueClassPayload.RESPONSE },
        )
        val aggregate = AggregateManifest(
            "plan",
            state = StateManifest(schemaRef(state.name)),
            commands = listOf(CommandManifest("Note", schema = schema))
                .filter { payload == ValueClassPayload.COMMAND },
            events = listOf(EventManifest("Noted", schema = schema)).filter { payload == ValueClassPayload.EVENT },
        )
        return Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(aggregate),
                    routes = listOf(route).filter { it.request != null || it.response != null },
                ),
            ),
        )
    }
}
