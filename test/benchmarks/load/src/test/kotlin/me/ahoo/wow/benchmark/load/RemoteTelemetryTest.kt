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
import java.util.concurrent.atomic.AtomicInteger

class RemoteTelemetryTest {
    @Test
    fun `remote CLI options parse all remote-bench flags and SSH options cleanly`() {
        val options = Options.parse(
            listOf(
                "--jmx-targets=node-1:10.128.0.22:19999,node-2:10.128.0.23:19999",
                "--remote-pids=node-1:wowbench@10.128.0.22:1234,node-2:wowbench@10.128.0.23:5678",
                "--remote-containers=store-1:wowbench@10.128.0.24:wow-bench-store,bus-1:wowbench@10.128.0.25:wow-bench-bus",
                "--remote-postgres=wowbench@10.128.0.24:wow-bench-store",
                "--remote-kafka=wowbench@10.128.0.25:wow-bench-bus",
                "--remote-ssh-opts=-i /home/wowbench/.ssh/id_ed25519 -o BatchMode=yes -o 'StrictHostKeyChecking no' -o ControlMaster=auto",
            ),
        )
        val targets = remoteTargets(options)
        targets.isEmpty.assert().isFalse()
        targets.jmxTargets.assert().isEqualTo(
            listOf(
                Allocations.JmxTarget("node-1", "10.128.0.22", 19_999),
                Allocations.JmxTarget("node-2", "10.128.0.23", 19_999),
            ),
        )
        targets.processes.assert().isEqualTo(
            listOf(
                RemoteProcess("node-1", "wowbench@10.128.0.22", 1234L),
                RemoteProcess("node-2", "wowbench@10.128.0.23", 5678L),
            ),
        )
        targets.containers.assert().isEqualTo(
            listOf(
                RemoteContainer("store-1", "wowbench@10.128.0.24", "wow-bench-store"),
                RemoteContainer("bus-1", "wowbench@10.128.0.25", "wow-bench-bus"),
            ),
        )
        targets.postgres.assert().isEqualTo(RemoteStore("wowbench@10.128.0.24", "wow-bench-store"))
        targets.mongo.assert().isNull()
        targets.kafka.assert().isEqualTo(RemoteStore("wowbench@10.128.0.25", "wow-bench-bus"))
        val expectedOpts = listOf(
            "-i",
            "/home/wowbench/.ssh/id_ed25519",
            "-o",
            "BatchMode=yes",
            "-o",
            "StrictHostKeyChecking no",
            "-o",
            "ControlMaster=auto",
        )
        targets.ssh.options.assert().isEqualTo(expectedOpts)
        targets.ssh.command("wowbench@10.128.0.24", "uptime").assert().isEqualTo(
            listOf("ssh") + expectedOpts + listOf("wowbench@10.128.0.24", "uptime"),
        )
        resources(options).storeName.assert().isEqualTo("store-1")
    }

    @Test
    fun `remote target parsers reject malformed specifications`() {
        assertThrows<IllegalArgumentException> { RemoteProcess.parse("node-1:1234") }
        assertThrows<IllegalArgumentException> { RemoteProcess.parse("node-1:wowbench@host:notapid") }
        assertThrows<IllegalArgumentException> { RemoteProcess.parse("node-1:wowbench@host:0") }
        assertThrows<IllegalArgumentException> { RemoteContainer.parse("store:onlytwo") }
        assertThrows<IllegalArgumentException> { RemoteStore.parse("missing-colon") }
        SshConfig.parse(null).assert().isEqualTo(SshConfig.EMPTY)
        SshConfig.parse("   ").assert().isEqualTo(SshConfig.EMPTY)
        SshConfig.shellQuote("a'b\$c").assert().isEqualTo("'a'\"'\"'b\$c'")
    }

