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
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * The load generator of the end-to-end benchmark (test/benchmarks/README.md):
 *
 * - `seed`: opens the accounts, each answered once its snapshot holds it;
 * - `check`: one operation of every scenario, each checked as a run checks it;
 * - `prime`: an untimed pass that touches every seeded account once, so a run on a large data set measures warm
 *   caches rather than filling them;
 * - `settle`: after the prime, waits until every node is quiet again, so the warm-up does not start on its backlog;
 * - `run`: one open-loop run of a scenario at a fixed rate, its results and resources written as JSON and Markdown;
 * - `saturate`: the closed-loop saturation finder.
 *
 * Options are `--name=value`; see [usage].
 */
fun main(args: Array<String>) {
    val command = args.firstOrNull() ?: usage()
    val options = Options.parse(args.drop(1))
    val targets = options.required("targets").split(',').map { URI.create(it.trim().trimEnd('/')) }
    val executor = buildClientExecutor(options)
    val client = buildClient(options, executor)
    // A failure, an OutOfMemoryError among them, ends the process too: the client's threads would keep it alive, and
    // the harness waiting on it, until the job's timeout.
    val status = try {
        when (command) {
            "seed" -> seed(client, targets, options)
            "check" -> check(client, targets, options)
            "prime" -> prime(client, targets, options)
            "settle" -> settle(options)
            "run" -> run(client, targets, options)
            "saturate" -> saturate(client, targets, options)
            else -> usage()
        }
    } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
        System.err.println(failure.stackTraceToString())
        1
    } finally {
        client.close()
        executor.shutdownNow()
    }
    exitProcess(status)
}

private const val CONNECT_TIMEOUT_SECONDS = 5L
private const val DEFAULT_HTTP_CLIENTS = 1
private const val MIN_SETTLE_ELAPSED_SECONDS = 0.001
private const val DEFAULT_ACCOUNTS = 1_000
private const val DEFAULT_BALANCE = 1_000_000_000_000L
private const val DEFAULT_SEED_CONCURRENCY = 32
private const val SEED_ROUNDS = 3
private const val PRIME_CONCURRENCY = 256
private const val SETTLE_QUIET_CORES = 0.25
private const val SETTLE_QUIET_SECONDS = 3
private const val SETTLE_MAX_SECONDS = 180

/** How long the settle waits for its container reader's first figures before it goes on with the nodes alone. */
private const val SETTLE_READER_WAIT_SECONDS = 5
private const val MILLIS_PER_SECOND = 1_000L
private const val DEFAULT_SEED = 20_261_015L
private const val PERCENT = 100.0
private const val MICROS_PER_MILLI = 1_000.0
private const val P50 = 50.0
private const val P99 = 99.0

