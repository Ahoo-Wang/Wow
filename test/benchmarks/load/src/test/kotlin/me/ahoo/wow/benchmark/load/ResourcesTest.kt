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

    @Suppress("UNCHECKED_CAST")
    private fun runKafkaRead(runCommand: (List<String>, Long) -> CommandOutcome): Map<String, Any?> {
        val resources = Resources(
            processes = emptyMap(),
            containers = emptyList(),
            mongoContainer = null,
            postgresContainer = null,
            postgresDatabase = Resources.DEFAULT_DATABASE,
            kafkaContainer = "wow-e2e-bench-kafka",
            mode = Resources.Mode.CLEAN,
            runCommand = runCommand,
        )
        resources.prepare()
        resources.start()
        resources.stopped.set(resources.stop())
        resources.complete()
        val stores = resources.stopped.get()["stores"] as Map<String, Map<String, Any?>>
        return stores["kafkaEndOffsets"]!!
    }

    @Test
    fun `Kafka end offsets record timeout reason when end read passes its bound (#9172)`() {
        var calls = 0
        val kafka = runKafkaRead { cmd, _ ->
            when {
                cmd.take(2) == listOf("docker", "inspect") -> CommandOutcome.Ok("sha256:kafka\n")
                cmd.contains("kafka-get-offsets") -> {
                    calls++
                    if (calls == 1) {
                        CommandOutcome.Ok(
                            "wow.transfer.account.state:0:10\n"
                        )
                    } else {
                        CommandOutcome.TimedOut(60)
                    }
                }
                else -> CommandOutcome.Ok("")
            }
        }
        kafka["before"].assert().isEqualTo(mapOf("wow.transfer.account.state" to 10L))
        kafka["after"].assert().isNull()
        kafka["delta"].assert().isNull()
        kafka["deltaByPartition"].assert().isNull()
        kafka["missing"].assert().isEqualTo("end read: kafka-get-offsets did not answer within 60s")
    }

    @Test
    fun `Kafka end offsets compute delta and deltaByPartition with null missing when both reads succeed (#9172)`() {
        var calls = 0
        val kafka = runKafkaRead { cmd, _ ->
            when {
                cmd.take(2) == listOf("docker", "inspect") -> CommandOutcome.Ok("sha256:kafka\n")
                cmd.contains("kafka-get-offsets") -> {
                    calls++
                    if (calls == 1) {
                        CommandOutcome.Ok("wow.transfer.account.state:0:10\n")
                    } else {
                        CommandOutcome.Ok("wow.transfer.account.state:0:25\n")
                    }
                }
                else -> CommandOutcome.Ok("")
            }
        }
        kafka["before"].assert().isEqualTo(mapOf("wow.transfer.account.state" to 10L))
        kafka["after"].assert().isEqualTo(mapOf("wow.transfer.account.state" to 25L))
        kafka["delta"].assert().isEqualTo(mapOf("wow.transfer.account.state" to 15L))
        kafka["deltaByPartition"].assert().isEqualTo(mapOf("wow.transfer.account.state" to mapOf("0" to 15L)))
        kafka["missing"].assert().isNull()
    }

    @Test
    fun `Kafka end offsets record image inspect and command failure reasons (#9172)`() {
        var inspectCalls = 0
        val both = runKafkaRead { cmd, _ ->
            if (cmd.take(2) == listOf("docker", "inspect")) {
                inspectCalls++
                if (inspectCalls == 1) CommandOutcome.Failed("exited 1") else CommandOutcome.TimedOut(30)
            } else {
                CommandOutcome.Ok("")
            }
        }
        both["before"].assert().isNull()
        both["after"].assert().isNull()
        both["missing"].assert().isEqualTo(
            "start read: reading Kafka's image failed (exited 1); end read: reading Kafka's image did not answer within 30s",
        )

        var emptyThenFailed = 0
        val failed = runKafkaRead { cmd, _ ->
            when {
                cmd.take(2) == listOf("docker", "inspect") -> {
                    emptyThenFailed++
                    if (emptyThenFailed == 1) CommandOutcome.Ok("   \n") else CommandOutcome.Ok("sha256:kafka\n")
                }
                cmd.contains("kafka-get-offsets") -> CommandOutcome.Failed("exited 2")
                else -> CommandOutcome.Ok("")
            }
        }
        failed["missing"].assert().isEqualTo(
            "start read: reading Kafka's image returned empty; end read: kafka-get-offsets failed (exited 2)",
        )
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `missing ps end read yields null cpuSeconds and averageCores with reason instead of negative (#9173)`() {
        var psCalls = 0
        val clean = Resources(
            processes = mapOf("node-1" to 42L, "node-2" to 43L),
            containers = emptyList(),
            mongoContainer = null,
            postgresContainer = null,
            postgresDatabase = Resources.DEFAULT_DATABASE,
            kafkaContainer = null,
            mode = Resources.Mode.CLEAN,
            useProc = false,
            runCommand = { cmd, _ ->
                if (cmd.firstOrNull() == "ps") {
                    psCalls++
                    if (psCalls == 1) {
                        CommandOutcome.Ok("42 10240 00:01:30.00\n43 20480 1-00:00:10.00\nbad line\n")
                    } else {
                        CommandOutcome.TimedOut(30)
                    }
                } else {
                    CommandOutcome.Ok("")
                }
            },
        )
        clean.edge()
        Thread.sleep(20)
        clean.start()
        val cleanProcesses = clean.stop()["processes"] as Map<String, Map<String, Any?>>
        val node1 = cleanProcesses["node-1"]!!
        node1["cpuSeconds"].assert().isNull()
        node1["averageCores"].assert().isNull()
        node1["cpuMissing"].assert().isEqualTo("end read: ps did not answer within 30s")
        // What its deltas cover starts at the start edge, before the measured clock (#9871).
        (node1["fromSecond"] as Double).assert().isLessThanOrEqualTo(-0.02)
        (node1["toSecond"] as Double).assert().isGreaterThanOrEqualTo(0.0)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `missing ps pid or failed ps end read yields null cpuSeconds with reason in diagnostic mode (#9173)`() {
        var psFailCalls = 0
        val diagnostic = Resources(
            processes = mapOf("node-1" to 42L, "node-2" to 99L),
            containers = emptyList(),
            mongoContainer = null,
            postgresContainer = null,
            postgresDatabase = Resources.DEFAULT_DATABASE,
            kafkaContainer = null,
            mode = Resources.Mode.DIAGNOSTIC,
            useProc = false,
            runCommand = { cmd, _ ->
                if (cmd.firstOrNull() == "ps") {
                    psFailCalls++
                    if (psFailCalls == 1) {
                        CommandOutcome.Ok(
                            "42 10240 00:00:10.00\n"
                        )
                    } else {
                        CommandOutcome.Failed("exited 1")
                    }
                } else {
                    CommandOutcome.Ok("")
                }
            },
        )
        diagnostic.start()
        val diagProcesses = diagnostic.stop()["processes"] as Map<String, Map<String, Any?>>
        diagProcesses["node-1"]!!["cpuSeconds"].assert().isNull()
        diagProcesses["node-1"]!!["averageCores"].assert().isNull()
        diagProcesses["node-1"]!!["cpuMissing"].assert().isEqualTo("end read: ps failed (exited 1)")
        diagProcesses["node-2"]!!["cpuMissing"].assert()
            .isEqualTo("start read: pid 99 was not in ps output; end read: ps failed (exited 1)")
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `missing or unparseable proc stat yields null cpuSeconds with reason (#9173)`() {
        var procCalls = 0
        val validStat = "42 (java) S " + List(10) { "0" }.joinToString(" ") + " 100 50 " +
            List(8) { "0" }.joinToString(" ") + " 2560 0"
        val procResources = Resources(
            processes = mapOf("ok" to 42L, "unreadable" to 43L, "unparseable" to 44L),
            containers = emptyList(),
            mongoContainer = null,
            postgresContainer = null,
            postgresDatabase = Resources.DEFAULT_DATABASE,
            kafkaContainer = null,
            mode = Resources.Mode.CLEAN,
            useProc = true,
            procStat = { pid ->
                procCalls++
                when (pid) {
                    42L -> validStat
                    43L -> if (procCalls <= 3) validStat else null
                    else -> "not-a-valid-stat"
                }
            },
        )
        procResources.edge()
        procResources.start()
        val procProcesses = procResources.stop()["processes"] as Map<String, Map<String, Any?>>
        (procProcesses["ok"]!!["cpuSeconds"] as Double).assert().isEqualTo(0.0)
        procProcesses["ok"]!!["cpuMissing"].assert().isNull()
        procProcesses["unreadable"]!!["cpuSeconds"].assert().isNull()
        procProcesses["unreadable"]!!["averageCores"].assert().isNull()
        procProcesses["unreadable"]!!["cpuMissing"].assert().isEqualTo("end read: /proc/43/stat could not be read")
        procProcesses["unparseable"]!!["cpuSeconds"].assert().isNull()
        procProcesses["unparseable"]!!["cpuMissing"].assert()
            .isEqualTo("start read: /proc/44/stat could not be parsed; end read: /proc/44/stat could not be parsed")
    }

    @Test
    fun `Report summary renders missing server CPU and missing Kafka offsets without failing (#9172, #9173)`() {
        val result = mapOf(
            "label" to "run",
            "scenario" to "E1",
            "scenarioDescription" to "deposit",
            "load" to mapOf(
                "rate" to 100.0,
                "warmUpSeconds" to 1,
                "measureSeconds" to 5,
                "keys" to mapOf("distribution" to "uniform", "accounts" to 1000),
            ),
            "results" to mapOf(
                "throughput" to 100.0,
                "ok" to 500L,
                "failed" to 0L,
                "errors" to emptyMap<String, Long>(),
                "latencyMs" to mapOf("p50" to 1.0, "p95" to 2.0, "p99" to 3.0, "p999" to 4.0, "max" to 5.0),
                "worstSecondP99Ms" to 3.0,
            ),
            "meta" to mapOf("backend" to "postgres"),
            "resources" to mapOf(
                "mode" to "clean",
                "processes" to mapOf(
                    "node-1" to mapOf(
                        "cpuSeconds" to null,
                        "averageCores" to null,
                        "cpuMissing" to "end read: ps did not answer within 30s",
                        "rssEndMb" to 128.0,
                        "gc" to mapOf("missing" to "a collector read failed"),
                    ),
                    "node-2" to mapOf(
                        "cpuSeconds" to null,
                        "averageCores" to null,
                        "rssEndMb" to null,
                        "gc" to emptyMap<String, Any?>(),
                    ),
                ),
                "stores" to mapOf(
                    "kafkaEndOffsets" to mapOf(
                        "delta" to null,
                        "missing" to "end read: kafka-get-offsets did not answer within 60s",
                    ),
                    "postgres" to mapOf(
                        "fromSecond" to 0.0,
                        "toSecond" to 5.0,
                        "delta" to mapOf("xact_commit" to 500L),
                    ),
                ),
            ),
        )
        val md = Report.summary(result)
        md.assert()
            .contains("| node-1 | missing (end read: ps did not answer within 30s) |")
            .contains("| node-2 | - |")
            .contains(
                "Store operations, kafkaEndOffsets: missing (end read: kafka-get-offsets did not answer within 60s)",
            )
            .contains("Store operations, postgres (seconds 0.0 to 5.0): {xact_commit=500}")
    }

    @Test
    fun `Report summary renders numeric averageCores and skips stores with neither delta nor missing`() {
        val result = mapOf(
            "label" to "run",
            "scenario" to "E1",
            "scenarioDescription" to "deposit",
            "load" to mapOf(
                "rate" to 100.0,
                "warmUpSeconds" to 1,
                "measureSeconds" to 5,
                "keys" to mapOf("distribution" to "uniform", "accounts" to 1000),
            ),
            "results" to mapOf(
                "throughput" to 100.0,
                "ok" to 500L,
                "failed" to 0L,
                "errors" to emptyMap<String, Long>(),
                "latencyMs" to mapOf("p50" to 1.0, "p95" to 2.0, "p99" to 3.0, "p999" to 4.0, "max" to 5.0),
                "worstSecondP99Ms" to 3.0,
            ),
            "meta" to mapOf("backend" to "postgres"),
            "resources" to mapOf(
                "mode" to "clean",
                "processes" to mapOf(
                    "node-1" to mapOf(
                        "cpuSeconds" to 6.25,
                        "averageCores" to 1.25,
                        "cpuMissing" to null,
                        "rssEndMb" to 128.0,
                        "gc" to emptyMap<String, Any?>(),
                    ),
                ),
                "stores" to mapOf("mongo" to mapOf("delta" to null, "missing" to null)),
            ),
        )
        Report.summary(result).assert()
            .contains("| node-1 | 1.25 |")
            .doesNotContain("Store operations, mongo")
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `diagnostic mode computes positive cpuSeconds when both ps reads succeed and ignores malformed ps lines (#9173)`() {
        var calls = 0
        val resources = Resources(
            processes = mapOf("node-1" to 42L),
            containers = emptyList(),
            mongoContainer = null,
            postgresContainer = null,
            postgresDatabase = Resources.DEFAULT_DATABASE,
            kafkaContainer = null,
            mode = Resources.Mode.DIAGNOSTIC,
            useProc = false,
            runCommand = { cmd, _ ->
                if (cmd.firstOrNull() == "ps") {
                    calls++
                    val time = if (calls == 1) "00:00:10.00" else "00:00:12.50"
                    CommandOutcome.Ok("badpid 100 00:01\n42 badrss 00:01\n42 100 badtime\n42 10240 $time\n")
                } else {
                    CommandOutcome.Ok("")
                }
            },
        )
        resources.cpuSeconds().assert().isEqualTo(mapOf("node-1" to 10.0))
        resources.start()
        val processes = resources.stop()["processes"] as Map<String, Map<String, Any?>>
        (processes["node-1"]!!["cpuSeconds"] as Double).assert().isEqualTo(0.0)
        processes["node-1"]!!["cpuMissing"].assert().isNull()

        processCpu(1.0, null, 3.0, null, 0.0).assert().isEqualTo(ProcessCpu(2.0, 0.0, null))
        processCpu(null, null, null, null, 1.0).assert()
            .isEqualTo(ProcessCpu(null, null, "start read: missing; end read: missing"))
    }
}
