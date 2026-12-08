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

import java.net.http.HttpClient
import kotlin.time.Duration
import kotlin.time.toKotlinDuration

/**
 * The tuning and wiring of a [WowClient]:
 *
 * - [connectTimeout]: how long the default JDK client takes to connect ([DEFAULT_CONNECT_TIMEOUT], 2 seconds by
 *   default).
 * - [timeout]: how long a request may take until the peer answers it (a stream's head; [WowClient.DEFAULT_TIMEOUT],
 *   30 seconds by default, longer for a command whose wait is longer).
 * - [timeouts]: per-context request timeouts over [timeout], by context name.
 * - [retry]: how a problem a retry may get past is retried ([RetryPolicy.DEFAULT] by default).
 * - [httpClient]: the JDK client to send with; by default one of HTTP/1.1 that connects within [connectTimeout],
 *   closed with the [WowClient]. One given here stays its owner's to close.
 * - [classLoader]: the class loader whose api jars carry the peers' contracts; the thread's context class loader by
 *   default.
 * - [manifestPeers]: the peer contexts described by their Manifest alone (none by default), called without their api
 *   jars: each takes [NamedCommand]s only, which its `GET /wow/manifest` must declare.
 *
 * Fields may be added: from Kotlin pass arguments by name; from Java start from [DEFAULT] and chain immutable
 * `with*` methods (which take [java.time.Duration]).
 */
class WowClientOptions(
    val connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
    val timeout: Duration = WowClient.DEFAULT_TIMEOUT,
    timeouts: Map<String, Duration> = emptyMap(),
    val retry: RetryPolicy = RetryPolicy.DEFAULT,
    val httpClient: HttpClient? = null,
    val classLoader: ClassLoader? = null,
    manifestPeers: Set<String> = emptySet(),
) {
    /** Per-context request timeouts over [timeout], by context name. */
    val timeouts: Map<String, Duration> = timeouts.toMap()

    /** The peer contexts described by their Manifest alone, called with [NamedCommand]s only. */
    val manifestPeers: Set<String> = manifestPeers.toSet()

    init {
        require(connectTimeout.isPositive()) { "A connect timeout is positive." }
        require(timeout.isPositive()) { "A request's timeout is positive." }
        require(this.timeouts.values.all { it.isPositive() }) {
            "A request's timeout is positive: ${this.timeouts}."
        }
    }

    /** These options with [connectTimeout] replaced, for Java callers ([java.time.Duration]). */
    fun withConnectTimeout(connectTimeout: java.time.Duration): WowClientOptions =
        copy(connectTimeout = connectTimeout.toKotlinDuration())

    /** These options with [timeout] replaced, for Java callers ([java.time.Duration]). */
    fun withTimeout(timeout: java.time.Duration): WowClientOptions =
        copy(timeout = timeout.toKotlinDuration())

    /** These options with the timeout of [context] set to [timeout], for Java callers ([java.time.Duration]). */
    fun withTimeout(context: String, timeout: java.time.Duration): WowClientOptions =
        copy(timeouts = timeouts + (context to timeout.toKotlinDuration()))

    /** These options with [retry] replaced. */
    fun withRetry(retry: RetryPolicy): WowClientOptions = copy(retry = retry)

    /** These options with [httpClient] replaced. */
    fun withHttpClient(httpClient: HttpClient?): WowClientOptions = copy(httpClient = httpClient)

    /** These options with [classLoader] replaced. */
    fun withClassLoader(classLoader: ClassLoader?): WowClientOptions = copy(classLoader = classLoader)

    /** These options with [manifestPeers] replaced. */
    fun withManifestPeers(manifestPeers: Set<String>): WowClientOptions = copy(manifestPeers = manifestPeers)

    private fun copy(
        connectTimeout: Duration = this.connectTimeout,
        timeout: Duration = this.timeout,
        timeouts: Map<String, Duration> = this.timeouts,
        retry: RetryPolicy = this.retry,
        httpClient: HttpClient? = this.httpClient,
        classLoader: ClassLoader? = this.classLoader,
        manifestPeers: Set<String> = this.manifestPeers,
    ): WowClientOptions = WowClientOptions(
        connectTimeout = connectTimeout,
        timeout = timeout,
        timeouts = timeouts,
        retry = retry,
        httpClient = httpClient,
        classLoader = classLoader,
        manifestPeers = manifestPeers,
    )

    override fun equals(other: Any?): Boolean =
        this === other || other is WowClientOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "WowClientOptions(connectTimeout=$connectTimeout, timeout=$timeout, timeouts=$timeouts, retry=$retry, " +
            "httpClient=$httpClient, classLoader=$classLoader, manifestPeers=$manifestPeers)"

    private fun valueFields(): List<Any?> =
        listOf(connectTimeout, timeout, timeouts, retry, httpClient, classLoader, manifestPeers)

    companion object {
        /** How long the default JDK client takes to connect: 2 seconds. */
        val DEFAULT_CONNECT_TIMEOUT: Duration = HttpCommandCaller.DEFAULT_CONNECT_TIMEOUT

        /** The default options, for Java callers to pass as-is or refine with `with*` methods. */
        @JvmField
        val DEFAULT: WowClientOptions = WowClientOptions()
    }
}
