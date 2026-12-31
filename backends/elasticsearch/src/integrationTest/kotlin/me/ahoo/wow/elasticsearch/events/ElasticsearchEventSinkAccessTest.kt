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

package me.ahoo.wow.elasticsearch.events

import co.elastic.clients.elasticsearch._types.SortOrder
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchAccessPresence
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/**
 * The access attributes of the events index: each document holds its record's with the version they are of, the
 * Sink stamps a change over the earlier documents, and a stamp writes none it would make older.
 */
class ElasticsearchEventSinkAccessTest {
    private val type = AggregateType(ElasticsearchFixture.newContext(), "stamped")
    private val ref = type.ref("tenant", "a-1")

    private fun sink() = ElasticsearchEventSinks.of(ElasticsearchFixture.store()).sinkOf(type.context, type.name)

    private fun access(region: String) = mapOf("owner" to "alice", "space" to null, "region" to region)

    private fun record(
        version: Int,
        access: Map<String, Any?>?,
        accessVersion: Int? = version,
        ref: AggregateRef = this.ref,
    ) = StateEventRecord(
        ref = ref,
        version = version,
        commandId = "c-${ref.id}-$version",
        requestId = "r-${ref.id}-$version",
        commandType = "${type.context}.${type.name}.Act",
        commitTime = version.toLong(),
        events = listOf(StateEventPayload("${type.context}.${type.name}.Acted", 1, WowJson.mapper.readTree("{}"))),
        access = access,
        accessVersion = accessVersion,
        appendId = "append-${ref.id}-$version",
    )

    /** The attributes of each document of [ref] and the version they are of, in version order. */
    private fun documents(ref: AggregateRef = this.ref): List<Pair<Map<String, Any?>?, Int?>> = runBlocking {
        val index = ElasticsearchFixture.names.events(type.context, type.name)
        ElasticsearchFixture.client.indices().refresh { it.index(index) }.await()
        val response = ElasticsearchFixture.client.search({ search ->
            search.index(index).size(MAX_HITS)
                .query { query ->
                    query.bool { bool ->
                        bool.filter { it.term { term -> term.field("tenant_id").value(ref.tenantId) } }
                            .filter { it.term { term -> term.field("aggregate_id").value(ref.id) } }
                    }
                }
                .sort { it.field { field -> field.field("version").order(SortOrder.Asc) } }
        }, ObjectNode::class.java).await()
        response.hits().hits().map { hit ->
            val source = checkNotNull(hit.source())
            AccessValues.of(source.get("access")) to source.get("access_version")?.intValue()
        }
    }

    /**
     * The attributes each document of [ref] holds as present ([ElasticsearchAccessPresence]), or under [field] as
     * declared, in version order.
     */
    private fun presence(
        ref: AggregateRef = this.ref,
        field: String = ElasticsearchAccessPresence.FIELD,
    ): List<Set<String>?> = runBlocking {
        val index = ElasticsearchFixture.names.events(type.context, type.name)
        ElasticsearchFixture.client.indices().refresh { it.index(index) }.await()
        val response = ElasticsearchFixture.client.search({ search ->
            search.index(index).size(MAX_HITS)
                .query { query -> query.term { term -> term.field("aggregate_id").value(ref.id) } }
                .sort { it.field { field -> field.field("version").order(SortOrder.Asc) } }
        }, ObjectNode::class.java).await()
        response.hits().hits().map { hit ->
            val node = checkNotNull(hit.source()).get(field)
            if (node?.isArray == true) {
                node.mapTo(LinkedHashSet<String>()) { it.stringValue() }
            } else {
                node?.properties()?.mapTo(LinkedHashSet<String>()) { it.key }
            }
        }
    }

