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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.client.PeerList
import me.ahoo.wow.client.Port
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.peer.PeerDiscovery
import me.ahoo.wow.spi.peer.PeerDiscoveryConfig
import me.ahoo.wow.spi.peer.PeerTargets
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.node.HostFatals
import me.ahoo.wow.spring.boot.node.NodeModels
import me.ahoo.wow.spring.boot.transport.providerSettings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.context.support.StaticApplicationContext
import org.springframework.mock.env.MockEnvironment
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.FileSystem
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.spi.FileSystemProvider
import java.util.concurrent.atomic.AtomicInteger
import javax.naming.NamingException
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.time.TestTimeSource

/**
 * Peer discovery by DNS SRV (decision D305), over the answers Kubernetes' DNS gave in the GA end-to-end run 6
 * (`peer/dns-run6.txt`): the search domains of the pods' resolver, the records' targets as the nodes, their cache and
 * its refresh, and the endpoints a node calls its peers at.
 */
class DnsPeerDiscoveryTest {
    /** The SRV records of run 6, by their absolute name. */
    private val records: Map<String, List<SrvRecord>> = javaClass.getResource("/peer/dns-run6.txt")!!.readText()
        .lines().map { it.trim().split(Regex("\\s+")) }
        .filter { it.size == 8 && it[3] == "SRV" }
        .groupBy({ it[0].trimEnd('.') }, { SrvRecord(it[4].toInt(), it[5].toInt(), it[6].toInt(), it[7]) })

    private val queries = AtomicInteger()

    @Volatile
    private var failing = false

    private fun query(name: String): List<SrvRecord> {
        queries.incrementAndGet()
        if (failing) throw NamingException("DNS is down")
        return records[name.trimEnd('.')].orEmpty()
    }

    /** The resolver of a pod in [namespace], as Kubernetes writes its `resolv.conf`: three search domains, ndots 5. */
    private fun lookup(dir: Path, namespace: String = "default"): JndiSrvLookup {
        val resolvConf = dir.resolve("resolv-$namespace.conf").apply {
            writeText(
                "# a pod's\nsearch $namespace.svc.cluster.local svc.cluster.local cluster.local\noptions ndots:5\n"
            )
        }
        return JndiSrvLookup(resolvConf) { failing.let { _ -> query(it) } }
    }

    /** The service account's namespace file of a pod in [namespace]. */
    private fun namespaceFile(dir: Path, namespace: String = "default"): Path =
        dir.resolve("namespace-$namespace").apply { writeText("$namespace\n") }

    @Test
    fun `a pod's search domains should find the records, a trailing dot should not search`(@TempDir dir: Path) {
        val lookup = lookup(dir)
        // Fewer dots than ndots (5): the search domains first, as the pod's resolver tries them.
        lookup.candidates("_internal._tcp.ops-cluster").assert().containsExactly(
            "_internal._tcp.ops-cluster.default.svc.cluster.local",
            "_internal._tcp.ops-cluster.svc.cluster.local",
            "_internal._tcp.ops-cluster.cluster.local",
            "_internal._tcp.ops-cluster",
        )
        lookup.srv("_internal._tcp.ops-cluster").map { it.port }.assert().containsExactly(9098, 9098)
        queries.get().assert().isEqualTo(1)
        // The default name, namespace-qualified: found under the last search domain, the cluster's.
        lookup.candidates("_internal._tcp.ops-cluster.default.svc").assert().containsExactly(
            "_internal._tcp.ops-cluster.default.svc.default.svc.cluster.local",
            "_internal._tcp.ops-cluster.default.svc.svc.cluster.local",
            "_internal._tcp.ops-cluster.default.svc.cluster.local",
            "_internal._tcp.ops-cluster.default.svc",
        )
        lookup.srv("_internal._tcp.ops-cluster.default.svc").map { it.port }.assert().containsExactly(9098, 9098)
        queries.get().assert().isEqualTo(4)
        lookup.candidates("_internal._tcp.ops-cluster.").assert().containsExactly("_internal._tcp.ops-cluster.")
        lookup.srv("_internal._tcp.ops-cluster.").assert().isEmpty()
        // As many dots as ndots, or more: as given first. Without options, ndots is 1.
        val plain = dir.resolve("plain.conf").apply { writeText("search corp.example\n") }
        JndiSrvLookup.ndots(plain).assert().isEqualTo(1)
        JndiSrvLookup(plain).candidates("_internal._tcp.ops-cluster").assert()
            .containsExactly("_internal._tcp.ops-cluster", "_internal._tcp.ops-cluster.corp.example")
        JndiSrvLookup(plain).candidates("ops").assert().containsExactly("ops.corp.example", "ops")
        val options = dir.resolve("options.conf").apply { writeText("options ndots:2 timeout:1\noptions ndots:3\n") }
        JndiSrvLookup.ndots(options).assert().isEqualTo(3)
        JndiSrvLookup(dir.resolve("absent")).candidates("x").assert().containsExactly("x")
        JndiSrvLookup.searchDomains(dir.resolve("absent")).assert().isEmpty()
        JndiSrvLookup.ndots(dir.resolve("absent")).assert().isEqualTo(1)
        JndiSrvLookup.parse("0 50 9093 a.b.").assert().isEqualTo(SrvRecord(0, 50, 9093, "a.b."))
        JndiSrvLookup.parse("0 50 x a.b.").assert().isNull()
        JndiSrvLookup.parse("0 50 9093").assert().isNull()
    }

