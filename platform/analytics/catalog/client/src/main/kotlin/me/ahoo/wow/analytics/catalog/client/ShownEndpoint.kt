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

package me.ahoo.wow.analytics.catalog.client

import java.net.URI

/**
 * Redacts credentials, query parameters, and fragments from endpoint [URI]s before logging or deriving digest paths
 * (#9298).
 */
internal object ShownEndpoint {
    /**
     * [uri] without any user info in its authority: the JDK HTTP client ignores user info, so requests on the wire are
     * unchanged while runtime logs and derived identifiers never carry credentials embedded in a configured URL.
     * Inspects [URI.getRawAuthority] for `@` rather than [URI.getRawUserInfo] alone, because a registry-style
     * authority (such as a host with an underscore) leaves `rawUserInfo` null while keeping `user:pass@` in
     * `rawAuthority`.
     */
    fun stripUserInfo(uri: URI): URI {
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

    /** [uri] as text without any user info, query or fragment, safe for runtime logs (#9298). */
    fun shownEndpoint(uri: URI): String {
        val authority = uri.rawAuthority
            ?: return uri.toString().substringBefore('?').substringBefore('#')
        return buildString {
            uri.scheme?.let { append(it).append(':') }
            append("//").append(authority.substringAfterLast('@'))
            uri.rawPath?.let(::append)
        }
    }
}
