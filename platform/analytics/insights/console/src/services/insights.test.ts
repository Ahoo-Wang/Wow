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
import { describe, expect, it, vi } from "vitest";
import {
  DEFAULT_CONSOLE_CONFIG,
  loadConsoleConfig,
  REQUEST_TIMEOUT,
} from "@ahoo-wang/wow-console-kit";
import { createInsightsServices, INSIGHTS_DASHBOARD_ID } from "./insights.ts";

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json" },
  });
}

describe("loadConsoleConfig", () => {
  it("reads /console-config.json when reachable", async () => {
    const fetchMock = vi.fn(async () =>
      jsonResponse({
        viewStore: { enabled: true, basePath: "/custom-views" },
      }),
    );

    const config = await loadConsoleConfig(fetchMock);
    expect(config).toEqual({
      viewStore: { enabled: true, basePath: "/custom-views" },
    });
  });

  it("gives the default configuration on 404 alone", async () => {
    await expect(
      loadConsoleConfig(vi.fn(async () => new Response(null, { status: 404 }))),
    ).resolves.toEqual(DEFAULT_CONSOLE_CONFIG);
    await expect(
      loadConsoleConfig(vi.fn(async () => new Response(null, { status: 502 }))),
    ).rejects.toMatchObject({ failure: "status", status: 502 });
    await expect(
      loadConsoleConfig(vi.fn(async () => Promise.reject(new Error("offline")))),
    ).rejects.toMatchObject({ failure: "unreachable" });
  });
});

describe("createInsightsServices", () => {
  it("waits for an answer no longer than the request timeout", () => {
    const services = createInsightsServices();
    try {
      expect(services.fetcher.timeout).toBe(REQUEST_TIMEOUT);
    } finally {
      services.dispose();
    }
  });

  it("automatically falls back to local store when view-store capabilities return 501", async () => {
    const fetcher = new Fetcher({
      baseURL: "http://insights.test",
      fetch: async (input) => {
        const url = String(input);
        if (url.endsWith("/view-store/capabilities")) {
          return new Response(null, { status: 501 });
        }
        if (url.endsWith("/wow/dataset")) {
          return jsonResponse({ datasets: [] });
        }
        return new Response(null, { status: 404 });
      },
    });

    const services = createInsightsServices({
      fetcher,
      config: { viewStore: { enabled: true, basePath: "/view-store" } },
    });

    try {
      const ready = await services.app.ready();
      expect(ready.storeTier).toBe("local");
      expect(ready.datasets).toHaveLength(0);
      expect(services.app.engine.definitions.has(INSIGHTS_DASHBOARD_ID)).toBe(
        true,
      );
    } finally {
      services.dispose();
    }
  });

  it("upgrades to remote store when view-store capabilities succeed", async () => {
    const fetcher = new Fetcher({
      baseURL: "http://insights.test",
      fetch: async (input) => {
        const url = String(input);
        if (url.endsWith("/view-store/capabilities")) {
          return jsonResponse({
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
          });
        }
        if (url.includes("/view-store/") && url.includes("wording")) {
          return jsonResponse({ list: [], nextCursor: null });
        }
        if (url.endsWith("/wow/dataset")) {
          return jsonResponse({ datasets: [] });
        }
        return jsonResponse([]);
      },
    });

    const services = createInsightsServices({
      fetcher,
      config: { viewStore: { enabled: true, basePath: "/view-store" } },
    });

    try {
      const ready = await services.app.ready();
      expect(ready.storeTier).toBe("remote");
      expect(ready.capabilities?.audiences.shared.create).toBe(true);
    } finally {
      services.dispose();
    }
  });
});
