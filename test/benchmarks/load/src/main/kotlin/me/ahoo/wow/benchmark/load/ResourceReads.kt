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

import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.math.roundToLong

/** A read result whose value may be missing, with the reason why beside it (#9172). */
internal data class Read<T>(val value: T?, val missing: String? = null)

/** One snapshot of the servers' CPU reads and why any process's read was missing (#9173). */
internal data class CpuSnapshot(
    val samples: Map<String, Map<String, Any>>,
    val missing: Map<String, String>,
)

/** One server's CPU over the measured phase, or null with why when either edge read was missing (#9173). */
internal data class ProcessCpu(
    val cpuSeconds: Double?,
    val averageCores: Double?,
    val missing: String?,
)

private const val MILLIS_PER_SECOND = 1_000L
private const val KB_PER_MB = 1_024.0
private const val BYTES_PER_KB = 1_024.0
private const val BYTES_PER_GB = 1_073_741_824.0
private const val DEFAULT_REMOTE_CLOCK_TICKS = 100.0
private const val DEFAULT_REMOTE_PAGE_KB = 4.0
private const val SIXTY = 60.0
private const val SECONDS_PER_DAY = 86_400.0
private const val PS_FIELDS = 3
private const val DEFAULT_COMMAND_TIMEOUT_SECONDS = 30L
private const val KAFKA_OFFSETS_TIMEOUT_SECONDS = 60L
private const val REMOTE_EDGE_TIMEOUT_SECONDS = 20L
private const val MICROS_PER_SECOND = 1_000_000.0
private const val BYTES_PER_MB = 1_048_576.0
private const val DOCKER_FIELDS = 6
private val HEAP_USED = listOf("S0U", "S1U", "EU", "OU")
private val ANSI_ESCAPE = Regex("\u001B\\[[0-9;]*[A-Za-z]")

/** Normalizes a remote `docker stats` line by mapping its Docker container name to its logical name. */
internal fun normalizeDockerStatsLine(line: String, rename: Map<String, String>): String {
    val tab = line.indexOf('\t')
    if (tab <= 0) return line
    val cleanName = line.substring(0, tab).replace(ANSI_ESCAPE, "").trim()
    val logical = rename[cleanName] ?: return line
    return logical + line.substring(tab)
}

/** Computes CPU cores per container from the last two usage samples. */
internal fun coresFromUsage(pair: List<Pair<Long, Map<String, Long>>>): Map<String, Double> {
    if (pair.size < 2) return emptyMap()
    val (before, after) = pair[0] to pair[1]
    val seconds = (after.first - before.first) / MILLIS_PER_SECOND.toDouble()
    if (seconds <= 0) return emptyMap()
    return after.second.mapNotNull { (name, usec) ->
        before.second[name]?.let { name to (usec - it) / MICROS_PER_SECOND / seconds }
    }.toMap()
}

/** The collectors' work between two JMX reads ([Allocations.gcDelta]), and the heap at both. */
internal fun gcSummary(before: Allocations.Gc?, after: Allocations.Gc?): Map<String, Any?> {
    if (before == null || after == null) return mapOf("samples" to 0, "missing" to "a collector read failed")
    return mapOf(
        "source" to "jmx at the edges",
        "delta" to Allocations.gcDelta(before, after),
        "heapUsedStartMb" to before.heapUsed / BYTES_PER_MB,
        "heapUsedEndMb" to after.heapUsed / BYTES_PER_MB,
        "heapCapacityMb" to after.heapCommitted / BYTES_PER_MB,
    )
}

