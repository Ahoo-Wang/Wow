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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.checkUse
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.PeerList
import me.ahoo.wow.client.PeerMode
import me.ahoo.wow.client.Port
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.config.configNotNull
import me.ahoo.wow.spi.peer.PeerDiscovery
import me.ahoo.wow.spi.peer.PeerDiscoveryConfig
import me.ahoo.wow.spi.peer.PeerTargets
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.transport.PortProviders
import me.ahoo.wow.spring.boot.transport.ProviderSettingsSource
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.EnumSet
import java.util.Hashtable
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap
import javax.naming.NameNotFoundException
import javax.naming.NamingException
import javax.naming.directory.InitialDirContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The peer discoveries a node can open: Wow's `dns` and `static`, then those found on the classpath
 * (`ServiceLoader`) and among the application's beans, a bean taking the place of a provider of its type. Of several
 * of one type, the last found is kept; two of one type from one source are its [duplicates].
 */
internal class PeerDiscoveries(
    val discoveries: Map<String, PeerDiscovery>,
    val duplicates: List<PeerDiscoveryDuplicate> = emptyList(),
) {
    /** The `wow.<prefix>.<key>` of each option the discoveries declare, for the host to know them at startup. */
    val declared: List<Pair<String, List<ProviderOption<*>>>>
        get() = discoveries.values.map { "$PREFIX.${it.type}" to it.options }

    /** The discovery of [type]; refused, naming the types there are, when none is. */
    fun of(type: String): PeerDiscovery = configNotNull(
        discoveries[type.trim().lowercase()],
        "wow.peer.discovery",
        "Set it to one of ${discoveries.keys}, or add the provider of $type.",
    ) { "wow.peer.discovery is $type, which no peer discovery provides." }

    companion object {
        /** The key under `wow` a discovery's settings are under, `wow.peer.<type>`. */
        const val PREFIX: String = "peer"

        /** Wow's discoveries, the classpath's and [beans], by type, the last found of each kept. */
        fun load(classLoader: ClassLoader?, beans: List<PeerDiscovery> = emptyList()): PeerDiscoveries {
            val loader = classLoader ?: PeerDiscoveries::class.java.classLoader
            val classpath = ServiceLoader.load(PeerDiscovery::class.java, loader).toList()
            val discoveries =
                (listOf(DnsPeerDiscovery(), StaticPeerDiscovery) + classpath + beans).associateBy { it.type }
            return PeerDiscoveries(
                discoveries,
                PeerDiscoveryDuplicate.of(classpath, "classpath provider", discoveries) +
                    PeerDiscoveryDuplicate.of(beans, "bean", discoveries),
            )
        }
    }
}

/** `wow.peer.discovery=static`: the peers' `wow.peers.<context>.url` alone, no other target. */
internal object StaticPeerDiscovery : PeerDiscovery {
    override val type: String = "static"

    override fun open(config: PeerDiscoveryConfig): PeerTargets = object : PeerTargets {
        override suspend fun targetsOf(service: String, context: String): List<URI> = emptyList()
    }
}

/**
 * `wow.peer.discovery=dns`, the default: a peer service's nodes are the targets of the DNS SRV records
 * `name-template` names after it, `_internal._tcp.{service}-cluster.{namespace}.svc` by default, each
 * `http://<target>:<port>`. Kubernetes publishes one such record per pod behind a headless Service, whose targets
 * resolve to the pods' IPs, the addresses their nodes advertise. A peer's `{namespace}` is its `namespaces.<service>`,
 * else the node's own: `namespace`, else that of the pod's service account, from [namespaceFile].
 */
