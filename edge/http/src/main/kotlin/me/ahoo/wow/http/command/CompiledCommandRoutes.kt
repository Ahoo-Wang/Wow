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

package me.ahoo.wow.http.command

import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.Manifest
import java.util.Locale

/** Matched public command route [target] and extracted path [aggregateId], if any. */
internal class RouteMatch(
    val target: CommandTarget,
    val aggregateId: String?,
)

/**
 * Precompiled lookup table of public `POST` and `DELETE` command routes from a [Manifest] for O(1) fast-path URI
 * matching without regex evaluation or `URI.create`.
 */
internal class CompiledCommandRoutes private constructor(
    private val post: Map<String, Map<String, AggregateBucket>>,
    private val delete: Map<String, Map<String, AggregateBucket>>,
) {
    /** Matches a plain path [uri] (no query, matrix, fragment, or percent-encoding) against [isPost] routes. */
    fun match(uri: String, isPost: Boolean): RouteMatch? = matchUri(uri, if (isPost) post else delete)

    private class AggregateBucket(
        var twoSegTarget: CommandTarget? = null,
        var threeSegById: CommandTarget? = null,
        var threeSegStatic: HashMap<String, CommandTarget>? = null,
        var fourSegById: HashMap<String, CommandTarget>? = null,
    )

    companion object {
        private val PLAIN_VARIABLE = Regex("\\{[A-Za-z_][A-Za-z0-9_]*}")

        /** Compiles all public `POST` and `DELETE` command routes declared in [manifest]. */
        fun compile(manifest: Manifest): CompiledCommandRoutes {
            val post = HashMap<String, HashMap<String, AggregateBucket>>()
            val delete = HashMap<String, HashMap<String, AggregateBucket>>()

            for (context in manifest.contexts) {
                for (aggregate in context.aggregates) {
                    for (command in aggregate.commands) {
                        if (command.internal) continue
                        for (route in command.routes) {
                            val idVariable = CommandRoutes.idVariable(route.path)
                            val target = CommandTarget.forManifest(context.name, aggregate.name, command, idVariable)
                            registerRoute(route.method, route.path, target, post, delete)
                        }
                    }
                }
            }
            for (context in manifest.contexts) {
                for (command in context.commands) {
                    for (route in command.routes) {
                        val idVariable = CommandRoutes.idVariable(route.path)
                        val target = CommandTarget.system(context.name, null, command.name, idVariable)
                        registerRoute(route.method, route.path, target, post, delete)
                    }
                }
            }
            return CompiledCommandRoutes(post, delete)
        }

        private fun isDisallowedUriChar(ch: Char): Boolean = when (ch) {
            '?', ';', '%', '#' -> true
            else -> false
        }

        private fun matchUri(
            uri: String,
            table: Map<String, Map<String, AggregateBucket>>,
        ): RouteMatch? {
            val len = uri.length
            if (len < 4 || uri[0] != '/' || uri[len - 1] == '/') return null

            var slash1 = -1
            var slash2 = -1
            var slash3 = -1
            var slashCount = 0

            for (i in 1 until len) {
                val ch = uri[i]
                if (isDisallowedUriChar(ch)) return null
                if (ch != '/') continue
                if (uri[i - 1] == '/') return null
                when (slashCount++) {
                    0 -> slash1 = i
                    1 -> slash2 = i
                    2 -> slash3 = i
                    else -> return null
                }
            }
            if (slashCount == 0) return null
            return lookupBucket(uri, table, slashCount, slash1, slash2, slash3)
        }

        private fun lookupBucket(
            uri: String,
            table: Map<String, Map<String, AggregateBucket>>,
            slashCount: Int,
            slash1: Int,
            slash2: Int,
            slash3: Int,
        ): RouteMatch? {
            val len = uri.length
            val seg1End = if (slashCount == 1) len else slash2
            val aggMap = table[uri.substring(1, slash1)] ?: return null
            val bucket = aggMap[uri.substring(slash1 + 1, seg1End)] ?: return null

            return when (slashCount) {
                1 -> bucket.twoSegTarget?.let { RouteMatch(it, null) }
                2 -> {
                    val seg2 = uri.substring(slash2 + 1, len)
                    bucket.threeSegStatic?.get(seg2)?.let { RouteMatch(it, null) }
                        ?: bucket.threeSegById?.let { RouteMatch(it, seg2) }
                }
                3 -> {
                    val target = bucket.fourSegById?.get(uri.substring(slash3 + 1, len)) ?: return null
                    RouteMatch(target, uri.substring(slash2 + 1, slash3))
                }
                else -> null
            }
        }

        private fun registerRoute(
            method: String,
            path: String,
            target: CommandTarget,
            post: HashMap<String, HashMap<String, AggregateBucket>>,
            delete: HashMap<String, HashMap<String, AggregateBucket>>,
        ) {
            val table = when (method.uppercase(Locale.ROOT)) {
                CommandRoutes.POST -> post
                CommandRoutes.DELETE -> delete
                else -> return
            }
            if (!path.startsWith('/')) return
            val segments = path.substring(1).split('/')
            if (segments.size !in 2..4 || segments.any { it.isEmpty() }) return
            val seg0 = segments[0]
            val seg1 = segments[1]
            if (!isLiteralSegment(seg0) || !isLiteralSegment(seg1)) return

            val bucket = table
                .computeIfAbsent(seg0) { HashMap() }
                .computeIfAbsent(seg1) { AggregateBucket() }
            putRouteInBucket(bucket, segments, target)
        }

        private fun putRouteInBucket(bucket: AggregateBucket, segments: List<String>, target: CommandTarget) {
            when (segments.size) {
                2 -> if (target.idVariable == null && bucket.twoSegTarget == null) {
                    bucket.twoSegTarget = target
                }
                3 -> putThreeSegmentRoute(bucket, segments[2], target)
                4 -> putFourSegmentRoute(bucket, segments[2], segments[3], target)
            }
        }

        private fun putThreeSegmentRoute(bucket: AggregateBucket, seg2: String, target: CommandTarget) {
            when {
                isLiteralSegment(seg2) && target.idVariable == null -> {
                    val map = bucket.threeSegStatic ?: HashMap<String, CommandTarget>().also {
                        bucket.threeSegStatic = it
                    }
                    map.putIfAbsent(seg2, target)
                }
                isIdVariableSegment(seg2, target.idVariable) && bucket.threeSegById == null -> {
                    bucket.threeSegById = target
                }
            }
        }

        private fun putFourSegmentRoute(
            bucket: AggregateBucket,
            seg2: String,
            seg3: String,
            target: CommandTarget,
        ) {
            if (isIdVariableSegment(seg2, target.idVariable) && isLiteralSegment(seg3)) {
                val map = bucket.fourSegById ?: HashMap<String, CommandTarget>().also {
                    bucket.fourSegById = it
                }
                map.putIfAbsent(seg3, target)
            }
        }

        private fun isLiteralSegment(segment: String): Boolean =
            '{' !in segment && '}' !in segment && '*' !in segment && ':' !in segment

        private fun isIdVariableSegment(segment: String, idVariable: String?): Boolean =
            idVariable != null && PLAIN_VARIABLE.matches(segment) && segment == "{$idVariable}"
    }
}
