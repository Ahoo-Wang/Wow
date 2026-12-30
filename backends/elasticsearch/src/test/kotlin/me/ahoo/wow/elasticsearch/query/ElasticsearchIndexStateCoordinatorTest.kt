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

package me.ahoo.wow.elasticsearch.query

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.mapping.Property
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapter
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.logical
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.objectValue
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures.scalar
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * How [ElasticsearchStateMappings] acts on the plan of an index's state: it answers and remembers what the index holds,
 * never what it asked for (#10756), refuses fields the index has no room for before it writes anything (#10757), and
 * plans again when another node was faster.
 */
class ElasticsearchIndexStateCoordinatorTest {
    private val logger = LoggerFactory.getLogger(ElasticsearchStateMappings::class.java.packageName) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    private val errors: List<String>
        get() = appender.list.toList().filter { it.level == Level.ERROR }.map { it.formattedMessage }

    @BeforeEach
    fun attach() {
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun detach() {
        logger.detachAppender(appender)
    }

    private fun index(stateFields: String = ""): FakeMappingStore = FakeMappingStore(
        """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{""" +
            """"state":{"type":"object","dynamic":false,"properties":{$stateFields}},""" +
            """"access":{"type":"object"},"access_present":{"type":"object"}}}""",
        concrete = ElasticsearchIndices.concreteOf(INDEX),
    ).apply { pages.held = CompletableFuture() }

    /**
     * One node's mappings of the snapshot index's two payloads; the rewrites they owe start before a load returns, and
     * none ends: what the index records is what the loads made of it.
     */
    private fun node(client: ElasticsearchAsyncClient): ElasticsearchStateMappings = ElasticsearchStateMappings(
        client,
        ElasticsearchIndexMappingResolver(client),
        ElasticsearchPayload.Root(SnapshotFields.STATE),
        ElasticsearchPayload.Access(SnapshotFields.ACCESS),
        rewritePause = {},
        rewriteScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    )

    private fun schema(
        vararg state: Pair<String, QueryValueType>,
        access: Map<String, QueryValueType> = emptyMap(),
    ): LogicalQuerySchema = logical(
        SnapshotFields.STATE to objectValue(state.toMap().mapValues { scalar(it.value) }),
        SnapshotFields.ACCESS to objectValue(access.mapValues { scalar(it.value) }),
    )

    private fun put(field: String, type: String): String =
        """{"properties":{"state":{"properties":{"$field":{"type":"$type"}}}}}"""

    @Test
    fun `an invalid field beside a missing one stays reported once the missing one is mapped (#10756)`(): Unit =
        runBlocking {
            val store = index(""""a":{"type":"keyword"}""")
            val schema = schema("a" to QueryValueType.INTEGER, "b" to QueryValueType.STRING)
            val first = node(store.client())
            val second = node(store.client())

            first.manage(INDEX, schema).assert()
                .isEqualTo(ElasticsearchMappingReport(created = listOf("state.b"), invalid = listOf("state.a")))
            // Neither node takes the index for settled, however often it is asked.
            val unsettled = ElasticsearchMappingReport(invalid = listOf("state.a"))
            listOf(first, second).forEach { node ->
                node.manage(INDEX, schema, create = false).assert().isEqualTo(unsettled)
                node.manage(INDEX, schema).assert().isEqualTo(unsettled)
            }
            store.fieldPutCount.assert().isEqualTo(1)
        }

    @Test
    fun `a load answers the mapping its plan judged, and reads an index held whole only once`(): Unit = runBlocking {
        val store = index()
        val reads = AtomicInteger()
        val mappings = node(store.client(beforeGet = { reads.incrementAndGet() }))
        val schema = schema("b" to QueryValueType.STRING)

        val loaded = checkNotNull(mappings.load(INDEX, schema, create = true))
        loaded.fields.getValue("state.b").kind.assert().isEqualTo(Property.Kind.Keyword)
        val read = reads.get()
        mappings.load(INDEX, schema, create = true).assert().isSameAs(loaded)
        mappings.manage(INDEX, schema, create = false).assert().isEqualTo(ElasticsearchMappingReport())
        reads.get().assert().isEqualTo(read)

        // A schema of neither payload reads nothing; an index that does not exist yet is read again by each load.
        mappings.load(INDEX, logical("version" to scalar(QueryValueType.INTEGER)), create = true).assert().isNull()
        reads.get().assert().isEqualTo(read)
        store.delete()
        val absent = schema("c" to QueryValueType.STRING)
        checkNotNull(mappings.load(INDEX, absent, create = true)).provisional.assert().isTrue()
        mappings.manage(INDEX, absent).assert().isEqualTo(ElasticsearchMappingReport())
        reads.get().assert().isEqualTo(read + 2)
        store.fieldPutCount.assert().isEqualTo(1)
    }

    @Test
    fun `a schema binds to the mapping its plan judged, not to one read before`(): Unit = runBlocking {
        val client = index().client()
        val resolver = ElasticsearchIndexMappingResolver(client)
        resolver.refresh(INDEX)
        val mappings = node(client)

        // This resolver never hears of what the node maps: only the mapping handed over holds the new field.
        val schema = schema("b" to QueryValueType.STRING)
        suspend fun ElasticsearchQuerySchemaAdapter.binds(): Boolean =
            QueryCapability.EXACT_MATCH in facts(schema).bindings.getValue("state.b".testPath()).bindings

        ElasticsearchQuerySchemaAdapter(INDEX, resolver) { mappings.load(INDEX, it, create = true) }
            .binds().assert().isTrue()
        ElasticsearchQuerySchemaAdapter(INDEX, resolver).binds().assert().isFalse()
    }

    @Test
    fun `the state and the access attributes are mapped in one request, with the rewrite the state owes`(): Unit =
        runBlocking {
            val store = index()
            val puts = CopyOnWriteArrayList<JsonNode>()
            val mappings = node(store.client(afterPut = { puts.add(it) }))

            val report = mappings.manage(
                INDEX,
                schema("b" to QueryValueType.STRING, access = mapOf("region" to QueryValueType.STRING)),
            )

            report.created.assert().containsExactly("state.b", "access.region")
            val request = puts.single { it.has("properties") }
            request.path("properties").properties().map { it.key }.assert().containsExactlyInAnyOrder("state", "access")
            val meta = request.path("_meta")
            meta.path(ElasticsearchIndices.META_INDEX).stringValue().assert().isEqualTo("snapshot")
            RewriteMeta.read(meta.path(ElasticsearchIndices.META_REWRITE)).assert()
                .isEqualTo(RewriteMeta(listOf("state.b")))
        }

    @Test
    fun `fields mapped otherwise are logged once with the remedy, and again only when they change`(): Unit =
        runBlocking {
            val store = index(""""a":{"type":"keyword"},"c":{"type":"keyword"}""")
            val mappings = node(store.client())
            val schema = schema("a" to QueryValueType.INTEGER, "b" to QueryValueType.STRING)

            mappings.manage(INDEX, schema)
            mappings.manage(INDEX, schema, create = false)
            mappings.load(INDEX, schema, create = true)
            errors.single().assert().contains(
                "[$INDEX]",
                "state.a is mapped as keyword and declared long",
                "delete [${ElasticsearchIndices.concreteOf(INDEX)}]",
                ElasticsearchIndices.REBUILD,
            ).doesNotContain("state.b")

            val another = schema("a" to QueryValueType.INTEGER, "c" to QueryValueType.BOOLEAN)
            repeat(2) { mappings.manage(INDEX, another) }
            errors.size.assert().isEqualTo(2)
            errors.last().assert().contains(
                "state.a is mapped as keyword and declared long, state.c is mapped as keyword and declared boolean",
            )

            // Rebuilt as declared, then found otherwise again: that is news.
            store.applyPut(put("a", "long"))
            mappings.manage(INDEX, schema).invalid.assert().isEmpty()
            store.applyPut(put("a", "keyword"))
            val again = schema("a" to QueryValueType.INTEGER)
            repeat(2) { mappings.manage(INDEX, again).invalid.assert().containsExactly("state.a") }
            errors.size.assert().isEqualTo(3)
        }

    @Test
    fun `a field another node maps otherwise meanwhile is invalid, and the others are still mapped`(): Unit =
        runBlocking {
            val store = index()
            val raced = AtomicInteger()
            val mappings = node(
                store.client(
                    refuse = {
                        if (raced.getAndIncrement() == 0) {
                            store.applyPut(put("a", "keyword"))
                            mappingFailure("mapper [state.a] cannot be changed from type [keyword] to [long]")
                        } else {
                            null
                        }
                    },
                ),
            )

            val report = mappings.manage(INDEX, schema("a" to QueryValueType.INTEGER, "b" to QueryValueType.STRING))

            // Lacking at first, and yet not created: a start that takes it for created would take it for settled.
            report.assert()
                .isEqualTo(ElasticsearchMappingReport(created = listOf("state.b"), invalid = listOf("state.a")))
            store.fieldPutCount.assert().isEqualTo(2)
            store.owedRewrites().assert().containsExactly("state.b")
            errors.single().assert().contains("state.a is mapped as keyword and declared long")
        }

    @Test
    fun `a refusal the mapping does not explain is thrown, and races are planned again only so often`(): Unit =
        runBlocking {
            val unexplained = mappingFailure("the mapping is refused for a reason of its own")
            val refusing = index()
            val schema = schema(*(1..5).map { "f$it" to QueryValueType.INTEGER }.toTypedArray())
            assertThrows<ElasticsearchException> {
                node(refusing.client(refuse = { unexplained })).manage(INDEX, schema)
            }.assert().isSameAs(unexplained)
            refusing.fieldPutCount.assert().isEqualTo(1)

            // Each request loses one more field to another node.
            val racing = index()
            val lost = AtomicInteger()
            val client = racing.client(
                refuse = {
                    val field = "f${lost.incrementAndGet()}"
                    racing.applyPut(put(field, "keyword"))
                    mappingFailure("mapper [state.$field] cannot be changed from type [keyword] to [long]")
                },
            )
            assertThrows<ElasticsearchException> { node(client).manage(INDEX, schema) }
                .message.assert().contains("[state.f4]")
            racing.fieldPutCount.assert().isEqualTo(4)
        }

    @Test
    fun `fields the index has no room for are refused before anything is written, until the limit is raised`(): Unit =
        runBlocking {
            // Three objects, two fields, one marker kept free: six in all.
            val store = index().apply { fieldLimit = "5" }
            val before = store.snapshotJson()
            val mappings = node(store.client())
            val schema = schema("b" to QueryValueType.STRING, access = mapOf("region" to QueryValueType.STRING))

            repeat(2) {
                assertThrows<IllegalStateException> { mappings.manage(INDEX, schema) }.message.assert()
                    .contains("[$INDEX]", "holds 3 fields and would gain 2", "6 in all", "limit is 5")
                    .contains("""PUT /$INDEX/_settings {"${ElasticsearchFieldBudget.SETTING}": 1000}""")
                    .contains("[${ElasticsearchIndices.concreteOf(INDEX)}]", """["$INDEX*"]""")
                    .doesNotContain("schedules")
            }
            assertThrows<IllegalStateException> { mappings.load(INDEX, schema, create = true) }
            // Query schema loads wrap the refusal so cluster paths and settings stay out of HTTP error details.
            val adapter = ElasticsearchQuerySchemaAdapter(INDEX, ElasticsearchIndexMappingResolver(store.client())) {
                mappings.load(INDEX, it, create = true)
            }
            val queryFailure = assertThrows<QuerySchemaUnavailableException> { adapter.facts(schema) }
            queryFailure.message.assert()
                .doesNotContain("PUT /")
                .doesNotContain(ElasticsearchFieldBudget.SETTING)
            queryFailure.cause.assert().isInstanceOf(IllegalStateException::class.java)
            queryFailure.cause?.message.assert().contains(ElasticsearchFieldBudget.SETTING)
            // Nothing asked, nothing owed, and said once.
            store.fieldPutCount.assert().isEqualTo(0)
            store.snapshotJson().assert().isEqualTo(before)
            store.owedRewrites().assert().isEmpty()
            mappings.owes(INDEX).assert().isFalse()
            errors.single().assert().contains(ElasticsearchFieldBudget.SETTING)

            // Where nothing is mapped, what the index lacks is reported: it takes no room.
            mappings.manage(INDEX, schema, create = false).missing.assert()
                .containsExactly("state.b", "access.region")

            store.fieldLimit = "6"
            mappings.manage(INDEX, schema).created.assert().containsExactly("state.b", "access.region")
            store.fieldPutCount.assert().isEqualTo(1)
        }

    @Test
    fun `a limit another node's fields reached meanwhile is refused with the same remedy`(): Unit = runBlocking {
        val store = index().apply { fieldLimit = "5" }
        val exceeded = mappingFailure("Limit of total fields [5] has been exceeded while adding new fields [2]")
        val mappings = node(
            store.client(
                refuse = {
                    store.applyPut(put("theirs", "keyword"))
                    exceeded
                },
            ),
        )

        val failure = assertThrows<IllegalStateException> {
            mappings.manage(INDEX, schema("a" to QueryValueType.INTEGER, "b" to QueryValueType.STRING))
        }

        failure.message.assert().contains("holds 4 fields and would gain 2, 6 in all", "limit is 5")
        failure.cause.assert().isSameAs(exceeded)
        store.fieldPutCount.assert().isEqualTo(1)
        store.owedRewrites().assert().isEmpty()
    }

    private companion object {
        const val INDEX = "wow_snapshot__shop__order"
    }
}
