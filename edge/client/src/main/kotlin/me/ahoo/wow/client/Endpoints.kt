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

import me.ahoo.wow.spi.config.peerContextKey
import java.net.URI

/**
 * The port of a peer's service a client calls: its [PUBLIC] routes, which forward the end
 * user's credential, or its [INTERNAL] port, which takes a service's synchronous calls and peer reads (`Wow-Call`).
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class Port {
    PUBLIC,
    INTERNAL,
}

/**
 * Where a client finds the service of a context: the base URL of its [Port], such as
 * `http://ordering:8080`. Wow keeps no registry and balances no load: a resolver that picks an instance per call (from
 * a service registry, DNS or a sidecar) is the application's, and is asked again on every attempt, so a retry may
 * reach another instance.
 *
 * Such a resolver overrides [reaches] to say which contexts it serves. A lookup of one of them that finds no instance
 * is then an outage: the call fails as `wow.peer.unavailable`, which a client retries and a saga's subscription waits
 * out. Without it, an empty answer is taken for a context the client was given no URL of, the code's mistake.
 */
fun interface EndpointResolver {
    suspend fun resolve(context: String, port: Port): URI?

    /**
     * Every base URL of [context]'s [port], the nodes a request may go to in turn: the client rotates through them and
     * fails over to the next on a connection that was not made, or on a node that refused before handling.
     * [resolve]'s alone by default. None is an outage for a context it [reaches], a missing URL for any other.
     */
    suspend fun resolveAll(context: String, port: Port): List<URI> = listOfNotNull(resolve(context, port))

    /**
     * Whether [context]'s [port] may be found, without looking it up: a node checks at startup that its sagas reach
     * the contexts they call, and a peer found by DNS need not be up then. Whether [resolve] finds one, by default: a
     * resolver that looks instances up overrides it, or a lookup that finds none fails as a missing URL would.
     */
    suspend fun reaches(context: String, port: Port): Boolean = resolve(context, port) != null

    /** Hears that no base URL of [context]'s [port] took a connection, so a resolver may look again before it would. */
    fun unreachable(context: String, port: Port) = Unit

    /**
     * Base URL of [service]'s [port] when a caller knows the owning service name directly (for example from a
     * governed dataset's catalog metadata) without a context-to-service contract on the class path. `null` by default.
     */
    suspend fun resolveService(service: String, port: Port): URI? = null

    /**
     * Every base URL of [service]'s [port]. [resolveService]'s alone by default.
     */
    suspend fun resolveAllService(service: String, port: Port): List<URI> = listOfNotNull(resolveService(service, port))

    /** Hears that no base URL of [service]'s [port] took a connection, so a resolver may look again before it would. */
    fun unreachableService(service: String, port: Port) = Unit

    companion object {
        /** Resolves nothing: every call fails for want of an address. */
        @JvmField
        val NONE: EndpointResolver = EndpointResolver { _, _ -> null }

        /**
         * The fixed base URLs of each context's public routes ([publicUrls], `wow.peers.<context>.public-url`) and
         * its internal port ([internalUrls], `wow.peers.<context>.url`), each `http` or `https`.
         */
        @JvmStatic
        @JvmOverloads
        fun of(publicUrls: Map<String, URI>, internalUrls: Map<String, URI> = emptyMap()): EndpointResolver {
            val urls = mapOf(
                Port.PUBLIC to checked(publicUrls, "public URL", "public-url"),
                Port.INTERNAL to checked(internalUrls, "internal URL", "url"),
            )
            return EndpointResolver { context, port -> urls.getValue(port)[context] }
        }

        /**
         * [urls], each checked `http` or `https` and stripped of any user info ([withoutUserInfo]); one that is not
         * fails naming its context, [what] it is and the host's key of it, `wow.peers.<context>.<key>`, never the URL,
         * which may hold a credential (#7640, #8058).
         */
        private fun checked(urls: Map<String, URI>, what: String, key: String): Map<String, URI> =
            urls.mapValues { (context, uri) ->
                require(uri.scheme == "http" || uri.scheme == "https") {
                    "The $what of context $context (${peerContextKey(context)}.$key) is not an http or https URL; " +
                        "it is not shown, as a URL may hold a credential."
                }
                withoutUserInfo(uri)
            }
    }
}

/**
 * [uri] without any user info in its authority: the JDK HTTP client ignores user info, so requests on the wire are
 * unchanged while runtime logs, observed events and `toString` never carry credentials written into a peer URL (#8058).
 * Inspects [URI.getRawAuthority] for `@` rather than [URI.getRawUserInfo] alone, because a registry-style authority
 * (such as a host with an underscore) leaves `rawUserInfo` null while keeping `user:pass@` in `rawAuthority`.
 */
internal fun withoutUserInfo(uri: URI): URI {
    val authority = uri.rawAuthority ?: return uri
    if ('@' !in authority) return uri
    val stripped = buildString {
        uri.scheme?.let { append(it).append(':') }
        append("//").append(authority.substringAfterLast('@'))
        uri.rawPath?.let(::append)
        uri.rawQuery?.let { append('?').append(it) }
        uri.rawFragment?.let { append('#').append(it) }
    }
    return URI.create(stripped)
}

/**
 * [target], a peer base URL as text, without any user info, query or fragment: what runtime logs, observed events and
 * [PeerList.toString] may print without exposing a credential (#8058).
 */
internal fun shownTarget(target: String): String {
    val stripped = target.substringBefore('?').substringBefore('#')
    val schemeEnd = stripped.indexOf("://")
    if (schemeEnd < 0) return stripped
    val authorityStart = schemeEnd + SCHEME_SEPARATOR_LENGTH
    val pathStart = stripped.indexOf('/', authorityStart)
    val authorityEnd = if (pathStart < 0) stripped.length else pathStart
    val at = stripped.lastIndexOf('@', authorityEnd - 1)
    return if (at < authorityStart) {
        stripped
    } else {
        stripped.substring(0, authorityStart) + stripped.substring(at + 1)
    }
}

private const val SCHEME_SEPARATOR_LENGTH = 3
