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

import { readFileSync } from "node:fs";
import { join } from "node:path";
import { describe, expect, it } from "vitest";
import {
  buildCrossContextLinks,
  buildL2Model,
  buildSearchIndex,
  computeL2CausalHighlight,
  DEFAULT_FILTERS,
  estimateL1CardHeight,
  fromSnapshots,
  groupCrossLinks,
  hasL2Node,
  isProcessorVisible,
  isProtocolVisible,
  layersOff,
  layoutL1,
  parseFullRef,
  parseManifestJson,
  withPlaceholderContexts,
  type L1Position,
  type TopologyRecord,
} from "./topologyGraph.ts";

function boxesOverlap(a: L1Position, b: L1Position): boolean {
  return a.x < b.x + b.w && a.x + a.w > b.x && a.y < b.y + b.h && a.y + a.h > b.y;
}

const SAMPLE_RECORDS: TopologyRecord[] = [
  {
    service: "eshop-basket-service",
    version: "1.0.0",
    syncedAt: "100",
    name: "eshop-basket",
    description: "Basket",
    published: [{ aggregate: "basket", topic: "wow.eshop-basket.basket.state" }],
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
    published: [{ aggregate: "order", topic: "wow.eshop-ordering.order.state" }],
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
          { aggregate: "order", topic: "order.state" },
          { aggregate: "shipment", topic: "shipment.state" },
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
          },
          {
            name: "shipment",
            description: null,
            commands: [],
            events: [{ name: "ShipmentCreated", revision: 1, description: null }],
            queries: [],
            schedules: [],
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

  it("lays out L1 context cards without overlap, routes edges with distinct midpoints, and honours measured heights", () => {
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

    // Empty graph returns minimum canvas bounds without NaN/Infinity.
    expect(layoutL1([], [])).toEqual({
      positions: {},
      edges: {},
      width: 720,
      height: 420,
    });

    // source -> hubA <-> hubB -> sink produces non-overlapping cards and routed edges.
    const records = [
      makeCtx("source", 1, 1, ["hubA"]),
      makeCtx("hubA", 5, 4, ["hubB", "sink"]),
      makeCtx("hubB", 4, 3, ["hubA", "sink"]),
      makeCtx("sink", 1, 0, []),
    ];
    const links = buildCrossContextLinks(records);
    const grouped = groupCrossLinks(links);
    const layout = layoutL1(records, grouped);

    const boxes = Object.values(layout.positions);
    expect(boxes).toHaveLength(4);
    for (let i = 0; i < boxes.length; i++) {
      for (let j = i + 1; j < boxes.length; j++) {
        expect(boxesOverlap(boxes[i], boxes[j])).toBe(false);
      }
    }
    expect(layout.positions.hubA.h).toBeGreaterThan(250);
    expect(layout.positions.sink.x).toBeGreaterThan(layout.positions.source.x);

    // Every cross-context edge has a routed SVG path and finite label anchor;
    // bidirectional edges between hubA and hubB keep distinct midpoints.
    for (const g of grouped) {
      const geom = layout.edges[g.id];
      expect(geom.d).toMatch(/^M /);
      expect(Number.isFinite(geom.mx)).toBe(true);
      expect(Number.isFinite(geom.my)).toBe(true);
    }
    const abEdge = layout.edges["hubA__hubB__derive"];
    const baEdge = layout.edges["hubB__hubA__derive"];
    expect(abEdge.my).not.toBe(baEdge.my);

    // Measured heights override estimates, and placeholder cards get compact height.
    const measured = layoutL1(records, grouped, { hubA: 420 });
    expect(measured.positions.hubA.h).toBe(420);
    expect(
      estimateL1CardHeight({
        ...records[0],
        placeholder: true,
      }),
    ).toBe(68);

    // Receipt edges do not pull downstream contexts left of their callers.
    const eshopLinks = buildCrossContextLinks(SAMPLE_RECORDS);
    const eshopRecords = withPlaceholderContexts(SAMPLE_RECORDS, eshopLinks);
    const eshopLayout = layoutL1(eshopRecords, groupCrossLinks(eshopLinks));
    expect(eshopLayout.positions["eshop-ordering"].x).toBeGreaterThan(
      eshopLayout.positions["eshop-basket"].x,
    );
    expect(eshopLayout.positions["eshop-inventory"].x).toBeGreaterThan(
      eshopLayout.positions["eshop-ordering"].x,
    );

    // Large 17-context hub-heavy graph lays out without overlapping cards and keeps dense heights compact.
    const largeHubs = Array.from({ length: 11 }, (_, i) => `hub-${i}`);
    const largeRecords = [
      ...Array.from({ length: 6 }, (_, i) => makeCtx(`src-${i}`, 8, 4, [`hub-${i}`])),
      ...largeHubs.map((name, i) =>
        makeCtx(name, 20, 14, [largeHubs[(i + 1) % largeHubs.length], largeHubs[(i + 2) % largeHubs.length]]),
      ),
    ];
    const largeLinks = buildCrossContextLinks(largeRecords);
    const largeGrouped = groupCrossLinks(largeLinks);
    const largeLayout = layoutL1(largeRecords, largeGrouped);
    const largeBoxes = Object.values(largeLayout.positions);
    expect(largeBoxes).toHaveLength(17);
    for (let i = 0; i < largeBoxes.length; i++) {
      for (let j = i + 1; j < largeBoxes.length; j++) {
        expect(boxesOverlap(largeBoxes[i], largeBoxes[j])).toBe(false);
      }
    }
    const uniqueCols = new Set(largeBoxes.map((p) => p.x));
    expect(uniqueCols.size).toBeGreaterThanOrEqual(4);
    expect(largeLayout.positions["hub-0"].h).toBeLessThan(260);
  });

  it("lays out an 8-node linear chain monotonically left-to-right with zero backward jumps", () => {
    const chain = ["c0", "c7", "c6", "c5", "c4", "c3", "c2", "c1"];
    const records: TopologyRecord[] = chain.map((name, i) => ({
      service: `${name}-service`,
      version: "1.0.0",
      syncedAt: "100",
      name,
      description: null,
      published: [],
      aggregates: [
        {
          name: "item",
          description: null,
          commands: [],
          events: [{ name: "Done", revision: 1, description: null }],
          queries: [],
          schedules: [],
        },
      ],
      subscriptions:
        i < chain.length - 1
          ? [
              {
                name: `ChainSaga.step${i}`,
                kind: "saga" as const,
                processor: "ChainSaga",
                fn: `step${i}`,
                source: { context: name, aggregates: ["item"], events: ["Done"] },
                derives: [`${chain[i + 1]}.item.Next`],
                calls: [],
                schedules: [],
                rejected: null,
                committed: null,
                job: null,
              },
            ]
          : [],
    }));
    const grouped = groupCrossLinks(buildCrossContextLinks(records));
    const layout = layoutL1(records, grouped);

    for (let i = 0; i < chain.length - 1; i++) {
      const from = layout.positions[chain[i]];
      const to = layout.positions[chain[i + 1]];
      expect(to.x).toBeGreaterThan(from.x + from.w);
      const edge = layout.edges[`${chain[i]}__${chain[i + 1]}__derive`];
      expect(edge.d).toMatch(/^M /);
      expect(edge.mx).toBeGreaterThan(from.x + from.w);
      expect(edge.mx).toBeLessThan(to.x);
    }
  });

  it("aggregates wildcard All-events subscriptions to one aggregate trunk edge and excludes them when focusing a specific command or event", () => {
    const record: TopologyRecord = {
      service: "trading-service",
      version: "1.0.0",
      syncedAt: "100",
      name: "trading",
      description: null,
      published: [{ aggregate: "order", topic: "wow.trading.order.state" }],
      aggregates: [
        {
          name: "order",
          description: null,
          commands: [
            {
              name: "CreateOrder",
              creation: "required",
              produces: ["OrderCreated"],
              routes: [],
              mounted: false,
              transformsTo: null,
              description: null,
              system: false,
              internal: false,
            },
            {
              name: "CancelOrder",
              creation: "none",
              produces: ["OrderCancelled"],
              routes: [],
              mounted: false,
              transformsTo: null,
              description: null,
              system: false,
              internal: false,
            },
          ],
          events: [
            { name: "OrderCreated", revision: 1, description: null },
            { name: "OrderCancelled", revision: 1, description: null },
          ],
          queries: [],
          schedules: [],
        },
      ],
      subscriptions: [
        {
          name: "ExactSaga.onCreated",
          kind: "saga",
          processor: "ExactSaga",
          fn: "onCreated",
          source: { context: "trading", aggregates: ["order"], events: ["OrderCreated"] },
          derives: [],
          calls: [],
          schedules: [],
          rejected: null,
          committed: null,
          job: null,
        },
        {
          name: "AuditProjection.onAny",
          kind: "projection",
          processor: "AuditProjection",
          fn: "onAny",
          source: { context: "trading", aggregates: ["order"], events: [] },
          derives: [],
          calls: [],
          schedules: [],
          rejected: null,
          committed: null,
          job: null,
        },
      ],
    };

    const peerSub: TopologyRecord = {
      service: "analytics-service",
      version: "1.0.0",
      syncedAt: "100",
      name: "analytics",
      description: null,
      published: [],
      aggregates: [],
      subscriptions: [
        {
          name: "OrderLake.onAll",
          kind: "projection",
          processor: "OrderLake",
          fn: "onAll",
          source: { context: "trading", aggregates: ["order"], events: [] },
          derives: [],
          calls: [],
          schedules: [],
          rejected: null,
          committed: null,
          job: null,
        },
      ],
    };

    const allRecords = [record, peerSub];
    const links = buildCrossContextLinks(allRecords);
    const model = buildL2Model(allRecords, links, "trading", DEFAULT_FILTERS)!;

    // Intra-context wildcard produces ONE aggregated edge from agg:order (not 2 per-event edges).
    const wildcardIntra = model.edges.filter((e) => e.to === "hdl:AuditProjection.onAny");
    expect(wildcardIntra).toHaveLength(1);
    expect(wildcardIntra[0].from).toBe("agg:order");
    expect(wildcardIntra[0].wildcard).toBe(true);

    // Outbound wildcard peer subscriber connects ONCE from agg:order.
    const outSub = model.outbound.find((o) => o.protocol === "event")!;
    expect(outSub.sourceNodeIds).toEqual(["agg:order"]);
    expect(outSub.wildcard).toBe(true);

    // Focusing specific command CreateOrder highlights OrderCreated and ExactSaga, NOT AuditProjection or OrderLake.
    const cmdFocus = computeL2CausalHighlight(model, "cmd:order.CreateOrder");
    expect(cmdFocus.nodeSet.has("evt:order.OrderCreated")).toBe(true);
    expect(cmdFocus.nodeSet.has("hdl:ExactSaga.onCreated")).toBe(true);
    expect(cmdFocus.nodeSet.has("hdl:AuditProjection.onAny")).toBe(false);
    expect(cmdFocus.nodeSet.has(outSub.id)).toBe(false);

    // Focusing wildcard processor AuditProjection highlights the wildcard edge and upstream order aggregate + commands/events.
    const procFocus = computeL2CausalHighlight(model, "proc:AuditProjection");
    expect(procFocus.nodeSet.has("agg:order")).toBe(true);
    expect(procFocus.nodeSet.has("cmd:order.CreateOrder")).toBe(true);
    expect(procFocus.edgeSet.has(wildcardIntra[0].id)).toBe(true);
  });

  it("handles parseFullRef, filter helpers, manifest JSON edge cases, and L2 node/causal highlight variants", () => {
    expect(parseFullRef("")).toEqual({ context: null, aggregate: null, name: "" });
    expect(parseFullRef("wow.lifecycle.Delete")).toEqual({
      context: "?",
      aggregate: null,
      name: "wow.lifecycle.Delete",
    });
    expect(parseFullRef("#/defs/Cmd")).toEqual({
      context: null,
      aggregate: null,
      name: "#/defs/Cmd",
    });
    expect(parseFullRef("only.two")).toEqual({
      context: null,
      aggregate: null,
      name: "only.two",
    });
    expect(parseFullRef("ctx.agg.nested.Cmd")).toEqual({
      context: "ctx",
      aggregate: "agg",
      name: "nested.Cmd",
    });

    expect(isProcessorVisible("saga", { ...DEFAULT_FILTERS, saga: false })).toBe(false);
    expect(isProcessorVisible("projection", { ...DEFAULT_FILTERS, projection: false })).toBe(false);
    expect(isProcessorVisible("reactor", { ...DEFAULT_FILTERS, reactor: false })).toBe(false);
    expect(isProtocolVisible("event", { ...DEFAULT_FILTERS, event: false })).toBe(false);
    expect(isProtocolVisible("derive", { ...DEFAULT_FILTERS, derive: false })).toBe(false);
    expect(isProtocolVisible("call", { ...DEFAULT_FILTERS, call: false })).toBe(false);
    expect(isProtocolVisible("receipt", { ...DEFAULT_FILTERS, receipt: false })).toBe(false);
    expect(isProtocolVisible("schedule", { ...DEFAULT_FILTERS, schedule: false })).toBe(false);

    // Invalid manifest inputs & rich manifest shapes.
    expect(parseManifestJson(null)).toEqual([]);
    expect(parseManifestJson("bad")).toEqual([]);
    const parsed = parseManifestJson({
      contexts: [
        null,
        { name: "" },
        {
          name: "alpha",
          description: "Alpha ctx",
          aggregates: [
            {
              name: "a1",
              description: "Agg 1",
              commands: [
                {
                  name: "Mount",
                  mounted: true,
                  transformsTo: ["alpha.a1.Real"],
                  routes: [{ method: "POST", path: "/mount" }],
                },
                {
                  name: "Real",
                  produces: ["RealHappened"],
                  system: true,
                },
              ],
              events: [{ name: "RealHappened", revision: 2 }],
              queries: ["snapshot", { model: "view" }],
              schedules: ["alpha.a1.Real"],
              ownership: "owner",
            },
            {
              name: "emptyAgg",
              commands: [],
              events: [],
            },
          ],
          subscriptions: [
            {
              name: "AlphaReactor.onTick",
              kind: "reactor",
              function: "onTick",
              source: { context: "beta", aggregates: [], events: [] },
              derives: ["beta.b1.Run"],
              calls: ["alpha.a1.Real"],
              schedules: ["alpha.a1.Real", "beta.b1.Later"],
              committed: ["beta.b1.Run"],
              rejected: ["beta.b1.Run"],
              job: { name: "j1", cron: "0 * * * * *" },
            },
          ],
          published: [
            { aggregate: "a1", topic: "t1", includeState: false },
          ],
        },
        {
          name: "beta",
          aggregates: [
            {
              name: "b1",
              commands: [{ name: "Run" }, { name: "Later" }],
              events: [],
            },
          ],
          subscriptions: [
            {
              name: "BetaWatcher.onAll",
              kind: "projection",
              processor: "BetaWatcher",
              function: "onAll",
              source: { context: "alpha", aggregates: ["emptyAgg"], events: [] },
            },
          ],
          published: [],
        },
      ],
    });
    expect(parsed).toHaveLength(2);
    expect(parsed[0].aggregates[0].queries).toEqual(["snapshot", "view"]);
    expect(parsed[0].subscriptions[0].job?.timeZone).toBe("UTC");

    const links = buildCrossContextLinks(parsed);
    const all = withPlaceholderContexts(parsed, links);
    expect(buildL2Model(all, links, "missing", DEFAULT_FILTERS)).toBeNull();

    const modelAlpha = buildL2Model(all, links, "alpha", {
      ...DEFAULT_FILTERS,
      systemCmds: true,
    })!;
    // Mounted transform, aggregate self-schedule, handler call/schedule, and emptyAgg fallback outbound edge.
    expect(modelAlpha.edges.some((e) => e.kind === "transform")).toBe(true);
    expect(modelAlpha.edges.some((e) => e.loop === "bottom")).toBe(true);
    expect(modelAlpha.edges.some((e) => e.kind === "call" && e.loop === "top")).toBe(true);
    expect(modelAlpha.edges.some((e) => e.kind === "schedule" && e.loop === "top")).toBe(true);
    expect(
      modelAlpha.outbound.some((o) => o.sourceNodeIds?.includes("agg:emptyAgg")),
    ).toBe(true);

    // hasL2Node covers every prefix and unknown prefix.
    expect(hasL2Node(modelAlpha, "cmd:a1.Mount")).toBe(true);
    expect(hasL2Node(modelAlpha, "agg:a1")).toBe(true);
    expect(hasL2Node(modelAlpha, "evt:a1.RealHappened")).toBe(true);
    expect(hasL2Node(modelAlpha, "proc:AlphaReactor")).toBe(true);
    expect(hasL2Node(modelAlpha, "hdl:AlphaReactor.onTick")).toBe(true);
    expect(hasL2Node(modelAlpha, "in-grp:beta")).toBe(true);
    expect(hasL2Node(modelAlpha, "out-grp:beta")).toBe(true);
    expect(hasL2Node(modelAlpha, modelAlpha.inbound[0].id)).toBe(true);
    expect(hasL2Node(modelAlpha, modelAlpha.outbound[0].id)).toBe(true);
    expect(hasL2Node(modelAlpha, "unknown:xyz")).toBe(false);

    // Causal highlight seeds from proc:, agg:, in-grp:, out-grp:.
    expect(
      computeL2CausalHighlight(modelAlpha, "proc:AlphaReactor").nodeSet.has(
        "hdl:AlphaReactor.onTick",
      ),
    ).toBe(true);
    expect(
      computeL2CausalHighlight(modelAlpha, "agg:a1").nodeSet.has("cmd:a1.Mount"),
    ).toBe(true);
    expect(
      computeL2CausalHighlight(modelAlpha, "in-grp:beta").nodeSet.has(
        "hdl:AlphaReactor.onTick",
      ),
    ).toBe(true);
    expect(
      computeL2CausalHighlight(modelAlpha, "out-grp:beta").nodeSet.has(
        "agg:emptyAgg",
      ),
    ).toBe(true);
  });

  it("draws outbound receipts, expands empty receipt lists, draws own-command receipts, and falls back to aggregates for hidden system commands (#10660)", () => {
    const sub = (
      s: Partial<TopologyRecord["subscriptions"][number]> & { name: string },
    ): TopologyRecord["subscriptions"][number] => ({
      kind: "saga",
      processor: s.name.split(".")[0],
      fn: s.name.split(".")[1],
      source: { context: null, aggregates: [], events: [] },
      derives: [],
      calls: [],
      schedules: [],
      rejected: null,
      committed: null,
      job: null,
      ...s,
    });
    const makeCtx = (
      name: string,
      commands: string[],
      subscriptions: TopologyRecord["subscriptions"],
    ): TopologyRecord => ({
      service: `${name}-service`,
      version: null,
      syncedAt: null,
      name,
      description: null,
      published: [],
      aggregates: commands.length
        ? [
            {
              name: "agg",
              description: null,
              events: [],
              queries: [],
              schedules: [],
              commands: commands.map((c) => ({
                name: c,
                creation: "none",
                produces: null,
                routes: [],
                mounted: false,
                transformsTo: null,
                description: null,
                system: c.startsWith("wow."),
                internal: false,
              })),
            },
          ]
        : [],
      subscriptions,
    });

    const records = [
      makeCtx("a", ["Own"], [
        sub({
          name: "S.on",
          derives: ["b.agg.D", "a.agg.Own"],
          calls: ["b.agg.C"],
          schedules: ["b.agg.T"],
        }),
        sub({ name: "S.on2", derives: ["b.agg.D", "b.agg.Named"] }),
        sub({ name: "S.named", rejected: ["b.agg.Named"], derives: ["b.agg.Undo"] }),
        sub({ name: "S.any", rejected: [], derives: ["b.agg.Undo2"] }),
        sub({ name: "S.ok", committed: [] }),
        sub({ name: "S.none" }),
        sub({ name: "Other.on", derives: ["b.agg.X"] }),
      ]),
      makeCtx("b", ["D", "C", "T", "Named", "Undo", "Undo2", "X"], []),
    ];
    const links = buildCrossContextLinks(records);
    const all = withPlaceholderContexts(records, links);

    expect(
      links
        .filter((l) => l.protocol === "receipt")
        .map((l) => `${l.items[0]}:${l.receiptKind}->${l.subscriptionName}`),
    ).toEqual([
      "Named:rejected->S.named",
      "D:rejected->S.any",
      "C:rejected->S.any",
      "D:committed->S.ok",
      "Named:committed->S.ok",
    ]);

    // Deciding context (b) has outbound receipt items & edges carrying receiptKind.
    const modelB = buildL2Model(all, links, "b", DEFAULT_FILTERS)!;
    expect(
      modelB.outbound.map(
        (o) => `${o.primaryText}:${o.receiptKind}<-${o.sourceNodeIds?.join(",")}`,
      ),
    ).toEqual([
      "Named:rejected<-cmd:agg.Named",
      "D:rejected<-cmd:agg.D",
      "C:rejected<-cmd:agg.C",
      "D:committed<-cmd:agg.D",
      "Named:committed<-cmd:agg.Named",
    ]);
    expect(
      modelB.edges
        .filter((e) => e.to.startsWith("out-rcpt:"))
        .map((e) => e.receiptKind),
    ).toEqual(["rejected", "rejected", "rejected", "committed", "committed"]);

    // Intra-context receipt edges from own command to handler; hidden when Receipt layer is off.
    const modelA = buildL2Model(all, links, "a", DEFAULT_FILTERS)!;
    expect(
      modelA.edges
        .filter((e) => e.from === "cmd:agg.Own" && e.kind === "receipt")
        .map((e) => `${e.to}:${e.receiptKind}`),
    ).toEqual(["hdl:S.any:rejected", "hdl:S.ok:committed"]);
    expect(
      buildL2Model(all, links, "a", { ...DEFAULT_FILTERS, receipt: false })!
        .edges.some((e) => e.kind === "receipt"),
    ).toBe(false);

    // Hidden system command starts its receipt at its aggregate, then at its command once shown.
    const sysRecords = [
      makeCtx("a", ["wow.x.Y"], [sub({ name: "S.on", rejected: ["a.agg.wow.x.Y"] })]),
      makeCtx("b", [], [sub({ name: "T.on", committed: ["a.agg.wow.x.Y", "a.gone.Z"] })]),
    ];
    const sysLinks = buildCrossContextLinks(sysRecords);
    const sysAll = withPlaceholderContexts(sysRecords, sysLinks);
    const receiptFrom = (filters = DEFAULT_FILTERS) =>
      buildL2Model(sysAll, sysLinks, "a", filters)!
        .edges.filter((e) => e.kind === "receipt")
        .map((e) => e.from);
    expect(receiptFrom()).toEqual(["agg:agg", "agg:agg"]);
    expect(receiptFrom({ ...DEFAULT_FILTERS, systemCmds: true })).toEqual([
      "cmd:agg.wow.x.Y",
      "cmd:agg.wow.x.Y",
    ]);
    expect(buildL2Model(sysAll, sysLinks, "a", DEFAULT_FILTERS)!.outbound).toHaveLength(2);
  });

  it("links #/$defs class and wow.* system references across all five protocols to one unnamed placeholder (#10660, #11226)", () => {
    const R = "#/$defs/";
    const records: TopologyRecord[] = [
      {
        service: "a-service",
        version: null,
        syncedAt: null,
        name: "a",
        description: null,
        published: [],
        aggregates: [],
        subscriptions: [
          {
            kind: "saga",
            processor: "S",
            fn: "on",
            name: "S.on",
            source: { context: null, aggregates: [], events: [] },
            derives: [
              `${R}a.CreateTemplate`,
              `${R}a.Other.CreateTemplate`,
              `${R}wow.ledger.RetryParked`,
            ],
            calls: [`${R}p.Outer$Call`],
            schedules: [`${R}Later`],
            rejected: null,
            committed: null,
            job: null,
          },
          {
            kind: "saga",
            processor: "S",
            fn: "re",
            name: "S.re",
            source: { context: null, aggregates: [], events: [] },
            derives: [],
            calls: [],
            schedules: [],
            committed: [`${R}a.CreateTemplate`],
            rejected: [`${R}a.CreateTemplate`],
            job: null,
          },
        ],
      },
    ];
    const links = buildCrossContextLinks(records);
    const all = withPlaceholderContexts(records, links);

    expect(all.filter((r) => r.placeholder).map((r) => r.name)).toEqual(["?"]);
    expect(
      links.map((l) => `${l.protocol} ${l.fromContext}->${l.toContext} ${l.items.join(",")}`),
    ).toEqual([
      "derive a->? CreateTemplate",
      "derive a->? CreateTemplate",
      "derive a->? wow.ledger.RetryParked",
      "call a->? Call",
      "schedule a->? Later",
      "receipt ?->a CreateTemplate",
      "receipt ?->a CreateTemplate",
    ]);
    expect(new Set(links.map((l) => l.id)).size).toBe(7);

    const modelA = buildL2Model(all, links, "a", DEFAULT_FILTERS)!;
    expect(modelA.outbound).toHaveLength(5);
    expect(modelA.inbound).toHaveLength(2);
    expect(JSON.stringify([...modelA.outbound, ...modelA.inbound])).not.toMatch(
      /null|undefined|→ "/,
    );
    expect(modelA.outbound[0].secondaryText).toBe("S.on()");
    expect(modelA.outbound[0].link.toDetail).toBe(`${R}a.CreateTemplate`);
    expect(layersOff(DEFAULT_FILTERS)).toBe(0);
    expect(layersOff({ ...DEFAULT_FILTERS, systemCmds: true })).toBe(0);
    expect(layersOff({ ...DEFAULT_FILTERS, saga: false, receipt: false })).toBe(2);
  });

  it("emits L1 and L2 links for cross-context and #/$defs aggregate schedules, and ignores null/empty command refs (#10660)", () => {
    // Null/empty/non-string command references must not crash parseFullRef or link building.
    expect(parseFullRef(null)).toEqual({ context: null, aggregate: null, name: "" });
    expect(parseFullRef(undefined)).toEqual({ context: null, aggregate: null, name: "" });
    expect(parseFullRef(123 as unknown as string)).toEqual({
      context: null,
      aggregate: null,
      name: "",
    });

    const records: TopologyRecord[] = [
      {
        service: "a-service",
        version: null,
        syncedAt: null,
        name: "a",
        description: null,
        published: [],
        aggregates: [
          {
            name: "order",
            description: null,
            commands: [],
            events: [],
            queries: [],
            schedules: [
              "b.reminder.Remind",
              "#/$defs/a.SharedTimer",
              "a.order.SelfTick",
              null as unknown as string,
              123 as unknown as string,
            ],
          },
        ],
        subscriptions: [
          {
            kind: "saga",
            processor: "S",
            fn: "on",
            name: "S.on",
            source: { context: null, aggregates: [], events: [] },
            derives: [null as unknown as string],
            calls: [],
            schedules: [],
            rejected: [null as unknown as string],
            committed: null,
            job: null,
          },
        ],
      },
      {
        service: "b-service",
        version: null,
        syncedAt: null,
        name: "b",
        description: null,
        published: [],
        aggregates: [
          {
            name: "reminder",
            description: null,
            commands: [
              {
                name: "Remind",
                creation: "none",
                produces: null,
                routes: [],
                mounted: false,
                transformsTo: null,
                description: null,
                system: false,
                internal: false,
              },
            ],
            events: [],
            queries: [],
            schedules: [],
          },
        ],
        subscriptions: [],
      },
    ];

    const links = buildCrossContextLinks(records);
    const all = withPlaceholderContexts(records, links);
    expect(
      links.map((l) => `${l.protocol} ${l.fromContext}->${l.toContext} ${l.fromDetail}->${l.toDetail}`),
    ).toEqual([
      "schedule a->b order->reminder.Remind",
      "schedule a->? order->#/$defs/a.SharedTimer",
    ]);

    // Switching off all processor layers leaves aggregate schedules visible; switching off schedule hides them.
    const noProcs = { ...DEFAULT_FILTERS, saga: false, projection: false, reactor: false };
    const modelA = buildL2Model(all, links, "a", noProcs)!;
    expect(
      modelA.outbound.map(
        (o) => `${o.peerContext}:${o.primaryText}:${o.secondaryText}:${o.sourceNodeIds?.join(",")}`,
      ),
    ).toEqual([
      "b:Remind:order → reminder:agg:order",
      "?:SharedTimer:order:agg:order",
    ]);
    expect(
      buildL2Model(all, links, "a", { ...DEFAULT_FILTERS, schedule: false })!.hidden.outbound,
    ).toBe(2);

    const modelB = buildL2Model(all, links, "b", noProcs)!;
    expect(
      modelB.inbound.map((i) => `${i.peerContext}:${i.primaryText}:${i.secondaryText}:${i.targetNodeId}`),
    ).toEqual(["a:Remind:order:cmd:reminder.Remind"]);
    expect(
      buildL2Model(all, links, "b", { ...DEFAULT_FILTERS, schedule: false })!.hidden.inbound,
    ).toBe(1);
  });

  it.each([
    [
      "wow.ledger.RetryParked",
      { context: "?", aggregate: null, name: "wow.ledger.RetryParked" },
    ],
    [
      "#/$defs/wow.ledger.RetryParked",
      { context: "?", aggregate: null, name: "wow.ledger.RetryParked" },
    ],
    [
      "a.agg.wow.lifecycle.DeleteAggregate",
      { context: "a", aggregate: "agg", name: "wow.lifecycle.DeleteAggregate" },
    ],
    ["wow.foo", { context: "?", aggregate: null, name: "wow.foo" }],
    ["wow.", { context: "?", aggregate: null, name: "wow." }],
    ["wow..foo", { context: "?", aggregate: null, name: "wow..foo" }],
    ["#/$defs/wow.", { context: "?", aggregate: null, name: "wow." }],
    ["#/$defs/wow", { context: "?", aggregate: null, name: "wow" }],
    ["wow", { context: null, aggregate: null, name: "wow" }],
    ["#/other", { context: null, aggregate: null, name: "#/other" }],
  ] as const)("parses command reference %s (#11226)", (input, expected) => {
    expect(parseFullRef(input)).toEqual(expected);
  });

  it("links ops baseline wow.ledger.* derives and rejected receipts on L1 and L2 (#11226)", () => {
    const baselinePath = join(
      import.meta.dirname,
      "../../../ops-server/manifest/baseline.json",
    );
    const records = parseManifestJson(JSON.parse(readFileSync(baselinePath, "utf8")));
    const ops = records.find((r) => r.name === "ops")!;
    const expected = ops.subscriptions.find(
      (s) => s.name === "ParkedOperationSaga.onParkedChanged",
    )!.derives;
    expect(expected.length).toBeGreaterThan(0);
    expect(expected.every((name) => name.startsWith("wow."))).toBe(true);

    const links = buildCrossContextLinks(records);
    const all = withPlaceholderContexts(records, links);

    expect(all.filter((r) => r.placeholder).map((r) => r.name)).toEqual(["?"]);
    expect(
      links.map(
        (l) =>
          `${l.protocol}:${l.receiptKind ?? ""} ${l.fromContext}->${l.toContext} ${l.items.join(",")}`,
      ),
    ).toEqual([
      ...expected.map((cmd) => `receipt:rejected ?->ops ${cmd}`),
      ...expected.map((cmd) => `derive: ops->? ${cmd}`),
    ]);

    const defaultModel = buildL2Model(all, links, "ops", DEFAULT_FILTERS)!;
    const withSystemCmds = buildL2Model(all, links, "ops", {
      ...DEFAULT_FILTERS,
      systemCmds: true,
    })!;
    expect(defaultModel.outbound.map((o) => `${o.peerContext}:${o.primaryText}`)).toEqual(
      expected.map((cmd) => `?:${cmd}`),
    );
    expect(defaultModel.inbound.map((i) => `${i.peerContext}:${i.primaryText}`)).toEqual(
      expected.map((cmd) => `?:${cmd}`),
    );
    expect(withSystemCmds.outbound.map((o) => o.id)).toEqual(
      defaultModel.outbound.map((o) => o.id),
    );
    expect(withSystemCmds.inbound.map((i) => i.id)).toEqual(
      defaultModel.inbound.map((i) => i.id),
    );

    const noDerive = buildL2Model(all, links, "ops", {
      ...DEFAULT_FILTERS,
      derive: false,
    })!;
    expect(noDerive.outbound).toHaveLength(0);
    expect(noDerive.hidden.outbound).toBe(expected.length);

    const noReceipt = buildL2Model(all, links, "ops", {
      ...DEFAULT_FILTERS,
      receipt: false,
    })!;
    expect(noReceipt.inbound).toHaveLength(0);
    expect(noReceipt.hidden.inbound).toBe(expected.length);
  });

  it("links an aggregate schedule targeting a system command to the unnamed placeholder (#11226)", () => {
    const records: TopologyRecord[] = [
      {
        service: "a-service",
        version: null,
        syncedAt: null,
        name: "a",
        description: null,
        published: [],
        aggregates: [
          {
            name: "order",
            description: null,
            commands: [],
            events: [],
            queries: [],
            schedules: ["wow.lifecycle.DeleteAggregate"],
          },
        ],
        subscriptions: [],
      },
    ];
    const links = buildCrossContextLinks(records);
    const all = withPlaceholderContexts(records, links);

    expect(links.map((l) => `${l.protocol} ${l.fromContext}->${l.toContext} ${l.items.join(",")}`)).toEqual([
      "schedule a->? wow.lifecycle.DeleteAggregate",
    ]);
    const modelA = buildL2Model(all, links, "a", DEFAULT_FILTERS)!;
    expect(
      modelA.outbound.map(
        (o) => `${o.peerContext}:${o.primaryText}:${o.secondaryText}:${o.sourceNodeIds?.join(",")}`,
      ),
    ).toEqual(["?:wow.lifecycle.DeleteAggregate:order:agg:order"]);
  });
});
