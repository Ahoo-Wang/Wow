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
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.AccessFixtures
import me.ahoo.wow.query.schema.QueryValueType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A dataset file is held to the table it reads where its backend knows that table, as of a table its Sink writes
 * (#7472): a tenantless scope or another tenant column over rows that hold their tenant, a binding of the table's
 * aggregate by another id column, an unbound or otherwise bound dataset over the rows of an aggregate read through
 * its access policy, any dataset over the rows of an aggregate the node does not host, and `"lineage": "none"` over
 * protected columns are each refused, as a node starts and as one joins, naming what to declare; the datasets already
 * served stay. Over a table the backend does not know, the declaration is its author's.
 */
class DatasetTableDeclarationTest {
    /** What the backend knows of the one table every dataset here reads: the Sink's table of [aggregate], or nothing. */
    private var table: QueryDatasetSource? = sinkTable(AccessFixtures.DOCUMENT)

    /** A dataset over a table the backend knows nothing of, served beside the one each test declares. */
    private val other = QueryDataset.of(OTHER) {
        identity("id")
        storage(InMemoryDatasetStorage.binding("other"))
        tenant("tenant_id")
        lineage(QueryDatasetLineage.NONE)
        listOf("id", "tenant_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private val storage = InMemoryDatasetStorage(sources = { dataset -> table.takeIf { dataset.name != OTHER } })

    private fun sinkTable(
        aggregate: AggregateType,
        columns: Map<String, QueryDatasetSource.Column> = emptyMap(),
        declaresAccess: Boolean = false,
    ): QueryDatasetSource = QueryDatasetSource.of(
        "${aggregate.context}__${aggregate.name}__state_flat, the Sink's table of $aggregate",
        columns,
        aggregate = aggregate,
        id = "aggregate_id",
        declaresAccess = declaresAccess,
        tenant = "tenant_id",
    )

    private fun dataset(block: QueryDatasetBuilder.() -> Unit): QueryDataset = QueryDataset.of(ROWS) {
        identity("id")
        storage(InMemoryDatasetStorage.binding("rows"))
        listOf("id", "tenant_id", "region_id", "aggregate_id", "parent_id", "phone").forEach {
            field(it) { types(QueryValueType.STRING) }
        }
        block()
    }

    /** The engine of a node of the docs context, holding the documents' policy and, when given, [invoices]'. */
    private fun build(datasets: QueryDatasets, invoices: Boolean = false): QueryEngine =
        QueryEngine.Builder(if (invoices) BILLED else AccessFixtures.MANIFEST)
            .contexts(setOf("docs"))
            .datasets(datasets, storage)
            .accessPolicies(
                listOfNotNull(AccessFixtures.documents, INVOICE_POLICY.takeIf { invoices }),
                AccessFixtures::aggregatesOf,
                strict = !invoices,
            )
            .build()

    /**
     * The refusal of [dataset] where a node starts with it, which a dataset that joins a running node meets too, by
     * [QueryDatasets.add], and, where [served] is a dataset of its name the node serves, by [QueryDatasets.put] and
     * [QueryDatasets.replace]: the datasets served stay as they were.
     */
    private fun refusal(
        dataset: QueryDataset,
        served: QueryDataset? = dataset(bound),
        invoices: Boolean = false,
    ): String {
        val refused = assertThrows<IllegalArgumentException> { build(QueryDatasets(listOf(dataset)), invoices) }
        val starting = checkNotNull(refused.message)
        val running = QueryDatasets(listOf(other)).also { build(it, invoices) }
        assertThrows<IllegalArgumentException> { running.add(dataset) }.message.assert().isEqualTo(starting)
        running.all.map { it.name }.assert().containsExactly(OTHER)
        served ?: return starting
        val replacing = QueryDatasets(listOf(served, other)).also { build(it, invoices) }
        assertThrows<IllegalArgumentException> { replacing.put(dataset) }.message.assert().isEqualTo(starting)
        assertThrows<IllegalArgumentException> { replacing.replace(dataset) }.message.assert().isEqualTo(starting)
        replacing[ROWS]!!.scope.assert().isEqualTo(served.scope)
        replacing.all.map { it.name }.assert().containsExactlyInAnyOrder(ROWS, OTHER)
        return starting
    }

    private val bound: QueryDatasetBuilder.() -> Unit = {
        tenant("tenant_id")
        access("docs.document", "aggregate_id")
    }

    @Test
    fun `a dataset over a governed aggregate's rows that binds no aggregate, or another, should be refused`() {
        refusal(dataset { tenant("tenant_id") }).assert()
            .contains(
                "Dataset [docs.document_rows] reads docs__document__state_flat, the Sink's table of docs.document"
            )
            .contains("whose rows are of docs.document, which is read through its access policy, but binds no")
            .contains("""Declare "scope": {"access": {"aggregate": "docs.document", "id": "aggregate_id"}}.""")
        refusal(
            dataset {
                tenant("tenant_id")
                access("docs.note", "aggregate_id")
            },
        ).assert().contains("read through its access policy, but is bound to docs.note")
        // Unbound, with no lineage: refused alike.
        refusal(
            dataset {
                tenant("tenant_id")
                lineage(QueryDatasetLineage.NONE)
            },
        ).assert().contains("which is read through its access policy, but binds no aggregate")
        // Bound to its rows' aggregate, it is served; so is an unbound one over an aggregate no policy governs.
        build(QueryDatasets(listOf(dataset(bound))))
        table = sinkTable(AccessFixtures.NOTE)
        build(QueryDatasets(listOf(dataset { tenant("tenant_id") })))
    }

    @Test
    fun `a dataset over the rows of an aggregate this node does not host is refused, declaring access or none`() {
        val invoice = AggregateType("billing", "invoice")
        // Its Manifest says it declares access attributes: it has a policy where it is hosted, which this node lacks.
        table = sinkTable(invoice, declaresAccess = true)
        refusal(dataset { tenant("tenant_id") }, served = null).assert()
            .contains("whose rows are of billing.invoice, which is read through its access policy, but binds no")
            .contains("This node does not host billing.invoice and cannot read its policy: serve the dataset from a")
        // Bound, only a node that hosts it serves it.
        refusal(
            dataset {
                tenant("tenant_id")
                access("billing.invoice", "aggregate_id")
            },
            served = null,
        ).assert().contains("is bound to the aggregate billing.invoice, which is not an aggregate of this node")
        // Declaring none, it may still have a policy where it is hosted, which this node cannot know: bound or not,
        // of its source's lineage or of none.
        table = sinkTable(invoice)
        listOf<QueryDatasetBuilder.() -> Unit>(
            {},
            { access("billing.invoice", "aggregate_id") },
            { lineage(QueryDatasetLineage.NONE) },
        ).forEach { declared ->
            refusal(
                dataset {
                    tenant("tenant_id")
                    declared()
                },
                served = null,
            ).assert()
                .contains("whose rows are of billing.invoice, which this node does not host")
                .contains("cannot know whether an access policy governs billing.invoice")
                .contains("Serve the dataset from a node that hosts billing.invoice.")
        }
        // One whoever built it held to its source, as the catalog publishes it, is served.
        build(
            QueryDatasets(
                listOf(
                    dataset {
                        tenant("tenant_id")
                        lineage(QueryDatasetLineage.DECLARED)
                    },
                ),
            ),
        )
    }

    @Test
    fun `a dataset over the rows of an aggregate another node hosts is refused unbound when a policy here names it`() {
        // Declaring no attribute, its policy is still a bean of this service: this node holds it, naming its aggregate.
        table = sinkTable(INVOICE)
        refusal(dataset { tenant("tenant_id") }, served = null, invoices = true).assert()
            .contains("whose rows are of billing.invoice, which is read through its access policy, but binds no")
            .contains("serve the dataset from a node that hosts it")
    }

    @Test
    fun `a binding of the table's aggregate by another id column should be refused`() {
        refusal(
            dataset {
                tenant("tenant_id")
                access("docs.document", "parent_id")
            },
        ).assert()
            .contains("Dataset [docs.document_rows] binds docs.document by parent_id, but reads docs__document__state")
            .contains("""whose rows hold their docs.document id in aggregate_id: declare "id": "aggregate_id"""")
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
            .contains(
                "Dataset [docs.document_rows] declares \"lineage\": \"none\", but reads docs__document__state_flat"
            )
            .contains("""which holds the protected values of [phone]: declare "lineage": "source", the default""")
        // Its source's protection inherited, it is served; and so is none over a table with no protected column.
        build(QueryDatasets(listOf(dataset(bound))))
        table = sinkTable(AccessFixtures.DOCUMENT)
        build(QueryDatasets(listOf(dataset(none))))
    }

    @Test
    fun `a tenantless dataset over a table whose rows hold their tenant, or one of another column, should be refused`() {
        refusal(
            dataset {
                tenantless()
                access("docs.document", "aggregate_id")
            },
        ).assert()
            .contains("Dataset [docs.document_rows] declares itself tenantless, but reads docs__document__state_flat")
            .contains("""whose rows each hold their tenant in tenant_id: declare "scope": {"tenant": "tenant_id"}""")
        // With no lineage, over a table with no protected column: refused alike.
        refusal(
            dataset {
                tenantless()
                access("docs.document", "aggregate_id")
                lineage(QueryDatasetLineage.NONE)
            },
        ).assert().contains("declares itself tenantless, but reads docs__document__state_flat")
        refusal(
            dataset {
                tenant("region_id")
                access("docs.document", "aggregate_id")
            },
        ).assert().contains("Dataset [docs.document_rows] holds its tenant in region_id, but reads")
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
        val ROWS = DatasetName.of("docs", "document_rows")
        val OTHER = DatasetName.of("docs", "other_rows")
        val INVOICE = AggregateType("billing", "invoice")

        class InvoiceState

        /** An invoice's policy, of a state no aggregate of the docs node has: it names its aggregate. */
        val INVOICE_POLICY = accessPolicy(InvoiceState::class.java, INVOICE) { readWrite { allowIf(false) } }

        /** The Manifest of a service of the docs and billing contexts, of which the node hosts the docs. */
        val BILLED = AccessFixtures.MANIFEST.copyWith(
            contexts = AccessFixtures.MANIFEST.contexts + ContextManifest(
                INVOICE.context,
                aggregates = listOf(
                    AggregateManifest(INVOICE.name, state = StateManifest(Manifest.schemaRef(INVOICE.name))),
                ),
            ),
            defs = AccessFixtures.MANIFEST.defs + (INVOICE.name to mapOf("type" to "object")),
        )
    }
}