    @Test
    fun `SSH script builders include proc, cgroup, docker stats fallback, postgres, mongo, and kafka queries`() {
        val proc = SshConfig.procScript(listOf(RemoteProcess("node-1", "u@h", 42L)))
        proc.assert().contains("/proc/42/stat").contains("/proc/42/status").contains("VmRSS")

        val pgStore = RemoteStore("u@h", "wow-bench-store")
        val edge = SshConfig.edgeScript(
            containers = listOf(RemoteContainer("store-1", "u@h", "wow-bench-store")),
            postgres = pgStore,
            postgresDatabase = "transfer",
            postgresQuery = "select 1;",
        )
        edge.assert()
            .contains("sudo docker")
            .contains("/sys/fs/cgroup")
            .contains("usage_usec")
            .contains("memory.current")
            .contains("memory.peak")
            .contains("dstats|store-1|")
            .contains("psql -h 127.0.0.1 -U postgres")

        val usage = SshConfig.usageScript(listOf(RemoteContainer("store-1", "u@h", "wow-bench-store")))
        usage.assert().contains("usage_usec").contains("cpuacct.usage").contains("wow-bench-store")

        val pgStreamScript = SshConfig.postgresStreamScript(pgStore, "transfer", role = "published")
        pgStreamScript.assert()
            .contains("rm -f 'wow-bench-store-published'")
            .contains("inspect --format='{{.Config.Image}}' 'wow-bench-store'")
            .contains("POSTGRES_PASSWORD=")
            .contains("--name 'wow-bench-store-published'")
            .contains("--network 'container:wow-bench-store'")
            .contains("--entrypoint psql")
            .contains("-d 'transfer' -XqtA")

        val mongoScript = SshConfig.mongoStreamScript(
            RemoteStore("u@h", "wow-bench-store"),
            "27017",
            "transfer",
            "print(1)",
            role = "published",
        )
        mongoScript.assert()
            .contains("rm -f 'wow-bench-store-published'")
            .contains("inspect --format='{{.Config.Image}}' 'wow-bench-store'")
            .contains("--name 'wow-bench-store-published'")
            .contains("--network 'container:wow-bench-store'")
            .contains("--entrypoint mongosh")
            .contains("--quiet --port '27017' 'transfer' --eval 'print(1)'")

        val rmScript = SshConfig.removeContainerScript("wow-bench-store-published")
        rmScript.assert().contains("rm -f 'wow-bench-store-published' >/dev/null 2>&1 || true")

        val kafkaScript = SshConfig.kafkaOffsetsScript(RemoteStore("u@h", "wow-bench-bus"), "sha256:kafka")
        kafkaScript.assert()
            .contains("wow-bench-bus-offsets")
            .contains("container:wow-bench-bus")
            .contains("kafka-get-offsets")
            .contains("localhost:9092")
    }

    @Test
    fun `remote proc output parser combines proc stat CPU with VmRSS from proc status and records missing PIDs`() {
        val statLine = "42 (java main) S " + List(10) { "0" }.joinToString(" ") + " 350 150 " +
            List(8) { "0" }.joinToString(" ") + " 1024 0"
        val output = """
            meta|100|4096
            stat|node-1|$statLine
            vmrss|node-1|262144
            missing|node-2|/proc/99/stat could not be read
            stat|node-3|malformed
        """.trimIndent()
        val snapshot = parseRemoteProcOutput(
            listOf(
                RemoteProcess("node-1", "u@h", 42L),
                RemoteProcess("node-2", "u@h", 99L),
                RemoteProcess("node-3", "u@h", 100L),
            ),
            output,
        )
        // (350 + 150) / 100 = 5.0 CPU seconds; VmRSS 262144 kB = 256.0 MiB (overrides stat rss pages).
        snapshot.samples["node-1"].assert().isEqualTo(mapOf("cpuSeconds" to 5.0, "rssMb" to 256.0))
        snapshot.missing["node-2"].assert().isEqualTo("/proc/99/stat could not be read")
        snapshot.missing["node-3"].assert().isEqualTo("/proc/100/stat could not be parsed")

        val vmRss = Samples.procStatusVmRssKb("Name:\tjava\nVmPeak:\t1000000 kB\nVmRSS:\t  524288 kB\n")
        vmRss.assert().isEqualTo(524_288L)
        Samples.procStatusVmRssKb("Name:\tjava\n").assert().isNull()
    }

