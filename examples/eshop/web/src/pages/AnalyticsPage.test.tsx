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

import {
  AggregationDatePart,
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DateDiffUnit,
  FilterOperator,
  PagingMode,
  QueryFieldRoles,
  QueryModels,
  QuerySemanticTypes,
  QueryValueKind,
  QueryValueTypes,
  type FieldDescriptor,
  type QueryModelDescriptor,
} from "@ahoo-wang/wow-client/dsl";
import { QuickTable } from "@ahoo-wang/wow-view-engine/ui/embed";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it } from "vitest";
import {
  analyticsRolePreset,
  createEshopAnalyticsApp,
} from "@/analytics/eshopAnalytics";
import { shopClients } from "@/shop/clients";
import { SameRequests } from "@/shop/sameRequest";
import {
  ALICE,
  ERIN,
  fakeServices,
  loseAnswers,
  renderShop,
  result,
} from "@/test/fakeShop";

const SALES_ENTRY = {
  name: "eshop-ordering.sales",
  context: "eshop-ordering",
  dataset: "sales",
  title: "Sales Overview",
  path: "/wow/dataset/eshop-ordering/sales/query",
  version: "sha256:eshop-sales-1",
};

function field(
  path: string,
  overrides: Partial<FieldDescriptor> = {},
): FieldDescriptor {
  return {
    path,
    types: [QueryValueTypes.STRING],
    kind: QueryValueKind.SCALAR,
    nullable: false,
    project: true,
    filter: { operators: Object.values(FilterOperator) },
    sort: { paged: true, cursor: true },
    aggregate: {
      groups: Object.values(AggregationGroupType),
      missingKey: true,
      functions: Object.values(AggregationFunction),
      distinctCount: true,
      percentile: false,
      any: true,
      firstLast: true,
      expressionInput: true,
      inMetricFilter: true,
    },
    aliases: [],
    ...overrides,
  };
}

const SALES_DESCRIPTOR: QueryModelDescriptor = {
  model: QueryModels.DATASET,
  version: "sha256:eshop-sales-1",
  timeZone: "UTC",
  record: {
    identity: "order_id",
    paging: [PagingMode.LIST, PagingMode.PAGED, PagingMode.CURSOR],
    rootOperators: [],
  },
  limits: {
    maxListSize: 1000,
    defaultListSize: 20,
    maxPageSize: 100,
    maxPageWindow: 10_000,
    maxFilterNodes: 256,
    maxFilterValues: 1000,
    maxSortFields: 8,
    aggregation: {
      maxGroups: 8,
      maxMetrics: 16,
      maxElements: 4,
      maxLimit: 1000,
      maxExpressionDepth: 8,
      maxExpressionNodes: 64,
    },
  },
  analysis: {
    metrics: Object.values(AggregationMetricType),
    expressions: true,
    having: { metrics: Object.values(AggregationMetricType) },
    sort: { groups: true, metrics: true },
    dense: true,
    approximate: [],
    dateUnits: Object.values(AggregationDateUnit),
    dateParts: Object.values(AggregationDatePart),
    dateDiffUnits: Object.values(DateDiffUnit),
  },
  fields: [
    field("order_id", {
      title: "Order ID",
      role: QueryFieldRoles.IDENTITY,
      semantic: {
        type: QuerySemanticTypes.REFERENCE,
        contextName: "eshop-ordering",
        aggregateName: "order",
      },
    }),
    field("status", { title: "Status" }),
    field("channel", { title: "Channel" }),
    field("amount", {
      title: "Amount",
      types: [QueryValueTypes.DECIMAL],
      exactNumber: true,
      semantic: {
        type: QuerySemanticTypes.MONEY,
        scale: 2,
        currency: "USD",
      },
    }),
    field("order_time", {
      title: "Order Time",
      role: QueryFieldRoles.EVENT_TIME,
      types: [QueryValueTypes.INTEGER],
      semantic: { type: QuerySemanticTypes.TEMPORAL_EPOCH },
      aggregate: {
        groups: [AggregationGroupType.DATE_HISTOGRAM],
        missingKey: false,
        functions: [AggregationFunction.MIN, AggregationFunction.MAX],
        distinctCount: false,
        percentile: false,
        any: false,
        firstLast: false,
        expressionInput: false,
        inMetricFilter: true,
      },
    }),
  ],
  elements: [],
  dynamic: [],
  constraints: [],
  metrics: [
    {
      name: "gmv",
      title: "GMV",
      metric: {
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.SUM,
        expression: {
          type: AggregationExpressionType.FIELD,
          field: "amount",
        },
        alias: "gmv",
      },
    },
  ],
  access: {
    scoped: true,
    maskedColumns: [],
  },
};

