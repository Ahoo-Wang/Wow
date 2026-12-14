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
private const val SIXTY = 60.0
private const val SECONDS_PER_DAY = 86_400.0
private const val PS_FIELDS = 3
private const val DEFAULT_COMMAND_TIMEOUT_SECONDS = 30L
private const val KAFKA_OFFSETS_TIMEOUT_SECONDS = 60L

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

/** `[[dd-]hh:]mm:ss[.ss]` as seconds. */
private fun parsePsCpuSeconds(time: String): Double {
    val (days, clock) = if ('-' in time) time.substringBefore('-').toDouble() to time.substringAfter('-') else 0.0 to time
    return clock.split(':').fold(0.0) { total, part -> total * SIXTY + part.toDouble() } + days * SECONDS_PER_DAY
}