@InternalWowApi
class DnsPeerDiscovery(
    private val lookup: SrvLookup? = null,
    private val namespaceFile: Path = SERVICE_ACCOUNT_NAMESPACE,
) : PeerDiscovery {
    override val type: String = TYPE

    override val options: List<ProviderOption<*>> = listOf(NAME_TEMPLATE, NAMESPACE, NAMESPACES)

    override fun open(config: PeerDiscoveryConfig): PeerTargets {
        val template = config.settings.option(NAME_TEMPLATE)
        val namespaces = config.settings.options(NAMESPACES).mapValues { it.value.trim() }
            .filterValues { it.isNotEmpty() }
        configCheck(
            namespaces.isEmpty() || NAMESPACE_PLACEHOLDER in template,
            "${config.key}.${NAMESPACES.key}",
            null,
            "Put $NAMESPACE_PLACEHOLDER in ${config.key}.${NAME_TEMPLATE.key} where a peer's namespace goes, as its " +
                "default does: $DEFAULT_NAME_TEMPLATE.",
        ) {
            "${config.key}.${NAMESPACES.key} places peers ${namespaces.keys} in other namespaces, but " +
                "${config.key}.${NAME_TEMPLATE.key}, $template, names no namespace."
        }
        val namespace = config.settings.option(NAMESPACE) ?: namespaceOf(namespaceFile)
        return DnsPeerTargets(template, lookup ?: JndiSrvLookup(), namespaces, namespace)
    }

    @InternalWowApi
    companion object {
        private val logger = KotlinLogging.logger {}
        const val TYPE: String = "dns"
        const val DEFAULT_NAME_TEMPLATE: String = "_internal._tcp.{service}-cluster.{namespace}.svc"
        private const val NAMESPACE_PLACEHOLDER = "{namespace}"

        /** Where Kubernetes gives a pod the namespace of its service account. */
        @JvmField
        val SERVICE_ACCOUNT_NAMESPACE: Path = Path.of("/var/run/secrets/kubernetes.io/serviceaccount/namespace")

        /** The SRV name of a peer service's internal port. */
        @JvmField
        val NAME_TEMPLATE: ProviderOption.Defaulted<String> = ProviderOption.string(
            "name-template",
            "the SRV name of a peer service's internal port, {service} its name (spring.application.name) and " +
                "{namespace} its namespace: by default the headless Service <service>-cluster in that namespace and " +
                "its port named internal, the records Kubernetes publishes for them. A name without a trailing dot is " +
                "tried as a resolver tries it: under each search domain of the node's /etc/resolv.conf and as given, " +
                "as given first when it has at least the resolver's ndots dots; the records' targets are the nodes " +
                "and their ports.",
            DEFAULT_NAME_TEMPLATE,
        )

        /** The node's own namespace. */
        @JvmField
        val NAMESPACE: ProviderOption<String> = ProviderOption.string(
            "namespace",
            "the node's own namespace, the {namespace} of each peer that namespaces does not place elsewhere: on " +
                "Kubernetes, the pod's metadata.namespace (the downward API), as the Wow chart sets it. Unset, the " +
                "namespace of the pod's service account, from /var/run/secrets/kubernetes.io/serviceaccount/namespace; " +
                "a call that needs a namespace when neither gives one fails, naming this key.",
        )

        /** The namespaces of peer services outside the node's own. */
        @JvmField
        val NAMESPACES: ProviderOption<Map<String, String>> = ProviderOption.map(
            "namespaces",
            "the namespaces of the peer services outside the node's own, by service name " +
                "(wow.peer.dns.namespaces.<service>): the {namespace} of their SRV names. Set them in a YAML file or " +
                "SPRING_APPLICATION_JSON: an environment variable loses the dashes of a service's name.",
        )

        /**
         * The namespace in [file], the pod's service account's; null when there is none, as off Kubernetes, or when
         * the file cannot be read (warned of once, naming the file and the failure, #8025).
         */
        fun namespaceOf(file: Path): String? = try {
            Files.readString(file).trim().takeIf { it.isNotEmpty() }
        } catch (_: NoSuchFileException) {
            null
        } catch (failure: IOException) {
            logger.warn(failure) {
                "Could not read the service account namespace from $file (${failureReason(failure)}); " +
                    "no namespace is taken from it."
            }
            null
        }
    }
}

