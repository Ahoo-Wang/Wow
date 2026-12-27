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

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import org.junit.jupiter.api.Test
import kotlin.random.Random

/**
 * The rule every stamp follows ([AccessRestamps]), whatever comes in whatever order: commits of older nodes, bare ones
 * and those of the walk's claim; Sinks that read, write and checkpoint each at their own pace; `wow.access`, which parks
 * and retries; a walk, a page a run; an operator's retries; each stamp cut in on by commits and Sinks, or by the end of
 * the node. A failure names its seed and the steps that led there, which run the same again.
 */
internal class AccessRuleRInterleavingTest : RestampFixtures() {
    private enum class Step {
        COMMIT,
        SINK_READ,
        SINK_WRITE,
        SINK_CHECKPOINT,
        FOLLOW,
        CHECKPOINT,
        RETRY,
        WALK,
        OPERATOR,
    }

    /** One service and the steps [seed] draws for it. */
    private inner class Interleaving(seed: Int) {
        private val random = Random(seed)
        private val service = Service()
        private var node = service.Node()

        /** The last entry `wow.access` handled, and the last one it checkpointed past. */
        private var followed = 0L
        private var checkpointed = 0L

        /** The aggregates `wow.access` parked, each with the version it holds back from: the ledger outlives a node. */
        private val parked = LinkedHashMap<AggregateRef, Int>()

        /** The department of each aggregate's last commit. */
        private val departments = LinkedHashMap<String, String>()

        /** Whether steps cut in on a stamp, the node ends within one, and `wow.access` gives up on an entry. */
        private var disturbed = true

        val steps = ArrayList<String>()

        suspend fun runs() {
            IDS.take(CLAIMED_IDS).forEach { id -> commits(id, CommittedBy.BEFORE) }
            service.claims(completed = false)
            service.meanwhile = { if (disturbed) cutsIn() }
            repeat(STEPS) {
                val step = WEIGHTED.random(random)
                steps += step.name
                takes(step)
                service.keepsTheRule()
            }
            disturbed = false
            settles()
            departments.forEach { (id, department) -> service.holds(id, department) }
        }

        private suspend fun takes(step: Step) {
            try {
                when (step) {
                    Step.COMMIT -> commits()
                    Step.SINK_READ -> service.runs.random(random).reads()
                    Step.SINK_WRITE -> service.runs.random(random).writes()
                    Step.SINK_CHECKPOINT -> service.runs.random(random).checkpoints()
                    Step.FOLLOW -> follows()
                    Step.CHECKPOINT -> checkpoints()
                    Step.RETRY -> retries()
                    Step.WALK -> node.walking.maintain()
                    Step.OPERATOR -> node.walking.retry(ref(departments.keys.random(random)))
                }
            } catch (_: StorageUnavailableException) {
                steps += "the node ends"
                node = service.Node()
                service.runs.forEach { it.restarts() }
                followed = checkpointed
            }
        }

        /** What comes between two writes of a stamp: at most two steps of others, or the end of the node. */
        private suspend fun cutsIn() {
            repeat(random.nextInt(MAX_CUTS + 1)) {
                val sink = service.runs.random(random)
                when (random.nextInt(CUTS)) {
                    0 -> commits()
                    1 -> sink.reads()
                    2 -> sink.writes()
                    else -> sink.checkpoints()
                }
            }
            if (random.nextInt(ENDS_ONE_IN) == 0) throw StorageUnavailableException("The node ends.")
        }

        private suspend fun commits() {
            if ((service.log.head(0) ?: 0L) >= MAX_STREAMS) return
            commits(IDS.random(random), CommittedBy.entries.random(random))
        }

        private suspend fun commits(id: String, by: CommittedBy) {
            val department = DEPARTMENTS.random(random)
            service.commit(id, department, by)
            departments[id] = department
        }

        private suspend fun follows() {
            if (followed >= (service.log.head(0) ?: 0L)) return
            val entry = service.log.tail(0, followed).first()
            val from = parked[entry.stream.ref]
            if (from == null || entry.stream.version < from) {
                try {
                    node.follow(entry)
                } catch (_: TargetCatchUpPendingException) {
                    // Tried again, until it gives up on it and parks its aggregate.
                    if (!disturbed || random.nextInt(PARKS_ONE_IN) > 0) return
                    parked[entry.stream.ref] = entry.stream.version
                }
            }
            followed = entry.position.sequence
        }

        private suspend fun checkpoints() {
            if (followed == checkpointed) return
            service.save(AccessStamping.NAME, followed)
            checkpointed = followed
        }

        private suspend fun retries() {
            val ref = parked.keys.randomOrNull(random) ?: return
            try {
                service.log.readEntries(ref, parked.getValue(ref)).toList().forEach { node.follow(it, retried = true) }
                node.afterRetry(ref)
            } catch (_: TargetCatchUpPendingException) {
                return
            }
            parked -= ref
        }

        /** Every subscription and the walk go on, undisturbed, until nothing is left to do. */
        private suspend fun settles() {
            repeat(MAX_ROUNDS) {
                val head = checkNotNull(service.log.head(0))
                val passed = checkpointed == head && service.runs.all { it.saved == head }
                if (passed && parked.isEmpty() && service.walk().completed) return
                service.runs.forEach { sink ->
                    sink.reads()
                    sink.writes()
                    sink.checkpoints()
                }
                follows()
                checkpoints()
                retries()
                node.walking.maintain()
                service.keepsTheRule()
            }
            throw AssertionError("It does not settle: parked $parked, followed $followed.")
        }
    }

    @Test
    fun `whatever comes in whatever order, no stamp outruns a Sink, and every copy ends with the current attributes`(): Unit =
        runBlocking {
            for (seed in 1..SEEDS) {
                val interleaving = Interleaving(seed)
                val failure = runCatching { interleaving.runs() }.exceptionOrNull() ?: continue
                throw AssertionError("Seed $seed, after ${interleaving.steps}: ${failure.message}", failure)
            }
        }

    @Test
    fun `the rule's check finds a stream raised past a Sink`(): Unit = runBlocking {
        val service = Service()
        service.commit("d-0", "sales")
        service.claims(completed = true)
        val second = service.commit("d-0", "legal")
        // What a stamp of the log alone, as far as the history goes, would do.
        service.log.accessWalks.stamp(AccessStamp(ref("d-0"), derived("legal"), 2, EPOCH, 1, 3)).assert().isEqualTo(2)
        runCatching { service.keepsTheRule() }.exceptionOrNull().assert().isInstanceOf(AssertionError::class.java)
        service.sinksPass(second)
        service.keepsTheRule()
    }

    private companion object {
        const val SEEDS = 60
        const val STEPS = 100

        /** The aggregates, the first of which are committed before the walk is claimed. */
        val IDS = listOf("d-0", "d-1", "d-2", "d-3")
        const val CLAIMED_IDS = 3
        val DEPARTMENTS = listOf("sales", "eng", "legal", "ops")

        /** The Sinks and `wow.access` take more steps than the rest, so that they get ahead now and then. */
        val WEIGHTED = Step.entries + listOf(Step.SINK_READ, Step.SINK_WRITE, Step.SINK_CHECKPOINT, Step.FOLLOW)

        const val MAX_STREAMS = 40L
        const val MAX_CUTS = 2
        const val CUTS = 4
        const val ENDS_ONE_IN = 7
        const val PARKS_ONE_IN = 3
        const val MAX_ROUNDS = 400
    }
}
