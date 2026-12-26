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

package me.ahoo.wow.query.schema

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.spi.json.query.SnapshotFields
import java.util.concurrent.ConcurrentHashMap

/**
 * The query schema of each aggregate's snapshot model as the Manifest states it: the
 * aggregate's state schema in `$defs` becomes the declaration of `state`, its `x-wow-*` keywords (written by
 * `manifest-tools` from the `:query-api` annotations, #4332) the semantic types, aliases and sensitivity of its fields.
 * Nothing is introspected at run time. The snapshot's system fields come from the model's profile
 * ([SnapshotQueryModelProfile]), not from here.
 *
 * Only the snapshot model's `state` is declared here; the `events` model's `events` is [EventsQuerySchemas]'.
 * An aggregate whose snapshots are disabled is declared too: no snapshot query runs over it, but a state read of it is
 * masked and admitted by this schema, through the policy gateway of a type whose snapshots are not queried
 * ([me.ahoo.wow.query.state.SnapshotPolicyGateway]). An aggregate the Manifest does not hold has no declaration here.
 *
 * Custom mask strategies (`x-wow-mask.strategy`) are resolved through [strategies]: the runtime does not load classes
 * by name, so an unregistered one fails the schema build.
 */
@InternalWowApi
class ManifestQuerySchemaSource(
    private val manifest: Manifest,
    private val strategies: MaskStrategyResolver = MaskStrategyResolver.NONE,
) : QuerySchemaSource {
    override val priority: Int = QuerySchemaSourcePriority.MANIFEST

    private val declarations = ConcurrentHashMap<AggregateType, List<QuerySchemaDeclaration>>()

    override suspend fun load(context: QuerySchemaContext): List<QuerySchemaDeclaration> {
        val snapshot = context.ref as? QueryModelRef.Snapshot ?: return emptyList()
        return declarations.computeIfAbsent(snapshot.type, ::declare)
    }

    /**
     * The declaration of [type]'s snapshot `state` and of its access attributes ([accessDeclaration]), compiled once,
     * whether its snapshots are enabled or not; empty when the Manifest does not hold the aggregate. It declares the
     * indexes the host plans on the snapshots: the state's `x-wow-index` and each access attribute's.
     */
    fun declare(type: AggregateType): List<QuerySchemaDeclaration> {
        val aggregate = manifest.aggregate(type) ?: return emptyList()
        val reader = ManifestSchemaReader(manifest.schemas, type.context, strategies, ManifestQueryFacts.SNAPSHOT)
        val state = reader.declaration(mapOf(REF to aggregate.state.schema), QueryField(SnapshotFields.STATE))
        // The system field states the payload's nullability and presence; the state schema states its structure.
        val structure = state.copy(nullable = DeclarationValue.Unset, required = DeclarationValue.Unset)
        val indexes = QueryIndexDeclaration.of(manifest, type.context, type.name) +
            QueryIndexDeclaration.accessOf(manifest, type.context, type.name)
        return listOfNotNull(
            QuerySchemaDeclaration(mapOf(QueryField(SnapshotFields.STATE) to structure), indexes),
            accessDeclaration(aggregate.access, SnapshotFields.ACCESS),
        )
    }

    private fun Manifest.aggregate(type: AggregateType): AggregateManifest? =
        contexts.firstOrNull { it.name == type.context }?.aggregates?.firstOrNull { it.name == type.name }
}

private const val REF = "\$ref"
