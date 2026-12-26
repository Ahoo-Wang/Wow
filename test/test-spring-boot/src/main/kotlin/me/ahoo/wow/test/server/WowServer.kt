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

package me.ahoo.wow.test.server

import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.client.CommandResults
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.Problems
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.http.internal.InternalPort
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.spi.config.peerContextKey
import me.ahoo.wow.spi.json.WowJson
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.http.client.ReactorResourceFactory
import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * Starts the Wow application [App] for a test, with [profiles] active, as [wowServer] of its class does.
 *
 * ```kotlin
 * wowServer<BankServer>("dev").use { server ->
 *     val alice = Caller.of(subject = "alice")
 *     server.commands(alice).wait(OpenAccount("Alice"), "alice")
 *     server.queries(alice).snapshots<AccountState>().state("alice")!!.state.owner.assert().isEqualTo("Alice")
 * }
 * ```
 */
inline fun <reified App : Any> wowServer(
    vararg profiles: String,
    properties: Map<String, Any?> = emptyMap(),
    sources: List<Class<*>> = emptyList(),
    clock: Clock? = null,
    topics: InMemoryTopics? = null,
    peers: List<FakePeer> = emptyList(),
): WowServer = wowServer(App::class.java, profiles.toList(), properties, sources, clock, topics, peers)

/**
 * Starts the Wow application of [application] and [sources] for a test, with [profiles] active, and gives it back
 * running: both its ports bound on the loopback interface, at ports the system chooses, and its drain, stop and wait
 * timeouts short ([TEST_PROPERTIES]), so the test reaches it at once and closing it ([WowServer.close]) is quick.
 * [properties] add to them and override them, as command-line arguments, over the application's own configuration;
 * a null value leaves a key out. A [clock] is the node's: every wall time it and its stores read, so a test fixes or
 * moves time in one place.
 *
 * It runs as its profiles say, as a deployment does: a node in development only in a profile of `wow.dev-profiles`
 * (`dev`) its test states, never by its loopback ports. In development it keeps its data in memory without a durable
 * backend, takes its callers from the development headers without a `CallerResolver`, and keeps its topics in its JVM
 * (`wow.transport=auto` with no transport configured). Without such a profile it refuses what a deployment refuses: no
 * durable backend, no `CallerResolver`, nothing saying who authorizes the public port, topics in memory. The kit adds
 * no profile of its own. [topics] are those topics, given, when a test writes to them before the node starts (another
 * context's published stream, say) or servers share them: the node takes them in place of its own, with
 * `wow.transport=memory`, which only a development node may, and leaves them open when it closes.
 *
 * ```kotlin
 * val topics = InMemoryTopics().apply { publishStateEvent(orderRef, listOf(OrderStockConfirmed), state = orderState) }
 * wowServer<PaymentServer>("dev", topics = topics)
 * ```
 *
 * [peers] are fakes of the services it calls ([fakePeer]): each one's context is called at its URL
 * (`wow.peers.<context>.url`).
 */
fun wowServer(
    application: Class<*>,
    profiles: List<String> = emptyList(),
    properties: Map<String, Any?> = emptyMap(),
    sources: List<Class<*>> = emptyList(),
    clock: Clock? = null,
    topics: InMemoryTopics? = null,
    peers: List<FakePeer> = emptyList(),
): WowServer = startWowServer(application, profiles, properties, sources, clock, topics, peers)

/**
 * Starts the Wow application [App] for a test in explicit in-memory mode ([WowTestInMemoryInitializer]), with
 * [profiles] active (such as `"test"`), without activating the `dev` profile or modifying `wow.dev-profiles` in
 * `application-test.yaml`.
 *
 * ```kotlin
 * wowInMemoryServer<BankServer>("test").use { server ->
 *     val alice = Caller.of(subject = "alice")
 *     server.commands(alice).wait(OpenAccount("Alice"), "alice")
 * }
 * ```
 */
