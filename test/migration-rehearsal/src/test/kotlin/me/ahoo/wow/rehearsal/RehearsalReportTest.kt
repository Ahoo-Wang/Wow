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

package me.ahoo.wow.rehearsal

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Verifies `rehearsal/report.py` rendering for `MODE=bench` (#9072). */
class RehearsalReportTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `MODE=bench Image column reports A or B for bench runs and B for sweeps and groups`() {
        val reportScript = File("rehearsal/report.py").absoluteFile
        reportScript.exists().assert().describedAs("report.py at ${reportScript.path}").isTrue()
        val steps = listOf(
            """{"step":"jvms","startMs":0,"millis":10,"exit":0,"data":{"v10":"25"}}""",
            """{"step":"seed","startMs":0,"millis":10,"exit":0,"data":{"orders":100,"carts":50}}""",
            """{"step":"ninex-seeded","startMs":0,"millis":10,"exit":0,"data":{"orders":100,"carts":50,"views":10}}""",
            """{"step":"check","startMs":0,"millis":10,"exit":0,"data":{}}""",
        ) + listOf(
            "bench-1-A",
            "bench-2-B",
            "bench-3-B",
            "bench-4-A",
            "sweep-1",
            "sweep-2",
            "sweep-4",
            "sweep-8",
            "groups-16",
            "groups-32",
        ).map { name ->
            """{"step":"$name","startMs":0,"millis":61000,"exit":0,"data":{"containerMillis":60000}}"""
        }
        tempDir.resolve("steps.jsonl").toFile().writeText(steps.joinToString("\n") + "\n")

        val process = ProcessBuilder("python3", reportScript.absolutePath, tempDir.toAbsolutePath().toString())
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor(30, TimeUnit.SECONDS).assert().isTrue()
        process.exitValue().assert().describedAs(output).isEqualTo(0)

        val expectedRows = listOf(
            "| bench-1-A | A | 61.0 s | 60.0 s |",
            "| bench-2-B | B | 61.0 s | 60.0 s |",
            "| bench-3-B | B | 61.0 s | 60.0 s |",
            "| bench-4-A | A | 61.0 s | 60.0 s |",
            "| sweep-1 | B | 61.0 s | 60.0 s |",
            "| sweep-2 | B | 61.0 s | 60.0 s |",
            "| sweep-4 | B | 61.0 s | 60.0 s |",
            "| sweep-8 | B | 61.0 s | 60.0 s |",
            "| groups-16 | B | 61.0 s | 60.0 s |",
            "| groups-32 | B | 61.0 s | 60.0 s |",
        )
        expectedRows.forEach { row ->
            output.assert().contains(row)
        }
    }
}