/** A server's heap over [window] from its `jstat` lines (diagnostic). */
internal fun jstatHeapSummary(
    lines: List<Pair<Long, String>>,
    headerSource: Sequence<String>,
    window: LongRange,
): Map<String, Any?> {
    val header = headerSource.firstOrNull { it.trim().startsWith("Timestamp") }
        ?.trim()?.split(Regex("\\s+")) ?: return emptyMap()
    val parsed = lines.filterNot { it.second.trim().startsWith("Timestamp") || it.second.isBlank() }
        .mapNotNull { (at, line) ->
            val values = line.trim().split(Regex("\\s+"))
            if (values.size != header.size) null else at to header.zip(values).toMap()
        }
    val first = Samples.atOrBefore(parsed, window.first) ?: return emptyMap()
    val last = Samples.atOrAfter(parsed, window.last) ?: return emptyMap()
    val rows = parsed.filter { it.first in first.first..last.first }.map { it.second }
    fun Map<String, String>.number(key: String): Double = this[key]?.toDoubleOrNull() ?: 0.0
    val heapUsed = rows.map { row -> HEAP_USED.sumOf { row.number(it) } / KB_PER_MB }
    return mapOf(
        "samples" to rows.size,
        "heapUsedMaxMb" to heapUsed.max(),
        "heapUsedAverageMb" to heapUsed.average(),
    )
}

/** The `docker stats` lines per container in the measured phase: CPU percentages and memory. */
internal fun dockerStatsContainers(lines: List<String>): Map<String, Any?> {
    val byName = lines.mapNotNull { raw ->
        val parts = raw.replace(ANSI_ESCAPE, "").split('\t')
        if (parts.size < DOCKER_FIELDS - 1) return@mapNotNull null
        val cpu = parts[1].removeSuffix("%").toDoubleOrNull() ?: return@mapNotNull null
        parts[0].trim() to mapOf("cpuPercent" to cpu, "memory" to parts[2], "netIO" to parts[3], "blockIO" to parts[4])
    }.groupBy({ it.first }, { it.second })
    return byName.mapValues { (_, samples) ->
        val cpu = samples.map { it["cpuPercent"] as Double }
        mapOf(
            "samples" to samples.size,
            "cpuPercentAverage" to cpu.average(),
            "cpuPercentMax" to cpu.max(),
            "lastMemory" to samples.last()["memory"],
            "lastNetIO" to samples.last()["netIO"],
            "lastBlockIO" to samples.last()["blockIO"],
        )
    }
}

/** Store counter delta between the edges nearest [window] (or the first and last edge reads directly in clean mode). */
internal fun storeWindowDelta(
    samples: List<Pair<Long, Map<String, Double>>>,
    window: LongRange,
    edgeOnly: Boolean = false,
): Map<String, Any?>? {
    val before = if (edgeOnly) samples.firstOrNull() else Samples.atOrBefore(samples, window.first)
    val after = if (edgeOnly) samples.lastOrNull() else Samples.atOrAfter(samples, window.last)
    if (before == null || after == null) return null
    return mapOf(
        "fromSecond" to (before.first - window.first) / MILLIS_PER_SECOND.toDouble(),
        "toSecond" to (after.first - window.first) / MILLIS_PER_SECOND.toDouble(),
        "before" to before.second,
        "after" to after.second,
        "delta" to after.second.mapValues { (key, value) -> Samples.whole(value - (before.second[key] ?: 0.0)) },
    )
}

/**
 * A server's CPU delta over [spanSeconds] from its [before] and [after] reads (#9173): null with its reason
 * when either read is missing, never a difference against zero.
 */
internal fun processCpu(
    before: Double?,
    beforeMissing: String?,
    after: Double?,
    afterMissing: String?,
    spanSeconds: Double,
): ProcessCpu {
    if (before != null && after != null) {
        val seconds = after - before
        return ProcessCpu(
            cpuSeconds = seconds,
            averageCores = if (spanSeconds > 0) seconds / spanSeconds else 0.0,
            missing = null,
        )
    }
    val reason = listOfNotNull(
        if (before == null) "start read: ${beforeMissing ?: "missing"}" else null,
        if (after == null) "end read: ${afterMissing ?: "missing"}" else null,
    ).joinToString("; ")
    return ProcessCpu(cpuSeconds = null, averageCores = null, missing = reason)
}

