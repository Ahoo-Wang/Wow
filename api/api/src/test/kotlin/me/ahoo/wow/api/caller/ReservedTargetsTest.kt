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

package me.ahoo.wow.api.caller

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import org.junit.jupiter.api.Test

class ReservedTargetsTest {
    @Test
    fun `reserved targets are a value of their targets`() {
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val system = TargetScope.of(Caller.PLATFORM_TENANT, Scope("(system)"))
        val reserved = ReservedTargets.of(shared, system)
        reserved.targets.assert().containsExactlyInAnyOrder(shared, system)
        reserved.assert().isEqualTo(ReservedTargets.of(listOf(system, shared))).isNotEqualTo(ReservedTargets.of(shared))
        reserved.assert().isNotEqualTo(shared).isEqualTo(reserved)
        reserved.hashCode().assert().isEqualTo(ReservedTargets.of(listOf(shared, system)).hashCode())
        reserved.toString().assert().startsWith("ReservedTargets(targets=")
    }

    /** The rule's clauses in order, each with its negative (#7564). */
    @Test
    fun `reserves should match a target exactly, else by the caller's own tenant, else only as named`() {
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val team = TargetScope.of("acme", Scope("(team)"))
        val system = TargetScope.of(Caller.PLATFORM_TENANT, Scope("(system)"))
        val reserved = ReservedTargets.of(shared, team, system)
        val alice = Caller.of(tenantId = "acme", scope = Scope("alice"), subject = "alice")
        val viewer = Caller.of(tenantId = "acme", scope = Scope("(shared)"), subject = "viewer")
        val bob = Caller.of(tenantId = "other", scope = Scope("bob"), subject = "bob")
        // Named exactly: reserved, whoever names it, its own place included; another target is not.
        reserved.reserves(alice, shared).assert().isTrue()
        reserved.reserves(viewer, shared).assert().isTrue()
        reserved.reserves(bob, system).assert().isTrue()
        reserved.reserves(alice, TargetScope.of(scope = Scope("(other)"))).assert().isFalse()
        // Without a tenant, read with the caller's: acme's (team) for a caller of acme, not for one of another.
        reserved.reserves(alice, TargetScope.of(scope = Scope("(team)"))).assert().isTrue()
        reserved.reserves(bob, TargetScope.of(scope = Scope("(team)"))).assert().isFalse()
        // With the caller's own tenant, read without it, whoever's own place it is; another tenant only as named.
        reserved.reserves(alice, TargetScope.of("acme", Scope("(shared)"))).assert().isTrue()
        reserved.reserves(viewer, TargetScope.of("acme", Scope("(shared)"))).assert().isTrue()
        reserved.reserves(bob, TargetScope.of("other", Scope("(shared)"))).assert().isTrue()
        reserved.reserves(alice, TargetScope.of("other", Scope("(shared)"))).assert().isFalse()
        reserved.reserves(bob, TargetScope.of("acme", Scope("(team)"))).assert().isTrue()
        reserved.reserves(bob, TargetScope.of("acme", Scope("(shared)"))).assert().isFalse()
        // A target without a scope is reserved only as named.
        reserved.reserves(bob, TargetScope.of("acme")).assert().isFalse()
        ReservedTargets.of(TargetScope.of("acme")).reserves(bob, TargetScope.of("acme")).assert().isTrue()
        ReservedTargets.of(shared).reserves(alice, TargetScope.of("acme")).assert().isFalse()
    }
}
