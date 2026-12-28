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

import me.ahoo.wow.architecture.SourceLexer.balanced
import me.ahoo.wow.architecture.SourceLexer.blankCommentsAndStringsPreserveLines
import me.ahoo.wow.architecture.SourceLexer.lineNumber
import me.ahoo.wow.architecture.SourceLexer.restoreQuotes
import me.ahoo.wow.architecture.SourceLexer.skipWhitespace
import me.ahoo.wow.architecture.SourceLexer.stripCommentsPreserveLines
import java.io.File

/**
 * Guards Article 7 (`documentation/designs/principles.md`, line 93): every failure must land in a reply, failure
 * ledger, health check, or metric — logging alone does not count, and neither does the failure of an undo step.
 *
 * Scans every `catch (...) { ... }` block across published main Kotlin sources ([PROJECTS]) using file-discovered
 * logger names (`KotlinLogging.logger`, `LoggerFactory.getLogger`, `System.getLogger`, plus standard `logger`/`log`/
 * `LOG`/`LOGGER`), and follows each way through the block ([CatchBodyJudge]). Flagged are:
 *
 * - a catch that does nothing, or nothing but log (through `if`/`else`, `when`, local `val`s, throttled dedup guards),
 *   whatever it caught;
 * - one that logs and answers a neutral fallback (`null`, `false`, `true`, `Unit`, `emptyList()`, `Observation.NONE`,
 *   a bare `return`/`break`/`continue`, ...), and a branch that does so before a later `throw`;
 * - one that answers a neutral fallback without a log when it caught a broad type ([isBroad]): an outage arrives as one.
 *
 * Letting a fatal error or a cancellation through (`Fatals.isFatal`, `rethrowIfFatal`, `ensureActive()`, `is
 * CancellationException`, ...) excuses none of these: it says nothing of the failures that remain. Each flagged catch
 * is listed in [ALLOWED_CATCHES], with where the failure is recorded instead ([RecordedIn]), or in [TRACKED_DEFECTS]
 * with its GitHub issue.
 *
 * Outside the rule, and not flagged:
 *
 * - A **narrow parse or format catch without a log** (`NumberFormatException`, `DateTimeParseException`,
 *   `IllegalArgumentException`, `JacksonException`, a lookup's `ClassNotFoundException`, ...) that answers `null` or
 *   `false` to its caller: that is a parser's "no", not a lost failure. One that logs, or whose body is empty, is
 *   flagged all the same.
 * - A **conditional rethrow on a narrow condition of the exception itself** without a log, such as
 *   `if (!e.isDuplicateKey()) throw e`: it takes one expected answer out of a store's failures and rethrows the rest.
 *   Type tests on broad outage types (`is StorageUnavailableException`) do not qualify as narrow filters.
 * - What a called function does: a non-final call that is handed the caught exception (or matches a recording verb) or
 *   a non-boolean state assignment counts as recording, even when a helper only logs; a boolean log-once flag
 *   (`unwatched = true`) or unrelated cache cleanup (`seenPeers.remove(peer)`) does not.
 * - `runCatching`/`onFailure`: in `core/runtime` [SwallowerRules] guards them; principle line 93 names `catch`.
 */
object LogOnlyCatchRules {
    /** Where the failure of an allowlisted catch is recorded or surfaced instead of the log alone. */
    enum class RecordedIn {
        /** Surfaced in a caller-facing reply, problem, refusal, or wait timeout. */
        REPLY,

        /** Recorded in the failure ledger or kept parked in the ledger for retry/operator action. */
        LEDGER,

        /** Surfaced in node, subscription, store, or index health/readiness indicators. */
        HEALTH,

        /** Counted by, or visible in, a published metric. */
        METRIC,

        /** Another operation does the same work again, and that operation's failure is recorded. */
        RETRY_OR_FALLBACK,

        /** Release of what its holder bounds by itself, after the outcome it served already stands. */
        CLEANUP_AFTER_OUTCOME,

        /** Expected non-error control signal (e.g., Kafka `WakeupException` or atomic file-move race). */
        EXPECTED_CONTROL_FLOW,
    }

    /** Exact expected count, structured recording channel, and specific symbol/reason where the failure goes. */
    data class AllowedSite(val count: Int, val recordedIn: RecordedIn, val where: String)

    /** Exact expected count and GitHub issue tracking a genuine log-only catch awaiting a production fix. */
    data class TrackedDefect(val count: Int, val issueAndReason: String)

    /** Summary counts returned by [scan] for completeness floor assertions. */
    data class ScanResult(
        val filesScanned: Int,
        val catchesScanned: Int,
        val flaggedCounts: Map<Pair<String, String>, Int>,
    )

    /** Published main modules and platform services (excluding test-only libraries). */
    val PROJECTS: List<WowProject> =
        (ArchitectureRules.MODULES - ArchitectureRules.TEST_MODULES.toSet()) + ArchitectureRules.PLATFORM_SERVERS

