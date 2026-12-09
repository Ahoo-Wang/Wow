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

package me.ahoo.wow.mongo

import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.spi.json.query.OperatorFields
import org.bson.BsonBoolean
import org.bson.BsonDocument
import org.bson.BsonNull
import org.bson.BsonString
import org.bson.BsonValue
import org.bson.Document
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory

/**
 * An operator as the MongoDB stores keep it: the sub-document `{id, tenant_id, acted_elsewhere}`, stored in
 * `snake_case` and mapped back to `{id, tenantId, actedElsewhere}` when query records are read. The log, the snapshots
 * and the timers write it alike.
 */
internal object MongoOperators {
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

    /** [operator] as its sub-document; null for none. */
    fun document(operator: Operator?): Document? = operator?.let {
        Document(ID, it.id).append(TENANT_ID, it.tenantId).append(ACTED_ELSEWHERE, it.actedElsewhere)
    }

    /** [operator] as its BSON sub-document; BSON null for none. */
    fun bson(operator: Operator?): BsonValue = operator?.let {
        BsonDocument(ID, BsonString(it.id))
            .append(TENANT_ID, BsonString(it.tenantId))
            .append(ACTED_ELSEWHERE, BsonBoolean.valueOf(it.actedElsewhere))
    } ?: BsonNull.VALUE

    /** The operator [document] holds; null for none. */
    fun of(document: Document?): Operator? = document?.let {
        Operator(it.getString(ID), it.getString(TENANT_ID), it.getBoolean(ACTED_ELSEWHERE, false))
    }

    /**
     * The query record's operator object (`{id, tenantId, actedElsewhere}`) of [document], keeping only the fields
     * present so a native projection over one sub-field reads cleanly; JSON null for null.
     */
    fun record(document: Document?): JsonNode {
        if (document == null) return nodes.nullNode()
        return nodes.objectNode().apply {
            PHYSICAL.forEach { (logical, physical) ->
                if (document.containsKey(physical)) set(logical, ExactBson.node(document[physical]))
            }
        }
    }
}
