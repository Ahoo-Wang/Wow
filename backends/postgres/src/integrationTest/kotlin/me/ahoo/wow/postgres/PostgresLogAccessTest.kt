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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.log.AppendOutcome
import org.junit.jupiter.api.Test

/** The access attributes of the log: what a stamp of no stream and a page of no aggregate do. */
class PostgresLogAccessTest : PostgresLogFixtures() {
    @Test
    fun `a stamp of an empty range writes nothing and makes no table, and a page of no aggregates is refused`(): Unit =
        runBlocking {
            val context = PostgresFixture.newContext()
            val log = PostgresFixture.log(1, context)
            val type = AggregateType(context, "order")
            val ref = type.ref("tenant", "a")
            log.accessWalks.stamp(AccessStamp(ref, mapOf("owner" to "x"), asOf = 1, epoch = 1, from = 2, until = 2))
                .assert().isZero()
            log.accessWalks.stamp(AccessStamp(ref, mapOf("owner" to "x"), asOf = 1, epoch = 1, from = 3, until = 2))
                .assert().isZero()
            log.accessWalks.holds(type).assert().isFalse()
            assertThrownBy<IllegalArgumentException> { runBlocking { log.accessWalks.aggregates(type, null, 0) } }
                .hasMessage("A page holds at least one aggregate.")
        }

    @Test
    fun `the access walk of a type without history creates no table, and its first append creates it`(): Unit =
        runBlocking {
            val context = PostgresFixture.newContext()
            val log = PostgresFixture.log(1, context)
            val order = AggregateType(context, "order")
            val snapshot = AggregateType(context, "snapshot")
            log.append(stream("o-1", 1, aggregate = order))
            // What a walk's run reads and writes of a type, all of it, before the type's first stream.
            val walk = AccessWalk.first("", mapOf(0 to (log.head(0) ?: 0L)))
            log.accessWalks.holds(snapshot).assert().isFalse()
            log.accessWalks.walk(snapshot).assert().isNull()
            log.accessWalks.replace(snapshot, before = null, after = walk).assert().isFalse()
            log.accessWalks.replace(snapshot, before = walk, after = walk.copy(completed = true)).assert().isFalse()
            log.accessWalks.aggregates(snapshot, null, limit = 10).refs.assert().isEmpty()
            exists(table(context, "snapshot")).assert().isFalse()
            // The tail reads across the registered tables: the type's is not among them.
            registered(context).assert().containsExactly("order")

            log.append(stream("s-1", 1, aggregate = snapshot))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            exists(table(context, "snapshot")).assert().isTrue()
            registered(context).assert().containsExactly("order", "snapshot")
            // Another node finds it through the registry, and claims its walk beside it.
            val other = PostgresFixture.log(1, context)
            other.accessWalks.holds(snapshot).assert().isTrue()
            other.accessWalks.replace(snapshot, before = null, after = walk).assert().isTrue()
            log.accessWalks.walk(snapshot).assert().isEqualTo(walk)
            log.accessWalks.aggregates(
                snapshot,
                null,
                limit = 10
            ).refs.assert().containsExactly(snapshot.ref("tenant", "s-1"))
        }

    @Test
    fun `stamps compare (asOf, epoch) lexicographically in single and batch writes`(): Unit = runBlocking {
        val context = PostgresFixture.newContext("lex-stamp")
        val log = PostgresFixture.log(1, context)
        val type = AggregateType(context, "order")
        val a = type.ref("tenant", "a")
        val b = type.ref("tenant", "b")
        for (version in 1..4) {
            log.append(stream("a", version, aggregate = type))
            log.append(stream("b", version, aggregate = type))
        }
        val east = linkedMapOf<String, Any?>("owner" to "u", "space" to null, "region" to "east")
        val west = linkedMapOf<String, Any?>("owner" to "u", "space" to null, "region" to "west")

        // Stamp (3, 2), then a higher version with lower epoch (4, 1) must replace it.
        log.accessWalks.stamp(AccessStamp(a, east, asOf = 3, epoch = 2, from = 1, until = 4)).assert().isEqualTo(3)
        log.accessWalks.stamp(AccessStamp(a, west, asOf = 4, epoch = 1, from = 1, until = 5)).assert().isEqualTo(4)
        log.accessWalks.stamp(AccessStamp(a, east, asOf = 4, epoch = 0, from = 1, until = 5)).assert().isEqualTo(0)

        log.accessWalks.stampAll(
            listOf(AccessStamp(b, east, asOf = 3, epoch = 2, from = 1, until = 4))
        ).assert().isEqualTo(3)
        log.accessWalks.stampAll(
            listOf(AccessStamp(b, west, asOf = 4, epoch = 1, from = 1, until = 5))
        ).assert().isEqualTo(4)
        log.accessWalks.stampAll(
            listOf(AccessStamp(b, east, asOf = 4, epoch = 0, from = 1, until = 5))
        ).assert().isEqualTo(0)
        // Equal attributes at a higher epoch still advance access_as_of_epoch.
        log.accessWalks.stampAll(
            listOf(AccessStamp(b, west, asOf = 4, epoch = 3, from = 1, until = 5))
        ).assert().isEqualTo(4)

        val storedA = mutableListOf<me.ahoo.wow.spi.log.EventStreamRecord>()
        log.read(a).collect { storedA += it }
        storedA.forEach {
            it.access.assert().isEqualTo(west)
            it.accessVersion.assert().isEqualTo(4)
            it.accessEpoch.assert().isEqualTo(1)
        }
        val storedB = mutableListOf<me.ahoo.wow.spi.log.EventStreamRecord>()
        log.read(b).collect { storedB += it }
        storedB.forEach {
            it.access.assert().isEqualTo(west)
            it.accessVersion.assert().isEqualTo(4)
            it.accessEpoch.assert().isEqualTo(3)
        }
    }

    private fun exists(table: String): Boolean = query("SELECT to_regclass('\"$table\"') IS NOT NULL").single() == "t"

    private fun registered(context: String): List<String> =
        query("SELECT aggregate FROM ${PostgresEventLogTables.REGISTRY} WHERE context = '$context' ORDER BY aggregate")

    private fun query(sql: String): List<String> = PostgresFixture.dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }
}
