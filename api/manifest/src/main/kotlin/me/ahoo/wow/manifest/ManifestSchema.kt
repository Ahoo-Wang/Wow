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

package me.ahoo.wow.manifest

import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.wire.WireNames

/**
 * The JSON Schema 2020-12 of the Manifest format ([Manifest.FORMAT]): every object [ManifestTree] writes, with its keys,
 * which of them it always writes (`required`: a reader may rely on them; [ManifestTree.read] also takes a Manifest
 * that leaves out an empty list), and the values of each enumeration this version writes. Its objects are open, as a
 * reader of a newer writer's Manifest reads the keys it does not know past, and an enumeration's values are those of
 * this writer: a reader reads one it does not know leniently ([ManifestTree.read]).
 *
 * It states what [ManifestTree.read] refuses of one entry beyond its keys and types: each integer a whole number an
 * Int holds, which the reader reads exactly, a state revision and a Retry-After from 1, a path variable that is not
 * required, a written `retry` other than `none` without its `retryAfter`
 * or `none` with one, and a declared access attribute of a built-in one's name ([AccessAttributeName.BUILT_IN]). It
 * does not state what the reader refuses across entries or by what it knows itself: two contexts of one name, two
 * aggregates of one name in a context, and a `requires` marker the reader does not understand ([ManifestFeatures]).
 * A tool that writes a Manifest checks those itself.
 *
 * It is the one description of the format: the OpenAPI document's `wow.Manifest` is this schema, and the TypeScript
 * types of the Manifest are checked against its published copy, [RESOURCE].
 */
object ManifestSchema {
    /** The class path resource of the schema's published copy, which the TypeScript types are checked against. */
    const val RESOURCE: String = "META-INF/wow/manifest.schema.json"

    /** The JSON Schema dialect of the schema, and of every payload schema of `$defs`. */
    const val DIALECT: String = "https://json-schema.org/draft/2020-12/schema"