    @Test
    fun `dockerStatsFallback and parseMemoryMb parse fallback lines and units`() {
        val snap = Samples.dockerStatsFallback("dstats|bus-1|12.50%|1.5GiB / 31.3GiB|10MB / 5MB|2MB / 8MB")
        snap.assert().isEqualTo(
            Samples.DockerStatsSnapshot(
                name = "bus-1",
                cpuPercent = 12.5,
                memoryUsage = "1.5GiB / 31.3GiB",
                memoryEndMb = 1_536.0,
                netIO = "10MB / 5MB",
                blockIO = "2MB / 8MB",
            ),
        )
        Samples.parseMemoryMb("512MiB / 32GiB").assert().isEqualTo(512.0)
        Samples.parseMemoryMb("2048KiB / 32GiB").assert().isEqualTo(2.0)
        Samples.dockerStatsFallback("cgroup|abc|1|2|3").assert().isNull()
    }

    private fun fakeRemoteSshDispatcher(): (List<String>, Long) -> CommandOutcome {
        val procCalls = AtomicInteger()
        val storeEdgeCalls = AtomicInteger()
        val kafkaOffsetCalls = AtomicInteger()
        return { cmd, _ ->
            cmd.take(5).assert().isEqualTo(listOf("ssh", "-i", "/tmp/key", "-o", "BatchMode=yes"))
            val target = cmd[5]
            val script = cmd[6]
            when (target) {
                "wowbench@10.128.0.22" -> fakeProcOutcome(procCalls.getAndIncrement() == 0)
                "wowbench@10.128.0.24" -> fakePostgresEdgeOutcome(storeEdgeCalls.getAndIncrement() == 0)
                "wowbench@10.128.0.25" -> fakeBusOutcome(script, kafkaOffsetCalls)
                else -> CommandOutcome.Failed("unexpected target $target")
            }
        }
    }

    private fun fakeProcOutcome(first: Boolean): CommandOutcome {
        val ticks = if (first) "100 50" else "300 100"
        val stat = "4242 (java) S " + List(10) { "0" }.joinToString(" ") + " $ticks " +
            List(8) { "0" }.joinToString(" ") + " 2560 0"
        return CommandOutcome.Ok("meta|100|4096\nstat|node-1|$stat\nvmrss|node-1|524288\n")
    }

    private fun fakePostgresEdgeOutcome(first: Boolean): CommandOutcome {
        val ts = if (first) 1_760_000_000_000L else 1_760_000_010_000L
        val usec = if (first) 10_000_000L else 30_000_000L
        val pgEpoch = if (first) 1_760_000_000.0 else 1_760_000_010.0
        val xact = if (first) 100 else 1_100
        val walSync = if (first) 10 else 210
        val pgLine = "$pgEpoch|$xact|0|500|0|0|0|0|0|1000|50|0|4096|0|100|$walSync|1.5|4.5|0|0|1|0|0|0"
        return CommandOutcome.Ok("time|$ts\ncid|store-1|pgcid\ncgroup|pgcid|$usec|536870912|1073741824\n$pgLine\n")
    }

    private fun fakeBusOutcome(script: String, kafkaOffsetCalls: AtomicInteger): CommandOutcome = when {
        script.contains("inspect -f '{{.Image}}'") -> CommandOutcome.Ok("sha256:kafka-remote\n")
        script.contains("kafka-get-offsets") -> {
            val offset = if (kafkaOffsetCalls.getAndIncrement() == 0) 10 else 1_010
            CommandOutcome.Ok("wow.transfer.account.state:0:$offset\n")
        }
        else -> CommandOutcome.Ok(
            "time|1760000010000\ncid|bus-1|kcid\ndstats|bus-1|18.0%|256MiB / 32GiB|1MB / 2MB|0B / 0B\n",
        )
    }

