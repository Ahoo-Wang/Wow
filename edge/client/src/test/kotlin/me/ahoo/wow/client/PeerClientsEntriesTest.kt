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
 * The entries of `wow.peers` against the contexts the service knows of: its own, its peer contracts' and those
 * described by their Manifest (#7515). Spring's binding compares an entry's name by its letters, in any case, and its
 * digits, and an environment variable writes no dash or dot: `WOW_PEERS_ESHOPORDERING_URL` gives the entry
 * `eshopordering`, which is the context `eshop-ordering` misspelt. And what an entry decides: commands go over HTTP to
 * the entries alone, reads to every peer a contract declares.
 */
class PeerClientsEntriesTest {
    private val service = PeerMode.SERVICE

    private fun peers(
        entries: Set<String>,
        local: Set<String> = setOf("shop"),
        contracts: Set<String> = emptySet(),
        described: Set<String> = emptySet(),
    ) = PeerClients(
        entries.associateWith { service },
        local,
        contracts,
        lazy { error("") },
        lazy { error("") },
        service,
        "shop",
        described,
    )

    private fun refused(
        entries: Set<String>,
        local: Set<String> = setOf("shop"),
        contracts: Set<String> = emptySet(),
        described: Set<String> = emptySet(),
    ) = assertThrows<WowConfigurationException> { peers(entries, local, contracts, described) }

    @Test
    fun `an entry that is a known context as Spring's binding compares names is refused, naming the context`() {
        // Either way round, and in each spelling a file or a variable gives.
        listOf(
            Triple("eshopordering", "eshop-ordering", "wow.peers.eshop-ordering"),
            Triple("eshop-ordering", "eshopordering", "wow.peers.eshopordering"),
            Triple("eshop_ordering", "eshop-ordering", "wow.peers.eshop-ordering"),
            Triple("EshopOrdering", "eshop-ordering", "wow.peers.eshop-ordering"),
            Triple("eshoppayment", "eshop.payment", "wow.peers.[eshop.payment]"),
        ).forEach { (entry, context, key) ->
            val failure = refused(setOf(entry), contracts = setOf(context))
            failure.key.assert().isEqualTo("wow.peers")
            failure.value.assert().isEqualTo(entry)
            failure.reason.assert().contains("$entry is $context")
            failure.fix.assert().contains("Write $entry as $key", "application's file", "every dash of the key")
                .doesNotContain("name's dashes")
        }
        // A context described by its Manifest is one too.
        refused(setOf("eshopordering", "eshop-ordering"), described = setOf("eshop-ordering")).reason.assert()
            .contains("eshopordering is eshop-ordering")
    }

    @Test
    fun `every entry is listed in one refusal, with the context each misses`() {
        val failure = refused(
            setOf("eshopordering", "eshoppayment", "orders"),
            contracts = setOf("eshop-ordering", "eshop-payment"),
        )
        failure.key.assert().isEqualTo("wow.peers")
        failure.value.assert().isEqualTo("eshopordering, eshoppayment, orders")
        failure.reason.assert().contains("eshopordering is eshop-ordering", "eshoppayment is eshop-payment")
    }

    @Test
    fun `an entry that is two contexts by the comparison names both, and a peer's and an own miss are told together`() {
        val both = refused(setOf("eshopordering"), contracts = setOf("eshop-ordering", "eshop_ordering"))
        both.reason.assert().contains("eshopordering is eshop-ordering or eshop_ordering")
        both.fix.assert().contains("Write eshopordering as wow.peers.eshop-ordering or wow.peers.eshop_ordering")
        val mixed = refused(
            setOf("eshopordering", "shoppayment"),
            local = setOf("shop", "shop-payment"),
            contracts = setOf("eshop-ordering"),
        )
        mixed.fix.assert().contains("Write eshopordering as wow.peers.eshop-ordering", "Remove shoppayment")
            .doesNotContain("wow.peers.shop-payment")
    }

    @Test
    fun `an entry that misses a context of this service is told to go, not to be written as that context`() {
        // The host leaves this service's own contexts out of the peers: such an entry would be dropped.
        val failure = refused(setOf("eshopordering"), local = setOf("eshop-ordering"))
        failure.reason.assert().contains("eshopordering is eshop-ordering", "a context of this service")
        failure.fix.assert().contains("Remove eshopordering").doesNotContain("wow.peers.eshop-ordering")
    }

    @Test
    fun `an entry that is itself a known or described context is taken as written`() {
        // Two contexts so named on the class path: each is a peer of its own.
        peers(setOf("eshopordering"), contracts = setOf("eshop-ordering", "eshopordering")).contexts.assert()
            .containsExactly("eshopordering")
        peers(setOf("eshop-ordering", "eshopordering"), contracts = setOf("eshop-ordering", "eshopordering"))
            .contexts.assert().containsExactlyInAnyOrder("eshop-ordering", "eshopordering")
        // Described by its Manifest: the entry states a context of its own, beside a contract or one of this service.
        peers(setOf("eshopordering"), contracts = setOf("eshop-ordering"), described = setOf("eshopordering"))
            .described.assert().containsExactly("eshopordering")
        peers(setOf("eshopordering"), local = setOf("eshop-ordering"), described = setOf("eshopordering"))
            .described.assert().containsExactly("eshopordering")
        // A context of this service listed as a peer is refused as one, not as a context it misses.
        refused(setOf("eshop-ordering"), local = setOf("eshop-ordering")).reason.assert()
            .doesNotContain("eshop-ordering is")
        // The analytics catalog reads the Manifests of the contexts its datasets refer to so.
        peers(
            setOf("orders"),
            local = setOf("catalog"),
            contracts = setOf("eshop-ordering"),
            described = setOf("orders")
        )
            .described.assert().containsExactly("orders")
    }

    @Test
    fun `a peer no entry lists is read over HTTP by its contract, and its commands are not sent there`() {
        val unlisted = peers(emptySet(), contracts = setOf("eshop-ordering"))
        unlisted.readContexts.assert().containsExactly("eshop-ordering")
        unlisted.reads("eshop-ordering").assert().isTrue()
        unlisted.contexts.assert().isEmpty()
        unlisted.reaches("eshop-ordering").assert().isFalse()
        // Neither a context of this service nor one no contract declares is.
        unlisted.reads("shop").assert().isFalse()
        unlisted.reads("orders").assert().isFalse()
    }

    @Test
    fun `a context of this service is never read over HTTP, though the contracts given declare it`() {
        val peers = peers(emptySet(), contracts = setOf("shop", "eshop-ordering"))
        peers.readContexts.assert().containsExactly("eshop-ordering")
        peers.reads("shop").assert().isFalse()
    }

    @Test
    fun `an entry is read and commanded over HTTP, one described by its Manifest too`() {
        val listed = peers(
            setOf("eshop-ordering", "orders"),
            contracts = setOf("eshop-ordering", "eshop-payment"),
            described = setOf("orders"),
        )
        listed.contexts.assert().containsExactlyInAnyOrder("eshop-ordering", "orders")
        listed.readContexts.assert().containsExactlyInAnyOrder("eshop-ordering", "eshop-payment", "orders")
        listOf("eshop-ordering", "orders").forEach { context ->
            listed.reaches(context).assert().isTrue()
            listed.reads(context).assert().isTrue()
        }
        listed.reaches("eshop-payment").assert().isFalse()
    }

    @Test
    fun `without an entry or a contract nothing is read over HTTP`() {
        peers(emptySet()).readContexts.assert().isEmpty()
    }
}
