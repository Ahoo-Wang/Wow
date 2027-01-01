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

import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.ManifestSchema
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.SchemaDialect.Role
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.openapi.Json.array
import me.ahoo.wow.openapi.Json.constString
import me.ahoo.wow.openapi.Json.map
import me.ahoo.wow.openapi.Json.nullable
import me.ahoo.wow.openapi.Json.obj
import me.ahoo.wow.openapi.Json.objectSchema
import me.ahoo.wow.openapi.Json.open
import me.ahoo.wow.openapi.Json.schemaRef
import me.ahoo.wow.openapi.Json.type

/**
 * The schemas of the framework's own bodies, as the public port writes them: the command result (`CommandResult`),
 * the problem, the snapshot, the state trace, the query bodies and records
 * and the lifecycle commands. A name is `wow.` and a type's (`wow.CommandResult`, `wow.Manifest.Service`), or a system
 * command's (`wow.lifecycle.TransferOwner`). A Manifest's definition of one of Wow's own classes is keyed under `wow.`
 * too, but by its package first (`wow.result.CommandResult`, [SchemaComponents]), so the two never meet: a name added
 * here begins with a capital after `wow.`.
 */
internal object WowSchemas {
    const val PREFIX: String = "wow."
    const val COMMAND_RESULT: String = "wow.CommandResult"
    const val PROBLEM: String = "wow.Problem"
    const val STATE_TRACE: String = "wow.StateTrace"
    const val SNAPSHOT: String = "wow.Snapshot"
    const val EVENT_STREAM: String = "wow.EventStream"
    const val QUERY_REQUEST: String = "wow.QueryRequest"
    const val LIST_RESULT: String = "wow.ListResult"
    const val PAGED_LIST: String = "wow.PagedList"
    const val CURSOR_PAGE: String = "wow.CursorPage"
    const val COUNT_RESULT: String = "wow.CountResult"
    const val AGGREGATION_RESULT: String = "wow.AggregationResult"
    const val QUERY_DESCRIPTOR: String = "wow.QueryDescriptor"
    const val DATASET_ENTRY: String = "wow.DatasetEntry"
    const val DATASET_LIST: String = "wow.DatasetList"
    const val MANIFEST: String = "wow.Manifest"
    const val SYSTEM_EVENT: String = "wow.SystemEvent"
    const val UNKNOWN_EVENT: String = "wow.UnknownEvent"

    /** The body of a `POST` service route that takes none: `{}`, sent for the type a `POST` takes (#7331). */
    val NO_BODY: Map<String, Any?> = obj(
        "type" to "object",
        "description" to "The route reads no body: send `{}`, as `application/json`, the type a POST takes.",
    )

    private const val AGGREGATE_TYPE = "wow.AggregateType"
    private const val AGGREGATE_REF = "wow.AggregateRef"
    private const val HOP = "wow.Hop"
    private const val FUNCTION_INFO = "wow.FunctionInfo"
    private const val ERROR_INFO = "wow.ErrorInfo"
    private const val VIOLATION = "wow.Violation"
    private const val TRANSFORMED_FROM = "wow.TransformedFrom"
    private const val OPERATOR = "wow.Operator"
    private const val COMMIT_VIEW = "wow.CommitView"
    private const val COMMITTED_EVENT = "wow.CommittedEvent"

    /** The lifecycle commands' bodies, by their full names; any other is an object. */
    val LIFECYCLE: Map<String, Map<String, Any?>> = linkedMapOf(
        "wow.lifecycle.DeleteAggregate" to objectSchema(emptyMap(), description = "Marks the aggregate deleted."),
        "wow.lifecycle.RestoreAggregate" to objectSchema(emptyMap(), description = "Restores a deleted aggregate."),
        "wow.lifecycle.TransferOwner" to objectSchema(mapOf("ownerId" to type("string")), listOf("ownerId")),
        "wow.lifecycle.TransferSpace" to objectSchema(mapOf("spaceId" to type("string")), listOf("spaceId")),
    )

    /** The name of the job aggregate of a context: `<context>.schedule`. */
    const val JOB_AGGREGATE: String = "schedule"

    /** The job commands a tenant sends through the gateway, by their full names, with their bodies. */
    val JOB_COMMANDS: Map<String, Map<String, Any?>> = linkedMapOf(
        "wow.schedule.EnableJob" to objectSchema(
            mapOf(
                "job" to type("string"),
                "rule" to nullable(schemaRef("wow.JobRule")),
            ),
            listOf("job"),
            "Creates, or enables again, the job of the path's id in the caller's tenant (for a sharded job, every " +
                "partition's instance).",
        ),
        "wow.schedule.RescheduleJob" to objectSchema(
            mapOf("rule" to nullable(schemaRef("wow.JobRule"))),
            description = "Overrides the job's rule; null follows the job's default again.",
        ),
        "wow.schedule.DisableJob" to objectSchema(emptyMap(), description = "Stops the job."),
    )

