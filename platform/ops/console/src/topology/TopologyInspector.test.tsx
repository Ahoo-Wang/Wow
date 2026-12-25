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

import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router";
import { describe, expect, it, vi } from "vitest";
import { TopologyInspector } from "./TopologyInspector.tsx";
import { topologyFreshnessOf } from "./topologyService.ts";
import {
  buildCrossContextLinks,
  buildL2Model,
  DEFAULT_FILTERS,
  groupCrossLinks,
  withPlaceholderContexts,
  type TopologyRecord,
} from "./topologyGraph.ts";
import { TOPOLOGY_WORDS } from "./topologyWords.ts";
import type { TopologySelection } from "./types.ts";

const RECORDS: TopologyRecord[] = [
  {
    service: "eshop-ordering-service",
    version: "2.1.0",
    syncedAt: "100",
    name: "eshop-ordering",
    description: "Ordering domain",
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
        description: "Order aggregate",
        commands: [
          {
            name: "SubmitOrder",
            creation: "required",
            produces: ["OrderSubmitted"],
            routes: [
              { method: "POST", path: "/eshop-ordering/order/submit-order" },
            ],
            mounted: false,
            transformsTo: null,
            description: "Creates an order",
            system: false,
            internal: true,
          },
          {
            name: "QuickCheckout",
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
            name: "PingOrder",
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
        events: [
          {
            name: "OrderSubmitted",
            revision: 2,
            description: "Order was created",
          },
          { name: "OrphanEvent", revision: 1, description: null },
        ],
        queries: ["snapshot", "events"],
        schedules: ["eshop-ordering.order.ExpireOrder"],
        ownership: "owner",
      },
      {
        name: "draft",
        description: null,
        commands: [],
        events: [],
        queries: [],
        schedules: [],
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
        derives: ["eshop-inventory.stock.ReserveStock"],
        calls: ["eshop-payment.payment.Authorize"],
        schedules: ["eshop-ordering.order.ExpireOrder"],
        rejected: ["eshop-inventory.stock.ReserveStock"],
        committed: [],
        job: null,
      },
      {
        name: "OrderSaga.onTick",
        kind: "saga",
        processor: "OrderSaga",
        fn: "onTick",
        source: { context: null, aggregates: [], events: [] },
        derives: [],
        calls: [],
        schedules: [],
        rejected: [],
        committed: ["eshop-inventory.stock.ReserveStock"],
        job: {
          name: "order-sweep",
          cron: "0 */5 * * * *",
          timeZone: "UTC",
          scope: "system",
        },
      },
    ],
  },
  {
    service: "eshop-payment-service",
    version: null,
    syncedAt: null,
    name: "eshop-payment",
    description: null,
    published: [],
    aggregates: [],
    subscriptions: [
      {
        name: "PaymentProjection.onAnyOrderEvent",
        kind: "projection",
        processor: "PaymentProjection",
        fn: "onAnyOrderEvent",
        source: { context: "eshop-ordering", aggregates: [], events: [] },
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

const LINKS = buildCrossContextLinks(RECORDS);
const ALL_RECORDS = withPlaceholderContexts(RECORDS, LINKS);
const GROUPED = groupCrossLinks(LINKS);
const L2_MODEL = buildL2Model(
  ALL_RECORDS,
  LINKS,
  "eshop-ordering",
  { ...DEFAULT_FILTERS, systemCmds: true },
)!;

function renderInspector(
  props: Partial<React.ComponentProps<typeof TopologyInspector>> = {},
) {
  const onDrill = vi.fn();
  const onRemoveContext = vi.fn();
  const onCloseMobile = vi.fn();
  render(
    <MemoryRouter>
      <TopologyInspector
        level="L1"
        activeContext="eshop-ordering"
        records={ALL_RECORDS}
        crossLinks={LINKS}
        selection={null}
        canRemove={true}
        removing={false}
        words={TOPOLOGY_WORDS.en}
        onDrill={onDrill}
        onRemoveContext={onRemoveContext}
        onCloseMobile={onCloseMobile}
        {...props}
      />
    </MemoryRouter>,
  );
  return { onDrill, onRemoveContext, onCloseMobile };
}

describe("TopologyInspector", () => {
  it("renders L1 global overview with counts and cross-context summary", () => {
    renderInspector({ level: "L1", selection: null });
    expect(screen.getByText("Static Topology")).toBeVisible();
    expect(screen.getByText(/Cross-Context Collaborations/)).toBeVisible();
    expect(screen.getAllByText(/eshop-ordering → eshop-inventory/).length).toBeGreaterThan(0);
  });

  it("renders L2 active context summary, remove confirmation, and mobile close button", async () => {
    const { onRemoveContext, onCloseMobile } = renderInspector({
      level: "L2",
      activeContext: "eshop-ordering",
      selection: null,
    });
    expect(screen.getByText("eshop-ordering")).toBeVisible();
    expect(screen.getByText("version: 2.1.0")).toBeVisible();
    expect(screen.getByText("Ordering domain")).toBeVisible();

    await userEvent.click(screen.getByRole("button", { name: "Close details" }));
    expect(onCloseMobile).toHaveBeenCalledTimes(1);

    // Operator two-step remove without reason.
    await userEvent.click(screen.getByRole("button", { name: "Remove from topology" }));
    await userEvent.click(screen.getByRole("button", { name: "Confirm remove" }));
    expect(onRemoveContext).toHaveBeenCalledWith("eshop-ordering", undefined);
  });

  it("renders L1 context selection with Inspect Inside button and empty placeholders", async () => {
    const emptyCtx: TopologyRecord = {
      service: "empty-svc",
      version: null,
      syncedAt: null,
      name: "empty-ctx",
      description: null,
      aggregates: [],
      subscriptions: [],
      published: [],
    };
    const { onDrill } = renderInspector({
      level: "L1",
      records: [emptyCtx],
      crossLinks: [],
      selection: { type: "context", id: "empty-ctx", data: emptyCtx },
      removing: true,
    });
    expect(screen.getByRole("button", { name: "Removing…" })).toBeDisabled();
    await userEvent.click(screen.getByRole("button", { name: "Inspect Inside →" }));
    expect(onDrill).toHaveBeenCalledWith("empty-ctx");
  });

  it("renders l1Edge contract details with enabled real drills and disabled placeholder drills", async () => {
    const edgeToPlaceholder = GROUPED.find(
      (g) => g.toContext === "eshop-inventory",
    )!;
    const { onDrill } = renderInspector({
      selection: {
        type: "l1Edge",
        id: edgeToPlaceholder.id,
        data: edgeToPlaceholder,
      },
    });
    const fromBtn = screen.getByRole("button", { name: "eshop-ordering →" });
    const toBtn = screen.getByRole("button", { name: "eshop-inventory →" });
    expect(fromBtn).toBeEnabled();
    expect(toBtn).toBeDisabled();
    await userEvent.click(fromBtn);
    expect(onDrill).toHaveBeenCalledWith("eshop-ordering");

    // Edge between two real contexts enables both buttons.
    const realEdge = GROUPED.find(
      (g) => g.fromContext === "eshop-ordering" && g.toContext === "eshop-payment",
    )!;
    const { onDrill: onDrill2 } = renderInspector({
      selection: { type: "l1Edge", id: realEdge.id, data: realEdge },
    });
    await userEvent.click(screen.getByRole("button", { name: "eshop-payment →" }));
    expect(onDrill2).toHaveBeenCalledWith("eshop-payment");
  });

  it("renders command details for normal, mounted, and undeclared-produces commands", () => {
    const submitCmd = L2_MODEL.commands.find((c) => c.cmd.name === "SubmitOrder")!;
    renderInspector({
      level: "L2",
      selection: {
        type: "command",
        id: submitCmd.id,
        l2NodeId: submitCmd.id,
        context: "eshop-ordering",
        data: submitCmd,
      },
    });
    expect(screen.getByText("Creates an order")).toBeVisible();
    expect(screen.getByText("creation: required")).toBeVisible();
    expect(screen.getByText("🔒 @InternalCommand")).toBeVisible();
    expect(
      screen.getByText("POST /eshop-ordering/order/submit-order"),
    ).toBeVisible();
    expect(screen.getByText("OrderSubmitted")).toBeVisible();

    const mountedCmd = L2_MODEL.commands.find(
      (c) => c.cmd.name === "QuickCheckout",
    )!;
    renderInspector({
      level: "L2",
      selection: {
        type: "command",
        id: mountedCmd.id,
        l2NodeId: mountedCmd.id,
        context: "eshop-ordering",
        data: mountedCmd,
      },
    });
    expect(screen.getByText("↪ @MountedCommand")).toBeVisible();
    expect(screen.getByText("System")).toBeVisible();
    expect(screen.getByText("eshop-ordering.order.SubmitOrder")).toBeVisible();

    const pingCmd = L2_MODEL.commands.find((c) => c.cmd.name === "PingOrder")!;
    renderInspector({
      level: "L2",
      selection: {
        type: "command",
        id: pingCmd.id,
        l2NodeId: pingCmd.id,
        context: "eshop-ordering",
        data: pingCmd,
      },
    });
    expect(screen.getByText("Not statically declared")).toBeVisible();
  });

  it("renders published and unpublished aggregate details in EN and ZH", () => {
    const orderAgg = L2_MODEL.aggregates.find((a) => a.agg.name === "order")!;
    renderInspector({
      level: "L2",
      selection: {
        type: "aggregate",
        id: orderAgg.id,
        l2NodeId: orderAgg.id,
        context: "eshop-ordering",
        data: orderAgg,
      },
    });
    expect(screen.getByText("Order aggregate")).toBeVisible();
    expect(screen.getByText("snapshot, events")).toBeVisible();
    expect(screen.getByText("Yes")).toBeVisible();
    expect(screen.getByText("wow.eshop-ordering.order.state")).toBeVisible();
    expect(screen.getByText("⏱ eshop-ordering.order.ExpireOrder")).toBeVisible();

    const draftAgg = L2_MODEL.aggregates.find((a) => a.agg.name === "draft")!;
    renderInspector({
      level: "L2",
      words: TOPOLOGY_WORDS["zh-CN"],
      selection: {
        type: "aggregate",
        id: draftAgg.id,
        l2NodeId: draftAgg.id,
        context: "eshop-ordering",
        data: draftAgg,
      },
    });
    expect(screen.getByText("否")).toBeVisible();
  });

  it("renders event producers and subscribers including orphan events", () => {
    const submittedEvt = L2_MODEL.events.find(
      (e) => e.evt.name === "OrderSubmitted",
    )!;
    renderInspector({
      level: "L2",
      selection: {
        type: "event",
        id: submittedEvt.id,
        l2NodeId: submittedEvt.id,
        context: "eshop-ordering",
        data: submittedEvt,
      },
    });
    expect(screen.getByText("Order was created")).toBeVisible();
    expect(screen.getByText("revision: 2")).toBeVisible();
    expect(screen.getByText("SubmitOrder")).toBeVisible();
    expect(screen.getByText(/PaymentProjection\.onAnyOrderEvent/)).toBeVisible();

    const orphanEvt = L2_MODEL.events.find((e) => e.evt.name === "OrphanEvent")!;
    renderInspector({
      level: "L2",
      records: [RECORDS[0]],
      selection: {
        type: "event",
        id: orphanEvt.id,
        l2NodeId: orphanEvt.id,
        context: "eshop-ordering",
        data: orphanEvt,
      },
    });
    expect(screen.getByText("No known subscribers")).toBeVisible();
  });

  it("renders processor and handler views with schedule, receipts, wildcards, and no-outgoing hint", () => {
    const saga = L2_MODEL.procs.find((p) => p.name === "OrderSaga")!;
    renderInspector({
      level: "L2",
      selection: {
        type: "processor",
        id: "proc:OrderSaga",
        l2NodeId: "proc:OrderSaga",
        context: "eshop-ordering",
        data: saga,
      },
    });
    expect(screen.getByText("Handlers (2)")).toBeVisible();
    expect(
      screen.getByText(/⏱ @OnSchedule\(order-sweep · 0 \*\/5 \* \* \* \* UTC\)/),
    ).toBeVisible();
    expect(screen.getByText("✓ @OnCommitted: *")).toBeVisible();
    expect(
      screen.getByText("✕ @OnRejected: eshop-inventory.stock.ReserveStock"),
    ).toBeVisible();
    expect(screen.getByText("✕ @OnRejected: *")).toBeVisible();
    expect(
      screen.getByText("➤ derives: eshop-inventory.stock.ReserveStock"),
    ).toBeVisible();
    expect(
      screen.getByText("⚡ calls: eshop-payment.payment.Authorize"),
    ).toBeVisible();
    expect(
      screen.getByText("⏱ schedules: eshop-ordering.order.ExpireOrder"),
    ).toBeVisible();

    // Handler with no outgoing commands.
    const tickHandler = saga.handlers.find((h) => h.fn === "onTick")!;
    renderInspector({
      level: "L2",
      selection: {
        type: "handler",
        id: `hdl:${tickHandler.name}`,
        l2NodeId: `hdl:${tickHandler.name}`,
        context: "eshop-ordering",
        data: { processor: saga, handler: tickHandler },
      },
    });
    expect(
      screen.getByText("No outgoing commands (projection / side-effect)"),
    ).toBeVisible();

    // Handler with all outgoing kinds.
    const subHandler = saga.handlers.find((h) => h.fn === "onSubmitted")!;
    renderInspector({
      level: "L2",
      selection: {
        type: "handler",
        id: `hdl:${subHandler.name}`,
        l2NodeId: `hdl:${subHandler.name}`,
        context: "eshop-ordering",
        data: { processor: saga, handler: subHandler },
      },
    });
    expect(screen.getByText("OrderSaga.onSubmitted()")).toBeVisible();
  });

  it("renders inbound/outbound groups and items with jump buttons only for real peers", async () => {
    const realOutGroup = L2_MODEL.outboundGroups.find(
      (g) => g.peerContext === "eshop-payment",
    )!;
    const { onDrill } = renderInspector({
      level: "L2",
      selection: {
        type: "outboundGroup",
        id: realOutGroup.id,
        l2NodeId: realOutGroup.id,
        context: "eshop-ordering",
        data: realOutGroup,
      } satisfies TopologySelection,
    });
    await userEvent.click(
      screen.getByRole("button", { name: "Open context (eshop-payment) →" }),
    );
    expect(onDrill).toHaveBeenCalledWith("eshop-payment");

    // Placeholder inbound group hides jump button.
    const placeholderInGroup = L2_MODEL.inboundGroups.find(
      (g) => g.peerContext === "eshop-inventory",
    )!;
    renderInspector({
      level: "L2",
      selection: {
        type: "inboundGroup",
        id: placeholderInGroup.id,
        l2NodeId: placeholderInGroup.id,
        context: "eshop-ordering",
        data: placeholderInGroup,
      },
    });
    expect(
      screen.queryByRole("button", { name: /Open context \(eshop-inventory\)/ }),
    ).not.toBeInTheDocument();

    // Single outbound item for real peer shows jump button.
    const realItem = realOutGroup.items[0];
    const { onDrill: onDrillItem } = renderInspector({
      level: "L2",
      selection: {
        type: "outbound",
        id: realItem.id,
        l2NodeId: realItem.id,
        context: "eshop-ordering",
        data: realItem,
      },
    });
    await userEvent.click(
      screen.getAllByRole("button", { name: "Open context (eshop-payment) →" }).at(-1)!,
    );
    expect(onDrillItem).toHaveBeenCalledWith("eshop-payment");

    // Single inbound item for placeholder hides jump button.
    const placeholderItem = placeholderInGroup.items[0];
    renderInspector({
      level: "L2",
      selection: {
        type: "inbound",
        id: placeholderItem.id,
        l2NodeId: placeholderItem.id,
        context: "eshop-ordering",
        data: placeholderItem,
      },
    });
    expect(screen.getAllByText(/eshop-inventory/).length).toBeGreaterThan(0);
  });

  it("displays per-context Manifest read freshness states without using syncedAt", () => {
    const orderingSelection: TopologySelection = {
      type: "context",
      id: "eshop-ordering",
      data: RECORDS[0],
    };

    const { unmount } = render(
      <MemoryRouter>
        <TopologyInspector
          level="L1"
          activeContext={null}
          records={RECORDS}
          crossLinks={[]}
          freshness={topologyFreshnessOf(
            false,
            [
              {
                context: "eshop-ordering",
                lastReadAt: Date.UTC(2026, 11, 24, 10, 0, 0),
                failure: null,
              },
            ],
            false,
          )}
          selection={orderingSelection}
          canRemove={false}
          removing={false}
          words={TOPOLOGY_WORDS.en}
          onDrill={vi.fn()}
          onRemoveContext={vi.fn()}
        />
      </MemoryRouter>,
    );
    expect(screen.getByTestId("topology-freshness")).toHaveTextContent(
      "last read: 2026-12-24T10:00:00.000Z",
    );
    unmount();

    const { unmount: unmountFailed } = render(
      <MemoryRouter>
        <TopologyInspector
          level="L1"
          activeContext={null}
          records={RECORDS}
          crossLinks={[]}
          freshness={topologyFreshnessOf(
            false,
            [
              {
                context: "eshop-ordering",
                lastReadAt: Date.UTC(2026, 11, 24, 9, 0, 0),
                failure: "unreachable",
              },
            ],
            false,
          )}
          selection={orderingSelection}
          canRemove={false}
          removing={false}
          words={TOPOLOGY_WORDS.en}
          onDrill={vi.fn()}
          onRemoveContext={vi.fn()}
        />
      </MemoryRouter>,
    );
    expect(screen.getByTestId("topology-freshness")).toHaveTextContent(
      "read failed (unreachable) · 2026-12-24T09:00:00.000Z",
    );
    unmountFailed();

    const { unmount: unmountUnknown } = render(
      <MemoryRouter>
        <TopologyInspector
          level="L1"
          activeContext={null}
          records={RECORDS}
          crossLinks={[]}
          freshness={topologyFreshnessOf(
            false,
            [
              { context: "eshop-ordering", lastReadAt: null, failure: null },
            ],
            false,
          )}
          selection={orderingSelection}
          canRemove={false}
          removing={false}
          words={TOPOLOGY_WORDS.en}
          onDrill={vi.fn()}
          onRemoveContext={vi.fn()}
        />
      </MemoryRouter>,
    );
    expect(screen.getByTestId("topology-freshness")).toHaveTextContent(
      "not yet read since this ops node started",
    );
    unmountUnknown();

    const { unmount: unmountUnlisted } = render(
      <MemoryRouter>
        <TopologyInspector
          level="L1"
          activeContext={null}
          records={RECORDS}
          crossLinks={[]}
          freshness={{
            readByContext: new Map(),
            readsUnavailable: false,
            failingReads: [],
          }}
          selection={orderingSelection}
          canRemove={false}
          removing={false}
          words={TOPOLOGY_WORDS.en}
          onDrill={vi.fn()}
          onRemoveContext={vi.fn()}
        />
      </MemoryRouter>,
    );
    expect(screen.getByTestId("topology-freshness")).toHaveTextContent(
      "not listed in wow.peers",
    );
    unmountUnlisted();

    render(
      <MemoryRouter>
        <TopologyInspector
          level="L1"
          activeContext={null}
          records={RECORDS}
          crossLinks={[]}
          freshness={topologyFreshnessOf(false, [], true)}
          selection={orderingSelection}
          canRemove={false}
          removing={false}
          words={TOPOLOGY_WORDS.en}
          onDrill={vi.fn()}
          onRemoveContext={vi.fn()}
        />
      </MemoryRouter>,
    );
    expect(screen.getByTestId("topology-freshness")).toHaveTextContent(
      "freshness unavailable",
    );
  });

  it.each(["en", "zh-CN"] as const)(
    "uses unnamed-context words for #/$defs class placeholders across context, boundary, and L1 edge views (%s) (#10660)",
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
              derives: ["#/$defs/a.CreateTemplate"],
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
      const model = buildL2Model(all, links, "a", DEFAULT_FILTERS)!;
      const q = all.find((r) => r.name === "?")!;
      const groups = groupCrossLinks(links);

      for (const selection of [
        { type: "context" as const, id: "?", data: q },
        {
          type: "outbound" as const,
          id: "x",
          l2NodeId: "x",
          context: "a",
          data: model.outbound[0],
        },
        {
          type: "outboundGroup" as const,
          id: "x",
          l2NodeId: "x",
          context: "a",
          data: model.outboundGroups[0],
        },
      ]) {
        const view = render(
          <MemoryRouter>
            <TopologyInspector
              level="L1"
              activeContext="a"
              records={all}
              crossLinks={links}
              selection={selection}
              canRemove
              removing={false}
              words={words}
              onDrill={vi.fn()}
              onRemoveContext={vi.fn()}
            />
          </MemoryRouter>,
        );
        expect(screen.getByText(own)).toBeVisible();
        expect(view.container.textContent).not.toMatch(/external|External|尚未同步/);
        view.unmount();
      }

      // L1 edges with `?` as target (derive a->?) and as source (receipt ?->a).
      for (const grp of groups) {
        const edge = render(
          <MemoryRouter>
            <TopologyInspector
              level="L1"
              activeContext="a"
              records={all}
              crossLinks={links}
              selection={{ type: "l1Edge", id: grp.id, data: grp }}
              canRemove
              removing={false}
              words={words}
              onDrill={vi.fn()}
              onRemoveContext={vi.fn()}
            />
          </MemoryRouter>,
        );
        expect(screen.getByRole("button", { name: "? →" })).toHaveAttribute(
          "title",
          own,
        );
        edge.unmount();
      }
    },
  );

  it("shows em-dashes in overview counts when the estate is unknown (#10660)", () => {
    render(
      <MemoryRouter>
        <TopologyInspector
          level="L1"
          activeContext={null}
          records={[]}
          crossLinks={[]}
          known={false}
          selection={null}
          canRemove={false}
          removing={false}
          words={TOPOLOGY_WORDS.en}
          onDrill={vi.fn()}
          onRemoveContext={vi.fn()}
        />
      </MemoryRouter>,
    );
    expect(screen.getByText("Contexts").nextSibling).toHaveTextContent("—");
    expect(screen.getByText("Aggregates").nextSibling).toHaveTextContent("—");
    expect(screen.getByText("Processors").nextSibling).toHaveTextContent("—");
    expect(screen.getByText("Cross-Context Collaborations (—)")).toBeVisible();
  });
});
