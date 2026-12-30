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

package me.ahoo.wow.elasticsearch

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch.cluster.ElasticsearchClusterAsyncClient
import co.elastic.clients.elasticsearch.cluster.HealthRequest
import co.elastic.clients.elasticsearch.cluster.HealthResponse
import co.elastic.clients.elasticsearch.cluster.health.IndexHealthStats
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetIndexRequest
import co.elastic.clients.elasticsearch.indices.GetIndexResponse
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.elasticsearch.indices.IndexState
import co.elastic.clients.elasticsearch.indices.PutMappingRequest
import co.elastic.clients.elasticsearch.indices.PutMappingResponse
import co.elastic.clients.elasticsearch.indices.get_mapping.IndexMappingRecord
import co.elastic.clients.json.jackson.JacksonJsonpMapper
import co.elastic.clients.util.ObjectBuilder
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.elasticsearch.ElasticsearchIndices.Ensured
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.StringReader
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * What [ElasticsearchIndices.inspect] answers of each state of an events index, by ddl (#10436): refused where
 * [ElasticsearchIndices.ensure] refuses it, and read only. The client is a strict mock that answers the two reads alone,
 * so a request that creates, maps or waits fails the test that sends it. The last tests hold [ElasticsearchIndices.ensure]
 * to what it alone does of an index that exists: it adds the properties the layout gained.
 */
class ElasticsearchIndicesInspectTest {
    @Test
    fun `a missing index should be what the ddl makes of it`(): Unit = runBlocking {
        inspect(missing(), Ddl.AUTO).assert().isEqualTo(Ensured.MISSING)
        inspect(missing(), Ddl.NONE).assert().isEqualTo(Ensured.MISSING)
        refusal(missing(), Ddl.VALIDATE).assert().isEqualTo(ElasticsearchIndices.missingAlias(INDEX))
    }

    @Test
    fun `a missing index its owner's record knows should be removed, under none not asked`(): Unit = runBlocking {
        inspect(missing(), Ddl.AUTO) { true }.assert().isEqualTo(Ensured.REMOVED)
        inspect(missing(), Ddl.VALIDATE) { true }.assert().isEqualTo(Ensured.REMOVED)
        inspect(missing(), Ddl.NONE) { error("not asked") }.assert().isEqualTo(Ensured.MISSING)
    }

    @Test
    fun `an index deleted between the two reads should be a missing one`(): Unit = runBlocking {
        val vanished = existing(mapping = null)
        inspect(vanished, Ddl.AUTO).assert().isEqualTo(Ensured.MISSING)
        inspect(vanished, Ddl.VALIDATE) { true }.assert().isEqualTo(Ensured.REMOVED)
        refusal(vanished, Ddl.VALIDATE).assert().isEqualTo(ElasticsearchIndices.missingAlias(INDEX))
        // One with a name of its own leaves nothing under the pair's name either.
        inspect(existing(mapping = null, concrete = "$INDEX--rebuilt"), Ddl.AUTO).assert().isEqualTo(Ensured.MISSING)
    }

    @ParameterizedTest
    @EnumSource(Ddl::class, names = ["AUTO", "VALIDATE"])
    fun `the pair's index without its alias should be refused, or removed as its owner's record says (#11672)`(
        ddl: Ddl,
    ): Unit = runBlocking {
        val message = refusal(detached(), ddl)
        message.assert().isEqualTo(ElasticsearchIndices.detachedIndex(INDEX))
            .contains("[$INDEX--1] exists without its write alias [$INDEX]", "Inspect [$INDEX--1], delete it")
            .contains("rebuild it from the log by raising its generation", "restart with ddl: auto")
        inspect(detached(), ddl) { true }.assert().isEqualTo(Ensured.REMOVED)
    }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `the index as declared should be present, its owner's record not asked`(ddl: Ddl): Unit = runBlocking {
        val indices = existing()
        inspect(indices, ddl) { error("not asked") }.assert().isEqualTo(Ensured.PRESENT)
        verify(exactly = 1) { indices.getMapping(any<GetMappingRequest>()) }
        if (ddl.checks) verify(exactly = 1) { indices.get(any<GetIndex>()) }
        confirmVerified(indices)
    }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a body property mapped by the first commit should not differ (#10644)`(ddl: Ddl): Unit = runBlocking {
        val body = """"body": { "type": "object", "dynamic": false"""
        val mapped = changed(body, """$body, "properties": { "amount": { "type": "keyword" } }""")
        inspect(existing(mapped), ddl).assert().isEqualTo(Ensured.PRESENT)
    }

    @ParameterizedTest
    @EnumSource(Ddl::class, names = ["AUTO", "VALIDATE"])
    fun `another mapping, another setting and another name should be refused where shapes are checked`(
        ddl: Ddl,
    ): Unit = runBlocking {
        refusal(existing(OTHER_MAPPING), ddl).assert()
            .contains("[$INDEX]")
            .contains("properties.tenant_id.type is \"text\", where this version maps \"keyword\"")
            .contains("delete [$INDEX--1]")
            .contains("rebuild it from the log by raising its generation")
        refusal(existing(settings = OTHER_SETTINGS), ddl).assert()
            .contains("[$INDEX]").contains("settings other than this version").contains("sink.generation")
        refusal(named(mapOf(INDEX to IndexState.of { it })), ddl).assert()
            .isEqualTo(ElasticsearchIndices.concreteIndex(INDEX))
        refusal(named(mapOf("$INDEX--1" to aliased(true), "$INDEX--2" to aliased(false))), ddl).assert()
            .contains("[$INDEX] points at 2 indices, [$INDEX--1, $INDEX--2]")
        refusal(named(mapOf("$INDEX--1" to aliased(false))), ddl).assert()
            .contains("[$INDEX] is not the write alias of [$INDEX--1]")
    }

    @Test
    fun `an alias of an index with a name of its own should name that index as the one to delete`(): Unit = runBlocking {
        val later = changed("\"wow_format\": 1", "\"wow_format\": 2")
        val own = "$INDEX--rebuilt"
        listOf(
            existing(later, concrete = own),
            existing(OTHER_MAPPING, concrete = own),
            existing(settings = OTHER_SETTINGS, concrete = own),
        ).forEach { refusal(it, Ddl.AUTO).assert().contains("delete [$own]").doesNotContain("$INDEX--1") }
        refusal(existing(later, concrete = own), Ddl.NONE).assert().contains("delete [$own]")
    }

    @Test
    fun `under none only the layout should be checked`(): Unit = runBlocking {
        inspect(existing(OTHER_MAPPING, OTHER_SETTINGS), Ddl.NONE).assert().isEqualTo(Ensured.PRESENT)
    }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `another layout should be refused under every ddl, the index to delete named once`(ddl: Ddl): Unit =
        runBlocking {
            val later = changed("\"wow_format\": 1", "\"wow_format\": 2")
            refusal(existing(later), ddl).assert()
                .contains("The Elasticsearch index [$INDEX] records the layout events/2; this version reads events/1")
                .contains("delete [$INDEX--1]")
                .doesNotContain("--1--1")
        }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `an index of another kind, or of none recorded, should be refused under every ddl`(ddl: Ddl): Unit =
        runBlocking {
            refusal(existing(changed("\"wow_index\": \"events\"", "\"wow_index\": \"snapshot\"")), ddl).assert()
                .contains("records the layout snapshot/1; this version reads events/1")
            refusal(existing(changed("\"wow_index\": \"events\", \"wow_format\": 1", "")), ddl).assert()
                .contains("records the layout null/null; this version reads events/1")
        }

    @Test
    fun `an index without a property its layout gained should start under auto and be refused under validate`(): Unit =
        runBlocking {
            inspect(existing(), Ddl.AUTO, GAINED_KEYWORD).assert().isEqualTo(Ensured.PRESENT)
            refusal(existing(), Ddl.VALIDATE, GAINED_KEYWORD).assert()
                .contains("[$INDEX--1] lacks [$GAINED]")
                .contains("PUT /$INDEX--1/_mapping { \"properties\": { \"$GAINED\": { \"type\": \"keyword\" } } }")
            inspect(existing(), Ddl.NONE, GAINED_KEYWORD).assert().isEqualTo(Ensured.PRESENT)
        }

    @Test
    fun `a property to be added should not hide what else differs`(): Unit = runBlocking {
        refusal(existing(OTHER_MAPPING), Ddl.AUTO, GAINED_KEYWORD).assert()
            .contains("properties.tenant_id.type is \"text\"")
            .doesNotContain(GAINED)
    }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `an answer that says nothing of the index should be thrown, not taken for a refusal`(ddl: Ddl) {
        mapOf(
            FORBIDDEN to ElasticsearchException::class.java,
            UNAVAILABLE to StorageUnavailableException::class.java,
        ).forEach { (status, thrown) ->
            val failure = answer(status, "refused")
            val indices = mockk<ElasticsearchIndicesAsyncClient> {
                every { get(any<GetIndex>()) } returns CompletableFuture.failedFuture(failure)
                every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.failedFuture(failure)
            }
            assertThrows(thrown) { runBlocking { inspect(indices, ddl) } }
        }
    }

    @Test
    fun `ensure under auto should add a property its layout gained once, to an index that lacks it`(): Unit =
        runBlocking {
            val indices = remapped(ElasticsearchEventIndex.DEFINITION, GAINED_KEYWORD, GAINED_KEYWORD)
            repeat(2) { ensure(indices, Ddl.AUTO).assert().isEqualTo(Ensured.PRESENT) }
            verify(exactly = 1) { indices.putMapping(any<PutMappingRequest>()) }
            verify {
                indices.putMapping(
                    match<PutMappingRequest> { it.index() == listOf("$INDEX--1") && it.properties().keys == setOf(GAINED) },
                )
            }
        }

    @Test
    fun `ensure should check the mapping as the cluster has it once the property is added`(): Unit = runBlocking {
        assertThrows<ElasticsearchIndexRefusedException> {
            ensure(remapped(ElasticsearchEventIndex.DEFINITION, GAINED_TEXT), Ddl.AUTO)
        }.message.assert().contains("properties.$GAINED.type is \"text\", where this version maps \"keyword\"")
    }

    @Test
    fun `ensure should refuse an index deleted before its mapping is read, or once a property is added`(): Unit =
        runBlocking {
            listOf(remapped(null), remapped(ElasticsearchEventIndex.DEFINITION, null)).forEach { indices ->
                assertThrows<ElasticsearchIndexRefusedException> { ensure(indices, Ddl.AUTO) }
                    .message.assert().isEqualTo(ElasticsearchIndices.missingAlias(INDEX))
            }
        }

    @Test
    fun `ensure under validate should refuse an index without the property, as inspect does, and add nothing`(): Unit =
        runBlocking {
            val indices = existing()
            assertThrows<ElasticsearchIndexRefusedException> { ensure(indices, Ddl.VALIDATE) }
                .message.assert().isEqualTo(refusal(existing(), Ddl.VALIDATE, GAINED_KEYWORD))
            verify(exactly = 0) { indices.putMapping(any<PutMappingRequest>()) }
        }

    @Test
    fun `ensure under validate should refuse a missing pair, and fail when its index cannot be read (#11672)`(): Unit =
        runBlocking {
            assertThrows<ElasticsearchIndexRefusedException> { ensure(missing(), Ddl.VALIDATE) }
                .message.assert().isEqualTo(ElasticsearchIndices.missingAlias(INDEX))

            val forbidden = answer(FORBIDDEN, "security_exception")
            val unread = mockk<ElasticsearchIndicesAsyncClient> {
                every { get(any<GetIndex>()) } returnsMany
                    listOf(notFound(), forbidden).map { CompletableFuture.failedFuture(it) }
            }
            assertThrows<ElasticsearchException> { ensure(unread, Ddl.VALIDATE) }.assert().isSameAs(forbidden)
        }

    /** The pair whose index has each of [mappings] in turn, one a read, null once it is gone; a mapping may be added. */
    private fun remapped(vararg mappings: String?): ElasticsearchIndicesAsyncClient =
        existing().also { indices ->
            every { indices.getMapping(any<GetMappingRequest>()) } returnsMany mappings.map { mappingAnswer(it) }
            every { indices.putMapping(any<PutMappingRequest>()) } returns
                CompletableFuture.completedFuture(PutMappingResponse.of { it.acknowledged(true) })
        }

    /** [ElasticsearchIndices.ensure] of a version whose layout gained [GAINED], over a cluster with active shards. */
    private suspend fun ensure(indices: ElasticsearchIndicesAsyncClient, ddl: Ddl): Ensured {
        val active = mockk<IndexHealthStats> {
            every { numberOfShards() } returns 1
            every { activePrimaryShards() } returns 1
        }
        val health = mockk<HealthResponse> { every { indices() } returns mapOf("$INDEX--1" to active) }
        val cluster = mockk<ElasticsearchClusterAsyncClient> {
            every {
                health(any<Function<HealthRequest.Builder, ObjectBuilder<HealthRequest>>>())
            } returns CompletableFuture.completedFuture(health)
        }
        val client = mockk<ElasticsearchAsyncClient> {
            every { indices() } returns indices
            every { cluster() } returns cluster
        }
        return ElasticsearchIndices(client, ADDED)
            .ensure(INDEX, ElasticsearchEventIndex.KIND, ElasticsearchEventIndex.FORMAT, GAINED_KEYWORD, ddl)
    }

    private suspend fun inspect(
        indices: ElasticsearchIndicesAsyncClient,
        ddl: Ddl,
        definition: String = ElasticsearchEventIndex.DEFINITION,
        removed: suspend () -> Boolean = { false },
    ): Ensured {
        val client = mockk<ElasticsearchAsyncClient> { every { indices() } returns indices }
        return ElasticsearchIndices(client, if (GAINED in definition) ADDED else emptyMap())
            .inspect(INDEX, ElasticsearchEventIndex.KIND, ElasticsearchEventIndex.FORMAT, definition, ddl, removed)
    }

    private fun refusal(
        indices: ElasticsearchIndicesAsyncClient,
        ddl: Ddl,
        definition: String = ElasticsearchEventIndex.DEFINITION,
    ): String = assertThrows<ElasticsearchIndexRefusedException> {
        runBlocking { inspect(indices, ddl, definition) }
    }.message!!

    private fun missing(): ElasticsearchIndicesAsyncClient = mockk {
        every { get(any<GetIndex>()) } returns CompletableFuture.failedFuture(notFound())
        every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.failedFuture(notFound())
    }

    /** The index of the pair, which stands without its alias: the alias names nothing. */
    private fun detached(): ElasticsearchIndicesAsyncClient = mockk {
        every { get(any<GetIndex>()) } answers {
            val name = firstArg<GetIndex>().apply(GetIndexRequest.Builder()).build().index().single()
            if (name == "$INDEX--1") {
                val states = mapOf(name to IndexState.of { it })
                CompletableFuture.completedFuture(GetIndexResponse.of { it.indices(states) })
            } else {
                CompletableFuture.failedFuture(notFound())
            }
        }
    }

    /** The pair whose index has the mapping and the settings of the two definitions; gone since, with no [mapping]. */
    private fun existing(
        mapping: String? = ElasticsearchEventIndex.DEFINITION,
        settings: String = ElasticsearchEventIndex.DEFINITION,
        concrete: String = "$INDEX--1",
    ): ElasticsearchIndicesAsyncClient =
        named(mapOf(concrete to aliased(true, settings))).also { indices ->
            every { indices.getMapping(any<GetMappingRequest>()) } returns mappingAnswer(mapping, concrete)
        }

    /** The answer of the mapping [concrete] has, not found without one. */
    private fun mappingAnswer(
        mapping: String?,
        concrete: String = "$INDEX--1",
    ): CompletableFuture<GetMappingResponse> = if (mapping == null) {
        CompletableFuture.failedFuture(notFound())
    } else {
        CompletableFuture.completedFuture(
            GetMappingResponse.of { answer ->
                answer.mappings(concrete, IndexMappingRecord.of { it.mappings(read(mapping).mappings()!!) })
            },
        )
    }

    /** The alias [INDEX] as the cluster answers it: [states] by concrete index. */
    private fun named(states: Map<String, IndexState>): ElasticsearchIndicesAsyncClient = mockk {
        every { get(any<GetIndex>()) } returns
            CompletableFuture.completedFuture(GetIndexResponse.of { it.indices(states) })
    }

    private fun aliased(write: Boolean, settings: String = ElasticsearchEventIndex.DEFINITION): IndexState =
        IndexState.of { state ->
            state.aliases(INDEX) { it.isWriteIndex(write) }.settings(read(settings).settings())
        }

    /** Read as the client reads an answer: with a mapper that knows the types of `_meta`'s values. */
    private fun read(definition: String): CreateIndexRequest {
        val mapper = JacksonJsonpMapper()
        val parser = mapper.jsonProvider().createParser(StringReader(definition))
        return CreateIndexRequest.of { it.withJson(parser, mapper).index("$INDEX--1") }
    }

    private fun notFound(): ElasticsearchException = answer(NOT_FOUND, "index_not_found_exception")

    private fun answer(status: Int, type: String): ElasticsearchException = ElasticsearchException(
        "indices.get",
        ErrorResponse.of { it.status(status).error { error -> error.type(type).reason(type) } },
    )

    private companion object {
        const val INDEX = "p_events__shop__order"
        const val GAINED = "gained_in_a_minor"
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val UNAVAILABLE = 503
        val ADDED = mapOf(ElasticsearchEventIndex.KIND to mapOf(GAINED to "{ \"type\": \"keyword\" }"))
        const val PROPERTIES = "\"properties\": {"
        val OTHER_MAPPING =
            changed("\"tenant_id\": { \"type\": \"keyword\" },", "\"tenant_id\": { \"type\": \"text\" },")
        val GAINED_KEYWORD = changed(PROPERTIES, """$PROPERTIES "$GAINED": { "type": "keyword" },""")
        val GAINED_TEXT = changed(PROPERTIES, """$PROPERTIES "$GAINED": { "type": "text" },""")
        val OTHER_SETTINGS =
            changed("\"index.mapping.ignore_malformed\": true", "\"index.mapping.ignore_malformed\": false")

        /** The definition with its first [declared] as [other]. */
        fun changed(declared: String, other: String): String {
            ElasticsearchEventIndex.DEFINITION.assert().contains(declared)
            return ElasticsearchEventIndex.DEFINITION.replaceFirst(declared, other)
        }
    }
}

private typealias GetIndex = Function<GetIndexRequest.Builder, ObjectBuilder<GetIndexRequest>>
