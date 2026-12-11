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

package me.ahoo.wow.http

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The order of a state read of a minimum version (#7538): the caller checked on the latest state first; a caller it
 * hides, on a snapshot below the version, caught up once without waiting and checked on the state reached; a caller
 * who may see a state below the version waiting for it, and checked on the state the wait ends at.
 *
 * The cart is alice's for versions 1 to 3; at version 4, when a test commits it, it passes to bob. Carol never sees it.
 * A test that holds "without waiting" gives the read a wait of a second and counts the gate's replays: a read that
 * waited replays again after a poll.
 */
class StateMinVersionRoutesTest {
    private val ref = cartType.ref(TENANT, "c-1")
    private val gate = CountingGate()

    private fun node(minVersionWait: Duration = 1.seconds, maxReplay: Int = 10) =
        HttpNode(replayGate = gate, minVersionWait = minVersionWait, maxReplay = maxReplay)

    /** Alice's cart up to version 3, passed to bob at version 4, its snapshot at version 3 lagging behind. */
    private fun HttpNode.moved() = apply {
        addItems(ref, 3)
        append(transferred(ref, 4, "bob"))
        snapshot(ref, 3)
    }

    private fun HttpNode.read(minVersion: Int, user: String = "alice") =
        costOf(gate) { get("/shop/cart/c-1/state?minVersion=$minVersion", user) }

    @Test
    fun `a latest state that has reached the version is verified against its stream without replaying`() {
        val node = node()
        node.addItems(ref, 3)
        node.snapshot(ref, 3)
        listOf(3, 2).forEach { minVersion ->
            val (answer, cost) = node.read(minVersion)
            answer.status.assert().isEqualTo(200)
            answer.body!!["version"].asInt().assert().isEqualTo(3)
            // Latest check load, verified minVersion load, and one single-stream proof lookup; no replay.
            cost.assert().describedAs("minVersion=$minVersion").isEqualTo(ReadCost(1, 2, 0))
        }
    }

    @Test
    fun `a caller the snapshot hides is caught up once, without waiting, and sees what the commits since let it see`() {
        val node = node().moved()
        val (answer, cost) = node.read(4, user = "bob")
        answer.status.assert().isEqualTo(200)
        answer.body!!["version"].asInt().assert().isEqualTo(4)
        answer.body!!["ownerId"].asString().assert().isEqualTo("bob")
        // The latest state's load, the catch-up's load and its one replay: the snapshot's own stream and the next, read
        // once more for the time and operator of its commit (D348 ⑦).
        cost.assert().isEqualTo(ReadCost(3, 2, 1))
    }

    @Test
    fun `a caller hidden on the snapshot and at the head is not found after one catch-up, without waiting`() {
        val node = node().moved()
        listOf(4, 10).forEach { minVersion ->
            val (answer, cost) = node.read(minVersion, user = "carol")
            answer.assertNotFound()
            cost.assert().describedAs("minVersion=$minVersion").isEqualTo(ReadCost(3, 2, 1))
        }
        // On a snapshot that has reached the version there is nothing to catch up: the latest state's load alone.
        val (atSnapshot, read) = node.read(3, user = "carol")
        atSnapshot.assertNotFound()
        read.assert().isEqualTo(ReadCost(0, 1, 0))
    }

    @Test
    fun `a caller hidden on a latest state that is its log already is not found after that read`() {
        // No snapshot (its snapshots off, or before the first): the latest state is the log replayed.
        val node = node()
        node.addItems(ref, 3)
        val (answer, cost) = node.read(5, user = "carol")
        answer.assertNotFound()
        // The latest state's replay of its three streams (recording stream 1's first commit in the same pass) and its
        // last stream read once more for its commit time and operator; the catch-up finds no snapshot and reads none.
        cost.assert().isEqualTo(ReadCost(4, 2, 1))
    }

    @Test
    fun `a catch-up past the bound is not found for a caller the snapshot hides, too long for one it lets see`() {
        val node = node(maxReplay = 2)
        node.addItems(ref, 5)
        node.snapshot(ref, 1)
        val (hidden, cost) = node.read(5, user = "carol")
        hidden.assertNotFound()
        // The snapshot's own stream, the bound's two and the one past it, then the refusal.
        cost.assert().isEqualTo(ReadCost(4, 2, 1))
        node.read(5).first.assertTooLong()
        // Before the first snapshot even the latest state is past the bound, so no caller can be checked: each is
        // told so, as a read of the latest state is.
        val unread = node(maxReplay = 2)
        unread.addItems(ref, 3)
        unread.read(3).first.assertTooLong()
        unread.read(3, user = "carol").first.assertTooLong()
    }

    @Test
    fun `an aggregate committed while the read waits is answered to its creator`() {
        val node = node()
        // The latest state's read finds an empty log (the first replay); the first commit lands as the wait's first
        // catch-up starts (the second).
        gate.onReplay = { replay -> if (replay == 2) node.log.append(added(ref, 1)) }
        val (answer, _) = node.read(1)
        answer.status.assert().isEqualTo(200)
        answer.body!!["version"].asInt().assert().isEqualTo(1)
    }

    @Test
    fun `the state the wait ends at decides who is told its version`() {
        val node = node(minVersionWait = 50.milliseconds).moved()
        // Alice may see the snapshot, so she waits for version 5; the wait ends at version 4, bob's: not found, never
        // told that version.
        node.read(5).first.assertNotFound()
        // Bob, hidden on the snapshot, sees version 4 once caught up, and waits for 5 as any caller who may see it.
        val behind = node.read(5, user = "bob").first
        behind.assertCode(409, FrameworkCodes.QUERY_MIN_VERSION_NOT_REACHED)
        behind.body!!["version"].asInt().assert().isEqualTo(4)
        // Reached at once: the state answered is checked too (as on main), so alice is not answered bob's version 4.
        node.read(4).first.assertNotFound()
    }

    @Test
    fun `a caller the state hides only once the wait began is not told its version`() {
        val node = node(minVersionWait = 50.milliseconds)
        node.addItems(ref, 3)
        node.snapshot(ref, 3)
        // Alice may see the latest state, the snapshot (read with no replay); the cart passes to bob as her wait's
        // first catch-up starts, and version 5 never comes.
        gate.onReplay = { replay -> if (replay == 1) node.log.append(transferred(ref, 4, "bob")) }
        node.read(5).first.assertNotFound()
        gate.onReplay = {}
        // Bob may see it now: told it is at version 4.
        node.read(5, user = "bob").first.body!!["version"].asInt().assert().isEqualTo(4)
    }

    private fun Answer.assertNotFound() = assertCode(404, FrameworkCodes.AGGREGATE_NOT_FOUND)

    private fun Answer.assertTooLong() {
        assertCode(400, FrameworkCodes.QUERY_INVALID)
        val violation = body!!["violations"][0]
        violation["code"].asString().assert().isEqualTo(QueryErrorCodes.REPLAY_TOO_LONG)
        violation["path"].asString().assert().isEqualTo("minVersion")
    }

    private fun Answer.assertCode(status: Int, code: String) {
        this.status.assert().describedAs(body.toString()).isEqualTo(status)
        body!!["code"].asString().assert().isEqualTo(code)
    }
}
