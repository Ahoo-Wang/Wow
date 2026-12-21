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
import tools.jackson.databind.node.ObjectNode

/**
 * Client-side pre-send checks on serialized HTTP query payloads (#9832).
 *
 * The HTTP filter protocol accepts only JSON scalars for `eq` and `ne` (`FilterExpressionJson`); refusing container
 * values on the client side avoids sending requests the peer will reject with HTTP 400.
 */
internal object QueryFilterCheck {
    private const val FIELD_FILTER = "filter"
    private const val FIELD_ELEMENTS = "elements"
    private const val FIELD_METRICS = "metrics"
    private const val FIELD_OP = "op"
    private const val FIELD_VALUE = "value"
    private const val FIELD_PREDICATE = "predicate"
    private const val FIELD_OPERANDS = "operands"
    private val SCALAR_EQUALITY_OPS = setOf("eq", "ne")

    fun checkQueryPayload(body: ObjectNode): ObjectNode {
        checkFilterNode(body.get(FIELD_FILTER))
        val elements = body.get(FIELD_ELEMENTS)
        if (elements != null && elements.isArray) {
            elements.forEach { element -> checkFilterNode(element.get(FIELD_FILTER)) }
        }
        val metrics = body.get(FIELD_METRICS)
        if (metrics != null && metrics.isArray) {
            metrics.forEach { metric -> checkFilterNode(metric.get(FIELD_FILTER)) }
        }
        return body
    }

    private fun checkFilterNode(node: JsonNode?) {
        if (node == null || !node.isObject) return
        val op = node.get(FIELD_OP)?.takeIf { it.isString }?.asString()
        if (op in SCALAR_EQUALITY_OPS) {
            val value = node.get(FIELD_VALUE)
            require(value == null || (!value.isArray && !value.isObject)) {
                "Filter operator '$op' requires a JSON scalar value over HTTP; use 'in', 'contains', or " +
                    "'containsAll' for arrays."
            }
        }
        checkFilterNode(node.get(FIELD_PREDICATE))
        checkFilterNode(node.get(FIELD_FILTER))
        val operands = node.get(FIELD_OPERANDS)
        if (operands != null && operands.isArray) {
            operands.forEach(::checkFilterNode)
        }
    }
}
