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

package me.ahoo.wow.test

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.ReservedTargets
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.Test

/**
 * Reserved targets and explicit [TargetScope] in [AggregateSpec] (#7632): admission follows the kernel's rule for both
 * tenant-less and tenant-named reserved targets, under a caller's own tenant and under a fixed tenant.
 */
class ReservedTargetSpecTest {
    private data class Fill(val amount: Int)
    private data class Filled(val amount: Int)

    private class Wallet {
        var total = 0
    }

    private val account = aggregate<Wallet>("bank", "account") {
        initial { Wallet() }
        decide<Fill>(Creation.ALLOWED) { _, body -> Decision.events(Filled(body.amount)) }
        evolve<Filled> { total += it.amount }
    }

    private val shared = Scope("(shared)")
    private val team = Scope("(team)")
    private val system = Scope("(system)")
    private val reserved = ReservedTargets.of(
        TargetScope.of(scope = shared),
        TargetScope.of("acme", team),
        TargetScope.of(Caller.PLATFORM_TENANT, system),
    )

    private val alice = Caller.of("acme", Scope("alice"), subject = "alice")
    private val admin = Caller.of("acme", Scope("admin"), subject = "admin", crossScope = true)
    private val viewer = Caller.of("acme", shared, subject = "viewer")
    private val teamer = Caller.of("acme", team, subject = "teamer")

    @Test
    fun `reserved targets without reach are admitted in caller tenant and refused by platform backstop`() {
        aggregateSpec(account, caller = alice) {
            reserve(reserved)
            givenCommands(Fill(1), target = TargetScope.of(scope = shared))
            whenCommand(Fill(2), target = TargetScope.of(scope = shared)) {
                expectScope(shared)
                expectEventEnvelope<Filled> { operator.assert().isEqualTo(Operator("alice", "acme", true)) }
            }
            whenCommand(Fill(3), target = TargetScope.of("acme", shared)) {
                expectScope(shared)
                expectEventEnvelope<Filled> { operator.assert().isEqualTo(Operator("alice", "acme", true)) }
            }
            fork("keeps-reserved") {
                whenCommand(Fill(4), target = TargetScope.of(scope = shared)) {
                    expectState { total.assert().isEqualTo(10) }
                }
            }
        }
        aggregateSpec(account, caller = alice) {
            reserve(reserved)
            whenCommand(Fill(4), target = TargetScope.of(scope = team)) {
                expectScope(team)
                expectEventEnvelope<Filled> { operator.assert().isEqualTo(Operator("alice", "acme", true)) }
            }
            whenCommand(Fill(5), target = TargetScope.of("acme", team)) {
                expectScope(team)
                expectEventEnvelope<Filled> { operator.assert().isEqualTo(Operator("alice", "acme", true)) }
            }
        }
        // Platform reserved target passes the cross-scope rule and hits the platform backstop.
        assertThrownBy<IllegalArgumentException> {
            aggregateSpec(account, caller = alice, tenantId = Caller.PLATFORM_TENANT) {
                reserve(reserved)
                whenCommand(Fill(1), target = TargetScope.of(Caller.PLATFORM_TENANT, system)) {}
            }
        }.hasMessageContaining("may not send a command into tenant (platform)")
    }

