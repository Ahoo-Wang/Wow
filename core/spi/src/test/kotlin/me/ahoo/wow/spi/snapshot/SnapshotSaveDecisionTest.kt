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

package me.ahoo.wow.spi.snapshot

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Exhaustive verification of [SnapshotSaveDecision] across all 364 feasible cells (4 absent-row cells plus all 360
 * feasible `(storedVersion x storedStale x storedRev x storedEpoch x incomingEpoch x incomplete)` combinations),
 * verified against independent rule-by-rule expectations rather than duplicating `decide`.
 */
class SnapshotSaveDecisionTest {
    private val ref = AggregateType("shop", "order").ref("t1", "o-1")

    private fun incoming(
        version: Int = INCOMING_VERSION,
        stateRevision: Int = INCOMING_REV,
        epoch: Int = 2,
        incomplete: Boolean = false,
        staleVersion: Int? = null,
    ): SnapshotRecord = SnapshotRecord.of(
        ref = ref,
        version = version,
        schemaFingerprint = if (incomplete) "0123456789abcdef without *" else "0123456789abcdef",
        state = "{}",
        firstEventTime = 1,
        lastEventTime = 1,
        stateRevision = stateRevision,
        epoch = epoch,
        staleVersion = staleVersion,
        appendId = "append-$version",
    )

    @Test
    fun `absent row covers all 4 epoch and completeness combinations`() {
        val cases = listOf(
            (0 to false) to SnapshotSaveDecision.Write(null),
            (0 to true) to SnapshotSaveDecision.Write(INCOMING_VERSION),
            (2 to false) to SnapshotSaveDecision.Write(null),
            (2 to true) to SnapshotSaveDecision.Write(INCOMING_VERSION),
        )
        cases.forEach { (input, expected) ->
            val (epoch, incomplete) = input
            val decision = SnapshotSaveDecision.decide(null, incoming(epoch = epoch, incomplete = incomplete))
            decision.assert().describedAs("absent epoch=$epoch incomplete=$incomplete").isEqualTo(expected)
            decision.outcome.assert().isEqualTo(
                if (incomplete) SnapshotSaveOutcome.WrittenPending else SnapshotSaveOutcome.Written,
            )
        }
    }

    @Test
    fun `all 360 feasible existing-row cells match explicit contract rules`() {
        val storedVersions = listOf(3, 5, 7) // <, ==, > incoming(5)
        val storedStales = listOf(null, 3, 5, 8) // none, <, ==, > incoming(5)
        val storedRevs = listOf(1, 2, 3) // <, ==, > incoming(2)
        val incomingEpochs = listOf(0, 2)
        var checked = 0

        for (sv in storedVersions) {
            for (stale in storedStales) {
                for (sr in storedRevs) {
                    for (ie in incomingEpochs) {
                        // Stored epoch relative to incoming epoch: only non-negative epochs are feasible.
                        val storedEpochs = if (ie == 0) listOf(0, 1) else listOf(1, 2, 3)
                        for (se in storedEpochs) {
                            for (inc in listOf(false, true)) {
                                val head = StoredHead(sv, sr, se, stale)
                                val record = incoming(epoch = ie, incomplete = inc)
                                val actual = SnapshotSaveDecision.decide(head, record)
                                val expected = expectedDecision(sv, stale, sr, se, ie, inc)
                                actual.assert()
                                    .describedAs("sv=$sv stale=$stale sr=$sr se=$se ie=$ie inc=$inc")
                                    .isEqualTo(expected)
                                checked++
                            }
                        }
                    }
                }
            }
        }
        checked.assert().isEqualTo(360)
    }

    /** Independent specification table over the discrete test coordinates (incoming version=5, rev=2). */
    private fun expectedDecision(
        storedVersion: Int,
        storedStale: Int?,
        storedRev: Int,
        storedEpoch: Int,
        incomingEpoch: Int,
        incomplete: Boolean,
    ): SnapshotSaveDecision {
        // Case A: strictly newer version AND non-lower state revision -> always Write
        if (storedVersion == 3 && storedRev <= 2) {
            val nextStale = when {
                incomingEpoch < storedEpoch -> if (storedStale == 8) 8 else 5
                storedStale == 8 -> 8
                incomplete -> 5
                else -> null
            }
            return SnapshotSaveDecision.Write(nextStale)
        }
        // Case B: refused, but needs pending mark (higher incoming version with lower rev, prior stale, or lower epoch)
        val mustStayPending = (storedVersion == 3 && storedRev == 3) ||
            storedStale != null ||
            storedEpoch < incomingEpoch
        if (mustStayPending) {
            val target = listOfNotNull(storedStale, storedVersion, INCOMING_VERSION).max()
            return if (storedStale != null && storedStale >= target) {
                SnapshotSaveDecision.Keep(SnapshotSaveOutcome.RefusedPending)
            } else {
                SnapshotSaveDecision.MarkStale(target)
            }
        }
        // Case C: clean refusal (version >= incoming, unmarked, storedEpoch >= incomingEpoch)
        return SnapshotSaveDecision.Keep(SnapshotSaveOutcome.Refused)
    }

