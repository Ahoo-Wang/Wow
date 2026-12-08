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

package me.ahoo.wow.elasticsearch

import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.spi.json.query.OperatorFields
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory

/**
 * An operator as the Elasticsearch snapshot and events indices store it: the object
 * `{id, tenant_id, acted_elsewhere}`, stored in `snake_case` and mapped back to `{id, tenantId, actedElsewhere}` when
 * query records are read.
 */
internal object ElasticsearchOperators {
    const val ID = "id"
    const val TENANT_ID = "tenant_id"
    const val ACTED_ELSEWHERE = "acted_elsewhere"

    /** The stored name of each field of an operator, by its query-record name. */
    val PHYSICAL: Map<String, String> = linkedMapOf(
        OperatorFields.ID to ID,
        OperatorFields.TENANT_ID to TENANT_ID,
        OperatorFields.ACTED_ELSEWHERE to ACTED_ELSEWHERE,
    )

    /** The query-record name of each stored field of an operator. */
    val LOGICAL: Map<String, String> = PHYSICAL.entries.associate { (logical, physical) -> physical to logical }

    private val nodes: JsonNodeFactory = JsonNodeFactory.instance

    /** [operator] as its stored JSON object; JSON null for none. */
    fun document(operator: Operator?): JsonNode = if (operator == null) {
        nodes.nullNode()
    } else {
        nodes.objectNode()
            .put(ID, operator.id)
            .put(TENANT_ID, operator.tenantId)
            .put(ACTED_ELSEWHERE, operator.actedElsewhere)
    }

    /** The operator [node] holds; null for none. */
    fun of(node: JsonNode): Operator? = if (node.isObject) {
        Operator(
            node.path(ID).stringValue(),
            node.path(TENANT_ID).stringValue(),
            node.path(ACTED_ELSEWHERE).booleanValue(),
        )
    } else {
        null
    }

    /**
     * The query record's operator object (`{id, tenantId, actedElsewhere}`) of [node], keeping only the fields present
     * so a source filter over one sub-field reads cleanly; JSON null for null or a non-object.
     */
    fun record(node: JsonNode): JsonNode {
        if (!node.isObject) return nodes.nullNode()
        return nodes.objectNode().apply {
            PHYSICAL.forEach { (logical, physical) ->
                node.get(physical)?.let { set(logical, it) }
            }
        }
    }
}

/**
 * [path] with its first segment renamed as [names] says, when it names one, and its second segment renamed as
 * [operatorFields] says when its root is one of [operators].
 */
internal fun renamePath(
    path: QueryPathTemplate,
    names: Map<String, String>,
    operators: Set<String>,
    operatorFields: Map<String, String>,
): QueryPathTemplate {
    val root = path.segments.firstOrNull() as? QueryPathSegment.Property ?: return path
    val renamedRoot = names[root.name] ?: root.name
    val second = path.segments.getOrNull(1) as? QueryPathSegment.Property
    val renamedSecond = if (root.name in operators && second != null) operatorFields[second.name] else null
    if (renamedRoot == root.name && (renamedSecond == null || renamedSecond == second?.name)) return path
    return QueryPathTemplate(
        buildList(path.segments.size) {
            add(QueryPathSegment.Property(renamedRoot))
            if (renamedSecond != null) {
                add(QueryPathSegment.Property(renamedSecond))
                addAll(path.segments.drop(2))
            } else {
                addAll(path.segments.drop(1))
            }
        },
    )
}