function salesServices(
  capabilities: "missing" | "remote" = "missing",
) {
  return fakeServices([
    [
      "GET",
      /^\/view-store\/capabilities$/,
      () =>
        capabilities === "remote"
          ? {
              json: {
                available: true,
                audiences: {
                  personal: {
                    create: true,
                    save: true,
                    rename: true,
                    delete: true,
                  },
                  shared: {
                    create: true,
                    save: true,
                    rename: true,
                    delete: true,
                  },
                  system: { edit: false },
                },
                changeAudience: true,
                preferences: { reorder: true, setDefault: true },
                datasetWording: { edit: false },
                limits: { maxPageSize: 100, maxViewConfigBytes: 262_144 },
              },
            }
          : { status: 404, json: { title: "Not Found", status: 404 } },
    ],
    [
      "POST",
      /^\/view-store\/view\/snapshot\/query$/,
      () => ({ json: { list: [], nextCursor: null } }),
    ],
    [
      "GET",
      /^\/view-store\/view-preferences\//,
      () => ({ status: 404, json: { title: "Not Found", status: 404 } }),
    ],
    [
      "GET",
      /^\/wow\/dataset$/,
      () => ({ json: { datasets: [SALES_ENTRY] } }),
    ],
    [
      "GET",
      /^\/wow\/dataset\/eshop-ordering\/sales\/query$/,
      () => ({ json: SALES_DESCRIPTOR }),
    ],
    [
      "POST",
      /^\/wow\/dataset\/eshop-ordering\/sales\/query$/,
      (req) => {
        const kind = (req.body as { kind?: string } | undefined)?.kind;
        if (kind === "aggregate") {
          return { json: { rows: [{ order_time: 1704067200000, gmv: 240.5 }] } };
        }
        return {
          json: {
            total: 1,
            nextCursor: null,
            list: [
              {
                order_id: "ord-101",
                status: "PAID",
                channel: "WEB",
                amount: "240.50",
                order_time: 1704067200000,
              },
            ],
          },
        };
      },
    ],
    [
      "POST",
      /^\/eshop-ordering\/order\/ord-101\/ship-order$/,
      () => ({
        json: result({
          context: "eshop-ordering",
          aggregate: "order",
          id: "ord-101",
        }),
      }),
    ],
    [
      "GET",
      /^\/eshop-basket\/basket\/state$/,
      () => ({ status: 404, json: { title: "Not Found", status: 404 } }),
    ],
  ]);
}

afterEach(() => {
  localStorage.clear();
  document.documentElement.removeAttribute("data-fve-preset");
  document.documentElement.style.removeProperty("--background");
  document.documentElement.style.removeProperty("--primary");
});

