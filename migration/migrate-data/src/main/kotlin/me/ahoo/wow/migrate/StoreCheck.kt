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

/** A 9.x event type as streams record it: its name and 9.x revision. */
internal data class NineXEventType(val name: String, val revision: String) {
    override fun toString(): String = "$name@$revision"
}

/**
 * What the 9.x store holds of [aggregate], found by scanning it: how many [streams], the [events] of each type and the
 * [commands] of each name (the number of streams each produced), how many streams record no command name,
 * [streamEventTypes]: the number of streams by the set of event types each holds, which tells the streams a mapping
 * would leave empty, [refusedIds]: the number of streams of each instance whose id V10 refuses ([RefusedIds]),
 * [tenantless]: the number of streams of each 9.x aggregate id that record no tenant, which V10 refuses too,
 * [instancesByTenant]: the number of instances in each tenant, by their version-1 streams, [broken]: each
 * instance whose streams are not every version from 1 to their last, as a V10 log holds them, [unseenIds]: the number of
 * streams of each aggregate id that is no text, shown with its type, which the import's walk is not made for, [strayIn]:
 * the collection that holds these streams when it is not the aggregate's own, and [headers]: the number of streams that
 * record each header but 9.x's framework ones ([NineXHeaders.isFramework]).
 */
internal data class NineXInventory(
    val aggregate: NineXAggregate,
    val streams: Long,
    val events: Map<NineXEventType, Long>,
    val commands: Map<String, Long>,
    val streamsWithoutCommand: Long = 0,
    val streamEventTypes: Map<Set<NineXEventType>, Long> = emptyMap(),
    val refusedIds: Map<NineXAggregateId, Long> = emptyMap(),
    val tenantless: Map<String, Long> = emptyMap(),
    val instancesByTenant: Map<String, Long> = emptyMap(),
    val broken: Map<NineXAggregateId, NineXBreak> = emptyMap(),
    val unseenIds: Map<String, Long> = emptyMap(),
    val strayIn: String? = null,
    val headers: Map<String, Long> = emptyMap(),
)

/**
 * The problems and warnings of one mapped aggregate against what the 9.x store holds of it ([MappingCheck]): its
 * events, commands and streams, the events the map drops and the headers it does not keep, its instances V10 refuses,
 * and those that lack a version.
 */
internal class StoreCheck(private val plan: MigrationPlan) {
    fun storeProblems(
        aggregate: AggregatePlan,
        inventory: NineXInventory,
        problems: MutableList<String>,
        warnings: MutableList<String>,
    ) {
        val subject = aggregate.source
        inventory.events.forEach { (type, count) ->
            if (aggregate.eventOf(type.name, type.revision) == null) {
                problems += "$subject: the 9.x event $type ($count events) has no mapping"
            }
        }
        inventory.commands.forEach { (name, count) ->
            if (aggregate.commandTypeOf(name) == null) {
                problems += "$subject: the 9.x command $name ($count streams) has no mapping"
            }
        }
        // A stream whose every event is dropped cannot be imported: its version would be empty.
        inventory.streamEventTypes
            .filterKeys { types ->
                types.isNotEmpty() && types.all { aggregate.eventOf(it.name, it.revision)?.drop == true }
            }
            .forEach { (types, count) ->
                problems += "$subject: $count streams hold only the dropped events " +
                    "${types.map { it.toString() }.sorted()}, so their versions would be empty: map them with " +
                    "retire to a name in the aggregate's retiredEvents"
            }
        problems += instanceProblems(subject, inventory)
        if (inventory.streamsWithoutCommand > 0 && aggregate.commandTypeOf(null) == null) {
            problems += "$subject: ${inventory.streamsWithoutCommand} streams record no command and there is no " +
                "defaultCommand"
        }
        aggregate.mapping.events
            .filter { mapping ->
                inventory.events.keys.none { aggregate.eventOf(it.name, it.revision) == mapping }
            }
            .forEach { warnings += "$subject: no stream holds the 9.x event ${it.from}@${it.fromRevision ?: "*"}" }
        aggregate.mapping.commands.filter { it.from !in inventory.commands }
            .forEach { warnings += "$subject: no stream records the 9.x command ${it.from}" }
        warnings += listOfNotNull(dropWarning(aggregate, inventory), headerWarning(aggregate, inventory))
    }

