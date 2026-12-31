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

package me.ahoo.wow.migrate

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test

internal class ReservationExclusionTest {
    private val order = NineXAggregate("example-service", "order")
    private val created = NineXExample.stream("order-stream-v1.json")
    private val plan = MigrationPlan(
        NineXExample.map.copy(
            aggregates = NineXExample.map.aggregates.map {
                if (it.source() == order) {
                    it.copy(reservations = listOf(ReservationMapping("order_no", "order.no", ownerId = "orderId")))
                } else {
                    it
                }
            },
        ),
        NineXExample.manifest,
    )

    private fun key(name: String, key: String, value: String) =
        NineXPreparedKey(name, key, WowJson.mapper.readTree(value), NineXPreparedKey.TTL_FOREVER)

    private fun scope(tenantId: String) =
        ReservationScope.of(NineXExample.orderModel.type, tenantId, "order.no", ReservationTenancy.TENANT)

    @Test
    fun `a key of the empty id is left out with the instance the map excludes, one of the id (empty) is not`(): Unit =
        runTest {
            val named = InMemoryNineXEventSource(
                listOf("", RefusedIds.EMPTY).map { id ->
                    created.copy(id = "s$id", aggregateId = NineXAggregateId(id, "(0)"))
                },
            )
            val pair = listOf(
                key("order_no", "NO-1", """{"orderId":""}"""),
                key("order_no", "NO-2", """{"orderId":"${RefusedIds.EMPTY}"}"""),
            )
            val excluded = Exclusion(
                aggregate = "example-service.order",
                reason = "A 9.x defect",
                stream = RefusedIds.EMPTY,
            )
            val excluding = MigrationPlan(plan.map.copy(excluded = listOf(excluded)), NineXExample.manifest)
            val literal = NineXExample.orderModel.type.ref("(0)", RefusedIds.EMPTY)
            val found = scope("(0)").let { KeyOwner.Found(literal, it, it.digestOf("NO-2")) }
            val leftOut = KeyOwner.Unresolved(
                "its owner, the 9.x stream example-service.order \"(empty)\", is excluded: A 9.x defect",
                excluded = true,
            )
            excluding.reservations.getValue("order_no").ownersOf(pair, named).assert().containsExactly(leftOut, found)
            plan.reservations.getValue("order_no").ownersOf(pair, named).assert()
                .containsExactly(KeyOwner.Unresolved("its value has no id at orderId"), found)

            // The comparison counts the one left out, and finds the other reserved.
            val store = InMemoryReservationStore()
            val reports = mutableListOf<String>()
            store.give(scope("(0)"), "NO-2", literal)
            suspend fun compared(targetPlan: MigrationPlan) = ReservationComparison(
                named,
                InMemoryNineXReservationSource(pair),
                targetPlan,
                { store },
                { OneByOneReservationBatchOps(store) },
                2,
                report = { reports += it },
            ).compare("order_no")
            compared(excluding).also {
                it.passed.assert().isTrue()
                it.excluded.assert().isEqualTo(1)
                it.compared.assert().isEqualTo(1)
            }
            reports.filter { it.startsWith("DIFFERS") }.assert().isEmpty()
            compared(plan).passed.assert().isFalse()
            reports.filter { it.startsWith("DIFFERS") }.assert()
                .containsExactly("DIFFERS PrepareKey order_no/NO-1: its value has no id at orderId")
        }
}
