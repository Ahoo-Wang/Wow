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

package me.ahoo.wow.mongo.log

import com.mongodb.ServerAddress
import com.mongodb.client.MongoClient
import com.mongodb.connection.ClusterConnectionMode
import com.mongodb.connection.ClusterDescription
import com.mongodb.connection.ClusterType
import com.mongodb.connection.ServerConnectionState
import com.mongodb.connection.ServerDescription
import com.mongodb.connection.ServerType
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test

/** The parts a tail's and a frontier's window reads share: the window's size, and the primary that answers them. */
class MongoWindowFindsTest {
    @Test
    fun `a window's size is its count of sequences, at least one and at most what a limit holds`() {
        MongoWindow(partition = 0, last = 10, end = 20).size.assert().isEqualTo(10)
        // A block of one sequence, and an end at or before the last: a limit of 0 would be none.
        MongoWindow(partition = 0, last = 10, end = 11).size.assert().isEqualTo(1)
        MongoWindow(partition = 0, last = 10, end = 10).size.assert().isEqualTo(1)
        MongoWindow(partition = 0, last = 0, end = MongoEventLog.MAX_SEQUENCE).size.assert().isEqualTo(Int.MAX_VALUE)
    }

    @Test
    fun `a window's cursor batchSize defaults to its full size and honors explicit maxBatchSize bounds`() {
        MongoWindow(partition = 0, last = 0, end = 32).batchSize.assert().isEqualTo(32)
        MongoWindow(partition = 0, last = 0, end = 120).batchSize.assert().isEqualTo(120)
        MongoWindow(partition = 0, last = 0, end = 500).batchSize.assert().isEqualTo(500)
        MongoWindow(partition = 0, last = 0, end = 500, maxBatchSize = 16).batchSize.assert().isEqualTo(16)
        MongoWindow(partition = 0, last = 0, end = 500, maxBatchSize = 64).batchSize.assert().isEqualTo(64)
        MongoWindow(partition = 0, last = 0, end = 500, maxBatchSize = 0).batchSize.assert().isEqualTo(1)
    }

    @Test
    fun `the elected primary is the member and the election that made it one, and none while none is known`() {
        val first = ObjectId()
        val second = ObjectId()
        val secondary = server("b", ServerType.REPLICA_SET_SECONDARY)

        val before = clientOf(secondary, server("a", ServerType.REPLICA_SET_PRIMARY, first)).electedPrimary()
        before.assert().isEqualTo(ElectedPrimary(ServerAddress("a"), first))
        // The same member elected again is another term: it may have restarted, and know an older commit point.
        clientOf(server("a", ServerType.REPLICA_SET_PRIMARY, second)).electedPrimary().assert().isNotEqualTo(before)
        clientOf(secondary).electedPrimary().assert().isNull()
        clientOf().electedPrimary().assert().isNull()
        // A standalone development server has no elections, and never changes.
        clientOf(server("a", ServerType.STANDALONE)).electedPrimary().assert()
            .isEqualTo(ElectedPrimary(ServerAddress("a"), election = null))
    }

    private fun clientOf(vararg servers: ServerDescription): MongoClient = mockk {
        every { clusterDescription } returns
            ClusterDescription(ClusterConnectionMode.MULTIPLE, ClusterType.REPLICA_SET, servers.toList())
    }

    private fun server(host: String, type: ServerType, election: ObjectId? = null): ServerDescription =
        ServerDescription.builder()
            .address(ServerAddress(host))
            .ok(true)
            .state(ServerConnectionState.CONNECTED)
            .type(type)
            .electionId(election)
            .build()
}
