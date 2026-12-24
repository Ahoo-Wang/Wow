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

package me.ahoo.wow.clickhouse.sink

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.clickhouse.DistributedFinal

/**
 * How a table of the Sink keeps its rows, as `system.tables` reads it: its [engine], the column a row of the same key
 * is replaced by the latest of ([version], null when the last inserted wins), its [sortingKey] (the `ORDER BY`, which
 * is also the key rows are replaced by), its [partitionKey] (empty when it has none) and its [ttl] (null when its rows
 * are kept for good).
 *
 * The Sink depends on each but the TTL: another engine, version or key keeps another row of a commit or an event, and
 * a read with `FINAL` then counts otherwise. A replicated engine is the same one: `Replicated…` on a cluster, or
 * `Shared…` on ClickHouse Cloud, which makes every `MergeTree` a shared one, with its replication's parameters first.
 * The TTL is the history's (`history.ttl`), which `ddl: auto` changes in place ([ClickHouseSinkSchema.ttlStatement]).
 *
 * On a cluster the Sink's name is a `Distributed` table in front of a replicated local one on each shard: its engine
 * is then the local [table]'s, read on the node the Sink reaches, [cluster] is the cluster the `Distributed` table
 * names, on which a statement changing it runs (`ON CLUSTER`), and [shardingKey] is the `Distributed` sharding key
 * expression, which must reference columns of the local [sortingKey] only so `FINAL` merges rows within one shard.
 */
@InternalWowApi
data class ClickHouseEngine(
    val engine: String,
    val version: String?,
    val sortingKey: String,
    val partitionKey: String,
    val ttl: String?,
    val table: String? = null,
    val cluster: String? = null,
    val shardingKey: String? = null,
) {
    /** Why [actual] keeps its rows otherwise than this, its TTL aside; null when it does not. */
    fun mismatch(actual: ClickHouseEngine): String? {
        if (actual.engine == DistributedFinal.DISTRIBUTED && actual.table == null) {
            return "is a Distributed table whose local table cannot be inspected to verify FINAL sharding alignment"
        }
        val differences = buildList {
            if (actual.engine != engine || actual.version != version) {
                add("is a ${actual.described()}, where the Sink makes a ${described()}")
            }
            if (actual.sortingKey != sortingKey) {
                add("is ordered by (${actual.sortingKey}), where the Sink orders it by ($sortingKey)")
            }
            if (actual.partitionKey != partitionKey) {
                add(
                    "is partitioned ${partitioned(actual.partitionKey)}, where the Sink partitions it " +
                        partitioned(partitionKey),
                )
            }
            if (actual.table != null) {
                DistributedFinal.shardingKeyProblem(actual.shardingKey, actual.sortingKey)?.let { add(it) }
            }
        }
        return differences.takeIf { it.isNotEmpty() }?.joinToString(" and ")
    }

    /** Whether [actual] keeps its rows for another time than this. */
    fun ttlDiffers(actual: ClickHouseEngine): Boolean = normalized(actual.ttl) != normalized(ttl)

    private fun described(): String = if (version == null) engine else "$engine($version)"

    private fun partitioned(key: String): String = if (key.isEmpty()) "by nothing" else "by $key"

    @InternalWowApi
    companion object {
        /** The prefixes ClickHouse gives a replicated member of the `MergeTree` family. */
        private val REPLICATED = listOf("Replicated", "Shared")

        /** The arguments a replicated engine takes before the engine's own: the path in Keeper and the replica. */
        private const val REPLICATION_ARGUMENTS = 2

        private val WHITESPACE = Regex("\\s+")

        /**
         * The engine of a table as `system.tables` reads it: its [engine] name, its [engineFull] definition (the
         * engine's arguments and its clauses, the TTL among them), its [sortingKey] and its [partitionKey].
         */
        fun of(engine: String, engineFull: String, sortingKey: String, partitionKey: String): ClickHouseEngine {
            val replication = REPLICATED.firstOrNull { engine.startsWith(it) && engine.length > it.length }
            val arguments = arguments(engine, engineFull)
                .let { if (replication == null) it else it.drop(REPLICATION_ARGUMENTS) }
            return ClickHouseEngine(
                engine = replication?.let { engine.removePrefix(it) } ?: engine,
                version = arguments.firstOrNull(),
                sortingKey = sortingKey,
                partitionKey = partitionKey,
                ttl = ttlOf(engineFull),
            )
        }

        /** The arguments [engineFull] gives the engine [engine], split at its top-level commas. */
        internal fun arguments(engine: String, engineFull: String): List<String> {
            if (!engineFull.startsWith("$engine(")) return emptyList()
            var depth = 0
            val arguments = mutableListOf<String>()
            val argument = StringBuilder()
            for (char in engineFull.substring(engine.length + 1)) {
                when {
                    char == ')' && depth == 0 -> break
                    char == ',' && depth == 0 -> {
                        arguments += argument.toString().trim()
                        argument.clear()
                        continue
                    }
                    char == '(' -> depth++
                    char == ')' -> depth--
                }
                argument.append(char)
            }
            arguments += argument.toString().trim()
            return arguments.filter { it.isNotEmpty() }
        }

        /** The `TTL` clause of [engineFull], without its keyword; null when it has none. */
        private fun ttlOf(engineFull: String): String? {
            val start = engineFull.indexOf(" TTL ").takeIf { it >= 0 } ?: return null
            val rest = engineFull.substring(start + " TTL ".length)
            return rest.substringBefore(" SETTINGS ").trim()
        }

        private fun normalized(ttl: String?): String? = ttl?.replace(WHITESPACE, " ")?.trim()
    }
}