/**
 * A DNS SRV lookup: the records of [name], as a resolver finds them, none when it answers that there are none. A lookup
 * that gets no such answer (a resolver that refuses or fails) throws a [NamingException], which the peer reads as a
 * failure, not as no records.
 */
@InternalWowApi
fun interface SrvLookup {
    fun srv(name: String): List<SrvRecord>
}

/** One SRV record: its [priority], [weight], [port] and [target], the host name of a node. */
@InternalWowApi
data class SrvRecord(val priority: Int, val weight: Int, val port: Int, val target: String)

/**
 * The SRV records of a peer service, cached for [REFRESH] (the TTL Kubernetes' DNS gives them): looked up on the
 * service's first request, again once that is past, the last records found kept while a lookup finds none or fails,
 * and again at once when every target failed to connect ([unreachable]), at most once per [REFRESH], so a rollout that
 * moves every node heals without waiting. A peer's `{namespace}` is its entry of `namespaces`, else `namespace`, the
 * node's own, needed only when a lookup's name has one.
 *
 * A lookup blocks (the JDK's DNS provider), so it runs on [blocking], off the caller's thread (a server's event loop
 * for a route's peer call), and its caller leaves it after [lookupTimeout], whether or not it ever ends: a resolver
 * that does not answer costs a lookup's caller that long at most, and the peer answers what was last found, as a
 * lookup that fails does, until [REFRESH] is past. A lookup left running is not started again: the peer's next lookup
 * waits for it, so a peer holds one blocked thread at most, and a peer not reached while it runs is not looked up
 * again at once.
 *
 * A peer's warnings are logged apart from one another: a lookup that finds no record (naming the keys that place the
 * records) and one that does not answer, each once for the peer's life; a lookup that fails (naming the failure, which
 * says what went wrong, not keys to set), once per outage, which a lookup the resolver answers, with records or without,
 * ends.
 */
