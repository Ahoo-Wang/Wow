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

package me.ahoo.wow.query.engine

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetBuilder
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.MaskRule
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.query.schema.QueryFieldDeclaration
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaDeclarationBuilder
import me.ahoo.wow.query.schema.QuerySchemaSource
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger

/**
 * The checks a host runs as the node starts (#7725): each own payload's masks with the application's strategies
 * ([PayloadMasks.requireCompiled]) and the models this engine's gateways compile ([QueryEngine.requireModels]). Each
 * lists every refusal it meets; a failure that is no refusal fails as itself and keeps the refusals met before it.
 */
class ReadSideStartChecksTest {
    private val plain = mapOf("type" to "string")
    private val badAlias = mapOf("type" to "string", "x-wow-alias" to "holder")
    private val strategy = mapOf(
        "type" to "string",
        "x-wow-sensitive" to mapOf("level" to "confidential"),
        "x-wow-mask" to mapOf("strategy" to "pin"),
    )
    private val unread = mapOf(
        "type" to "object",
        "patternProperties" to mapOf("^.+$" to strategy - "x-wow-mask"),
    )

    /** One context `v`: each aggregate of [aggregates] by its name, its state's `note` schema, and the models it lists. */
    private fun manifest(vararg aggregates: Triple<String, Map<String, Any?>, List<String>>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "v",
                aggregates = aggregates.map { (name, _, queries) ->
                    AggregateManifest(
                        name,
                        state = StateManifest(Manifest.schemaRef("v.$name")),
                        events = listOf(EventManifest("Noted", schema = Manifest.schemaRef("v.Noted"))),
                        queries = queries.map(::QueryManifest),
                    )
                },
            ),
        ),
        defs = aggregates.associate { (name, note, _) ->
            "v.$name" to mapOf("type" to "object", "properties" to mapOf("note" to note))
        } + ("v.Noted" to mapOf("type" to "object", "properties" to mapOf("note" to plain))),
    )

    @Test
    fun `a failure that is no refusal of the masks keeps the refusals met before it`() {
        val manifest = manifest(Triple("a", unread, emptyList()), Triple("b", strategy, emptyList()))
        val failing = MaskStrategyResolver { error("the strategies are down") }

        val failure = assertThrows<IllegalStateException> { PayloadMasks(manifest, failing).requireCompiled() }
        failure.message.assert().startsWith("The read side failed on the state of v.b, #/\$defs/v.b: ")
            .contains(
                "the strategies are down",
                "The read side refuses payloads of the node's Manifest:\n- the state of v.a, #/\$defs/v.a: ",
            )
        generateSequence<Throwable>(failure) { it.cause }.last().message.assert().isEqualTo("the strategies are down")
    }

    @Test
    fun `the engine compiles the models its gateways compile, and no other`() {
        val manifest = manifest(
            Triple("queried", badAlias, listOf(QueryRoutes.SNAPSHOT)),
            Triple("unqueried", badAlias, emptyList()),
        )
        val engine = QueryEngine.Builder(manifest).snapshots(InMemoryQueryStorage()).build()

        val failure = assertThrows<IllegalStateException> { runBlocking { engine.requireModels() } }
        failure.message.assert().startsWith(
            "The read side refuses query models of the node's Manifest:\n" +
                "- the snapshot model of v.queried: Invalid x-wow-alias on [state.note]",
        ).doesNotContain("v.unqueried")
        failure.message!!.lines().filter { it.startsWith("- ") }.assert().hasSize(1)
    }

    @Test
    fun `a failure that is no refusal of a model keeps the refusals met before it`() {
        val failing = object : QuerySchemaSource {
            override val priority: Int = 300

            override suspend fun load(context: QuerySchemaContext): List<QuerySchemaDeclaration> {
                check(context.aggregateType.name != "b") { "the source is down" }
                return emptyList()
            }
        }
        val manifest = manifest(
            Triple("a", badAlias, listOf(QueryRoutes.SNAPSHOT)),
            Triple("b", plain, listOf(QueryRoutes.SNAPSHOT)),
        )
        val engine = QueryEngine.Builder(manifest).snapshots(InMemoryQueryStorage()).schemaSources(listOf(failing))
            .build()

        val failure = assertThrows<IllegalStateException> { runBlocking { engine.requireModels() } }
        failure.message.assert().startsWith("The read side failed on the snapshot model of v.b: ")
            .contains("the source is down", "- the snapshot model of v.a: Invalid x-wow-alias on [state.note]")
    }

    @Test
    fun `the engine pre-checks served dataset declarations without calling the dataset backend`() {
        val backendCalls = AtomicInteger(0)
        val memory = InMemoryDatasetStorage()
        val noIoBackend = QueryBindings<QueryDataset> { dataset ->
            val real = checkNotNull(memory.binding(dataset))
            QueryBackendBinding(
                real.backend,
                object : QueryStorageAdapter {
                    override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
                        backendCalls.incrementAndGet()
                        error("requireModels must not invoke dataset backend storage I/O")
                    }
                },
            )
        }
        fun dataset(name: String, block: QueryDatasetBuilder.() -> Unit = {}) =
            QueryDataset.of(AggregateType("bi", name)) {
                tenant("tenant_id")
                identity("id")
                lineage(QueryDatasetLineage.NONE)
                storage(WowJson.mapper.createObjectNode().put("table", name))
                field("tenant_id") {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
                field("id") {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
                field("amount") { types(QueryValueType.DECIMAL) }
                block()
            }

        val valid = dataset("orders")
        val validEngine = QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(valid)), noIoBackend)
            .build()
        runBlocking { validEngine.requireModels() }
        backendCalls.get().assert().isEqualTo(0)

        // A served dataset with an invalid alias or protected identity from a schema source fails startup without I/O.
        val badAliasSource = object : QuerySchemaSource {
            override val priority: Int = 300

            override suspend fun load(context: QuerySchemaContext): List<QuerySchemaDeclaration> =
                if (context.model == QueryModel.DATASET && context.aggregateType.name == "broken") {
                    listOf(
                        QuerySchemaDeclarationBuilder().apply {
                            field("amount") { aliases("id") }
                        }.build(),
                    )
                } else if (context.model == QueryModel.DATASET && context.aggregateType.name == "protected_id") {
                    listOf(
                        QuerySchemaDeclaration(
                            mapOf(
                                QueryField("id") to QueryFieldDeclaration(
                                    maskRule = DeclarationValue.Set(MaskRule(SensitivityLevel.CONFIDENTIAL)),
                                ),
                            ),
                        ),
                    )
                } else {
                    emptyList()
                }
        }
        val unavailable = dataset("broken").withUnavailable("needs revision")
        val unavailableEngine = QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(unavailable)), noIoBackend)
            .schemaSources(listOf(badAliasSource))
            .build()
        runBlocking { unavailableEngine.requireModels() }
        backendCalls.get().assert().isEqualTo(0)

        // Unserved datasets (no dataset backend wired) are not compiled at startup either.
        val unservedEngine = QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(dataset("broken"))), null)
            .schemaSources(listOf(badAliasSource))
            .build()
        runBlocking { unservedEngine.requireModels() }

        val failingEngine = QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(dataset("broken"), dataset("protected_id"))), noIoBackend)
            .schemaSources(listOf(badAliasSource))
            .build()
        val failure = assertThrows<IllegalStateException> { runBlocking { failingEngine.requireModels() } }
        failure.message.assert()
            .contains("- the dataset model of bi.broken:")
            .contains("- the dataset model of bi.protected_id:")
        backendCalls.get().assert().isEqualTo(0)
    }
}
