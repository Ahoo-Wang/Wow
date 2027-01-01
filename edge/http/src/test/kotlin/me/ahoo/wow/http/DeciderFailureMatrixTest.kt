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

package me.ahoo.wow.http

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.datasets
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.ops.OpsAggregateAccess
import me.ahoo.wow.http.ops.OpsPaths
import me.ahoo.wow.http.ops.parkedRoutes
import me.ahoo.wow.http.ops.scheduleOpsRoutes
import me.ahoo.wow.http.ops.subscriptionRoutes
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.DatasetPolicyDecision
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.client.InProcessCommandClient
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import java.time.Duration as JavaDuration

/**
 * Principle L78 fail-closed matrix across all six entries (commands, reads, streams, datasets, custom routes, ops):
 * - Healthy positive control verifies every entry succeeds before fault injection.
 * - Each decider ([CallerResolver], [CommandAuthorizer], [ReadAuthorizer], [ServiceRouteAuthorizer], [QueryPolicy],
 *   [AccessPolicy], [DatasetPolicyResolver]) fails in turn (throw, timeout, inconclusive where applicable) with
 *   per-decider call counters proving each refusal came from the injected decider.
 *   Non-applicable cells by design:
 *   - [CommandAuthorizer] governs commands, custom routes calling `call.commands`, and operational routes (not reads).
 *   - [ReadAuthorizer] governs reads, streams, datasets, and custom routes calling `call.queries` (not commands/ops).
 *   - [ServiceRouteAuthorizer] governs custom routes and `/wow/ops/subscriptions` (not aggregate commands/reads).
 *   - [Authorization] is a closed two-case type (`Allowed`/`Denied`), so only non-operational [CommandAuthorizer] on
 *     ops produces an inconclusive decision.
 *   - [QueryPolicy] governs query-plane reads, streams, datasets, and `/via-query` (not aggregate commands/ops).
 *   - [DatasetPolicyResolver] governs dataset queries, streams, describe, listing, and custom routes reading datasets
 *     (not aggregate commands/state/snapshot reads/ops). An inconclusive `rowFilter` withholds rows while keeping
 *     dataset metadata (`describe` and listing) available at 200; only `authorized = false` hides metadata.
 * - Post-accept deferral verifies an accepted command whose decider fails at intake is deferred and parked rather than
 *   committed or dropped.
 */
