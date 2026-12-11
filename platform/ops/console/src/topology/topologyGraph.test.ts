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
import {
  buildCrossContextLinks,
  buildL2Model,
  buildSearchIndex,
  computeL1EdgePath,
  computeL2CausalHighlight,
  DEFAULT_FILTERS,
  fromSnapshots,
  groupCrossLinks,
  hasL2Node,
  layoutL1,
  parseManifestJson,
  withPlaceholderContexts,
  type TopologyRecord,
} from "./topologyGraph.ts";

const SAMPLE_RECORDS: TopologyRecord[] = [
  {
    service: "eshop-basket-service",
    version: "1.0.0",
    syncedAt: "100",
    name: "eshop-basket",
    description: "Basket",
    published: [{ aggregate: "basket", topic: "wow.eshop-basket.basket.state", includeState: true }],
    aggregates: [
      {
        name: "basket",
        description: "A buyer's basket",
        commands: [
          {
            name: "CheckoutBasket",
            creation: "none",
            produces: ["BasketCheckedOut"],
            routes: [{ method: "POST", path: "/eshop-basket/basket/checkout-basket" }],
            mounted: false,
            transformsTo: null,
            description: null,
            system: false,
            internal: false,
          },
        ],
        events: [{ name: "BasketCheckedOut", revision: 1, description: null }],
        queries: ["snapshot", "events"],
        schedules: [],
        ownership: "owner",
      },
    ],
    subscriptions: [
      {
        name: "BasketCheckoutSaga.onBasketCheckedOut",
        kind: "saga",
        processor: "BasketCheckoutSaga",
        fn: "onBasketCheckedOut",
        source: { context: "eshop-basket", aggregates: ["basket"], events: ["BasketCheckedOut"] },
        derives: [],
        calls: ["eshop-ordering.order.SubmitOrder"],
        schedules: [],
        rejected: null,
        committed: null,
        job: null,
      },
    ],
  },
  {
    service: "eshop-ordering-service",
    version: "1.0.0",
    syncedAt: "100",
    name: "eshop-ordering",
    description: "Ordering",
    published: [{ aggregate: "order", topic: "wow.eshop-ordering.order.state", includeState: true }],
    aggregates: [
      {
        name: "order",
        description: "An order",
        commands: [
          {
            name: "SubmitOrder",
            creation: "required",
            produces: ["OrderSubmitted"],
            routes: [{ method: "POST", path: "/eshop-ordering/order/submit-order" }],
            mounted: false,
            transformsTo: null,
            description: null,
            system: false,
            internal: false,
          },
          {
            name: "AwaitStockValidation",
            creation: "none",
            produces: ["OrderAwaitingValidation"],
            routes: [],
            mounted: false,
            transformsTo: null,
            description: null,
            system: false,
            internal: false,
          },
          {
            name: "wow.lifecycle.DeleteAggregate",
            creation: "none",
            produces: null,
            routes: [],
            mounted: false,
            transformsTo: null,
            description: null,
            system: true,
            internal: false,
          },
        ],
        events: [
          { name: "OrderSubmitted", revision: 1, description: null },
          { name: "OrderAwaitingValidation", revision: 1, description: null },
        ],
        queries: ["snapshot", "events"],
        schedules: [],
        ownership: "owner",
      },
    ],
    subscriptions: [
      {
        name: "OrderProcessSaga.onOrderSubmitted",
        kind: "saga",
        processor: "OrderProcessSaga",
        fn: "onOrderSubmitted",
        source: { context: "eshop-ordering", aggregates: ["order"], events: ["OrderSubmitted"] },
        derives: ["eshop-ordering.order.AwaitStockValidation"],
        calls: [],
        schedules: [],
        rejected: null,
        committed: null,
        job: null,
      },
      {
        name: "OrderProcessSaga.onOrderAwaitingValidation",
        kind: "saga",
        processor: "OrderProcessSaga",
        fn: "onOrderAwaitingValidation",
        source: {
          context: "eshop-ordering",
          aggregates: ["order"],
          events: ["OrderAwaitingValidation"],
        },
        derives: ["eshop-inventory.stock.ReserveStock"],
        calls: [],
        schedules: [],
        rejected: null,
        committed: null,
        job: null,
      },
      {
        name: "OrderProcessSaga.onReserveRejected",
        kind: "saga",
        processor: "OrderProcessSaga",
        fn: "onReserveRejected",
        source: { context: null, aggregates: [], events: [] },
        derives: [],
        calls: [],
        schedules: [],
        rejected: ["eshop-inventory.stock.ReserveStock"],
        committed: null,
        job: null,
      },
      {
        name: "OrderSummaryProjection.onEvent",
        kind: "projection",
        processor: "OrderSummaryProjection",
        fn: "onEvent",
        source: { context: "eshop-ordering", aggregates: ["order"], events: [] },
        derives: [],
        calls: [],
        schedules: [],
        rejected: null,
        committed: null,
        job: null,
      },
      {
        name: "ShipmentNotifier.onOrderSubmitted",
        kind: "reactor",
        processor: "ShipmentNotifier",
        fn: "onOrderSubmitted",
        source: { context: "eshop-ordering", aggregates: ["order"], events: ["OrderSubmitted"] },
        derives: [],
        calls: [],
        schedules: [],
        rejected: null,
        committed: null,
        job: null,
      },
    ],
  },
];

