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

package me.ahoo.wow.postgres

import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.json.WowJson

/**
 * The registry's `access_walk` column ([PostgresEventLogTables.REGISTRY]): a walk as one JSON object, so an operator
 * reads how far it is in place: `{"schema": …, "epoch": 1, "heads": {"0": 41, …}, "cursor": …, "walked": 12000,
 * "completed": false, "crossings": 0}`.
 */
internal object PostgresAccessWalks {
    private val json = WowJson.mapper

    fun headsTextOf(heads: Map<Int, Long>): String {
        val node = json.createObjectNode()
        heads.toSortedMap().forEach { (partition, head) -> node.put(partition.toString(), head) }
        return json.writeValueAsString(node)
    }

    fun textOf(walk: AccessWalk): String {
        val node = json.createObjectNode()
            .put(SCHEMA, walk.schema)
            .put(EPOCH, walk.epoch)
        val heads = node.putObject(HEADS)
        walk.heads.toSortedMap().forEach { (partition, head) -> heads.put(partition.toString(), head) }
        node.put(CURSOR, walk.cursor)
            .put(WALKED, walk.walked)
            .put(COMPLETED, walk.completed)
            .put(CROSSINGS, walk.crossings)
        return json.writeValueAsString(node)
    }

    fun walkOf(text: String): AccessWalk {
        val node = json.readTree(text)
        return AccessWalk(
            schema = node.get(SCHEMA).asString(),
            epoch = node.get(EPOCH)?.asInt() ?: 1,
            heads = node.get(HEADS).properties().associate { (partition, head) -> partition.toInt() to head.asLong() },
            cursor = node.get(CURSOR).takeUnless { it.isNull }?.asString(),
            walked = node.get(WALKED).asLong(),
            completed = node.get(COMPLETED).asBoolean(),
            crossings = node.get(CROSSINGS)?.asInt() ?: 0,
        )
    }

    /** Compare-and-set SQL when no walk is recorded yet: new walk, context, aggregate. */
    const val REPLACE_WHEN_ABSENT =
        "UPDATE ${PostgresEventLogTables.REGISTRY} SET access_walk = ?::jsonb " +
            "WHERE context = ? AND aggregate = ? AND access_walk IS NULL"

    /**
     * Field-level compare-and-set SQL on a recorded walk: compares every known field individually (with defaults for
     * pre-10.0 rows) so future post-GA JSONB fields do not break CAS.
     */
    const val REPLACE_RECORDED =
        "UPDATE ${PostgresEventLogTables.REGISTRY} SET access_walk = ?::jsonb " +
            "WHERE context = ? AND aggregate = ? AND access_walk IS NOT NULL " +
            "AND access_walk->>'schema' = ? " +
            "AND COALESCE((access_walk->>'epoch')::integer, 1) = ? " +
            "AND access_walk->'heads' = ?::jsonb " +
            "AND access_walk->>'cursor' IS NOT DISTINCT FROM ? " +
            "AND (access_walk->>'walked')::bigint = ? " +
            "AND (access_walk->>'completed')::boolean = ? " +
            "AND COALESCE((access_walk->>'crossings')::integer, 0) = ?"

    private const val SCHEMA = "schema"
    private const val EPOCH = "epoch"
    private const val HEADS = "heads"
    private const val CURSOR = "cursor"
    private const val WALKED = "walked"
    private const val COMPLETED = "completed"
    private const val CROSSINGS = "crossings"
}
