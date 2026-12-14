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

package me.ahoo.wow.test

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.ModelProvider
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.ConcurrentHashMap

/**
 * The completed JSON Schemas of each aggregate on the test class path, read from the Manifest fragments that
 * `generateWowManifestFragment` writes (`ModelProvider.fragment`), so [SchemaConsistencyCheck] can validate the
 * states and events an [AggregateSpec] commits against the module's schemas without depending on `:manifest`.
 *
 * A fragment that has no `$defs` (such as a raw compiler fragment before schema completion) or cannot be read is
 * skipped, leaving the aggregate unchecked rather than failing synthetic tests that carry no completed Manifest.
 */
internal class ClassPathSchemas private constructor(
    private val aggregates: Map<AggregateType, AggregateSchemas>,
) {
    /** The schemas of [type], or null when no completed Manifest fragment on the class path describes it. */
    fun forAggregate(type: AggregateType): AggregateSchemas? = aggregates[type]

    /** The aggregate types discovered from completed Manifest fragments on the class path. */
    fun aggregateTypes(): Set<AggregateType> = aggregates.keys

    /**
     * One aggregate's state and event schema refs (`#/$defs/...`) alongside its fragment's `$defs` table.
     * [eventSchemas] maps each event's canonical name (qualified and local) and any declared alias to its schema ref.
     */
    internal class AggregateSchemas(
        val stateSchema: String?,
        val eventSchemas: Map<String, String>,
        val defs: Map<String, JsonNode>,
    ) {
        /** The schema node for [ref] (`#/$defs/<key>`), or null when absent. */
        fun definition(ref: String): JsonNode? =
            if (ref.startsWith(DEFS_PREFIX)) defs[ref.removePrefix(DEFS_PREFIX)] else null
    }

    companion object {
        private const val DEFS_PREFIX = "#/\$defs/"
        private const val DEFS = "\$defs"

        private val mapper = JsonMapper.builder().build()
        private val loaded = ConcurrentHashMap<ClassLoader, ClassPathSchemas>()

        /** The completed schemas on [classLoader]'s class path, read once per class loader. */
        fun of(classLoader: ClassLoader = Thread.currentThread().contextClassLoader): ClassPathSchemas =
            loaded.computeIfAbsent(classLoader, ::read)

        /** Builds a [ClassPathSchemas] directly from parsed Manifest [manifests], for tests. */
        fun of(vararg manifests: JsonNode): ClassPathSchemas {
            val found = LinkedHashMap<AggregateType, AggregateSchemas>()
            manifests.forEach { collect(it, found) }
            return ClassPathSchemas(found)
        }

        private fun read(classLoader: ClassLoader): ClassPathSchemas {
            val providers = runCatching { ModelProvider.load(classLoader) }.getOrDefault(emptyList())
            val fragments = providers.mapNotNull { classLoader.getResource(it.fragment) }.distinct()
            val found = LinkedHashMap<AggregateType, AggregateSchemas>()
            fragments.forEach { resource ->
                val manifest = runCatching {
                    resource.openStream().use { mapper.readTree(it.readBytes()) }
                }.getOrNull() ?: return@forEach
                collect(manifest, found)
            }
            return ClassPathSchemas(found)
        }

        private fun collect(manifest: JsonNode, into: MutableMap<AggregateType, AggregateSchemas>) {
            val defsNode = manifest.objectField(DEFS)?.takeIf { it.size() > 0 } ?: return
            val defs = LinkedHashMap<String, JsonNode>(defsNode.size())
            defsNode.properties().forEach { (key, value) -> defs[key] = value }
            val contexts = manifest.arrayField("contexts") ?: return
            contexts.forEach { context ->
                val contextName = context.stringField("name") ?: return@forEach
                val aggregates = context.arrayField("aggregates") ?: return@forEach
                aggregates.forEach { aggregate ->
                    val aggregateName = aggregate.stringField("name") ?: return@forEach
                    val stateSchema = aggregate.objectField("state")?.stringField("schema")
                    val eventSchemas = collectEventSchemas(
                        "$contextName.$aggregateName.",
                        aggregate.arrayField("events"),
                    )
                    into.putIfAbsent(
                        AggregateType(contextName, aggregateName),
                        AggregateSchemas(stateSchema, eventSchemas, defs),
                    )
                }
            }
        }

        private fun collectEventSchemas(prefix: String, eventsNode: JsonNode?): Map<String, String> {
            if (eventsNode == null) return emptyMap()
            val schemas = LinkedHashMap<String, String>()
            eventsNode.forEach { event ->
                val schema = event.stringField("schema") ?: return@forEach
                event.stringField("name")?.let { name ->
                    schemas[name] = schema
                    schemas["$prefix$name"] = schema
                }
                event.arrayField("aliases")?.forEach { alias ->
                    if (alias.isString) {
                        val aliasName = alias.asString()
                        schemas.putIfAbsent(aliasName, schema)
                        schemas.putIfAbsent("$prefix$aliasName", schema)
                    }
                }
            }
            return schemas
        }

        private fun JsonNode.stringField(name: String): String? = get(name)?.takeIf { it.isString }?.asString()

        private fun JsonNode.objectField(name: String): JsonNode? = get(name)?.takeIf { it.isObject }

        private fun JsonNode.arrayField(name: String): JsonNode? = get(name)?.takeIf { it.isArray }
    }
}