private fun usage(): Nothing {
    System.err.println(
        """
        usage: benchmark-load <seed|check|prime|settle|run|saturate> --targets=http://host:port[,…] [options]
          common:   --client-threads=<N> --http-clients=1 (pooled HttpClient instances, round-robin)
                    --routing=round-robin|partition-aware --node-ids=node-1,… --partitions=64
          seed:     --accounts=1000 --concurrency=32 --balance=1000000000000 --unnamed=true (open without ids)
          prime:    --accounts=1000 --concurrency=256 --out=<dir>
          settle:   --pids=name:pid,… --remote-pids=name:user@host:pid,… --quiet-cores=0.25 --quiet-seconds=3 --max-seconds=180 --out=<dir>
                    --containers=name,… --remote-containers=name:user@host:container,… --postgres|--mongo|--remote-postgres|--remote-mongo
                    --remote-ssh-opts="<flags>"
          check:    --accounts=1000 [--scenario=… | --mix=…: only those]
          run:      --scenario=E1|E1-large|E2|E3|E4-state|E4-list (or --mix=E1:50,E4-state:40,E4-list:10) --rate=<ops/s>
                    --warm-up=30 --measure=60
                    --distribution=uniform|zipf|hot|single --zipf-exponent=1.1 --hot-fraction=0.5 --hot-keys=1
                    --accounts=1000 --seed=20261015 --in-flight-per-target=2048 [--max-in-flight=<N>] --out=<dir> --label=<text>
                    --pids=name:pid,… --containers=name,… --mongo=<container> --postgres=<container>
                    --jmx-targets=name:host:port,… --remote-pids=name:user@host:pid,… --remote-containers=name:user@host:container,…
                    --remote-postgres=user@host:container --remote-mongo=user@host:container --remote-kafka=user@host:container
                    --remote-ssh-opts="<flags>"
                    --postgres-database=transfer --kafka=<container> --repository=<dir> --meta=key=value;…
                    --published=<context>.<aggregate> (its transport sink's lag, from the store's session)
                    --sampler-cpus=<list> (the CPUs of the stores' sessions, each in a container beside its store's)
                    --mode=clean|diagnostic (clean: nothing read in the measured phase but its edges; diagnostic: the
                    samplers each second)
                    --mongo-database=transfer (the published stream's database on MongoDB)
                    --catch-up-limit=60 (seconds after the drain to wait for the published stream to catch up)
          saturate: --scenario=… (or --mix=…) --start-concurrency=1 --max-concurrency=256 --warm-up=5 --step=10 --out=<dir>
                    --sweep (every step up to the maximum, not only up to where the throughput levels off)
                    --growth=2 (the concurrency's factor from one step to the next; 4 takes 1, 4, 16, 64, 256, 1024)
                    --concurrencies=16,64,1024 (exactly these steps, in order, instead of growing to the maximum)
                    --fail-after=10 (a failing step below an earlier one's throughput ends once it measured this long)
        """.trimIndent(),
    )
    exitProcess(2)
}

/**
 * Opens [Options] `accounts` accounts, at most `concurrency` at a time. A creation that failed may have committed all
 * the same (a wait that timed out, performance item 6): up to [SEED_ROUNDS] times, each
 * failed account is read, and opened again only when it does not exist. The seed fails only for accounts still missing.
 *
 * With `--unnamed`, each account is opened without its id, under a request id of its own (`seed-<index>`), and the
 * server draws the id: what a creation that names no id costs, to measure. A failed one is sent again under the same
 * request id, which the server answers with the account it opened, so it is not read first. The accounts then have
 * the servers' ids, not `account-<index>`, so nothing after the seed can address them.
 *
 * The line it prints gives the seed's rate and each first request's latency, p50 and p99.
 */
private fun seed(client: Client, targets: List<URI>, options: Options): Int {
    val accounts = options.int("accounts", DEFAULT_ACCOUNTS)
    val routing = routingConfig(options, targets)
    val opening = Opening(
        client,
        targets,
        options.long("balance", DEFAULT_BALANCE),
        Semaphore(options.int("concurrency", DEFAULT_SEED_CONCURRENCY)),
        options.string("unnamed", "false") == "true",
        routing.router,
    )
    val started = System.nanoTime()
    var missing = opening.openAll((0 until accounts).toList(), opening.latencies)
    var retried = 0
    repeat(SEED_ROUNDS) {
        if (missing.isEmpty()) return@repeat
        retried += missing.size
        val absent = if (opening.unnamed) missing else missing.filterNot { opening.exists(it) }
        missing = opening.openAll(absent, null)
    }
    val seconds = (System.nanoTime() - started) / OpenLoop.NANOS_PER_SECOND.toDouble()
    val latencies = opening.latencies
    println(
        "[seed] $accounts accounts in ${"%.1f".format(seconds)}s${if (opening.unnamed) " (unnamed)" else ""}, " +
            "$retried retried, ${missing.size} failed; " +
            "p50 ${"%.1f".format(latencies.percentile(P50) / MICROS_PER_MILLI)} ms, " +
            "p99 ${"%.1f".format(latencies.percentile(P99) / MICROS_PER_MILLI)} ms",
    )
    opening.firstFailure.get()?.let { println("[seed] first failure: $it") }
    return if (missing.isEmpty()) 0 else 1
}

