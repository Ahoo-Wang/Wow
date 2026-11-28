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
package me.ahoo.wow.runtime.contract

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.contract.ContractFixtures.shop
import me.ahoo.wow.runtime.contract.ContractFixtures.subscription
import org.junit.jupiter.api.Test

/**
 * A system command a saga sends is referred to by its system name once the Manifest is assembled
 * ([me.ahoo.wow.manifest.CommandReferences]), by its class in a fragment. Either way it is no context's: the directory answers both alike.
 */
class ContractDirectorySystemReferencesTest {
    private val ledger = Ledger.COMMANDS.entries.first()
    private val lifecycle = Lifecycle.COMMANDS.entries.first()

    private fun directory(vararg references: String) = ContractDirectory(
        shop(
            subscriptions = listOf(
                subscription("OpsSaga.onCart", derives = references.toList()),
                subscription("OpsSaga.onCall", derives = emptyList(), calls = references.toList()),
            ),
        ),
        ContractFixtures.peers,
    )

    private val byClass = directory(Manifest.schemaRef(ledger.value.name), Manifest.schemaRef(lifecycle.value.name))
    private val byName = directory(ledger.key, lifecycle.key)

    @Test
    fun `a system name should place a saga's hop in no context, as its class does`() {
        byClass.derivedContextsOf("shop", "OpsSaga.onCart").assert().isNull()
        byName.derivedContextsOf("shop", "OpsSaga.onCart").assert().isNull()
        // Beside a command a context decides, the chain is still unchecked.
        directory(ledger.key, "shop.cart.AddItem").derivedContextsOf("shop", "OpsSaga.onCart").assert().isNull()
        // Any other name says its context itself, a command no Manifest decides too.
        directory("billing.invoice.Send").derivedContextsOf("shop", "OpsSaga.onCart").assert()
            .containsExactly("billing")
    }

    @Test
    fun `a system name should need the command transport its class needs, a lifecycle command none`() {
        val expected = mapOf(
            "shop/OpsSaga.onCart" to sortedSetOf(ContractDirectory.UNKNOWN_CONTEXT),
        )
        byClass.commandsOutside(setOf("shop")).assert().isEqualTo(expected)
        byName.commandsOutside(setOf("shop")).assert().isEqualTo(expected)
        directory(lifecycle.key).commandsOutside(setOf("shop")).assert().isEmpty()
    }

    @Test
    fun `a system name should be a call no Manifest decides, as its class is`() {
        val expected = mapOf("shop/OpsSaga.onCall" to sortedSetOf(ContractDirectory.UNKNOWN_CONTEXT))
        byClass.contextsCalled().assert().isEqualTo(expected)
        byName.contextsCalled().assert().isEqualTo(expected)
    }
}
