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

/**
 * The 9.x store of [source] written in memory, keyed as 9.x keys streams: by instance id and version, in the collection
 * of the aggregate's name, which the aggregates of that name in every context share.
 */
internal class InMemoryNineXEventTarget(private val source: InMemoryNineXEventSource) : NineXEventTarget {
    /** The streams written, in order. */
    val written = mutableListOf<NineXStream>()

    /** Runs at each [count], as a test watches the thread it runs on. */
    var counting: () -> Unit = {}

    /** Runs at each [revisionsOf], as a test watches the thread it runs on. */
    var revising: () -> Unit = {}

    private fun held(aggregate: NineXAggregate): List<NineXStream> =
        source.inventory().firstOrNull { it.aggregate == aggregate }?.let { _ ->
            source.aggregateIds(
                aggregate,
                null,
                Int.MAX_VALUE
            ).flatMap { source.streams(aggregate, it, 1, Int.MAX_VALUE) }
        }.orEmpty()

    /** The streams of the collection [aggregate]'s are in: those of every context's aggregate of its name. */
    private fun collectionOf(aggregate: NineXAggregate): List<NineXStream> =
        source.inventory().map { it.aggregate }.filter { it.name == aggregate.name }.flatMap(::held)

    private fun keyOf(stream: NineXStream) = NineXStreamKey(stream.aggregateId.id, stream.version)

    override fun stored(
        aggregate: NineXAggregate,
        keys: Collection<NineXStreamKey>,
    ): Map<NineXStreamKey, NineXStoredStream> = collectionOf(aggregate)
        .associateBy(::keyOf)
        .filterKeys { it in keys }
        .mapValues { (_, stream) ->
            NineXStoredStream(stream.aggregateId.tenantId, stream.commandId, stream.aggregate.context)
        }

    /** Writes each of [streams] whose key is free, one after another: of two of one key, the first alone. */
    override fun insert(aggregate: NineXAggregate, streams: List<NineXStream>): Set<NineXStreamKey> {
        val taken = collectionOf(aggregate).mapTo(HashSet(), ::keyOf)
        val (fresh, duplicates) = streams.partition { taken.add(keyOf(it)) }
        fresh.forEach {
            source.add(it)
            written += it
        }
        return duplicates.map(::keyOf).toSet()
    }

    override fun revisionsOf(aggregate: NineXAggregate, name: String): List<String> {
        revising()
        return held(aggregate).flatMap { it.events }.filter { it.name == name }.map { it.revision }.distinct()
    }

    override fun count(aggregate: NineXAggregate, excluded: Set<String>): Long {
        counting()
        return held(aggregate).count { it.aggregateId.id !in excluded }.toLong()
    }
}