inline fun <reified App : Any> wowInMemoryServer(
    vararg profiles: String,
    properties: Map<String, Any?> = emptyMap(),
    sources: List<Class<*>> = emptyList(),
    clock: Clock? = null,
    topics: InMemoryTopics? = null,
    peers: List<FakePeer> = emptyList(),
): WowServer = wowInMemoryServer(App::class.java, profiles.toList(), properties, sources, clock, topics, peers)

/**
 * Starts [application] as [wowServer] does, additionally applying [WowTestInMemoryInitializer] so the test opts into
 * Wow's in-memory backend and in-memory topics under [profiles] (such as `listOf("test")`) without changing
 * `wow-spring-boot`'s fail-closed `wow.dev-profiles` default. Explicit [properties] still override the in-memory
 * defaults.
 */
fun wowInMemoryServer(
    application: Class<*>,
    profiles: List<String> = emptyList(),
    properties: Map<String, Any?> = emptyMap(),
    sources: List<Class<*>> = emptyList(),
    clock: Clock? = null,
    topics: InMemoryTopics? = null,
    peers: List<FakePeer> = emptyList(),
): WowServer = startWowServer(
    application,
    profiles,
    properties,
    sources,
    clock,
    topics,
    peers,
    initializers = listOf(WowTestInMemoryInitializer()),
)

internal fun startWowServer(
    application: Class<*>,
    profiles: List<String>,
    properties: Map<String, Any?>,
    sources: List<Class<*>>,
    clock: Clock?,
    topics: InMemoryTopics?,
    peers: List<FakePeer>,
    initializers: List<ApplicationContextInitializer<ConfigurableApplicationContext>> = emptyList(),
): WowServer {
    val transport = topics?.let { mapOf(TRANSPORT to MEMORY) }.orEmpty()
    val called = peers.associate { "${peerContextKey(it.context)}.url" to it.url }
    val arguments = (TEST_PROPERTIES + transport + called + properties).mapNotNull { (key, value) ->
        value?.let { "--$key=$it" }
    }
    val builder = SpringApplicationBuilder(application, *sources.toTypedArray()).profiles(*profiles.toTypedArray())
        .initializers(OWN_EVENT_LOOPS, *initializers.toTypedArray())
    clock?.let { given -> builder.initializers(singleton(CLOCK, given)) }
    topics?.let { given -> builder.initializers(singleton(TOPICS, given)) }
    val context = builder.run(*arguments.toTypedArray())
    return WowServer(context)
}

/** Registers [instance] as the bean [name]: one the context neither initializes nor destroys, a test's own. */
private fun singleton(name: String, instance: Any) = ApplicationContextInitializer<ConfigurableApplicationContext> {
    it.beanFactory.registerSingleton(name, instance)
}

/**
 * The properties a test server starts with: its public and internal ports on the loopback interface, each at a port the
 * system chooses, so no other process takes a port picked before it binds it, and the timeouts a node waits on at
 * its close short, as a test's few commands need.
 */
val TEST_PROPERTIES: Map<String, Any> = mapOf(
    "spring.main.banner-mode" to "off",
    "server.port" to 0,
    "server.address" to LOOPBACK,
    "wow.internal.port" to 0,
    "wow.internal.host" to LOOPBACK,
    "wow.cluster.drain-timeout" to "1s",
    "wow.subscription.stop-timeout" to "2s",
    "wow.subscription.checkpoint-interval" to "100ms",
    "wow.wait.max-timeout" to "15s",
)

private const val LOOPBACK = "127.0.0.1"

/** The name of a test's clock bean, which takes the place of the node's. */
private const val CLOCK = "wowTestClock"

/** The name of a test's topics bean, which takes the place of the node's in-memory topics. */
private const val TOPICS = "wowTestTopics"

private const val TRANSPORT = "wow.transport"
private const val MEMORY = "memory"

/**
 * Gives the server's public port event loops of its own, which closing it disposes: Spring Boot's `ReactorResourceFactory`
 * stops using reactor-netty's global loops before it initializes, and keeps every other setting it binds (its
 * `spring.reactor.netty.shutdown-quiet-period` among them). The global loops are every server's of the JVM, and closing
 * one disposes them: a test that closed one server would stop every other one's ports, a peer's or a long-lived
 * fixture's.
 */
