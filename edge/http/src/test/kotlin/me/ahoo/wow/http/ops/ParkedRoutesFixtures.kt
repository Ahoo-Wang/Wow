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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.Answer
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.answer
import me.ahoo.wow.http.cartManifest
import me.ahoo.wow.http.headerCallers
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.node.ListingKeys
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What the tests of the parked entries' routes share: one ledger, a node that runs every partition and one that runs
 * none over it, an authorizer that writes down what it is asked, and an operator's requests.
 */
abstract class ParkedRoutesFixtures {
    protected val type = AggregateType("shop", "cart")
    protected val log = InMemoryEventLog(partitions = 2)
    protected val ledger = InMemoryFailureLedger()
    protected val options = SubscriptionOptions(
        retry = RetryPolicy(maxAttempts = 1, initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds),
        parked = ParkedRetryOptions(ParkedRetrySpec(3, 1.hours, 1.minutes), scanInterval = 1.hours),
    )

    @Volatile
    protected var fails: (String) -> Boolean = { true }

    protected val failing = Subscription(NAME, SubscriptionFilter("shop")) {
        if (fails(it.ref.id)) error("${it.ref.id} is broken")
    }

    /** The node that runs every partition. */
    protected val owner =
        SubscriptionRuntime(GROUP, log, InMemoryCheckpointStore(), ledger, listOf(failing), options)

    /** A node that runs none: its actions are requests to the owner. */
    protected val other =
        SubscriptionRuntime(GROUP, log, InMemoryCheckpointStore(), ledger, listOf(failing), options)
    protected val actions = CopyOnWriteArrayList<Pair<String, CommandAction>>()
    protected val authorizer = CommandAuthorizer.operational { caller, action ->
        actions += caller.subject.orEmpty() to action
        if (caller.subject == "mallory") Authorization.Denied("Mallory may not.") else Authorization.Allowed
    }

    /** The routes of the node [runtime], its listings' cursors sealed with [keys]. */
    protected fun client(
        runtime: SubscriptionRuntime = other,
        decides: CommandAuthorizer? = authorizer,
        access: OpsAggregateAccess = OpsAggregateAccess.TENANTS,
        keys: ListingKeys = ListingKeys.local(),
    ): WebTestClient = WebTestClient
        .bindToRouterFunction(
            parkedRoutes(
                ParkedOps.of(listOf(runtime)),
                cartManifest(),
                decides,
                headerCallers,
                access = access,
                keys = keys,
            ) { _, _ -> null },
        )
        .build()

    @AfterEach
    fun stop(): Unit = runBlocking { owner.stop() }

    /** The members of a route's body that name [id]'s entry, of [tenant], parked by [subscription]. */
    protected fun named(id: String, tenant: String = TENANT, subscription: String = KEY): String =
        """"subscription":"$subscription","context":"shop","aggregate":"cart","tenantId":"$tenant","id":"$id""""

    protected fun WebTestClient.post(
        path: String,
        body: String? = null,
        user: String? = "alice",
        json: Boolean = true,
        untyped: Boolean = false,
    ) = post().uri(path).headers {
        if (user != null) it.set("X-User", user)
        if (!untyped) it.set("Content-Type", if (json) "application/json" else "text/plain")
    }.let { if (body == null) it else it.bodyValue(body.toByteArray()) }.answer()

    /** [action] on [id]'s entry, [members] beside the ones that name it. */
    protected fun WebTestClient.act(
        action: String,
        id: String,
        members: String = "",
        user: String? = "alice",
        tenant: String = TENANT,
        subscription: String = KEY,
    ): Answer = post(
        "${OpsPaths.PARKED}/$action",
        "{${named(id, tenant, subscription)}${if (members.isEmpty()) "" else ",$members"}}",
        user,
    )

    /** One entry. */
    protected fun WebTestClient.read(
        id: String,
        user: String? = "alice",
        tenant: String = TENANT,
        subscription: String = KEY,
    ): Answer = act(OpsPaths.ENTRY, id, user = user, tenant = tenant, subscription = subscription)

    /** A page of the entries, [members] its body's. */
    protected fun WebTestClient.list(members: String = "", user: String? = "alice"): Answer =
        post("${OpsPaths.PARKED}/${OpsPaths.LIST}", "{$members}", user)

    /** The ids of the entries a page shows. */
    protected fun Answer.ids(): List<String> = body!!["entries"].toList().map { it["aggregate"]["id"].asString() }

    /** Parks [id] as [parkingId]. */
    protected suspend fun park(id: String, version: Int = 1, parkingId: String = parkingOf(id)) {
        ledger.replace(
            null,
            ParkedAggregate.of(ID, type.ref(TENANT, id), 0, version, "$id failed", FAILED_AT, parkingId = parkingId),
        )
    }

    /** The parking [park] gives [id]. */
    protected fun parkingOf(id: String): String = "park-$id"

    /** The member of an action's body that names the parking [parkingId]. */
    protected fun names(parkingId: String): String = """"parkingId":"$parkingId""""

    protected suspend fun append(id: String) {
        val stream = EventStreamRecord(
            type.ref(TENANT, id),
            1,
            "c-$id",
            "r-$id",
            "shop.cart.Act",
            0L,
            listOf(EventRecord("shop.cart.Added", 1, "{}")),
            Scope.NONE,
        )
        (log.append(stream) as AppendOutcome.Committed).position.assert().isNotNull()
    }

    protected fun Answer.assertMalformed() {
        status.assert().isEqualTo(400)
        body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
    }

    protected suspend fun eventually(condition: suspend () -> Boolean) {
        withTimeout(10.seconds) {
            while (!condition()) {
                delay(5)
            }
        }
    }

    protected companion object {
        val GROUP = testGroup("group")
        const val NAME = "CartProjector.onAdded"
        const val KEY = "shop.$NAME"
        val ID = SubscriptionId("shop", NAME)
        const val FAILED_AT = 1_700_000_000_000L
    }
}
