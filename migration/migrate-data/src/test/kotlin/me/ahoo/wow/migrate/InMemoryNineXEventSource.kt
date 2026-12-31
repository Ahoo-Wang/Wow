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

import java.util.concurrent.CopyOnWriteArrayList

/** A 9.x store in memory, ordered as the MongoDB store reads: ids by (id, tenant), commits by (createTime, id). */
internal class InMemoryNineXEventSource(streams: Collection<NineXStream> = emptyList()) : NineXEventSource {
    private val streams = CopyOnWriteArrayList(streams)

    override val store: String = "the in-memory store"

    fun add(stream: NineXStream) {
        streams += stream
    }

    /**
     * Every stream in the collection of the aggregates named [name], in the order added, whatever its context: those of
     * an instance that lacks its first versions too, which [aggregateIds] does not list.
     */
    fun collection(name: String): List<NineXStream> = streams.filter { it.aggregate.name == name }

    /**
     * The UUID of each event stream collection by its name, `uuid-<name>` unless set here; another stands for another
     * store, or a copy restored without its collections' UUIDs. One in [absent] does not exist.
     */
    val uuids: MutableMap<String, String> = mutableMapOf()

    /** The collections that do not exist, by name. */
    val absent: MutableSet<String> = mutableSetOf()

    override fun identity(aggregates: Collection<NineXAggregate>): Map<String, String?> =
        aggregates.map { "${it.name}_event_stream" }.associateWith { name ->
            if (name in absent) null else uuids[name] ?: "uuid-$name"
        }

    override fun inventory(): List<NineXInventory> = streams.groupBy { it.aggregate }.map { (aggregate, held) ->
        NineXInventory(
            aggregate = aggregate,
            streams = held.size.toLong(),
            events = held.flatMap { it.events }.groupingBy { NineXEventType(it.name, it.revision) }.eachCount()
                .mapValues { it.value.toLong() },
            commands = held.mapNotNull { it.commandName }.groupingBy { it }.eachCount().mapValues { it.value.toLong() },
            streamsWithoutCommand = held.count { it.commandName == null }.toLong(),
            streamEventTypes = held.groupingBy { stream -> stream.eventTypes() }.eachCount().mapValues { it.value.toLong() },
            refusedIds = held.filter { RefusedIds.reasonOf(it.aggregateId.id) != null }.groupingBy { it.aggregateId }
                .eachCount().mapValues { it.value.toLong() },
            tenantless = held.filter { it.aggregateId.tenantId.isBlank() }.groupingBy { it.aggregateId.id }.eachCount()
                .mapValues { it.value.toLong() },
            instancesByTenant = held.filter { it.version == 1 && it.aggregateId.tenantId.isNotBlank() }
                .groupingBy { it.aggregateId.tenantId }.eachCount().mapValues { it.value.toLong() },
            broken = held.filter { it.aggregateId.tenantId.isNotBlank() }.groupBy { it.aggregateId }
                .mapNotNull { (id, streams) -> breakOf(streams)?.let { id to it } }.toMap(),
            headers = held.flatMap { it.header.keys }.filterNot(NineXHeaders::isFramework).groupingBy { it }.eachCount()
                .mapValues { it.value.toLong() },
        )
    }

    private fun breakOf(streams: List<NineXStream>): NineXBreak? = NineXHistory().apply {
        streams.sortedBy { it.version }.forEach { add(it.id, it.version.toLong(), "${it.version}") }
    }.breakOf(streams.size.toLong())

    private fun NineXStream.eventTypes(): Set<NineXEventType> =
        events.map { NineXEventType(it.name, it.revision) }.toSet()

    override fun aggregateIds(aggregate: NineXAggregate, after: NineXAggregateId?, limit: Int): List<NineXAggregateId> =
        streams.filter { it.aggregate == aggregate && it.version == 1 }.map { it.aggregateId }.distinct().sorted()
            .filter { after == null || it > after }
            .take(limit)

