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

package me.ahoo.wow.postgres.snapshot

import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.OperatorFields
import tools.jackson.core.io.JsonStringEncoder
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory

/**
 * An operator as the PostgreSQL snapshot tables store it: the `jsonb` object `{id, tenant_id, acted_elsewhere}`,
 * stored in `snake_case` and mapped back to `{id, tenantId, actedElsewhere}` when query records are read.
 */
internal object PostgresOperators {
    const val ID = "id"
    const val TENANT_ID = "tenant_id"
    const val ACTED_ELSEWHERE = "acted_elsewhere"

    /** The stored name of each field of an operator, by its query-record name. */
    val PHYSICAL: Map<String, String> = linkedMapOf(
        OperatorFields.ID to ID,
        OperatorFields.TENANT_ID to TENANT_ID,
        OperatorFields.ACTED_ELSEWHERE to ACTED_ELSEWHERE,
    )

    private val nodes: JsonNodeFactory = JsonNodeFactory.instance

    /** [operator] as its stored JSON object text, written directly without building an intermediate `ObjectNode`. */
    fun encode(operator: Operator): String {
        val encoder = JsonStringEncoder.getInstance()
        val out = StringBuilder(48 + operator.id.length + operator.tenantId.length)
        out.append("""{"id":"""")
        encoder.quoteAsString(operator.id, out)
        out.append("""","tenant_id":"""")
        encoder.quoteAsString(operator.tenantId, out)
        out.append("""","acted_elsewhere":""")
        out.append(operator.actedElsewhere)
        out.append('}')
        return out.toString()
    }

    /** The operator [text] holds. */
    fun decode(text: String): Operator {
        val node = WowJson.mapper.readTree(text)
        return Operator(
            node.path(ID).stringValue(),
            node.path(TENANT_ID).stringValue(),
            node.path(ACTED_ELSEWHERE).booleanValue(),
        )
    }

    /** The query record's operator object (`{id, tenantId, actedElsewhere}`) of [text]; JSON null for null. */
    fun record(text: String?): JsonNode {
        if (text == null) return nodes.nullNode()
        val node = WowJson.mapper.readTree(text)
        if (!node.isObject) return nodes.nullNode()
        return nodes.objectNode().apply {
            PHYSICAL.forEach { (logical, physical) ->
                node.get(physical)?.let { set(logical, it) }
            }
        }
    }
}