    @Test
    fun `each write of the attributes records which are present, an empty one among them`(): Unit = runBlocking {
        val sink = sink()
        val shared = mapOf("owner" to "alice", "space" to null, "sharedWith" to listOf("bob"))
        val unshared = mapOf("owner" to "alice", "space" to null, "sharedWith" to emptyList<String>())
        sink.write(listOf(record(1, null, null), record(2, null, null)))
        presence().assert().containsExactly(null, null)
        declared().assert().containsExactly(null, null)
        // The wow.access follower's stamp of a change.
        sink.stamp(AccessStamp(ref, shared, asOf = 2, epoch = 1, from = 1, until = 3)).assert().isEqualTo(2)
        presence().assert().containsExactly(setOf("owner", "sharedWith"), setOf("owner", "sharedWith"))
        declared().assert().containsExactly(DECLARED, DECLARED)
        // The walk's page of stamps: the set is empty now, and still present.
        val unsharedStamp = AccessStamp(ref, unshared, asOf = 3, epoch = 1, from = 1, until = 3)
        sink.stampAll(listOf(unsharedStamp)).assert().isEqualTo(2)
        presence().assert().containsExactly(setOf("owner", "sharedWith"), setOf("owner", "sharedWith"))
        declared().assert().containsExactly(DECLARED, DECLARED)
        // A stream the Sink writes with its attributes.
        sink.write(listOf(record(3, unshared)))
        presence().last().assert().isEqualTo(setOf("owner", "sharedWith"))
        declared().last().assert().isEqualTo(DECLARED)
    }

    /**
     * #7425: the declared attributes each document of [ref] holds as null, in version order: what tells a policy's
     * `is null` an attribute stamped null from one declared after the document was stamped.
     */
    private fun declared(ref: AggregateRef = this.ref) = presence(ref, ElasticsearchAccessPresence.NULL_FIELD)

    @Test
    fun `a stamp of a model that declared an attribute since replaces the attributes declared`(): Unit =
        runBlocking {
            val sink = sink()
            val before = mapOf("owner" to "alice", "space" to null, "dept" to "eng")
            sink.write(listOf(record(1, before), record(2, null, null)))
            // The built-ins are not named, nor an attribute with a value.
            declared().first().assert().isEqualTo(emptySet<String>())
            val since = before + ("region" to null)
            sink.stamp(AccessStamp(ref, since, asOf = 2, epoch = 1, from = 1, until = 3)).assert().isEqualTo(2)
            declared().assert().containsExactly(setOf("region"), setOf("region"))
        }

    @Test
    fun `a document written before the declared marker gains it from a new generation of the sink`(): Unit =
        runBlocking {
            val stamped = record(1, mapOf("owner" to "alice", "space" to null, "region" to null))
            sink().write(listOf(stamped))
            // As an earlier version wrote it: no declared nulls marker.
            val index = ElasticsearchFixture.names.events(type.context, type.name)
            val forget = "ctx._source.remove('${ElasticsearchAccessPresence.NULL_FIELD}')"
            ElasticsearchFixture.client.updateByQuery { request ->
                request.index(index).refresh(true).script { script -> script.source { it.scriptString(forget) } }
            }.await().updated().assert().isEqualTo(1L)
            declared().assert().containsExactly(null)
            // A new generation of the sink: its index deleted, then filled again from the log.
            ElasticsearchFixture.client.indices().delete { it.index(ElasticsearchIndices.concreteOf(index)) }.await()
            sink().write(listOf(stamped))
            declared().assert().containsExactly(setOf("region"))
        }

    @Test
    fun `a record that changed the attributes stamps the earlier documents, and no older stamp writes over it`(): Unit =
        runBlocking {
            val sink = sink()
            sink.write(listOf(record(1, access("east")), record(2, access("east")), record(3, access("west"))))
            documents().assert().containsExactly(access("west") to 3, access("west") to 3, access("west") to 3)
            // Nothing changed.
            sink.write(listOf(record(4, access("west"))))
            documents().map { it.second }.assert().containsExactly(3, 3, 3, 4)
            // A replay of an older change writes nothing, an empty range neither; another type's aggregate is not this Sink's.
            sink.stamp(AccessStamp(ref, access("east"), asOf = 2, epoch = 0, from = 1, until = 3)).assert().isEqualTo(0)
            sink.stamp(AccessStamp(ref, access("east"), asOf = 9, epoch = 0, from = 3, until = 3)).assert().isEqualTo(0)
            assertThrows<IllegalArgumentException> {
                sink.stamp(
                    AccessStamp(AggregateType(type.context, "other").ref("tenant", "x"), access("east"), 9, 0, 1, 2),
                )
            }
            documents().first().assert().isEqualTo(access("west") to 3)
            // A stamp as of the same version writes other attributes again: a new model's.
            val northStamp = AccessStamp(ref, access("north"), asOf = 4, epoch = 0, from = 1, until = 4)
            sink.stamp(northStamp).assert().isEqualTo(3)
            documents().assert().containsExactly(
                access("north") to 4,
                access("north") to 4,
                access("north") to 4,
                access("west") to 4,
            )
        }

