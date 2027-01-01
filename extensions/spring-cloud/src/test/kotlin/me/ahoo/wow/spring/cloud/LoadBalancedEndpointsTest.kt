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

package me.ahoo.wow.spring.cloud

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.client.HttpCommandCaller
import me.ahoo.wow.client.Port
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.call.OutgoingCall
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.cloud.client.DefaultServiceInstance
import org.springframework.cloud.client.ServiceInstance
import org.springframework.cloud.client.loadbalancer.DefaultResponse
import org.springframework.cloud.client.loadbalancer.EmptyResponse
import org.springframework.cloud.client.loadbalancer.Request
import org.springframework.cloud.client.loadbalancer.Response
import org.springframework.cloud.client.loadbalancer.reactive.ReactiveLoadBalancer
import reactor.core.publisher.Mono
import java.net.URI
import java.util.concurrent.CancellationException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A WowClient's endpoints through Spring Cloud LoadBalancer (decision D396): `lb://<service>`, an instance per call. */
class LoadBalancedEndpointsTest {
    private val chosen = ArrayDeque<ServiceInstance>()
    private val asked = mutableListOf<String>()

    private val loadBalancers = object : ReactiveLoadBalancer.Factory<ServiceInstance> {
        override fun getInstance(serviceId: String): ReactiveLoadBalancer<ServiceInstance> {
            asked += serviceId
            return ReactiveLoadBalancer { _: Request<*> ->
                val next = chosen.removeFirstOrNull()
                Mono.just<Response<ServiceInstance>>(next?.let(::DefaultResponse) ?: EmptyResponse())
            }
        }

        override fun <X : Any?> getInstances(name: String, type: Class<X>): Map<String, X> = emptyMap()

        override fun <X : Any?> getInstance(name: String, clazz: Class<*>, vararg generics: Class<*>): X? = null
    }

    private val endpoints = LoadBalancedEndpoints.of(loadBalancers, mapOf("bank" to URI.create("lb://bank-service")))

    @Test
    fun `a context's ports should be those of the instance the load balancer chooses for each call`(): Unit =
        runBlocking {
            chosen += node("bank-1", "10.0.0.5:9090")
            chosen += node("bank-2", "10.0.0.6:9090")
            endpoints.resolve("bank", Port.INTERNAL).assert().isEqualTo(URI.create("http://10.0.0.5:9090"))
            endpoints.resolve("bank", Port.PUBLIC).assert().isEqualTo(URI.create("http://10.0.1.2:8080"))
            asked.assert().containsExactly("bank-service", "bank-service")
            endpoints.resolveAll("bank", Port.INTERNAL).assert().isEmpty()
        }

    @Test
    fun `a context not listed, no instance to choose or one without an internal port should have no endpoint`(): Unit =
        runBlocking {
            endpoints.resolve("teller", Port.INTERNAL).assert().isNull()
            asked.assert().isEmpty()
            endpoints.resolve("bank", Port.INTERNAL).assert().isNull()
            chosen += DefaultServiceInstance("bank-3", "bank-service", "10.0.1.3", 8080, false)
            endpoints.resolve("bank", Port.INTERNAL).assert().isNull()
            chosen += DefaultServiceInstance(
                "bank-bad",
                "bank-service",
                "10.0.1.4",
                8080,
                false,
                mapOf(WowInstanceMetadata.INTERNAL_HOST to "bad host", WowInstanceMetadata.INTERNAL_PORT to "9090"),
            )
            endpoints.resolve("bank", Port.INTERNAL).assert().isNull()
            chosen += DefaultServiceInstance("bank-3", "bank-service", "10.0.1.3", 8080, false)
            endpoints.resolve("bank", Port.PUBLIC).assert().isEqualTo(URI.create("http://10.0.1.3:8080"))
        }

    @Test
    fun `a listed context should be reached without choosing an instance`(): Unit = runBlocking {
        endpoints.reaches("bank", Port.INTERNAL).assert().isTrue()
        endpoints.reaches("bank", Port.PUBLIC).assert().isTrue()
        endpoints.reaches("teller", Port.INTERNAL).assert().isFalse()
        asked.assert().isEmpty()
    }

