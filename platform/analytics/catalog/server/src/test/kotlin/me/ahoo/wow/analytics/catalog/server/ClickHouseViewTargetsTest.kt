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
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName
import org.junit.jupiter.api.Test

/** Which tables a view reads, from its definition, and what the links between definitions make of them. */
class ClickHouseViewTargetsTest {
    private fun tablesOf(select: String): List<String> {
        val targets = ClickHouseViewTargets.ofView("db", select)
        targets.problem.assert().describedAs(select).isNull()
        return targets.tables.map { "${it.database}.${it.table}" }
    }

    private fun problemOf(select: String): String =
        checkNotNull(ClickHouseViewTargets.ofView("db", select).problem) { "No problem of: $select" }

    private fun name(table: String) = WarehouseTableName("db", table)

    @Test
    fun `a view should read every table its FROM and JOIN clauses name`() {
        mapOf(
            "SELECT 1" to emptyList(),
            "SELECT * FROM a" to listOf("db.a"),
            "(SELECT id FROM other.a FINAL)" to listOf("other.a"),
            "SELECT * FROM `d``b`.`a.b` AS x" to listOf("d`b.a.b"),
            "SELECT * FROM \"db\".\"a\"" to listOf("db.a"),
            "SELECT * FROM a AS x, b AS y" to listOf("db.a", "db.b"),
            "SELECT * FROM a SAMPLE 1 / 10 OFFSET 1 / 2, b" to listOf("db.a", "db.b"),
            "SELECT * FROM a GLOBAL ANY LEFT JOIN b USING (id) INNER JOIN c ON (a.x = c.x) AND (a.y = c.y), d" to
                listOf("db.a", "db.b", "db.c", "db.d"),
            "SELECT * FROM a INNER JOIN b USING id, name WHERE 1" to listOf("db.a", "db.b"),
            "SELECT * FROM a LEFT ARRAY JOIN tags AS tag, marks AS mark INNER JOIN b ON 1" to listOf("db.a", "db.b"),
            "SELECT x FROM (SELECT x FROM a UNION ALL (SELECT x FROM b)) AS u" to listOf("db.a", "db.b"),
            "SELECT 1. FROM a" to listOf("db.a"),
            "SELECT x AS `in` FROM a" to listOf("db.a"),
            "SELECT x AS in FROM a" to listOf("db.a"),
            "SELECT (SELECT max(x) FROM a) AS m, [1, 2] AS l FROM b WHERE id IN (SELECT id FROM c)" to
                listOf("db.a", "db.b", "db.c"),
            "SELECT * EXCEPT (x) FROM a GROUP BY x, y WITH TOTALS HAVING z ORDER BY x, y LIMIT 1 BY x, y SETTINGS s = 1, t = 2" to
                listOf("db.a"),
            "SELECT 'FROM b', x /* FROM c */ FROM a -- , d\nWHERE x = ' JOIN e\\' FROM f'" to listOf("db.a"),
            "FROM a SELECT x" to listOf("db.a"),
        ).forEach { (select, tables) -> tablesOf(select).assert().describedAs(select).isEqualTo(tables) }
    }

    @Test
    fun `a word that could be a clause or a column should hide no table after it`() {
        tablesOf("SELECT * FROM a INNER JOIN b ON where = 1, secret").assert().contains("db.secret")
        tablesOf("SELECT * FROM a INNER JOIN b ON 1 = `limit` AND order, secret").assert().contains("db.secret")
        tablesOf("SELECT * FROM a AS settings, secret").assert().contains("db.secret")
        tablesOf("SELECT * FROM a INNER JOIN b ON a.x = using, secret").assert().contains("db.secret")
    }

    @Test
    fun `the names of a WITH should be no tables, but in the query that defines them`() {
        tablesOf("WITH t AS (SELECT * FROM a), u (x) AS (SELECT x FROM t) SELECT * FROM t INNER JOIN u ON 1")
            .assert().containsExactly("db.a")
        tablesOf("WITH t AS (SELECT * FROM t) SELECT * FROM t").assert().containsExactly("db.t")
        tablesOf("WITH RECURSIVE t AS (SELECT 1 UNION ALL SELECT * FROM t) SELECT * FROM t").assert().isEmpty()
        // One qualified is a table whatever the names are, and a value of a WITH names none.
        tablesOf("WITH t AS (SELECT 1) SELECT * FROM db.t").assert().containsExactly("db.t")
        tablesOf("WITH 1 AS one, (SELECT max(x) FROM a) AS m SELECT one, m FROM b").assert()
            .containsExactly("db.a", "db.b")
        tablesOf("SELECT 1 UNION ALL WITH t AS (SELECT 1) SELECT * FROM (SELECT * FROM t)").assert().isEmpty()
    }

