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

@file:JvmName("ManifestCopies")

package me.ahoo.wow.manifest

import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.Misfire

// The Manifest model has no `copy`: it may gain fields, and a `copy` would be a promise to every caller.
// Wow's own code replaces fields through these, never by calling a constructor with the fields it knows of, so a field
// added later is carried by every copy (ValueSemanticsSpec holds each copyWith to every field).

@InternalWowApi
fun Manifest.copyWith(
    format: Int = this.format,
    service: ServiceInfo? = this.service,
    contexts: List<ContextManifest> = this.contexts,
    errors: List<ErrorManifest> = this.errors,
    defs: Map<String, Any?> = this.defs,
    requires: List<String> = this.requires,
): Manifest = Manifest(format, service, contexts, errors, defs, requires)

@InternalWowApi
fun ServiceInfo.copyWith(
    name: String = this.name,
    version: String? = this.version,
): ServiceInfo = ServiceInfo(name, version)

@InternalWowApi
fun ContextManifest.copyWith(
    name: String = this.name,
    description: String? = this.description,
    aggregates: List<AggregateManifest> = this.aggregates,
    subscriptions: List<SubscriptionManifest> = this.subscriptions,
    published: List<PublishedManifest> = this.published,
    errors: List<ErrorManifest> = this.errors,
    commands: List<CommandManifest> = this.commands,
    routes: List<ServiceRouteManifest> = this.routes,
    requires: List<String> = this.requires,
): ContextManifest =
    ContextManifest(name, description, aggregates, subscriptions, published, errors, commands, routes, requires)

@InternalWowApi
fun AggregateManifest.copyWith(
    name: String = this.name,
    description: String? = this.description,
    state: StateManifest = this.state,
    snapshot: SnapshotManifest = this.snapshot,
    commands: List<CommandManifest> = this.commands,
    events: List<EventManifest> = this.events,
    queries: List<QueryManifest> = this.queries,
    schedules: List<String>? = this.schedules,
    ownership: Ownership = this.ownership,
    retired: List<String> = this.retired,
    idSource: AggregateIdSource = this.idSource,
    access: List<AccessAttributeManifest> = this.access,
    requires: List<String> = this.requires,
): AggregateManifest =
    AggregateManifest(
        name,
        description,
        state,
        snapshot,
        commands,
        events,
        queries,
        schedules,
        ownership,
        retired,
        idSource,
        access,
        requires,
    )

@InternalWowApi
fun StateManifest.copyWith(
    schema: String = this.schema,
    fingerprint: String? = this.fingerprint,
): StateManifest = StateManifest(schema, fingerprint)

@InternalWowApi
fun SnapshotManifest.copyWith(
    enabled: Boolean = this.enabled,
    stateRevision: Int = this.stateRevision,
): SnapshotManifest = SnapshotManifest(enabled, stateRevision)

@InternalWowApi
fun QueryManifest.copyWith(
    model: String = this.model,
    routes: List<RouteManifest> = this.routes,
): QueryManifest = QueryManifest(model, routes)

@InternalWowApi
fun CommandManifest.copyWith(
    name: String = this.name,
    aliases: List<String> = this.aliases,
    schema: String = this.schema,
    creation: Creation = this.creation,
    produces: List<String>? = this.produces,
    routes: List<RouteManifest> = this.routes,
    mounted: Boolean = this.mounted,
    transformsTo: List<String>? = this.transformsTo,
    description: String? = this.description,
    system: Boolean = this.system,
    idProperty: String? = this.idProperty,
    internal: Boolean = this.internal,
    occurredAtProperty: String? = this.occurredAtProperty,
): CommandManifest = CommandManifest(
    name,
    aliases,
    schema,
    creation,
    produces,
    routes,
    mounted,
    transformsTo,
    description,
    system,
    idProperty,
    internal,
    occurredAtProperty,
)

@InternalWowApi
fun ServiceRouteManifest.copyWith(
    name: String = this.name,
    route: RouteManifest = this.route,
    parameters: List<RouteParameterManifest> = this.parameters,
    request: Map<String, Any?>? = this.request,
    response: Map<String, Any?>? = this.response,
    responseOptional: Boolean = this.responseOptional,
    errors: List<String> = this.errors,
    description: String? = this.description,
    deprecated: Boolean = this.deprecated,
): ServiceRouteManifest =
    ServiceRouteManifest(name, route, parameters, request, response, responseOptional, errors, description, deprecated)

