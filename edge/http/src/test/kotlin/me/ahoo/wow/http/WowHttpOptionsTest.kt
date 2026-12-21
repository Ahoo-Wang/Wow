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

package me.ahoo.wow.http

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import org.junit.jupiter.api.Test

/** The options are a plain class (decision D216) that keeps a data class's equality, hash and string. */
class WowHttpOptionsTest {
    @Test
    fun `an option equals another with the same fields, and prints them`() {
        valueSemantics(WowHttpOptions(), WowHttpOptions(), WowHttpOptions(manifestEndpoint = false))
        WowHttpOptions().copyWith(openApiEndpoint = false).assert().isEqualTo(WowHttpOptions(openApiEndpoint = false))
        WowHttpOptions().copyWith(clientFacts = false).clientFacts.assert().isFalse()
        (WowHttpOptions() == WowHttpOptions(clientFacts = false)).assert().isFalse()
        WowHttpOptions().routeHint.assert().isFalse()
        WowHttpOptions().copyWith(routeHint = true).routeHint.assert().isTrue()
        (WowHttpOptions() == WowHttpOptions(routeHint = true)).assert().isFalse()
    }

    @Test
    fun `request facts cannot take a reserved name`() {
        // The framework's prefixes, in any case, and the standard facts it records itself, in any case (#8636): a fact
        // the framework adds later is keyed under wow., so no listed header can meet it.
        listOf("Wow-Tenant", "wow.tenant", "Wow.Tenant", "WOW.x", "app_id", "remote_ip", "User_Agent", "APP_ID")
            .forEach { name ->
                assertThrownBy<IllegalArgumentException> { WowHttpOptions(requestFacts = setOf("X-Device", name)) }
                    .hasMessageContaining(name)
            }
        assertThrownBy<IllegalArgumentException> { WowHttpOptions(requestFacts = setOf(" ")) }
        assertThrownBy<IllegalArgumentException> { WowHttpOptions(errorStatuses = mapOf("x" to 200)) }
        assertThrownBy<IllegalArgumentException> { WowHttpOptions(errorStatuses = mapOf("x" to 600)) }
        WowHttpOptions(requestFacts = setOf("X-App-Id"), errorStatuses = mapOf("x" to 400, "y" to 599))
            .requestFacts.assert().containsExactly("X-App-Id")
    }

    @Test
    fun `a command's request id is read from Wow-Request-Id first`() {
        WowHttpOptions().requestIdHeaders.assert().containsExactly(WowHeaders.REQUEST_ID)
        val added = WowHttpOptions().copyWith(requestIdHeaders = listOf(WowHeaders.REQUEST_ID, "X-Request-Id"))
        added.requestIdHeaders.assert().containsExactly(WowHeaders.REQUEST_ID, "X-Request-Id")
        (added == WowHttpOptions()).assert().isFalse()
        assertThrownBy<IllegalArgumentException> { WowHttpOptions(requestIdHeaders = listOf("X-Request-Id")) }
        assertThrownBy<IllegalArgumentException> { WowHttpOptions(requestIdHeaders = emptyList()) }
    }

    @Test
    fun `a filter's codes are framework codes, which the options carry`() {
        WowHttpOptions().filterCodes.assert().isEmpty()
        val added = WowHttpOptions().copyWith(filterCodes = listOf(FrameworkCodes.REQUEST_RATE_LIMITED))
        added.filterCodes.assert().containsExactly(FrameworkCodes.REQUEST_RATE_LIMITED)
        (added == WowHttpOptions()).assert().isFalse()
        added.toString().assert().contains("filterCodes=[${FrameworkCodes.REQUEST_RATE_LIMITED}]")
        assertThrownBy<IllegalArgumentException> { WowHttpOptions(filterCodes = listOf("shop.cart.closed")) }
    }

    private fun valueSemantics(value: Any, same: Any, other: Any) {
        (value == value).assert().isTrue()
        (value == same).assert().isTrue()
        value.hashCode().assert().isEqualTo(same.hashCode())
        (value == other).assert().isFalse()
        (value == value.javaClass.simpleName).assert().isFalse()
        value.toString().assert().startsWith("${value.javaClass.simpleName}(").isEqualTo(same.toString())
    }
}
