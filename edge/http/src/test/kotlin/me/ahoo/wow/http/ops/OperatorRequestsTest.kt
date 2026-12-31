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

package me.ahoo.wow.http.ops

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.Answer
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.answer
import me.ahoo.wow.http.assertUnknownMember
import me.ahoo.wow.http.cartManifest
import me.ahoo.wow.http.cartModel
import me.ahoo.wow.http.headerCallers
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * An operator's route does what its request asks, or nothing (#10441, #10442). Dropped, a misspelt filter ran a job for
 * every aggregate, a misspelt `parkingId` skipped the check that an entry is still the parking the operator saw, and a
 * tenant named in `Wow-Scope` ran the job for every tenant. The caller is an operator who may act across scopes, whom
 * the authorizer allows everything.
 */
class OperatorRequestsTest {
    /** An operator's route, what its body holds when it is right, and one member misspelt; no body, no members. */
    private class Row(val path: String, val members: String?, val misspelt: Pair<String, String>? = null) {
        val takesTenant: Boolean = members != null && path != LIST && path != DROP

        override fun toString(): String = path
    }

    private val rows = listOf(
        Row("${OpsPaths.SCHEDULES}/${OpsPaths.RUN_JOB}", RUN, "aggregateID" to """["mug"]"""),
        Row(
            "${OpsPaths.SCHEDULES}/${OpsPaths.FIRE_TIMER}",
            """"context":"shop","aggregate":"schedule","tenantId":"(0)","id":"sweep","key":"${ScheduleJobs.TICK_KEY}"""",
            "Now" to "\"2026-10-20T06:00:00Z\"",
        ),
        Row(LIST, """"limit":10""", "subscripton" to "\"$KEY\""),
        Row("${OpsPaths.PARKED}/${OpsPaths.ENTRY}", ENTRY, "parkingId" to "\"$PARKING_ID\""),
        Row(
            "${OpsPaths.PARKED}/${OpsPaths.MARK_RECOVERABLE}",
            """$ENTRY,"recoverable":"unrecoverable"""",
            "parking_id" to "\"$PARKING_ID\"",
        ),
        Row("${OpsPaths.PARKED}/${OpsPaths.APPLY_RETRY_SPEC}", ENTRY, "maxRetry" to "0"),
        // The time a parking was named by before: no member of an action any more.
        Row("${OpsPaths.PARKED}/${OpsPaths.RETRY}", ENTRY, "failedAt" to "$FAILED_AT"),
        Row(
            "${OpsPaths.PARKED}/${OpsPaths.SKIP}",
            """$ENTRY,"parkingId":"$PARKING_ID"""",
            "recoverable" to "\"unknown\"",
        ),
        Row(DROP, """"aggregate":"shop.cart"""", "tenantId" to "\"$TENANT\""),
        Row(OpsPaths.SUBSCRIPTIONS, null),
    )

    /** What an authorizer was asked, and what then ran: the job's handler, the indexes' drop. */
    private val asked = CopyOnWriteArrayList<String>()
    private val ran = CopyOnWriteArrayList<String>()

    private val cart = AggregateType("shop", "cart").ref(TENANT, "c-1")
    private val sweep = ScheduleJobModel.refOf("shop", "sweep")
    private val ledger = InMemoryFailureLedger()
    private val timers = InMemoryTimerStore()
    private val node = ServiceNode(
        "shop-service",
        "node-1",
        "node-1.internal:9090",
        listOf(cartModel),
        cartManifest(),
        BackendFactory {
            ContextBackends(
                log = InMemoryEventLog(partitions = 2),
                checkpoints = InMemoryCheckpointStore(),
                leases = InMemoryLeaseStore(),
                ledger = InMemoryFailureLedger(),
                snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
                timers = timers,
            )
        },
        ClusterChannel { _, _ -> error("A single node forwards nothing.") },
        subscriptions = SubscriptionBindings(
            mapOf(
                "shop" to listOf(
                    ProcessorBinding.schedule(
                        "Sweeper",
                        "sweep",
                        ScheduleJob("sweep", ScheduleRule.Cron("0 0 6 1 1 *"), JobScope.SYSTEM),
                    ) { tick, _ ->
                        ran += tick.job
                        emptyList()
                    },
                ),
            ),
        ),
    )
    private val client = run {
        val authorizer = CommandAuthorizer.operational { _, action ->
            asked += action.type.name
            Authorization.Allowed
        }
        val routes = ServiceRouteAuthorizer { _, action ->
            asked += action.name
            Authorization.Allowed
        }
        val parked = SubscriptionRuntime(
            testGroup("group"),
            InMemoryEventLog(partitions = 2),
            InMemoryCheckpointStore(),
            ledger,
            listOf(Subscription(NAME, SubscriptionFilter("shop")) { error("${it.ref.id} is broken") }),
        )
        val drops = QueryIndexDrops { type ->
            ran += "$type"
            QueryIndexDrop.Dropped(emptyList())
        }
        WebTestClient.bindToRouterFunction(
            parkedRoutes(ParkedOps.of(listOf(parked)), cartManifest(), authorizer, headerCallers) { _, _ -> null }
                .and(scheduleOpsRoutes(node.schedules, cartManifest(), authorizer, headerCallers))
                .and(queryIndexRoutes(drops, cartManifest(), authorizer, headerCallers))
                .and(subscriptionRoutes(NodeSampler(node), cartManifest(), routes, headerCallers)),
        ).build()
    }

