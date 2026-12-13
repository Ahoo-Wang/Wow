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

package me.ahoo.wow.benchmark.load

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ResourcesTest {
    @Test
    fun `the topic's end offsets should be kept per partition and summed per topic`() {
        val before = Resources.kafkaOffsetsOf("wow.transfer.account.state:0:10\nwow.transfer.account.state:1:4\n")
        val after = Resources.kafkaOffsetsOf(
            "WARN some noise: from the tool\nwow.transfer.account.state:0:25\nwow.transfer.account.state:1:4\n" +
                "wow.transfer.account.state:2:3\nother:0:7\n",
        )

        after.assert().isEqualTo(
            mapOf("other" to mapOf(0 to 7L), "wow.transfer.account.state" to mapOf(0 to 25L, 1 to 4L, 2 to 3L)),
        )
        val delta = Resources.kafkaDelta(before, after)
        delta.assert().isEqualTo(
            mapOf("other" to mapOf(0 to 7L), "wow.transfer.account.state" to mapOf(0 to 15L, 1 to 0L, 2 to 3L)),
        )
        Resources.perTopic(delta).assert().isEqualTo(mapOf("other" to 7L, "wow.transfer.account.state" to 18L))
    }

    @Test
    fun `the edge and offsets readers should run beside their container under the harness's names, on the sampler CPUs when set`() {
        Resources.edgeCommand(
            "wow-e2e-bench-mongo",
            "sha256:m",
            "0,3",
            "R",
            "S",
            listOf("id1", "id2")
        ).assert().isEqualTo(
            listOf(
                "docker", "run", "--rm", "--init", "--name", "wow-e2e-bench-mongo-edge", "--cgroupns=host",
                "--network", "container:wow-e2e-bench-mongo", "--cpuset-cpus", "0,3",
                "-e", "WOW_READ=R", "--entrypoint", "sh", "sha256:m", "-c", "S", "sh", "id1", "id2",
            ),
        )
        Resources.edgeCommand("wow-e2e-bench-postgres", "sha256:p", null, "R", "S", emptyList()).assert()
            .doesNotContain("--cpuset-cpus").contains("wow-e2e-bench-postgres-edge")
        Resources.kafkaOffsetsCommand("wow-e2e-bench-kafka", "sha256:k", "15").assert().isEqualTo(
            listOf(
                "docker", "run", "--rm", "--init", "--name", "wow-e2e-bench-kafka-offsets",
                "--network", "container:wow-e2e-bench-kafka", "--cpuset-cpus", "15",
                "--entrypoint", "kafka-get-offsets", "sha256:k", "--bootstrap-server", "localhost:9092",
            ),
        )
        Resources.kafkaOffsetsCommand("wow-e2e-bench-kafka", "sha256:k", null).assert().doesNotContain("--cpuset-cpus")
    }

    @Test
    fun `the mode should be clean unless diagnostic is asked for, anything else refused by name`() {
        Resources.Mode.of(null).assert().isEqualTo(Resources.Mode.CLEAN)
        Resources.Mode.of("clean").assert().isEqualTo(Resources.Mode.CLEAN)
        Resources.Mode.of("diagnostic").assert().isEqualTo(Resources.Mode.DIAGNOSTIC)
        assertThrows<IllegalArgumentException> { Resources.Mode.of("light") }.message.assert()
            .isEqualTo("--mode is clean or diagnostic, not 'light'.")
    }

    @Test
    fun `a clean run's report should say its mode and each thing it did not read, a diagnostic one neither`() {
        val clean = mapOf("mode" to "clean", "notRead" to Resources.NOT_READ_IN_CLEAN)
        Report.notReadLines(clean).assert().hasSize(Resources.NOT_READ_IN_CLEAN.size)
            .contains("Not read in clean mode: the stores' counters each second (their series).")
            .contains(
                "Not read in clean mode: the published stream in the warm-up and the measured phase (its rates, " +
                    "series and lags there).",
            )
        Report.notReadLines(mapOf("mode" to "diagnostic")).assert().isEmpty()
    }

    @Test
    fun `a start edge read late and a container whose cgroup was not found should be anomalies by name`() {
        Resources.edgeAnomalies(9_000L, 10_000L, emptyList()).assert().isEmpty()
        val anomalies = Resources.edgeAnomalies(11_250L, 10_000L, listOf("wow-e2e-bench-kafka"))
        anomalies.assert().isEqualTo(
            listOf(
                mapOf(
                    "kind" to "start edge late",
                    "detail" to "the start edge's read finished 1.25 s after the measured clock started",
                ),
                mapOf("kind" to "container CPU not read", "detail" to "container CPU not read: wow-e2e-bench-kafka"),
            ),
        )
        Resources.edgeAnomalies(null, 10_000L, emptyList()).assert()
            .isEqualTo(listOf(mapOf("kind" to "start edge missing", "detail" to "no start edge was read")))
        Report.notReadLines(mapOf("anomalies" to anomalies)).assert().containsExactly(
            "Anomaly: the start edge's read finished 1.25 s after the measured clock started.",
            "Anomaly: container CPU not read: wow-e2e-bench-kafka.",
        )
    }
}
