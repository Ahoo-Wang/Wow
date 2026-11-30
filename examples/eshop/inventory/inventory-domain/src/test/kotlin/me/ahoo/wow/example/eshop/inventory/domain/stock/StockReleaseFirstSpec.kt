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

package me.ahoo.wow.example.eshop.inventory.domain.stock

import me.ahoo.test.asserts.assert
import me.ahoo.wow.example.eshop.inventory.api.stock.ReleaseReservation
import me.ahoo.wow.example.eshop.inventory.api.stock.ReserveStock
import me.ahoo.wow.example.eshop.inventory.api.stock.StockReceived
import me.ahoo.wow.example.eshop.inventory.api.stock.StockReserved
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

/**
 * A cancelled order's release that reaches the stock before the order's reservation leaves the reservation in place:
 * the stock holds nothing for the order yet, so the release changes nothing, and the reservation after it holds the
 * units. The cancelled order then answers the reservation's `ConfirmOrderStock` with nothing (`OrderSpec`), and nothing
 * releases them. So the order between an order's stock commands is the order process's to keep (#7427): it derives
 * them in one handler of the order's commits (`OrderProcessSagaTest`), and a stock that remembered every order it
 * released would grow with each one.
 */
class StockReleaseFirstSpec {
    @Test
    fun `a release that reaches the stock before its reservation should leave the reservation in place`() =
        aggregateSpec(stockModel(), id = PRODUCT) {
            given(StockReceived(10))
            whenCommand(ReleaseReservation(ORDER)) { expectUnchanged() }
            whenCommand(ReserveStock(ORDER, 3)) {
                expectEvents(StockReserved(ORDER, 3))
                expectState {
                    reservations.assert().containsEntry(ORDER, 3)
                    available.assert().isEqualTo(7)
                }
            }
        }

    private companion object {
        const val PRODUCT = "mug"
        const val ORDER = "alice-1"
    }
}
