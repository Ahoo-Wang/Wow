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

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/**
 * Reads the answers of [what] was asked, each member by its name and JSON kind: a member that is missing or of another
 * kind is refused, naming the member and never a value of the answer.
 */
internal class QueryEnvelopes(private val what: String) {
    /**
     * The response [node] of a [kind] query as an [ObjectNode], naming only the query path, expected field (if
     * any) and received JSON kind — never any response value — when the payload is another JSON kind.
     */
    fun envelopeObject(node: JsonNode, kind: String, expectedArrayField: String? = null): ObjectNode =
        node as? ObjectNode ?: throw IllegalStateException(
            if (expectedArrayField == null) {
                "$what ($kind) expected a JSON object, got ${nodeKind(node)}."
            } else {
                "$what ($kind) expected a JSON object with array field '$expectedArrayField', got ${nodeKind(node)}."
            },
        )

    /** One row [node] of a [kind] query as an [ObjectNode], naming only the received JSON kind on mismatch. */
    fun rowObject(node: JsonNode, kind: String): ObjectNode =
        node as? ObjectNode ?: throw IllegalStateException(
            "$what ($kind) expected a JSON object row, got ${nodeKind(node)}.",
        )

    /** The required array [field] of a [kind] query's response [node], validated without echoing payload values. */
    fun envelopeArray(node: JsonNode, field: String, kind: String): ArrayNode =
        arrayField(envelopeObject(node, kind, field), field, kind)

    fun arrayField(envelope: ObjectNode, field: String, kind: String): ArrayNode {
        val value = requiredField(envelope, field, "array", kind)
        return value as? ArrayNode ?: throw IllegalStateException(
            "$what ($kind) expected array field '$field', got ${nodeKind(value)}.",
        )
    }

    fun requiredField(envelope: ObjectNode, field: String, expected: String, kind: String): JsonNode =
        envelope.get(field) ?: throw IllegalStateException(
            "$what ($kind) expected $expected field '$field', but it is missing.",
        )

    fun optionalLong(envelope: ObjectNode, field: String, kind: String): Long? {
        val value = envelope.get(field) ?: return null
        if (value.isNull) return null
        return requireLong(value, field, kind)
    }

    fun requireLong(value: JsonNode, field: String, kind: String): Long {
        if (!value.isIntegralNumber || !value.canConvertToLong()) {
            throw IllegalStateException(
                "$what ($kind) expected integer field '$field', got ${nodeKind(value)}.",
            )
        }
        return value.asLong()
    }

    fun optionalBoolean(envelope: ObjectNode, field: String, kind: String): Boolean? {
        val value = envelope.get(field) ?: return null
        if (value.isNull) return null
        return requireBoolean(value, field, kind)
    }

    fun requireBoolean(value: JsonNode, field: String, kind: String): Boolean {
        if (!value.isBoolean) {
            throw IllegalStateException(
                "$what ($kind) expected boolean field '$field', got ${nodeKind(value)}.",
            )
        }
        return value.asBoolean()
    }

    fun optionalString(envelope: ObjectNode, field: String, kind: String): String? {
        val value = envelope.get(field) ?: return null
        if (value.isNull) return null
        if (!value.isString) {
            throw IllegalStateException(
                "$what ($kind) expected string field '$field', got ${nodeKind(value)}.",
            )
        }
        return value.asString()
    }

    companion object {
        fun nodeKind(node: JsonNode): String = node.nodeType.name.lowercase()
    }
}
