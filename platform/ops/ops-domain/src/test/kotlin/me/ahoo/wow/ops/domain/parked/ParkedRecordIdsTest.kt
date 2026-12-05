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

package me.ahoo.wow.ops.domain.parked

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.ops.api.parked.ParkedRecorded
import me.ahoo.wow.ops.api.parked.ParkedResolution
import me.ahoo.wow.ops.api.parked.ParkedResolved
import me.ahoo.wow.ops.api.parked.RecordParked
import me.ahoo.wow.ops.api.parked.RecordResolved
import me.ahoo.wow.ops.domain.parked.ParkedSpec.Companion.AGGREGATE
import me.ahoo.wow.ops.domain.parked.ParkedSpec.Companion.ENTRY
import me.ahoo.wow.ops.domain.parked.ParkedSpec.Companion.ID
import me.ahoo.wow.ops.domain.parked.ParkedSpec.Companion.RESOLUTION
import me.ahoo.wow.ops.domain.parked.ParkedSpec.Companion.SUBSCRIPTION
import me.ahoo.wow.ops.domain.parked.ParkedSpec.Companion.entry
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * The rule of the parked entry's id (`Ledger.parkedId`): every record the owning service's ledger publishes, the
 * parking ([RecordParked]) and the resolution ([RecordResolved]), lands only on the entry its service, subscription
 * and aggregate hash to, and only when the entry recorded there is that one: a record of another entry is refused
 * ([ParkedRejections.MISMATCHED]), one whose fields name no entry is invalid, and a record of the entry itself is
 * taken as before. The intake of `wow.ops.commands` is guarded by no authorizer, so this check is the only one a record
 * meets.
 */
class ParkedRecordIdsTest {
    /**
     * A row: [given] events recorded under [id], then [record]: refused with [refused] and a message naming [names], or,
     * when [refused] is null, taken as before, committing [ParkedResolved] or [ParkedRecorded].
     */
    class Row(
        private val name: String,
        val id: String,
        val given: List<Any>,
        val record: Any,
        val refused: String?,
        val names: List<String> = emptyList(),
    ) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a record lands only on the entry it names`(row: Row) {
        aggregateSpec(parkedModel(), id = row.id) {
            if (row.given.isNotEmpty()) given(*row.given.toTypedArray())
            whenCommand(row.record) {
                val code = row.refused
                if (code == null) {
                    expectEventTypes(if (row.record is RecordResolved) ParkedResolved::class else ParkedRecorded::class)
                } else {
                    expectRejected(code) { row.names.forEach { message.assert().contains(it) } }
                }
            }
        }
    }

    companion object {
        private val ANOTHER_SERVICE_ID =
            Ledger.parkedId("another-service", "eshop-payment", SUBSCRIPTION, AGGREGATE.toRef())
        private val BOBS = RESOLUTION.copy(aggregate = AGGREGATE.copy(id = "bob-2"))

        @JvmStatic
        fun rows(): List<Row> = refusedResolutions() + others()

        /** The resolutions of another entry than the one recorded under the id they are sent to. */
        private fun refusedResolutions(): List<Row> = listOf(
            // #7911: another aggregate's resolution, delivered under this entry's id.
            Row(
                "#7911 a resolution of another aggregate under this entry's id",
                ID,
                listOf(ParkedRecorded(ENTRY)),
                RecordResolved(BOBS),
                ParkedRejections.MISMATCHED,
                listOf("bob-2", ID),
            ),
            // #7911: this aggregate's resolution, delivered under another service's entry.
            Row(
                "#7911 a resolution of this entry under another service's id",
                ANOTHER_SERVICE_ID,
                listOf(ParkedRecorded(entry("service" to "another-service"))),
                RecordResolved(RESOLUTION),
                ParkedRejections.MISMATCHED,
                listOf(ID),
            ),
            Row(
                "a resolution of this entry under its id, where another entry is recorded (a hash collision)",
                ID,
                listOf(ParkedRecorded(entry("aggregate" to AGGREGATE.copy(id = "bob-2")))),
                RecordResolved(RESOLUTION),
                ParkedRejections.MISMATCHED,
                listOf("bob-2", "alice-1"),
            ),
            Row(
                "a resolution of another context's entry under this entry's id",
                ID,
                listOf(ParkedRecorded(ENTRY)),
                RecordResolved(RESOLUTION.copy(context = "eshop-order")),
                ParkedRejections.MISMATCHED,
                listOf(ID),
            ),
            Row(
                "a resolution of another subscription's entry under this entry's id",
                ID,
                listOf(ParkedRecorded(ENTRY)),
                RecordResolved(RESOLUTION.copy(subscription = "PaymentGatewaySaga.onPaymentRefunded")),
                ParkedRejections.MISMATCHED,
                listOf("onPaymentRefunded", ID),
            ),
            Row(
                "a resolution that names no service",
                ID,
                listOf(ParkedRecorded(ENTRY)),
                RecordResolved(RESOLUTION.copy(service = " ")),
                ParkedRejections.INVALID,
                listOf("service"),
            ),
        )

        /** A parking of another entry, and the entry's own records, taken as before. */
        private fun others(): List<Row> = listOf(
            Row(
                "a parking of another aggregate under this entry's id",
                ID,
                emptyList(),
                RecordParked(entry("aggregate" to AGGREGATE.copy(id = "bob-2"))),
                ParkedRejections.MISMATCHED,
                listOf("bob-2"),
            ),
            Row("the entry's own resolution", ID, listOf(ParkedRecorded(ENTRY)), RecordResolved(RESOLUTION), null),
            Row(
                "the entry's own undated resolution",
                ID,
                listOf(ParkedRecorded(ENTRY)),
                RecordResolved(RESOLUTION.copy(failedAt = null, outcome = ParkedResolution.SKIPPED)),
                null,
            ),
            Row("the entry's own parking", ID, emptyList(), RecordParked(ENTRY), null),
        )
    }
}
