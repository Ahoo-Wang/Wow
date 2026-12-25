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
 * Freezes exact per-file counts of logger calls that pass a raw (unredacted) `Throwable` argument across main Kotlin
 * sources so raw throwable logging may only shrink (when a file shrinks, tighten its entry in [MAX_RAW_THROWABLE_LOGS]
 * so it can never silently regress back up). Use `failure.redacted()` (`me.ahoo.wow.spi.redacted`) or log only class,
 * code, and identity instead of passing raw throwables to loggers.
 *
 * This structural rule counts raw `Throwable` logger arguments and does not detect string interpolation (such as
 * `"${error.message}"`). The marker-redaction unit tests (`RejectionLogTest`, `TimerAdmissionTest`,
 * `CommandIntakeRefusalsTest`, `ThrownRejectionsTest`, `ExtensionFailuresTest`, `IntakeFailuresTest`,
 * `AcceptedCommandsTest`, `WaitSlowExecutionTest`, and `InheritedWaitsTest`) guard the log lines they exercise.
 */
object RawThrowableLogRules {
    val PROJECTS: List<WowProject> = ArchitectureRules.MODULES + ArchitectureRules.PLATFORM_SERVERS

    private const val LOGGER_ID = """(?:[A-Za-z_]\w*(?:[Ll]og(?:ger)?|Audit)|log|logger|LOG|LOGGER|accepting|audit)"""
    private val KSP_LOGGER_IMPORT = Regex("""(?m)^\s*import\s+com\.google\.devtools\.ksp\.processing\.KSPLogger\s*$""")
    private val LOG_CALL = Regex("""\b$LOGGER_ID\s*\.\s*(?:trace|debug|info|warn|error)\s*\(""")
    private val SYS_LOG_CALL = Regex("""\b$LOGGER_ID\s*\.\s*log\s*\(""")
    private val AT_LOG_CALL = Regex("""\b$LOGGER_ID\s*\.\s*at(?:Trace|Debug|Info|Warn|Error)\s*\{""")
    private val SET_CAUSE_CALL = Regex("""\.setCause\s*\(""")
    private val CAUSE_ASSIGN = Regex("""\bcause\s*=\s*([^\n;]+)""")
    private val BARE_THROWABLE_NAME = Regex("""^(?:e|ex|err|error|failure|cause|thrown|exception|throwable|t)$""")