/** How the seed opens accounts: [unnamed] ones under their own request ids, else by their ids. */
private class Opening(
    private val client: Client,
    private val targets: List<URI>,
    private val balance: Long,
    private val permits: Semaphore,
    val unnamed: Boolean,
    private val router: PartitionRouter? = null,
) {
    val firstFailure = AtomicReference<String>()

    /** Each first request's latency, in microseconds. */
    val latencies = Histogram()

    private fun targetFor(index: Int): URI {
        val targetIndex = if (!unnamed && router != null) router.ownerIndex(accountId(index)) else index % targets.size
        return targets[targetIndex]
    }

    /** Opens the accounts [indices], each latency into [recorded] when given; the ones whose creation failed. */
    fun openAll(indices: List<Int>, recorded: Histogram?): List<Int> {
        val failed = ConcurrentLinkedQueue<Int>()
        val futures = indices.map { index ->
            permits.acquire()
            val base = targetFor(index)
            val request = if (unnamed) {
                TransferApi.openUnnamedAccount(base, "seed-$index", ownerOf(index), balance)
            } else {
                TransferApi.openAccount(base, accountId(index), ownerOf(index), balance)
            }
            val sent = System.nanoTime()
            client.command(request).handle { error, failure ->
                recorded?.record((System.nanoTime() - sent) / OpenLoop.NANOS_PER_MICRO)
                val reason = error ?: failure?.let { OpenLoop.rootCause(it).toString() }
                if (reason != null) {
                    failed += index
                    firstFailure.compareAndSet(null, "${if (unnamed) "seed-$index" else accountId(index)}: $reason")
                }
                permits.release()
            }
        }
        CompletableFuture.allOf(*futures.toTypedArray()).join()
        return failed.sorted()
    }

    /** Whether the account [index] exists: its state reads back. */
    fun exists(index: Int): Boolean = exists(client, targetFor(index), index)
}

/** Whether the account [index] exists: its state reads back. */
private fun exists(client: Client, base: URI, index: Int): Boolean =
    runCatching { client.read(TransferApi.state(base, accountId(index))).join() == null }.getOrDefault(false)

/**
 * The priming pass (note ⑤): every seeded account once, `concurrency` at a time, closed loop and untimed. Each
 * account takes a deposit answered once stored, which brings its aggregate into the node's state cache and its log
 * and snapshot pages into the store's (the snapshot a read hits is written by that deposit). A data set above the
 * state cache's capacity
 * ends full, with evictions, which is the steady state such a run measures. Writes `prime.json` (the accounts, the
 * seconds, the failures) to `--out` and exits non-zero when any deposit failed (#9081), so `bench.sh` never records
 * `primed=true` for an unprimed run.
 */
internal fun prime(client: Client, targets: List<URI>, options: Options): Int {
    val accounts = options.int("accounts", DEFAULT_ACCOUNTS)
    val router = routingConfig(options, targets).router
    val permits = Semaphore(options.int("concurrency", PRIME_CONCURRENCY))
    val failures = AtomicInteger()
    val started = System.nanoTime()
    val futures = (0 until accounts).map { index ->
        permits.acquire()
        val id = accountId(index)
        val target = targets[router?.ownerIndex(id) ?: (index % targets.size)]
        client.command(TransferApi.deposit(target, id, 1, Wait.STORED))
            .handle { error, failure ->
                if (error != null || failure != null) failures.incrementAndGet()
                permits.release()
            }
    }
    CompletableFuture.allOf(*futures.toTypedArray()).join()
    val seconds = (System.nanoTime() - started) / OpenLoop.NANOS_PER_SECOND.toDouble()
    val took = "%.1f".format(seconds)
    val failed = failures.get()
    println("[prime] $accounts accounts in ${took}s, $failed failed")
    options.optional("out")?.let {
        File(it).apply { mkdirs() }.resolve("prime.json").writeText(
            Json.write(mapOf("accounts" to accounts, "seconds" to seconds, "failed" to failed)) + "\n",
        )
    }
    return if (failed == 0) 0 else 1
}

