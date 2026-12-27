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

package me.ahoo.wow.runtime.cluster

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallRequest
import org.junit.jupiter.api.Test

/**
 * Verifies that forwarding a peer-vouched command across cluster nodes preserves `Caller.rolesKnown = false`,
 * so the owning partition node refuses negated role policies (both declarative rules and closures).
 */
class ForwardCallerRolesTest {
    data class AddItem(val item: String)
    data class ItemAdded(val item: String)
    class Cart {
        val items = mutableListOf<String>()
    }

    private val model = aggregate<Cart>("shop", "cart") {
        initial { Cart() }
        decide<AddItem>(Creation.ALLOWED) { _, body -> Decision.events(ItemAdded(body.item)) }
        evolve<ItemAdded> { items += it.item }
    }

    @Test
    fun `forwarded peer-vouched command keeps rolesKnown false and is refused by negated role rule and closure`() =
        runTest {
            val declarative = accessPolicy<Cart> {
                readWrite(allOf(ownerAndSpace(), not(callerHasRole("suspended"))))
            }
            val closure = accessPolicy<Cart> {
                readWrite { caller -> allOf(ownerAndSpace(caller), allowIf(!caller.hasRole("suspended"))) }
            }
            val service = Caller.ofService("portal", "t-1")
            val vouched = CallContext(
                commandId = "call-1",
                tenantId = "t-1",
                scope = Scope("alice"),
                causation = null,
                operator = Operator.of("alice", "t-1"),
                request = CallRequest(),
            ).callerOf(service)
            vouched.rolesKnown.assert().isFalse()

            val policies: List<Pair<String, AccessPolicy<Cart>>> = listOf(
                "declarative" to declarative,
                "closure" to closure,
            )
            for ((kind, policy) in policies) {
                val kernel = Kernel(
                    InMemoryEventLog(),
                    policies = WritePolicies { if (it == model.type) policy else null },
                )
                val ref = model.type.ref("t-1", "cart-$kind")
                val admitted = Command(
                    id = "cmd-$kind",
                    requestId = "req-$kind",
                    ref = ref,
                    body = AddItem("book"),
                    scope = Scope("alice"),
                    operator = Operator.of("alice", "t-1"),
                    caller = vouched,
                )
                // Node A forwards to owning Node B through zero-tree ForwardCodec + ClusterCodec.
                val encoded = ClusterCodec.encode(
                    ForwardCommand(command = ClusterCodec.wireForForward(model, admitted), deadline = Long.MAX_VALUE),
                )
                val decoded = ClusterCodec.decodeCommand(encoded).command
                val forwarded = (ClusterCodec.command(model, decoded) as WireCommand.Of).command
                forwarded.caller!!.rolesKnown.assert().describedAs(kind).isFalse()

                val outcome = kernel.execute(model, forwarded)
                (outcome as CommandOutcome.Rejected).rejection.code.assert().describedAs(kind)
                    .isIn(FrameworkCodes.AGGREGATE_FORBIDDEN, FrameworkCodes.AGGREGATE_NOT_FOUND)
            }
        }
}
