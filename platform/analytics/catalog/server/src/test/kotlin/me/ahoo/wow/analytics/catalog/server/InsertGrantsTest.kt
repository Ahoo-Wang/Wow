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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.server.InsertGrants.Access
import me.ahoo.wow.analytics.catalog.server.InsertGrants.Grant
import me.ahoo.wow.analytics.catalog.server.InsertGrants.RoleGrant
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

class InsertGrantsTest {
    private fun grant(database: String?, table: String? = null, column: String? = null) =
        Grant("u", null, database, table, column)

    private fun revoke(database: String?, table: String? = null, column: String? = null) =
        grant(database, table, column).copy(revoked = true)

    private val rows = mapOf(
        "everything" to (listOf(grant(null)) to Access.YES),
        "the database" to (listOf(grant("db")) to Access.YES),
        "the table" to (listOf(grant("db", "wow_catalog")) to Access.YES),
        "a column of it" to (listOf(grant("db", "wow_catalog", "format")) to Access.YES),
        "another database" to (listOf(grant("other")) to Access.NO),
        "another table" to (listOf(grant("db", "orders")) to Access.NO),
        "a longer name" to (listOf(grant("db2"), grant("db", "wow_catalog_old")) to Access.NO),
        "a database it begins with" to (listOf(grant("d")) to Access.MAYBE),
        "a table it begins with" to (listOf(grant("db", "wow")) to Access.MAYBE),
        "a table it begins with, but not the table" to
            (listOf(grant("db", "wow"), revoke("db", "wow_catalog")) to Access.NO),
        "a table of another database it begins with" to (listOf(grant("other", "wow")) to Access.NO),
        "everything but the table" to (listOf(grant(null), revoke("db", "wow_catalog")) to Access.NO),
        "everything but the database" to (listOf(grant(null), revoke("db")) to Access.NO),
        "everything but the database, and the table" to
            (listOf(grant(null), revoke("db"), grant("db", "wow_catalog")) to Access.YES),
        "everything but what may be a wildcard over the table" to
            (listOf(grant(null), revoke("db", "wow")) to Access.MAYBE),
        "everything but what may be a wildcard over the database" to
            (listOf(grant(null), revoke("d")) to Access.MAYBE),
        "what may be a wildcard, but not the database" to (listOf(grant("d"), revoke("db")) to Access.NO),
        "the database, but not what may be a wildcard over it" to (listOf(grant("db"), revoke("d")) to Access.YES),
        "everything but a column" to (listOf(grant(null), revoke("db", "wow_catalog", "writer")) to Access.YES),
    )

    @TestFactory
    fun `a grant should give the table by the nearest that names it`() = rows.map { (name, row) ->
        dynamicTest(name) {
            val (grants, access) = row
            val accounts = InsertGrants(grants, emptyList()).accounts("db", "wow_catalog")
            accounts.assert().isEqualTo(if (access == Access.NO) emptyMap() else mapOf("u" to access))
        }
    }

    @Test
    fun `a role should give its grants to whoever holds it, through any number of roles`() {
        val grants = listOf(
            Grant(null, "writer", "db", "wow_catalog"),
            Grant(null, "idle", "db", null),
            Grant("revoked", null, null, null),
            Grant("revoked", null, "db", null, revoked = true),
        )
        val roles = listOf(
            RoleGrant("direct", null, "writer"),
            RoleGrant("nested", null, "team"),
            RoleGrant(null, "team", "writer"),
            RoleGrant(null, "writer", "team"),
            RoleGrant("revoked", null, "writer"),
            RoleGrant("reader", null, "readers"),
        )
        InsertGrants(grants, roles).accounts("db", "wow_catalog").assert()
            .isEqualTo(mapOf("direct" to Access.YES, "nested" to Access.YES, "revoked" to Access.YES))
    }
}