    private val JOB_RULE: Map<String, Any?>
        get() = objectSchema(
            mapOf(
                "expression" to type("string", nullable = true),
                "timeZone" to type("string", nullable = true),
                "misfire" to obj("type" to listOf("string", "null"), "enum" to (WireNames.namesOf<Misfire>() + null)),
            ),
            description = "An instance's own rule of a job; each part that is null follows the job's default.",
        )

    /**
     * The names of the system commands whose bodies the framework describes: a Manifest that holds the body of a
     * lifecycle command (keyed by its name) describes it in place of the framework.
     */
    val SYSTEM_COMMANDS: Set<String>
        get() = LIFECYCLE.keys + JOB_COMMANDS.keys + SystemCommands.REBUILD_SNAPSHOT

    private val ACCESS: Map<String, Any?>
        get() = map(ACCESS_VALUE)

    private val ACCESS_VALUE: Map<String, Any?>
        get() = obj(
            "description" to "An access attribute's value: a string, an integer, a boolean or null; an array " +
                "of them for a multiple one.",
        )

    /** The built-in access attributes of an event stream's `access`, the aggregate's owner and space. */
    private val BUILT_IN_ACCESS: Map<String, Any?>
        get() = linkedMapOf("owner" to NULLABLE_STRING, "space" to NULLABLE_STRING)

    /**
     * The `access` of a record of an aggregate that declares [attributes] (its Manifest's access section): a single
     * attribute's value or null, a multiple one's values, distinct and sorted, and, of an event stream ([stream]), the
     * built-in `owner` and `space` too. None is required, since a record written before an attribute was declared
     * lacks it, and nothing else is refused, since a snapshot not written since an attribute was removed still holds
     * it. An integer is kept as a `Long`: `int64`.
     */
    fun access(attributes: List<AccessAttributeManifest>, stream: Boolean): Map<String, Any?> {
        val declared = attributes.associate { attribute ->
            val value = accessValue(attribute.type, nullable = !attribute.multiple)
            attribute.name to if (attribute.multiple) array(value) + obj("uniqueItems" to true) else value
        }
        return obj(
            "type" to "object",
            "properties" to (if (stream) BUILT_IN_ACCESS else emptyMap()) + declared,
            "additionalProperties" to ACCESS_VALUE,
        )
    }

    private fun accessValue(kind: AccessAttributeManifest.Type, nullable: Boolean): Map<String, Any?> = when (kind) {
        AccessAttributeManifest.Type.STRING -> type("string", nullable)
        AccessAttributeManifest.Type.INTEGER -> type("integer", nullable) + obj("format" to "int64")
        AccessAttributeManifest.Type.BOOLEAN -> type("boolean", nullable)
    }

    private val STRING: Map<String, Any?> get() = type("string")
    private val NULLABLE_STRING: Map<String, Any?> get() = type("string", nullable = true)
    private val INTEGER: Map<String, Any?> get() = type("integer")
    private val BOOLEAN: Map<String, Any?> get() = type("boolean")

    private val REBUILD_COMMAND: Map<String, Any?>
        get() = objectSchema(
            mapOf("ids" to obj("type" to "array", "items" to STRING, "minItems" to 1, "maxItems" to 1_000)),
            listOf("ids"),
            "Rebuilds from the log the snapshots of the aggregates `ids` of the route's aggregate type, in the " +
                "caller's tenant.",
        )

    /** Every framework schema, by name. */
    fun all(): Map<String, Any?> = commandSchemas() + readSchemas() + querySchemas() + LIFECYCLE + JOB_COMMANDS +
        ("wow.JobRule" to JOB_RULE) + (SystemCommands.REBUILD_SNAPSHOT to REBUILD_COMMAND)

    /** The command result and the problem, with what they hold. */
    private fun commandSchemas(): Map<String, Any?> = linkedMapOf(
        COMMAND_RESULT to commandResult(),
        AGGREGATE_REF to aggregateRef(),
        AGGREGATE_TYPE to objectSchema(mapOf("context" to STRING, "name" to STRING), listOf("context", "name")),
        HOP to hop(),
        FUNCTION_INFO to functionInfo(),
        ERROR_INFO to objectSchema(
            mapOf(
                "code" to STRING,
                "message" to STRING,
                "violations" to array(schemaRef(VIOLATION)),
                "extensions" to type("object", description = "The rejection's structured data."),
            ),
            listOf("code", "message"),
        ),
        VIOLATION to objectSchema(
            mapOf("path" to STRING, "code" to STRING, "message" to STRING),
            listOf("path", "code", "message"),
        ),
        TRANSFORMED_FROM to objectSchema(
            mapOf("command" to STRING, "aggregateId" to NULLABLE_STRING),
            listOf("command"),
            "The command a transformer turned into this one.",
        ),
        PROBLEM to problem(),
    )