    @Test
    fun `a service's targets should be its records' targets, cached and refreshed`(
        @TempDir dir: Path
    ): Unit = runBlocking {
        val clock = TestTimeSource()
        val targets = DnsPeerTargets(
            DnsPeerDiscovery.DEFAULT_NAME_TEMPLATE,
            lookup(dir),
            namespace = "default",
            clock = clock,
        )
        // Run 6's headless Services are named after the context: the service name stands in for it.
        val ordering = targets.targetsOf("eshop-ordering", "eshop-ordering")
        ordering.assert().containsExactlyInAnyOrder(
            URI.create("http://192-168-131-224.eshop-ordering-cluster.default.svc.cluster.local:9093"),
            URI.create("http://192-168-131-225.eshop-ordering-cluster.default.svc.cluster.local:9093"),
        )
        val looked = queries.get()
        targets.targetsOf("eshop-ordering", "eshop-ordering").assert().isEqualTo(ordering)
        queries.get().assert().isEqualTo(looked)
        clock += DnsPeerTargets.REFRESH
        failing = true
        // A lookup that fails keeps the records found last.
        targets.targetsOf("eshop-ordering", "eshop-ordering").assert().isEqualTo(ordering)
        queries.get().assert().isGreaterThan(looked)
        failing = false
        // Every node failed to connect: looked up again at once, at most once per refresh.
        targets.unreachable("eshop-ordering", "eshop-ordering")
        val forced = queries.get()
        targets.targetsOf("eshop-ordering", "eshop-ordering")
        queries.get().assert().isGreaterThan(forced)
        targets.unreachable("eshop-ordering", "eshop-ordering")
        val again = queries.get()
        targets.targetsOf("eshop-ordering", "eshop-ordering")
        queries.get().assert().isEqualTo(again)
        targets.unreachable("unknown", "unknown")
        targets.targetsOf("payment", "payment").assert().isEmpty()
        targets.nameOf("eshop-ordering-service").assert()
            .isEqualTo("_internal._tcp.eshop-ordering-service-cluster.default.svc")
    }

    @Test
    fun `each lookup that finds a peer's nodes should be a generation of its list, the cached and failed ones not`(
        @TempDir dir: Path
    ): Unit = runBlocking {
        val clock = TestTimeSource()
        val targets = DnsPeerTargets(
            DnsPeerDiscovery.DEFAULT_NAME_TEMPLATE,
            lookup(dir),
            namespace = "default",
            clock = clock,
        )
        fun generation() = runBlocking {
            (
                targets.targetsOf(
                    "eshop-ordering",
                    "eshop-ordering"
                ) as PeerList
                ).generation
        }
        val first = generation()
        // Kept as it was looked up: the same generation, so a node the client bypassed stays bypassed.
        generation().assert().isEqualTo(first)
        clock += DnsPeerTargets.REFRESH
        // Looked up again and found, the same nodes: a new generation, which brings a bypassed node back.
        val second = generation()
        second.assert().isGreaterThan(first)
        clock += DnsPeerTargets.REFRESH
        failing = true
        // A lookup that fails keeps the list found last, and its generation: the nodes were not read again.
        generation().assert().isEqualTo(second)
        // The list is kept as long as a client bypasses a node of it, one constant for both.
        DnsPeerTargets.REFRESH.assert().isEqualTo(PeerList.REFRESH)
    }

