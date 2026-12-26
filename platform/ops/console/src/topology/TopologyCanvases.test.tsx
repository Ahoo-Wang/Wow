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

import { act, render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { TopologyL1Canvas } from "./TopologyL1Canvas.tsx";
import { TopologyL2Canvas } from "./TopologyL2Canvas.tsx";
import {
  buildCrossContextLinks,
  buildL2Model,
  DEFAULT_FILTERS,
  groupCrossLinks,
  withPlaceholderContexts,
  type TopologyRecord,
} from "./topologyGraph.ts";
import { TOPOLOGY_WORDS } from "./topologyWords.ts";

const RICH_RECORDS: TopologyRecord[] = [
  {
    service: "eshop-ordering-service",
    version: "1.0.0",
    syncedAt: "100",
    name: "eshop-ordering",
    description: "Ordering context",
    published: [
      {
        aggregate: "order",
        topic: "wow.eshop-ordering.order.state",
        includeState: true,
      },
    ],
    aggregates: [
      {
        name: "order",
        description: "Order root",
        commands: [
          {
            name: "SubmitOrder",
            creation: "required",
            produces: ["OrderSubmitted"],
            routes: [],
            mounted: false,
            transformsTo: null,
            description: null,
            system: false,
            internal: false,
          },
          {
            name: "AllowCreateCmd",
            creation: "allowed",
            produces: ["OrderSubmitted"],
            routes: [],
            mounted: false,
            transformsTo: null,
            description: null,
            system: false,
            internal: true,
          },
          {
            name: "MountedCmd",
            creation: "none",
            produces: null,
            routes: [],
            mounted: true,
            transformsTo: ["eshop-ordering.order.SubmitOrder"],
            description: null,
            system: true,
            internal: false,
          },
          {
            name: "ExpireOrder",
            creation: "none",
            produces: [],
            routes: [],
            mounted: false,
            transformsTo: null,
            description: null,
            system: false,
            internal: false,
          },
        ],
        events: [
          { name: "OrderSubmitted", revision: 1, description: null },
        ],
        queries: ["snapshot"],
        schedules: ["eshop-ordering.order.ExpireOrder"],
        ownership: "owner",
      },
    ],
    subscriptions: [
      {
        name: "OrderSaga.onSubmitted",
        kind: "saga",
        processor: "OrderSaga",
        fn: "onSubmitted",
        source: {
          context: "eshop-ordering",
          aggregates: ["order"],
          events: ["OrderSubmitted"],
        },
        derives: [
          "eshop-ordering.order.ExpireOrder",
          "eshop-inventory.stock.ReserveStock",
        ],
        calls: [
          "eshop-ordering.order.AllowCreateCmd",
          "eshop-payment.payment.Charge",
        ],
        schedules: [
          "eshop-ordering.order.ExpireOrder",
          "eshop-payment.payment.Sweep",
        ],
        rejected: ["eshop-inventory.stock.ReserveStock"],
        committed: ["eshop-payment.payment.Charge"],
        job: null,
      },
      {
        name: "OrderProjection.onPeerEvent",
        kind: "projection",
        processor: "OrderProjection",
        fn: "onPeerEvent",
        source: {
          context: "eshop-payment",
          aggregates: ["payment"],
          events: ["PaymentCaptured"],
        },
        derives: [],
        calls: [],
        schedules: [],
        rejected: null,
        committed: null,
        job: null,
      },
      {
        name: "OrderReactor.onCron",
        kind: "reactor",
        processor: "OrderReactor",
        fn: "onCron",
        source: { context: null, aggregates: [], events: [] },
        derives: [],
        calls: [],
        schedules: [],
        rejected: null,
        committed: null,
        job: {
          name: "nightly",
          cron: "0 0 * * * *",
          timeZone: "UTC",
          scope: "system",
        },
      },
    ],
  },
  {
    service: "eshop-payment-service",
    version: "1.0.0",
    syncedAt: "100",
    name: "eshop-payment",
    description: null,
    published: [
      {
        aggregate: "payment",
        topic: "wow.eshop-payment.payment.state",
        includeState: true,
      },
    ],
    aggregates: [
      {
        name: "payment",
        description: null,
        commands: [
          {
            name: "Charge",
            creation: "required",
            produces: ["PaymentCaptured"],
            routes: [],
            mounted: false,
            transformsTo: null,
            description: null,
            system: false,
            internal: false,
          },
          {
            name: "Sweep",
            creation: "none",
            produces: [],
            routes: [],
            mounted: false,
            transformsTo: null,
            description: null,
            system: false,
            internal: false,
          },
        ],
        events: [{ name: "PaymentCaptured", revision: 1, description: null }],
        queries: [],
        schedules: [],
        ownership: "owner",
      },
    ],
    subscriptions: [
      {
        name: "PaymentReactor.onOrderSubmitted",
        kind: "reactor",
        processor: "PaymentReactor",
        fn: "onOrderSubmitted",
        source: {
          context: "eshop-ordering",
          aggregates: ["order"],
          events: ["OrderSubmitted"],
        },
        derives: ["eshop-ordering.order.SubmitOrder"],
        calls: ["eshop-ordering.order.AllowCreateCmd"],
        schedules: ["eshop-ordering.order.ExpireOrder"],
        rejected: null,
        committed: null,
        job: null,
      },
    ],
  },
  {
    service: "eshop-catalog-service",
    version: "1.0.0",
    syncedAt: "100",
    name: "eshop-catalog",
    description: null,
    published: [],
    aggregates: [
      {
        name: "product",
        description: null,
        commands: [],
        events: [],
        queries: [],
        schedules: [],
        ownership: "owner",
      },
    ],
    subscriptions: [],
  },
];

const ORIGINAL_RESIZE_OBSERVER = window.ResizeObserver;

describe("TopologyL1Canvas and TopologyL2Canvas", () => {
  afterEach(() => {
    window.ResizeObserver = ORIGINAL_RESIZE_OBSERVER;
    vi.restoreAllMocks();
  });

  it("handles L1 card clicks, double-click drill (real only), ResizeObserver height reflow, zoom scaling, and stale selection guards", async () => {
    let roCallback: ResizeObserverCallback | null = null;
    class FakeResizeObserver {
      constructor(cb: ResizeObserverCallback) {
        roCallback = cb;
      }
      observe() {}
      unobserve() {}
      disconnect() {}
    }
    window.ResizeObserver = FakeResizeObserver;

    const links = buildCrossContextLinks(RICH_RECORDS);
    const allRecords = withPlaceholderContexts(RICH_RECORDS, links);
    const grouped = groupCrossLinks(links);
    const onSelect = vi.fn();
    const onDrill = vi.fn();

    // Give cards measurable offsetHeight so measuredHeights reflow executes.
    const heightSpy = vi
      .spyOn(HTMLElement.prototype, "offsetHeight", "get")
      .mockReturnValue(220);

    const { rerender } = render(
      <TopologyL1Canvas
        records={allRecords}
        crossLinks={links}
        filters={DEFAULT_FILTERS}
        zoom={1.2}
        selection={{
          type: "context",
          id: "eshop-ordering",
          data: allRecords[0],
        }}
        words={TOPOLOGY_WORDS.en}
        onSelect={onSelect}
        onDrill={onDrill}
      />,
    );

    const l1 = screen.getByTestId("topology-l1-canvas");
    expect(l1.style.transform).toBe("scale(1.2)");
    // Trigger ResizeObserver callback to exercise reflow + unchanged guard.
    act(() => {
      roCallback?.([], {} as ResizeObserver);
    });
    heightSpy.mockReturnValue(240);
    act(() => {
      roCallback?.([], {} as ResizeObserver);
    });

    // Double-click real context drills; double-click placeholder does not.
    const orderingCard = l1.querySelector<HTMLElement>(
      '[data-l1-ctx="eshop-ordering"]',
    )!;
    await userEvent.dblClick(orderingCard);
    expect(onDrill).toHaveBeenCalledWith("eshop-ordering");

    const placeholderCard = l1.querySelector<HTMLElement>(
      '[data-l1-ctx="eshop-inventory"]',
    )!;
    onDrill.mockClear();
    await userEvent.dblClick(placeholderCard);
    expect(onDrill).not.toHaveBeenCalled();

    // Upstream-only context displays upstreamOnly note and dims when unrelated context is selected.
    expect(screen.getByText("Upstream domain (no subscriptions)")).toBeVisible();
    const catalogCard = l1.querySelector<HTMLElement>(
      '[data-l1-ctx="eshop-catalog"]',
    )!;
    expect(catalogCard.className).toContain("topo-dimmed");

    // Stale context / l1Edge selection not in current records/groups does NOT dim any cards.
    rerender(
      <TopologyL1Canvas
        records={allRecords}
        crossLinks={links}
        filters={DEFAULT_FILTERS}
        zoom={1}
        selection={{
          type: "context",
          id: "non-existent",
          data: allRecords[0],
        }}
        words={TOPOLOGY_WORDS.en}
        onSelect={onSelect}
        onDrill={onDrill}
      />,
    );
    expect(l1.querySelectorAll(".topo-dimmed")).toHaveLength(0);

    rerender(
      <TopologyL1Canvas
        records={allRecords}
        crossLinks={links}
        filters={{ ...DEFAULT_FILTERS, call: false }}
        zoom={1}
        selection={{
          type: "l1Edge",
          id: grouped.find((g) => g.protocol === "call")!.id,
          data: grouped.find((g) => g.protocol === "call")!,
        }}
        words={TOPOLOGY_WORDS.en}
        onSelect={onSelect}
        onDrill={onDrill}
      />,
    );
    expect(l1.querySelectorAll(".topo-dimmed")).toHaveLength(0);
  });

  it("renders all L2 badges, edge routes, collapsed fallback, node selections, peer jumps, and empty boundaries", async () => {
    let roCallback: ResizeObserverCallback | null = null;
    class FakeResizeObserver {
      constructor(cb: ResizeObserverCallback) {
        roCallback = cb;
      }
      observe() {}
      unobserve() {}
      disconnect() {}
    }
    window.ResizeObserver = FakeResizeObserver;

    // Give each element distinct non-zero rects so every SVG edge route computes and renders.
    let rectCounter = 0;
    vi.spyOn(HTMLElement.prototype, "getBoundingClientRect").mockImplementation(
      () => {
        rectCounter += 1;
        const x = (rectCounter % 5) * 180;
        const y = Math.floor(rectCounter / 5) * 50;
        return {
          left: x,
          right: x + 140,
          top: y,
          bottom: y + 36,
          width: 140,
          height: 36,
          x,
          y,
          toJSON: () => ({}),
        } as DOMRect;
      },
    );

    const links = buildCrossContextLinks(RICH_RECORDS);
    const allRecords = withPlaceholderContexts(RICH_RECORDS, links);
    const model = buildL2Model(allRecords, links, "eshop-ordering", {
      ...DEFAULT_FILTERS,
      systemCmds: true,
    })!;
    const onSelect = vi.fn();
    const onToggleCollapseAgg = vi.fn();
    const onJumpPeer = vi.fn();

    const { rerender } = render(
      <TopologyL2Canvas
        model={model}
        records={allRecords}
        zoom={1}
        selection={{
          type: "command",
          id: "cmd:order.SubmitOrder",
          l2NodeId: "cmd:order.SubmitOrder",
          context: "eshop-ordering",
          data: model.commands[0],
        }}
        collapsedAggs={new Set()}
        words={TOPOLOGY_WORDS.en}
        onSelect={onSelect}
        onToggleCollapseAgg={onToggleCollapseAgg}
        onJumpPeer={onJumpPeer}
      />,
    );

    const l2 = screen.getByTestId("topology-l2-canvas");
    // All protocol badges present in inbound/outbound boundaries.
    expect(screen.getAllByText("⚡ Sync").length).toBeGreaterThan(0);
    expect(screen.getAllByText("➤ Async").length).toBeGreaterThan(0);
    expect(screen.getAllByText("◉ Event").length).toBeGreaterThan(0);
    expect(screen.getAllByText("⏱ Schedules").length).toBeGreaterThan(0);
    expect(screen.getByText("↩ Committed")).toBeVisible();
    expect(screen.getByText("↩ Rejected")).toBeVisible();

    // Command badges: required, allowed, internal, mounted, system.
    expect(screen.getByText("Create")).toBeVisible();
    expect(screen.getByText("AllowCreate")).toBeVisible();
    expect(screen.getByText("🔒")).toBeVisible();
    expect(screen.getByText("↪")).toBeVisible();
    expect(screen.getByText("System")).toBeVisible();
    expect(screen.getByText("⏱ 0 0 * * * *")).toBeVisible();

    // SVG edges were drawn with flow classes.
    expect(l2.querySelectorAll("svg path").length).toBeGreaterThan(10);
    act(() => {
      roCallback?.([], {} as ResizeObserver);
    });

    // Click every selectable node kind in L2.
    await userEvent.click(
      l2.querySelector<HTMLElement>('[data-l2-node="in-grp:eshop-payment"]')!,
    );
    expect(onSelect).toHaveBeenLastCalledWith(
      expect.objectContaining({ type: "inboundGroup", id: "in-grp:eshop-payment" }),
    );

    const firstInItem = model.inbound[0];
    await userEvent.click(
      l2.querySelector<HTMLElement>(`[data-l2-node="${CSS.escape(firstInItem.id)}"]`)!,
    );
    expect(onSelect).toHaveBeenLastCalledWith(
      expect.objectContaining({ type: "inbound", id: firstInItem.id }),
    );

    await userEvent.click(
      l2.querySelector<HTMLElement>('[data-l2-node="agg:order"]')!,
    );
    expect(onSelect).toHaveBeenLastCalledWith(
      expect.objectContaining({ type: "aggregate", id: "agg:order" }),
    );

    await userEvent.click(
      l2.querySelector<HTMLElement>('[data-l2-node="cmd:order.SubmitOrder"]')!,
    );
    expect(onSelect).toHaveBeenLastCalledWith(
      expect.objectContaining({ type: "command", id: "cmd:order.SubmitOrder" }),
    );

    await userEvent.click(
      l2.querySelector<HTMLElement>('[data-l2-node="evt:order.OrderSubmitted"]')!,
    );
    expect(onSelect).toHaveBeenLastCalledWith(
      expect.objectContaining({ type: "event", id: "evt:order.OrderSubmitted" }),
    );

    await userEvent.click(
      l2.querySelector<HTMLElement>('[data-l2-node="out-grp:eshop-payment"]')!,
    );
    expect(onSelect).toHaveBeenLastCalledWith(
      expect.objectContaining({ type: "outboundGroup", id: "out-grp:eshop-payment" }),
    );

    const firstOutItem = model.outbound[0];
    await userEvent.click(
      l2.querySelector<HTMLElement>(`[data-l2-node="${CSS.escape(firstOutItem.id)}"]`)!,
    );
    expect(onSelect).toHaveBeenLastCalledWith(
      expect.objectContaining({ type: "outbound", id: firstOutItem.id }),
    );

    // Click peer jump buttons on both inbound and outbound real peer groups.
    const jumpButtons = screen.getAllByTitle("Open context");
    expect(jumpButtons.length).toBeGreaterThanOrEqual(2);
    await userEvent.click(jumpButtons[0]);
    await userEvent.click(jumpButtons[jumpButtons.length - 1]);
    expect(onJumpPeer).toHaveBeenCalledWith("eshop-payment");

    // Collapsed aggregate resolves cmd:/evt: edge endpoints to agg:order.
    rerender(
      <TopologyL2Canvas
        model={model}
        records={allRecords}
        zoom={1}
        selection={null}
        collapsedAggs={new Set(["eshop-ordering.order"])}
        words={TOPOLOGY_WORDS.en}
        onSelect={onSelect}
        onToggleCollapseAgg={onToggleCollapseAgg}
        onJumpPeer={onJumpPeer}
      />,
    );
    expect(l2.querySelectorAll("svg path").length).toBeGreaterThan(5);

    // Isolated context renders empty inbound/outbound/subscriptions notices.
    const isolatedModel = buildL2Model(
      allRecords,
      links,
      "eshop-catalog",
      DEFAULT_FILTERS,
    )!;
    rerender(
      <TopologyL2Canvas
        model={isolatedModel}
        records={allRecords}
        zoom={1}
        selection={null}
        collapsedAggs={new Set()}
        words={TOPOLOGY_WORDS.en}
        onSelect={onSelect}
        onToggleCollapseAgg={onToggleCollapseAgg}
        onJumpPeer={onJumpPeer}
      />,
    );
    expect(
      screen.getByText("No cross-context inbound dependencies"),
    ).toBeVisible();
    expect(
      screen.getByText("No cross-context outbound dependencies"),
    ).toBeVisible();
    expect(screen.getByText("No subscriptions in this context")).toBeVisible();
  });

  it("says layers are hidden instead of none when SAGA is switched off, while a truly empty context keeps its notice (#10660)", () => {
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
            name: "agg",
            description: null,
            events: [],
            queries: [],
            schedules: [],
            ownership: "owner",
            commands: [
              {
                name: "Own",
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
          },
        ],
        subscriptions: [
          {
            name: "S.on",
            kind: "saga",
            processor: "S",
            fn: "on",
            source: { context: null, aggregates: [], events: [] },
            derives: ["b.agg.D"],
            calls: [],
            schedules: [],
            rejected: null,
            committed: null,
            job: null,
          },
          {
            name: "S.no",
            kind: "saga",
            processor: "S",
            fn: "no",
            source: { context: null, aggregates: [], events: [] },
            derives: [],
            calls: [],
            schedules: [],
            rejected: ["b.agg.D"],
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
        aggregates: [],
        subscriptions: [],
      },
    ];
    const links = buildCrossContextLinks(records);
    const all = withPlaceholderContexts(records, links);
    const off = { ...DEFAULT_FILTERS, saga: false };
    const words = TOPOLOGY_WORDS.en;

    const l1 = render(
      <TopologyL1Canvas
        records={all}
        crossLinks={links}
        filters={off}
        zoom={1}
        selection={null}
        words={words}
        onSelect={vi.fn()}
        onDrill={vi.fn()}
      />,
    );
    const cardA = l1.container.querySelector<HTMLElement>('[data-l1-ctx="a"]')!;
    expect(within(cardA).queryByText(words.upstreamOnly)).toBeNull();
    expect(within(cardA).getByText("1 hidden by switched-off layers")).toBeVisible();
    expect(
      within(l1.container.querySelector<HTMLElement>('[data-l1-ctx="b"]')!).getByText(
        words.upstreamOnly,
      ),
    ).toBeVisible();
    l1.unmount();

    const modelA = buildL2Model(all, links, "a", off)!;
    const { rerender } = render(
      <TopologyL2Canvas
        model={modelA}
        records={all}
        zoom={1}
        selection={null}
        collapsedAggs={new Set()}
        words={words}
        onSelect={vi.fn()}
        onToggleCollapseAgg={vi.fn()}
        onJumpPeer={vi.fn()}
      />,
    );
    for (const none of [words.noInbound, words.noOutbound, words.noSubscriptions]) {
      expect(screen.queryByText(none)).toBeNull();
    }
    expect(screen.getAllByText("1 hidden by switched-off layers")).toHaveLength(3);
    expect(screen.getByText("0/1 Processors")).toBeVisible();

    // Switching off a protocol layer (receipt) alone also reports hidden inbound items instead of "none".
    const noReceipt = buildL2Model(all, links, "a", { ...DEFAULT_FILTERS, receipt: false })!;
    rerender(
      <TopologyL2Canvas
        model={noReceipt}
        records={all}
        zoom={1}
        selection={null}
        collapsedAggs={new Set()}
        words={words}
        onSelect={vi.fn()}
        onToggleCollapseAgg={vi.fn()}
        onJumpPeer={vi.fn()}
      />,
    );
    expect(screen.queryByText(words.noInbound)).toBeNull();
    expect(screen.getByText("1 hidden by switched-off layers")).toBeVisible();
  });

  it("routes outbound receipts along the bottom bus and colours them by receiptKind (#10660)", () => {
    const records: TopologyRecord[] = [
      {
        service: "inv-service",
        version: null,
        syncedAt: null,
        name: "inv",
        description: null,
        published: [],
        aggregates: [
          {
            name: "stock",
            description: null,
            events: [],
            queries: [],
            schedules: ["ord.order.Expire"],
            ownership: "owner",
            commands: ["Reserve", "Release"].map((name) => ({
              name,
              creation: "none",
              produces: null,
              routes: [],
              mounted: false,
              transformsTo: null,
              description: null,
              system: false,
              internal: false,
            })),
          },
        ],
        subscriptions: [],
      },
      {
        service: "ord-service",
        version: null,
        syncedAt: null,
        name: "ord",
        description: null,
        published: [],
        aggregates: [],
        subscriptions: [
          {
            name: "OrderSaga.onOk",
            kind: "saga",
            processor: "OrderSaga",
            fn: "onOk",
            source: { context: null, aggregates: [], events: [] },
            derives: [],
            calls: [],
            schedules: [],
            committed: ["inv.stock.Reserve"],
            rejected: null,
            job: null,
          },
          {
            name: "OrderSaga.onErr",
            kind: "saga",
            processor: "OrderSaga",
            fn: "onErr",
            source: { context: null, aggregates: [], events: [] },
            derives: [],
            calls: [],
            schedules: [],
            committed: null,
            rejected: ["inv.stock.Reserve", "inv.stock.Release"],
            job: null,
          },
        ],
      },
    ];
    const links = buildCrossContextLinks(records);
    const all = withPlaceholderContexts(records, links);
    const model = buildL2Model(all, links, "inv", DEFAULT_FILTERS)!;
    const rects = vi
      .spyOn(HTMLElement.prototype, "getBoundingClientRect")
      .mockImplementation(() => new DOMRect(40, 40, 120, 30));
    const { container } = render(
      <TopologyL2Canvas
        model={model}
        records={all}
        zoom={1}
        selection={null}
        collapsedAggs={new Set()}
        words={TOPOLOGY_WORDS.en}
        onSelect={vi.fn()}
        onToggleCollapseAgg={vi.fn()}
        onJumpPeer={vi.fn()}
      />,
    );
    rects.mockRestore();
    const drawn = (colour: string) =>
      [...container.querySelectorAll(`path[stroke="var(${colour})"]`)].map(
        (x) => x.getAttribute("d")!,
      );
    // Routed along the bottom bus (not a straight bezier "C" crossing processors).
    expect(drawn("--chart-2").filter((d) => !d.includes("C"))).toHaveLength(1);
    expect(drawn("--destructive").filter((d) => !d.includes("C"))).toHaveLength(2);
    // Aggregate-origin outbound schedule also routes along the bottom bus.
    expect(drawn("--chart-5").filter((d) => !d.includes("C"))).toHaveLength(1);
  });

  it.each(["en", "zh-CN"] as const)(
    "uses unnamed-context words for #/$defs class placeholders on L1 and L2 (%s) (#10660)",
    (locale) => {
      const words = TOPOLOGY_WORDS[locale];
      const own =
        locale === "en"
          ? "The Manifest does not name the context"
          : "Manifest 未指明所属上下文";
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
              name: "S.on",
              kind: "saga",
              processor: "S",
              fn: "on",
              source: { context: null, aggregates: [], events: [] },
              derives: ["#/$defs/a.CreateTemplate", "ext.agg.Ping"],
              calls: [],
              schedules: [],
              committed: ["#/$defs/a.CreateTemplate"],
              rejected: null,
              job: null,
            },
          ],
        },
      ];
      const links = buildCrossContextLinks(records);
      const all = withPlaceholderContexts(records, links);
      const l1 = render(
        <TopologyL1Canvas
          records={all}
          crossLinks={links}
          filters={DEFAULT_FILTERS}
          zoom={1}
          selection={null}
          words={words}
          onSelect={vi.fn()}
          onDrill={vi.fn()}
        />,
      );
      expect(
        within(l1.container.querySelector<HTMLElement>('[data-l1-ctx="?"]')!).getByText(
          own,
        ),
      ).toBeVisible();
      expect(
        within(l1.container.querySelector<HTMLElement>('[data-l1-ctx="ext"]')!).getByText(
          words.placeholderContext,
        ),
      ).toBeVisible();
      l1.unmount();

      const model = buildL2Model(all, links, "a", DEFAULT_FILTERS)!;
      render(
        <TopologyL2Canvas
          model={model}
          records={all}
          zoom={1}
          selection={null}
          collapsedAggs={new Set()}
          words={words}
          onSelect={vi.fn()}
          onToggleCollapseAgg={vi.fn()}
          onJumpPeer={vi.fn()}
        />,
      );
      expect(screen.getAllByText(own)).toHaveLength(2);
      expect(screen.getByText(words.placeholderContext)).toBeVisible();
      expect(screen.getByText("ext")).toHaveAttribute("title", "ext");
    },
  );

  it.each(["en", "zh-CN"] as const)(
    "shows system-command derives under unnamed placeholder on L1 and L2 without noOutbound or external wording (%s) (#11226)",
    (locale) => {
      const words = TOPOLOGY_WORDS[locale];
      const records: TopologyRecord[] = [
        {
          service: "view-store-service",
          version: null,
          syncedAt: null,
          name: "view-store",
          description: null,
          published: [],
          aggregates: [],
          subscriptions: [
            {
              name: "ViewAudienceSaga.onOwnerChanged",
              kind: "saga",
              processor: "ViewAudienceSaga",
              fn: "onOwnerChanged",
              source: { context: null, aggregates: [], events: [] },
              derives: ["wow.lifecycle.TransferOwner"],
              calls: [],
              schedules: [],
              committed: null,
              rejected: null,
              job: null,
            },
          ],
        },
      ];
      const links = buildCrossContextLinks(records);
      const all = withPlaceholderContexts(records, links);

      const l1 = render(
        <TopologyL1Canvas
          records={all}
          crossLinks={links}
          filters={DEFAULT_FILTERS}
          zoom={1}
          selection={null}
          words={words}
          onSelect={vi.fn()}
          onDrill={vi.fn()}
        />,
      );
      expect(
        within(l1.container.querySelector<HTMLElement>('[data-l1-ctx="?"]')!).getByText(
          words.unnamedContext,
        ),
      ).toBeVisible();
      expect(screen.queryByText(words.placeholderContext)).not.toBeInTheDocument();
      l1.unmount();

      const model = buildL2Model(all, links, "view-store", DEFAULT_FILTERS)!;
      render(
        <TopologyL2Canvas
          model={model}
          records={all}
          zoom={1}
          selection={null}
          collapsedAggs={new Set()}
          words={words}
          onSelect={vi.fn()}
          onToggleCollapseAgg={vi.fn()}
          onJumpPeer={vi.fn()}
        />,
      );
      expect(screen.getByText(words.unnamedContext)).toBeVisible();
      expect(screen.getByText("wow.lifecycle.TransferOwner")).toBeVisible();
      expect(screen.queryByText(words.noOutbound)).not.toBeInTheDocument();
      expect(screen.queryByText(words.placeholderContext)).not.toBeInTheDocument();
    },
  );
});
