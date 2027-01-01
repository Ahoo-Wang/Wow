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

package me.ahoo.wow.http.matrix

import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.http.Answer
import me.ahoo.wow.http.CONTEXT
import me.ahoo.wow.http.Cart
import me.ahoo.wow.http.ItemAdded
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.answer
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.cartModel
import me.ahoo.wow.http.cartType
import me.ahoo.wow.http.ops.OpsAggregateAccess
import me.ahoo.wow.http.ops.OpsPaths
import me.ahoo.wow.http.ops.parkedRoutes
import me.ahoo.wow.http.ops.scheduleOpsRoutes
import me.ahoo.wow.http.queryManifest
import me.ahoo.wow.http.read.CommittedStateReads
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.state.KernelStateReads
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.test.matrix.MatrixKey
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.concurrent.CopyOnWriteArrayList

/** The operator's routes on one aggregate, whether each [changes] it, and the body it sends beside the cart's name. */
enum class OperatorColumn(
    override val key: String,
    val path: String,
    val changes: Boolean,
    val members: String = "",
) : MatrixKey {
    LIST("parked-list", "${OpsPaths.PARKED}/${OpsPaths.LIST}", changes = false),
    ENTRY("parked-entry", "${OpsPaths.PARKED}/${OpsPaths.ENTRY}", changes = false),
    RETRY("parked-retry", "${OpsPaths.PARKED}/${OpsPaths.RETRY}", changes = true),
    SKIP("parked-skip", "${OpsPaths.PARKED}/${OpsPaths.SKIP}", changes = true, ""","parkingId":"$PARKING_ID""""),
    MARK_RECOVERABLE(
        "parked-mark-recoverable",
        "${OpsPaths.PARKED}/${OpsPaths.MARK_RECOVERABLE}",
        changes = true,
        ""","recoverable":"unrecoverable"""",
    ),
    APPLY_RETRY_SPEC(
        "parked-apply-retry-spec",
        "${OpsPaths.PARKED}/${OpsPaths.APPLY_RETRY_SPEC}",
        changes = true,
        ""","maxRetries":0""",
    ),
    FIRE_TIMER("fire-timer", "${OpsPaths.SCHEDULES}/${OpsPaths.FIRE_TIMER}", changes = true),
    ;

    override fun toString(): String = key
}

/** What an operator's route answers for a cart that is parked: it reaches the cart, refuses change, or knows of none. */
enum class OperatorAnswer {
    REACHED,

    /** The caller may read the cart, not change it: 403 `wow.auth.forbidden`, before the authorizer hears of it. */
    FORBIDDEN,

    /** As for a cart that is not there; the authorizer was not asked of it, and nothing changed. */
    NOT_THERE,
}

/** What [column] answers for [case], on a fresh node whose ledger parks the cart. */
fun operatorAnswerOf(case: OperatorCase, column: OperatorColumn): OperatorAnswer = OperatorNode(case).answer(column)

/**
 * A node, never started, that holds [case]'s cart in its log, when the cart has a state, and its parked entry in its
 * ledger. Its operator's routes are built as a host builds them, the cart one of the node's own aggregates or, not
 * served, one of another context's, which the node's query API reads.
 */
private class OperatorNode(private val case: OperatorCase) {
    private val log = InMemoryEventLog(partitions = 2)
    private val snapshots = InMemorySnapshotStore()
    private val ledger = InMemoryFailureLedger()
    private val manifest = queryManifest(case.ownership)
    private val service = ServiceNode(
        "shop-service",
        "node-1",
        "node-1.internal:9090",
        listOf(cartModel(CopyOnWriteArrayList(), ownership = case.ownership)),
        manifest,
        BackendFactory {
            ContextBackends(
                log = log,
                checkpoints = InMemoryCheckpointStore(),
                leases = InMemoryLeaseStore(),
                ledger = ledger,
                snapshots = SnapshotTargets.single(snapshots),
                timers = InMemoryTimerStore(),
            )
        },
        ClusterChannel { _, _ -> error("A single node forwards nothing.") },
    )
    private val parked = SubscriptionRuntime(
        testGroup("group"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(Subscription(NAME, SubscriptionFilter(CONTEXT)) { error("${it.ref.id} is broken") }),
    )
    private val reads = KernelStateReads(
        service.registry,
        mapOf(CONTEXT to KernelStateReads.ContextReads(service.contexts.getValue(CONTEXT).kernel, snapshots)),
    )
    private val access = OpsAggregateAccess.of(
        if (case.served) service.registry else ModelRegistry(emptyList()),
        reads,
        writePoliciesOf(case.access),
        queriesOf(case),
    )

    /** The aggregates the authorizer was asked of. */
    private val asked = CopyOnWriteArrayList<String>()
    private val client = run {
        val authorizer = CommandAuthorizer.operational { _, action ->
            asked += "${action.ref}"
            Authorization.Allowed
        }
        val callers = CallerResolver { case.caller }
        WebTestClient.bindToRouterFunction(
            parkedRoutes(ParkedOps.of(listOf(parked)), manifest, authorizer, callers, access = access) { _, _ -> null }
                .and(scheduleOpsRoutes(service.schedules, manifest, authorizer, callers, access = access)),
        ).build()
    }

    init {
        runBlocking {
            case.cart?.let { log.append(cartIn(it)) }
            val id = SubscriptionId(CONTEXT, NAME)
            ledger.replace(null, ParkedAggregate.of(id, REF, 0, 1, "c-1 failed", PARKED_AT, parkingId = PARKING_ID))
        }
    }

    fun answer(column: OperatorColumn): OperatorAnswer {
        val before = entry()
        val answer = client.post().uri(column.path).header("Content-Type", "application/json")
            .bodyValue("{${bodyOf(column)}}").answer()
        val reached = when (column) {
            OperatorColumn.LIST -> listed(answer)
            else -> answer.status != NOT_FOUND && answer.status != FORBIDDEN
        }
        if (reached) {
            check(answer.status in setOf(OK, ACCEPTED)) { "$column answered ${answer.status}: ${answer.body}" }
            check(asked.toSet() == setOf("$REF")) { "$column was authorized on $asked." }
            if (!case.reads && column.changes) {
                checkTellsNothing(column, answer)
            }
            return OperatorAnswer.REACHED
        }
        check(asked.isEmpty()) { "$column asked the authorizer of an aggregate its caller does not reach: $asked." }
        check(entry() == before) { "$column changed the entry of an aggregate its caller does not reach." }
        if (answer.status == FORBIDDEN) {
            check(answer.body!!["code"].asString() == "wow.auth.forbidden") {
                "$column answered 403 without wow.auth.forbidden: ${answer.body}"
            }
            return OperatorAnswer.FORBIDDEN
        }
        return OperatorAnswer.NOT_THERE
    }

    /**
     * Checks that [column]'s [answer] tells a caller that may change the cart, and not read it, nothing of what its
     * entry holds: a mark and a spec, which answer the entry, answer 200 with what the request named it by alone.
     */
    private fun checkTellsNothing(column: OperatorColumn, answer: Answer) {
        val payload = answer.body?.toString().orEmpty()
        check(listOf("c-1 failed", "fromVersion", "failedAt", "parkingId", PARKING_ID).none { it in payload }) {
            "$column leaked entry details to a write-only caller: $payload"
        }
        if (column == OperatorColumn.MARK_RECOVERABLE || column == OperatorColumn.APPLY_RETRY_SPEC) {
            check(answer.status == OK) { "$column answered ${answer.status}: $payload" }
            check(answer.body!!.propertyNames().toSet() == setOf("subscription", "aggregate")) {
                "$column answered a write-only caller more, or less, than the entry's name: $payload"
            }
        }
    }

    private fun listed(answer: Answer): Boolean {
        check(answer.status == OK) { "The listing answered ${answer.status}: ${answer.body}" }
        val body = answer.body!!
        check(body["next"].isNull) { "The listing tells of an entry past its end: ${body["next"]}." }
        return body["entries"].toList().any { it["aggregate"]["id"].asString() == CART }
    }

    private fun entry(): ParkedAggregate? = runBlocking { ledger.parked(SubscriptionId(CONTEXT, NAME), REF) }

    private fun bodyOf(column: OperatorColumn): String {
        val cart = """"context":"$CONTEXT","aggregate":"cart","tenantId":"$TENANT","id":"$CART""""
        return when (column) {
            OperatorColumn.LIST -> ""
            OperatorColumn.FIRE_TIMER -> """$cart,"key":"remind""""
            else -> """"subscription":"$CONTEXT.$NAME",$cart${column.members}"""
        }
    }

    /** The query API of a node that does not serve the cart: it reads the cart where it lies, by the case's policy. */
    private fun queriesOf(case: OperatorCase): NodeQueryApi? {
        if (case.served) return null
        val storage = InMemoryQueryStorage()
        val engine = QueryEngine.Builder(manifest)
            .snapshots(QueryBindings<AggregateType> { type -> storage.binding(type) })
            .accessPolicies(
                listOfNotNull(case.access),
                { state -> if (state == Cart::class.java) listOf(cartType) else emptyList() },
            )
            .build()
        return InProcessQueryApi(engine, ReadModels.NONE, CommittedStateReads { reads })
    }

    private fun cartIn(scope: Scope) = EventStreamRecord(
        ref = REF,
        version = 1,
        commandId = "seed-1",
        requestId = "seed-1",
        commandType = "shop.cart.AddItem",
        commitTime = 1000L,
        events = listOf(EventCodec().encode(cartModel, ItemAdded("pear", 1))),
        scope = scope,
    )

    private companion object {
        const val NAME = "CartProjector.onAdded"
        const val OK = 200
        const val ACCEPTED = 202
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        val REF = cartType.ref(TENANT, CART)
    }
}

/** When the cart of every case parked, and as which parking. */
private const val PARKED_AT = 1_700_000_000_000L
private const val PARKING_ID = "park-1"
