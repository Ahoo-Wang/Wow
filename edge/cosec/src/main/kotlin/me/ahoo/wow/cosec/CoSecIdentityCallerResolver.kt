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

package me.ahoo.wow.cosec

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.spi.json.WowJson
import org.springframework.web.reactive.function.server.ServerRequest
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.JsonNode
import java.time.Clock
import java.util.Base64

/**
 * Resolves a full [Caller] directly from a forwarded `CoSec-Identity` header (format version 1) on routes that run
 * outside CoSec's public WebFlux filter chain, such as the internal partial-evaluation endpoint
 * `POST /wow/internal/access/resolve`.
 *
 * An identity header is read by its published format: unpadded base64url JSON with version `1`, required non-blank
 * `tenant` (mapping CoSec's default tenant `(0)` to [CoSecCallerOptions.defaultTenant]), required non-blank `sub`,
 * required unexpired `auth.exp`, optional `scope` (`app`, `space`), `roles`, `claims`, and critical extensions
 * (`crit`). An identity missing a required member, carrying a malformed member, expired, or naming a critical
 * extension this resolver does not handle is refused (`null`).
 */
@ExperimentalWowApi
class CoSecIdentityCallerResolver(
    private val options: CoSecCallerOptions = CoSecCallerOptions(),
    private val clock: Clock = Clock.systemUTC(),
) : CallerResolver {
    override suspend fun resolve(request: ServerRequest): Caller? {
        val values = request.headers().header(CoSecIdentity.HEADER)
        if (values.size != 1) return null
        val raw = values[0].trim().takeIf { it.isNotEmpty() } ?: return null
        return parseHeader(raw)
    }

    /** Parses a raw `CoSec-Identity` header value into a full [Caller], or `null` when invalid or expired. */
    fun parseHeader(header: String): Caller? {
        if (header.isEmpty() || header.length > MAX_HEADER_BYTES || header.endsWith('=')) return null
        return try {
            val node = JSON_READER.readTree(Base64.getUrlDecoder().decode(header)) ?: return null
            parseNode(node)
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: JacksonException) {
            null
        }
    }

    private fun parseNode(node: JsonNode): Caller? {
        if (!node.isObject || !isSupportedVersion(node.get("v")) || !checkCrit(node.get("crit"), node)) return null
        val rawTenant = requiredNonBlankString(node.get("tenant")) ?: return null
        val subject = requiredNonBlankString(node.get("sub")) ?: return null
        val exp = readExpiry(node.get("auth")) ?: return null
        if (exp <= clock.instant().epochSecond) return null

        val scope = readScope(node.get("scope")) ?: return null
        val roles = readRoles(node.get("roles")) ?: return null
        val claims = readClaims(node.get("claims")) ?: return null

        return CoSecCallerResolver.buildCaller(
            options = options,
            rawTenant = rawTenant,
            subject = subject,
            rawRoles = roles,
            rawApp = scope.first,
            rawSpace = scope.second,
            claims = claims,
        )
    }

    private fun isSupportedVersion(version: JsonNode?): Boolean =
        version != null &&
            version.isIntegralNumber &&
            version.canConvertToInt() &&
            version.intValue() == SUPPORTED_VERSION

    private fun checkCrit(crit: JsonNode?, root: JsonNode): Boolean {
        if (crit == null) return true
        if (!crit.isArray || crit.size() > MAX_CRIT_ENTRIES) return false
        val seen = HashSet<String>(crit.size() * 2)
        for (item in crit) {
            if (!item.isString) return false
            val path = item.asString()
            if (!CRIT_PATH.matches(path) || !seen.add(path)) return false
            if (path !in SUPPORTED_CRIT_MEMBERS || !hasMemberPath(root, path)) return false
        }
        return true
    }

    private fun hasMemberPath(root: JsonNode, path: String): Boolean {
        var current: JsonNode? = root
        for (segment in path.split('.')) {
            current = current?.get(segment) ?: return false
        }
        return true
    }

    private fun requiredNonBlankString(node: JsonNode?): String? =
        node?.takeIf { it.isString }?.asString()?.takeIf { it.isNotBlank() }

    private fun readExpiry(authNode: JsonNode?): Long? {
        if (authNode == null || !authNode.isObject) return null
        return authNode.get("exp")
            ?.takeIf { it.isIntegralNumber && it.canConvertToLong() }
            ?.longValue()
    }

    private fun readScope(scopeNode: JsonNode?): Pair<String?, String?>? {
        if (scopeNode == null) return null to null
        if (!scopeNode.isObject) return null
        val appNode = scopeNode.get("app")
        val spaceNode = scopeNode.get("space")
        if (appNode != null && !appNode.isString) return null
        if (spaceNode != null && !spaceNode.isString) return null
        return appNode?.asString() to spaceNode?.asString()
    }

    private fun readRoles(node: JsonNode?): List<String>? {
        if (node == null) return emptyList()
        if (!node.isArray) return null
        return buildList(node.size()) {
            for (item in node) {
                if (item.isString) {
                    add(item.asString())
                }
            }
        }
    }

    private fun readClaims(node: JsonNode?): Map<String, List<String>>? {
        if (node == null) return emptyMap()
        if (!node.isObject) return null
        val claims = LinkedHashMap<String, List<String>>()
        node.properties().forEach { (key, value) ->
            val parsed = parseClaimValues(value)
            if (parsed.isNotEmpty()) {
                claims[key] = parsed
            }
        }
        return claims
    }

    private fun parseClaimValues(value: JsonNode): List<String> = when {
        value.isArray -> parseClaimArray(value)
        value.isValueNode && !value.isNull -> CoSecCallerResolver.valuesOf(value.asString())
        else -> emptyList()
    }

    private fun parseClaimArray(array: JsonNode): List<String> = buildList(array.size()) {
        for (item in array) {
            if (item.isValueNode && !item.isNull) {
                item.asString().trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
    }.distinct()

    private companion object {
        const val SUPPORTED_VERSION = 1
        const val MAX_HEADER_BYTES = 8192
        const val MAX_CRIT_ENTRIES = 16
        val CRIT_PATH = Regex("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*")
        val SUPPORTED_CRIT_MEMBERS = setOf(
            "v",
            "tenant",
            "sub",
            "scope",
            "scope.app",
            "scope.space",
            "roles",
            "auth",
            "auth.exp",
            "claims",
            "crit",
        )
        val JSON_READER = WowJson.mapper.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
    }
}
