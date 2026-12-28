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

import me.ahoo.wow.clickhouse.ClickHouseColumn

/**
 * Adds the stored columns Wow added within the format ([ClickHouseColumn.added]) that a table lacks, each with its
 * default; only to a table that is the Sink's, of its format and no other mismatch ([ClickHouseObject.mismatch]).
 * Any other is left as it is, and validation refuses it.
 */
internal suspend fun addStoredColumns(
    schema: ClickHouseSinkSchema,
    statements: ClickHouseStatements,
    snapshot: TableMetadataSnapshot,
) {
    schema.expected.filter { it.columns != null }.forEach { expected ->
        if (!ClickHouseSinkSchema.hasFormat(snapshot.comment(expected.name))) {
            return@forEach
        }
        val actual = snapshot.columns(expected.name)
        if (expected.mismatch(actual) == null) {
            schema.addStoredColumns(expected.name, expected.lacking(actual)).forEach { statements.execute(it) }
        }
    }
}

/**
 * Adds the computed columns `_state` lacks (a property, or an access attribute, declared since it was created),
 * before the flat view selects them; only to a `_state` that is the Sink's, of its format, its stored columns and
 * no computed column of another definition. Any other is left as it is, and validation refuses it.
 */
internal suspend fun addComputedColumns(
    schema: ClickHouseSinkSchema,
    statements: ClickHouseStatements,
    snapshot: TableMetadataSnapshot,
) {
    val expected = schema.expected.first { it.name == schema.state }
    if (!ClickHouseSinkSchema.hasFormat(snapshot.comment(schema.state))) {
        return
    }
    val actual = snapshot.columns(schema.state)
    if (expected.mismatch(actual) == null) {
        schema.addColumns(expected.missing(actual)).forEach { statements.execute(it) }
    }
}

/**
 * Gives each history table the TTL `history.ttl` says, when it keeps its rows for another time
 * ([ClickHouseSinkSchema.ttlStatement]); only to a table that is the Sink's, of its format, its columns and its
 * engine. Any other is left as it is, and validation refuses it.
 */
internal suspend fun applyHistoryTtl(
    schema: ClickHouseSinkSchema,
    validator: ClickHouseSinkValidator,
    statements: ClickHouseStatements,
    snapshot: TableMetadataSnapshot,
) {
    schema.expected.filter { it.engine != null }.forEach { expected ->
        val ttl = validator.ttlStatementOf(expected, snapshot) ?: return@forEach
        if (validator.foreignProblemOf(expected, snapshot) == null) {
            statements.execute(ttl)
        }
    }
}