    /**
     * Exact per-file baseline of raw-throwable logger calls across [PROJECTS]. Any growth or unlisted file fails the
     * gate; any reduction must tighten this baseline so removed calls cannot creep back in.
     */
    val MAX_RAW_THROWABLE_LOGS: Map<String, Int> = mapOf(
        "backends/clickhouse/src/main/kotlin/me/ahoo/wow/clickhouse/ClickHouseServerVersion.kt" to 1,
        "backends/clickhouse/src/main/kotlin/me/ahoo/wow/clickhouse/query/ClickHouseExecutor.kt" to 2,
        "backends/clickhouse/src/main/kotlin/me/ahoo/wow/clickhouse/sink/ClickHouseCatalogWriter.kt" to 5,
        "backends/clickhouse/src/main/kotlin/me/ahoo/wow/clickhouse/sink/ClickHouseSinks.kt" to 1,
        "backends/elasticsearch/src/main/kotlin/me/ahoo/wow/elasticsearch/ElasticsearchServerVersion.kt" to 2,
        "backends/elasticsearch/src/main/kotlin/me/ahoo/wow/elasticsearch/query/ElasticsearchPointInTime.kt" to 1,
        "backends/elasticsearch/src/main/kotlin/me/ahoo/wow/elasticsearch/query/ElasticsearchRewrites.kt" to 2,
        "backends/kafka/src/main/kotlin/me/ahoo/wow/kafka/KafkaDurability.kt" to 6,
        "backends/kafka/src/main/kotlin/me/ahoo/wow/kafka/KafkaServerVersion.kt" to 2,
        "backends/kafka/src/main/kotlin/me/ahoo/wow/kafka/KafkaTopicAdmin.kt" to 1,
        "backends/kafka/src/main/kotlin/me/ahoo/wow/kafka/KafkaTransportProvider.kt" to 1,
        "backends/kafka/src/main/kotlin/me/ahoo/wow/kafka/SharedTopicConsumer.kt" to 1,
        "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/MongoServerVersion.kt" to 1,
        "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/MongoUniqueKeys.kt" to 1,
        "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/log/MongoLogPlaceholders.kt" to 1,
        "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/log/MongoTailReads.kt" to 1,
        "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/query/MongoIndexBuild.kt" to 2,
        "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/subscription/MongoLeaseStore.kt" to 1,
        "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/PostgresLogGroupAppender.kt" to 1,
        "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/PostgresServerVersion.kt" to 1,
        "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/snapshot/PostgresSnapshotStore.kt" to 1,
        "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/subscription/PinnedLeaseConnection.kt" to 2,
        "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/subscription/PostgresLeaseStore.kt" to 3,
        "core/kernel/src/main/kotlin/me/ahoo/wow/kernel/Appends.kt" to 2,
        "core/kernel/src/main/kotlin/me/ahoo/wow/kernel/AttemptScope.kt" to 2,
        "core/kernel/src/main/kotlin/me/ahoo/wow/kernel/KernelBatch.kt" to 3,
        "core/kernel/src/main/kotlin/me/ahoo/wow/kernel/KernelSnapshots.kt" to 2,
        "core/kernel/src/main/kotlin/me/ahoo/wow/kernel/RequestCheck.kt" to 4,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/Executor.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/access/AccessWalkClaims.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/access/AccessWalking.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/access/ModelMembership.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/access/PacedWalk.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/admission/CommandGateway.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/admission/ShardedJobs.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/binding/DerivedCommands.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/cluster/LeaseRenewals.kt" to 3,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/cluster/PartitionRuns.kt" to 3,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/cluster/PeerRoutes.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/cluster/RouteLookup.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/cluster/ServiceMembership.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/command/CommandIntake.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/command/MessageEntries.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/health/NodeFatals.kt" to 5,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/health/NodeHealth.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/ledger/LedgerPublisher.kt" to 4,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/ledger/MaintenanceSkips.kt" to 3,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/log/HandoffProber.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/log/PartitionAppendQueue.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/node/DerivingPark.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/node/ManualJobOutcomes.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/node/NodeLifecycle.kt" to 4,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/node/NodeSampler.kt" to 3,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/node/ScheduleOps.kt" to 3,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/node/UnmodelledLogTypes.kt" to 3,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/schedule/ScheduleJobRuntime.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/sink/SinkHistory.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/sink/SinkMarks.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/snapshot/SnapshotMaintenance.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/snapshot/SnapshotRefreshes.kt" to 3,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/source/TopicEntries.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/source/TopicIncarnations.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/source/TopicSubscriptions.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/state/StateReads.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/subscription/CheckpointFlush.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/subscription/EntrySource.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/subscription/FormerMembers.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/subscription/ParkWrites.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/subscription/ParkedNotifier.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/subscription/ParkedRetries.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/subscription/ParkedScan.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/subscription/PartitionPause.kt" to 5,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/subscription/PartitionRestarts.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/subscription/SubscriptionOptions.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/subscription/WaitHops.kt" to 4,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/subscription/WorkerParkCoordinator.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/subscription/WorkerStarts.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/timer/TimerLoop.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/timer/TimerRuleReading.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/timer/TimerRunner.kt" to 4,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/timer/TimersSubscription.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/wait/AcceptedCommands.kt" to 8,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/wait/CommittedWaitFastPath.kt" to 1,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/wait/InheritedWaits.kt" to 3,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/wait/LocalExecution.kt" to 6,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/wait/RelayedSends.kt" to 2,
        "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/wait/WaitCoordinator.kt" to 2,
        "core/spi/src/main/kotlin/me/ahoo/wow/spi/observation/CompositeObserver.kt" to 1,
        "edge/http/src/main/kotlin/me/ahoo/wow/http/PeerReadRoutes.kt" to 1,
        "edge/http/src/main/kotlin/me/ahoo/wow/http/bff/FederatedDatasetBff.kt" to 2,
        "edge/http/src/main/kotlin/me/ahoo/wow/http/internal/HttpSignalSender.kt" to 1,
        "edge/http/src/main/kotlin/me/ahoo/wow/http/internal/NodeOriginResolver.kt" to 2,
        "edge/http/src/main/kotlin/me/ahoo/wow/http/problem/FailureProblems.kt" to 7,
        "edge/http/src/main/kotlin/me/ahoo/wow/http/query/QueryHandler.kt" to 1,
        "extensions/cocache/src/main/kotlin/me/ahoo/wow/cocache/StateViewCaches.kt" to 2,
        "extensions/spring-cloud/src/main/kotlin/me/ahoo/wow/spring/cloud/LoadBalancedEndpoints.kt" to 1,
        "extensions/spring-cloud/src/main/kotlin/me/ahoo/wow/spring/cloud/SpringCloudPeerDiscovery.kt" to 2,
        "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/http/PeerDiscoveries.kt" to 3,
        "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/node/WowLifecycles.kt" to 1,
        "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/query/DatasetCatalogLkgStore.kt" to 1,
        "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/query/HostDatasetCatalogSubscriber.kt" to 7,
        "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/query/QueryIndexesLifecycle.kt" to 1,
        "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/transport/SinkAutoConfiguration.kt" to 1,
        "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/transport/SinkStartupCheck.kt" to 1,
        "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/CatalogWatcher.kt" to 3,
        "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/ClickHouseWarehouseCatalog.kt" to 1,
        "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/DatasetPublicationWatcher.kt" to 4,
        "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/DatasetReferenceActions.kt" to 1,
        "platform/console-relay/src/main/kotlin/me/ahoo/wow/platform/console/ConsoleViewStoreRoutes.kt" to 2,
        "query/query/src/main/kotlin/me/ahoo/wow/query/admission/AdaptiveQueryLimit.kt" to 1,
        "query/query/src/main/kotlin/me/ahoo/wow/query/cache/QueryCountCache.kt" to 1,
        "query/query/src/main/kotlin/me/ahoo/wow/query/dataset/QueryDatasets.kt" to 1,
        "query/query/src/main/kotlin/me/ahoo/wow/query/observe/QueryObserver.kt" to 2,
    )

