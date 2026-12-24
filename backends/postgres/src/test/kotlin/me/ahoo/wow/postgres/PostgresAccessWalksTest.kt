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
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.access.AccessWalk
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import javax.sql.DataSource

/** The registry's `access_walk` column: a walk as one JSON object, read back as written, and fenced advances. */
class PostgresAccessWalksTest {
    @Test
    fun `a walk reads back as written, its cursor null too`() {
        val walk = AccessWalk("region:string", mapOf(1 to 4L, 0 to 9L), cursor = "1:at", walked = 12, completed = true)
        PostgresAccessWalks.walkOf(PostgresAccessWalks.textOf(walk)).assert().isEqualTo(walk)
        val begun = AccessWalk("region:string", mapOf(0 to 0L))
        PostgresAccessWalks.walkOf(PostgresAccessWalks.textOf(begun)).assert().isEqualTo(begun)
    }

    @Test
    fun `advance refuses a completed expected walk without touching the store and fences uncompleted ones on the full walk`(): Unit =
        runBlocking {
            val type = AggregateType("shop", "order")
            val tables = PostgresEventLogTables("shop")
            val bound = linkedMapOf<Int, String?>()
            var updated = 1
            val statement = mockk<PreparedStatement>(relaxed = true) {
                every { setString(any(), any()) } answers { bound[firstArg()] = secondArg() }
                every { executeUpdate() } answers { updated }
            }
            val connection = mockk<Connection>(relaxed = true) {
                answersSession()
                every { autoCommit } returns true
                every { prepareStatement(tables.advanceWalk) } returns statement
            }
            val dataSource = mockk<DataSource> {
                every { this@mockk.connection } returns connection
            }
            val access = PostgresLogAccess(dataSource, Dispatchers.Unconfined, "shop", mockk(relaxed = true), tables)

            val done = AccessWalk("region:string", mapOf(0 to 1L), cursor = "3:a-1t", walked = 1, completed = true)
            access.advance(type, done, cursor = "3:a-1t", walked = 1, completed = false).assert().isFalse()
            verify(exactly = 0) { dataSource.connection }

            val expected = AccessWalk("region:string", mapOf(0 to 1L), cursor = null, walked = 0, completed = false)
            access.advance(type, expected, cursor = "3:a-1t", walked = 1, completed = false).assert().isTrue()
            bound[1].assert().isEqualTo(PostgresAccessWalks.progressOf("3:a-1t", 1, false))
            bound[2].assert().isEqualTo("shop")
            bound[3].assert().isEqualTo("order")
            bound[4].assert().isEqualTo(PostgresAccessWalks.textOf(expected))

            updated = 0
            access.advance(type, expected, cursor = "3:a-1t", walked = 1, completed = false).assert().isFalse()
        }
}
