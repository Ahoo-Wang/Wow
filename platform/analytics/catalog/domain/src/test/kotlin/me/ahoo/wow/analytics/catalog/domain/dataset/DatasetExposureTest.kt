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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.api.query.annotation.SensitivityLevel.CONFIDENTIAL
import me.ahoo.wow.api.query.annotation.SensitivityLevel.DISPLAY
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory

class DatasetExposureTest {
    private val published: DatasetArtifact =
        (DatasetCompiler.compile(DEFINITION, SOURCES, "shop", "orders", 1) as DatasetCompilation.Compiled).artifact

    private val read = published.ddl.substringAfter(" AS\n")

    private fun phone(sensitivity: DatasetSensitivity?) = published.copy(
        fields = published.fields.map { if (it.name == "phone") it.copy(sensitivity = sensitivity) else it },
    )

    private fun asked(values: String, what: String = "It computes") =
        published.copy(approvals = listOf("$what from the sensitive values [$values]."))

    private fun loosened(name: String, what: String, was: String, now: String, exposes: Boolean): Row {
        fun approved(lineage: String) = published.copy(approvals = listOf("The column p $what $lineage."))
        return Row(name, approved(was), approved(now), exposes)
    }

    private fun String.retyped() = replace("`o`.`amount` AS `amount`", "toString(`o`.`amount`) AS `amount`")
        .also { check(it != this) }

    private class Row(val name: String, val was: DatasetArtifact, val now: DatasetArtifact, val exposes: Boolean)

    private fun sensitivity(name: String, was: DatasetSensitivity?, now: DatasetSensitivity?, exposes: Boolean) =
        Row(name, phone(was), phone(now), exposes)

    private fun owner(sensitivity: DatasetSensitivity?, read: String = "`o`.`owner`"): DatasetArtifact {
        val line = "`o`.`owner` AS `owner_id`"
        check(line in published.ddl)
        return published.copy(
            fields = listOfNotNull(sensitivity?.let { DatasetField("owner_id", sensitivity = it) }) + published.fields,
            ddl = published.ddl.replace(line, "$read AS `owner_id`"),
        )
    }

    private val text = "toString(`o`.`owner`)"
    private val display = DatasetSensitivity(DISPLAY)
    private val confidential = DatasetSensitivity(CONFIDENTIAL)

