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

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName

/** Reads what a `Distributed` table is over from its definition (`system.tables`' `engine_full`). */
internal object DistributedTable {
    /** A name as ClickHouse writes it: quoted by `'`, a backtick or `"` with `\\` escapes, or bare. */
    private const val NAME = """'(?:[^'\\]|\\.)*'|`(?:[^`\\]|\\.)*`|"(?:[^"\\]|\\.)*"|\w+"""
    private val DEFINITION =
        Regex("""^Distributed\(\s*(?:$NAME)\s*,\s*($NAME|currentDatabase\(\))\s*,\s*($NAME)\s*[,)]""")
    private const val CURRENT_DATABASE = "currentDatabase()"

    /**
     * The table a `Distributed` one of [database], defined as [engineFull], reads on each node; null when it says none.
     * An empty database is each node's default one, taken as [database].
     */
    fun localOf(database: String, engineFull: String): WarehouseTableName? {
        val (localDatabase, table) = DEFINITION.find(engineFull.trim())?.destructured ?: return null
        return WarehouseTableName(
            if (localDatabase == CURRENT_DATABASE) database else unquoted(localDatabase).ifEmpty { database },
            unquoted(table),
        )
    }

    private fun unquoted(name: String): String =
        if (name.first() in "'`\"") name.substring(1, name.length - 1).replace(Regex("""\\(.)"""), "$1") else name
}