    private const val CLICKHOUSE_MAIN = "backends/clickhouse/src/main/kotlin/me/ahoo/wow/clickhouse"
    private const val ES_MAIN = "backends/elasticsearch/src/main/kotlin/me/ahoo/wow/elasticsearch"
    private const val KAFKA_MAIN = "backends/kafka/src/main/kotlin/me/ahoo/wow/kafka"
    private const val MONGO_MAIN = "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo"
    private const val PG_MAIN = "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres"
    private const val GRADLE_MAIN = "compiler/gradle-plugin/src/main/kotlin/me/ahoo/wow/gradle"
    private const val TOOLS_MAIN = "compiler/manifest-tools/src/main/kotlin/me/ahoo/wow/manifest/tools"
    private const val KERNEL_MAIN = "core/kernel/src/main/kotlin/me/ahoo/wow/kernel"
    private const val RUNTIME_MAIN = "core/runtime/src/main/kotlin/me/ahoo/wow/runtime"
    private const val SPI_MAIN = "core/spi/src/main/kotlin/me/ahoo/wow/spi"
    private const val CLIENT_MAIN = "edge/client/src/main/kotlin/me/ahoo/wow/client"
    private const val HTTP_MAIN = "edge/http/src/main/kotlin/me/ahoo/wow/http"
    private const val GATEWAY_MAIN = "extensions/gateway-affinity/src/main/kotlin/me/ahoo/wow/gateway/affinity"
    private const val SPRING_CLOUD_MAIN = "extensions/spring-cloud/src/main/kotlin/me/ahoo/wow/spring/cloud"
    private const val HOST_MAIN = "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot"
    private const val CATALOG_CLIENT_MAIN =
        "platform/analytics/catalog/client/src/main/kotlin/me/ahoo/wow/analytics/catalog/client"
    private const val CATALOG_DOMAIN_MAIN =
        "platform/analytics/catalog/domain/src/main/kotlin/me/ahoo/wow/analytics/catalog/domain"
    private const val CATALOG_SERVER_MAIN =
        "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server"
    private const val QUERY_MAIN = "query/query/src/main/kotlin/me/ahoo/wow/query"

