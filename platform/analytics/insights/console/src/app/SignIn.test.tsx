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
import { DevelopmentCallerHeaders } from "@ahoo-wang/wow-client";
import {
  FilterOperator,
  PagingMode,
  QueryFieldRoles,
  QueryModels,
  QueryValueKind,
  QueryValueTypes,
  type QueryModelDescriptor,
} from "@ahoo-wang/wow-client/dsl";
import { accessToken } from "@ahoo-wang/wow-console-kit/testing";
import { act, cleanup, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { StrictMode } from "react";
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

function descriptor(version: string): QueryModelDescriptor {
  return {
    model: QueryModels.DATASET,
    version,
    timeZone: "UTC",
    record: {
      identity: "id",
      paging: [PagingMode.LIST, PagingMode.PAGED],
      rootOperators: [],
    },
    limits: {
      maxListSize: 100,
      defaultListSize: 20,
      maxPageSize: 100,
      maxPageWindow: 1000,
      maxFilterNodes: 32,
      maxFilterValues: 100,
      maxSortFields: 4,
      aggregation: {
        maxGroups: 4,
        maxMetrics: 4,
        maxElements: 2,
        maxLimit: 100,
        maxExpressionDepth: 2,
        maxExpressionNodes: 16,
      },
    },
    analysis: {
      metrics: [],
      expressions: false,
      having: { metrics: [] },
      sort: { groups: true, metrics: true },
      dense: false,
      approximate: [],
      dateUnits: [],
      dateParts: [],
      dateDiffUnits: [],
    },
    fields: [
      {
        path: "id",
        title: "ID",
        role: QueryFieldRoles.IDENTITY,
        types: [QueryValueTypes.STRING],
        kind: QueryValueKind.SCALAR,
        nullable: false,
        project: true,
        filter: { operators: [FilterOperator.EQ] },
        sort: { paged: true, cursor: true },
        aggregate: {
          groups: [],
          missingKey: false,
          functions: [],
          distinctCount: false,
          percentile: false,
          any: false,
          firstLast: false,
          expressionInput: false,
          inMetricFilter: false,
        },
        aliases: [],
      },
    ],
    elements: [],
    dynamic: [],
    constraints: [],
  };
}

function remoteCapabilities() {
  return {
    available: true,
    audiences: {
      personal: { create: true, save: true, rename: true, delete: true },
      shared: { create: true, save: true, rename: true, delete: false },
      system: { edit: false },
    },
    changeAudience: true,
    preferences: { reorder: true, setDefault: true },
    datasetWording: { edit: false },
    limits: { maxPageSize: 200, maxViewConfigBytes: 65536 },
  };
}

function renderWithFetcher(
  fetcher: Fetcher,
  {
    initialPath = "/plaza",
    locale = "en",
    strict = false,
  }: { initialPath?: string; locale?: Locale; strict?: boolean } = {},
) {
  const services = createInsightsServices({
    fetcher,
    config: { viewStore: { enabled: true, basePath: "/view-store" } },
  });
  const router = createMemoryRouter(insightsRoutes, {
    initialEntries: [initialPath],
  });
  const tree = (
    <I18nProvider initialLocale={locale}>
      <InsightsProvider services={services}>
        <RouterProvider router={router} />
      </InsightsProvider>
    </I18nProvider>
  );
  const view = render(strict ? <StrictMode>{tree}</StrictMode> : tree);
  return { ...view, services, router };
}

afterEach(() => {
  cleanup();
  window.localStorage.clear();
  document.documentElement.lang = "zh-CN";
  vi.restoreAllMocks();
});

describe("Wow Insights sign-in", () => {
  it.each([
    [
      "en",
      "Sign in to see your datasets, or name a caller for a local run: the services behind this portal answer an anonymous request with 401.",
      "Sign in with CoSec",
    ],
    [
      "zh-CN",
      "请先登录，或为本地运行指定调用者：门户背后的服务对匿名请求返回 401。",
      "使用 CoSec 登录",
    ],
  ] as const)(
    "shows the sign-in form and nav without sending any request when signed out (%s)",
    (locale, needed, title) => {
      const fetchSpy = vi.fn(async () => new Response(null, { status: 401 }));
      const { services } = renderWithFetcher(
        new Fetcher({ baseURL: "http://insights.test", fetch: fetchSpy }),
        { locale },
      );
      try {
        expect(screen.getByRole("navigation", { name: "Primary" })).toBeTruthy();
        expect(screen.getByText(needed)).toBeTruthy();
        expect(screen.getByRole("form", { name: title })).toBeTruthy();
        expect(fetchSpy).not.toHaveBeenCalled();
      } finally {
        services.dispose();
      }
    },
  );

  it("refuses a bad token in the form, and asks capabilities once under StrictMode for a valid token", async () => {
    const user = userEvent.setup();
    let capabilityCalls = 0;
    const token = accessToken({ sub: "alice", tenantId: "t1" });
    const fetchSpy = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const headers = new Headers(init?.headers);
      if (headers.get("authorization") !== `Bearer ${token}`) {
        return new Response(null, { status: 401 });
      }
      const url = String(input);
      if (url.endsWith("/view-store/capabilities")) {
        capabilityCalls += 1;
        return new Response(null, { status: 501 });
      }
      if (url.endsWith("/wow/dataset")) {
        return jsonResponse({ datasets: [] });
      }
      return jsonResponse([]);
    });

    const { services } = renderWithFetcher(
      new Fetcher({ baseURL: "http://insights.test", fetch: fetchSpy }),
      { locale: "en", strict: true },
    );

    try {
      await user.type(screen.getByLabelText("Access token"), "not-a-jwt");
      await user.click(screen.getByRole("button", { name: "Sign in" }));
      expect(
        screen.getByText("This is not a CoSec access token, or it has expired."),
      ).toHaveAttribute("role", "alert");
      expect(fetchSpy).not.toHaveBeenCalled();

      await user.clear(screen.getByLabelText("Access token"));
      await user.type(screen.getByLabelText("Access token"), token);
      await user.click(screen.getByRole("button", { name: "Sign in" }));

      expect(
        await screen.findByRole("heading", { name: "Data Plaza" }),
      ).toBeTruthy();
      expect(capabilityCalls).toBe(1);
    } finally {
      services.dispose();
    }
  });

  it("signs out on mid-session 401 keeping URL, hides A's datasets, and loads B's", async () => {
    const user = userEvent.setup();
    const tokenA = accessToken({ sub: "alice", tenantId: "tA" });
    const tokenB = accessToken({ sub: "bob", tenantId: "tB" });
    let revokeA = false;

    const fetcher = new Fetcher({
      baseURL: "http://insights.test",
      fetch: async (input, init) => {
        const auth = new Headers(init?.headers).get("authorization");
        const url = String(input);
        if (auth === `Bearer ${tokenA}`) {
          if (revokeA) return new Response(null, { status: 401 });
          if (url.endsWith("/view-store/capabilities")) {
            return new Response(null, { status: 501 });
          }
          if (url.endsWith("/wow/dataset")) {
            return jsonResponse({
              datasets: [
                {
                  name: "a.orders",
                  context: "a",
                  dataset: "orders",
                  title: "Alice Orders",
                  path: "/api/datasets/a/orders/query",
                },
              ],
            });
          }
          if (url.includes("/api/datasets/a/orders/query")) {
            return jsonResponse(descriptor("vA"));
          }
        }
        if (auth === `Bearer ${tokenB}`) {
          if (url.endsWith("/view-store/capabilities")) {
            return new Response(null, { status: 501 });
          }
          if (url.endsWith("/wow/dataset")) {
            return jsonResponse({
              datasets: [
                {
                  name: "b.sales",
                  context: "b",
                  dataset: "sales",
                  title: "Bob Sales",
                  path: "/api/datasets/b/sales/query",
                },
              ],
            });
          }
          if (url.includes("/api/datasets/b/sales/query")) {
            return jsonResponse(descriptor("vB"));
          }
        }
        return new Response(null, { status: 401 });
      },
    });

    const { services, router } = renderWithFetcher(fetcher, {
      initialPath: "/plaza?q=keep",
      locale: "en",
    });

    try {
      act(() => {
        services.callers.signIn(tokenA);
      });
      expect(await screen.findByText("Alice Orders")).toBeTruthy();

      revokeA = true;
      await user.click(
        screen.getByRole("button", { name: "Read the datasets again" }),
      );

      expect(await screen.findByTestId("signed-out")).toHaveTextContent(
        "Your CoSec access token was refused (401): sign in with another.",
      );
      expect(screen.queryByText("Alice Orders")).toBeNull();
      expect(router.state.location.pathname).toBe("/plaza");
      expect(router.state.location.search).toBe("?q=keep");

      await user.type(screen.getByLabelText("Access token"), tokenB);
      await user.click(screen.getByRole("button", { name: "Sign in" }));

      expect(await screen.findByText("Bob Sales")).toBeTruthy();
      expect(screen.queryByText("Alice Orders")).toBeNull();
    } finally {
      services.dispose();
    }
  });

  it("switches callers and signs out via /caller, updating store badge and embed preview", async () => {
    const user = userEvent.setup();
    const tokenA = accessToken({ sub: "alice", tenantId: "tA" });
    const tokenB = accessToken({ sub: "bob", tenantId: "tB" });
    const seenDirectoryTokens: string[] = [];

    const fetcher = new Fetcher({
      baseURL: "http://insights.test",
      fetch: async (input, init) => {
        const headers = new Headers(init?.headers);
        const auth = headers.get("authorization");
        const devUser = headers.get(DevelopmentCallerHeaders.USER);
        const url = String(input);
        const method = (init?.method ?? "GET").toUpperCase();
        if (auth === `Bearer ${tokenA}`) {
          if (url.endsWith("/view-store/capabilities")) {
            return jsonResponse(remoteCapabilities());
          }
          if (url.includes("/view-store/") && url.includes("wording")) {
            return jsonResponse({ list: [], nextCursor: null });
          }
          if (url.endsWith("/wow/dataset")) {
            seenDirectoryTokens.push("A");
            return jsonResponse({
              datasets: [
                {
                  name: "a.orders",
                  context: "a",
                  dataset: "orders",
                  title: "Alice Orders",
                  path: "/api/datasets/a/orders/query",
                },
              ],
            });
          }
          if (method === "GET" && url.includes("/api/datasets/a/orders/query")) {
            return jsonResponse(descriptor("vA"));
          }
          if (method === "POST" && url.includes("/api/datasets/")) {
            return jsonResponse({ total: 0, list: [] });
          }
          return jsonResponse([]);
        }
        if (auth === `Bearer ${tokenB}` || devUser === "bob") {
          if (url.endsWith("/view-store/capabilities")) {
            return new Response(null, { status: 501 });
          }
          if (url.endsWith("/wow/dataset")) {
            seenDirectoryTokens.push("B");
            return jsonResponse({
              datasets: [
                {
                  name: "b.sales",
                  context: "b",
                  dataset: "sales",
                  title: "Bob Sales",
                  path: "/api/datasets/b/sales/query",
                },
              ],
            });
          }
          if (method === "GET" && url.includes("/api/datasets/b/sales/query")) {
            return jsonResponse(descriptor("vB"));
          }
          if (method === "POST" && url.includes("/api/datasets/")) {
            return jsonResponse({ total: 0, list: [] });
          }
          return jsonResponse([]);
        }
        return new Response(null, { status: 401 });
      },
    });

    const { services, router } = renderWithFetcher(fetcher, {
      initialPath: "/dashboards",
      locale: "en",
    });

    try {
      act(() => {
        services.callers.signIn(tokenA);
      });
      expect(await screen.findByText("Team Sharing Active")).toBeTruthy();

      // Open Embed Center as A
      await user.click(screen.getByRole("link", { name: "Embed Center" }));
      await waitFor(() => {
        expect(document.querySelector("pre code")?.textContent).toContain(
          "a.orders",
        );
      });

      // Go to /caller, sign out -> lands on /plaza showing sign-in form
      await user.click(screen.getByRole("link", { name: "Caller: alice" }));
      expect(router.state.location.pathname).toBe("/caller");
      await user.click(screen.getByRole("button", { name: "Sign out" }));
      expect(router.state.location.pathname).toBe("/plaza");
      expect(screen.getByLabelText("Access token")).toBeTruthy();

      // Sign in as Bob -> /dashboards shows Bob's local store badge, /embed shows Bob's dataset
      await user.type(screen.getByLabelText("Access token"), tokenB);
      await user.click(screen.getByRole("button", { name: "Sign in" }));
      expect(await screen.findByText("Bob Sales")).toBeTruthy();

      await user.click(screen.getByRole("link", { name: "Dashboard Space" }));
      expect(await screen.findByText("Saved in This Browser")).toBeTruthy();

      await user.click(screen.getByRole("link", { name: "Embed Center" }));
      await waitFor(() => {
        expect(document.querySelector("pre code")?.textContent).toContain(
          "b.sales",
        );
      });
      expect(seenDirectoryTokens).toContain("B");
    } finally {
      services.dispose();
    }
  });

  it("remounts SessionProvider and ViewHost on a direct A->B switch without signing out first", async () => {
    const user = userEvent.setup();
    const tokenA = accessToken({ sub: "alice", tenantId: "tA" });
    const tokenB = accessToken({ sub: "bob", tenantId: "tB" });

    const fetcher = new Fetcher({
      baseURL: "http://insights.test",
      fetch: async (input, init) => {
        const auth = new Headers(init?.headers).get("authorization");
        const url = String(input);
        if (auth === `Bearer ${tokenA}`) {
          if (url.endsWith("/view-store/capabilities")) {
            return jsonResponse(remoteCapabilities());
          }
          if (url.includes("/view-store/") && url.includes("wording")) {
            return jsonResponse({ list: [], nextCursor: null });
          }
          if (url.endsWith("/wow/dataset")) {
            return jsonResponse({
              datasets: [
                {
                  name: "a.orders",
                  context: "a",
                  dataset: "orders",
                  title: "Alice Orders",
                  path: "/api/datasets/a/orders/query",
                },
              ],
            });
          }
          if (url.includes("/api/datasets/a/orders/query")) {
            return jsonResponse(descriptor("vA"));
          }
          return jsonResponse([]);
        }
        if (auth === `Bearer ${tokenB}`) {
          if (url.endsWith("/view-store/capabilities")) {
            return new Response(null, { status: 501 });
          }
          if (url.endsWith("/wow/dataset")) {
            return jsonResponse({
              datasets: [
                {
                  name: "b.sales",
                  context: "b",
                  dataset: "sales",
                  title: "Bob Sales",
                  path: "/api/datasets/b/sales/query",
                },
              ],
            });
          }
          if (url.includes("/api/datasets/b/sales/query")) {
            return jsonResponse(descriptor("vB"));
          }
          return jsonResponse([]);
        }
        return new Response(null, { status: 401 });
      },
    });

    const { services } = renderWithFetcher(fetcher, {
      initialPath: "/dashboards",
      locale: "en",
    });

    try {
      act(() => {
        services.callers.signIn(tokenA);
      });
      expect(await screen.findByText("Team Sharing Active")).toBeTruthy();

      // Switch directly from Alice to Bob (no sign-out in between).
      act(() => {
        services.callers.signIn(tokenB);
      });
      expect(await screen.findByText("Saved in This Browser")).toBeTruthy();
      expect(screen.queryByText("Team Sharing Active")).toBeNull();

      await user.click(screen.getByRole("link", { name: "Data Plaza" }));
      expect(await screen.findByText("Bob Sales")).toBeTruthy();
      expect(screen.queryByText("Alice Orders")).toBeNull();
    } finally {
      services.dispose();
    }
  });
});
