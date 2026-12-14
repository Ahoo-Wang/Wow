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

import java.net.URI
import java.time.Instant

/** The results of a run: the JSON the report is built from, and a short Markdown summary of it. */
object Report {
    private const val MICROS_PER_MILLI = 1_000.0
    private val PERCENTILES = listOf("p50" to 50.0, "p95" to 95.0, "p99" to 99.0, "p999" to 99.9)

    /** A histogram's percentiles and max in milliseconds. */
    fun latencies(histogram: Histogram): Map<String, Double> = buildMap {
        PERCENTILES.forEach { (name, percentile) -> put(name, histogram.percentile(percentile) / MICROS_PER_MILLI) }
        put("max", histogram.max / MICROS_PER_MILLI)
        put("mean", histogram.mean / MICROS_PER_MILLI)
    }

    fun result(
        label: String,
        mix: Mix,
        rate: Double,
        warmUp: Int,
        measure: Int,
        keys: KeyChooser,
        seed: Long,
        targets: List<URI>,
        startedAt: Instant,
        measured: OpenLoop.Measured,
        inFlight: InFlightCap,
        resources: Map<String, Any?>?,
        environment: Map<String, Any?>,
        meta: Map<String, String>,
    ): Map<String, Any?> = mapOf(
        "schema" to "wow-e2e-bench/run/1",
        "label" to label,
        "scenario" to mix.label,
        "scenarioDescription" to mix.description,
        "startedAt" to startedAt.toString(),
        "load" to mapOf(
            "model" to "open loop, fixed arrival rate; latency from each operation's scheduled time",
            "rate" to rate,
            "warmUpSeconds" to warmUp,
            "measureSeconds" to measure,
            "seed" to seed,
            "keys" to keys.describe(),
            "targets" to targets.map { it.toString() },
            // What bound the operations outstanding: a run that counts `generator-overload` hit this cap.
            "inFlightCap" to inFlight.cap,
            "inFlightBoundBy" to inFlight.boundBy,
        ),
        "results" to results(measured, measure),
        "resources" to resources,
        "environment" to environment,
        "meta" to meta,
    )

    /** What the measured phase of [measure] seconds did: its operations, errors, latencies and seconds. */
    private fun results(measured: OpenLoop.Measured, measure: Int): Map<String, Any?> {
        val ok = measured.latency.count
        val errors = measured.errors.mapValues { it.value.sum() }.toSortedMap()
        val failed = errors.values.sum()
        val seconds = perSecond(measured, measure)
        val worstSecond = seconds.maxByOrNull { it["p99Ms"] as Double }
        return mapOf(
            "scheduled" to measured.scheduled.get(),
            "ok" to ok,
            "failed" to failed,
            "errors" to errors,
            "errorPercent" to percent(failed, ok + failed),
            "throughput" to ok.toDouble() / measure,
            "latencyMs" to latencies(measured.latency),
            "worstSecondP99Ms" to worstSecond?.get("p99Ms"),
            "worstSecond" to worstSecond?.get("second"),
            "maxSendLagMs" to measured.maxSendLagNanos.get() / OpenLoop.NANOS_PER_MICRO / MICROS_PER_MILLI,
            "rerouted" to measured.rerouted,
            // The warm-up's too: every operation sent that reached its completion point, and every one that failed.
            "sent" to mapOf("ok" to measured.sentOk.sum(), "failed" to measured.sentFailed.sum()),
            "failedLatencyMs" to latencies(measured.errorLatency),
            "byScenario" to byScenario(measured, measure),
            "perSecond" to seconds,
            "histogram" to mapOf(
                "unit" to "microseconds",
                "subBucketBits" to Histogram.SUB_BITS,
                "buckets" to measured.latency.buckets(),
            ),
        )
    }

    /** Each measured second that completed an operation: its count, p50, p99 and max. */
    private fun perSecond(measured: OpenLoop.Measured, measure: Int): List<Map<String, Any>> =
        (0 until measure).mapNotNull { index ->
            measured.perSecond.get(index)?.let { histogram ->
                mapOf(
                    "second" to index,
                    "ok" to histogram.count,
                    "p50Ms" to histogram.percentile(50.0) / MICROS_PER_MILLI,
                    "p99Ms" to histogram.percentile(99.0) / MICROS_PER_MILLI,
                    "maxMs" to histogram.max / MICROS_PER_MILLI,
                )
            }
        }