    @Test
    fun `each query of a UNION should read the names of its own WITH alone`() {
        tablesOf("WITH t AS (SELECT * FROM a) SELECT * FROM t UNION ALL SELECT * FROM t").assert()
            .containsExactly("db.a", "db.t")
        tablesOf("WITH t AS (SELECT 1) SELECT * FROM t EXCEPT WITH u AS (SELECT 2) SELECT * FROM u, t").assert()
            .containsExactly("db.t")
        tablesOf("WITH t AS (SELECT 1) SELECT * FROM t INTERSECT DISTINCT WITH t AS (SELECT * FROM b) SELECT * FROM t")
            .assert().containsExactly("db.b")
        // The names of the query around a union are those of each of its queries.
        tablesOf(
            "WITH t AS (SELECT 1) SELECT * FROM (SELECT * FROM t UNION ALL SELECT * FROM t) AS u"
        ).assert().isEmpty()
        // The EXCEPT that leaves columns out begins no other query.
        tablesOf("WITH t AS (SELECT * FROM a) SELECT COLUMNS('x') EXCEPT (y) FROM t").assert().containsExactly("db.a")
    }

    @Test
    fun `the table an IN takes its set from should be read, however the set is written and wherever it stands`() {
        listOf(
            "id IN wow.orders",
            "id IN (wow.orders)",
            "id IN ((`wow`.`orders`))",
            "id IN (wow.orders AS o)",
            "id NOT IN wow.orders",
            "id NOT IN (wow.orders)",
            "id GLOBAL IN wow.orders",
            "id GLOBAL IN (wow.orders)",
            "id GLOBAL NOT IN (wow.orders)",
            "in(id, wow.orders)",
            "NOT in(id, wow.orders)",
            "`in`(id, (wow.orders))",
            "notIn(id, wow.orders)",
            "globalIn(id, wow.orders)",
            "globalNotIn(id, wow.orders)",
            "nullIn((id, f(1, 2), [3, 4]), wow.orders)",
            "notNullIn(id, wow.orders)",
            "globalNullIn(id, wow.orders)",
            "globalNotNullIn(id, wow.orders)",
            "(id > 1) AND (id IN (wow.orders))",
            "if(id IN (wow.orders), 1, 0) = 1",
            "arrayExists(x -> (x IN (wow.orders)), ids)",
            "[1, id IN wow.orders][1]",
            "id IN (SELECT id FROM b WHERE id IN (wow.orders))",
            "(id, 1) IN ((2, 3), (4, in(id, wow.orders)))",
        ).forEach { condition ->
            tablesOf("SELECT * FROM a WHERE $condition").assert().describedAs(condition).contains("db.a", "wow.orders")
            tablesOf("SELECT $condition AS flag FROM a").assert().describedAs(condition).contains("db.a", "wow.orders")
        }
        tablesOf("WITH id IN (wow.orders) AS flag SELECT flag FROM a").assert().containsExactly("wow.orders", "db.a")
        tablesOf("SELECT * FROM a INNER JOIN b ON a.id IN orders, c").assert()
            .containsExactly("db.a", "db.b", "db.orders", "db.c")
        tablesOf("SELECT * FROM a WHERE as IN (wow.orders)").assert().contains("wow.orders")
    }