/**
 * After the prime (performance item 2): the prime runs closed loop at full speed and leaves the nodes
 * work behind it, such as their subscriptions' backlog, which a short warm-up does not absorb on a small runner, so
 * the measured phase would start with a queue. Waits until every node of `--pids` and the store's container (read
 * from beside it, #8666) used less than `--quiet-cores` of CPU for `--quiet-seconds` seconds in a row, at most
 * `--max-seconds`; the other containers of `--containers` (the bus's) are recorded, not waited for, and a reader that
 * gives no figure within 5 s is named in `settle.json` and left out; prints each second's cores and writes
 * `settle.json` (the seconds it took, whether it got quiet, the series) to `--out`. Not getting quiet is not a
 * failure: the run goes on and the results say so.
 */
private fun settle(options: Options): Int {
    val resources = resources(options)
    val quietCores = options.double("quiet-cores", SETTLE_QUIET_CORES)
    val quietSeconds = options.int("quiet-seconds", SETTLE_QUIET_SECONDS)
    val maxSeconds = options.int("max-seconds", SETTLE_MAX_SECONDS)
    val started = System.nanoTime()
    val series = mutableListOf<Map<String, Double>>()
    var before = resources.cpuSeconds()
    var beforeAt = System.nanoTime()
    var quietFor = 0
    // The store's container too (#8666), from a reader beside the containers: the work a prime leaves a store (its
    // checkpoints, its autovacuum) is not the nodes'. The bus's cores are recorded, not waited for: an idle Kafka bursts
    // past the bound with nothing left to do.
    val watch = ContainerWatch(resources)
    try {
        while (quietFor < quietSeconds && series.size < maxSeconds) {
            Thread.sleep(MILLIS_PER_SECOND)
            val now = resources.cpuSeconds()
            val nowAt = System.nanoTime()
            val elapsed = ((nowAt - beforeAt) / OpenLoop.NANOS_PER_SECOND.toDouble())
                .coerceAtLeast(MIN_SETTLE_ELAPSED_SECONDS)
            val containers = watch.read()
            val cores = now.mapValues { (name, seconds) -> (seconds - (before[name] ?: seconds)) / elapsed } + containers
            before = now
            beforeAt = nowAt
            series += cores
            val gating = cores.filterKeys { it in now || it == resources.storeName }
            quietFor = if (watch.storeRead(containers) && gating.values.all { it < quietCores }) quietFor + 1 else 0
            val line = cores.entries.joinToString { "${it.key} ${"%.2f".format(it.value)}" }
            println("[settle] ${series.size}s: $line")
        }
    } finally {
        watch.close()
    }
    val seconds = (System.nanoTime() - started) / OpenLoop.NANOS_PER_SECOND.toDouble()
    val quiet = quietFor >= quietSeconds
    println(
        "[settle] ${if (quiet) "quiet" else "not quiet"} after ${"%.0f".format(seconds)}s " +
            "(below $quietCores cores for $quietSeconds s in a row)",
    )
    options.optional("out")?.let {
        File(it).apply { mkdirs() }.resolve("settle.json").writeText(
            Json.write(
                mapOf(
                    "seconds" to seconds,
                    "quiet" to quiet,
                    "quietCores" to quietCores,
                    "containersWatched" to (watch.notWatched == null),
                    "containersNotWatched" to watch.notWatched,
                    "cores" to series,
                ),
            ) +
                "\n",
        )
    }
    return 0
}

