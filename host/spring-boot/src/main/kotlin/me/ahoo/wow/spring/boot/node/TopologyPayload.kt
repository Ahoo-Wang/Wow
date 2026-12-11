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

package me.ahoo.wow.spring.boot.node

import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.spi.json.WowJson
import java.security.MessageDigest

/**
 * A single context's static topology sync payload ready to post to `/{opsContext}/topology/{contextName}/sync-topology`.
 */
internal class ContextSyncPayload(
    val contextName: String,
    val digest: String,
    val body: ByteArray,
)

/**
 * Projects a service's [Manifest] into compact `ops.topology.SyncTopology` wire payloads (one per context, without
 * `$defs` JSON Schemas), each with a deterministic SHA-256 [ContextSyncPayload.digest].
 */
internal object TopologyPayload {
    fun buildAll(manifest: Manifest, service: String, syncedAt: Long): List<ContextSyncPayload> {
        val version = manifest.service?.version
        return manifest.contexts.map { context ->
            val contextMap = contextMap(context)
            val canonical = WowJson.mapper.writeValueAsBytes(contextMap)
            val digest = sha256Hex(canonical)
            val commandBody = buildMap<String, Any?> {
                put("service", service)
                if (version != null) put("version", version)
                put("digest", digest)
                put("syncedAt", syncedAt)
                put("context", contextMap)
            }
            ContextSyncPayload(
                contextName = context.name,
                digest = digest,
                body = WowJson.mapper.writeValueAsBytes(commandBody),
            )
        }
    }

    private fun contextMap(context: ContextManifest): Map<String, Any?> = buildMap {
        put("name", context.name)
        context.description?.let { put("description", it) }
        put("aggregates", context.aggregates.map(::aggregateMap))
        put("subscriptions", context.subscriptions.map(::subscriptionMap))
        put(
            "published",
            context.published.map { pub ->
                mapOf(
                    "aggregate" to pub.aggregate,
                    "topic" to pub.topic,
                    "includeState" to pub.includeState,
                )
            },
        )
    }

    private fun aggregateMap(aggregate: AggregateManifest): Map<String, Any?> = buildMap {
        put("name", aggregate.name)
        aggregate.description?.let { put("description", it) }
        put("commands", aggregate.commands.map(::commandMap))
        put(
            "events",
            aggregate.events.map { event ->
                buildMap<String, Any?> {
                    put("name", event.name)
                    put("revision", event.revision)
                    event.description?.let { put("description", it) }
                }
            },
        )
        put("queries", aggregate.queries.map { it.model })
        aggregate.schedules?.let { put("schedules", it) }
        put("ownership", aggregate.ownership.name.lowercase())
    }

    private fun commandMap(command: CommandManifest): Map<String, Any?> = buildMap {
        put("name", command.name)
        put("creation", command.creation.name.lowercase())
        command.produces?.let { put("produces", it) }
        put("routes", command.routes.map { mapOf("method" to it.method, "path" to it.path) })
        put("mounted", command.mounted)
        command.transformsTo?.let { put("transformsTo", it) }
        command.description?.let { put("description", it) }
        put("system", command.system)
        put("internal", command.internal)
    }

    private fun subscriptionMap(subscription: SubscriptionManifest): Map<String, Any?> = buildMap {
        put("name", subscription.name)
        put("kind", subscription.kind.name.lowercase())
        put("processor", subscription.function.processor)
        put("function", subscription.function.name)
        put(
            "source",
            buildMap<String, Any?> {
                subscription.source.context?.let { put("context", it) }
                put("aggregates", subscription.source.aggregates)
                put("events", subscription.source.events)
            },
        )
        subscription.derives?.let { put("derives", it) }
        subscription.calls?.let { put("calls", it) }
        subscription.schedules?.let { put("schedules", it) }
        subscription.rejected?.let { put("rejected", it) }
        subscription.committed?.let { put("committed", it) }
        subscription.job?.let { job ->
            put(
                "job",
                mapOf(
                    "name" to job.name,
                    "cron" to job.cron,
                    "timeZone" to job.timeZone,
                    "scope" to job.scope.name.lowercase(),
                ),
            )
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
