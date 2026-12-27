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
import me.ahoo.wow.api.aggregate.AggregateIdLimits
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.http.Answer
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.NOT_JSON
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.announce
import me.ahoo.wow.http.answer
import me.ahoo.wow.http.cartManifest
import me.ahoo.wow.http.headerCallers
import me.ahoo.wow.http.servingOnNetty
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.node.ParkedKey
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.timer.TimerLoop
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.runtime.timer.TimerRunner
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Suppress("LargeClass")
class ParkedRoutesTest {
    private val type = AggregateType("shop", "cart")
    private val log = InMemoryEventLog(partitions = 2)
    private val ledger = InMemoryFailureLedger()
    private val options = SubscriptionOptions(
        retry = RetryPolicy(maxAttempts = 1, initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds),
        parked = ParkedRetryOptions(ParkedRetrySpec(3, 1.hours, 1.minutes), scanInterval = 1.hours),
    )
    private val failing = Subscription(NAME, SubscriptionFilter("shop")) { error("${it.ref.id} is broken") }

    /** The node that runs every partition. */
    private val owner = SubscriptionRuntime(GROUP, log, InMemoryCheckpointStore(), ledger, listOf(failing), options)

    /** A node that runs none: its actions are requests to the owner. */
    private val other = SubscriptionRuntime(GROUP, log, InMemoryCheckpointStore(), ledger, listOf(failing), options)
    private val actions = CopyOnWriteArrayList<Pair<String, CommandAction>>()
    private val authorizer = CommandAuthorizer.operational { caller, action ->
        actions += caller.subject.orEmpty() to action
        if (caller.subject == "mallory") Authorization.Denied("Mallory may not.") else Authorization.Allowed
    }

    private fun client(runtime: SubscriptionRuntime): WebTestClient = WebTestClient
        .bindToRouterFunction(
            parkedRoutes(ParkedOps.of(listOf(runtime)), cartManifest(), authorizer, headerCallers) { _, _ -> null }
        )
        .build()

    @AfterEach
    fun stop(): Unit = runBlocking { owner.stop() }

    /** The members of a route's body that name [id]'s entry, of [tenant], parked by [subscription]. */
    private fun named(id: String, tenant: String = TENANT, subscription: String = KEY): String =
        """"subscription":"$subscription","context":"shop","aggregate":"cart","tenantId":"$tenant","id":"$id""""

