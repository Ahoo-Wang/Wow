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
 * No background work of `wow-runtime` fails unseen: a store that refuses a loop's calls while it answers the health's
 * probe is told by the loop's report (`health/LoopReport.kt`), which the node's `loops` health names, and not by a
 * line of the log alone.
 *
 * - [quietFunctions]: no function is named `quietly` or `...Quietly` but those of [QUIETLY]: what such a helper
 *   swallows, nobody but the log is told.
 * - [silentLoops]: each `launchLoop`, `launchWorker` and `every` runs its round through `reportRound`, in its own
 *   lambda (an `every`, in its file's definition of it), or is one of [SILENT_LOOPS], with what tells its failures
 *   instead.
 * - [swallowers]: a higher-order helper that takes a lambda and catches an `Exception` or a `Throwable` without a
 *   `throw` (or calls `runCatching`), as well as any function calling `isolatedFailure`, decides for its callers that
 *   a failure goes no further, so each one is listed in [SWALLOWERS] with where the failure goes. (Ordinary non-lambda
 *   functions that handle a single call directly are outside this rule.)
 *
 * A listed entry that matches nothing any more is stale, and fails too.
 */
object SwallowerRules {
    private const val SOURCES = "core/runtime/src/main/kotlin"
    private const val RUNTIME = "$SOURCES/me/ahoo/wow/runtime"

    /** The loops of the subscriptions and the topics, whose rounds are to report as the others' do (#10347). */
    private const val LATER = "until the loops of the subscriptions and topics report theirs (#10347)"

    /** The functions named so, by repository-relative path and name, each with its reason. */
    val QUIETLY: Map<Pair<String, String>, String> = mapOf(
        ("$RUNTIME/health/NodeFatals.kt" to "quietly") to
            "tells of a fatal error already recorded, where another one may not hide the first",
        ("$RUNTIME/subscription/CheckpointFlush.kt" to "flushQuietly") to LATER,
        ("$RUNTIME/subscription/FormerMembers.kt" to "adoptQuietly") to LATER,
        ("$RUNTIME/subscription/ParkedScan.kt" to "scanQuietly") to LATER,
        ("$RUNTIME/subscription/PartitionRestarts.kt" to "endQuietly") to LATER,
    )

    /** The loops that do not call `reportRound` themselves, by path and the name they are launched with. */
    val SILENT_LOOPS: Map<Pair<String, String>, String> = mapOf(
        ("$RUNTIME/health/NodeHealth.kt" to "dispatcher tick") to "marks a time, which the liveness reads",
        ("$RUNTIME/health/NodeHealth.kt" to "drivers tick") to "marks a time, which the liveness reads",
        ("$RUNTIME/log/PartitionAppendQueue.kt" to "append burst merger") to "a failed append is its caller's",
        ("$RUNTIME/log/PartitionAppendQueue.kt" to "append lane \$partition") to "a failed append is its caller's",
        ("$RUNTIME/log/PartitionAppendQueue.kt" to "append merger") to "a failed append is its caller's",
        ("$RUNTIME/node/NodeLifecycle.kt" to "decisions' watch") to
            "sweeps the executors in memory; what fails there ends the loop, the node's liveness",
        ("$RUNTIME/node/NodeLifecycle.kt" to "loop") to "passes on the round of ServiceNode.launchWorker",
        ("$RUNTIME/node/ServiceNode.kt" to "loop") to "passes on a round of the host's, which handles its failures",
        ("$RUNTIME/snapshot/SnapshotRefreshes.kt" to "snapshot refreshes of \$context") to
            "tells its report itself: a log that does not replay is no failure of the loop",
        ("$RUNTIME/source/TopicSubscriptions.kt" to "partition refresh of \$topic") to LATER,
        ("$RUNTIME/subscription/AggregateLanes.kt" to "attempt watch of \$name") to
            "sweeps the attempts in memory; what fails there ends the loop, the node's liveness",
        ("$RUNTIME/subscription/AggregateLanes.kt" to "loop") to
            "handles entries, each retried, parked or paused on as the subscription's health shows",
        ("$RUNTIME/subscription/CheckpointFlush.kt" to "checkpoints") to LATER,
        ("$RUNTIME/subscription/HeldEntries.kt" to "loop") to
            "tells the ledger of one aggregate's held entries, retried until it answers",
        ("$RUNTIME/subscription/PartitionRestarts.kt" to "restart of partition \${halting.part.partition}") to LATER,
        ("$RUNTIME/subscription/PartitionRestarts.kt" to "restart of partitions \$partitions") to LATER,
        ("$RUNTIME/subscription/PartitionRunner.kt" to "catch-up of \${worker.subscription.name} in partition \$partition") to
            "a read retried until it succeeds, its failures the subscriptions' health",
        ("$RUNTIME/subscription/PartitionRunner.kt" to "open of partition \$partition") to
            "reads retried until they succeed, their failures the subscriptions' health",
        ("$RUNTIME/subscription/PartitionRunner.kt" to "search of partition \$partition for \${search.start}") to
            "a read retried until it succeeds, its failures the subscriptions' health",
        ("$RUNTIME/subscription/PartitionRunner.kt" to "shared tail of partition \$partition") to
            "a read retried until it succeeds, its failures the subscriptions' health",
        ("$RUNTIME/subscription/PartitionRunner.kt" to "start of partition \$partition") to
            "a read retried until it succeeds, its failures the subscriptions' health",
        ("$RUNTIME/subscription/SubscriptionRuntime.kt" to "parked scan") to LATER,
        ("$RUNTIME/timer/TimerLoop.kt" to "TIMERS") to
            "each runner reports its reads, writes and parks apart: one context's store fails, not the others'",
    )

    /** The functions that take a lambda and do not throw what it failed with, by path and name: where it goes. */
    val SWALLOWERS: Map<Pair<String, String>, String> = mapOf(
        ("$RUNTIME/access/WalkFailures.kt" to "attempt") to "kept, and thrown once the other types are done",
        ("$RUNTIME/admission/ShardedJobs.kt" to "runShards") to
            "returned per shard in the caller's manual job run result",
        ("$RUNTIME/binding/DetailedRemoteSends.kt" to "publishBatch") to
            "records remote send failures in the caller's DetailedExecuted report",
        ("$RUNTIME/binding/DetailedRemoteSends.kt" to "sendContextBatch") to
            "records remote send failures in the caller's DetailedExecuted report",
        ("$RUNTIME/cluster/LeaseRenewals.kt" to "inTime") to
            "a watch beside the renewal: the round takes the overdue leases as lost itself, after the answer",
        ("$RUNTIME/cluster/PartitionRuns.kt" to "runLogged") to
            "logged with what follows it: a step the caller goes past, no round of a loop",
        ("$RUNTIME/cluster/ServiceMembership.kt" to "join") to
            "attaches rollback cleanup failure as suppressed on the primary exception before rethrowing",
        ("$RUNTIME/health/LoopReport.kt" to "attempt") to "reported, for the node's `loops` health to name",
        ("$RUNTIME/health/NodeFatals.kt" to "quietly") to QUIETLY.getValue("$RUNTIME/health/NodeFatals.kt" to "quietly"),
        ("$RUNTIME/health/NodeHealth.kt" to "probe") to "recorded as a failed probe, the `stores` health",
        ("$RUNTIME/health/NodeLoops.kt" to "launchWorker") to "recorded as the loop's end, the node's liveness",
        ("$RUNTIME/health/RoundFailures.kt" to "attempt") to "kept, and thrown once the round's other parts are done",
        ("$RUNTIME/ledger/MaintenanceSkips.kt" to "parkedHere") to
            "the write is asked once more, and what that fails with is thrown",
        ("$RUNTIME/node/ContextStops.kt" to "failureOf") to "returned, and thrown once every part has stopped",
        ("$RUNTIME/node/ManualJobOutcomes.kt" to "ownOutcome") to "the outcome of that instance, answered to its caller",
        ("$RUNTIME/node/ManualJobOutcomes.kt" to "runReceiptHook") to
            "recorded as a failed receipt hook on the caller's manual job run outcome",
        ("$RUNTIME/node/NodeLifecycle.kt" to "run") to "kept, and thrown once every step of the stop has run",
        ("$RUNTIME/node/NodeSampler.kt" to "read") to
            "warned of as it starts and told as it ends; the sample names what it could not read",
        ("$RUNTIME/snapshot/SnapshotRefreshes.kt" to "refreshed") to "reported, for the node's `loops` health to name",
        ("$RUNTIME/source/TopicIncarnations.kt" to "unadoptedAtStart") to
            "judged again before the topic is first read, and refused then",
        ("$RUNTIME/subscription/CheckpointFlush.kt" to "flushQuietly") to LATER,
        ("$RUNTIME/subscription/EntryHandling.kt" to "attemptRun") to
            "classified and retried, parked, or paused according to the subscription's retry policy",
        ("$RUNTIME/subscription/EntryHandling.kt" to "retried") to
            "classified and retried, parked, or paused according to the subscription's retry policy",
        ("$RUNTIME/subscription/FormerMembers.kt" to "adoptQuietly") to LATER,
        ("$RUNTIME/subscription/ParkedNotifier.kt" to "notifyIsolated") to
            "best-effort webhook notifier: fatal errors and caller cancellations are rethrown, failures are logged",
        ("$RUNTIME/subscription/SubscriptionOptions.kt" to "retryForever") to
            "tried again until it succeeds, each failure handed to the caller",
        ("$RUNTIME/wait/AcceptedCommands.kt" to "attempt") to
            "classified and answered to the waiting command's caller",
    )

    /** Where a rule is broken: `path:line: name`. */
    data class Site(val path: String, val line: Int, val name: String) {
        override fun toString(): String = "$path:$line: $name"
    }

    /** The functions named `quietly` or `...Quietly` outside [QUIETLY] (or every one, [listedToo]). */
    fun quietFunctions(repositoryRoot: File, listedToo: Boolean = false): List<Site> =
        sources(repositoryRoot).flatMap { source ->
            FUNCTION.findAll(source.code).filter { QUIET_NAME.matches(it.groupValues[1]) }
                .map { source.site(it.range.first, it.groupValues[1]) }
        }.unlisted(QUIETLY, listedToo)

    /** The launched loops that report no round, outside [SILENT_LOOPS] (or every one, [listedToo]). */
    fun silentLoops(repositoryRoot: File, listedToo: Boolean = false): List<Site> =
        sources(repositoryRoot).filterNot { it.path == NODE_LOOPS }.flatMap { source ->
            LAUNCH.findAll(source.code).filterNot { reports(source.code, it) }
                .map { source.site(it.range.first, launchedName(source, it)) }
        }.unlisted(SILENT_LOOPS, listedToo)

    /** Higher-order helpers swallowing a lambda's failure, and `isolatedFailure` sites, outside [SWALLOWERS]. */
    fun swallowers(repositoryRoot: File, listedToo: Boolean = false): List<Site> =
        sources(repositoryRoot).flatMap { source ->
            val code = source.code
            val functions = FUNCTION.findAll(code).toList()
            val catches = CATCH.findAll(code).filter { swallows(code, it.range.last) }.mapNotNull { caught ->
                functions.lastOrNull { it.range.first < caught.range.first }
                    ?.takeIf { takesLambda(code, it.range.last) }
                    ?.let { source.site(caught.range.first, it.groupValues[1]) }
            }
            val runCatchings = RUN_CATCHING.findAll(code).mapNotNull { call ->
                functions.lastOrNull { it.range.first < call.range.first }
                    ?.takeIf { takesLambda(code, it.range.last) }
                    ?.let { source.site(call.range.first, it.groupValues[1]) }
            }
            val isolated = ISOLATED_FAILURE.findAll(code).mapNotNull { call ->
                functions.lastOrNull { it.range.first < call.range.first }
                    ?.let { source.site(call.range.first, it.groupValues[1]) }
            }
            (catches + runCatchings + isolated).sortedBy { it.line }
        }.unlisted(SWALLOWERS, listedToo)

    /** The entries of [listed] that match none of [found]. */
    fun stale(listed: Map<Pair<String, String>, String>, found: List<Site>): Set<Pair<String, String>> =
        listed.keys - found.map { it.path to it.name }.toSet()

    /** Where the loops' launchers themselves are, whose rounds are their callers'. */
    private const val NODE_LOOPS = "$RUNTIME/health/NodeLoops.kt"

    private val FUNCTION = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w.<>,\s?*]+\.)?(\w+)\s*\(""")
    private val QUIET_NAME = Regex("""quietly|\w*Quietly""")

    /** A call of a launcher, not its definition. */
    private val LAUNCH = Regex("""(?<!\w)(?<!fun )(?<!fun CoroutineScope\.)(launchLoop|launchWorker|every)\s*\(""")
    private val EVERY = Regex("""\bfun\s+CoroutineScope\.every\s*\(""")
    private val REPORT = Regex("""\breportRound\s*\(""")
    private val CATCH = Regex("""\bcatch\s*\(""")
    private val RUN_CATCHING = Regex("""\brunCatching\s*\{""")
    private val ISOLATED_FAILURE = Regex("""\bisolatedFailure\s*\{""")
    private val BROAD = Regex("""\w+\s*:\s*(?:(?:kotlin|java\.lang)\.)?(?:Exception|Throwable)\s*,?\s*$""")
    private val FATAL_RETHROW = Regex("""Fatals\.fatalIn\([^)]*\)\?\.let\s*\{\s*throw\s+it\s*\}""")
    private val THROW = Regex("""\bthrow\b""")

    /** A source file: its [text], and its [code], the text with its comments and literals blanked, index by index. */
    private class Source(val path: String, val text: String) {
        val code: String = BroadCatchRules.blankCommentsAndStrings(text)

        fun site(at: Int, name: String) = Site(path, code.substring(0, at).count { it == '\n' } + 1, name)
    }

    private fun sources(repositoryRoot: File): List<Source> =
        File(repositoryRoot, SOURCES).walkTopDown().filter { it.isFile && it.extension == "kt" }
            .map { Source(it.relativeTo(repositoryRoot).invariantSeparatorsPath, it.readText()) }
            .sortedBy { it.path }.toList()

    private fun List<Site>.unlisted(listed: Map<Pair<String, String>, String>, listedToo: Boolean): List<Site> =
        filter { listedToo || (it.path to it.name) !in listed }

    private fun reports(code: String, launch: MatchResult): Boolean {
        val round = blockAfter(code, balanced(code, launch.range.last, '(', ')'))
        return REPORT.containsMatchIn(round) || (launch.groupValues[1] == "every" && everyReports(code))
    }

    /** Whether the `every` that [code] defines runs its rounds through `reportRound`. */
    private fun everyReports(code: String): Boolean {
        val start = EVERY.find(code)?.range?.last ?: return false
        val end = FUNCTION.find(code, start)?.range?.first ?: code.length
        return REPORT.containsMatchIn(code.substring(start, end))
    }

    /** The first argument of [launch] as written, without the quotes of a literal: the loop's name. */
    private fun launchedName(source: Source, launch: MatchResult): String {
        val open = launch.range.last
        val close = balanced(source.code, open, '(', ')')
        var depth = 0
        val end = (open + 1 until close).firstOrNull { index ->
            when (source.code[index]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
            }
            depth == 0 && source.code[index] == ','
        } ?: close
        return source.text.substring(open + 1, end).trim().removeSurrounding("\"")
    }

    private fun takesLambda(code: String, open: Int): Boolean =
        "->" in code.substring(open, balanced(code, open, '(', ')'))

    /** Whether the `catch` whose parameter opens at [open] takes every exception and throws none (beyond fatals). */
    private fun swallows(code: String, open: Int): Boolean {
        val close = balanced(code, open, '(', ')')
        val body = FATAL_RETHROW.replace(blockAfter(code, close), "")
        return BROAD.containsMatchIn(code.substring(open + 1, close)) && !THROW.containsMatchIn(body)
    }

    /** The `{...}` that follows the parenthesis closed at [close], empty when something else does. */
    private fun blockAfter(code: String, close: Int): String {
        val open = (close + 1 until code.length).firstOrNull { !code[it].isWhitespace() } ?: return ""
        return if (code[open] == '{') code.substring(open, balanced(code, open, '{', '}') + 1) else ""
    }

    private fun balanced(code: String, open: Int, opening: Char, closing: Char): Int {
        var depth = 0
        for (index in open until code.length) {
            when (code[index]) {
                opening -> depth++
                closing -> if (--depth == 0) return index
            }
        }
        return code.lastIndex
    }
}
