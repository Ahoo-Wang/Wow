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

/**
 * The sampled lines of [Resources]: each sample is the time it arrived (epoch milliseconds) and its values, and the
 * measured phase a range of those times.
 */
object Samples {
    private const val MILLIS_PER_SECOND = 1_000.0
    private const val UTIME = 11
    private const val STIME = 12
    private const val RSS_PAGES = 21
    private const val KB_PER_MB = 1_024.0

    // `/proc/diskstats`: major, minor, name, then the counters (Documentation/admin-guide/iostats.rst).
    private const val DISK_FIELDS = 14
    private const val DISK_NAME = 2
    private const val DISK_WRITES = 7
    private const val DISK_SECTORS_WRITTEN = 9
    private const val DISK_WRITE_MS = 10
    private const val DISK_IO_MS = 12
    private const val DISK_FLUSHES = 18
    private const val DISK_FLUSH_MS = 19
    private const val SECTOR_KB = 0.5
    private val PARTITION = Regex("""^((sd|vd|xvd|hd)[a-z]+\d+|(nvme\d+n\d+|mmcblk\d+)p\d+)$""")

    /** [line] split by [separator] into numbers named [names], or null when it is not such a line. */
    fun columns(line: String, names: List<String>, separator: Char): Map<String, Double>? {
        val values = line.trim().split(separator).map { it.trim().toDoubleOrNull() }
        if (values.size != names.size || values.any { it == null }) return null
        return names.zip(values.map { it!! }).toMap()
    }

    /** A store sample's own time, its `epoch` column in milliseconds: its output may reach the reader late. */
    fun at(sample: Map<String, Double>): Long = ((sample["epoch"] ?: 0.0) * MILLIS_PER_SECOND).toLong()

    /** The lines of [samples] that arrived inside [window]. */
    fun within(samples: List<Pair<Long, String>>, window: LongRange): List<String> =
        samples.filter { it.first in window }.map { it.second }

    /** One container's cgroup counters at an edge: CPU used (µs), memory now and its peak (bytes; -1 unknown). */
    data class Cgroup(val id: String, val usageMicros: Long, val memory: Long, val memoryPeak: Long)

    /**
     * A usage reader's `@<epoch ms>,<name>=<usage_usec>,…` line (Resources.startUsage) as its time and each container's
     * cumulative CPU in µs, or null when it is not one; a container without a number is left out.
     */
    fun usage(line: String): Pair<Long, Map<String, Long>>? {
        val fields = line.trim().split(',')
        val at = fields.first().takeIf { it.startsWith("@") }?.drop(1)?.toLongOrNull() ?: return null
        return at to fields.drop(1).mapNotNull { field ->
            val name = field.substringBefore('=', "")
            field.substringAfter('=', "").toLongOrNull()?.takeIf { name.isNotEmpty() }?.let { name to it }
        }.toMap()
    }

    /** An edge reader's `cgroup|<id>|<usage_usec>|<memory.current>|<memory.peak>` line, or null when it is not one. */
    fun cgroup(line: String): Cgroup? {
        val fields = line.trim().split('|')
        if (fields.size != CGROUP_FIELDS || fields[0] != "cgroup") return null
        return Cgroup(
            id = fields[1],
            usageMicros = fields[2].toLongOrNull() ?: return null,
            memory = fields[3].toLongOrNull() ?: return null,
            memoryPeak = fields[4].toLongOrNull() ?: -1L,
        )
    }

