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
  QueryValueKind,
  QueryValueTypes,
  type FieldDescriptor,
  type QueryModelDescriptor,
} from "@ahoo-wang/wow-client/dsl";
import { DevelopmentCallerHeaders } from "@ahoo-wang/wow-client";
import { accessToken } from "@ahoo-wang/wow-console-kit/testing";
import {
  act,
  cleanup,
  render,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { createMemoryRouter, RouterProvider } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import { InsightsProvider } from "@/app/InsightsContext.tsx";
import { I18nProvider } from "@/i18n.tsx";
import type { Locale } from "@/i18nContext.ts";
import { insightsRoutes } from "@/router.tsx";
import { createInsightsServices } from "@/services/insights.ts";

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json" },
  });
}

function field(
  path: string,
  overrides: Partial<FieldDescriptor> = {},
): FieldDescriptor {
  return {
    path,
    types: [QueryValueTypes.STRING],
    kind: QueryValueKind.SCALAR,
    nullable: true,
    project: true,
    filter: { operators: Object.values(FilterOperator) },
    sort: { paged: true, cursor: true },
    aggregate: {
      groups: Object.values(AggregationGroupType),
      missingKey: true,
      functions: Object.values(AggregationFunction),
      distinctCount: true,
      percentile: false,
      any: false,
      firstLast: false,
      expressionInput: true,
      inMetricFilter: true,
    },
    aliases: [],
    ...overrides,
  };
}

function baseDatasetDescriptor(
  version: string,
  identity: string,
  fields: FieldDescriptor[],
  overrides: Partial<QueryModelDescriptor> = {},
): QueryModelDescriptor {
  return {
    model: QueryModels.DATASET,
    version,
    timeZone: "UTC",
    record: {
      identity,
      paging: [PagingMode.LIST, PagingMode.PAGED],
      rootOperators: [],
    },
    limits: {
      maxListSize: 500,
      defaultListSize: 20,
      maxPageSize: 100,
      maxPageWindow: 10_000,
      maxFilterNodes: 128,
      maxFilterValues: 200,
      maxSortFields: 4,
      aggregation: {
        maxGroups: 4,
        maxMetrics: 8,
        maxElements: 2,
        maxLimit: 500,
        maxExpressionDepth: 4,
        maxExpressionNodes: 32,
      },
    },
    analysis: {
      metrics: Object.values(AggregationMetricType),
      expressions: true,
      having: { metrics: Object.values(AggregationMetricType) },
      sort: { groups: true, metrics: true },
      dense: false,
      approximate: [],
      dateUnits: Object.values(AggregationDateUnit),
      dateParts: Object.values(AggregationDatePart),
      dateDiffUnits: Object.values(DateDiffUnit),
    },
    fields,
    elements: [],
    dynamic: [],
    constraints: [],
    ...overrides,
  };
}

function makeOrderDescriptor(): QueryModelDescriptor {
  return baseDatasetDescriptor(
    "sha256:orders-v1",
    "orderId",
    [
      field("orderId", {
        title: "订单编号",
        role: QueryFieldRoles.IDENTITY,
      }),
      field("totalAmount", {
        title: "成交额",
        types: [QueryValueTypes.DECIMAL],
      }),
      field("customerPhone", {
        title: "客户手机号",
      }),
    ],
    {
      metrics: [
        {
          name: "gmv",
          title: "总成交额",
          description: "已支付订单成交金额合计",
          metric: {
            type: AggregationMetricType.NUMERIC,
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: "totalAmount",
            },
            alias: "gmv",
          },
        },
      ],
      access: {
        scoped: true,
        maskedColumns: ["customerPhone"],
      },
    },
  );
}

function makeInventoryDescriptor(): QueryModelDescriptor {
  return baseDatasetDescriptor("sha256:inv-v1", "sku", [
    field("sku", {
      title: "商品编码",
      role: QueryFieldRoles.IDENTITY,
    }),
  ]);
}

