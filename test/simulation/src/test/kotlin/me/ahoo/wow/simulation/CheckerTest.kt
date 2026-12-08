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

/** Each invariant over histories built by hand: the ones it must refuse, with their evidence, and the ones it allows. */
class CheckerTest {
    /** A history built event by event, each at the next step. */
    private class Built {
        val history = History()

        fun add(make: (Long) -> Event): Event {
            var made: Event? = null
            history.record { step -> make(step).also { made = it } }
            return checkNotNull(made)
        }

        fun invoke(command: String, request: String) =
            add { Invoke(it, 0, 0, command, request, "tank-0", "Check") }

        fun commit(command: String, request: String, version: Int, node: Int = 0) =
            add { Commit(it, 0, node, "tank-0", version, request, command, 0, it) }

        fun answer(command: String, request: String, outcome: Outcome) =
            add { Answer(it, 0, 0, command, request, outcome) }

        fun decide(request: String, version: Int, node: Int = 0) =
            add { IoDecide(it, 0, node, "c-$request", request, "tank-0", version) }

        fun notice(version: Int, node: Int = 0) = add { Notice(it, 0, node, "tank-0", version) }

        fun take(version: Int?, node: Int = 0) = add { Take(it, 0, node, "tank-0", version) }

        fun put(version: Int, node: Int = 0) = add { Put(it, 0, node, "tank-0", version) }

        fun exec(command: String, request: String, node: Int = 0) = add { Exec(it, 0, node, command, request, true) }

        fun invalidate(node: Int = 0) = add { Invalidate(it, 0, node, 0) }

        fun violations(): List<Violation> = Checker.check(history)
    }

    private fun built(build: Built.() -> Unit): Built = Built().apply(build)

    @Test
    fun `a request committed twice breaks I1`() {
        lateinit var first: Event
        lateinit var second: Event
        val history = built {
            first = commit("c1", "r", 1)
            second = commit("c2", "r", 2)
        }
        val violation = history.violations().single()
        violation.invariant.assert().isEqualTo("I1")
        violation.evidence.assert().containsExactly(first, second)
    }

    @Test
    fun `an I-O decide that begins after its request committed breaks I2`() {
        lateinit var commit: Event
        lateinit var decide: Event
        val history = built {
            decide("r", 1)
            commit = commit("c1", "r", 2)
            decide = decide("r", 1, node = 1)
        }
        val violation = history.violations().single()
        violation.invariant.assert().isEqualTo("I2")
        violation.evidence.assert().containsExactly(commit, decide)
    }

    @Test
    fun `two I-O decides that both begin before the commit are allowed`() {
        built {
            decide("r", 1)
            decide("r", 1, node = 1)
            commit("c1", "r", 2)
        }.violations().assert().isEmpty()
    }

    @Test
    fun `a take behind a notice the node had before breaks I4`() {
        lateinit var notice: Event
        lateinit var take: Event
        val history = built {
            notice = notice(3)
            take = take(2)
        }
        val violation = history.violations().single()
        violation.invariant.assert().isEqualTo("I4")
        violation.evidence.assert().containsExactly(notice, take)
    }

    @Test
    fun `a take before the notice, a miss, another node's notice and a take at the notice's version are allowed`() {
        built {
            take(2)
            notice(3)
            take(null)
            notice(5, node = 1)
            take(3)
        }.violations().assert().isEmpty()
    }

    @Test
    fun `a take behind a duplicate the node found breaks I4, on the node that ran it`() {
        lateinit var answer: Event
        lateinit var take: Event
        val history = built {
            commit("c1", "r1", 3, node = 1)
            invoke("c2", "r1")
            exec("c2", "r1", node = 0)
            answer = answer("c2", "r1", Outcome.Duplicate(3))
            take(2, node = 1)
            take = take(2)
        }
        val violation = history.violations().single()
        violation.message.assert().isEqualTo("node 0 took tank-0 at version 2 after it was told of version 3")
        violation.evidence.assert().containsExactly(answer, take)
    }

    @Test
    fun `a state put back after its partition was invalidated breaks I4, one taken since does not`() {
        lateinit var invalidate: Event
        lateinit var take: Event
        val history = built {
            commit("c1", "r1", 1)
            take(1)
            invalidate = invalidate()
            put(1)
            take = take(1)
        }
        val violation = history.violations().single()
        violation.invariant.assert().isEqualTo("I4")
        violation.evidence.assert().containsExactly(invalidate, take)
        built {
            commit("c1", "r1", 1)
            take(1)
            invalidate()
            take(null)
            put(1)
            take(1)
            invalidate(node = 1)
            take(1)
        }.violations().assert().isEmpty()
    }

    @Test
    fun `a restart forgets what the node was told`() {
        built {
            notice(3)
            add { Fault(it, 0, 0, "restarted") }
            take(2)
        }.violations().assert().isEmpty()
    }

    @Test
    fun `answers that do not match the log break I5`() {
        val history = built {
            commit("c1", "r1", 1)
            answer("c1", "r1", Outcome.Committed(2))
            answer("c2", "r2", Outcome.Committed(1))
            answer("c3", "r1", Outcome.Duplicate(3))
            commit("c4", "r4", 1)
            answer("c4", "r4", Outcome.Busy)
            invoke("c5", "r1")
            answer("c5", "r1", Outcome.Rejected)
            answer("c6", "r6", Outcome.Duplicate(1))
            invoke("c7", "r1")
            answer("c7", "r1", Outcome.Contended)
        }
        history.violations().map { it.invariant to it.message }.assert().containsExactly(
            "I5" to "c1 (r1) answered committed at 2, the log holds 1 of it",
            "I5" to "c2 (r2) answered committed at 1, the log holds nothing of it",
            "I5" to "c3 (r1) answered a duplicate at 3, the log holds 1 of the request",
            "I5" to "c4 (r4) answered busy, and it committed at 1",
            "I5" to "c5 (r1) answered Rejected for a request committed at 1 before it was sent",
            "I5" to "c6 (r6) answered a duplicate at 1, the log holds nothing of the request",
            "I5" to "c7 (r1) answered Contended for a request committed at 1 before it was sent",
        )
    }

    @Test
    fun `answers that match the log, say nothing, or race the commit are allowed`() {
        built {
            invoke("c1", "r1")
            commit("c1", "r1", 1)
            answer("c1", "r1", Outcome.Committed(1))
            invoke("c2", "r1")
            answer("c2", "r1", Outcome.Duplicate(1))
            invoke("c3", "r3")
            commit("c9", "r3", 2)
            answer("c3", "r3", Outcome.Rejected)
            invoke("c4", "r4")
            answer("c4", "r4", Outcome.Unknown("no reply"))
            invoke("c5", "r5")
            answer("c5", "r5", Outcome.Lost)
            invoke("c6", "r6")
            answer("c6", "r6", Outcome.Failed("the store failed"))
            invoke("c7", "r7")
            answer("c7", "r7", Outcome.Busy)
            invoke("c8", "r8")
            answer("c8", "r8", Outcome.Unchanged)
            invoke("c9", "r9")
            answer("c9", "r9", Outcome.Unexpected("broken"))
        }.violations().assert().isEmpty()
    }
}
