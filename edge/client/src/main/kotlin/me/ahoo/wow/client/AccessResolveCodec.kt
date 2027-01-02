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

package me.ahoo.wow.client

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.access.AccessPredicateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.HexFormat

private const val ACCESS_RESOLVE_HTTP_OK = 200

/**
 * The question [batch] asks: beside its requests, who the identity headers are to say [caller] is, in the tenant it
 * came from, [originTenantId], and the target it reads in. The space is stated, a missing one as null, wherever
 * the caller keeps its own scope, since the predicate then compares it; a target that names a scope replaces it
 * (explicit null `ownerId` and `spaceId` for [Scope.NONE]).
 */
internal fun encodeAccessResolveQuestion(
    caller: Caller,
    batch: List<AccessResolveRequest>,
    targetScope: TargetScope?,
    originTenantId: String,
): ObjectNode = WowJson.mapper.createObjectNode().apply {
    val array = putArray("requests")
    batch.forEach { req ->
        array.addObject()
            .put("aggregate", req.aggregate.toString())
            .put("queryType", req.queryType)
    }
    putObject("caller").apply {
        put("subject", caller.subject)
        put("tenantId", originTenantId)
        if (targetScope?.scope == null) put("spaceId", caller.scope.spaceId)
    }
    if (targetScope != null) {
        putObject("target").apply {
            targetScope.tenantId?.let { put("tenantId", it) }
            val scope = targetScope.scope
            if (scope == Scope.NONE) {
                putNull("ownerId")
                putNull("spaceId")
            } else if (scope != null) {
                scope.ownerId?.let { put("ownerId", it) }
                scope.spaceId?.let { put("spaceId", it) }
            }
        }
    }
}

@Suppress("ThrowsCount") // Each fail-closed response validation refusal raises AccessResolveException.
internal fun parseAccessResolveResults(body: ByteArray, from: String): Map<AggregateType, AccessResolveResult> {
    val root = try {
        ClientJson.mapper.readTree(body)
    } catch (ex: JacksonException) {
        throw AccessResolveException(
            status = ACCESS_RESOLVE_HTTP_OK,
            code = FrameworkCodes.PEER_UNAVAILABLE,
            message = "Invalid JSON response from $from: ${ex.javaClass.name}",
            cause = ex,
            peerDecided = false,
        )
    }
    val array = root.get("results")?.takeIf { it.isArray }
        ?: throw AccessResolveException(
            status = ACCESS_RESOLVE_HTTP_OK,
            code = FrameworkCodes.PEER_UNAVAILABLE,
            message = "Response from $from is missing 'results' array.",
            peerDecided = false,
        )
    val out = LinkedHashMap<AggregateType, AccessResolveResult>(array.size())
    for (node in array) {
        val item = try {
            val aggText = node.get("aggregate")?.takeIf { it.isString }?.asString()
                ?: throw IllegalArgumentException("Missing 'aggregate'.")
            val dot = aggText.indexOf('.')
            require(dot > 0 && dot == aggText.lastIndexOf('.') && dot < aggText.length - 1) {
                "Invalid aggregate '$aggText'."
            }
            val aggregate = AggregateType(aggText.substring(0, dot), aggText.substring(dot + 1))
            val authorized = node.get("authorized")?.takeIf { it.isBoolean }?.booleanValue()
                ?: throw IllegalArgumentException("Missing boolean 'authorized'.")
            val denyCode = node.get("denyCode")?.takeIf { it.isString }?.asString()
            val predicateNode = node.get("predicate")?.takeIf { !it.isNull && !it.isMissingNode }
            val predicate = predicateNode?.let(AccessPredicateJson::fromJsonNode)
            val ttlSeconds = node.get("ttlSeconds")
                ?.takeIf { it.isIntegralNumber && it.canConvertToInt() }?.intValue()
                ?: throw IllegalArgumentException("Missing integer 'ttlSeconds'.")
            AccessResolveResult(aggregate, authorized, denyCode, predicate, ttlSeconds)
        } catch (ex: IllegalArgumentException) {
            throw AccessResolveException(
                status = ACCESS_RESOLVE_HTTP_OK,
                code = FrameworkCodes.PEER_UNAVAILABLE,
                message = "Invalid AccessResolveResult from $from (${ex.javaClass.name}): " +
                    "the answer lacks a field or names a value this node does not know; " +
                    "the peer may be newer than this node.",
                cause = ex,
                peerDecided = false,
            )
        }
        out[item.aggregate] = item
    }
    return out
}

internal fun computeCallerDigest(caller: Caller): String {
    val buffer = ByteArrayOutputStream()
    val out = DataOutputStream(buffer)
    out.writeFramed(caller.tenantId)
    out.writeFramed(caller.scope.ownerId)
    out.writeFramed(caller.scope.spaceId)
    out.writeFramed(caller.subject)
    out.writeBoolean(caller.crossScope)
    out.writeBoolean(caller.service)
    out.writeBoolean(caller.tenantLevel)
    val roles = caller.roles
    if (roles == null) {
        out.writeInt(-1)
    } else {
        out.writeInt(roles.size)
        for (role in roles) {
            out.writeFramed(role)
        }
    }
    val entries = caller.attributes.entries.sortedBy { it.key }
    out.writeInt(entries.size)
    for ((key, values) in entries) {
        out.writeFramed(key)
        out.writeInt(values.size)
        for (value in values) {
            out.writeFramed(value)
        }
    }
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(buffer.toByteArray()))
}

private fun DataOutputStream.writeFramed(value: String?) {
    if (value == null) {
        writeInt(-1)
    } else {
        writeInt(value.length)
        writeChars(value)
    }
}
