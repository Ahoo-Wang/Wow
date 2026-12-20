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

/**
 * Who may insert into a table of a ClickHouse server, as `system.grants` ([grants], those of `INSERT` and of `ALL`) and
 * `system.role_grants` ([roles]) say.
 */
internal class InsertGrants(private val grants: List<Grant>, private val roles: List<RoleGrant>) {
    /**
     * An `INSERT` grant of a [user] or a [role], or with [revoked] a part taken out of one: on [database] and [table],
     * null for every one, and on [column] when it names one. A grant on `d*` reads as one on `d`.
     */
    data class Grant(
        val user: String?,
        val role: String?,
        val database: String?,
        val table: String?,
        val column: String? = null,
        val revoked: Boolean = false,
    ) {
        /** Whether it names the table by a name that [database]'s [table] begins with, as a wildcard is listed. */
        fun beginsTable(database: String, table: String): Boolean =
            this.database == database && this.table != null && this.table != table && table.startsWith(this.table)

        /** Whether it names, for every table, a database that [database] begins with, as a wildcard is listed. */
        fun beginsDatabase(database: String): Boolean =
            this.table == null && this.database != null && this.database != database && database.startsWith(this.database)
    }

    /** The role [granted] to a [user] or to a [role]. */
    data class RoleGrant(val user: String?, val role: String?, val granted: String)

    /** Whether an account may insert: [MAYBE] when only a grant on a name that this one begins with says so. */
    enum class Access { NO, MAYBE, YES }

    /** The accounts that may insert into [database]'s [table], or [Access.MAYBE] may, by name. */
    fun accounts(database: String, table: String): Map<String, Access> {
        val users = (grants.mapNotNull { it.user } + roles.mapNotNull { it.user }).toSortedSet()
        return users.associateWith { user ->
            val held = roles.filter { it.user == user }.mapTo(linkedSetOf()) { it.granted }
            val next = ArrayDeque(held)
            while (next.isNotEmpty()) {
                val role = next.removeFirst()
                roles.filter { it.role == role && held.add(it.granted) }.forEach { next += it.granted }
            }
            val own = access(grants.filter { it.user == user }, database, table)
            held.fold(own) { most, role -> maxOf(most, access(grants.filter { it.role == role }, database, table)) }
        }.filterValues { it != Access.NO }
    }

    /**
     * What the grants [of] one user or one role give: the nearest to the table decides, the table's own name before a
     * wildcard over it, then the database's before a wildcard over it, then one on everything.
     */
    private fun access(of: List<Grant>, database: String, table: String): Access {
        // A column taken out of a grant leaves the others, and an insert may name those alone.
        val counted = of.filterNot { it.revoked && it.column != null }
        val levels = listOf<Pair<Boolean, (Grant) -> Boolean>>(
            true to { it.database == database && it.table == table },
            false to { it.beginsTable(database, table) },
            true to { it.database == database && it.table == null },
            false to { it.beginsDatabase(database) },
            true to { it.database == null },
        )
        var doubted = false
        levels.forEach { (exact, names) ->
            val level = counted.filter(names)
            val given = level.any { !it.revoked }
            when {
                level.isEmpty() -> Unit
                // Whether one listed by a shorter name is a wildcard is not known: it may give, or take away.
                !exact -> if (given) return Access.MAYBE else doubted = true
                given -> return if (doubted) Access.MAYBE else Access.YES
                else -> return Access.NO
            }
        }
        return Access.NO
    }
}
