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
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.spi.config.WowConfigurationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Which peer hosts a dataset (`wow.peers.<context>.datasets`): the most specific entry, and no entry in doubt. */
class DatasetHostsTest {
    private val sales = DatasetName.of("shop", "sales")

    private fun refused(vararg listed: Pair<String, List<String>>): WowConfigurationException =
        assertThrows<WowConfigurationException> { DatasetHosts.of(mapOf(*listed)) }

    @Test
    fun `the most specific entry should name the host, whatever the order of the peers`() {
        val listed = listOf(
            "everything" to listOf("*"),
            "retail" to listOf("shop.*"),
            "finance" to listOf("bank.ledger", "shop.sales"),
        )
        listOf(listed, listed.reversed()).forEach { order ->
            val hosts = DatasetHosts.of(order.toMap())
            hosts.of(sales).assert().isEqualTo("finance")
            hosts.of(DatasetName.of("shop", "returns")).assert().isEqualTo("retail")
            hosts.of(DatasetName.of("bank", "ledger")).assert().isEqualTo("finance")
            hosts.of(DatasetName.of("bank", "audit")).assert().isEqualTo("everything")
        }
    }

    @Test
    fun `a dataset no entry covers should have no host`() {
        val hosts = DatasetHosts.of(mapOf("finance" to listOf("bank.ledger", "ledger.*"), "mail" to emptyList()))
        hosts.of(sales).assert().isNull()
        hosts.of(DatasetName.of("bank", "ledgers")).assert().isNull()
        // An entry of a context covers that context alone, not one whose name starts alike.
        hosts.of(DatasetName.of("ledger-archive", "entries")).assert().isNull()
        DatasetHosts.NONE.of(sales).assert().isNull()
        DatasetHosts.of(mapOf("mail" to emptyList())).assert().isSameAs(DatasetHosts.NONE)
    }

    @Test
    fun `entries following DatasetName rules should match hyphenated, underscored, and mixed-case names`() {
        val hosts = DatasetHosts.of(
            mapOf(
                "catalog" to listOf("eshop-catalog.*", "Analytics.DailySales2026"),
                "analytics" to listOf("Analytics.*"),
            ),
        )
        hosts.of(DatasetName.of("eshop-catalog", "order_summary")).assert().isEqualTo("catalog")
        hosts.of(DatasetName.of("Analytics", "DailySales2026")).assert().isEqualTo("catalog")
        hosts.of(DatasetName.of("Analytics", "WeeklySales")).assert().isEqualTo("analytics")
    }

    @Test
    fun `an entry that names no dataset should be refused, naming the key and the entry`() {
        val blankOrPadded = listOf("", " ", " *", "* ", " shop.sales", "shop.sales ", "shop.* ", "a b.c")
        val malformedPatterns = listOf(
            "a*", "a.b*", "a.*b", "*.*", "*.x", "**", ".*", "foo..*", ".foo.*", "1shop.*", "acme.billing.*",
        )
        val malformedNames = listOf("shop", "foo.", ".foo", "acme.billing.invoices", "shop.1sales", "1shop.sales")
        (blankOrPadded + malformedPatterns + malformedNames).forEach { entry ->
            val refusal = refused("mail" to listOf("*", entry))
            refusal.key.assert().isEqualTo("wow.peers.mail.datasets")
            refusal.value.assert().isEqualTo(entry)
            refusal.reason.assert().contains("\"$entry\"")
            refusal.fix.assert().contains("<context>.<dataset>")
        }
    }

    @Test
    fun `a peer whose name holds a dot should be named by the key its settings are written under`() {
        refused("acme.mail" to listOf("a*")).key.assert().isEqualTo("wow.peers.[acme.mail].datasets")
    }

    @Test
    fun `an entry a peer lists twice should be refused, naming the peer and the entry`() {
        listOf("*", "shop.*", "shop.sales").forEach { entry ->
            val refusal = refused("mail" to listOf(entry, "bank.ledger", entry))
            refusal.key.assert().isEqualTo("wow.peers.mail.datasets")
            refusal.reason.assert().contains("\"$entry\"").contains("twice").contains("mail")
        }
    }

    @Test
    fun `an entry two peers list should be refused, naming both peers and the entry`() {
        listOf("*", "shop.*", "shop.sales").forEach { entry ->
            val refusal = refused("mail" to listOf(entry), "finance" to listOf("bank.ledger", entry))
            refusal.key.assert().isEqualTo("wow.peers.finance.datasets")
            refusal.reason.assert().contains("\"$entry\"").contains("mail").contains("finance")
        }
    }
}
