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
 * them identically under every JVM default locale (#9097, #7955).
 */
@ResourceLock(Resources.LOCALE)
class ProgressLocaleTest {
    private val aggregate = NineXAggregate("example-service", "order")

    @Test
    fun `import, comparison, reservation, snapshot and export lines keep ASCII decimal digits in every default locale`() {
        val cases = importAndExportCases() +
            compareCases() +
            reservationImportCases() +
            reservationCompareCases() +
            snapshotCases()
        val before = Locale.getDefault()
        try {
            for (locale in LOCALES) {
                Locale.setDefault(locale)
                val tag = locale.toLanguageTag()
                for ((render, expected) in cases) {
                    render().assert().describedAs(tag).isEqualTo(expected)
                }
            }
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun `formatEtaDuration formats seconds, minutes and hours cleanly`() {
        formatEtaDuration(-5).assert().isEqualTo("0s")
        formatEtaDuration(0).assert().isEqualTo("0s")
        formatEtaDuration(45).assert().isEqualTo("45s")
        formatEtaDuration(125).assert().isEqualTo("2m 5s")
        formatEtaDuration(7_380).assert().isEqualTo("2h 3m")
    }

    private fun importAndExportCases(): List<Pair<() -> String, String>> {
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
        val exportDone = ExportProgress(
            context = "example-service",
            exported = 30,
            already = 10,
            elapsedMillis = 2_000,
            done = true,
        )
        return listOf(
            importDone::render to
                "example-service.order done: 2 instances, 30 streams imported, 10 skipped, 40 events, " +
                "1 request ids rewritten, 20.0 streams/s in 2.0 s; " +
                "worker time: read 9.x 1.2 s, convert 0.3 s, append 4.5 s, checkpoints 0.0 s",
            exportDone::render to
                "example-service done: 30 streams exported to 9.x, 10 already there, 20.0 streams/s",
        )
    }

    private fun compareCases(): List<Pair<() -> String, String>> {
        val comparison = ComparisonReport(
            aggregate = aggregate,
            instances = 4,
            snapshots = 3,
            compared = 3,
            differing = 0,
            kinds = emptyMap(),
            done = true,
            elapsedMillis = 2_000,
            phases = ComparePhases(
                readNineXMillis = 400,
                readLogMillis = 800,
                compareMillis = 700,
                checkpointMillis = 100,
            ),
        )
        val comparisonInProgress = ComparisonReport(
            aggregate = aggregate,
            instances = 4,
            snapshots = 2,
            compared = 2,
            differing = 0,
            kinds = emptyMap(),
            done = false,
            elapsedMillis = 1_000,
            total = 4,
            handledInRun = 2,
        )
        return listOf(
            comparison::render to
                "example-service.order compared: 3 of 4 instances have a 9.x snapshot (75.0%), 3 compared, 0 differ, " +
                "1.5 snapshots/s in 2.0 s; worker time: read 9.x 0.4 s, read log 0.8 s, compare 0.7 s, checkpoints 0.1 s",
            comparisonInProgress::render to
                "example-service.order: 2 of 4 instances have a 9.x snapshot (50.0%), 2 compared, 0 differ, " +
                "2.0 snapshots/s (50.0% of 4, ETA 1s)",
        )
    }

    private fun reservationImportCases(): List<Pair<() -> String, String>> {
        val reservationInProgress = ReservationProgress(
            name = "order_no",
            imported = 100,
            already = 0,
            pending = 0,
            expired = 0,
            unresolved = 0,
            done = false,
            elapsedMillis = 1_000,
            total = 400,
            handledInRun = 100,
        )
        val reservationDone = ReservationProgress(
            name = "order_no",
            imported = 400,
            already = 0,
            pending = 0,
            expired = 0,
            unresolved = 0,
            done = true,
            elapsedMillis = 4_000,
            total = 400,
            handledInRun = 400,
            phases = ReservationPhases(
                readMillis = 500,
                tenantsMillis = 800,
                lookupMillis = 1_100,
                confirmMillis = 1_400,
                checkpointMillis = 200,
            ),
        )
        return listOf(
            reservationInProgress::render to
                "PrepareKey order_no reservations: 100 keys, 100 imported, 0 already there, 0 pending and 0 expired " +
                "skipped, 0 without an owner, 100.0 keys/s (25.0% of 400, ETA 3s)",
            reservationDone::render to
                "PrepareKey order_no reservations done: 400 keys, 400 imported, 0 already there, 0 pending and 0 expired " +
                "skipped, 0 without an owner, 100.0 keys/s in 4.0 s; worker time: read 9.x 0.5 s, tenants 9.x 0.8 s, " +
                "lookup V10 1.1 s, confirm V10 1.4 s, checkpoints 0.2 s",
        )
    }

    private fun reservationCompareCases(): List<Pair<() -> String, String>> {
        val reservationCompareInProgress = ReservationComparisonResult(
            name = "order_no",
            compared = 50,
            differ = 0,
            unresolved = 0,
            elapsedMillis = 1_000,
            total = 400,
            walked = 50,
            done = false,
        )
        val reservationCompareDone = ReservationComparisonResult(
            name = "order_no",
            compared = 400,
            differ = 0,
            unresolved = 0,
            elapsedMillis = 2_000,
            total = 400,
            walked = 400,
            done = true,
        )
        return listOf(
            reservationCompareInProgress::render to
                "PrepareKey order_no comparing: 50 keys, 50 confirmed, 0 differ, 0 of them without an owner, " +
                "50.0 keys/s (12.5% of 400, ETA 7s)",
            reservationCompareDone::render to
                "PrepareKey order_no compared: 400 confirmed keys, 0 differ, 0 of them without an owner; 0 imported " +
                "keys no longer confirmed to their owner in 9.x, 200.0 keys/s in 2.0 s",
        )
    }

    private fun snapshotCases(): List<Pair<() -> String, String>> {
        val snapshotInProgress = SnapshotProgress(
            aggregate = aggregate,
            written = 50,
            skipped = 0,
            done = false,
            elapsedMillis = 2_000,
            total = 200,
            handledInRun = 50,
        )
        val snapshotDone = SnapshotProgress(
            aggregate = aggregate,
            written = 200,
            skipped = 0,
            done = true,
            elapsedMillis = 8_000,
            total = 200,
            handledInRun = 200,
            phases = SnapshotPhases(
                idsMillis = 400,
                readMillis = 2_500,
                replayMillis = 1_200,
                saveMillis = 2_300,
                stampMillis = 1_500,
                checkpointMillis = 100,
            ),
        )
        return listOf(
            snapshotInProgress::render to
                "example-service.order snapshots: 50 instances, 50 V10 snapshots written, 0 already there, " +
                "25.0 instances/s (25.0% of 200, ETA 6s)",
            snapshotDone::render to
                "example-service.order snapshots done: 200 instances, 200 V10 snapshots written, 0 already there, " +
                "25.0 instances/s in 8.0 s; worker time: read 9.x ids 0.4 s, read log 2.5 s, replay 1.2 s, " +
                "save snapshot 2.3 s, stamp 1.5 s, checkpoints 0.1 s",
        )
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
