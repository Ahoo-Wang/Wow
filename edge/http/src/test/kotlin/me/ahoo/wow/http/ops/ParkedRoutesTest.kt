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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateIdLimits
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.NOT_JSON
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.announce
import me.ahoo.wow.http.answer
import me.ahoo.wow.http.cartManifest
import me.ahoo.wow.http.headerCallers
import me.ahoo.wow.http.servingOnNetty
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.timer.TimerLoop
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.runtime.timer.TimerRunner
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.test.web.reactive.server.WebTestClient
import java.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The operator's routes over the parked entries. Who may use them is in [ParkedRoutesAccessTest], and how a listing goes
 * on from page to page in [ParkedRoutesListingTest].
 */
class ParkedRoutesTest : ParkedRoutesFixtures() {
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
        val first = client.list(""""subscription":"$KEY","limit":2""")
        first.status.assert().isEqualTo(200)
        first.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }.assert().containsExactly("a", "b")
        first.body!!["entries"].toList().map { it["parkingId"].asString() }.assert()
            .containsExactly(parkingOf("a"), parkingOf("b"))
        val next = first.body!!["next"].asString()
        val second = client.list(""""subscription":"$KEY","after":"$next"""")
        second.status.assert().isEqualTo(200)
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
        body["parkingId"].asString().assert().isEqualTo(parkingOf("a"))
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
                ParkedAggregate.of(ID, type.ref(tenant, id), 0, 1, "failed", FAILED_AT, parkingId = "park-longest"),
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
            act(OpsPaths.SKIP, names("park-longest")).status.assert().isEqualTo(202)
            actions.map { it.second.ref }.toSet().assert().containsExactly(type.ref(tenant, id))
        }

    @Test
    fun `retry and skip run on the owner and are requests elsewhere`(): Unit = runBlocking {
        append("mended")
        append("x")
        owner.start(setOf(0, 1))
        eventually {
            ledger.parked(SubscriptionId("shop", NAME), type.ref(TENANT, "mended")) != null &&
                ledger.parked(SubscriptionId("shop", NAME), type.ref(TENANT, "x")) != null
        }
        fails = { it == "x" }
        val local = client(owner)

        // "mended" is in the log and its handler now succeeds: retrying it handles it and resolves the parking.
        val resolved = local.act(OpsPaths.RETRY, "mended")
        resolved.status.assert().isEqualTo(200)
        resolved.body!!["outcome"].asString().assert().isEqualTo("resolved")
        resolved.body!!.has("entry").assert().isFalse()
        val parked = local.act(OpsPaths.RETRY, "x")
        parked.status.assert().isEqualTo(200)
        parked.body!!["outcome"].asString().assert().isEqualTo("parked")
        parked.body!!["entry"]["reason"].asString().assert().isEqualTo("java.lang.IllegalStateException")
        parked.body["entry"]["parkingId"].asString().assert()
            .isEqualTo(ledger.parked(ID, type.ref(TENANT, "x"))!!.parkingId)

        val remote = client(other)
        val requested = remote.act(OpsPaths.RETRY, "x")
        requested.status.assert().isEqualTo(202)
        requested.body!!["outcome"].asString().assert().isEqualTo("requested")
        requested.body!!["entry"]["request"].asString().assert().isEqualTo("retry")
        // A skip names the parking it discards; without it the skip is refused.
        val x = names(ledger.parked(ID, type.ref(TENANT, "x"))!!.parkingId)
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

        // Each action is authorized, then the read of the entry it may answer.
        val (reads, acts) = actions.map { it.second.type.name }.partition { it == OpsPaths.READ }
        reads.size.assert().isEqualTo(acts.size)
        acts.assert().containsExactly(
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
        actions.first().second.ref.assert().isEqualTo(type.ref(TENANT, "mended"))
        actions.first().second.scope.assert().isEqualTo(Scope("alice"))
    }

    @Test
    fun `a retry or a skip naming another parking than the entry's is refused as stale`(): Unit = runBlocking {
        park("a")
        val client = client(other)
        listOf(OpsPaths.RETRY, OpsPaths.SKIP).forEach { action ->
            val stale = client.act(action, "a", names("park-seen"))
            stale.status.assert().isEqualTo(409)
            stale.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.LEDGER_STALE)
            // It names both: the parking the entry holds and the one the operator saw.
            stale.body["detail"].asString().assert().contains(parkingOf("a"), "park-seen")
            client.act(action, "a", """"parkingId":1""").assertMalformed()
        }
        ledger.parked(SubscriptionId("shop", NAME), type.ref(TENANT, "a"))!!.request.assert().isNull()
        // The parking the operator saw: acted on, here a request to the owner.
        val requested = client.act(OpsPaths.SKIP, "a", names(parkingOf("a")))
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
                val stale = client.act(action, "a", "$body,${names("park-seen")}")
                stale.status.assert().isEqualTo(409)
                stale.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.LEDGER_STALE)
            }
            ledger.parked(SubscriptionId("shop", NAME), ref).assert().isEqualTo(before)
            bodies.forEach { (action, body) ->
                val changed = client.act(action, "a", "$body,${names(before.parkingId)}")
                changed.status.assert().isEqualTo(200)
                changed.body!!["parkingId"].asString().assert().isEqualTo(before.parkingId)
            }
            ledger.parked(SubscriptionId("shop", NAME), ref)!!.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        }

    /** Each action, with what its body holds besides the entry's name and its parking. */
    private val actionMembers = mapOf(
        OpsPaths.RETRY to "",
        OpsPaths.SKIP to "",
        OpsPaths.MARK_RECOVERABLE to """"recoverable":"unrecoverable",""",
        OpsPaths.APPLY_RETRY_SPEC to """"maxRetries":0,""",
    )

    @Test
    fun `an action on a parking resolved and parked again in the same millisecond is stale and changes nothing`(): Unit =
        runBlocking {
            val ref = type.ref(TENANT, "a")
            val client = client(other)
            park("a", parkingId = "park-first")
            val seen = client.read("a").body!!
            ParkedAggregates(ledger).resolve(ledger.parked(ID, ref)!!.token)
            park("a", version = 2, parkingId = "park-second")
            val now = client.read("a").body!!
            now["failedAt"].asLong().assert().describedAs("the two parkings share their time")
                .isEqualTo(seen["failedAt"].asLong())
            val standing = ledger.parked(ID, ref)!!

            actionMembers.forEach { (action, members) ->
                val stale = client.act(action, "a", members + names(seen["parkingId"].asString()))
                stale.status.assert().describedAs(action).isEqualTo(409)
                stale.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.LEDGER_STALE)
            }
            ledger.parked(ID, ref).assert().isEqualTo(standing)
            client.act(OpsPaths.SKIP, "a", names(now["parkingId"].asString())).status.assert().isEqualTo(202)
        }

    @Test
    fun `an action that names a failure time or a blank parking is refused, and changes nothing`(): Unit = runBlocking {
        park("a")
        val client = client(other)
        val standing = ledger.parked(ID, type.ref(TENANT, "a"))!!
        actionMembers.forEach { (action, members) ->
            // The time a parking was named by before: no member of an action any more.
            val dated = client.act(action, "a", """$members"failedAt":$FAILED_AT""")
            dated.assertMalformed()
            dated.body!!["detail"].asString().assert().describedAs(action).contains("failedAt")
            listOf("", "  ").forEach { blank ->
                val refused = client.act(action, "a", members + names(blank))
                refused.assertMalformed()
                refused.body!!["detail"].asString().assert().describedAs(action).contains("parkingId", "never blank")
            }
        }
        ledger.parked(ID, type.ref(TENANT, "a")).assert().isEqualTo(standing)
    }

    @Test
    fun `an action whose parking is null or no string is refused, as leaving it out alone names none`(): Unit =
        runBlocking {
            park("a")
            val client = client(other)
            val standing = ledger.parked(ID, type.ref(TENANT, "a"))!!
            actionMembers.forEach { (action, members) ->
                listOf("null", "1", "true", "[]", "{}").forEach { value ->
                    val refused = client.act(action, "a", """$members"parkingId":$value""")
                    refused.assertMalformed()
                    refused.body!!["detail"].asString().assert().describedAs("$action $value")
                        .contains("parkingId", "never blank")
                }
            }
            ledger.parked(ID, type.ref(TENANT, "a")).assert().isEqualTo(standing)
        }

    @Test
    fun `an action that names no parking rightly is malformed whether or not the entry is parked`() {
        val client = client(other)
        actionMembers.forEach { (action, members) ->
            listOf("\"\"", "\"  \"", "null").forEach { value ->
                client.act(action, "absent", """$members"parkingId":$value""").assertMalformed()
            }
            client.act(action, "absent", members + names("park-seen")).status.assert().describedAs(action)
                .isEqualTo(404)
        }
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
            val parkingId = client.read("t-2", subscription = subscription).body!!["parkingId"].asString()
            val skipped = client.act(OpsPaths.SKIP, "t-2", names(parkingId), subscription = subscription)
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
            sourceRequestId = "req-1",
            sourceAppendId = "append-1",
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
        actions.map { it.second.type.name }.toSet().assert()
            .containsExactlyInAnyOrder(OpsCommands.MARK_RECOVERABLE, OpsPaths.READ)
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
}
