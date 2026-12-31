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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/** I3 over histories built by hand: a raw tail's start, order and completeness. */
class TailChecksTest {
    private val history = History()

    private fun <E : Event> add(make: (Long) -> E): E {
        var made: E? = null
        history.record { step -> make(step).also { made = it } }
        return checkNotNull(made)
    }

    private fun open(after: Long, start: TailStart = TailStart.END) =
        add { TailOpen(it, 0, -1, 1, 0, start, after) }

    private fun commit(sequence: Long, version: Int, aggregate: String = "tank-0") =
        add { Commit(it, 0, 0, aggregate, version, "r-$aggregate-$version", "c-$aggregate-$version", 0, sequence, 0) }

    private fun delivered(sequence: Long, version: Int, aggregate: String = "tank-0") =
        add { TailDelivered(it, 0, -1, 1, 0, sequence, aggregate, version) }

    private fun messages(): List<String> = TailChecks.check(history.all).map { it.message }

    @Test
    fun `a tail that delivers every commit after its start once, in order, is sound`() {
        commit(1, 1)
        open(after = 1)
        commit(5, 2)
        commit(3, 1, aggregate = "tank-1")
        delivered(3, 1, aggregate = "tank-1")
        delivered(5, 2)
        messages().assert().isEmpty()
    }

    @Test
    fun `a tail that started past a sequence committed after it opened breaks I3`() {
        commit(3, 1)
        open(after = 3)
        commit(2, 1, aggregate = "tank-1")
        messages().assert().containsExactly("tail 1 (END, after 3) started past 2, which committed after it opened")
    }

    @Test
    fun `a tail out of sequence, out of version, or with a gap breaks I3`() {
        open(after = 0, start = TailStart.BEGINNING)
        commit(1, 2)
        commit(2, 1)
        commit(3, 1, aggregate = "tank-1")
        commit(4, 1, aggregate = "tank-2")
        delivered(3, 1, aggregate = "tank-1")
        delivered(1, 2)
        delivered(2, 1)
        messages().assert().containsExactly(
            "tail 1 (BEGINNING, after 0) delivered 1 after 3",
            "tail 1 (BEGINNING, after 0) delivered tank-0 at version 1 after version 2",
            "tail 1 (BEGINNING, after 0) never delivered 4, committed at step 4",
        )
    }

    @Test
    fun `a delivery that is not the entry the log committed at its sequence breaks I3`() {
        open(after = 0, start = TailStart.BEGINNING)
        commit(2, 1)
        delivered(1, 1, aggregate = "tank-9")
        delivered(2, 2)
        messages().assert().containsExactly(
            "tail 1 (BEGINNING, after 0) delivered tank-9 at version 1 at 1, where the log committed nothing",
            "tail 1 (BEGINNING, after 0) delivered tank-0 at version 2 at 2, where the log committed tank-0 at version 1",
        )
    }

    @Test
    fun `what commits after the run closed its tails is not asked of them`() {
        open(after = 0, start = TailStart.CHECKPOINT)
        add { RunEnd(it, 0, -1) }
        commit(1, 1)
        messages().assert().isEmpty()
    }

    @Test
    fun `a delivery before its commit breaks I3`() {
        val open = open(after = 0, start = TailStart.BEGINNING)
        val delivered = delivered(1, 1)
        val commit = commit(1, 1)
        val violation = TailChecks.check(history.all).single()
        violation.invariant.assert().isEqualTo("I3")
        violation.message.assert()
            .isEqualTo("tail 1 (BEGINNING, after 0) delivered 1 at step 1, before its commit at step 2")
        violation.evidence.assert().containsExactly(open, commit, delivered)
    }

    @Test
    fun `a delivery before its tail opened breaks I3`() {
        commit(1, 1)
        delivered(1, 1)
        open(after = 0, start = TailStart.BEGINNING)
        commit(2, 2)
        delivered(2, 2)
        messages().assert().containsExactly(
            "tail 1 (BEGINNING, after 0) delivered 1 at step 1, before the tail opened at step 2",
        )
    }

    @Test
    fun `a delivery of the entry at a tail's start, or of one before it, breaks I3`() {
        commit(1, 1)
        commit(2, 2)
        open(after = 2, start = TailStart.CHECKPOINT)
        delivered(1, 1)
        delivered(2, 2)
        commit(3, 3)
        delivered(3, 3)
        messages().assert().containsExactly(
            "tail 1 (CHECKPOINT, after 2) delivered 1 at step 3, at or before its start",
            "tail 1 (CHECKPOINT, after 2) delivered 2 at step 4, at or before its start",
        )
    }

    @Test
    fun `a delivery strictly after the cursor and after its commit is sound`() {
        commit(1, 1)
        open(after = 1, start = TailStart.CHECKPOINT)
        commit(2, 2)
        delivered(2, 2)
        messages().assert().isEmpty()
    }
}