    private fun WebTestClient.post(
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
    private fun WebTestClient.act(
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
    private fun WebTestClient.read(
        id: String,
        user: String? = "alice",
        tenant: String = TENANT,
        subscription: String = KEY,
    ): Answer = act(OpsPaths.ENTRY, id, user = user, tenant = tenant, subscription = subscription)

    /** A page of the entries, [members] its body's. */
    private fun WebTestClient.list(members: String = "", user: String? = "alice"): Answer =
        post("${OpsPaths.PARKED}/${OpsPaths.LIST}", "{$members}", user)

    private suspend fun park(id: String, version: Int = 1) {
        ledger.replace(
            null,
            ParkedAggregate(SubscriptionId("shop", NAME), type.ref(TENANT, id), 0, version, "$id failed", FAILED_AT),
        )
    }

    private suspend fun append(id: String) {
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

    @Test
    fun `the operator's actions and read are the operational commands, and nothing else is one of them`() {
        listOf(OpsCommands.RETRY, OpsCommands.SKIP, OpsCommands.MARK_RECOVERABLE, OpsCommands.APPLY_RETRY_SPEC)
            .forEach { OpsCommands.typeOf(it).name.assert().isEqualTo(it) }
        OpsCommands.typeOf(OpsPaths.READ).name.assert().isEqualTo(Ledger.READ)
        assertThrows<IllegalArgumentException> { OpsCommands.typeOf("wow.lifecycle.DeleteAggregate") }
            .message.assert().contains("no operational command")
    }

    @Test
    fun `entries are listed in pages and read one at a time`(): Unit = runBlocking {
        listOf("b", "a", "c").forEach { park(it) }
        val client = client(other)
        val first = client.list(""""limit":2""")
        first.status.assert().isEqualTo(200)
        first.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }.assert().containsExactly("a", "b")
        val next = first.body!!["next"].asString()
        next.assert().isEqualTo(encodeCursor(ParkedKey(ID, type.ref(TENANT, "b"))))
        val second = client.list(""""subscription":"$KEY","after":"$next"""")
        second.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }.assert().containsExactly("c")
        second.body!!["next"].isNull.assert().isTrue()

        val one = client.read("a")
        one.status.assert().isEqualTo(200)
        val body = one.body!!
        "subscription service group".split(' ').map { body[it].asString() }.assert().containsExactly(KEY, "", "group")
        body["aggregate"]["context"].asString().assert().isEqualTo("shop")
        body["aggregate"]["name"].asString().assert().isEqualTo("cart")
        body["aggregate"]["tenantId"].asString().assert().isEqualTo(TENANT)
        body["fromVersion"].asInt().assert().isEqualTo(1)
        body["reason"].asString().assert().isEqualTo("a failed")
        body["failedAt"].asLong().assert().isEqualTo(FAILED_AT)
        body["retries"].asInt().assert().isEqualTo(0)
        body["lastRetryAt"].isNull.assert().isTrue()
        body["retrySpec"]["maxRetries"].asInt().assert().isEqualTo(3)
        body["retrySpec"]["initialBackoff"].asString().assert().isEqualTo("PT1H")
        body["retrySpec"]["claimTtl"].asString().assert().isEqualTo("PT1M")
        body["retrySpec"]["applied"].asBoolean().assert().isFalse()
        body["recoverable"].asString().assert().isEqualTo("unknown")
        body["status"].asString().assert().isEqualTo("scheduled")
        body["nextRetryAt"].asLong().assert().isEqualTo(FAILED_AT + 1.hours.inWholeMilliseconds)

        client.read("absent").status.assert().isEqualTo(404)
        client.list(user = null).status.assert().isEqualTo(401)
        // Reads are authorized as wow.ledger.Read on each entry's aggregate (review R2.3-9).
        actions.map { it.second.type.name }.toSet().assert().containsExactly(OpsPaths.READ)
        actions.first().second.ref.assert().isEqualTo(type.ref(TENANT, "a"))
        val hidden = client.list(""""limit":2""", user = "mallory")
        hidden.status.assert().isEqualTo(200)
        hidden.body!!["entries"].toList().assert().isEmpty()
        val refused = client.read("a", user = "mallory")
        refused.status.assert().isEqualTo(403)
        refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
    }

    @Test
    fun `a body announced past the codecs' limit is refused from its Content-Length, the same 413 problem (#7001)`() {
        val path = "${OpsPaths.PARKED}/${OpsPaths.LIST}"
        val read = client(other).post(path, """{"subscription":"${"a".repeat(300 * 1024)}"}""")
        read.status.assert().isEqualTo(413)
        val routes =
            parkedRoutes(ParkedOps.of(listOf(other)), cartManifest(), authorizer, headerCallers) { _, _ -> null }
        val announced = servingOnNetty(routes) { announce(it, path) }
        announced.statusLine.assert().startsWith("HTTP/1.1 413")
        HttpJson.mapper.readTree(announced.body).assert().isEqualTo(read.body)
    }

    @Test
    fun `a listing or an entry its body does not name rightly is refused, and a blank listing is the first page`(): Unit =
        runBlocking {
            listOf("b", "a", "c").forEach { park(it) }
            val client = client(other)
            // A cursor this listing did not write is the body's, as every other member that does not read (#8636).
            client.list(""""after":"bm90LWEtY3Vyc29y"""").let {
                it.assertMalformed()
                it.body!!["detail"].asString().assert().isEqualTo("after is not a cursor of this listing.")
            }
            // A 6-part cursor whose fields fail SubscriptionId/AggregateType validation is also malformed.
            val invalidParts = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(" \u0000\u0000\u0000\u0000\u0000".toByteArray())
            client.list(""""after":"$invalidParts"""").assertMalformed()
            client.list(""""limit":0""").status.assert().isEqualTo(400)
            client.list(""""limit":"x"""").status.assert().isEqualTo(400)
            client.list(""""after":1""").status.assert().isEqualTo(400)
            // A listing's body may be left out, or its members blank or null: the first page of every subscription.
            client.post("${OpsPaths.PARKED}/${OpsPaths.LIST}").status.assert().isEqualTo(200)
            client.list(""""subscription":"","after":"","limit":null""").body!!["entries"].toList()
                .map { it["aggregate"]["id"].asString() }.assert().containsExactly("a", "b", "c")
            // A subscription is named <context>.<name>, as the configuration keys it.
            client.list(""""subscription":"nodot"""").status.assert().isEqualTo(400)
            client.read("a", subscription = "nodot").status.assert().isEqualTo(400)
            // The body names the entry, each member a string.
            client.post("${OpsPaths.PARKED}/${OpsPaths.ENTRY}", """{"subscription":"$KEY","context":"shop"}""")
                .let {
                    it.assertMalformed()
                    it.body!!["detail"].asString().assert().contains("aggregate is missing")
                }
            val numbered = """{"subscription":"$KEY","context":"shop","aggregate":"cart","tenantId":"$TENANT","id":1}"""
            client.post("${OpsPaths.PARKED}/${OpsPaths.ENTRY}", numbered).assertMalformed()
            // A null member is a missing one; a blank tenant names no aggregate.
            client.post("${OpsPaths.PARKED}/${OpsPaths.ENTRY}", numbered.replace("\"id\":1", "\"id\":null"))
                .body!!["detail"].asString().assert().contains("id is missing")
            client.read("a", tenant = " ").assertMalformed()
        }

    @Test
    fun `an entry of the longest tenant and id is read, retried and skipped by routes whose paths hold no data`(): Unit =
        runBlocking {
            // A tenant of 256 characters that percent-encode to nine each, and the longest id the rules allow, 256
            // characters of two bytes each (#6626, #6628): no path holds them.
            val tenant = "租".repeat(256)
            val id = "é".repeat(AggregateIdLimits.MAX_LENGTH)
            ledger.replace(
                null,
                ParkedAggregate(SubscriptionId("shop", NAME), type.ref(tenant, id), 0, 1, "failed", FAILED_AT),
            )
            val client = client(other)
            val admin = "root"
            fun act(action: String, members: String = "") = client.post().uri("${OpsPaths.PARKED}/$action")
                .headers {
                    it.set("X-User", admin)
                    it.set("X-Admin", "true")
                    it.set("Content-Type", "application/json")
                }.bodyValue("{${named(id, tenant)}${if (members.isEmpty()) "" else ",$members"}}").answer()
            val read = act(OpsPaths.ENTRY)
            read.status.assert().isEqualTo(200)
            read.body!!["aggregate"]["tenantId"].asString().assert().isEqualTo(tenant)
            read.body!!["aggregate"]["id"].asString().assert().isEqualTo(id)
            act(OpsPaths.RETRY).status.assert().isEqualTo(202)
            act(OpsPaths.SKIP, """"failedAt":$FAILED_AT""").status.assert().isEqualTo(202)
            actions.map { it.second.ref }.toSet().assert().containsExactly(type.ref(tenant, id))
        }

    @Test
    fun `retry and skip run on the owner and are requests elsewhere`(): Unit = runBlocking {
        park("gone")
        append("x")
        owner.start(setOf(0, 1))
        eventually { ledger.parked(SubscriptionId("shop", NAME), type.ref(TENANT, "x")) != null }
        val local = client(owner)

        // Nothing of "gone" is in the log: retrying it handles nothing and resolves it.
        val resolved = local.act(OpsPaths.RETRY, "gone")
        resolved.status.assert().isEqualTo(200)
        resolved.body!!["outcome"].asString().assert().isEqualTo("resolved")
        resolved.body!!.has("entry").assert().isFalse()
        val parked = local.act(OpsPaths.RETRY, "x")
        parked.status.assert().isEqualTo(200)
        parked.body!!["outcome"].asString().assert().isEqualTo("parked")
        parked.body!!["entry"]["reason"].asString().assert().isEqualTo("java.lang.IllegalStateException")

        val remote = client(other)
        val requested = remote.act(OpsPaths.RETRY, "x")
        requested.status.assert().isEqualTo(202)
        requested.body!!["outcome"].asString().assert().isEqualTo("requested")
        requested.body!!["entry"]["request"].asString().assert().isEqualTo("retry")
        // A skip names the parking it discards; without it the skip is refused.
        val x = """"failedAt":${ledger.parked(SubscriptionId("shop", NAME), type.ref(TENANT, "x"))!!.failedAt}"""
        remote.act(OpsPaths.SKIP, "x").assertMalformed()
        remote.act(OpsPaths.SKIP, "x", x).body!!["entry"]["request"].asString().assert().isEqualTo("skip")
        ledger.parked(
            SubscriptionId("shop", NAME),
            type.ref(TENANT, "x")
        )!!.request.assert().isEqualTo(LedgerRequest.SKIP)

        val skipped = local.act(OpsPaths.SKIP, "x", x)
        skipped.status.assert().isEqualTo(200)
        skipped.body!!["outcome"].asString().assert().isEqualTo("resolved")
        local.act(OpsPaths.SKIP, "x", x).status.assert().isEqualTo(404)
        local.act(OpsPaths.RETRY, "x").status.assert().isEqualTo(404)

        actions.map { it.second.type.name }.assert().containsExactly(
            OpsCommands.RETRY,
            OpsCommands.RETRY,
            OpsCommands.RETRY,
            // Authorized, then refused for naming no parking.
            OpsCommands.SKIP,
            OpsCommands.SKIP,
            OpsCommands.SKIP,
            OpsCommands.SKIP,
            OpsCommands.RETRY,
        )
        actions.first().second.ref.assert().isEqualTo(type.ref(TENANT, "gone"))
        actions.first().second.scope.assert().isEqualTo(Scope("alice"))
    }

    @Test
    fun `a retry or a skip naming another parking than the entry's is refused as stale`(): Unit = runBlocking {
        park("a")
        val client = client(other)
        val failedAt = ledger.parked(SubscriptionId("shop", NAME), type.ref(TENANT, "a"))!!.failedAt
        listOf(OpsPaths.RETRY, OpsPaths.SKIP).forEach { action ->
            val stale = client.act(action, "a", """"failedAt":${failedAt - 1}""")
            stale.status.assert().isEqualTo(409)
            stale.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.LEDGER_STALE)
            client.act(action, "a", """"failedAt":"yesterday"""").assertMalformed()
        }
        ledger.parked(SubscriptionId("shop", NAME), type.ref(TENANT, "a"))!!.request.assert().isNull()
        // The parking the operator saw: acted on, here a request to the owner.
        val requested = client.act(OpsPaths.SKIP, "a", """"failedAt":$failedAt""")
        requested.status.assert().isEqualTo(202)
        ledger.parked(
            SubscriptionId("shop", NAME),
            type.ref(TENANT, "a")
        )!!.request.assert().isEqualTo(LedgerRequest.SKIP)
    }

    @Test
    fun `a mark or a spec naming another parking than the entry's is refused as stale, and changes nothing`(): Unit =
        runBlocking {
            park("a")
            val client = client(other)
            val ref = type.ref(TENANT, "a")
            val before = ledger.parked(SubscriptionId("shop", NAME), ref)!!
            val bodies = mapOf(
                OpsPaths.MARK_RECOVERABLE to "\"recoverable\":\"unrecoverable\"",
                OpsPaths.APPLY_RETRY_SPEC to "\"maxRetries\":0",
            )
            bodies.forEach { (action, body) ->
                val stale = client.act(action, "a", "$body,\"failedAt\":${before.failedAt - 1}")
                stale.status.assert().isEqualTo(409)
                stale.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.LEDGER_STALE)
            }
            ledger.parked(SubscriptionId("shop", NAME), ref).assert().isEqualTo(before)
            bodies.forEach { (action, body) ->
                client.act(action, "a", "$body,\"failedAt\":${before.failedAt}").status.assert().isEqualTo(200)
            }
            ledger.parked(SubscriptionId("shop", NAME), ref)!!.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        }

    @Test
    fun `parked timers are listed, retried and skipped by an operator`(): Unit = runBlocking {
        val timers = InMemoryTimerStore()
        val loop = TimerLoop(TimerOptions(), Clock.systemUTC())
        val runner = TimerRunner("shop", timers, ledger, { TimerOutcomes.COMMITTED }, loop)
        val client = WebTestClient
            .bindToRouterFunction(
                parkedRoutes(
                    ParkedOps.of(listOf(owner), mapOf(runner to (owner to 2))),
                    cartManifest(),
                    authorizer,
                    headerCallers,
                ) { _, _ -> null },
            )
            .build()
        try {
            parkTimer(timers, "pay", "t-1")
            parkTimer(timers, "remind", "t-2")
            val subscription = "shop.${TimerOptions.PARKED_SUBSCRIPTION}"
            val listed = client.list(""""subscription":"$subscription"""")
            listed.status.assert().isEqualTo(200)
            listed.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }.assert()
                .containsExactly("t-1", "t-2")
            val one = client.read("t-1", subscription = subscription)
            one.status.assert().isEqualTo(200)
            one.body!!["reason"].asString().assert().isEqualTo("pay: down")
            // Nothing retries a parked timer: it waits for an operator.
            one.body!!["status"].asString().assert().isEqualTo("exhausted")

            val retried = client.act(OpsPaths.RETRY, "t-1", subscription = subscription)
            retried.status.assert().isEqualTo(200)
            retried.body!!["outcome"].asString().assert().isEqualTo("resolved")
            timers.find(type.ref(TENANT, "o-1"), "pay")!!.status.assert().isEqualTo(TimerStatus.PENDING)
            val parkedAt = client.read("t-2", subscription = subscription).body!!["failedAt"].asLong()
            val skipped = client.act(OpsPaths.SKIP, "t-2", """"failedAt":$parkedAt""", subscription = subscription)
            skipped.status.assert().isEqualTo(200)
            skipped.body!!["outcome"].asString().assert().isEqualTo("resolved")
            val remind = timers.find(type.ref(TENANT, "o-1"), "remind")!!
            remind.status.assert().isEqualTo(TimerStatus.CANCELLED)
            remind.outcome.assert().isEqualTo(TimerOutcomes.SKIPPED)
            client.list(""""subscription":"$subscription"""").body!!["entries"].toList().assert().isEmpty()
            client.act(OpsPaths.RETRY, "t-1", subscription = subscription).status.assert().isEqualTo(404)
        } finally {
            loop.close()
        }
    }

    /** A timer of an aggregate's, [key], parked after its attempts, its [target]'s entry in the ledger. */
    private suspend fun parkTimer(timers: InMemoryTimerStore, key: String, target: String) {
        val owner = type.ref(TENANT, "o-1")
        val timer = Timer(
            id = "$owner#$key@1",
            owner = owner,
            key = key,
            version = 1,
            partition = 0,
            rule = ScheduleRule.At(FAILED_AT),
            dueAt = FAILED_AT,
            target = type.ref(TENANT, target),
            commandType = "shop.cart.Remind",
            body = "{}",
        )
        timers.put(timer).assert().isTrue()
        val parked = timer.copyWith(status = TimerStatus.PARKED, attempts = 10, outcome = "down")
        timers.settle(listOf(TimerChange(timer, parked))).assert().containsExactly(true)
        ledger.replace(
            null,
            ParkedAggregate(
                SubscriptionId("shop", TimerOptions.PARKED_SUBSCRIPTION),
                timer.target,
                0,
                1,
                "$key: down",
                FAILED_AT,
            ),
        )
    }

    @Test
    fun `an operator marks an entry recoverable or not`(): Unit = runBlocking {
        park("a")
        val client = client(other)
        val marked = client.act(OpsPaths.MARK_RECOVERABLE, "a", """"recoverable":"unrecoverable"""")
        marked.status.assert().isEqualTo(200)
        marked.body!!["recoverable"].asString().assert().isEqualTo("unrecoverable")
        marked.body!!["status"].asString().assert().isEqualTo("unrecoverable")
        marked.body!!["nextRetryAt"].isNull.assert().isTrue()
        ledger.parked(
            SubscriptionId("shop", NAME),
            type.ref(TENANT, "a")
        )!!.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)

        val mark = "${OpsPaths.PARKED}/${OpsPaths.MARK_RECOVERABLE}"
        client.act(OpsPaths.MARK_RECOVERABLE, "a", """"recoverable":"maybe"""").assertMalformed()
        client.act(OpsPaths.MARK_RECOVERABLE, "a").assertMalformed()
        client.post(mark, """{}""").assertMalformed()
        client.post(mark, null).assertMalformed()
        client.act(OpsPaths.MARK_RECOVERABLE, "a", """"recoverable":1""").assertMalformed()
        client.post(mark, "[]").assertMalformed()
        client.post(mark, "{").assertMalformed()
        val recoverable = """"recoverable":"recoverable""""
        client.post(mark, "{${named("a")},$recoverable}", json = false).status.assert().isEqualTo(415)
        // D485 ⑪: a body with no Content-Type at all is no way past it.
        client.post(mark, "{${named("a")},$recoverable}", untyped = true).status.assert().isEqualTo(415)
        client.act(OpsPaths.MARK_RECOVERABLE, "absent", recoverable).status.assert().isEqualTo(404)
        actions.map { it.second.type.name }.toSet().assert().containsExactly(OpsCommands.MARK_RECOVERABLE)
    }

    @Test
    fun `an operator applies a retry spec, the members left out kept`(): Unit = runBlocking {
        park("a")
        val client = client(other)
        fun apply(members: String = "") = client.act(OpsPaths.APPLY_RETRY_SPEC, "a", members)
        val applied = apply(""""maxRetries":5,"initialBackoff":"10s"""")
        applied.status.assert().isEqualTo(200)
        applied.body!!["retrySpec"]["maxRetries"].asInt().assert().isEqualTo(5)
        applied.body!!["retrySpec"]["initialBackoff"].asString().assert().isEqualTo("PT10S")
        applied.body!!["retrySpec"]["claimTtl"].asString().assert().isEqualTo("PT1M")
        applied.body!!["retrySpec"]["applied"].asBoolean().assert().isTrue()
        applied.body!!["nextRetryAt"].asLong().assert().isEqualTo(FAILED_AT + 10_000)
        ledger.parked(SubscriptionId("shop", NAME), type.ref(TENANT, "a"))!!.retrySpec.assert()
            .isEqualTo(ParkedRetrySpec(5, 10.seconds, 1.minutes))

        // The durations the ops context's ApplyRetrySpec and the configuration take: the short forms, ISO-8601, zero.
        apply(""""initialBackoff":"3m","claimTtl":"PT2M"""").body!!["retrySpec"].let {
            it["initialBackoff"].asString().assert().isEqualTo("PT3M")
            it["claimTtl"].asString().assert().isEqualTo("PT2M")
            it["maxRetries"].asInt().assert().isEqualTo(5)
        }
        apply(""""initialBackoff":"0s","claimTtl":"500ms"""").body!!["retrySpec"].let {
            it["initialBackoff"].asString().assert().isEqualTo("PT0S")
            it["claimTtl"].asString().assert().isEqualTo("PT0.500S")
        }
        val none = apply(""""maxRetries":0""").body!!
        none["status"].asString().assert().isEqualTo("exhausted")
        apply().status.assert().isEqualTo(200)

        apply(""""maxRetries":-1""").assertMalformed()
        apply(""""maxRetries":"5"""").assertMalformed()
        apply(""""initialBackoff":"soon"""").assertMalformed()
        apply(""""initialBackoff":-1""").assertMalformed()
        // One body shape: a bare number of seconds, as 9.x took it, is not a duration.
        apply(""""initialBackoff":180""").assertMalformed()
        apply(""""initialBackoff":"-1m"""").assertMalformed()
        apply(""""claimTtl":true""").assertMalformed()
        client.act(OpsPaths.APPLY_RETRY_SPEC, "absent").status.assert().isEqualTo(404)
    }

    @Test
    fun `the actions are authenticated and authorized`(): Unit = runBlocking {
        park("a")
        val client = client(other)
        val denied = client.act(OpsPaths.SKIP, "a", user = "mallory")
        denied.status.assert().isEqualTo(403)
        denied.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        denied.body!!["detail"].asString().assert().isEqualTo("Mallory may not.")
        ledger.parked(SubscriptionId("shop", NAME), type.ref(TENANT, "a"))!!.request.assert().isNull()
        actions.single().first.assert().isEqualTo("mallory")

        val anonymous = client.act(OpsPaths.RETRY, "a", user = null)
        anonymous.status.assert().isEqualTo(401)
        anonymous.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_UNAUTHENTICATED)
        client.post().uri("${OpsPaths.PARKED}/${OpsPaths.RETRY}")
            .header("X-User", "alice").header("Accept", "text/html").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{${named("a")}}").answer().status.assert().isEqualTo(406)
        // Without an authorizer every action is refused, never allowed by default (review A3-3).
        val unauthorized = WebTestClient
            .bindToRouterFunction(
                parkedRoutes(ParkedOps.of(listOf(other)), cartManifest(), null, headerCallers) { _, _ -> null }
            )
            .build()
        val refused = unauthorized.act(OpsPaths.RETRY, "a")
        refused.status.assert().isEqualTo(403)
        refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        refused.body!!["detail"].asString().assert().contains("no CommandAuthorizer")
        // Nor is any read (review R2.3-9).
        unauthorized.read("a").status.assert().isEqualTo(403)
        val list = unauthorized.list()
        list.status.assert().isEqualTo(403)
        list.body!!["detail"].asString().assert().contains("no CommandAuthorizer")
        ledger.parked(SubscriptionId("shop", NAME), type.ref(TENANT, "a"))!!.request.assert().isNull()
    }

    @Test
    fun `a caller sees and acts on its own tenant's entries alone, a cross-scope caller on every tenant's`(): Unit =
        runBlocking {
            park("a")
            ledger.replace(
                null,
                ParkedAggregate(SubscriptionId("shop", NAME), type.ref("other", "b"), 0, 1, "b failed", FAILED_AT),
            )
            ledger.replace(
                null,
                ParkedAggregate(SubscriptionId("shop", NAME), type.ref("other", "c"), 0, 1, "c failed", FAILED_AT),
            )
            val client = client(other)
            val listed = client.list(""""limit":1""")
            listed.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }.assert().containsExactly("a")
            // The page is full, and nothing after it is the caller's: the other tenant's entries are not told of.
            listed.body!!["next"].isNull.assert().isTrue()
            val past = encodeCursor(ParkedKey(ID, type.ref(TENANT, "a")))
            client.list(""""after":"$past"""").body!!["entries"].toList().assert().isEmpty()
            client.read("b", tenant = "other").status.assert().isEqualTo(404)
            listOf(OpsPaths.RETRY, OpsPaths.SKIP).forEach { action ->
                client.act(action, "b", tenant = "other").status.assert().isEqualTo(404)
            }
            client.act(OpsPaths.MARK_RECOVERABLE, "b", """"recoverable":"unrecoverable"""", tenant = "other")
                .status.assert().isEqualTo(404)
            client.act(OpsPaths.APPLY_RETRY_SPEC, "b", """"maxRetries":0""", tenant = "other").status.assert()
                .isEqualTo(404)
            ledger.parked(SubscriptionId("shop", NAME), type.ref("other", "b"))!!.let {
                it.request.assert().isNull()
                it.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
                it.retrySpec.assert().isNull()
            }
            // Refused before it is authorized: the authorizer never hears of another tenant's entry.
            actions.map { it.second.ref.tenantId }.toSet().assert().containsExactly(TENANT)

            val admin = client.post().uri("${OpsPaths.PARKED}/${OpsPaths.LIST}")
                .headers {
                    it.set("X-User", "root")
                    it.set("X-Admin", "true")
                    it.set("Content-Type", "application/json")
                }.bodyValue("""{"limit":10}""").answer()
            admin.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }.assert()
                .containsExactly("a", "b", "c")
            client.post().uri("${OpsPaths.PARKED}/${OpsPaths.SKIP}")
                .headers {
                    it.set("X-User", "root")
                    it.set("X-Admin", "true")
                    it.set("Content-Type", "application/json")
                }.bodyValue("""{${named("b", "other")},"failedAt":$FAILED_AT}""").answer()
                .status.assert().isEqualTo(202)
        }

    @Test
    fun `a ledger that is unavailable is a problem the client retries after a while (R2_3-8)`() {
        val down = object : FailureLedger by ledger {
            override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
                row(subscription, ref)?.takeIf { it.parked }

            override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
                throw StorageUnavailableException(
                    "The Elasticsearch index [wow_orders_v1] has no active primary shard.",
                )
        }
        val broken = SubscriptionRuntime(GROUP, log, InMemoryCheckpointStore(), down, listOf(failing), options)
        val answer = WebTestClient
            .bindToRouterFunction(
                parkedRoutes(ParkedOps.of(listOf(broken)), cartManifest(), authorizer, headerCallers) { _, _ -> null }
            )
            .build()
            .read("a")
        answer.status.assert().isEqualTo(503)
        answer.contentType.assert().contains("problem+json")
        answer.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
        // The code's title, the same for every occurrence, never the status's reason phrase (#7063).
        answer.body["title"].asString().assert().isEqualTo("Storage unavailable")
        answer.body["detail"].asString().assert().isEqualTo("The storage is unavailable.")
        answer.headers.getFirst("Retry-After").assert().isEqualTo("1")
    }

    @Test
    fun `malformed parked request bodies never echo raw tokens in problem detail (#8115)`() {
        val secret = "secret12a4"
        val runtime = SubscriptionRuntime(GROUP, log, InMemoryCheckpointStore(), ledger, listOf(failing), options)
        val routes =
            parkedRoutes(ParkedOps.of(listOf(runtime)), cartManifest(), authorizer, headerCallers) { _, _ -> null }
        val client = WebTestClient.bindToRouterFunction(routes).build()
        val badJson = client.post().uri("${OpsPaths.PARKED}/${OpsPaths.LIST}")
            .headers {
                it.set("X-User", "alice")
                it.set("X-Tenant", TENANT)
                it.set("Content-Type", "application/json")
            }.bodyValue("""{$secret""").answer()
        badJson.assertMalformed()
        badJson.body!!["detail"].asString().assert().contains("The body is not JSON").doesNotContain(secret)

        val nonString = client.post().uri("${OpsPaths.PARKED}/${OpsPaths.LIST}")
            .headers {
                it.set("X-User", "alice")
                it.set("X-Tenant", TENANT)
                it.set("Content-Type", "application/json")
            }.bodyValue("""{"subscription":{"secret":"$secret"}}""").answer()
        nonString.assertMalformed()
        NOT_JSON.forEach { (body, detail) ->
            val refused = client.post().uri("${OpsPaths.PARKED}/${OpsPaths.LIST}")
                .headers {
                    it.set("X-User", "alice")
                    it.set("X-Tenant", TENANT)
                    it.set("Content-Type", "application/json")
                }.bodyValue(body).answer()
            refused.assertMalformed()
            refused.body!!["detail"].asString().assert().describedAs(body).isEqualTo("The body $detail")
        }
        nonString.body!!["detail"].asString().assert().isEqualTo("subscription must be a string.")
            .doesNotContain(secret)
    }

    @Test
    fun `unauthenticated parked routes should refuse with 401 before checking content type or parsing body`() {
        val client = client(other)
        listOf(
            OpsPaths.LIST,
            OpsPaths.ENTRY,
            OpsPaths.RETRY,
            OpsPaths.SKIP,
            OpsPaths.MARK_RECOVERABLE,
            OpsPaths.APPLY_RETRY_SPEC,
        ).forEach { action ->
            val path = "${OpsPaths.PARKED}/$action"
            client.post(path, "{not-json", user = null, json = false).status.assert().isEqualTo(401)
            client.post(path, "{not-json", user = null, untyped = true).status.assert().isEqualTo(401)
            client.post(path, "{not-json", user = null, json = true).status.assert().isEqualTo(401)
        }
        // Authenticated empty-body POST without Content-Type is still refused with 415 to require CORS preflight.
        client.post("${OpsPaths.PARKED}/${OpsPaths.LIST}", body = null, untyped = true).status.assert().isEqualTo(415)
    }

    @Test
    fun `listing skips hidden entries and never emits a cursor naming an unreadable entry`(): Unit = runBlocking {
        val paymentType = AggregateType("shop", "payment")
        ledger.replace(null, ParkedAggregate(ID, paymentType.ref(TENANT, "p-secret"), 0, 1, "secret", FAILED_AT))
        park("c-1")
        park("c-2")
        val partialAuthorizer = CommandAuthorizer.operational { _, action ->
            if (action.ref.type == paymentType) Authorization.Denied("No payment access.") else Authorization.Allowed
        }
        val web = WebTestClient.bindToRouterFunction(
            parkedRoutes(
                ParkedOps.of(listOf(other)),
                cartManifest(),
                partialAuthorizer,
                headerCallers,
            ) { _, _ -> null },
        ).build()

        // First page of limit 1 returns c-1 (skipping hidden payment p-secret) and cursor never encodes p-secret.
        val first = web.list(""""limit":1""")
        first.status.assert().isEqualTo(200)
        first.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }.assert().containsExactly("c-1")
        val firstNext = first.body["next"].asString()
        String(java.util.Base64.getUrlDecoder().decode(firstNext)).assert().doesNotContain("p-secret", "payment")

        // Second page returns c-2 and next is null (no hidden trailing payment leaked).
        val second = web.list(""""limit":1,"after":"$firstNext"""")
        second.status.assert().isEqualTo(200)
        second.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }.assert().containsExactly("c-2")
        second.body["next"].isNull.assert().isTrue()

        // A caller who can read nothing gets an empty page and null next when ledger is exhausted.
        val none = client(other).list(""""limit":1""", user = "mallory")
        none.status.assert().isEqualTo(200)
        none.body!!["entries"].toList().assert().isEmpty()
        none.body["next"].isNull.assert().isTrue()
    }

    @Test
    fun `a listing that stops on entries it hides continues across nodes via a stateless cursor revealing nothing`(): Unit =
        runBlocking {
            val accountType = AggregateType("shop", "account")
            // More than one request's scan bound (1,000), all hidden before the readable entry.
            repeat(1_500) { n ->
                val hidden = accountType.ref(TENANT, "secret-${"%04d".format(n)}")
                ledger.replace(null, ParkedAggregate(ID, hidden, 0, 1, "secret", FAILED_AT))
            }
            park("c-1")
            val access = OpsAggregateAccess { _, ref, _ -> ref.type != accountType }
            fun web() = WebTestClient.bindToRouterFunction(
                parkedRoutes(
                    ParkedOps.of(listOf(other)),
                    cartManifest(),
                    authorizer,
                    headerCallers,
                    access = access,
                ) { _, _ -> null },
            ).build()
            val nodeA = web()
            val nodeB = web()

            val first = nodeA.list(""""limit":1""")
            first.status.assert().isEqualTo(200)
            first.body!!["entries"].toList().assert().isEmpty()
            val next = first.body["next"].asString()
            next.assert().startsWith("p1.")
            val decoded = String(java.util.Base64.getUrlDecoder().decode(next.removePrefix("p1.")))
            decoded.assert().doesNotContain("secret", "account", TENANT, NAME)
            decoded.assert().isEqualTo("1000")
            // The authorizer never hears of an entry whose aggregate the caller does not reach.
            actions.assert().isEmpty()

            // A different node resumes seamlessly from node A's continuation cursor and reaches c-1.
            val second = nodeB.list(""""limit":1,"after":"$next"""")
            second.status.assert().isEqualTo(200)
            second.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }.assert().containsExactly("c-1")
            second.body["next"].isNull.assert().isTrue()

            // Malformed, zero, negative, oversized, or unknown-prefix cursors are refused 400.
            fun encodeP1(payload: String) =
                "p1." + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())
            listOf(
                "p1.",
                "p1.not base64",
                encodeP1("0"),
                encodeP1("-5"),
                encodeP1("abc"),
                encodeP1("${ParkedCursors.MAX_SKIP + 1}"),
                encodeP1("10\u0000bad-key"),
                "s1." + next.removePrefix("p1."),
                "p2." + next.removePrefix("p1."),
                next.removePrefix("p1."),
            ).forEach { cursor ->
                val refused = nodeA.list(""""after":"$cursor"""")
                refused.assertMalformed()
                refused.body!!["detail"].asString().assert().describedAs(cursor)
                    .isEqualTo("after is not a cursor of this listing.")
            }
        }

    @Test
    fun `an anchored continuation cursor resumes across nodes past hidden entries without naming them`(): Unit =
        runBlocking {
            val access = OpsAggregateAccess { _, ref, _ -> !ref.id.startsWith("b-secret-") }
            val ledger2 = InMemoryFailureLedger()
            val sub2 = SubscriptionRuntime(
                testGroup("other2"),
                log,
                InMemoryCheckpointStore(),
                ledger2,
                listOf(Subscription(NAME, SubscriptionFilter("shop")) { }),
            )
            ledger2.replace(null, ParkedAggregate(ID, type.ref(TENANT, "a-0"), 0, 1, "boom", FAILED_AT))
            repeat(1_500) { n ->
                val hidden = type.ref(TENANT, "b-secret-${"%04d".format(n)}")
                ledger2.replace(null, ParkedAggregate(ID, hidden, 0, 1, "secret", FAILED_AT))
            }
            ledger2.replace(null, ParkedAggregate(ID, type.ref(TENANT, "z-1"), 0, 1, "boom", FAILED_AT))
            fun web2() = WebTestClient.bindToRouterFunction(
                parkedRoutes(
                    ParkedOps.of(listOf(sub2)),
                    cartManifest(),
                    authorizer,
                    headerCallers,
                    access = access,
                ) { _, _ -> null },
            ).build()
            val anchoredFirst = web2().list(""""limit":2""")
            anchoredFirst.status.assert().isEqualTo(200)
            val firstIds = anchoredFirst.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }
            firstIds.assert().containsExactly("a-0")
            val anchoredNext = anchoredFirst.body["next"].asString()
            anchoredNext.assert().startsWith("p1.")
            String(java.util.Base64.getUrlDecoder().decode(anchoredNext.removePrefix("p1.")))
                .assert().contains("a-0").doesNotContain("b-secret")
            val anchoredSecond = web2().list(""""limit":2,"after":"$anchoredNext"""")
            anchoredSecond.status.assert().isEqualTo(200)
            val secondIds = anchoredSecond.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }
            secondIds.assert().containsExactly("z-1")
            anchoredSecond.body["next"].isNull.assert().isTrue()
        }

    @Test
    fun `actions never return entry details or stale failedAt to a caller that may change but not read`(): Unit =
        runBlocking {
            park("w-1")
            val writeOnly = WebTestClient.bindToRouterFunction(
                parkedRoutes(
                    ParkedOps.of(listOf(other)),
                    cartManifest(),
                    authorizer,
                    headerCallers,
                    access = { _, _, write -> write },
                ) { _, _ -> null },
            ).build()

            writeOnly.read("w-1").status.assert().isEqualTo(404)
            val marked = writeOnly.act(OpsPaths.MARK_RECOVERABLE, "w-1", """"recoverable":"unrecoverable"""")
            marked.status.assert().isEqualTo(204)
            marked.body.assert().isNull()

            val applied = writeOnly.act(OpsPaths.APPLY_RETRY_SPEC, "w-1", """"maxRetries":2""")
            applied.status.assert().isEqualTo(204)
            applied.body.assert().isNull()

            val stale = writeOnly.act(OpsPaths.SKIP, "w-1", """"failedAt":1""")
            stale.status.assert().isEqualTo(409)
            stale.body!!["detail"].asString().assert().doesNotContain(FAILED_AT.toString())

            val retried = writeOnly.act(OpsPaths.RETRY, "w-1")
            retried.status.assert().isEqualTo(202)
            retried.body!!["outcome"].asString().assert().isEqualTo("requested")
            retried.body.has("entry").assert().isFalse()
            retried.body.toString().assert().doesNotContain("boom", "fromVersion", FAILED_AT.toString())
        }

    @Test
    fun `an aggregate the caller does not reach answers 404 when hidden and 403 when readable only`(): Unit =
        runBlocking {
            park("a")
            val asked = CopyOnWriteArrayList<Boolean>()
            fun web(authorizer: CommandAuthorizer?, canRead: Boolean = false) = WebTestClient.bindToRouterFunction(
                parkedRoutes(
                    ParkedOps.of(listOf(other)),
                    cartManifest(),
                    authorizer,
                    headerCallers,
                    access = { _, ref, write ->
                        asked += write
                        ref.id != "a" || (!write && canRead)
                    },
                ) { _, _ -> null },
            ).build()
            val client = web(authorizer)
            val acts = mapOf(
                OpsPaths.ENTRY to "",
                OpsPaths.RETRY to "",
                // Refused for what it names before what it leaves out is told: a skip takes its failedAt.
                OpsPaths.SKIP to "",
                OpsPaths.MARK_RECOVERABLE to """"recoverable":"unrecoverable"""",
                OpsPaths.APPLY_RETRY_SPEC to """"maxRetries":0""",
            )
            val before = ledger.parked(ID, type.ref(TENANT, "a"))
            acts.forEach { (action, members) ->
                val hidden = client.act(action, "a", members)
                hidden.status.assert().describedAs(action).isEqualTo(404)
                actions.assert().isEmpty()
                // As the answer of an entry that is not there, but for the name.
                hidden.body!!["detail"].asString().assert().isEqualTo("$KEY has not parked shop.cart/$TENANT/a.")
            }
            asked.assert().containsExactly(false, true, false, true, false, true, false, true, false)

            // When the caller may read but not change the aggregate, actions answer 403 before the authorizer.
            val readOnly = web(authorizer, canRead = true)
            readOnly.read("a").status.assert().isEqualTo(200)
            actions.clear()
            (acts - OpsPaths.ENTRY).forEach { (action, members) ->
                val forbidden = readOnly.act(action, "a", members)
                forbidden.status.assert().describedAs(action).isEqualTo(403)
                forbidden.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                actions.assert().isEmpty()
            }

            val absent = client.read("absent")
            absent.body!!["detail"].asString().assert().isEqualTo("$KEY has not parked shop.cart/$TENANT/absent.")
            absent.body.propertyNames().toList().assert()
                .isEqualTo(client.read("a").body!!.propertyNames().toList())
            ledger.parked(ID, type.ref(TENANT, "a")).assert().isEqualTo(before)

            // Without an authorizer that decides them, each is refused alike whatever is there, another tenant's too.
            asked.clear()
            acts.forEach { (action, members) ->
                listOf(TENANT, "other").forEach { tenant ->
                    val refused = web(null).act(action, "a", members, tenant = tenant)
                    refused.status.assert().describedAs("$action $tenant").isEqualTo(403)
                }
            }
            asked.assert().isEmpty()
        }

    private fun Answer.assertMalformed() {
        status.assert().isEqualTo(400)
        body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
    }

    private suspend fun eventually(condition: suspend () -> Boolean) {
        withTimeout(10.seconds) {
            while (!condition()) {
                delay(5)
            }
        }
    }

    private companion object {
        val GROUP = testGroup("group")
        const val NAME = "CartProjector.onAdded"
        const val KEY = "shop.$NAME"
        val ID = SubscriptionId("shop", NAME)
        const val FAILED_AT = 1_700_000_000_000L
    }
}
