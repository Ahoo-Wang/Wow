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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.HistoryRows.BOTH
import me.ahoo.wow.manifest.tools.HistoryRows.OWNER
import me.ahoo.wow.manifest.tools.HistoryRows.PINNED
import me.ahoo.wow.manifest.tools.HistoryRows.READABLE
import me.ahoo.wow.manifest.tools.HistoryRows.Row
import me.ahoo.wow.manifest.tools.HistoryRows.STORED
import me.ahoo.wow.manifest.tools.HistoryRows.VERSIONS
import me.ahoo.wow.manifest.tools.HistoryRows.WIRE
import me.ahoo.wow.manifest.tools.HistoryRows.build
import me.ahoo.wow.manifest.tools.compat.Baseline
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * No version makes a stored fact readable (#8431): the gate refuses a change that leaves the service's own history
 * unreadable on its own line, on an open pre-release of it, on a later major and on a later major's pre-release, and
 * names what keeps the history readable before the flag for a service that has none; `-Pwow.manifest.allowBreaking`,
 * which excuses a client's break, does not record it. A client's break alone stays the major's to allow.
 */
class StoredHistoryGateTest {
    @TempDir
    lateinit var directory: File

    private val baseline by lazy { File(directory, "manifest/baseline.json") }
    private val current by lazy { File(directory, "build/manifest.json") }
    private val report by lazy { File(directory, "build/report.txt") }
    private val recordReport by lazy { File(directory, "build/record.txt") }

    private fun given(row: Row, version: String) {
        Baseline.of(row.baseline, 10).write(baseline)
        build(row.manifest, version, current)
    }

    private fun gate() = ManifestTools.checkCompatibility(baseline, current, report, OWNER)

    private fun table(rows: List<Row>, test: (Row, String) -> Unit): List<DynamicTest> =
        rows.flatMap { row -> VERSIONS.map { version -> dynamicTest("$row, at $version") { test(row, version) } } }

    @TestFactory
    fun `a change that leaves the history unreadable should fail the gate on every line and version`() =
        table(STORED + BOTH) { row, version ->
            given(row, version)
            val message = assertThrows<IllegalStateException> { gate() }.message.orEmpty()
            val refusal = message.assert().contains(
                "The Manifest of $OWNER has ",
                " change(s) that leave the service's own stored history unreadable, which no version allows:\n",
                "  - ${row.path}: ",
                row.fix,
                "Keep the history readable: retire an event the aggregate no longer has, keep a former name as an " +
                    "@Alias, raise an event's @Revision with an @Upgrade instead of changing it in place, keep an " +
                    "aggregate's and a context's name.",
                "Only if this history is given up (no store holds it, as for a service never deployed, or an " +
                    "aggregate removed on purpose), run updateWowManifestBaseline of $OWNER with " +
                    "-Pwow.manifest.discardHistory.",
            )
            // No version is offered for it; one that breaks a client too says so of that break alone.
            if (row in STORED) refusal.doesNotContain("next major version")
            // The fix first, the flag last: the failure's last word, a client's break listed before it.
            message.indexOf(row.fix).assert().isLessThan(message.indexOf("-Pwow.manifest.discardHistory"))
            message.trimEnd().assert().endsWith("with -Pwow.manifest.discardHistory.")
        }

    @TestFactory
    fun `allowBreaking alone should not record a change that leaves the history unreadable`() =
        table(STORED + BOTH) { row, version ->
            given(row, version)
            assertThrows<IllegalStateException> {
                ManifestTools.recordBaseline(current, baseline, true, recordReport, OWNER)
            }.message.assert().contains(
                "$OWNER refuses to record ",
                " change(s) that leave the service's own stored history unreadable, which no version allows:\n",
                "  - ${row.path}: ",
                row.fix,
                "record it with -Pwow.manifest.discardHistory.",
            )
            Baseline.read(baseline).assert().isEqualTo(Baseline.of(row.baseline, 10))
        }

    @TestFactory
    fun `what a stored event reads otherwise at its revision should fail on every line, and no flag record it`() =
        table(PINNED) { row, version ->
            given(row, version)
            listOf(
                "The Manifest of $OWNER has " to { gate() },
                "$OWNER refuses to record " to {
                    ManifestTools.recordBaseline(current, baseline, true, recordReport, OWNER, discardHistory = true)
                },
            ).forEach { (lead, run) ->
                assertThrows<IllegalStateException> { run() }.message.assert().contains(
                    lead,
                    " change(s) to what its stored events and scheduled commands read, which no version and no flag allows:\n",
                    "  - ${row.path}: ",
                    row.fix,
                ).doesNotContain("discardHistory")
            }
            Baseline.read(baseline).assert().isEqualTo(Baseline.of(row.baseline, 10))
        }

    @TestFactory
    fun `a client's break alone should still fail its own line, and a later major or an open pre-release record it`() =
        table(WIRE + READABLE) { row, version ->
            given(row, version)
            if (version == "10.1.0") {
                assertThrows<IllegalStateException> { gate() }.message.assert().contains(
                    "The Manifest of $OWNER has ",
                    " breaking change(s) within its compatibility line 10 (version 10.1.0):\n",
                    "  - ${row.path}: ",
                    row.fix,
                    "a break needs the service's next major version",
                ).doesNotContain("unreadable")
            } else {
                ManifestTools.recordBaseline(current, baseline, false, recordReport, OWNER)
                recordReport.readText().assert().contains(row.path).doesNotContain("UNREADABLE")
                gate()
            }
        }
}
