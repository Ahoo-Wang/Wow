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

package me.ahoo.wow.http.bff

import io.github.oshai.kotlinlogging.KotlinLogging
import io.netty.channel.ChannelOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactor.asFlux
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.EntityTags
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.RelayHeaders
import me.ahoo.wow.http.RelayedRequests
import me.ahoo.wow.http.WowPaths
import me.ahoo.wow.http.command.Negotiation
import me.ahoo.wow.http.entityTag
import me.ahoo.wow.http.handingOver
import me.ahoo.wow.http.inRequestContext
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.http.problem.where
import me.ahoo.wow.http.query.DatasetListingSupport
import me.ahoo.wow.http.query.PeerDatasetListing
import me.ahoo.wow.http.requestContext
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublicRoutes
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.redacted
import org.reactivestreams.Subscription
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.reactive.function.server.RequestPredicate
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.buildAndAwait
import org.springframework.web.reactive.function.server.coRouter
import reactor.core.publisher.BaseSubscriber
import reactor.core.publisher.Flux
import reactor.netty.http.client.HttpClient
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * Configuration of a single-entry Federated Dataset BFF ([federatedDatasetBffRoutes]): an ordered map of [upstreams]
 * (first upstream listed wins when two upstreams expose the same dataset name), the transparent proxy [prefix]
 * (`"/api/datasets"` by default), and upstream HTTP timeouts.
 */
