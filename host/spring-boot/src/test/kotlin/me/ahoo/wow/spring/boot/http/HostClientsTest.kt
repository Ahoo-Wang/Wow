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

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.client.send
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.EventQueries
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.ForwardedHeaders
import me.ahoo.wow.client.HttpCommandCaller
import me.ahoo.wow.client.NamedCommand
import me.ahoo.wow.client.PeerClients
import me.ahoo.wow.client.PeerMode
import me.ahoo.wow.client.Port
import me.ahoo.wow.client.RoutedCommandClient
import me.ahoo.wow.client.RoutedQueryApi
import me.ahoo.wow.client.SilentPeers
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.client.WowClientOptions
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.read.TenantQueryApi
import me.ahoo.wow.spring.boot.Account
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.Deposit
import me.ahoo.wow.spring.boot.OpenAccount
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.node.NodeIdentity
import me.ahoo.wow.spring.boot.startHost
import me.ahoo.wow.spring.boot.transport.providerSettings
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.server.CoWebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import java.net.URI
import kotlin.coroutines.CoroutineContext

/**
 * The typed clients of the peers in the host (decisions D257, D259): `wow.clients.*` and the routing beans, against a
 * [bank] host as the peer whose contract the client knows, called over HTTP in either mode.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HostClientsTest {
    // A peer read in user mode reads the Manifest from the public port, which serves it only when told to.
    private val bank = startHost("wow.http.manifest.enabled" to true)

    @AfterAll
    fun close() {
        bank.close()
    }

    /** The bank's contract as its api jar would carry it, resolving classes via `x-wow-class`. */
    private val contracts: ContractDirectory = run {
        val text = javaClass.getResource("/META-INF/wow/manifest/host-test-bank.json")!!.readText()
        val manifest = ManifestTree.read(WowJson.mapper.readValue(text, Map::class.java), ManifestTree.ReadMode.Strict)
        ContractDirectory(Manifest(service = ServiceInfo(SERVICE)), listOf(ManifestFragment("bank-api", manifest)))
    }

    private val endpoints = EndpointResolver.of(
        mapOf(BANK to URI.create("http://127.0.0.1:${bank.publicPort}")),
        mapOf(BANK to URI.create("http://127.0.0.1:${bank.internalPort}")),
    )

    private fun peers(mode: PeerMode = PeerMode.SERVICE) = PeerClients(
        mapOf(BANK to mode),
        contracts.localContexts,
        contracts.peerContexts,
        lazy { WowClient.openService(SERVICE, endpoints, contracts = contracts.fragments) },
        lazy { WowClient.openUser(UserCredential.FORWARDED, endpoints, contracts = contracts.fragments) },
        mode,
        SERVICE,
    )

    /** The bank's contract on the class path, and no entry of `wow.peers`. */
    private fun unlistedPeers() = PeerClients(
        emptyMap(),
        contracts.localContexts,
        contracts.peerContexts,
        lazy { WowClient.openService(SERVICE, endpoints, contracts = contracts.fragments) },
        lazy { WowClient.openUser(UserCredential.FORWARDED, endpoints, contracts = contracts.fragments) },
        PeerMode.SERVICE,
        SERVICE,
    )

    private val dave = Caller.of(scope = Scope("dave"), subject = "dave")

    /** The aggregate types the contracts on the class path list a command class for. */
    private val types: (Class<*>) -> List<AggregateType> = { contracts.aggregatesOfClass(it.name) }
    private val account = AggregateType(BANK, "account")

    @Test
    fun `a command to a listed peer should go over HTTP, in either mode, and be readable there`(): Unit = runBlocking {
        val local = mockk<CommandClient>()
        listOf(PeerMode.SERVICE, PeerMode.USER).forEach { mode ->
            val commands: CommandClient = RoutedCommandClient(local, peers(mode), types).of(dave)
            // The type comes from the peer's contract; a creation names no id.
            val opened = commands.wait(OpenAccount("dave"))
            opened.ref.type.assert().isEqualTo(account)
            opened.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val queries = RoutedQueryApi(mockk(relaxed = true), peers(mode), emptySet()) { false }.of(dave)
            queries.snapshots<Account>().state(opened.ref.id)!!.state.owner.assert().isEqualTo("dave")
            queries.snapshots(account).state(opened.ref.id).assert().isNotNull()
            commands.stream(CommandRequest.to(opened.ref, Deposit(5))).toList().last().status.assert()
                .isEqualTo(CommandResult.Status.SUCCEEDED)
            commands.send(Deposit(5), opened.ref.id).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        }
    }

    @Test
    fun `a context not listed should stay with the node, and a listed one must be a peer's`(): Unit = runBlocking {
        val local = mockk<CommandClient>(relaxed = true)
        val routed = RoutedCommandClient(local, peers(), types)
        routed.of(dave).send(CommandRequest.to(AggregateType("ledger", "entry").unassigned("t"), OpenAccount("x")))
        io.mockk.coVerify { local.of(dave) }
        peers().clientOf("ledger").assert().isNotNull()
        val localQueries = mockk<TenantQueryApi>(relaxed = true)
        val pinned = mockk<SubscriptionQueries>(relaxed = true)
        every { localQueries.tenant("t1") } returns pinned
        val queries = RoutedQueryApi(localQueries, peers(), setOf(Account::class.java)) { false }
        val ledger = AggregateType("ledger", "entry")
        val entries = DatasetName.of("ledger", "entries")
        // The node's own state class, a context not listed and trusted queries stay in process.
        queries.of(dave).snapshots<Account>().assert().isSameAs(localQueries.of(dave).snapshots(Account::class.java))
        queries.of(dave).events(ledger).assert().isSameAs(localQueries.of(dave).events(ledger))
        queries.of(dave).snapshots(ledger).assert().isSameAs(localQueries.of(dave).snapshots(ledger))
        queries.of(
            dave
        ).datasets(entries, Map::class.java).assert().isSameAs(localQueries.of(dave).datasets(entries, Map::class.java))
        queries.trusted().assert().isSameAs(localQueries.trusted())
        // The listed peer's models go over HTTP, a subscription's as a caller of its commit's tenant.
        queries.of(dave).events(account).javaClass.name.assert().contains("HttpQueryApi")
        queries.of(
            dave
        ).datasets(DatasetName.of(BANK, "sales"), Map::class.java).javaClass.name.assert().contains("HttpQueryApi")
        val tenant = queries.tenant("t1")
        tenant.tenantId.assert().isEqualTo("t1")
        tenant.trusted().assert().isSameAs(pinned.trusted())
        tenant.snapshots(account).javaClass.name.assert().contains("HttpQueryApi")
        // A local API that pins no tenant serves no handler.
        assertThrows<IllegalStateException> {
            RoutedQueryApi(mockk<NodeQueryApi>(relaxed = true), peers(), emptySet()) { false }.tenant("t1")
        }
        assertThrows<WowConfigurationException> {
            PeerClients(
                mapOf("ledger" to PeerMode.SERVICE),
                contracts.localContexts,
                contracts.peerContexts,
                lazy {
                    error("")
                },
                lazy { error("") },
                PeerMode.SERVICE,
                SERVICE,
            )
        }.message.assert().contains("[ledger]")
    }

    @Test
    fun `an unlisted peer contract should route reads over HTTP while keeping commands local`(): Unit = runBlocking {
        val local = mockk<CommandClient>(relaxed = true)
        val localQueries = mockk<TenantQueryApi>(relaxed = true)
        val unlistedPeers = unlistedPeers()
        val unlistedCommands = RoutedCommandClient(local, unlistedPeers, types)
        unlistedCommands.of(dave).send(CommandRequest.to(account.unassigned("t"), OpenAccount("x")))
        io.mockk.coVerify { local.of(dave) }
        val unlistedQueries = RoutedQueryApi(localQueries, unlistedPeers, emptySet())
        unlistedQueries.of(dave).snapshots<Account>().javaClass.name.assert().contains("HttpQueryApi")
        unlistedQueries.of(dave).snapshots(account).javaClass.name.assert().contains("HttpQueryApi")
        unlistedQueries.of(dave).events(account).javaClass.name.assert().contains("HttpQueryApi")
        unlistedQueries.of(dave).datasets(DatasetName.of(BANK, "sales"), Map::class.java)
            .javaClass.name.assert().contains("HttpQueryApi")
        unlistedQueries.of(dave, TargetScope.of("other")).events(account)
            .javaClass.name.assert().contains("HttpQueryApi")
        unlistedQueries.tenant("t1").snapshots(account).javaClass.name.assert().contains("HttpQueryApi")
        // With neither peer contracts nor wow.peers entries, reads stay local without opening a client.
        RoutedQueryApi(
            localQueries,
            PeerClients(
                emptyMap(),
                contracts.localContexts,
                emptySet(),
                lazy { error("no peer client should open") },
                lazy { error("no peer client should open") },
                PeerMode.SERVICE,
                SERVICE,
            ),
            emptySet(),
        )
            .of(dave).snapshots<Account>().assert().isSameAs(localQueries.of(dave).snapshots(Account::class.java))
    }

    @Test
    fun `a dataset the node serves should stay with it, whether its context is listed or not`() {
        val localQueries = mockk<TenantQueryApi>(relaxed = true)
        val held = DatasetName.of(BANK, "sales")
        val holds = { name: DatasetName -> name == held }
        val unlisted = RoutedQueryApi(localQueries, unlistedPeers(), emptySet(), holds).of(dave)
        unlisted.datasets(held, Map::class.java).assert()
            .isSameAs(localQueries.of(dave).datasets(held, Map::class.java))
        unlisted.datasets(DatasetName.of(BANK, "refunds"), Map::class.java)
            .javaClass.name.assert().contains("HttpQueryApi")
        // A dataset served by this node stays local even when wow.peers lists its context.
        val listed = RoutedQueryApi(localQueries, peers(), emptySet(), holds).of(dave)
        listed.datasets(held, Map::class.java).assert()
            .isSameAs(localQueries.of(dave).datasets(held, Map::class.java))
        listed.datasets(DatasetName.of(BANK, "refunds"), Map::class.java)
            .javaClass.name.assert().contains("HttpQueryApi")
    }

    @Test
    fun `a state class should open no client but that of its peer's mode`() {
        val localQueries = mockk<TenantQueryApi>(relaxed = true)
        // The bank is read in user mode: a service client, though the default mode's, is never opened to find it.
        val userPeers = PeerClients(
            mapOf(BANK to PeerMode.USER),
            contracts.localContexts,
            contracts.peerContexts,
            lazy { error("no service client should open") },
            lazy { WowClient.openUser(UserCredential.FORWARDED, endpoints, contracts = contracts.fragments) },
            PeerMode.SERVICE,
            SERVICE,
            manifests = contracts.fragments.map { it.manifest },
        )
        val userQueries = RoutedQueryApi(localQueries, userPeers, emptySet()).of(dave)
        userQueries.snapshots<BankAccountView>().let {
            it.type.assert().isEqualTo(account)
            it.javaClass.name.assert().contains("HttpQueryApi")
        }
        // One no @StateView marks is found by the contract.
        userQueries.snapshots<Account>().type.assert().isEqualTo(account)
        assertThrows<Misuse.Argument> { userQueries.snapshots<String>() }.message.assert()
            .contains("No contract has an aggregate whose state is java.lang.String")
        // A view of the node's own aggregate is read in the node, and opens neither.
        val closedPeers = PeerClients(
            emptyMap(),
            contracts.localContexts,
            contracts.peerContexts,
            lazy { error("no service client should open") },
            lazy { error("no user client should open") },
            PeerMode.SERVICE,
            SERVICE,
        )
        RoutedQueryApi(localQueries, closedPeers, emptySet()).of(dave).snapshots<LedgerEntryView>().assert()
            .isSameAs(localQueries.of(dave).snapshots(LedgerEntryView::class.java))
    }

    @Test
    fun `a caller acting in a target should read the node's own models in it, and a peer's as itself (#7641)`() {
        val target = TargetScope.of("other")
        val acting = dave.copyWith(tenantId = "other")
        val ledger = AggregateType("ledger", "entry")
        val inTarget = mockk<Queries>(relaxed = true)
        val localQueries = mockk<TenantQueryApi>(relaxed = true)
        every { localQueries.of(dave, acting, target) } returns inTarget
        val queries = RoutedQueryApi(
            localQueries,
            peers(),
            setOf(Account::class.java)
        ) { false }.of(dave, acting, target)
        // The node's own models through the local API's queries in the target, held to the rule of a target.
        queries.snapshots(ledger).assert().isSameAs(inTarget.snapshots(ledger))
        queries.events(ledger).assert().isSameAs(inTarget.events(ledger))
        // A peer's over HTTP, as the caller acting there.
        queries.events(account).javaClass.name.assert().contains("HttpQueryApi")
        // A local API that is no TenantQueryApi reads as the caller in the target, never as the acting copy, which
        // would carry neither the target nor the caller's own tenant (#8454).
        val plain = mockk<NodeQueryApi>(relaxed = true)
        RoutedQueryApi(plain, peers(), setOf(Account::class.java)) { false }.of(dave, acting, target).snapshots(ledger)
            .assert().isSameAs(plain.of(dave, target).snapshots(ledger))
        // QueryApi.of(caller, target) routes local models to local.of(caller, target) and peer models to peer.of(caller, target).
        val directLocal = mockk<Queries>(relaxed = true)
        every { localQueries.of(dave, target) } returns directLocal
        val direct = RoutedQueryApi(localQueries, peers(), setOf(Account::class.java)) { false }.of(dave, target)
        direct.snapshots(ledger).assert().isSameAs(directLocal.snapshots(ledger))
        direct.events(account).javaClass.name.assert().contains("HttpQueryApi")
    }

    @Test
    fun `a handler's revealing queries should read the node's own models revealed, and ask a peer to reveal`() {
        val localQueries = mockk<TenantQueryApi>(relaxed = true)
        val pinned = mockk<SubscriptionQueries>(relaxed = true)
        val revealing = mockk<SubscriptionQueries>(relaxed = true)
        every { localQueries.tenant("t1") } returns pinned
        every { pinned.revealed() } returns revealing
        val ledger = AggregateType("ledger", "entry")
        val revealed = RoutedQueryApi(
            localQueries,
            peers(),
            setOf(Account::class.java)
        ) { false }.tenant("t1").revealed()
        revealed.tenantId.assert().isEqualTo("t1")
        revealed.snapshots(ledger).assert().isSameAs(revealing.snapshots(ledger))
        revealed.snapshots<Account>().assert().isSameAs(revealing.snapshots(Account::class.java))
        revealed.trusted().assert().isSameAs(revealing.trusted())
        revealed.revealed().assert().isSameAs(revealed)
        // A peer's models are read over HTTP, asking the peer to reveal (Wow-Reveal), as the service itself.
        revealed.snapshots(account).javaClass.name.assert().contains("HttpQueryApi")
        revealed.events(account).javaClass.name.assert().contains("HttpQueryApi")
        // A peer reached in user mode reads for an end user: it is refused, not read masked.
        val user = RoutedQueryApi(
            localQueries,
            peers(PeerMode.USER),
            setOf(Account::class.java),
        ) { false }.tenant("t1").revealed()
        assertThrows<IllegalStateException> { user.snapshots(account) }.message.assert().contains("user mode")
    }

    @Test
    fun `a subscription should read a peer as the service the node states on the internal port (#7509)`() {
        val callers = mutableListOf<Caller>()
        val client = mockk<WowClient>(relaxed = true)
        every { client.queries.of(capture(callers)) } returns mockk(relaxed = true)
        val named = ContractDirectory(Manifest(service = ServiceInfo("basket-service")), contracts.peers)
        val peers = NodePeers().wowPeerClients(
            WowProperties().apply { peers[BANK] = PeerTargetProperties() },
            EndpointResolver.of(emptyMap(), emptyMap()),
            NodeIdentity(SERVICE, "n-1", null, "127.0.0.1", "127.0.0.1"),
            named,
            GlobalIdGenerator.UUID_V7,
            HttpCommandCaller.client(),
            SilentPeers(),
        )
        // The name the node states on the internal port (wow.service, else spring.application.name), which a peer
        // trusts as the calling service itself, whatever its Manifest names.
        peers.serviceName.assert().isEqualTo(SERVICE)
        // The peer clients are lazy: hand the routed queries a client that records its caller.
        val routed = PeerClients(
            mapOf(BANK to PeerMode.SERVICE),
            named.localContexts,
            named.peerContexts,
            lazy { client },
            lazy { client },
            PeerMode.SERVICE,
            peers.serviceName,
        )
        RoutedQueryApi(mockk<TenantQueryApi>(relaxed = true), routed, emptySet()) { false }.tenant("t1").events(account)
        callers.single().assert().isEqualTo(Caller.ofService(SERVICE, "t1"))
        callers.single().subject.assert().isEqualTo("service:$SERVICE")
        // A peer client whose queries are no HTTP query API cannot ask the peer to reveal.
        assertThrows<IllegalStateException> {
            RoutedQueryApi(mockk<TenantQueryApi>(relaxed = true), routed, emptySet()) { false }.tenant("t1").revealed()
                .events(account)
        }.message.assert().contains("cannot ask it to reveal")
        // Reading in a target now uses QueryApi.of(caller, target) directly on any peer client (#7649).
        val targeted = mockk<EventQueries>()
        val target = TargetScope.of("t2")
        every { client.queries.of(Caller.of("t1"), target).events(account) } returns targeted
        RoutedQueryApi(mockk<TenantQueryApi>(relaxed = true), routed, emptySet()) { false }
            .of(Caller.of("t1"), Caller.of("t1"), target).events(account).assert().isSameAs(targeted)
    }

    @Test
    fun `a peer described by its Manifest alone should take named commands, in either mode`(): Unit = runBlocking {
        // No contract of the bank on the class path: its Manifest, read from the bank, is all the client knows.
        val none = ContractDirectory(Manifest(), emptyList())
        val options = WowClientOptions(manifestPeers = setOf(BANK))
        listOf(PeerMode.SERVICE, PeerMode.USER).forEach { mode ->
            val peers = PeerClients(
                mapOf(BANK to mode),
                none.localContexts,
                none.peerContexts,
                lazy { WowClient.openService(SERVICE, endpoints, options, contracts = none.fragments) },
                lazy { WowClient.openUser(UserCredential.FORWARDED, endpoints, options, contracts = none.fragments) },
                mode,
                SERVICE,
                described = setOf(BANK),
            )
            val commands = RoutedCommandClient(mockk(), peers, types).of(dave)
            // A named command's type is the one its name gives.
            val opened = commands.wait(
                NamedCommand("$BANK.account.OpenAccount", WowJson.mapper.readTree("""{"owner":"dave"}"""))
            )
            opened.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            assertThrows<Misuse.Argument> {
                runBlocking {
                    commands.wait(NamedCommand("$BANK.account.Burn", WowJson.mapper.readTree("{}")), opened.ref.id)
                }
            }.message.assert().contains("does not declare the command Burn")
            assertThrows<Misuse.State> {
                runBlocking {
                    commands.wait(
                        CommandRequest.to(opened.ref, Deposit(5))
                    )
                }
            }
                .message.assert().contains("send it a NamedCommand")
        }
        // A named command to a context not described by its Manifest is refused before it is routed: the code's mistake.
        assertThrows<Misuse.Argument> {
            runBlocking {
                RoutedCommandClient(mockk(), peers(), types).of(dave)
                    .wait(NamedCommand("$BANK.account.OpenAccount", WowJson.mapper.readTree("{}")))
            }
        }.message.assert().contains("not described by its Manifest")
    }

    @Test
    fun `contract manifest should admit a peer without its jar, and only such a peer`() {
        val none = ContractDirectory(Manifest(), emptyList())
        val service = PeerMode.SERVICE
        PeerClients(
            mapOf("mail" to service),
            none.localContexts,
            none.peerContexts,
            lazy {
                error("")
            },
            lazy { error("") },
            service,
            SERVICE,
            setOf("mail")
        )
            .described.assert().containsExactly("mail")
        assertThrows<WowConfigurationException> {
            PeerClients(
                emptyMap(),
                none.localContexts,
                none.peerContexts,
                lazy {
                    error("")
                },
                lazy { error("") },
                service,
                SERVICE,
                setOf("mail")
            )
        }.message.assert().contains("not in wow.peers")
        assertThrows<WowConfigurationException> {
            PeerClients(
                mapOf(BANK to service),
                contracts.localContexts,
                contracts.peerContexts,
                lazy {
                    error("")
                },
                lazy { error("") },
                service,
                SERVICE,
                setOf(BANK)
            )
        }.message.assert().contains("whose contract is on the class path")
        val peers = NodePeers().wowPeerClients(
            WowProperties().apply {
                peers["mail"] = PeerTargetProperties().apply {
                    contract = PeerTargetProperties.Contract.MANIFEST
                }
            },
            endpoints,
            NodeIdentity(SERVICE, "n-1", null, "127.0.0.1", "127.0.0.1"),
            ContractDirectory(Manifest(service = ServiceInfo(SERVICE)), emptyList()),
            GlobalIdGenerator.UUID_V7,
            HttpCommandCaller.client(),
            SilentPeers(),
        )
        peers.described.assert().containsExactly("mail")
    }

    @Test
    fun `the endpoints should be each peer's internal and public URLs`(): Unit = runBlocking {
        val properties = WowProperties().apply {
            peers["mail"] = PeerTargetProperties().apply {
                url = URI.create("http://mail:9090")
                publicUrl = URI.create("http://mail:8080")
            }
            peers["box"] = PeerTargetProperties().apply {
                url = URI.create("http://box:9090")
                mode = PeerMode.USER
            }
        }
        val resolver = PeerEndpoints.of(
            properties,
            PeerDiscoveries.load(javaClass.classLoader),
            providerSettings(),
            emptySet(),
            { null },
        )
        resolver.resolve("mail", Port.PUBLIC).assert().isEqualTo(URI.create("http://mail:8080"))
        resolver.resolve("mail", Port.INTERNAL).assert().isEqualTo(URI.create("http://mail:9090"))
        resolver.resolve("box", Port.INTERNAL).assert().isEqualTo(URI.create("http://box:9090"))
        val silent = NodePeers().wowSilentPeers(StaticListableBeanFactory().getBeanProvider(Observer::class.java))
        val identity = NodeIdentity(SERVICE, "n-1", null, "127.0.0.1", "127.0.0.1")
        val properties2 = WowProperties().apply {
            peers[BANK] = PeerTargetProperties().apply { timeout = java.time.Duration.ofSeconds(5) }
        }
        val peers = NodePeers().wowPeerClients(
            properties2,
            endpoints,
            identity,
            contracts,
            GlobalIdGenerator.UUID_V7,
            HttpCommandCaller.client(),
            silent,
        )
        peers.contexts.assert().containsExactly(BANK)
        NodePeers().wowClient(peers).assert().isSameAs(peers.client)
        // The node's saga caller and its clients of either mode pass over the same silent nodes: one bypass for all.
        val caller = NodePeers().wowCommandCaller(
            properties2,
            identity,
            endpoints,
            HttpCommandCaller.client(),
            contracts,
            silent
        )
        silentOf(caller).assert().isSameAs(silent)
        listOf("service", "user").forEach { mode ->
            val client = (peers.field(mode) as Lazy<*>).value!!
            silentOf(client.field("http")!!).assert().isSameAs(silent)
        }
    }

    /** The bypasses the transport of [client], a saga's caller or a command client, reads. */
    private fun silentOf(client: Any): Any? = client.field("transport")!!.field("silent")

    private fun Any.field(name: String): Any? =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    @Test
    fun `the public requests' credential headers should be in the coroutine context of their handling`() {
        val filter = NodePeers().wowForwardedHeadersFilter(
            WowProperties().apply { peer.forwardedHeaders = mutableListOf("Authorization", " ") },
        )
        fun contextOf(request: MockServerHttpRequest): CoroutineContext? {
            val exchange = MockServerWebExchange.from(request)
            var seen: CoroutineContext? = null
            filter.filter(
                exchange,
                WebFilterChain {
                    seen = it.attributes[CoWebFilter.COROUTINE_CONTEXT_ATTRIBUTE] as CoroutineContext?
                    Mono.empty()
                }
            ).block()
            return seen
        }
        contextOf(MockServerHttpRequest.get("/").header("Authorization", "Bearer user").build())!![ForwardedHeaders]!!
            .headers.assert().isEqualTo(mapOf("Authorization" to "Bearer user"))
        contextOf(MockServerHttpRequest.get("/").build())?.get(ForwardedHeaders).assert().isNull()
    }

    /** The bank's account, as its api module's generated view names it. */
    @StateView("$BANK.account")
    private class BankAccountView

    /** A view of the node's own aggregate, in a context no peer contract declares. */
    @StateView("ledger.entry")
    private class LedgerEntryView

    private companion object {
        const val SERVICE = "ledger-service"
    }
}