    @Test
    fun `a walk's page of stamps writes each document its own aggregate's stamp under its guard`(): Unit =
        runBlocking {
            val sink = sink()
            val other = type.ref("tenant", "a-2")
            sink.write((1..3).map { record(it, null, null) } + (1..2).map { record(it, null, null, other) })
            // A later stamp of a-2's first document stays.
            val westStamp = AccessStamp(other, access("west"), asOf = 9, epoch = 0, from = 1, until = 2)
            sink.stamp(westStamp).assert().isEqualTo(1)
            sink.stampAll(
                listOf(
                    AccessStamp(ref, access("east"), asOf = 3, epoch = 0, from = 1, until = 3),
                    AccessStamp(ref, access("east"), asOf = 3, epoch = 0, from = 3, until = 4),
                    AccessStamp(other, access("north"), asOf = 2, epoch = 0, from = 1, until = 3),
                ),
            ).assert().isEqualTo(4)
            documents().assert().containsExactly(access("east") to 3, access("east") to 3, access("east") to 3)
            documents(other).assert().containsExactly(access("west") to 9, access("north") to 2)
            // Stamps of one aggregate of different versions are written one at a time: the later one stays.
            sink.stampAll(
                listOf(
                    AccessStamp(ref, access("west"), asOf = 5, epoch = 0, from = 1, until = 2),
                    AccessStamp(ref, access("north"), asOf = 4, epoch = 0, from = 2, until = 4),
                ),
            ).assert().isEqualTo(3)
            documents().assert().containsExactly(access("west") to 5, access("north") to 4, access("north") to 4)
            sink.stampAll(emptyList()).assert().isEqualTo(0)
        }

    @Test
    fun `a stream read between two chunks of the log's stamp keeps the documents of the later version`(): Unit =
        runBlocking {
            val sink = sink()
            // The commit at 6 changed the attributes to west; the log stamps them over 1 to 5 in chunks of two. The
            // Sink reads 1 and 2 after the first chunk, as of 6, and 3 before the second, as of its own version.
            sink.write(
                listOf(record(1, access("west"), accessVersion = 6), record(2, access("west"), accessVersion = 6))
            )
            sink.write(listOf(record(3, access("east"))))
            // East differs from 2's west, so the Sink stamps it over 1 and 2 as of 3: their stamp is of 6, later.
            documents().assert().containsExactly(access("west") to 6, access("west") to 6, access("east") to 3)
            // The rest read after the stamp, and the commit at 6 itself.
            sink.write((4..6).map { record(it, access("west"), accessVersion = 6) })
            documents().assert().containsExactly(*Array(6) { access("west") to 6 })
        }

    @Test
    fun `a record read again gives every document the attributes of the later version, its own among them`(): Unit =
        runBlocking {
            sink().write((1..4).map { record(it, access("east")) })
            sink().write(listOf(record(5, access("west"))))
            documents().assert().containsExactly(*Array(5) { access("west") to 5 })
            // The commit at 6 changed the attributes, the log is stamped, and another node reads 5 again, then 6.
            sink().write(listOf(record(5, access("north"), accessVersion = 6), record(6, access("north"))))
            documents().assert().containsExactly(*Array(6) { access("north") to 6 })
        }

    @Test
    fun `a record takes the later version's attributes its document holds, and stamps them over those before it`(): Unit =
        runBlocking {
            // Another node's Sink read 3 once the log was stamped as of 5, and wrote it before 1 and 2 were.
            sink().write(listOf(record(3, access("west"), accessVersion = 5)))
            val sink = sink()
            sink.write((1..2).map { record(it, access("east")) })
            documents().assert().containsExactly(access("east") to 1, access("east") to 2, access("west") to 5)
            sink.write(listOf(record(3, access("east"))))
            documents().assert().containsExactly(*Array(3) { access("west") to 5 })
        }