    /** Flagged catch sites whose failure is recorded elsewhere, each with the symbol that records it. */
    val ALLOWED_CATCHES: Map<Pair<String, String>, AllowedSite> = mapOf(
        // Backends: release of server resources the server bounds itself, once the caller has its answer.
        ("$CLICKHOUSE_MAIN/query/ClickHouseExecutor.kt" to "kill") to
            AllowedSite(1, RecordedIn.CLEANUP_AFTER_OUTCOME, "rows() already threw the timeout/cancellation to its caller"),
        ("$MONGO_MAIN/query/MongoSnapshotQueryBackend.kt" to "closeCursor") to
            AllowedSite(1, RecordedIn.CLEANUP_AFTER_OUTCOME, "rows() answered or threw; the server reaps an idle cursor"),
        ("$MONGO_MAIN/query/MongoSnapshotQueryBackend.kt" to "closeInBackground") to
            AllowedSite(1, RecordedIn.CLEANUP_AFTER_OUTCOME, "rows() already threw the interrupted read; the server reaps it"),
        ("$PG_MAIN/PostgresFailures.kt" to "cancelQueryInBackground") to
            AllowedSite(1, RecordedIn.CLEANUP_AFTER_OUTCOME, "inReadTransaction rethrows the SQLException it cancels for"),

        // Backends: the operation the catch stands in for answers its caller, or shows in health or a metric.
        ("$CLICKHOUSE_MAIN/sink/ClickHouseCatalogWriter.kt" to "probeFreshness") to
            AllowedSite(1, RecordedIn.HEALTH, "insertIfNeeded inserts instead; its failure sets ClickHouseCatalogWriter.issue"),
        ("$CLICKHOUSE_MAIN/sink/ClickHouseCatalogWriter.kt" to "catalogSnapshotOrNull") to
            AllowedSite(1, RecordedIn.HEALTH, "recordFailure sets ClickHouseCatalogWriter.issue with or without the snapshot"),
        ("$CLICKHOUSE_MAIN/sink/ClickHouseSinkStartupCheck.kt" to "isRemovedOrUncertain") to
            AllowedSite(1, RecordedIn.REPLY, "asked only once inspect() refuses the start; Result.Refused names the rest"),
        ("$ES_MAIN/query/ElasticsearchPointInTime.kt" to "renew") to
            AllowedSite(1, RecordedIn.RETRY_OR_FALLBACK, "a lost PIT fails the session's next page search, and so the query"),
        ("$ES_MAIN/query/ElasticsearchRewrites.kt" to "beat") to
            AllowedSite(1, RecordedIn.RETRY_OR_FALLBACK, "throws past staleClaimTimeout; the owed RewriteDebt answers behind"),
        ("$ES_MAIN/query/ElasticsearchRewrites.kt" to "isRunning") to
            AllowedSite(
                1,
                RecordedIn.REPLY,
                "only picks warn vs info log in adopt(); RewriteDebt stays owed so queries report rebuilding",
            ),
        ("$KAFKA_MAIN/KafkaPartitionedSource.kt" to "closeMetadata") to
            AllowedSite(1, RecordedIn.EXPECTED_CONTROL_FLOW, "restores thread interrupt flag in finally after closing metadata consumer"),
        ("$KAFKA_MAIN/KafkaTopicAdmin.kt" to "answeredBy") to
            AllowedSite(1, RecordedIn.METRIC, "a partition BoundedOffsets lacks is unread in NodeSampler.topicHeads"),
        ("$KAFKA_MAIN/SharedTopicConsumer.kt" to "run") to
            AllowedSite(1, RecordedIn.EXPECTED_CONTROL_FLOW, "KafkaConsumer.wakeup() signal for membership rebalance"),
        ("$MONGO_MAIN/log/MongoLogGroupAppender.kt" to "landedOf") to
            AllowedSite(1, RecordedIn.REPLY, "reads each member alone; one that fails answers AppendOutcome.Unknown"),
        ("$MONGO_MAIN/log/MongoLogPlaceholders.kt" to "heldOf") to
            AllowedSite(1, RecordedIn.METRIC, "closeIn leaves the gap; the tail waits at it and wow.subscription.lag grows"),
        ("$MONGO_MAIN/log/MongoLogPlaceholders.kt" to "elsewhere") to
            AllowedSite(1, RecordedIn.METRIC, "tries the next log; with none the tail waits and wow.subscription.lag grows"),
        ("$MONGO_MAIN/query/MongoIndexBuild.kt" to "watch") to
            AllowedSite(1, RecordedIn.HEALTH, "poll timeout; run() reads the build's answer, kept in QueryIndexReport health"),
        ("$MONGO_MAIN/query/MongoIndexBuild.kt" to "listed") to
            AllowedSite(1, RecordedIn.HEALTH, "watch looks again; run() reads the build's answer, kept in QueryIndexReport"),
        ("$MONGO_MAIN/query/MongoIndexBuild.kt" to "look") to
            AllowedSite(1, RecordedIn.HEALTH, "returns null while watch retries; run() records the build outcome in QueryIndexReport"),
        ("$MONGO_MAIN/query/MongoQueryIndexManagement.kt" to "dropUnplanned") to
            AllowedSite(2, RecordedIn.HEALTH, "lock timeout; unplanned index stays in queryIndexes health and retries"),
        ("$PG_MAIN/PostgresLogGroupAppender.kt" to "isLogUniqueKeyViolation") to
            AllowedSite(1, RecordedIn.REPLY, "not definite then: the append's own PSQLException is thrown to its callers"),
        ("$PG_MAIN/PostgresTypeRefusals.kt" to "missingTableOrRefusal") to
            AllowedSite(1, RecordedIn.REPLY, "no refusal of its own: the append's own failure is answered as it was"),
        ("$PG_MAIN/PostgresTypeRefusals.kt" to "lackingPrivileges") to
            AllowedSite(1, RecordedIn.REPLY, "no refusal of its own: the append's own failure is answered as it was"),

        // Build tooling: the task's own failure is its answer.
        ("$GRADLE_MAIN/HelmService.kt" to "drain") to
            AllowedSite(1, RecordedIn.CLEANUP_AFTER_OUTCOME, "versionOf throws a GradleException for a probe without answer"),
        ("$GRADLE_MAIN/HelmService.kt" to "closeQuietly") to
            AllowedSite(1, RecordedIn.CLEANUP_AFTER_OUTCOME, "versionOf has read the version or thrown its GradleException"),
        ("$GRADLE_MAIN/HelmService.kt" to "fetch") to
            AllowedSite(1, RecordedIn.EXPECTED_CONTROL_FLOW, "FileAlreadyExistsException on concurrent atomic move"),
        ("$TOOLS_MAIN/schema/UnappliedOverrides.kt" to "describePropertiesOrNull") to
            AllowedSite(1, RecordedIn.REPLY, "requireNoneInvalid still tells the build of the explicit key as unused"),

        // Core SPI and kernel: caller reply, or the command run again alone.
        ("$SPI_MAIN/call/DecidingCommand.kt" to "treeOrNull") to
            AllowedSite(1, RecordedIn.REPLY, "changed(UNWRITABLE_DETAIL) refuses the call, saying the body is unwritable"),
        ("$SPI_MAIN/json/CommandTexts.kt" to "json") to
            AllowedSite(1, RecordedIn.REPLY, "describe answers the class's full name, which marks a body it cannot write"),
        ("$SPI_MAIN/transport/EnvelopeCodec.kt" to "isEnvelope") to
            AllowedSite(1, RecordedIn.HEALTH, "TopicEntries throws ForeignTopicRecordException, a read outage of the partition"),
        ("$KERNEL_MAIN/Appends.kt" to "settleConflict") to
            AllowedSite(1, RecordedIn.REPLY, "returns null so caller receives CommandOutcome.Unknown"),
        ("$KERNEL_MAIN/KernelBatch.kt" to "duplicateOf") to
            AllowedSite(1, RecordedIn.REPLY, "returns null so BatchMember.failedWith answers BatchOutcome.Failed with command failure"),
        ("$KERNEL_MAIN/KernelBatch.kt" to "loadedFirst") to
            AllowedSite(1, RecordedIn.RETRY_OR_FALLBACK, "Kernel.execute loads for the command alone and answers its caller"),
        ("$KERNEL_MAIN/KernelBatch.kt" to "isBatchAdmissible") to
            AllowedSite(1, RecordedIn.RETRY_OR_FALLBACK, "Kernel.execute admits the command alone and answers its caller"),
        ("$KERNEL_MAIN/NegativeScales.kt" to "isIn") to
            AllowedSite(1, RecordedIn.REPLY, "scale pre-check; actual JSON write reports failure to caller"),
        ("$KERNEL_MAIN/schedule/UnreadableScheduleRuleException.kt" to "fails") to
            AllowedSite(1, RecordedIn.LEDGER, "of() names the part in the exception that parks the entry or the timer"),

        // Core runtime: caller reply/timeout, failure ledger, health, metric, or the state rebuilt from the log.
        ("$RUNTIME_MAIN/Executor.kt" to "expectView") to
            AllowedSite(1, RecordedIn.RETRY_OR_FALLBACK, "SharedStates.rebuild replays it (StateRebuilt); a failure parks"),
        ("$RUNTIME_MAIN/Executor.kt" to "recordView") to
            AllowedSite(1, RecordedIn.RETRY_OR_FALLBACK, "SharedStates.rebuild replays it (StateRebuilt); a failure parks"),
        ("$RUNTIME_MAIN/access/AccessWalkClaims.kt" to "bumpForeign") to
            AllowedSite(
                1,
                RecordedIn.HEALTH,
                "throwOnFailure=true on re-entry; on startup AccessWalking.start runs claims.refresh() in " +
                    "reportRound (loops health)",
            ),
        ("$RUNTIME_MAIN/access/PacedWalk.kt" to "paced") to
            AllowedSite(1, RecordedIn.RETRY_OR_FALLBACK, "backs off via WalkPace.press and retries work() until it succeeds, throws, or lease ends"),
        ("$RUNTIME_MAIN/cluster/LeaseRenewals.kt" to "inTime") to
            AllowedSite(1, RecordedIn.HEALTH, "watchdog beside renewal; renewal round drops leases and reports LoopReport"),
        ("$RUNTIME_MAIN/cluster/PeerRoutes.kt" to "greet") to
            AllowedSite(
                1,
                RecordedIn.RETRY_OR_FALLBACK,
                "only pre-warms ClusterChannel.connect; CommandRouter connects and reports failures on the actual " +
                    "forward",
            ),
        ("$RUNTIME_MAIN/cluster/RouteLookup.kt" to "ownerOf") to
            AllowedSite(1, RecordedIn.METRIC, "observed as ObservedEvent.RouteLookedUp.Outcome.FAILED; the command runs here"),
        ("$RUNTIME_MAIN/command/IntakeReceipts.kt" to "described") to
            AllowedSite(1, RecordedIn.LEDGER, "sendReceipt throws either way: a paused partition or a parked receipt"),
        ("$RUNTIME_MAIN/health/NodeFatals.kt" to "quietly") to
            AllowedSite(1, RecordedIn.HEALTH, "best-effort dispatch after primary fatal is recorded on NodeFatals"),
        ("$RUNTIME_MAIN/ledger/LedgerPublisher.kt" to "trySend") to
            AllowedSite(1, RecordedIn.LEDGER, "returns false so entry stays in ledger and next scan retries and records undelivered failures"),
        ("$RUNTIME_MAIN/ledger/MaintenanceSkips.kt" to "retry") to
            AllowedSite(1, RecordedIn.LEDGER, "answers RetryOutcome.PARKED; the entry it retried stays in the ledger"),
        ("$RUNTIME_MAIN/node/DerivingPark.kt" to "asked") to
            AllowedSite(1, RecordedIn.RETRY_OR_FALLBACK, "its last ask() throws, which pauses the receipt's partition"),
        ("$RUNTIME_MAIN/node/DerivingPark.kt" to "notifyOwner") to
            AllowedSite(1, RecordedIn.LEDGER, "entry is already parked in failure ledger and picked up by owner's next parked scan"),
        ("$RUNTIME_MAIN/node/NodeMemberships.kt" to "memberAddress") to
            AllowedSite(1, RecordedIn.REPLY, "keeps last snapshot; forwarding fails caller if peer unreachable"),
        ("$RUNTIME_MAIN/snapshot/SnapshotLoads.kt" to "writeBatch") to
            AllowedSite(1, RecordedIn.RETRY_OR_FALLBACK, "alone() loads each ref separately and completes or fails each load's Deferred"),
        ("$RUNTIME_MAIN/snapshot/SnapshotMaintenance.kt" to "bumpForeign") to
            AllowedSite(
                1,
                RecordedIn.RETRY_OR_FALLBACK,
                "throwOnFailure=true on re-entry; on startup prepare() reads the tables again, and " +
                    "SnapshotTableMarks.after marks a foreign table at this node's first epoch-0 save, whose " +
                    "failure fails the save",
            ),
        ("$RUNTIME_MAIN/snapshot/SnapshotRefreshes.kt" to "refreshed") to
            AllowedSite(1, RecordedIn.REPLY, "UnreplayableHistoryException is aggregate data surfaced on command/read"),
        ("$RUNTIME_MAIN/source/TopicIncarnations.kt" to "unadoptedAtStart") to
            AllowedSite(1, RecordedIn.RETRY_OR_FALLBACK, "requireAdopted asks before the join; TopicsHealth has joinFailures"),
        ("$RUNTIME_MAIN/state/SharedStateReader.kt" to "baseOf") to
            AllowedSite(2, RecordedIn.RETRY_OR_FALLBACK, "SharedStates.rebuild replays it (StateRebuilt); a failure parks"),
        ("$RUNTIME_MAIN/subscription/LaneRuns.kt" to "decoded") to
            AllowedSite(1, RecordedIn.LEDGER, "LaneOps.handleAlone decodes the entry again; its failure parks it"),
        ("$RUNTIME_MAIN/subscription/ParkedRetries.kt" to "run") to
            AllowedSite(2, RecordedIn.LEDGER, "abandoned/failed retry leaves entry parked in ledger and sub health"),
        ("$RUNTIME_MAIN/subscription/WaitHops.kt" to "signal") to
            AllowedSite(1, RecordedIn.REPLY, "wait signal push failure; waiter receives WAIT_TIMEOUT/unknown reply"),
        ("$RUNTIME_MAIN/subscription/WaitHops.kt" to "held") to
            AllowedSite(1, RecordedIn.LEDGER, "held-behind-park notification; entry remains held behind parked ledger"),
        ("$RUNTIME_MAIN/subscription/WaitHops.kt" to "parked") to
            AllowedSite(1, RecordedIn.LEDGER, "parked push to intake; entry is already persisted in failure ledger"),
        ("$RUNTIME_MAIN/subscription/WorkerParkCoordinator.kt" to "replayIfGone") to
            AllowedSite(1, RecordedIn.HEALTH, "due again next ParkedScan, whose own ledger read reports the scan's LoopReport"),
        ("$RUNTIME_MAIN/subscription/WorkerStarts.kt" to "standingIn") to
            AllowedSite(1, RecordedIn.HEALTH, "returns emptyMap; partition start retries and reports in sub health"),
        ("$RUNTIME_MAIN/timer/OverdueTimers.kt" to "expired") to
            AllowedSite(1, RecordedIn.METRIC, "the timer stays counted as overdue; its send meets the rule and parks it"),
        ("$RUNTIME_MAIN/wait/AcceptedCommands.kt" to "tryWriteOnce") to
            AllowedSite(1, RecordedIn.HEALTH, "recordLost counts waitingForLedger/overflow, which degrade NodeHealth"),
        ("$RUNTIME_MAIN/wait/InheritedWaits.kt" to "signalAll") to
            AllowedSite(1, RecordedIn.REPLY, "wait signal batch failure; waiter receives WAIT_TIMEOUT/unknown reply"),
        ("$RUNTIME_MAIN/wait/InheritedWaits.kt" to "signal") to
            AllowedSite(1, RecordedIn.REPLY, "wait signal push failure; waiter receives WAIT_TIMEOUT/unknown reply"),

        // Edge, extensions, host, query & platform: caller reply, health, or fail-closed refusal.
        ("$CLIENT_MAIN/Problems.kt" to "extensionsOf") to
            AllowedSite(1, RecordedIn.REPLY, "skips bad extension while returning primary WowProblem to caller"),
        ("$HTTP_MAIN/internal/HttpSignalSender.kt" to "resolveOrigin") to
            AllowedSite(1, RecordedIn.REPLY, "origin lookup failure drops signal; waiter receives WAIT_TIMEOUT reply"),
        ("$HTTP_MAIN/internal/InternalRoutes.kt" to "decode") to
            AllowedSite(2, RecordedIn.REPLY, "returns null so internal route answers HTTP 400 malformed"),
        ("$HTTP_MAIN/internal/NodeOriginResolver.kt" to "tryDirect") to
            AllowedSite(1, RecordedIn.REPLY, "falls back to seeds; unresolvable origin yields waiter WAIT_TIMEOUT"),
        ("$HTTP_MAIN/internal/NodeOriginResolver.kt" to "discoverSeeds") to
            AllowedSite(1, RecordedIn.REPLY, "unresolvable peer drops signal; waiter receives WAIT_TIMEOUT reply"),
        ("$HTTP_MAIN/internal/NodeOriginResolver.kt" to "fetchMembers") to
            AllowedSite(1, RecordedIn.REPLY, "tries next seed; unresolvable peer yields waiter WAIT_TIMEOUT reply"),
        ("$HTTP_MAIN/ops/OpsAggregateAccess.kt" to "readOrNull") to
            AllowedSite(1, RecordedIn.REPLY, "allows() answers false and the operator is refused; outageOf rethrows outages"),
        ("$HTTP_MAIN/ops/OpsAggregateAccess.kt" to "declaredOf") to
            AllowedSite(1, RecordedIn.REPLY, "fail-closed decode omits mismatched field so access holds neither way"),
        ("$GATEWAY_MAIN/WowPartitionAffinityLoadBalancer.kt" to "putAttempt") to
            AllowedSite(1, RecordedIn.EXPECTED_CONTROL_FLOW, "a caller's read-only map takes no hint; choose() still answers"),
        ("$GATEWAY_MAIN/WowPartitionAffinityLoadBalancer.kt" to "removeAttempt") to
            AllowedSite(1, RecordedIn.EXPECTED_CONTROL_FLOW, "a caller's read-only map holds no hint; choose() still answers"),
        ("$SPRING_CLOUD_MAIN/LoadBalancedEndpoints.kt" to "choose") to
            AllowedSite(1, RecordedIn.REPLY, "resolve answers null, so the caller receives wow.peer.unavailable"),
        ("$HOST_MAIN/http/PeerDiscoveries.kt" to "namespaceOf") to
            AllowedSite(1, RecordedIn.REPLY, "advisory K8s namespace read; DNS failure surfaces on peer call reply"),
        ("$HOST_MAIN/http/PeerDiscoveries.kt" to "lines") to
            AllowedSite(1, RecordedIn.REPLY, "advisory resolv.conf read; DNS failure surfaces on peer call reply"),
        ("$HOST_MAIN/node/ShutdownTimeoutEnvironmentPostProcessor.kt" to "postProcessEnvironment") to
            AllowedSite(1, RecordedIn.REPLY, "defers WowConfigurationException to WowConfigurationFailureAnalyzer"),
        ("$HOST_MAIN/transport/SinkStartupCheck.kt" to "refusalOf") to
            AllowedSite(
                1,
                RecordedIn.HEALTH,
                "SinkPreparationLifecycle resolves and prepares each target again, surfacing failures in sinks health",
            ),
        ("$CATALOG_CLIENT_MAIN/DatasetCatalogSubscriber.kt" to "stop") to
            AllowedSite(
                1,
                RecordedIn.CLEANUP_AFTER_OUTCOME,
                "stop() cancelled the poll loop; closes the local catalog feed client during shutdown",
            ),
        ("$CATALOG_DOMAIN_MAIN/dataset/DatasetPins.kt" to "createdAgain") to
            AllowedSite(1, RecordedIn.REPLY, "returns false so dataset is marked NEEDS_REVISION with problems"),
        ("$CATALOG_SERVER_MAIN/CatalogInserterWatcher.kt" to "releaseOnStop") to
            AllowedSite(
                1,
                RecordedIn.CLEANUP_AFTER_OUTCOME,
                "stop() cancelled the loop; INSERTERS_LEASE_GROUP lease expires on watchLeaseTtl",
            ),
        ("$CATALOG_SERVER_MAIN/CatalogWatcher.kt" to "releaseOnStop") to
            AllowedSite(
                1,
                RecordedIn.CLEANUP_AFTER_OUTCOME,
                "stop() cancelled the loop; WATCH_LEASE_GROUP lease expires on watchLeaseTtl",
            ),
        ("$CATALOG_SERVER_MAIN/CatalogWatcher.kt" to "start") to
            AllowedSite(
                1,
                RecordedIn.HEALTH,
                "look() marks every configured database failing in HealthSnapshot before throwing; " +
                    "with none configured there is nothing to watch",
            ),
        ("$CATALOG_SERVER_MAIN/DatasetPublicationWatcher.kt" to "withhold") to
            AllowedSite(1, RecordedIn.HEALTH, "caller records dataset in refused map surfaced by publications health"),
        ("$QUERY_MAIN/QueryGateway.kt" to "unlessUnavailable") to
            AllowedSite(3, RecordedIn.REPLY, "describes without the stored schema; a query of the model answers the 503"),
        ("$QUERY_MAIN/cache/QueryCountCache.kt" to "validator") to
            AllowedSite(1, RecordedIn.RETRY_OR_FALLBACK, "count() runs the authoritative count, which fails its caller"),
        ("$QUERY_MAIN/mask/PayloadMasks.kt" to "compiles") to
            AllowedSite(1, RecordedIn.REPLY, "fail-closed masking answers scheduled command payload as null"),
        ("$QUERY_MAIN/schema/QueryModelSchemaProvider.kt" to "awaitShared") to
            AllowedSite(1, RecordedIn.RETRY_OR_FALLBACK, "shared() runs load() itself, whose failure answers the query"),
    )

