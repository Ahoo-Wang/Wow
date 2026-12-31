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
    /** A history built event by event, each at the next step, all of tank-0. */
    private class Built {
        val history = History()

        fun <E : Event> add(make: (Long) -> E): E {
            var made: E? = null
            history.record { step -> make(step).also { made = it } }
            return checkNotNull(made)
        }

        fun invoke(command: String, request: String, node: Int = 0) =
            add { Invoke(it, 0, node, command, request, "tank-0", "Check") }

        fun exec(command: String, request: String, node: Int = 0, incarnation: Int = 0) =
            add { Exec(it, 0, node, command, request, true, incarnation) }

        fun read(node: Int = 0, incarnation: Int = 0, name: String = "readTail") =
            add { Read(it, 0, node, "tank-0", name, incarnation) }

        fun commit(command: String, request: String, version: Int, node: Int = 0, incarnation: Int = 0) =
            add { Commit(it, 0, node, "tank-0", version, request, command, 0, it, incarnation) }

        fun answer(command: String, request: String, outcome: Outcome, node: Int = 0) =
            add { Answer(it, 0, node, command, request, outcome) }

        fun decide(command: String, request: String, version: Int, node: Int = 0) =
            add { IoDecide(it, 0, node, command, request, "tank-0", version, 0) }

        fun decided(command: String, version: Int, node: Int = 0) =
            add { Decided(it, 0, node, command, "tank-0", version, 0) }

        fun notice(version: Int, node: Int = 0, incarnation: Int = 0) =
            add { Notice(it, 0, node, "tank-0", version, incarnation) }

        fun take(version: Int?, node: Int = 0, incarnation: Int = 0, by: String? = null) =
            add { Take(it, 0, node, "tank-0", version, incarnation, by) }

        fun settled(command: String, outcome: Outcome, node: Int = 0) =
            add { Settled(it, 0, node, command, outcome, 0) }

        fun acknowledged(version: Int, node: Int = 0) = add { Acknowledged(it, 0, node, "tank-0", version, 0) }

        fun put(version: Int, node: Int = 0) = add { Put(it, 0, node, "tank-0", version, 0) }

        fun invalidate(node: Int = 0) = add { Invalidate(it, 0, node, 0, 0) }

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
    fun `an aggregate's version committed twice breaks I1`() {
        lateinit var first: Event
        lateinit var second: Event
        val history = built {
            first = commit("c1", "r1", 1)
            second = commit("c2", "r2", 1, node = 1)
        }
        val violation = history.violations().single()
        violation.message.assert().isEqualTo("tank-0 at version 1 committed 2 times")
        violation.evidence.assert().containsExactly(first, second)
    }

    @Test
    fun `an I-O decide by an execution that began after its request committed breaks I2`() {
        lateinit var commit: Event
        lateinit var start: Event
        lateinit var decide: Event
        val history = built {
            commit = commit("c1", "r", 2)
            start = exec("c2", "r", node = 1)
            decide = decide("c2", "r", 1, node = 1)
        }
        val violation = history.violations().single()
        violation.invariant.assert().isEqualTo("I2")
        violation.evidence.assert().containsExactly(commit, start, decide)
    }

    @Test
    fun `an I-O decide after a read served past its request's commit breaks I2`() {
        lateinit var read: Event
        val history = built {
            exec("c2", "r", node = 1)
            commit("c1", "r", 2)
            read = read(node = 1)
            decide("c2", "r", 1, node = 1)
        }
        history.violations().single().evidence.assert().contains(read)
    }

    @Test
    fun `I-O decides that saw the log before the commit are allowed, a lookup answered after it included`() {
        built {
            exec("c1", "r")
            exec("c2", "r", node = 1)
            // Node 1's lookup is served before the commit, and its answer arrives after it.
            read(node = 1)
            decide("c1", "r", 1)
            commit("c1", "r", 2)
            decide("c2", "r", 1, node = 1)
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
    fun `a take behind the node's own commit it was answered breaks I4, one whose answer was lost does not`() {
        lateinit var acknowledged: Event
        val history = built {
            commit("c1", "r1", 3)
            acknowledged = acknowledged(3)
            take(2)
        }
        history.violations().single().evidence.first().assert().isEqualTo(acknowledged)
        built {
            // The store failed after it wrote: the node was told unknown, and read nothing back.
            commit("c1", "r1", 3)
            take(2)
        }.violations().assert().isEmpty()
    }

    @Test
    fun `a commit an execution settled after its answer was lost tells the node`() {
        val history = built {
            invoke("c1", "r1")
            exec("c1", "r1")
            commit("c1", "r1", 3)
            settled("c1", Outcome.Committed(3))
            take(2)
        }
        history.violations().single().message.assert()
            .isEqualTo("node 0 took tank-0 at version 2 after it was told of version 3")
    }

    @Test
    fun `a take behind a duplicate the node's execution found after it took breaks I4, whatever the caller was told`() {
        lateinit var settled: Event
        lateinit var take: Event
        val history = built {
            commit("c1", "r1", 3, node = 2)
            invoke("c2", "r1")
            // Forwarded: the caller reached node 0, node 1 ran it, and its reply was lost.
            exec("c2", "r1", node = 1)
            take(2, node = 1, by = "c2")
            settled = settled("c2", Outcome.Duplicate(3), node = 1)
            answer("c2", "r1", Outcome.Unknown("no reply"))
            take(2)
            take = take(2, node = 1)
        }
        val violation = history.violations().single()
        violation.message.assert().isEqualTo("node 1 took tank-0 at version 2 after it was told of version 3")
        violation.evidence.assert().containsExactly(settled, take)
    }

    @Test
    fun `a duplicate its execution found without taking tells the cache nothing, another command's take besides`() {
        built {
            commit("c1", "r1", 3, node = 2)
            invoke("c3", "r1")
            // A scheduled command, queued behind another in the lane: the other command takes, and this one looks its
            // request up before it loads, so it takes nothing.
            exec("c3", "r1", node = 1)
            take(1, node = 1, by = "c4")
            settled("c3", Outcome.Duplicate(3), node = 1)
            take(2, node = 1)
        }.violations().assert().isEmpty()
    }

    @Test
    fun `a state put back after its partition was invalidated breaks I4, one taken since does not`() {
        lateinit var invalidate: Event
        lateinit var take: Event
        val history = built {
            commit("c1", "r1", 1, node = 1)
            take(1)
            invalidate = invalidate()
            put(1)
            take = take(1)
        }
        val violation = history.violations().single()
        violation.invariant.assert().isEqualTo("I4")
        violation.evidence.assert().containsExactly(invalidate, take)
        built {
            commit("c1", "r1", 1, node = 1)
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
    fun `what a run of a node was told is its own, not a later run's after a restart`() {
        val history = built {
            notice(3)
            // A later run's cache began empty; the earlier run's take, late, is still its own.
            take(2, incarnation = 1)
            take(2)
        }
        history.violations().map { (it.evidence.last() as Take).incarnation }.assert().containsExactly(0)
    }

    @Test
    fun `answers that do not match the log break I5`() {
        val history = built {
            commit("c1", "r1", 1)
            answer("c1", "r1", Outcome.Committed(2))
            answer("c2", "r2", Outcome.Committed(1))
            answer("c3", "r1", Outcome.Duplicate(3))
            commit("c4", "r4", 2)
            answer("c4", "r4", Outcome.Busy)
            invoke("c5", "r1")
            answer("c5", "r1", Outcome.Rejected)
            answer("c6", "r6", Outcome.Duplicate(1))
            invoke("c7", "r1")
            answer("c7", "r1", Outcome.Contended)
            invoke("c8", "r8")
            commit("c8", "r8", 3)
            answer("c8", "r8", Outcome.Contended)
            invoke("c9", "r9")
            commit("c9", "r9", 4)
            answer("c9", "r9", Outcome.NotDue)
            invoke("c10", "r10")
            commit("c10", "r10", 5)
            answer("c10", "r10", Outcome.Failed("the store failed"))
        }
        history.violations().map { it.invariant to it.message }.assert().containsExactly(
            "I5" to "c1 (r1) answered committed at 2, the log holds 1 of it",
            "I5" to "c2 (r2) answered committed at 1, the log holds nothing of it",
            "I5" to "c3 (r1) answered a duplicate at 3, the log holds 1 of the request",
            "I5" to "c4 (r4) answered Busy, and it committed at 2",
            "I5" to "c5 (r1) answered Rejected for a request committed at 1 before it was sent",
            "I5" to "c6 (r6) answered a duplicate at 1, the log holds nothing of the request",
            "I5" to "c7 (r1) answered Contended for a request committed at 1 before it was sent",
            "I5" to "c8 (r8) answered Contended, and it committed at 3",
            "I5" to "c9 (r9) answered NotDue, and it committed at 4",
            "I5" to "c10 (r10) answered Failed, and it committed at 5",
        )
    }

    @Test
    fun `a refusal decided on a state the log had moved past by what its execution had seen breaks I5`() {
        val history = built {
            commit("c1", "r1", 1)
            commit("c2", "r2", 2)
            invoke("c3", "r3", node = 1)
            // A cached state at version 1, decided on without reading the log, after the commit of version 2.
            exec("c3", "r3", node = 1)
            decided("c3", 1, node = 1)
            answer("c3", "r3", Outcome.Rejected, node = 1)
        }
        history.violations().single().message.assert().isEqualTo(
            "c3 (r3) answered a refusal decided on version 1, though the log held version 2 (step 1) before what its " +
                "execution had seen (step 3)",
        )
    }

    @Test
    fun `a refusal on what its execution had seen is allowed, and one decided again is judged by its last decision`() {
        built {
            commit("c1", "r1", 1)
            invoke("c3", "r3", node = 1)
            exec("c3", "r3", node = 1)
            read(node = 1)
            // Another node commits after the read: the refusal stands on what the read saw.
            commit("c2", "r2", 2)
            decided("c3", 1, node = 1)
            answer("c3", "r3", Outcome.Rejected, node = 1)
            invoke("c4", "r4", node = 1)
            exec("c4", "r4", node = 1)
            decided("c4", 1, node = 1)
            // Its check reads the log past the state, and it is decided again on the log.
            read(node = 1)
            decided("c4", 2, node = 1)
            answer("c4", "r4", Outcome.Rejected, node = 1)
        }.violations().assert().isEmpty()
    }

    @Test
    fun `a refusal is judged by what its execution read of the state, not by a later lookup of its request`() {
        built {
            commit("c1", "r1", 1)
            invoke("c3", "r3", node = 1)
            exec("c3", "r3", node = 1)
            read(node = 1)
            commit("c2", "r2", 2)
            // Without recent requests the kernel looks the request up after the load: served after the commit of
            // version 2, it finds nothing of r3 and reads no state.
            read(node = 1, name = "findByRequestId")
            decided("c3", 1, node = 1)
            answer("c3", "r3", Outcome.Rejected, node = 1)
        }.violations().assert().isEmpty()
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
            invoke("c10", "r10")
            answer("c10", "r10", Outcome.Unexpected("broken"))
        }.violations().assert().isEmpty()
    }

    /** The one violation of what [build] records: I5's, the message of which it gives back. */
    private fun wrongAnswer(build: Built.() -> Unit): String = built(build).violations().single().also { violation ->
        violation.invariant.assert().isEqualTo("I5")
        violation.evidence.any { it is Commit }.assert().describedAs(violation.toString()).isTrue()
    }.message

    @Test
    fun `an answer that names a commit made after it breaks I5`() {
        wrongAnswer {
            invoke("c1", "r1")
            answer("c1", "r1", Outcome.Committed(1))
            commit("c1", "r1", 1)
        }.assert().isEqualTo(
            "c1 (r1) answered committed at 1, which the log committed at step 2, after the answer at step 1",
        )
        wrongAnswer {
            invoke("c1", "r1")
            answer("c1", "r1", Outcome.Duplicate(1))
            commit("c2", "r1", 1)
        }.assert().isEqualTo(
            "c1 (r1) answered a duplicate at 1, which the log committed at step 2, after the answer at step 1",
        )
        // Nor does it need to be known what the caller sent.
        wrongAnswer {
            answer("c1", "r1", Outcome.Committed(1))
            commit("c1", "r1", 1)
        }.assert().contains("after the answer at step 0")
    }

    @Test
    fun `an answer that names a commit on another aggregate than the caller sent to breaks I5`() {
        wrongAnswer {
            invoke("c1", "r1")
            add { Commit(it, 0, 0, "tank-1", 1, "r1", "c1", 0, it, 0) }
            answer("c1", "r1", Outcome.Committed(1))
        }.assert().isEqualTo(
            "c1 (r1) answered committed at 1, which the log holds of tank-1, though its caller sent it to tank-0",
        )
        wrongAnswer {
            add { Commit(it, 0, 0, "tank-1", 1, "r1", "c0", 0, it, 0) }
            invoke("c1", "r1")
            answer("c1", "r1", Outcome.Duplicate(1))
        }.assert().isEqualTo(
            "c1 (r1) answered a duplicate at 1, which the log holds of tank-1, though its caller sent it to tank-0",
        )
    }

    @Test
    fun `an answer that names a commit of another request, or answers another than was sent, breaks I5`() {
        wrongAnswer {
            invoke("c1", "r1")
            commit("c1", "r2", 1)
            answer("c1", "r1", Outcome.Committed(1))
        }.assert().isEqualTo("c1 (r1) answered committed at 1, which the log holds of the request r2")
        wrongAnswer {
            invoke("c1", "r1")
            commit("c1", "r2", 1)
            answer("c1", "r2", Outcome.Committed(1))
        }.assert().isEqualTo("c1 (r2) answered committed at 1, though its caller sent the request r1")
        wrongAnswer {
            commit("c0", "r2", 1)
            invoke("c1", "r1")
            answer("c1", "r2", Outcome.Duplicate(1))
        }.assert().isEqualTo("c1 (r2) answered a duplicate at 1, though its caller sent the request r1")
    }

    @Test
    fun `an answer that names a commit without a recorded invocation breaks I5, whatever aggregate it is on`() {
        for (aggregate in listOf("tank-0", "tank-1")) {
            wrongAnswer {
                add { Commit(it, 0, 0, aggregate, 1, "r1", "c1", 0, it, 0) }
                answer("c1", "r1", Outcome.Committed(1))
            }.assert().isEqualTo("c1 (r1) answered committed at 1, without a recorded invocation")
            wrongAnswer {
                add { Commit(it, 0, 0, aggregate, 1, "r1", "c0", 0, it, 0) }
                answer("c1", "r1", Outcome.Duplicate(1))
            }.assert().isEqualTo("c1 (r1) answered a duplicate at 1, without a recorded invocation")
        }
    }

    @Test
    fun `an answer that names the commit of its request on its aggregate, made before it, is allowed`() {
        built {
            invoke("c1", "r1")
            invoke("c2", "r1", node = 1)
            commit("c1", "r1", 1)
            // Either answer may come first, and the duplicate may have been sent before the commit.
            answer("c2", "r1", Outcome.Duplicate(1), node = 1)
            answer("c1", "r1", Outcome.Committed(1))
            invoke("c3", "r1")
            answer("c3", "r1", Outcome.Duplicate(1))
        }.violations().assert().isEmpty()
    }
}
