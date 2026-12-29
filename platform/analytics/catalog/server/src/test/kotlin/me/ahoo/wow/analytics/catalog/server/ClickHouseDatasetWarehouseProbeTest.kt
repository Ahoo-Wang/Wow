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
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [ClickHouseDatasetWarehouse.create] queries the view it made for no row (#11664): a view the server refuses to query
 * is dropped and never published, while a query that got no verdict says nothing of the view and leaves it there.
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

    /** Every query is answered by [answer], and every statement runs but the drop when it is given a [dropFailure]. */
    private fun answering(dropFailure: Exception? = null, answer: CompletableFuture<QueryResponse>.() -> Unit) {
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
            queried += firstArg<String>()
            CompletableFuture<QueryResponse>().apply(answer)
        }
    }

    @Test
    fun `create drops the new view and throws when the server refuses the query of it`() {
        answering { completeExceptionally(VERDICT) }
        assertThrows<DatasetWarehouseException> { runBlocking { warehouse.create(artifact) } }
            .message.assert().isEqualTo(VERDICT.message)
        queried.assert().containsExactly(PROBE)
        executed.assert().containsExactly("CREATE DATABASE IF NOT EXISTS `wow_datasets`", artifact.ddl, DROP)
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

        queried.assert().containsExactly(PROBE, PROBE)
        executed.assert().doesNotContain(DROP)
    }

    private companion object {
        const val PROBE = "SELECT * FROM `wow_datasets`.`ds_credits_v1` LIMIT 0"
        const val DROP = "DROP VIEW IF EXISTS `wow_datasets`.`ds_credits_v1`"

        /** What ClickHouse's former analyzer says of a `SELECT` with two `ARRAY JOIN`s. */
        val VERDICT = ServerException(48, "Code: 48. DB::Exception: More than one ARRAY JOIN", 500, "q-48")
    }
}