    /**
     * Genuine silent log-only catches tracked by open 10.0.0 issues (`violates-principles`) so they cannot regress and
     * must be removed here as each issue is fixed.
     */
    val TRACKED_DEFECTS: Map<Pair<String, String>, TrackedDefect> = mapOf(
        // #10347: topic subscription round failures.
        ("$RUNTIME_MAIN/source/TopicSubscriptions.kt" to "tellEarlier") to
            TrackedDefect(1, "tracked by #10347: topic subscription loops do not yet report round failures to health"),

        // L95/Part 1: stale snapshot detection and restore audit.
        ("$KERNEL_MAIN/KernelSnapshots.kt" to "fitting") to
            TrackedDefect(2, "tracked by #11565: an undecodable snapshot is replayed past, not reported nor rewritten (line 95)"),
        ("$RUNTIME_MAIN/node/RestoredLogs.kt" to "checkSnapshot") to
            TrackedDefect(1, "tracked by #11565: returns null on StorageUnavailableException without health/metric"),
        ("$RUNTIME_MAIN/node/RestoredLogs.kt" to "recordedGeneration") to
            TrackedDefect(1, "tracked by #11565: unread, SnapshotsAheadException may name too low a generation to raise"),

        // Backends: server version probes, durability checks, sharding, tail sealing, and lease cleanup.
        ("$CLICKHOUSE_MAIN/ClickHouseServerVersion.kt" to "check") to
            TrackedDefect(1, "tracked by #11565: one-time version probe; a failed probe is only in the DEBUG log"),
        ("$ES_MAIN/ElasticsearchServerVersion.kt" to "check") to
            TrackedDefect(2, "tracked by #11565: one-time version probe; a failed probe is only in the DEBUG log"),
        ("$KAFKA_MAIN/KafkaDurability.kt" to "runQuietly") to
            TrackedDefect(2, "tracked by #11565: returns emptyList() on durability check error; failure only in log"),
        ("$KAFKA_MAIN/KafkaServerVersion.kt" to "check") to
            TrackedDefect(2, "tracked by #11565: one-time version probe; a failed probe is only in the DEBUG log"),
        ("$KAFKA_MAIN/KafkaTopicAdmin.kt" to "brokerVersion") to
            TrackedDefect(1, "tracked by #11565: falls back to the broker config, whose failure KafkaServerVersion only logs"),
        ("$MONGO_MAIN/MongoServerVersion.kt" to "check") to
            TrackedDefect(1, "tracked by #11565: one-time version probe; a failed probe is only in the DEBUG log"),
        ("$MONGO_MAIN/MongoSharding.kt" to "tryCommand") to
            TrackedDefect(1, "tracked by #11565: a refused split or moveChunk is only in the DEBUG log"),
        ("$MONGO_MAIN/log/MongoTailReads.kt" to "finishSeal") to
            TrackedDefect(1, "tracked by #11565: a seal that fails every grace only warns; no tail waits at the block"),
        ("$MONGO_MAIN/subscription/MongoLeaseStore.kt" to "deleteExpired") to
            TrackedDefect(1, "tracked by #11565: expired members that cannot be deleted pile up, only in the DEBUG log"),
        ("$PG_MAIN/PostgresLogCatalog.kt" to "highestEntry") to
            TrackedDefect(1, "tracked by #11565: a log table denied to the start's check of surviving entries only warns"),
        ("$PG_MAIN/PostgresServerVersion.kt" to "check") to
            TrackedDefect(1, "tracked by #11565: one-time version probe; a failed probe is only in the DEBUG log"),
        ("$PG_MAIN/subscription/PostgresLeaseStore.kt" to "deleteExpired") to
            TrackedDefect(1, "tracked by #11565: expired members that cannot be deleted pile up, only in the DEBUG log"),

        // Runtime: startup checks, topic record decoding, and undo/hand-off/stop steps (plus host WowLifecycles.stop).
        ("$RUNTIME_MAIN/cluster/LeaseRenewals.kt" to "report") to
            TrackedDefect(1, "tracked by #11565: renewal round callback hook failure only logs"),
        ("$RUNTIME_MAIN/cluster/PartitionRuns.kt" to "runLogged") to
            TrackedDefect(1, "tracked by #11565: a failed hand-off, undo or stop step of a partition only logs"),
        ("$RUNTIME_MAIN/cluster/PartitionRuns.kt" to "runPast") to
            TrackedDefect(1, "tracked by #11565: a hand-off, undo or stop step ended by its own cancellation only logs"),
        ("$RUNTIME_MAIN/node/CommandTopics.kt" to "ledgerTopicReady") to
            TrackedDefect(1, "tracked by #11565: returns false on unready ledger topic without health/metric"),
        ("$RUNTIME_MAIN/node/FixedTenants.kt" to "probe") to
            TrackedDefect(1, "tracked by #11565: with allow-other-tenants, a store that does not answer only warns"),
        ("$RUNTIME_MAIN/node/UnmodelledLogTypes.kt" to "readRecordedTypes") to
            TrackedDefect(3, "tracked by #11565: returns null on store check failure without health/metric"),
        ("$RUNTIME_MAIN/source/TopicEntries.kt" to "decodedOrNull") to
            TrackedDefect(1, "tracked by #11565: a start-at-instant search passes over undecodable records unseen"),
        ("$RUNTIME_MAIN/subscription/PartitionRestarts.kt" to "haltBeforeRestart") to
            TrackedDefect(1, "tracked by #11565: the failed checkpoint save only logs; health names the later restart"),
        ("$RUNTIME_MAIN/timer/TimerRunner.kt" to "stop") to
            TrackedDefect(1, "tracked by #11565: a timer partition's stop ended by its own cancellation only logs"),
        ("$HOST_MAIN/node/WowLifecycles.kt" to "stop") to
            TrackedDefect(1, "tracked by #11565: node stop failure in async callback only logs"),

        // Query & Platform: peer discovery, analytics catalog, and query observation.
        ("$SPRING_CLOUD_MAIN/SpringCloudPeerDiscovery.kt" to "instancesOf") to
            TrackedDefect(1, "tracked by #11565: a failed registry read keeps the last targets, stale, and only logs"),
        ("$CATALOG_SERVER_MAIN/DatasetReferenceActions.kt" to "manifestOf") to
            TrackedDefect(1, "tracked by #11565: a peer's unread Manifest lists no actions, as if it offered none"),
        ("$CATALOG_SERVER_MAIN/DatasetUpgradeRecompiler.kt" to "attempt") to
            TrackedDefect(1, "tracked by #11565: returns null on post-start recompile error without health/metric"),
        ("$CATALOG_SERVER_MAIN/DatasetUpgradeRecompiler.kt" to "published") to
            TrackedDefect(1, "tracked by #11565: returns emptySet() on QueryNotServedException without health/metric"),
        ("$CATALOG_SERVER_MAIN/QueriedCatalogSources.kt" to "statesOf") to
            TrackedDefect(1, "tracked by #11565: returns emptyFlow() on QueryNotServedException without health/metric"),
        ("$QUERY_MAIN/observe/QueryObserver.kt" to "started") to
            TrackedDefect(1, "tracked by #11565: observer start failure only logs and returns Observation.NONE"),
        ("$QUERY_MAIN/observe/QueryObserver.kt" to "isolated") to
            TrackedDefect(1, "tracked by #11565: observer callback failure (incl. audit/metrics) only logs"),

        // Build tooling: the build is not told what it could not look at.
        ("$TOOLS_MAIN/model/PropertyWriting.kt" to "attempt") to
            TrackedDefect(1, "tracked by #11565: any exception reads as Jackson's refusal; the build does not name it"),
        ("$TOOLS_MAIN/probe/StateRoundTripProbe.kt" to "lostInRoundTrip") to
            TrackedDefect(1, "tracked by #11565: a state whose reading throws is judged as losing nothing, untold"),
    )

