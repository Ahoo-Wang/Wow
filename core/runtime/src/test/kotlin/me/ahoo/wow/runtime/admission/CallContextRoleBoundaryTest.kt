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

package me.ahoo.wow.runtime.admission

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.RequestFacts
import org.junit.jupiter.api.Test

/** Verifies service-mode peer callers reconstructed without roles fail closed on negated role policies. */
class CallContextRoleBoundaryTest {
    private class CartState

    private val values: (AccessAttribute<*, *>) -> Any? = { attr ->
        when (attr) {
            AccessAttribute.OWNER -> "chief"
            AccessAttribute.SPACE -> null
            else -> null
        }
    }

    /** The caller a call of the portal made for the chief's request is read as. */
    private val caller = CallContext(
        commandId = "c-1",
        tenantId = "t-1",
        scope = Scope("chief"),
        causation = null,
        operator = Operator.of("chief", "t-1"),
        facts = mapOf(RequestFacts.APP_ID to "console"),
        request = CallRequest(),
    ).callerOf(Caller.ofService("portal", "t-1"))

    @Test
    fun `a reconstructed peer caller is read by a policy that does not depend on its roles`() {
        caller.roles.assert().isNull()
        caller.hasRole("cart.admin").assert().isNull()
        listOf(
            accessPolicy<CartState> { readWrite(anyOf(ownerAndSpace(), callerHasRole("cart.admin"))) },
            accessPolicy<CartState> { readWrite(anyOf(ownerAndSpace(), not(callerHasRole("cart.guest")))) },
            accessPolicy<CartState> {
                readWrite { c -> anyOf(allowIf(c.hasRole("cart.admin")), ownerAndSpace(c)) }
            },
            accessPolicy<CartState> {
                readWrite { c -> allOf(ownerAndSpace(c), allowIf(c.app == "console" && c.subject == "chief")) }
            },
        ).forEach { policy ->
            policy.read(caller, Ownership.OWNER).allows(values).assert().isTrue()
            policy.write(caller, Ownership.OWNER).allows(values).assert().isTrue()
        }
        // What only the unknown role would grant, no other owner's cart is.
        accessPolicy<CartState> { readWrite(anyOf(ownerAndSpace(), not(callerHasRole("cart.guest")))) }
            .read(caller, Ownership.OWNER)
            .allows { attr -> if (attr == AccessAttribute.OWNER) "another" else null }
            .assert().isFalse()
    }

    @Test
    fun `reconstructed peer caller without roles denies negated role rule and closure`() {
        val ruled = accessPolicy<CartState> {
            readWrite(allOf(ownerAndSpace(), not(callerHasRole("cart.admin"))))
        }
        val closure = accessPolicy<CartState> {
            readWrite { c -> allOf(ownerAndSpace(c), allowIf(c.hasRole("cart.admin")?.not())) }
        }
        ruled.read(caller, Ownership.OWNER).allows(values).assert().isFalse()
        ruled.write(caller, Ownership.OWNER).allows(values).assert().isFalse()
        closure.read(caller, Ownership.OWNER).allows(values).assert().isFalse()
        closure.write(caller, Ownership.OWNER).allows(values).assert().isFalse()
    }
}
