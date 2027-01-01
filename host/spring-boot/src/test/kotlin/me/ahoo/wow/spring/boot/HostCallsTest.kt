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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.client.HttpCommandCaller
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.call.CommandCaller
import me.ahoo.wow.spi.call.OutgoingCall
import me.ahoo.wow.spi.call.SourceConflictCallException
import me.ahoo.wow.spi.peer.PeerTargets
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spring.boot.http.PeerDiscoveries
import me.ahoo.wow.spring.boot.http.PeerEndpoints
import me.ahoo.wow.spring.boot.http.PeerTargetProperties
import me.ahoo.wow.spring.boot.transport.providerSettings
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * The host's synchronous calls (decision D193): `wow.calls.*` gives the node its client of the other contexts'
 * gateways, at their internal ports, naming its service (`Wow-Service`, decision D300); `wow.callers.*` what
 * each calling service may call there. The [host] here calls the internal port of a [target], as another service
 * would, at the port the target bound; the target's public port refuses calls.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HostCallsTest {
    private val target = startHost()
    private val host = startHost(
        "wow.peers.bank.url" to "http://127.0.0.1:${target.internalPort}",
        "wow.peer.timeout" to "5s",
    )

    /** What a recorder in the bank's place was told a call waits: what the call states, not what it is answered. */
    private val stated = CopyOnWriteArrayList<String?>()

    private val recorder = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.use {
                stated += exchange.requestHeaders.getFirst(WowHeaders.WAIT_TIMEOUT)
                exchange.sendResponseHeaders(503, -1)
            }
        }
        start()
    }

    /** A node whose own default wait is 3 s, calling the recorder (#6517). */
    private val calling = startHost(
        "wow.peers.bank.url" to "http://127.0.0.1:${recorder.address.port}",
        "wow.wait.default-timeout" to "3s",
    )

    /** A target whose list narrows the service's calls (decision D226). */
    private val narrowed = startHost(
        "wow.callers.ledger-service.commands[0]" to "wow.lifecycle.*",
        "wow.callers.ledger-service.commands[1]" to "bank.account.Deposit",
    )

    /** A target with a call authorizer bean (CoSec's, say) that denies every call (decision D226). */
    private val denying = startHost(
        sources = listOf(HostTestApp::class.java, DenyingCalls::class.java),
    )

    @AfterAll
    fun close() {
        calling.close()
        recorder.stop(0)
        denying.close()
        narrowed.close()
        host.close()
        target.close()
    }

    private val root = Causation("root-1", "ledger/(0)/l-1@1")

    @Test
    fun `the node's client should call a gateway as its service`(): Unit = runBlocking {
        val caller = host.context.getBean(CommandCaller::class.java)
        val command = Command(
            id = "call-1",
            requestId = "request-1",
            ref = AggregateType(BANK, "account").unassigned(Caller.DEFAULT_TENANT),
            body = OpenAccount("dave"),
            scope = Scope("dave"),
            causation = root,
            operator = Operator("dave", Caller.DEFAULT_TENANT),
        )
        val result = caller.call(OutgoingCall("bank.account.OpenAccount", command))
        result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        result.commandId.assert().isEqualTo("call-1")
        // Called again, the same request is the same account (decision D191).
        val again = caller.call(OutgoingCall("bank.account.OpenAccount", command))
        again.ref.assert().isEqualTo(result.ref)
        again.duplicate.assert().isTrue()
    }

    @Test
    fun `a call whose request its target holds from another source commit should be a conflict that names it`(): Unit =
        runBlocking {
            val caller = host.context.getBean(CommandCaller::class.java)
            fun call(id: String, source: String?) = OutgoingCall(
                "bank.account.OpenAccount",
                Command(
                    id = id,
                    requestId = id,
                    ref = AggregateType(BANK, "account").unassigned(Caller.DEFAULT_TENANT),
                    body = OpenAccount("gail"),
                    scope = Scope("gail"),
                    causation = root,
                    operator = Operator("gail", Caller.DEFAULT_TENANT),
                    sourceAppendId = source,
                ),
            )
            listOf("wow:call-sourced" to "append-1", "wow:call-unsourced" to null).forEach { (id, stored) ->
                val opened = caller.call(call(id, stored))
                opened.status.assert().describedAs(opened.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)

                assertThrows<SourceConflictCallException>(id) { caller.call(call(id, "append-2")) }
                    .stored.assert().describedAs(id).isEqualTo(stored)

                // Its own commit's repeat is the same account still.
                val again = caller.call(call(id, stored))
                again.ref.assert().isEqualTo(opened.ref)
                again.duplicate.assert().describedAs(id).isTrue()
            }
        }

    @Test
    fun `a peer its discovery lists no node of for the moment should be an outage, then called once one is listed`():
        Unit = runBlocking {
        // The discovery lists no node of the bank's service at first, then the target's internal port.
        val listings = ArrayDeque(listOf(emptyList(), listOf(URI.create("http://127.0.0.1:${target.internalPort}"))))
        val heard = mutableListOf<String>()
        val targets = object : PeerTargets {
            override suspend fun targetsOf(service: String, context: String): List<URI> =
                listings.removeFirstOrNull() ?: emptyList()

            override fun unreachable(service: String, context: String) {
                heard += service
            }
        }
        val endpoints = PeerEndpoints(emptyMap(), emptyMap(), { "bank-service" }, targets, discovers = true)
        val caller = HttpCommandCaller(
            endpoints,
            SERVICE,
            HttpCommandCaller.client(),
            5.seconds,
            contracts = listOf(target.context.getBean(Manifest::class.java)),
        )
        caller.reaches(BANK).assert().isTrue()
        val command = Command(
            "call-4",
            "request-4",
            AggregateType(BANK, "account").unassigned(Caller.DEFAULT_TENANT),
            OpenAccount("erin"),
            scope = Scope("erin"),
            causation = root,
            operator = Operator("erin", Caller.DEFAULT_TENANT),
        )
        val outage = assertThrows<WowProblemException> {
            runBlocking { caller.call(OutgoingCall("bank.account.OpenAccount", command)) }
        }
        outage.code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        // An outage the saga's subscription waits out, not a mistake that parks its aggregate.
        FailureClassification.DEFAULT.classify(outage, null).assert().isEqualTo(FailureClass.SYSTEMIC)
        heard.assert().containsExactly("bank-service")
        // Its retry looks the service up again and reaches the node now listed.
        caller.call(OutgoingCall("bank.account.OpenAccount", command)).status.assert()
            .isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `a call that goes on with no wait should state the calling node's default wait (#6517)`() {
        val command = Command(
            "call-5",
            "request-5",
            AggregateType(BANK, "account").unassigned(Caller.DEFAULT_TENANT),
            OpenAccount("frank"),
            scope = Scope("frank"),
            causation = root,
            operator = Operator("frank", Caller.DEFAULT_TENANT),
        )
        val caller = calling.context.getBean(CommandCaller::class.java)
        assertThrows<WowProblemException> {
            runBlocking { caller.call(OutgoingCall("bank.account.OpenAccount", command)) }
        }
        // The calling node's wow.wait.default-timeout, not the constant or the target's; a call is sent once.
        stated.assert().containsExactly("3s")
    }

    @Test
    fun `the public port should refuse Wow-Call, even naming a service`() {
        val call = CallHeaders.format(CallContext("call-2", Caller.DEFAULT_TENANT, Scope("dave"), root))
        target.post("/bank/account/open-account", """{"owner":"mallory"}""", mapOf(WowHeaders.CALL to call))
            .status.assert().isEqualTo(403)
        target.post(
            "/bank/account/open-account",
            """{"owner":"mallory"}""",
            mapOf(WowHeaders.CALL to call, WowHeaders.SERVICE to SERVICE),
        ).status.assert().isEqualTo(403)
    }

    @Test
    fun `the internal port should refuse a call that names no service`(): Unit = runBlocking {
        val forged = HttpCommandCaller(
            mapOf(BANK to URI.create("http://127.0.0.1:${target.internalPort}")),
            null,
            contracts = listOf(target.context.getBean(Manifest::class.java)),
        )
        val command = Command(
            "call-3",
            "request-3",
            AggregateType(BANK, "account").unassigned(Caller.DEFAULT_TENANT),
            OpenAccount("mallory"),
            causation = root,
        )
        assertThrows<WowProblemException> {
            runBlocking { forged.call(OutgoingCall("bank.account.OpenAccount", command)) }
        }.message.assert().contains("403")
    }

    /** A call of [path] on [host]'s internal port, from the ledger service: its status and its problem's code. */
    private fun internalCall(host: Host, path: String, body: String): Pair<Int, String?> {
        val call = CallHeaders.format(
            CallContext("call-${path.hashCode()}", Caller.DEFAULT_TENANT, Scope("dave"), root)
        )
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${host.internalPort}$path"))
            .header("Content-Type", "application/json")
            .header(WowHeaders.SERVICE, SERVICE)
            .header(WowHeaders.CALL, call)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        val code = response.body().takeIf { it.isNotBlank() }?.let { JsonMapper.builder().build().readTree(it)["code"] }
        return response.statusCode() to code?.asString()
    }

    @Test
    fun `a service's commands should narrow the calls it may make (D226)`() {
        // Without a list, a domain command is called (the edge's tests call the lifecycle routes).
        internalCall(target, "/bank/account/open-account", """{"owner":"olga"}""").second.assert()
            .isNotEqualTo(CallPermits.COMMAND_FORBIDDEN)
        // Listed, the gateway decides it: the account does not exist.
        internalCall(narrowed, "/bank/account/acc-1/deposit", """{"amount":1}""").second.assert()
            .isEqualTo("wow.aggregate.not-found")
        // The list narrows the domain commands to those it names.
        internalCall(narrowed, "/bank/account/open-account", """{"owner":"mallory"}""").assert()
            .isEqualTo(403 to CallPermits.COMMAND_FORBIDDEN)
    }

    @Test
    fun `an authorizer of the service identities should decide their calls, and object to no other caller's`() {
        // The services' authorizer is one of the node's: it denies a service's call.
        internalCall(denying, "/bank/account/open-account", """{"owner":"mallory"}""").assert()
            .isEqualTo(403 to "wow.auth.forbidden")
        // A caller that is no service it has no objection to, as the node's other authorizers allow it.
        denying.post("/bank/account/open-account", """{"owner":"olga"}""").status.assert().isEqualTo(200)
    }

    @Test
    fun `a listed peer without a URL or a service to look up should refuse the start`() {
        val properties = WowProperties().apply { peers["mail"] = PeerTargetProperties() }
        assertThrows<IllegalStateException> {
            PeerEndpoints.of(
                properties,
                PeerDiscoveries.load(javaClass.classLoader),
                providerSettings(),
                emptySet(),
                { null },
            )
        }.message.assert().contains("Peer mail has no url")
    }

    private companion object {
        const val SERVICE = "ledger-service"
    }
}

@Configuration(proxyBeanMethods = false)
class DenyingCalls {
    @Bean
    fun serviceCalls(): CommandAuthorizer = CommandAuthorizer { caller, _ ->
        if (caller.service) Authorization.Denied("No call is allowed here.") else Authorization.Allowed
    }
}