internal class DnsPeerTargets(
    private val template: String,
    private val lookup: SrvLookup,
    private val namespaces: Map<String, String> = emptyMap(),
    private val namespace: String? = null,
    private val clock: TimeSource = TimeSource.Monotonic,
    private val blocking: CoroutineDispatcher = Dispatchers.IO,
    private val lookupTimeout: Duration = LOOKUP_TIMEOUT,
) : PeerTargets {
    private val peers = ConcurrentHashMap<String, Peer>()

    /** Where lookups run, apart from their callers: a caller that leaves one does not end it. */
    private val lookups = CoroutineScope(SupervisorJob() + blocking)

    /** One peer service's records, and when they were looked up. */
    private class Peer {
        val lock = Mutex()

        @Volatile
        var targets: List<URI> = emptyList()

        @Volatile
        var looked: TimeMark? = null

        @Volatile
        var forced: TimeMark? = null

        /** The warnings logged for this peer, each once; under [lock]. */
        private val warned = EnumSet.noneOf(Warning::class.java)

        /** Logs [message] unless the warning of [kind] was logged before. */
        fun warnOnce(kind: Warning, message: () -> String) {
            if (warned.add(kind)) logger.warn(message)
        }

        /** The resolver answered: an outage, if one was warned of, is over, and the next one is warned of again. */
        fun answered() {
            warned.remove(Warning.FAILED)
        }

        /** The lookup under way, or the last one; under [lock]. */
        @Volatile
        var underWay: Deferred<List<SrvRecord>>? = null

        /** The generation of [targets], counted by the lookups that found the nodes; under [lock]. */
        var generation: Long = 0

        fun fresh(): Boolean = looked?.let { it.elapsedNow() < REFRESH } == true
    }

    /** A peer's warnings: no record found, a lookup that failed, one that did not answer. */
    private enum class Warning { NO_RECORD, FAILED, SLOW }

    override suspend fun targetsOf(service: String, context: String): List<URI> {
        val peer = peers.computeIfAbsent(service) { Peer() }
        if (peer.fresh()) return peer.targets
        peer.lock.withLock {
            if (peer.fresh()) return peer.targets
            val name = nameOf(service, context)
            val outcome = lookUp(peer, name)
            val found = outcome?.getOrNull()
            if (found == null) {
                val failure = outcome?.exceptionOrNull()
                val kept = "the peer keeps the ${peer.targets.size} targets found last and is looked up again in $REFRESH"
                if (failure == null) {
                    peer.warnOnce(Warning.SLOW) {
                        "The SRV lookup of $name, the internal port of peer $service (context $context), did not " +
                            "answer within $lookupTimeout: $kept."
                    }
                } else {
                    peer.warnOnce(Warning.FAILED) {
                        "The SRV lookup of $name, the internal port of peer $service (context $context), failed " +
                            "(${failure.message ?: failure.javaClass.simpleName}): $kept."
                    }
                }
            } else {
                peer.answered()
                val targets = found.sortedWith(compareBy<SrvRecord> { it.priority }.thenByDescending { it.weight })
                    .mapNotNull(::uriOf)
                if (targets.isNotEmpty()) {
                    // A new generation for every lookup that found the nodes: the client brings back a node it bypassed.
                    peer.targets = PeerList(targets, ++peer.generation)
                } else {
                    peer.warnOnce(Warning.NO_RECORD) {
                        "No SRV record of $name, the internal port of peer $service (context $context): set " +
                            "wow.peer.dns.namespaces.$service when it runs in another namespace, " +
                            "${peerUrlKey(context)}, or wow.peer.dns.name-template to the records' name."
                    }
                }
            }
            peer.looked = clock.markNow()
            return peer.targets
        }
    }

    /**
     * The records of [name], as [peer]'s lookup under way finds them, else a new one's: a failure when it fails
     * ([NamingException]), apart from finding none; null when it does not answer within [lookupTimeout], left running
     * for the peer's next lookup.
     */
    private suspend fun lookUp(peer: Peer, name: String): Result<List<SrvRecord>>? {
        val running = peer.underWay?.takeIf { it.isActive }
            ?: lookups.async { lookup.srv(name) }.also { peer.underWay = it }
        return try {
            withTimeoutOrNull(lookupTimeout) { running.await() }?.let { Result.success(it) }
        } catch (failure: NamingException) {
            logger.debug(failure) { "The SRV lookup of $name failed." }
            Result.failure(failure)
        }
    }

    override fun close() {
        lookups.cancel()
    }

    /** The HTTP base URI of [record], or null when its target is empty (RFC 2782 `.`), invalid, or its port out of range. */
    private fun uriOf(record: SrvRecord): URI? {
        val host = record.target.trimEnd('.').removePrefix("[").removeSuffix("]")
        if (host.isEmpty() || record.port !in 1..MAX_PORT) return null
        return try {
            URI("http", null, host, record.port, null, null, null)
                .takeIf { it.userInfo == null && it.host != null }
        } catch (_: URISyntaxException) {
            null
        }
    }

    override fun unreachable(service: String, context: String) {
        val peer = peers[service] ?: return
        // A lookup under way is waited for, not started again: forcing one would cost the next request its bound.
        if (peer.underWay?.isActive == true) return
        if (peer.forced?.let { it.elapsedNow() < REFRESH } == true) return
        peer.forced = clock.markNow()
        peer.looked = null
    }

    /**
     * The SRV name of [service], which serves [context]; a misuse, naming the keys that give one, when the name needs
     * a namespace and none is known (off Kubernetes, with nothing configured).
     */
    fun nameOf(service: String, context: String = service): String {
        val name = template.replace(SERVICE, service)
        if (NAMESPACE !in name) return name
        val namespace = namespaces[service] ?: namespace
        checkUse(namespace != null) {
            "Peer $service (context $context) is looked up by the SRV name $template, and no namespace is known for " +
                "its $NAMESPACE: set wow.peer.dns.namespace to the node's own (on Kubernetes, the pod's " +
                "metadata.namespace), wow.peer.dns.namespaces.$service to the peer's, or ${peerUrlKey(context)}."
        }
        return name.replace(NAMESPACE, namespace)
    }

    companion object {
        private val logger = KotlinLogging.logger {}
        private const val SERVICE = "{service}"
        private const val NAMESPACE = "{namespace}"
        private const val MAX_PORT = 65535

        /**
         * How long a peer's records are kept before they are looked up again: a peer list's, which bounds how long a
         * client bypasses a node that did not answer ([PeerList.REFRESH]).
         */
        val REFRESH: Duration = PeerList.REFRESH

        /**
         * How long a lookup may take before it is given up: under the JDK's DNS provider's own retries against a
         * resolver that does not answer (about 15 seconds a name), above a healthy answer's milliseconds.
         */
        val LOOKUP_TIMEOUT: Duration = 5.seconds
    }
}