    /** The state reads, and what the framework's endpoints answer. */
    private fun readSchemas(): Map<String, Any?> = linkedMapOf(
        OPERATOR to objectSchema(
            mapOf("id" to STRING, "tenantId" to STRING, "actedElsewhere" to BOOLEAN),
            listOf("id", "tenantId"),
            "Who sent a command.",
        ),
        STATE_TRACE to objectSchema(
            linkedMapOf(
                "ref" to schemaRef(AGGREGATE_REF),
                "commits" to array(schemaRef(COMMIT_VIEW)),
                "next" to obj(
                    "type" to listOf("integer", "null"),
                    "format" to "int32",
                    "minimum" to 1,
                    "description" to "The next page's `from` version, or null at the end of the trace.",
                ),
            ),
            listOf("ref", "commits", "next"),
        ),
        COMMIT_VIEW to commitView(),
        COMMITTED_EVENT to objectSchema(
            mapOf(
                "name" to STRING,
                "revision" to INTEGER,
                "body" to obj(
                    "description" to "The event as the log stores it, or `null` when masked whole (an unknown " +
                        "event or a newer revision written during a rolling upgrade).",
                ),
            ),
            listOf("name", "revision", "body"),
        ),
        SYSTEM_EVENT to systemEvent(),
        UNKNOWN_EVENT to unknownEvent(),
        DATASET_ENTRY to objectSchema(
            mapOf(
                "name" to STRING,
                "context" to STRING,
                "dataset" to STRING,
                "title" to NULLABLE_STRING,
                "description" to STRING,
                "path" to STRING,
                "version" to STRING,
                "tags" to array(STRING),
            ),
            listOf("name", "context", "dataset", "path"),
        ),
        DATASET_LIST to objectSchema(
            mapOf("datasets" to array(schemaRef(DATASET_ENTRY))),
            listOf("datasets"),
            "The datasets the caller sees.",
        ),
    ) + manifestSchemas()

    /**
     * The Manifest's own schema ([ManifestSchema]): the Manifest as [MANIFEST], each of its definitions as
     * `wow.Manifest.<Name>`, its references pointing at them.
     */
    private fun manifestSchemas(): Map<String, Any?> {
        val schema = ManifestSchema.schema
        val definitions = schema.getValue(DEFS) as Map<*, *>
        val root = schema.filterKeys { it != "\$schema" && it != DEFS }
        return linkedMapOf<String, Any?>(MANIFEST to manifestRefs(root)) +
            definitions.entries.associate { (name, definition) ->
                "$MANIFEST.$name" to manifestRefs(
                    if (name == ManifestSchema.SCHEMA) stripWowClass(definition) else definition,
                )
            }
    }

    /** Strips internal JVM-class keywords (`WOW_CLASS`) from the public OpenAPI `wow.Manifest.Schema` component. */
    private fun stripWowClass(definition: Any?): Any? {
        val map = definition as? Map<*, *> ?: return definition
        val properties = map["properties"] as? Map<*, *> ?: return definition
        val hidden = SchemaDialect.keywords(Role.WOW_CLASS).toSet()
        return linkedMapOf<String, Any?>().apply {
            map.forEach { (k, v) ->
                put(k.toString(), if (k == "properties") properties.filterKeys { it !in hidden } else v)
            }
        }
    }

    /** [node] with each reference into the Manifest schema's definitions pointing at its component. */
    private fun manifestRefs(node: Any?): Any? = when (node) {
        is Map<*, *> -> node.entries.associate { (key, value) ->
            key.toString() to if (key == REF && value is String && value.startsWith(MANIFEST_DEFS)) {
                schemaRef("$MANIFEST.${value.removePrefix(MANIFEST_DEFS)}").getValue(REF)
            } else {
                manifestRefs(value)
            }
        }

        is List<*> -> node.map(::manifestRefs)
        else -> node
    }

    private const val DEFS = "\$defs"
    private const val REF = "\$ref"
    private const val MANIFEST_DEFS = "#/\$defs/"