    /** What fails a call of `bank.account.Open` through [endpoints], as a saga makes it. */
    private fun failureOf(endpoints: LoadBalancedEndpoints = this.endpoints): Throwable? = runCatching {
        val account = AggregateType("bank", "account")
        val contract = Manifest(
            contexts = listOf(
                ContextManifest(
                    "bank",
                    aggregates = listOf(
                        AggregateManifest(
                            "account",
                            state = StateManifest(Manifest.schemaRef("bank.AccountState")),
                            commands = listOf(
                                CommandManifest(
                                    "Open",
                                    schema = Manifest.schemaRef("bank.Open"),
                                    creation = Creation.ALLOWED,
                                    routes = CommandRoutes.of("bank", "account", "Open", Creation.ALLOWED),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val caller = HttpCommandCaller(
            endpoints,
            "teller-app",
            HttpCommandCaller.client(),
            1.seconds,
            contracts = listOf(contract),
        )
        val command = Command(
            "c-1",
            "r-1",
            account.ref("t", "a-1"),
            emptyMap<String, Any>(),
            causation = Causation("root", "root"),
        )
        runBlocking { caller.call(OutgoingCall("bank.account.Open", command)) }
    }.exceptionOrNull()

    @Test
    fun `a listed service with no instance to call should be an outage, a context not listed the code's mistake`() {
        // No instance to choose.
        val none = failureOf() as WowProblemException
        none.code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        none.message.assert().contains("The lookup of bank lists no node on its internal port now.")
        // An instance registered without its internal port: an outage too, until the peer's nodes register one.
        chosen += DefaultServiceInstance("bank-3", "bank-service", "10.0.1.3", 8080, false)
        (failureOf() as WowProblemException).code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        // A context the endpoints do not list has no URL at all: the code's mistake, the cause of its failure.
        val unlisted = LoadBalancedEndpoints.of(loadBalancers, emptyMap())
        failureOf(unlisted)!!.cause.assert().isInstanceOf(Misuse.State::class.java)
    }

    @Test
    fun `a load balancer whose choose fails should answer peer unavailable, not command failed (#9379)`(): Unit =
        runBlocking {
            val bankService = mapOf("bank" to URI.create("lb://bank-service"))
            val failingAsync = loadBalancerFactory {
                ReactiveLoadBalancer { _: Request<*> -> Mono.error(TimeoutException("registry read timed out")) }
            }
            val asyncEndpoints = LoadBalancedEndpoints.of(failingAsync, bankService)
            asyncEndpoints.resolve("bank", Port.INTERNAL).assert().isNull()
            val asyncThrown = failureOf(asyncEndpoints)
            asyncThrown.assert().isInstanceOf(WowProblemException::class.java)
            (asyncThrown as WowProblemException).code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)

            val failingSync = loadBalancerFactory {
                ReactiveLoadBalancer { _: Request<*> -> error("registry client broke") }
            }
            val syncEndpoints = LoadBalancedEndpoints.of(failingSync, bankService)
            syncEndpoints.resolve("bank", Port.INTERNAL).assert().isNull()
            val syncThrown = failureOf(syncEndpoints)
            syncThrown.assert().isInstanceOf(WowProblemException::class.java)
            (syncThrown as WowProblemException).code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)

            val missingEndpoints = LoadBalancedEndpoints.of(loadBalancerFactory { null }, bankService)
            missingEndpoints.resolve("bank", Port.INTERNAL).assert().isNull()

            val emptyMono = loadBalancerFactory {
                ReactiveLoadBalancer { _: Request<*> -> Mono.empty() }
            }
            val emptyEndpoints = LoadBalancedEndpoints.of(emptyMono, bankService)
            emptyEndpoints.resolve("bank", Port.INTERNAL).assert().isNull()
        }

    @Test
    fun `a cancelled lookup should rethrow CancellationException (#9379)`(): Unit = runBlocking {
        val cancelling = loadBalancerFactory {
            ReactiveLoadBalancer { _: Request<*> -> Mono.error(CancellationException("cancelled")) }
        }
        val endpoints = LoadBalancedEndpoints.of(cancelling, mapOf("bank" to URI.create("lb://bank-service")))
        assertThrows<CancellationException> {
            endpoints.resolve("bank", Port.INTERNAL)
        }.message.assert().isEqualTo("cancelled")
    }

    private fun loadBalancerFactory(
        instanceOf: (String) -> ReactiveLoadBalancer<ServiceInstance>?,
    ): ReactiveLoadBalancer.Factory<ServiceInstance> = object : ReactiveLoadBalancer.Factory<ServiceInstance> {
        override fun getInstance(serviceId: String): ReactiveLoadBalancer<ServiceInstance>? = instanceOf(serviceId)

        override fun <X : Any?> getInstances(name: String, type: Class<X>): Map<String, X> = emptyMap()

        override fun <X : Any?> getInstance(name: String, clazz: Class<*>, vararg generics: Class<*>): X? = null
    }

    @Test
    fun `a service should be named lb, its name and nothing else`() {
        LoadBalancedEndpoints.of(loadBalancers, mapOf("bank" to URI.create("lb://bank_service")))
        listOf(
            "http://bank-service",
            "lb://bank-service/routes",
            "lb://bank-service/",
            "lb:bank-service",
            "lb:///routes",
            "lb://bank-service:8080",
            "lb://admin@bank-service",
            "lb://admin@bank_service",
            "lb://bank-service?token=abc",
            "lb://bank-service?",
            "lb://bank-service#frag",
            "lb://bank-service#",
            "lb://user%40bank-service",
            "lb://bank-service%3A8080",
            "lb://bank%20service",
            "lb://%20",
        ).forEach { uri ->
            assertThrows<IllegalArgumentException> {
                LoadBalancedEndpoints.of(loadBalancers, mapOf("bank" to URI.create(uri)))
            }.message.assert().describedAs("refusal for $uri").contains("lb://<service>")
        }
    }

    @Test
    fun `refusal messages should never echo URL credentials (#9316)`() {
        val secret = "s3cr3t-token"
        listOf(
            "http://admin:$secret@bank-service",
            "lb://admin:$secret@bank-service/routes",
            "lb://admin:$secret@bank-service",
            "lb://admin:$secret@bank_service",
            "lb://bank-service?token=$secret",
            "lb://bank-service#$secret",
        ).forEach { raw ->
            val refusal = assertThrows<IllegalArgumentException> {
                LoadBalancedEndpoints.of(loadBalancers, mapOf("bank" to URI.create(raw)))
            }
            refusal.message!!.assert()
                .describedAs("refusal for $raw")
                .contains("bank")
                .contains("lb://<service>")
                .doesNotContain(secret)
                .doesNotContain("admin:")
        }
    }

    @Test
    fun `cancelling a suspended lookup cancels the underlying load balancer subscription`(): Unit = runBlocking {
        val subscribed = Semaphore(0)
        val cancelled = Semaphore(0)
        val never = loadBalancerFactory {
            ReactiveLoadBalancer { _: Request<*> ->
                Mono.never<Response<ServiceInstance>>()
                    .doOnSubscribe { subscribed.release() }
                    .doOnCancel { cancelled.release() }
            }
        }
        val hanging = LoadBalancedEndpoints.of(never, mapOf("bank" to URI.create("lb://bank-service")))
        val job = launch(Dispatchers.Default) { hanging.resolve("bank", Port.INTERNAL) }
        subscribed.tryAcquire(5, TimeUnit.SECONDS).assert().isTrue()
        job.cancelAndJoin()
        cancelled.tryAcquire(5, TimeUnit.SECONDS).assert().isTrue()
        // So does the end of its bound, as a client's that gives the lookup up.
        withTimeoutOrNull(50.milliseconds) { hanging.resolveAll("bank", Port.INTERNAL) }.assert().isNull()
        cancelled.tryAcquire(5, TimeUnit.SECONDS).assert().isTrue()
    }

    private fun node(id: String, address: String): ServiceInstance =
        DefaultServiceInstance(
            id,
            "bank-service",
            "10.0.1.2",
            8080,
            false,
            WowInstanceMetadata.of("bank-service", address)
        )
}