function createMockFetcher(
  options: {
    viewStoreAvailable?: boolean;
    /** How the dataset directory answers, while it is not itself. */
    directory?: () => Response | null | Promise<Response | null>;
    /** How the view store's capabilities answer, while they are not themselves. */
    capabilities?: () => Response | null;
    /** How a dataset descriptor request answers, while it is not itself. */
    descriptor?: (url: string) => Response | null;
  } = {},
) {
  const {
    viewStoreAvailable = false,
    directory,
    capabilities,
    descriptor,
  } = options;
  return new Fetcher({
    baseURL: "http://insights.test",
    fetch: async (input, init) => {
      const headers = new Headers(init?.headers);
      if (
        !headers.get("authorization")?.startsWith("Bearer ") &&
        !headers.get(DevelopmentCallerHeaders.USER)
      ) {
        return new Response(null, { status: 401 });
      }
      const url = String(input);
      const method = (init?.method ?? "GET").toUpperCase();
      if (url.endsWith("/view-store/capabilities")) {
        const instead = capabilities?.();
        if (instead) return instead;
        if (!viewStoreAvailable) return new Response(null, { status: 501 });
        return jsonResponse({
          available: true,
          audiences: {
            personal: { create: true, save: true, rename: true, delete: true },
            shared: { create: true, save: true, rename: true, delete: true },
            system: { edit: false },
          },
          changeAudience: true,
          preferences: { reorder: true, setDefault: true },
          datasetWording: { edit: false },
          limits: { maxPageSize: 200, maxViewConfigBytes: 65536 },
        });
      }
      if (url.endsWith("/wow/dataset")) {
        const instead = await directory?.();
        if (instead) return instead;
        return jsonResponse({
          datasets: [
            {
              name: "orders.sales_summary",
              context: "orders",
              dataset: "sales_summary",
              title: "订单销售宽表",
              description:
                "汇总各渠道成交订单与客单指标，支持按门店和日期下钻。",
              path: "/api/datasets/orders/sales_summary/query",
              version: "sha256:orders-v1",
              tags: ["交易", "经营"],
            },
            {
              name: "inventory.stock_health",
              context: "inventory",
              dataset: "stock_health",
              title: "库存健康视图",
              description: "监控各仓库可售库存、周转与预警商品。",
              path: "/api/datasets/inventory/stock_health/query",
              version: "sha256:inv-v1",
              tags: ["供应链"],
            },
          ],
        });
      }
      if (method === "GET" && url.includes("/api/datasets/")) {
        const instead = descriptor?.(url);
        if (instead) return instead;
      }
      if (
        method === "GET" &&
        url.includes("/api/datasets/orders/sales_summary/query")
      ) {
        return jsonResponse(makeOrderDescriptor());
      }
      if (
        method === "GET" &&
        url.includes("/api/datasets/inventory/stock_health/query")
      ) {
        return jsonResponse(makeInventoryDescriptor());
      }
      if (method === "POST" && url.includes("/api/datasets/")) {
        return jsonResponse({ total: 0, list: [] });
      }
      if (url.includes("/view-store/") && url.includes("dataset_wording")) {
        return jsonResponse({ list: [], nextCursor: null });
      }
      return jsonResponse([]);
    },
  });
}

function renderPortal(
  options: {
    initialPath?: string;
    locale?: Locale;
    viewStoreAvailable?: boolean;
    directory?: () => Response | null | Promise<Response | null>;
    capabilities?: () => Response | null;
    descriptor?: (url: string) => Response | null;
  } = {},
) {
  const {
    initialPath = "/plaza",
    locale = "zh-CN",
    viewStoreAvailable = false,
    directory,
    capabilities,
    descriptor,
  } = options;
  const fetcher = createMockFetcher({
    viewStoreAvailable,
    directory,
    capabilities,
    descriptor,
  });
  const services = createInsightsServices({
    fetcher,
    config: { viewStore: { enabled: true, basePath: "/view-store" } },
  });
  services.callers.signIn(accessToken({ sub: "analyst", tenantId: "t1" }));
  const router = createMemoryRouter(insightsRoutes, {
    initialEntries: [initialPath],
  });

  const view = render(
    <I18nProvider initialLocale={locale}>
      <InsightsProvider services={services}>
        <RouterProvider router={router} />
      </InsightsProvider>
    </I18nProvider>,
  );

  return { ...view, services, router };
}

afterEach(() => {
  cleanup();
  window.localStorage.clear();
  document.documentElement.lang = "zh-CN";
  document.documentElement.classList.remove("dark");
  vi.restoreAllMocks();
});