    /** The query bodies, answers and capability descriptor. */
    private fun querySchemas(): Map<String, Any?> = linkedMapOf(
        SNAPSHOT to snapshotRecord(),
        EVENT_STREAM to eventStreamRecord(),
    ) + QueryRequestSchemas.all() + linkedMapOf(
        LIST_RESULT to objectSchema(
            mapOf("list" to array(obj()), "limited" to BOOLEAN),
            listOf("list", "limited"),
            "The records that matched, up to the query's limit (the server's default when absent); `limited` is " +
                "true when more records matched than were returned.",
        ),
        PAGED_LIST to objectSchema(
            mapOf("total" to type("integer", nullable = true), "exact" to BOOLEAN, "list" to array(obj())),
            listOf("total", "exact", "list"),
            "One page; `total` is null when the query asked for no total, and a lower bound when `exact` is false.",
        ),
        CURSOR_PAGE to objectSchema(
            mapOf("list" to array(obj()), "nextCursor" to NULLABLE_STRING),
            listOf("list", "nextCursor"),
            "One page of a cursor; `nextCursor` is null after the last.",
        ),
        COUNT_RESULT to objectSchema(mapOf("count" to INTEGER, "exact" to BOOLEAN), listOf("count", "exact")),
        AGGREGATION_RESULT to objectSchema(
            mapOf("rows" to array(type("object"))),
            listOf("rows"),
            "The groups and metrics of an aggregation, one row per group.",
        ),
    ) + QueryDescriptorSchemas.all()