    /**
     * Each container's figures between two edges (clean mode): its average CPU over the span, from its cgroup's usage
     * counter, in percent of one core as `docker stats` gives it, its core-seconds, and its memory at the end and its
     * peak since it started. [ids] names each container's id; one missing at either edge is left out.
     */
    fun cgroupContainers(
        ids: Map<String, String>,
        before: Map<String, Cgroup>,
        after: Map<String, Cgroup>,
        beforeAt: Long,
        afterAt: Long,
    ): Map<String, Any?> {
        val seconds = (afterAt - beforeAt) / MILLIS_PER_SECOND
        if (seconds <= 0) return emptyMap()
        return ids.mapNotNull { (name, id) ->
            val start = before[id] ?: return@mapNotNull null
            val end = after[id] ?: return@mapNotNull null
            val coreSeconds = (end.usageMicros - start.usageMicros) / MICROS
            name to mapOf(
                "source" to "cgroup at the edges",
                "cpuPercentAverage" to coreSeconds / seconds * PERCENT,
                "cpuCoreSeconds" to coreSeconds,
                "spanSeconds" to seconds,
                "memoryEndMb" to end.memory / BYTES_PER_MB,
                "memoryPeakMb" to end.memoryPeak.takeIf { it >= 0 }?.let { it / BYTES_PER_MB },
            )
        }.toMap()
    }

    private const val CGROUP_FIELDS = 5
    private const val MICROS = 1_000_000.0
    private const val PERCENT = 100.0
    private const val BYTES_PER_MB = 1_048_576.0

    /** The last sample at or before [time], else the first one after it. */
    fun <T> atOrBefore(samples: List<Pair<Long, T>>, time: Long): Pair<Long, T>? =
        samples.lastOrNull { it.first <= time } ?: samples.firstOrNull()

    /** The first sample at or after [time], else the last one before it. */
    fun <T> atOrAfter(samples: List<Pair<Long, T>>, time: Long): Pair<Long, T>? =
        samples.firstOrNull { it.first >= time } ?: samples.lastOrNull()

    /**
     * The per-second rate of each of [keys] between consecutive samples, from the last one at or before the [window]'s
     * start to the first at or after its end; `t` is the later sample's second in the window.
     */
    fun perSecond(
        samples: List<Pair<Long, Map<String, Double>>>,
        window: LongRange,
        keys: List<String>
    ): List<Map<String, Any>> {
        val first = atOrBefore(samples, window.first) ?: return emptyList()
        val last = atOrAfter(samples, window.last) ?: return emptyList()
        val span = samples.filter { it.first in first.first..last.first }
        return span.zipWithNext().mapNotNull { (earlier, later) ->
            val seconds = (later.first - earlier.first) / MILLIS_PER_SECOND
            if (seconds <= 0) return@mapNotNull null
            mapOf("t" to (later.first - window.first) / MILLIS_PER_SECOND) +
                keys.associateWith { key -> ((later.second[key] ?: 0.0) - (earlier.second[key] ?: 0.0)) / seconds }
        }
    }

    /**
     * `/proc/diskstats` as each disk's cumulative counters, `<disk>:<counter>`: `writes` completed, `writeKb`,
     * `writeMs` (the time those writes took), `flushes` and `flushMs` (Linux 5.5 on: the cache flushes an fsync
     * issues), and `ioMs` (the time the disk was busy). A disk's line counts its partitions' I/O, so partitions are left
     * out, and so are loop and RAM devices.
     */
    fun diskStats(text: String): Map<String, Double> = buildMap {
        text.lineSequence().forEach { line ->
            val fields = line.trim().split(Regex("\\s+"))
            if (fields.size < DISK_FIELDS) return@forEach
            val disk = fields[DISK_NAME]
            if (disk.startsWith("loop") || disk.startsWith("ram") || PARTITION.matches(disk)) return@forEach
            fun field(index: Int): Double = fields.getOrNull(index)?.toDoubleOrNull() ?: 0.0
            put("$disk:writes", field(DISK_WRITES))
            put("$disk:writeKb", field(DISK_SECTORS_WRITTEN) * SECTOR_KB)
            put("$disk:writeMs", field(DISK_WRITE_MS))
            put("$disk:ioMs", field(DISK_IO_MS))
            put("$disk:flushes", field(DISK_FLUSHES))
            put("$disk:flushMs", field(DISK_FLUSH_MS))
        }
    }

