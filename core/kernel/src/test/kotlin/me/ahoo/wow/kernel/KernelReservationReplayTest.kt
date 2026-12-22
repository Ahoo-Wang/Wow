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
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/**
 * A confirm or release by an owner's fact never gives up the hold of the owner's attempt at a later version (#8497).
 * The owner registers `ahoo` (fact 1), renames it to `bob` (fact 2, which releases `ahoo`), and renames it back to
 * `ahoo` (fact 3, which reserves it again). Between fact 3's commit and its confirmation, the `reservation`
 * subscription replays an older fact's confirmation or release, as after a crash, and another owner then asks for the
 * key: it is refused, and fact 3 keeps its key.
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

    /** What runs before a fact's own (fast path) confirmation or release of `ahoo`, and which of them fail once. */
    enum class Replay {
        /** Fact 2's release, replayed while fact 3's attempt holds the key pending (the issue). */
        RELEASE_OF_A_PENDING_KEY,

        /** Fact 2's release failed; replayed after fact 3 reserved the key its owner still held confirmed. */
        RELEASE_OF_A_CONFIRMED_KEY,

        /** Fact 1's confirmation failed; replayed, then fact 2's release, while fact 3's attempt holds the key. */
        CONFIRM_THEN_RELEASE,
    }

    @ParameterizedTest
    @EnumSource(Replay::class)
    fun `a confirm or release by an older fact leaves the key to the later fact that reserved it`(replay: Replay) =
        runTest {
            val store = ReplayingStore(reservations)
            when (replay) {
                Replay.RELEASE_OF_A_PENDING_KEY -> Unit
                Replay.RELEASE_OF_A_CONFIRMED_KEY -> store.failing += "release@2"
                Replay.CONFIRM_THEN_RELEASE -> store.failing += "confirm@1"
            }
            store.beforeConfirm[3] = {
                if (replay == Replay.CONFIRM_THEN_RELEASE) {
                    reservations.confirm(scope, scope.digestOf("ahoo"), owner, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
                }
                reservations.release(scope, scope.digestOf("ahoo"), owner, 2)
                val asked = ReservationAttempt.of("thief", "r-thief", 1)
                reservations.reserve(scope, scope.digestOf("ahoo"), thief, asked, 30.seconds)
                    .assert().isInstanceOf(ReserveOutcome.Held::class.java)
            }
            val lost = mutableListOf<ObservedEvent>()
            val observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    if (event is ObservedEvent.ReservationLost) lost += event
                }
            }
            val kernel = Kernel(log, reservations = store, observer = observer)
            listOf(Register("ahoo"), Rename("bob"), Rename("ahoo")).forEach { body ->
                execute(owner, body, kernel).assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
            store.failing.assert().isEmpty()
            lost.assert().isEmpty()
            reservations.find(scope, scope.digestOf("ahoo"))!!.let {
                it.owner.assert().isEqualTo(owner)
                it.version.assert().isEqualTo(3)
            }
            (execute(thief, Register("ahoo"), kernel) as CommandOutcome.Rejected).rejection.code
                .assert().isEqualTo("name.taken")
        }

    private suspend fun execute(ref: AggregateRef, body: Any, kernel: Kernel): CommandOutcome {
        sequence++
        return kernel.execute(model, Command("c-$sequence", "r-$sequence", ref, body))
    }

    /**
     * The store, with the confirmations and releases named in [failing] (`confirm@1`, `release@2`) failing once after
     * the append, as a crash leaves them to the subscription, and [beforeConfirm] run before a fact's confirmation.
     */
    private class ReplayingStore(private val delegate: ReservationStore) : ReservationStore by delegate {
        val failing = mutableSetOf<String>()
        val beforeConfirm = HashMap<Int, suspend () -> Unit>()

        override suspend fun confirm(
            scope: ReservationScope,
            digest: String,
            owner: AggregateRef,
            version: Int,
        ): ConfirmOutcome {
            if (failing.remove("confirm@$version")) throw IOException("The reservation store is down for one confirm.")
            beforeConfirm.remove(version)?.invoke()
            return delegate.confirm(scope, digest, owner, version)
        }

        override suspend fun release(scope: ReservationScope, digest: String, owner: AggregateRef, version: Int): Boolean {
            if (failing.remove("release@$version")) throw IOException("The reservation store is down for one release.")
            return delegate.release(scope, digest, owner, version)
        }
    }

    private companion object {
        const val NAMES = "user.name"
    }
}