    private val FUNCTION = Regex(
        """^\s*(?:(?:private|internal|public|protected|override|suspend|inline|operator|tailrec)\s+)*fun\s+""" +
            """(?:<[^>]*>\s*)?(?:[\w.<>,\s?*]+\.)?(\w+)\s*\(""",
    )
    private val LOGGER_DECL = Regex(
        """\bval\s+(\w+)\s*(?::[^=]+)?=\s*(?:KotlinLogging\.logger|LoggerFactory\.getLogger|System\.getLogger)\b""",
    )
    private val CATCH_KEYWORD = Regex("""\bcatch\s*\(""")
    private val CATCH_PARAMETER = Regex("""(\w+)\s*:\s*(?:\w+\s*\.\s*)*(\w+)\s*,?\s*$""")
    private val ISSUE_REFERENCE = Regex("""#\d+""")
    private val DEFAULT_LOGGER_NAMES = setOf("logger", "log", "LOG", "LOGGER")
    private val BROAD_EXCEPTIONS = setOf(
        "Exception", "RuntimeException", "Throwable", "Error",
        "CancellationException", "ExecutionException", "IOException",
        "ElasticsearchException", "KafkaException", "MongoException", "PSQLException", "SQLException",
    )
    private val BROAD_SUFFIXES = listOf("TimeoutException", "TimeoutCancellationException", "UnavailableException")

