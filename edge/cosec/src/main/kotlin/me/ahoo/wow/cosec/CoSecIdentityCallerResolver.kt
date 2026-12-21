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

import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.spi.json.WowJson
import org.springframework.web.reactive.function.server.ServerRequest
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import java.time.Clock
import java.util.Base64

/**
 * Resolves a full [Caller] directly from a forwarded `CoSec-Identity` header (format version 1) on routes that run
 * outside CoSec's public WebFlux filter chain, such as the internal partial-evaluation endpoint
 * `POST /wow/internal/access/resolve`.
 *
 * Unlike bare `Wow-Call` vouched service callers (which strip `roles` and custom `attributes`), this resolver preserves
 * the principal's full `roles`, `app`, `space`, `tenant`, and custom `attributes`/`claims` while failing closed
 * (returning `null`) on missing, malformed, unsupported-version, blank-subject, or expired headers.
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
    fun parseHeader(header: String): Caller? = try {
        parseNode(WowJson.mapper.readTree(Base64.getUrlDecoder().decode(header)))
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: JacksonException) {
        null
    }

    private fun parseNode(node: JsonNode): Caller? {
        if (!node.isObject || !isSupportedVersion(node.get("v"))) return null
        val subject = node.get("sub")?.takeIf { it.isString }?.asString()?.takeIf { it.isNotBlank() }
            ?: return null
        val exp = node.get("auth")?.get("exp")
            ?.takeIf { it.isIntegralNumber && it.canConvertToLong() }
            ?.longValue()
            ?: return null
        if (exp <= clock.instant().epochSecond) return null

        val rawTenant = node.get("tenant")?.takeIf { it.isString }?.asString()?.takeIf { it.isNotBlank() }
        val tenantId = rawTenant?.takeUnless { it == CoSecIdentity.DEFAULT_TENANT } ?: options.defaultTenant
        val roles = readRoles(node.get("roles"))
        val scopeNode = node.get("scope")
        val app = scopeNode?.get("app")?.takeIf { it.isString }?.asString()?.trim()?.ifEmpty { null }
        val space = scopeNode?.get("space")?.takeIf { it.isString }?.asString()?.trim()?.ifEmpty { null }
        val tenantLevel = roles.any { it in options.tenantRoles }
        val crossScope = tenantId == Caller.PLATFORM_TENANT && roles.any { it in options.crossScopeRoles }

        val attributes = LinkedHashMap<String, List<String>>()
        if (roles.isNotEmpty()) {
            attributes[Caller.ROLES] = roles
        }
        readAttributes(node.get("attributes"), attributes)
        if (app != null) {
            attributes[Caller.APP] = listOf(app)
        }
        return Caller(
            tenantId = tenantId,
            scope = Scope(ownerId = subject.takeUnless { tenantLevel }, spaceId = space),
            subject = subject,
            crossScope = crossScope,
            attributes = attributes,
            service = false,
        )
    }

    private fun isSupportedVersion(version: JsonNode?): Boolean =
        version != null &&
            version.isIntegralNumber &&
            version.canConvertToInt() &&
            version.intValue() == SUPPORTED_VERSION

    private fun readRoles(node: JsonNode?): List<String> {
        if (node == null || !node.isArray) return emptyList()
        return buildList(node.size()) {
            for (item in node) {
                if (item.isString) {
                    item.asString().trim().takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
        }.distinct().sorted()
    }

    private fun readAttributes(node: JsonNode?, target: MutableMap<String, List<String>>) {
        if (node == null || !node.isObject) return
        node.properties().forEach { (key, value) ->
            if (key.isBlank() || key in RESERVED) return@forEach
            val parsed = parseAttributeValues(value)
            if (parsed.isNotEmpty()) {
                target[key] = parsed
            }
        }
    }

    private fun parseAttributeValues(value: JsonNode): List<String> = when {
        value.isArray -> parseAttributeArray(value)
        value.isString -> value.asString().split(',').map(String::trim).filter(String::isNotEmpty).distinct()
        value.isValueNode && !value.isNull -> listOf(value.asString().trim()).filter(String::isNotEmpty)
        else -> emptyList()
    }

    private fun parseAttributeArray(array: JsonNode): List<String> = buildList(array.size()) {
        for (item in array) {
            if (item.isValueNode && !item.isNull) {
                item.asString().trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
    }.distinct()

    private companion object {
        const val SUPPORTED_VERSION = 1
        val RESERVED = setOf(Caller.ROLES, Caller.APP)
    }
}
