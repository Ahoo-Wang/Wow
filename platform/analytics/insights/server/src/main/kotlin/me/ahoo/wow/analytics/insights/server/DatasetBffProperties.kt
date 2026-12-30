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

package me.ahoo.wow.analytics.insights.server

import me.ahoo.wow.platform.console.relay.RelayPaths
import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI
import java.time.Duration

/**
 * Configuration of the Wow Insights Federated Dataset BFF (`wow.bff.datasets.*`): aggregates `GET /wow/dataset` across
 * upstream Wow services and transparently proxies every request on an upstream's `/wow/dataset` or below it under a
 * single same-origin prefix.
 */
@ConfigurationProperties(prefix = DatasetBffProperties.PREFIX, ignoreUnknownFields = false)
class DatasetBffProperties {
    /**
     * Ordered map of upstream service names to their public HTTP base URLs (for example
     * `wow.bff.datasets.upstreams.ordering=http://ordering:8080`). When two upstreams serve the same dataset name, the
     * upstream listed first wins, of those that answered. `GET /wow/dataset` names each upstream that gave no listing in
     * the member `missing` of its answer, which then has no `ETag`; one that refused the caller (401, 403) is not named.
     * When none lists, it answers 403 when every upstream refused the caller, one of them with 403, else 401 when one
     * answered 401, and otherwise `503 wow.peer.unavailable`. An upstream is a service itself: the paths of another
     * such BFF are not proxied. When empty, `GET /wow/dataset` serves an empty dataset list.
     */
    var upstreams: MutableMap<String, URI> = LinkedHashMap()

    /**
     * URL path prefix under which upstream dataset routes are proxied (`{prefix}/{upstream}/wow/dataset/...`), starting
     * with `/` and without a trailing `/`.
     */
    var prefix: String = DEFAULT_PREFIX

    /** Maximum duration to wait for an upstream dataset directory response or proxy response read. Positive. */
    var timeout: Duration = DEFAULT_TIMEOUT

    /** Maximum duration to wait when establishing a TCP connection to a dataset upstream. Positive. */
    var connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT

    /** Validates and converts these properties into immutable [DatasetBffOptions]. */
    fun toOptions(): DatasetBffOptions = DatasetBffOptions(
        upstreams = upstreams,
        prefix = prefix,
        timeout = timeout,
        connectTimeout = connectTimeout,
    )

    companion object {
        const val PREFIX: String = "wow.bff.datasets"
        const val DEFAULT_PREFIX: String = "/api/datasets"
        val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(30)
        val DEFAULT_CONNECT_TIMEOUT: Duration = Duration.ofSeconds(5)
    }
}

/** Validated, immutable options for [datasetBffRoutes]. */
class DatasetBffOptions(
    upstreams: Map<String, URI> = emptyMap(),
    prefix: String = DatasetBffProperties.DEFAULT_PREFIX,
    val timeout: Duration = DatasetBffProperties.DEFAULT_TIMEOUT,
    val connectTimeout: Duration = DatasetBffProperties.DEFAULT_CONNECT_TIMEOUT,
) {
    /** Ordered upstream names to normalized base URLs (no trailing slash). */
    val upstreams: Map<String, URI>

    /** Normalized proxy path prefix starting with `/` and without a trailing `/`. */
    val prefix: String

    init {
        val normalized = LinkedHashMap<String, URI>(upstreams.size)
        upstreams.forEach { (name, uri) ->
            require(VALID_UPSTREAM_NAME.matches(name) && name != "." && name != "..") {
                "Invalid upstream name '$name': must contain only RFC 3986 unreserved characters (A-Za-z0-9._~-) " +
                    "and not be '.' or '..'."
            }
            val scheme = uri.scheme?.lowercase()
            require(scheme == "http" || scheme == "https") {
                "Upstream '$name' must use an http or https URL."
            }
            require(uri.rawUserInfo == null && uri.rawAuthority?.contains('@') != true) {
                "Upstream '$name' URL must not contain user info."
            }
            require(!uri.host.isNullOrBlank()) {
                "Upstream '$name' URL must specify a host."
            }
            require(uri.rawQuery == null && uri.rawFragment == null) {
                "Upstream '$name' URL must not contain query or fragment."
            }
            normalized[name] = URI.create(uri.toString().trimEnd('/'))
        }
        this.upstreams = normalized

        val trimmedPrefix = prefix.trim()
        require(trimmedPrefix.startsWith("/") && trimmedPrefix.length > 1 && !trimmedPrefix.endsWith("/")) {
            "Dataset BFF prefix must start with '/', not end with '/', and not be root: '$prefix'."
        }
        require(
            VALID_PREFIX.matches(trimmedPrefix) &&
                !trimmedPrefix.contains("//") &&
                !RelayPaths.isUnsafe(trimmedPrefix),
        ) {
            "Dataset BFF prefix must contain only unreserved URI path characters and no relative or empty segments: " +
                "'$prefix'."
        }
        this.prefix = trimmedPrefix

        require(!timeout.isZero && !timeout.isNegative) { "Dataset BFF timeout must be positive." }
        require(!connectTimeout.isZero && !connectTimeout.isNegative) {
            "Dataset BFF connect timeout must be positive."
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is DatasetBffOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "DatasetBffOptions(upstreams=${upstreams.keys}, prefix=$prefix, timeout=$timeout, " +
            "connectTimeout=$connectTimeout)"

    private fun valueFields(): List<Any?> = listOf(upstreams, prefix, timeout, connectTimeout)

    companion object {
        private val VALID_UPSTREAM_NAME = Regex("""^[A-Za-z0-9._~-]+$""")
        private val VALID_PREFIX = Regex("""^/[A-Za-z0-9._~/-]+$""")
    }
}