    /** Counts raw-throwable logger calls per file across [projects] (omitting files with 0). */
    fun counts(repositoryRoot: File, projects: List<WowProject> = PROJECTS): Map<String, Int> =
        projects.flatMap { project ->
            val root = File(File(repositoryRoot, project.dir), "src/main/kotlin")
            if (!root.isDirectory) {
                emptyList()
            } else {
                root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
            }
        }.sortedBy { it.path }.mapNotNull { file ->
            val count = countInSource(file.readText())
            if (count > 0) file.relativeTo(repositoryRoot).invariantSeparatorsPath to count else null
        }.toMap()

    /** Files whose raw-throwable logger count does not equal [baseline] (either grew or needs tightening). */
    fun violations(
        repositoryRoot: File,
        projects: List<WowProject> = PROJECTS,
        baseline: Map<String, Int> = MAX_RAW_THROWABLE_LOGS,
    ): List<String> {
        val actual = counts(repositoryRoot, projects)
        val result = ArrayList<String>()
        for ((path, count) in actual) {
            val expected = baseline[path] ?: 0
            if (count > expected) {
                result += "$path: $count raw-throwable log call(s), max allowed is $expected"
            } else if (count < expected) {
                result += "$path: $count raw-throwable log call(s), tighten baseline from $expected"
            }
        }
        for ((path, expected) in baseline) {
            if (path !in actual) {
                result += "$path: 0 raw-throwable log call(s), remove stale baseline entry ($expected)"
            }
        }
        return result.sorted()
    }

    internal fun countInSource(raw: String): Int {
        val code = stripComments(raw)
        // KSP compiler diagnostics (`KSPLogger.error(msg, symbol)`) take a KSNode, never a Throwable.
        if (KSP_LOGGER_IMPORT.containsMatchIn(code)) return 0
        val isSlf4j = "org.slf4j.LoggerFactory" in code || "org.slf4j.Logger" in code
        val direct = LOG_CALL.findAll(code).count { isRawLogCall(code, it.range.first, isSlf4j) }
        val systemLog = SYS_LOG_CALL.findAll(code).count { isRawSystemLogCall(code, it.range.first) }
        return direct + systemLog + countAtLogCauses(code) + countSetCauseCalls(code)
    }

    private fun isRawLogCall(code: String, start: Int, isSlf4j: Boolean): Boolean {
        val openParen = code.indexOf('(', start)
        val closeParen = balanced(code, openParen, '(', ')')
        val args = splitArgs(code.substring(openParen + 1, closeParen).trim())
        if (args.isEmpty()) return false
        var after = closeParen + 1
        while (after < code.length && code[after].isWhitespace()) after++
        val hasLambda = after < code.length && code[after] == '{'
        return when {
            hasLambda -> isRawThrowable(args.first())
            isSlf4j -> isRawSlf4jArgs(args)
            args.size == 2 -> !args.first().startsWith("\"") && isRawThrowable(args.first())
            else -> false
        }
    }

    private fun isRawSystemLogCall(code: String, start: Int): Boolean {
        val openParen = code.indexOf('(', start)
        val closeParen = balanced(code, openParen, '(', ')')
        val args = splitArgs(code.substring(openParen + 1, closeParen).trim())
        return args.size >= 3 && isRawThrowable(args.last())
    }