private val OWN_EVENT_LOOPS = ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
    context.beanFactory.addBeanPostProcessor(OwnEventLoops)
}

/** Turns off the global resources of every `ReactorResourceFactory` before it initializes ([OWN_EVENT_LOOPS]). */
private object OwnEventLoops : BeanPostProcessor {
    override fun postProcessBeforeInitialization(bean: Any, beanName: String): Any {
        if (bean is ReactorResourceFactory) bean.isUseGlobalResources = false
        return bean
    }
}

/**
 * A Wow application a test started ([wowServer]): its [context], the [publicPort] and [internalPort] it bound, and
 * clients of them. A test drives the service as its users do, with the typed clients of the public port ([commands]
 * and [queries]), or as a peer service calling its internal port ([serviceCommands] and [serviceQueries]), both
 * through the `wow-client` a peer calls with. The JSON clients ([http], [internal]) are for what the wire itself must
 * show: a route's shape, a header, a problem's members ([Answer.problem]). Closing it closes the application and every
 * client.
 *
 * ```kotlin
 * val alice = Caller.owner("alice")
 * server.commands(alice).wait(Deposit(100), "alice").version.assert().isEqualTo(2)
 * val account = server.queries(alice).snapshots<AccountState>().state("alice")!!
 * assertRejected { server.commands(alice).wait(Withdraw(150), "alice") }
 *     .code.assert().isEqualTo("bank.account.insufficient-balance")
 * ```
 */
class WowServer(val context: ConfigurableApplicationContext) : AutoCloseable {
    /** The port of the public server: the HTTP API. */
    val publicPort: Int = context.environment.getRequiredProperty("local.server.port", Int::class.java)

    /** The port of the internal server: the cluster channel, the wait signals, the services' calls. */
    val internalPort: Int = context.getBean(InternalPort::class.java).boundPort

    /** A client of the public port. */
    val http: WowHttp = WowHttp(URI.create("http://$LOOPBACK:$publicPort"))

    private val internalBase: URI = URI.create("http://$LOOPBACK:$internalPort")

    private var internalHttp: WowHttp? = null

    /** A client of the internal port, made on first use. */
    val internal: WowHttp
        get() = internalHttp ?: WowHttp(internalBase).also { internalHttp = it }

    /**
     * The typed clients of the public port, one per credential, each made on first use: they name the commands and
     * models of the contracts the node read, and send to its own contexts alone.
     */
    private val clients = ConcurrentHashMap<UserCredential, WowClient>()

    /**
     * The typed clients of the internal port, one per calling service name, each made on first use: they name the
     * commands and models of the contracts the node read, and send to its own contexts alone.
     */
    private val serviceClients = ConcurrentHashMap<String, WowClient>()

    private fun clientOf(credential: UserCredential): WowClient = clients.computeIfAbsent(credential) {
        val contracts = bean<ContractDirectory>()
        WowClient.openUser(
            credential,
            EndpointResolver.of(contracts.localContexts.associateWith { http.base }),
            contracts = contracts.fragments,
        )
    }

    private fun serviceClientOf(serviceName: String): WowClient = serviceClients.computeIfAbsent(serviceName) {
        val contracts = bean<ContractDirectory>()
        WowClient.openService(
            serviceName,
            EndpointResolver.of(emptyMap(), contracts.localContexts.associateWith { internalBase }),
            contracts = contracts.fragments,
        )
    }