    /**
     * Whether an outage may arrive as an exception of [type]: a root type, a store's or a client's own root type, a
     * cancellation that is not the caller's, and every type that says by its name that something timed out or is
     * unavailable (`StorageUnavailableException`, `TransportUnavailableException`, ...).
     */
    fun isBroad(type: String): Boolean = type in BROAD_EXCEPTIONS || BROAD_SUFFIXES.any(type::endsWith)

    /** Validates allowlist hygiene and compares actual log-only catches against [allowed] + [tracked]. */
    fun violations(
        repositoryRoot: File,
        projects: List<WowProject> = PROJECTS,
        allowed: Map<Pair<String, String>, AllowedSite> = ALLOWED_CATCHES,
        tracked: Map<Pair<String, String>, TrackedDefect> = TRACKED_DEFECTS,
    ): List<String> {
        val violations = ArrayList<String>()
        violations += allowlistHygieneViolations(allowed, tracked)
        val expectedCounts = LinkedHashMap<Pair<String, String>, Int>(allowed.size + tracked.size)
        allowed.forEach { (key, site) -> expectedCounts[key] = site.count }
        tracked.forEach { (key, defect) -> expectedCounts[key] = defect.count }

        val actual = scan(repositoryRoot, projects).flaggedCounts
        for ((key, count) in actual) {
            val expected = expectedCounts[key] ?: 0
            if (count != expected) {
                violations += "${key.first} (${key.second}): $count log-only/silent catch(es), expected $expected"
            }
        }
        for ((key, expected) in expectedCounts) {
            if (key !in actual) {
                violations += "${key.first} (${key.second}): 0 log-only/silent catch(es), stale allowlist expects $expected"
            }
        }
        return violations.sorted()
    }

