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

package me.ahoo.wow.migrate

import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.kernel.fixedOwnerOf
import me.ahoo.wow.kernel.scopeOf
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.tenant.TenantPolicy

/**
 * [map] resolved against the V10 [manifest]: for each 9.x aggregate, the V10 aggregate type its streams go to and how
 * their commands, events and headers are named there. [MappingCheck] reports what does not resolve; the import runs
 * only on a plan whose check passed.
 */
internal class MigrationPlan(
    val map: MigrationMap,
    val manifest: Manifest,
    /** The fixed tenants of `migrate-data.json`'s `tenants`, by the name of their type ([MigrationConfig.tenants]). */
    tenants: Map<String, String> = emptyMap(),
    /**
     * Whether the target is MongoDB ([keepsNul]): it keeps a text holding U+0000, and one of any length in an index,
     * and no event payload but an object. PostgreSQL is the other way round. An owner, a space or a string access
     * attribute is no longer than V10 takes in either ([me.ahoo.wow.spi.access.AccessValues.MAX_VALUE_BYTES]).
     */
    val keepsNul: Boolean = true,
    /** The V10 service whose failure ledger holds imported 9.x compensation entries ([CompensationConfig.service]). */
    val compensationService: String = "",
) {
    /**
     * The tenant each V10 type of [tenants] is fixed to, read and checked as the host reads its
     * `wow.aggregates.[<context>.<aggregate>].tenant` ([TenantPolicy.configured]): a name of no type of the Manifests,
     * or a blank tenant, fails every command with the host's wording.
     */
    val fixedTenants: TenantPolicy = try {
        TenantPolicy.configured(
            tenants,
            manifest.contexts.flatMap { context -> context.aggregates.map { AggregateType(context.name, it.name) } },
            "the Manifests declare",
            { "$TENANTS.$it" },
            { "$TENANTS.$it" },
        )
    } catch (invalid: WowConfigurationException) {
        throw MigrationException("migrate-data.json: ${invalid.message}")
    }

    /** The plans of the mapped 9.x aggregates. */
    val aggregates: Map<NineXAggregate, AggregatePlan> = map.aggregates.associate { mapping ->
        val dot = mapping.to.indexOf('.')
        val target = AggregateType(mapping.to.substring(0, dot), mapping.to.substring(dot + 1))
        mapping.source() to
            AggregatePlan(mapping, target, manifestOf(target), map.headers, fixedTenants.fixedTenant(target))
    }

    /** The plans of the mapped 9.x `PrepareKey`s, by name: each with the aggregate whose instances own its keys. */
    val reservations: Map<String, ReservationPlan> = aggregates.values.flatMap { aggregate ->
        aggregate.mapping.reservations.map { it.from to ReservationPlan(aggregate, it, keepsNul, ::exclusionOf) }
    }.toMap()

    /** The 9.x compensation executions the map imports as V10 parked entries (.4). */
    val compensation: CompensationPlan =
        CompensationPlan(map.subscriptions, manifest, aggregates, keepsNul, ::exclusionOf, compensationService)

    /** The plan of [aggregate]; a [MigrationException] when the map does not name it. */
    fun of(aggregate: NineXAggregate): AggregatePlan =
        aggregates[aggregate] ?: throw MigrationException("migration-map.json does not map the 9.x aggregate $aggregate.")

    /** The instances whose streams the map excludes ([Exclusion.stream]): each 9.x aggregate with an id as named. */
    private val excludedStreams: Map<Pair<NineXAggregate, String>, Exclusion> =
        map.excluded.mapNotNull { exclusion -> exclusion.excludedStream()?.let { it to exclusion } }.toMap()

    /**
     * Whether the map excludes the streams of [aggregate]'s instance [id], in every tenant: the import, the snapshot
     * writing and the comparison pass over it.
     */
    fun excludes(aggregate: NineXAggregate, id: String): Boolean = exclusionOf(aggregate, id) != null

    /**
     * The entry excluding the streams of [aggregate]'s instance [id], null when none does: nothing of the instance is
     * imported, its reserved keys and compensation executions neither.
     */
    fun exclusionOf(aggregate: NineXAggregate, id: String): Exclusion? =
        excludedStreams[aggregate to RefusedIds.nameOf(id)]

    /** The ids of [aggregate]'s instances whose streams the map excludes ([excludes]), as 9.x stores them. */
    fun excludedIds(aggregate: NineXAggregate): Set<String> =
        excludedStreams.keys.filter { it.first == aggregate }.mapTo(sortedSetOf()) { RefusedIds.idOf(it.second) }

    /** The V10 contexts the plan writes to. */
    val contexts: Set<String>
        get() = aggregates.values.map { it.target.context }.toSortedSet()

    private fun manifestOf(type: AggregateType): AggregateManifest? =
        manifest.contexts.firstOrNull { it.name == type.context }?.aggregates?.firstOrNull { it.name == type.name }

    private companion object {
        /** The key of `migrate-data.json` that gives the fixed tenants. */
        const val TENANTS = "tenants"
    }
}

