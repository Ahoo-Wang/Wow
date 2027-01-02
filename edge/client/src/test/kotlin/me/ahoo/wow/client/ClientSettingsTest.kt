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

package me.ahoo.wow.client

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandIndex
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ContractException
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.StateManifest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.Collections
import java.util.Enumeration
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The settings of the clients: endpoints, credentials, modes, retries and the names of the peers' commands. */
class ClientSettingsTest {
    @Test
    fun `a client should close the JDK client it built, and leave one it was given open`() {
        val given = HttpCommandCaller.client()
        WowClient.openService(
            "basket-service",
            EndpointResolver.NONE,
            WowClientOptions(httpClient = given),
            contracts = emptyList(),
        ).close()
        given.isTerminated.assert().isFalse()
        given.close()
        WowClient.openService("basket-service", EndpointResolver.NONE, contracts = emptyList()).close()
    }

    @Test
    fun `a client should not leak an owned HttpClient when contract loading fails (#9304)`() {
        val emptyLoader = object : ClassLoader(null) {
            override fun getResources(name: String): Enumeration<URL> = Collections.emptyEnumeration()
        }
        val controlBefore = selectorManagerThreads()
        WowClient.service("orders", EndpointResolver.NONE, WowClientOptions(classLoader = emptyLoader)).close()
        awaitSelectorManagersCleared(controlBefore)

        val brokenLoader = object : ClassLoader(null) {
            override fun getResources(name: String): Enumeration<URL> {
                if (name != PeerContracts.RESOURCE) return Collections.emptyEnumeration()
                val url = URL.of(
                    URI.create("mem:///broken-contract.json"),
                    object : URLStreamHandler() {
                        override fun openConnection(u: URL): URLConnection = object : URLConnection(u) {
                            override fun connect() = Unit
                            override fun getInputStream(): InputStream =
                                ByteArrayInputStream("{not-json".toByteArray())
                        }
                    },
                )
                return Collections.enumeration(listOf(url))
            }
        }
        val before = selectorManagerThreads()
        assertThrows<ContractException> {
            WowClient.service("orders", EndpointResolver.NONE, WowClientOptions(classLoader = brokenLoader))
        }
        (selectorManagerThreads() - before).assert()
            .describedAs("owned HttpClient SelectorManager threads must not leak on ContractException")
            .isEmpty()

        val fatal = AssertionError("class loader error")
        val errorLoader = object : ClassLoader(null) {
            override fun getResources(name: String): Enumeration<URL> = throw fatal
        }
        val thrownError = assertThrows<AssertionError> {
            WowClient.service("orders", EndpointResolver.NONE, WowClientOptions(classLoader = errorLoader))
        }
        thrownError.assert().isSameAs(fatal)
        (selectorManagerThreads() - before).assert()
            .describedAs("owned HttpClient SelectorManager threads must not leak on Error")
            .isEmpty()

        val cancelled = CancellationException("cancelled")
        val cancellingLoader = object : ClassLoader(null) {
            override fun getResources(name: String): Enumeration<URL> = throw cancelled
        }
        val thrownCancelled = assertThrows<CancellationException> {
            WowClient.service("orders", EndpointResolver.NONE, WowClientOptions(classLoader = cancellingLoader))
        }
        thrownCancelled.assert().isSameAs(cancelled)
        (selectorManagerThreads() - before).assert()
            .describedAs("owned HttpClient SelectorManager threads must not leak on CancellationException")
            .isEmpty()

        // A caller-supplied HttpClient remains open when contract loading fails.
        val given = HttpCommandCaller.client()
        try {
            assertThrows<ContractException> {
                WowClient.service(
                    "orders",
                    EndpointResolver.NONE,
                    WowClientOptions(httpClient = given, classLoader = brokenLoader),
                )
            }
            given.isTerminated.assert().isFalse()
        } finally {
            given.close()
        }
    }

    private fun selectorManagerThreads(): Set<String> = Thread.getAllStackTraces().keys
        .filter { it.isAlive && it.name.startsWith("HttpClient-") && it.name.endsWith("-SelectorManager") }
        .map { it.name }
        .toSet()

