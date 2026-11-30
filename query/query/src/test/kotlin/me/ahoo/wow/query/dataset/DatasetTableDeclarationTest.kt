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

package me.ahoo.wow.query.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.AccessFixtures
import me.ahoo.wow.query.schema.QueryValueType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A dataset file is held to the table it reads where its backend knows that table, as of a table its Sink writes
 * (#7472): an unbound dataset over a governed aggregate's rows, `"lineage": "none"` over protected columns, and a
 * tenantless scope over rows that hold their tenant are each refused, now and as one joins, naming what to declare.
 * Over a table the backend does not know, the declaration is its author's.
 */
class DatasetTableDeclarationTest {
    /** What the backend knows of the one table every dataset here reads: the Sink's table of [aggregate], or nothing. */
    private var table: QueryDatasetSource? = sinkTable(AccessFixtures.DOCUMENT)

    private val storage = InMemoryDatasetStorage(sources = { table })

    private fun sinkTable(
        aggregate: AggregateType,
        columns: Map<String, QueryDatasetSource.Column> = emptyMap(),
        declaresAccess: Boolean = false,
    ): QueryDatasetSource = QueryDatasetSource.of(
        "${aggregate.context}_${aggregate.name}_state_flat, the Sink's table of $aggregate",
        columns,
        aggregate = aggregate,
        id = "aggregate_id",
        declaresAccess = declaresAccess,
        tenant = "tenant_id",
    )

    private fun dataset(block: QueryDatasetBuilder.() -> Unit): QueryDataset = QueryDataset.of(ROWS) {
        identity("id")
        storage(InMemoryDatasetStorage.binding("rows"))
        listOf("id", "tenant_id", "aggregate_id", "phone").forEach { field(it) { types(QueryValueType.STRING) } }
        block()
    }

    private fun build(datasets: QueryDatasets): QueryEngine = QueryEngine.Builder(AccessFixtures.MANIFEST)
        .datasets(datasets, storage)
        .accessPolicies(listOf(AccessFixtures.documents), AccessFixtures::aggregatesOf)
        .build()

    /** The refusal of [dataset] where a node starts with it, which a dataset that joins a running node meets too. */
    private fun refusal(dataset: QueryDataset): String {
        val refused = assertThrows<IllegalArgumentException> { build(QueryDatasets(listOf(dataset))) }
        val starting = checkNotNull(refused.message)
        val running = QueryDatasets(emptyList()).also(::build)
        assertThrows<IllegalArgumentException> { running.add(dataset) }.message.assert().isEqualTo(starting)
        running.all.assert().isEmpty()
        return starting
    }

    private val bound: QueryDatasetBuilder.() -> Unit = {
        tenant("tenant_id")
        access("docs.document", "aggregate_id")
    }

    @Test
    fun `a dataset over a governed aggregate's rows that binds no aggregate, or another, should be refused`() {
        refusal(dataset { tenant("tenant_id") }).assert()
            .contains("Dataset [docs.document_rows] reads docs_document_state_flat, the Sink's table of docs.document")
            .contains("whose rows are of docs.document, which is read only through its access policy, but binds no")
            .contains("""Declare "scope": {"access": {"aggregate": "docs.document", "id": "aggregate_id"}}.""")
        refusal(
            dataset {
                tenant("tenant_id")
                access("docs.note", "aggregate_id")
            },
        ).assert().contains("read only through its access policy, but is bound to docs.note")
        // Bound to its rows' aggregate, it is served; so is an unbound one over an aggregate no policy governs.
        build(QueryDatasets(listOf(dataset(bound))))
        table = sinkTable(AccessFixtures.NOTE)
        build(QueryDatasets(listOf(dataset { tenant("tenant_id") })))
    }

    @Test
    fun `a dataset over the rows of an aggregate this node does not host is refused unbound when it declares access`() {
        val invoice = AggregateType("billing", "invoice")
        // Its Manifest says it declares access attributes: it has a policy where it is hosted, which this node lacks.
        table = sinkTable(invoice, declaresAccess = true)
        refusal(dataset { tenant("tenant_id") }).assert()
            .contains("whose rows are of billing.invoice, which is read only through its access policy, but binds no")
        // Bound, only a node that hosts it serves it.
        refusal(
            dataset {
                tenant("tenant_id")
                access("billing.invoice", "aggregate_id")
            },
        ).assert().contains("is bound to the aggregate billing.invoice, which is not an aggregate of this node")
        // Declaring none, its policy, if any, is not this node's to know: the declaration is its author's.
        table = sinkTable(invoice)
        build(QueryDatasets(listOf(dataset { tenant("tenant_id") })))
    }

    @Test
    fun `a dataset that declares no lineage over a table with protected columns should be refused`() {
        table = sinkTable(
            AccessFixtures.DOCUMENT,
            mapOf("phone" to QueryDatasetSource.Masked.of("state.phone", SensitivityLevel.CONFIDENTIAL)),
        )
        val none: QueryDatasetBuilder.() -> Unit = {
            bound()
            lineage(QueryDatasetLineage.NONE)
        }
        refusal(dataset(none)).assert()
            .contains("Dataset [docs.document_rows] declares \"lineage\": \"none\", but reads docs_document_state_flat")
            .contains("""which holds the protected values of [phone]: declare "lineage": "source", the default""")
        // Its source's protection inherited, it is served; and so is none over a table with no protected column.
        build(QueryDatasets(listOf(dataset(bound))))
        table = sinkTable(AccessFixtures.DOCUMENT)
        build(QueryDatasets(listOf(dataset(none))))
    }

    @Test
    fun `a tenantless dataset over a table whose rows hold their tenant should be refused`() {
        refusal(
            dataset {
                tenantless()
                access("docs.document", "aggregate_id")
            },
        ).assert()
            .contains("Dataset [docs.document_rows] declares itself tenantless, but reads docs_document_state_flat")
            .contains("""whose rows each hold their tenant in tenant_id: declare "scope": {"tenant": "tenant_id"}""")
    }

    @Test
    fun `over a table the backend does not know, a dataset's declaration should be its author's`() {
        table = null
        val datasets = QueryDatasets(
            listOf(
                dataset {
                    tenantless()
                    lineage(QueryDatasetLineage.NONE)
                },
            ),
        )
        build(datasets)
        datasets.all.single().lineage.assert().isEqualTo(QueryDatasetLineage.NONE)
    }

    @Test
    fun `a source of one aggregate's rows should name their id column, and only such a source declares access`() {
        assertThrows<IllegalArgumentException> { QueryDatasetSource.of("rows", aggregate = AccessFixtures.DOCUMENT) }
            .message.assert().isEqualTo("A table of one aggregate's rows names their id column.")
        assertThrows<IllegalArgumentException> { QueryDatasetSource.of("rows", declaresAccess = true) }
            .message.assert().isEqualTo("Only a table of one aggregate's rows declares its access.")
        sinkTable(AccessFixtures.DOCUMENT, declaresAccess = true).assert()
            .isEqualTo(sinkTable(AccessFixtures.DOCUMENT, declaresAccess = true))
            .isNotEqualTo(sinkTable(AccessFixtures.DOCUMENT))
    }

    private companion object {
        val ROWS = AggregateType("docs", "document_rows")
    }
}
