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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The cost of a run, captured beside it over its measured phase:
 *
 * - each server JVM ([processes], name to pid): its CPU time and resident memory every second (`/proc` on Linux, `ps`
 *   elsewhere), its garbage collector and heap from `jstat -gc` every [GC_SAMPLE_MILLIS] (a JVM of its own per
 *   server, a tenth of a core at one a second), and the bytes it allocated ([Allocations]), so the results give bytes
 *   per operation beside CPU;
 * - each container ([containers]): its CPU and memory from one `docker stats` stream;
 * - the stores' operation counters: MongoDB's `serverStatus().opcounters` with its journal's syncs, its write
 *   concern's waits, its operations' latencies, its transactions aborted and its write conflicts ([mongoContainer]),
 *   and PostgreSQL's `pg_stat_database` of [postgresDatabase] with `pg_stat_wal` ([postgresContainer]), each from one
 *   session that prints them every second, and the end offsets of every Kafka topic and partition ([kafkaContainer]);
 * - a [published] stream: its partitions' heads, the transport sink's checkpoints and the oldest commit waiting above
 *   them, every second from one more session of the store's ([PublishedStream]; on MongoDB in [mongoDatabase]), which
 *   goes on after the measured phase until the stream caught up or [catchUpLimitSeconds] passed since the drain.
 *
 * Every session of a store's (its counters' and the published stream's) runs its client in a container of its own
 * beside the store's ([beside]): the store's image, so the same `mongosh` or `psql`, on the store's network, on
 * [samplerCpus] when set, and outside [containers], so neither its CPU nor its CPU set is the store's (#8659). What
 * the store does to answer them is the store's, in both arms of a pair alike.
 *
 * Two modes ([Mode], #8669). **Diagnostic** is all of the below. **Clean**, the default, reads nothing during the
 * warm-up and the measured phase: at the `edge` phase ([edge], before the measured clock starts) and at the stop, one
 * reader beside the store reads every container's cgroup counters (CPU used, memory) from the host's side and the
 * store's counters once, the servers' CPU, allocations and collectors are read once, and the published stream is read
 * only from the drain on, so its lag at the drain and its catch-up stay. What clean cannot give (the per-second
 * series, the peaks, the published stream in the measured phase) is absent from its results, named in `notRead`.
 *
 * Nothing starts inside the measured phase (B.O-2): [prepare], at the warm-up, starts every sampling process, opens
 * the allocation connections and reads the Kafka offsets once (`kafka-get-offsets` is a JVM of its own, run in a container
 * beside Kafka's); [start] and
 * [stop] only read what is already running, and [complete], after the drain, waits for the published stream to catch
 * up and reads the Kafka offsets again. The stores' counters at the phase's edges are the samples nearest to them;
 * PostgreSQL's also give a per-second series of commits and WAL writes and flushes (B.O-3), and MongoDB's one of its
 * writes and journal syncs. The samplers are a few percent of a core; the results say what they were. The published
 * stream's reads are the store's to answer: on PostgreSQL one statement a second, on MongoDB the checkpoints' and the
 * counters' queries a second, and two queries a partition (its head, its oldest commit) every
 * [PublishedStream.EVERY_ROUNDS]th second while the log grows, every second from the drain.
 */
class Resources(
    private val processes: Map<String, Long>,
    private val containers: List<String>,
    private val mongoContainer: String?,
    private val postgresContainer: String?,
    private val postgresDatabase: String,
    private val kafkaContainer: String?,
    private val mongoDatabase: String = DEFAULT_DATABASE,
    private val published: PublishedStream? = null,
    private val samplerCpus: String? = null,
    private val catchUpLimitSeconds: Int = DEFAULT_CATCH_UP_LIMIT_SECONDS,
    private val mode: Mode = Mode.CLEAN,
    private val runCommand: (List<String>, Long) -> CommandOutcome = { cmd, timeout ->
        executeOutcome(*cmd.toTypedArray(), timeoutSeconds = timeout)
    },
    private val useProc: Boolean = File("/proc/self/stat").exists(),
    private val procStat: ((Long) -> String?)? = null,
    private val remote: RemoteTargets = RemoteTargets.EMPTY,
    private val connectJmx: (Allocations.JmxTarget) -> Allocations.Reader? = Allocations::connect,
    private val startStream: (List<String>, String?, MutableList<Process>, (String) -> Unit) -> Unit = ::launchStream,
) {
    /** How much a run reads beside its measurement (#8669). */
    enum class Mode(val label: String) {
        CLEAN("clean"),
        DIAGNOSTIC("diagnostic"),
        ;

        companion object {
            /** `--mode=clean|diagnostic`; clean when not given. */
            fun of(option: String?): Mode = when (option) {
                null, "clean" -> CLEAN
                "diagnostic" -> DIAGNOSTIC
                else -> throw IllegalArgumentException("--mode is clean or diagnostic, not '$option'.")
            }
        }
    }

    private val clean = mode == Mode.CLEAN

    private val remoteProcessesByName: Map<String, RemoteProcess> = remote.processes.associateBy { it.name }
    private val jmxTargetsByName: Map<String, Allocations.JmxTarget> = remote.jmxTargets.associateBy { it.name }
    private val allProcessNames: List<String> =
        (processes.keys + remoteProcessesByName.keys + jmxTargetsByName.keys).distinct()
    private val processPids: Map<String, Long?> =
        allProcessNames.associateWith { name -> processes[name] ?: remoteProcessesByName[name]?.pid }

    private val psSamples = mutableListOf<Map<String, Any>>()
    private val gcLines = processes.keys.associateWith { mutableListOf<Pair<Long, String>>() }
    private val dockerLines = mutableListOf<Pair<Long, String>>()
    private val mongoSamples = mutableListOf<Pair<Long, Map<String, Double>>>()
    private val postgresSamples = mutableListOf<Pair<Long, Map<String, Double>>>()
    private val diskSamples = mutableListOf<Pair<Long, Map<String, Double>>>()
    private val publishedSamples = mutableListOf<PublishedStream.Sample>()
    private val samplers = mutableListOf<Process>()
    private val publishedSamplers = mutableListOf<Process>()

    /** When the published stream's last read arrived, on this machine's clock. */
    @Volatile
    private var publishedReadAt = 0L
    private var allocations: Map<String, Allocations.Reader?> = emptyMap()
    private var psThread: Thread? = null
    private var preparedAt = 0L
    private var readyAt = 0L
    private var startedAt = 0L
    private var stoppedAt = 0L
    private var kafkaBefore: Pair<Long, Read<Map<String, Map<Int, Long>>>>? = null

    @Volatile
    private var sampling = false
    private var loadCpuBefore: Map<Long, Double> = emptyMap()
    private var cpuBefore: CpuSnapshot = CpuSnapshot(emptyMap(), emptyMap())
    private var jmxCpuBefore: Map<String, Double?> = emptyMap()
    private var allocatedBefore: Map<String, Long?> = emptyMap()
    private var gcBefore: Map<String, Allocations.Gc?> = emptyMap()

    /** The clean mode's edges: when each was read, and every container's cgroup counters then. */
    private var edgeStart: Edge? = null
    private var remoteEdgesStart: Map<String, RemoteEdge> = emptyMap()
    private var cpuBeforeAt = 0L
    private var containerIds: Map<String, String> = emptyMap()

    /** What [stop] captured, once it has; [complete] adds the published stream and the Kafka offsets. */
    val stopped = AtomicReference<Map<String, Any?>>()

    /**
     * Starts every sampling process and opens the allocation connections, at the warm-up: the first attach starts a
     * JVM's management agent, and `mongosh`, `psql` and `jstat` take a moment to start, none of which may land in the
     * measured phase. The Kafka offsets are read last, once.
     */
    fun prepare() {
        preparedAt = System.currentTimeMillis()
        containerIds = containers.mapNotNull { name ->
            execute("docker", "inspect", "-f", "{{.Id}}", name)?.trim()?.ifEmpty { null }?.let { name to it }
        }.toMap()
        if (!clean) {
            prepareDiagnosticLocal()
            prepareDiagnosticRemote()
            published?.let(::samplePublished)
        }
        allocations = connectAllocations()
        readyAt = System.currentTimeMillis()
        kafkaBefore = readKafkaBefore()
    }

    private fun prepareDiagnosticLocal() {
        processes.forEach { (name, pid) ->
            stream(listOf(JSTAT, "-gc", "-t", pid.toString(), GC_SAMPLE_MILLIS.toString())) { line ->
                synchronized(gcLines) { gcLines.getValue(name) += System.currentTimeMillis() to line }
            }
        }
        if (containers.isNotEmpty()) {
            val format = "{{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}\t{{.NetIO}}\t{{.BlockIO}}"
            stream(listOf("docker", "stats", "--format", format) + containers) { line ->
                synchronized(dockerLines) { dockerLines += System.currentTimeMillis() to line }
            }
        }
        mongoContainer?.let { container ->
            val sampler = beside(container, "counters", "mongosh") ?: return@let
            stream(sampler + listOf("--quiet", "--port", mongoPort, "--eval", MONGO_LOOP), onLine = ::keepMongoSample)
        }
        postgresContainer?.let { container ->
            val command = beside(container, "counters", "psql") ?: return@let
            stream(
                command + listOf("-h", "127.0.0.1", "-U", "postgres", "-d", postgresDatabase, "-XqtA"),
                input = "${postgresQuery(postgresDatabase)}\n\\watch ${SAMPLE_MILLIS / MILLIS_PER_SECOND}\n",
                onLine = ::keepPostgresSample,
            )
        }
    }

    private fun prepareDiagnosticRemote() {
        remote.containers.groupBy { it.target }.forEach { (host, hostContainers) ->
            val rename = hostContainers.associate { it.container to it.name }
            stream(remote.ssh.command(host, SshConfig.dockerStatsScript(hostContainers))) { line ->
                val normalized = normalizeDockerStatsLine(line, rename)
                synchronized(dockerLines) { dockerLines += System.currentTimeMillis() to normalized }
            }
        }
        remote.mongo?.let { store ->
            remoteSidecars.track(store.target, "${store.container}-counters")
            val script = SshConfig.mongoStreamScript(store, mongoPort, null, MONGO_LOOP, role = "counters")
            stream(remote.ssh.command(store.target, script), onLine = ::keepMongoSample)
        }
        remote.postgres?.let { store ->
            remoteSidecars.track(store.target, "${store.container}-counters")
            val script = SshConfig.postgresStreamScript(store, postgresDatabase, role = "counters")
            stream(
                remote.ssh.command(store.target, script),
                input = "${postgresQuery(postgresDatabase)}\n\\watch ${SAMPLE_MILLIS / MILLIS_PER_SECOND}\n",
                onLine = ::keepPostgresSample,
            )
        }
    }

    private fun keepMongoSample(line: String) {
        Samples.columns(line, MONGO_COLUMNS, ' ')
            ?.let { synchronized(mongoSamples) { mongoSamples += Samples.at(it) to it } }
    }

    private fun keepPostgresSample(line: String) {
        Samples.columns(line, POSTGRES_COLUMNS, '|')
            ?.let { synchronized(postgresSamples) { postgresSamples += Samples.at(it) to it } }
    }

    private fun connectAllocations(): Map<String, Allocations.Reader?> = allProcessNames.associateWith { name ->
        jmxTargetsByName[name]?.let(connectJmx) ?: processes[name]?.let(Allocations::connect)
    }

    private fun readKafkaBefore(): Pair<Long, Read<Map<String, Map<Int, Long>>>>? = when {
        remote.kafka != null -> System.currentTimeMillis() to readRemoteKafkaOffsets(remote.kafka, remote.ssh, runCommand)
        kafkaContainer != null -> System.currentTimeMillis() to kafkaOffsets(kafkaContainer)
        else -> null
    }

    private val usageSamples = mutableListOf<Pair<Long, Map<String, Long>>>()
    private val remoteUsageSamples = mutableMapOf<String, MutableList<Pair<Long, Map<String, Long>>>>()

    /**
     * Starts the settle's reader of [containers]' (and remote containers') CPU (#8666): locally one container beside
     * them (`<store>-usage`) with `--cgroupns=host`; remotely one SSH stream per host reading `/sys/fs/cgroup` directly.
     * False with no container.
     */
    fun startUsage(): Boolean {
        var started = false
        if (remote.containers.isNotEmpty()) {
            remote.containers.groupBy { it.target }.forEach { (host, hostContainers) ->
                val list = synchronized(remoteUsageSamples) {
                    remoteUsageSamples.getOrPut(host) { mutableListOf() }
                }
                stream(remote.ssh.command(host, SshConfig.usageScript(hostContainers))) { line ->
                    Samples.usage(line)?.let { synchronized(list) { list += it } }
                }
                started = true
            }
        }
        val first = usageReaderBase ?: return started
        val ids = containers.mapNotNull { name ->
            execute("docker", "inspect", "-f", "{{.Id}}", name)?.trim()?.ifEmpty { null }?.let { "$name=$it" }
        }
        val image = execute("docker", "inspect", "-f", "{{.Image}}", first)?.trim()?.ifEmpty { null } ?: return started
        execute("docker", "rm", "-f", "$first-usage")
        val script = "$READER_CLOCK; dirs=''; for pair in \"\$@\"; do dirs=\"\$dirs \${pair%%=*}=" +
            "\$(find /sys/fs/cgroup -maxdepth 5 -type d -name \"*\${pair#*=}*\" | head -1)\"; done; " +
            "while :; do line=\"@\$(now)\"; for pair in \$dirs; do " +
            "u=\$(sed -n 's/^usage_usec //p' \"\${pair#*=}/cpu.stat\" 2>/dev/null); " +
            "[ -n \"\$u\" ] && line=\"\$line,\${pair%%=*}=\$u\"; done; echo \"\$line\"; sleep 1; done"
        stream(
            listOf("docker", "run", "--rm", "--init", "--name", "$first-usage", "--cgroupns=host") +
                samplerCpus?.let { listOf("--cpuset-cpus", it) }.orEmpty() +
                listOf("--entrypoint", "sh", image, "-c", script, "sh") + ids,
        ) { line -> Samples.usage(line)?.let { synchronized(usageSamples) { usageSamples += it } } }
        return true
    }

    /** Each container's cores between the reader's last two samples ([startUsage]); empty before two. */
    fun containerCores(): Map<String, Double> = buildMap {
        putAll(coresFromUsage(synchronized(usageSamples) { usageSamples.takeLast(2) }))
        val hosts = synchronized(remoteUsageSamples) { remoteUsageSamples.values.toList() }
        hosts.forEach { list ->
            putAll(coresFromUsage(synchronized(list) { list.takeLast(2) }))
        }
    }

    /** Stops the settle's reader and removes its container. */
    fun stopUsage() {
        samplers.forEach { it.destroy() }
        usageReaderBase?.let { execute("docker", "rm", "-f", "$it-usage") }
    }

    /** The store's container, which the settle waits for; the others it reads are recorded. */
    val storeName: String?
        get() {
            val remoteStore = remote.postgres ?: remote.mongo
            if (remoteStore != null) {
                return remote.containers.firstOrNull {
                    it.target == remoteStore.target && it.container == remoteStore.container
                }?.name ?: remoteStore.container
            }
            return postgresContainer ?: mongoContainer
        }

    /** The container whose image and name the settle's reader takes: the store's, else the first. */
    private val usageReaderBase: String? get() = postgresContainer ?: mongoContainer ?: containers.firstOrNull()

    /**
     * The clean mode's start edge, before the measured clock starts: the servers' CPU, allocations and collectors, and
     * every container's cgroup counters and the store's counters from one reader beside the store. Nothing in the
     * diagnostic mode, whose samplers run all along.
     */
    fun edge() {
        if (!clean) {
            // The containers' cgroup counters at the edges in diagnostic too, so both modes give one CPU figure.
            edgeStart = readEdge(withStore = false)
            remoteEdgesStart = readRemoteEdges(withStore = false)
            return
        }
        allocatedBefore = allocations.mapValues { (_, reader) -> reader?.read() }
        gcBefore = allocations.mapValues { (_, reader) -> reader?.readGc() }
        jmxCpuBefore = allocations.mapValues { (_, reader) -> reader?.readProcessCpuSeconds() }
        cpuBefore = readCpu()
        cpuBeforeAt = System.currentTimeMillis()
        edgeStart = readEdge()
        remoteEdgesStart = readRemoteEdges(withStore = true)
    }

    /** The measured phase starts: reads what [prepare] started, and launches nothing. */
    fun start() {
        if (clean) {
            startedAt = System.currentTimeMillis()
            loadCpuBefore = ProcessTreeCpu.snapshot()
            return
        }
        allocatedBefore = allocations.mapValues { (_, reader) -> reader?.read() }
        gcBefore = allocations.mapValues { (_, reader) -> reader?.readGc() }
        jmxCpuBefore = allocations.mapValues { (_, reader) -> reader?.readProcessCpuSeconds() }
        startedAt = System.currentTimeMillis()
        loadCpuBefore = ProcessTreeCpu.snapshot()
        cpuBefore = readCpu()
        sampling = true
        psThread = thread(name = "cpu-sampler", isDaemon = true) {
            while (sampling) {
                val at = System.currentTimeMillis() - startedAt
                readCpu().samples.forEach { (name, sample) ->
                    synchronized(psSamples) { psSamples += sample + ("process" to name) + ("t" to at) }
                }
                disks()?.let { synchronized(diskSamples) { diskSamples += System.currentTimeMillis() to it } }
                Thread.sleep(SAMPLE_MILLIS)
            }
        }
    }

    /** The measured phase ends: gives back what the samplers captured over it, for the results. */
    fun stop(): Map<String, Any?> {
        if (clean) return stopClean()
        sampling = false
        stoppedAt = System.currentTimeMillis()
        val seconds = (stoppedAt - startedAt) / MILLIS_PER_SECOND.toDouble()
        val cpuAfter = readCpu()
        val loadCpu = ProcessTreeCpu.since(loadCpuBefore, ProcessTreeCpu.snapshot())
        val allocatedAfter = allocations.mapValues { (_, reader) -> reader?.read() }
        val gcAfter = allocations.mapValues { (_, reader) -> reader?.readGc() }
        val jmxCpuAfter = allocations.mapValues { (_, reader) -> reader?.readProcessCpuSeconds() }
        val endEdge = readEdge(withStore = false)
        val remoteEdgesEnd = readRemoteEdges(withStore = false)
        psThread?.join()
        // One more sample of each store after the edge, then the sampling processes stop.
        Thread.sleep(SAMPLE_MILLIS + SAMPLE_MILLIS / 2)
        samplers.forEach { it.destroy() }
        allocations.values.forEach { it?.close() }
        val window = startedAt..stoppedAt
        val containersAtEdges = buildMap<String, Any?> {
            edgeStart?.let {
                putAll(Samples.cgroupContainers(containerIds, it.cgroups, endEdge.cgroups, it.at, endEdge.at))
            }
            putAll(remoteContainerFigures(remoteEdgesStart, remoteEdgesEnd))
        }.takeIf { edgeStart != null || remoteEdgesStart.isNotEmpty() }
        return mapOf(
            "mode" to mode.label,
            "seconds" to seconds,
            "processes" to allProcessNames.associateWith { name ->
                diagnosticProcess(name, processPids[name], cpuAfter, allocatedAfter, gcAfter, jmxCpuAfter, seconds, window)
            },
            // The load generator's CPU, its samplers' among it (ProcessTreeCpu), to tell a run it could not drive from one
            // the servers could not keep up with.
            "loadGenerator" to mapOf(
                "cpuSeconds" to loadCpu,
                "averageCores" to loadCpu / seconds,
                "availableProcessors" to Runtime.getRuntime().availableProcessors(),
            ),
            "containers" to containers(synchronized(dockerLines) { Samples.within(dockerLines.toList(), window) }),
            // The same containers from their cgroups at the edges, as the clean mode gives them.
            "containersAtEdges" to containersAtEdges,
            "stores" to stores(window),
            "postgresSeries" to synchronized(postgresSamples) {
                Samples.perSecond(postgresSamples.toList(), window, POSTGRES_SERIES)
            },
            "mongoSeries" to synchronized(mongoSamples) {
                Samples.perSecond(mongoSamples.toList(), window, MONGO_SERIES)
            },
            // The disks' writes and flushes a second (Linux): what an fsync of the stores waited on.
            "diskSeries" to synchronized(diskSamples) {
                val keys = diskSamples.firstOrNull()?.second?.keys?.toList().orEmpty()
                Samples.perSecond(diskSamples.toList(), window, keys)
            },
            // Whether every sampler was up before the measured phase began, and how long before.
            "samplersReadyBeforeMeasureSeconds" to (startedAt - readyAt) / MILLIS_PER_SECOND.toDouble(),
            "samplers" to diagnosticSamplers(),
        )
    }

    private fun resolveProcessCpu(
        name: String,
        cpuAfter: CpuSnapshot,
        jmxCpuAfter: Map<String, Double?>,
        spanSeconds: Double,
    ): ProcessCpu = computeProcessCpu(
        name = name,
        cpuBefore = cpuBefore,
        cpuAfter = cpuAfter,
        jmxBefore = jmxCpuBefore[name],
        jmxAfter = jmxCpuAfter[name],
        hasProc = name in processes || name in remoteProcessesByName,
        jmxMissing = allocations[name]?.missing,
        spanSeconds = spanSeconds,
    )

    private fun allocationsMissing(name: String, allocated: Long?): String? {
        if (allocated != null) return null
        return allocations[name]?.missing ?: if (name in jmxTargetsByName || name in processes) {
            "the attach failed"
        } else {
            "no JMX target configured"
        }
    }

    private fun diagnosticProcess(
        name: String,
        pid: Long?,
        cpuAfter: CpuSnapshot,
        allocatedAfter: Map<String, Long?>,
        gcAfter: Map<String, Allocations.Gc?>,
        jmxCpuAfter: Map<String, Double?>,
        seconds: Double,
        window: LongRange,
    ): Map<String, Any?> {
        val samples = synchronized(psSamples) { psSamples.filter { it["process"] == name } }
        val cpu = resolveProcessCpu(name, cpuAfter, jmxCpuAfter, seconds)
        val allocated = allocatedBefore[name]?.let { before -> allocatedAfter[name]?.minus(before) }
        return mapOf(
            "pid" to pid,
            "cpuSeconds" to cpu.cpuSeconds,
            "averageCores" to cpu.averageCores,
            "cpuMissing" to cpu.missing,
            // Null when the attach or either read failed, or a read did not answer in time; why, beside it.
            "allocatedBytes" to allocated,
            "allocationsMissing" to allocationsMissing(name, allocated),
            "rssMaxMb" to (samples.maxOfOrNull { it["rssMb"] as Double } ?: 0.0),
            "samples" to samples.map { mapOf("t" to it["t"], "cpuSeconds" to it["cpuSeconds"], "rssMb" to it["rssMb"]) },
            "gc" to gcOf(gcBefore[name], gcAfter[name]) +
                heap(synchronized(gcLines) { gcLines[name]?.toList().orEmpty() }, window),
        )
    }

    /** What the diagnostic mode's samplers were, for the results. */
    private fun diagnosticSamplers(): String = diagnosticSamplersDescription(useProc, !remote.isEmpty)

    /**
     * The clean mode's stop: the end edge read at once, after the measured clock stopped, then the published stream's
     * reader started (the drain is not measured). Its results have no series and no peaks; `notRead` names them.
     */
    private fun stopClean(): Map<String, Any?> {
        stoppedAt = System.currentTimeMillis()
        val loadCpu = ProcessTreeCpu.since(loadCpuBefore, ProcessTreeCpu.snapshot())
        val end = readEdge()
        val remoteEdgesEnd = readRemoteEdges(withStore = true)
        val cpuAfter = readCpu()
        val cpuAfterAt = System.currentTimeMillis()
        val allocatedAfter = allocations.mapValues { (_, reader) -> reader?.read() }
        val gcAfter = allocations.mapValues { (_, reader) -> reader?.readGc() }
        val jmxCpuAfter = allocations.mapValues { (_, reader) -> reader?.readProcessCpuSeconds() }
        published?.let(::samplePublished)
        allocations.values.forEach { it?.close() }
        val seconds = (stoppedAt - startedAt) / MILLIS_PER_SECOND.toDouble()
        val hasLocal = containers.isNotEmpty() || postgresContainer != null || mongoContainer != null
        val start = mergeEdgeSummary(edgeStart, hasLocal, remoteEdgesStart)
        val endSummary = mergeEdgeSummary(end, hasLocal, remoteEdgesEnd) ?: end
        val serverSpan = (cpuAfterAt - cpuBeforeAt) / MILLIS_PER_SECOND.toDouble()
        val containerFigures = combineContainerFigures(edgeStart, end, remoteEdgesStart, remoteEdgesEnd)
        val expectedContainers = containers + remote.containers.map { it.name }
        return mapOf(
            "mode" to mode.label,
            "seconds" to seconds,
            "edges" to formatEdges(start, endSummary, startedAt),
            "anomalies" to edgeAnomalies(start?.finished, startedAt, expectedContainers - containerFigures.keys),
            "processes" to allProcessNames.associateWith { name ->
                cleanProcess(name, cpuAfter, allocatedAfter, gcAfter, jmxCpuAfter, serverSpan) +
                    // What the process's deltas cover, from the measured clock's start, as a store's do: they begin at
                    // the start edge, before it.
                    ("fromSecond" to (cpuBeforeAt - startedAt) / MILLIS_PER_SECOND.toDouble()) +
                    ("toSecond" to (cpuAfterAt - startedAt) / MILLIS_PER_SECOND.toDouble())
            },
            "loadGenerator" to mapOf(
                "cpuSeconds" to loadCpu,
                "averageCores" to loadCpu / seconds,
                "availableProcessors" to Runtime.getRuntime().availableProcessors(),
            ),
            "containers" to containerFigures,
            "stores" to stores(startedAt..stoppedAt),
            "notRead" to NOT_READ_IN_CLEAN,
            "samplers" to cleanSamplersDescription(useProc, !remote.isEmpty),
        )
    }

    private fun cleanProcess(
        name: String,
        cpuAfter: CpuSnapshot,
        allocatedAfter: Map<String, Long?>,
        gcAfter: Map<String, Allocations.Gc?>,
        jmxCpuAfter: Map<String, Double?>,
        serverSpan: Double,
    ): Map<String, Any?> {
        val after = cpuAfter.samples[name]
        val cpu = resolveProcessCpu(name, cpuAfter, jmxCpuAfter, serverSpan)
        val allocated = allocatedBefore[name]?.let { before -> allocatedAfter[name]?.minus(before) }
        return mapOf(
            "pid" to processPids[name],
            "cpuSeconds" to cpu.cpuSeconds,
            "averageCores" to cpu.averageCores,
            "cpuMissing" to cpu.missing,
            "allocatedBytes" to allocated,
            "allocationsMissing" to allocationsMissing(name, allocated),
            "rssEndMb" to after?.get("rssMb"),
            "gc" to gcOf(gcBefore[name], gcAfter[name]),
        )
    }

    private fun combineContainerFigures(
        localStart: Edge?,
        localEnd: Edge,
        remoteStart: Map<String, RemoteEdge>,
        remoteEnd: Map<String, RemoteEdge>,
    ): Map<String, Any?> = buildMap {
        localStart?.let {
            putAll(Samples.cgroupContainers(containerIds, it.cgroups, localEnd.cgroups, it.at, localEnd.at))
        }
        putAll(remoteContainerFigures(remoteStart, remoteEnd))
    }

    private fun readRemoteEdges(withStore: Boolean): Map<String, RemoteEdge> = readRemoteEdges(
        remote = remote,
        withStore = withStore,
        postgresDatabase = postgresDatabase,
        postgresQuery = postgresQuery(postgresDatabase),
        mongoPort = mongoPort,
        mongoQuery = MONGO_ONCE,
        runCommand = runCommand,
        onStoreLine = ::keepStoreSample,
    )

    /**
     * The clean mode's edge read: one short-lived container beside the store (its image, its network, `--cgroupns=host`
     * so the host's cgroup tree is in view, on [samplerCpus]) prints every container's cgroup counters, read from the
     * host's side and not from within the container, then the store's counters once, as its sampler prints them.
     */
    private fun readEdge(withStore: Boolean = true): Edge {
        val began = System.currentTimeMillis()
        val none = { Edge(began, emptyMap(), began, System.currentTimeMillis()) }
        val store = postgresContainer ?: mongoContainer ?: containers.firstOrNull() ?: return none()
        val image = execute("docker", "inspect", "-f", "{{.Image}}", store)?.trim()?.ifEmpty { null } ?: return none()
        val client = if (withStore) edgeClient(store) else "true"
        val read = if (postgresContainer != null) postgresQuery(postgresDatabase) else MONGO_ONCE
        val script = "$READER_CLOCK; echo \"time|\$(now)\"; for id in \"\$@\"; do d=\$(find /sys/fs/cgroup -maxdepth 5 -type d -name \"*\$id*\" | head -1); " +
            "[ -n \"\$d\" ] && echo \"cgroup|\$id|\$(sed -n 's/^usage_usec //p' \"\$d/cpu.stat\")|" +
            "\$(cat \"\$d/memory.current\")|\$(cat \"\$d/memory.peak\" 2>/dev/null || echo -1)\"; done; $client"
        execute("docker", "rm", "-f", "$store-edge")
        val command = edgeCommand(store, image, samplerCpus, read, script, containerIds.values)
        val output = execute(*command.toTypedArray(), timeoutSeconds = EDGE_TIMEOUT_SECONDS).orEmpty()
        val finished = System.currentTimeMillis()
        val cgroups = output.lineSequence().mapNotNull(Samples::cgroup).associateBy { it.id }
        // The reader's own time of its cgroup reads; this machine's when its clock line is missing.
        val at = output.lineSequence().firstNotNullOfOrNull { line ->
            line.takeIf { it.startsWith("time|") }?.substringAfter('|')?.trim()?.toLongOrNull()
        } ?: began
        if (withStore) output.lineSequence().forEach(::keepStoreSample)
        return Edge(at, cgroups, began, finished)
    }

    /** The store's client line of an edge reader: one read of its counters, from the `WOW_READ` variable. */
    private fun edgeClient(store: String): String = when {
        postgresContainer != null -> {
            val password = execute("docker", "inspect", "-f", "{{range .Config.Env}}{{println .}}{{end}}", store)
                ?.lineSequence()?.firstOrNull { it.startsWith("POSTGRES_PASSWORD=") }?.substringAfter('=')
            "PGPASSWORD='${password.orEmpty()}' psql -h 127.0.0.1 -U postgres -d $postgresDatabase -XqtA -c \"\$WOW_READ\""
        }
        mongoContainer != null -> "mongosh --quiet --port $mongoPort --eval \"\$WOW_READ\""
        else -> "true"
    }

    /** One line of an edge reader, kept when it is the store's counters, as its sampler would print them. */
    private fun keepStoreSample(line: String) {
        if (postgresContainer != null || remote.postgres != null) keepPostgresSample(line)
        if (mongoContainer != null || remote.mongo != null) keepMongoSample(line)
    }

    /** The collectors' work between two JMX reads ([Allocations.gcDelta]), and the heap at both. */
    private fun gcOf(before: Allocations.Gc?, after: Allocations.Gc?): Map<String, Any?> = gcSummary(before, after)

    /**
     * After the drain, added to [stopped]: the published stream once it caught up (or [catchUpLimitSeconds] after the
     * drain), then the Kafka offsets again (a JVM of its own, so outside the measured phase), which then hold every
     * record the stream published of the run.
     */
    fun complete() {
        var completed = stopped.get() ?: run {
            // No stop's reads to add to: the published stream's session ends all the same.
            stopPublished()
            removeReaders()
            return
        }
        published?.let { completed = completed + ("publishedStream" to awaitPublished(it)) }
        val before = kafkaBefore
        if (before != null && (remote.kafka != null || kafkaContainer != null)) {
            val afterAt = System.currentTimeMillis()
            val after = if (remote.kafka != null) {
                readRemoteKafkaOffsets(remote.kafka, remote.ssh, runCommand)
            } else {
                kafkaOffsets(kafkaContainer!!)
            }
            val stores = (completed["stores"] as? Map<*, *>)?.mapKeys { it.key.toString() }.orEmpty()
            val kafka = kafkaEndOffsets(before.first, afterAt, startedAt, before.second, after)
            completed = completed + ("stores" to stores + ("kafkaEndOffsets" to kafka))
        }
        stopped.set(completed)
        removeReaders()
    }

    /** The published stream's reads from one more session of the store's, PostgreSQL's else MongoDB's. */
    private fun samplePublished(stream: PublishedStream) {
        // Its session counts as answering from its start, so a reader started at the drain (clean mode) has the time
        // its container takes to start before awaitPublished takes it for stopped.
        publishedReadAt = System.currentTimeMillis()
        val onLine: (String) -> Unit = { line ->
            PublishedStream.parse(line)?.let {
                synchronized(publishedSamples) { publishedSamples += it }
                publishedReadAt = System.currentTimeMillis()
            }
        }
        if (postgresContainer != null) {
            val command = beside(postgresContainer, "published", "psql") ?: return
            stream(
                command + listOf("-h", "127.0.0.1", "-U", "postgres", "-d", postgresDatabase, "-XqtA"),
                input = "${stream.postgresQuery()}\n\\watch ${SAMPLE_MILLIS / MILLIS_PER_SECOND}\n",
                into = publishedSamplers,
                onLine = onLine,
            )
        } else if (remote.postgres != null) {
            remoteSidecars.track(remote.postgres.target, "${remote.postgres.container}-published", isPublished = true)
            val script = SshConfig.postgresStreamScript(remote.postgres, postgresDatabase, role = "published")
            stream(
                remote.ssh.command(remote.postgres.target, script),
                input = "${stream.postgresQuery()}\n\\watch ${SAMPLE_MILLIS / MILLIS_PER_SECOND}\n",
                into = publishedSamplers,
                onLine = onLine,
            )
        } else if (mongoContainer != null) {
            val command = beside(mongoContainer, "published", "mongosh") ?: return
            stream(
                command + listOf("--quiet", "--port", mongoPort, mongoDatabase, "--eval", stream.mongoLoop()),
                into = publishedSamplers,
                onLine = onLine,
            )
        } else if (remote.mongo != null) {
            remoteSidecars.track(remote.mongo.target, "${remote.mongo.container}-published", isPublished = true)
            val script = SshConfig.mongoStreamScript(
                remote.mongo,
                mongoPort,
                mongoDatabase,
                stream.mongoLoop(),
                role = "published",
            )
            stream(remote.ssh.command(remote.mongo.target, script), into = publishedSamplers, onLine = onLine)
        }
    }

    /** The containers [beside] started, removed when the run completes (bench.sh's down removes any left). */
    private val readers = mutableListOf<String>()
    private val remoteSidecars = RemoteSidecars(remote.ssh, runCommand)

    private fun beside(store: String, role: String, client: String): List<String>? =
        besideCommand(store, role, client, samplerCpus, readers)

    /** Stops the published stream's session, its container going with its client. */
    private fun stopPublished() {
        publishedSamplers.forEach { it.destroy() }
        publishedSamplers.forEach { it.waitFor(STOP_SECONDS, TimeUnit.SECONDS) }
        remoteSidecars.removePublished(STOP_SECONDS)
    }

    /** Removes every reader's container, should a stopped client not have taken it down. */
    private fun removeReaders() {
        synchronized(readers) { readers.toList() }.forEach { execute("docker", "rm", "-f", it) }
        remoteSidecars.removeAll(STOP_SECONDS)
    }

    /**
     * Waits until the published stream caught up ([PublishedStream.caughtUpAt]), [catchUpLimitSeconds] passed, or its
     * session's reads stopped answering (a store's table missing, say), then stops the session and gives back its
     * figures ([PublishedStream.summary]).
     */
    private fun awaitPublished(stream: PublishedStream): Map<String, Any?> {
        val drainedAt = System.currentTimeMillis()
        val deadline = drainedAt + catchUpLimitSeconds * MILLIS_PER_SECOND
        fun samples() = synchronized(publishedSamples) { publishedSamples.toList() }
        fun answering() = System.currentTimeMillis() - publishedReadAt < STALE_MILLIS
        while (System.currentTimeMillis() < deadline && answering() &&
            PublishedStream.caughtUpAt(samples(), stoppedAt, drainedAt) == null
        ) {
            Thread.sleep(SAMPLE_MILLIS / 4)
        }
        stopPublished()
        return mapOf("stream" to stream.toString(), "subscription" to stream.subscription) +
            PublishedStream.summary(samples(), startedAt, stoppedAt, drainedAt, measured = !clean) +
            ("catchUpLimitSeconds" to catchUpLimitSeconds) +
            // Where its client ran: a container beside the store's, on these CPUs (null: wherever Docker put it).
            ("sampler" to mapOf("container" to "${postgresContainer ?: mongoContainer ?: remote.postgres?.container ?: remote.mongo?.container}-published", "cpus" to samplerCpus))
    }

    private fun stores(window: LongRange): Map<String, Any?> = buildMap {
        if (mongoContainer != null || remote.mongo != null) {
            val samples = synchronized(mongoSamples) { mongoSamples.toList() }
            put("mongo", storeWindowDelta(samples, window, edgeOnly = clean))
        }
        if (postgresContainer != null || remote.postgres != null) {
            val samples = synchronized(postgresSamples) { postgresSamples.toList() }
            put("postgres", storeWindowDelta(samples, window, edgeOnly = clean))
        }
    }

    /**
     * Every topic's end offset of each of its partitions: `kafka-get-offsets`' `<topic>:<partition>:<offset>` lines,
     * from a short-lived container beside Kafka's (#8667): Kafka's image, so the same tool, on its network, `--init`,
     * on [samplerCpus] when set. The tool is a JVM of its own; run inside Kafka's container it took the bus's CPU set and
     * counted as Kafka's CPU, now only the broker's answer does.
     */
    private fun kafkaOffsets(container: String): Read<Map<String, Map<Int, Long>>> =
        readKafkaOffsets(container, samplerCpus, runCommand)

    // The harness's MongoDB port inside the container as outside (compose.yml), 27017 unless set.
    private val mongoPort = System.getenv("WOW_BENCH_MONGO_PORT") ?: "27017"

    private fun stream(
        command: List<String>,
        input: String? = null,
        into: MutableList<Process> = samplers,
        onLine: (String) -> Unit,
    ) = startStream(command, input, into, onLine)

    private val diskStats = File("/proc/diskstats")

    /** The disks' counters now (Samples.diskStats), or null off Linux. */
    private fun disks(): Map<String, Double>? =
        if (diskStats.exists()) runCatching { Samples.diskStats(diskStats.readText()) }.getOrNull() else null
    private val clockTicks by lazy { execute("getconf", "CLK_TCK")?.trim()?.toDoubleOrNull() ?: DEFAULT_CLOCK_TICKS }
    private val pageKb by lazy { (execute("getconf", "PAGESIZE")?.trim()?.toDoubleOrNull() ?: DEFAULT_PAGE_BYTES) / KB }

    /** Every process's cumulative CPU seconds, read as [readCpu] reads them. */
    fun cpuSeconds(): Map<String, Double> = readCpu().samples.mapValues { (it.value["cpuSeconds"] as Number).toDouble() }

    /** Every process's cumulative CPU time and resident memory: local (`/proc`/`ps`) and remote (`/proc` over SSH). */
    private fun readCpu(): CpuSnapshot {
        val local = readProcessesCpu(processes, useProc, clockTicks, pageKb, procStat, runCommand)
        if (remote.processes.isEmpty()) return local
        val remoteSnapshot = readRemoteProcessesCpu(remote.processes, remote.ssh, runCommand)
        return CpuSnapshot(
            samples = local.samples + remoteSnapshot.samples,
            missing = local.missing + remoteSnapshot.missing,
        )
    }

    private fun heap(lines: List<Pair<Long, String>>, window: LongRange): Map<String, Any?> {
        val all = synchronized(gcLines) { gcLines.values.flatten().map { it.second } }
        return jstatHeapSummary(lines, all.asSequence(), window)
    }

    /** The `docker stats` lines per container in the measured phase: CPU percentages and memory. */
    private fun containers(lines: List<String>): Map<String, Any?> = dockerStatsContainers(lines)

    companion object {
        const val SAMPLE_MILLIS = 1_000L

        /** How often `jstat` samples a server's collector and heap: a JVM of its own a server (#8659). */
        const val GC_SAMPLE_MILLIS = 5_000L

        /** The benchmark server's database on either store (its `application.yaml`). */
        const val DEFAULT_DATABASE = "transfer"

        /** How long after the drain a published stream is waited for, by default, to catch up. */
        const val DEFAULT_CATCH_UP_LIMIT_SECONDS = 60

        /** A published stream's session whose newest read is older than this has stopped answering. */
        private const val STALE_MILLIS = 5_000L

        /** How long the published stream's client is given to end on its stop. */
        private const val STOP_SECONDS = 5L

        /** `kafka-get-offsets`' lines, `<topic>:<partition>:<offset>`, as each topic's end offset of each partition. */
        fun kafkaOffsetsOf(output: String): Map<String, Map<Int, Long>> = parseKafkaOffsets(output)

        /** Each topic's partitions' growth from [before] to [after]; a partition new since counts from 0. */
        fun kafkaDelta(
            before: Map<String, Map<Int, Long>>,
            after: Map<String, Map<Int, Long>>,
        ): Map<String, Map<Int, Long>> = computeKafkaDelta(before, after)

        /** A topic's offsets summed over its partitions. */
        fun perTopic(offsets: Map<String, Map<Int, Long>>): Map<String, Long> =
            offsets.mapValues { it.value.values.sum() }.toSortedMap()

        /** The `jstat` of the JDK the load generator runs on, the servers' JDK in the harness. */
        private val JSTAT = File(System.getProperty("java.home"), "bin/jstat").path
        private const val MILLIS_PER_SECOND = 1_000L
        private const val KB = 1_024.0
        private const val DEFAULT_CLOCK_TICKS = 100.0
        private const val DEFAULT_PAGE_BYTES = 4_096.0

        /**
         * What a clean run's edges make of it, by name: no start edge, or one whose read finished ([startFinished])
         * after the measured clock started ([startedAt]), its read then inside the phase; and each container whose
         * cgroup was not found at an edge ([unread]).
         */
        fun edgeAnomalies(startFinished: Long?, startedAt: Long, unread: List<String>): List<Map<String, String>> =
            computeEdgeAnomalies(startFinished, startedAt, unread)

        /**
         * The command of the clean mode's edge reader: `<store>-edge` (the harness's own name, so a host sampler counts it
         * as the benchmark's and `bench.sh down` removes one left over), `--rm`, `--init` (so its client's stop at the
         * read's bound reaches `sh`, which as the container's first process would ignore it, #9119), `--cgroupns=host` so
         * the host's cgroup tree is in view, on the store's network, on [cpus] when set, the store's [image] with `sh` running [script]
         * over the containers' [ids], the store's read in `WOW_READ`.
         */
        fun edgeCommand(
            store: String,
            image: String,
            cpus: String?,
            read: String,
            script: String,
            ids: Collection<String>,
        ): List<String> =
            listOf("docker", "run", "--rm", "--init", "--name", "$store-edge", "--cgroupns=host", "--network", "container:$store") +
                cpus?.let { listOf("--cpuset-cpus", it) }.orEmpty() +
                listOf("-e", "WOW_READ=$read", "--entrypoint", "sh", image, "-c", script, "sh") + ids

        /**
         * The command that reads Kafka's end offsets beside [container]: `<container>-offsets` (the harness's own name),
         * `--rm`, `--init`, on its network, on [cpus] when set, Kafka's [image] running `kafka-get-offsets`.
         */
        fun kafkaOffsetsCommand(container: String, image: String, cpus: String?): List<String> =
            listOf("docker", "run", "--rm", "--init", "--name", "$container-offsets", "--network", "container:$container") +
                cpus?.let { listOf("--cpuset-cpus", it) }.orEmpty() +
                listOf("--entrypoint", "kafka-get-offsets", image, "--bootstrap-server", "localhost:9092")

        /** How long an edge read may take, its container's start included. */
        private const val EDGE_TIMEOUT_SECONDS = 20L

        /** What a clean run does not read, so its results do not hold (#8669). */
        val NOT_READ_IN_CLEAN = listOf(
            "the containers' CPU and memory each second, and their peaks",
            "the stores' counters each second (their series)",
            "the servers' CPU and resident memory each second, and their peaks",
            "the servers' heap each second (its peak and mean)",
            "the disks' writes and flushes each second",
            "the published stream in the warm-up and the measured phase (its rates, series and lags there)",
        )

        /** Parses `model name` from Linux `/proc/cpuinfo`, or null when absent. */
        fun parseProcCpuInfo(text: String): String? = parseLinuxCpuInfo(text)

        /** Parses `MemTotal` from Linux `/proc/meminfo` as whole GiB (rounded to nearest), or null when absent. */
        fun parseProcMemInfoGb(text: String): Long? = parseLinuxMemInfoGb(text)

        /** Parses `PRETTY_NAME` from Linux `/etc/os-release`, or null when absent. */
        fun parseOsRelease(text: String): String? = parseLinuxOsRelease(text)

        /** Where the run happened (machine, commit, JVM), as far as the machine tells. */
        fun environment(
            repository: File?,
            exec: (Array<String>) -> String? = { cmd -> execute(*cmd) },
            procCpuInfo: () -> String? = { readHostFileOrNull("/proc/cpuinfo") },
            procMemInfo: () -> String? = { readHostFileOrNull("/proc/meminfo") },
            osRelease: () -> String? = { readHostFileOrNull("/etc/os-release") },
        ): Map<String, Any?> = readEnvironment(repository, exec, procCpuInfo, procMemInfo, osRelease)
    }
}

private const val KAFKA_FIELDS = 3
private const val READER_CLOCK =
    "now() { t=\$(date +%s%3N 2>/dev/null); if [ \${#t} -eq 13 ]; then echo \"\$t\"; else " +
        "a=\$(busybox adjtimex 2>/dev/null); s=\$(echo \"\$a\" | sed -n 's/.*tv_sec: *//p'); " +
        "u=000000\$(echo \"\$a\" | sed -n 's/.*tv_usec: *//p'); u=\${u#\"\${u%??????}\"}; " +
        "echo \"\$s\${u%???}\"; fi; }"

private class Edge(val at: Long, val cgroups: Map<String, Samples.Cgroup>, val began: Long, val finished: Long)

private fun computeProcessCpu(
    name: String,
    cpuBefore: CpuSnapshot,
    cpuAfter: CpuSnapshot,
    jmxBefore: Double?,
    jmxAfter: Double?,
    hasProc: Boolean,
    jmxMissing: String?,
    spanSeconds: Double,
): ProcessCpu {
    val before = (cpuBefore.samples[name]?.get("cpuSeconds") as Number?)?.toDouble()
    val after = (cpuAfter.samples[name]?.get("cpuSeconds") as Number?)?.toDouble()
    if (before != null && after != null) {
        return processCpu(before, null, after, null, spanSeconds)
    }
    if (jmxBefore != null && jmxAfter != null) {
        return processCpu(jmxBefore, null, jmxAfter, null, spanSeconds)
    }
    if (hasProc) {
        return processCpu(before, cpuBefore.missing[name], after, cpuAfter.missing[name], spanSeconds)
    }
    return ProcessCpu(
        cpuSeconds = null,
        averageCores = null,
        missing = jmxMissing ?: "JMX processCpuTime unavailable",
    )
}

private fun besideCommand(
    store: String,
    role: String,
    client: String,
    samplerCpus: String?,
    readers: MutableList<String>,
): List<String>? {
    val image = execute("docker", "inspect", "-f", "{{.Image}}", store)?.trim()?.ifEmpty { null } ?: return null
    val name = "$store-$role"
    execute("docker", "rm", "-f", name)
    synchronized(readers) { readers += name }
    val password = if (client == "psql") {
        execute("docker", "inspect", "-f", "{{range .Config.Env}}{{println .}}{{end}}", store)
            ?.lineSequence()?.firstOrNull { it.startsWith("POSTGRES_PASSWORD=") }?.substringAfter('=')
    } else {
        null
    }
    return listOf("docker", "run", "--rm", "-i", "--init", "--name", name, "--network", "container:$store") +
        samplerCpus?.let { listOf("--cpuset-cpus", it) }.orEmpty() +
        password?.let { listOf("-e", "PGPASSWORD=$it") }.orEmpty() +
        listOf("--entrypoint", client, image)
}

private fun launchStream(
    command: List<String>,
    input: String?,
    into: MutableList<Process>,
    onLine: (String) -> Unit,
) {
    val process = try {
        ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    } catch (_: java.io.IOException) {
        return
    }
    if (input != null) {
        process.outputStream.write(input.toByteArray())
        process.outputStream.flush()
    }
    into += process
    thread(name = "sampler-${command.first()}", isDaemon = true) {
        try {
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach(onLine) }
        } catch (_: java.io.IOException) {
            // The sampler was stopped: its output closed under the reader.
        }
    }
}

private fun mergeEdgeSummary(localEdge: Edge?, hasLocal: Boolean, remoteEdges: Map<String, RemoteEdge>): Edge? {
    if (remoteEdges.isEmpty()) return localEdge
    val useLocal = localEdge != null && hasLocal
    val at = minOf(if (useLocal) localEdge.at else Long.MAX_VALUE, remoteEdges.values.minOf { it.at })
    val began = minOf(if (useLocal) localEdge.began else Long.MAX_VALUE, remoteEdges.values.minOf { it.began })
    val finished = maxOf(
        if (useLocal) localEdge.finished else Long.MIN_VALUE,
        remoteEdges.values.maxOf { it.finished },
    )
    return Edge(at = at, cgroups = emptyMap(), began = began, finished = finished)
}

private fun formatEdges(start: Edge?, end: Edge, startedAt: Long): Map<String, Any?> {
    fun second(at: Long) = (at - startedAt) / Resources.SAMPLE_MILLIS.toDouble()
    fun took(edge: Edge) = (edge.finished - edge.began) / Resources.SAMPLE_MILLIS.toDouble()
    return mapOf(
        "startSecond" to start?.let { second(it.at) },
        "startReadSeconds" to start?.let(::took),
        "startReadDoneSecond" to start?.let { second(it.finished) },
        "endSecond" to second(end.at),
        "endReadSeconds" to took(end),
        "spanSeconds" to start?.let { (end.at - it.at) / Resources.SAMPLE_MILLIS.toDouble() },
    )
}

private fun diagnosticSamplersDescription(useProc: Boolean, hasRemote: Boolean): String =
    "${if (hasRemote) "remote SSH /proc and JMX; " else ""}${if (useProc) "/proc" else "ps"} every ${Resources.SAMPLE_MILLIS}ms; " +
        "collectors over the JMX connection at the phase's edges, the heap from jstat -gc -t <pid> " +
        "${Resources.GC_SAMPLE_MILLIS} per JVM; one docker stats stream; one mongosh and one psql session sampling every " +
        "${Resources.SAMPLE_MILLIS}ms, each in a container beside its store's; /proc/diskstats every ${Resources.SAMPLE_MILLIS}ms on " +
        "Linux; allocations over JMX connections opened at the warm-up; all started at the warm-up"

private fun cleanSamplersDescription(useProc: Boolean, hasRemote: Boolean): String = if (!hasRemote) {
    "clean: at the edge phase (before the measured clock) and at the stop, one reader beside the " +
        "store read every container's cgroup counters and the store's counters once; the servers' CPU " +
        "(${if (useProc) "/proc" else "ps"}), allocations and collectors (JMX) once each; nothing in between"
} else {
    "clean: at the edge phase (before the measured clock) and at the stop, remote SSH read each " +
        "container's cgroup counters, store counters, and server /proc stats once; allocations, " +
        "collectors, and process CPU over remote JMX once each; nothing in between"
}

private fun parseKafkaOffsets(output: String): Map<String, Map<Int, Long>> = output.lines()
    .mapNotNull { line ->
        val fields = line.trim().split(':')
        val partition = fields.getOrNull(fields.size - 2)?.toIntOrNull()
        val offset = fields.last().toLongOrNull()
        if (fields.size < KAFKA_FIELDS || partition == null || offset == null) return@mapNotNull null
        Triple(fields.dropLast(2).joinToString(":"), partition, offset)
    }
    .groupBy({ it.first }) { it.second to it.third }
    .mapValues { (_, offsets) -> offsets.toMap().toSortedMap() }
    .toSortedMap()

private fun computeKafkaDelta(
    before: Map<String, Map<Int, Long>>,
    after: Map<String, Map<Int, Long>>,
): Map<String, Map<Int, Long>> = after.mapValues { (topic, offsets) ->
    offsets.mapValues { (partition, offset) -> offset - (before[topic]?.get(partition) ?: 0L) }
}

private fun computeEdgeAnomalies(startFinished: Long?, startedAt: Long, unread: List<String>): List<Map<String, String>> =
    buildList {
        if (startFinished == null) {
            add(mapOf("kind" to "start edge missing", "detail" to "no start edge was read"))
        } else if (startFinished > startedAt) {
            val late = (startFinished - startedAt) / Resources.SAMPLE_MILLIS.toDouble()
            add(
                mapOf(
                    "kind" to "start edge late",
                    "detail" to "the start edge's read finished %.2f s after the measured clock started".format(late),
                ),
            )
        }
        for (name in unread) {
            add(mapOf("kind" to "container CPU not read", "detail" to "container CPU not read: $name"))
        }
    }

/**
 * MongoDB's operation counters and its waits once a second, as `<epoch> <insert> <query> ...`, every one
 * cumulative: WiredTiger's log syncs, their time in microseconds and its log writes, and the transactions it
 * committed, so a run gives a journal sync's mean time, as `pg_stat_wal` gives PostgreSQL's WAL sync; the write
 * concern's waits for a majority and their milliseconds (`metrics.getLastError.wtime`); the writes' and the
 * transactions' operations and latency in microseconds (`opLatencies`); the transactions aborted and the
 * retried commands (`transactions`); and the write conflicts (`metrics.operation.writeConflicts`). A field the
 * server does not report is 0. The measured phase's delta of each says which wait an append spent its time in.
 */
private val MONGO_COLUMNS = listOf(
    "epoch", "insert", "query", "update", "delete", "getmore", "command",
    "log_sync", "log_sync_time_us", "log_write", "transactions_committed",
    "wtime_waits", "wtime_ms", "write_ops", "write_latency_us", "transaction_ops", "transaction_latency_us",
    "transactions_aborted", "retried_commands", "write_conflicts",
    // The serverStatus commands MongoDB answered: the product sends none, so between two edges they are the
    // harness's own reads (#8669).
    "server_status_commands",
    // WiredTiger's checkpoints taken (#8666): a run whose measured window holds one says so.
    "checkpoints",
)
private val MONGO_ONCE get() = MONGO_LOOP.removePrefix("while (true) ").removeSuffix(" sleep(1000); }") + " }"

private const val MONGO_LOOP =
    "while (true) { const s = db.serverStatus(), o = s.opcounters, l = s.wiredTiger.log, " +
        "t = s.wiredTiger.transaction, w = s.metrics?.getLastError?.wtime ?? {}, " +
        "lat = s.opLatencies ?? {}, x = s.transactions ?? {}; " +
        "print([Date.now() / 1000, o.insert, o.query, o.update, o.delete, o.getmore, o.command, " +
        "l['log sync operations'], l['log sync time duration (usecs)'], l['log write operations'], " +
        "t['transactions committed'], w.num ?? 0, w.totalMillis ?? 0, lat.writes?.ops ?? 0, " +
        "lat.writes?.latency ?? 0, lat.transactions?.ops ?? 0, lat.transactions?.latency ?? 0, " +
        "x.totalAborted ?? 0, x.retriedCommandsCount ?? 0, " +
        "s.metrics?.operation?.writeConflicts ?? 0, s.metrics?.commands?.serverStatus?.total ?? 0, " +
        "t['transaction checkpoints'] ?? 0]" +
        ".map(Number).join(' ')); sleep(1000); }"

/**
 * The per-second series kept of MongoDB's samples: its writes and commands, its journal's syncs, and the
 * write concern's waits.
 */
private val MONGO_SERIES = listOf(
    "insert",
    "update",
    "command",
    "log_sync",
    "log_sync_time_us",
    "log_write",
    "transactions_committed",
    "wtime_waits",
    "wtime_ms",
    "checkpoints",
)

/** PostgreSQL's database counters and WAL statistics (`track_wal_io_timing` gives the times), once a second. */
private val POSTGRES_COLUMNS = listOf(
    "epoch", "xact_commit", "xact_rollback", "tup_inserted", "tup_updated", "tup_deleted", "tup_fetched",
    "tup_returned", "blks_read", "blks_hit", "wal_records", "wal_fpi", "wal_bytes", "wal_buffers_full", "wal_write",
    "wal_sync", "wal_write_time", "wal_sync_time", "checkpoint_buffers", "bgwriter_buffers",
    // The checkpoints the checkpointer took by time and on request, and the autovacuums and autoanalyzes of the
    // database's tables (#8666): a run whose measured window holds one says so.
    "checkpoints_timed", "checkpoints_requested", "autovacuums", "autoanalyzes",
)

/**
 * The per-second series kept of PostgreSQL's samples: commits, WAL records, full-page images, bytes, writes and
 * flushes, and the data pages the checkpointer and the background writer wrote.
 */
private val POSTGRES_SERIES = listOf(
    "xact_commit",
    "wal_records",
    "wal_fpi",
    "wal_bytes",
    "wal_write",
    "wal_sync",
    "wal_write_time",
    "wal_sync_time",
    "checkpoint_buffers",
    "bgwriter_buffers",
    "checkpoints_timed",
    "checkpoints_requested",
    "autovacuums",
    "autoanalyzes",
)

private fun postgresQuery(database: String): String =
    "select extract(epoch from clock_timestamp()), d.xact_commit, d.xact_rollback, d.tup_inserted, d.tup_updated, " +
        "d.tup_deleted, d.tup_fetched, d.tup_returned, d.blks_read, d.blks_hit, w.wal_records, w.wal_fpi, " +
        "w.wal_bytes, w.wal_buffers_full, w.wal_write, w.wal_sync, w.wal_write_time, w.wal_sync_time, " +
        "c.buffers_written, b.buffers_clean, c.num_timed, c.num_requested, " +
        "(select coalesce(sum(autovacuum_count), 0) from pg_stat_user_tables), " +
        "(select coalesce(sum(autoanalyze_count), 0) from pg_stat_user_tables) " +
        "from pg_stat_database d, pg_stat_wal w, pg_stat_checkpointer c, pg_stat_bgwriter b " +
        "where d.datname = '$database';"