/**
 * The settle's reader of the containers' cores (#8666, Resources.startUsage). One that has given no figure
 * [SETTLE_READER_WAIT_SECONDS] after it started is named ([notWatched]), stopped and left out: the settle goes on with
 * the nodes alone.
 */
private class ContainerWatch(private val resources: Resources) : AutoCloseable {
    private var watching = resources.startUsage()
    private val started = System.nanoTime()

    /** Why the containers are not watched, or null while they are. */
    var notWatched: String? = if (watching) null else "no container to watch"
        private set

    /** The containers' cores this second; empty while not watched. */
    fun read(): Map<String, Double> {
        if (!watching) return emptyMap()
        val cores = resources.containerCores()
        if (cores.isEmpty() && System.nanoTime() - started >= SETTLE_READER_WAIT_SECONDS * OpenLoop.NANOS_PER_SECOND) {
            notWatched = "no container figure $SETTLE_READER_WAIT_SECONDS s after the reader started"
            println("[settle] $notWatched: the nodes alone")
            close()
        }
        return cores
    }

    /** Whether the store's figure is in [cores], or the store is not watched: a second without it is not quiet. */
    fun storeRead(cores: Map<String, Double>): Boolean = !watching || resources.storeName in cores

    override fun close() {
        if (watching) resources.stopUsage()
        watching = false
    }
}

/** Sends one operation of each scenario, as a run would, and says whether each reached its completion point. */
private fun check(client: Client, targets: List<URI>, options: Options): Int {
    val accounts = options.int("accounts", DEFAULT_ACCOUNTS)
    val router = routingConfig(options, targets).router
    var failed = 0
    // The run's own scenarios when it names them (--mix, or a --scenario the generator knows), else every one.
    val named = options.optional("mix")?.let(Mix::parse)?.parts?.map { it.first }
        ?: options.optional("scenario")?.let { label -> Scenario.entries.firstOrNull { it.label.equals(label, true) } }
            ?.let(::listOf)
    (named ?: Scenario.entries).forEach { scenario ->
        val base = if (router != null && scenario.keyed) targets[router.ownerIndex(accountId(0))] else targets.first()
        val target = Target(base, 0, minOf(1, accounts - 1))
        val started = System.nanoTime()
        val error = try {
            scenario.run(client, target).join()
        } catch (failure: java.util.concurrent.CompletionException) {
            OpenLoop.rootCause(failure).toString()
        }
        val millis = (System.nanoTime() - started) / OpenLoop.NANOS_PER_SECOND.toDouble() * MICROS_PER_MILLI
        println("[check] ${scenario.label}: ${error ?: "ok"} (${"%.1f".format(millis)} ms)")
        if (error != null) failed++
    }
    return if (failed == 0) 0 else 1
}

private fun keyChooser(options: Options, seed: Long): KeyChooser = KeyChooser(
    distribution = options.string("distribution", KeyChooser.UNIFORM),
    accounts = options.int("accounts", DEFAULT_ACCOUNTS),
    seed = seed,
    zipfExponent = options.double("zipf-exponent", KeyChooser.DEFAULT_ZIPF_EXPONENT),
    hotFraction = options.double("hot-fraction", KeyChooser.DEFAULT_HOT_FRACTION),
    hotKeys = options.int("hot-keys", 1),
)

/**
 * Builds the work-stealing [ExecutorService] backing `--http-clients` [HttpClient] instances so high-concurrency
 * selector threads do not contend on a single `LinkedBlockingQueue` lock.
 */
internal fun buildClientExecutor(options: Options): ExecutorService {
    val threads = options.int("client-threads", Runtime.getRuntime().availableProcessors())
    require(threads >= 1) { "--client-threads must be at least 1, got $threads." }
    return Executors.newWorkStealingPool(threads)
}

/** Builds a [Client] backed by `--http-clients` independent [HttpClient] instances sharing [executor]. */
internal fun buildClient(options: Options, executor: Executor): Client {
    val count = options.int("http-clients", DEFAULT_HTTP_CLIENTS)
    require(count >= 1) { "--http-clients must be at least 1, got $count." }
    val clients = List(count) {
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
            .executor(executor)
            .build()
    }
    return Client(clients)
}

