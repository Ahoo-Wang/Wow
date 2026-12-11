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

import { describe, expect, it } from "vitest";
import { contextDetail, contextLevel, focus } from "./levels.ts";
import { eshopManifests } from "./testing.ts";
import {
  topologyOf,
  type EdgeKind,
  type Topology,
  type TopologyNode,
} from "./topologyOf.ts";

const lines = (topology: Topology): string[] =>
  topology.edges.map((it) => `${it.kind} ${it.from} -> ${it.to}`);

const ids = (topology: { nodes: TopologyNode[] }): string[] =>
  topology.nodes.map((it) => it.id);

/** A hand-built topology: nodes as `kind id context [parent]`, edges as `kind from to`. */
const small = (nodes: string[], edges: string[]): Topology => ({
  nodes: nodes
    .map((line) => {
      const [kind, id, context, parent, extra] = line.split(" ");
      return {
        id,
        kind: kind as TopologyNode["kind"],
        context: context === "-" ? "" : context,
        label: id,
        ...(parent && parent !== "-" && { parent }),
        ...(kind === "handler" && {
          handler: "saga" as const,
          processor: id.split("/")[1].split(".")[0],
        }),
        ...(extra === "system" && { system: true }),
      };
    })
    .sort((a, b) => (a.id < b.id ? -1 : a.id > b.id ? 1 : 0)),
  edges: edges.map((line) => {
    const [kind, from, to] = line.split(" ");
    return { from, to, kind: kind as EdgeKind };
  }),
  contexts: [],
});

describe("levels of the eShop topology", () => {
  const topology = topologyOf({ manifests: eshopManifests() });

  it("L0 merges the edges between two contexts, counting commands and events", () => {
    const level = contextLevel(topology);
    expect(ids(level)).toEqual([
      "eshop-basket",
      "eshop-catalog",
      "eshop-inventory",
      "eshop-ordering",
      "eshop-payment",
    ]);
    expect(level.links).toEqual([
      // BasketCheckoutSaga calls SubmitOrder.
      { from: "eshop-basket", to: "eshop-ordering", commands: 1, events: 0 },
      // ReleaseReservation's rejection, ReserveStock's rejection and commit.
      { from: "eshop-inventory", to: "eshop-ordering", commands: 2, events: 0 },
      // OrderProcessSaga derives Commit-, Release- and ReserveStock.
      { from: "eshop-ordering", to: "eshop-inventory", commands: 3, events: 0 },
      // CancelOrder's and PayOrder's rejections; OrderStockConfirmed.
      { from: "eshop-ordering", to: "eshop-payment", commands: 2, events: 1 },
      // OrderPaymentSaga derives CancelOrder and PayOrder.
      { from: "eshop-payment", to: "eshop-ordering", commands: 2, events: 0 },
    ]);
  });

  it("L1 of ordering folds its handlers into processors, with no command or event", () => {
    const detail = contextDetail(topology, "eshop-ordering");
    expect(ids(detail)).toEqual([
      "eshop-basket",
      "eshop-inventory",
      "eshop-ordering.order",
      "eshop-ordering/OrderProcessSaga",
      "eshop-ordering/OrderSummaryProjection",
      "eshop-ordering/ShipmentNotifier",
      "eshop-payment",
    ]);
    expect(
      detail.nodes.find((it) => it.id === "eshop-ordering/OrderProcessSaga"),
    ).toEqual({
      id: "eshop-ordering/OrderProcessSaga",
      kind: "handler",
      context: "eshop-ordering",
      parent: "eshop-ordering",
      label: "OrderProcessSaga",
      handler: "saga",
      processor: "OrderProcessSaga",
    });
    expect(lines(detail)).toEqual([
      "calls eshop-basket -> eshop-ordering.order",
      "committed eshop-inventory -> eshop-ordering/OrderProcessSaga",
      "rejected eshop-inventory -> eshop-ordering/OrderProcessSaga",
      "subscribes eshop-ordering.order -> eshop-ordering/OrderProcessSaga",
      "subscribes eshop-ordering.order -> eshop-ordering/OrderSummaryProjection",
      "subscribes eshop-ordering.order -> eshop-ordering/ShipmentNotifier",
      "rejected eshop-ordering.order -> eshop-payment",
      "subscribes eshop-ordering.order -> eshop-payment",
      "derives eshop-ordering/OrderProcessSaga -> eshop-inventory",
      "derives eshop-ordering/OrderProcessSaga -> eshop-ordering.order",
      "derives eshop-payment -> eshop-ordering.order",
    ]);
    expect(detail.contexts.map((it) => it.context)).toEqual([
      "eshop-basket",
      "eshop-inventory",
      "eshop-ordering",
      "eshop-payment",
    ]);
  });

  it("L1 of inventory keeps its job", () => {
    const detail = contextDetail(topology, "eshop-inventory");
    expect(lines(detail)).toEqual([
      "committed eshop-inventory.stock -> eshop-ordering",
      "rejected eshop-inventory.stock -> eshop-ordering",
      "derives eshop-inventory/SupplierDeliverySaga -> eshop-inventory.stock",
      "ticks eshop-inventory/job/receive-deliveries -> eshop-inventory/SupplierDeliverySaga",
      "derives eshop-ordering -> eshop-inventory.stock",
    ]);
  });

  it("focus takes one hop up- and downstream", () => {
    const near = focus(topology, "eshop-ordering.order.SubmitOrder", 1);
    expect(ids(near)).toEqual([
      "eshop-basket/BasketCheckoutSaga.onBasketCheckedOut",
      "eshop-ordering.order.OrderSubmitted",
      "eshop-ordering.order.SubmitOrder",
    ]);
    expect(lines(near)).toEqual([
      "calls eshop-basket/BasketCheckoutSaga.onBasketCheckedOut -> eshop-ordering.order.SubmitOrder",
      "produces eshop-ordering.order.SubmitOrder -> eshop-ordering.order.OrderSubmitted",
    ]);
    expect(near.contexts.map((it) => it.context)).toEqual([
      "eshop-basket",
      "eshop-ordering",
    ]);
  });

  it("focus takes two hops by default", () => {
    const near = focus(topology, "eshop-ordering.order.SubmitOrder");
    expect(ids(near)).toEqual([
      "eshop-basket.basket.BasketCheckedOut",
      "eshop-basket/BasketCheckoutSaga.onBasketCheckedOut",
      "eshop-ordering.order.OrderSubmitted",
      "eshop-ordering.order.SubmitOrder",
      "eshop-ordering/OrderProcessSaga.onOrderSubmitted",
      "eshop-ordering/OrderSummaryProjection.onEvent",
    ]);
    expect(lines(near)).toEqual([
      "subscribes eshop-basket.basket.BasketCheckedOut -> eshop-basket/BasketCheckoutSaga.onBasketCheckedOut",
      "calls eshop-basket/BasketCheckoutSaga.onBasketCheckedOut -> eshop-ordering.order.SubmitOrder",
      "subscribes eshop-ordering.order.OrderSubmitted -> eshop-ordering/OrderProcessSaga.onOrderSubmitted",
      "subscribes eshop-ordering.order.OrderSubmitted -> eshop-ordering/OrderSummaryProjection.onEvent",
      "produces eshop-ordering.order.SubmitOrder -> eshop-ordering.order.OrderSubmitted",
    ]);
  });
});