    @Test
    fun `an IN over values, a query or a name of a WITH should read no table of its own`() {
        listOf(
            "id IN (1, 2, 3)",
            "id IN ('a')",
            "id IN (NULL)",
            "id IN tuple(1, 2)",
            "id IN (tuple(1, 2))",
            "id IN [1, 2]",
            "id IN ()",
            "id IN {ids:Array(String)}",
            "(id, x) IN ((1, 2), (3, 4))",
            "id IN (lower('a'), 'b')",
            "notIn(id, (1, 2))",
            "nullIn(id)",
            "globalIn(id, [1, 2])",
            "a.in = 1",
        ).forEach {
            tablesOf("SELECT * FROM a WHERE $it").assert().describedAs(it).containsExactly("db.a")
        }
        // The names of a list are values of the query, which the operator compares and no function takes for a table.
        listOf("id IN (one, two)", "id NOT IN (one, two)", "f(id) GLOBAL IN (one, two)", "`id` IN (one, two)").forEach {
            tablesOf(
                "WITH 1 AS one, 2 AS two SELECT * FROM a WHERE $it"
            ).assert().describedAs(it).containsExactly("db.a")
        }
        listOf("IN (t)", "IN t", "NOT IN (t)").forEach {
            tablesOf("WITH t AS (SELECT id FROM b) SELECT * FROM a WHERE id $it").assert().describedAs(it)
                .containsExactly("db.b", "db.a")
        }
        tablesOf("WITH t AS (SELECT 1) SELECT * FROM a WHERE nullIn(id, t)").assert().containsExactly("db.a")
        tablesOf("WITH t AS (SELECT 1) SELECT * FROM a WHERE id IN (db.t)").assert().containsExactly("db.a", "db.t")
        tablesOf("SELECT in FROM a").assert().containsExactly("db.a")
        // A set in parentheses that no table has the name of is none this can tell.
        listOf("id IN (a.b.c)", "id IN (union)", "in(id, a.b.c)").forEach {
            problemOf("SELECT * FROM a WHERE $it").assert().describedAs(it).contains("cannot tell")
        }
    }

    @Test
    fun `a function that looks rows up in a dictionary or a Join table should be a problem, wherever it stands`() {
        listOf(
            "dictGet" to "dictGet('wow.orders_dict', 'owner', id)",
            "dictGetOrDefault" to "dictGetOrDefault('wow.orders_dict', 'owner', id, '')",
            "DICTGETSTRING" to "DICTGETSTRING('wow.orders_dict', 'owner', id)",
            "dictGetHierarchy" to "dictGetHierarchy('wow.orders_dict', id)",
            "dictHas" to "dictHas('wow.orders_dict', id)",
            "dictIsIn" to "dictIsIn('wow.orders_dict', id, 1)",
            "joinGet" to "joinGet('wow.orders_j', 'owner', id)",
            "joinGetOrNull" to "joinGetOrNull(wow.orders_j, 'owner', id)",
            "joinGet" to "`joinGet`('wow.orders_j', 'owner', id)",
        ).forEach { (name, call) ->
            listOf(
                "SELECT $call AS x FROM a",
                "SELECT * FROM a WHERE (id = 1) AND ($call = 'x')",
                "SELECT if(id = 1, lower($call), '') AS x FROM a",
                "WITH $call AS x SELECT x FROM a",
                "SELECT * FROM (SELECT [$call] AS x FROM a) AS s",
                "SELECT * FROM a INNER JOIN b ON a.id = $call",
            ).forEach {
                problemOf(it).assert().describedAs(it)
                    .contains("reads external rows through [$name]").doesNotContain("wow.orders")
            }
        }
        tablesOf("SELECT dictGet, joinGet AS dictHas FROM a").assert().containsExactly("db.a")
    }

    @Test
    fun `the range of WITH FILL should be no table, whatever its bounds are`() {
        listOf(
            "FROM 1 TO 10 STEP 1",
            "FROM toDate('2026-01-01') TO toDate('2026-12-31')",
            "FROM low TO high",
            "FROM toDate('2026-01-01') TO toDate('2026-12-31') STEP toIntervalDay(1), x ASC WITH FILL FROM low",
            "TO 10",
        ).forEach {
            tablesOf("SELECT d FROM a ORDER BY d ASC WITH FILL $it").assert().describedAs(it).containsExactly("db.a")
        }
        tablesOf("SELECT * FROM (SELECT d FROM a ORDER BY d ASC WITH FILL FROM low TO high) AS s, b").assert()
            .containsExactly("db.a", "db.b")
        tablesOf("SELECT d FROM a ORDER BY d ASC WITH FILL FROM 1 TO 2 UNION ALL SELECT d FROM b").assert()
            .containsExactly("db.a", "db.b")
        // Only the two words together say so: a column of either name is followed by the tables.
        tablesOf("SELECT fill FROM a").assert().containsExactly("db.a")
        tablesOf("SELECT x AS fill FROM a").assert().containsExactly("db.a")
    }

