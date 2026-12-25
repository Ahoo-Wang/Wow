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

package me.ahoo.wow.openapi

import me.ahoo.wow.api.wire.WowStreamEvents
import me.ahoo.wow.openapi.Json.obj
import me.ahoo.wow.openapi.Json.type
import me.ahoo.wow.openapi.WowHttpContract as Http

/** The parts the operations of the document share: a JSON content, an event stream, a stream's end, and their names. */
internal object OperationParts {
    const val POST = "POST"
    const val JSON = "application/json"
    const val EVENT_STREAM = "text/event-stream"

    /** The suffix of the operation id of a route that names no aggregate id, beside one that does. */
    const val WITHOUT_ID = "withoutId"

    fun json(schema: Map<String, Any?>): Map<String, Any?> = obj(JSON to obj("schema" to schema))

    /** Server-sent events named [names], each with [data] as its data, and the [extra] facts of the stream. */
    fun events(
        names: List<String>,
        data: Map<String, Any?>,
        extra: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> = obj(
        EVENT_STREAM to obj(
            "schema" to type("string", description = "Server-sent events."),
            Json.EVENTS to obj("event" to names, "data" to data) + extra,
        ),
    )

    /** The data of a stream's `end` event: a streamed list's, and a command's (`complete`, never resumable). */
    fun streamEnd(): Map<String, Any?> = obj(
        "type" to "object",
        "required" to listOf(WowStreamEvents.REASON, WowStreamEvents.RESUMABLE),
        "properties" to obj(
            WowStreamEvents.REASON to obj("type" to "string", "enum" to Http.END_REASONS),
            WowStreamEvents.RESUMABLE to type("boolean"),
        ),
    )
}