/**
 * Kafka end-offsets summary from its start ([before]) and end ([after]) reads (#9172): carries `"missing"`
 * with the reason whenever either read failed or passed its bound.
 */
internal fun kafkaEndOffsets(
    beforeAt: Long,
    afterAt: Long,
    startedAt: Long,
    before: Read<Map<String, Map<Int, Long>>>,
    after: Read<Map<String, Map<Int, Long>>>,
): Map<String, Any?> {
    val delta = before.value?.let { b -> after.value?.let { Resources.kafkaDelta(b, it) } }
    val missing = listOfNotNull(
        before.missing?.let { "start read: $it" },
        after.missing?.let { "end read: $it" },
    ).joinToString("; ").ifEmpty { null }
    return mapOf(
        // The offsets were read at the warm-up and after the drain: the delta covers more than the measured phase.
        "fromSecond" to (beforeAt - startedAt) / MILLIS_PER_SECOND.toDouble(),
        "toSecond" to (afterAt - startedAt) / MILLIS_PER_SECOND.toDouble(),
        "before" to before.value?.let(Resources::perTopic),
        "after" to after.value?.let(Resources::perTopic),
        "delta" to delta?.let(Resources::perTopic),
        // Each topic's partitions apart: a published stream's records go to their aggregate's partition.
        "deltaByPartition" to delta?.mapValues { (_, offsets) -> offsets.mapKeys { it.key.toString() } },
        "missing" to missing,
    )
}

/** Reads Kafka's end offsets beside [container], recording why the read was missing when it fails or times out (#9172). */
internal fun readKafkaOffsets(
    container: String,
    samplerCpus: String?,
    runCommand: (List<String>, Long) -> CommandOutcome,
): Read<Map<String, Map<Int, Long>>> {
    val inspect = runCommand(
        listOf("docker", "inspect", "-f", "{{.Image}}", container),
        DEFAULT_COMMAND_TIMEOUT_SECONDS
    )
    val image = when (inspect) {
        is CommandOutcome.TimedOut -> return Read(null, "reading Kafka's image ${inspect.reason}")
        is CommandOutcome.Failed -> return Read(null, "reading Kafka's image failed (${inspect.reason})")
        is CommandOutcome.Ok -> inspect.output.trim().ifEmpty {
            return Read(null, "reading Kafka's image returned empty")
        }
    }
    runCommand(listOf("docker", "rm", "-f", "$container-offsets"), DEFAULT_COMMAND_TIMEOUT_SECONDS)
    val command = Resources.kafkaOffsetsCommand(container, image, samplerCpus)
    return when (val result = runCommand(command, KAFKA_OFFSETS_TIMEOUT_SECONDS)) {
        is CommandOutcome.TimedOut -> Read(null, "kafka-get-offsets ${result.reason}")
        is CommandOutcome.Failed -> Read(null, "kafka-get-offsets failed (${result.reason})")
        is CommandOutcome.Ok -> Read(Resources.kafkaOffsetsOf(result.output))
    }
}

/** Reads every process's cumulative CPU time and RSS (`/proc` on Linux, else `ps`), recording why any read missed (#9173). */
internal fun readProcessesCpu(
    processes: Map<String, Long>,
    useProc: Boolean,
    clockTicks: Double,
    pageKb: Double,
    procStat: ((Long) -> String?)?,
    runCommand: (List<String>, Long) -> CommandOutcome,
): CpuSnapshot {
    if (processes.isEmpty()) return CpuSnapshot(emptyMap(), emptyMap())
    return if (useProc) {
        readProcCpu(processes, clockTicks, pageKb, procStat)
    } else {
        readPsCpu(processes, runCommand)
    }
}