    private fun commandResult(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "format" to INTEGER,
            "commandId" to STRING,
            "requestId" to STRING,
            "correlationId" to STRING,
            "ref" to schemaRef(AGGREGATE_REF),
            "hop" to schemaRef(HOP),
            "function" to schemaRef(FUNCTION_INFO),
            "status" to open(
                CommandResult.Status.entries.filter { it != CommandResult.Status.UNKNOWN }.map(WireNames::of),
                "How the command ended at its hop.",
            ),
            "version" to type("integer", nullable = true),
            "duplicate" to BOOLEAN,
            "error" to nullable(schemaRef(ERROR_INFO)),
            "results" to type("object"),
            "derived" to array(STRING),
            "signalTime" to INTEGER,
            "transformedFrom" to nullable(schemaRef(TRANSFORMED_FROM)),
            "chainEnded" to BOOLEAN,
            "pending" to array(schemaRef(HOP)),
        ),
        listOf("format", "commandId", "requestId", "correlationId", "ref", "hop", "function", "status", "signalTime"),
        "How a command ended at a hop of its wait; `chainEnded` and `pending` (the hops not reached) " +
            "mark a chain that ended before its plan did.",
    )

    private fun aggregateRef(): Map<String, Any?> = objectSchema(
        mapOf(
            "type" to schemaRef(AGGREGATE_TYPE),
            "tenantId" to STRING,
            "id" to type(
                "string",
                nullable = true,
                description = "The aggregate's id; null in the result of a creation refused before admission " +
                    "chose its id.",
            ),
        ),
        listOf("type", "tenantId", "id"),
    )

    private fun hop(): Map<String, Any?> = objectSchema(
        mapOf(
            "stage" to open(WowHttpContract.STAGES, "How far the command has come."),
            "context" to NULLABLE_STRING,
            "subscription" to NULLABLE_STRING,
        ),
        listOf("stage"),
    )

    private fun functionInfo(): Map<String, Any?> = objectSchema(
        mapOf(
            "kind" to open(
                FunctionKind.entries.filter { it != FunctionKind.UNKNOWN }.map(WireNames::of),
                "The kind of function that produced the result.",
            ),
            "context" to STRING,
            "processor" to STRING,
            "name" to STRING,
        ),
        listOf("kind", "context", "processor", "name"),
    )

    private fun problem(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "type" to type("string", description = "`urn:wow:error:<code>`, or `about:blank` without a code."),
            "title" to STRING,
            "status" to INTEGER,
            "detail" to STRING,
            "code" to STRING,
            "retry" to open(
                WireNames.namesOf<RetryAdvice>(),
                "What a retry may do, as the error catalog declares it for the code; with `Retry-After` when a " +
                    "retry may get past the problem.",
            ),
            "violations" to array(schemaRef(VIOLATION)),
            "result" to schemaRef(COMMAND_RESULT),
            "version" to obj(
                "type" to "integer",
                "description" to "The aggregate's version the problem answered: a rejection's, the next " +
                    "`If-Match` (none for a creation's), or the current version of a state read whose `minVersion` " +
                    "was not reached.",
            ),
        ),
        listOf("type", "title", "status", "retry"),
        "An RFC 9457 problem; `result` is the command's when it has one, and the rejection's " +
            "extensions are members of their own names, except one named like a member here, `instance`, " +
            "`requestId`, `traceId` or `errors`.",
    )

    private fun commitView(): Map<String, Any?> = schemaRef(EVENT_STREAM) + obj(
        "properties" to linkedMapOf(
            "access" to access(emptyList(), stream = true),
            "deleted" to BOOLEAN,
            "state" to obj("description" to "The aggregate's state after the commit."),
        ),
        "required" to listOf(
            "aggregateId",
            "tenantId",
            "version",
            "commitTime",
            "commandId",
            "requestId",
            "commandType",
            "ownerId",
            "spaceId",
            "operator",
            "access",
            "events",
            "deleted",
            "state",
        ),
        "description" to "One commit of a state trace: the event stream record, with its access attributes as of " +
            "that commit, plus the aggregate's deleted mark and state after it.",
    )

    private fun snapshotRecord(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "tenantId" to STRING,
            "aggregateId" to STRING,
            "version" to INTEGER,
            "ownerId" to NULLABLE_STRING,
            "spaceId" to NULLABLE_STRING,
            "deleted" to BOOLEAN,
            "access" to ACCESS,
            "firstEventTime" to INTEGER,
            "lastEventTime" to INTEGER,
            "operator" to nullable(schemaRef(OPERATOR)),
            "firstOperator" to nullable(schemaRef(OPERATOR)),
            "schedules" to obj(
                "type" to "object",
                "additionalProperties" to type("object"),
                "description" to "The schedules the aggregate keeps, each rule by its key.",
            ),
            "state" to obj("description" to "The aggregate's state."),
        ),
        description = "An aggregate's snapshot as a query and a state read return it; a projection leaves fields out.",
    )

    private fun eventStreamRecord(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "aggregateId" to STRING,
            "tenantId" to STRING,
            "version" to INTEGER,
            "commitTime" to INTEGER,
            "commandId" to STRING,
            "requestId" to STRING,
            "commandType" to STRING,
            "ownerId" to NULLABLE_STRING,
            "spaceId" to NULLABLE_STRING,
            "operator" to nullable(schemaRef(OPERATOR)),
            "access" to nullable(access(emptyList(), stream = true)),
            "events" to array(schemaRef(COMMITTED_EVENT)),
        ),
        description = "An event stream, the commit of one command: `ownerId`, `spaceId` and `operator` " +
            "are null when unset; `access` holds the aggregate's current access attributes, `owner` and `space` " +
            "among them, and is null while the stream is not stamped; a projection leaves fields out.",
    )

    private fun systemEvent(): Map<String, Any?> = obj(
        "description" to "A system event the kernel gives every aggregate: lifecycle and schedule events.",
        "oneOf" to listOf(
            committedSystemEvent("wow.lifecycle.AggregateDeleted", type("object")),
            committedSystemEvent("wow.lifecycle.AggregateRestored", type("object")),
            committedSystemEvent(
                "wow.lifecycle.OwnerTransferred",
                objectSchema(linkedMapOf("ownerId" to STRING), listOf("ownerId")),
            ),
            committedSystemEvent(
                "wow.lifecycle.SpaceTransferred",
                objectSchema(linkedMapOf("spaceId" to STRING), listOf("spaceId")),
            ),
            committedSystemEvent(
                "wow.schedule.ScheduleSet",
                objectSchema(
                    linkedMapOf(
                        "key" to STRING,
                        "rule" to type("object"),
                        "target" to schemaRef(AGGREGATE_REF),
                        "commandType" to STRING,
                        "command" to type("object", nullable = true),
                    ),
                    listOf("key", "rule", "target", "commandType", "command"),
                ),
            ),
            committedSystemEvent(
                "wow.schedule.ScheduleCancelled",
                objectSchema(linkedMapOf("key" to STRING), listOf("key")),
            ),
        ),
    )

    private fun committedSystemEvent(name: String, body: Map<String, Any?>): Map<String, Any?> = objectSchema(
        linkedMapOf("name" to constString(name), "revision" to INTEGER, "body" to body),
        listOf("name", "revision", "body"),
    )

    private fun unknownEvent(): Map<String, Any?> = objectSchema(
        linkedMapOf(
            "name" to STRING,
            "revision" to INTEGER,
            "body" to obj("type" to "null"),
        ),
        listOf("name", "revision", "body"),
        "An event this node's Manifest does not know at its stored revision (an unknown event name or a newer " +
            "revision written during a rolling upgrade): its body is masked to `null`.",
    )
}
