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

package me.ahoo.wow.migrate

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.util.Locale

/**
 * Progress, comparison and export renderers format numbers with [Locale.ROOT] so scripts (such as `report.py`) parse
 * them identically under every JVM default locale (#9097).
 */
@ResourceLock(Resources.LOCALE)
class ProgressLocaleTest {
    @Test
    fun `import, comparison and export lines keep ASCII decimal digits in every default locale`() {
        val aggregate = NineXAggregate("example-service", "order")
        val importDone = ImportProgress(
            aggregate = aggregate,
            instances = 2,
            imported = 30,
            skipped = 10,
            events = 40,
            rewritten = 1,
            elapsedMillis = 2_000,
            done = true,
            phases = ImportPhases(readMillis = 1_200, convertMillis = 300, appendMillis = 4_500, checkpointMillis = 0),
        )
        val comparison = ComparisonReport(
            aggregate = aggregate,
            instances = 4,
            snapshots = 3,
            compared = 3,
            differing = 0,
            kinds = emptyMap(),
            done = true,
        )
        val exportDone = ExportProgress(
            context = "example-service",
            exported = 30,
            already = 10,
            elapsedMillis = 2_000,
            done = true,
        )

        val expectedImport =
            "example-service.order done: 2 instances, 30 streams imported, 10 skipped, 40 events, " +
                "1 request ids rewritten, 20.0 streams/s in 2.0 s; " +
                "worker time: read 9.x 1.2 s, convert 0.3 s, append 4.5 s, checkpoints 0.0 s"
        val expectedComparison =
            "example-service.order compared: 3 of 4 instances have a 9.x snapshot (75.0%), 3 compared, 0 differ"
        val expectedExport =
            "example-service done: 30 streams exported to 9.x, 10 already there, 20.0 streams/s"

        val before = Locale.getDefault()
        try {
            for (locale in LOCALES) {
                Locale.setDefault(locale)
                val tag = locale.toLanguageTag()
                importDone.render().assert().describedAs(tag).isEqualTo(expectedImport)
                comparison.render().assert().describedAs(tag).isEqualTo(expectedComparison)
                exportDone.render().assert().describedAs(tag).isEqualTo(expectedExport)
            }
        } finally {
            Locale.setDefault(before)
        }
    }

    private companion object {
        val LOCALES = listOf(
            Locale.US,
            Locale.CHINA,
            Locale.forLanguageTag("en-DE"),
            Locale.GERMANY,
            Locale.FRANCE,
            Locale.forLanguageTag("pt-BR"),
            Locale.forLanguageTag("ar-EG"),
        )
    }
}