    @Test
    fun `a change stamps every document also when a walk stamped the last of them before`(): Unit = runBlocking {
        val sink = sink()
        sink.write(listOf(record(1, access("east"))))
        // The walk stamps the log and the index as of 5, two streams at a time, 2 to 4 written in between.
        sink.stamp(AccessStamp(ref, access("west"), asOf = 5, epoch = 1, from = 1, until = 3)).assert().isEqualTo(1)
        sink.write((2..4).map { record(it, access("east")) })
        sink.stamp(AccessStamp(ref, access("west"), asOf = 5, epoch = 1, from = 3, until = 5)).assert().isEqualTo(2)
        sink().write(listOf(record(5, access("west"))))
        documents().assert().containsExactly(*Array(5) { access("west") to 5 })
    }

    @Test
    fun `a stamp cut short is written whole by a record of a later version with the attributes from before it`(): Unit =
        runBlocking {
            val sink = sink()
            sink.write((1..4).map { record(it, access("east")) })
            // The part of the stamp of 5 that was written, over 1 to 3.
            sink.stamp(AccessStamp(ref, access("west"), asOf = 5, epoch = 0, from = 1, until = 4)).assert().isEqualTo(3)
            sink().write(listOf(record(5, access("east"), accessVersion = 6)))
            documents().assert().containsExactly(*Array(5) { access("east") to 6 })
        }

    @Test
    fun `of two stamps of one version, the later claim's stays and equal-content higher epoch advances`(): Unit =
        runBlocking {
            val sink = sink()
            sink.write((1..3).map { record(it, access("east")) })
            sink.stamp(AccessStamp(ref, access("west"), asOf = 3, epoch = 2, from = 1, until = 4)).assert().isEqualTo(3)
            sink.stamp(AccessStamp(ref, access("east"), asOf = 3, epoch = 1, from = 1, until = 4)).assert().isEqualTo(0)
            documents().assert().containsExactly(*Array(3) { access("west") to 3 })
            // Equal-content stamp at higher epoch advances access_as_of_epoch.
            sink.stamp(AccessStamp(ref, access("west"), asOf = 3, epoch = 3, from = 1, until = 4)).assert().isEqualTo(3)
            // Exact equal (asOf, epoch) with unchanged content skips.
            sink.stamp(AccessStamp(ref, access("west"), asOf = 3, epoch = 3, from = 1, until = 4)).assert().isEqualTo(0)
            val index = ElasticsearchFixture.names.events(type.context, type.name)
            ElasticsearchFixture.client.indices().refresh { it.index(index) }.await()
            val epochs = ElasticsearchFixture.client.search({ search ->
                search.index(index).size(MAX_HITS)
                    .query { query -> query.term { term -> term.field("aggregate_id").value(ref.id) } }
                    .sort { it.field { field -> field.field("version").order(SortOrder.Asc) } }
            }, ObjectNode::class.java).await().hits().hits()
                .map { checkNotNull(it.source()).path("access_as_of_epoch").intValue() }
            epochs.assert().containsExactly(3, 3, 3)
            // Higher version with lower epoch advances lexicographically: (4, 1) replaces (3, 3).
            val advanced = AccessStamp(ref, access("north"), asOf = 4, epoch = 1, from = 1, until = 4)
            sink.stamp(advanced).assert().isEqualTo(3)
            documents().assert().containsExactly(*Array(3) { access("north") to 4 })
        }

    @Test
    fun `the stream before a record the Sink has not seen is read from its document, one without attributes too`(): Unit =
        runBlocking {
            sink().write(listOf(record(1, access("east"))))
            // Another node's Sink, after a restart: it knows nothing of the aggregate.
            sink().write(listOf(record(2, access("west"))))
            documents().assert().containsExactly(access("west") to 2, access("west") to 2)
            // A document of an earlier version holds none.
            val other = type.ref("tenant", "a-2")
            sink().write(listOf(record(1, null, ref = other)))
            documents(other).assert().containsExactly(null to null)
            sink().write(listOf(record(2, access("south"), ref = other)))
            documents(other).assert().containsExactly(access("south") to 2, access("south") to 2)
        }

    private companion object {
        const val MAX_HITS = 100
        val DECLARED = emptySet<String>()
    }
}