/**
 * Whether this target keeps a text holding U+0000, and one of any length in an index: MongoDB does both, PostgreSQL's
 * `text` and `jsonb` refuse the first and its indexes a long one. How long V10 takes an owner, a space or an access
 * attribute's text is the same on both ([MigrationPlan.keepsNul]).
 */
internal val TargetConfig.keepsNul: Boolean get() = type != TargetConfig.POSTGRES

/**
 * How the streams of one 9.x aggregate are imported as the V10 aggregate type [target]; [manifest] is its Manifest
 * entry, null when the Manifest has none (the check reports it).
 */
internal class AggregatePlan(
    val mapping: AggregateMapping,
    val target: AggregateType,
    val manifest: AggregateManifest?,
    val headers: Map<String, String>,
    /** The tenant the V10 type is fixed to ([MigrationPlan.fixedTenants]); null when the caller's. */
    val fixedTenant: String? = null,
) {
    /** The 9.x aggregate. */
    val source: NineXAggregate = mapping.source()

    /** Who the aggregate belongs to besides its tenant in V10; a missing Manifest entry reads as OWNER. */
    val ownership: Ownership = when (manifest?.ownership) {
        me.ahoo.wow.api.aggregate.Ownership.TENANT -> Ownership.TENANT
        else -> Ownership.OWNER
    }

    /** Where the aggregate's id comes from in V10; a missing Manifest entry reads as ASSIGNED. */
    val idSource: AggregateIdSource = manifest?.idSource ?: AggregateIdSource.ASSIGNED

    /** Why the V10 aggregate's owner is fixed ([fixedOwnerOf]), the kernel's sentence; null when it is not. */
    val fixedOwner: String? = fixedOwnerOf(target, ownership, idSource)

    /**
     * Whether V10 reaches the instance [id] in [scope] as the kernel records it ([AggregateIdSource.scopeOf]): always,
     * but for an aggregate whose id is its owner's, whose owner is its id. One that records another owner, or none,
     * is out of reach of its owner's routes without an id, and of a command naming it by its id.
     */
    fun ownedAsRecorded(id: String, scope: Scope): Boolean = idSource.scopeOf(id, scope) == scope

    /**
     * Whether the map fills a missing owner with the instance's id ([AggregateMapping.missingOwner]): only for an
     * aggregate whose id is its owner's, the check refusing the key on another.
     */
    val fillsOwner: Boolean =
        mapping.missingOwner == MissingOwner.AGGREGATE_ID && idSource == AggregateIdSource.OWNER

    /** Whether the import fills the owner of a stream or snapshot that records [scope] ([importedScope]). */
    fun fills(scope: Scope): Boolean = fillsOwner && scope.ownerId == null

    /**
     * The scope V10 holds for the instance [id] of a 9.x stream or snapshot that records [scope], narrowed by the V10
     * ownership: with no owner, when the map fills it ([fills]), the scope the kernel records for such an aggregate
     * ([AggregateIdSource.scopeOf]), its id for its owner; [scope] as recorded otherwise. The one judgment of `check`,
     * the import, the tail and `compare`.
     */
    fun importedScope(id: String, scope: Scope): Scope = if (fills(scope)) idSource.scopeOf(id, scope) else scope

    private val commands: Map<String, String> = mapping.commands.associate { it.from to fullName(it.to) }

    /** Whether the map deletes an instance in V10: an event of it maps to, or is composed with, `AggregateDeleted`. */
    val deletes: Boolean = mapping.events.any {
        it.to == Lifecycle.AGGREGATE_DELETED || it.lifecycle?.to == Lifecycle.AGGREGATE_DELETED
    }

    /** The mapping of a 9.x event by its name and revision: one of that exact revision first, then one of any. */
    fun eventOf(name: String, revision: String): EventMapping? =
        mapping.events.firstOrNull { it.from == name && it.fromRevision == revision }
            ?: mapping.events.firstOrNull { it.from == name && it.fromRevision == null }

    /**
     * The V10 command type of a stream whose 9.x command is [name] (null when it recorded none): the mapped name, or
     * the [AggregateMapping.defaultCommand] for a stream without one; null when neither applies.
     */
    fun commandTypeOf(name: String?): String? =
        if (name == null) mapping.defaultCommand?.let(::fullName) else commands[name]

    /** The V10 aggregate's access attribute [name], by its Manifest entry; null when it declares none of that name. */
    fun accessOf(name: String): AccessAttributeManifest? = manifest?.access?.firstOrNull { it.name == name }

    /** The full V10 name of a command or event the map names [name]: a simple name is in [target]'s namespace. */
    fun fullName(name: String): String = if ('.' in name) name else "$target.$name"

    /** Why the V10 command [name] the map gives is not in the Manifest; null when it is. */
    fun commandProblem(name: String): String? {
        val full = fullName(name)
        val manifest = manifest ?: return null
        if (full.startsWith(Lifecycle.NAMESPACE + ".")) {
            return if (full in manifest.lifecycle) null else "the lifecycle command $full is not enabled on $target"
        }
        val known = manifest.commands.any { command ->
            fullName(command.name) == full || command.aliases.any { fullName(it) == full }
        }
        return if (known) null else "the V10 command $full is not in the Manifest"
    }

    /**
     * Why the map's `retire` of an event under [name] does not hold: the aggregate does not list [name] among its
     * retired events; null when it does.
     */
    fun retiredProblem(name: String): String? {
        val full = fullName(name)
        val manifest = manifest ?: return null
        return if (manifest.retired.any { fullName(it) == full }) {
            null
        } else {
            "$full is retired by the map but not by $target: add it to @AggregateRoot(retiredEvents)"
        }
    }

    /**
     * Why the V10 event [name] of the revision [revision] the map gives is not readable; null when it is, or when it
     * is an event the aggregate retired (its records are skipped).
     */
    fun eventProblem(name: String, revision: Int): String? {
        val full = fullName(name)
        val manifest = manifest ?: return null
        // A record under a retired name is kept in the log and skipped when read.
        if (manifest.retired.any { fullName(it) == full }) {
            return null
        }
        if ('.' in name) {
            return when {
                full !in Lifecycle.EVENTS -> "the V10 event $full is not a system event"
                revision != 1 -> "the system event $full has revision 1 only, not $revision"
                else -> null
            }
        }
        val event = manifest.events.firstOrNull { event ->
            fullName(event.name) == full || event.aliases.any { fullName(it) == full }
        } ?: return "the V10 event $full is not in the Manifest"
        return if (revision > event.revision) {
            "the V10 event $full is at revision ${event.revision} in the Manifest, below the mapped revision $revision"
        } else {
            null
        }
    }
}