    private val rows = listOf(
        Row(
            "a space and a tenant marked since",
            published,
            published.copy(
                fields = published.fields + listOf("space_id", "tenant_id").map { DatasetField(it, sensitivity = display) }
            ),
            true,
        ),
        Row("an owner marked since", owner(null), owner(display), true),
        Row("an owner marked since, shown by its text", owner(null), owner(display, text), true),
        Row("an owner marked higher", owner(display), owner(confidential), true),
        Row("an owner marked as before", owner(display), owner(display), false),
        Row("an owner unmarked", owner(display), owner(null), false),
        Row("an owner unmarked, shown as it is", owner(display, text), owner(null), false),
        Row("another owner", owner(display), owner(display, "`o`.`phone`"), true),
        Row("the same", published, published, false),
        Row("another title and another version", published, published.copy(title = "T", version = 2), false),
        Row("another view, the same read", published, published.copy(ddl = "CREATE VIEW v AS\n$read"), false),
        Row("another read", published, published.copy(ddl = published.ddl.replace("FINAL", "")), true),
        Row("a field published since", published, published.copy(fields = published.fields + DatasetField("x")), false),
        Row("a new approval", published, published.copy(approvals = listOf("It computes.")), true),
        Row("a value more to approve", asked("a (DISPLAY)"), asked("a (DISPLAY), b (DISPLAY)"), true),
        Row("a higher level to approve", asked("a (DISPLAY)"), asked("a (CONFIDENTIAL)"), true),
        Row("another sentence to approve", asked("a (DISPLAY)"), asked("a (DISPLAY)", "It filters"), true),
        Row("a value less to approve", asked("a (DISPLAY), b (DISPLAY)"), asked("b (DISPLAY)"), false),
        Row("a lower level to approve", asked("a.`x, y` (CONFIDENTIAL)"), asked("a.`x, y` (DISPLAY)"), false),
        Row(
            "a name that reads as two values",
            asked("o.a.x (DISPLAY), o.b (DISPLAY)"),
            asked("$TWO, o.b (DISPLAY)"),
            true
        ),
        Row("a value named twice", asked("a (CONFIDENTIAL)"), asked("a (DISPLAY), a (CONFIDENTIAL)"), true),
        loosened(
            "a lineage higher",
            "is given no protection, lower than its lineage's",
            "DISPLAY",
            "CONFIDENTIAL",
            true
        ),
        loosened(
            "a lineage lower",
            "is given no protection, lower than its lineage's",
            "CONFIDENTIAL",
            "DISPLAY",
            false
        ),
        loosened("a shorter lineage", "keeps more characters (3/4) than its lineage's", "(3/2)", "(3/0)", true),
        loosened("a longer lineage", "keeps more characters (3/4) than its lineage's", "(0/0)", "(0/4)", false),
        Row(
            "a lineage at the given level now",
            published.copy(approvals = listOf("The column p is given DISPLAY, lower than its lineage's CONFIDENTIAL.")),
            published.copy(approvals = listOf("The column p keeps more characters (3/4) than its lineage's (0/0).")),
            false,
        ),
        Row("a field read as another type", published, published.copy(ddl = published.ddl.retyped()), false),
        Row("an approval gone", published.copy(approvals = listOf("It computes.")), published, false),
        Row("another scope", published, published.copy(scope = DatasetScope(tenant = "other")), true),
        Row("a source governed since", published, published.copy(accessSources = listOf(GOVERNED)), true),
        sensitivity("marked since", null, DatasetSensitivity(DISPLAY), true),
        sensitivity("marked without a level", null, DatasetSensitivity(), false),
        sensitivity("a higher level", DatasetSensitivity(DISPLAY), DatasetSensitivity(CONFIDENTIAL), true),
        sensitivity("a lower level", DatasetSensitivity(CONFIDENTIAL), DatasetSensitivity(DISPLAY), false),
        sensitivity("a mark gone", DatasetSensitivity(CONFIDENTIAL), null, false),
        sensitivity("a shorter prefix", DatasetSensitivity(DISPLAY, 3, 4), DatasetSensitivity(DISPLAY, 1, 4), true),
        sensitivity("a shorter suffix", DatasetSensitivity(DISPLAY, 3, 4), DatasetSensitivity(DISPLAY, 3, 0), true),
        sensitivity("a longer suffix", DatasetSensitivity(DISPLAY, 3, 0), DatasetSensitivity(DISPLAY, 3, 4), false),
    )

    @TestFactory
    fun `a published version should be exposed by what its sources protect more now, and by nothing else`() =
        rows.map { row ->
            dynamicTest(row.name) {
                DatasetExposure.of(row.was, DatasetCompilation.Compiled(row.now)).isNotEmpty().assert()
                    .isEqualTo(row.exposes)
            }
        }

    /** A definition, and the reasons a version of it published by 10.0.0 holds: stored text, never to be edited here. */
    private class Stored(val name: String, val definition: DatasetDefinition, vararg val reasons: String)