    /**
     * The command client of the public port, sending as [caller]: the `wow-client` a peer calls with, in user mode. It
     * sends the commands of the contexts the server serves as objects, system commands among them (a lifecycle
     * command, a snapshot rebuild, a job's command), waits as their wait plans say, and throws a rejection as a
     * `CommandRejectedException`, any other problem as a `WowProblemException`, each with its error code; a command of
     * another context fails, as no endpoint is known for it.
     *
     * The caller goes as [credential] writes it: the development identity headers by default
     * ([UserCredential.DEVELOPMENT]), which the host reads in a development profile (`dev`) with no `CallerResolver` of
     * the application's and CoSec off; for a server that authenticates otherwise, the credential it reads (a CoSec
     * identity, a test's own header). Each credential has a client of its own: pass the same one to reuse it.
     */
    fun commands(caller: Caller, credential: UserCredential = UserCredential.DEVELOPMENT): CommandClient =
        clientOf(credential).commands.of(caller)

    /**
     * The queries of the public port as [caller], sent as [commands] sends, with [credential]: the states, snapshots,
     * events and datasets of the contexts the server serves, by their state classes, read as that caller may.
     */
    fun queries(caller: Caller, credential: UserCredential = UserCredential.DEVELOPMENT): Queries =
        clientOf(credential).queries.of(caller)

    /**
     * The command client of the internal port, calling as the service named [serviceName] (`Wow-Service`) for [caller]:
     * the `wow-client` a peer calls with, in service mode. It sends the commands of the contexts the server serves as
     * objects (including internal and system commands permitted by `wow.callers.<serviceName>.commands`), asserting
     * [caller] as the root context (`Wow-Call`), and throws a rejection as a `CommandRejectedException`, any other
     * problem as a `WowProblemException`, each with its error code; a command of another context fails, as no endpoint
     * is known for it.
     *
     * Each [serviceName] has a client of its own, reused across calls and closed with this server.
     */
    fun serviceCommands(serviceName: String, caller: Caller): CommandClient =
        serviceClientOf(serviceName).commands.of(caller)

    /**
     * The queries of the internal port as the service named [serviceName] (`Wow-Service`) for [caller], sent as
     * [serviceCommands] sends: the states, snapshots, events and datasets of the contexts the server serves, by their
     * state classes, read as that service (`wow.callers.<serviceName>.reads`) and caller may.
     */
    fun serviceQueries(serviceName: String, caller: Caller): Queries =
        serviceClientOf(serviceName).queries.of(caller)

    /** The application's bean of [type]. */
    fun <T : Any> bean(type: Class<T>): T = context.getBean(type)

    /** The application's bean of [T]. */
    inline fun <reified T : Any> bean(): T = bean(T::class.java)

    override fun close() {
        try {
            context.close()
        } finally {
            http.close()
            internalHttp?.close()
            clients.values.forEach { it.close() }
            serviceClients.values.forEach { it.close() }
        }
    }
}

/** The methods whose request [WowHttp] sends as `application/json` with no body too. */
private val TYPED_METHODS = setOf("POST", "PUT", "PATCH")

private const val TYPE_HEADER = "Content-Type"

/**
 * A JSON client of a server's port at [base], over HTTP/1.1: each call answers with the status, headers and body the
 * server gave, waiting at most [timeout] for it.
 */
class WowHttp(val base: URI, private val timeout: Duration = Duration.ofSeconds(30)) : AutoCloseable {
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(timeout).build()

    /** `GET` [path] with [headers], as [caller] when one is given. */
    fun get(path: String, headers: Map<String, String> = emptyMap(), caller: Caller? = null): Answer =
        request("GET", path, null, headers, caller)

    /** `POST` [json] to [path] with [headers], as [caller] when one is given; an empty object by default. */
    fun post(
        path: String,
        json: String? = "{}",
        headers: Map<String, String> = emptyMap(),
        caller: Caller? = null,
    ): Answer = request("POST", path, json, headers, caller)

