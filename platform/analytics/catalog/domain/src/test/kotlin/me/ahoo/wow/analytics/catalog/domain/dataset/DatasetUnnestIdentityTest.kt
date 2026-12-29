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

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.CREDIT_ID
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.INVOICE_ID
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.creditSource
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.invoiceSource
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import kotlin.time.Duration.Companion.days

/**
 * Every element of a top-level unnest is a row of its own (#11665): an `identity` that reads nothing of one names
 * several rows, so it is refused whatever else is absent, and a version published before the rule is served no more.
 */
class DatasetUnnestIdentityTest {
    private val sources: Map<String, SourceState?> =
        mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource(governed = true))

    private val parentOnly = DatasetColumn("row_id", from = "inv.aggregate_id")

    private fun rowId(expression: String) = DatasetColumn("row_id", expression = expression)

    private fun invoices(
        vararg unnests: DatasetUnnest,
        rowId: DatasetColumn? = parentOnly,
        filters: List<String> = emptyList(),
    ) = DatasetDefinition(
        sources = listOf(DatasetSource("inv", INVOICE_ID)),
        subject = "inv",
        unnests = unnests.toList(),
        columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")) + listOfNotNull(rowId),
        filters = filters,
        identity = rowId?.name,
    )

    /** Items beside the adjustments that name them: two arrays of one invoice, of which neither holds the other. */
    private fun siblings(rowId: DatasetColumn) =
        invoices(ITEM, ADJUSTMENT, rowId = rowId, filters = listOf("item.id = adj.itemId"))

    /** Invoices joined to their credits, whose rows an access policy decides. */
    private fun withCredits(
        vararg unnests: DatasetUnnest,
        rowId: DatasetColumn? = parentOnly,
        kind: DatasetJoinKind = DatasetJoinKind.LEFT,
        accessMode: JoinAccessMode? = null,
    ) = invoices(*unnests, rowId = rowId).let {
        it.copy(
            sources = it.sources + DatasetSource("cr", CREDIT_ID),
            joins = listOf(
                DatasetJoin(
                    alias = "cr",
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                        DatasetJoinKey("inv.aggregate_id", "cr.aggregate_id"),
                    ),
                    kind = kind,
                    accessMode = accessMode,
                ),
            ),
        )
    }

    /** Invoices beside what the lines of their credits add up to: the rollup expands an array, not the dataset. */
    private fun rolledUp() = invoices().copy(
        rollups = listOf(
            DatasetRollup(
                alias = "cr",
                sourceId = CREDIT_ID,
                unnests = listOf(DatasetUnnest("cl", "cr.state.lines")),
                groupBy = listOf(
                    DatasetRollupKey("tenant_id", "cr.tenant_id"),
                    DatasetRollupKey("item_id", "cl.originalItemId"),
                ),
                metrics = listOf(DatasetRollupMetric("amount", DatasetRollupFunction.SUM, from = "cl.amount")),
            ),
        ),
        joins = listOf(
            DatasetJoin(
                alias = "cr",
                on = listOf(
                    DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                    DatasetJoinKey("inv.aggregate_id", "cr.item_id"),
                ),
                kind = DatasetJoinKind.LEFT,
            ),
        ),
    )

    private fun refusal(vararg unread: String, join: String = ""): String =
        "The identity column row_id reads nothing of the unnests ${unread.toList()}, whose every element is a row of " +
            "its own, so it names several rows: ${join}include in row_id a value of each that is never null, such " +
            "as ifNull(toString(${unread.first()}.id), ''), or drop identity."

    private fun invalid(definition: DatasetDefinition, from: Map<String, SourceState?> = sources) =
        DatasetBinder.bind(definition, from) as DatasetBinder.Result.Invalid

    @TestFactory
    fun `an identity that reads nothing of an unnest is refused`() = listOf(
        Triple("the parent alone", invoices(ITEM), refusal("item")),
        Triple("the parent alone of a chain", invoices(ITEM, TAG), refusal("item", "tag")),
        Triple(
            "the leaf of a chain alone",
            invoices(ITEM, TAG, rowId = rowId("concat(inv.aggregate_id, ':', ifNull(toString(tag.code), ''))")),
            refusal("item"),
        ),
        Triple(
            "one of two siblings",
            siblings(rowId("concat(inv.aggregate_id, ':', ifNull(toString(item.id), ''))")),
            refusal("adj"),
        ),
        Triple(
            "an unnest of a source a LEFT join masks",
            withCredits(LINE),
            refusal("line", join = MASKED),
        ),
        Triple(
            "a chain of a source a LEFT join masks, which is named once",
            withCredits(DatasetUnnest("batch", "cr.state.batches"), DatasetUnnest("bline", "batch.lines")),
            refusal("batch", "bline", join = MASKED),
        ),
        Triple(
            "an unnest of a source an INNER join does not mask",
            withCredits(LINE, kind = DatasetJoinKind.INNER),
            refusal("line"),
        ),
    ).map { (label, definition, message) ->
        dynamicTest(label) {
            val refused = invalid(definition)
            refused.problems.assert().containsExactly(message)
            refused.absent.assert().isFalse()
        }
    }

    @Test
    fun `the refusal says what to read, and which join to change first`() {
        invalid(invoices(ITEM)).problems.assert().containsExactly(
            "The identity column row_id reads nothing of the unnests [item], whose every element is a row of its " +
                "own, so it names several rows: include in row_id a value of each that is never null, such as " +
                "ifNull(toString(item.id), ''), or drop identity.",
        )
        invalid(withCredits(LINE)).problems.assert().containsExactly(
            "The identity column row_id reads nothing of the unnests [line], whose every element is a row of its " +
                "own, so it names several rows: join [cr] as INNER or with accessMode RESTRICT, and include in " +
                "row_id a value of each that is never null, such as ifNull(toString(line.id), ''), or drop identity.",
        )
    }

    @TestFactory
    fun `an identity that reads every unnest, or none that adds rows, is bound`() = listOf(
        "the parent and its element" to
            invoices(ITEM, rowId = rowId("concat(inv.aggregate_id, ':', ifNull(toString(item.id), ''))")),
        "the element alone" to invoices(ITEM, rowId = DatasetColumn("row_id", from = "item.id")),
        "every unnest of a chain" to invoices(
            ITEM,
            TAG,
            rowId = rowId(
                "concat(inv.aggregate_id, ':', ifNull(toString(item.id), ''), ':', ifNull(toString(tag.code), ''))",
            ),
        ),
        "both siblings" to siblings(
            rowId(
                "concat(inv.aggregate_id, ':', ifNull(toString(item.id), ''), ':', ifNull(toString(adj.itemId), ''))",
            ),
        ),
        "an unnest of a source joined with RESTRICT, as the refusal advises" to withCredits(
            LINE,
            rowId = rowId("concat(inv.aggregate_id, ':', ifNull(toString(line.id), ''))"),
            accessMode = JoinAccessMode.RESTRICT,
        ),
        "no identity" to invoices(ITEM, TAG, rowId = null),
        "unnests of a rollup alone" to rolledUp(),
        "no unnest" to invoices(),
    ).map { (label, definition) ->
        dynamicTest(label) {
            val result = DatasetBinder.bind(definition, sources)
            result.assert().describedAs("$result").isInstanceOf(DatasetBinder.Result.Bound::class.java)
        }
    }

    @TestFactory
    fun `a source that is absent does not hide the refusal`() = listOf(
        Triple("the subject the unnest reads", invoices(ITEM), INVOICE_ID),
        Triple("the joined source the unnest reads", withCredits(LINE), CREDIT_ID),
        Triple("a source the unnest does not read", withCredits(ITEM), CREDIT_ID),
    ).map { (label, definition, absentId) ->
        dynamicTest(label) {
            val today = sources + (absentId to null)
            val refused = invalid(definition, today)
            refused.absent.assert().isFalse()
            refused.problems.assert().contains(refusal(definition.unnests.single().alias))
            // Without an identity nothing is wrong but the absence, which may pass.
            invalid(definition.copy(identity = null), today).absent.assert().isTrue()
        }
    }

    @Test
    fun `an identity that names no column or does not parse says that alone`() {
        invalid(invoices(ITEM).copy(identity = "other")).problems.assert()
            .containsExactly("other is not a column of the dataset.")
        invalid(invoices(ITEM, rowId = rowId("concat(inv.aggregate_id"))).problems.single().assert()
            .startsWith("The column row_id")
            .doesNotContain("reads nothing of the unnests")
    }

    private fun datasets() = datasetModel(
        datasetSources = DatasetSources { sources[it] },
        knownAggregates = KnownAggregates { _, _ -> false },
        datasetWarehouse = MemoryDatasetWarehouse(),
        datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
    )

    @Test
    fun `a draft with such an identity is rejected, and so is publishing one drafted before the rule`() {
        val definition = invoices(ITEM)
        aggregateSpec(datasets(), id = "billing.items", tenantId = AnalyticsCatalogContext.TENANT_ID) {
            whenCommand(DraftDataset("billing", "items", definition)) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) { message.assert().contains(refusal("item")) }
            }
        }
        aggregateSpec(datasets(), id = "billing.items", tenantId = AnalyticsCatalogContext.TENANT_ID) {
            given(DatasetDrafted("billing", "items", definition, listOf(INVOICE_ID)))
            whenCommand(PublishDataset) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) { message.assert().contains(refusal("item")) }
            }
        }
    }

    @Test
    fun `a version published before the rule stops serving when it is recompiled`() {
        val definition = invoices(ITEM)
        val compiled = DatasetCompiler.compile(definition.copy(identity = null), sources, "billing", "items", 1)
            as DatasetCompilation.Compiled
        val published = compiled.artifact.copy(identity = definition.identity)
        aggregateSpec(datasets(), id = "billing.items", tenantId = AnalyticsCatalogContext.TENANT_ID) {
            given(
                DatasetDrafted("billing", "items", definition, listOf(INVOICE_ID)),
                DatasetPublished(published, definition),
            )
            whenCommand(RecompileDataset) {
                expectEvents(DatasetNeedsRevision(listOf(refusal("item")), serving = false))
                expectState {
                    stillServing.assert().isFalse()
                    serving().assert().isNull()
                }
            }
        }
    }

    private companion object {
        val ITEM = DatasetUnnest("item", "inv.state.items")
        val TAG = DatasetUnnest("tag", "item.tags")
        val ADJUSTMENT = DatasetUnnest("adj", "inv.state.adjustments")
        val LINE = DatasetUnnest("line", "cr.state.lines")
        const val MASKED = "join [cr] as INNER or with accessMode RESTRICT, and "
    }
}
