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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.CREDIT_ID
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.INVOICE_ID
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.creditSource
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.invoiceSource
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.typedSource
import org.junit.jupiter.api.Test

/**
 * Contract tests for unnest declaration ordering, reserved scope-name collision guards, and typed rollup join keys.
 */
class DatasetRollupJoinAndOrderingTest {
    @Test
    fun `unnest aliases cannot use reserved scope names in outer queries or rollups`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource())
        val scopeOuter = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            unnests = listOf(DatasetUnnest("tenant_id", "inv.state.items")),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")),
        )
        (DatasetBinder.bind(scopeOuter, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("reserved scope name tenant_id")

        val scopeRollup = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            rollups = listOf(
                DatasetRollup(
                    alias = "cr",
                    sourceId = CREDIT_ID,
                    unnests = listOf(DatasetUnnest("owner_id", "cr.state.lines")),
                    groupBy = listOf(DatasetRollupKey("tenant_id", "cr.tenant_id")),
                    metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                ),
            ),
            joins = listOf(
                DatasetJoin("cr", listOf(DatasetJoinKey("inv.tenant_id", "cr.tenant_id")), DatasetJoinKind.LEFT),
            ),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")),
        )
        (DatasetBinder.bind(scopeRollup, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("reserved scope name owner_id")
    }

    @Test
    fun `out-of-order and self-referencing unnests fail closed in both outer queries and rollups`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource())
        val outerChildFirst = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            unnests = listOf(DatasetUnnest("tag", "item.tags"), DatasetUnnest("item", "inv.state.items")),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id"), DatasetColumn("code", from = "tag.code")),
            filters = listOf("tag.code = 'A'"),
        )
        val outerSelf = outerChildFirst.copy(
            unnests = listOf(DatasetUnnest("item", "item.tags")),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")),
            filters = emptyList(),
        )
        val rollupChildFirst = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            rollups = listOf(
                DatasetRollup(
                    alias = "cr",
                    sourceId = CREDIT_ID,
                    unnests = listOf(DatasetUnnest("bline", "batch.lines"), DatasetUnnest("batch", "cr.state.batches")),
                    groupBy = listOf(DatasetRollupKey("tenant_id", "cr.tenant_id")),
                    metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                ),
            ),
            joins = listOf(
                DatasetJoin("cr", listOf(DatasetJoinKey("inv.tenant_id", "cr.tenant_id")), DatasetJoinKind.INNER),
            ),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id"), DatasetColumn("cnt", from = "cr.cnt")),
        )
        val rollupSelf = rollupChildFirst.copy(
            rollups = listOf(
                rollupChildFirst.rollups.single().copy(unnests = listOf(DatasetUnnest("cl", "cl.lines"))),
            ),
        )
        listOf(outerChildFirst, outerSelf, rollupChildFirst, rollupSelf).forEach { def ->
            val invalid = DatasetBinder.bind(def, sources) as DatasetBinder.Result.Invalid
            invalid.absent.assert().isFalse()
            invalid.problems.joinToString().assert().contains("earlier unnest")
        }
    }

    @Test
    fun `join keys cast non-text JSON rollup keys via nullIf toString only when paired with text`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource())
        val mixedRollupKeys = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            unnests = listOf(DatasetUnnest("item", "inv.state.items")),
            rollups = listOf(
                DatasetRollup(
                    alias = "cr_int",
                    sourceId = CREDIT_ID,
                    unnests = listOf(DatasetUnnest("cl1", "cr_int.state.lines")),
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "cr_int.tenant_id"),
                        DatasetRollupKey("qty_key", "cl1.qty"),
                    ),
                    metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                ),
                DatasetRollup(
                    alias = "cr_dec",
                    sourceId = CREDIT_ID,
                    unnests = listOf(DatasetUnnest("cl2", "cr_dec.state.lines")),
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "cr_dec.tenant_id"),
                        DatasetRollupKey("amt_key", "cl2.amount"),
                    ),
                    metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "cr_int",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "cr_int.tenant_id"),
                        DatasetJoinKey("inv.aggregate_id", "cr_int.qty_key"),
                    ),
                ),
                DatasetJoin(
                    alias = "cr_dec",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "cr_dec.tenant_id"),
                        DatasetJoinKey("item.sku", "cr_dec.amt_key"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("id", from = "inv.aggregate_id"),
                DatasetColumn("int_cnt", from = "cr_int.cnt"),
                DatasetColumn("dec_cnt", from = "cr_dec.cnt"),
            ),
        )
        val mixedCompiled = DatasetCompiler.compile(mixedRollupKeys, sources, "billing", "rollup_mixed_key", 1)
            as DatasetCompilation.Compiled
        mixedCompiled.artifact.select.assert()
            .contains("`inv`.`aggregate_id` = nullIf(toString(`cr_int`.`qty_key`), '')")
            .contains("nullIf(JSONExtractString(`item`, 'sku'), '') = nullIf(toString(`cr_dec`.`amt_key`), '')")
    }

    @Test
    fun `join keys keep typed rollup keys native when paired with non-text columns`() {
        val decSourceId = DatasetFixtures.id("billing__dec__state")
        val decSource = typedSource(
            table = "billing__dec__state",
            aggregate = "dec",
            declaredPaths = emptyList(),
            pathTypes = emptyList(),
            extraCols = listOf(SourceColumn("phys_amt", "Decimal(18, 2)")),
        )
        val sameTypeJoin = DatasetDefinition(
            sources = listOf(DatasetSource("d", decSourceId)),
            subject = "d",
            rollups = listOf(
                DatasetRollup(
                    alias = "cr_dec",
                    sourceId = CREDIT_ID,
                    unnests = listOf(DatasetUnnest("cl2", "cr_dec.state.lines")),
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "cr_dec.tenant_id"),
                        DatasetRollupKey("amt_key", "cl2.amount"),
                    ),
                    metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "cr_dec",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("d.tenant_id", "cr_dec.tenant_id"),
                        DatasetJoinKey("d.phys_amt", "cr_dec.amt_key"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("id", from = "d.aggregate_id"), DatasetColumn("cnt", from = "cr_dec.cnt")),
        )
        val sameCompiled = DatasetCompiler.compile(
            sameTypeJoin,
            mapOf(decSourceId to decSource, CREDIT_ID to creditSource()),
            "billing",
            "rollup_same_dec",
            1,
        ) as DatasetCompilation.Compiled
        sameCompiled.artifact.select.assert()
            .contains("`d`.`phys_amt` = `cr_dec`.`amt_key`")
            .doesNotContain("toString(`cr_dec`.`amt_key`)")
    }
}
