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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException

/**
 * A command that names its source commit, as a timer's does, meets what its target holds under its request id, at every
 * place the kernel finds it: a repeat is answered as before, and a command of another source is failed with a
 * [SourceCommitConflictException], never answered as a repeat of what it is not.
 */
class KernelSourceConflictTest {
    data class Register(val name: String)
    data class Touch(val note: String)

    /** Decided without I/O, so without a lookup of its request while the recent ones do not hold it, as [ending] says. */
    data class Try(val ending: Ending)
    data class Registered(val name: String)

    /** How a pure decision ends. */
    enum class Ending { COMMITS, REJECTS, CHANGES_NOTHING, THROWS }

    class User(val id: String) {
        var name: String? = null
    }

    /** What the target holds under the request id. */
    private enum class Held { COMMIT, REJECTION, VOID }

    /** How many decisions ran. */
    private var decided = 0

    private val model = aggregate<User>("test", "user") {
        initial { User(it.id) }
        // Reserves, so it does I/O: its request is looked up before it is decided.
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            decided++
            when {
                !reserve(NAMES, body.name) -> Decision.reject("taken", body.name)
                body.name.startsWith(REFUSED) ->
                    Decision.reject("refused", body.name, listOf(Registered(body.name)))

                else -> Decision.events(Registered(body.name))
            }
        }
        decide<Touch>(Creation.ALLOWED) { _, body ->
            decided++
            Decision.events(Registered(body.note))
        }
        decide<Try>(Creation.ALLOWED) { _, body ->
            decided++
            when (body.ending) {
                Ending.COMMITS -> Decision.events(Registered("tried"))
                Ending.REJECTS -> Decision.reject("refused", "tried")
                Ending.CHANGES_NOTHING -> Decision.NoOp
                Ending.THROWS -> throw IllegalStateException("The decision failed.")
            }
        }
        evolve<Registered> { name = it.name }
    }
    private val reservations = InMemoryReservationStore()
    private val memory = InMemoryEventLog(partitions = 1)
    private val names = ReservationScope(model.type, "t", NAMES)
    private var sequence = 0

    private fun kernel(log: EventLog = memory, recentRequests: Int = 0) =
        Kernel(log, reservations = reservations, options = KernelOptions(recentRequests = recentRequests))

    private fun user(): AggregateRef = model.type.ref("t", "u-${++sequence}")

    private fun command(target: AggregateRef, request: String, body: Any, source: String?): Command<*> =
        Command("c-$request-${++sequence}", request, target, body, sourceAppendId = source)

    /** Makes [target] hold [request], from [stored], by [held]. */
    private suspend fun hold(held: Held, target: AggregateRef, request: String, stored: String?) {
        when (held) {
            Held.VOID -> memory.voidRequest(target, request, stored)
            Held.COMMIT, Held.REJECTION -> {
                if (held == Held.REJECTION) {
                    // A rejected creation writes nothing, its events included: only an aggregate there is holds one.
                    kernel().execute(model, command(target, "creates-$request", Touch("x"), source = null))
                        .assert().isInstanceOf(CommandOutcome.Committed::class.java)
                }
                val name = if (held == Held.REJECTION) "$REFUSED-$request" else "name-$request"
                kernel().execute(model, command(target, request, Register(name), stored))
                val stream = memory.findByRequestId(target, request) as EventStreamRecord
                stream.sourceAppendId.assert().isEqualTo(stored)
                (stream.rejection != null).assert().isEqualTo(held == Held.REJECTION)
            }
        }
        decided = 0
    }

    private fun CommandOutcome.assertRepeatOf(held: Held, case: String) {
        when (held) {
            Held.COMMIT -> this.assert().describedAs(case).isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)
            Held.REJECTION -> (this as CommandOutcome.Rejected).run {
                duplicate.assert().describedAs(case).isTrue()
                rejection.code.assert().describedAs(case).isEqualTo("test.user.refused")
            }

            Held.VOID -> (this as CommandOutcome.Rejected).rejection.code.assert().describedAs(case)
                .isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
        }
    }

    private fun Throwable?.assertConflict(sent: String, stored: String?, request: String, case: String) {
        this.assert().describedAs(case).isInstanceOf(SourceCommitConflictException::class.java)
        val conflict = this as SourceCommitConflictException
        conflict.sent.assert().describedAs(case).isEqualTo(sent)
        conflict.stored.assert().describedAs(case).isEqualTo(stored)
        conflict.requestId.assert().describedAs(case).isEqualTo(request)
    }

    private fun matrix(check: suspend (held: Held, stored: String?, sent: String?, case: String) -> Unit) = runTest {
        for (held in Held.entries) {
            for (stored in listOf("append-a", null)) {
                for (sent in listOf(null, "append-a", "append-b")) {
                    check(held, stored, sent, "$held of source $stored, sent from $sent")
                }
            }
        }
    }

    @Test
    fun `a request its lookup finds held is a repeat of its own source, a conflict of another, and decided never`() =
        matrix { held, stored, sent, case ->
            val target = user()
            val request = "r-${++sequence}"
            hold(held, target, request, stored)

            val answer = runCatching {
                kernel().execute(model, command(target, request, Register("name-${++sequence}"), sent))
            }

            if (sent == null || sent == stored) {
                answer.getOrThrow().assertRepeatOf(held, case)
            } else {
                answer.exceptionOrNull().assertConflict(sent, stored, request, case)
            }
            decided.assert().describedAs(case).isEqualTo(0)
        }

    @Test
    fun `a request the aggregate's recent ones hold is compared without a lookup`() = runTest {
        val unlooked = object : EventLog by memory {
            override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
                throw AssertionError("The recent requests answer $requestId.")
        }
        for (held in listOf(Held.COMMIT, Held.REJECTION)) {
            for (stored in listOf("append-a", null)) {
                val target = user()
                val request = "r-${++sequence}"
                hold(held, target, request, stored)
                val kernel = kernel(unlooked, recentRequests = 16)
                val case = "$held of source $stored"

                kernel.execute(model, command(target, request, Register("again"), stored)).assertRepeatOf(held, case)
                runCatching { kernel.execute(model, command(target, request, Register("again"), "append-b")) }
                    .exceptionOrNull().assertConflict("append-b", stored, request, case)
                decided.assert().describedAs(case).isEqualTo(0)
            }
        }
    }

    /** Makes [target] hold [request] from [stored], a commit or a void, with [later] commits of other requests after it. */
    private suspend fun holdBehind(later: Int, held: Held, target: AggregateRef, request: String, stored: String) {
        if (held == Held.VOID) {
            memory.voidRequest(target, request, stored)
        } else {
            kernel().execute(model, command(target, request, Try(Ending.COMMITS), stored))
        }
        repeat(later) {
            kernel().execute(model, command(target, "later-${++sequence}", Touch("later"), source = null))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }
        decided = 0
    }

    /**
     * The recent requests hold neither a commit older than they reach nor any void, and a pure decision is made without
     * a lookup then: whatever it comes to, the log is asked before it is answered, by its append or by one lookup.
     */
    @Test
    fun `a pure decision its recent requests do not warn of ends as the conflict, however it ends`() = runTest {
        val lookups = mutableListOf<String>()
        val watched = object : EventLog by memory {
            override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
                lookups += requestId
                return memory.findByRequestId(ref, requestId)
            }
        }
        // As a node runs it: with the recent requests kept by default.
        val kernel = Kernel(watched, options = KernelOptions())
        val evicting = Kernel.DEFAULT_RECENT_REQUESTS + 1
        for ((held, later) in listOf(Held.COMMIT to evicting, Held.VOID to evicting, Held.VOID to 0)) {
            for (ending in Ending.entries) {
                val target = user()
                val request = "r-${++sequence}"
                val case = "$held behind $later commits, a decision that ${ending.name.lowercase()}"
                holdBehind(later, held, target, request, "append-a")
                lookups.clear()

                runCatching { kernel.execute(model, command(target, request, Try(ending), "append-b")) }
                    .exceptionOrNull().assertConflict("append-b", "append-a", request, case)

                // Decided once, so nothing warned of it; and asked of the log once: an append is the question itself.
                decided.assert().describedAs(case).isEqualTo(1)
                lookups.size.assert().describedAs(case).isEqualTo(if (ending == Ending.COMMITS) 0 else 1)
                memory.read(target).toList().assert().describedAs(case)
                    .hasSize(if (held == Held.COMMIT) later + 1 else later)

                // The same command of the request's own source is the repeat it is, however it ends by now.
                kernel.execute(model, command(target, request, Try(ending), "append-a")).assertRepeatOf(held, case)
            }
        }
    }

    /** How another source took the request as the command was decided, and [append] met it. */
    private class Race(val what: String, val append: suspend (EventStreamRecord) -> AppendOutcome)

    private fun racesWith(stored: String?): List<Race> {
        suspend fun commitOther(stream: EventStreamRecord) {
            memory.append(
                stream.copyWith(
                    commandId = "c-other",
                    appendId = "append-of-the-other",
                    sourceAppendId = stored,
                    keyChanges = null,
                ),
            ).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
        return listOf(
            Race("a duplicate") {
                commitOther(it)
                memory.append(it)
            },
            Race("a void") {
                memory.voidRequest(it.ref, it.requestId, stored)
                memory.append(it)
            },
            Race("a version conflict behind a commit") {
                commitOther(it)
                AppendOutcome.Conflict.of(it.version)
            },
            Race("a version conflict behind a void") {
                memory.voidRequest(it.ref, it.requestId, stored)
                AppendOutcome.Conflict.of(it.version)
            },
        )
    }

    private fun appending(append: suspend (EventStreamRecord) -> AppendOutcome): EventLog =
        object : EventLog by memory {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome = append(
                stream
            )
        }

    @Test
    fun `an append that meets another source's request conflicts once its attempt is compensated`() = runTest {
        for (stored in listOf("append-a", null)) {
            for (race in racesWith(stored)) {
                val target = user()
                val request = "r-${++sequence}"
                val name = "name-$request"
                val case = "${race.what} of source $stored"

                runCatching {
                    kernel(appending(race.append)).execute(model, command(target, request, Register(name), "append-b"))
                }.exceptionOrNull().assertConflict("append-b", stored, request, case)

                reservations.read(
                    names,
                    names.digestOf(name)
                ).assert().describedAs("$case: its key is given up").isNull()
                memory.read(target).toList().map { it.sourceAppendId }.assert().describedAs(case)
                    .doesNotContain("append-b")
            }
        }
    }

    @Test
    fun `an append that meets its own source's request is answered as the repeat it is`() = runTest {
        for (race in racesWith("append-b")) {
            val target = user()
            val answer = kernel(appending(race.append))
                .execute(model, command(target, "r-${++sequence}", Register("name-$sequence"), "append-b"))

            answer.assertRepeatOf(if ("void" in race.what) Held.VOID else Held.COMMIT, race.what)
        }
    }

    @Test
    fun `a command whose state does not load conflicts as its request's lookup finds it`() = runTest {
        val unreadable = object : EventLog by memory {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                flow { throw IOException("unreadable") }

            override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
                throw IOException("unreadable")
        }
        for (held in listOf(Held.COMMIT, Held.VOID)) {
            val target = user()
            val request = "r-${++sequence}"
            hold(held, target, request, "append-a")

            runCatching { kernel(unreadable).execute(model, command(target, request, Touch("x"), "append-b")) }
                .exceptionOrNull().assertConflict("append-b", "append-a", request, "$held")
        }
    }

    private fun refused(target: AggregateRef, request: String, source: String?, assigned: Boolean) = Command(
        id = "c-$request",
        requestId = request,
        ref = target,
        body = RefusedCommand("test.user.Register", ErrorInfo(FrameworkCodes.COMMAND_INVALID, "It is invalid.")),
        causation = Causation("root", "shop.order/t/o-1@1"),
        assigned = assigned,
        sourceAppendId = source,
    )

    @Test
    fun `a refusal proven in the lane is compared too, and voids a creation's request under its own source`() = runTest {
        for (assigned in listOf(false, true)) {
            for (held in Held.entries) {
                for (stored in listOf("append-a", null)) {
                    val target = user()
                    val request = "r-${++sequence}"
                    hold(held, target, request, stored)

                    runCatching { kernel().execute(model, refused(target, request, "append-b", assigned)) }
                        .exceptionOrNull()
                        .assertConflict("append-b", stored, request, "$held of $stored, assigned $assigned")
                }
            }
        }
        val target = user()
        val answer = kernel().execute(model, refused(target, "r-free", "append-b", assigned = true))
        (answer as CommandOutcome.Rejected).rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        memory.findByRequestId(target, "r-free").assert().isEqualTo(RequestLookup.Voided.of("append-b"))
        decided.assert().isEqualTo(0)
    }

    @Test
    fun `admission's question whether a commit answers a retry throws the conflict, never no`() = runTest {
        val target = user()
        hold(Held.COMMIT, target, "r-asked", "append-a")
        val existing = memory.findByRequestId(target, "r-asked") as EventStreamRecord
        val own = command(target, "r-asked", Register("x"), "append-a")
        val another = command(target, "r-asked", Register("x"), "append-b")

        kernel().retries(model, own, existing).assert().isTrue()
        assertThrows<SourceCommitConflictException> { kernel().retries(model, another, existing) }
        assertThrows<SourceCommitConflictException> { kernel().answerOf(model, another, existing) }
    }

    @Test
    fun `a command's source is recorded on its stream and on the holds its attempt reserves`() = runTest {
        val target = user()
        val name = "name-recorded"
        var held: String? = null
        val watching = appending { stream ->
            val row = checkNotNull(reservations.read(names, names.digestOf(name)))
            held = ReservationRow.of(names, row).holds.single().sourceAppendId
            memory.append(stream)
        }

        kernel(watching).execute(model, command(target, "r-recorded", Register(name), "append-b"))

        held.assert().isEqualTo("append-b")
        memory.read(target).toList().single().sourceAppendId.assert().isEqualTo("append-b")
    }

    private companion object {
        const val NAMES = "names"
        const val REFUSED = "refused"
    }
}
