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

package me.ahoo.wow.test.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.ReservedTargets
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.test.query.InventoryModels.Cart
import me.ahoo.wow.test.query.InventoryModels.Companion.CART
import me.ahoo.wow.test.query.InventoryModels.Companion.STOCK
import me.ahoo.wow.test.query.InventoryModels.Stock
import me.ahoo.wow.test.routeCall
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A route call's reads run as its caller in the tenant and scope the call acts in, as a node's do (#7565): a test of a
 * tenant-scoped read sees the rows a node would show, and no others.
 */
class RouteCallReadsTest {
    /** A caller of acme who may act across scopes, reading in tenant other. */
    private val admin = Caller.of(tenantId = "acme", subject = "admin", crossScope = true)

    private val queries = memoryQueries {
        snapshot(STOCK, "mug", Stock(7), tenantId = "acme")
        snapshot(STOCK, "pen", Stock(3), tenantId = "other")
    }

    @Test
    fun `a route call reads as its caller in the tenant the call acts in`(): Unit = runBlocking {
        val elsewhere = routeCall(caller = admin, target = TargetScope.of("other"), queries = queries)
        elsewhere.queries.snapshots<Stock>().list(listQuery { }).toList().map { it.ref.id }.assert()
            .containsExactly("pen")
        val own = routeCall(caller = admin, queries = queries)
        own.queries.snapshots<Stock>().list(listQuery { }).toList().map { it.ref.id }.assert().containsExactly("mug")
    }

    @Test
    @OptIn(ExperimentalWowApi::class)
    fun `a route call in a reserved target of another tenant reads none of its tenant's types (#8454)`(): Unit =
        runBlocking {
            val team = TargetScope.of("acme", Scope("(team)"))
            val gina = Caller.of(tenantId = "globex", subject = "gina")
            val reads = memoryQueries {
                snapshot(STOCK, "mug", Stock(7), tenantId = "acme")
                snapshot(CART, "c-team", Cart(1), tenantId = "acme", owner = Scope("(team)"))
                snapshot(CART, "c-bob", Cart(2), tenantId = "acme", owner = Scope("bob"))
            }
            // The queries' own engine reserves nothing: the call's, as the test gives it, decides the target.
            val call = routeCall(caller = gina, target = team, reserved = ReservedTargets.of(team), queries = reads)
            // A stock belongs to its tenant, which the owner (team) restricts nothing of: refused, as a node refuses it.
            assertThrows<WowProblemException> { call.queries.snapshots<Stock>().list(listQuery { }).toList() }
                .code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            // A cart belongs to its owner: the owner (team) the target names restricts it.
            call.queries.snapshots<Cart>().list(listQuery { }).toList().map { it.ref.id }.assert()
                .containsExactly("c-team")
        }
}