    @Test
    fun `a peer in another namespace should be found by its namespace, the others in the node's own`(
        @TempDir dir: Path
    ): Unit = runBlocking {
        // A node in shop; run 6's services are in default. The ordering is placed there, the payment is not.
        val targets = DnsPeerTargets(
            DnsPeerDiscovery.DEFAULT_NAME_TEMPLATE,
            lookup(dir, "shop"),
            namespaces = mapOf("eshop-ordering" to "default"),
            namespace = "shop",
        )
        targets.nameOf("eshop-ordering").assert().isEqualTo("_internal._tcp.eshop-ordering-cluster.default.svc")
        targets.nameOf("eshop-payment").assert().isEqualTo("_internal._tcp.eshop-payment-cluster.shop.svc")
        targets.targetsOf("eshop-ordering", "eshop-ordering").assert().containsExactlyInAnyOrder(
            URI.create("http://192-168-131-224.eshop-ordering-cluster.default.svc.cluster.local:9093"),
            URI.create("http://192-168-131-225.eshop-ordering-cluster.default.svc.cluster.local:9093"),
        )
        targets.targetsOf("eshop-payment", "eshop-payment").assert().isEmpty()
        // A template without {namespace} needs none.
        DnsPeerTargets("_internal._tcp.{service}-cluster", lookup(dir)).targetsOf("eshop-ordering", "eshop-ordering")
            .assert().hasSize(2)
        // No namespace known, as off Kubernetes: a call that needs one fails, naming what gives one.
        val nowhere = DnsPeerTargets(DnsPeerDiscovery.DEFAULT_NAME_TEMPLATE, lookup(dir))
        assertThrows<Misuse.State> { runBlocking { nowhere.targetsOf("eshop-ordering-service", "eshop-ordering") } }
            .message.assert().contains(
                "wow.peer.dns.namespace ",
                "wow.peer.dns.namespaces.eshop-ordering-service",
                "wow.peers.eshop-ordering.url",
            )
        // A dotted context name uses Spring Boot's bracketed map key spelling (#8080).
        assertThrows<Misuse.State> { runBlocking { nowhere.targetsOf("acme-billing", "acme.billing") } }
            .message.assert().contains("wow.peers.[acme.billing].url")
    }

    @Test
    fun `the endpoints should take a peer's url first, else its service's targets`(
        @TempDir dir: Path
    ): Unit = runBlocking {
        val properties = WowProperties().apply {
            peers["mail"] = PeerTargetProperties().apply {
                url = URI.create("http://mail:9090")
                publicUrl = URI.create("http://mail:8080")
            }
            peers["eshop-ordering"] = PeerTargetProperties()
        }
        // The node's namespace from its service account, as Kubernetes mounts it.
        val discoveries = PeerDiscoveries(
            mapOf("dns" to DnsPeerDiscovery(lookup(dir), namespaceFile(dir)), "static" to StaticPeerDiscovery)
        )
        val services = mapOf("eshop-ordering" to "eshop-ordering", "eshop-payment" to "eshop-payment")
        PeerEndpoints.of(properties, discoveries, providerSettings(), emptySet(), services::get).use { endpoints ->
            endpoints.resolve("mail", Port.INTERNAL).assert().isEqualTo(URI.create("http://mail:9090"))
            endpoints.resolve("mail", Port.PUBLIC).assert().isEqualTo(URI.create("http://mail:8080"))
            endpoints.resolveAll("eshop-ordering", Port.INTERNAL).assert().hasSize(2)
            // What the client reads is the lookup's own list, its generation with it, not a copy: a bypassed node
            // comes back when the records are read again, not only when a bypass lapses.
            val found = endpoints.resolveAll("eshop-ordering", Port.INTERNAL)
            found.assert().isInstanceOf(PeerList::class.java)
            endpoints.resolveAll("eshop-ordering", Port.INTERNAL).assert().isSameAs(found)
            // A fixed url is a plain list, of no generation.
            endpoints.resolveAll("mail", Port.INTERNAL).assert().isNotInstanceOf(PeerList::class.java)
            endpoints.resolveAll("eshop-ordering", Port.PUBLIC).assert().isEmpty()
            // A saga's call needs no listing: its contract names the service.
            endpoints.reaches("eshop-payment", Port.INTERNAL).assert().isTrue()
            endpoints.reaches("unknown", Port.INTERNAL).assert().isFalse()
            endpoints.reaches("mail", Port.PUBLIC).assert().isTrue()
            endpoints.unreachable("eshop-ordering", Port.INTERNAL)
            endpoints.unreachable("mail", Port.INTERNAL)
        }
        val static = WowProperties().apply {
            peer.discovery = "static"
            peers["mail"] = PeerTargetProperties().apply { url = URI.create("http://mail:9090") }
        }
        PeerEndpoints.of(static, discoveries, providerSettings(), emptySet(), services::get).use { endpoints ->
            endpoints.reaches("eshop-payment", Port.INTERNAL).assert().isFalse()
            endpoints.resolveAll("eshop-payment", Port.INTERNAL).assert().isEmpty()
        }
    }