private fun readProcCpu(
    processes: Map<String, Long>,
    clockTicks: Double,
    pageKb: Double,
    procStat: ((Long) -> String?)?,
): CpuSnapshot {
    val samples = mutableMapOf<String, Map<String, Any>>()
    val missing = mutableMapOf<String, String>()
    for ((name, pid) in processes) {
        val stat = if (procStat != null) {
            procStat.invoke(pid)
        } else {
            try {
                File("/proc/$pid/stat").readText()
            } catch (_: IOException) {
                null
            }
        }
        if (stat == null) {
            missing[name] = "/proc/$pid/stat could not be read"
            continue
        }
        val parsed = Samples.procStat(stat, clockTicks, pageKb)
        if (parsed == null) {
            missing[name] = "/proc/$pid/stat could not be parsed"
        } else {
            samples[name] = parsed
        }
    }
    return CpuSnapshot(samples, missing)
}

private fun readPsCpu(
    processes: Map<String, Long>,
    runCommand: (List<String>, Long) -> CommandOutcome,
): CpuSnapshot {
    val outcome = runCommand(
        listOf("ps", "-o", "pid=,rss=,time=", "-p", processes.values.joinToString(",")),
        DEFAULT_COMMAND_TIMEOUT_SECONDS,
    )
    val output = when (outcome) {
        is CommandOutcome.TimedOut -> return CpuSnapshot(
            emptyMap(),
            processes.keys.associateWith { "ps ${outcome.reason}" },
        )
        is CommandOutcome.Failed -> return CpuSnapshot(
            emptyMap(),
            processes.keys.associateWith { "ps failed (${outcome.reason})" },
        )
        is CommandOutcome.Ok -> outcome.output
    }
    val byPid = parsePsOutput(output)
    val samples = mutableMapOf<String, Map<String, Any>>()
    val missing = mutableMapOf<String, String>()
    for ((name, pid) in processes) {
        val sample = byPid[pid]
        if (sample != null) samples[name] = sample else missing[name] = "pid $pid was not in ps output"
    }
    return CpuSnapshot(samples, missing)
}

private fun parsePsOutput(output: String): Map<Long, Map<String, Any>> = output.lines().mapNotNull { line ->
    val parts = line.trim().split(Regex("\\s+"))
    if (parts.size < PS_FIELDS) return@mapNotNull null
    val pid = parts[0].toLongOrNull() ?: return@mapNotNull null
    val rssKb = parts[1].toDoubleOrNull() ?: return@mapNotNull null
    val cpu = runCatching { parsePsCpuSeconds(parts[2]) }.getOrNull() ?: return@mapNotNull null
    pid to mapOf("rssMb" to rssKb / KB_PER_MB, "cpuSeconds" to cpu)
}.toMap()

/** Reads Kafka's end offsets beside a remote [store] over SSH, recording why the read missed on failure or timeout. */
internal fun readRemoteKafkaOffsets(
    store: RemoteStore,
    ssh: SshConfig,
    runCommand: (List<String>, Long) -> CommandOutcome,
): Read<Map<String, Map<Int, Long>>> {
    val inspect = runCommand(
        ssh.command(store.target, SshConfig.kafkaInspectScript(store)),
        DEFAULT_COMMAND_TIMEOUT_SECONDS,
    )
    val image = when (inspect) {
        is CommandOutcome.TimedOut -> return Read(null, "reading remote Kafka's image ${inspect.reason}")
        is CommandOutcome.Failed -> return Read(null, "reading remote Kafka's image failed (${inspect.reason})")
        is CommandOutcome.Ok -> inspect.output.trim().ifEmpty {
            return Read(null, "reading remote Kafka's image returned empty")
        }
    }
    val command = ssh.command(store.target, SshConfig.kafkaOffsetsScript(store, image))
    return when (val result = runCommand(command, KAFKA_OFFSETS_TIMEOUT_SECONDS)) {
        is CommandOutcome.TimedOut -> Read(null, "remote kafka-get-offsets ${result.reason}")
        is CommandOutcome.Failed -> Read(null, "remote kafka-get-offsets failed (${result.reason})")
        is CommandOutcome.Ok -> Read(Resources.kafkaOffsetsOf(result.output))
    }
}