@OptIn(WowSpi::class)
class DeciderFailureMatrixTest {
    private enum class FailureMode { THROW, TIMEOUT, INCONCLUSIVE }

    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    @AfterEach
    fun stopNodes(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    private suspend fun failDecider(mode: FailureMode, label: String): Nothing = when (mode) {
        FailureMode.THROW -> error("$label threw")
        FailureMode.TIMEOUT -> withTimeout(1.milliseconds) {
            delay(500.milliseconds)
            error("unreachable")
        }
        FailureMode.INCONCLUSIVE -> error("unreachable")
    }

    private fun Answer.assertRefused5xx(label: String) {
        status.assert().describedAs("$label status (body=$body)").isBetween(500, 504)
    }

    private fun assertInvoked(counter: AtomicInteger, label: String, block: () -> Unit) {
        val before = counter.get()
        block()
        counter.get().assert().describedAs("$label must invoke decider").isGreaterThan(before)
    }

    @Test
    fun `healthy deciders allow all six entries and record invocations`() {
        val callerCalls = AtomicInteger()
        val cmdCalls = AtomicInteger()
        val readCalls = AtomicInteger()
        val routeCalls = AtomicInteger()
        val queryPolicyCalls = AtomicInteger()
        val accessCalls = AtomicInteger()
        val datasetPolicyCalls = AtomicInteger()

        val rig = buildRig(
            callers = CallerResolver { req ->
                callerCalls.incrementAndGet()
                headerCallers.resolve(req)
            },
            commandAuthorizer = CommandAuthorizer.allOf(
                listOf(
                    CommandAuthorizer { _, _ ->
                        cmdCalls.incrementAndGet()
                        Authorization.Allowed
                    },
                    CommandAuthorizer.operational { _, _ ->
                        cmdCalls.incrementAndGet()
                        Authorization.Allowed
                    },
                ),
            ),
            readAuthorizer = ReadAuthorizer { _, _ ->
                readCalls.incrementAndGet()
                Authorization.Allowed
            },
            routeAuthorizer = ServiceRouteAuthorizer { _, _ ->
                routeCalls.incrementAndGet()
                Authorization.Allowed
            },
            queryPolicies = listOf(QueryPolicy { _, _ -> MatchAllFilter.also { queryPolicyCalls.incrementAndGet() } }),
            accessPolicy = accessPolicy {
                read { _ -> allowAll().also { accessCalls.incrementAndGet() } }
                write { _ -> allowAll().also { accessCalls.incrementAndGet() } }
            },
            datasetPolicyResolvers = listOf(
                DatasetPolicyResolver { _, _, _ ->
                    DatasetPolicyDecision.ALLOW.also { datasetPolicyCalls.incrementAndGet() }
                },
            ),
        )

        assertHealthySixEntries(rig)
        listOf(callerCalls, cmdCalls, readCalls, routeCalls, queryPolicyCalls, accessCalls, datasetPolicyCalls)
            .forEach { it.get().assert().isGreaterThan(0) }
    }

    private fun assertHealthySixEntries(rig: Rig) {
        rig.http.post("/$CONTEXT/cart/c-1/checkout", """{"note":"ok"}""").status.assert().isEqualTo(200)
        rig.http.get("/$CONTEXT/cart/c-1/state").status.assert().isEqualTo(200)
        rig.http.post("/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query", """{"kind":"list","filter":{"op":"match-all"}}""")
            .let {
                it.status.assert().isEqualTo(200)
                it.body!!["list"].size().assert().isEqualTo(1)
            }
        rig.stream("/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query").let {
            it.status.assert().isEqualTo(200)
            it.rows.assert().hasSize(1)
        }
        rig.http.post("/wow/dataset/$CONTEXT/sales/query", """{"kind":"list","filter":{"op":"match-all"}}""").let {
            it.status.assert().isEqualTo(200)
            it.body!!["list"].size().assert().isEqualTo(1)
        }
        rig.stream("/wow/dataset/$CONTEXT/sales/query").let {
            it.status.assert().isEqualTo(200)
            it.rows.assert().hasSize(1)
        }
        rig.http.get("/wow/dataset/$CONTEXT/sales/query").status.assert().isEqualTo(200)
        rig.http.get("/wow/dataset").let {
            it.status.assert().isEqualTo(200)
            it.body!!["datasets"].size().assert().isEqualTo(1)
        }
        rig.http.get("/$CONTEXT/summary").status.assert().isEqualTo(200)
        rig.http.get("/$CONTEXT/via-query").status.assert().isEqualTo(200)
        rig.http.get("/$CONTEXT/via-dataset").let {
            it.status.assert().isEqualTo(200)
            it.body!!.size().assert().isEqualTo(1)
        }
        rig.http.post("/$CONTEXT/via-command", "{}").status.assert().isEqualTo(200)
        rig.opsList().status.assert().isEqualTo(200)
        rig.opsRetry().status.assert().isEqualTo(202)
        rig.opsSubscriptions().status.assert().isEqualTo(200)
        rig.opsRunJob().status.assert().isEqualTo(200)
    }

    @Test
    fun `CallerResolver failing across throw, timeout and inconclusive refuses all six entries`() {
        for (mode in FailureMode.entries) {
            val calls = AtomicInteger()
            val resolver = CallerResolver {
                calls.incrementAndGet()
                if (mode == FailureMode.INCONCLUSIVE) null else failDecider(mode, "caller-resolver")
            }
            val rig = buildRig(callers = resolver)
            fun Answer.assertRejected(entry: String) {
                if (mode == FailureMode.INCONCLUSIVE) {
                    status.assert().describedAs("CallerResolver $mode $entry").isEqualTo(401)
                } else {
                    assertRefused5xx("CallerResolver $mode $entry")
                }
            }

            assertInvoked(calls, "CallerResolver $mode command") {
                rig.http.post("/$CONTEXT/cart/c-1/add-item", """{"sku":"s","quantity":1}""").assertRejected("command")
            }
            rig.http.commands.assert().isEmpty()
            assertInvoked(calls, "CallerResolver $mode state") {
                rig.http.get("/$CONTEXT/cart/c-1/state").assertRejected("state")
            }
            assertInvoked(calls, "CallerResolver $mode query") {
                rig.http.post(
                    "/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query",
                    """{"kind":"list","filter":{"op":"match-all"}}"""
                )
                    .assertRejected("query")
            }
            assertInvoked(calls, "CallerResolver $mode stream") {
                val sse = rig.stream("/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query")
                if (mode == FailureMode.INCONCLUSIVE) {
                    sse.status.assert().isEqualTo(401)
                } else {
                    sse.status.assert().isBetween(500, 504)
                }
                sse.assertNoRows()
            }
            assertInvoked(calls, "CallerResolver $mode dataset") {
                rig.http.post("/wow/dataset/$CONTEXT/sales/query", """{"kind":"list","filter":{"op":"match-all"}}""")
                    .assertRejected("dataset")
            }
            assertInvoked(calls, "CallerResolver $mode custom") {
                rig.http.get("/$CONTEXT/summary").assertRejected("custom")
            }
            rig.customRouteCalled.get().assert().isFalse()
            assertInvoked(calls, "CallerResolver $mode ops") {
                rig.opsList().assertRejected("ops list")
                rig.opsRetry().assertRejected("ops retry")
                rig.opsSubscriptions().assertRejected("ops subscriptions")
                rig.opsRunJob().assertRejected("ops run-job")
            }
        }
    }

    @Test
    fun `authorizers failing across throw, timeout and inconclusive refuse their entries`() {
        verifyCommandAuthorizerFailures()
        verifyReadAuthorizerFailures()
        verifyServiceRouteAuthorizerFailures()
    }

    private fun verifyCommandAuthorizerFailures() {
        for (mode in FailureMode.entries) {
            val calls = AtomicInteger()
            val authorizer = if (mode == FailureMode.INCONCLUSIVE) {
                CommandAuthorizer { caller, action ->
                    calls.incrementAndGet()
                    otherConcern.authorize(caller, action)
                }
            } else {
                CommandAuthorizer.allOf(
                    listOf(
                        CommandAuthorizer { _, _ ->
                            calls.incrementAndGet()
                            failDecider(mode, "command-authorizer")
                        },
                        CommandAuthorizer.operational { _, _ ->
                            calls.incrementAndGet()
                            failDecider(mode, "ops-authorizer")
                        },
                    ),
                )
            }
            val rig = buildRig(commandAuthorizer = authorizer)
            if (mode != FailureMode.INCONCLUSIVE) {
                assertInvoked(calls, "CommandAuthorizer $mode command") {
                    rig.http.post("/$CONTEXT/cart/c-1/add-item", """{"sku":"s","quantity":1}""")
                        .assertRefused5xx("CommandAuthorizer $mode command")
                }
                assertInvoked(calls, "CommandAuthorizer $mode via-command") {
                    rig.http.post("/$CONTEXT/via-command", "{}")
                        .assertRefused5xx("CommandAuthorizer $mode via-command")
                }
                rig.http.commands.assert().isEmpty()
                assertInvoked(calls, "CommandAuthorizer $mode ops list") {
                    rig.opsList().assertRefused5xx("CommandAuthorizer $mode ops list")
                }
                assertInvoked(calls, "CommandAuthorizer $mode ops retry") {
                    rig.opsRetry().assertRefused5xx("CommandAuthorizer $mode ops retry")
                }
                assertInvoked(calls, "CommandAuthorizer $mode ops run-job") {
                    rig.opsRunJob().assertRefused5xx("CommandAuthorizer $mode ops run-job")
                }
            } else {
                // Non-operational authorizer is inconclusive for ops: must refuse 403.
                rig.opsList().status.assert().isEqualTo(403)
                rig.opsRetry().status.assert().isEqualTo(403)
                rig.opsRunJob().status.assert().isEqualTo(403)
            }
        }
    }

    private fun verifyReadAuthorizerFailures() {
        for (mode in listOf(FailureMode.THROW, FailureMode.TIMEOUT)) {
            val calls = AtomicInteger()
            val readAuth = ReadAuthorizer { _, _ ->
                calls.incrementAndGet()
                failDecider(mode, "read-authorizer")
            }
            val rig = buildRig(readAuthorizer = readAuth)

            assertInvoked(calls, "ReadAuthorizer $mode state") {
                rig.http.get("/$CONTEXT/cart/c-1/state").assertRefused5xx("ReadAuthorizer $mode state")
            }
            assertInvoked(calls, "ReadAuthorizer $mode query") {
                rig.http.post(
                    "/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query",
                    """{"kind":"list","filter":{"op":"match-all"}}"""
                )
                    .assertRefused5xx("ReadAuthorizer $mode query")
            }
            assertInvoked(calls, "ReadAuthorizer $mode stream") {
                val sse = rig.stream("/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query")
                sse.status.assert().isBetween(500, 504)
                sse.assertNoRows()
            }
            assertInvoked(calls, "ReadAuthorizer $mode dataset") {
                rig.http.post("/wow/dataset/$CONTEXT/sales/query", """{"kind":"list","filter":{"op":"match-all"}}""")
                    .assertRefused5xx("ReadAuthorizer $mode dataset")
            }
            assertInvoked(calls, "ReadAuthorizer $mode via-query") {
                rig.http.get("/$CONTEXT/via-query").assertRefused5xx("ReadAuthorizer $mode via-query")
            }
        }
    }

    private fun verifyServiceRouteAuthorizerFailures() {
        for (mode in listOf(FailureMode.THROW, FailureMode.TIMEOUT)) {
            val calls = AtomicInteger()
            val routeAuth = ServiceRouteAuthorizer { _, _ ->
                calls.incrementAndGet()
                failDecider(mode, "route-authorizer")
            }
            val rig = buildRig(routeAuthorizer = routeAuth)

            assertInvoked(calls, "ServiceRouteAuthorizer $mode custom") {
                rig.http.get("/$CONTEXT/summary").assertRefused5xx("ServiceRouteAuthorizer $mode custom")
            }
            rig.customRouteCalled.get().assert().isFalse()
            assertInvoked(calls, "ServiceRouteAuthorizer $mode ops subscriptions") {
                rig.opsSubscriptions().assertRefused5xx("ServiceRouteAuthorizer $mode ops subscriptions")
            }
        }
    }

    @Test
    fun `QueryPolicy and AccessPolicy failing across throw, timeout and inconclusive allow nothing`() {
        verifyQueryPolicyFailures()
        verifyAccessPolicyThrowAndTimeout()
        verifyAccessPolicyInconclusive()
    }

    private fun verifyQueryPolicyFailures() {
        for (mode in listOf(FailureMode.THROW, FailureMode.TIMEOUT)) {
            val calls = AtomicInteger()
            val failingPolicy = QueryPolicy { _, _ ->
                calls.incrementAndGet()
                failDecider(mode, "query-policy")
            }
            val rig = buildRig(queryPolicies = listOf(failingPolicy))

            assertInvoked(calls, "QueryPolicy $mode state") {
                rig.http.get("/$CONTEXT/cart/c-1/state").assertRefused5xx("QueryPolicy $mode state")
            }
            assertInvoked(calls, "QueryPolicy $mode query") {
                rig.http.post(
                    "/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query",
                    """{"kind":"list","filter":{"op":"match-all"}}"""
                )
                    .assertRefused5xx("QueryPolicy $mode query")
            }
            assertInvoked(calls, "QueryPolicy $mode stream") {
                val sse = rig.stream("/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query")
                sse.status.assert().isBetween(500, 504)
                sse.assertNoRows()
            }
            assertInvoked(calls, "QueryPolicy $mode dataset") {
                rig.http.post("/wow/dataset/$CONTEXT/sales/query", """{"kind":"list","filter":{"op":"match-all"}}""")
                    .assertRefused5xx("QueryPolicy $mode dataset")
            }
            assertInvoked(calls, "QueryPolicy $mode via-query") {
                rig.http.get("/$CONTEXT/via-query").assertRefused5xx("QueryPolicy $mode via-query")
            }
        }
    }

    private fun verifyAccessPolicyThrowAndTimeout() {
        for (mode in listOf(FailureMode.THROW, FailureMode.TIMEOUT)) {
            val calls = AtomicInteger()
            val failingAccess: AccessPolicy<Cart> = accessPolicy {
                read { _ ->
                    calls.incrementAndGet()
                    if (mode == FailureMode.THROW) {
                        error("access-policy-read threw")
                    } else {
                        throw StorageTimeoutException(JavaDuration.ofSeconds(1))
                    }
                }
                write { _ ->
                    calls.incrementAndGet()
                    if (mode == FailureMode.THROW) {
                        error("access-policy-write threw")
                    } else {
                        throw StorageTimeoutException(JavaDuration.ofSeconds(1))
                    }
                }
            }
            val rig = buildRig(accessPolicy = failingAccess)

            assertInvoked(calls, "AccessPolicy $mode command") {
                rig.http.post("/$CONTEXT/cart/c-1/checkout", """{"note":"ok"}""")
                    .assertRefused5xx("AccessPolicy $mode command")
            }
            rig.http.commands.assert().isEmpty()
            assertInvoked(calls, "AccessPolicy $mode state") {
                rig.http.get("/$CONTEXT/cart/c-1/state").assertRefused5xx("AccessPolicy $mode state")
            }
            assertInvoked(calls, "AccessPolicy $mode snapshot query") {
                rig.http.post(
                    "/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query",
                    """{"kind":"list","filter":{"op":"match-all"}}"""
                )
                    .assertRefused5xx("AccessPolicy $mode snapshot query")
            }
            assertInvoked(calls, "AccessPolicy $mode snapshot stream") {
                val sse = rig.stream("/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query")
                sse.status.assert().isBetween(500, 504)
                sse.assertNoRows()
            }
            assertInvoked(calls, "AccessPolicy $mode dataset") {
                rig.http.post("/wow/dataset/$CONTEXT/sales/query", """{"kind":"list","filter":{"op":"match-all"}}""")
                    .assertRefused5xx("AccessPolicy $mode dataset")
            }
            assertInvoked(calls, "AccessPolicy $mode via-query") {
                rig.http.get("/$CONTEXT/via-query").assertRefused5xx("AccessPolicy $mode via-query")
            }
            assertInvoked(calls, "AccessPolicy $mode ops retry") {
                rig.opsRetry().assertRefused5xx("AccessPolicy $mode ops retry")
            }
        }
    }

    private fun verifyAccessPolicyInconclusive() {
        val calls = AtomicInteger()
        val inconclusiveAccess: AccessPolicy<Cart> = accessPolicy {
            read { caller ->
                calls.incrementAndGet()
                not(AccessAttribute.OWNER eq caller.claim("department"))
            }
            write { caller ->
                calls.incrementAndGet()
                not(AccessAttribute.OWNER eq caller.claim("department"))
            }
        }
        val rig = buildRig(accessPolicy = inconclusiveAccess)

        // Caller `alice` has no `department` claim -> `not(owner eq null)` is Unknown -> deny on all 6 entries.
        assertInvoked(calls, "AccessPolicy inconclusive command") {
            val cmd = rig.http.post("/$CONTEXT/cart/c-1/checkout", """{"note":"ok"}""")
            cmd.status.assert().isEqualTo(404)
            cmd.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        }
        rig.http.commands.assert().isEmpty()
        assertInvoked(calls, "AccessPolicy inconclusive state") {
            rig.http.get("/$CONTEXT/cart/c-1/state").status.assert().isEqualTo(404)
        }
        assertInvoked(calls, "AccessPolicy inconclusive snapshot query") {
            rig.http.post(
                "/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query",
                """{"kind":"list","filter":{"op":"match-all"}}"""
            )
                .let {
                    it.status.assert().isEqualTo(200)
                    it.body!!["list"].size().assert().isEqualTo(0)
                }
        }
        assertInvoked(calls, "AccessPolicy inconclusive snapshot stream") {
            val sse = rig.stream("/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query")
            sse.status.assert().isEqualTo(200)
            sse.assertNoRows()
        }
        assertInvoked(calls, "AccessPolicy inconclusive dataset") {
            rig.http.post("/wow/dataset/$CONTEXT/sales/query", """{"kind":"list","filter":{"op":"match-all"}}""").let {
                it.status.assert().isEqualTo(200)
                it.body!!["list"].size().assert().isEqualTo(0)
            }
        }
        assertInvoked(calls, "AccessPolicy inconclusive via-query") {
            rig.http.get("/$CONTEXT/via-query").let {
                it.status.assert().isEqualTo(200)
                it.body!!.size().assert().isEqualTo(0)
            }
        }
        assertInvoked(calls, "AccessPolicy inconclusive ops retry") {
            rig.opsRetry().status.assert().isEqualTo(404)
        }
    }

    @Test
    fun `DatasetPolicyResolver failing across throw, timeout and inconclusive refuses dataset access`() {
        verifyDatasetPolicyResolverThrowAndTimeout()
        verifyDatasetPolicyResolverInconclusive()
    }

    private fun verifyDatasetPolicyResolverThrowAndTimeout() {
        for (mode in listOf(FailureMode.THROW, FailureMode.TIMEOUT)) {
            val calls = AtomicInteger()
            val failingResolver = DatasetPolicyResolver { _, _, _ ->
                calls.incrementAndGet()
                failDecider(mode, "dataset-policy-resolver")
            }
            val rig = buildRig(datasetPolicyResolvers = listOf(failingResolver))

            assertInvoked(calls, "DatasetPolicyResolver $mode dataset query") {
                rig.http.post("/wow/dataset/$CONTEXT/sales/query", """{"kind":"list","filter":{"op":"match-all"}}""")
                    .assertRefused5xx("DatasetPolicyResolver $mode dataset query")
            }
            assertInvoked(calls, "DatasetPolicyResolver $mode dataset stream") {
                val sse = rig.stream("/wow/dataset/$CONTEXT/sales/query")
                sse.status.assert().isBetween(500, 504)
                sse.assertNoRows()
            }
            assertInvoked(calls, "DatasetPolicyResolver $mode dataset describe") {
                rig.http.get("/wow/dataset/$CONTEXT/sales/query")
                    .assertRefused5xx("DatasetPolicyResolver $mode dataset describe")
            }
            assertInvoked(calls, "DatasetPolicyResolver $mode dataset list") {
                rig.http.get("/wow/dataset")
                    .assertRefused5xx("DatasetPolicyResolver $mode dataset list")
            }
            assertInvoked(calls, "DatasetPolicyResolver $mode via-dataset") {
                rig.http.get("/$CONTEXT/via-dataset")
                    .assertRefused5xx("DatasetPolicyResolver $mode via-dataset")
            }
        }
    }

    private fun verifyDatasetPolicyResolverInconclusive() {
        val calls = AtomicInteger()
        val inconclusiveResolver = DatasetPolicyResolver { _, _, _ ->
            calls.incrementAndGet()
            DatasetPolicyDecision.of(rowFilter = AccessPredicate.Not(AccessPredicate.Unknown))
        }
        val rig = buildRig(datasetPolicyResolvers = listOf(inconclusiveResolver))

        assertInvoked(calls, "DatasetPolicyResolver inconclusive dataset query") {
            rig.http.post("/wow/dataset/$CONTEXT/sales/query", """{"kind":"list","filter":{"op":"match-all"}}""").let {
                it.status.assert().isEqualTo(200)
                it.body!!["list"].size().assert().isEqualTo(0)
            }
        }
        assertInvoked(calls, "DatasetPolicyResolver inconclusive dataset stream") {
            val sse = rig.stream("/wow/dataset/$CONTEXT/sales/query")
            sse.status.assert().isEqualTo(200)
            sse.assertNoRows()
        }
        assertInvoked(calls, "DatasetPolicyResolver inconclusive via-dataset") {
            rig.http.get("/$CONTEXT/via-dataset").let {
                it.status.assert().isEqualTo(200)
                it.body!!.size().assert().isEqualTo(0)
            }
        }
        // Inconclusive rowFilter withholds rows only; describe and listing remain 200 (metadata only, no rows).
        assertInvoked(calls, "DatasetPolicyResolver inconclusive dataset describe") {
            rig.http.get("/wow/dataset/$CONTEXT/sales/query").status.assert().isEqualTo(200)
        }
        assertInvoked(calls, "DatasetPolicyResolver inconclusive dataset list") {
            rig.http.get("/wow/dataset").let {
                it.status.assert().isEqualTo(200)
                it.body!!["datasets"].size().assert().isEqualTo(1)
            }
        }
    }

    @Test
    fun `an accepted command whose authorizer fails post-accept is deferred and parked, never committed or dropped`():
        Unit = runBlocking {
        val prefix = "l78"
        val stockContext = "stock"
        val itemType = AggregateType(stockContext, "item")
        val topics = InMemoryTopics(2).also { it.create("$prefix.$stockContext.commands", 2) }
        val channel = LoopbackClusterChannel()
        val decided = CopyOnWriteArrayList<String>()
        val authorizerDown = AtomicBoolean(true)
        val stockManifest = stockManifestOf(stockContext)
        val stockNode = startIntakeNode(
            stockContext,
            stockManifest,
            topics,
            prefix,
            channel,
            decided,
            authorizerDown,
        )
        val salesNode = ServiceNode(
            "shop-service",
            "sales-1",
            "sales-1.internal:9090",
            listOf(cartModel),
            cartManifest(),
            InMemoryBackends(2),
            channel,
            options = fastNodeOptions(),
            contracts = ContractDirectory(cartManifest(), listOf(ManifestFragment("stock", stockManifest))),
            topics = SourceTopics(topics, prefix, topics),
        ).also {
            nodes += it
            channel.bind(it.address, it.forwardHandler)
            it.start()
        }

        val target = itemType.ref(TENANT, "i-park")
        val accepted = salesNode.gateway.execute(
            ServerCommandRequest(
                context = stockContext,
                aggregate = "item",
                command = "AddItem",
                body = CommandBody.of("""{"sku":"pear","quantity":1}"""),
                caller = Caller.of(TENANT, Scope("alice"), subject = "alice"),
                aggregateId = "i-park",
                wait = WaitPlan.ACCEPTED,
            ),
        )
        accepted.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        val intakeSub = SubscriptionId(stockContext, "wow.commands")
        val ledger = stockNode.context(stockContext).backends.ledger
        eventually { ledger.parked(intakeSub, target) != null }
        decided.assert().isEmpty()
        stockNode.context(stockContext).log.read(target).toList().assert().isEmpty()

        authorizerDown.set(false)
        val parked = checkNotNull(ledger.parked(intakeSub, target))
        stockNode.parked.retry(intakeSub, target, parked.parkingId)
        eventually { stockNode.context(stockContext).log.read(target).toList().isNotEmpty() }
        decided.assert().containsExactly(accepted.commandId)
    }

    private suspend fun startIntakeNode(
        stockContext: String,
        stockManifest: Manifest,
        topics: InMemoryTopics,
        prefix: String,
        channel: LoopbackClusterChannel,
        decided: MutableList<String>,
        authorizerDown: AtomicBoolean,
    ): ServiceNode {
        val itemModel = aggregate<Cart>(stockContext, "item") {
            lifecycle()
            initial { Cart() }
            decide<AddItem>(Creation.ALLOWED) { _, body ->
                decided += command.id
                Decision.events(ItemAdded(body.sku, body.quantity))
            }
            evolve<ItemAdded> { items += it.quantity }
        }
        return ServiceNode(
            "stock-service",
            "stock-1",
            "stock-1.internal:9090",
            listOf(itemModel),
            stockManifest,
            InMemoryBackends(2),
            channel,
            options = fastNodeOptions(),
            admission = AdmissionPlugins(
                authorizer = CommandAuthorizer { _, _ ->
                    if (authorizerDown.get()) {
                        throw StorageTimeoutException(JavaDuration.ofSeconds(1))
                    } else {
                        Authorization.Allowed
                    }
                },
            ),
            topics = SourceTopics(topics, prefix, topics, intake = true),
        ).also {
            nodes += it
            channel.bind(it.address, it.forwardHandler)
            it.start()
        }
    }
}

private val summaryRoute = ServiceRouteManifest("summary", RouteManifest("GET", "/$CONTEXT/summary"))
private val queryRoute = ServiceRouteManifest("viaQuery", RouteManifest("GET", "/$CONTEXT/via-query"))
private val datasetRoute = ServiceRouteManifest("viaDataset", RouteManifest("GET", "/$CONTEXT/via-dataset"))
private val commandRoute = ServiceRouteManifest("viaCommand", RouteManifest("POST", "/$CONTEXT/via-command"))

private val salesDataset = QueryDataset.of(DatasetName.of(CONTEXT, "sales")) {
    tenant("tenant_id")
    owner("owner_id")
    access("$CONTEXT.cart", "id")
    identity("id")
    storage(InMemoryDatasetStorage.binding("sales"))
    listOf("id", "tenant_id", "owner_id").forEach { name ->
        field(name) {
            types(QueryValueType.STRING)
            nullable(false)
        }
    }
}

private fun matrixManifest(): Manifest {
    val base = queryManifest()
    val ctx = base.contexts.single()
    return base.copyWith(
        contexts = listOf(ctx.copyWith(routes = listOf(summaryRoute, queryRoute, datasetRoute, commandRoute))),
    )
}

private fun stockManifestOf(stockContext: String) = Manifest(
    service = ServiceInfo("stock-service"),
    contexts = listOf(
        ContextManifest(
            name = stockContext,
            aggregates = listOf(
                AggregateManifest(
                    name = "item",
                    state = StateManifest(Manifest.schemaRef("Cart")),
                    commands = listOf(
                        CommandManifest(
                            name = "AddItem",
                            schema = Manifest.schemaRef("AddItem"),
                            creation = Creation.ALLOWED,
                            routes = CommandRoutes.of(stockContext, "item", "AddItem", Creation.ALLOWED, false),
                        ),
                    ),
                    events = listOf(EventManifest("ItemAdded", schema = Manifest.schemaRef("ItemAdded"))),
                ),
            ),
        ),
    ),
    defs = mapOf(
        "AddItem" to mapOf(CLASS_KEYWORD to AddItem::class.java.name, "type" to "object"),
        "ItemAdded" to mapOf(CLASS_KEYWORD to ItemAdded::class.java.name, "type" to "object"),
        "Cart" to mapOf(CLASS_KEYWORD to Cart::class.java.name, "type" to "object"),
    ),
)

private class Rig(
    val http: HttpNode,
    val opsClient: WebTestClient,
    val customRouteCalled: AtomicBoolean,
) {
    fun stream(path: String): Streamed {
        val result = http.client.post().uri(path)
            .header("X-User", "alice")
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.TEXT_EVENT_STREAM)
            .bodyValue("""{"kind":"list","filter":{"op":"match-all"}}""")
            .exchange()
            .expectBody(String::class.java)
            .returnResult()
        val raw = result.responseBody.orEmpty()
        val ct = result.responseHeaders.contentType?.toString()
        val events = if (ct?.startsWith("text/event-stream") == true) {
            raw.split("\n\n").filter { it.isNotBlank() }.map { block ->
                val lines = block.lines()
                val event = lines.firstOrNull { it.startsWith("event:") }?.removePrefix("event:")?.trim()
                val id = lines.firstOrNull { it.startsWith("id:") }?.removePrefix("id:")?.trim()
                val data = lines.filter { it.startsWith("data:") }.joinToString("\n") { it.removePrefix("data:") }
                StreamedEvent(event, id, json.readTree(data))
            }
        } else {
            emptyList()
        }
        return Streamed(result.status.value(), ct, events, raw)
    }

