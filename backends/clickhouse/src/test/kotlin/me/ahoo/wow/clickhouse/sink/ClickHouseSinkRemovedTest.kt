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

import com.clickhouse.client.api.ServerException
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unit coverage of [ClickHouseSink] and [ClickHouseSinkValidator] destination-removal refusal across `auto`,
 * `validate`, `none`, `stampAll`, and `UNKNOWN_TABLE` (60) insert errors (#10433).
 */
class ClickHouseSinkRemovedTest {
    private val advanced = AtomicBoolean(false)
    private val checkpoints = object : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced.get()
        override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
    }

    @Test
    fun `auto and validate refuse missing data tables under an advanced checkpoint without running DDL`(): Unit =
        runTest {
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                val statements = RecordingStatements()
                val sink = ClickHouseSinks(
                    statements,
                    SinkFixtures.MANIFEST,
                    ClickHouseSinkOptions(ddl = ddl),
                    processor = ClickHouseSinks.processorOf(2),
                    sinkCheckpoints = checkpoints,
                ).sinkOf("shop", "order")
                advanced.set(true)

                assertThrows<SinkDestinationRemovedException>("ddl=$ddl") { sink.prepare() }
                    .message.assert().contains("shop__order__state").contains("sink.generation")
                statements.executed.assert().isEmpty()
            }
        }

    @Test
    fun `ddl none does not refuse missing tables on prepare`(): Unit = runTest {
        val statements = RecordingStatements()
        val sink = ClickHouseSinks(
            statements,
            SinkFixtures.MANIFEST,
            ClickHouseSinkOptions(ddl = Ddl.NONE),
            processor = ClickHouseSinks.processorOf(2),
            sinkCheckpoints = checkpoints,
        ).sinkOf("shop", "order")
        advanced.set(true)

        sink.prepare()
        statements.executed.assert().isEmpty()
    }

    @Test
    fun `stampAll refuses when _state is missing under an advanced checkpoint`(): Unit = runTest {
        val statements = RecordingStatements()
        val sink = ClickHouseSinks(
            statements,
            SinkFixtures.MANIFEST,
            ClickHouseSinkOptions(ddl = Ddl.AUTO),
            processor = ClickHouseSinks.processorOf(2),
            sinkCheckpoints = checkpoints,
        ).sinkOf("shop", "order")
        advanced.set(true)

        assertThrows<SinkDestinationRemovedException> {
            sink.stampAll(listOf(AccessStamp(ORDER.ref("tenant-1", "o-1"), mapOf("owner" to "u1"), 1, 1, 1, 2)))
        }.message.assert().contains("shop__order__state")
        statements.executed.assert().isEmpty()
    }

    @Test
    fun `insert catching UNKNOWN_TABLE preserves original ClickHouse cause on SinkDestinationRemovedException`(): Unit =
        runTest {
            val base = RecordingStatements()
            val failInsert = AtomicBoolean(false)
            val unknownTable = ServerException(ClickHouseFailures.UNKNOWN_TABLE_CODE, "UNKNOWN_TABLE", 404, "q-1")
            val statements = object : ClickHouseStatements by base {
                override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
                    if (failInsert.get()) throw unknownTable
                    base.insert(table, token, write)
                }
            }
            val sink = ClickHouseSinks(
                statements,
                SinkFixtures.MANIFEST,
                ClickHouseSinkOptions(ddl = Ddl.AUTO),
                processor = ClickHouseSinks.processorOf(2),
                sinkCheckpoints = checkpoints,
            ).sinkOf("shop", "order")
            base.create(sink.schema)
            sink.write(listOf(recordOf(version = 1)))

            // Simulate dropping _state while checkedAt is fresh, then failing the next insert with UNKNOWN_TABLE (60).
            advanced.set(true)
            base.tables.remove("default.shop__order__state")
            failInsert.set(true)

            val thrown = assertThrows<SinkDestinationRemovedException> { sink.write(listOf(recordOf(version = 2))) }
            thrown.cause.assert().isSameAs(unknownTable)
            thrown.message.assert().contains("shop__order__state")
        }
}