    private fun fakeJmxReader(closed: AtomicInteger): Allocations.Reader {
        val allocCalls = AtomicInteger()
        val gcCalls = AtomicInteger()
        return Allocations.Reader(
            connector = AutoCloseable { closed.incrementAndGet() },
            allocated = { if (allocCalls.getAndIncrement() == 0) 10_000_000L else 60_000_000L },
            collected = {
                if (gcCalls.getAndIncrement() == 0) {
                    Allocations.Gc(mapOf("G1 Young Generation" to (10L to 100L)), 100L * 1_048_576L, 512L * 1_048_576L)
                } else {
                    Allocations.Gc(mapOf("G1 Young Generation" to (14L to 180L)), 150L * 1_048_576L, 512L * 1_048_576L)
                }
            },
            processCpuTime = { 1_000_000_000L },
        )
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `Resources clean mode collects remote PIDs, remote JMX, remote cgroups, docker stats fallback, remote Postgres, and remote Kafka`() {
        val remote = RemoteTargets(
            jmxTargets = listOf(Allocations.JmxTarget("node-1", "10.128.0.22", 19_999)),
            processes = listOf(RemoteProcess("node-1", "wowbench@10.128.0.22", 4242L)),
            containers = listOf(
                RemoteContainer("store-1", "wowbench@10.128.0.24", "wow-bench-store"),
                RemoteContainer("bus-1", "wowbench@10.128.0.25", "wow-bench-bus"),
            ),
            postgres = RemoteStore("wowbench@10.128.0.24", "wow-bench-store"),
            kafka = RemoteStore("wowbench@10.128.0.25", "wow-bench-bus"),
            ssh = SshConfig.parse("-i /tmp/key -o BatchMode=yes"),
        )
        val jmxClosed = AtomicInteger()
        val fakeReader = fakeJmxReader(jmxClosed)
        val resources = Resources(
            processes = emptyMap(),
            containers = emptyList(),
            mongoContainer = null,
            postgresContainer = null,
            postgresDatabase = Resources.DEFAULT_DATABASE,
            kafkaContainer = null,
            mode = Resources.Mode.CLEAN,
            remote = remote,
            connectJmx = { fakeReader },
            runCommand = fakeRemoteSshDispatcher(),
        )

        resources.prepare()
        resources.edge()
        resources.start()
        resources.stopped.set(resources.stop())
        resources.complete()

        jmxClosed.get().assert().isEqualTo(1)
        val result = resources.stopped.get()

        val node1 = (result["processes"] as Map<String, Map<String, Any?>>)["node-1"]!!
        node1["pid"].assert().isEqualTo(4242L)
        node1["cpuSeconds"].assert().isEqualTo(2.5)
        node1["rssEndMb"].assert().isEqualTo(512.0)
        node1["allocatedBytes"].assert().isEqualTo(50_000_000L)
        val gc = node1["gc"] as Map<String, Any?>
        (gc["delta"] as Map<String, Double>)["YGC"].assert().isEqualTo(4.0)
        gc["heapUsedEndMb"].assert().isEqualTo(150.0)
        gc["heapCapacityMb"].assert().isEqualTo(512.0)

        val containers = result["containers"] as Map<String, Map<String, Any?>>
        containers["store-1"]!!["cpuCoreSeconds"].assert().isEqualTo(20.0)
        containers["store-1"]!!["memoryPeakMb"].assert().isEqualTo(1_024.0)
        containers["bus-1"]!!["source"].assert().isEqualTo("docker stats fallback")
        containers["bus-1"]!!["cpuPercentAverage"].assert().isEqualTo(18.0)

        val stores = result["stores"] as Map<String, Map<String, Any?>>
        (stores["postgres"]!!["delta"] as Map<String, Number>)["xact_commit"].assert().isEqualTo(1_000L)
        (stores["postgres"]!!["delta"] as Map<String, Number>)["wal_sync"].assert().isEqualTo(200L)
        stores["kafkaEndOffsets"]!!["delta"].assert().isEqualTo(mapOf("wow.transfer.account.state" to 1_000L))
        stores["kafkaEndOffsets"]!!["missing"].assert().isNull()
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `Resources uses JMX processCpuTime when remote PIDs are omitted and collects remote MongoDB counters`() {
        val remote = RemoteTargets(
            jmxTargets = listOf(Allocations.JmxTarget("node-1", "10.128.0.22", 19_999)),
            mongo = RemoteStore("wowbench@10.128.0.24", "wow-bench-store"),
        )
        val cpuCalls = AtomicInteger()
        val mongoEdgeCalls = AtomicInteger()
        val reader = Allocations.Reader(
            connector = AutoCloseable {},
            allocated = { 100L },
            collected = { Allocations.Gc(emptyMap(), 1_048_576L, 2_097_152L) },
            processCpuTime = { if (cpuCalls.getAndIncrement() == 0) 1_000_000_000L else 4_500_000_000L },
        )

        val resources = Resources(
            processes = emptyMap(),
            containers = emptyList(),
            mongoContainer = null,
            postgresContainer = null,
            postgresDatabase = Resources.DEFAULT_DATABASE,
            kafkaContainer = null,
            mode = Resources.Mode.CLEAN,
            remote = remote,
            connectJmx = { reader },
            runCommand = { _, _ ->
                val first = mongoEdgeCalls.getAndIncrement() == 0
                val epoch = if (first) 1_760_000_000.0 else 1_760_000_010.0
                val inserts = if (first) 10 else 510
                val logSync = if (first) 5 else 105
                val line = "$epoch $inserts 0 0 0 0 0 $logSync 0 0 0 0 0 0 0 0 0 0 0 0 1 0"
                CommandOutcome.Ok("time|${(epoch * 1_000).toLong()}\n$line\n")
            },
        )
        resources.prepare()
        resources.edge()
        resources.start()
        val stopped = resources.stop()
        val processes = stopped["processes"] as Map<String, Map<String, Any?>>
        processes["node-1"]!!["cpuSeconds"].assert().isEqualTo(3.5)
        processes["node-1"]!!["cpuMissing"].assert().isNull()

        val stores = stopped["stores"] as Map<String, Map<String, Any?>>
        val mongoDelta = stores["mongo"]!!["delta"] as Map<String, Number>
        mongoDelta["insert"].assert().isEqualTo(500L)
        mongoDelta["log_sync"].assert().isEqualTo(100L)
    }

    @Test
    fun `Resources environment parses Linux proc cpuinfo, meminfo, and os-release when sysctl is absent`() {
        val cpuInfo = """
            processor	: 0
            vendor_id	: GenuineIntel
            model name	: Intel(R) Xeon(R) Platinum 8481C CPU @ 2.70GHz
            cpu MHz		: 2700.000
        """.trimIndent()
        val memInfo = """
            MemTotal:       45678912 kB
            MemFree:        40000000 kB
        """.trimIndent()
        val osRelease = """
            NAME="Ubuntu"
            PRETTY_NAME="Ubuntu 24.04.2 LTS"
        """.trimIndent()

        val env = Resources.environment(
            repository = null,
            exec = { cmd ->
                when (cmd.firstOrNull()) {
                    "sysctl", "sw_vers" -> null
                    "uname" -> "x86_64\n"
                    "docker" -> "27.3.1\n"
                    else -> null
                }
            },
            procCpuInfo = { cpuInfo },
            procMemInfo = { memInfo },
            osRelease = { osRelease },
        )

        env["cpu"].assert().isEqualTo("Intel(R) Xeon(R) Platinum 8481C CPU @ 2.70GHz")
        // 45,678,912 kB = 43.56 GiB -> rounds to 44 GiB
        env["memoryGb"].assert().isEqualTo(44L)
        env["osVersion"].assert().isEqualTo("Ubuntu 24.04.2 LTS")

        // Falls back to uname -m when /proc/cpuinfo has no model name.
        val fallbackEnv = Resources.environment(
            repository = null,
            exec = { cmd -> if (cmd.firstOrNull() == "uname") "aarch64\n" else null },
            procCpuInfo = { "processor : 0\n" },
            procMemInfo = { "MemTotal: 16777216 kB\n" },
            osRelease = { null },
        )
        fallbackEnv["cpu"].assert().isEqualTo("aarch64")
        fallbackEnv["memoryGb"].assert().isEqualTo(16L)
        fallbackEnv["osVersion"].assert().isNull()
    }

    @Test
    fun `Resources removes remote Postgres published sidecar container via SSH on stopPublished`() {
        val pgStore = RemoteStore("wowbench@10.128.0.24", "wow-bench-store")
        val cleanCommands = mutableListOf<List<String>>()
        val launchedStreams = mutableListOf<List<String>>()
        val cleanResources = Resources(
            processes = emptyMap(),
            containers = emptyList(),
            mongoContainer = null,
            postgresContainer = null,
            postgresDatabase = Resources.DEFAULT_DATABASE,
            kafkaContainer = null,
            published = PublishedStream.of("transfer.account"),
            catchUpLimitSeconds = 0,
            mode = Resources.Mode.CLEAN,
            remote = RemoteTargets(
                postgres = pgStore,
                ssh = SshConfig.parse("-i /tmp/key -o BatchMode=yes"),
            ),
            runCommand = { cmd, _ ->
                cleanCommands += cmd
                CommandOutcome.Ok("time|1760000010000\n")
            },
            startStream = { cmd, _, _, _ -> launchedStreams += cmd },
        )

        cleanResources.prepare()
        cleanResources.edge()
        cleanResources.start()
        cleanResources.stopped.set(cleanResources.stop())
        cleanResources.complete()

        launchedStreams.single().last().assert()
            .contains("--name 'wow-bench-store-published'")
            .contains("--network 'container:wow-bench-store'")
            .contains("--entrypoint psql")
        val cleanRemovals = cleanCommands.filter { it.last().contains("rm -f 'wow-bench-store-published'") }
        cleanRemovals.size.assert().isEqualTo(1)
        cleanRemovals.single()[5].assert().isEqualTo("wowbench@10.128.0.24")
    }

    @Test
    fun `Resources removes remote Mongo counters and published sidecars via SSH on complete`() {
        val mongoStore = RemoteStore("wowbench@10.128.0.30", "wow-bench-mongo")
        val diagCommands = mutableListOf<List<String>>()
        val diagStreams = mutableListOf<List<String>>()
        val diagResources = Resources(
            processes = emptyMap(),
            containers = emptyList(),
            mongoContainer = null,
            postgresContainer = null,
            postgresDatabase = Resources.DEFAULT_DATABASE,
            kafkaContainer = null,
            published = PublishedStream.of("transfer.account"),
            catchUpLimitSeconds = 0,
            mode = Resources.Mode.DIAGNOSTIC,
            remote = RemoteTargets(
                mongo = mongoStore,
                ssh = SshConfig.parse("-i /tmp/key -o BatchMode=yes"),
            ),
            runCommand = { cmd, _ ->
                diagCommands += cmd
                CommandOutcome.Ok("time|1760000010000\n")
            },
            startStream = { cmd, _, _, _ -> diagStreams += cmd },
        )

        diagResources.prepare()
        diagResources.edge()
        diagResources.start()
        diagResources.stopped.set(diagResources.stop())
        diagResources.complete()

        diagStreams.map { it.last() }.any { it.contains("--name 'wow-bench-mongo-counters'") }.assert().isTrue()
        diagStreams.map { it.last() }.any { it.contains("--name 'wow-bench-mongo-published'") }.assert().isTrue()
        diagCommands.count { it.last().contains("rm -f 'wow-bench-mongo-published'") }.assert().isEqualTo(1)
        diagCommands.count { it.last().contains("rm -f 'wow-bench-mongo-counters'") }.assert().isEqualTo(1)
    }
}