    /** Scans [projects] under [repositoryRoot] and returns counts of files, catches, and flagged log-only sites. */
    fun scan(repositoryRoot: File, projects: List<WowProject> = PROJECTS): ScanResult {
        val sources = kotlinMainSources(repositoryRoot, projects)
        val counts = LinkedHashMap<Pair<String, String>, Int>()
        var totalCatches = 0
        for ((path, raw) in sources) {
            val blanked = blankCommentsAndStringsPreserveLines(raw)
            val code = restoreQuotes(blanked, stripCommentsPreserveLines(raw))
            val loggerPattern = buildLoggerPattern(code)
            val fnByLine = enclosingFunctions(code)
            for (match in CATCH_KEYWORD.findAll(code)) {
                totalCatches++
                if (!isLogOnlyOrSilentCatch(code, match.range.last, loggerPattern)) continue
                val line = lineNumber(code, match.range.first)
                val key = path to fnByLine[line - 1]
                counts[key] = (counts[key] ?: 0) + 1
            }
        }
        return ScanResult(sources.size, totalCatches, counts)
    }

    private fun buildLoggerPattern(code: String): Regex {
        val names = LinkedHashSet(DEFAULT_LOGGER_NAMES)
        LOGGER_DECL.findAll(code).forEach { names += it.groupValues[1] }
        val alternation = names.sorted().joinToString("|") { Regex.escape(it) }
        return Regex("""(?:\bthis\s*\.\s*)?\b(?:$alternation)\s*\.\s*(?:trace|debug|info|warn|error|log)\b""")
    }