/** Reads every remote process's cumulative CPU time and RSS (`/proc/<pid>/stat` + `VmRSS`) over SSH. */
internal fun readRemoteProcessesCpu(
    processes: List<RemoteProcess>,
    ssh: SshConfig,
    runCommand: (List<String>, Long) -> CommandOutcome,
): CpuSnapshot {
    if (processes.isEmpty()) return CpuSnapshot(emptyMap(), emptyMap())
    val byHost = processes.groupBy { it.target }
    val snapshots = ConcurrentHashMap<String, CpuSnapshot>()
    if (byHost.size == 1) {
        val (target, hostProcesses) = byHost.entries.first()
        snapshots[target] = readHostProcessesCpu(target, hostProcesses, ssh, runCommand)
    } else {
        val threads = byHost.map { (target, hostProcesses) ->
            thread(name = "remote-proc-$target", isDaemon = true) {
                snapshots[target] = readHostProcessesCpu(target, hostProcesses, ssh, runCommand)
            }
        }
        threads.forEach { it.join() }
    }
    val samples = mutableMapOf<String, Map<String, Any>>()
    val missing = mutableMapOf<String, String>()
    for (proc in processes) {
        val snapshot = snapshots[proc.target]
        val sample = snapshot?.samples?.get(proc.name)
        if (sample != null) {
            samples[proc.name] = sample
        } else {
            missing[proc.name] = snapshot?.missing?.get(proc.name) ?: "no reading from ${proc.target}"
        }
    }
    return CpuSnapshot(samples, missing)
}

private fun readHostProcessesCpu(
    target: String,
    processes: List<RemoteProcess>,
    ssh: SshConfig,
    runCommand: (List<String>, Long) -> CommandOutcome,
): CpuSnapshot {
    val cmd = ssh.command(target, SshConfig.procScript(processes))
    return when (val outcome = runCommand(cmd, DEFAULT_COMMAND_TIMEOUT_SECONDS)) {
        is CommandOutcome.TimedOut -> CpuSnapshot(
            emptyMap(),
            processes.associate { it.name to "ssh $target ${outcome.reason}" },
        )
        is CommandOutcome.Failed -> CpuSnapshot(
            emptyMap(),
            processes.associate { it.name to "ssh $target failed (${outcome.reason})" },
        )
        is CommandOutcome.Ok -> parseRemoteProcOutput(processes, outcome.output)
    }
}

private class RemoteProcAccumulator {
    var clockTicks = DEFAULT_REMOTE_CLOCK_TICKS
    var pageKb = DEFAULT_REMOTE_PAGE_KB
    val rawStats = mutableMapOf<String, String>()
    val vmRssKb = mutableMapOf<String, Long>()
    val reportedMissing = mutableMapOf<String, String>()

    fun accept(line: String) {
        val trimmed = line.trim()
        when {
            trimmed.startsWith("meta|") -> acceptMeta(trimmed)
            trimmed.startsWith("stat|") -> acceptPair(trimmed.removePrefix("stat|"), rawStats)
            trimmed.startsWith("vmrss|") -> acceptVmRss(trimmed)
            trimmed.startsWith("missing|") -> acceptPair(trimmed.removePrefix("missing|"), reportedMissing)
        }
    }

    private fun acceptMeta(line: String) {
        val parts = line.split('|')
        parts.getOrNull(1)?.toDoubleOrNull()?.takeIf { it > 0 }?.let { clockTicks = it }
        parts.getOrNull(2)?.toDoubleOrNull()?.takeIf { it > 0 }?.let { pageKb = it / BYTES_PER_KB }
    }

    private fun acceptVmRss(line: String) {
        val parts = line.split('|')
        if (parts.size >= 3) parts[2].trim().toLongOrNull()?.let { vmRssKb[parts[1]] = it }
    }

