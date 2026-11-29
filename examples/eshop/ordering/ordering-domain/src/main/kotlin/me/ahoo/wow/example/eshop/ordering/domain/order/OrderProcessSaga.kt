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

package me.ahoo.wow.example.eshop.ordering.domain.order

import me.ahoo.wow.api.annotation.Name
import me.ahoo.wow.api.annotation.OnCommitted
import me.ahoo.wow.api.annotation.OnEvent
import me.ahoo.wow.api.annotation.OnRejected
import me.ahoo.wow.api.annotation.Saga
import me.ahoo.wow.api.annotation.Sends
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.StateTypedEvent
import me.ahoo.wow.example.eshop.inventory.api.stock.CommitReservation
import me.ahoo.wow.example.eshop.inventory.api.stock.ReleaseReservation
import me.ahoo.wow.example.eshop.inventory.api.stock.ReserveStock
import me.ahoo.wow.example.eshop.ordering.api.order.AwaitStockValidation
import me.ahoo.wow.example.eshop.ordering.api.order.CancelOrder
import me.ahoo.wow.example.eshop.ordering.api.order.ConfirmOrderStock
import me.ahoo.wow.example.eshop.ordering.api.order.OrderAwaitingValidation
import me.ahoo.wow.example.eshop.ordering.api.order.OrderCancelled
import me.ahoo.wow.example.eshop.ordering.api.order.OrderShipped
import me.ahoo.wow.example.eshop.ordering.api.order.OrderStockStep
import me.ahoo.wow.example.eshop.ordering.api.order.OrderSubmitted

/**
 * The order process, after the classic eShop's `OrderProcessor`: it drives an order through the stock validation in
 * the inventory context, and compensates when the inventory refuses.
 *
 * - [onOrderSubmitted]: a submitted order moves on to await its stock validation.
 * - [onStockStep]: the order's steps in the inventory, in the order of its commits: an order awaiting its validation
 *   reserves each product's stock, its lines of one product added up; a cancelled order releases what the inventory
 *   reserved for it, a product reserved for nothing releasing nothing; a shipped order commits its reservations. The
 *   inventory is another context: the commands go to its command topic, `wow.eshop-inventory.commands`.
 * - [onReserveCommitted]: a reservation the inventory commits comes back as a receipt on `wow.eshop-ordering.receipts`
 *   and confirms the order's product: the receipt names the stock, whose id is the product's.
 * - [onReserveRejected]: a reservation the inventory rejects (a short stock, a product it has no stock of) comes back
 *   as a receipt on the same topic and cancels the order.
 *
 * [onReserveCommitted] is a hop of a wait chain: a checkout's `Wow-Wait` follows the reservations to their commit in
 * the inventory, then their receipts back to it, and on into the confirmations it derives.
 *
 * Each handler names only its target's id: the contract the inventory api's jar carries assigns
 * the reservations to the inventory's stock (whose id is the product's), the ordering's own Manifest assigns
 * the order's commands to the order, and each command is in the tenant of the commit or receipt it answers.
 */
@Saga
class OrderProcessSaga {
    // region derive
    @OnEvent
    fun onOrderSubmitted(
        event: StateTypedEvent<OrderState, OrderSubmitted>
    ): CommandRequest<AwaitStockValidation> = AwaitStockValidation.toCommandRequest(event.ref.id)
    // endregion

    /**
     * The order's steps in the inventory, from one handler of the order's commits: an order awaiting its validation
     * reserves each product's stock, its lines of one product added up; a cancelled order releases what the inventory
     * reserved for it, a product reserved for nothing releasing nothing; a shipped order commits its reservations. One
     * subscription takes the order's commits in version order, and the next only once the commands of the one before
     * are on the inventory's command topic, which keeps one stock's commands in that order: a release or a commit never
     * reaches a stock before the order's reservation (#7427).
     *
     * Its name, `OrderProcessSaga.onOrderAwaitingValidation`, is the subscription the checkout waits on, and its
     * checkpoint: `@Name` keeps both across the merge of the three handlers into this one.
     *
     * A shipped order commits its reservations. The saga declares no `@OnRejected` handler of `CommitReservation`, on
     * purpose: the inventory rejects one only when the order's reservation is gone
     * (`EshopInventoryContract.Stock.Errors.NO_RESERVATION`), which a shipped order never meets unless something went
     * wrong. Its receipt comes back from the inventory and, no handler taking it, parks the order at once, its reason
     * naming the code, where an operator sees it.
     */
    @OnEvent
    @Name("onOrderAwaitingValidation")
    @Sends(derives = [ReserveStock::class, ReleaseReservation::class, CommitReservation::class])
    fun onStockStep(event: StateTypedEvent<OrderState, OrderStockStep>): List<CommandRequest<*>> =
        when (event.event) {
            OrderAwaitingValidation -> event.state.quantities().map { (productId, quantity) ->
                ReserveStock(event.ref.id, quantity).toCommandRequest(productId)
            }

            is OrderCancelled -> event.state.products().map { productId ->
                ReleaseReservation(event.ref.id).toCommandRequest(productId)
            }

            OrderShipped -> event.state.products().map { productId ->
                CommitReservation(event.ref.id).toCommandRequest(productId)
            }
        }

    // region committed
    /** A product the inventory reserved confirms it on the order that asked for it. */
    @OnCommitted
    fun onReserveCommitted(
        committed: CommandReceipt.Committed<ReserveStock>
    ): CommandRequest<ConfirmOrderStock> =
        ConfirmOrderStock(committed.ref.id).toCommandRequest(committed.source.id)
    // endregion

    // region rejected
    /** A product the inventory cannot reserve cancels the order that asked for it. */
    @OnRejected
    fun onReserveRejected(rejected: CommandReceipt.Rejected<ReserveStock>): CommandRequest<CancelOrder> =
        CancelOrder("${rejected.ref.id} cannot be reserved: ${rejected.error.message}")
            .toCommandRequest(rejected.source.id)
    // endregion

    // region release-rejected
    /**
     * A release the inventory rejects for a product it has no stock of needs no compensation: that product reserved
     * nothing either, so the handler accepts that code and derives nothing. Any other code is one it does not expect:
     * the order parks at once, its reason naming the code, as without a handler.
     */
    @OnRejected
    fun onReleaseRejected(rejected: CommandReceipt.Rejected<ReleaseReservation>) =
        rejected.accept(FrameworkCodes.AGGREGATE_NOT_FOUND)
    // endregion
}