/**
 * The SRV lookup of the JDK's DNS provider (JNDI), with the search domains of the node's resolver: a [name] without a
 * trailing dot is tried under each `search` domain of [resolvConf] and as given, the first that has records answering,
 * as given first when it has at least the resolver's `ndots` dots (`options ndots:n`, 1 by default; Kubernetes gives
 * its pods 5); a name with one is absolute. [resolvConf] is read once; it is absent on a developer's machine, where a
 * name is tried as given alone.
 */
@InternalWowApi
class JndiSrvLookup(
    resolvConf: Path = RESOLV_CONF,
    private val query: (name: String) -> List<SrvRecord> = Companion::records,
) : SrvLookup {
    private val search: List<String>
    private val ndots: Int

    init {
        val configured = lines(resolvConf)
        search = searchDomainsOf(configured)
        ndots = ndotsOf(configured)
    }

    /**
     * The records of the first of [name]'s [candidates] that has some. Every candidate is asked in turn, whatever an
     * earlier one met: a candidate whose query fails does not stop the others. When none has records and one failed,
     * the lookup fails, since a name it could not read may hold them, even when the others answered that they have
     * none; the failure names the first failure, with its own cause, and the candidates that failed, and its cause is
     * that first failure. When none failed, there is no record. The candidates are tried within one lookup, which its
     * peer awaits within the lookup's one bound however many it tries ([DnsPeerTargets]).
     */
    override fun srv(name: String): List<SrvRecord> {
        val failed = mutableListOf<Pair<String, NamingException>>()
        for (candidate in candidates(name)) {
            val records = try {
                query(candidate)
            } catch (failure: NamingException) {
                failed += candidate to failure
                continue
            }
            if (records.isNotEmpty()) return records
        }
        if (failed.isEmpty()) return emptyList()
        val (_, first) = failed.first()
        val why = listOfNotNull(first.explanation ?: first.javaClass.simpleName, first.rootCause).joinToString(": ")
        throw NamingException("$why, asking ${failed.joinToString { it.first }}").apply { rootCause = first }
    }

    /** The names [name] is tried as, in order. */
    fun candidates(name: String): List<String> {
        if (name.endsWith('.')) return listOf(name)
        val searched = search.map { "$name.$it" }
        return if (name.count { it == '.' } >= ndots) listOf(name) + searched else searched + name
    }

    @InternalWowApi
    companion object {
        private val logger = KotlinLogging.logger {}
        private const val DNS_FACTORY = "com.sun.jndi.dns.DnsContextFactory"
        private const val SRV = "SRV"
        private const val SRV_FIELDS = 4

        @JvmField
        val RESOLV_CONF: Path = Path.of("/etc/resolv.conf")

        /**
         * The SRV records of the absolute [name], as the JDK's DNS provider finds them, from the node's DNS servers
         * unless [settings] names others (`java.naming.provider.url`); none when the resolver answers that the name has
         * none or does not exist. Any other answer, or none (a resolver that refuses, fails or does not answer), is a
         * failure, thrown as the provider's [NamingException]: it is no answer about the records. An answer the provider
         * takes as one (a truncated answer whose retry over TCP failed) is read as it came.
         */
        @JvmOverloads
        fun records(name: String, settings: Map<String, String> = emptyMap()): List<SrvRecord> = try {
            val context = InitialDirContext(Hashtable(mapOf("java.naming.factory.initial" to DNS_FACTORY) + settings))
            try {
                val values = context.getAttributes(name, arrayOf(SRV)).get(SRV) ?: return emptyList()
                (0 until values.size()).mapNotNull { parse(values.get(it).toString()) }
            } finally {
                context.close()
            }
        } catch (_: NameNotFoundException) {
            emptyList()
        }

        /** One SRV record's text, `priority weight port target`; null when it is not one. */
        fun parse(text: String): SrvRecord? {
            val fields = text.trim().split(Regex("\\s+"))
            if (fields.size != SRV_FIELDS) return null
            val (priority, weight, port) = fields.take(SRV_FIELDS - 1).map { it.toIntOrNull() ?: return null }
            return SrvRecord(priority, weight, port, fields[SRV_FIELDS - 1])
        }

        /** The `search` domains of [resolvConf], in order; none when the file is absent or unreadable. */
        fun searchDomains(resolvConf: Path): List<String> = searchDomainsOf(lines(resolvConf))

        /**
         * The `ndots` of [resolvConf]'s `options`, the last one given, at most [MAX_NDOTS] as the resolver caps it:
         * the dots a name needs to be tried as given before the search domains; [DEFAULT_NDOTS] when none is given.
         */
        fun ndots(resolvConf: Path): Int = ndotsOf(lines(resolvConf))

        private fun searchDomainsOf(lines: List<String>): List<String> = lines
            .filter { it.startsWith("search ") || it.startsWith("domain ") }
            .flatMap { it.split(Regex("\\s+")).drop(1) }
            .filter { it.isNotBlank() }
            .map { it.trimEnd('.') }
            .distinct()

        private fun ndotsOf(lines: List<String>): Int = lines
            .filter { it.startsWith("options ") }
            .flatMap { it.split(Regex("\\s+")).drop(1) }
            .filter { it.startsWith("ndots:") }
            .mapNotNull { it.removePrefix("ndots:").toIntOrNull() }
            .lastOrNull()?.coerceIn(0, MAX_NDOTS) ?: DEFAULT_NDOTS

        private const val DEFAULT_NDOTS = 1
        private const val MAX_NDOTS = 15

        /**
         * The lines of [resolvConf] without their comments; none when the file is absent, or when it cannot be read
         * (warned of once, naming the file and the failure, #8025).
         */
        private fun lines(resolvConf: Path): List<String> = try {
            Files.readAllLines(resolvConf).map { it.substringBefore('#').trim() }
        } catch (_: NoSuchFileException) {
            emptyList()
        } catch (failure: IOException) {
            logger.warn(failure) {
                "Could not read resolver configuration from $resolvConf (${failureReason(failure)}); " +
                    "using no search domains and ndots=$DEFAULT_NDOTS."
            }
            emptyList()
        }
    }
}