    private fun acceptPair(rest: String, dest: MutableMap<String, String>) {
        val sep = rest.indexOf('|')
        if (sep > 0) dest[rest.substring(0, sep)] = rest.substring(sep + 1)
    }
}

/** Parses `meta|...`, `stat|<name>|...`, `vmrss|<name>|<kb>`, and `missing|<name>|<reason>` lines from [SshConfig.procScript]. */
internal fun parseRemoteProcOutput(processes: List<RemoteProcess>, output: String): CpuSnapshot {
    val acc = RemoteProcAccumulator()
    output.lineSequence().forEach(acc::accept)
    val samples = mutableMapOf<String, Map<String, Any>>()
    val missing = mutableMapOf<String, String>()
    for (proc in processes) {
        val statLine = acc.rawStats[proc.name]
        if (statLine == null) {
            missing[proc.name] = acc.reportedMissing[proc.name] ?: "/proc/${proc.pid}/stat could not be read"
            continue
        }
        val parsed = Samples.procStat(statLine, acc.clockTicks, acc.pageKb)
        if (parsed == null) {
            missing[proc.name] = "/proc/${proc.pid}/stat could not be parsed"
            continue
        }
        val rssMb = acc.vmRssKb[proc.name]?.let { it / KB_PER_MB } ?: (parsed["rssMb"] as Double)
        samples[proc.name] = parsed + ("rssMb" to rssMb)
    }
    return CpuSnapshot(samples, missing)
}

/** One remote host's edge snapshot: timestamp, cgroup counters, container id map, and any `docker stats` fallback. */
internal data class RemoteEdge(
    val at: Long,
    val cgroups: Map<String, Samples.Cgroup>,
    val began: Long,
    val finished: Long,
    val ids: Map<String, String> = emptyMap(),
    val dockerStats: Map<String, Samples.DockerStatsSnapshot> = emptyMap(),
)

/** Reads remote container cgroups and (when [withStore]) remote Postgres/Mongo counters across all remote hosts. */
internal fun readRemoteEdges(
    remote: RemoteTargets,
    withStore: Boolean,
    postgresDatabase: String,
    postgresQuery: String,
    mongoPort: String,
    mongoQuery: String,
    runCommand: (List<String>, Long) -> CommandOutcome,
    onStoreLine: (String) -> Unit,
): Map<String, RemoteEdge> {
    val hosts = remoteEdgeHosts(remote, withStore)
    if (hosts.isEmpty()) return emptyMap()
    val byHost = remote.containers.groupBy { it.target }
    val results = ConcurrentHashMap<String, RemoteEdge>()
    fun readHost(host: String) {
        results[host] = readSingleRemoteEdge(
            host = host,
            containers = byHost[host].orEmpty(),
            remote = remote,
            withStore = withStore,
            postgresDatabase = postgresDatabase,
            postgresQuery = postgresQuery,
            mongoPort = mongoPort,
            mongoQuery = mongoQuery,
            runCommand = runCommand,
            onStoreLine = onStoreLine,
        )
    }
    if (hosts.size == 1) {
        readHost(hosts.first())
    } else {
        hosts.map { host -> thread(name = "remote-edge-$host", isDaemon = true) { readHost(host) } }
            .forEach { it.join() }
    }
    return results.toMap()
}

private fun remoteEdgeHosts(remote: RemoteTargets, withStore: Boolean): List<String> = (
    remote.containers.map { it.target } +
        if (withStore) listOfNotNull(remote.postgres?.target, remote.mongo?.target) else emptyList()
    ).distinct()