    /**
     * The warning of the events of [aggregate] the map drops ([EventMapping.drop]), by type with the number of each the
     * store holds: beside a kept one the import leaves them out without a line. Null when it holds none.
     */
    private fun dropWarning(aggregate: AggregatePlan, inventory: NineXInventory): String? {
        val dropped = inventory.events.filterKeys { aggregate.eventOf(it.name, it.revision)?.drop == true }
            .ifEmpty { return null }
        val listed = dropped.map { (type, events) -> "$type ($events events)" }.sorted()
        return "${aggregate.source}: the import drops these 9.x events, as the map says: ${listed.joinToString(", ")}; " +
            "to keep one, map it to a V10 event, or with retire, before the import, since a stream the log holds is " +
            "not written again"
    }

    /** The warning of the headers of [aggregate]'s streams the import drops, as the map does not keep them; null when none. */
    private fun headerWarning(aggregate: AggregatePlan, inventory: NineXInventory): String? {
        val dropped = inventory.headers.filterKeys { it !in aggregate.headers }.ifEmpty { return null }
        val listed = dropped.toSortedMap().map { (key, streams) -> "${RefusedIds.quoted(key)} ($streams streams)" }
        return "${aggregate.source}: the import drops these headers of the 9.x streams, which the map does not keep: " +
            "${listed.joinToString(", ")}; to keep one, list it under the map's headers before the import, since a " +
            "stream the log holds is not written again"
    }

    /**
     * What [stray], streams in another aggregate's collection, comes to: a problem where the import walks that
     * collection, whose streams of a context it reads whatever aggregate they name; else, for an aggregate it imports, a
     * warning, since nothing reads them there, neither 9.x nor the import.
     */
    fun strayFindings(stray: NineXInventory, problems: MutableList<String>, warnings: MutableList<String>) {
        val suffix = MongoNineXEventSource.SUFFIX
        val held = "the 9.x collection ${stray.strayIn} holds ${stray.streams} streams of ${stray.aggregate}"
        val own = stray.aggregate.name + suffix
        if (plan.aggregates.keys.any { it.context == stray.aggregate.context && it.name + suffix == stray.strayIn }) {
            problems += "$held, which 9.x reads from $own alone and the import would read with the collection's own: " +
                "move them there, or remove them"
        } else if (stray.aggregate in plan.aggregates) {
            warnings += "$held, which 9.x and the import read from $own alone: they are not imported"
        }
    }

    /**
     * The problem of the keys of the `PrepareKey` [name] whose `ttlAt` is no date ([undated], each with the type it
     * has), which the import refuses: how many, and the first [MappingCheck.LISTED] by name. Null when there is none.
     */
    fun undatedProblem(name: String, undated: Map<String, String>): String? {
        if (undated.isEmpty()) {
            return null
        }
        val listed = undated.entries.take(MappingCheck.LISTED).joinToString(", ") { (key, type) ->
            "${NineXPreparedKey.shown(name, key)} ($type)"
        }
        val more = undated.size - MappingCheck.LISTED
        return "the 9.x PrepareKey $name holds ${undated.size} keys whose ttlAt is no date, so the import would stop " +
            "at them: ${NineXPreparedKey.MEND_TTL}: $listed" + if (more > 0) " and $more more" else ""
    }

    /**
     * The problems of [aggregate]'s instances V10 cannot take, which the map does not exclude: those whose id it
     * refuses, those whose streams record no tenant, and those that lack a version.
     */
    private fun instanceProblems(aggregate: NineXAggregate, inventory: NineXInventory): List<String> {
        val refused = inventory.refusedIds.filterKeys { !plan.excludes(aggregate, it.id) }
        val tenantless = inventory.tenantless.filterKeys { !plan.excludes(aggregate, it) }
        val broken = inventory.broken.filterKeys { !plan.excludes(aggregate, it.id) }
        return listOfNotNull(
            refused.takeIf { it.isNotEmpty() }?.let { refusedProblem(aggregate, it) },
            tenantless.takeIf { it.isNotEmpty() }?.let { tenantlessProblem(aggregate, it) },
            broken.takeIf { it.isNotEmpty() }?.let { brokenProblem(aggregate, it) },
            inventory.unseenIds.takeIf { it.isNotEmpty() }?.let { unseenProblem(aggregate, it) },
        )
    }