    @Test
    fun `incoming staleVersion is ignored and StoredHead validates invariants`() {
        val withStale = incoming(staleVersion = 99)
        SnapshotSaveDecision.decide(null, withStale).assert().isEqualTo(SnapshotSaveDecision.Write(null))
        SnapshotSaveDecision.staleAfterWrite(null, withStale).assert().isNull()
        SnapshotSaveDecision.staleAfterWrite(4, incoming(version = 5)).assert().isNull()
        SnapshotSaveDecision.staleAfterWrite(5, incoming(version = 5)).assert().isNull()
        SnapshotSaveDecision.staleAfterWrite(6, incoming(version = 5)).assert().isEqualTo(6)
        SnapshotSaveDecision.staleAfterWrite(4, incoming(version = 5, incomplete = true)).assert().isEqualTo(5)
        SnapshotSaveDecision.staleAfterWrite(6, incoming(version = 5, incomplete = true)).assert().isEqualTo(6)

        assertThrows<IllegalArgumentException> { StoredHead(0, 1, 0, null) }
        assertThrows<IllegalArgumentException> { StoredHead(1, 0, 0, null) }
        assertThrows<IllegalArgumentException> { StoredHead(1, 1, -1, null) }
        assertThrows<IllegalArgumentException> { StoredHead(1, 1, 0, 0) }
    }

    @Test
    fun `a Keep decision on a majority head stays monotonic across every later committed state`() {
        // Any later committed state has version >= old.version and epoch >= old.epoch (a rollback rewrite may lower
        // stateRevision while keeping epoch and raising/holding version). A Keep decision is always Refused or
        // RefusedPending and writes nothing: check that no later state turns a clean Refused into a missing write.
        var checked = 0
        for (oldVersion in listOf(3, 5, 7)) {
            for (oldStale in listOf(null, 3, 5, 8)) {
                for (oldRev in listOf(1, 2, 3)) {
                    for (oldEpoch in listOf(0, 1, 2, 3)) {
                        val oldHead = StoredHead(oldVersion, oldRev, oldEpoch, oldStale)
                        for (incomingEpoch in listOf(0, 2)) {
                            for (incomplete in listOf(false, true)) {
                                val inc = incoming(epoch = incomingEpoch, incomplete = incomplete)
                                val oldDecision = SnapshotSaveDecision.decide(oldHead, inc)
                                if (oldDecision !is SnapshotSaveDecision.Keep) continue
                                checked++
                                // A clean Keep(Refused) only occurs when version >= incoming.version and
                                // epoch >= incoming.epoch; no later monotonic state can ever make incoming writable.
                                if (oldDecision.outcome == SnapshotSaveOutcome.Refused) {
                                    (oldHead.version >= inc.version).assert().isTrue()
                                    (oldHead.epoch >= inc.epoch).assert().isTrue()
                                    for (laterVersion in listOf(oldVersion, 7)) {
                                        for (laterEpoch in listOf(oldEpoch, 3)) {
                                            for (laterRev in listOf(1, 2, 3)) {
                                                for (laterStale in listOf(null, laterVersion, 8)) {
                                                    val later = StoredHead(
                                                        laterVersion,
                                                        laterRev,
                                                        laterEpoch,
                                                        laterStale,
                                                    )
                                                    val laterDecision = SnapshotSaveDecision.decide(later, inc)
                                                    laterDecision.assert().isNotInstanceOf(
                                                        SnapshotSaveDecision.Write::class.java,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        (checked > 0).assert().isTrue()
    }

    private companion object {
        const val INCOMING_VERSION = 5
        const val INCOMING_REV = 2
    }
}