    fun opsList(): Answer = opsClient.post().uri("${OpsPaths.PARKED}/${OpsPaths.LIST}")
        .header("X-User", OPERATOR).header("X-Admin", "true")
        .contentType(MediaType.APPLICATION_JSON).bodyValue("{}").answer()

    fun opsRetry(): Answer = opsClient.post().uri("${OpsPaths.PARKED}/${OpsPaths.RETRY}")
        .header("X-User", OPERATOR).header("X-Admin", "true")
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(
            """{"subscription":"$CONTEXT.sub","context":"$CONTEXT","aggregate":"cart","tenantId":"$TENANT","id":"c-1"}""",
        ).answer()

    fun opsSubscriptions(): Answer = opsClient.get().uri(OpsPaths.SUBSCRIPTIONS)
        .header("X-User", OPERATOR).header("X-Admin", "true").answer()

    fun opsRunJob(): Answer = opsClient.post().uri("${OpsPaths.SCHEDULES}/${OpsPaths.RUN_JOB}")
        .header("X-User", OPERATOR).header("X-Admin", "true")
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue("""{"context":"$CONTEXT","job":"sweep"}""").answer()
}

private fun Streamed.assertNoRows() {
    rows.assert().isEmpty()
    body.assert().doesNotContain("event:row").doesNotContain("\"aggregateId\":\"c-1\"")
}