    /**
     * The problem of the instances of [aggregate] whose id V10 refuses, with the number of streams of each, which the
     * map does not exclude: each id by the name the map excludes it by, so a person can copy it.
     */
    private fun refusedProblem(aggregate: NineXAggregate, refused: Map<NineXAggregateId, Long>): String {
        val listed = refused.entries.groupBy { it.key.id }.toSortedMap().map { (id, instances) ->
            val tenants = RefusedIds.tenantsText(instances.map { it.key.tenantId })
            "${RefusedIds.quoted(RefusedIds.nameOf(id))} (${RefusedIds.reasonOf(id)}: " +
                "${instances.sumOf { it.value }} streams of the tenants $tenants)"
        }
        return "$aggregate: V10 refuses the aggregate ids of these ${refused.size} 9.x instances, so no command " +
            "could reach them and their streams cannot be imported; exclude each with {\"aggregate\": \"$aggregate\", \"stream\": <the id as listed>, " +
            "\"reason\": \"…\"}: ${listed.joinToString(", ")}"
    }

    /**
     * The problem of the 9.x aggregate ids of [aggregate] with streams that record no tenant, the number of streams of
     * each, which the map does not exclude: each by the name the map excludes it by.
     */
    private fun tenantlessProblem(aggregate: NineXAggregate, tenantless: Map<String, Long>): String {
        val listed = tenantless.toSortedMap().map { (id, streams) ->
            val name = RefusedIds.quoted(RefusedIds.nameOf(id))
            "$name ($streams streams)"
        }
        return "$aggregate: streams of these 9.x aggregate ids record no tenant, which V10 refuses, so they cannot be " +
            "imported; exclude each with {\"aggregate\": \"$aggregate\", \"stream\": <the id as listed>, " +
            "\"reason\": \"…\"}: ${listed.joinToString(", ")}"
    }

    /** The problem of the streams of [aggregate] whose aggregate id is no text: no entry of the map can name one. */
    private fun unseenProblem(aggregate: NineXAggregate, unseen: Map<String, Long>): String {
        val listed = unseen.toSortedMap().map { (id, streams) -> "${RefusedIds.shown(id)}: $streams streams" }
        return "$aggregate: these 9.x aggregate ids are no text, as 9.x writes every id, so the import would pass over " +
            "their streams or stop at them; correct them in the 9.x store: ${listed.joinToString(", ")}"
    }

    /**
     * The problem of the instances of [aggregate] whose streams are not every version from 1 to their last, which the
     * map does not exclude: the import appends them in order, so it would stop at the first out of its place. Each id by
     * the name the map excludes it by, with its streams, its tenant and where its history breaks ([NineXBreak]).
     */
    private fun brokenProblem(aggregate: NineXAggregate, broken: Map<NineXAggregateId, NineXBreak>): String {
        val listed = broken.entries.groupBy { it.key.id }.toSortedMap().map { (id, instances) ->
            val histories = instances.sortedBy { it.key.tenantId }.joinToString("; ") { (instance, at) ->
                "${at.streams} streams of the tenant ${RefusedIds.tenantsText(listOf(instance.tenantId))}: " +
                    "${RefusedIds.quoted(at.stream)} is at version ${RefusedIds.shown(at.found)}, " +
                    if (at.missing == null) "as another is" else "and none at ${at.missing}"
            }
            "${RefusedIds.quoted(RefusedIds.nameOf(id))} ($histories)"
        }
        return "$aggregate: the streams of these ${broken.size} 9.x instances are not every version from 1 to their " +
            "last, each a whole number and held once, as a V10 log holds them, so the import would stop at them; mend " +
            "the 9.x store (restore a missing stream, correct a wrong version, remove a stream that is there twice), " +
            "or exclude each with {\"aggregate\": \"$aggregate\", \"stream\": <the id as listed>, " +
            "\"reason\": \"…\"}: ${listed.joinToString(", ")}"
    }
}