private fun readSingleRemoteEdge(
    host: String,
    containers: List<RemoteContainer>,
    remote: RemoteTargets,
    withStore: Boolean,
    postgresDatabase: String,
    postgresQuery: String,
    mongoPort: String,
    mongoQuery: String,
    runCommand: (List<String>, Long) -> CommandOutcome,
    onStoreLine: (String) -> Unit,
): RemoteEdge {
    val began = System.currentTimeMillis()
    val pg = remote.postgres?.takeIf { withStore && it.target == host }
    val mongo = remote.mongo?.takeIf { withStore && it.target == host }
    val script = SshConfig.edgeScript(
        containers = containers,
        postgres = pg,
        postgresDatabase = postgresDatabase,
        postgresQuery = pg?.let { postgresQuery },
        mongo = mongo,
        mongoPort = mongoPort,
        mongoQuery = mongo?.let { mongoQuery },
    )
    val outcome = runCommand(remote.ssh.command(host, script), REMOTE_EDGE_TIMEOUT_SECONDS)
    val finished = System.currentTimeMillis()
    val output = (outcome as? CommandOutcome.Ok)?.output.orEmpty()
    return parseRemoteEdgeOutput(output, began, finished, withStore, onStoreLine)
}

internal fun parseRemoteEdgeOutput(
    output: String,
    began: Long,
    finished: Long,
    withStore: Boolean,
    onStoreLine: (String) -> Unit,
): RemoteEdge {
    val ids = mutableMapOf<String, String>()
    val cgroups = mutableMapOf<String, Samples.Cgroup>()
    val dstats = mutableMapOf<String, Samples.DockerStatsSnapshot>()
    var at = began
    output.lineSequence().forEach { line ->
        val trimmed = line.trim()
        when {
            trimmed.startsWith("time|") -> trimmed.substringAfter('|').trim().toLongOrNull()?.let { at = it }
            trimmed.startsWith("cid|") -> acceptContainerId(trimmed, ids)
            trimmed.startsWith("cgroup|") -> Samples.cgroup(trimmed)?.let { cgroups[it.id] = it }
            trimmed.startsWith("dstats|") -> Samples.dockerStatsFallback(trimmed)?.let { dstats[it.name] = it }
            withStore -> onStoreLine(line)
        }
    }
    return RemoteEdge(at, cgroups, began, finished, ids, dstats)
}

private fun acceptContainerId(line: String, ids: MutableMap<String, String>) {
    val parts = line.split('|')
    if (parts.size >= 3 && parts[1].isNotEmpty() && parts[2].isNotEmpty()) {
        ids[parts[1]] = parts[2]
    }
}

/** Computes each remote container's CPU/memory figures per host (zero cross-host clock skew), with `docker stats` fallback. */
internal fun remoteContainerFigures(
    startEdges: Map<String, RemoteEdge>,
    endEdges: Map<String, RemoteEdge>,
): Map<String, Any?> = buildMap {
    for ((host, end) in endEdges) {
        val start = startEdges[host]
        if (start != null) {
            val ids = start.ids + end.ids
            putAll(Samples.cgroupContainers(ids, start.cgroups, end.cgroups, start.at, end.at))
        }
        for ((name, snap) in end.dockerStats) {
            if (name !in this) {
                put(name, dockerStatsFallbackMap(snap))
            }
        }
    }
}

private fun dockerStatsFallbackMap(snap: Samples.DockerStatsSnapshot): Map<String, Any?> = mapOf(
    "source" to "docker stats fallback",
    "cpuPercentAverage" to snap.cpuPercent,
    "memoryEndMb" to snap.memoryEndMb,
    "lastMemory" to snap.memoryUsage,
    "lastNetIO" to snap.netIO,
    "lastBlockIO" to snap.blockIO,
)

/** Parses `model name` from Linux `/proc/cpuinfo`, or null when absent. */
internal fun parseLinuxCpuInfo(text: String): String? = text.lineSequence()
    .firstNotNullOfOrNull { line ->
        val colon = line.indexOf(':')
        if (colon <= 0) return@firstNotNullOfOrNull null
        val key = line.substring(0, colon).trim()
        val value = line.substring(colon + 1).trim()
        value.takeIf { key.equals("model name", ignoreCase = true) && it.isNotEmpty() }
    }

