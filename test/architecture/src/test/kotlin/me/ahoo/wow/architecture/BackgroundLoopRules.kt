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

package me.ahoo.wow.architecture

import java.io.File

/**
 * The background loops of `wow-runtime`, `host`, and `edge` run through `launchLoop` or `launchWorker`
 * (`health/NodeLoops.kt`, RT-5), which make a loop's end the node's liveness: no loop of the node ends unseen.
 *
 * - [unboundedLoops]: a `while (true)` or `while (isActive)` (of the scope or the coroutine context) appears only in
 *   the functions of [BOUNDED], each a loop that ends of itself, and not a background loop of the node. A new
 *   background loop written as such a `while` is caught here, and goes through `launchLoop`/`launchWorker` instead.
 * - [unhandledScopes]: each `CoroutineScope(...)` names the node's handler in its arguments (`contextOf(`), builds on
 *   a parent scope's context (`.coroutineContext`), or is one of [GIVEN]: one whose context the node assembly or host
 *   gives with the handler, or a non-loop on-demand scope. A loop launched in any other has the node's `NodeFatals` to
 *   record its end.
 */
object BackgroundLoopRules {
    /** Projects governed by background-loop and scope-handler discipline: runtime, host, and edge modules. */
    val PROJECTS: List<WowProject> = with(ArchitectureRules) {
        listOf(RUNTIME, SPRING_BOOT, HTTP, CLIENT, COSEC, OBSERVABILITY, OPENAPI)
    }

    private const val RUNTIME = "core/runtime/src/main/kotlin/me/ahoo/wow/runtime"
    private const val HTTP = "edge/http/src/main/kotlin/me/ahoo/wow/http"
    private const val CLIENT = "edge/client/src/main/kotlin/me/ahoo/wow/client"
    private const val HOST = "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot"

    /** The `while`s of a loop that never ends of its own condition. */
    private val UNBOUNDED = Regex(
        """while\s*\(\s*(true|isActive|scope\.isActive|coroutineContext\.isActive|currentCoroutineContext\(\)\.isActive)\s*\)""",
    )

    private val FUNCTION = Regex(
        """^\s*(?:(?:private|internal|public|protected|override|suspend|inline|operator|tailrec)\s+)*fun\s+""" +
            """(?:<[^>]*>\s*)?(?:[\w.<>,\s?*]+\.)?(\w+)\s*\(""",
    )