class FederatedDatasetBffOptions @JvmOverloads constructor(
    upstreams: Map<String, URI>,
    prefix: String = DEFAULT_PREFIX,
    val timeout: Duration = DEFAULT_TIMEOUT,
    val connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
) {
    /** Ordered upstream names to normalized base URLs (no trailing slash). */
    val upstreams: Map<String, URI>

    /** Normalized proxy path prefix starting with `/` and without a trailing `/`. */
    val prefix: String

    init {
        require(upstreams.isNotEmpty()) { "FederatedDatasetBffOptions.upstreams must not be empty." }
        val normalized = LinkedHashMap<String, URI>(upstreams.size)
        upstreams.forEach { (name, uri) ->
            require(VALID_UPSTREAM_NAME.matches(name) && name != "." && name != "..") {
                "Invalid upstream name '$name': must contain only RFC 3986 unreserved characters (A-Za-z0-9._~-) " +
                    "and not be '.' or '..'."
            }
            require(uri.scheme == "http" || uri.scheme == "https") {
                "Upstream '$name' must use an http or https URL."
            }
            val cleaned = uri.toString().trimEnd('/')
            normalized[name] = URI.create(cleaned)
        }
        this.upstreams = normalized

        val trimmedPrefix = prefix.trim()
        require(trimmedPrefix.startsWith("/") && trimmedPrefix.length > 1 && !trimmedPrefix.endsWith("/")) {
            "FederatedDatasetBffOptions.prefix must start with '/', not end with '/', and not be root: '$prefix'."
        }
        require(trimmedPrefix.split('/').none { it == ".." || it == "." }) {
            "FederatedDatasetBffOptions.prefix must not contain relative path segments: '$prefix'."
        }
        this.prefix = trimmedPrefix

        require(timeout.isPositive()) { "FederatedDatasetBffOptions.timeout must be positive." }
        require(connectTimeout.isPositive()) { "FederatedDatasetBffOptions.connectTimeout must be positive." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is FederatedDatasetBffOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "FederatedDatasetBffOptions(upstreams=${upstreams.keys}, prefix=$prefix, timeout=$timeout, " +
            "connectTimeout=$connectTimeout)"

    private fun valueFields(): List<Any?> = listOf(upstreams, prefix, timeout, connectTimeout)

    companion object {
        const val DEFAULT_PREFIX: String = "/api/datasets"
        val DEFAULT_TIMEOUT: Duration = 30.seconds
        val DEFAULT_CONNECT_TIMEOUT: Duration = 5.seconds

        @JvmStatic
        @JvmOverloads
        fun of(
            upstreams: Map<String, URI>,
            prefix: String = DEFAULT_PREFIX,
            timeout: Duration = DEFAULT_TIMEOUT,
            connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
        ): FederatedDatasetBffOptions = FederatedDatasetBffOptions(upstreams, prefix, timeout, connectTimeout)
    }
}

/** One dataset entry returned by an upstream directory for federated BFF aggregation. */
@InternalWowApi
class BffDatasetEntry(
    val name: String,
    val context: String,
    val dataset: String,
    val title: String?,
    val path: String,
    val description: String? = null,
    val version: String? = null,
    val tags: List<String> = emptyList(),
)

/** Fetches one upstream's whole `GET /wow/dataset` directory for a BFF request, or fails: never a part of it unsaid. */
@InternalWowApi
fun interface DatasetDirectoryFetcher {
    suspend fun list(upstream: String, baseUri: URI, request: ServerRequest, tag: String?): List<BffDatasetEntry>
}

/**
 * Single-entry Federated Dataset BFF WebFlux router:
 * - `GET /wow/dataset?tag=<tag>` concurrently queries all configured [FederatedDatasetBffOptions.upstreams] forwarding
 *   caller identity headers, deduplicates first-win by dataset `name`, rewrites `path` under `{prefix}/{upstream}`, and
 *   returns `ETag` / `304` + `Cache-Control: private, no-cache`. When upstreams fail beside one that lists, the body's
 *   `missing` names them, with no `ETag` and never a `304`. When none lists, the answer is the refusal of those that
 *   refused the caller (401, 403), or `503 wow.peer.unavailable` when none did.
 * - `{prefix}/{upstream}/wow/dataset` and every path below it are transparently proxied to the named upstream, whatever
 *   the method and whether or not the route is one of a dataset's own (query, descriptor, SSE), with zero response-body
 *   rewriting; an unknown upstream answers `404`.
 *
 * Both are routes of the public port: a request with a header of the internal port (`Wow-Call`, `Wow-Reveal`,
 * `Wow-Service`) is refused with 403 `wow.auth.forbidden` before any upstream is called. Every other header is forwarded,
 * a `CoSec-Identity` among them: mount the routes only where a gateway in front of this host writes or removes it. The
 * Spring Boot host does so by itself (`wow.bff.datasets.*`).
 */
fun federatedDatasetBffRoutes(
    options: FederatedDatasetBffOptions,
    webClient: WebClient = defaultBffWebClient(options),
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
): RouterFunction<ServerResponse> = federatedDatasetBffRoutes(
    options = options,
    fetcher = WebClientDatasetDirectoryFetcher(webClient),
    webClient = webClient,
    scope = scope,
)

/**
 * Internal overload allowing the Spring Boot host to supply a `WowClient`-backed [DatasetDirectoryFetcher], to name
 * the [withheldHeaders] its proxy leaves out of what it forwards (what the directory forwards is the [fetcher]'s), and
 * to apply the host's configured [statuses].
 */
@InternalWowApi
fun federatedDatasetBffRoutes(
    options: FederatedDatasetBffOptions,
    fetcher: DatasetDirectoryFetcher,
    webClient: WebClient = defaultBffWebClient(options),
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    withheldHeaders: Set<String> = emptySet(),
    statuses: ErrorStatuses = ErrorStatuses(Manifest()),
): RouterFunction<ServerResponse> {
    val handler = FederatedDatasetBffHandler(options, fetcher, webClient, scope, withheldHeaders, statuses)
    val proxyPredicate = RequestPredicate { request -> parseProxyPath(options.prefix, request.uri().rawPath) != null }
    return coRouter {
        GET(WowPaths.DATASETS) { request -> handler.list(request) }
        proxyPredicate.invoke { request -> handler.proxy(request) }
    }.filter(RelayedRequests(statuses))
}

internal fun defaultBffWebClient(options: FederatedDatasetBffOptions): WebClient {
    val httpClient = HttpClient.create()
        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, options.connectTimeout.inWholeMilliseconds.toInt())
        .responseTimeout(options.timeout.toJavaDuration())
    return WebClient.builder().clientConnector(ReactorClientHttpConnector(httpClient)).build()
}

@OptIn(InternalWowApi::class)
private class FederatedDatasetBffHandler(
    private val options: FederatedDatasetBffOptions,
    private val fetcher: DatasetDirectoryFetcher,
    private val webClient: WebClient,
    private val scope: CoroutineScope,
    private val withheldHeaders: Set<String>,
    private val statuses: ErrorStatuses,
) {
    @Suppress("TooGenericExceptionCaught")
    suspend fun list(request: ServerRequest): ServerResponse = try {
        val tag = DatasetListingSupport.tagParameter(request, statuses)
        Negotiation.checkAcceptable(request, alsoEventStream = false)
        val perUpstream = coroutineScope {
            options.upstreams.entries.map { (name, baseUri) ->
                async {
                    name to runCatchingUpstream(name) { fetcher.list(name, baseUri, request, tag) }
                }
            }.awaitAll()
        }
        val refusals = perUpstream.mapNotNull { (_, listing) -> listing as? Listing.Refused }
        val missing = perUpstream.mapNotNull { (name, listing) -> name.takeIf { listing is Listing.Degraded } }
        when {
            perUpstream.any { it.second is Listing.Listed } -> listing(request, mergeFirstWin(perUpstream), missing)
            refusals.isNotEmpty() -> refusal(refusals)
            else -> statuses.problemOf(FrameworkCodes.PEER_UNAVAILABLE, "No dataset upstream is available.").respond()
        }
    } catch (problem: ProblemException) {
        problem.problem.respond()
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun proxy(request: ServerRequest): ServerResponse {
        val parsed = parseProxyPath(options.prefix, request.uri().rawPath) ?: return statuses.problemOf(
            FrameworkCodes.REQUEST_MALFORMED,
            "Invalid dataset proxy path.",
        ).respond()
        val upstream = parsed.upstream
        val baseUri = options.upstreams[upstream] ?: return statuses.problemOf(
            FrameworkCodes.QUERY_DATASET_NOT_FOUND,
            "Unknown dataset upstream '$upstream'.",
        ).respond()
        val targetUri = buildProxyTarget(baseUri, parsed.suffix, request.uri().rawQuery) ?: return statuses.problemOf(
            FrameworkCodes.REQUEST_MALFORMED,
            "Invalid dataset proxy path.",
        ).respond()
        val method = request.method()
        val requestSpec = webClient.method(method).uri(targetUri)
            .headers { target -> copyRequestHeaders(request.headers().asHttpHeaders(), target, withheldHeaders) }
        val finalSpec = if (hasBody(method)) {
            requestSpec.body(BodyInserters.fromDataBuffers(request.exchange().request.body))
        } else {
            requestSpec
        }
        return relay(upstream, finalSpec)
    }

    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    private suspend fun relay(upstream: String, spec: WebClient.RequestHeadersSpec<*>): ServerResponse {
        val head = CompletableDeferred<ProxyHead>()
        val chunks = Channel<DataBuffer>(STREAM_BUFFER_CHUNKS, onUndeliveredElement = DataBufferUtils::release)
        val job = scope.launch(requestContext()) {
            try {
                spec.exchangeToFlux { response ->
                    head.complete(ProxyHead(response.statusCode(), response.headers().asHttpHeaders()))
                    response.bodyToFlux(DataBuffer::class.java)
                }.sendEachTo(chunks)
                chunks.close()
            } catch (cancelled: CancellationException) {
                head.cancel(cancelled)
                chunks.close(cancelled)
                throw cancelled
            } catch (failure: Throwable) {
                Fatals.fatalIn(failure)?.let { fatal ->
                    head.completeExceptionally(fatal)
                    chunks.close(fatal)
                    throw fatal
                }
                if (!head.completeExceptionally(failure)) {
                    chunks.close(failure)
                } else {
                    chunks.close()
                }
            }
        }
        val resolved = try {
            head.await()
        } catch (cancelled: CancellationException) {
            chunks.cancel()
            job.cancel()
            throw cancelled
        } catch (failure: Throwable) {
            chunks.cancel()
            job.cancel()
            Fatals.fatalIn(failure)?.let { throw it }
            logger.warn(failure.redacted()) {
                "Dataset BFF proxy call to upstream '$upstream' failed: ${reasonOf(failure)}."
            }
            val code = if (isTimeout(failure)) FrameworkCodes.QUERY_TIMEOUT else FrameworkCodes.PEER_UNAVAILABLE
            return statuses.problemOf(code, "Dataset upstream '$upstream' is unavailable.").respond()
        }
        // The read of the upstream stops however the channel closes: its end, or the handover's cancel when the
        // response is dropped unwritten or its write ends before the body (#9801); the buffers left in it are released.
        chunks.invokeOnClose { job.cancel() }
        return chunks.handingOver(chunks.consumeAsFlow()) { body ->
            ServerResponse.status(resolved.status)
                .headers { target -> copyResponseHeaders(resolved.headers, target) }
                .body(BodyInserters.fromDataBuffers(body.asFlux()))
                .awaitSingle()
        }
    }

    /**
     * Sends each buffer this publishes into [chunks], one requested at a time, so the read holds no more than the buffer
     * it hands over: however the read ends, a buffer it holds or that arrives after it is released (#9801). It keeps
     * the request's Reactor context, as kotlinx's `asFlow` does, whose own channel's buffers a cancel drops unreleased.
     */
    private suspend fun Flux<DataBuffer>.sendEachTo(chunks: SendChannel<DataBuffer>) {
        val next = Channel<DataBuffer>(capacity = 1, onUndeliveredElement = DataBufferUtils::release)
        val subscriber = object : BaseSubscriber<DataBuffer>() {
            override fun hookOnSubscribe(subscription: Subscription) = subscription.request(1)

            override fun hookOnNext(value: DataBuffer) {
                // A channel that takes nothing more (the read ended) does not release what it refused.
                if (!next.trySend(value).isSuccess) DataBufferUtils.release(value)
            }

            override fun hookOnComplete() {
                next.close()
            }

            override fun hookOnError(throwable: Throwable) {
                next.close(throwable)
            }
        }
        inRequestContext().subscribe(subscriber)
        try {
            for (buffer in next) {
                chunks.send(buffer)
                subscriber.request(1)
            }
        } finally {
            subscriber.cancel()
            next.cancel()
        }
    }

    private fun mergeFirstWin(perUpstream: List<Pair<String, Listing>>): List<Map<String, Any?>> {
        val seen = HashSet<String>()
        return perUpstream.flatMap { (upstream, listing) ->
            val entries = (listing as? Listing.Listed)?.entries.orEmpty()
            entries.filter { seen.add(it.name) }.map { rewriteEntry(upstream, it) }
        }
    }

    private fun rewriteEntry(upstream: String, entry: BffDatasetEntry): Map<String, Any?> = buildMap {
        put("name", entry.name)
        put("context", entry.context)
        put("dataset", entry.dataset)
        put("title", entry.title)
        entry.description?.let { put("description", it) }
        entry.version?.let { put("version", it) }
        if (entry.tags.isNotEmpty()) put("tags", entry.tags)
        put("path", rewritePath(upstream, entry.path))
    }

    private fun rewritePath(upstream: String, path: String): String {
        val normalized = if (path.startsWith("/")) path else "/$path"
        return "${options.prefix}/$upstream$normalized"
    }

    /** The listing of [datasets]. One [missing] an upstream says so, and has no tag, so that no `304` confirms it. */
    private suspend fun listing(request: ServerRequest, datasets: List<Any>, missing: List<String>): ServerResponse {
        if (missing.isNotEmpty()) {
            return ServerResponse.ok().header(HttpHeaders.CACHE_CONTROL, EntityTags.CACHE_CONTROL)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValueAndAwait(HttpJson.write(mapOf("datasets" to datasets, "missing" to missing)))
        }
        val body = HttpJson.write(mapOf("datasets" to datasets))
        val etag = PeerDatasetListing.etagOf(body)
        if (DatasetListingSupport.matchesIfNoneMatch(request, etag)) {
            return ServerResponse.status(HttpStatus.NOT_MODIFIED).entityTag(etag).buildAndAwait()
        }
        return ServerResponse.ok().entityTag(etag).contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait(body)
    }

    /**
     * One upstream's directory: [block]'s entries, or the caller [Listing.Refused] by it (401 or 403), or
     * [Listing.Degraded] by any other failure (#9800): a refusal is the caller's, which every upstream may share, and
     * only a transport failure or an upstream's own error says nothing of the caller.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun runCatchingUpstream(
        upstream: String,
        block: suspend () -> List<BffDatasetEntry>,
    ): Listing = try {
        Listing.Listed(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Fatals.fatalIn(failure)?.let { throw it }
        refusalOf(failure) ?: Listing.Degraded.also {
            logger.warn(failure.redacted()) {
                "Dataset BFF degraded: upstream '$upstream' failed during directory listing: ${reasonOf(failure)}."
            }
        }
    }

    /**
     * The refusal [failure] is, a 401 or 403 of the upstream, with its body when it is a problem (`application/problem+json`
     * holding a JSON object, read within the client's bound on a body), and its `WWW-Authenticate` challenges; or, from
     * a [WowProblemException] (a `WowClient` fetcher's, which keeps no body of the answer), the problem it read and the
     * challenges it came with; null for any other failure.
     */
    private fun refusalOf(failure: Exception): Listing.Refused? = when {
        failure is WebClientResponseException && failure.statusCode.value() in REFUSALS -> Listing.Refused(
            status = failure.statusCode.value(),
            problem = failure.responseBodyAsByteArray.takeIf {
                MediaType.APPLICATION_PROBLEM_JSON.isCompatibleWith(failure.headers.contentType) && isJsonObject(it)
            },
            authenticate = failure.headers[HttpHeaders.WWW_AUTHENTICATE].orEmpty(),
        )

        failure is WowProblemException && failure.status in REFUSALS ->
            Listing.Refused(failure.status, statuses.problemOf(failure).body(), failure.challenges)

        else -> null
    }

    private fun isJsonObject(body: ByteArray): Boolean = HttpJson.failures.readRequestTree(body)?.isObject == true

    /**
     * What a log says of why an upstream [failure] happened, quoting nothing the upstream answered: where its JSON went
     * wrong, the status and code it answered, else the failure's class.
     */
    private fun reasonOf(failure: Throwable): String {
        val json = causesOf(failure).filterIsInstance<JacksonException>().firstOrNull()
        return when {
            json != null -> "${json.javaClass.name}${json.where()}"
            failure is WebClientResponseException -> "HTTP ${failure.statusCode.value()}"
            failure is WowProblemException -> "${failure.code}, HTTP ${failure.status}"
            else -> failure.javaClass.name
        }
    }

    /**
     * The answer of a directory every upstream that answered refused (#9800): 403 when one forbade the caller, else 401;
     * the first such upstream's problem relayed when it sent one, else the BFF's own; its `WWW-Authenticate` challenges
     * when it sent any.
     * It carries no `ETag`, so nothing answers a later call from it.
     */
    private suspend fun refusal(refusals: List<Listing.Refused>): ServerResponse {
        val status = if (refusals.any { it.status == HttpStatus.FORBIDDEN.value() }) {
            HttpStatus.FORBIDDEN.value()
        } else {
            HttpStatus.UNAUTHORIZED.value()
        }
        val first = refusals.first { it.status == status }
        // The upstream's problem, or the BFF's own at the status its code has here, as every problem of this host is.
        val (answered, body) = first.problem?.let { status to it } ?: ownRefusal(status).let { it.status to it.body() }
        return ServerResponse.status(answered)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .headers { headers ->
                if (first.authenticate.isNotEmpty()) headers.addAll(HttpHeaders.WWW_AUTHENTICATE, first.authenticate)
            }
            .bodyValueAndAwait(body)
    }

    private fun ownRefusal(status: Int) = if (status == HttpStatus.FORBIDDEN.value()) {
        statuses.problemOf(FrameworkCodes.AUTH_FORBIDDEN, "Every dataset upstream forbade the caller.")
    } else {
        statuses.problemOf(FrameworkCodes.AUTH_UNAUTHENTICATED, "No dataset upstream authenticated the caller.")
    }

    /** What one upstream's directory call came to. */
    private sealed interface Listing {
        class Listed(val entries: List<BffDatasetEntry>) : Listing
        class Refused(val status: Int, val problem: ByteArray?, val authenticate: List<String> = emptyList()) : Listing
        data object Degraded : Listing
    }

    private fun hasBody(method: HttpMethod): Boolean =
        method == HttpMethod.POST || method == HttpMethod.PUT || method == HttpMethod.PATCH

    private fun isTimeout(failure: Throwable): Boolean =
        generateSequence(failure) { it.cause }.take(MAX_CAUSE_DEPTH).any {
            it is TimeoutException || it is io.netty.handler.timeout.TimeoutException
        }

    private class ProxyHead(val status: HttpStatusCode, val headers: HttpHeaders)
}

@OptIn(InternalWowApi::class)
private class WebClientDatasetDirectoryFetcher(private val webClient: WebClient) : DatasetDirectoryFetcher {
    override suspend fun list(
        upstream: String,
        baseUri: URI,
        request: ServerRequest,
        tag: String?,
    ): List<BffDatasetEntry> {
        val query = tag?.let { encodeTagQuery(it) }.orEmpty()
        val uri = URI.create("${baseUri.toString().trimEnd('/')}${WowPaths.DATASETS}$query")
        val bytes = webClient.get()
            .uri(uri)
            .headers { target ->
                copyRequestHeaders(request.headers().asHttpHeaders(), target)
                target.remove(HttpHeaders.IF_NONE_MATCH)
                target.remove(HttpHeaders.ACCEPT_ENCODING)
                target.remove(HttpHeaders.EXPECT)
                target.set(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
            }
            .retrieve()
            // A redirect, such as a sign-in front's, is no directory: the upstream is degraded, not listed (#9800).
            .onStatus({ it.is3xxRedirection }) { it.createException() }
            .bodyToMono(ByteArray::class.java)
            .awaitSingleOrNull()
        val tree = bytes?.let { WowJson.mapper.readTree(it) }
        val items = tree?.get("datasets") as? ArrayNode
        checkNotNull(items) { "The answer holds no JSON array 'datasets'." }
        val missing = tree["missing"]
        check(missing == null || missing.isNull || (missing is ArrayNode && missing.isEmpty)) {
            "Upstream '$upstream' listing is incomplete."
        }
        return items.values().map { parseEntry(it) ?: error("An entry lacks its name, context, dataset or path.") }
    }

    private fun parseEntry(node: JsonNode): BffDatasetEntry? {
        val obj = node as? ObjectNode ?: return null
        val name = obj["name"]?.takeIf { it.isString }?.stringValue() ?: return null
        val context = obj["context"]?.takeIf { it.isString }?.stringValue() ?: return null
        val dataset = obj["dataset"]?.takeIf { it.isString }?.stringValue() ?: return null
        val path = obj["path"]?.takeIf { it.isString }?.stringValue() ?: return null
        val title = obj["title"]?.takeIf { it.isString }?.stringValue()
        val description = obj["description"]?.takeIf { it.isString }?.stringValue()
        val version = obj["version"]?.takeIf { it.isString }?.stringValue()
        val tags = (obj["tags"] as? ArrayNode)?.iterator()?.asSequence()
            ?.mapNotNull { it.takeIf(JsonNode::isString)?.stringValue() }
            ?.toList()
            .orEmpty()
        return BffDatasetEntry(name, context, dataset, title, path, description, version, tags)
    }

    private fun encodeTagQuery(tag: String): String {
        val encoded = URLEncoder.encode(tag, Charsets.UTF_8).replace("+", "%20")
        return "?${PublicRoutes.TAG_PARAM}=$encoded"
    }
}

@OptIn(InternalWowApi::class)
internal fun copyRequestHeaders(source: HttpHeaders, target: HttpHeaders, withheld: Set<String> = emptySet()) {
    val connectionTokens = RelayHeaders.connectionTokens(source)
    source.forEach { name, values ->
        if (
            !RelayHeaders.isHopByHop(name, connectionTokens, RelayHeaders.REQUEST_STRIP_HEADERS) &&
            withheld.none { it.equals(name, ignoreCase = true) }
        ) {
            target.addAll(name, values)
        }
    }
}

@OptIn(InternalWowApi::class)
private fun copyResponseHeaders(source: HttpHeaders, target: HttpHeaders) {
    val connectionTokens = RelayHeaders.connectionTokens(source)
    source.forEach { name, values ->
        if (!RelayHeaders.isHopByHop(name, connectionTokens, RelayHeaders.HOP_BY_HOP_HEADERS)) {
            target.addAll(name, values)
        }
    }
}

private data class ParsedProxyPath(val upstream: String, val suffix: String)

private fun parseProxyPath(prefix: String, rawPath: String?): ParsedProxyPath? {
    val lead = "$prefix/"
    if (rawPath == null || !rawPath.startsWith(lead)) return null
    val remainder = rawPath.removePrefix(lead)
    val slash = remainder.indexOf('/')
    if (slash <= 0) return null
    val upstream = remainder.substring(0, slash)
    val suffix = remainder.substring(slash)
    if (suffix != WowPaths.DATASETS && !suffix.startsWith("${WowPaths.DATASETS}/")) return null
    return ParsedProxyPath(upstream, suffix)
}

internal fun buildProxyTarget(baseUri: URI, suffix: String, rawQuery: String?): URI? {
    if (suffix.split('/').any(::isUnsafePathSegment)) return null
    val query = rawQuery?.takeIf { it.isNotEmpty() }
    val base = baseUri.toString().trimEnd('/')
    val target = if (query == null) "$base$suffix" else "$base$suffix?$query"
    return try {
        URI.create(target)
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal fun isUnsafePathSegment(rawSegment: String): Boolean {
    if (rawSegment.any { it == '\\' || it == ';' } || ENCODED_SEPARATORS.any { rawSegment.contains(it, true) }) {
        return true
    }
    val decoded = decodePercentSegment(rawSegment) ?: return true
    return decoded == "." || decoded == ".." ||
        decoded.any { it == '/' || it == '\\' || it == ';' || it.isISOControl() }
}

private fun decodePercentSegment(segment: String): String? {
    if ('%' !in segment) return segment
    val bytes = ByteArrayOutputStream(segment.length)
    var i = 0
    while (i < segment.length) {
        val ch = segment[i]
        if (ch == '%') {
            if (i + 2 >= segment.length) return null
            val hi = segment[i + 1].digitToIntOrNull(HEX_RADIX) ?: return null
            val lo = segment[i + 2].digitToIntOrNull(HEX_RADIX) ?: return null
            bytes.write((hi shl HEX_SHIFT) or lo)
            i += PERCENT_ESCAPE_LENGTH
        } else {
            bytes.write(ch.toString().toByteArray(Charsets.UTF_8))
            i++
        }
    }
    return bytes.toString(Charsets.UTF_8)
}

private const val HEX_RADIX = 16
private const val HEX_SHIFT = 4
private const val PERCENT_ESCAPE_LENGTH = 3
private const val MAX_CAUSE_DEPTH = 16
private val VALID_UPSTREAM_NAME = Regex("""^[A-Za-z0-9._~-]+$""")
private val ENCODED_SEPARATORS = listOf("%2f", "%5c", "%3b")

/** The statuses of an upstream that refused the caller: the caller's, not the upstream's failure (#9800). */
private val REFUSALS = setOf(401, 403)
private const val STREAM_BUFFER_CHUNKS = 16
private val logger = KotlinLogging.logger {}
