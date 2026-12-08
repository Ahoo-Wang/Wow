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

package me.ahoo.wow.simulation

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.aggregate

/** The commands a run sends: each kind and how a caller names it in a scenario. */
data class Open(val limit: Int)

data class Fill(val amount: Int)

data class Drain(val amount: Int)

/** The command whose decide does I/O: it asks the outside world before it decides. */
data class Check(val tag: String)

data class Opened(val limit: Int)

data class Filled(val amount: Int)

data class Drained(val amount: Int)

data class Checked(val tag: String)

/** A tank: filled up to its limit and drained to empty, so that a decision on a stale state shows. */
class Tank {
    var limit = 0
    var total = 0
    var version = 0
}

/**
 * The aggregate every run writes, as incarnation [incarnation] of node [node] runs it: pure commands whose decision
 * depends on the state ([Fill] is refused past the limit, [Drain] below empty), each decision recorded ([Decided]), and
 * [Check], whose decide does I/O: it records the decide ([IoDecide]) and goes through a seam of [sim] before it
 * decides, as a call to another system would.
 */
object SimModel {
    val TYPE: AggregateType = AggregateType("sim", "tank")

    /** A tank's limit: small, so that fills are refused often. */
    const val LIMIT: Int = 4

    fun of(node: Int, incarnation: Int, sim: Sim): AggregateModel<Tank> = aggregate<Tank>(TYPE.context, TYPE.name) {
        fun DecideScope.decided(state: Tank) = sim.record { step, at ->
            Decided(step, at, node, command.id, command.ref.id, state.version, incarnation)
        }
        initial { Tank() }
        decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.limit)) }
        decide<Fill> { state, body ->
            decided(state)
            if (state.total + body.amount > state.limit) {
                Decision.reject("tank.full", "The tank holds ${state.limit}.")
            } else {
                Decision.events(Filled(body.amount))
            }
        }
        decide<Drain> { state, body ->
            decided(state)
            if (state.total < body.amount) {
                Decision.reject("tank.empty", "The tank holds ${state.total}.")
            } else {
                Decision.events(Drained(body.amount))
            }
        }
        decideSuspending<Check> { state, body ->
            sim.record { step, at ->
                IoDecide(step, at, node, command.id, command.requestId, command.ref.id, state.version, incarnation)
            }
            sim.seam(node, "external")
            Decision.events(Checked(body.tag))
        }
        evolve<Opened> {
            limit = it.limit
            version++
        }
        evolve<Filled> {
            total += it.amount
            version++
        }
        evolve<Drained> {
            total -= it.amount
            version++
        }
        evolve<Checked> { version++ }
    }
}