    @Test
    fun `the name template and the namespaces should be its declared options, their defaults when unset`(
        @TempDir dir: Path
    ) {
        val dns = DnsPeerDiscovery(namespaceFile = namespaceFile(dir, "shop"))
        dns.options.map { it.key }.assert().containsExactly("name-template", "namespace", "namespaces")
        val set = PeerDiscoveryConfig.of("dns", mapOf("name-template" to "_api._tcp.{service}.mesh."))
        (dns.open(set) as DnsPeerTargets).nameOf("bank").assert().isEqualTo("_api._tcp.bank.mesh.")
        set.settings.read.assert().isSubsetOf(dns.options.map { it.key })
        // The node's namespace: the service account's, unless set.
        (dns.open(PeerDiscoveryConfig.of("dns")) as DnsPeerTargets).nameOf("bank").assert()
            .isEqualTo("_internal._tcp.bank-cluster.shop.svc")
        val placed = PeerDiscoveryConfig.of(
            "dns",
            mapOf("namespace" to "payments", "namespaces.mail" to " mail ", "namespaces.blank" to " "),
        )
        (dns.open(placed) as DnsPeerTargets).run {
            nameOf("bank").assert().isEqualTo("_internal._tcp.bank-cluster.payments.svc")
            nameOf("mail").assert().isEqualTo("_internal._tcp.mail-cluster.mail.svc")
            nameOf("blank").assert().isEqualTo("_internal._tcp.blank-cluster.payments.svc")
        }
        placed.settings.read.assert().isSubsetOf(dns.options.map { it.key })
        // Off Kubernetes, nothing set: the start goes on, and only a call that needs the namespace fails.
        val nowhere = DnsPeerDiscovery(namespaceFile = dir.resolve("absent")).open(PeerDiscoveryConfig.of("dns"))
        assertThrows<Misuse.State> { (nowhere as DnsPeerTargets).nameOf("bank", "bank") }
        DnsPeerDiscovery.namespaceOf(dir.resolve("absent")).assert().isNull()
        DnsPeerDiscovery.namespaceOf(dir.resolve("empty").apply { writeText("\n") }).assert().isNull()
        // A namespace for a peer that a custom template has no place for refuses the start.
        val refused = assertThrows<WowConfigurationException> {
            dns.open(
                PeerDiscoveryConfig.of(
                    "dns",
                    mapOf("name-template" to "_internal._tcp.{service}-cluster", "namespaces.mail" to "mail"),
                ),
            )
        }
        refused.key.assert().isEqualTo("wow.peer.dns.namespaces")
        refused.message.assert().contains("[mail]", DnsPeerDiscovery.DEFAULT_NAME_TEMPLATE)
    }

