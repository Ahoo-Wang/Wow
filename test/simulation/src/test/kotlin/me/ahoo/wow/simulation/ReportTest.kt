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

package me.ahoo.wow.simulation

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** What a failing run leaves to read: on a real run of seed 1, given a violation it did not break. */
class ReportTest {
    @TempDir
    lateinit var dir: File

    private val run = SimRun.run(Tape.random(1))
    private val first = run.history.all.first()
    private val failing =
        RunResult(run.workload, run.history, listOf(Violation("I9", "made up", listOf(first))), run.read)

    @Test
    fun `a run knows which invariants it broke`() {
        failing.broke("I9").assert().isTrue()
        failing.broke("I1").assert().isFalse()
        run.violations.assert().isEmpty()
    }

    @Test
    fun `the report holds the violation, the tape that replays it, the scenario and the history`() {
        val written = Report.write(File(dir, "seed-1"), 1, failing)
        File(written, "violation.txt").readText().assert().isEqualTo("seed 1\nI9: made up\n  $first\n")
        Tape.parse(File(written, "tape.txt").readText()).toString().assert().isEqualTo(run.read.joinToString(","))
        val scenario = File(written, "scenario.txt").readLines()
        scenario.assert().isEqualTo(Report.scenario(failing))
        scenario.first().assert().isEqualTo(run.workload.topology.toString())
        scenario.assert().contains("--- run ---")
        File(written, "history.txt").readLines().assert().isEqualTo(run.history.lines())
    }
}
