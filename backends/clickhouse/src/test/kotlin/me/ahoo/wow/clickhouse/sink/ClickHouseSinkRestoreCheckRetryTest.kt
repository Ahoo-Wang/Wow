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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.sink.SinkCheckpoints
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Retry and fail-closed behavior of [ClickHouseSinkRestoreCheck] on transient resource limits (`159`, `160`, per-user
 * `241`) during startup and preparation.
 */
class ClickHouseSinkRestoreCheckRetryTest {
    private fun checkpoints(
        holds: suspend (AggregateRef, Int, String, Long) -> Boolean?,
    ): SinkCheckpoints = object : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = true

        override suspend fun holds(
            ref: AggregateRef,
            version: Int,
            commandId: String,
            commitTime: Long,
        ): Boolean? = holds(ref, version, commandId, commitTime)
    }

    private fun sinkOf(
        statements: ClickHouseStatements,
        sinkCheckpoints: SinkCheckpoints,
    ): ClickHouseSink = ClickHouseSinks(
        statements = statements,
        manifest = SinkFixtures.MANIFEST,
        options = ClickHouseSinkOptions(
            ddl = Ddl.NONE,
            aggregates = mapOf(ORDER to AggregateSinkOptions(history = false)),
        ),
        processor = ClickHouseSinks.processorOf(2),
        sinkCheckpoints = sinkCheckpoints,
    ).sinkOf("shop", "order")

    @Test
    fun `transient resource-limit codes (159, 160, 241) fail closed during prepare and re-probe next write`(): Unit =
        runTest {
            listOf(159, 160, 241).forEach { code ->
                val base = RecordingStatements()
                val failOnce = AtomicBoolean(true)
                val queries = AtomicInteger()
                val statements = object : ClickHouseStatements by base {
                    override suspend fun newestStateRow(
                        database: String,
                        name: String,
                        maxExecutionTimeSeconds: Int?,
                    ): SampledStateRow? {
                        queries.incrementAndGet()
                        if (failOnce.compareAndSet(true, false)) {
                            throw ServerException(code, "TRANSIENT_LIMIT_$code", 500, "q-$code")
                        }
                        return SampledStateRow("tenant-1", "order-1", 7, "cmd-7", 9999L)
                    }
                }
                val sink = sinkOf(statements, checkpoints { _, _, _, _ -> false })
                base.create(sink.schema)

                val failure = assertThrows<StorageUnavailableException>("code=$code") {
                    sink.write(listOf(recordOf(version = 1)))
                }
                failure.assert().isNotInstanceOf(ClickHouseStateAheadException::class.java)
                failure.message.assert().contains("default.${sink.schema.state}", "code $code", "max_execution_time")
                base.inserts.assert().isEmpty()
                sink.healthIssues().assert().isEmpty()

                // Next write must re-probe and catch the diverged warehouse!
                assertThrows<ClickHouseStateAheadException>("code=$code retry") {
                    sink.write(listOf(recordOf(version = 1)))
                }
                queries.get().assert().isEqualTo(2)
            }
        }

    @Test
    fun `transient resource-limit codes only warn at startup, and an aligned table then verifies once`(): Unit = runTest {
        listOf(159, 160, 241).forEach { code ->
            val base = RecordingStatements()
            val failOnce = AtomicBoolean(true)
            val queries = AtomicInteger()
            val statements = object : ClickHouseStatements by base {
                override suspend fun newestStateRow(
                    database: String,
                    name: String,
                    maxExecutionTimeSeconds: Int?,
                ): SampledStateRow? {
                    queries.incrementAndGet()
                    if (failOnce.compareAndSet(true, false)) {
                        throw ServerException(code, "TRANSIENT_LIMIT_$code", 500, "q-$code")
                    }
                    return SampledStateRow("tenant-1", "order-1", 1, "command-1", 9999L)
                }
            }
            val sink = sinkOf(statements, checkpoints { _, _, _, _ -> true })
            base.create(sink.schema)

            sink.startupRefusal().assert().describedAs("code=$code").isNull()
            sink.healthIssues().assert().isEmpty()
            repeat(2) { sink.write(listOf(recordOf(version = it + 1))) }
            queries.get().assert().describedAs("code=$code").isEqualTo(2)
            base.inserts.assert().hasSize(2)
        }
    }
}
