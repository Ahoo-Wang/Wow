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
import { commandResultOf } from "@ahoo-wang/wow-client/testing";
import { afterEach, describe, expect, it, vi } from "vitest";
import { topologyService } from "./topologyService.ts";

function mockFetch(status: number, body: unknown) {
  const fetchMock = vi.fn<(url: string, init?: RequestInit) => Promise<Response>>(
    async () =>
      new Response(JSON.stringify(body), {
        status,
        headers: {
          "Content-Type":
            status >= 200 && status < 300
              ? "application/json"
              : "application/problem+json",
        },
      }),
  );
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

describe("topologyService", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it("queries active topology snapshots and normalizes sorted records", async () => {
    const fetchMock = mockFetch(200, {
      list: [
        {
          aggregateId: "eshop-ordering",
          state: {
            service: "eshop-ordering-service",
            version: "1.0.0",
            digest: "d1",
            status: "active",
            removed: false,
            syncedAt: "200",
            context: {
              name: "eshop-ordering",
              aggregates: [],
              subscriptions: [],
              published: [],
            },
          },
        },
        {
          aggregateId: "eshop-basket",
          state: {
            service: "eshop-basket-service",
            version: "1.0.0",
            digest: "d2",
            status: "active",
            removed: false,
            syncedAt: "100",
            context: {
              name: "eshop-basket",
              aggregates: [],
              subscriptions: [],
              published: [],
            },
          },
        },
        {
          aggregateId: "retired-ctx",
          state: {
            service: "retired-service",
            digest: "d3",
            status: "removed",
            removed: true,
            syncedAt: "50",
            context: {
              name: "retired-ctx",
              aggregates: [],
              subscriptions: [],
              published: [],
            },
          },
        },
      ],
      limited: false,
    });

    const svc = topologyService(new Fetcher({ baseURL: "" }));
    const records = await svc.list();

    expect(records.map((r) => r.name)).toEqual([
      "eshop-basket",
      "eshop-ordering",
    ]);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [url, init] = fetchMock.mock.calls[0];
    expect(String(url)).toContain("/ops/topology/snapshot/query");
    expect(init?.method).toBe("POST");
    expect(JSON.parse(String(init?.body))).toMatchObject({
      filter: { op: "eq", field: "state.status", value: "active" },
    });
  });

  it("returns an empty list and propagates failures from list()", async () => {
    mockFetch(200, { list: [], limited: false });
    const svc = topologyService(new Fetcher({ baseURL: "" }));
    expect(await svc.list()).toEqual([]);

    mockFetch(500, {
      title: "Internal error",
      status: 500,
      detail: "storage down",
    });
    await expect(svc.list()).rejects.toThrow();
  });

  it("sends RemoveTopology with trimmed reason or empty body when blank/omitted", async () => {
    const fetchMock = mockFetch(
      200,
      commandResultOf({
        type: { context: "ops", name: "topology" },
        tenantId: "(platform)",
        id: "eshop-basket",
      }),
    );
    const svc = topologyService(new Fetcher({ baseURL: "" }));

    await svc.remove("eshop-basket", "  decommissioned  ");
    const [url1, init1] = fetchMock.mock.calls[0];
    expect(String(url1)).toContain(
      "/ops/topology/eshop-basket/remove-topology",
    );
    expect(init1?.method).toBe("POST");
    expect(JSON.parse(String(init1?.body))).toEqual({
      reason: "decommissioned",
    });

    await svc.remove("eshop-basket", "   ");
    expect(JSON.parse(String(fetchMock.mock.calls[1][1]?.body))).toEqual({});

    await svc.remove("eshop-basket");
    expect(JSON.parse(String(fetchMock.mock.calls[2][1]?.body))).toEqual({});
  });

  it("propagates errors from remove()", async () => {
    mockFetch(403, {
      title: "Forbidden",
      status: 403,
      detail: "requires ops.operator",
    });
    const svc = topologyService(new Fetcher({ baseURL: "" }));
    await expect(svc.remove("eshop-basket", "retired")).rejects.toThrow();
  });
});
