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
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.subscription.testLeaseGroup
import me.ahoo.wow.spi.access.AccessWalk
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Which walks a node reads or records are claims made since the one before it (#8429): a re-claim may record the same
 * frontiers as the walk it replaces while the log moved on above them, so its heads cannot tell; its progress can.
 */
class AccessWalkClaimsTest {
    private val type = AggregateType("office", "document")

    @Test
    fun `a walk another schema claimed, or one that starts over, is a claim made since, an advancing one not`() {
        val claimed = ArrayList<AggregateType>()
        val membership = AccessMembership(
            testLeaseGroup("g"),
            "n-1",
            emptyMap(),
            InMemoryLeaseStore(),
            30.seconds,
            { "here" }
        )
        val claims = AccessWalkClaims(emptyMap(), { null }, membership, onClaimed = { claimed += it })
        val first = AccessWalk("a", mapOf(0 to 3L))
        claims.recorded(type, first)
        claimed.size.assert().isEqualTo(1)
        // Advancing, then completing: the same claim.
        claims.recorded(type, first.copy(cursor = "d-2", walked = 2))
        claims.recorded(type, first.copy(cursor = "d-2", walked = 2, completed = true))
        claims.recorded(type, first.copy(cursor = "d-2", walked = 2, completed = true))
        claimed.size.assert().isEqualTo(1)
        // Claimed again at the same frontiers after a crossing: it starts over.
        claims.recorded(type, first)
        claimed.size.assert().isEqualTo(2)
        // Another schema's.
        claims.recorded(type, AccessWalk("b", mapOf(0 to 3L)))
        claimed.size.assert().isEqualTo(3)
        // Seen half-way, then claimed again before this node saw it complete.
        claims.recorded(type, AccessWalk("b", mapOf(0 to 3L), cursor = "d-1", walked = 1))
        claims.recorded(type, AccessWalk("b", mapOf(0 to 3L)))
        claimed.size.assert().isEqualTo(4)
        // Past a page that stamped nothing, then claimed again: the count alone cannot tell, the cursor does.
        claims.recorded(type, AccessWalk("b", mapOf(0 to 3L), cursor = "d-1", walked = 0))
        claims.recorded(type, AccessWalk("b", mapOf(0 to 3L)))
        claimed.size.assert().isEqualTo(5)
        // Completed on its first page, which held nothing: its cursor stays at the start, and it is the same claim.
        claims.recorded(type, AccessWalk("b", mapOf(0 to 3L), completed = true))
        claimed.size.assert().isEqualTo(5)
    }

    @Test
    fun `a node of another schema is warned of once a walk of this one is known, not before`(): Unit = runBlocking {
        val leases = InMemoryLeaseStore()
        val group = testLeaseGroup("g")
        val schemas = mapOf(type to "a")
        val membership = AccessMembership(group, "n-1", schemas, leases, 30.seconds, { "here" })
        val claims = AccessWalkClaims(schemas, { null }, membership)
        val other = setOf("${type.name}@${AccessSchema.hashOf("b")}")
        leases.heartbeat(group.service, "n-2", "n-2", 30.seconds, other, "${group.name}#access")
        LoggedEvents.of<AccessWalking>().use { logged ->
            val warnings = { logged.events.count { it.level == Level.WARN } }
            // The runs cannot read the type's walk: it has no log.
            repeat(2) { claims.refresh() }
            claims.pending(type).assert().isTrue()
            warnings().assert().isEqualTo(0)

            claims.recorded(type, AccessWalk("a", mapOf(0 to 3L), completed = true))
            repeat(2) { claims.refresh() }
            claims.pending(type).assert().isTrue()
            warnings().assert().isEqualTo(1)
        }
    }
}