    private val stored = listOf(
        Stored(
            "the values and protections of columns, filters and joins",
            DEFINITION.copy(
                joins = DEFINITION.joins.map { join ->
                    if (join.alias != "m") {
                        join
                    } else {
                        join.copy(on = join.on + DatasetJoinKey("o.phone", "m.state.customer.phone"))
                    }
                },
                columns = DEFINITION.columns + listOf(
                    DatasetColumn("both", expression = "concat(o.phone, m.state.card)"),
                    DatasetColumn("bare", from = "o.phone", sensitivity = DatasetSensitivity()),
                    DatasetColumn("shown", from = "m.state.card", sensitivity = DatasetSensitivity(DISPLAY)),
                    DatasetColumn("longer", from = "o.phone", sensitivity = DatasetSensitivity(DISPLAY, 3, 4)),
                ),
                filters = DEFINITION.filters + "o.phone != ''",
            ),
            "The join of m keys on the sensitive values [o.phone (DISPLAY), m.state.customer.phone (DISPLAY)].",
            "The column both computes from the sensitive values [o.phone (DISPLAY), m.state.card (CONFIDENTIAL)].",
            "The column bare is given no protection, lower than its lineage's DISPLAY.",
            "The column shown is given DISPLAY, lower than its lineage's CONFIDENTIAL.",
            "The column longer keeps more characters (3/4) than its lineage's (3/0).",
            "The filter 2 reads the sensitive values [o.phone (DISPLAY)].",
        ),
        Stored(
            "a rollup's metric, filter and group key",
            DEFINITION.copy(
                rollups = listOf(
                    DatasetRollup(
                        "w",
                        ORDERS_ID,
                        groupBy = listOf(
                            DatasetRollupKey("tenant", "w.tenant"),
                            DatasetRollupKey("member", "w.member_id"),
                            DatasetRollupKey("phone", "w.phone"),
                        ),
                        metrics = listOf(DatasetRollupMetric("last", DatasetRollupFunction.MAX, "w.phone")),
                        filters = listOf("w.phone != ''"),
                    ),
                ),
                joins = DEFINITION.joins + DatasetJoin(
                    "w",
                    on = listOf(DatasetJoinKey("o.tenant", "w.tenant"), DatasetJoinKey("o.member_id", "w.member")),
                    kind = DatasetJoinKind.LEFT,
                ),
                identity = null,
            ),
            "The rollup w metric last aggregates sensitive values [w.phone (DISPLAY)].",
            "The rollup w filter 1 reads the sensitive values [w.phone (DISPLAY)].",
            "The join of w leaves out the rollup's groupBy keys [phone], which repeats the subject's rows.",
            "The rollup w groupBy phone reads the sensitive values [w.phone (DISPLAY)].",
        ),
        Stored(
            "an unnested document",
            DEFINITION.copy(unnests = listOf(DatasetUnnest("line", "o.phone"))),
            "The unnest line expands the sensitive values [o.phone (DISPLAY)].",
        ),
        Stored(
            "a join without its policy, which is read as plain text",
            DEFINITION.copy(
                joins = DEFINITION.joins.map {
                    if (it.alias == "m") it.copy(accessMode = JoinAccessMode.REFERENCE_ONLY) else it
                },
                columns = DEFINITION.columns.filter { it.name != "member_phone" },
            ),
            "The join of m exempts row-level access policy (REFERENCE_ONLY) on shop.member.",
        ),
    )

    @TestFactory
    fun `the reasons a version was published with should cover those of its definition today`() = stored.map { row ->
        dynamicTest(row.name) {
            val today = when (val compiled = DatasetCompiler.compile(row.definition, SOURCES, "shop", "orders", 1)) {
                is DatasetCompilation.Compiled -> compiled.artifact
                is DatasetCompilation.Invalid -> error(compiled.problems)
            }
            today.approvals.size.assert().describedAs("%s", today.approvals).isEqualTo(row.reasons.size)
            DatasetExposure.of(today.copy(approvals = row.reasons.toList()), DatasetCompilation.Compiled(today))
                .assert().isEmpty()
        }
    }

    private companion object {
        const val TWO = "o.a.`x (DISPLAY), o.b` (DISPLAY)"
        val GOVERNED = PublishedDatasetAccessSource(alias = "m", context = "shop", aggregate = "member")
    }
}