    /** [value] as a Long when it is whole, for counters. */
    fun whole(value: Double): Number = if (value == Math.rint(value) && !value.isInfinite()) value.toLong() else value

    /**
     * A `/proc/<pid>/stat` line as the process's CPU seconds (user and system, [clockTicks] a second) and resident
     * memory ([pageKb] a page), or null when it is not one. The command name may hold spaces: the fields follow its `)`.
     */
    fun procStat(stat: String, clockTicks: Double, pageKb: Double): Map<String, Any>? {
        val fields = stat.substringAfterLast(')').trim().split(Regex("\\s+"))
        if (fields.size <= RSS_PAGES) return null
        val utime = fields[UTIME].toDoubleOrNull() ?: return null
        val stime = fields[STIME].toDoubleOrNull() ?: return null
        val rss = fields[RSS_PAGES].toDoubleOrNull() ?: return null
        return mapOf("cpuSeconds" to (utime + stime) / clockTicks, "rssMb" to rss * pageKb / KB_PER_MB)
    }

    /** Parses `VmRSS` (in kB) from `/proc/<pid>/status`, or null when absent/unparseable. */
    fun procStatusVmRssKb(status: String): Long? = status.lineSequence()
        .firstNotNullOfOrNull { line ->
            if (!line.startsWith("VmRSS:")) return@firstNotNullOfOrNull null
            line.substringAfter(':').trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull()
        }

    /** One container's fallback snapshot from `docker stats --no-stream` (`dstats|<name>|<cpu%>|<mem>|<net>|<block>`). */
    data class DockerStatsSnapshot(
        val name: String,
        val cpuPercent: Double,
        val memoryUsage: String,
        val memoryEndMb: Double?,
        val netIO: String,
        val blockIO: String,
    )

    private const val DSTATS_FIELDS = 6
    private val MEMORY_SIZE = Regex("""^([0-9]+(?:\.[0-9]+)?)\s*([A-Za-z]+)$""")

    /** Parses a `dstats|<name>|<cpu%>|<memUsage>|<netIO>|<blockIO>` fallback line, or null when it is not one. */
    fun dockerStatsFallback(line: String): DockerStatsSnapshot? {
        val fields = line.trim().split('|')
        if (fields.size != DSTATS_FIELDS || fields[0] != "dstats") return null
        val name = fields[1].trim().ifEmpty { return null }
        val cpu = fields[2].trim().removeSuffix("%").toDoubleOrNull() ?: return null
        val memUsage = fields[3].trim()
        return DockerStatsSnapshot(
            name = name,
            cpuPercent = cpu,
            memoryUsage = memUsage,
            memoryEndMb = parseMemoryMb(memUsage),
            netIO = fields[4].trim(),
            blockIO = fields[5].trim(),
        )
    }

    /** Parses the used memory from Docker's `MemUsage` field (e.g. `512MiB / 31.3GiB` -> `512.0`), in MiB. */
    fun parseMemoryMb(memUsage: String): Double? {
        val used = memUsage.substringBefore('/').trim()
        val match = MEMORY_SIZE.matchEntire(used) ?: return null
        val value = match.groupValues[1].toDoubleOrNull() ?: return null
        return when (match.groupValues[2].lowercase()) {
            "b" -> value / BYTES_PER_MB
            "kib" -> value / KB_PER_MB
            "kb" -> value * 1_000.0 / BYTES_PER_MB
            "mib" -> value
            "mb" -> value * 1_000_000.0 / BYTES_PER_MB
            "gib" -> value * KB_PER_MB
            "gb" -> value * 1_000_000_000.0 / BYTES_PER_MB
            "tib" -> value * KB_PER_MB * KB_PER_MB
            "tb" -> value * 1_000_000_000_000.0 / BYTES_PER_MB
            else -> null
        }
    }
}