    /** The schema, as a tree of plain values, as [ManifestTree] writes a Manifest. */
    val schema: Map<String, Any?> = linkedMapOf(
        "\$schema" to DIALECT,
        "title" to "Wow Manifest",
        "description" to "A service's Manifest, or a module's fragment (without service), format ${Manifest.FORMAT}.",
        "type" to "object",
        "required" to listOf("format", "contexts", "errors", "\$defs"),
        "properties" to linkedMapOf(
            "format" to obj("const" to Manifest.FORMAT, "description" to "The format of the Manifest."),
            "requires" to strings("The markers a reader must understand to read the Manifest."),
            "service" to ref(SERVICE),
            "contexts" to array(ref(CONTEXT)),
            "errors" to array(ref(ERROR), "The framework's error codes and their HTTP statuses."),
            "\$defs" to obj(
                "type" to "object",
                "description" to "The JSON Schema 2020-12 of every payload, by key.",
                "additionalProperties" to ref(SCHEMA),
            ),
        ),
        "\$defs" to linkedMapOf(
            SERVICE to objectOf(
                "The service a merged Manifest describes; a fragment has none.",
                listOf("name"), "name" to string(), "version" to string()
            ),
            CONTEXT to objectOf(
                "A bounded context: its aggregates, subscriptions, published streams, error codes and job commands.",
                listOf("name", "aggregates", "subscriptions", "published", "errors"),
                "name" to matching(
                    ContextName.PATTERN.pattern,
                    "The bounded context's name: lower-case letters, digits and hyphens, starting with a letter, each " +
                        "hyphen between two letters or digits.",
                ),
                "requires" to strings("The markers a reader must understand to read the context."),
                "description" to string(),
                "aggregates" to array(ref(AGGREGATE)),
                "subscriptions" to array(ref(SUBSCRIPTION)),
                "published" to array(ref(PUBLISHED)),
                "errors" to array(contextError(), "The context's own error codes."),
                "commands" to array(ref(COMMAND), "The context's own system commands: its job commands."),
                "routes" to array(ref(SERVICE_ROUTE), "The context's service routes, whose handlers are its own code."),
            ),
            SERVICE_ROUTE to objectOf(
                "A service route: a route whose handler is the service's own code, its parameters and schemas.",
                listOf("name", "route"),
                "name" to string("The route's name in its context: its identity and its client's method."),
                "route" to ref(ROUTE),
                "parameters" to array(ref(ROUTE_PARAMETER)),
                "request" to inlineSchema(),
                "response" to inlineSchema(),
                "responseOptional" to boolean("Whether the route may answer 204 No Content instead of its response."),
                "errors" to strings("The codes the route refuses with, entries of the context's errors."),
                "description" to string(),
                "deprecated" to boolean(),
            ),
            ROUTE_PARAMETER to objectOf(
                "A path variable or query parameter of a service route, and its scalar schema.",
                listOf("name", "in", "schema", "required"),
                "name" to string(),
                "in" to enumOf(RouteParameterManifest.Location.entries, "Where the parameter is read from."),
                "schema" to (ref(SCHEMA) + obj("description" to "An inline JSON Schema of a scalar.")),
                "required" to boolean(),
            ) + obj(
                // A path variable is always required.
                "if" to obj(
                    "properties" to obj("in" to obj("const" to WireNames.of(RouteParameterManifest.Location.PATH))),
                ),
                "then" to obj("properties" to obj("required" to obj("const" to true))),
            ),
            AGGREGATE to objectOf(
                "An aggregate type: its state, snapshots, commands, events and query models.",
                listOf("name", "state", "snapshot", "commands", "events", "queries"),
                "name" to matching(NameRules.AGGREGATE_NAME_PATTERN),
                "requires" to strings("The markers a reader must understand to read the aggregate."),
                "description" to string(),
                "state" to ref(STATE),
                "snapshot" to ref(SNAPSHOT),
                "commands" to array(ref(COMMAND)),
                "events" to array(ref(EVENT)),
                "queries" to array(ref(QUERY)),
                "schedules" to strings("The commands the aggregate schedules."),
                "ownership" to enumOf(Ownership.entries, "Who owns an aggregate; owner when absent."),
                "retired" to strings("The events the aggregate no longer produces."),
                "idSource" to enumOf(AggregateIdSource.entries, "Where an aggregate's id comes from; assigned when absent."),
                "access" to array(ref(ACCESS), "The aggregate's access attributes; none when absent."),
            ),
            ACCESS to objectOf(
                "An access attribute of an aggregate: its name, the type of its values, and whether it holds several.",
                listOf("name", "type"),
                "name" to obj(
                    "type" to "string",
                    "pattern" to "^${AccessAttributeName.PATTERN.pattern}$",
                    "maxLength" to AccessAttributeName.MAX_LENGTH,
                    "not" to obj("enum" to AccessAttributeName.BUILT_IN.toList()),
                ),
                "type" to enumOf(AccessAttributeManifest.Type.entries),
                "multiple" to boolean("Whether it holds several values; one when absent."),
            ),
            STATE to objectOf(
                "An aggregate's state: its schema and the fingerprint of its shape.",
                listOf("schema"), "schema" to schemaRef(), "fingerprint" to string()
            ),
            SNAPSHOT to objectOf(
                "Whether an aggregate keeps snapshots, and the revision of their state.",
                listOf("enabled"), "enabled" to boolean(), "stateRevision" to integer(minimum = 1)
            ),
            QUERY to objectOf(
                "A query model of an aggregate (snapshot, events) and its routes.",
                listOf("model", "routes"), "model" to string(), "routes" to array(ref(ROUTE))
            ),
            COMMAND to objectOf(
                "A command of an aggregate or a context, and the routes that send it.",
                listOf("name", "aliases", "schema", "creation", "routes"),
                "name" to matching(TYPE_NAME),
                "aliases" to strings("The command's former names."),
                "schema" to schemaRef(),
                "creation" to enumOf(Creation.entries, "Whether the command creates its aggregate."),
                "produces" to strings("The events the command produces, when the module says."),
                "routes" to array(ref(ROUTE)),
                "mounted" to boolean(),
                "system" to boolean("A system command (wow.*): a lifecycle command, a rebuild or a job command."),
                "internal" to boolean(
                    "An internal command: only the platform sends it, on the internal port; the public port does " +
                        "not serve its routes."
                ),
                "transformsTo" to strings(),
                "idProperty" to string("The property of the command's body that holds its aggregate's id."),
                "occurredAtProperty" to string(
                    "The property of the creation command's body that declares when what it records happened, epoch " +
                        "milliseconds: the creating commit's time (@OccurredAt)."
                ),
                "description" to string(),
            ),
            EVENT to objectOf(
                "An event of an aggregate and its revision.",
                listOf("name", "aliases", "revision", "schema"),
                "name" to matching(TYPE_NAME),
                "aliases" to strings("The event's former names."),
                "revision" to integer(),
                "schema" to schemaRef(),
                "description" to string(),
            ),
            ROUTE to objectOf(
                "A route of the edge: a method and a path, {id} the aggregate id.",
                listOf("method", "path"), "method" to string(), "path" to string()
            ),
            ERROR to objectOf(
                "An error code, the HTTP status it is answered with, and what a retry may do.",
                listOf("code", "status"),
                "code" to string(),
                "status" to integer(),
                "description" to string(),
                "retry" to enumOf(
                    RetryAdvice.entries,
                    "What a retry may do, as a problem of the code says: none when left out.",
                ),
                "retryAfter" to integer(minimum = 1) + obj(
                    "description" to "The seconds to wait before a retry, the problem's Retry-After; given with retry.",
                ),
            ) + obj(
                // A retry written other than none gives its Retry-After, and none gives none; one beside no retry is
                // not read.
                "if" to obj("required" to listOf("retry")),
                "then" to obj(
                    "if" to obj("properties" to obj("retry" to obj("const" to WireNames.of(RetryAdvice.NONE)))),
                    "then" to obj("not" to obj("required" to listOf("retryAfter"))),
                    "else" to obj("required" to listOf("retryAfter")),
                ),
            ),
            PUBLISHED to objectOf(
                "A stream a context publishes of an aggregate's events, and its topic.",
                listOf("aggregate", "topic", "includeState"),
                "aggregate" to string(),
                "topic" to string(),
                "includeState" to boolean(),
                "revealsDisplay" to boolean(
                    "The stream carries its DISPLAY values raw, as its owner declares; masked when left out.",
                ),
            ),
            SUBSCRIPTION to objectOf(
                "A subscription of a bounded context: what it reads and what its handler derives.",
                listOf("name", "kind", "source", "function"),
                "name" to matching(SUBSCRIPTION_NAME, "processor.function"),
                "kind" to enumOf(SubscriptionKind.entries),
                "source" to ref(SOURCE),
                "function" to ref(FUNCTION),
                "derives" to strings(),
                "rejected" to strings(),
                "committed" to strings(),
                "calls" to strings(),
                "start" to enumOf(SubscriptionStart.entries),
                "schedules" to strings(),
                "retry" to ref(RETRY),
                "job" to ref(JOB),
                "handlers" to array(
                    ref(SUBSCRIPTION_HANDLER),
                    "The member handlers of a shared ordered saga subscription, in source order.",
                ),
            ),
            SUBSCRIPTION_HANDLER to objectOf(
                "One member handler of a shared ordered saga subscription.",
                listOf("name", "events"),
                "name" to matching(SUBSCRIPTION_NAME, "processor.function"),
                "events" to strings(),
                "derives" to strings(),
                "schedules" to strings(),
                "calls" to strings(),
            ),
            SOURCE to objectOf(
                "What a subscription reads: a context, aggregate types and events.",
                listOf("aggregates", "events"),
                "context" to string(),
                "aggregates" to strings(),
                "events" to strings(),
                "eventSchemas" to strings(),
                "nullableState" to boolean(),
            ),
            FUNCTION to objectOf(
                "The handler function of a subscription.",
                listOf("kind", "context", "processor", "name"),
                "kind" to enumOf(FunctionManifest.KINDS),
                "context" to string(),
                "processor" to string(),
                "name" to string(),
            ),
            RETRY to objectOf(
                "A subscription's retry budget.",
                emptyList(),
                "maxAttempts" to integer(),
                "initialBackoff" to string(),
                "maxBackoff" to string(),
                "timeout" to string(),
                "recoverable" to strings(),
                "unrecoverable" to strings(),
                "systemic" to strings(),
                "multiplier" to obj("type" to "number"),
            ),
            JOB to objectOf(
                "The scheduled job a subscription runs.",
                listOf("name", "cron", "timeZone", "scope", "misfire"),
                "name" to string(),
                "cron" to string(),
                "timeZone" to string(),
                "scope" to enumOf(JobScope.entries, "Who the job runs for."),
                "misfire" to enumOf(Misfire.entries, "What the job does with the slots it missed."),
            ),
            SCHEMA to SchemaDialect.definition(),
        ),
    )

