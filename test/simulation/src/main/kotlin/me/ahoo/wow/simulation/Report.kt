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

import java.io.File

/**
 * What a failing run leaves for whoever reads it, in [dir]: the violations with their evidence (`violation.txt`), the
 * shrunk tape that replays the run (`tape.txt`), the run as a scenario (`scenario.txt`: the workload, then every fault
 * and every seam that drew a latency or yields, in order), and the whole history (`history.txt`, one event a line).
 */
object Report {
    fun write(dir: File, seed: Long, result: RunResult): File {
        dir.mkdirs()
        File(dir, "violation.txt").writeText(
            "seed $seed\n" + result.violations.joinToString("\n\n") { it.toString() } + "\n",
        )
        File(dir, "tape.txt").writeText(result.read.joinToString(",") + "\n")
        File(dir, "scenario.txt").writeText(scenario(result).joinToString("\n") + "\n")
        File(dir, "history.txt").writeText(result.history.lines().joinToString("\n") + "\n")
        return dir
    }

    /** The run as a reader follows it: the workload, then what the scheduler and the faults chose, in step order. */
    fun scenario(result: RunResult): List<String> =
        result.workload.describe() + "--- run ---" + result.history.all.filter {
            it is Seam || it is Fault || it is Invoke || it is Answer || it is Commit || it is IoDecide || it is TailOpen
        }.map { it.toString() }
}