    /** A mix's scenarios, each apart: what completed, what failed, its latencies; null for one scenario. */
    private fun byScenario(measured: OpenLoop.Measured, measure: Int): Map<String, Any?>? =
        measured.byScenario.keys.plus(measured.failedByScenario.keys).toSet()
            .associate { scenario ->
                val histogram = measured.byScenario[scenario] ?: Histogram()
                scenario.label to mapOf(
                    "ok" to histogram.count,
                    "failed" to (measured.failedByScenario[scenario]?.sum() ?: 0L),
                    "throughput" to histogram.count.toDouble() / measure,
                    "latencyMs" to latencies(histogram),
                )
            }
            .takeIf { it.isNotEmpty() }

    /** A few lines for a person: what ran, how fast, how long it took, what it cost. */
    @Suppress("UNCHECKED_CAST")
    fun summary(result: Map<String, Any?>): String {
        val load = result["load"] as Map<String, Any?>
        val results = result["results"] as Map<String, Any?>
        val latency = results["latencyMs"] as Map<String, Double>
        val meta = result["meta"] as Map<String, String>
        val resources = result["resources"] as Map<String, Any?>?
        val keys = load["keys"] as Map<String, Any?>
        return buildString {
            appendLine("# ${result["label"]}: ${result["scenario"]}")
            appendLine()
            appendLine(
                "${result["scenarioDescription"]}; ${meta.entries.joinToString(", ") { "${it.key} ${it.value}" }}."
            )
            appendLine()
            appendLine(
                "Open loop at ${load["rate"]}/s, ${keys["distribution"]} over ${keys["accounts"]} accounts, " +
                    "${load["warmUpSeconds"]} s warm-up, ${load["measureSeconds"]} s measured.",
            )
            appendLine()
            appendLine("| Throughput | OK | Failed | p50 | p95 | p99 | p999 | Max | Worst-second p99 |")
            appendLine("| --- | --- | --- | --- | --- | --- | --- | --- | --- |")
            appendLine(
                "| ${"%.1f".format(results["throughput"] as Double)}/s | ${results["ok"]} | ${results["failed"]} | " +
                    "${ms(latency["p50"])} | ${ms(latency["p95"])} | ${ms(latency["p99"])} | ${ms(latency["p999"])} | " +
                    "${ms(latency["max"])} | ${ms(results["worstSecondP99Ms"] as Double?)} |",
            )
            (results["errors"] as Map<String, Long>).takeIf { it.isNotEmpty() }?.let { appendLine("\nErrors: $it") }
            (results["rerouted"] as Long?)?.takeIf { it > 0 }?.let {
                appendLine("\nRerouted: $it operations a node refused ran on the next node.")
            }
            (results["byScenario"] as Map<String, Map<String, Any?>>?)?.let { appendScenarios(it) }
            resources?.let { appendResources(it) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun StringBuilder.appendScenarios(byScenario: Map<String, Map<String, Any?>>) {
        appendLine()
        appendLine("| Scenario | Throughput | OK | Failed | p50 | p99 | p999 |")
        appendLine("| --- | --- | --- | --- | --- | --- | --- |")
        byScenario.forEach { (label, scenario) ->
            val latency = scenario["latencyMs"] as Map<String, Double>
            appendLine(
                "| $label | ${"%.1f".format(scenario["throughput"] as Double)}/s | ${scenario["ok"]} | ${scenario["failed"]} | " +
                    "${ms(latency["p50"])} | ${ms(latency["p99"])} | ${ms(latency["p999"])} |",
            )
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun StringBuilder.appendResources(resources: Map<String, Any?>) {
        // Results from before the modes (#8669) read every probe: diagnostic.
        appendLine()
        appendLine("Mode: ${resources["mode"] ?: "diagnostic"}.")
        (resources["loadGenerator"] as Map<String, Any?>?)?.let {
            appendLine()
            appendLine(
                "Load generator: ${"%.2f".format(it["averageCores"] as Double)} cores of " +
                    "${it["availableProcessors"]} available to it.",
            )
        }
        val processes = resources["processes"] as Map<String, Map<String, Any?>>?
        if (!processes.isNullOrEmpty()) {
            appendLine()
            appendLine("| Process | CPU (cores) | RSS max | Heap used max | GC count | GC time |")
            appendLine("| --- | --- | --- | --- | --- | --- |")
            processes.forEach { (name, process) -> appendLine(processRow(name, process)) }
        }
        appendContainers(resources["containers"] as Map<String, Map<String, Any?>>?)
        // Each store's counters between the samples nearest the measured phase's edges (Kafka's: the warm-up to the
        // drain), and the seconds they cover, or why a read was missing (#9172).
        val stores = (resources["stores"] as Map<String, Map<String, Any?>?>?)
            ?.filterValues { it?.get("delta") != null || it?.get("missing") != null }
        if (!stores.isNullOrEmpty()) {
            appendLine()
            stores.forEach { (store, counters) ->
                if (counters!!["delta"] != null) {
                    appendLine(
                        "Store operations, $store (seconds ${counters["fromSecond"]} to ${counters["toSecond"]}): ${counters["delta"]}",
                    )
                } else {
                    appendLine("Store operations, $store: missing (${counters["missing"]})")
                }
            }
        }
        (resources["publishedStream"] as Map<String, Any?>?)?.let { stream ->
            appendLine()
            appendLine(publishedLine(stream))
        }
        notReadLines(resources).forEach {
            appendLine()
            appendLine(it)
        }
        // PostgreSQL's commits and WAL flushes per second over the measured phase (B.O-3).
        val series = resources["postgresSeries"] as List<Map<String, Any?>>?
        if (!series.isNullOrEmpty()) {
            fun column(key: String) = series.map { (it[key] as Number).toDouble() }
            val syncMs = column("wal_sync_time")
            appendLine()
            appendLine(
                "PostgreSQL per second: commits ${"%.0f".format(column("xact_commit").average())}, WAL flushes " +
                    "${"%.0f".format(column("wal_sync").average())}, WAL flush time ${"%.0f".format(syncMs.average())} ms " +
                    "(max ${"%.0f".format(syncMs.max())} ms), WAL write time ${"%.0f".format(column("wal_write_time").average())} ms",
            )
        }
    }

    /** Each container's CPU and memory: from `docker stats` (diagnostic) or its cgroup at the edges (clean). */
    private fun StringBuilder.appendContainers(containers: Map<String, Map<String, Any?>>?) {
        if (!containers.isNullOrEmpty()) {
            appendLine()
            appendLine("| Container | CPU avg | CPU max | Memory |")
            appendLine("| --- | --- | --- | --- |")
            containers.forEach { (name, container) ->
                val max = (container["cpuPercentMax"] as Double?)?.let { "%.1f%%".format(it) } ?: NOT_READ
                val memory = container["lastMemory"] ?: container["memoryEndMb"]?.let { end ->
                    "%.0f MiB at the end, peak %s".format(
                        end as Double,
                        (container["memoryPeakMb"] as Double?)?.let { "%.0f MiB".format(it) } ?: "-",
                    )
                }
                appendLine("| $name | ${"%.1f".format(container["cpuPercentAverage"] as Double)}% | $max | $memory |")
            }
        }
    }

    /**
     * A clean run's lines for its edges' anomalies (a start edge read late, a container's CPU not read) and for what it
     * did not read (Resources.NOT_READ_IN_CLEAN), so the report does not imply them.
     */
    @Suppress("UNCHECKED_CAST")
    fun notReadLines(resources: Map<String, Any?>): List<String> =
        (resources["anomalies"] as List<Map<String, String>>?).orEmpty().map { "Anomaly: ${it["detail"]}." } +
            (resources["notRead"] as List<String>?).orEmpty().map { "Not read in clean mode: $it." }

    /** The published stream's line: its appends and publications a second, its worst lag and its catch-up. */
    @Suppress("UNCHECKED_CAST")
    fun publishedLine(stream: Map<String, Any?>): String {
        val name = "Published stream ${stream["stream"]}"
        stream["missing"]?.let { return "$name: $it" }
        (stream["lagAtDrain"] as Map<String, Any?>?)?.let { return drainLine(name, stream, it) }
        val lag = stream["maxLag"] as Map<String, Any?>?
        val seconds = stream["maxLagSeconds"] as Map<String, Any?>?
        val catchUp = catchUpText(stream)
        val checkpointed = if (stream["checkpointed"] == true) "" else " (no checkpoint of ${stream["subscription"]}: every lag is the head)"
        // What the measured phase read less often (PublishedStream.EVERY_ROUNDS): the lag in seconds, on MongoDB the heads.
        val every = stream["everyRounds"]?.let { rounds ->
            val read = if (stream["headsEveryRound"] == false) {
                "the heads and the lag in seconds (entries and rates in $rounds s steps)"
            } else {
                "the lag in seconds"
            }
            "; read every $rounds s in the measured phase: $read"
        } ?: ""
        return "$name$checkpointed: appended ${"%.0f".format(stream["appendedPerSecond"])}/s, published " +
            "${"%.0f".format(stream["publishedPerSecond"])}/s; worst lag ${lag?.get("entries") ?: 0} entries " +
            "(partition ${lag?.get("partition") ?: "-"}), ${"%.1f".format(seconds?.get("seconds") ?: 0.0)} s " +
            "(aggregate ${seconds?.get("aggregate") ?: "-"}); $catchUp$every"
    }

    /** A clean run's published stream, read from the drain on: its backlog at the drain and its catch-up. */
    private fun drainLine(name: String, stream: Map<String, Any?>, drain: Map<String, Any?>): String {
        val oldest = (drain["oldestSeconds"] as Double?)?.let { ", the oldest waiting %.1f s".format(it) } ?: ""
        return "$name (read from the drain on, clean mode): ${drain["entries"]} entries behind at the drain's " +
            "first read$oldest; ${catchUpText(stream)}"
    }

    private fun catchUpText(stream: Map<String, Any?>): String =
        (stream["catchUpSeconds"] as Double?)?.let { "caught up %.1f s after the load".format(it) }
            ?: "not caught up ${stream["catchUpLimitSeconds"]} s after the drain, ${stream["lagAtEnd"]} entries behind"

    /** A peak's cell: the peak when it was read, else what was read at the end, said not read (clean mode). */
    private fun peakOrEnd(peak: Double?, end: Double?): String =
        peak?.let { "%.0f MB".format(it) } ?: end?.let { "$NOT_READ (%.0f MB at the end)".format(it) } ?: "-"

    @Suppress("UNCHECKED_CAST")
    private fun processRow(name: String, process: Map<String, Any?>): String {
        val gc = process["gc"] as Map<String, Any?>
        val delta = gc["delta"] as Map<String, Double>?
        val count = delta?.let { (it["YGC"] ?: 0.0) + (it["FGC"] ?: 0.0) + (it["CGC"] ?: 0.0) }
        val heap = peakOrEnd(gc["heapUsedMaxMb"] as Double?, gc["heapUsedEndMb"] as Double?)
        val time = delta?.get("GCT")?.let { "%.3f s".format(it) } ?: "-"
        val rss = peakOrEnd(process["rssMaxMb"] as Double?, process["rssEndMb"] as Double?)
        val cores = (process["averageCores"] as Number?)?.toDouble()?.let { "%.2f".format(it) }
            ?: (process["cpuMissing"] as String?)?.let { "missing ($it)" }
            ?: "-"
        return "| $name | $cores | " +
            "$rss | $heap | ${count?.let { "%.0f".format(it) } ?: "-"} | $time |"
    }

    private const val NOT_READ = "not read in clean mode"

    private fun ms(value: Double?): String = value?.let { "%.1f ms".format(it) } ?: "-"
}
