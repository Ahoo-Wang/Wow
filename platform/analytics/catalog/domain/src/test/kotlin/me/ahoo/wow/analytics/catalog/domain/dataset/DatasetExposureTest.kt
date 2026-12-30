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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReadUse
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitiveValue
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

    private fun asked(
        vararg values: DatasetSensitiveValue,
        use: DatasetReadUse = DatasetReadUse.COLUMN,
        name: String = "p",
        rollup: String? = null,
    ) = published.copy(approvals = listOf(DatasetApproval.SensitiveRead(use, name, rollup, values.toList())))

    private fun lowered(
        given: DatasetSensitivity,
        lineage: DatasetSensitivity,
        column: String = "p",
    ) = published.copy(approvals = listOf(DatasetApproval.ProtectionLowered(column, given, lineage)))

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
    private val redacted = DatasetSensitivity(DISPLAY, redact = true)
    private val none = DatasetSensitivity()
    private val aDisplay = DatasetSensitiveValue("a", DISPLAY)
    private val aConfidential = DatasetSensitiveValue("a", CONFIDENTIAL)
    private val bDisplay = DatasetSensitiveValue("b", DISPLAY)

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
        Row("a new approval", published, asked(aDisplay), true),
        Row("a value more to approve", asked(aDisplay), asked(aDisplay, bDisplay), true),
        Row("a higher level to approve", asked(aDisplay), asked(aConfidential), true),
        Row(
            "another use to approve",
            asked(aDisplay, use = DatasetReadUse.COLUMN),
            asked(aDisplay, use = DatasetReadUse.FILTER),
            true
        ),
        Row("another name to approve", asked(aDisplay, name = "p"), asked(aDisplay, name = "q"), true),
        Row("a value less to approve", asked(aDisplay, bDisplay), asked(bDisplay), false),
        Row(
            "a lower level to approve",
            asked(DatasetSensitiveValue("a.`x, y`", CONFIDENTIAL)),
            asked(DatasetSensitiveValue("a.`x, y`", DISPLAY)),
            false,
        ),
        Row(
            "a name that reads as two values",
            asked(DatasetSensitiveValue("o.a.x", DISPLAY), DatasetSensitiveValue("o.b", DISPLAY)),
            asked(DatasetSensitiveValue("o.a.`x (DISPLAY), o.b`", DISPLAY), DatasetSensitiveValue("o.b", DISPLAY)),
            true,
        ),
        Row("a lineage higher", lowered(none, display), lowered(none, confidential), true),
        Row("a lineage lower", lowered(none, confidential), lowered(none, display), false),
        Row(
            "a shorter lineage",
            lowered(DatasetSensitivity(DISPLAY, 3, 4), DatasetSensitivity(DISPLAY, 3, 2)),
            lowered(DatasetSensitivity(DISPLAY, 3, 4), DatasetSensitivity(DISPLAY, 3, 0)),
            true,
        ),
        Row(
            "a longer lineage",
            lowered(DatasetSensitivity(DISPLAY, 3, 4), DatasetSensitivity(DISPLAY, 0, 0)),
            lowered(DatasetSensitivity(DISPLAY, 3, 4), DatasetSensitivity(DISPLAY, 0, 4)),
            false,
        ),
        Row(
            "a lineage at the given level now",
            lowered(DatasetSensitivity(DISPLAY, 3, 4), DatasetSensitivity(CONFIDENTIAL, 0, 0)),
            lowered(DatasetSensitivity(DISPLAY, 3, 4), DatasetSensitivity(DISPLAY, 0, 0)),
            false,
        ),
        Row(
            "a lineage mask tightened while level stayed higher",
            lowered(DatasetSensitivity(DISPLAY, 3, 4), DatasetSensitivity(CONFIDENTIAL, 3, 0)),
            lowered(DatasetSensitivity(DISPLAY, 3, 4), DatasetSensitivity(CONFIDENTIAL, 0, 0)),
            true,
        ),
        Row(
            "a policy exemption unchanged",
            published.copy(approvals = listOf(DatasetApproval.PolicyExempted("m", "shop.member"))),
            published.copy(approvals = listOf(DatasetApproval.PolicyExempted("m", "shop.member"))),
            false,
        ),
        Row(
            "a policy exemption on another aggregate",
            published.copy(approvals = listOf(DatasetApproval.PolicyExempted("m", "shop.member"))),
            published.copy(approvals = listOf(DatasetApproval.PolicyExempted("m", "crm.customer"))),
            true,
        ),
        Row(
            "omitted rollup keys changed",
            published.copy(approvals = listOf(DatasetApproval.RollupKeysOmitted("w", listOf("phone")))),
            published.copy(approvals = listOf(DatasetApproval.RollupKeysOmitted("w", listOf("phone", "region")))),
            true,
        ),
        Row("a field read as another type", published, published.copy(ddl = published.ddl.retyped()), false),
        Row("an approval gone", asked(aDisplay), published, false),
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
        sensitivity("redacted since", DatasetSensitivity(DISPLAY, 3, 4), redacted, true),
        sensitivity("redacted since, where nothing was kept", display, redacted, true),
        sensitivity("redacted as before", redacted, redacted, false),
        sensitivity("redacted no more", redacted, display, false),
        sensitivity("a higher level, redacted no more", redacted, confidential, true),
        Row(
            "a lineage redacted since",
            lowered(DatasetSensitivity(DISPLAY, 3, 4), display),
            lowered(DatasetSensitivity(DISPLAY, 3, 4), redacted),
            true,
        ),
        Row(
            "a lineage redacted no more",
            lowered(DatasetSensitivity(DISPLAY, 3, 4), redacted),
            lowered(DatasetSensitivity(DISPLAY, 3, 4), display),
            false,
        ),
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
        val GOVERNED = PublishedDatasetAccessSource(alias = "m", context = "shop", aggregate = "member")
    }
}
