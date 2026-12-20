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
import me.ahoo.wow.manifest.tools.HistoryRows.READABLE
import me.ahoo.wow.manifest.tools.HistoryRows.Row
import me.ahoo.wow.manifest.tools.HistoryRows.SAME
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
import java.util.function.Consumer

/**
 * `-Pwow.manifest.discardHistory`, the person's word that the history a change leaves unreadable is given up
 * (#8431): the one way such a change is recorded, on any version, each one told by its path to the build's log and to
 * the report. It does not stand for `-Pwow.manifest.allowBreaking`: a client's break within the line still needs that.
 * The classification beneath: each stored row is unreadable at its path, and no client's break alone is.
 */
class DiscardHistoryTest {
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

    /** Records with the flags given, and returns what the record told the build's log. */
    private fun record(allowBreaking: Boolean = false, discardHistory: Boolean = true): List<String> {
        val warned = mutableListOf<String>()
        ManifestTools.recordBaseline(
            current,
            baseline,
            allowBreaking,
            recordReport,
            OWNER,
            discardHistory = discardHistory,
            warn = Consumer { warned += it },
        )
        return warned
    }

    private fun table(rows: List<Row>, test: (Row, String) -> Unit): List<DynamicTest> =
        rows.flatMap { row -> VERSIONS.map { version -> dynamicTest("$row, at $version") { test(row, version) } } }

    @TestFactory
    fun `each stored row should be unreadable, a name the kernel reads alike no change, a client's break not`():
        List<DynamicTest> =
        (STORED + BOTH).map { row ->
            dynamicTest("$row") {
                val report = ManifestCompatibility.compare(row.baseline, row.manifest)
                report.unreadable.map { it.path }.assert().contains(row.path)
                report.failed.assert().isTrue()
            }
        } + SAME.map { row ->
            dynamicTest("$row") {
                val report = ManifestCompatibility.compare(row.baseline, row.manifest)
                report.changes.filter { it.kind != ChangeKind.ADDITIVE }.assert().isEmpty()
                report.failed.assert().isFalse()
            }
        } + (WIRE + READABLE).map { row ->
            dynamicTest("$row") {
                val report = ManifestCompatibility.compare(row.baseline, row.manifest)
                report.unreadable.assert().isEmpty()
                report.breaking.map { it.path }.assert().contains(row.path)
                report.failed.assert().isTrue()
            }
        }

    @TestFactory
    fun `discardHistory alone should record a change that leaves the history unreadable, and say so`() =
        table(STORED) { row, version ->
            given(row, version)
            val warned = record()
            warned.joinToString("\n").assert()
                .contains("With -Pwow.manifest.discardHistory: recorded ${row.path}: ", row.fix)
            recordReport.readText().assert()
                .contains("With -Pwow.manifest.discardHistory: recorded ${row.path}: ", row.fix)
            ManifestTools.checkCompatibility(baseline, current, report, OWNER)
        }

    @TestFactory
    fun `discardHistory alone should not record a client's break within the line`() =
        table(BOTH + WIRE) { row, version ->
            given(row, version)
            if (version == "10.1.0") {
                assertThrows<IllegalStateException> { record() }.message.assert().contains(
                    "$OWNER refuses to record ",
                    " breaking change(s) within its compatibility line 10 (version 10.1.0):\n",
                    "  - ${row.path}: ",
                ).doesNotContain("unreadable")
                Baseline.read(baseline).assert().isEqualTo(Baseline.of(row.baseline, 10))
                // With the other flag too, each says what it gave up.
                val warned = record(allowBreaking = true)
                recordReport.readText().assert().contains("With -Pwow.manifest.allowBreaking: recorded ")
                if (row in BOTH) {
                    warned.joinToString("\n").assert()
                        .contains("With -Pwow.manifest.discardHistory: recorded ${row.path}: ", row.fix)
                    recordReport.readText().assert()
                        .contains("With -Pwow.manifest.discardHistory: recorded ${row.path}: ", row.fix)
                }
            } else {
                record()
            }
            ManifestTools.checkCompatibility(baseline, current, report, OWNER)
        }

    @TestFactory
    fun `without the flag the update should refuse what the flag would record`() = table(STORED) { row, version ->
        given(row, version)
        assertThrows<IllegalStateException> { record(discardHistory = false) }.message.assert()
            .contains("record it with -Pwow.manifest.discardHistory.")
        Baseline.read(baseline).assert().isEqualTo(Baseline.of(row.baseline, 10))
    }
}
