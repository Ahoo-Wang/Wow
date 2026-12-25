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

package me.ahoo.wow.manifest

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The single route-template grammar shared by [CommandRoutes], [ManifestMerger], the HTTP router (`ServiceRoutes`),
 * and Manifest compatibility checks (`ServiceRouteCompatibility`).
 *
 * Understands plain template variables (`{id}`), regex-constrained variables (`{kind:[a-z]+}`, including nested
 * quantifiers such as `{year:[0-9]{4}}`), catch-all variables (`{*rest}`), mixed literal-and-variable segments
 * (`by-{kind:[a-z]+}`), and wildcard segments (`*`, `**`).
 */
@InternalWowApi
class RouteTemplate(val path: String) {
    /** The non-empty path segments, trimming leading and trailing slashes; empty for `"/"`. */
    val segments: List<String>
        get() = path.trim('/').let { if (it.isEmpty()) emptyList() else it.split('/') }

    /**
     * The path variable names declared in [path] in order of appearance, without duplicates: plain `{id}`,
     * regex-constrained `{kind:[a-z]+}` (including nested quantifiers such as `{year:[0-9]{4}}`), and catch-all
     * `{*rest}` each yield their variable name (`id`, `kind`, `year`, `rest`).
     */
    val variables: List<String>
        get() = extractVariables(path)

    /**
     * [path] with each template variable's name left out while keeping its match form: plain `{id}` becomes `{}`,
     * regex-constrained `{kind:[a-z]+}` (including nested quantifiers such as `{year:[0-9]{4}}`) becomes `{:[a-z]+}` /
     * `{:[0-9]{4}}`, and catch-all `{*rest}` becomes `{*}`. Literals and unmatched braces stay as written.
     */
    val matchForm: String
        get() = path.split('/').joinToString("/") { normalizeSegment(it, keepConstraints = true) }

    /**
     * [path] with each template variable's name and regex constraint left out, as OpenAPI compares path templates by
     * position: plain `{id}` and regex-constrained `{kind:[a-z]+}` / `{year:[0-9]{4}}` all become `{}`, while catch-all
     * `{*rest}` stays `{*}`. Literals and unmatched braces stay as written.
     */
    val positionForm: String
        get() = path.split('/').joinToString("/") { normalizeSegment(it, keepConstraints = false) }

    /**
     * The name of the plain path variable holding the aggregate id in [path], or `null` when [path] names none
     * (#7931): prefers `{id}` when present; otherwise takes the first plain `{name}` variable segment.
     */
    val idVariable: String?
        get() = findIdVariable(path)

    /**
     * Compares this template's routing specificity against [other], segment by segment from left to right (#7627):
     * literal < partial or regex pattern < plain `{variable}` < single-segment `*` < path end < multi-segment
     * catch-all (`**`, `{*rest}`).
     */
    fun compareSpecificityTo(other: RouteTemplate): Int {
        val left = segments
        val right = other.segments
        val length = maxOf(left.size, right.size)
        for (index in 0 until length) {
            val diff = rank(left.getOrNull(index)) - rank(right.getOrNull(index))
            if (diff != 0) return diff
        }
        return 0
    }

    @InternalWowApi
    companion object {
        private const val ID_SEGMENT = "{id}"
        private const val ID_NAME = "id"

        private const val LITERAL = 0
        private const val PARTIAL = 1
        private const val VARIABLE_RANK = 2
        private const val WILDCARD = 3
        private const val END = 4
        private const val CATCH_ALL = 5

        /** A path segment that is a plain template variable alone: `{id}`. */
        private val PLAIN_VARIABLE = Regex("\\{([A-Za-z_][A-Za-z0-9_]*)}")

        /** A multi-segment catch-all segment: `**` or `{*rest}`. */
        private val CATCH_ALL_SEGMENT = Regex("\\*\\*|\\{\\*[^}]+}")

        /** Characters the edge reads as a pattern in a path segment (`{kind}`, `{*rest}`, `*`, `?`). */
        private val PATTERN = setOf('{', '*', '?')

        /** Whether [segment] contains a character the edge reads as a pattern (`{`, `*`, `?`). */
        fun isPatternSegment(segment: String): Boolean = segment.any { it in PATTERN }

        /** Compares [first] and [second] by routing specificity ([compareSpecificityTo]). */
        fun compareSpecificity(first: String, second: String): Int =
            RouteTemplate(first).compareSpecificityTo(RouteTemplate(second))

        private fun findIdVariable(path: String): String? {
            val parts = path.split('/')
            if (ID_SEGMENT in parts) return ID_NAME
            return parts.firstNotNullOfOrNull { PLAIN_VARIABLE.matchEntire(it)?.groupValues?.get(1) }
        }

        private fun extractVariables(path: String): List<String> {
            val names = linkedSetOf<String>()
            for (segment in path.split('/')) {
                var depth = 0
                var start = -1
                for (index in segment.indices) {
                    when (segment[index]) {
                        '{' -> {
                            if (depth == 0) start = index + 1
                            depth++
                        }

                        '}' -> if (depth > 0 && --depth == 0) {
                            val name = segment.substring(start, index).removePrefix("*").substringBefore(':')
                            if (name.isNotEmpty()) names += name
                        }
                    }
                }
            }
            return names.toList()
        }

        private fun normalizeSegment(segment: String, keepConstraints: Boolean): String {
            if ('{' !in segment) return segment
            val out = StringBuilder(segment.length)
            var depth = 0
            var start = -1
            for (index in segment.indices) {
                when (val ch = segment[index]) {
                    '{' -> {
                        if (depth == 0) start = index + 1
                        depth++
                    }

                    '}' -> {
                        if (depth == 0) {
                            out.append(ch)
                        } else if (--depth == 0) {
                            out.append('{')
                            val body = segment.substring(start, index)
                            val colon = body.indexOf(':')
                            when {
                                body.startsWith("*") -> out.append('*')
                                keepConstraints && colon >= 0 -> out.append(body, colon, body.length)
                            }
                            out.append('}')
                        }
                    }

                    else -> if (depth == 0) out.append(ch)
                }
            }
            if (depth > 0) {
                out.append(segment, start - 1, segment.length)
            }
            return out.toString()
        }

        private fun rank(segment: String?): Int = when {
            segment == null -> END
            CATCH_ALL_SEGMENT.matches(segment) -> CATCH_ALL
            segment == "*" -> WILDCARD
            PLAIN_VARIABLE.matches(segment) -> VARIABLE_RANK
            isPatternSegment(segment) -> PARTIAL
            else -> LITERAL
        }
    }
}
