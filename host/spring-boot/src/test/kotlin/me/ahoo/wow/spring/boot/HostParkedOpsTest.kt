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

package me.ahoo.wow.spring.boot

import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.ops.OpsPaths
import me.ahoo.wow.http.ops.WebhookNotifier
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.ledger.LedgerPublishing
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.FailureDescriber
import me.ahoo.wow.spi.subscription.FailureDescription
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spring.boot.node.ParkedProperties
import me.ahoo.wow.spring.boot.node.ParkedSpecProperties
import me.ahoo.wow.spring.boot.node.PublishProperties
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The long-horizon retries of parked entries, the operator's routes and the failure webhook on one host (roadmap
 * P.1), end to end over HTTP: `flaky` fails twice and then succeeds, `broken` always fails and may retry once.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HostParkedOpsTest {
    private val hooks = CopyOnWriteArrayList<JsonNode>()
    private val webhook = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/hook") { exchange ->
            hooks.add(mapper.readTree(exchange.requestBody.readAllBytes()))
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
        start()
    }

    private val host = startHost(
        "wow.subscription.retry.max-attempts" to 1,
        "wow.subscription.parked.max-retries" to 5,
        "wow.subscription.parked.initial-backoff" to "200ms",
        "wow.subscription.parked.claim-ttl" to "100ms",
        "wow.subscription.parked.scan-interval" to "50ms",
        "wow.subscriptions.[$BANK.$BROKEN].parked.max-retries" to 1,
        "wow.http.ops.enabled" to true,
        "wow.ops.webhook.url" to "http://127.0.0.1:${webhook.address.port}/hook",
        "wow.ops.webhook.format" to "generic",
        "wow.ops.webhook.events" to "parked,exhausted",
        "wow.ops.webhook.headers.[X-Token]" to "t",
        sources = listOf(HostTestApp::class.java, FailingSubscriptions::class.java),
    )
    private val failing: FailingSubscriptions get() = host.context.getBean(FailingSubscriptions::class.java)

    @AfterAll
    fun close() {
        host.close()
        webhook.stop(0)
    }

    private fun openAccount(): String =
        host.post("/bank/account/open-account", """{"owner":"alice"}""").body!!["ref"]["id"].asString()

    /** [action] on [subscription]'s entry of the account [id], [members] beside the ones that name it in the body. */
    private fun act(action: String, subscription: String, id: String, members: String = ""): Answer = host.post(
        "${OpsPaths.PARKED}/$action",
        """{"subscription":"$BANK.$subscription","context":"$BANK","aggregate":"account",""" +
            """"tenantId":"${Caller.DEFAULT_TENANT}","id":"$id"${if (members.isEmpty()) "" else ",$members"}}""",
    )

    private fun listed(subscription: String): Answer =
        host.post("${OpsPaths.PARKED}/${OpsPaths.LIST}", """{"subscription":"$BANK.$subscription"}""")

    private fun eventually(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20.seconds.inWholeNanoseconds
        while (!condition()) {
            check(System.nanoTime() < deadline) { "The condition did not hold in time." }
            Thread.sleep(20)
        }
    }

    @Test
    fun `the properties should configure the retries, the routes and the webhook`() {
        val parked = host.node.options.subscription.parked
        parked.spec.assert().isEqualTo(ParkedRetrySpec(5, 200.milliseconds, 100.milliseconds))
        parked.scanInterval.assert().isEqualTo(50.milliseconds)
        parked.specOf(
            SubscriptionId(BANK, BROKEN)
        ).assert().isEqualTo(ParkedRetrySpec(1, 200.milliseconds, 100.milliseconds))
        parked.specOf(SubscriptionId(BANK, FLAKY)).assert().isEqualTo(parked.spec)
        host.context.getBean(WebhookNotifier::class.java).toString().assert().contains("GENERIC")
        ParkedSpecProperties().specOver(ParkedRetrySpec()).assert().isNull()
        ParkedProperties().spec().assert().isEqualTo(ParkedRetrySpec(10, 3.minutes, 2.minutes))
        // Decision D312: auto, the default, publishes the ledger while the node's transport has the ops command topic.
        // This node in development keeps its topics in its JVM, where no ops context made that topic: it waits.
        host.node.options.ledger?.automatic.assert().isTrue()
        host.node.ledgerPublisher?.open.assert().isFalse()
        val publish = PublishProperties().apply {
            context = "platform-ops"
            interval = java.time.Duration.ofSeconds(5)
        }
        publish.enabled.assert().isEqualTo(WowProperties.Switch.AUTO)
        publish.options(transport = false).assert().isNull()
        val automatic = LedgerPublishing("platform-ops", 5.seconds, automatic = true)
        publish.options(transport = true).assert().isEqualTo(automatic)
        publish.enabled = WowProperties.Switch.TRUE
        publish.options(transport = false).assert().isEqualTo(LedgerPublishing("platform-ops", 5.seconds))
        publish.enabled = WowProperties.Switch.FALSE
        publish.options(transport = true).assert().isNull()
    }

    @Test
    fun `a handler that fails twice recovers on its own after it parks, and the webhook hears it parked`() {
        val id = openAccount()
        eventually { failing.attempts(FLAKY, id) == 3 }
        eventually { act(OpsPaths.ENTRY, FLAKY, id).status == 404 }
        failing.handled.assert().contains("$FLAKY:$id")
        val parked = hooks.filter {
            it["entry"]["aggregate"]["id"].asString() == id && it["entry"]["subscription"].asString() == "$BANK.$FLAKY"
        }
        parked.map { it["event"].asString() }.assert().containsExactly("parked")
        parked.single()["service"].asString().assert().isEqualTo("bank-service")
        parked.single()["entry"]["subscription"].asString().assert().isEqualTo("$BANK.$FLAKY")
    }

    @Test
    fun `an entry whose retries are spent waits for an operator, who acts on it over HTTP`() {
        val id = openAccount()
        eventually { hooks.any { it["event"].asString() == "exhausted" && it["entry"]["aggregate"]["id"].asString() == id } }
        failing.attempts(BROKEN, id).assert().isEqualTo(2)

        val listed = listed(BROKEN)
        listed.status.assert().isEqualTo(200)
        listed.body!!["entries"].toList().map { it["aggregate"]["id"].asString() }.assert().contains(id)
        val exhausted = act(OpsPaths.ENTRY, BROKEN, id).body!!
        exhausted["status"].asString().assert().isEqualTo("exhausted")
        exhausted["retries"].asInt().assert().isEqualTo(1)
        exhausted["retrySpec"]["maxRetries"].asInt().assert().isEqualTo(1)
        // #6588: the application's describer bean describes its own failure, which the webhook carries too; the
        // message, naming the account, is in the log alone.
        val reason = "${AccountRefused::class.java.name}: account refused"
        exhausted["reason"].asString().assert().isEqualTo(reason)
        hooks.first { it["entry"]["aggregate"]["id"].asString() == id }["entry"]["reason"].asString()
            .assert().isEqualTo(reason)

        val retried = act(OpsPaths.RETRY, BROKEN, id)
        retried.status.assert().isEqualTo(200)
        retried.body!!["outcome"].asString().assert().isEqualTo("parked")
        failing.attempts(BROKEN, id).assert().isEqualTo(3)

        val marked = act(OpsPaths.MARK_RECOVERABLE, BROKEN, id, """"recoverable":"unrecoverable"""")
        marked.body!!["status"].asString().assert().isEqualTo("unrecoverable")
        act(OpsPaths.MARK_RECOVERABLE, BROKEN, id, """"recoverable":"recoverable"""")
        // A spec with another retry takes it up again; it still fails, and is spent again.
        val applied = act(OpsPaths.APPLY_RETRY_SPEC, BROKEN, id, """"maxRetries":2""")
        applied.status.assert().isEqualTo(200)
        applied.body!!["retrySpec"]["applied"].asBoolean().assert().isTrue()
        eventually { failing.attempts(BROKEN, id) == 4 }
        eventually {
            hooks.count { it["event"].asString() == "exhausted" && it["entry"]["aggregate"]["id"].asString() == id } == 2
        }

        // A skip names the parking it discards, as the operator reads it from the listing.
        val failedAt = listed(BROKEN).body!!["entries"].toList()
            .single { it["aggregate"]["id"].asString() == id }["failedAt"].asLong()
        val skipped = act(OpsPaths.SKIP, BROKEN, id, """"failedAt":$failedAt""")
        skipped.status.assert().isEqualTo(200)
        skipped.body!!["outcome"].asString().assert().isEqualTo("resolved")
        act(OpsPaths.ENTRY, BROKEN, id).status.assert().isEqualTo(404)
        act(OpsPaths.RETRY, BROKEN, id).status.assert().isEqualTo(404)
    }

    @Test
    fun `an operator who reaches every tenant reads the node's subscriptions over HTTP`() {
        val id = openAccount()
        eventually { act(OpsPaths.ENTRY, BROKEN, id).status == 200 }
        // The anonymous caller is its tenant's alone: the view is the whole service's.
        host.get(OpsPaths.SUBSCRIPTIONS).status.assert().isEqualTo(403)

        val read = host.get(OpsPaths.SUBSCRIPTIONS, mapOf(OPERATOR to "root"))

        read.status.assert().isEqualTo(200)
        read.body!!["node"].asString().assert().isEqualTo(host.node.node)
        val subscriptions = read.body!!["subscriptions"].toList().associateBy { it["subscription"].asString() }
        subscriptions.keys.assert().contains("$BANK.$FLAKY", "$BANK.$BROKEN", "$BANK.wow.snapshot")
        val broken = subscriptions.getValue("$BANK.$BROKEN")
        broken["source"].asString().assert().isEqualTo("log")
        broken["service"].asString().assert().isEqualTo("bank-service")
        broken["group"].asString().assert().isEqualTo(BANK)
        broken.has("incarnation").assert().isFalse()
        // The one node runs every partition of its log.
        broken["partitions"].toList().all { it["runs"].asBoolean() }.assert().isTrue()
        broken["partitions"].toList().size.assert().isEqualTo(host.node.context(BANK).backends.log.partitions)
        read.body!!["orphans"].toList().assert().isEmpty()
    }

    /** The application's two failing subscriptions of the bank's accounts. */
    @Configuration(proxyBeanMethods = false)
    class FailingSubscriptions {
        private val attempts = ConcurrentHashMap<String, AtomicInteger>()
        val handled: MutableList<String> = CopyOnWriteArrayList()

        fun attempts(subscription: String, id: String): Int = attempts["$subscription:$id"]?.get() ?: 0

        /**
         * The operator's actions are refused unless an authorizer decides them (review A3-3): this host's allows them
         * all.
         */
        @Bean
        fun operators(): CommandAuthorizer = CommandAuthorizer.operational { _, _ -> Authorization.Allowed }

        /** The anonymous caller, or with [OPERATOR] an operator who acts across every tenant. */
        @Bean
        fun callers(): CallerResolver = CallerResolver { request ->
            request.headers().firstHeader(OPERATOR)?.let { Caller(subject = it, crossScope = true) } ?: Caller.ANONYMOUS
        }

        /** Describes the application's own failure, which no module knows. */
        @Bean
        fun accountDescriber(): FailureDescriber = FailureDescriber { failure ->
            (failure as? AccountRefused)?.let {
                FailureDescription.of(FailureDescription.phrase(HostPhrase.ACCOUNT_REFUSED))
            }
        }

        @Bean
        fun failingSubscriptionFactory(): SubscriptionFactory = SubscriptionFactory { context ->
            if (context.context != BANK) {
                emptyList()
            } else {
                listOf(subscription(FLAKY, failures = 2), subscription(BROKEN, failures = Int.MAX_VALUE))
            }
        }

        private fun subscription(name: String, failures: Int) = Subscription(name, SubscriptionFilter(BANK)) { entry ->
            val key = "$name:${entry.ref.id}"
            val attempt = attempts.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
            if (attempt <= failures) throw AccountRefused("$name fails ${entry.ref.id} (attempt $attempt)")
            handled.add(key)
        }
    }

    /** The application's own failure of an account. */
    class AccountRefused(message: String) : IllegalStateException(message)

    enum class HostPhrase { ACCOUNT_REFUSED }

    private companion object {
        const val FLAKY = "HostOps.flaky"
        const val BROKEN = "HostOps.broken"
        const val OPERATOR = "X-Operator"
        val mapper: JsonMapper = JsonMapper.builder().build()
    }
}