    private fun isRawSlf4jArgs(args: List<String>): Boolean {
        if (args.size < 2) return false
        val placeholders = if ('"' in args[0]) countPlaceholders(args[0]) else 0
        val last = args.last()
        return (args.size - 1 > placeholders && isRawThrowable(last)) ||
            (args.size - 1 == placeholders && BARE_THROWABLE_NAME.matches(last))
    }

    private fun countAtLogCauses(code: String): Int = AT_LOG_CALL.findAll(code).sumOf { match ->
        val openBrace = code.indexOf('{', match.range.first)
        val closeBrace = balanced(code, openBrace, '{', '}')
        val body = code.substring(openBrace, closeBrace + 1)
        CAUSE_ASSIGN.findAll(body).count { isRawThrowable(it.groupValues[1].trim()) }
    }

    private fun countSetCauseCalls(code: String): Int = SET_CAUSE_CALL.findAll(code).count { match ->
        val openParen = code.indexOf('(', match.range.first)
        val closeParen = balanced(code, openParen, '(', ')')
        val arg = code.substring(openParen + 1, closeParen).trim()
        arg.isNotEmpty() && isRawThrowable(arg)
    }

    private fun isRawThrowable(expr: String): Boolean = expr != "null" && !expr.endsWith(".redacted()")

    private fun countPlaceholders(formatArg: String): Int {
        var hits = 0
        var idx = formatArg.indexOf("{}")
        while (idx >= 0) {
            hits++
            idx = formatArg.indexOf("{}", idx + 2)
        }
        return hits
    }

    /** Advances past a triple-quoted string, quoted string, or char literal starting at [index], or returns [index]. */
    private fun advanceLiteral(text: String, index: Int): Int = when {
        text.startsWith("\"\"\"", index) -> {
            val end = text.indexOf("\"\"\"", index + 3)
            if (end >= 0) end + 3 else text.length
        }
        text[index] == '"' || text[index] == '\'' -> {
            val quote = text[index]
            var i = index + 1
            while (i < text.length && text[i] != quote) {
                i += if (text[i] == '\\' && i + 1 < text.length) 2 else 1
            }
            if (i < text.length) i + 1 else text.length
        }
        else -> index
    }

    private fun balanced(text: String, openIndex: Int, open: Char, close: Char): Int {
        var depth = 0
        var i = openIndex
        while (i < text.length) {
            val next = advanceLiteral(text, i)
            if (next != i) {
                i = next
                continue
            }
            when (text[i]) {
                open -> depth++
                close -> if (--depth == 0) return i
            }
            i++
        }
        return text.lastIndex
    }

    private fun splitArgs(argText: String): List<String> {
        val result = ArrayList<String>()
        val current = StringBuilder()
        var depth = 0
        var i = 0
        while (i < argText.length) {
            val next = advanceLiteral(argText, i)
            if (next != i) {
                current.append(argText, i, next)
                i = next
                continue
            }
            val ch = argText[i]
            when {
                ch == '(' || ch == '[' || ch == '{' -> {
                    depth++
                    current.append(ch)
                }
                ch == ')' || ch == ']' || ch == '}' -> {
                    depth--
                    current.append(ch)
                }
                ch == ',' && depth == 0 -> {
                    result += current.toString().trim()
                    current.clear()
                }
                else -> current.append(ch)
            }
            i++
        }
        val tail = current.toString().trim()
        if (tail.isNotEmpty()) result += tail
        return result.filter { it.isNotEmpty() }
    }

    /** Strips line and block comments while keeping string and char literals intact. */
    private fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            i = when {
                source.startsWith("//", i) -> skipLineComment(source, i, out)
                source.startsWith("/*", i) -> skipBlockComment(source, i, out)
                source.startsWith("\"\"\"", i) || source[i] == '"' || source[i] == '\'' -> {
                    val next = advanceLiteral(source, i)
                    out.append(source, i, next)
                    next
                }
                else -> {
                    out.append(source[i])
                    i + 1
                }
            }
        }
        return out.toString()
    }

    private fun skipLineComment(source: String, start: Int, out: StringBuilder): Int {
        var i = start
        while (i < source.length && source[i] != '\n') {
            out.append(' ')
            i++
        }
        return i
    }

    private fun skipBlockComment(source: String, start: Int, out: StringBuilder): Int {
        var depth = 1
        out.append("  ")
        var i = start + 2
        while (i < source.length && depth > 0) {
            when {
                source.startsWith("/*", i) -> {
                    depth++
                    out.append("  ")
                    i += 2
                }
                source.startsWith("*/", i) -> {
                    depth--
                    out.append("  ")
                    i += 2
                }
                else -> {
                    out.append(if (source[i] == '\n') '\n' else ' ')
                    i++
                }
            }
        }
        return i
    }
}
