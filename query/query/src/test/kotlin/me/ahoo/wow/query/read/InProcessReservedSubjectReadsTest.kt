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

package me.ahoo.wow.query.read

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.ReadAuthorization
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tools.jackson.databind.node.ObjectNode

/**
 * Every kind of read the node's own queries serve refuses a caller that is no service and carries a subject the
 * framework reserves (#7642), first, with the rule's own sentence, as the edge and the write side's admission do: the
 * snapshot queries of each operation, a state read, the events and a dataset.
 */
class InProcessReservedSubjectReadsTest {
    /** One read of each kind a caller's queries serve. */
    @OptIn(ExperimentalWowApi::class)
    enum class Read(val run: suspend (Queries) -> Unit) {
        SINGLE({ it.snapshots(CART).single(SingleQuery(MatchAllFilter)) }),
        LIST({ it.snapshots(CART).list(ListQuery(MatchAllFilter)).toList() }),
        PAGED({ it.snapshots(CART).paged(PagedQuery(MatchAllFilter)) }),
        CURSOR({ it.snapshots(CART).cursor(CursorQuery(MatchAllFilter, size = 10)) }),
        COUNT({ it.snapshots(CART).count(CountQuery(MatchAllFilter)) }),
        AGGREGATE({
            val query = AggregationQuery(metrics = listOf(AggregationMetric.Count("count")))
            it.snapshots(CART).aggregate(query, ObjectNode::class.java).toList()
        }),
        STREAM({ it.snapshots(CART).stream(ListQuery(MatchAllFilter, limit = 1)).toList() }),
        STATE({ it.snapshots(CART).state("c-1") }),
        EVENTS({ it.events(CART).list(ListQuery(MatchAllFilter)).toList() }),
        DATASET({ it.datasets(ROWS, ObjectNode::class.java).list(ListQuery(MatchAllFilter)).toList() }),
    }

    private val rows = InMemoryDatasetStorage()
    private val dataset = QueryDataset.of(AggregateType(ROWS.context, ROWS.name)) {
        tenant("tenant_id")
        identity("row_id")
        val row = WowJson.mapper.createObjectNode().put("row_id", "r1").put("tenant_id", "acme")
        storage(rows.put("rows", listOf(row)))
        listOf("row_id", "tenant_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    /** The callers the read authorizer was asked about: the first thing a read asks of a caller, once admitted. */
    private val authorized = mutableListOf<Caller>()

    /** Records each caller it is asked about, and allows it. */
    private val recording = ReadAuthorizer { caller, _ ->
        authorized += caller
        ReadAuthorization.Allowed
    }

    private val api = InProcessQueryApi(
        QueryEngine.Builder(MANIFEST)
            .snapshots(InMemoryQueryStorage())
            .events { type -> InMemoryEventQueryStorage({ emptyList() }).binding(type) }
            .datasets(QueryDatasets(listOf(dataset)), rows)
            .readAuthorizers(listOf(recording))
            .build(),
        ReadModels.NONE,
    )

    @ParameterizedTest
    @EnumSource(Read::class)
    fun `a caller that is no service with a reserved subject is refused every kind of read`(read: Read) {
        listOf("service:billing", "System:importer").forEach { subject ->
            val queries = api.of(Caller.of(tenantId = "acme", subject = subject))
            val refused = assertThrows<WowProblemException> { runBlocking { read.run(queries) } }
            refused.code.assert().describedAs("$read $subject").isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            refused.message.assert().startsWith("The caller's subject $subject starts with ")
        }
        // Refused first: the read authorizer never ran with such a caller.
        authorized.assert().isEmpty()
        // A service identity of the same name reads.
        runBlocking { read.run(api.of(Caller.ofService("billing", "acme"))) }
    }

    private companion object {
        val CART = AggregateType("shop", "cart")
        val ROWS = DatasetName.of("shop", "rows")
        val MANIFEST = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "cart",
                            state = StateManifest(Manifest.schemaRef("cart")),
                            queries = listOf(QueryManifest(QueryRoutes.SNAPSHOT), QueryManifest(QueryRoutes.EVENTS)),
                        ),
                    ),
                ),
            ),
        )
    }
}
