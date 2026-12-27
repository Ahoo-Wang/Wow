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

package me.ahoo.wow.clickhouse

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ClientConfigProperties
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.config.ProviderSettings
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.store.StoreResources
import java.time.temporal.ChronoUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The ClickHouse connection settings (`wow.clickhouse.*`) the Sink and the dataset backend share, and the client-v2
 * [Client] of them. Both find their client by one rule ([clientOf]): the application's [Client] bean when it has one,
 * which Wow never closes; else one of these settings, which each opens and closes itself; with neither, a Sink that
 * is switched on fails the start, naming both ways.
 *
 * Every client Wow builds bounds its TCP connect, connection-pool checkout, and socket read/write waits by
 * [OPERATION_TIMEOUT] (30 seconds by default), so a ClickHouse that stops answering fails its callers instead of
 * blocking them forever. It also expires idle pooled HTTP connections after [KEEP_ALIVE_TIMEOUT] (5 seconds by
 * default, below ClickHouse's server `keep_alive_timeout`) and caps total pooled connection lifetime at
 * [CONNECTION_TTL] (1 minute by default), so idle connections are discarded locally before the server drops them.
 *
 * An application that wants one shared client, or uses ClickHouse itself, declares the bean over the same settings,
 * bound with Spring's `Binder` (`Bindable.mapOf(String::class.java, String::class.java)` of `wow.clickhouse`), and
 * closes it with its context: `@Bean(destroyMethod = "close") fun clickHouse(...) = ClickHouseClients.of(settings)`.
 */
@WowSpi
object ClickHouseClients {
    /** The server's HTTP endpoint. */
    @JvmField
    val ENDPOINT: ProviderOption<String> = ProviderOption.string(
        "endpoint",
        "the ClickHouse server's HTTP endpoint, such as http://localhost:8123: the Sink and the datasets open a " +
            "client of it and its credentials, unless the application has a ClickHouse Client bean, which they use.",
    )

    /** The user name to sign in with. */
    @JvmField
    val USERNAME: ProviderOption.Defaulted<String> = ProviderOption.string(
        "username",
        "the user name to sign in with.",
        "default"
    )

    /** The password to sign in with. */
    @JvmField
    val PASSWORD: ProviderOption.Defaulted<String> = ProviderOption.string(
        "password",
        "the password to sign in with.",
        ""
    )

    /** The database of the Sink's tables and of a dataset whose `table` names none. */
    @JvmField
    val DATABASE: ProviderOption.Defaulted<String> = ProviderOption.string(
        "database",
        "the database of the Sink's tables and of a dataset whose table names none.",
        "default",
    )

    /**
     * How long each call of a ClickHouse client Wow builds waits to connect, borrow a pooled connection, or read a
     * reply (`socket_timeout`, `connection_timeout`, and `connection_request_timeout`): 30 seconds by default, matching
     * the other stores' operation timeouts.
     */
    @JvmField
    val OPERATION_TIMEOUT: ProviderOption.Defaulted<Duration> = ProviderOption.duration(
        "operation-timeout",
        "how long each call of a ClickHouse client Wow builds may wait to connect, borrow a connection or read a " +
            "reply (socket_timeout, connection_timeout and connection_request_timeout): a server that stops " +
            "answering fails its callers instead of blocking them forever.",
        30.seconds,
    )

    /**
     * How long an idle pooled HTTP connection of a ClickHouse client Wow builds stays reusable
     * (`http_keep_alive_timeout`): 5 seconds by default, below ClickHouse's server `keep_alive_timeout`, so stale
     * connections expire locally before the server closes them.
     */
    @JvmField
    val KEEP_ALIVE_TIMEOUT: ProviderOption.Defaulted<Duration> = ProviderOption.duration(
        "keep-alive-timeout",
        "how long an idle pooled HTTP connection of a ClickHouse client Wow builds may be reused " +
            "(http_keep_alive_timeout): kept below ClickHouse's server keep_alive_timeout so idle connections " +
            "expire locally before the server drops them.",
        5.seconds,
    )

    /**
     * Maximum total lifetime of a pooled HTTP connection of a ClickHouse client Wow builds (`connection_ttl`):
     * 1 minute by default, so active connections recycle across DNS and load-balancer changes instead of living
     * indefinitely.
     */
    @JvmField
    val CONNECTION_TTL: ProviderOption.Defaulted<Duration> = ProviderOption.duration(
        "connection-ttl",
        "maximum total lifetime of a pooled HTTP connection of a ClickHouse client Wow builds (connection_ttl): " +
            "bounds how long even active connections stay open before the pool replaces them.",
        1.minutes,
    )

    /**
     * A client of the endpoint, credentials, and timeouts of [settings], keys relative to [key] (`endpoint`,
     * `username`, `password`, `operation-timeout`, `keep-alive-timeout`, `connection-ttl`); fails naming
     * `<key>.endpoint` when it is not set, `<key>.operation-timeout` when it is not in `1ms..Int.MAX_VALUE ms`, or
     * `<key>.keep-alive-timeout` / `<key>.connection-ttl` when not a finite duration of at least `1ms`.
     */
    @JvmStatic
    @JvmOverloads
    fun of(settings: Map<String, String>, key: String = PREFIX): Client = of(
        requireNotNull(settings[ENDPOINT.key]?.takeIf { it.isNotBlank() }) {
            "$key.${ENDPOINT.key} is not set: set it to the ClickHouse HTTP endpoint."
        },
        settings[USERNAME.key]?.takeIf { it.isNotBlank() } ?: USERNAME.default,
        settings[PASSWORD.key] ?: PASSWORD.default,
        settings[OPERATION_TIMEOUT.key]?.takeIf { it.isNotBlank() }
            ?.let { OPERATION_TIMEOUT.parse(it, "$key.${OPERATION_TIMEOUT.key}") }
            ?: OPERATION_TIMEOUT.default,
        settings[KEEP_ALIVE_TIMEOUT.key]?.takeIf { it.isNotBlank() }
            ?.let { KEEP_ALIVE_TIMEOUT.parse(it, "$key.${KEEP_ALIVE_TIMEOUT.key}") }
            ?: KEEP_ALIVE_TIMEOUT.default,
        settings[CONNECTION_TTL.key]?.takeIf { it.isNotBlank() }
            ?.let { CONNECTION_TTL.parse(it, "$key.${CONNECTION_TTL.key}") }
            ?: CONNECTION_TTL.default,
        key,
    )

    /**
     * A client of [endpoint], `<key>.endpoint`, signed in as [username] with [password], whose connect, pool-wait, and
     * socket timeouts are [operationTimeout], idle keep-alive expiry is [keepAliveTimeout], and max connection
     * lifetime is [connectionTtl].
     */
    internal fun of(
        endpoint: String,
        username: String,
        password: String,
        operationTimeout: Duration,
        keepAliveTimeout: Duration,
        connectionTtl: Duration,
        key: String,
    ): Client {
        val millis = operationTimeoutMillis(operationTimeout, key)
        val keepAliveMillis = positiveMillis(keepAliveTimeout, KEEP_ALIVE_TIMEOUT, key)
        val connectionTtlMillis = positiveMillis(connectionTtl, CONNECTION_TTL, key)
        return Client.Builder()
            .withEndpoint(endpoint, key)
            .setUsername(username)
            .setPassword(password)
            .setConnectTimeout(millis)
            .setSocketTimeout(millis)
            .setConnectionRequestTimeout(millis, ChronoUnit.MILLIS)
            .setKeepAliveTimeout(keepAliveMillis, ChronoUnit.MILLIS)
            .setConnectionTTL(connectionTtlMillis, ChronoUnit.MILLIS)
            .build()
    }

    /**
     * [timeout] in whole milliseconds for `client-v2`: its `socket_timeout` is an `Int` of milliseconds and `0`
     * disables it, so a timeout of zero, negative, or above [Int.MAX_VALUE] ms is refused naming the key.
     */
    private fun operationTimeoutMillis(timeout: Duration, key: String): Long {
        val millis = timeout.inWholeMilliseconds
        configCheck(
            millis in 1..Int.MAX_VALUE,
            "$key.${OPERATION_TIMEOUT.key}",
            timeout,
            "Set it to at least a millisecond and at most ${Int.MAX_VALUE.milliseconds}: each call of the client " +
                "waits that long at most.",
        ) { "The operation timeout of ClickHouse cannot be $timeout." }
        return millis
    }

    /**
     * [value] in whole milliseconds for a positive `Long` `client-v2` pool setting ([option]): refuses zero, negative,
     * sub-millisecond, or infinite durations naming `<key>.<option.key>`.
     */
    private fun positiveMillis(
        value: Duration,
        option: ProviderOption.Defaulted<Duration>,
        key: String,
    ): Long {
        val millis = value.inWholeMilliseconds
        configCheck(
            value.isFinite() && millis >= 1L,
            "$key.${option.key}",
            value,
            "Set it to a finite duration of at least 1ms.",
        ) { "The ${option.key} of ClickHouse cannot be $value." }
        return millis
    }

    /**
     * This builder with [endpoint]; one the client refuses fails naming `<key>.endpoint`, and neither with the
     * endpoint, which may hold a credential, nor with the client's message or its cause, which repeat it (#7640).
     */
    private fun Client.Builder.withEndpoint(endpoint: String, key: String): Client.Builder = try {
        addEndpoint(endpoint)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException(
            "$key.${ENDPOINT.key} is not a URL the ClickHouse client takes, such as http://localhost:8123; it is not " +
                "shown, as it may hold a credential.",
        )
    }

    /**
     * The client of [what] (the Sink, the datasets): the application's among [resources], which the result does not
     * close, else one of the endpoint, credentials, [OPERATION_TIMEOUT], [KEEP_ALIVE_TIMEOUT], and [CONNECTION_TTL]
     * [settings] reads, which it owns and closes; fails naming both ways under [settings]'s key when there is neither.
     */
    internal fun clientOf(
        resources: StoreResources,
        settings: ProviderSettings,
        what: String,
    ): OwnedClient {
        if (resources.has(Client::class.java)) {
            return OwnedClient(resources.resource(Client::class.java, null, settings.key), owned = false)
        }
        val endpoint = requireNotNull(settings.option(ENDPOINT)) {
            "$what needs a ClickHouse client: declare a ClickHouse Client bean, or set " +
                "${settings.key}.${ENDPOINT.key} (with ${USERNAME.key} and ${PASSWORD.key})."
        }
        val client = of(
            endpoint,
            settings.option(USERNAME),
            settings.option(PASSWORD),
            settings.option(OPERATION_TIMEOUT),
            settings.option(KEEP_ALIVE_TIMEOUT),
            settings.option(CONNECTION_TTL),
            settings.key,
        )
        return OwnedClient(client, owned = true)
    }

    /** The positive `socket_timeout` configured on [client] in milliseconds, or null when unset or zero. */
    internal fun socketTimeoutMillis(client: Client): Long? =
        client.configuration[ClientConfigProperties.SOCKET_OPERATION_TIMEOUT.key]
            ?.toLongOrNull()
            ?.takeIf { it > 0L }

    /** A [client], which closing this closes when Wow [owned] it, and leaves open when it is the application's. */
    internal class OwnedClient(val client: Client, val owned: Boolean) : AutoCloseable {
        override fun close() {
            if (owned) client.close()
        }
    }

    /** The configuration prefix of the settings. */
    const val PREFIX: String = "wow.clickhouse"
}