/** Parses `MemTotal` from Linux `/proc/meminfo` as whole GiB (rounded to nearest), or null when absent. */
internal fun parseLinuxMemInfoGb(text: String): Long? = text.lineSequence()
    .firstNotNullOfOrNull { line ->
        if (!line.startsWith("MemTotal:")) return@firstNotNullOfOrNull null
        val parts = line.substringAfter(':').trim().split(Regex("\\s+"))
        val value = parts.firstOrNull()?.toLongOrNull() ?: return@firstNotNullOfOrNull null
        val bytes = when (parts.getOrNull(1)?.lowercase()) {
            null, "kb", "kib" -> value * 1_024L
            "mb", "mib" -> value * 1_048_576L
            "gb", "gib" -> value * 1_073_741_824L
            "b" -> value
            else -> value * 1_024L
        }
        (bytes / BYTES_PER_GB).roundToLong()
    }

/** Parses `PRETTY_NAME` from Linux `/etc/os-release`, or null when absent. */
internal fun parseLinuxOsRelease(text: String): String? = text.lineSequence()
    .firstOrNull { it.startsWith("PRETTY_NAME=") }
    ?.substringAfter('=')
    ?.trim()
    ?.removeSurrounding("\"")
    ?.takeIf { it.isNotEmpty() }

internal fun readHostFileOrNull(path: String): String? =
    File(path).takeIf { it.isFile && it.canRead() }?.let { runCatching { it.readText() }.getOrNull() }

/** Captures host OS/CPU/memory/JVM/Docker/git metadata, supporting both macOS (`sysctl`) and Linux (`/proc`). */
internal fun readEnvironment(
    repository: File?,
    exec: (Array<String>) -> String?,
    procCpuInfo: () -> String?,
    procMemInfo: () -> String?,
    osRelease: () -> String?,
): Map<String, Any?> = mapOf(
    "os" to "${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}",
    "cpu" to (
        exec(arrayOf("sysctl", "-n", "machdep.cpu.brand_string"))?.trim()?.ifEmpty { null }
            ?: procCpuInfo()?.let(::parseLinuxCpuInfo)
            ?: exec(arrayOf("uname", "-m"))?.trim()?.ifEmpty { null }
        ),
    "cores" to Runtime.getRuntime().availableProcessors(),
    "memoryGb" to (
        exec(arrayOf("sysctl", "-n", "hw.memsize"))?.trim()?.toLongOrNull()?.let { it / (1L shl 30) }
            ?: procMemInfo()?.let(::parseLinuxMemInfoGb)
        ),
    "osVersion" to (
        exec(arrayOf("sw_vers", "-productVersion"))?.trim()?.ifEmpty { null }
            ?: osRelease()?.let(::parseLinuxOsRelease)
        ),
    "loadGeneratorJvm" to "${System.getProperty("java.vm.vendor")} ${System.getProperty("java.vm.name")} ${System.getProperty("java.version")}",
    "docker" to exec(arrayOf("docker", "version", "--format", "{{.Server.Version}}"))?.trim(),
    "dockerCpus" to exec(arrayOf("docker", "info", "--format", "{{.NCPU}}"))?.trim(),
    "dockerMemory" to exec(arrayOf("docker", "info", "--format", "{{.MemTotal}}"))?.trim()?.toLongOrNull()?.let {
        "${it / (1L shl 20)} MiB"
    },
    "commit" to repository?.let { exec(arrayOf("git", "-C", it.path, "rev-parse", "HEAD"))?.trim() },
    "dirty" to repository?.let { exec(arrayOf("git", "-C", it.path, "status", "--porcelain"))?.isNotBlank() },
)

/** `[[dd-]hh:]mm:ss[.ss]` as seconds. */
private fun parsePsCpuSeconds(time: String): Double {
    val (days, clock) = if ('-' in time) time.substringBefore('-').toDouble() to time.substringAfter('-') else 0.0 to time
    return clock.split(':').fold(0.0) { total, part -> total * SIXTY + part.toDouble() } + days * SECONDS_PER_DAY
}
