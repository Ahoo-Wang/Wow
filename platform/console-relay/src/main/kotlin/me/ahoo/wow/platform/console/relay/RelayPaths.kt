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

package me.ahoo.wow.platform.console.relay

import java.io.ByteArrayOutputStream
import java.net.URI

/**
 * Strict raw-path validation and upstream URI construction shared by console HTTP relays: refuses raw backslashes or
 * semicolons, encoded path/parameter separators (`%2f`, `%5c`, `%3b`), malformed percent escapes, dot segments (`.` or
 * `..`), and ISO control characters.
 */
object RelayPaths {
    private const val HEX_RADIX = 16
    private const val HEX_SHIFT = 4
    private const val PERCENT_ESCAPE_LENGTH = 3
    private val ENCODED_SEPARATORS = listOf("%2f", "%5c", "%3b")

    /** Whether [rawSegment] carries traversal, matrix parameters, encoded separators, bad escapes, or control chars. */
    fun isUnsafeSegment(rawSegment: String): Boolean {
        if (rawSegment.any { it == '\\' || it == ';' } || ENCODED_SEPARATORS.any { rawSegment.contains(it, true) }) {
            return true
        }
        val decoded = decodePercentSegment(rawSegment) ?: return true
        return decoded == "." || decoded == ".." ||
            decoded.any { it == '/' || it == '\\' || it == ';' || it.isISOControl() }
    }

    /** Whether [rawPath] is null, empty, does not start with `/`, or contains any unsafe segment. */
    fun isUnsafe(rawPath: String?): Boolean {
        if (rawPath.isNullOrEmpty() || !rawPath.startsWith("/")) return true
        return rawPath.split('/').any(::isUnsafeSegment)
    }

    /**
     * Builds the upstream target [URI] under [base] for [rawPath] and optional [rawQuery], or returns `null` when
     * [rawPath] is unsafe, the combined URI is syntactically invalid, or the normalized target escapes [base].
     */
    fun target(base: URI, rawPath: String, rawQuery: String?): URI? {
        if (isUnsafe(rawPath)) return null
        val query = rawQuery?.takeIf { it.isNotEmpty() }
        val normalizedBase = base.toString().trimEnd('/')
        val candidate = if (query == null) "$normalizedBase$rawPath" else "$normalizedBase$rawPath?$query"
        val resolved = try {
            URI.create(candidate)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val normalized = resolved.normalize()
        val normalizedPath = normalized.rawPath ?: return null
        val basePath = base.rawPath.orEmpty().trimEnd('/')
        val contained = normalized.scheme == base.scheme &&
            normalized.host == base.host &&
            normalized.port == base.port &&
            (basePath.isEmpty() || normalizedPath == basePath || normalizedPath.startsWith("$basePath/"))
        return resolved.takeIf { contained }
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
}
