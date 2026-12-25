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

package me.ahoo.wow.kernel

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.IOException

/**
 * What the `reservation` subscription settles of an owner's fact never gives up the hold of the owner's attempt at a
 * later version (#8497). The owner registers `ahoo` (fact 1), renames it to `bob` (fact 2, which releases `ahoo`), and
 * renames it back to `ahoo` (fact 3, which reserves it again). Once fact 3's attempt reserved the key, and before it
 * commits, the subscription settles older facts, as after a crash, and another owner then asks for the key: it is
 * refused, and fact 3 keeps its key.
 */
class KernelReservationReplayTest {
    data class Register(val name: String)
    data class Registered(val name: String)
    data class Rename(val name: String)
    data class Renamed(val name: String)

    class User(val id: String) {
        var name: String? = null
    }

    private val model = aggregate<User>("test", "user") {
        initial { User(it.id) }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            if (reserve(NAMES, body.name)) {
                Decision.events(Registered(body.name))
            } else {
                Decision.reject("name.taken", body.name)
            }
        }
        decideSuspending<Rename> { state, body ->
            when {
                !reserve(NAMES, body.name) -> Decision.reject("name.taken", body.name)
                state.name == body.name -> Decision.NoOp
                else -> {
                    state.name?.let { release(NAMES, it) }
                    Decision.events(Renamed(body.name))
                }
            }
        }
        evolve<Registered> { name = it.name }
        evolve<Renamed> { name = it.name }
    }

    private val log = InMemoryEventLog(partitions = 1)
    private val reservations = InMemoryReservationStore()
    private val scope = ReservationScope(model.type, "t", NAMES)
    private val owner = model.type.ref("t", "u-1")
    private val thief = model.type.ref("t", "u-2")
    private var sequence = 0

    /**
     * What the subscription [settles] once fact 3's attempt holds the key: whether it [confirmed] fact 1 before, and
     * whether fact 2's own release of the key, which its commit is followed by, [failed].
     */
    enum class Replay(val settles: IntRange, val confirmed: Boolean, val failed: Boolean) {
        /** Fact 2 released the key as it committed; its release again finds fact 3's hold alone. */
        RELEASE_OF_A_FREED_KEY(2..2, confirmed = false, failed = false),

        /** The row still has fact 1's `conf` beside fact 3's hold. */
        RELEASE_OF_A_CONFIRMED_KEY(2..2, confirmed = true, failed = true),

        /** The row still has fact 1's hold beside fact 3's. */
        CONFIRM_THEN_RELEASE(1..2, confirmed = false, failed = true),
    }

    @ParameterizedTest
    @EnumSource(Replay::class)
    fun `settling an older fact leaves the key to the later fact that reserved it`(replay: Replay) = runTest {
        val store = object : ReservationStore by reservations {
            /** A release leaves no row here: nobody else is in it. */
            override suspend fun replace(
                scope: ReservationScope,
                digest: String,
                before: String?,
                after: String?,
            ): Boolean {
                if (replay.failed && after == null) throw IOException("The reservation store is down for a release.")
                return reservations.replace(scope, digest, before, after)
            }
        }
        val keys = TestKeys(reservations, log)
        val hooked = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                if (stream.version == 2 && replay.confirmed) keys.settle(owner, 1..1).assert().isEmpty()
                if (stream.version == 3) {
                    keys.settle(owner, replay.settles).assert().isEmpty()
                    keys.row(scope, "ahoo")!!.let {
                        it.conf.assert().isNull()
                        it.holds.map { hold -> hold.version }.assert().containsExactly(3)
                    }
                    execute(thief, Register("ahoo"), Kernel(log, reservations = reservations)).assertTaken()
                }
                return log.append(stream, transport)
            }
        }
        val kernel = Kernel(hooked, reservations = store)
        listOf(Register("ahoo"), Rename("bob"), Rename("ahoo")).forEach { body ->
            execute(owner, body, kernel).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }
        keys.settle(owner).assert().isEmpty()
        keys.row(scope, "ahoo")!!.conf.assert().isEqualTo(ReservationRow.Conf(owner, 3))
        execute(thief, Register("ahoo"), kernel).assertTaken()
    }

    private fun CommandOutcome.assertTaken() {
        (this as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("name.taken")
    }

    private suspend fun execute(ref: AggregateRef, body: Any, kernel: Kernel): CommandOutcome {
        sequence++
        return kernel.execute(model, Command("c-$sequence", "r-$sequence", ref, body))
    }

    private companion object {
        const val NAMES = "user.name"
    }
}