    @Test
    fun `exact reserved target in caller's own scope does not act elsewhere`() {
        aggregateSpec(account, caller = viewer) {
            reserve(reserved)
            // Exact reserved form (no tenant) whose resolved place is viewer's own scope -> actedElsewhere = false.
            whenCommand(Fill(1), target = TargetScope.of(scope = shared)) {
                expectScope(shared)
                expectEventEnvelope<Filled> { operator.assert().isEqualTo(Operator("viewer", "acme", false)) }
            }
            // Own tenant written beside own reserved owner: caller's own place -> actedElsewhere = false.
            whenCommand(Fill(2), target = TargetScope.of("acme", shared)) {
                expectScope(shared)
                expectEventEnvelope<Filled> { operator.assert().isEqualTo(Operator("viewer", "acme", false)) }
            }
        }
        aggregateSpec(account, caller = teamer) {
            reserve(reserved)
            // Exact reserved form (with tenant) whose resolved place is teamer's own scope -> actedElsewhere = false.
            whenCommand(Fill(1), target = TargetScope.of("acme", team)) {
                expectScope(team)
                expectEventEnvelope<Filled> { operator.assert().isEqualTo(Operator("teamer", "acme", false)) }
            }
            // Owner alone (not exact reserved form): caller's own place -> actedElsewhere = false.
            whenCommand(Fill(2), target = TargetScope.of(scope = team)) {
                expectScope(team)
                expectEventEnvelope<Filled> { operator.assert().isEqualTo(Operator("teamer", "acme", false)) }
            }
        }
    }

    @Test
    fun `fixed-tenant specification does not rewrite scope or tenant-less targets into the fixed tenant`() {
        aggregateSpec(account, caller = alice, fixedTenant = "warehouse") {
            reserve(reserved)
            // Tenant-less reserved target lands in the fixed tenant for a caller without reach (both scope and target).
            whenCommand(Fill(1), scope = shared) {
                expectScope(shared)
                expectEventEnvelope<Filled> { operator.assert().isEqualTo(Operator("alice", "acme", true)) }
            }
            whenCommand(Fill(2), target = TargetScope.of(scope = shared)) {
                expectScope(shared)
                expectEventEnvelope<Filled> { operator.assert().isEqualTo(Operator("alice", "acme", true)) }
            }
            // Exact tenant-less reserved target that is viewer's own scope does not act elsewhere in the fixed tenant.
            whenCommand(Fill(3), scope = shared, caller = viewer) {
                expectScope(shared)
                expectEventEnvelope<Filled> { operator.assert().isEqualTo(Operator("viewer", "acme", false)) }
            }
        }
        // Teamer's own owner (team) alone is caller's own place in the fixed tenant (actedElsewhere = false).
        aggregateSpec(account, caller = teamer, fixedTenant = "warehouse") {
            reserve(reserved)
            whenCommand(Fill(4), scope = team) {
                expectScope(team)
                expectEventEnvelope<Filled> { operator.assert().isEqualTo(Operator("teamer", "acme", false)) }
            }
            whenCommand(Fill(5), target = TargetScope.of(scope = team)) {
                expectScope(team)
                expectEventEnvelope<Filled> { operator.assert().isEqualTo(Operator("teamer", "acme", false)) }
            }
        }
        // Cross-scope caller naming another owner alone lands in the fixed tenant.
        aggregateSpec(account, caller = admin, fixedTenant = "warehouse") {
            whenCommand(Fill(6), scope = Scope("bob")) {
                expectScope(Scope("bob"))
                expectEventEnvelope<Filled> { operator.assert().isEqualTo(Operator("admin", "acme", true)) }
            }
        }
        // Tenant-named reserved target (acme, (team)) omitted tenant still resolves acme and conflicts with warehouse.
        assertThrownBy<IllegalArgumentException> {
            aggregateSpec(account, caller = admin, fixedTenant = "warehouse") {
                reserve(reserved)
                whenCommand(Fill(1), scope = team) {}
            }
        }.hasMessageContaining(FrameworkCodes.COMMAND_MALFORMED)
            .hasMessageContaining("The tenant of bank.account is fixed to warehouse; the request names acme.")

        // A non-reserved scope for a caller without reach is still refused under a fixed tenant.
        assertThrownBy<IllegalArgumentException> {
            aggregateSpec(account, caller = alice, fixedTenant = "warehouse") {
                reserve(reserved)
                whenCommand(Fill(1), scope = Scope("bob")) {}
            }
        }.hasMessageContaining(FrameworkCodes.AUTH_FORBIDDEN)
            .hasMessageContaining("The caller may not act in another scope.")
    }
}