    @BeforeEach
    fun start(): Unit = runBlocking {
        node.start()
        withTimeout(10.seconds) {
            while (timers.find(sweep, ScheduleJobs.TICK_KEY) == null) {
                delay(5)
            }
        }
        val id = SubscriptionId("shop", NAME)
        ledger.replace(null, ParkedAggregate.of(id, cart, 0, 1, "c-1 failed", FAILED_AT, parkingId = PARKING_ID))
    }

    @AfterEach
    fun stop(): Unit = runBlocking { node.stop() }

    /** The answer of [row]'s route to its right members and [more], with [scope] as its `Wow-Scope`. */
    private fun send(row: Row, more: String = "", scope: String? = null): Answer {
        val method = if (row.members == null) HttpMethod.GET else HttpMethod.POST
        val request = client.method(method).uri(row.path).headers { headers ->
            headers.set("X-User", "olivia")
            headers.set("X-Admin", "true")
            scope?.let { headers.set(WowHeaders.SCOPE, it) }
        }
        val body = row.members ?: return request.answer()
        return request.header("Content-Type", "application/json").bodyValue("{$body$more}").answer()
    }

    @Test
    fun `a member of its body an operator's route does not take is refused, naming it, and nothing is done`() {
        assertDoesNothing {
            rows.forEach { row ->
                val (name, value) = row.misspelt ?: return@forEach
                send(row, ""","$name":$value""").assertUnknownMember(name)
                // Null too: it can be a misspelt member meant to say something.
                send(row, ""","$name":null""").assertUnknownMember(name)
            }
            // Exponent overflowing Int must be refused as 400 malformed JSON, never leak NumberFormatException (#11117).
            val overflow = send(rows.first { it.path == LIST }, ""","extra":1e2147483648""")
            overflow.status.assert().isEqualTo(400)
            overflow.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        }
    }

    @Test
    fun `a Wow-Scope is refused by every operator's route, whatever it names, and nothing is done`() {
        assertDoesNothing {
            listOf("tenant=\"other\"", "tenant=*", "tenant=\"$TENANT\"").forEach { scope ->
                rows.forEach { row ->
                    val refused = send(row, scope = scope)
                    refused.status.assert().describedAs("$row $scope").isEqualTo(400)
                    refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
                    val detail = refused.body["detail"].asString()
                    detail.assert().contains(WowHeaders.SCOPE)
                    // Where the tenant goes instead, on a route that takes one.
                    ("the body's tenantId" in detail).assert().describedAs("$row: $detail").isEqualTo(row.takesTenant)
                }
            }
        }
    }

    /** Asserts [refused]'s requests did nothing, where the same ones without what they were refused for do. */
    private fun assertDoesNothing(refused: () -> Unit): Unit = runBlocking {
        val timer = timers.find(sweep, ScheduleJobs.TICK_KEY)
        refused()
        asked.assert().isEmpty()
        ran.assert().isEmpty()
        timers.find(sweep, ScheduleJobs.TICK_KEY).assert().isEqualTo(timer)
        ledger.parked(SubscriptionId("shop", NAME), cart)!!.let { entry ->
            entry.request.assert().isNull()
            entry.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
            entry.retrySpec.assert().isNull()
        }
        rows.forEach { row -> (send(row).status in 200..202).assert().describedAs("$row").isTrue() }
        // Each route asks for what it does; an action on a parked entry asks for the read of the entry it answers too.
        val actions = setOf(OpsPaths.MARK_RECOVERABLE, OpsPaths.APPLY_RETRY_SPEC, OpsPaths.RETRY, OpsPaths.SKIP)
            .mapTo(HashSet()) { "${OpsPaths.PARKED}/$it" }
        rows.count { it.path in actions }.assert().isEqualTo(actions.size)
        asked.assert().hasSize(rows.size + actions.size)
        ran.assert().contains("sweep", "shop.cart")
        ledger.parked(SubscriptionId("shop", NAME), cart)!!.request.assert().isNotNull()
    }

    private companion object {
        const val NAME = "CartProjector.onAdded"
        const val KEY = "shop.$NAME"
        const val FAILED_AT = 1_700_000_000_000L
        const val PARKING_ID = "park-1"
        const val LIST = "${OpsPaths.PARKED}/${OpsPaths.LIST}"
        const val DROP = "${OpsPaths.QUERY_INDEXES}/${OpsPaths.DROP_UNPLANNED}"
        const val RUN = """"context":"shop","job":"sweep","now":"2026-10-20T06:00:00Z""""
        const val ENTRY =
            """"subscription":"$KEY","context":"shop","aggregate":"cart","tenantId":"$TENANT","id":"c-1""""
    }
}