    /**
     * The functions, by repository-relative path and name, whose unbounded `while` ends of itself: each one's reason.
     * None is an unmonitored background loop of the node.
     */
    val BOUNDED: Map<Pair<String, String>, String> = mapOf(
        ("$RUNTIME/Executor.kt" to "tryAcquire") to "a compare-and-set retried until it takes a permit or finds none",
        ("$RUNTIME/wait/WaitRegistry.kt" to "register") to "a compare-and-set retried until the wait is registered",
        ("$RUNTIME/wait/WaitCoordinator.kt" to "join") to "a stop's wait until no execution is left",
        ("$RUNTIME/admission/CommandGateway.kt" to "close") to "a close's drain, under its timeout",
        ("$RUNTIME/node/DerivingPark.kt" to "placed") to
            "a compare-and-set retried until the ledger takes the park or keeps it",
        ("$RUNTIME/schedule/ScheduleJobRuntime.kt" to "send") to "one command sent again until it settles",
        ("$RUNTIME/access/PacedWalk.kt" to "paced") to
            "one stamp or look of a walk tried again while the store refuses it",
        ("$RUNTIME/timer/TimerRunner.kt" to "dispatch") to "the timers due in one round of the timer loop, until none is",
        ("$RUNTIME/state/SharedStateReader.kt" to "rebuild") to
            "one state rebuilt, by this reader or another, until it is",
        ("$RUNTIME/state/SharedStateStripe.kt" to "committedUpTo") to "a walk down one aggregate's pending versions",
        ("$RUNTIME/state/StateReads.kt" to "latest") to "one state read again until its version or its deadline",
        ("$RUNTIME/subscription/EntryHandling.kt" to "retried") to "one entry's attempts, up to the retry policy",
        ("$RUNTIME/subscription/PartitionPause.kt" to "awaitRunning") to "a handling's wait while its partition is paused",
        ("$RUNTIME/subscription/PartitionRunner.kt" to "awaitCaughtUp") to
            "a partition's catch-up, until every worker is",
        ("$RUNTIME/subscription/SubscriptionOptions.kt" to "retryForever") to "one read retried until it succeeds",
        ("$RUNTIME/subscription/SubscriptionRuntime.kt" to "claim") to
            "one partition's start, once its stop under way ends",
        ("$RUNTIME/log/HandoffLog.kt" to "run") to "the flow of one tail, which the shared tail's worker collects",
        ("$RUNTIME/log/HandoffLog.kt" to "deliverRun") to "delivers contiguous handed-over entries from memory",
        ("$RUNTIME/log/HandoffLog.kt" to "fromMemory") to "reads handed-over entries until the store must be read",
        ("$RUNTIME/log/HandoffLog.kt" to "drain") to "the entries one tail has in memory, until none is",
        ("$RUNTIME/cluster/LeaseRenewals.kt" to "inTime") to
            "one renewal round's watch, cancelled once its store answers",
        ("$CLIENT/HttpQueryApi.kt" to "stream") to "one caller-driven query stream until the server ends it or limit",
        ("$CLIENT/HttpTransport.kt" to "withRetries") to "one client request's bounded retry/failover attempts",
        ("$CLIENT/ServerSentEvents.kt" to "lines") to "one SSE stream's chunk reads until publisher closes or times out",
        ("$HTTP/Streams.kt" to "withKeepAlive") to "one response stream's keep-alive ticker, cancelled when flow ends",
        ("$HTTP/internal/ClusterTransport.kt" to "unwrap") to "unwrapping finite CompletionException/Reactor cause chain",
        ("$HTTP/internal/HttpClusterChannel.kt" to "retainPool") to
            "a compare-and-set retried until a live peer stream pool is retained",
        ("$HTTP/internal/HttpClusterChannel.kt" to "tryRetain") to
            "a compare-and-set retried until the pool's active count increments or sees evicted",
        ("$HTTP/internal/HttpSignalSender.kt" to "run") to
            "one per-origin signal outbox drain that exits once idle for idleTimeout",
    )

    /**
     * The scopes, by repository-relative path, whose context the node assembly or host gives with its handler
     * (`NodeFatals.contextOf` or `NodeWiring.contextOf`), whose default context carries it, or which serve on-demand
     * non-loop work: where each one comes from.
     */
    val GIVEN: Map<String, String> = mapOf(
        "$RUNTIME/cluster/ServiceMembership.kt" to "NodeMemberships's membership, `fatals.contextOf(MEMBERSHIP, service)`",
        "$RUNTIME/cluster/PartitionOwnership.kt" to "ContextAssembly's and TopicSubscriptions' `contextOf(OWNERSHIP, group)`",
        "$RUNTIME/ledger/LedgerPublisher.kt" to "NodeAssembly's `wiring.contextOf(LEDGER, context)`",
        "$RUNTIME/log/PartitionAppendQueue.kt" to "ContextAssembly's `wiring.contextOf(APPEND_QUEUE, context)`",
        "$RUNTIME/schedule/PartitionJobs.kt" to "ContextAssembly's `wiring.contextOf(TIMER, \"jobs:<context>\")`",
        "$RUNTIME/admission/CommandGateway.kt" to "NodeAssembly's `wiring.contextOf(NODE, \"gateway\")`",
        "$RUNTIME/wait/WaitCoordinator.kt" to "ContextAssembly's `wiring.contextOf(EXECUTOR, context)`",
        "$RUNTIME/health/NodeHealth.kt" to "its default context, `node.fatals.contextOf(NODE, \"health\")`",
        "$RUNTIME/node/NodeSampler.kt" to "its default context, `node.fatals.contextOf(NODE, \"sampler\")`",
        "$RUNTIME/log/HandoffLog.kt" to "ContextHandoff's `contextOf(NODE, \"tail-probe:<context>\")`",
        "$RUNTIME/cluster/LeaseRenewals.kt" to
            "the renewal round's own context (`currentCoroutineContext()`), the ownership's",
        "$HTTP/PeerReadRoutes.kt" to "standalone route default; host passes RoutesScope (`fatals.contextOf`)",
        "$HTTP/WowRoutes.kt" to "standalone route default; host passes RoutesScope (`fatals.contextOf`)",
        "$HTTP/bff/FederatedDatasetBff.kt" to "standalone route default; host passes RoutesScope (`fatals.contextOf`)",
        "$HTTP/internal/InternalRoutes.kt" to "standalone route default; host passes RoutesScope (`fatals.contextOf`)",
        "$HTTP/internal/HttpSignalSender.kt" to
            "per-origin signal outbox scope bounded by idleTimeout and closed with sender",
        "$HOST/http/PeerDiscoveries.kt" to
            "PeerDiscovery SPI on-demand DNS lookup scope (bounded by lookupTimeout, closed on stop; no background loop)",
    )