@InternalWowApi
fun RouteParameterManifest.copyWith(
    name: String = this.name,
    location: RouteParameterManifest.Location = this.location,
    schema: Map<String, Any?> = this.schema,
    required: Boolean = this.required,
): RouteParameterManifest = RouteParameterManifest(name, location, schema, required)

@InternalWowApi
fun RouteManifest.copyWith(
    method: String = this.method,
    path: String = this.path,
): RouteManifest = RouteManifest(method, path)

@InternalWowApi
fun ErrorManifest.copyWith(
    code: String = this.code,
    status: Int = this.status,
    description: String? = this.description,
    retry: RetryAdvice = this.retry,
    retryAfter: Int? = this.retryAfter,
): ErrorManifest = ErrorManifest(code, status, description, retry, retryAfter)

@InternalWowApi
fun EventManifest.copyWith(
    name: String = this.name,
    aliases: List<String> = this.aliases,
    revision: Int = this.revision,
    schema: String = this.schema,
    description: String? = this.description,
): EventManifest = EventManifest(name, aliases, revision, schema, description)

@InternalWowApi
fun SubscriptionManifest.copyWith(
    name: String = this.name,
    kind: SubscriptionKind = this.kind,
    source: SubscriptionSource = this.source,
    function: FunctionManifest = this.function,
    derives: List<String>? = this.derives,
    rejected: List<String>? = this.rejected,
    start: SubscriptionStart? = this.start,
    schedules: List<String>? = this.schedules,
    retry: RetryManifest? = this.retry,
    committed: List<String>? = this.committed,
    job: JobManifest? = this.job,
    calls: List<String>? = this.calls,
    handlers: List<SubscriptionHandlerManifest> = this.handlers,
): SubscriptionManifest = SubscriptionManifest(
    name,
    kind,
    source,
    function,
    derives,
    rejected,
    start,
    schedules,
    retry,
    committed,
    job,
    calls,
    handlers,
)

@InternalWowApi
fun SubscriptionHandlerManifest.copyWith(
    name: String = this.name,
    events: List<String> = this.events,
    derives: List<String>? = this.derives,
    schedules: List<String>? = this.schedules,
    calls: List<String>? = this.calls,
): SubscriptionHandlerManifest = SubscriptionHandlerManifest(name, events, derives, schedules, calls)

@InternalWowApi
fun JobManifest.copyWith(
    name: String = this.name,
    cron: String = this.cron,
    timeZone: String = this.timeZone,
    scope: JobScope = this.scope,
    misfire: Misfire = this.misfire,
): JobManifest = JobManifest(name, cron, timeZone, scope, misfire)

@InternalWowApi
fun RetryManifest.copyWith(
    maxAttempts: Int? = this.maxAttempts,
    initialBackoff: String? = this.initialBackoff,
    maxBackoff: String? = this.maxBackoff,
    timeout: String? = this.timeout,
    recoverable: List<String>? = this.recoverable,
    unrecoverable: List<String>? = this.unrecoverable,
    multiplier: Double? = this.multiplier,
    systemic: List<String>? = this.systemic,
): RetryManifest = RetryManifest(
    maxAttempts,
    initialBackoff,
    maxBackoff,
    timeout,
    recoverable,
    unrecoverable,
    multiplier,
    systemic,
)

@InternalWowApi
fun SubscriptionSource.copyWith(
    context: String? = this.context,
    aggregates: List<String> = this.aggregates,
    events: List<String> = this.events,
    nullableState: Boolean = this.nullableState,
    eventSchemas: List<String> = this.eventSchemas,
): SubscriptionSource = SubscriptionSource(context, aggregates, events, nullableState, eventSchemas)

@InternalWowApi
fun PublishedManifest.copyWith(
    aggregate: String = this.aggregate,
    topic: String = this.topic,
    includeState: Boolean = this.includeState,
    revealsDisplay: Boolean = this.revealsDisplay,
): PublishedManifest = PublishedManifest(aggregate, topic, includeState, revealsDisplay)

@InternalWowApi
fun FunctionManifest.copyWith(
    kind: FunctionKind = this.kind,
    context: String = this.context,
    processor: String = this.processor,
    name: String = this.name,
): FunctionManifest = FunctionManifest(kind, context, processor, name)

@InternalWowApi
fun ManifestFragment.copyWith(
    source: String = this.source,
    manifest: Manifest = this.manifest,
): ManifestFragment = ManifestFragment(source, manifest)
