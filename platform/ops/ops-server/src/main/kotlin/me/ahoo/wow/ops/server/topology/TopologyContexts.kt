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

package me.ahoo.wow.ops.server.topology

import com.fasterxml.jackson.annotation.JsonInclude
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.ops.api.topology.SyncTopology
import me.ahoo.wow.ops.api.topology.TopologyAggregate
import me.ahoo.wow.ops.api.topology.TopologyCommand
import me.ahoo.wow.ops.api.topology.TopologyContext
import me.ahoo.wow.ops.api.topology.TopologyEvent
import me.ahoo.wow.ops.api.topology.TopologyJob
import me.ahoo.wow.ops.api.topology.TopologyPublished
import me.ahoo.wow.ops.api.topology.TopologyRoute
import me.ahoo.wow.ops.api.topology.TopologySource
import me.ahoo.wow.ops.api.topology.TopologySubscription
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Projects a service's [Manifest] into typed [SyncTopology] commands (one per context, without `$defs` JSON Schemas),
 * each carrying a deterministic SHA-256 digest of its [TopologyContext] with null fields omitted.
 */
internal object TopologyContexts {
    private val digestMapper: JsonMapper = WowJson.builder()
        .changeDefaultPropertyInclusion { it.withValueInclusion(JsonInclude.Include.NON_NULL) }
        .build()

    /**
     * Builds the [SyncTopology] command for [contextName] from [manifest], or returns `null` when [manifest] does not
     * declare [contextName].
     */
    fun syncCommand(manifest: Manifest, contextName: String, syncedAt: Long): SyncTopology? =
        manifest.contexts.firstOrNull { it.name == contextName }?.let { context ->
            syncCommand(manifest, context, syncedAt)
        }

    /** Builds a [SyncTopology] command for every context declared in [manifest]. */
    fun syncCommands(manifest: Manifest, syncedAt: Long): List<SyncTopology> =
        manifest.contexts.map { context -> syncCommand(manifest, context, syncedAt) }

    internal fun syncCommand(manifest: Manifest, context: ContextManifest, syncedAt: Long): SyncTopology {
        val topologyContext = toTopologyContext(context)
        val service = manifest.service?.name?.takeIf { it.isNotBlank() } ?: context.name
        return SyncTopology(
            service = service,
            version = manifest.service?.version,
            digest = digestOf(topologyContext),
            syncedAt = syncedAt,
            context = topologyContext,
        )
    }

    internal fun canonicalBytesOf(context: TopologyContext): ByteArray = digestMapper.writeValueAsBytes(context)

    internal fun digestOf(context: TopologyContext): String = sha256Hex(canonicalBytesOf(context))

    internal fun toTopologyContext(context: ContextManifest): TopologyContext = TopologyContext(
        name = context.name,
        description = context.description,
        aggregates = context.aggregates.map(::toTopologyAggregate),
        subscriptions = context.subscriptions.map(::toTopologySubscription),
        published = context.published.map { pub ->
            TopologyPublished(
                aggregate = pub.aggregate,
                topic = pub.topic,
                includeState = pub.includeState,
            )
        },
    )

    private fun toTopologyAggregate(aggregate: AggregateManifest): TopologyAggregate = TopologyAggregate(
        name = aggregate.name,
        description = aggregate.description,
        commands = aggregate.commands.map(::toTopologyCommand),
        events = aggregate.events.map { event ->
            TopologyEvent(
                name = event.name,
                revision = event.revision,
                description = event.description,
            )
        },
        queries = aggregate.queries.map { it.model },
        schedules = aggregate.schedules,
        ownership = aggregate.ownership.name.lowercase(),
    )

    private fun toTopologyCommand(command: CommandManifest): TopologyCommand = TopologyCommand(
        name = command.name,
        creation = command.creation.name.lowercase(),
        produces = command.produces,
        routes = command.routes.map { route -> TopologyRoute(route.method, route.path) },
        mounted = command.mounted,
        transformsTo = command.transformsTo,
        description = command.description,
        system = command.system,
        internal = command.internal,
    )

    private fun toTopologySubscription(subscription: SubscriptionManifest): TopologySubscription =
        TopologySubscription(
            name = subscription.name,
            kind = subscription.kind.name.lowercase(),
            processor = subscription.function.processor,
            function = subscription.function.name,
            source = TopologySource(
                context = subscription.source.context,
                aggregates = subscription.source.aggregates,
                events = subscription.source.events,
            ),
            derives = subscription.derives,
            calls = subscription.calls,
            schedules = subscription.schedules,
            rejected = subscription.rejected,
            committed = subscription.committed,
            job = subscription.job?.let { job ->
                TopologyJob(
                    name = job.name,
                    cron = job.cron,
                    timeZone = job.timeZone,
                    scope = job.scope.name.lowercase(),
                )
            },
        )

    private fun sha256Hex(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
