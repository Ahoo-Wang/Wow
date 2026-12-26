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

package me.ahoo.wow.spring.boot.node

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.BankModels
import me.ahoo.wow.spring.boot.DecidedCommands
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource

/**
 * `wow.aggregates.[<context>.<aggregate>].allow-other-tenants` (#10424): the types whose commits outside their fixed
 * tenant do not refuse the start, none by default; one without a fixed tenant is refused.
 */
class OtherTenantsPropertiesTest {
    private val models = BankModels().models(Dependencies.of(DecidedCommands()))

    private fun bind(vararg properties: Pair<String, String>): WowProperties =
        Binder(MapConfigurationPropertySource(properties.toMap())).bind("wow", WowProperties::class.java)
            .orElse(null) ?: WowProperties()

    @Test
    fun `no type should have commits outside its fixed tenant unless its key allows it`() {
        NodeAdmission.otherTenants(bind(), models).assert().isEmpty()
        NodeAdmission.otherTenants(bind("$ACCOUNT.tenant" to "shared"), models).assert().isEmpty()
        NodeAdmission.otherTenants(bind("$ACCOUNT.tenant" to "shared", ALLOW to "false"), models).assert().isEmpty()
        NodeAdmission.otherTenants(bind("$ACCOUNT.tenant" to "shared", ALLOW to "true"), models)
            .assert().containsExactly(AggregateType("bank", "account"))
    }

    @Test
    fun `the key without a fixed tenant should be refused, saying what to do`() {
        val refusal = assertThrows<WowConfigurationException> {
            NodeAdmission.otherTenants(bind(ALLOW to "true"), models)
        }
        refusal.key.assert().isEqualTo(ALLOW)
        refusal.value.assert().isEqualTo(true)
        refusal.reason.assert().contains("no fixed tenant")
        refusal.fix.assert().contains("$ACCOUNT.tenant", ALLOW)
        // Off, it asks for nothing.
        NodeAdmission.otherTenants(bind(ALLOW to "false"), models).assert().isEmpty()
    }

    @Test
    fun `a host should refuse the key without a fixed tenant at its start`() {
        val failure = assertThrows<Exception> { startHost(ALLOW to true).close() }
        generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<WowConfigurationException>().single()
            .key.assert().isEqualTo(ALLOW)
    }

    private companion object {
        const val ACCOUNT = "wow.aggregates.[bank.account]"
        const val ALLOW = "$ACCOUNT.allow-other-tenants"
    }
}