    /** The unbounded `while`s outside [BOUNDED] (or every one, [listedToo]), as `file:line: function`. */
    fun unboundedLoops(
        repositoryRoot: File,
        listedToo: Boolean = false,
        projects: List<WowProject> = PROJECTS,
    ): List<String> = sources(repositoryRoot, projects).flatMap { (path, code) ->
        var function: String? = null
        code.lines().mapIndexedNotNull { index, line ->
            FUNCTION.find(line)?.let { function = it.groupValues[1] }
            "$path:${index + 1}: $function".takeIf {
                UNBOUNDED.containsMatchIn(line) && (listedToo || (path to function) !in BOUNDED)
            }
        }
    }

    /** The scopes that neither name the handler nor build on a parent's context, outside [GIVEN], as `file:line`. */
    fun unhandledScopes(
        repositoryRoot: File,
        projects: List<WowProject> = PROJECTS,
    ): List<String> = sources(repositoryRoot, projects).flatMap { (path, code) ->
        if (path in GIVEN) {
            emptyList()
        } else {
            SCOPE.findAll(code).mapNotNull { match ->
                val openParen = match.range.last
                val closeParen = balanced(code, openParen)
                val args = code.substring(openParen + 1, closeParen)
                if ("contextOf(" in args || ".coroutineContext" in args) {
                    null
                } else {
                    "$path:${lineNumber(code, match.range.first)}"
                }
            }.toList()
        }
    }

    /** `CoroutineScope(` made, not a type or a receiver named. */
    private val SCOPE = Regex("""(?<![\w.:])CoroutineScope\(""")

    /** Kotlin main sources across [projects], each by repository-relative path, comments blanked. */
    private fun sources(repositoryRoot: File, projects: List<WowProject>): List<Pair<String, String>> =
        projects.flatMap { project ->
            val root = File(File(repositoryRoot, project.dir), "src/main/kotlin")
            if (!root.isDirectory) {
                emptyList()
            } else {
                root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
            }
        }.sortedBy { it.path }.map { file ->
            file.relativeTo(repositoryRoot).invariantSeparatorsPath to blankComments(file.readText())
        }

    private fun balanced(text: String, openIndex: Int): Int {
        var depth = 0
        for (i in openIndex until text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> if (--depth == 0) return i
            }
        }
        return text.lastIndex
    }

    private fun lineNumber(text: String, index: Int): Int {
        var line = 1
        for (i in 0 until index) {
            if (text[i] == '\n') line++
        }
        return line
    }

    private val BLOCK_COMMENT = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
    private val LINE_COMMENT = Regex("""(?m)(^|[^:"])//.*$""")

    private fun blankComments(source: String): String =
        source.replace(BLOCK_COMMENT) { match -> "\n".repeat(match.value.count { it == '\n' }) }
            .replace(LINE_COMMENT, "$1")
}
