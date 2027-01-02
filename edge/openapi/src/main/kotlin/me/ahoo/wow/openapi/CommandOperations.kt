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

import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.JsonType
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.Schema
import me.ahoo.wow.manifest.Schemas
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.openapi.Json.obj
import me.ahoo.wow.openapi.Json.schemaRef
import me.ahoo.wow.openapi.OperationParts.POST
import me.ahoo.wow.openapi.OperationParts.WITHOUT_ID
import me.ahoo.wow.openapi.OperationParts.events
import me.ahoo.wow.openapi.OperationParts.json
import me.ahoo.wow.openapi.OperationParts.streamEnd
import me.ahoo.wow.openapi.WowHttpContract as Http

/** The operations of the command routes: an aggregate's commands, its system commands and a context's job commands. */
internal class CommandOperations(
    private val manifest: Manifest,
    private val options: OpenApiOptions,
    private val schemas: SchemaComponents,
    private val errors: ErrorResponses,
) {
    /**
     * The description of the system command [name] of an aggregate; by the route that names no id of one whose id is
     * its owner's ([own]), to the caller's own aggregate.
     */
    fun systemDescription(name: String, own: Boolean): String = when {
        name == SystemCommands.REBUILD_SNAPSHOT ->
            "Sends `$name`: rebuilds from the log the snapshots of the aggregates `ids` of this aggregate type, in " +
                "the caller's tenant."

        own -> "Sends the lifecycle command `$name`. $OWN"
        else -> "Sends the lifecycle command `$name`."
    }

    /**
     * The operation of the system [command]'s [route], its body the framework's schema ([WowSchemas.SYSTEM_COMMANDS])
     * unless the Manifest holds the body of a lifecycle command; a [job] command's lists what a job's answer adds. A
     * command of a built-in aggregate, a [job]'s or the snapshot rebuild, takes no `If-Match` (the edge refuses it): the
     * version it would name is the built-in instance's, which no state read shows.
     */
    fun system(
        context: String,
        tag: String,
        command: CommandManifest,
        route: RouteManifest,
        description: String,
        job: Boolean = false,
    ): Map<String, Any?> {
        val byId = CommandRoutes.hasId(route.path)
        val key = Manifest.schemaKey(command.schema)
        val versioned = !job && command.name != SystemCommands.REBUILD_SNAPSHOT
        // Of a command routed both ways (a lifecycle command of an aggregate whose id is its owner's), the route by no id
        // has an operation id of its own.
        val operationId = "$tag.${command.name}"
        return obj(
            "tags" to listOf(tag),
            "summary" to command.name.substringAfterLast('.'),
            "description" to description,
            "operationId" to if (byId || command.routes.none { CommandRoutes.hasId(it.path) }) {
                operationId
            } else {
                "$operationId.$WITHOUT_ID"
            },
            "parameters" to commandParameters(byId, versioned),
            "requestBody" to body(
                route,
                when {
                    key in WowSchemas.LIFECYCLE && key in manifest.schemas -> schemas.input(command.schema)
                    key in WowSchemas.SYSTEM_COMMANDS -> schemaRef(key)
                    key in manifest.schemas -> schemas.input(command.schema)
                    else -> obj("type" to "object", "properties" to emptyMap<String, Any?>())
                },
            ),
            "responses" to commandResponses(context, domain = false, job = job, ifMatch = versioned),
        )
    }

    fun command(
        context: String,
        tag: String,
        command: CommandManifest,
        route: RouteManifest,
        owned: Boolean,
    ): Map<String, Any?> {
        val byId = CommandRoutes.hasId(route.path)
        val type = "$tag.${command.name}"
        return obj(
            "tags" to listOf(tag),
            "summary" to command.name,
            "description" to commandDescription(type, command, byId, owned),
            "operationId" to if (byId) type else "$type.$WITHOUT_ID",
            "parameters" to commandParameters(byId),
            "requestBody" to body(route, schemas.input(command.schema)),
            "responses" to commandResponses(context, domain = true),
            Json.COMMAND to obj(
                "type" to type,
                "aliases" to command.aliases.takeIf { it.isNotEmpty() },
                "creation" to WireNames.of(command.creation),
                "produces" to command.produces,
                "mounted" to command.mounted.takeIf { it },
                "transformsTo" to command.transformsTo,
            ),
        )
    }

    /**
     * The description of [command] by a route that names its aggregate's id ([byId]) or not: by none, one that
     * declares [CommandManifest.idProperty] reads the id from that decoded property (or computes it on the service when
     * `readOnly`), generating an id on creation only when that property admits `null` and evaluates to `null`; one of
     * an aggregate whose id is its owner's ([owned]) acts on the caller's own aggregate; otherwise the server chooses
     * the id or a transformer finds the aggregate.
     */
    private fun commandDescription(
        type: String,
        command: CommandManifest,
        byId: Boolean,
        owned: Boolean,
    ): String = buildList {
        // The command's own description, a sentence even when it is a one-line summary.
        command.description?.let { add(if (it.last() in SENTENCE_ENDS) it else "$it.") }
        add("Sends `$type`.")
        add(
            when {
                command.mounted -> "A mounted command: a transformer turns it into the commands it becomes."
                command.creation == Creation.REQUIRED -> "Creates the aggregate; one that exists is refused."
                command.creation == Creation.ALLOWED -> "Creates the aggregate when it does not exist."
                else -> "Acts on an aggregate that exists."
            },
        )
        if (!byId) {
            add(unaddressedDescription(command, owned))
        }
        command.produces?.takeIf { it.isNotEmpty() }?.let { add("Produces ${it.joinToString { name -> "`$name`" }}.") }
    }.joinToString(" ")

    private fun unaddressedDescription(command: CommandManifest, owned: Boolean): String {
        val idProperty = command.idProperty
        return when {
            idProperty != null && !command.mounted -> idPropertyDescription(command, idProperty)
            owned && !command.mounted -> OWN
            else -> "The request names no aggregate id: the server chooses it, or the transformer finds the aggregate."
        }
    }

    private fun idPropertyDescription(command: CommandManifest, idProperty: String): String {
        val properties = idPropertySchemas(command, idProperty)
        val computed = properties.any { property -> property.layers().any { it.words.readOnly } }
        val nullable = properties.any { property ->
            property.layers().any { layer ->
                JsonType.NULL in layer.types || layer.alternatives.any { it.isNullAlternative }
            }
        }
        val base = if (computed) {
            "The aggregate id is computed by the service from the command (`$idProperty`)"
        } else {
            "The aggregate id is taken from the body's `$idProperty` property"
        }
        return if (command.creation != Creation.NONE && nullable) {
            "$base; when the decoded command's `$idProperty` evaluates to null, an id is generated."
        } else {
            "$base."
        }
    }

    private fun idPropertySchemas(command: CommandManifest, idProperty: String): List<Schema> =
        Schemas(manifest.defs).at(command.schema)?.layers()?.mapNotNull { it.properties[idProperty] }.orEmpty()

    /**
     * The `{id}` parameter when the route addresses an aggregate by id ([byId]), and the headers every command route
     * reads, `If-Match` among them: a command by no id reads it too, the caller's own aggregate's version or `*` on a
     * creation. Then the ones the host adds: the request id headers beside `Wow-Request-Id`, and the request facts
     * ([OpenApiParameters.host]).
     */
    private fun commandParameters(byId: Boolean, ifMatch: Boolean = true): List<Map<String, Any?>> = buildList {
        if (byId) {
            add(OpenApiParameters.ref(OpenApiParameters.ID))
        }
        addAll(OpenApiParameters.commandHeaders(options, ifMatch))
        OpenApiParameters.host(options).forEach { host -> add(host.asParameter()) }
    }

    // A POST takes `application/json` with no body too (#7331): its body is required.
    private fun body(route: RouteManifest, schema: Map<String, Any?>): Map<String, Any?> = obj(
        "description" to "The command's body; `{}` for a command whose properties all have defaults.",
        "required" to (route.method == POST),
        "content" to json(schema),
    )

    private fun commandResponses(
        context: String,
        domain: Boolean,
        job: Boolean = false,
        ifMatch: Boolean = true,
    ): Map<String, Any?> {
        val result = schemaRef(WowSchemas.COMMAND_RESULT)
        return obj(
            "200" to errors.register(
                "wow.command.200",
                obj(
                    "description" to COMMAND_STREAM,
                    "content" to json(result) +
                        events(Http.STAGES + Http.END_EVENT, result, obj(Http.END_EVENT to streamEnd())),
                ),
            ),
            "202" to errors.register(
                "wow.command.202",
                obj("description" to "The result of a wait that ends at `accepted`.", "content" to json(result)),
            ),
        ) + errors.of(
            if (job) "job-command" else "command",
            if (job) ErrorResponses.JOB_COMMAND else ErrorResponses.COMMAND,
            context,
            domain = domain,
            ifMatch = ifMatch,
            body = true,
            unexpected = true,
            // A job command's list differs from a command's at the status of a job that is not one alone.
            like = ("command" to ErrorResponses.COMMAND).takeIf { job },
        )
    }

    private companion object {
        val SENTENCE_ENDS = setOf('.', '!', '?')

        /** What a command's answer is, as JSON and as an event stream. */
        const val COMMAND_STREAM = "The result the wait ended with. With `Accept: text/event-stream`, a refusal " +
            "before the command is accepted is the problem it is, with its status; once accepted, the answer is " +
            "200 and no other status: one event per result as each hop the plan names is reached, its name the " +
            "hop's stage, its `id` the result's index and its data the result, until the last, which ends the " +
            "stream (the plan's last hop, a rejection at its hop, or a FAILED result: `wow.wait.timeout` at the " +
            "last hop reached, `wow.storage.unavailable` or `wow.command.unknown` when the execution failed). After " +
            "it, one more event, `end` with `{\"reason\":\"complete\",\"resumable\":false}` and no result, says " +
            "the stream is whole: a " +
            "stream that ends without it, however cleanly, leaves the command's outcome unknown (retry with the same " +
            "request id). A comment, `: keep-alive`, is sent at once and every 15 seconds while the stream runs: it " +
            "is no event."

        /** What a command route by no id of an aggregate whose id is its owner's means. */
        const val OWN = "The request names no aggregate id: it acts on the caller's own aggregate, whose id is the " +
            "caller's owner; an unauthenticated caller is 401 `wow.auth.unauthenticated`, and one with no owner is 400 " +
            "`wow.command.malformed`: it names the id."
    }
}