    @Test
    fun `a quoted name should be read by the escapes ClickHouse writes, and one it does not write fail closed`() {
        mapOf(
            """`a\tb`""" to "a\tb",
            """`a\nb`""" to "a\nb",
            """`a\rb`""" to "a\rb",
            """`a\bb`""" to "a\bb",
            """`a\fb`""" to "a\u000Cb",
            """`a\0b`""" to "a\u0000b",
            """`a\\b`""" to "a\\b",
            """`a\`b`""" to "a`b",
            """`a\'b`""" to "a'b",
            """`a\"b`""" to "a\"b",
            """`a``b`""" to "a`b",
            "\"a\"\"b\"" to "a\"b",
            """`a'"b`""" to "a'\"b",
        ).forEach { (quoted, name) ->
            tablesOf("SELECT * FROM bi.$quoted").assert().describedAs(quoted).containsExactly("bi.$name")
        }
        listOf("""`\x41`""", """`\u0041`""", """`a\qb`""", """`a\""").forEach {
            problemOf("SELECT * FROM bi.$it").assert().describedAs(it).contains("cannot tell")
        }
        tablesOf("""SELECT 'it''s \'b\' \\' AS x FROM a""").assert().containsExactly("db.a")
        problemOf("""SELECT 'a\qb' AS x FROM a""").assert().contains("cannot tell")
    }

    @Test
    fun `a definition that does not say its tables should be a problem that does not quote it`() {
        problemOf("SELECT * FROM remote('secret-host', 'db', 't')").assert()
            .contains("table function [remote]").doesNotContain("secret-host")
        problemOf("SELECT * FROM a INNER JOIN lib.merge('db', '.*') AS m ON 1").assert().contains("[merge]")
        val nested = ClickHouseViewTargets.ofView("db", "SELECT * FROM view(SELECT * FROM a)")
        nested.problem.assert().contains("[view]")
        nested.tables.assert().containsExactly(name("a"))
        listOf(
            "SELECT * FROM {table:Identifier}",
            "SELECT * FROM a.b.c",
            "SELECT * FROM a.",
            "SELECT * FROM (a INNER JOIN b ON 1)",
            "SELECT * FROM a WHERE x = 'open",
            "SELECT * FROM a) , (b",
            "SELECT f(x FROM a",
            "SELECT [x) FROM a",
            "SELECT * FROM a /* open",
            "SELECT \$\$FROM a\$\$ FROM b",
            "SELECT * FROM WHERE",
            "SELECT " + "(".repeat(500) + "1" + ")".repeat(500) + " FROM a",
        ).forEach { problemOf(it).assert().describedAs(it).contains("cannot tell") }
        problemOf(" ").assert().contains("not shown")
    }

    @Test
    fun `a materialized view should be read from the table it writes to, or be over the tables it selects from`() {
        fun targetsOf(query: String, select: String = "SELECT id FROM wow.orders") =
            ClickHouseViewTargets.ofMaterializedView("db", query, select)
        listOf(
            "CREATE MATERIALIZED VIEW db.mv TO db.target (`id` String) AS SELECT id FROM db.a" to name("target"),
            "CREATE MATERIALIZED VIEW db.to REFRESH EVERY 1 HOUR APPEND TO target AS SELECT 1" to name("target"),
            "CREATE MATERIALIZED VIEW db.mv TO inner.t AS SELECT 1" to WarehouseTableName("inner", "t"),
        ).forEach { (query, target) ->
            targetsOf(query).assert().describedAs(query).isEqualTo(ViewTargets(setOf(target)))
        }
        listOf(
            "CREATE MATERIALIZED VIEW db.mv (`to` String) ENGINE = MergeTree ORDER BY id AS SELECT 1",
            "CREATE MATERIALIZED VIEW db.mv TO INNER UUID 'u' (`id` String) AS SELECT 1",
        ).forEach {
            targetsOf(it).assert().describedAs(it)
                .isEqualTo(ViewTargets(setOf(WarehouseTableName("wow", "orders"))))
            targetsOf(it, "SELECT 1").assert().describedAs(it).isEqualTo(ViewTargets(emptySet()))
            targetsOf(it, "").problem.assert().describedAs(it).contains("not shown")
        }
        listOf("", "CREATE MATERIALIZED VIEW db.mv TO 'x' AS SELECT 1").forEach {
            targetsOf(it).problem.assert().describedAs(it).isNotNull()
        }
    }

    /** A server that lists every table of `db` the definitions name but for `hidden`. */
    private fun linkedTables(): ClickHouseWarehouseSpreads {
        val definitions = listOf(
            WarehouseDefinition.ofView(name("over_mv"), "SELECT * FROM db.mv"),
            WarehouseDefinition.ofMaterializedView(
                name("mv"),
                "CREATE MATERIALIZED VIEW db.mv TO db.target AS SELECT id FROM far.t",
                "SELECT id FROM far.t",
            ),
            WarehouseDefinition.ofView(name("over_own"), "SELECT * FROM db.own"),
            WarehouseDefinition.ofMaterializedView(
                name("own"),
                "CREATE MATERIALIZED VIEW db.own ENGINE = MergeTree ORDER BY id AS SELECT id FROM db.target",
                "SELECT id FROM db.target",
            ),
            WarehouseDefinition.ofMaterializedView(
                name("own_far"),
                "CREATE MATERIALIZED VIEW db.own_far ENGINE = MergeTree ORDER BY id AS SELECT id FROM far.t",
                "SELECT id FROM far.t",
            ),
            WarehouseDefinition.ofView(name("remote"), "SELECT * FROM remote('h', 'db', 't')"),
            WarehouseDefinition.ofView(name("outside"), "SELECT * FROM far.t"),
            WarehouseDefinition.ofView(name("over_hidden"), "SELECT * FROM db.hidden"),
            WarehouseDefinition.ofView(name("loop"), "SELECT * FROM db.loop"),
            WarehouseDefinition.ofDistributed(name("odd"), null, mutableSetOf()),
            WarehouseDefinition.ofDistributed(name("near"), name("target"), mutableSetOf()),
            WarehouseDefinition.ofDistributed(name("whole"), WarehouseTableName("far", "part"), mutableSetOf()),
            WarehouseDefinition.ofDistributed(name("whole_hidden"), name("hidden"), mutableSetOf()),
            WarehouseDefinition(name("merged"), WarehouseDefinition.Kind.FORWARDING, emptySet(), "is a [Merge] table"),
        )
        val listed = definitions.map { it.table } + name("target")
        return ClickHouseWarehouseSpreads(definitions, listOf("db"), listed.toSet())
    }

    @Test
    fun `a view should have the rows of what a materialized view under it writes, or of what that one selects from`() {
        val spreads = linkedTables()
        spreads.sameRows(name("over_mv")).assert().containsExactly(name("target"), name("near"))
        spreads.sameRows(name("over_own")).assert().containsExactly(name("target"), name("near"))
        spreads.sameRows(name("target")).assert().containsExactly(name("near"))
        spreads.sameRows(name("loop")).assert().isEmpty()
        // The view's token follows the target's row; the materialized view itself is no source to look at again.
        spreads.changesFor("db", mapOf("db" to mapOf("target" to "t1"))).assert().isEqualTo(
            mapOf("target" to "t1", "over_mv" to "target=t1", "over_own" to "target=t1", "near" to "target=t1"),
        )
    }

    @Test
    fun `a view should say why its rows cannot be traced, whatever table on the way is the reason`() {
        val spreads = linkedTables()
        listOf("target", "over_mv", "over_own", "loop", "near").forEach {
            spreads.problemOf(setOf(name(it))).assert().describedAs(it).isNull()
        }
        // One the server does not list may be a view or a Wow table: the catalog cannot see, so it does not guess.
        spreads.problemOf(setOf(name("target"), name("hidden"))).assert()
            .isEqualTo("reads [db.hidden], which the catalog cannot see; grant SHOW TABLES on it")
        listOf("over_hidden", "whole_hidden").forEach {
            spreads.problemOf(setOf(name(it))).assert().describedAs(it).isEqualTo(
                "reads [db.$it], which reads [db.hidden], which the catalog cannot see; grant SHOW TABLES on it",
            )
        }
        // The wow_catalog of a database the catalog does not read is not asked, by whatever a view leads there.
        listOf("whole" to "[far.part]", "own_far" to "[far.t]").forEach { (table, target) ->
            spreads.problemOf(setOf(name(table))).assert().describedAs(table)
                .contains("reads [db.$table]", target, "does not read")
        }
        spreads.problemOf(setOf(name("remote"))).assert().contains("reads [db.remote]", "table function [remote]")
        spreads.problemOf(setOf(name("outside"))).assert().contains("reads [db.outside]", "[far.t]")
        spreads.problemOf(setOf(name("odd"))).assert().contains("reads [db.odd]", "Distributed")
        spreads.problemOf(setOf(name("merged"))).assert().contains("reads [db.merged]", "[Merge]")
        spreads.problemOf(setOf(WarehouseTableName("far", "t"))).assert().contains("[far.t]", "does not read")
    }
}