/** Resolved routing mode and optional [PartitionRouter] for a command invocation. */
internal data class RoutingConfig(val mode: RoutingMode, val router: PartitionRouter?)

/** Parses `--routing`, `--node-ids`, and `--partitions` against [targets]. */
internal fun routingConfig(options: Options, targets: List<URI>): RoutingConfig {
    val mode = RoutingMode.of(options.string("routing", RoutingMode.ROUND_ROBIN.label))
    val explicitNodeIds = options.list("node-ids")
    if (explicitNodeIds.isNotEmpty()) {
        require(explicitNodeIds.size == targets.size) {
            "--node-ids count (${explicitNodeIds.size}) must match --targets count (${targets.size})."
        }
    }
    val partitions = PartitionRouter.requirePartitions(options.int("partitions", PartitionRouter.DEFAULT_PARTITIONS))
    if (mode == RoutingMode.ROUND_ROBIN) {
        return RoutingConfig(mode, null)
    }
    val nodeIds = explicitNodeIds.ifEmpty { (1..targets.size).map { "node-$it" } }
    return RoutingConfig(mode, PartitionRouter(nodeIds = nodeIds, partitions = partitions))
}

/** Merges `--meta` with the active routing mode so `result.json` and `saturation.json` always record `"routing"`. */
internal fun routingMeta(options: Options, routing: RoutingConfig): Map<String, String> =
    options.meta() + ("routing" to routing.mode.label)

/** Resolves the open-loop [InFlightCap] from `--in-flight-per-target` (default 2048) and optional `--max-in-flight`. */
internal fun inFlightCap(rate: Double, targets: Int, options: Options): InFlightCap = InFlightCap.of(
    rate = rate,
    timeout = TransferApi.REQUEST_TIMEOUT,
    targets = targets,
    perTarget = options.int("in-flight-per-target", InFlightCap.PER_TARGET),
    maxInFlight = options.optional("max-in-flight")?.toInt(),
)

/** Parses `--jmx-targets`, `--remote-pids`, `--remote-containers`, `--remote-{postgres,mongo,kafka}` and `--remote-ssh-opts`. */
internal fun remoteTargets(options: Options): RemoteTargets = RemoteTargets(
    jmxTargets = options.list("jmx-targets").map(Allocations.JmxTarget::parse),
    processes = options.list("remote-pids").map(RemoteProcess::parse),
    containers = options.list("remote-containers").map(RemoteContainer::parse),
    postgres = options.optional("remote-postgres")?.let(RemoteStore::parse),
    mongo = options.optional("remote-mongo")?.let(RemoteStore::parse),
    kafka = options.optional("remote-kafka")?.let(RemoteStore::parse),
    ssh = SshConfig.parse(options.optional("remote-ssh-opts")),
)

/**
 * What `--pids`, `--containers`, `--mongo`, `--postgres`, `--kafka`, `--published` and `--remote-*` / `--jmx-targets`
 * name to capture beside a run; `--sampler-cpus`, the CPUs the containers of the stores' sessions run on;
 * `--catch-up-limit`, how long the published stream is waited for after the drain; `--mode`, clean (the default) or
 * diagnostic ([Resources.Mode]).
 */
internal fun resources(options: Options): Resources = Resources(
    processes = options.list("pids").associate { it.substringBefore(':') to it.substringAfter(':').toLong() },
    containers = options.list("containers"),
    mongoContainer = options.optional("mongo"),
    postgresContainer = options.optional("postgres"),
    postgresDatabase = options.string("postgres-database", Resources.DEFAULT_DATABASE),
    kafkaContainer = options.optional("kafka"),
    mongoDatabase = options.string("mongo-database", Resources.DEFAULT_DATABASE),
    published = options.optional("published")?.let(PublishedStream::of),
    samplerCpus = options.optional("sampler-cpus"),
    mode = Resources.Mode.of(options.optional("mode")),
    catchUpLimitSeconds = options.int("catch-up-limit", Resources.DEFAULT_CATCH_UP_LIMIT_SECONDS),
    remote = remoteTargets(options),
)