describe("levels of small topologies", () => {
  it("L0 counts a command once across the edges it ends, and leaves out system and unresolved ends", () => {
    const topology = small(
      [
        "context a a",
        "context b b",
        "handler a/S.on a a",
        "handler a/T.on a a",
        "command b.y.Go b b.y",
        "event b.y.Went b b.y",
        "command wow.lifecycle.DeleteAggregate wow - system",
        "unresolved ?#/$defs/X - -",
      ],
      [
        "derives a/S.on b.y.Go",
        "calls a/T.on b.y.Go",
        "rejected b.y.Go a/S.on",
        "subscribes b.y.Went a/T.on",
        "derives a/S.on wow.lifecycle.DeleteAggregate",
        "derives a/S.on ?#/$defs/X",
      ],
    );
    expect(contextLevel(topology).links).toEqual([
      { from: "a", to: "b", commands: 1, events: 0 },
      { from: "b", to: "a", commands: 1, events: 1 },
    ]);
  });

  it("L1 keeps unresolved ends, drops system ends and loops, and merges equal folded edges", () => {
    const topology = small(
      [
        "context a a",
        "aggregate a.x a a",
        "command a.x.Make a a.x",
        "event a.x.Made a a.x",
        "handler a/S.on a a",
        "handler a/S.other a a",
        "command wow.lifecycle.DeleteAggregate wow - system",
        "unresolved ?#/$defs/X - -",
        "context b b",
        "context c c",
        "handler b/R.on b b",
        "handler c/R.on c c",
      ],
      [
        "produces a.x.Make a.x.Made",
        "subscribes a.x.Made a/S.on",
        "subscribes a.x.Made a/S.other",
        "derives a/S.on a.x.Make",
        "derives a/S.other a.x.Make",
        "derives a/S.on wow.lifecycle.DeleteAggregate",
        "derives a/S.on ?#/$defs/X",
        "subscribes a.x.Made b/R.on",
        "calls b/R.on c/R.on",
      ],
    );
    const detail = contextDetail(topology, "a");
    expect(ids(detail)).toEqual(["?#/$defs/X", "a.x", "a/S", "b"]);
    expect(lines(detail)).toEqual([
      "subscribes a.x -> a/S",
      "subscribes a.x -> b",
      "derives a/S -> ?#/$defs/X",
      "derives a/S -> a.x",
    ]);
  });

  it("focus walks each direction on its own, not back up what it came down", () => {
    const topology = small(
      [
        "command c c",
        "event e c",
        "handler c/H.on c",
        "event other c",
        "handler c/G.on c",
      ],
      [
        "produces c e",
        "subscribes e c/H.on",
        "subscribes other c/H.on",
        "derives c/G.on c",
      ],
    );
    expect(ids(focus(topology, "e", 1))).toEqual(["c", "c/H.on", "e"]);
    expect(ids(focus(topology, "e", 2))).toEqual([
      "c",
      "c/G.on",
      "c/H.on",
      "e",
    ]);
    expect(ids(focus(topology, "e", 0))).toEqual(["e"]);
  });
});
