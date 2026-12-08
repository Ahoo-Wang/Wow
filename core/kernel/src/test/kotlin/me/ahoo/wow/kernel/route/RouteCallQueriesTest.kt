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

package me.ahoo.wow.kernel.route

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.spi.read.TenantQueryApi
import org.junit.jupiter.api.Test

/**
 * The one rule of a call's reads (#7641): the caller where the call acts, and in a target its `Wow-Scope` named, the
 * node's queries held to the read side's rule of a target, which a test's fake cannot apply.
 */
class RouteCallQueriesTest {
    private val caller = Caller.of(tenantId = "acme", scope = Scope("ops"), subject = "ops", crossScope = true)
    private val acting = Caller.of(tenantId = "other", scope = Scope("bob"), subject = "ops", crossScope = true)
    private val target = TargetScope.of("other", Scope("bob"))
    private val inTarget = mockk<Queries>()
    private val asCaller = mockk<Queries>()

    @Test
    fun `a call in a target reads the node's queries in that target, as its caller and acting caller`() {
        val node = mockk<TenantQueryApi> {
            every { of(caller, acting, target) } returns inTarget
            every { of(caller) } returns asCaller
        }
        RouteCallQueries.of(node, caller, acting, target).assert().isSameAs(inTarget)
        // A call in its caller's own scope names no target: the caller's queries.
        RouteCallQueries.of(node, caller, acting, null).assert().isSameAs(asCaller)
        verify(exactly = 1) { node.of(caller, acting, target) }
    }

    @Test
    fun `any other query API reads as the caller in the target instead of forging an acting caller`() {
        val client = mockk<QueryApi> {
            every { of(caller, target) } returns inTarget
            every { of(caller) } returns asCaller
        }
        RouteCallQueries.of(client, caller, acting, target).assert().isSameAs(inTarget)
        RouteCallQueries.of(client, caller, acting, null).assert().isSameAs(asCaller)
        verify(exactly = 1) { client.of(caller, target) }
        verify(exactly = 1) { client.of(caller) }
    }
}