/**
 * The [resources]' samplers through a run's phases: they start at the warm-up and are read at the measured phase's
 * edges, on threads of their own, so nothing they do delays a send or starts inside the measured phase (B.O-2).
 */
private class Sampling(private val resources: Resources) {
    private var preparing: Thread? = null
    private var edging: Thread? = null
    private var starting: Thread? = null
    private var stopping: Thread? = null

    fun on(phase: String) {
        when (phase) {
            "warm-up" -> preparing = thread(name = "resources-prepare") { resources.prepare() }
            "edge" -> edging = thread(name = "resources-edge") {
                preparing?.join()
                resources.edge()
            }
            "measure" -> starting = thread(name = "resources-start") {
                preparing?.join()
                resources.start()
            }
            "drain" -> stopping = thread(name = "resources-stop") {
                starting?.join()
                edging?.join()
                resources.stopped.set(resources.stop())
            }
        }
    }

    /**
     * After the drain: waits for the stop's reads, then for the published stream to catch up and the reads that start a
     * process of their own.
     */
    fun finish() {
        stopping?.join()
        resources.complete()
    }
}

/** One open-loop run; its results go to `--out` as `result.json` and `summary.md`. */
internal fun run(client: Client, targets: List<URI>, options: Options): Int {
    val mix = mixOf(options)
    val rate = options.double("rate", null)
    val warmUp = options.int("warm-up", 30)
    val measure = options.int("measure", 60)
    val seed = options.long("seed", DEFAULT_SEED)
    val keys = keyChooser(options, seed)
    val routing = routingConfig(options, targets)
    val out = File(options.required("out")).apply { mkdirs() }
    val resources = resources(options)
    val startedAt = Instant.now()
    val sampling = Sampling(resources)
    val inFlight = inFlightCap(rate, targets.size, options)
    val measured = OpenLoop(
        client = client,
        mix = mix,
        keys = keys,
        targets = targets,
        rate = rate,
        warmUpSeconds = warmUp,
        measureSeconds = measure,
        inFlight = inFlight,
        router = routing.router,
    ) { phase ->
        println("[run] ${mix.label} @ $rate/s: $phase")
        sampling.on(phase)
    }.run()
    sampling.finish()
    val result = Report.result(
        label = options.string("label", "run"),
        mix = mix,
        rate = rate,
        warmUp = warmUp,
        measure = measure,
        keys = keys,
        seed = seed,
        targets = targets,
        startedAt = startedAt,
        measured = measured,
        inFlight = inFlight,
        resources = resources.stopped.get(),
        environment = Resources.environment(options.optional("repository")?.let(::File)),
        meta = routingMeta(options, routing),
    )
    File(out, "result.json").writeText(Json.write(result) + "\n")
    val summary = Report.summary(result)
    File(out, "summary.md").writeText(summary)
    println(summary)
    return 0
}