/**
 * Where the node finds its peers: a context's public routes at its `wow.peers.<context>.public-url`;
 * its internal port at its `wow.peers.<context>.url` when set, else at the [targets] of its service, [serviceOf] the
 * context, as the peer's contract or Manifest names it. A context it can find either way [reaches], without a lookup.
 */
internal class PeerEndpoints(
    private val publicUrls: Map<String, URI>,
    private val internalUrls: Map<String, URI>,
    private val serviceOf: (context: String) -> String?,
    private val targets: PeerTargets,
    private val discovers: Boolean,
) : EndpointResolver, AutoCloseable {
    private val checked = EndpointResolver.of(publicUrls, internalUrls)

    override suspend fun resolve(context: String, port: Port): URI? = resolveAll(context, port).firstOrNull()

    override suspend fun resolveAll(context: String, port: Port): List<URI> {
        checked.resolve(context, port)?.let { return listOf(it) }
        if (port == Port.PUBLIC || !discovers) return emptyList()
        return serviceOf(context)?.let { targets.targetsOf(it, context) }.orEmpty()
    }

    override suspend fun reaches(context: String, port: Port): Boolean =
        checked.resolve(context, port) != null || port == Port.INTERNAL && discovers && serviceOf(context) != null

    override fun unreachable(context: String, port: Port) {
        if (port == Port.INTERNAL && context !in internalUrls) {
            serviceOf(context)?.let { targets.unreachable(it, context) }
        }
    }

    override fun close() = targets.close()

    companion object {
        /**
         * The endpoints of [properties]' peers, their internal ports found as `wow.peer.discovery` says among
         * [discoveries], [serviceOf] each context. A peer of `wow.peers` called in service mode that nothing can find
         * (no `url`, and either the `static` discovery or no service name for it) refuses the start; an entry for one
         * of [localContexts], the contexts the node serves and never calls over HTTP, is not checked: several services
         * share one file of peers. Two discoveries of one type from one source are warned of here, once, by the node
         * that uses them ([PeerDiscoveryDuplicate.report]).
         */
        fun of(
            properties: WowProperties,
            discoveries: PeerDiscoveries,
            settings: ProviderSettingsSource,
            localContexts: Set<String>,
            serviceOf: (context: String) -> String?,
        ): PeerEndpoints {
            PeerDiscoveryDuplicate.report(discoveries.duplicates)
            val type = properties.peer.discovery.trim().lowercase()
            val discovery = discoveries.of(type)
            val discovers = discovery !== StaticPeerDiscovery
            // A peer called in user mode goes to its public routes, whose own URL it has.
            val unlisted = properties.peers.filterKeys { it !in localContexts }.filterValues {
                it.url == null && (it.mode ?: properties.peer.mode) == PeerMode.SERVICE
            }.keys
            unlisted.forEach { context ->
                configCheck(
                    discovers && serviceOf(context) != null,
                    peerUrlKey(context),
                    null,
                    "Set it to the peer's internal port, http://host:port.",
                ) {
                    if (discovers) {
                        "Peer $context has no url, and no contract on the class path names its service to look up."
                    } else {
                        "Peer $context has no url, and wow.peer.discovery is static."
                    }
                }
            }
            val config = PeerDiscoveryConfig.of(
                type,
                settings.options("wow.${PeerDiscoveries.PREFIX}.$type", discovery.options)
            )
            return PeerEndpoints(
                properties.peers.mapNotNull { (context, target) -> target.publicUrl?.let { context to it } }.toMap(),
                properties.peers.mapNotNull { (context, target) -> target.url?.let { context to it } }.toMap(),
                serviceOf,
                PortProviders.configured(config.key) { discovery.open(config) },
                discovers,
            )
        }
    }
}

/** Spring Boot's map-binding spelling of a peer context's internal URL key: bracketed when [context] holds a dot. */
private fun peerUrlKey(context: String): String =
    if ('.' in context) "wow.peers.[$context].url" else "wow.peers.$context.url"

/** A concise failure summary naming the exception's type and its message when present. */
private fun failureReason(failure: IOException): String {
    val type = failure.javaClass.simpleName
    val message = failure.message?.takeIf { it.isNotBlank() }
    return if (message == null) type else "$type: $message"
}
