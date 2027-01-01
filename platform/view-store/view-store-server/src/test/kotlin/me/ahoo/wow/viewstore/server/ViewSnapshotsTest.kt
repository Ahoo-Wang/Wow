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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.viewstore.server

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.api.read.TrustedQueries
import me.ahoo.wow.query.read.QueryNotServedException
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.viewstore.api.ViewStoreContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/** [ViewSnapshots]: the worst freshness of a read decides, and a node that serves no snapshot query does not start. */
class ViewSnapshotsTest {
    /** A node that serves the snapshot queries of its aggregates but [unserved]. */
    private fun serving(vararg unserved: AggregateType): NodeQueryApi {
        val asTrusted = mockk<TrustedQueries> {
            every { snapshots(any<AggregateType>()) } answers {
                val type = firstArg<AggregateType>()
                if (type in unserved) throw QueryNotServedException(QueryModelRef.Snapshot(type))
                mockk()
            }
        }
        return mockk { every { trusted() } returns asTrusted }
    }

    private fun refusal(memoryBackend: Boolean, api: NodeQueryApi?): WowConfigurationException =
        assertThrows { ViewSnapshots { api }.requireServed(memoryBackend) }

    @Test
    fun `a node that serves every aggregate's snapshot queries should start`() {
        listOf(true, false).forEach { ViewSnapshots { serving() }.requireServed(it) }
    }

    @Test
    fun `a refused start should name the key that turns the missing queries on`() {
        val view = ViewStoreContract.View.TYPE
        refusal(memoryBackend = true, serving(view)).key.assert().isEqualTo(MEMORY_KEY)
        // A store that is not in memory has another reason than the memory backend's switch.
        refusal(memoryBackend = false, serving(view)).let {
            it.key.assert().isEqualTo("wow.aggregates.[view-store.view].query.snapshot.store")
            it.message.assert().doesNotContain(MEMORY_KEY)
        }
        listOf(true, false).forEach { memoryBackend ->
            refusal(memoryBackend, null).let {
                it.key.assert().isEqualTo("wow.query.enabled")
                it.message.assert().doesNotContain(MEMORY_KEY)
            }
        }
    }

    @Test
    fun `each aggregate of the view store should need its snapshot queries`() {
        listOf(ViewStoreContract.ViewPreferences.TYPE, ViewStoreContract.DatasetWording.TYPE).forEach { type ->
            refusal(memoryBackend = false, serving(type)).reason.assert().contains(type.toString())
        }
    }

    @Test
    fun `the worst freshness of the queries of one read should decide`(): Unit = runBlocking {
        listOf(
            listOf(ReadFreshness.BEHIND, ReadFreshness.CURRENT) to "behind",
            listOf(ReadFreshness.UNKNOWN, ReadFreshness.BEHIND) to "behind",
            listOf(ReadFreshness.REBUILDING, ReadFreshness.BEHIND) to "rebuilding",
            listOf(ReadFreshness.BEHIND, ReadFreshness.REBUILDING, ReadFreshness.UNKNOWN) to "rebuilding",
        ).forEach { (observed, worst) ->
            assertThrows<StorageUnavailableException> { none(observed) }.message.assert()
                .describedAs(observed.toString()).contains(worst)
        }
        none(listOf(ReadFreshness.CURRENT, ReadFreshness.UNKNOWN)).assert().isEmpty()
    }

    /** What is found by a read of a query for each freshness of [observed], none of which finds a row. */
    private suspend fun none(observed: List<ReadFreshness>): List<ObjectNode> {
        var listener = FreshnessListener { }
        val answers = observed.iterator()
        val rows = mockk<RowQueries<ObjectNode>> {
            every { list(any<ListQuery>()) } answers {
                listener.read(answers.next())
                emptyFlow()
            }
        }
        val asTrusted = mockk<TrustedQueries>()
        every { asTrusted.observing(any()) } answers {
            listener = firstArg()
            asTrusted
        }
        every { asTrusted.snapshots(ViewStoreContract.View.TYPE).dynamic(ObjectNode::class.java) } returns rows
        val api = mockk<NodeQueryApi> { every { trusted() } returns asTrusted }
        return ViewSnapshots { api }.found {
            observed.flatMap { list(listQuery { limit(1) }).toList() }
        }
    }

    private companion object {
        const val MEMORY_KEY = "wow.query.memory.enabled"
    }
}
