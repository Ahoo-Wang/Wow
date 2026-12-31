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

package me.ahoo.wow.platform.console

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
         * Validated and normalized browser path prefix: empty or a path [isSameOriginPath] accepts, with trailing slashes
         * removed, so browser credentials remain same-origin. A control character is refused wherever it stands, before
         * trimming could drop one at either end.
         */
        fun normalizedBasePath(): String {
            val trimmed = basePath.trim()
            require(basePath.none { it.isISOControl() } && (trimmed.isEmpty() || isSameOriginPath(trimmed))) {
                "Invalid $PREFIX.view-store.base-path: " +
                    "must be empty or a same-origin path starting with a single '/', without a dot segment, " +
                    "'://', '?', '#', '\\', whitespace, or a control character (including a trailing line break); " +
                    "the value is not shown, as it may hold a credential."
            }
            return trimmed.trimEnd('/')
        }

        /**
         * Validated and normalized internal upstream base URL (HTTP or HTTPS with host, no user info, trailing slashes
         * removed, no query or fragment), or null when blank.
         */
        fun normalizedUpstreamUrl(): String? {
            val trimmed = upstreamUrl.trim()
            if (trimmed.isEmpty()) return null
            val uri = try {
                URI(trimmed)
            } catch (_: URISyntaxException) {
                // Omit the URISyntaxException cause and raw value: both repeat the configured URL (#9309).
                throw IllegalArgumentException(
                    "Invalid $PREFIX.view-store.upstream-url: must be a valid HTTP or HTTPS URI; " +
                        "it is not shown, as a URL may hold a credential.",
                )
            }
            val scheme = uri.scheme?.lowercase()
            require(scheme == "http" || scheme == "https") {
                "Invalid $PREFIX.view-store.upstream-url: scheme must be http or https; " +
                    "it is not shown, as a URL may hold a credential."
            }
            require(uri.rawUserInfo == null && uri.rawAuthority?.contains('@') != true) {
                "Invalid $PREFIX.view-store.upstream-url: must not contain user info; " +
                    "it is not shown, as a URL may hold a credential."
            }
            require(!uri.host.isNullOrBlank()) {
                "Invalid $PREFIX.view-store.upstream-url: host is required; " +
                    "it is not shown, as a URL may hold a credential."
            }
            require(uri.rawQuery == null && uri.rawFragment == null) {
                "Invalid $PREFIX.view-store.upstream-url: must not contain query or fragment; " +
                    "it is not shown, as a URL may hold a credential."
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

        private const val FORBIDDEN_PATH_CHARS = "?#\\"

        /** A `.` or `..` segment, its dots percent-encoded or not, with or without `;` matrix parameters. */
        private val DOT_SEGMENT = Regex("""/(?:\.|%2e){1,2}(?:[/;]|$)""", RegexOption.IGNORE_CASE)

        /**
         * Whether [path] stays on the origin it is read against: it starts with a single `/` and holds no `.` or `..`
         * segment (percent-encoded or with matrix parameters included), `://`, `?`, `#`, `\`, whitespace, or ISO control
         * character. The TypeScript clients hold the same rule; the shared table `same-origin-paths.json` keeps them equal.
         */
        fun isSameOriginPath(path: String): Boolean =
            path.startsWith("/") &&
                !path.startsWith("//") &&
                !path.contains("://") &&
                path.none { it in FORBIDDEN_PATH_CHARS || it.isWhitespace() || it.isISOControl() } &&
                !DOT_SEGMENT.containsMatchIn(path)
    }
}