/** The closed-loop saturation finder; its steps go to `--out` as `saturation.json`. */
internal fun saturate(client: Client, targets: List<URI>, options: Options): Int {
    val mix = mixOf(options)
    val seed = options.long("seed", DEFAULT_SEED)
    val routing = routingConfig(options, targets)
    val steps = ClosedLoop(
        client = client,
        mix = mix,
        keysOf = { worker -> keyChooser(options, seed + worker) },
        targets = targets,
        startConcurrency = options.int("start-concurrency", 1),
        maxConcurrency = options.int("max-concurrency", 256),
        warmUpSeconds = options.int("warm-up", 5),
        stepSeconds = options.int("step", 10),
        sweep = options.string("sweep", "false").toBoolean(),
        growth = options.int("growth", 2),
        concurrencies = options.optional("concurrencies")?.split(',')?.map { it.trim().toInt() },
        failAfterSeconds = options.optional("fail-after")?.toInt(),
        router = routing.router,
    ) { println("[saturate] ${mix.label}: $it") }.run()
    val best = ClosedLoop.saturationPoint(steps)
    val result = mapOf(
        "schema" to "wow-e2e-bench/saturation/1",
        "scenario" to mix.label,
        "keys" to keyChooser(options, seed).describe(),
        "targets" to targets.map { it.toString() },
        "saturationThroughput" to best?.throughput,
        "saturationConcurrency" to best?.concurrency,
        // The cores the load generator used at the saturation step, of those it had: near all of them, the step
        // measured the generator, not the servers.
        "generatorCores" to best?.generatorCores,
        "availableProcessors" to Runtime.getRuntime().availableProcessors(),
        "note" to "Closed loop: the latencies only show the knee; open-loop runs at 50% and 80% of the saturation throughput give the results.",
        "steps" to steps.map { step ->
            mapOf(
                "concurrency" to step.concurrency,
                // Less than --step when a failing step ended early (--fail-after).
                "seconds" to step.seconds,
                "throughput" to step.throughput,
                "ok" to step.ok,
                "errors" to step.errors,
                "p50Ms" to step.latency.percentile(50.0) / MICROS_PER_MILLI,
                "p99Ms" to step.latency.percentile(99.0) / MICROS_PER_MILLI,
                "generatorCores" to step.generatorCores,
                "sentOk" to step.sentOk,
                "sentFailed" to step.sentFailed,
            )
        },
        "meta" to routingMeta(options, routing),
    )
    options.optional("out")?.let {
        File(it).apply { mkdirs() }.resolve("saturation.json").writeText(Json.write(result) + "\n")
    }
    println(
        best?.let { "[saturate] saturation: ${"%.1f".format(it.throughput)}/s at concurrency ${it.concurrency}" }
            ?: "[saturate] no saturation point: every step failed too much",
    )
    return 0
}

/** `--mix=E1:50,E4-state:40`, else the one `--scenario`. */
private fun mixOf(options: Options): Mix =
    options.optional("mix")?.let(Mix::parse) ?: Mix.of(Scenario.of(options.required("scenario")))

/** The `--name=value` options. */
class Options private constructor(private val values: Map<String, String>) {
    fun optional(name: String): String? = values[name]?.takeIf { it.isNotBlank() }
    fun required(name: String): String = optional(name) ?: throw IllegalArgumentException("--$name is required.")
    fun string(name: String, default: String): String = optional(name) ?: default
    fun int(name: String, default: Int): Int = optional(name)?.toInt() ?: default
    fun long(name: String, default: Long): Long = optional(name)?.toLong() ?: default
    fun double(name: String, default: Double?): Double =
        optional(name)?.toDouble() ?: default ?: throw IllegalArgumentException("--$name is required.")

    fun list(name: String): List<String> = optional(name)?.split(',')?.map {
        it.trim()
    }?.filter { it.isNotEmpty() }.orEmpty()

    /** `--meta=key=value;key=value`: what the harness records about the run's configuration. */
    fun meta(): Map<String, String> = optional("meta")?.split(';')?.filter { '=' in it }
        ?.associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }.orEmpty()

    companion object {
        fun parse(args: List<String>): Options = Options(
            args.associate { argument ->
                require(argument.startsWith("--")) { "Not an option: $argument" }
                val body = argument.removePrefix("--")
                if ('=' in body) body.substringBefore('=') to body.substringAfter('=') else body to "true"
            },
        )
    }
}

/** A percentage of [part] in [whole]. */
fun percent(part: Long, whole: Long): Double = if (whole == 0L) 0.0 else part * PERCENT / whole
