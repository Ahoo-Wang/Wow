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

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.access.AccessWalk
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Types
import javax.sql.DataSource

/** The registry's `access_walk` column: a walk as one JSON object, read back as written, and whole-record CAS. */
class PostgresAccessWalksTest {
    @Test
    fun `a walk reads back as written, its cursor null too`() {
        val walk = AccessWalk(
            schema = "region:string",
            epoch = 3,
            heads = mapOf(1 to 4L, 0 to 9L),
            cursor = "1:at",
            walked = 12,
            completed = true,
            crossings = 2,
        )
        PostgresAccessWalks.walkOf(PostgresAccessWalks.textOf(walk)).assert().isEqualTo(walk)
        val begun = AccessWalk.first("region:string", mapOf(0 to 0L))
        PostgresAccessWalks.walkOf(PostgresAccessWalks.textOf(begun)).assert().isEqualTo(begun)
    }

    @Test
    fun `replace fences every write on each known walk field or null when none is recorded`(): Unit = runBlocking {
        val type = AggregateType("shop", "order")
        val tables = PostgresEventLogTables("shop")
        val bound = linkedMapOf<Int, Any?>()
        var lastSql = ""
        var updated = 1
        val statement = mockk<PreparedStatement>(relaxed = true) {
            every { setString(any(), any()) } answers { bound[firstArg()] = secondArg() }
            every { setInt(any(), any()) } answers { bound[firstArg()] = secondArg() }
            every { setLong(any(), any()) } answers { bound[firstArg()] = secondArg() }
            every { setBoolean(any(), any()) } answers { bound[firstArg()] = secondArg() }
            every { setNull(any(), Types.VARCHAR) } answers { bound[firstArg()] = null }
            every { executeUpdate() } answers { updated }
        }
        val connection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { prepareStatement(any<String>()) } answers {
                lastSql = firstArg()
                bound.clear()
                statement
            }
        }
        val dataSource = mockk<DataSource> {
            every { this@mockk.connection } returns connection
        }
        val access = PostgresLogAccess(dataSource, Dispatchers.Unconfined, "shop", mockk(relaxed = true), tables)

        val first = AccessWalk.first("region:string", mapOf(0 to 1L))
        access.replace(type, before = null, after = first).assert().isTrue()
        lastSql.assert().isEqualTo(PostgresAccessWalks.REPLACE_WHEN_ABSENT)
        bound[1].assert().isEqualTo(PostgresAccessWalks.textOf(first))
        bound[2].assert().isEqualTo("shop")
        bound[3].assert().isEqualTo("order")
        bound.containsKey(4).assert().isFalse()

        val next = first.copy(cursor = "3:a-1t", walked = 1)
        access.replace(type, before = first, after = next).assert().isTrue()
        lastSql.assert().isEqualTo(PostgresAccessWalks.REPLACE_RECORDED)
        bound[1].assert().isEqualTo(PostgresAccessWalks.textOf(next))
        bound[4].assert().isEqualTo(first.schema)
        bound[5].assert().isEqualTo(first.epoch)
        bound[6].assert().isEqualTo(PostgresAccessWalks.headsTextOf(first.heads))
        bound[7].assert().isNull()
        bound[8].assert().isEqualTo(first.walked)
        bound[9].assert().isEqualTo(first.completed)
        bound[10].assert().isEqualTo(first.crossings)

        updated = 0
        access.replace(type, before = first, after = next).assert().isFalse()
    }
}
