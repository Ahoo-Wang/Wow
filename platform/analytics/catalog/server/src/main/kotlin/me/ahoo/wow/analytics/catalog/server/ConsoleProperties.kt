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

package me.ahoo.wow.analytics.catalog.server

import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI
import java.net.URISyntaxException
import java.time.Duration

/**
 * Runtime console settings, `wow.console.*`: how the console served by this server connects to the view store service.
 */
@ConfigurationProperties(prefix = ConsoleProperties.PREFIX)
class ConsoleProperties(
    /** How the console connects to the view store service. */
    var viewStore: ViewStore = ViewStore(),
) {
    /** View store settings for the console, `wow.console.view-store.*`. */
    class ViewStore(
        /** Whether the console stores saved views, preferences, and dataset wordings in a view store service instead of browser storage. */
        var enabled: Boolean = false,
        /** Same-origin browser path prefix before `/view-store/...`; empty by default. */
        var basePath: String = "",
        /** Optional internal HTTP or HTTPS base URL of the view store service for the server-side relay. */
        var upstreamUrl: String = "",
        /** Maximum time the server-side relay waits for an upstream view store response; must be positive. */
        var timeout: Duration = DEFAULT_TIMEOUT,
    ) {
        /**
         * Validated and normalized browser path prefix: empty or starting with `/` with trailing slashes removed, never
         * an absolute or protocol-relative URL so browser credentials remain same-origin.
         */
        fun normalizedBasePath(): String {
            val trimmed = basePath.trim()
            if (trimmed.isEmpty()) return ""
            require(
                trimmed.startsWith("/") &&
                    !trimmed.startsWith("//") &&
                    !trimmed.contains("://") &&
                    !trimmed.contains('\\') &&
                    !trimmed.contains('?') &&
                    !trimmed.contains('#') &&
                    trimmed.none { it.isWhitespace() || it.isISOControl() },
            ) {
                "Invalid $PREFIX.view-store.base-path '$basePath': " +
                    "must be empty or a same-origin path starting with '/'."
            }
            return trimmed.trimEnd('/')
        }

        /**
         * Validated and normalized internal upstream base URL (HTTP or HTTPS with host, trailing slashes removed, no
         * query or fragment), or null when blank.
         */
        fun normalizedUpstreamUrl(): String? {
            val trimmed = upstreamUrl.trim()
            if (trimmed.isEmpty()) return null
            val uri = try {
                URI(trimmed)
            } catch (ex: URISyntaxException) {
                throw IllegalArgumentException(
                    "Invalid $PREFIX.view-store.upstream-url '$upstreamUrl': must be a valid HTTP or HTTPS URI.",
                    ex,
                )
            }
            val scheme = uri.scheme?.lowercase()
            require(scheme == "http" || scheme == "https") {
                "Invalid $PREFIX.view-store.upstream-url '$upstreamUrl': scheme must be http or https."
            }
            require(!uri.host.isNullOrBlank()) {
                "Invalid $PREFIX.view-store.upstream-url '$upstreamUrl': host is required."
            }
            require(uri.rawQuery == null && uri.rawFragment == null) {
                "Invalid $PREFIX.view-store.upstream-url '$upstreamUrl': must not contain query or fragment."
            }
            return trimmed.trimEnd('/')
        }

        /** Validates [basePath], [upstreamUrl], and [timeout], failing fast at startup on invalid values. */
        fun validate() {
            normalizedBasePath()
            normalizedUpstreamUrl()
            require(!timeout.isZero && !timeout.isNegative) {
                "Invalid $PREFIX.view-store.timeout '$timeout': must be positive."
            }
        }

        companion object {
            val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(15)
        }
    }

    companion object {
        const val PREFIX: String = "wow.console"
    }
}
