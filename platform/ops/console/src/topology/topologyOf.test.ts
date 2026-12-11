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

/**
 * The topology of the five eShop services, read from their Manifest
 * baselines in place: the edges a reader writes down from those files, and
 * the properties that hold for any input.
 */

import { describe, expect, it } from "vitest";
import { eshopManifests } from "./testing.ts";
import { topologyOf, type Topology } from "./topologyOf.ts";

const edgeLines = (topology: Topology): string[] =>
  topology.edges.map((it) => `${it.kind} ${it.from} -> ${it.to}`);

/** Written from the five baselines, in the topology's order: from, to, kind. */
const ESHOP_EDGES = [
  "produces eshop-basket.basket.AddBasketItem -> eshop-basket.basket.BasketItemAdded",
  "subscribes eshop-basket.basket.BasketCheckedOut -> eshop-basket/BasketCheckoutSaga.onBasketCheckedOut",
  "produces eshop-basket.basket.ChangeBasketItemQuantity -> eshop-basket.basket.BasketItemQuantityChanged",
  "produces eshop-basket.basket.CheckoutBasket -> eshop-basket.basket.BasketCheckedOut",
  "produces eshop-basket.basket.ClearBasket -> eshop-basket.basket.BasketCleared",
  "produces eshop-basket.basket.RemoveBasketItem -> eshop-basket.basket.BasketItemRemoved",
  "calls eshop-basket/BasketCheckoutSaga.onBasketCheckedOut -> eshop-ordering.order.SubmitOrder",
  "produces eshop-catalog.brand.CreateBrand -> eshop-catalog.brand.BrandCreated",
  "produces eshop-catalog.brand.RenameBrand -> eshop-catalog.brand.BrandRenamed",
  "produces eshop-catalog.category.CreateCategory -> eshop-catalog.category.CategoryCreated",
  "produces eshop-catalog.category.RenameCategory -> eshop-catalog.category.CategoryRenamed",
  "produces eshop-catalog.product.ChangeProductPrice -> eshop-catalog.product.ProductPriceChanged",
  "produces eshop-catalog.product.CreateProduct -> eshop-catalog.product.ProductCreated",
  "produces eshop-catalog.product.DelistProduct -> eshop-catalog.product.ProductDelisted",
  "produces eshop-catalog.product.DiscontinueProduct -> eshop-catalog.product.ProductDiscontinued",
  "produces eshop-catalog.product.DiscontinueProduct -> wow.lifecycle.AggregateDeleted",
  "produces eshop-catalog.product.PublishProduct -> eshop-catalog.product.ProductPublished",
  "produces eshop-catalog.product.UpdateProduct -> eshop-catalog.product.ProductUpdated",
  "produces eshop-inventory.stock.CommitReservation -> eshop-inventory.stock.ReservationCommitted",
  "produces eshop-inventory.stock.ReceiveStock -> eshop-inventory.stock.StockReceived",
  "produces eshop-inventory.stock.ReleaseReservation -> eshop-inventory.stock.ReservationReleased",
  "rejected eshop-inventory.stock.ReleaseReservation -> eshop-ordering/OrderProcessSaga.onReleaseRejected",
  "produces eshop-inventory.stock.ReserveStock -> eshop-inventory.stock.StockReserved",
  "committed eshop-inventory.stock.ReserveStock -> eshop-ordering/OrderProcessSaga.onReserveCommitted",
  "rejected eshop-inventory.stock.ReserveStock -> eshop-ordering/OrderProcessSaga.onReserveRejected",
  "derives eshop-inventory/SupplierDeliverySaga.onSchedule -> eshop-inventory.stock.ReceiveStock",
  "ticks eshop-inventory/job/receive-deliveries -> eshop-inventory/SupplierDeliverySaga.onSchedule",
  "schedules eshop-ordering.order -> eshop-ordering.order.CancelOrder",
  "produces eshop-ordering.order.AwaitStockValidation -> eshop-ordering.order.OrderAwaitingValidation",
  "produces eshop-ordering.order.CancelOrder -> eshop-ordering.order.OrderCancelled",
  "rejected eshop-ordering.order.CancelOrder -> eshop-payment/OrderPaymentSaga.onCancelRejected",
  "produces eshop-ordering.order.ConfirmOrderStock -> eshop-ordering.order.OrderStockConfirmed",
  "produces eshop-ordering.order.ConfirmOrderStock -> eshop-ordering.order.OrderStockItemConfirmed",
  "subscribes eshop-ordering.order.OrderAwaitingValidation -> eshop-ordering/OrderProcessSaga.onOrderAwaitingValidation",
  "subscribes eshop-ordering.order.OrderAwaitingValidation -> eshop-ordering/OrderSummaryProjection.onEvent",
  "subscribes eshop-ordering.order.OrderCancelled -> eshop-ordering/OrderProcessSaga.onOrderAwaitingValidation",
  "subscribes eshop-ordering.order.OrderCancelled -> eshop-ordering/OrderSummaryProjection.onEvent",
  "subscribes eshop-ordering.order.OrderPaid -> eshop-ordering/OrderSummaryProjection.onEvent",
  "subscribes eshop-ordering.order.OrderShipped -> eshop-ordering/OrderProcessSaga.onOrderAwaitingValidation",
  "subscribes eshop-ordering.order.OrderShipped -> eshop-ordering/OrderSummaryProjection.onEvent",
  "subscribes eshop-ordering.order.OrderShipped -> eshop-ordering/ShipmentNotifier.onOrderShipped",
  "subscribes eshop-ordering.order.OrderStockConfirmed -> eshop-ordering/OrderSummaryProjection.onEvent",
  "subscribes eshop-ordering.order.OrderStockConfirmed -> eshop-payment/OrderPaymentSaga.onOrderStockConfirmed",
  "subscribes eshop-ordering.order.OrderStockItemConfirmed -> eshop-ordering/OrderSummaryProjection.onEvent",
  "subscribes eshop-ordering.order.OrderSubmitted -> eshop-ordering/OrderProcessSaga.onOrderSubmitted",
  "subscribes eshop-ordering.order.OrderSubmitted -> eshop-ordering/OrderSummaryProjection.onEvent",
  "produces eshop-ordering.order.PayOrder -> eshop-ordering.order.OrderPaid",
  "rejected eshop-ordering.order.PayOrder -> eshop-payment/OrderPaymentSaga.onPayRejected",
  "produces eshop-ordering.order.ShipOrder -> eshop-ordering.order.OrderShipped",
  "produces eshop-ordering.order.SubmitOrder -> eshop-ordering.order.OrderSubmitted",
  "derives eshop-ordering/OrderProcessSaga.onOrderAwaitingValidation -> eshop-inventory.stock.CommitReservation",
  "derives eshop-ordering/OrderProcessSaga.onOrderAwaitingValidation -> eshop-inventory.stock.ReleaseReservation",
  "derives eshop-ordering/OrderProcessSaga.onOrderAwaitingValidation -> eshop-inventory.stock.ReserveStock",
  "derives eshop-ordering/OrderProcessSaga.onOrderSubmitted -> eshop-ordering.order.AwaitStockValidation",
  "derives eshop-ordering/OrderProcessSaga.onReserveCommitted -> eshop-ordering.order.ConfirmOrderStock",
  "derives eshop-ordering/OrderProcessSaga.onReserveRejected -> eshop-ordering.order.CancelOrder",
  "transforms eshop-payment.payment.ChargebackNotified -> eshop-payment.payment.RefundPayment",
  "produces eshop-payment.payment.ConfirmPayment -> eshop-payment.payment.PaymentSucceeded",
  "produces eshop-payment.payment.FailPayment -> eshop-payment.payment.PaymentFailed",
  "subscribes eshop-payment.payment.PaymentFailed -> eshop-payment/OrderPaymentSaga.onPaymentFailed",
  "subscribes eshop-payment.payment.PaymentRequested -> eshop-payment/PaymentGatewaySaga.onPaymentRequested",
  "subscribes eshop-payment.payment.PaymentSucceeded -> eshop-payment/OrderPaymentSaga.onPaymentSucceeded",
  "produces eshop-payment.payment.RefundPayment -> eshop-payment.payment.PaymentRefunded",
  "produces eshop-payment.payment.RequestPayment -> eshop-payment.payment.PaymentRequested",
  "derives eshop-payment/OrderPaymentSaga.onOrderStockConfirmed -> eshop-payment.payment.RequestPayment",
  "derives eshop-payment/OrderPaymentSaga.onPayRejected -> eshop-payment.payment.RefundPayment",
  "derives eshop-payment/OrderPaymentSaga.onPaymentFailed -> eshop-ordering.order.CancelOrder",
  "derives eshop-payment/OrderPaymentSaga.onPaymentSucceeded -> eshop-ordering.order.PayOrder",
  "derives eshop-payment/PaymentGatewaySaga.onPaymentRequested -> eshop-payment.payment.ConfirmPayment",
  "derives eshop-payment/PaymentGatewaySaga.onPaymentRequested -> eshop-payment.payment.FailPayment",
];

