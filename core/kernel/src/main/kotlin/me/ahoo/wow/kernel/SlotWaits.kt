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

import kotlinx.coroutines.delay
import me.ahoo.wow.api.decide.Command
import kotlin.time.Duration

/**
 * How the [Kernel] waits for the slot a scheduled command was sent for, on its [clock]: at most [maxEarlyWait]
 * ([KernelOptions.maxEarlyWait]), holding the aggregate's queue meanwhile.
 */
internal class SlotWaits(private val clock: () -> Long, private val maxEarlyWait: Duration) {
    /**
     * Waits for the slot [due], the time [command], sent for a schedule, is due, when the kernel's clock finds it not
     * due yet ([awaitDue]); null once due. Its request id is looked up first ([requests]), so that a duplicate is
     * answered without waiting: the duplicate answer, or [CommandOutcome.Unknown] when the lookup fails; a due further
     * than [maxEarlyWait] then throws [ScheduleNotDueException]. A command already due waits for nothing: its
     * request is checked after its load, as any command's ([RequestCheck.beforeDeciding]).
     */
    suspend fun awaitSlot(command: Command<*>, due: Long, requests: RequestCheck): CommandOutcome? {
        val now = command.decidedAt ?: clock()
        if (now >= due) return null
        requests.lookUp()?.let { return it }
        awaitDue(command, due, now)
        return null
    }

    /**
     * Waits for the slot of [command], which the clock read for its attempt found not yet due ([awaitDue]), and
     * returns null: another node may have committed the request meanwhile, so the command is decided again on a
     * reloaded state, its request checked again on it ([RequestCheck.beforeDeciding]).
     */
    suspend fun awaitLate(command: Command<*>): AttemptScope? {
        val due = checkNotNull(command.schedule) { "Only a scheduled command waits for its slot late." }.due
        awaitDue(command, due, command.decidedAt ?: clock())
        return null
    }

    /**
     * Returns once [due], the time the slot [command] was sent for is due, has come on the kernel's clock, read [now]
     * at first: a schedule never fires before its time here, whatever the firing node's clock said. One due later than
     * [maxEarlyWait] from now is not waited for, holding the aggregate's queue: it throws [ScheduleNotDueException],
     * and its firing runner sends it again later.
     *
     * A wait runs on the coroutine's clock, which need not advance as the kernel's does (a wall clock slewed or
     * stepped back), so the clock is read again after each wait; an attempt opens at a reading of its own, and one
     * that finds the slot not yet due waits again ([awaitLate]): an attempt never decides before its slot's due time
     * (and never commits before it unless [Command.decidedAt] overrides decision time).
     */
    suspend fun awaitDue(command: Command<*>, due: Long, now: Long) {
        if (command.decidedAt != null) {
            if (now < due) {
                throw ScheduleNotDueException(command.ref, command.requestId, due, now)
            }
            return
        }
        var time = now
        while (time < due) {
            if (due - time > maxEarlyWait.inWholeMilliseconds) {
                throw ScheduleNotDueException(command.ref, command.requestId, due, time)
            }
            delay(due - time)
            time = clock()
        }
    }
}
