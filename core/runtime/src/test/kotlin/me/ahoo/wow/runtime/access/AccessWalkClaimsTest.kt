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

package me.ahoo.wow.runtime.access

import ch.qos.logback.classic.Level
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.subscription.testLeaseGroup
import me.ahoo.wow.spi.access.AccessWalk
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Epoch learning and foreign-schema warning behavior of [AccessWalkClaims].
 */
class AccessWalkClaimsTest {
    data class Touch(val value: Int)
    data class Touched(val value: Int)

    class Doc(val id: String)

    private val model = aggregate<Doc>("office", "document") {
        initial { Doc(it.id) }
        decide<Touch>(Creation.ALLOWED) { _, command -> Decision.events(Touched(command.value)) }
        evolve<Touched> {}
    }
    private val type: AggregateType = model.type

    @Test
    fun `recorded walks advance claim epochs monotonically and track own vs foreign claims`() {
        val group = testLeaseGroup("g")
        val membership = ModelMembership(group, "n-1", listOf(model), InMemoryLeaseStore(), 30.seconds, { "here" })
        val epochs = ClaimEpochs<AggregateType> { true }
        val claims = AccessWalkClaims(mapOf(type to AccessSchema.of(model)), { null }, membership, epochs)

        val first = AccessWalk.first(AccessSchema.of(model), mapOf(0 to 3L))
        claims.recorded(type, first)
        epochs.get(type).assert().isEqualTo(1)
        claims.pending(type).assert().isTrue()

        val completed = first.copy(cursor = "d-2", walked = 2, completed = true)
        claims.recorded(type, completed)
        epochs.get(type).assert().isEqualTo(1)
        claims.pending(type).assert().isFalse()

        val foreign = completed.claimed("b", mapOf(0 to 3L))
        claims.recorded(type, foreign)
        epochs.get(type).assert().isEqualTo(0)
        claims.pending(type).assert().isTrue()

        val reclaimed = foreign.claimed(AccessSchema.of(model), mapOf(0 to 4L), completed = true)
        claims.recorded(type, reclaimed)
        epochs.get(type).assert().isEqualTo(3)
        claims.pending(type).assert().isFalse()
    }

    @Test
    fun `a node of another schema is warned of once per epoch when a walk of this schema is recorded`(): Unit =
        runBlocking {
            val leases = InMemoryLeaseStore()
            val log = InMemoryEventLog()
            val group = testLeaseGroup("g")
            val schema = AccessSchema.of(model)
            val membership = ModelMembership(group, "n-1", listOf(model), leases, 30.seconds, { "here" })
            val epochs = ClaimEpochs<AggregateType> { true }
            val claims = AccessWalkClaims(mapOf(type to schema), { log }, membership, epochs)
            val other = setOf(ModelMembership.groupOf(type, 1, "other:string"))
            leases.heartbeat(group.service, "n-2", "n-2", 30.seconds, other, membership.membership)
            LoggedEvents.of<AccessWalking>().use { logged ->
                val warnings = { logged.events.count { it.level == Level.WARN } }
                // No store held yet: no warning.
                repeat(2) { claims.refresh() }
                claims.pending(type).assert().isTrue()
                warnings().assert().isEqualTo(0)

                // Store holds a completed walk of this schema: warned once for this epoch, and crossings bumped once.
                Kernel(log).execute(model, Command("c-1", "r-1", type.ref("t", "d-1"), Touch(1)))
                log.accessWalks.replace(
                    type,
                    null,
                    AccessWalk.first(schema, mapOf(0 to 3L), completed = true)
                ).assert().isTrue()
                repeat(2) { claims.refresh() }
                claims.pending(type).assert().isTrue()
                warnings().assert().isEqualTo(1)
                log.accessWalks.walk(type)!!.crossings.assert().isEqualTo(1)
            }
        }
}