@OptIn(WowSpi::class)
@Suppress("LongParameterList") // Wires all seven deciders into one shared HTTP/query/ops test rig.
private fun buildRig(
    callers: CallerResolver = headerCallers,
    commandAuthorizer: CommandAuthorizer = CommandAuthorizer.operational { _, _ -> Authorization.Allowed },
    readAuthorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
    routeAuthorizer: ServiceRouteAuthorizer = ServiceRouteAuthorizer.ALLOW_ALL,
    queryPolicies: List<QueryPolicy> = emptyList(),
    accessPolicy: AccessPolicy<Cart>? = null,
    datasetPolicyResolvers: List<DatasetPolicyResolver> = emptyList(),
): Rig {
    val manifest = matrixManifest()
    val snapshotStorage = seededSnapshots()
    val datasetStorage = seededDatasetStorage()
    val datasets = QueryDatasets(listOf(salesDataset))
    val log = seededLog()
    val engine = QueryEngine.Builder(manifest)
        .snapshots(snapshotStorage)
        .events(InMemoryEventQueryStorage.of(log))
        .datasets(datasets, datasetStorage)
        .policies(queryPolicies)
        .readAuthorizers(listOf(readAuthorizer))
        .datasetPolicyResolvers(datasetPolicyResolvers)
        .apply {
            if (accessPolicy != null) {
                accessPolicies(listOf(accessPolicy), { listOf(cartType) })
            }
        }
        .build()
    val inProcessQueries = InProcessQueryApi(engine, ReadModels.NONE)
    val customCalled = AtomicBoolean(false)
    val writePolicies = accessPolicy?.let { p -> WritePolicies { type -> p.takeIf { type == cartType } } }
        ?: WritePolicies.NONE
    lateinit var http: HttpNode
    http = HttpNode(
        manifest = manifest,
        callers = callers,
        authorizer = commandAuthorizer,
        writePolicies = writePolicies,
        log = log,
        serviceRoutes = ServiceRoutes(
            handlers = customHandlers(customCalled),
            authorizers = listOf(routeAuthorizer),
            queries = inProcessQueries,
            commands = object : me.ahoo.wow.api.client.CommandClient {
                override fun of(caller: Caller) = InProcessCommandClient(http.gateway).of(caller)
                override suspend fun send(request: CommandRequest<*>) =
                    InProcessCommandClient(http.gateway).send(request)
                override suspend fun wait(request: CommandRequest<*>) =
                    InProcessCommandClient(http.gateway).wait(request)
                override fun stream(request: CommandRequest<*>) =
                    InProcessCommandClient(http.gateway).stream(request)
            },
        ),
        queries = { _ -> HttpQueries.of(engine, displayShared = true) },
    )
    val opsClient = buildOpsClient(
        manifest,
        log,
        http,
        writePolicies,
        inProcessQueries,
        callers,
        commandAuthorizer,
        routeAuthorizer,
    )
    return Rig(http, opsClient, customCalled)
}