    override fun streams(
        aggregate: NineXAggregate,
        id: NineXAggregateId,
        fromVersion: Int,
        limit: Int,
    ): List<NineXStream> = streams.filter { it.aggregate == aggregate && it.aggregateId == id && it.version >= fromVersion }
        .sortedBy { it.version }
        .take(limit)

    override fun tenantsOf(aggregate: NineXAggregate, id: String): List<String> =
        streams.filter { it.aggregate == aggregate && it.aggregateId.id == id && it.version == 1 }
            .map { it.aggregateId.tenantId }.distinct().sorted()

    override fun tenantsAt(
        aggregate: NineXAggregate,
        keys: Collection<NineXStreamKey>,
    ): Map<NineXStreamKey, Set<String>> = streams.filter { it.aggregate == aggregate }
        .groupBy({ NineXStreamKey(it.aggregateId.id, it.version) }, { it.aggregateId.tenantId })
        .filterKeys { it in keys }
        .mapValues { (_, tenants) -> tenants.toSet() }

    override fun countInstances(aggregate: NineXAggregate): Long =
        streams.filter { it.aggregate == aggregate && it.version == 1 }.map { it.aggregateId }.distinct().size.toLong()

    override fun ownersOtherThanIds(aggregate: NineXAggregate): Map<NineXInstanceOwner, Long> =
        streams.filter { it.aggregate == aggregate && it.ownerId != it.aggregateId.id }
            .groupingBy { NineXInstanceOwner(it.aggregateId, it.ownerId) }.eachCount().mapValues { it.value.toLong() }

    override fun instancesOwnedById(aggregate: NineXAggregate): Set<NineXAggregateId> =
        streams.filter { it.aggregate == aggregate && it.ownerId == it.aggregateId.id }
            .mapTo(HashSet()) { it.aggregateId }

    override fun instancesOutsideTenant(aggregate: NineXAggregate, tenant: String): Map<NineXAggregateId, Long> =
        streams.filter {
            it.aggregate == aggregate && it.aggregateId.tenantId != tenant && it.aggregateId.tenantId.isNotBlank()
        }.groupingBy { it.aggregateId }.eachCount().mapValues { it.value.toLong() }

    override fun committedSince(
        aggregate: NineXAggregate,
        from: Long,
        after: NineXPosition?,
        limit: Int,
        until: NineXPosition?,
        excluded: Set<String>,
    ): List<NineXStream> = held(aggregate, excluded).filter { it.createTime >= from }
        .filter { after == null || it.position > after }
        .filter { until == null || it.position <= until }
        .sortedWith(compareBy({ it.createTime }, { it.id }))
        .take(limit)

    override fun unplaced(aggregate: NineXAggregate, limit: Int, excluded: Set<String>): List<NineXStream> = emptyList()

    override fun changedSince(
        aggregate: NineXAggregate,
        from: Long,
        excluded: Set<String>,
    ): Map<NineXAggregateId, NineXChange> = held(aggregate, excluded).filter { it.createTime >= from }
        .groupBy { it.aggregateId }.mapValues { (_, held) ->
            val latest = LatestStream(held.maxBy { it.version })
            NineXChange(held.minOf { it.version }, held.size.toLong(), latest)
        }

    private fun held(aggregate: NineXAggregate, excluded: Set<String>): List<NineXStream> =
        streams.filter { it.aggregate == aggregate && it.aggregateId.id !in excluded }

    override fun lastCommitted(aggregate: NineXAggregate, excluded: Set<String>): NineXPosition? =
        held(aggregate, excluded).map { it.position }.maxWithOrNull(BY_COMMIT)

    private operator fun NineXPosition.compareTo(other: NineXPosition): Int = BY_COMMIT.compare(this, other)

    private companion object {
        val BY_COMMIT: Comparator<NineXPosition> = compareBy({ it.createTime }, { it.streamId })
    }
}