    private fun allowlistHygieneViolations(
        allowed: Map<Pair<String, String>, AllowedSite>,
        tracked: Map<Pair<String, String>, TrackedDefect>,
    ): List<String> {
        val issues = ArrayList<String>()
        for (overlap in allowed.keys.intersect(tracked.keys)) {
            issues += "${overlap.first} (${overlap.second}): listed in both ALLOWED_CATCHES and TRACKED_DEFECTS"
        }
        for ((key, site) in allowed) {
            if (site.count <= 0) issues += "${key.first} (${key.second}): allowlist count must be positive"
            if (site.where.isBlank()) {
                issues += "${key.first} (${key.second}): allowlist entry must name where the failure is recorded"
            }
        }
        for ((key, defect) in tracked) {
            if (defect.count <= 0) issues += "${key.first} (${key.second}): tracked defect count must be positive"
            if (!ISSUE_REFERENCE.containsMatchIn(defect.issueAndReason)) {
                issues += "${key.first} (${key.second}): tracked defect entry must reference a GitHub issue (#N)"
            }
        }
        return issues
    }

    /** Whether the `catch` whose parameter opens at [openParen] of [code] is log-only or silent. */
    private fun isLogOnlyOrSilentCatch(code: String, openParen: Int, loggerPattern: Regex): Boolean {
        val closeParen = balanced(code, openParen, '(', ')')
        val openBrace = skipWhitespace(code, closeParen + 1)
        if (openBrace >= code.length || code[openBrace] != '{') return false
        // `catch (@Suppress("...") failure: Exception,)`: the name and the type are what the parameter ends with.
        val (name, type) = CATCH_PARAMETER.find(code.substring(openParen + 1, closeParen))?.destructured ?: return false
        val body = code.substring(openBrace + 1, balanced(code, openBrace, '{', '}'))
        return CatchBodyJudge(loggerPattern, name, isBroad(type)).isLogOnlyOrSilent(body)
    }

    private fun kotlinMainSources(repositoryRoot: File, projects: List<WowProject>): List<Pair<String, String>> =
        projects.flatMap { project ->
            val root = File(File(repositoryRoot, project.dir), "src/main/kotlin")
            if (!root.isDirectory) {
                emptyList()
            } else {
                root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
            }
        }.sortedBy { it.path }.map { file ->
            file.relativeTo(repositoryRoot).invariantSeparatorsPath to file.readText()
        }

    private fun enclosingFunctions(code: String): List<String> {
        var current = "<top>"
        return code.lines().map { line ->
            FUNCTION.find(line)?.let { current = it.groupValues[1] }
            current
        }
    }
}