    /** The `$defs` name of a payload schema in Wow's closed JSON Schema dialect (#10490). */
    /** The `$defs` name of a payload schema in Wow's closed dialect. */
    @InternalWowApi
    const val SCHEMA: String = "Schema"

    private const val SERVICE = "Service"
    private const val CONTEXT = "Context"
    private const val AGGREGATE = "Aggregate"
    private const val ACCESS = "AccessAttribute"
    private const val COMMAND = "Command"
    private const val EVENT = "Event"
    private const val ROUTE = "Route"
    private const val SERVICE_ROUTE = "ServiceRoute"
    private const val ROUTE_PARAMETER = "RouteParameter"
    private const val ERROR = "Error"
    private const val PUBLISHED = "Published"
    private const val SUBSCRIPTION = "Subscription"
    private const val STATE = "State"
    private const val SNAPSHOT = "Snapshot"
    private const val QUERY = "Query"
    private const val SOURCE = "Source"
    private const val FUNCTION = "Function"
    private const val RETRY = "Retry"
    private const val JOB = "Job"
    private const val SUBSCRIPTION_HANDLER = "SubscriptionHandler"

    /*
     * The grammars of NameRules, the rules the compiler holds a domain to and the contract generators hold a Manifest
     * to, on the entries they hold: an aggregate's name (a name with no two separators in a row), a command's or an
     * event's (a name or one of the framework's own), a subscription's (names joined by dots), and a context's error
     * code. The framework's own error codes, the
     * Manifest's `errors`, are held to none. A context's name is held to [ContextName] where the schema names it.
     */
    private const val TYPE_NAME = "(?:${NameRules.NAME_PATTERN}|${NameRules.FRAMEWORK_NAME_PATTERN})"
    private const val SUBSCRIPTION_NAME = "${NameRules.NAME_PATTERN}(?:\\.${NameRules.NAME_PATTERN})*"

