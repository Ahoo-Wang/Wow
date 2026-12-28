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

import { Fetcher } from "@ahoo-wang/fetcher";
import { WowProblemError } from "@ahoo-wang/wow-client";
import { MemoryViewStore } from "@ahoo-wang/wow-view-engine";
import { memorySource } from "@ahoo-wang/wow-view-engine/testing";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { createMemoryRouter, RouterProvider } from "react-router";
import { describe, expect, it, vi } from "vitest";
import { ServicesProvider } from "@/app/services.tsx";
import { I18nProvider, type Locale } from "@/i18n.tsx";
import { ROUTES } from "@/router.tsx";
import { CallerStore, type OpsCaller } from "@/services/caller.ts";
import type { OpsServices } from "@/services/ops.ts";
import type { TopologyRecord } from "@/topology/topologyGraph.ts";
import type {
  TopologyContextRead,
  TopologyRead,
} from "@/topology/topologyService.ts";
import { createOpsEngine } from "@/views/engine.ts";

const RECORDS: TopologyRecord[] = [
  {
    service: "eshop-basket-service",
    version: "1.0.0",
    syncedAt: "100",
    name: "eshop-basket",
    description: "Basket context",
    published: [{ aggregate: "basket", topic: "wow.eshop-basket.basket.state", includeState: true }],
    aggregates: [
      {
        name: "basket",
        description: "Buyer basket",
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
        queries: ["snapshot"],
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
    description: "Ordering context",
    published: [{ aggregate: "order", topic: "wow.eshop-ordering.order.state", includeState: true }],
    aggregates: [
      {
        name: "order",
        description: "Buyer order",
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
        ],
        events: [{ name: "OrderSubmitted", revision: 1, description: null }],
        queries: ["snapshot"],
        schedules: [],
        ownership: "owner",
      },
    ],
    subscriptions: [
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
    ],
  },
];

function renderTopology(
  records: TopologyRecord[],
  {
    caller = { user: "alice", tenant: "(platform)", roles: ["ops.operator"] } as OpsCaller,
    locale = "en" as Locale,
    listMock = vi.fn(
      async (): Promise<TopologyRead> => ({
        records,
        cut: false,
      }),
    ),
    readsMock = undefined as
      | ((signal?: AbortSignal) => Promise<TopologyContextRead[]>)
      | undefined,
    removeMock = vi.fn(async () => ({})),
  } = {},
) {
  const callers = new CallerStore(null, null);
  callers.set(caller);
  const services: OpsServices = {
    callers,
    fetcher: new Fetcher({ baseURL: "" }),
    commands: {
      retry: vi.fn(async () => ({})),
      skip: vi.fn(async () => ({})),
      markRecoverable: vi.fn(async () => ({})),
      applyRetrySpec: vi.fn(async () => ({})),
    },
    engine: createOpsEngine({
      source: memorySource([]),
      store: new MemoryViewStore(),
    }),
    history: vi.fn(async () => ({ streams: [], cut: false })),
    topology: {
      list: listMock,
      ...(readsMock ? { reads: readsMock } : {}),
      remove: removeMock,
    },
  };
  const router = createMemoryRouter(ROUTES, { initialEntries: ["/topology"] });
  const view = render(
    <I18nProvider initial={locale}>
      <ServicesProvider services={services}>
        <RouterProvider router={router} />
      </ServicesProvider>
    </I18nProvider>,
  );
  return { list: listMock, removeMock, unmount: view.unmount };
}

describe("TopologyPage", () => {
  it("renders L1 context map, requires two-step remove confirmation with optional reason, and drills into L2", async () => {
    const removeMock = vi.fn(async () => ({}));
    renderTopology(RECORDS, { removeMock });

    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();
    expect(screen.getAllByText("eshop-basket").length).toBeGreaterThan(0);
    expect(screen.getAllByText("eshop-ordering").length).toBeGreaterThan(0);

    // Select a context card and verify two-step confirmation with Cancel then Confirm + reason.
    await userEvent.click(screen.getAllByText("eshop-basket")[0]);
    const removeBtn = await screen.findByRole("button", { name: "Remove from topology" });
    await userEvent.click(removeBtn);
    expect(removeMock).not.toHaveBeenCalled();

    // Cancel aborts removal.
    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));
    expect(removeMock).not.toHaveBeenCalled();

    // Re-open confirmation, enter reason, and confirm.
    await userEvent.click(screen.getByRole("button", { name: "Remove from topology" }));
    await userEvent.type(
      screen.getByPlaceholderText("e.g. Service decommissioned"),
      "retired service",
    );
    await userEvent.click(screen.getByRole("button", { name: "Confirm remove" }));
    expect(removeMock).toHaveBeenCalledWith("eshop-basket", "retired service");

    // Drill into L2 Context Inside.
    await userEvent.click(screen.getAllByRole("button", { name: "Inspect Inside →" })[1]);
    expect(await screen.findByTestId("topology-l2-canvas")).toBeVisible();
    // SubmitOrder appears in both the inbound eshop-basket peer group and inside the order aggregate card.
    expect(screen.getAllByText("SubmitOrder").length).toBeGreaterThanOrEqual(2);
    expect(screen.getByText("OrderSubmitted")).toBeVisible();
    expect(screen.getByText("OrderSummaryProjection")).toBeVisible();
  });

  it("hides remove button for ops.viewer callers", async () => {
    renderTopology(RECORDS, {
      caller: { user: "bob", tenant: "(platform)", roles: ["ops.viewer"] },
    });

    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();
    await userEvent.click(screen.getAllByText("eshop-basket")[0]);
    expect(
      screen.queryByRole("button", { name: "Remove from topology" }),
    ).not.toBeInTheDocument();
  });

  it("renders dedicated error titles for load and remove failures", async () => {
    const listMock = vi.fn(async (): Promise<TopologyRead> => {
      throw new Error("topology unavailable");
    });
    renderTopology([], { listMock });
    expect(await screen.findByText("Could not load static topology")).toBeVisible();
    expect(screen.getByText("topology unavailable")).toBeVisible();

    const removeMock = vi.fn(async () => {
      throw new Error("forbidden by policy");
    });
    renderTopology(RECORDS, { removeMock });
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();
    await userEvent.click(screen.getAllByText("eshop-basket")[0]);
    await userEvent.click(await screen.findByRole("button", { name: "Remove from topology" }));
    await userEvent.click(screen.getByRole("button", { name: "Confirm remove" }));
    expect(
      await screen.findByText("Could not remove context from topology"),
    ).toBeVisible();
    expect(screen.getByText("forbidden by policy")).toBeVisible();
  });

  it("imports local manifest JSON and reports an error when JSON has no contexts", async () => {
    renderTopology([]);
    expect(await screen.findByText("No bounded contexts loaded yet")).toBeVisible();

    const fileInput = document.querySelector<HTMLInputElement>('input[type="file"]')!;
    const emptyFile = new File([JSON.stringify({ hello: "world" })], "empty.json", {
      type: "application/json",
    });
    await userEvent.upload(fileInput, emptyFile);
    expect(await screen.findByText("Could not import manifest")).toBeVisible();
    expect(
      screen.getByText("No bounded contexts found in the selected JSON file(s)."),
    ).toBeVisible();

    const validFile = new File(
      [
        JSON.stringify({
          service: { name: "local-demo-service", version: "1.2.0" },
          contexts: [
            {
              name: "local-demo",
              aggregates: [
                {
                  name: "widget",
                  commands: [{ name: "CreateWidget", produces: ["WidgetCreated"] }],
                  events: [{ name: "WidgetCreated", revision: 1 }],
                },
              ],
              subscriptions: [],
              published: [],
            },
          ],
        }),
      ],
      "manifest.json",
      { type: "application/json" },
    );
    await userEvent.upload(fileInput, validFile);
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();
    expect(screen.getAllByText("local-demo").length).toBeGreaterThan(0);
    expect(screen.getByText("Local preview")).toBeVisible();
  });

  it("clears stale L2 selection when a filter hides the selected processor and supports aggregate collapse", async () => {
    renderTopology(RECORDS);
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();

    await userEvent.click(screen.getAllByRole("button", { name: "Inspect Inside →" })[1]);
    const l2 = await screen.findByTestId("topology-l2-canvas");

    // Select the projection processor so other nodes dim.
    await userEvent.click(screen.getByText("OrderSummaryProjection"));
    const orderAggCard = l2.querySelector<HTMLElement>('[data-l2-node="agg:order"]')!;
    expect(orderAggCard.className).not.toContain("topo-dimmed");
    const submitCmdCard = l2.querySelector<HTMLElement>(
      '[data-l2-node="cmd:order.SubmitOrder"]',
    )!;
    expect(submitCmdCard.className).not.toContain("topo-dimmed");

    // Open filters and hide Projection: stale selection must clear so remaining nodes are NOT stuck dimmed.
    await userEvent.click(screen.getByRole("button", { name: "Layers" }));
    await userEvent.click(screen.getByLabelText("Projection"));
    expect(screen.queryByText("OrderSummaryProjection")).not.toBeInTheDocument();
    expect(l2.querySelectorAll(".topo-dimmed")).toHaveLength(0);

    // Collapse and re-expand the aggregate card.
    const collapseBtn = screen.getByRole("button", { name: "Collapse aggregate" });
    await userEvent.click(collapseBtn);
    expect(screen.queryByText("OrderSubmitted")).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Expand aggregate" }));
    expect(screen.getByText("OrderSubmitted")).toBeVisible();
  });

  it("renders schedule protocol badges, wildcard receipts, disabled placeholder drill buttons, and closes search on Escape/outside click", async () => {
    const recordsWithSchedule: TopologyRecord[] = [
      {
        service: "scheduler-service",
        version: "1.0.0",
        syncedAt: "100",
        name: "ops-sched",
        description: null,
        published: [],
        aggregates: [
          {
            name: "task",
            description: null,
            commands: [],
            events: [{ name: "TaskDue", revision: 1, description: null }],
            queries: [],
            schedules: [],
            ownership: "owner",
          },
        ],
        subscriptions: [
          {
            name: "TaskSaga.onTaskDue",
            kind: "saga",
            processor: "TaskSaga",
            fn: "onTaskDue",
            source: { context: "ops-sched", aggregates: ["task"], events: ["TaskDue"] },
            derives: [],
            calls: [],
            schedules: ["external-peer.job.RunJob"],
            rejected: [],
            committed: [],
            job: null,
          },
        ],
      },
    ];

    renderTopology(recordsWithSchedule);
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();

    // Search dropdown closes on Escape and outside click.
    const searchInput = screen.getByPlaceholderText(
      "Search contexts, aggregates, commands, events, sagas...",
    );
    await userEvent.type(searchInput, "TaskSaga");
    expect(screen.getByRole("button", { name: /TaskSaga/ })).toBeVisible();
    await userEvent.keyboard("{Escape}");
    expect(screen.queryByRole("button", { name: /TaskSaga/ })).not.toBeInTheDocument();
    await userEvent.click(searchInput);
    expect(screen.getByRole("button", { name: /TaskSaga/ })).toBeVisible();
    await userEvent.click(document.body);
    expect(screen.queryByRole("button", { name: /TaskSaga/ })).not.toBeInTheDocument();

    // Click L1 edge to placeholder context: placeholder drill button must be disabled, and flow animation renders on L1 edges.
    const l1 = screen.getByTestId("topology-l1-canvas");
    expect(l1.querySelectorAll(".topo-edge-dash-flow, .topo-edge-flow").length).toBeGreaterThan(0);
    const edgeLabel = l1.querySelector("svg g.cursor-pointer")!;
    await userEvent.click(edgeLabel);
    expect(l1.querySelectorAll(".topo-edge-flow-active").length).toBeGreaterThan(0);
    expect(screen.getByRole("button", { name: "ops-sched →" })).toBeEnabled();
    expect(screen.getByRole("button", { name: "external-peer →" })).toBeDisabled();

    // Drill into L2 and verify schedule badge + wildcard receipt inspector display.
    await userEvent.click(screen.getByRole("button", { name: "ops-sched →" }));
    const l2 = await screen.findByTestId("topology-l2-canvas");
    expect(l2).toBeVisible();
    expect(l2.querySelectorAll(".topo-edge-dash-flow, .topo-edge-flow").length).toBeGreaterThan(0);
    expect(screen.getByText("⏱ Schedules")).toBeVisible();
    expect(screen.getByText("⏱ RunJob")).toBeVisible();

    await userEvent.click(screen.getByText("onTaskDue()"));
    expect(screen.getByText("✓ @OnCommitted: *")).toBeVisible();
    expect(screen.getByText("✕ @OnRejected: *")).toBeVisible();
  });

  it("shows empty guidance when no bounded contexts are synced yet", async () => {
    renderTopology([], { locale: "zh-CN" });
    expect(await screen.findByText("尚未读取到任何限界上下文")).toBeVisible();
  });

  it("supports search selection across all hit kinds, no-matches, and clearing search or focus", async () => {
    renderTopology(RECORDS);
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();

    // Search for command, aggregate, event, processor, context, and no-matches.
    const searchInput = screen.getByPlaceholderText(
      "Search contexts, aggregates, commands, events, sagas...",
    );
    await userEvent.type(searchInput, "SubmitOrder");
    await userEvent.click(screen.getByRole("button", { name: /SubmitOrder/ }));
    expect(await screen.findByTestId("topology-l2-canvas")).toBeVisible();
    expect(screen.getByRole("button", { name: "Clear focus" })).toBeVisible();

    // Clear search button resets query.
    await userEvent.click(screen.getByRole("button", { name: "Clear search" }));
    expect(searchInput).toHaveValue("");

    // Search aggregate, event, processor, context, and non-matching query.
    await userEvent.type(searchInput, "order");
    await userEvent.click(
      screen.getByRole("button", { name: /^order\s*aggregate/i }),
    );
    await userEvent.clear(searchInput);
    await userEvent.type(searchInput, "OrderSubmitted");
    await userEvent.click(screen.getByRole("button", { name: /OrderSubmitted/ }));
    await userEvent.clear(searchInput);
    await userEvent.type(searchInput, "OrderSummaryProjection");
    await userEvent.click(
      screen.getByRole("button", { name: /OrderSummaryProjection/ }),
    );
    await userEvent.clear(searchInput);
    await userEvent.type(searchInput, "eshop-basket");
    await userEvent.click(
      screen.getByRole("button", { name: /eshop-basket\s*context/i }),
    );
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();
    await userEvent.clear(searchInput);
    await userEvent.type(searchInput, "definitely-no-hit");
    expect(screen.getByText("No matches")).toBeVisible();
    await userEvent.click(screen.getByRole("button", { name: "Clear search" }));

    // Clear focus via banner button.
    await userEvent.click(screen.getByRole("button", { name: "Clear focus" }));
    expect(screen.queryByRole("button", { name: "Clear focus" })).not.toBeInTheDocument();
  });

  it("supports toolbar L1/L2 navigation, context switching, and layer filters clearing stale L1 edge selection", async () => {
    renderTopology(RECORDS);
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();

    // Switch to L2 via toolbar, switch context via pill, then back to L1.
    await userEvent.click(screen.getByRole("button", { name: "L2 · Context Inside" }));
    expect(await screen.findByTestId("topology-l2-canvas")).toBeVisible();
    await userEvent.click(screen.getByRole("button", { name: "eshop-ordering" }));
    await userEvent.click(screen.getByRole("button", { name: "L1 · Context Map" }));
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();

    // Select an L1 edge, then toggle off Sync Calls filter -> stale L1 edge selection clears.
    const l1 = screen.getByTestId("topology-l1-canvas");
    const edgeEl = l1.querySelector("svg g.cursor-pointer")!;
    await userEvent.click(edgeEl);
    expect(screen.getByRole("button", { name: "Clear focus" })).toBeVisible();

    await userEvent.click(screen.getByRole("button", { name: "Layers" }));
    await userEvent.click(screen.getByLabelText("Sync Calls (calls)"));
    expect(screen.queryByRole("button", { name: "Clear focus" })).not.toBeInTheDocument();

    // Toggle remaining filter checkboxes to exercise all protocol & detail toggles.
    await userEvent.click(screen.getByLabelText("SAGA"));
    await userEvent.click(screen.getByLabelText("Reactor"));
    await userEvent.click(screen.getByLabelText("Events (Kafka)"));
    await userEvent.click(screen.getByLabelText("Async Cmds (derives)"));
    await userEvent.click(screen.getByLabelText("Receipts"));
    await userEvent.click(screen.getByLabelText("Schedules"));
    await userEvent.click(screen.getByLabelText("Accepted system commands (wow.*)"));
  });

  it("supports zoom controls, mobile inspector toggle, manual refresh, and local preview import/exit", async () => {
    let resolveFirst!: (read: TopologyRead) => void;
    let callCount = 0;
    const listMock = vi.fn(async (): Promise<TopologyRead> => {
      callCount += 1;
      if (callCount === 1) return { records: RECORDS, cut: false };
      if (callCount === 2) {
        return await new Promise<TopologyRead>((resolve) => {
          resolveFirst = resolve;
        });
      }
      return { records: RECORDS, cut: false };
    });

    renderTopology(RECORDS, { listMock });
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();

    // Zoom in, zoom out, reset.
    await userEvent.click(screen.getByRole("button", { name: "Zoom in" }));
    expect(screen.getByText("110%")).toBeVisible();
    await userEvent.click(screen.getByRole("button", { name: "Zoom out" }));
    expect(screen.getByText("100%")).toBeVisible();
    await userEvent.click(screen.getByRole("button", { name: "Zoom out" }));
    expect(screen.getByText("90%")).toBeVisible();
    await userEvent.click(screen.getByRole("button", { name: "Reset" }));
    expect(screen.getByText("100%")).toBeVisible();

    // Mobile details toggle and close button.
    await userEvent.click(screen.getByRole("button", { name: "Details" }));
    await userEvent.click(screen.getByRole("button", { name: "Close details" }));

    // Manual Refresh starts pending request; resolve it and verify list called.
    await userEvent.click(screen.getByRole("button", { name: "Refresh" }));
    resolveFirst({ records: RECORDS, cut: false });
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();
    expect(listMock).toHaveBeenCalledTimes(2);

    // Import malformed JSON shows import error; valid import + Exit local preview restores server view.
    const fileInput = document.querySelector<HTMLInputElement>('input[type="file"]')!;
    const badFile = new File(["{not-json"], "broken.json", {
      type: "application/json",
    });
    await userEvent.upload(fileInput, badFile);
    expect(await screen.findByText("Could not import manifest")).toBeVisible();

    const goodFile = new File(
      [
        JSON.stringify({
          service: { name: "local-svc" },
          contexts: [{ name: "local-ctx", aggregates: [], subscriptions: [], published: [] }],
        }),
      ],
      "good.json",
      { type: "application/json" },
    );
    await userEvent.upload(fileInput, goodFile);
    expect(await screen.findByText("Local preview")).toBeVisible();
    await userEvent.click(
      screen.getByRole("button", { name: "Exit local preview" }),
    );
    expect(screen.queryByText("Local preview")).not.toBeInTheDocument();
  });

  function createLargeTopologyRecords(): TopologyRecord[] {
    return Array.from({ length: 8 }, (_, idx) => ({
      service: `svc-${idx}`,
      version: "1.0.0",
      syncedAt: "100",
      name: `ctx-${idx}`,
      description: null,
      published: [],
      aggregates: Array.from({ length: idx === 0 ? 7 : 1 }, (_, aIdx) => ({
        name: `agg_${aIdx}`,
        description: null,
        commands: [],
        events: [{ name: `Evt_${aIdx}`, revision: 1, description: null }],
        queries: [],
        schedules: [],
        ownership: "owner",
      })),
      subscriptions: Array.from({ length: idx === 0 ? 9 : 2 }, (_, pIdx) => ({
        name: `Proc${pIdx}.onEvt`,
        kind: "saga" as const,
        processor: `Proc${pIdx}`,
        fn: "onEvt",
        source: { context: `ctx-${idx}`, aggregates: ["agg_0"], events: ["Evt_0"] },
        derives: [`ctx-${(idx + 1) % 8}.agg_0.Run`, `ctx-${(idx + 2) % 8}.agg_0.Run`],
        calls: [],
        schedules: [],
        rejected: null,
        committed: null,
        job: null,
      })),
    }));
  }

  it("truncates dense L1 link lists and card previews and supports hover, Fit, and drag-to-pan", async () => {
    renderTopology(createLargeTopologyRecords());
    const l1 = await screen.findByTestId("topology-l1-canvas");
    // Inspector caps L1 cross-context links list at 30 with a "Show all (N)" toggle.
    const showAllBtn = screen.getByRole("button", { name: /^Show all \(/ });
    await userEvent.click(showAllBtn);
    await userEvent.click(screen.getByRole("button", { name: "Show less" }));

    // Dense L1 (>6 contexts) uses compact preview caps and expands all aggregates/processors on clicking "+N more".
    const moreAggsBtn = screen.getByRole("button", { name: "+5 more" });
    await userEvent.click(moreAggsBtn);
    expect(screen.getByText("agg_6")).toBeVisible();
    await userEvent.click(screen.getByRole("button", { name: /Show less/ }));
    expect(screen.queryByText("agg_6")).not.toBeInTheDocument();

    const moreProcsBtn = screen.getByRole("button", { name: "+6 more" });
    await userEvent.click(moreProcsBtn);
    expect(screen.getByText("Proc8")).toBeVisible();
    await userEvent.click(screen.getByRole("button", { name: /Show less/ }));
    expect(screen.queryByText("Proc8")).not.toBeInTheDocument();

    // Dense mode (>14 edges) hides edge pills at rest and reveals them on hover.
    const baseEdge = l1.querySelector("svg g.cursor-pointer")!;
    await userEvent.hover(baseEdge);
    await userEvent.unhover(baseEdge);

    // Fit button and drag-to-pan on canvas background.
    await userEvent.click(screen.getByRole("button", { name: /Fit/ }));
    const scroller = l1.closest("section")!;
    scroller.dispatchEvent(new MouseEvent("mousedown", { bubbles: true, button: 0, clientX: 100, clientY: 100 }));
    window.dispatchEvent(new MouseEvent("mousemove", { bubbles: true, clientX: 60, clientY: 60 }));
    window.dispatchEvent(new MouseEvent("mouseup", { bubbles: true }));
    scroller.dispatchEvent(new MouseEvent("click", { bubbles: true }));
  });

  it("supports L2 collapse/expand all, searchable overflow context switcher, and Ctrl/Meta+wheel zoom for large topologies", async () => {
    renderTopology(createLargeTopologyRecords());
    await screen.findByTestId("topology-l1-canvas");

    // Switch to L2 -> ctx-0 (7 aggregates, 9 processors) starts compactly collapsed and supports Expand all / Collapse all.
    await userEvent.click(screen.getByRole("button", { name: "L2 · Context Inside" }));
    const l2Canvas = await screen.findByTestId("topology-l2-canvas");
    const collapseAllButtons = screen.getAllByRole("button", { name: "Collapse all" });
    await userEvent.click(collapseAllButtons[0]);
    const expandAllButtons = screen.getAllByRole("button", { name: "Expand all" });
    await userEvent.click(expandAllButtons[0]);
    const proc0Toggle = l2Canvas.querySelector<HTMLButtonElement>('[data-l2-node="proc:Proc0"] button')!;
    await userEvent.click(proc0Toggle);
    await userEvent.click(proc0Toggle);

    // Overflow context switcher shows inline pills + "+N" overflow dropdown; selecting ctx-5 moves it inline as active.
    const switcher = screen.getByRole("button", { name: "Switch context" });
    await userEvent.click(switcher);
    const filterInput = screen.getByLabelText("Filter contexts...");
    await userEvent.type(filterInput, "ctx-5");
    await userEvent.click(screen.getByRole("button", { name: /ctx-5/ }));
    expect(screen.getByRole("button", { name: "ctx-5" })).toBeVisible();

    // Re-open switcher, test no-matches and Escape dismiss.
    await userEvent.click(screen.getByRole("button", { name: "Switch context" }));
    await userEvent.type(screen.getByLabelText("Filter contexts..."), "does-not-exist");
    expect(screen.getByText("No matches")).toBeVisible();
    await userEvent.keyboard("{Escape}");
    expect(screen.queryByLabelText("Filter contexts...")).not.toBeInTheDocument();

    // Ctrl+wheel zooms in and out, normal wheel without Ctrl does not change zoom.
    const l2Scroller = screen.getByTestId("topology-l2-canvas").closest("section")!;
    await userEvent.click(screen.getByRole("button", { name: "Reset" }));
    expect(screen.getByText("100%")).toBeVisible();
    l2Scroller.dispatchEvent(new WheelEvent("wheel", { bubbles: true, cancelable: true, deltaY: -100 }));
    expect(screen.getByText("100%")).toBeVisible();
    l2Scroller.dispatchEvent(
      new WheelEvent("wheel", { bubbles: true, cancelable: true, ctrlKey: true, deltaY: -100 }),
    );
    expect(await screen.findByText("110%")).toBeVisible();
    l2Scroller.dispatchEvent(
      new WheelEvent("wheel", { bubbles: true, cancelable: true, metaKey: true, deltaY: 100 }),
    );
    expect(await screen.findByText("100%")).toBeVisible();
  });

  it("keeps Search, Layers, and Import Manifest interactive in fullscreen and layers Escape dismissal", async () => {
    renderTopology(createLargeTopologyRecords());
    await screen.findByTestId("topology-l1-canvas");
    await userEvent.click(screen.getByRole("button", { name: "L2 · Context Inside" }));
    await screen.findByTestId("topology-l2-canvas");

    // Fullscreen toggle: Search, Layers, and Import Manifest stay interactive in fullscreen,
    // Escape closes an open dropdown before exiting fullscreen, and Exit fullscreen restores layout.
    await userEvent.click(screen.getByRole("button", { name: "Fullscreen" }));
    expect(screen.getByRole("button", { name: "Exit fullscreen" })).toBeVisible();

    const fsSearch = screen.getByLabelText(
      "Search contexts, aggregates, commands, events, sagas...",
    );
    await userEvent.click(fsSearch);
    await userEvent.type(fsSearch, "ctx-5");
    expect(await screen.findByText(/context · /)).toBeVisible();
    // First Escape closes the search dropdown while remaining in fullscreen.
    await userEvent.keyboard("{Escape}");
    expect(screen.getByRole("button", { name: "Exit fullscreen" })).toBeVisible();

    // Layers filter toggle works in fullscreen without exiting.
    await userEvent.click(screen.getByRole("button", { name: "Layers" }));
    expect(screen.getByLabelText("SAGA")).toBeVisible();
    await userEvent.click(screen.getByRole("button", { name: "Layers" }));
    expect(screen.getByRole("button", { name: "Exit fullscreen" })).toBeVisible();

    // Import Manifest button triggers the hidden file input without exiting fullscreen.
    const fileInput = document.querySelector<HTMLInputElement>('input[type="file"]');
    expect(fileInput).not.toBeNull();
    const clickSpy = vi.spyOn(fileInput!, "click").mockImplementation(() => {});
    await userEvent.click(screen.getByRole("button", { name: "Import Manifest" }));
    expect(clickSpy).toHaveBeenCalledTimes(1);
    expect(screen.getByRole("button", { name: "Exit fullscreen" })).toBeVisible();
    clickSpy.mockRestore();

    // Second Escape (with no dropdown open) exits fullscreen.
    await userEvent.keyboard("{Escape}");
    expect(screen.getByRole("button", { name: "Fullscreen" })).toBeVisible();
    await userEvent.click(screen.getByRole("button", { name: "Fullscreen" }));
    await userEvent.click(screen.getByRole("button", { name: "Exit fullscreen" }));
    expect(screen.getByRole("button", { name: "Fullscreen" })).toBeVisible();
  });

  it("shows failing-reads banner, localized reasons, L1 status badges, and hides them in imported preview", async () => {
    const readsMock = vi.fn(
      async (): Promise<TopologyContextRead[]> => [
        {
          context: "eshop-basket",
          lastReadAt: Date.UTC(2026, 11, 24, 10, 0, 0),
          failure: "unreachable",
        },
      ],
    );
    renderTopology(RECORDS, { readsMock });

    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();
    expect(await screen.findByTestId("topology-failing-reads")).toHaveTextContent(
      "Manifest read failed for: eshop-basket (unreachable)",
    );
    expect(
      screen.getByTestId("topology-card-status-eshop-basket"),
    ).toHaveTextContent("Read failed");
    expect(
      screen.getByTestId("topology-card-status-eshop-ordering"),
    ).toHaveTextContent("Unlisted");

    // Importing a local manifest enters preview mode and hides live freshness banners & badges.
    const fileInput = document.querySelector<HTMLInputElement>(
      'input[type="file"]',
    )!;
    const localManifest = new File(
      [
        JSON.stringify({
          service: { name: "local-svc", version: "1.0.0" },
          contexts: [
            { name: "eshop-basket", aggregates: [], subscriptions: [] },
          ],
        }),
      ],
      "manifest.json",
      { type: "application/json" },
    );
    await userEvent.upload(fileInput, localManifest);
    expect(await screen.findByText("Local preview")).toBeVisible();
    expect(
      screen.queryByTestId("topology-failing-reads"),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByTestId("topology-card-status-eshop-basket"),
    ).not.toBeInTheDocument();
  });

  it("renders the map immediately even while freshness is pending or unavailable, and translates Chinese failures", async () => {
    let rejectReads!: (err: Error) => void;
    const readsMock = vi.fn(
      () =>
        new Promise<TopologyContextRead[]>((_, reject) => {
          rejectReads = reject;
        }),
    );
    const { unmount } = renderTopology(RECORDS, { readsMock });

    // Map renders before reads() resolves or rejects.
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();
    expect(
      screen.queryByTestId("topology-reads-unavailable"),
    ).not.toBeInTheDocument();

    // When reads() fails, the map remains visible and the unavailability banner + badge appear.
    rejectReads(new Error("503"));
    expect(
      await screen.findByTestId("topology-reads-unavailable"),
    ).toHaveTextContent("freshness unavailable");
    expect(
      screen.getByTestId("topology-card-status-eshop-basket"),
    ).toHaveTextContent("Unread");
    expect(screen.getByTestId("topology-l1-canvas")).toBeVisible();
    unmount();

    // Chinese locale translates failure codes cleanly in banner and badge.
    renderTopology(RECORDS, {
      locale: "zh-CN",
      readsMock: vi.fn(
        async (): Promise<TopologyContextRead[]> => [
          { context: "eshop-basket", lastReadAt: null, failure: "not-served" },
          { context: "eshop-ordering", lastReadAt: null, failure: null },
        ],
      ),
    });
    expect(await screen.findByTestId("topology-failing-reads")).toHaveTextContent(
      "以下上下文读取 Manifest 失败：eshop-basket (未声明上下文)",
    );
    expect(
      screen.getByTestId("topology-card-status-eshop-basket"),
    ).toHaveTextContent("读取失败");
    expect(
      screen.getByTestId("topology-card-status-eshop-ordering"),
    ).toHaveTextContent("未读");
  });

  it.each([
    ["en", "1 more not shown"],
    ["zh-CN", "另有 1 项未显示"],
  ] as const)(
    "shows 12 of 13 search matches and ends with a non-focusable count of the rest (%s) (#10660)",
    async (locale, said) => {
      const many: TopologyRecord[] = [
        {
          service: "svc",
          version: null,
          syncedAt: null,
          name: "c",
          description: null,
          published: [],
          subscriptions: [],
          aggregates: [
            {
              name: "agg",
              description: null,
              commands: [],
              queries: [],
              schedules: [],
              ownership: "owner",
              events: Array.from({ length: 13 }, (_, i) => ({
                name: `Evt${i}`,
                revision: 1,
                description: null,
              })),
            },
          ],
        },
      ];
      renderTopology(many, { locale });
      await screen.findByTestId("topology-l1-canvas");
      await userEvent.type(screen.getAllByRole("textbox")[0], "Evt");
      const hits = screen.getAllByRole("button", { name: /^Evt/ });
      expect(hits).toHaveLength(12);
      const more = screen.getByTestId("topology-search-more");
      expect(more).toHaveTextContent(said);
      expect(more.closest("button")).toBeNull();
      hits[11].focus();
      await userEvent.tab();
      expect(more).not.toContainElement(document.activeElement as HTMLElement);
    },
  );

  it("shows no overflow footer when exactly 12 search matches exist (#10660)", async () => {
    const twelve: TopologyRecord[] = [
      {
        service: "svc",
        version: null,
        syncedAt: null,
        name: "c",
        description: null,
        published: [],
        subscriptions: [],
        aggregates: [
          {
            name: "agg",
            description: null,
            commands: [],
            queries: [],
            schedules: [],
            ownership: "owner",
            events: Array.from({ length: 12 }, (_, i) => ({
              name: `Evt${i}`,
              revision: 1,
              description: null,
            })),
          },
        ],
      },
    ];
    renderTopology(twelve);
    await screen.findByTestId("topology-l1-canvas");
    await userEvent.type(screen.getAllByRole("textbox")[0], "Evt");
    expect(screen.getAllByRole("button", { name: /^Evt/ })).toHaveLength(12);
    expect(screen.queryByTestId("topology-search-more")).toBeNull();
  });

  it.each([
    ["en", "Layers", "Layers (1 off)"],
    ["zh-CN", "图层筛选", "图层筛选（已关闭 1 个）"],
  ] as const)(
    "marks the Layers button while a layer is switched off and the bar is closed (%s) (#10660)",
    async (locale, name, marked) => {
      renderTopology(RECORDS, { locale });
      const button = await screen.findByRole("button", { name });
      expect(screen.queryByTestId("topology-layers-off")).toBeNull();
      await userEvent.click(button);
      expect(button).toHaveAttribute("aria-expanded", "true");
      await userEvent.click(screen.getByLabelText("SAGA"));
      await userEvent.click(button);
      expect(screen.getByRole("button", { name: marked })).toBe(button);
      expect(screen.getByTestId("topology-layers-off")).toHaveTextContent("1");
    },
  );

  it.each([
    ["en", "Remove from topology", "Confirm remove", "Removal of eshop-basket: outcome unknown", "Refresh"],
    ["zh-CN", "从拓扑中移除", "确认移除", "移除 eshop-basket：结果未知", "刷新"],
  ] as const)(
    "reports an unknown removal outcome as unknown, keeps the banner across reload, clears selection, and clears on refresh (%s) (#10658)",
    async (locale, removeLabel, confirmLabel, unknownTitle, refreshLabel) => {
      let resolveReload!: (read: TopologyRead) => void;
      let calls = 0;
      const listMock = vi.fn(async (): Promise<TopologyRead> => {
        calls += 1;
        if (calls === 2) {
          return await new Promise<TopologyRead>((resolve) => {
            resolveReload = resolve;
          });
        }
        return { records: RECORDS, cut: false };
      });
      const removeMock = vi.fn(async () => {
        throw new WowProblemError({
          type: "urn:wow:error:wow.command.unknown",
          title: "Command outcome unknown",
          status: 503,
          detail: "Answer cut off.",
          code: "wow.command.unknown",
        });
      });
      renderTopology(RECORDS, { locale, listMock, removeMock });
      expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();
      await userEvent.click(screen.getAllByText("eshop-basket")[0]);
      await userEvent.click(
        await screen.findByRole("button", { name: removeLabel }),
      );
      await userEvent.click(
        screen.getByRole("button", { name: confirmLabel }),
      );

      // Banner stays visible while reload is pending and selection is cleared.
      expect(await screen.findByText(unknownTitle)).toBeVisible();
      expect(
        screen.getByText("Answer cut off. (wow.command.unknown)"),
      ).toBeVisible();
      expect(listMock).toHaveBeenCalledTimes(2);
      expect(
        screen.queryByRole("button", { name: removeLabel }),
      ).not.toBeInTheDocument();

      // Banner remains visible after reload settles.
      resolveReload({ records: [RECORDS[1]], cut: false });
      expect(await screen.findByText(unknownTitle)).toBeVisible();
      expect(screen.queryByText("eshop-basket")).not.toBeInTheDocument();

      // Clicking Refresh clears the action banner and reloads.
      await userEvent.click(screen.getByRole("button", { name: refreshLabel }));
      expect(screen.queryByText(unknownTitle)).not.toBeInTheDocument();
      expect(listMock).toHaveBeenCalledTimes(3);
    },
  );

  it("shows both banners when an unknown removal's follow-up reload also fails (#10658)", async () => {
    let calls = 0;
    const listMock = vi.fn(async (): Promise<TopologyRead> => {
      calls += 1;
      if (calls === 1) return { records: RECORDS, cut: false };
      throw new Error("read timed out");
    });
    const removeMock = vi.fn(async () => {
      throw new WowProblemError({
        type: "urn:wow:error:wow.wait.timeout",
        title: "Gateway Timeout",
        status: 504,
        detail: "Wait timed out.",
        code: "wow.wait.timeout",
      });
    });
    renderTopology(RECORDS, { listMock, removeMock });
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();
    await userEvent.click(screen.getAllByText("eshop-basket")[0]);
    await userEvent.click(
      await screen.findByRole("button", { name: "Remove from topology" }),
    );
    await userEvent.click(
      screen.getByRole("button", { name: "Confirm remove" }),
    );

    expect(
      await screen.findByText("Removal of eshop-basket: outcome unknown"),
    ).toBeVisible();
    expect(
      await screen.findByText("Could not load static topology"),
    ).toBeVisible();
    expect(screen.getByText("Wait timed out. (wow.wait.timeout)")).toBeVisible();
    expect(screen.getByText("read timed out")).toBeVisible();
  });

  it.each([
    [
      "403 refusal",
      new WowProblemError({
        type: "urn:wow:error:wow.auth.forbidden",
        title: "Forbidden",
        status: 403,
        detail: "Needs ops.operator.",
        code: "wow.auth.forbidden",
      }),
      "Needs ops.operator. (wow.auth.forbidden)",
    ],
    [
      "busy 429",
      new WowProblemError({
        type: "urn:wow:error:wow.command.busy",
        title: "Too Many Requests",
        status: 429,
        detail: "Node is busy.",
        code: "wow.command.busy",
        retry: "same-request",
      }),
      "Node is busy. (wow.command.busy)",
    ],
  ])(
    "keeps a definite removal refusal (%s) as failed without reloading (#10658)",
    async (_what, failure, expectedDetail) => {
      const listMock = vi.fn(
        async (): Promise<TopologyRead> => ({ records: RECORDS, cut: false }),
      );
      const removeMock = vi.fn(async () => {
        throw failure;
      });
      renderTopology(RECORDS, { listMock, removeMock });
      expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();
      await userEvent.click(screen.getAllByText("eshop-basket")[0]);
      await userEvent.click(
        await screen.findByRole("button", { name: "Remove from topology" }),
      );
      await userEvent.click(
        screen.getByRole("button", { name: "Confirm remove" }),
      );

      expect(
        await screen.findByText("Could not remove context from topology"),
      ).toBeVisible();
      expect(screen.getByText(expectedDetail)).toBeVisible();
      expect(listMock).toHaveBeenCalledTimes(1);
    },
  );

  it("ignores an unknown removal settling after unmount (#10658)", async () => {
    let rejectRemove!: (err: unknown) => void;
    const listMock = vi.fn(
      async (): Promise<TopologyRead> => ({ records: RECORDS, cut: false }),
    );
    const removeMock = vi.fn(
      () =>
        new Promise<object>((_, reject) => {
          rejectRemove = reject;
        }),
    );
    const { unmount } = renderTopology(RECORDS, { listMock, removeMock });
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();
    await userEvent.click(screen.getAllByText("eshop-basket")[0]);
    await userEvent.click(
      await screen.findByRole("button", { name: "Remove from topology" }),
    );
    await userEvent.click(
      screen.getByRole("button", { name: "Confirm remove" }),
    );
    unmount();
    rejectRemove(
      new WowProblemError({
        type: "urn:wow:error:wow.command.unknown",
        title: "Command outcome unknown",
        status: 503,
        code: "wow.command.unknown",
      }),
    );
    await Promise.resolve();
    expect(listMock).toHaveBeenCalledTimes(1);
  });
});
