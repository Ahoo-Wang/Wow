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

import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.openapi.Json.array
import me.ahoo.wow.openapi.Json.constString
import me.ahoo.wow.openapi.Json.enumString
import me.ahoo.wow.openapi.Json.nullable
import me.ahoo.wow.openapi.Json.obj
import me.ahoo.wow.openapi.Json.objectSchema
import me.ahoo.wow.openapi.Json.schemaRef
import me.ahoo.wow.openapi.Json.type
import me.ahoo.wow.openapi.OperationParts.POST
import me.ahoo.wow.openapi.OperationParts.WITHOUT_ID
import me.ahoo.wow.openapi.OperationParts.events
import me.ahoo.wow.openapi.OperationParts.json
import me.ahoo.wow.openapi.OperationParts.streamEnd
import java.util.Locale
import me.ahoo.wow.openapi.WowHttpContract as Http

/** The `paths` of the document: the framework's endpoints, then each aggregate's routes, in the Manifest's order. */
internal class OpenApiPaths(
    private val manifest: Manifest,
    private val options: OpenApiOptions,
    private val schemas: SchemaComponents,
) {
    private val errors = ErrorResponses(manifest, options.errorStatuses, options.filterCodes)
    private val commandOperations = CommandOperations(manifest, options, schemas, errors)
    private val routeOperations = ServiceRouteOperations(schemas, errors, options)
    private val space = OpenApiParameters.space(options)
    private val paths = LinkedHashMap<String, LinkedHashMap<String, Any?>>()

    /** The error responses the operations refer to, once [write] has run. */
    val responses: Map<String, Map<String, Any?>> get() = errors.components

    fun write(): Map<String, Any?> {
        frameworkRoutes()
        manifest.contexts.forEach { context ->
            context.aggregates.forEach { aggregate -> aggregateRoutes(context.name, aggregate) }
            jobRoutes(context)
            serviceRoutes(context)
        }
        return paths
    }

    /**
     * Adds [operation] at [path], with the host's space header ([OpenApiOptions.spaceHeader], `Wow-Space` by default)
     * among its parameters, and `Wow-Scope` when the route reads it ([scoped]): the authenticator checks the space on
     * every route (403 for a space the caller does not act in), while a route that does not read `Wow-Scope` lists none:
     * a framework document or a model's descriptor only refuses one that does not parse (400, #7528), an operator's
     * route any (#10442).
     */
    private fun add(method: String, path: String, operation: Map<String, Any?>, scoped: Boolean = true) {
        @Suppress("UNCHECKED_CAST")
        val parameters = operation["parameters"] as List<Map<String, Any?>>?
        val missing = listOfNotNull(OpenApiParameters.ref(Http.SCOPE_HEADER).takeIf { scoped }, space.asParameter())
            .filterNot { parameters.orEmpty().contains(it) }
        val read = if (missing.isEmpty()) operation else operation + ("parameters" to parameters.orEmpty() + missing)
        paths.getOrPut(path) { LinkedHashMap() }[method.lowercase(Locale.ROOT)] = read
    }

    private fun frameworkRoutes() {
        if (options.manifestEndpoint) {
            add(
                GET,
                Http.MANIFEST_PATH,
                framework("wow.manifest", "The service's Manifest.", json(schemaRef(WowSchemas.MANIFEST))),
                scoped = false,
            )
        }
        if (options.openApiEndpoint) {
            add(
                GET,
                Http.OPENAPI_PATH,
                framework("wow.openapi", "This document.", json(type("object"))),
                scoped = false,
            )
        }
        if (options.datasets) {
            datasetRoutes()
        }
        if (options.ops) {
            OpsOperations(errors).addTo(::add)
        }
    }

    /** A framework endpoint answering [content]: what the public port refuses of any request, and 406. */
    private fun framework(operationId: String, summary: String, content: Map<String, Any?>): Map<String, Any?> = obj(
        "tags" to listOf(ManifestOpenApi.FRAMEWORK_TAG),
        "summary" to summary,
        "operationId" to operationId,
        "responses" to ok(content) + errors.of("framework", ErrorResponses.FRAMEWORK),
    )

    /** The dataset routes. */
    private fun datasetRoutes() {
        add(
            GET,
            Http.DATASETS_PATH,
            obj(
                "tags" to listOf(ManifestOpenApi.FRAMEWORK_TAG),
                "summary" to "The datasets the caller sees.",
                "operationId" to "wow.dataset.list",
                "parameters" to listOf(
                    Http.SCOPE_HEADER,
                    Http.TAG_PARAMETER,
                    Http.IF_NONE_MATCH_HEADER,
                ).map(OpenApiParameters::ref),
                "responses" to obj(
                    "200" to obj(
                        "description" to "The datasets the caller sees; its ETag is a digest of the response.",
                        "headers" to tagged(freshness = false),
                        "content" to json(schemaRef(WowSchemas.DATASET_LIST)),
                    ),
                    "304" to notModified("Not Modified: the dataset list is still the one If-None-Match names."),
                ) + errors.of("datasets", ErrorResponses.DATASET_LIST, unexpected = true),
            ),
        )
        val path = "${Http.DATASETS_PATH}/{${OpenApiParameters.DATASET_CONTEXT}}/{${OpenApiParameters.DATASET}}/" +
            QueryRoutes.SEGMENT
        val parameters = listOf(OpenApiParameters.DATASET_CONTEXT, OpenApiParameters.DATASET)
        add(
            POST,
            path,
            query(
                "wow.dataset.query",
                "Queries a dataset, as a snapshot model is queried.",
                null,
                type("object"),
                parameters,
                dataset = true,
            ),
        )
        add(GET, path, describe("wow.dataset.describe", null, parameters, dataset = true))
    }

    /**
     * An aggregate's command routes, its state reads by id and, of one whose id is its owner's, the same reads by no
     * id, of the caller's own aggregate, as its command routes by no id are.
     */
    private fun aggregateRoutes(context: String, aggregate: AggregateManifest) {
        val tag = "$context.${aggregate.name}"
        val owned = aggregate.idSource == AggregateIdSource.OWNER
        aggregate.commands.forEach { command ->
            command.routes.forEach { route ->
                val operation = if (command.system) {
                    val own = owned && !CommandRoutes.hasId(route.path)
                    val description = commandOperations.systemDescription(command.name, own)
                    commandOperations.system(context, tag, command, route, description)
                } else {
                    commandOperations.command(context, tag, command, route, owned)
                }
                add(route.method, route.path, operation)
            }
        }
        val base = "/$context/${aggregate.name}"
        val record = RecordSchemas(
            context,
            aggregate,
            schemas.ref(aggregate.state.schema),
            schemas.projection(aggregate.state.schema),
        )
        stateRoutes(tag, "$base/${CommandRoutes.ID}/${Http.STATE_SEGMENT}", record, byId = true)
        if (owned) {
            stateRoutes(tag, "$base/${Http.STATE_SEGMENT}", record, byId = false)
        }
        aggregate.queries.forEach { query -> queryRoutes(tag, query, record) }
    }

    /**
     * What an aggregate's records refine of the framework's: its full [state] (and [projectedState] for snapshot
     * queries), the `access` of its declared access attributes ([WowSchemas.access]) when it declares any, and the
     * `events` union of its declared events beside [WowSchemas.SYSTEM_EVENT] and rolling-upgrade masked-whole variants
     * (unknown event names and newer revisions returned with `body: null`) when it declares any.
     */
    private inner class RecordSchemas(
        private val context: String,
        private val aggregate: AggregateManifest,
        private val state: Map<String, Any?>,
        private val projectedState: Map<String, Any?>,
    ) {
        private val declared = aggregate.access.takeIf { it.isNotEmpty() }
        private val committedEvents: Map<String, Any?>? = aggregate.events.takeIf { it.isNotEmpty() }?.let { events ->
            val domain = events.map { event ->
                val names = event.namesIn(context, aggregate.name)
                val name = if (names.size == 1) constString(names.single()) else enumString(names)
                objectSchema(
                    linkedMapOf(
                        "name" to name,
                        "revision" to obj("type" to "integer", "maximum" to event.revision),
                        "body" to schemas.ref(event.schema),
                    ),
                    listOf("name", "revision", "body"),
                    event.description,
                )
            }
            val newerRevisions = events.groupBy { it.revision }.toSortedMap().map { (revision, group) ->
                val names = group.flatMap { it.namesIn(context, aggregate.name) }.distinct()
                val name = if (names.size == 1) constString(names.single()) else enumString(names)
                objectSchema(
                    linkedMapOf(
                        "name" to name,
                        "revision" to obj("type" to "integer", "exclusiveMinimum" to revision),
                        "body" to obj("type" to "null"),
                    ),
                    listOf("name", "revision", "body"),
                    "A known event at a revision newer than this node's Manifest knows (written during a rolling " +
                        "upgrade): its body is masked to `null`.",
                )
            }
            val knownNames = (events.flatMap { it.namesIn(context, aggregate.name) } + WowSchemas.SYSTEM_EVENT_NAMES)
                .distinct()
            val unknownName = objectSchema(
                linkedMapOf(
                    "name" to obj("type" to "string", "not" to obj("enum" to knownNames)),
                    "revision" to type("integer"),
                    "body" to obj("type" to "null"),
                ),
                listOf("name", "revision", "body"),
                "An event name this node's Manifest does not know (written by a newer node during a rolling " +
                    "upgrade): its body is masked to `null`.",
            )
            array(obj("anyOf" to (domain + schemaRef(WowSchemas.SYSTEM_EVENT) + newerRevisions + unknownName)))
        }

        /** A snapshot, as a state read answers it with the aggregate's full state. */
        val snapshot: Map<String, Any?> = refined(WowSchemas.SNAPSHOT, *snapshotProperties(state))

        /** A snapshot, as a snapshot query answers it: declared state field types preserved while fields may be omitted. */
        val querySnapshot: Map<String, Any?> = refined(WowSchemas.SNAPSHOT, *snapshotProperties(projectedState))

        /** One commit of a trace: the event stream record plus the aggregate's state after it. */
        val commit: Map<String, Any?> = obj("properties" to obj(*commitProperties()))

        /** An event stream, as an events query answers it. */
        val stream: Map<String, Any?> = streamProperties().let { props ->
            if (props.isEmpty()) schemaRef(WowSchemas.EVENT_STREAM) else refined(WowSchemas.EVENT_STREAM, *props)
        }

        private fun snapshotProperties(stateSchema: Map<String, Any?>): Array<Pair<String, Any?>> = listOfNotNull(
            "state" to stateSchema,
            declared?.let { "access" to WowSchemas.access(it, stream = false) },
        ).toTypedArray()

        private fun streamProperties(): Array<Pair<String, Any?>> = listOfNotNull(
            declared?.let { "access" to nullable(WowSchemas.access(it, stream = true)) },
            committedEvents?.let { "events" to it },
        ).toTypedArray()

        private fun commitProperties(): Array<Pair<String, Any?>> = listOfNotNull(
            "state" to state,
            declared?.let { "access" to WowSchemas.access(it, stream = true) },
            committedEvents?.let { "events" to it },
        ).toTypedArray()
    }

    /**
     * The job commands of [context]'s built-in job aggregate ([ContextManifest.commands]), when it has jobs:
     * `POST /{context}/schedule/{id}/wow.schedule.enable-job`, ..., the id being the job's name.
     */
    private fun jobRoutes(context: ContextManifest) {
        val tag = "${context.name}.${WowSchemas.JOB_AGGREGATE}"
        val jobs = context.subscriptions.mapNotNull { it.job }.joinToString { "`${it.name}`" }
        context.commands.forEach { command ->
            val description = "Sends the job command `${command.name}` to the job the path's id names, in the " +
                "caller's tenant (for a sharded job, every partition's instance): $jobs."
            command.routes.forEach { route ->
                val operation = commandOperations.system(context.name, tag, command, route, description, job = true)
                add(route.method, route.path, operation)
            }
        }
    }

    /** A context's service routes, each the operation [ServiceRouteOperations] writes. */
    private fun serviceRoutes(context: ContextManifest) {
        context.routes.forEach { route ->
            add(route.route.method, route.route.path, routeOperations.of(context, route))
        }
    }

    /**
     * The state read and trace at [path]: of the aggregate the path's id names ([byId]), or of the caller's own
     * aggregate of one whose id is its owner's, by no id.
     */
    private fun stateRoutes(tag: String, path: String, record: RecordSchemas, byId: Boolean) {
        val view = record.snapshot
        val suffix = if (byId) "" else ".$WITHOUT_ID"
        val own = if (byId) "" else " $OWN_READ"
        val readParameters = listOfNotNull(
            OpenApiParameters.READ_ID.takeIf { byId },
            Http.VERSION_PARAMETER,
            Http.AT_PARAMETER,
            Http.MIN_VERSION_PARAMETER,
            Http.SCOPE_HEADER,
            Http.IF_NONE_MATCH_HEADER,
        )
        add(
            GET,
            path,
            obj(
                "tags" to listOf(tag),
                "summary" to "The aggregate's state",
                "description" to "The latest state, the state at `version`, the state as of `at`, or the latest " +
                    "state at `minVersion` or later (409 `wow.query.min-version-not-reached` with the current " +
                    "`version` when it is not committed within the wait).$own",
                "operationId" to "$tag.state$suffix",
                "parameters" to readParameters.map(OpenApiParameters::ref),
                "responses" to obj(
                    "200" to obj(
                        "description" to "The state; its ETag is its version and a digest of the body (`\"3-<digest>\"`).",
                        "headers" to tagged(freshness = false),
                        "content" to json(view),
                    ),
                    "304" to notModified("Not Modified: the state is still the one If-None-Match names."),
                ) + errors.of("state", ErrorResponses.STATE_READ, unexpected = true),
            ),
        )
        val traceParameters =
            listOfNotNull(
                OpenApiParameters.READ_ID.takeIf { byId },
                Http.FROM_PARAMETER,
                Http.TO_PARAMETER,
                Http.LIMIT_PARAMETER,
                Http.SCOPE_HEADER
            )
        val trace = refined(WowSchemas.STATE_TRACE, "commits" to array(record.commit))
        add(
            GET,
            "$path/${Http.TRACE_SEGMENT}",
            obj(
                "tags" to listOf(tag),
                "summary" to "The aggregate's commits",
                "description" to "The commits from `from` to `to`, at most `limit`, each with its events and the " +
                    "state after it; `next` is the next page's `from` version, or null at the end of the trace, " +
                    "and a `from` past the aggregate's head answers an empty page with `next` null.$own",
                "operationId" to "$tag.state.trace$suffix",
                "parameters" to traceParameters.map(OpenApiParameters::ref),
                "responses" to ok(json(trace)) +
                    errors.of("state", ErrorResponses.STATE, unexpected = true),
            ),
        )
    }

    private fun queryRoutes(tag: String, query: QueryManifest, schemas: RecordSchemas) {
        val record = when (query.model) {
            QueryRoutes.SNAPSHOT -> schemas.querySnapshot
            QueryRoutes.EVENTS -> schemas.stream
            // A model the edge does not know is not served.
            else -> null
        } ?: return
        val operationId = "$tag.${query.model}"
        query.routes.forEach { route ->
            val describing = route.method.equals(QueryRoutes.GET, ignoreCase = true)
            val operation = if (describing) {
                describe("$operationId.describe", tag, emptyList(), dataset = false)
            } else {
                query(
                    "$operationId.query",
                    "Queries the ${query.model} model.",
                    tag,
                    record,
                    emptyList(),
                    dataset = false,
                )
            }
            add(route.method, route.path, operation, scoped = !describing)
        }
    }

    private fun query(
        operationId: String,
        summary: String,
        tag: String?,
        record: Map<String, Any?>,
        pathParameters: List<String>,
        dataset: Boolean,
    ): Map<String, Any?> {
        val kinds = listOf(
            refined(WowSchemas.LIST_RESULT, "list" to array(record)),
            refined(WowSchemas.PAGED_LIST, "list" to array(record)),
            refined(WowSchemas.CURSOR_PAGE, "list" to array(record)),
            record,
            schemaRef(WowSchemas.COUNT_RESULT),
            schemaRef(WowSchemas.AGGREGATION_RESULT),
        )
        return obj(
            "tags" to listOf(tag ?: ManifestOpenApi.FRAMEWORK_TAG),
            "summary" to summary,
            "description" to "The body's `kind` is the operation: `list` (`{\"list\", \"limited\"}`, or with " +
                "`Accept: text/event-stream` one `row` event per record), `paged`, `cursor`, `single`, `count` " +
                "or `aggregate` (`{\"rows\"}`). A streamed `list` is resumable: each `row` " +
                "event's `id` is the record's position, an opaque cursor token; the stream reads keyset chunks, " +
                "bounded by time and query permits rather than rows, and ends with an `end` event " +
                "`{\"reason\", \"resumable\"}` (`complete`, or the resumable `hold-expired`, `permit-reclaimed` " +
                "and `node-stopping`); the same request with `Last-Event-ID` continues strictly after that position. " +
                "Chunks are not one snapshot: a record written meanwhile is read when it sorts after the position. A " +
                "list whose sort cannot order a cursor (or a model whose descriptor says `record.stream.resumable: " +
                "false`) streams without `id`s, and every `end` it sends says `\"resumable\": false`.",
            "operationId" to operationId,
            "parameters" to (pathParameters + Http.SCOPE_HEADER + Http.LAST_EVENT_ID_HEADER).map(OpenApiParameters::ref),
            "requestBody" to obj("required" to true, "content" to json(schemaRef(WowSchemas.QUERY_REQUEST))),
            "responses" to obj(
                "200" to obj(
                    "description" to "The query's answer, by its kind.",
                    "headers" to freshnessHeader(),
                    "content" to json(obj("anyOf" to kinds)) + events(
                        listOf(Http.ROW_EVENT, Http.END_EVENT, Http.ERROR_EVENT),
                        record,
                        obj(
                            "id" to "The record's position: send it as `Last-Event-ID` to resume after it.",
                            Http.END_EVENT to streamEnd(),
                        ),
                    ),
                ),
            ) + errors.of(
                if (dataset) "dataset-query" else "query",
                if (dataset) ErrorResponses.DATASET_QUERY else ErrorResponses.QUERY,
                body = true,
                unexpected = true,
            ),
        )
    }

    /**
     * The descriptor of a model or a [dataset], whose caller a dataset's reads in the scope `Wow-Scope` names; every
     * query model and dataset descriptor carries `Wow-Freshness` on both `200` and `304`.
     */
    private fun describe(
        operationId: String,
        tag: String?,
        pathParameters: List<String>,
        dataset: Boolean,
    ): Map<String, Any?> = obj(
        "tags" to listOf(tag ?: ManifestOpenApi.FRAMEWORK_TAG),
        "summary" to "The model's capability descriptor",
        "operationId" to operationId,
        "parameters" to (
            pathParameters +
                listOfNotNull(Http.SCOPE_HEADER.takeIf { dataset }, Http.IF_NONE_MATCH_HEADER)
            ).map(OpenApiParameters::ref),
        "responses" to obj(
            "200" to obj(
                "description" to "The descriptor, its version as the ETag.",
                "headers" to tagged(freshness = true),
                "content" to json(schemaRef(WowSchemas.QUERY_DESCRIPTOR)),
            ),
            "304" to notModified(
                "Not Modified: the descriptor is at the version If-None-Match names.",
                freshness = true,
            ),
        ) + errors.of(
            if (dataset) "dataset-descriptor" else "descriptor",
            if (dataset) ErrorResponses.DATASET_DESCRIPTOR else ErrorResponses.DESCRIPTOR,
            unexpected = true,
        ),
    )

    /**
     * A 304 of [description], with the `ETag` it was answered for and its `Cache-Control` (and `Wow-Freshness` when
     * [freshness]).
     */
    private fun notModified(description: String, freshness: Boolean = false): Map<String, Any?> =
        obj("description" to description, "headers" to tagged(freshness))

    /**
     * The headers of a tagged answer: its `ETag`, its `Cache-Control` (the caller's alone), and `Wow-Freshness` on a
     * query model or dataset descriptor ([freshness]).
     */
    private fun tagged(freshness: Boolean): Map<String, Any?> = obj(
        Http.ETAG_HEADER to Json.ref(Json.HEADERS, Http.ETAG_HEADER),
        Http.CACHE_CONTROL_HEADER to Json.ref(Json.HEADERS, Http.CACHE_CONTROL_HEADER),
    ) + if (freshness) freshnessHeader() else emptyMap()

    /** The `Wow-Freshness` header declared on every query model and dataset response. */
    private fun freshnessHeader(): Map<String, Any?> =
        obj(Http.FRESHNESS_HEADER to Json.ref(Json.HEADERS, Http.FRESHNESS_HEADER))

    /** The framework schema [name] with the schemas of some of its [properties] made precise. */
    private fun refined(name: String, vararg properties: Pair<String, Any?>): Map<String, Any?> =
        schemaRef(name) + obj("properties" to obj(*properties))

    private fun ok(content: Map<String, Any?>): Map<String, Any?> =
        obj("200" to obj("description" to "OK", "content" to content))

    private companion object {
        const val GET = "GET"
        const val DELETE = "DELETE"
        const val TEXT = "text/plain"

        /** What a state route by no id of an aggregate whose id is its owner's reads. */
        const val OWN_READ = "The path names no aggregate id: it reads the caller's own aggregate, whose id is the " +
            "owner the caller reads as; an unauthenticated caller is 401 `wow.auth.unauthenticated`, and one with no owner " +
            "is 400 `wow.query.malformed`: it names the id."
    }
}