private fun seededSnapshots(): InMemoryQueryStorage = InMemoryQueryStorage().apply {
    save(
        SnapshotRecord(
            ref = cartType.ref(TENANT, "c-1"),
            version = 1,
            schemaFingerprint = "fp",
            state = """{"items":1,"note":"seeded"}""",
            scope = Scope("alice"),
            firstEventTime = 1_000L,
            lastEventTime = 1_000L,
        ),
    )
}

private fun seededDatasetStorage(): InMemoryDatasetStorage = InMemoryDatasetStorage().apply {
    put(
        "sales",
        listOf(
            WowJson.mapper.createObjectNode()
                .put("id", "c-1")
                .put("tenant_id", TENANT)
                .put("owner_id", "alice"),
        ),
    )
}

private fun seededLog(): InMemoryEventLog = InMemoryEventLog(partitions = 2).also { log ->
    runBlocking {
        HttpNode(log = log).post("/$CONTEXT/cart/c-1/add-item", """{"sku":"seed","quantity":1}""", user = "alice")
            .status.assert().isEqualTo(200)
    }
}

private fun customHandlers(customCalled: AtomicBoolean): List<ServiceRouteHandler> = listOf(
    object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = "summary"
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any {
            customCalled.set(true)
            return mapOf("ok" to true)
        }
    },
    object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = "viaQuery"
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any =
            call.queries.snapshots(cartType).list(ListQuery(MatchAllFilter, limit = 10)).toList()
    },
    object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = "viaDataset"
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any =
            call.queries.datasets<Map<String, Any?>>(salesDataset.name).list(ListQuery(MatchAllFilter, limit = 10))
                .toList()
    },
    object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = "viaCommand"
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any =
            call.commands.of(call.caller).wait(
                CommandRequest.to(cartType.ref(TENANT, "c-1"), Checkout("ok")),
            )
    },
)