describe("Wow Insights Portal", () => {
  it("discovers datasets in Data Plaza with search, topic filter, favorites, field guide, and zero jargon", async () => {
    const user = userEvent.setup();
    const { services } = renderPortal({
      initialPath: "/plaza",
      locale: "zh-CN",
    });

    try {
      await waitFor(() => {
        expect(screen.getByText("订单销售宽表")).toBeTruthy();
        expect(screen.getByText("库存健康视图")).toBeTruthy();
      });

      // Recommended KPI metrics and privacy/access badges from live descriptor
      expect(screen.getByText("总成交额")).toBeTruthy();
      expect(screen.getByText("权限范围内")).toBeTruthy();
      expect(screen.getByText("部分字段已脱敏")).toBeTruthy();

      // Zero developer jargon on visible page
      const visibleText = document.body.textContent ?? "";
      for (const jargon of [
        "Manifest",
        "ClickHouse",
        "AggregateRef",
        "ViewStore",
        "ETag",
      ]) {
        expect(visibleText).not.toContain(jargon);
      }

      // Filter by topic tag
      await user.click(screen.getByRole("button", { name: "供应链 (1)" }));
      expect(screen.getByText("库存健康视图")).toBeTruthy();
      expect(screen.queryByText("订单销售宽表")).toBeNull();

      // Reset to all topics
      await user.click(screen.getByRole("button", { name: "全部" }));
      expect(screen.getByText("订单销售宽表")).toBeTruthy();

      // Favorite toggle + favorites-only filter
      await user.click(
        screen.getByRole("button", { name: "收藏 订单销售宽表" }),
      );
      await user.click(screen.getByRole("button", { name: /仅看收藏/ }));
      expect(screen.getByText("订单销售宽表")).toBeTruthy();
      expect(screen.queryByText("库存健康视图")).toBeNull();

      // Open Field Guide dialog ("查看口径说明")
      await user.click(screen.getByRole("button", { name: /查看口径说明/ }));
      expect(screen.getByRole("dialog")).toBeTruthy();
      expect(screen.getByText("客户手机号")).toBeTruthy();
      expect(screen.getAllByText("部分字段已脱敏").length).toBeGreaterThan(0);

      // Close dialog and toggle language to English
      await user.keyboard("{Escape}");
      expect(document.documentElement.lang).toBe("zh-CN");
      await user.click(
        screen.getByRole("button", { name: "Switch to English" }),
      );
      expect(document.documentElement.lang).toBe("en");
      expect(screen.getByRole("heading", { name: "Data Plaza" })).toBeTruthy();
      expect(screen.getByText("Analysis Explorer")).toBeTruthy();
      expect(screen.getByText("Dashboard Space")).toBeTruthy();
      expect(screen.getByText("Embed Center")).toBeTruthy();
    } finally {
      services.dispose();
    }
  });

  it("reads again when the first read failed and the reader asks for another", async () => {
    const user = userEvent.setup();
    let down = true;
    const { services } = renderPortal({
      initialPath: "/plaza",
      locale: "en",
      directory: () =>
        down ? jsonResponse({ title: "Bad Gateway" }, 502) : null,
    });

    try {
      expect(document.documentElement.lang).toBe("en");
      expect((await screen.findByRole("alert")).textContent).toContain(
        "could not be read",
      );
      expect(screen.queryByText("订单销售宽表")).toBeNull();

      down = false;
      await user.click(
        screen.getByRole("button", { name: "Read the datasets again" }),
      );
      await waitFor(() => {
        expect(screen.getByText("订单销售宽表")).toBeTruthy();
      });
      expect(screen.queryByRole("alert")).toBeNull();
    } finally {
      services.dispose();
    }
  });

  it("names a service that gave no listing, on each page over the datasets", async () => {
    const user = userEvent.setup();
    let down = true;
    const { services } = renderPortal({
      initialPath: "/plaza",
      locale: "en",
      directory: () =>
        down
          ? jsonResponse({
              datasets: [
                {
                  name: "orders.sales_summary",
                  context: "orders",
                  dataset: "sales_summary",
                  title: "订单销售宽表",
                  path: "/api/datasets/orders/sales_summary/query",
                },
              ],
              missing: ["warehouse"],
            })
          : null,
    });

    try {
      const said = "Datasets may be missing here: warehouse gave no listing.";
      expect((await screen.findByRole("alert")).textContent).toBe(said);
      expect(screen.getByText("订单销售宽表")).toBeTruthy();
      for (const page of ["Embed Center", "Dashboard Space"]) {
        await user.click(screen.getByRole("link", { name: page }));
        await screen.findByRole("heading", { name: page });
        expect(await screen.findByText(said)).toBeTruthy();
      }
      await user.click(screen.getByRole("link", { name: "Data Plaza" }));

      down = false;
      await user.click(
        await screen.findByRole("button", { name: "Read the datasets again" }),
      );
      await waitFor(() => {
        expect(screen.getByText("库存健康视图")).toBeTruthy();
      });
      expect(screen.queryByRole("alert")).toBeNull();
    } finally {
      services.dispose();
    }
  });

  it("names a dataset whose descriptor answers 500 on first load, on Plaza and Embed/Dashboard pages (#10476)", async () => {
    const user = userEvent.setup();
    const { services } = renderPortal({
      initialPath: "/plaza",
      locale: "en",
      descriptor: (url) =>
        url.includes("/inventory/stock_health/query")
          ? jsonResponse({ title: "Internal Server Error" }, 500)
          : null,
    });

    try {
      const alert = await screen.findByRole("alert");
      expect(alert.textContent).toContain("库存健康视图");
      expect(screen.getByText("订单销售宽表")).toBeTruthy();

      for (const page of ["Embed Center", "Dashboard Space"]) {
        await user.click(screen.getByRole("link", { name: page }));
        await screen.findByRole("heading", { name: page });
        expect(
          await screen.findByText(/Some datasets could not be read: 库存健康视图/),
        ).toBeTruthy();
      }
    } finally {
      services.dispose();
    }
  });

  it("says that a read failed after the first, over the datasets it had", async () => {
    const user = userEvent.setup();
    let reads = 0;
    const { services } = renderPortal({
      initialPath: "/plaza",
      locale: "en",
      directory: () =>
        ++reads === 1 ? null : jsonResponse({ title: "Bad Gateway" }, 502),
    });

    try {
      expect(await screen.findByText("订单销售宽表")).toBeTruthy();
      expect(reads).toBe(1);
      await user.click(
        screen.getByRole("button", { name: "Read the datasets again" }),
      );
      const said = (await screen.findByRole("alert")).textContent;
      expect(said).toContain("could not be read: ");
      expect(said).not.toContain("{reason}");
      expect(screen.getByText("订单销售宽表")).toBeTruthy();
    } finally {
      services.dispose();
    }
  });

  it("says in the Embed Center that the datasets are read, that the read failed and why, and reads again", async () => {
    const user = userEvent.setup();
    const noDatasets =
      "Connect at least one dataset to generate embed snippets.";
    let answer: (response: Response | null) => void = () => {};
    const { services } = renderPortal({
      initialPath: "/embed",
      locale: "en",
      directory: () =>
        new Promise<Response | null>((resolve) => {
          answer = resolve;
        }),
    });

    try {
      expect((await screen.findByRole("status")).textContent).toBe(
        "Reading the datasets…",
      );
      expect(screen.queryByText(noDatasets)).toBeNull();

      await act(async () => answer(jsonResponse({ title: "Bad Gateway" }, 502)));
      const alert = await screen.findByRole("alert");
      expect(alert.textContent).toContain("The datasets could not be read");
      expect(alert.textContent).toMatch(/Bad Gateway|502/);
      expect(screen.queryByText(noDatasets)).toBeNull();
      expect(screen.queryByRole("status")).toBeNull();

      await user.click(within(alert).getByRole("button", { name: "Try again" }));
      expect(await screen.findByRole("status")).toBeTruthy();
      await act(async () => answer(null));
      expect(await screen.findByLabelText("Dataset")).toBeTruthy();
      expect(
        screen.queryByText(/The datasets could not be read/),
      ).toBeNull();
    } finally {
      services.dispose();
    }
  });

  it("keeps the Embed Center's datasets under what failed when a later read does", async () => {
    const user = userEvent.setup();
    let down = false;
    const { services } = renderPortal({
      initialPath: "/plaza",
      locale: "en",
      directory: () =>
        down ? jsonResponse({ title: "Bad Gateway" }, 502) : null,
    });

    try {
      expect(await screen.findByText("订单销售宽表")).toBeTruthy();
      down = true;
      await user.click(
        screen.getByRole("button", { name: "Read the datasets again" }),
      );
      await screen.findByRole("alert");
      await user.click(screen.getByRole("link", { name: "Embed Center" }));

      const said = await screen.findByText(/The datasets could not be read/);
      const picker = screen.getByLabelText("Dataset");
      expect(within(picker).getByText("订单销售宽表")).toBeTruthy();
      expect(
        said.compareDocumentPosition(picker) & Node.DOCUMENT_POSITION_FOLLOWING,
      ).toBeTruthy();

      down = false;
      const alert = said.closest<HTMLElement>('[role="alert"]')!;
      await user.click(within(alert).getByRole("button", { name: "Try again" }));
      await waitFor(() =>
        expect(
          screen.queryByText(/The datasets could not be read/),
        ).toBeNull(),
      );
      expect(screen.getByLabelText("Dataset")).toBeTruthy();
    } finally {
      services.dispose();
    }
  });

  it("navigates across Analysis Explorer, Dashboard Space (local fallback), and Embed Center", async () => {
    const user = userEvent.setup();
    const writeText = vi.fn(async () => undefined);
    Object.defineProperty(navigator, "clipboard", {
      configurable: true,
      value: { writeText },
    });

    const { services } = renderPortal({
      initialPath: "/dashboards",
      locale: "en",
      viewStoreAvailable: false,
    });

    try {
      await waitFor(() => {
        expect(screen.getByText("Saved in This Browser")).toBeTruthy();
      });
      expect(
        screen.getByText(
          "Team view service is not connected; dashboards are stored locally in your browser.",
        ),
      ).toBeTruthy();
      expect(document.body.textContent).not.toMatch(/can be exported|导出分享/);

      // Navigate to Embed Center and verify generated snippet + copy
      await user.click(screen.getByRole("link", { name: "Embed Center" }));
      await waitFor(() => {
        expect(document.querySelector("pre code")?.textContent).toContain(
          "<QuickAnalysis",
        );
      });

      await user.click(screen.getByRole("button", { name: /Quick Table/ }));
      expect(document.querySelector("pre code")?.textContent).toContain(
        "<QuickTable",
      );

      await user.click(screen.getByRole("button", { name: "Copy Code" }));
      expect(writeText).toHaveBeenCalledOnce();
      expect(screen.getByText("Copied")).toBeTruthy();

      // Navigate to Analysis Explorer
      await user.click(screen.getByRole("link", { name: "Analysis Explorer" }));
      await waitFor(() => {
        expect(
          screen.getByRole("heading", { name: "Analysis Explorer" }),
        ).toBeTruthy();
      });
    } finally {
      services.dispose();
    }
  });

  it("lists the datasets anew for the embed previews once the reader asked for another read", async () => {
    const user = userEvent.setup();
    let reads = 0;
    const { services } = renderPortal({
      initialPath: "/embed",
      locale: "en",
      directory: () => {
        reads += 1;
        return null;
      },
    });

    try {
      // The portal's own listing, then the one the previews share.
      await waitFor(() => expect(reads).toBe(2));
      await user.click(screen.getByRole("button", { name: /Quick Table/ }));
      await user.click(screen.getByRole("link", { name: "Data Plaza" }));
      await screen.findByText("订单销售宽表");
      expect(reads).toBe(2);

      await user.click(
        screen.getByRole("button", { name: "Read the datasets again" }),
      );
      await waitFor(() => expect(reads).toBe(3));
      await user.click(screen.getByRole("link", { name: "Embed Center" }));
      await waitFor(() => expect(reads).toBe(4));
    } finally {
      services.dispose();
    }
  });

  it("says nothing of where boards are kept while the view store has not said", async () => {
    let asked = 0;
    const { services } = renderPortal({
      initialPath: "/dashboards",
      locale: "en",
      capabilities: () => {
        asked += 1;
        return jsonResponse({ title: "Service Unavailable" }, 503);
      },
    });

    try {
      await waitFor(() => expect(asked).toBeGreaterThan(0));
      await screen.findByRole("heading", { name: "Dashboard Space" });
      expect(screen.queryByText("Saved in This Browser")).toBeNull();
      expect(screen.queryByText("Team Sharing Active")).toBeNull();
    } finally {
      services.dispose();
    }
  });

  it("shows Team Sharing Active badge in Dashboard Space when remote view-store is available", async () => {
    const { services } = renderPortal({
      initialPath: "/dashboards",
      locale: "en",
      viewStoreAvailable: true,
    });

    try {
      await waitFor(() => {
        expect(screen.getByText("Team Sharing Active")).toBeTruthy();
      });
    } finally {
      services.dispose();
    }
  });

  it("renders a localized route error fallback on the root route (#10663)", () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    expect(insightsRoutes[0].errorElement).toBeDefined();

    function BrokenRoute(): never {
      throw new Error("route exploded");
    }

    for (const [locale, title, retry, home] of [
      ["zh-CN", "页面发生错误", "重试", "返回数据广场"],
      ["en", "Something went wrong", "Try again", "Back to Data Plaza"],
    ] as const) {
      const router = createMemoryRouter(
        [
          {
            path: "/",
            element: <BrokenRoute />,
            errorElement: insightsRoutes[0].errorElement,
          },
        ],
        { initialEntries: ["/"] },
      );

      render(
        <I18nProvider initialLocale={locale}>
          <RouterProvider router={router} />
        </I18nProvider>,
      );

      expect(screen.getByRole("alert")).toHaveTextContent(title);
      expect(screen.getByText("route exploded")).toBeTruthy();
      expect(screen.getByRole("button", { name: retry })).toBeTruthy();
      expect(screen.getByRole("link", { name: home })).toHaveAttribute(
        "href",
        "/plaza",
      );
      cleanup();
    }
  });

  it("leaves wow-insights-color-mode unset on first mount and stores it on toggle (#10663)", async () => {
    const user = userEvent.setup();
    const { services } = renderPortal({
      initialPath: "/plaza",
      locale: "en",
    });

    try {
      await screen.findByRole("heading", { name: "Data Plaza" });
      expect(window.localStorage.getItem("wow-insights-color-mode")).toBeNull();

      await user.click(
        screen.getByRole("button", { name: "Toggle color mode" }),
      );
      expect(window.localStorage.getItem("wow-insights-color-mode")).toBe(
        "dark",
      );
      expect(document.documentElement.classList.contains("dark")).toBe(true);
    } finally {
      services.dispose();
    }
  });

  it("isolates Data Plaza favorites per tenant and user and removes the legacy shared key", async () => {
    window.localStorage.setItem(
      "wow-insights-favorites",
      JSON.stringify(["inventory.stock_health"]),
    );
    const user = userEvent.setup();
    const { services } = renderPortal({
      initialPath: "/plaza",
      locale: "zh-CN",
    });

    try {
      await waitFor(() => {
        expect(screen.getByText("订单销售宽表")).toBeTruthy();
        expect(screen.getByText("库存健康视图")).toBeTruthy();
      });

      // Legacy shared key is ignored and removed.
      expect(window.localStorage.getItem("wow-insights-favorites")).toBeNull();
      await user.click(screen.getByRole("button", { name: /仅看收藏/ }));
      expect(screen.queryByText("库存健康视图")).toBeNull();
      await user.click(screen.getByRole("button", { name: /仅看收藏/ }));

      // Analyst (t1) favorites 订单销售宽表.
      await user.click(
        screen.getByRole("button", { name: "收藏 订单销售宽表" }),
      );
      await user.click(screen.getByRole("button", { name: /仅看收藏/ }));
      expect(screen.getByText("订单销售宽表")).toBeTruthy();

      // Switch to another user in the same tenant: must not see Analyst's favorites.
      act(() => {
        services.callers.signIn(accessToken({ sub: "other", tenantId: "t1" }));
      });
      await waitFor(() => {
        expect(screen.getByText("订单销售宽表")).toBeTruthy();
        expect(screen.getByText("库存健康视图")).toBeTruthy();
      });
      await user.click(screen.getByRole("button", { name: /仅看收藏/ }));
      expect(screen.queryByText("订单销售宽表")).toBeNull();
    } finally {
      services.dispose();
    }
  });
});
