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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.test.aggregateSpec
import me.ahoo.wow.test.query.InventoryModels.Cart
import me.ahoo.wow.test.query.InventoryModels.Companion.CART
import org.junit.jupiter.api.Test

/**
 * A decide function reads as its command's recorded caller (`queries.of(scope.command.recordedCaller)`), and the read
 * side refuses a caller that is no service and carries a subject the framework reserves (#7642). The recorded caller
 * of a command no end user sent, a timer's or a peer's own in service mode, names no subject, so such a decision reads
 * as the subject-less caller in the command's tenant and scope.
 */
class RecordedCallerReadsTest {
    data class Ledger(val carts: List<String> = emptyList())

    data class Count(val note: String = "")

    data class Counted(val carts: List<String>)

    private val queries = memoryQueries {
        snapshot(CART, "c-1", Cart(2), tenantId = "acme", owner = Scope("alice"))
        snapshot(CART, "c-2", Cart(5), tenantId = "acme", owner = Scope("bob"))
    }

    /** The callers the decide function read as. */
    private val readAs = mutableListOf<Caller>()

    private val ledger = aggregate<Ledger>("audit", "ledger") {
        initial { Ledger() }
        decideSuspending<Count>(Creation.ALLOWED) { _, _ ->
            val caller = command.recordedCaller.also { readAs += it }
            val carts = queries.of(caller).snapshots<Cart>().list(listQuery { }).toList().map { it.ref.id }
            Decision.events(Counted(carts))
        }
        evolve<Counted> { copy(carts = it.carts) }
    }

    @Test
    fun `a timer-fired command's decision reads as the subject-less caller in its tenant and scope`() {
        decide(Operator.system("timer", "acme"))
    }

    @Test
    fun `a peer's service-mode command's decision reads as the subject-less caller in its tenant and scope`() {
        decide(Operator.of("service:billing", "acme"))
    }

    @Test
    fun `an end user's command's decision reads as that user, as before`() {
        decide(Operator.of("alice", "acme"), subject = "alice")
    }

    /**
     * Sends [Count] in alice's scope of `acme` by [operator], as the command a timer or a peer's service-mode relay
     * commits records it, and checks the decision read as the subject-less caller there, or as [subject].
     */
    private fun decide(operator: Operator, subject: String? = null) {
        val alice = Caller.of(tenantId = "acme", scope = Scope("alice"), subject = "alice")
        aggregateSpec(ledger, caller = alice) {
            whenCommand(Count(), operator = operator) {
                expectEvents(Counted(listOf("c-1")))
            }
        }
        readAs.single().let { listOf(it.tenantId, it.scope, it.subject, it.service) }.assert()
            .isEqualTo(listOf("acme", Scope("alice"), subject, false))
    }
}