describe("topologyGraph", () => {
  it("derives cross-context call, derive, receipt links and placeholder external contexts", () => {
    const links = buildCrossContextLinks(SAMPLE_RECORDS);
    expect(links.map((l) => `${l.fromContext}->${l.toContext}:${l.protocol}`)).toEqual([
      "eshop-basket->eshop-ordering:call",
      "eshop-ordering->eshop-inventory:derive",
      "eshop-inventory->eshop-ordering:receipt",
    ]);

    const grouped = groupCrossLinks(links);
    expect(grouped).toHaveLength(3);

    const withPlaceholders = withPlaceholderContexts(SAMPLE_RECORDS, links);
    const inventory = withPlaceholders.find((r) => r.name === "eshop-inventory");
    expect(inventory?.placeholder).toBe(true);
  });

  it("builds L2 model grouped by peer context and computes handler-level causal highlight", () => {
    const links = buildCrossContextLinks(SAMPLE_RECORDS);
    const records = withPlaceholderContexts(SAMPLE_RECORDS, links);
    const model = buildL2Model(records, links, "eshop-ordering", DEFAULT_FILTERS)!;

    // System commands are hidden by default.
    expect(model.commands.map((c) => c.cmd.name)).toEqual([
      "SubmitOrder",
      "AwaitStockValidation",
    ]);
    // Inbound grouped by peer context: eshop-basket (sync call) and eshop-inventory (receipt).
    expect(model.inboundGroups.map((g) => g.peerContext)).toEqual([
      "eshop-basket",
      "eshop-inventory",
    ]);
    // Outbound grouped by peer context: eshop-inventory (derive).
    expect(model.outboundGroups.map((g) => g.peerContext)).toEqual([
      "eshop-inventory",
    ]);
    // All 3 processor kinds are included: SAGA, Projection, Reactor.
    expect(model.procs.map((p) => `${p.name}:${p.kind}`)).toEqual([
      "OrderProcessSaga:saga",
      "OrderSummaryProjection:projection",
      "ShipmentNotifier:reactor",
    ]);

    // Handler-level precision: selecting SubmitOrder traces through onOrderSubmitted -> AwaitStockValidation -> onOrderAwaitingValidation -> eshop-inventory,
    // without pulling in the unrelated onReserveRejected handler.
    const highlight = computeL2CausalHighlight(model, "cmd:order.SubmitOrder");
    expect(highlight.nodeSet.has("evt:order.OrderSubmitted")).toBe(true);
    expect(highlight.nodeSet.has("hdl:OrderProcessSaga.onOrderSubmitted")).toBe(true);
    expect(highlight.nodeSet.has("cmd:order.AwaitStockValidation")).toBe(true);
    expect(highlight.nodeSet.has("hdl:OrderProcessSaga.onOrderAwaitingValidation")).toBe(true);
    expect(highlight.nodeSet.has("out-grp:eshop-inventory")).toBe(true);
    expect(highlight.nodeSet.has("hdl:OrderProcessSaga.onReserveRejected")).toBe(false);
    expect(highlight.nodeSet.has("in-grp:eshop-basket")).toBe(true);
  });

  it("parses snapshots and raw manifest JSON cleanly", () => {
    const active = fromSnapshots([
      {
        aggregateId: "eshop-ordering",
        state: {
          service: "eshop-ordering-service",
          version: "1.0.0",
          digest: "abc",
          status: "active",
          removed: false,
          syncedAt: "100",
          context: { name: "eshop-ordering", aggregates: [], subscriptions: [], published: [] },
        },
      },
      {
        aggregateId: "retired-ctx",
        state: {
          service: "retired-service",
          digest: "def",
          status: "removed",
          removed: true,
          syncedAt: "100",
          context: { name: "retired-ctx", aggregates: [], subscriptions: [], published: [] },
        },
      },
    ]);
    expect(active.map((r) => r.name)).toEqual(["eshop-ordering"]);

    const parsed = parseManifestJson({
      service: { name: "demo-service", version: "2.0.0" },
      contexts: [
        {
          name: "demo",
          aggregates: [{ name: "item", commands: [{ name: "CreateItem", produces: ["ItemCreated"] }], events: [{ name: "ItemCreated", revision: 1 }] }],
          subscriptions: [{ name: "ItemProjection.onCreated", kind: "projection", function: { processor: "ItemProjection", name: "onCreated" }, source: { context: "demo", aggregates: ["item"], events: ["ItemCreated"] } }],
        },
      ],
    });
    expect(parsed).toHaveLength(1);
    expect(parsed[0].localImport).toBe(true);
    expect(parsed[0].subscriptions[0].processor).toBe("ItemProjection");
    expect(buildSearchIndex(parsed).map((h) => h.label)).toContain("CreateItem");
  });

  it("emits edges and highlights all sources for multi-event and multi-aggregate outbound subscribers", () => {
    const records: TopologyRecord[] = [
      {
        service: "ordering-service",
        version: "1.0.0",
        syncedAt: "100",
        name: "eshop-ordering",
        description: null,
        published: [
          { aggregate: "order", topic: "order.state", includeState: true },
          { aggregate: "shipment", topic: "shipment.state", includeState: true },
        ],
        aggregates: [
          {
            name: "order",
            description: null,
            commands: [],
            events: [
              { name: "OrderSubmitted", revision: 1, description: null },
              { name: "OrderCancelled", revision: 1, description: null },
            ],
            queries: [],
            schedules: [],
            ownership: "owner",
          },
          {
            name: "shipment",
            description: null,
            commands: [],
            events: [{ name: "ShipmentCreated", revision: 1, description: null }],
            queries: [],
            schedules: [],
            ownership: "owner",
          },
        ],
        subscriptions: [],
      },
      {
        service: "analytics-service",
        version: "1.0.0",
        syncedAt: "100",
        name: "eshop-analytics",
        description: null,
        published: [],
        aggregates: [],
        subscriptions: [
          {
            name: "OrderAnalyticsProjection.onLifecycle",
            kind: "projection",
            processor: "OrderAnalyticsProjection",
            fn: "onLifecycle",
            source: {
              context: "eshop-ordering",
              aggregates: ["order", "shipment"],
              events: ["OrderSubmitted", "OrderCancelled", "ShipmentCreated"],
            },
            derives: [],
            calls: [],
            schedules: [],
            rejected: null,
            committed: null,
            job: null,
          },
        ],
      },
    ];

    const links = buildCrossContextLinks(records);
    const model = buildL2Model(records, links, "eshop-ordering", DEFAULT_FILTERS)!;
    expect(model.outbound).toHaveLength(1);
    expect(model.outbound[0].sourceNodeIds).toEqual([
      "evt:order.OrderSubmitted",
      "evt:order.OrderCancelled",
      "evt:shipment.ShipmentCreated",
    ]);

    const outEdges = model.edges.filter((e) => e.to === model.outbound[0].id);
    expect(outEdges.map((e) => e.from)).toEqual([
      "evt:order.OrderSubmitted",
      "evt:order.OrderCancelled",
      "evt:shipment.ShipmentCreated",
    ]);

    const fromOutbound = computeL2CausalHighlight(model, model.outbound[0].id);
    expect(fromOutbound.nodeSet.has("evt:order.OrderSubmitted")).toBe(true);
    expect(fromOutbound.nodeSet.has("evt:order.OrderCancelled")).toBe(true);
    expect(fromOutbound.nodeSet.has("evt:shipment.ShipmentCreated")).toBe(true);

    const fromSecondEvent = computeL2CausalHighlight(
      model,
      "evt:order.OrderCancelled",
    );
    expect(fromSecondEvent.nodeSet.has(model.outbound[0].id)).toBe(true);
    expect(fromSecondEvent.nodeSet.has("out-grp:eshop-analytics")).toBe(true);
  });

  it("uses unique subscription names for overloaded handlers and includes aggregate names in edge IDs", () => {
    const record: TopologyRecord = {
      service: "demo-service",
      version: "1.0.0",
      syncedAt: "100",
      name: "demo",
      description: null,
      published: [],
      aggregates: [
        {
          name: "alpha",
          description: null,
          commands: [
            {
              name: "Sync",
              creation: "none",
              produces: ["AlphaChanged"],
              routes: [],
              mounted: false,
              transformsTo: null,
              description: null,
              system: false,
              internal: false,
            },
          ],
          events: [{ name: "AlphaChanged", revision: 1, description: null }],
          queries: [],
          schedules: [],
          ownership: "owner",
        },
        {
          name: "beta",
          description: null,
          commands: [
            {
              name: "Sync",
              creation: "none",
              produces: ["BetaChanged"],
              routes: [],
              mounted: false,
              transformsTo: null,
              description: null,
              system: false,
              internal: false,
            },
          ],
          events: [{ name: "BetaChanged", revision: 1, description: null }],
          queries: [],
          schedules: [],
          ownership: "owner",
        },
      ],
      subscriptions: [
        {
          name: "SyncSaga.onEvent(AlphaChanged)",
          kind: "saga",
          processor: "SyncSaga",
          fn: "onEvent",
          source: { context: "demo", aggregates: ["alpha"], events: ["AlphaChanged"] },
          derives: ["demo.alpha.Sync", "demo.beta.Sync"],
          calls: [],
          schedules: [],
          rejected: null,
          committed: null,
          job: null,
        },
        {
          name: "SyncSaga.onEvent(BetaChanged)",
          kind: "saga",
          processor: "SyncSaga",
          fn: "onEvent",
          source: { context: "demo", aggregates: ["beta"], events: ["BetaChanged"] },
          derives: [],
          calls: [],
          schedules: [],
          rejected: null,
          committed: null,
          job: null,
        },
      ],
    };

    const model = buildL2Model([record], [], "demo", DEFAULT_FILTERS)!;
    const edgeIds = model.edges.map((e) => e.id);
    expect(new Set(edgeIds).size).toBe(edgeIds.length);
    expect(hasL2Node(model, "hdl:SyncSaga.onEvent(AlphaChanged)")).toBe(true);
    expect(hasL2Node(model, "hdl:SyncSaga.onEvent(BetaChanged)")).toBe(true);
  });

  it("stacks tall L1 context cards without vertical overlap and routes same-column edges on the right side", () => {
    const makeCtx = (
      name: string,
      aggCount: number,
      procCount: number,
      subTargets: string[],
    ): TopologyRecord => ({
      service: `${name}-service`,
      version: "1.0.0",
      syncedAt: "100",
      name,
      description: null,
      published: [],
      aggregates: Array.from({ length: aggCount }, (_, i) => ({
        name: `agg_${i}`,
        description: null,
        commands: [],
        events: [{ name: `Evt_${i}`, revision: 1, description: null }],
        queries: [],
        schedules: [],
        ownership: "owner",
      })),
      subscriptions: Array.from({ length: procCount }, (_, i) => ({
        name: `Proc${i}.onEvent`,
        kind: "saga" as const,
        processor: `Proc${i}`,
        fn: "onEvent",
        source: { context: name, aggregates: [], events: [] },
        derives: subTargets.map((t) => `${t}.agg_0.Run`),
        calls: [],
        schedules: [],
        rejected: null,
        committed: null,
        job: null,
      })),
    });

    // source -> hubA <-> hubB -> sink places hubA and hubB in the same middle column.
    const records = [
      makeCtx("source", 1, 1, ["hubA"]),
      makeCtx("hubA", 5, 4, ["hubB", "sink"]),
      makeCtx("hubB", 4, 3, ["hubA", "sink"]),
      makeCtx("sink", 1, 0, []),
    ];
    const links = buildCrossContextLinks(records);
    const grouped = groupCrossLinks(links);
    const layout = layoutL1(records, grouped);

    const posA = layout.positions.hubA;
    const posB = layout.positions.hubB;
    expect(posA.x).toBe(posB.x);
    expect(posA.h).toBeGreaterThan(250);
    expect(posB.y).toBeGreaterThanOrEqual(posA.y + posA.h + 20);

    const edge0 = computeL1EdgePath(posA, posB, 0, 2);
    const edge1 = computeL1EdgePath(posB, posA, 1, 2);
    expect(edge0.sameColumn).toBe(true);
    expect(edge1.sameColumn).toBe(true);
    // Both endpoints attach to the right edge of the cards and curve rightward (never cutting across cards).
    expect(edge0.x1).toBe(posA.x + posA.w);
    expect(edge0.x2).toBe(posB.x + posB.w);
    expect(edge0.cx1).toBeGreaterThan(posA.x + posA.w);
    expect(edge0.cx2).toBeGreaterThan(posB.x + posB.w);
    expect(edge1.cx1).toBeGreaterThan(edge0.cx1);
    expect(edge1.my).not.toBe(edge0.my);
  });
});