/** Every order of `items`. */
const permutations = <T>(items: readonly T[]): T[][] =>
  items.length <= 1
    ? [[...items]]
    : items.flatMap((item, index) =>
        permutations([...items.slice(0, index), ...items.slice(index + 1)]).map(
          (rest) => [item, ...rest],
        ),
      );

describe("topologyOf over the eShop Manifests", () => {
  const manifests = eshopManifests();
  const topology = topologyOf({ manifests });
  const nodes = new Map(topology.nodes.map((it) => [it.id, it]));

  it("draws exactly the edges the Manifests state", () => {
    expect(edgeLines(topology)).toEqual(ESHOP_EDGES);
  });

  it("has the nodes of every context, aggregate, handler and job", () => {
    const count = (kind: string, system = false) =>
      topology.nodes.filter((it) => it.kind === kind && !!it.system === system)
        .length;
    expect(topology.nodes).toHaveLength(97);
    expect(count("context")).toBe(5);
    expect(count("aggregate")).toBe(7);
    expect(count("command")).toBe(30);
    expect(count("event")).toBe(30);
    expect(count("handler")).toBe(15);
    expect(count("job")).toBe(1);
    expect(count("unresolved")).toBe(0);
    expect(count("command", true)).toBe(8);
    expect(count("event", true)).toBe(1);
    expect(nodes.get("eshop-ordering/OrderSummaryProjection.onEvent")).toEqual({
      id: "eshop-ordering/OrderSummaryProjection.onEvent",
      kind: "handler",
      context: "eshop-ordering",
      parent: "eshop-ordering",
      label: "OrderSummaryProjection.onEvent",
      handler: "projection",
      processor: "OrderSummaryProjection",
    });
    expect(nodes.get("eshop-inventory/job/receive-deliveries")?.label).toBe(
      "receive-deliveries (0 0 6 * * * UTC)",
    );
    expect(nodes.get("wow.lifecycle.DeleteAggregate")).toEqual({
      id: "wow.lifecycle.DeleteAggregate",
      kind: "command",
      context: "wow",
      label: "DeleteAggregate",
      system: true,
    });
    expect(topology.nodes.filter((it) => it.undeclared)).toEqual([]);
    expect(topology.contexts).toEqual(
      ["basket", "catalog", "inventory", "ordering", "payment"].map((it) => ({
        context: `eshop-${it}`,
        status: "read",
        service: `eshop-${it}-service`,
      })),
    );
  });

  it("lands every reference of the Manifests on an edge to a node", () => {
    for (const edge of topology.edges) {
      expect(nodes.has(edge.from), edge.from).toBe(true);
      expect(nodes.has(edge.to), edge.to).toBe(true);
    }
    const contexts = new Map(
      manifests.flatMap((it) => it.contexts).map((it) => [it.name, it]),
    );
    const references = new Map<string, number>();
    const add = (kind: string, count: number) =>
      references.set(kind, (references.get(kind) ?? 0) + count);
    for (const context of contexts.values()) {
      for (const aggregate of context.aggregates) {
        add("schedules", aggregate.schedules?.length ?? 0);
        for (const command of aggregate.commands) {
          add("produces", command.produces?.length ?? 0);
          add("transforms", command.transformsTo?.length ?? 0);
        }
      }
      for (const subscription of context.subscriptions) {
        add("derives", subscription.derives?.length ?? 0);
        add("calls", subscription.calls?.length ?? 0);
        add("schedules", subscription.schedules?.length ?? 0);
        add("rejected", subscription.rejected?.length ?? 0);
        add("committed", subscription.committed?.length ?? 0);
        add("ticks", subscription.job ? 1 : 0);
        if (subscription.job || subscription.rejected || subscription.committed)
          continue;
        const source = contexts.get(
          subscription.source.context ?? context.name,
        )!;
        for (const aggregate of source.aggregates) {
          if (!subscription.source.aggregates.includes(aggregate.name))
            continue;
          add(
            "subscribes",
            subscription.source.events.length || aggregate.events.length,
          );
        }
      }
    }
    const edges = new Map<string, number>();
    for (const edge of topology.edges)
      edges.set(edge.kind, (edges.get(edge.kind) ?? 0) + 1);
    for (const [kind, count] of references) {
      expect(edges.get(kind) ?? 0, kind).toBe(count);
    }
    expect([...edges.values()].reduce((a, b) => a + b)).toBe(
      [...references.values()].reduce((a, b) => a + b),
    );
  });

  it("gives byte-identical output for all 120 orders of the Manifests", () => {
    const expected = JSON.stringify(topology);
    const orders = permutations(manifests);
    expect(orders).toHaveLength(120);
    for (const order of orders) {
      expect(JSON.stringify(topologyOf({ manifests: order }))).toBe(expected);
    }
  });

  it("never draws an edge from an event straight to a command", () => {
    for (const edge of topology.edges) {
      expect(
        [nodes.get(edge.from)?.kind, nodes.get(edge.to)?.kind],
        `${edge.from} -> ${edge.to}`,
      ).not.toEqual(["event", "command"]);
    }
  });
});
