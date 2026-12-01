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

/** A target equal to its caller's own tenant and scope is no target (#7498): the one rule admission applies. */
class TargetScopeTest {
    private val alice = Caller("acme", Scope("alice", "home"), subject = "alice")

    @Test
    fun `a target that acts in the caller's own tenant and scope is no target`() {
        listOf(
            TargetScope(),
            TargetScope("acme"),
            TargetScope(scope = alice.scope),
            TargetScope("acme", Scope("alice", "home")),
        ).forEach { own ->
            own.elsewhereFor(alice).assert().describedAs(own.toString()).isNull()
        }
    }

    @Test
    fun `a target that names another tenant or another scope is itself, whatever part of it is the caller's own`() {
        listOf(
            TargetScope("other"),
            TargetScope("other", alice.scope),
            TargetScope(scope = Scope.NONE),
            TargetScope(scope = Scope("alice")),
            TargetScope("acme", Scope("bob", "home")),
            // A tenant of the caller's own named beside another scope stays named: only a whole equal target is none.
            TargetScope("acme", Scope("alice")),
        ).forEach { elsewhere ->
            elsewhere.elsewhereFor(alice).assert().describedAs(elsewhere.toString()).isSameAs(elsewhere)
        }
    }
}