@Suppress("LongParameterList") // Wires the four deciders and test stores into the ops router function.
private fun buildOpsClient(
    manifest: Manifest,
    log: InMemoryEventLog,
    http: HttpNode,
    writePolicies: WritePolicies,
    inProcessQueries: InProcessQueryApi,
    callers: CallerResolver,
    commandAuthorizer: CommandAuthorizer,
    routeAuthorizer: ServiceRouteAuthorizer,
): WebTestClient {
    val ledger = InMemoryFailureLedger()
    val cartRef = cartType.ref(TENANT, "c-1")
    runBlocking {
        ledger.replace(null, ParkedAggregate.of(SubscriptionId(CONTEXT, "sub"), cartRef, 0, 1, "boom", 1L))
    }
    val parkedRuntime = SubscriptionRuntime(
        testGroup("group"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(Subscription("sub", SubscriptionFilter(CONTEXT)) { error("unused") }),
    )
    val opsAccess = OpsAggregateAccess.of(
        ModelRegistry(listOf(cartModel)),
        http.reads,
        writePolicies,
        inProcessQueries,
    )
    val sweeper = ProcessorBinding.schedule(
        "Sweeper",
        "sweep",
        ScheduleJob("sweep", ScheduleRule.Cron("0 0 6 1 1 *"), JobScope.SYSTEM),
    ) { _, _ -> emptyList() }
    val opsNode = ServiceNode(
        "shop-service",
        "ops-1",
        "ops-1.internal:9090",
        listOf(cartModel),
        manifest,
        BackendFactory {
            ContextBackends(
                log = log,
                checkpoints = InMemoryCheckpointStore(),
                leases = InMemoryLeaseStore(),
                ledger = ledger,
                snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
                timers = InMemoryTimerStore(),
            )
        },
        ClusterChannel { _, _ -> error("single node") },
        subscriptions = SubscriptionBindings(mapOf(CONTEXT to listOf(sweeper))),
    )
    return WebTestClient.bindToRouterFunction(
        parkedRoutes(
            ParkedOps.of(listOf(parkedRuntime)),
            manifest,
            commandAuthorizer,
            callers,
            access = opsAccess,
        ) { _, _ -> null }
            .and(subscriptionRoutes(NodeSampler(opsNode), manifest, routeAuthorizer, callers))
            .and(scheduleOpsRoutes(opsNode.schedules, manifest, commandAuthorizer, callers, access = opsAccess)),
    ).build()
}

private suspend fun eventually(condition: suspend () -> Boolean) {
    withTimeout(10.seconds) {
        while (!condition()) {
            delay(20.milliseconds)
        }
    }
}