    private fun obj(vararg entries: Pair<String, Any?>): Map<String, Any?> =
        entries.filter { it.second != null }.toMap(LinkedHashMap())

    private fun ref(name: String): Map<String, Any?> = obj("\$ref" to "#/\$defs/$name")

    private fun string(description: String? = null) = obj("type" to "string", "description" to description)

    /** A string the whole of which [regex] matches. */
    private fun matching(regex: String, description: String? = null) =
        obj("type" to "string", "pattern" to "^$regex$", "description" to description)

    /** An entry of a context's errors: an [ERROR] whose code is a code of [NameRules]. */
    private fun contextError() =
        ref(ERROR) + obj("properties" to obj("code" to matching(NameRules.CODE_PATTERN)))

    private fun boolean(description: String? = null) = obj("type" to "boolean", "description" to description)

    /** An integer the reader reads as an Int ([ManifestTree.read]): a whole number from [minimum] to an Int's maximum. */
    private fun integer(minimum: Int = Int.MIN_VALUE) =
        obj("type" to "integer", "minimum" to minimum, "maximum" to Int.MAX_VALUE)

    private fun inlineSchema() = ref(SCHEMA) + obj(
        "description" to "An inline JSON Schema: a \$ref into \$defs, or an array of one.",
    )

    private fun schemaRef() = obj("type" to "string", "pattern" to "^#/\\\$defs/", "description" to "#/\$defs/<key>")

    private fun array(items: Map<String, Any?>, description: String? = null) =
        obj("type" to "array", "items" to items, "description" to description)

    private fun strings(description: String? = null) = array(obj("type" to "string"), description)

    private fun enumOf(entries: List<Enum<*>>, description: String? = null) =
        values(entries.map(WireNames::of), description)

    private fun values(values: List<String>, description: String? = null) =
        obj("type" to "string", "enum" to values, "description" to description)

    private fun objectOf(
        description: String,
        required: List<String>,
        vararg properties: Pair<String, Map<String, Any?>>,
    ) = obj(
        "type" to "object",
        "description" to description,
        "required" to required.ifEmpty { null },
        "properties" to properties.toMap(LinkedHashMap()),
    )
}