describe("eShop analytics view-engine integration", () => {
  it("maps employee to analyst and buyer to viewer role presets", () => {
    expect(analyticsRolePreset(ERIN)).toBe("analyst");
    expect(analyticsRolePreset(ALICE)).toBe("viewer");
  });

  it("probes /view-store/capabilities, falls back to localViewStore on 404, and renders DatasetWorkbench", async () => {
    const services = salesServices("missing");
    renderShop("/analytics", ERIN, services.transport);

    expect(screen.getByRole("link", { name: "Analytics" })).toBeInTheDocument();
    expect(document.title).toBe("Analytics · Wow eShop");

    expect(await screen.findByText("WEB")).toBeInTheDocument();
    expect(screen.getByTestId("analytics-store-tier")).toHaveAttribute(
      "data-store-tier",
      "local",
    );
    expect(screen.getByTestId("analytics-page")).toHaveAttribute(
      "data-role-preset",
      "analyst",
    );
    expect(
      services.received.some(
        (req) =>
          req.method === "GET" &&
          req.path === "/view-store/capabilities" &&
          req.headers["wow-user"] === "erin" &&
          req.headers["wow-roles"] === "employee",
      ),
    ).toBe(true);
  });

  it("upgrades to remote view store tier when /view-store/capabilities reports available", async () => {
    const services = salesServices("remote");
    const clients = shopClients(ERIN, services.transport);
    const app = createEshopAnalyticsApp(ERIN, clients);

    const ready = await app.ready();
    expect(ready.storeTier).toBe("remote");
    expect(ready.capabilities?.available).toBe(true);
    expect(ready.datasets).toHaveLength(1);
    expect(ready.datasets[0]?.id).toBe("eshop-ordering.sales");
    const salesBinding = app.bindings.find(
      (b) => b.definitionId === "eshop-ordering.sales",
    );
    expect(salesBinding).toBeDefined();
    expect(salesBinding?.route?.(null)).toBe(
      "/analytics?dataset=eshop-ordering.sales",
    );
    expect(salesBinding?.route?.("v-1")).toBe(
      "/analytics?dataset=eshop-ordering.sales&view=v-1",
    );
    app.dispose();

    renderShop("/analytics", ERIN, services.transport);
    expect(await screen.findByText("WEB")).toBeInTheDocument();
    expect(screen.getByTestId("analytics-store-tier")).toHaveAttribute(
      "data-store-tier",
      "remote",
    );
  });

  it("renders buyer sessions with viewer rolePreset and bridges host shadcn tokens with tokenSource=auto", async () => {
    document.documentElement.style.setProperty("--background", "oklch(1 0 0)");
    document.documentElement.style.setProperty("--primary", "oklch(0.205 0 0)");

    const services = salesServices("missing");
    renderShop("/analytics", ALICE, services.transport);

    expect(await screen.findByText("WEB")).toBeInTheDocument();
    expect(screen.getByTestId("analytics-page")).toHaveAttribute(
      "data-role-preset",
      "viewer",
    );
    expect(document.documentElement.getAttribute("data-fve-preset")).toBeNull();
  });

  it("wires bindEntity link chips and the role-gated shipOrder action", async () => {
    const services = salesServices("missing");
    const employeeClients = shopClients(ERIN, services.transport);
    const employeeApp = createEshopAnalyticsApp(ERIN, employeeClients);
    const buyerClients = shopClients(ALICE, services.transport);
    const buyerApp = createEshopAnalyticsApp(ALICE, buyerClients);

    const orderEntity = employeeApp.entities.find(
      (entity) => entity.entityKey === "eshop-ordering.order",
    );
    const productEntity = employeeApp.entities.find(
      (entity) => entity.entityKey === "eshop-catalog.product",
    );
    const orderChip = render(<>{orderEntity?.renderChip?.("ord-101", {})}</>);
    expect(orderChip.getByRole("link", { name: "ord-101" })).toHaveAttribute(
      "href",
      "/orders/ord-101",
    );
    orderChip.unmount();
    const productChip = render(
      <>{productEntity?.renderChip?.("mug-1", { label: "Mug" })}</>,
    );
    expect(productChip.getByRole("link", { name: "Mug" })).toHaveAttribute(
      "href",
      "/admin?product=mug-1",
    );
    productChip.unmount();

    const shipForEmployee = employeeApp.bindings
      .find((binding) => binding.definitionId === "eshop-ordering.sales")
      ?.actions?.find((action) => action.id === "shipOrder");
    const shipForBuyer = buyerApp.bindings
      .find((binding) => binding.definitionId === "eshop-ordering.sales")
      ?.actions?.find((action) => action.id === "shipOrder");

    const paidRow = { key: "ord-101", data: { status: "PAID" } };
    const shippedRow = { key: "ord-101", data: { status: "SHIPPED" } };
    const ctx = { now: new Date() };

    expect(shipForEmployee?.hidden?.(paidRow, ctx)).toBe(false);
    expect(shipForBuyer?.hidden?.(paidRow, ctx)).toBe(true);
    expect(shipForEmployee?.available?.(paidRow, ctx)).toBe(true);
    expect(shipForEmployee?.available?.(shippedRow, ctx)).toBe(
      "Only paid orders can be shipped.",
    );

    await shipForEmployee?.run(paidRow, {}, { signal: new AbortController().signal });
    await waitFor(() =>
      expect(
        services.received.some(
          (req) =>
            req.method === "POST" &&
            req.path === "/eshop-ordering/order/ord-101/ship-order",
        ),
      ).toBe(true),
    );

    employeeApp.dispose();
    buyerApp.dispose();
  });

  it("ships an order as the same request until it is answered, also after the workbench was made again", async () => {
    const { transport, sent } = loseAnswers(
      salesServices("missing").transport,
      /ship-order$/,
      ["gateway", "network"],
    );
    const clients = shopClients(ERIN, transport);
    const requests = new SameRequests();
    const ship = async () => {
      const app = createEshopAnalyticsApp(ERIN, clients, requests);
      const action = app.bindings
        .find((binding) => binding.definitionId === "eshop-ordering.sales")
        ?.actions?.find(({ id }) => id === "shipOrder");
      const row = { key: "ord-101", data: { status: "PAID" } };
      try {
        await action?.run(row, {}, { signal: new AbortController().signal });
      } finally {
        app.dispose();
      }
    };
    await expect(ship()).rejects.toThrow();
    await expect(ship()).rejects.toThrow();
    await ship();
    await ship();
    const ids = sent.map((request) => request.id);
    expect(ids).toHaveLength(4);
    expect(ids[0]).toBeTruthy();
    expect(new Set(ids.slice(0, 3)).size).toBe(1);
    expect(ids[3]).not.toBe(ids[0]);
  });

  it("refreshes datasets on demand and keeps selected view in URL search params", async () => {
    const services = salesServices("missing");
    const { router } = renderShop("/analytics", ERIN, services.transport);

    expect(await screen.findByText("WEB")).toBeInTheDocument();
    const initialDirectoryCalls = services.received.filter(
      (req) => req.method === "GET" && req.path === "/wow/dataset",
    ).length;

    const refreshButton = screen.getByRole("button", {
      name: "Read the datasets again",
    });
    await userEvent.click(refreshButton);
    await waitFor(() =>
      expect(
        services.received.filter(
          (req) => req.method === "GET" && req.path === "/wow/dataset",
        ).length,
      ).toBeGreaterThan(initialDirectoryCalls),
    );

    const analysisTab = screen.queryByRole("tab", { name: /analysis/i });
    if (analysisTab) {
      await userEvent.click(analysisTab);
      await waitFor(() =>
        expect(router.state.location.search).toContain("view="),
      );
    }
  });

  it("supports L1 zero-boilerplate QuickTable directly on the shared shop fetcher", async () => {
    const services = salesServices("missing");
    const clients = shopClients(ALICE, services.transport);

    render(
      <QuickTable
        fetcher={clients.fetcher}
        dataset="eshop-ordering.sales"
        withExport
      />,
    );

    expect(await screen.findByText("WEB")).toBeInTheDocument();
  });

  it("shows on the page after first load when ready() misses a dataset descriptor (#10476)", async () => {
    const services = fakeServices([
      [
        "GET",
        /^\/view-store\/capabilities$/,
        () => ({ status: 404, json: { title: "Not Found", status: 404 } }),
      ],
      [
        "GET",
        /^\/wow\/dataset$/,
        () => ({ json: { datasets: [SALES_ENTRY] } }),
      ],
      [
        "GET",
        /^\/wow\/dataset\/eshop-ordering\/sales\/query$/,
        () => ({ status: 500, json: { title: "Internal Server Error" } }),
      ],
    ]);

    renderShop("/analytics", ERIN, services.transport);

    const alert = await screen.findByRole("alert");
    expect(alert.textContent).toContain("Sales");
    expect(screen.getByText("No dataset yet")).toBeInTheDocument();
  });
});
