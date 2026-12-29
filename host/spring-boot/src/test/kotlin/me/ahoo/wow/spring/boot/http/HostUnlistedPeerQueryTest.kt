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

package me.ahoo.wow.spring.boot.http

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.client.PeerClients
import me.ahoo.wow.client.RoutedCommandClient
import me.ahoo.wow.client.RoutedQueryApi
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.peer.PeerDiscovery
import me.ahoo.wow.spi.peer.PeerDiscoveryConfig
import me.ahoo.wow.spi.peer.PeerTargets
import me.ahoo.wow.spring.boot.Account
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.OpenAccount
import me.ahoo.wow.spring.boot.hostProperties
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.io.DefaultResourceLoader
import tools.jackson.databind.node.ObjectNode
import java.io.File
import java.net.URI
import java.net.URLClassLoader
import java.util.function.Supplier

/**
 * Real host verification of zero-config cross-service [NodeQueryApi] routing: a service carrying a peer's contract
 * on its class path with empty `wow.peers` routes reads to that peer over HTTP via discovery while keeping commands
 * off HTTP and failing cleanly on unreachable addresses or empty discovery.
 */
class HostUnlistedPeerQueryTest {
    private val dave = Caller.of(scope = Scope("dave"), subject = "dave")
    private val accountType = AggregateType(BANK, "account")

    /** A class loader carrying `host-test-library` as local context and `bank` (service `bank-service`) as peer contract. */
    private fun libraryClassLoader(dir: File): ClassLoader {
        val library = checkNotNull(javaClass.getResource("/host-test-library/")) { "No host-test-library resources." }
        val bankManifest = checkNotNull(javaClass.getResource("/META-INF/wow/manifest/host-test-bank.json"))
            .readText()
        val tree = WowJson.mapper.readTree(bankManifest) as ObjectNode
        tree.set("service", WowJson.mapper.createObjectNode().put("name", "bank-service"))
        val contractRoot = File(dir, "bank-api")
        File(contractRoot, PeerContracts.RESOURCE).apply { parentFile.mkdirs() }
            .writeText(WowJson.mapper.writeValueAsString(tree))
        return URLClassLoader(arrayOf(library, contractRoot.toURI().toURL()), javaClass.classLoader)
    }

    private fun startLibrary(
        dir: File,
        vararg extraProperties: Pair<String, Any>,
        discovery: PeerDiscovery? = null,
    ): Host {
        val builder = SpringApplicationBuilder(HostTestApp::class.java)
            .resourceLoader(DefaultResourceLoader(libraryClassLoader(dir)))
            .properties(
                hostProperties + mapOf(
                    "spring.application.name" to "library-service",
                    "wow.contexts.include" to "library",
                ) + extraProperties.toMap(),
            )
        if (discovery != null) {
            builder.initializers(
                ApplicationContextInitializer<GenericApplicationContext> { ctx ->
                    ctx.registerBean("testPeerDiscovery", PeerDiscovery::class.java, Supplier { discovery })
                },
            )
        }
        return Host(builder.run())
    }

    private fun discoveryOf(targets: List<URI>): PeerDiscovery = object : PeerDiscovery {
        override val type: String = "test-dns"

        override fun open(config: PeerDiscoveryConfig): PeerTargets = object : PeerTargets {
            override suspend fun targetsOf(service: String, context: String): List<URI> =
                if (service == "bank-service") targets else emptyList()
        }
    }

    @Test
    fun `an unlisted peer contract should route reads over HTTP via discovery while keeping commands local`(
        @TempDir dir: File,
    ): Unit = runBlocking {
        startHost("wow.contexts.include" to BANK).use { bank ->
            val openedId = bank.context.getBean(CommandClient::class.java).of(dave).wait(OpenAccount("dave")).ref.id
            val internalUri = URI.create("http://127.0.0.1:${bank.internalPort}")
            startLibrary(
                dir,
                "wow.peer.discovery" to "test-dns",
                discovery = discoveryOf(listOf(internalUri)),
            ).use { host ->
                val peers = host.context.getBean(PeerClients::class.java)
                peers.contexts.assert().isEmpty()
                val api = host.context.getBean(NodeQueryApi::class.java)
                api.assert().isInstanceOf(RoutedQueryApi::class.java)

                val typed = api.of(dave).snapshots<Account>().state(openedId)
                checkNotNull(typed).state.owner.assert().isEqualTo("dave")

                val untyped = api.of(dave).snapshots(accountType).state(openedId)
                checkNotNull(untyped).state["owner"].asString().assert().isEqualTo("dave")

                val events = api.of(dave).events(accountType).list(ListQuery(MatchAllFilter)).toList()
                events.assert().isNotEmpty()

                // Commands stay off HTTP when wow.peers does not list the peer.
                val commands = host.context.getBean(CommandClient::class.java)
                commands.assert().isNotInstanceOf(RoutedCommandClient::class.java)
            }
        }
    }

    @Test
    fun `static discovery with no peer url should fail naming wow peers url`(@TempDir dir: File): Unit = runBlocking {
        startLibrary(dir, "wow.peer.discovery" to "static").use { host ->
            val api = host.context.getBean(NodeQueryApi::class.java)
            assertThrows<Misuse.State> {
                runBlocking { api.of(dave).snapshots<Account>().state("acc-1") }
            }.message.assert().contains("wow.peers.bank.url")
        }
    }

    @Test
    fun `user mode with no public url should fail naming public-url and never downgrade to service`(
        @TempDir dir: File,
    ): Unit = runBlocking {
        startLibrary(
            dir,
            "wow.peer.discovery" to "test-dns",
            "wow.peer.mode" to "user",
            discovery = discoveryOf(listOf(URI.create("http://127.0.0.1:9090"))),
        ).use { host ->
            val api = host.context.getBean(NodeQueryApi::class.java)
            assertThrows<Misuse.State> {
                runBlocking { api.of(dave).snapshots<Account>().state("acc-1") }
            }.message.assert().contains("wow.peers.bank.public-url")
        }
    }

    @Test
    fun `empty peer discovery should fail with wow peer unavailable`(@TempDir dir: File): Unit = runBlocking {
        startLibrary(
            dir,
            "wow.peer.discovery" to "test-dns",
            "wow.peer.retry.max-attempts" to 1,
            discovery = discoveryOf(emptyList()),
        ).use { host ->
            val api = host.context.getBean(NodeQueryApi::class.java)
            val problem = assertThrows<WowProblemException> {
                runBlocking { api.of(dave).snapshots<Account>().state("acc-1") }
            }
            problem.code.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        }
    }

    @Test
    fun `a host with no peer contracts and no wow peers should keep the unwrapped local query API`() {
        startHost("wow.contexts.include" to BANK).use { host ->
            host.context.getBean(NodeQueryApi::class.java).assert().isInstanceOf(InProcessQueryApi::class.java)
        }
    }
}
