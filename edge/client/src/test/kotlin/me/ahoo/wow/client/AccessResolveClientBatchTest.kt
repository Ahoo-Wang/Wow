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

package me.ahoo.wow.client

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Batch deduplication and conflict refusal in [AccessResolveClient.resolve] (#9832). */
class AccessResolveClientBatchTest {
    private val document = AggregateType("docs", "document")
    private val alice = Caller.of(tenantId = "t-1", subject = "alice")

    @Test
    fun `resolve should refuse conflicting requests for the same aggregate and deduplicate identical ones (#9832)`() =
        runTest {
            val payload = """{"results":[{
                "aggregate":"docs.document",
                "authorized":true,
                "predicate":{"type":"allowed"},
                "policyVersion":"v1",
                "ttlSeconds":20
            }]}"""
            FakePeer().use { peer ->
                peer.reply(Reply(200, mapOf("Content-Type" to "application/json"), payload.toByteArray()))
                val client = AccessResolveClient(
                    service = "insights-service",
                    endpoints = EndpointResolver.of(emptyMap(), mapOf("docs" to peer.base)),
                    identityHeaders = { mapOf("CoSec-Identity" to "token") },
                )
                val listReq = AccessResolveRequest.of(document, "list", policyVersion = "v1")
                val aggReq = AccessResolveRequest.of(document, "aggregation", policyVersion = "v1")

                assertThrows<IllegalArgumentException> {
                    client.resolve(alice, listOf(listReq, aggReq))
                }.message.assert().contains("conflicting request parameters")
                peer.taken.assert().isEmpty()
                client.cacheSize().assert().isEqualTo(0)

                val deduped = client.resolve(alice, listOf(listReq, listReq))
                deduped.getValue(document).authorized.assert().isTrue()
                peer.taken.size.assert().isEqualTo(1)
                ClientJson.mapper.readTree(peer.taken.single().body).get("requests").size().assert().isEqualTo(1)
            }
        }
}
