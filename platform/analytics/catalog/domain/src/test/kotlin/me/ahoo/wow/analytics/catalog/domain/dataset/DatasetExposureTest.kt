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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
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

    private val rows = listOf(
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

    private companion object {
        const val TWO = "o.a.`x (DISPLAY), o.b` (DISPLAY)"
        val GOVERNED = PublishedDatasetAccessSource(alias = "m", context = "shop", aggregate = "member")
    }
}