    private fun awaitSelectorManagersCleared(baseline: Set<String>) {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadline && (selectorManagerThreads() - baseline).isNotEmpty()) {
            Thread.sleep(20)
        }
        (selectorManagerThreads() - baseline).assert()
            .describedAs("control: closed WowClient leaves no SelectorManager thread")
            .isEmpty()
    }

    @Test
    fun `fixed endpoints should be http or https, by port`(): Unit = runBlocking {
        val public = URI.create("http://mail:8080")
        val internal = URI.create("https://mail:9090")
        val endpoints = EndpointResolver.of(mapOf("mail" to public), mapOf("mail" to internal))
        endpoints.resolve("mail", Port.PUBLIC).assert().isEqualTo(public)
        endpoints.resolve("mail", Port.INTERNAL).assert().isEqualTo(internal)
        endpoints.resolve("box", Port.PUBLIC).assert().isNull()
        EndpointResolver.NONE.resolve("mail", Port.PUBLIC).assert().isNull()
        assertThrownBy<IllegalArgumentException> { EndpointResolver.of(mapOf("mail" to URI.create("ftp://mail"))) }
            .hasMessageContaining("(wow.peers.mail.public-url)")
        // A dotted context name uses Spring Boot's bracketed map key spelling (#8080).
        assertThrownBy<IllegalArgumentException> {
            EndpointResolver.of(mapOf("acme.billing" to URI.create("ftp://billing")))
        }.hasMessageContaining("(wow.peers.[acme.billing].public-url)")
        assertThrownBy<IllegalArgumentException> {
            EndpointResolver.of(emptyMap(), mapOf("acme.billing" to URI.create("ftp://billing")))
        }.hasMessageContaining("(wow.peers.[acme.billing].url)")
        val http = HttpCommandCaller.client()
        try {
            val serviceTransport =
                HttpTransport(EndpointResolver.NONE, ClientMode.Service("shop"), http, 1.seconds, RetryPolicy.NONE)
            assertThrownBy<IllegalStateException> {
                runBlocking { serviceTransport.targetsOf("acme.billing") }
            }.hasMessageContaining("set wow.peers.[acme.billing].url,")
            val userTransport =
                HttpTransport(
                    EndpointResolver.NONE,
                    ClientMode.User(UserCredential.NONE),
                    http,
                    1.seconds,
                    RetryPolicy.NONE,
                )
            assertThrownBy<IllegalStateException> {
                runBlocking { userTransport.targetsOf("acme.billing") }
            }.hasMessageContaining("set wow.peers.[acme.billing].public-url,")
        } finally {
            http.close()
        }
    }

    @Test
    fun `fixed endpoints should drop user info from static URLs while keeping paths and encoding`(): Unit = runBlocking {
        val secret = "s3cret"
        val endpoints = EndpointResolver.of(
            publicUrls = mapOf(
                "mail" to URI.create("http://user:$secret@mail:8080/api%20v1"),
                "ipv6" to URI.create("https://user:p%40$secret@[::1]:8443/prefix?k=1#frag"),
                "plain" to URI.create("http://mail:8080/plain"),
            ),
            internalUrls = mapOf(
                "mail" to URI.create("http://user:$secret@mail:9090"),
                "registry" to URI.create("http://user:$secret@bad_host:9090/p"),
            ),
        )
        endpoints.resolve("mail", Port.PUBLIC).assert().isEqualTo(URI.create("http://mail:8080/api%20v1"))
        endpoints.resolve("ipv6", Port.PUBLIC).assert().isEqualTo(URI.create("https://[::1]:8443/prefix?k=1#frag"))
        endpoints.resolve("plain", Port.PUBLIC).assert().isEqualTo(URI.create("http://mail:8080/plain"))
        endpoints.resolve("mail", Port.INTERNAL).assert().isEqualTo(URI.create("http://mail:9090"))
        endpoints.resolve("registry", Port.INTERNAL).assert().isEqualTo(URI.create("http://bad_host:9090/p"))
        listOf("mail", "ipv6", "registry").forEach { ctx ->
            endpoints.resolveAll(ctx, Port.PUBLIC).joinToString().assert().doesNotContain(secret)
            endpoints.resolveAll(ctx, Port.INTERNAL).joinToString().assert().doesNotContain(secret)
        }
    }

    @Test
    fun `a service names itself, a user's credential is the request's headers forwarded`(): Unit = runBlocking {
        assertThrownBy<IllegalArgumentException> { WowClient.service(" ", EndpointResolver.NONE) }
        UserCredential.NONE.headers(Caller.ANONYMOUS).assert().isEmpty()
        UserCredential.FORWARDED.headers(Caller.ANONYMOUS).assert().isEmpty()
        val forwarded = ForwardedHeaders(mapOf("Authorization" to "Bearer u"))
        withContext(forwarded) { UserCredential.FORWARDED.headers(Caller.ANONYMOUS) }
            .assert().isEqualTo(mapOf("Authorization" to "Bearer u"))
        forwarded.toString().assert().isEqualTo("ForwardedHeaders([Authorization])")
        ClientMode.Service("basket-service").let {
            it.service.assert().isEqualTo("basket-service")
            it.port.assert().isEqualTo(Port.INTERNAL)
            it.toString().assert().isEqualTo("ClientMode.Service")
        }
        ClientMode.User(UserCredential.NONE).let {
            it.port.assert().isEqualTo(Port.PUBLIC)
            it.toString().assert().isEqualTo("ClientMode.User")
        }
    }

    @Test
    fun `the development credential should write the caller as the development identity headers`(): Unit = runBlocking {
        val erin = Caller.of(
            tenantId = "acme",
            scope = Scope(ownerId = "erin", spaceId = "team"),
            subject = "erin",
            crossScope = true,
            attributes = mapOf(
                Caller.APP to listOf("console"),
                "region" to listOf("eu"),
            ),
            roles = listOf("employee", " ", "auditor"),
        )
        UserCredential.DEVELOPMENT.headers(erin).assert().isEqualTo(
            mapOf(
                "Wow-App" to "console",
                "Wow-User" to "erin",
                "Wow-Tenant" to "acme",
                "Wow-Owner" to "erin",
                "Wow-Roles" to "employee,auditor",
            ),
        )
        UserCredential.DEVELOPMENT.headers(Caller.of(subject = "bob", roles = listOf(" ")))
            .assert().isEqualTo(mapOf("Wow-User" to "bob", "Wow-Tenant" to Caller.DEFAULT_TENANT))
        UserCredential.DEVELOPMENT.headers(Caller.of(subject = "bob", roles = null))
            .assert().isEqualTo(mapOf("Wow-User" to "bob", "Wow-Tenant" to Caller.DEFAULT_TENANT))
        UserCredential.DEVELOPMENT.headers(Caller.ANONYMOUS).assert().isEmpty()
        UserCredential.DEVELOPMENT.headers(Caller.of(scope = Scope(ownerId = "x"), attributes = erin.attributes))
            .assert().isEqualTo(mapOf("Wow-App" to "console"))
    }

    @Test
    fun `a peer's own timeout should bound its requests over the default`() {
        WowClient.DEFAULT_TIMEOUT.assert().isEqualTo(35.seconds)
        WowClientOptions().timeout.assert().isEqualTo(35.seconds)
        val transport = HttpTransport(
            EndpointResolver.NONE,
            ClientMode.Service("basket-service"),
            HttpCommandCaller.client(),
            30.seconds,
            RetryPolicy.NONE,
            mapOf("mail" to 5.seconds),
        )
        transport.timeoutOf("mail").assert().isEqualTo(5.seconds)
        transport.timeoutOf("box").assert().isEqualTo(30.seconds)
        assertThrownBy<IllegalArgumentException> {
            HttpTransport(
                EndpointResolver.NONE,
                ClientMode.Service(null),
                HttpCommandCaller.client(),
                30.seconds,
                RetryPolicy.NONE,
                mapOf("mail" to Duration.ZERO),
            )
        }
        assertThrownBy<IllegalArgumentException> { WowClientOptions(timeouts = mapOf("mail" to Duration.ZERO)) }
        WowClient.openService(
            "basket-service",
            EndpointResolver.NONE,
            WowClientOptions(timeouts = mapOf("mail" to 5.seconds)),
            contracts = emptyList(),
        ).use { it.assert().isNotNull() }
        HttpCommandCaller(EndpointResolver.NONE, "basket-service", HttpCommandCaller.client(), 10.seconds)
            .reaches("mail").assert().isFalse()
        HttpCommandCaller(
            EndpointResolver.of(emptyMap(), mapOf("mail" to URI.create("http://mail:9090"))),
            "basket-service",
            HttpCommandCaller.client(),
            10.seconds,
            mapOf("mail" to 2.seconds),
        ).reaches("mail").assert().isTrue()
    }

    @Test
    fun `a retry policy should wait Retry-After within its bound, else its doubling backoff`() {
        val policy = RetryPolicy.of(maxAttempts = 4, maxRetryAfter = 2.seconds, backoff = 100.milliseconds)
        RetryPolicy.of(4, java.time.Duration.ofSeconds(2), java.time.Duration.ofMillis(100)).assert().isEqualTo(policy)
        policy.delayBefore(1, null).assert().isEqualTo(100.milliseconds)
        policy.delayBefore(3, null).assert().isEqualTo(400.milliseconds)
        policy.delayBefore(1, 2.seconds).assert().isEqualTo(2.seconds)
        policy.delayBefore(1, 3.seconds).assert().isNull()
        policy.delayBefore(4, null).assert().isNull()
        RetryPolicy.of(
            maxRetryAfter = 1.seconds,
            backoff = 800.milliseconds,
        ).delayBefore(2, null).assert().isEqualTo(1.seconds)
        RetryPolicy.of(
            maxAttempts = 12,
            maxRetryAfter = 5.seconds,
            backoff = 200.milliseconds,
        ).delayBefore(10, null).assert().isEqualTo(5.seconds)
        val tightMax = RetryPolicy.of(maxAttempts = 4, maxRetryAfter = 1.milliseconds, backoff = 200.milliseconds)
        tightMax.delayBefore(1, null).assert().isEqualTo(200.milliseconds)
        tightMax.delayBefore(2, null).assert().isEqualTo(200.milliseconds)
        val noRetryAfter = RetryPolicy.of(maxAttempts = 4, maxRetryAfter = Duration.ZERO, backoff = 200.milliseconds)
        noRetryAfter.delayBefore(1, null).assert().isEqualTo(200.milliseconds)
        noRetryAfter.delayBefore(2, null).assert().isEqualTo(400.milliseconds)
        noRetryAfter.delayBefore(1, 1.milliseconds).assert().isNull()
        RetryPolicy.NONE.delayBefore(1, Duration.ZERO).assert().isNull()
        RetryPolicy.of().assert().isEqualTo(RetryPolicy.DEFAULT)
        RetryPolicy.of().hashCode().assert().isEqualTo(RetryPolicy.DEFAULT.hashCode())
        (RetryPolicy.DEFAULT == RetryPolicy.NONE).assert().isFalse()
        RetryPolicy.DEFAULT.toString().assert().startsWith("RetryPolicy(maxAttempts=5")
        assertThrownBy<IllegalArgumentException> { RetryPolicy.of(maxAttempts = 0) }
        assertThrownBy<IllegalArgumentException> { RetryPolicy.of(maxRetryAfter = (-1).seconds) }
        assertThrownBy<IllegalArgumentException> { RetryPolicy.of(backoff = Duration.ZERO) }
    }

    @Test
    fun `retry backoff delays should match the shared cross-language table`() {
        val table = ClientJson.mapper.readTree(javaClass.getResource("/retry-backoff.json")!!.readText())
        val cases = table["cases"].values()
        cases.assert().isNotEmpty()
        cases.forEach { row ->
            val what = row["what"].asString()
            val policy = RetryPolicy.of(
                maxAttempts = row["maxAttempts"].asInt(),
                maxRetryAfter = row["maxRetryAfterMs"].asLong().milliseconds,
                backoff = row["backoffMs"].asLong().milliseconds,
            )
            val retryAfter = row["retryAfterMs"].takeUnless { it.isNull }?.asLong()?.milliseconds
            val expected = row["delayMs"].takeUnless { it.isNull }?.asLong()?.milliseconds
            policy.delayBefore(row["failures"].asInt(), retryAfter).assert().describedAs(what).isEqualTo(expected)
        }
    }

    @Test
    fun `only a connection never made should count as a request not sent`() {
        with(HttpTransport) {
            java.net.ConnectException("refused").unsent().assert().isTrue()
            java.net.http.HttpConnectTimeoutException("late").unsent().assert().isTrue()
            java.net.http.HttpTimeoutException("no answer").unsent().assert().isFalse()
            java.io.IOException("reset").unsent().assert().isFalse()
        }
    }

    @Test
    fun `options should check their bounds, copy their collections, and compare by value`() {
        assertThrownBy<IllegalArgumentException> { WowClientOptions(timeout = Duration.ZERO) }
        assertThrownBy<IllegalArgumentException> { WowClientOptions(connectTimeout = Duration.ZERO) }
        assertThrownBy<IllegalArgumentException> { WowClientOptions(timeouts = mapOf("mail" to (-1).seconds)) }

        val mutableTimeouts = mutableMapOf("mail" to 5.seconds)
        val mutablePeers = mutableSetOf("mail")
        val http = HttpCommandCaller.client()
        try {
            val options = WowClientOptions(
                connectTimeout = 1.seconds,
                timeout = 10.seconds,
                timeouts = mutableTimeouts,
                retry = RetryPolicy.NONE,
                httpClient = http,
                classLoader = javaClass.classLoader,
                manifestPeers = mutablePeers,
            )
            mutableTimeouts["mail"] = 99.seconds
            mutablePeers += "other"
            options.timeouts.assert().isEqualTo(mapOf("mail" to 5.seconds))
            options.manifestPeers.assert().isEqualTo(setOf("mail"))

            val same = WowClientOptions.DEFAULT
                .withConnectTimeout(java.time.Duration.ofSeconds(1))
                .withTimeout(java.time.Duration.ofSeconds(10))
                .withTimeout("mail", java.time.Duration.ofSeconds(5))
                .withRetry(RetryPolicy.NONE)
                .withHttpClient(http)
                .withClassLoader(javaClass.classLoader)
                .withManifestPeers(setOf("mail"))
            same.assert().isEqualTo(options)
            (same == same).assert().isTrue()
            same.hashCode().assert().isEqualTo(options.hashCode())
            (same == WowClientOptions.DEFAULT).assert().isFalse()
            (same == same.withHttpClient(null)).assert().isFalse()
            (same == same.withClassLoader(null)).assert().isFalse()
            (same.equals("not options")).assert().isFalse()
            same.toString().assert().startsWith("WowClientOptions(connectTimeout=1s, timeout=10s")

            WowClient.user(UserCredential.NONE, EndpointResolver.NONE, options).use {
                it.commands.assert().isNotNull()
            }
        } finally {
            http.close()
        }
    }

    @Test
    fun `the peers' commands should be named by their contracts`() {
        val mail = ContextManifest(
            "mail",
            aggregates = listOf(
                AggregateManifest(
                    "box",
                    state = StateManifest(Manifest.schemaRef("mail.box")),
                    commands = listOf(
                        CommandManifest("DeliverItems", schema = Manifest.schemaRef("mail.box.DeliverItems"))
                    ),
                ),
            ),
        )
        // The same naming rule as a node's (decision D293): :manifest's CommandIndex over the peers' contracts.
        val names = CommandIndex(
            listOf(
                Manifest(
                    contexts = listOf(mail),
                    defs = mapOf(
                        "mail.box.DeliverItems" to mapOf("type" to "object", "x-wow-class" to DELIVER),
                    ),
                ),
            ),
        )
        val deliver = HttpCommandClientTest.DeliverItems::class.java
        names.commandTypeOf("mail.box", deliver).assert().isEqualTo("mail.box.DeliverItems")
        names.commandTypeOf("mail.other", deliver).assert().isNull()
        names.aggregatesOfClass(deliver.name).assert().containsExactly("mail.box")
    }

    private companion object {
        val DELIVER: String = HttpCommandClientTest.DeliverItems::class.java.name
    }
}