    /**
     * [method] [path] with [headers], sending [json] when it is not null. A request with a body, and a `POST`, `PUT` or
     * `PATCH` without one, goes as `application/json` unless [headers] give a `Content-Type`: a `POST` that executes a
     * command or a service route takes the type with no body too (#7331). A [caller] goes as the development identity
     * headers ([DevelopmentHeaders.of], as `UserCredential.DEVELOPMENT` writes them), which [headers] of the same name
     * override.
     */
    fun request(
        method: String,
        path: String,
        json: String? = null,
        headers: Map<String, String> = emptyMap(),
        caller: Caller? = null,
    ): Answer {
        val sent = mergeHeaders(caller?.let(DevelopmentHeaders::of).orEmpty(), headers)
        val body = json?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()
        val typed = json != null || method.uppercase() in TYPED_METHODS
        val request = HttpRequest.newBuilder(base.resolve(path)).timeout(timeout).method(method, body).apply {
            if (typed && sent.keys.none { it.equals(TYPE_HEADER, ignoreCase = true) }) {
                header(TYPE_HEADER, "application/json")
            }
            sent.forEach { (name, value) -> header(name, value) }
        }.build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        return Answer(response.statusCode(), response.headers().map(), response.body())
    }

    override fun close() {
        client.shutdownNow()
    }

    private fun mergeHeaders(defaults: Map<String, String>, overrides: Map<String, String>): Map<String, String> {
        if (defaults.isEmpty()) return overrides
        if (overrides.isEmpty()) return defaults
        return buildMap {
            defaults.forEach { (name, value) ->
                if (overrides.keys.none { it.equals(name, ignoreCase = true) }) {
                    put(name, value)
                }
            }
            putAll(overrides)
        }
    }
}

/**
 * A server's answer: its [status], [headers] and body, as [text] and, when it is JSON, as [body]; when it is an RFC 9457
 * problem, as [problem] too, and when it answers a command, as its [result].
 */
class Answer(val status: Int, val headers: Map<String, List<String>>, val text: String) {
    /** The body as JSON; null when it is empty or not JSON. */
    val body: JsonNode? by lazy {
        text.takeIf { it.isNotBlank() }?.let { runCatching { WowJson.mapper.readTree(it) }.getOrNull() }
    }

    /**
     * The body as the problem the server answered (`application/problem+json`), its members typed: the [Problem.status],
     * the error [Problem.code], the [Problem.violations], the rejected command's [Problem.result], the aggregate's
     * [Problem.version], what a retry may do ([Problem.retry], with `Retry-After`, seconds or an HTTP date, as
     * [Problem.retryAfter]) and every other member as an extension, read as `wow-client` reads a peer's problem. Null
     * when the answer is not a problem.
     *
     * ```kotlin
     * val answer = server.http.post("/bank/account/alice/withdraw", """{"amount":0}""")
     * answer.problem!!.violations.single().path.assert().isEqualTo("amount")
     * ```
     */
    val problem: Problem? by lazy {
        body?.takeIf { it.isObject && header(CONTENT_TYPE)?.contains(PROBLEM_JSON, ignoreCase = true) == true }
            ?.let { problemOf() }
    }

    /**
     * The result of the command the answer answers: a success's body, or the result of the problem it answered with
     * ([Problem.result]); read as `wow-client` reads a peer's. Null when the answer holds none: a query's, say, or a
     * problem met before the command had a ref.
     */
    val result: CommandResult? by lazy {
        problem?.result ?: body?.takeIf { it.isObject }?.let { CommandResults.readOrNull(text.toByteArray()) }
    }

    /** The first value of the header [name], whatever its case; null when the answer has none. */
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    // The body measured, never shown: it holds a result's, a state's or an event's values.
    override fun toString(): String =
        "Answer(status=$status, contentType=${header(CONTENT_TYPE)}, length=${text.length})"

    private fun problemOf(): Problem {
        val read = Problems.read(status, HttpHeaders.of(headers) { _, _ -> true }, text.toByteArray())
        return Problem(
            status = read.status,
            title = read.title.orEmpty(),
            detail = read.detail,
            code = read.code,
            violations = read.violations,
            result = read.result,
            extensions = read.extensions,
            retryAfter = read.retryAfter,
            version = read.version,
            retry = read.retry,
        )
    }

    private companion object {
        const val CONTENT_TYPE = "Content-Type"
        const val PROBLEM_JSON = "application/problem+json"
    }
}
