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
import me.ahoo.wow.api.caller.CredentialKind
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
 * An identity header is read by its published format: unpadded base64url JSON with version `1`, required members
 * `tenant` (mapping CoSec's default tenant `(0)` to [CoSecCallerOptions.defaultTenant]), `sub`, `scope` (`app`,
 * `space`), `roles`, `auth` (`method`, `jti`, unexpired `exp`), `iat`, `rid`, and optional `claims` and `crit`.
 * An identity missing a required member, carrying a malformed member, expired, or naming a critical extension this
 * resolver does not handle is refused (`null`).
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
        val rawTenant = readNonBlankText(node.get("tenant"))?.takeIf(::isDocumentOwner) ?: return null
        val subject = readNonBlankText(node.get("sub"))?.takeIf { !it.startsWith(RESERVED_PREFIX) } ?: return null
        val scope = readScope(node.get("scope")) ?: return null
        val roles = readRoles(node.get("roles")) ?: return null
        val (exp, credentialKind) = readAuth(node.get("auth")) ?: return null
        if (exp <= clock.instant().epochSecond) return null
        if (readSeconds(node.get("iat")) == null || readNonBlankText(node.get("rid")) == null) return null
        val claims = readClaims(node.get("claims")) ?: return null

        return CoSecCallerResolver.buildCaller(
            options = options,
            rawTenant = rawTenant,
            subject = subject,
            rawRoles = roles,
            rawApp = scope.first,
            rawSpace = scope.second,
            claims = claims,
            credentialKind = credentialKind,
        )
    }

    private fun isSupportedVersion(version: JsonNode?): Boolean =
        version != null &&
            version.isIntegralNumber &&
            version.canConvertToInt() &&
            version.intValue() == SUPPORTED_VERSION

    private fun checkCrit(crit: JsonNode?, root: JsonNode): Boolean {
        if (crit == null) return true
        if (!crit.isArray) return false
        val seen = HashSet<String>(crit.size() * 2)
        for (item in crit) {
            if (!item.isString) return false
            val path = item.asString()
            if (path !in SUPPORTED_CRIT_MEMBERS || !seen.add(path) || !hasMemberPath(root, path)) return false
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

    private fun readText(node: JsonNode?): String? =
        node?.takeIf { it.isString }?.asString()?.takeIf(::isWellFormed)

    private fun readNonEmptyText(node: JsonNode?): String? =
        readText(node)?.takeIf { it.isNotEmpty() }

    private fun readNonBlankText(node: JsonNode?): String? =
        readText(node)?.takeIf { it.isNotBlank() }

    private fun readSeconds(node: JsonNode?): Long? {
        if (node == null || !node.isIntegralNumber || !node.canConvertToLong()) return null
        val seconds = node.longValue()
        return seconds.takeIf { it in 0L..MAX_SECONDS }
    }

    private fun readAuth(authNode: JsonNode?): Pair<Long, CredentialKind>? {
        if (authNode == null || !authNode.isObject) return null
        val method = readNonEmptyText(authNode.get("method")) ?: return null
        val kind = readKind(authNode.get("kind"), method) ?: return null
        if (readNonEmptyText(authNode.get("jti")) == null) return null
        val exp = readSeconds(authNode.get("exp")) ?: return null
        return exp to kind
    }

    private fun readKind(node: JsonNode?, method: String): CredentialKind? = when {
        node == null -> CredentialKind.WORKLOAD
        !node.isString -> null
        node.asString() != CredentialKind.PERSON.value -> CredentialKind.WORKLOAD
        method == METHOD_API_KEY || method == METHOD_SERVICE -> null
        else -> CredentialKind.PERSON
    }

    private fun readScope(scopeNode: JsonNode?): Pair<String, String>? {
        if (scopeNode == null || !scopeNode.isObject) return null
        val app = readText(scopeNode.get("app"))?.takeIf { it.isEmpty() || isDocumentOwner(it) } ?: return null
        val space = readText(scopeNode.get("space"))
            ?.takeIf { it != WILDCARD && !it.startsWith(RESERVED_PREFIX) } ?: return null
        return app to space
    }

    /** Matches CoSec `Identifiers.isDocumentOwner` (used by `IdentityCodec.decode` for `tenant` and non-empty `scope.app`). */
    private fun isDocumentOwner(id: String): Boolean =
        id.isNotEmpty() &&
            id.length <= MAX_DOCUMENT_OWNER_LENGTH &&
            id != WILDCARD &&
            id.isNotBlank() &&
            id.none { it == '/' || it == ':' || it.isISOControl() }

    private fun readRoles(node: JsonNode?): List<String>? {
        if (node == null || !node.isArray) return null
        val roles = LinkedHashSet<String>(node.size() * 2)
        for (item in node) {
            val role = readNonEmptyText(item) ?: return null
            if (!roles.add(role)) return null
        }
        return roles.toList()
    }

    private fun readClaims(node: JsonNode?): Map<String, List<String>>? {
        if (node == null) return emptyMap()
        if (!node.isObject) return null
        val claims = LinkedHashMap<String, List<String>>()
        for ((key, value) in node.properties()) {
            if (key.isEmpty()) return null
            val parsed = readClaimValue(value) ?: return null
            if (parsed.isNotEmpty()) {
                claims[key] = parsed
            }
        }
        return claims
    }

    private fun readClaimValue(value: JsonNode): List<String>? = when {
        value.isString -> {
            val text = value.asString()
            if (text.length > MAX_CLAIM_LENGTH) null else CoSecCallerResolver.valuesOf(text)
        }
        value.isBoolean -> listOf(value.booleanValue().toString())
        value.isIntegralNumber -> if (value.canConvertToLong()) listOf(value.longValue().toString()) else null
        value.isNumber -> {
            val number = value.doubleValue()
            if (number.isFinite()) listOf(number.toString()) else null
        }
        else -> null
    }

    private fun isWellFormed(text: CharSequence): Boolean {
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            if (ch.isSurrogate()) {
                if (!ch.isHighSurrogate() || index + 1 >= text.length || !text[index + 1].isLowSurrogate()) {
                    return false
                }
                index++
            }
            index++
        }
        return true
    }

    private companion object {
        const val SUPPORTED_VERSION = 1
        const val MAX_HEADER_BYTES = 8192
        const val MAX_CLAIM_LENGTH = 1024
        const val MAX_DOCUMENT_OWNER_LENGTH = 128
        const val MAX_SECONDS = 253_402_300_799L
        const val RESERVED_PREFIX = '('
        const val WILDCARD = "*"
        const val METHOD_API_KEY = "api-key"
        const val METHOD_SERVICE = "service"
        val SUPPORTED_CRIT_MEMBERS = setOf(
            "v",
            "tenant",
            "sub",
            "scope",
            "scope.app",
            "scope.space",
            "roles",
            "auth",
            "auth.method",
            "auth.kind",
            "auth.jti",
            "auth.exp",
            "iat",
            "rid",
            "claims",
            "crit",
        )
        val JSON_READER = WowJson.mapper.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
    }
}
