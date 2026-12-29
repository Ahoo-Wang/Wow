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

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ServerException
import com.clickhouse.client.api.command.CommandResponse
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetWarehouseException
import me.ahoo.wow.analytics.catalog.domain.dataset.Described
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [ClickHouseDatasetWarehouse.create] queries the view it made for no row (#11664): a newly created view the server
 * refuses to query is dropped and never published, an already-existing view is left in place so a refused command never
 * takes down a served version, and a query that got no verdict says nothing of the view and leaves it there.
 */
class ClickHouseDatasetWarehouseProbeTest {
    private val executed = CopyOnWriteArrayList<String>()
    private val queried = CopyOnWriteArrayList<String>()
    private val client = mockk<Client>()
    private val warehouse = ClickHouseDatasetWarehouse(client)

    private val artifact = DatasetArtifact(
        context = "billing",
        name = "credits",
        version = 1,
        database = "wow_datasets",
        view = "ds_credits_v1",
        ddl = "CREATE OR REPLACE VIEW `wow_datasets`.`ds_credits_v1` AS SELECT 1",
        scope = DatasetScope(tenantless = true),
        fields = emptyList(),
        sources = listOf("src-1"),
        sourceColumns = emptyList(),
    )

    /**
     * Answers `EXISTS TABLE` according to [existed] / [existsFailure], answers the probe query by [answer], and runs
     * every statement except `DROP VIEW` when given a [dropFailure].
     */
    private fun answering(
        existed: Boolean = false,
        existsFailure: Exception? = null,
        dropFailure: Exception? = null,
        answer: CompletableFuture<QueryResponse>.() -> Unit,
    ) {
        every { client.execute(any<String>()) } answers {
            val sql = firstArg<String>()
            executed += sql
            if (dropFailure != null && sql == DROP) {
                CompletableFuture<CommandResponse>().apply { completeExceptionally(dropFailure) }
            } else {
                CompletableFuture.completedFuture(mockk<CommandResponse>(relaxed = true))
            }
        }
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            queried += sql
            if (sql == EXISTS) {
                if (existsFailure != null) {
                    CompletableFuture<QueryResponse>().apply { completeExceptionally(existsFailure) }
                } else {
                    val body = """{"result":${if (existed) 1 else 0}}"""
                    val response = mockk<QueryResponse>(relaxed = true)
                    every { response.inputStream } returns ByteArrayInputStream(body.toByteArray())
                    CompletableFuture.completedFuture(response)
                }
            } else {
                CompletableFuture<QueryResponse>().apply(answer)
            }
        }
    }

    @Test
    fun `create drops the new view and throws when the server refuses the query of it`() {
        answering { completeExceptionally(VERDICT) }
        assertThrows<DatasetWarehouseException> { runBlocking { warehouse.create(artifact) } }
            .message.assert().isEqualTo(VERDICT.message)
        queried.assert().containsExactly(EXISTS, PROBE)
        executed.assert().containsExactly("CREATE DATABASE IF NOT EXISTS `wow_datasets`", artifact.ddl, DROP)
    }

    @Test
    fun `create keeps an already-existing view when the server refuses the query of it`() {
        val denied = ServerException(497, "Code: 497. DB::Exception: Not enough privileges", 403, "q-497")
        answering(existed = true) { completeExceptionally(denied) }
        assertThrows<DatasetWarehouseException> { runBlocking { warehouse.create(artifact) } }
            .message.assert().isEqualTo(denied.message)
        queried.assert().containsExactly(EXISTS, PROBE)
        executed.assert().containsExactly("CREATE DATABASE IF NOT EXISTS `wow_datasets`", artifact.ddl)
    }

    @Test
    fun `create keeps a hidden view when EXISTS TABLE returns 497 ACCESS_DENIED`() {
        val denied = ServerException(497, "Code: 497. DB::Exception: Not enough privileges", 403, "q-497")
        answering(existsFailure = denied) { completeExceptionally(denied) }
        assertThrows<DatasetWarehouseException> { runBlocking { warehouse.create(artifact) } }
            .message.assert().isEqualTo(denied.message)
        queried.assert().containsExactly(EXISTS, PROBE)
        executed.assert().containsExactly("CREATE DATABASE IF NOT EXISTS `wow_datasets`", artifact.ddl)
    }

    @Test
    fun `create tells the refusal of the query, not the failure to drop the view, which the refusal carries`() {
        val undropped = ServerException(497, "Code: 497. DB::Exception: permission denied", 403, "q-497")
        answering(dropFailure = undropped) { completeExceptionally(VERDICT) }
        val refused = assertThrows<DatasetWarehouseException> { runBlocking { warehouse.create(artifact) } }
        refused.message.assert().isEqualTo(VERDICT.message)
        generateSequence<Throwable>(refused) { it.cause }.flatMap { it.suppressedExceptions }
            .map { it.message }.toList().assert().contains(undropped.message)
    }

    @OptIn(WowSpi::class)
    @Test
    fun `create keeps the new view when the query of it is cancelled or gets no verdict`() {
        answering { cancel(true) }
        assertThrows<CancellationException> { runBlocking { warehouse.create(artifact) } }

        val exhausted = ServerException(241, "Code: 241. DB::Exception: Memory limit exceeded", 500, "q-241")
        answering { completeExceptionally(exhausted) }
        assertThrows<StorageUnavailableException> { runBlocking { warehouse.create(artifact) } }

        queried.assert().containsExactly(EXISTS, PROBE, EXISTS, PROBE)
        executed.assert().doesNotContain(DROP)
    }

    @Test
    fun `describe returns Described Refused when the server rejects the query`() {
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            CompletableFuture<QueryResponse>().apply { completeExceptionally(VERDICT) }
        }
        val described = runBlocking { warehouse.describe("SELECT 1") }
        described.assert().isEqualTo(Described.Refused(VERDICT.message!!))
    }

    @Test
    fun `create propagates cancellation if dropping a refused new view is cancelled`() {
        every { client.execute(any<String>()) } answers {
            val sql = firstArg<String>()
            executed += sql
            if (sql == DROP) {
                CompletableFuture<CommandResponse>().apply { cancel(true) }
            } else {
                CompletableFuture.completedFuture(mockk<CommandResponse>(relaxed = true))
            }
        }
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            queried += sql
            if (sql == EXISTS) {
                val response = mockk<QueryResponse>(relaxed = true)
                every { response.inputStream } returns ByteArrayInputStream("""{"result":0}""".toByteArray())
                CompletableFuture.completedFuture(response)
            } else {
                CompletableFuture<QueryResponse>().apply { completeExceptionally(VERDICT) }
            }
        }
        assertThrows<CancellationException> { runBlocking { warehouse.create(artifact) } }
        executed.assert().containsExactly("CREATE DATABASE IF NOT EXISTS `wow_datasets`", artifact.ddl, DROP)
    }

    @Test
    fun `create keeps an already-existing view when an unserved column type fails validation`() {
        every { client.execute(any<String>()) } answers {
            executed += firstArg<String>()
            CompletableFuture.completedFuture(mockk<CommandResponse>(relaxed = true))
        }
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            queried += sql
            val body = when {
                sql == EXISTS -> """{"result":1}"""
                sql == PROBE -> "[\"id\"]\n[\"Tuple(String, Int64)\"]\n"
                else -> """{"name":"id","type":"Tuple(String, Int64)"}"""
            }
            val response = mockk<QueryResponse>(relaxed = true)
            every { response.inputStream } returns ByteArrayInputStream(body.toByteArray())
            CompletableFuture.completedFuture(response)
        }
        assertThrows<DatasetWarehouseException> { runBlocking { warehouse.create(artifact) } }
            .message.assert().contains("serves no column of the types")
        executed.assert().containsExactly("CREATE DATABASE IF NOT EXISTS `wow_datasets`", artifact.ddl)
    }

    private companion object {
        const val EXISTS = "EXISTS TABLE `wow_datasets`.`ds_credits_v1`"
        const val PROBE = "SELECT * FROM `wow_datasets`.`ds_credits_v1` LIMIT 0"
        const val DROP = "DROP VIEW IF EXISTS `wow_datasets`.`ds_credits_v1`"

        /** What ClickHouse's former analyzer says of a `SELECT` with two `ARRAY JOIN`s. */
        val VERDICT = ServerException(48, "Code: 48. DB::Exception: More than one ARRAY JOIN", 500, "q-48")
    }
}