    @Test
    fun `the JDK's DNS should fail where no server answers, not find no record`() {
        // A DNS server on a loopback port the test held and let go, where nothing listens: the lookup fails at once on
        // the port's refusal, without the network or a timeout.
        val port = DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).use { it.localPort }
        val silent = mapOf(
            "java.naming.provider.url" to "dns://127.0.0.1:$port",
            "com.sun.jndi.dns.timeout.initial" to "100",
            "com.sun.jndi.dns.timeout.retries" to "1",
        )
        assertThrows<NamingException> { JndiSrvLookup.records("_internal._tcp.nothing.invalid.", silent) }
    }

    @Test
    fun `the host's resolver should find a peer's service by its contract, and a provider by its type`(): Unit =
        runBlocking {
            val contracts = ContractDirectory(
                Manifest(service = ServiceInfo("bank-service"), contexts = listOf(ContextManifest(BANK))),
                listOf(
                    ManifestFragment(
                        "mail-api",
                        Manifest(service = ServiceInfo("mail-service"), contexts = listOf(ContextManifest("mail"))),
                    ),
                ),
            )
            NodeModels.serviceOf(contracts, "mail").assert().isEqualTo("mail-service")
            NodeModels.serviceOf(contracts, "box").assert().isNull()
            val domain = ProviderOption.string("domain", "the domain of the peers' nodes.")
            val seen = mutableListOf<Map<String, String>>()
            val custom = object : PeerDiscovery {
                override val type: String = "custom"

                override val options: List<ProviderOption<*>> = listOf(domain)

                override fun open(config: PeerDiscoveryConfig): PeerTargets {
                    seen += config.settings.values
                    return object : PeerTargets {
                        override suspend fun targetsOf(service: String, context: String): List<URI> =
                            listOf(URI.create("http://$service.${config.settings.option(domain)}:9090"))
                    }
                }
            }
            val beans = StaticListableBeanFactory().apply { addBean("custom", custom) }
            val environment = MockEnvironment().withProperty("wow.peer.custom.domain", "internal")
                .withProperty("wow.peer.custom.undeclared", "x")
            val properties = WowProperties().apply { peer.discovery = "custom" }
            val resolver = NodePeers().wowEndpointResolver(
                properties,
                contracts,
                beans.getBeanProvider(PeerDiscovery::class.java),
                environment,
                StaticApplicationContext(),
                HostFatals(),
                StaticListableBeanFactory().getBeanProvider(Observer::class.java),
            )
            resolver.resolveAll("mail", Port.INTERNAL).assert()
                .containsExactly(URI.create("http://mail-service.internal:9090"))
            resolver.reaches("mail", Port.INTERNAL).assert().isTrue()
            // The provider is given the settings it declares alone.
            seen.single().assert().isEqualTo(mapOf("domain" to "internal"))
            (resolver as AutoCloseable).close()
            val dns = NodePeers().wowEndpointResolver(
                WowProperties(),
                contracts,
                StaticListableBeanFactory().getBeanProvider(PeerDiscovery::class.java),
                environment,
                StaticApplicationContext(),
                HostFatals(),
                StaticListableBeanFactory().getBeanProvider(Observer::class.java),
            )
            dns.reaches("mail", Port.INTERNAL).assert().isTrue()
        }

    @Test
    fun `a listed peer nothing can find, or an unknown discovery, should refuse the start`(@TempDir dir: Path) {
        val discoveries = PeerDiscoveries(
            mapOf("dns" to DnsPeerDiscovery(lookup(dir)), "static" to StaticPeerDiscovery)
        )
        fun refused(properties: WowProperties) = assertThrows<WowConfigurationException> {
            PeerEndpoints.of(properties, discoveries, providerSettings(), emptySet(), { null })
        }
        refused(WowProperties().apply { peers["mail"] = PeerTargetProperties() }).message.assert()
            .contains("no contract on the class path names its service")
        refused(
            WowProperties().apply {
                peer.discovery = "static"
                peers["mail"] = PeerTargetProperties()
            },
        ).message.assert().contains("static")
        // A dotted context name uses Spring Boot's bracketed map key spelling (#8080).
        refused(
            WowProperties().apply {
                peer.discovery = "static"
                peers["acme.billing"] = PeerTargetProperties()
            },
        ).key.assert().isEqualTo("wow.peers.[acme.billing].url")
        refused(WowProperties().apply { peer.discovery = "consul" }).key.assert().isEqualTo("wow.peer.discovery")
        PeerDiscoveries.load(javaClass.classLoader).discoveries.keys.assert().contains("dns", "static")
        StaticPeerDiscovery.open(PeerDiscoveryConfig.of("static")).use { runBlocking { it.targetsOf("a", "a") } }
            .assert().isEmpty()
    }

    /**
     * An unreadable namespace file or `resolv.conf` logs a warning once naming the file and the failure instead of
     * silently reading as absent or refusing startup; an absent file logs nothing (#8025).
     */
    @Test
    fun `an unreadable namespace file or resolv conf should warn once naming the file and failure`(@TempDir dir: Path) {
        val unreadableDir = Files.createDirectory(dir.resolve("unreadable-namespace"))
        val badUtf8 = dir.resolve("bad-utf8-resolv.conf").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
        }
        val absent = dir.resolve("absent")

        // Absent namespace file: silent, no warning.
        warningsOf(DnsPeerDiscovery::class.java) {
            DnsPeerDiscovery.namespaceOf(absent).assert().isNull()
        }.assert().isEmpty()

        // Unreadable namespace file (directory -> IOException): warns once, does not refuse open.
        val namespaceWarnings = warningsOf(DnsPeerDiscovery::class.java) {
            val targets = DnsPeerDiscovery(lookup = SrvLookup { emptyList() }, namespaceFile = unreadableDir)
                .open(PeerDiscoveryConfig.of("dns")) as DnsPeerTargets
            assertThrows<Misuse.State> { targets.nameOf("bank", "bank") }
                .message.assert().contains("no namespace is known")
        }
        namespaceWarnings.assert().hasSize(1)
        namespaceWarnings.single().assert().contains(unreadableDir.toString(), "IOException")

        // Explicit wow.peer.dns.namespace bypasses reading the namespace file: no warning.
        warningsOf(DnsPeerDiscovery::class.java) {
            val targets = DnsPeerDiscovery(lookup = SrvLookup { emptyList() }, namespaceFile = unreadableDir)
                .open(PeerDiscoveryConfig.of("dns", mapOf("namespace" to "payments"))) as DnsPeerTargets
            targets.nameOf("bank").assert().isEqualTo("_internal._tcp.bank-cluster.payments.svc")
        }.assert().isEmpty()

        // Absent resolv.conf: silent, no warning.
        warningsOf(JndiSrvLookup::class.java) {
            JndiSrvLookup(absent).candidates("x").assert().containsExactly("x")
        }.assert().isEmpty()

        // Unreadable resolv.conf (directory -> IOException): warns exactly once despite setting both search and ndots.
        val resolvDir = Files.createDirectory(dir.resolve("unreadable-resolv.conf"))
        val resolvDirWarnings = warningsOf(JndiSrvLookup::class.java) {
            JndiSrvLookup(resolvDir).candidates("x").assert().containsExactly("x")
        }
        resolvDirWarnings.assert().hasSize(1)
        resolvDirWarnings.single().assert().contains(resolvDir.toString(), "IOException")

        // Unreadable resolv.conf (malformed UTF-8 -> MalformedInputException): warns once naming file and failure.
        val badUtf8Warnings = warningsOf(JndiSrvLookup::class.java) {
            JndiSrvLookup(badUtf8).candidates("x").assert().containsExactly("x")
        }
        badUtf8Warnings.assert().hasSize(1)
        badUtf8Warnings.single().assert().contains(badUtf8.toString(), "MalformedInputException")

        // An IOException with a null or blank message still warns cleanly with its exception type alone.
        listOf(IOException(), IOException("   ")).forEach { failure ->
            val provider = mockk<FileSystemProvider>()
            every { provider.newByteChannel(any(), any(), *anyVararg()) } throws failure
            val fs = mockk<FileSystem>()
            every { fs.provider() } returns provider
            val unreadablePath = mockk<Path>()
            every { unreadablePath.fileSystem } returns fs
            every { unreadablePath.toString() } returns "/var/run/secrets/namespace"
            val warnings = warningsOf(DnsPeerDiscovery::class.java) {
                DnsPeerDiscovery.namespaceOf(unreadablePath).assert().isNull()
            }
            warnings.assert().hasSize(1)
            warnings.single().assert().contains("/var/run/secrets/namespace", "(IOException)")
        }
    }

    @Test
    fun `invalid SRV targets should be skipped without breaking healthy peers or losing cached targets`(): Unit =
        runBlocking {
            val clock = TestTimeSource()
            var response: List<SrvRecord> = listOf(
                SrvRecord(0, 0, 0, "."),
                SrvRecord(0, 10, 0, "zero-port.svc."),
                SrvRecord(0, 10, 65536, "high-port.svc."),
                SrvRecord(0, 10, 9093, "bad host.svc."),
                SrvRecord(0, 10, 9093, "user@evil.svc."),
                SrvRecord(0, 10, 9093, "bad_host.svc."),
                SrvRecord(0, 50, 9093, "pod-1.svc."),
                SrvRecord(0, 20, 9093, "fd00::5."),
            )
            val targets = DnsPeerTargets(
                DnsPeerDiscovery.DEFAULT_NAME_TEMPLATE,
                SrvLookup { response },
                namespace = "default",
                clock = clock,
            )
            try {
                val initial = targets.targetsOf("orders", "orders")
                initial.assert().containsExactly(
                    URI.create("http://pod-1.svc:9093"),
                    URI.create("http://[fd00::5]:9093"),
                )
                // RFC 2782 "." ("service decidedly not available") keeps last-known-good targets without throwing.
                clock += DnsPeerTargets.REFRESH
                response = listOf(SrvRecord(0, 0, 0, "."))
                targets.targetsOf("orders", "orders").assert().isEqualTo(initial)
            } finally {
                targets.close()
            }
        }

    private fun warningsOf(type: Class<*>, block: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(type) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }
}
