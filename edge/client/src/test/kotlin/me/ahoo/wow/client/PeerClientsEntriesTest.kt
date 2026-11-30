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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.WowConfigurationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The entries of `wow.peers` against the contexts the service knows, its own and its peer contracts' (#7515): an
 * environment variable cannot write a dash or a dot, so `WOW_PEERS_ESHOPORDERING_URL` gives the entry
 * `eshopordering`, which is the context `eshop-ordering` misspelt, not a peer of its own.
 */
class PeerClientsEntriesTest {
    private val service = PeerMode.SERVICE

    private fun peers(
        entries: Map<String, PeerMode>,
        local: Set<String>,
        contracts: Set<String>,
        described: Set<String>,
    ) = PeerClients(entries, local, contracts, lazy { error("") }, lazy { error("") }, service, "shop", described)

    @Test
    fun `an entry that is a known context without its dashes or dots is refused, naming the context`() {
        // Described by its Manifest: a peer's context, or this service's own, without its dash or its dot; or of the
        // jar's contract, whose refusal then names what was meant.
        val ordering = mapOf("eshopordering" to service)
        val misses: List<Triple<Map<String, PeerMode>, Pair<Set<String>, Set<String>>, Set<String>>> = listOf(
            Triple(ordering, setOf("shop") to setOf("eshop-ordering"), setOf("eshopordering")),
            Triple(ordering, setOf("eshop-ordering") to emptySet(), setOf("eshopordering")),
            Triple(ordering, setOf("shop") to setOf("eshop-ordering"), emptySet()),
            Triple(mapOf("eshoppayment" to service), setOf("shop") to setOf("eshop.payment"), setOf("eshoppayment")),
        )
        misses.forEach { (entries, contexts, described) ->
            val failure = assertThrows<WowConfigurationException> {
                peers(entries, contexts.first, contexts.second, described)
            }
            failure.key.assert().startsWith("wow.peers.")
            failure.message.assert().contains("without its dashes or dots")
        }
        assertThrows<WowConfigurationException> {
            peers(mapOf("eshopordering" to service), setOf("shop"), setOf("eshop-ordering"), setOf("eshopordering"))
        }.message.assert().contains("eshopordering", "eshop-ordering", "wow.peers.eshop-ordering")
    }

    @Test
    fun `an entry for a context nothing here names, by its Manifest, is left as it is`() {
        // The analytics catalog reads the Manifests of the contexts its datasets refer to so.
        peers(mapOf("orders" to service), setOf("catalog"), setOf("eshop-ordering"), setOf("orders"))
            .described.assert().containsExactly("orders")
        peers(mapOf("eshop-ordering" to service), setOf("shop"), setOf("eshop-ordering"), emptySet())
            .described.assert().isEmpty()
    }
}
