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
import type { TopologyState } from "@/generated/index.ts";
import {
  TOPOLOGY_MAX_READS,
  topologyFreshnessOf,
  topologyService,
  type TopologyReads,
} from "./topologyService.ts";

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

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type":
        status < 300 ? "application/json" : "application/problem+json",
    },
  });
}

/** A snapshot of the active context `name`, whose aggregate id is its name, as a service syncs it. */
function snapshot(name: string): {
  aggregateId: string;
  state: TopologyState;
} {
  return {
    aggregateId: name,
    state: {
      context: {
        name,
        description: null,
        aggregates: [],
        subscriptions: [],
        published: [],
      },
      digest: "d",
      removed: false,
      service: `${name}-service`,
      status: "active",
      syncedAt: "1760000000000",
      version: "1.0.0",
    },
  };
}

/** `count` contexts from `from`: `ctx-<n>`. */
function contexts(from: number, count: number) {
  return Array.from({ length: count }, (_, index) =>
    snapshot(`ctx-${from + index}`),
  );
}

type PageBody = { status?: number } & Record<string, unknown>;

/** Answers each request with the next of `pages`; one with a `status` is a problem. */
function pagedFetch(pages: PageBody[]) {
  const fetchMock = vi.fn<
    (url: string, init?: RequestInit) => Promise<Response>
  >(async () => {
    const page = pages.shift() ?? {};
    return json(page, page.status ?? 200);
  });
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

/** The bodies of the requests `fetchMock` was sent. */
function bodies(fetchMock: { mock: { calls: [string, RequestInit?][] } }) {
  return fetchMock.mock.calls.map(
    ([, init]) => JSON.parse(String(init?.body)) as Record<string, unknown>,
  );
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
      nextCursor: null,
    });

    const svc = topologyService(new Fetcher({ baseURL: "" }));
    const { records, cut } = await svc.list();

    expect(records.map((r) => r.name)).toEqual([
      "eshop-basket",
      "eshop-ordering",
    ]);
    expect(cut).toBe(false);
    // One page that is the last: one request, as one list was.
    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [url, init] = fetchMock.mock.calls[0];
    expect(String(url)).toContain("/ops/topology/snapshot/query");
    expect(init?.method).toBe("POST");
    const body = JSON.parse(String(init?.body)) as Record<string, unknown>;
    expect(body).toMatchObject({
      kind: "cursor",
      filter: { op: "eq", field: "state.status", value: "active" },
      sort: [{ field: "aggregateId", direction: "asc" }],
    });
    // No page size: the service's default decides.
    expect(body.size).toBeUndefined();
    expect(body.limit).toBeUndefined();
    expect(body.cursor).toBeUndefined();
  });

  it("returns an empty list and propagates failures from list()", async () => {
    mockFetch(200, { list: [], nextCursor: null });
    const svc = topologyService(new Fetcher({ baseURL: "" }));
    expect(await svc.list()).toEqual({ records: [], cut: false });

    mockFetch(500, {
      title: "Internal error",
      status: 500,
      detail: "storage down",
    });
    await expect(svc.list()).rejects.toThrow();
  });

  it("reports the worst Wow-Freshness header across topology pages", async () => {
    const pages = [
      { body: { list: contexts(0, 1), nextCursor: "c1" }, freshness: "current" },
      { body: { list: contexts(1, 1), nextCursor: null }, freshness: "rebuilding" },
    ];
    vi.stubGlobal(
      "fetch",
      vi.fn(async () => {
        const next = pages.shift()!;
        return new Response(JSON.stringify(next.body), {
          status: 200,
          headers: {
            "Content-Type": "application/json",
            "Wow-Freshness": next.freshness,
          },
        });
      }),
    );
    const seen: string[] = [];
    const svc = topologyService(new Fetcher({ baseURL: "" }));
    await (svc.list as (signal?: AbortSignal, onFreshness?: (f: string) => void) => Promise<unknown>)(
      undefined,
      (f) => seen.push(f),
    );
    expect(seen).toEqual(["rebuilding"]);
  });

  it.each([
    [["behind", "rebuilding"], "rebuilding"],
    [["rebuilding", "behind"], "rebuilding"],
    [["unknown", "behind", "current"], "behind"],
    [["current", "unknown"], "unknown"],
    [["current", "current"], "current"],
    // No header, as of an older service or a proxy that drops it.
    [["current", null], "unknown"],
  ] as const)(
    "reports pages that say %j as %s, once",
    async (pages, reported) => {
      let read = 0;
      vi.stubGlobal(
        "fetch",
        vi.fn(async () => {
          const freshness = pages[read++];
          const last = read === pages.length;
          return new Response(
            JSON.stringify({
              list: contexts(read, 1),
              nextCursor: last ? null : `c${read}`,
            }),
            {
              status: 200,
              headers: {
                "Content-Type": "application/json",
                ...(freshness ? { "Wow-Freshness": freshness } : {}),
              },
            },
          );
        }),
      );
      const seen: string[] = [];
      await topologyService(new Fetcher({ baseURL: "" })).list(
        undefined,
        (freshness) => seen.push(freshness),
      );
      expect(seen).toEqual([reported]);
    },
  );

  it("reports no freshness of a read that fails", async () => {
    pagedFetch([
      { list: contexts(0, 1), nextCursor: "c1" },
      { status: 500, title: "Internal error", detail: "storage down" },
    ]);
    const onFreshness = vi.fn();
    await expect(
      topologyService(new Fetcher({ baseURL: "" })).list(
        undefined,
        onFreshness,
      ),
    ).rejects.toThrow();
    expect(onFreshness).not.toHaveBeenCalled();
  });

  it("reports no freshness of a read whose rows make no map", async () => {
    // A row without the state every snapshot holds.
    pagedFetch([{ list: [{ aggregateId: "ctx-0" }], nextCursor: null }]);
    const onFreshness = vi.fn();
    await expect(
      topologyService(new Fetcher({ baseURL: "" })).list(
        undefined,
        onFreshness,
      ),
    ).rejects.toThrow();
    expect(onFreshness).not.toHaveBeenCalled();
  });

  it("holds the snapshots' freshness of a map read, and none of an imported one", () => {
    const reads: TopologyReads = Object.assign([], {
      snapshot: "behind" as const,
    });
    expect(topologyFreshnessOf(false, reads, false).snapshot).toBe("behind");
    expect(topologyFreshnessOf(false, reads, true).snapshot).toBe("behind");
    expect(topologyFreshnessOf(true, reads, false).snapshot).toBeUndefined();
    expect(topologyFreshnessOf(false, [], false).snapshot).toBeUndefined();
  });

  it("reads every active context past one page, each page from the cursor the one before answered (#9105)", async () => {
    const fetchMock = pagedFetch([
      { list: contexts(0, 100), nextCursor: "c1" },
      { list: contexts(100, 20), nextCursor: null },
    ]);
    const { records, cut } = await topologyService(
      new Fetcher({ baseURL: "" }),
    ).list();
    expect(records).toHaveLength(120);
    expect(records.map((record) => record.name)).toContain("ctx-119");
    expect(cut).toBe(false);
    expect(bodies(fetchMock).map((body) => body.cursor)).toEqual([
      undefined,
      "c1",
    ]);
  });

  it("reads a full page that names more, then an empty last page, as the whole estate", async () => {
    const fetchMock = pagedFetch([
      { list: contexts(0, 100), nextCursor: "c1" },
      { list: [], nextCursor: null },
    ]);
    const { records, cut } = await topologyService(
      new Fetcher({ baseURL: "" }),
    ).list();
    expect(records).toHaveLength(100);
    expect(cut).toBe(false);
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it("stops at its bound of pages and says the estate is cut, holding the first pages", async () => {
    const fetchMock = vi.fn(async (_url: string, init?: RequestInit) => {
      const at = Number(
        (JSON.parse(String(init?.body)) as { cursor?: string }).cursor ?? 0,
      );
      return json({ list: contexts(at, 2), nextCursor: String(at + 2) });
    });
    vi.stubGlobal("fetch", fetchMock);
    const { records, cut } = await topologyService(
      new Fetcher({ baseURL: "" }),
    ).list();
    expect(fetchMock).toHaveBeenCalledTimes(TOPOLOGY_MAX_READS);
    expect(cut).toBe(true);
    expect(records).toHaveLength(TOPOLOGY_MAX_READS * 2);
    expect(records.map((record) => record.name)).toContain(
      `ctx-${TOPOLOGY_MAX_READS * 2 - 1}`,
    );
  });

  it("fails the whole read when a later page fails, as one request does", async () => {
    pagedFetch([
      { list: contexts(0, 100), nextCursor: "c1" },
      { status: 500, title: "Internal error", detail: "storage down" },
    ]);
    await expect(
      topologyService(new Fetcher({ baseURL: "" })).list(),
    ).rejects.toThrow();
  });

  it("sends no further page once its signal is aborted", async () => {
    const controller = new AbortController();
    const fetchMock = vi.fn(async () => {
      controller.abort();
      return json({ list: contexts(0, 100), nextCursor: "c1" });
    });
    vi.stubGlobal("fetch", fetchMock);
    await expect(
      topologyService(new Fetcher({ baseURL: "" })).list(controller.signal),
    ).rejects.toThrow();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("hands each page's request the read's signal", async () => {
    const fetchMock = pagedFetch([
      { list: contexts(0, 1), nextCursor: "c1" },
      { list: [], nextCursor: null },
    ]);
    const controller = new AbortController();
    await topologyService(new Fetcher({ baseURL: "" })).list(controller.signal);
    const signals = fetchMock.mock.calls.map(([, init]) => init?.signal);
    expect(signals).toHaveLength(2);
    expect(signals.every((signal) => signal && !signal.aborted)).toBe(true);
    controller.abort();
    expect(signals.every((signal) => signal?.aborted)).toBe(true);
  });

  it("hands the service its own cursor back and never compares ids itself, whatever their characters", async () => {
    // Ids whose order differs by collation (case, accents, digits): the
    // service sorts and compares them, so the console only passes back the
    // opaque cursor it answered and keeps every row it sent.
    const odd = ["Ctx-Z", "ctx-10", "ctx-9", "ctx-É", "ctx-a"];
    const fetchMock = pagedFetch([
      { list: odd.slice(0, 3).map(snapshot), nextCursor: "opaque/+=" },
      { list: odd.slice(3).map(snapshot), nextCursor: null },
    ]);
    const { records } = await topologyService(
      new Fetcher({ baseURL: "" }),
    ).list();
    expect(records.map((record) => record.name).sort()).toEqual(
      [...odd].sort(),
    );
    expect(bodies(fetchMock)[1]).toMatchObject({
      cursor: "opaque/+=",
      sort: [{ field: "aggregateId", direction: "asc" }],
    });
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

  it("reads per-context freshness from GET /ops/topology-reads", async () => {
    const fetchMock = mockFetch(200, {
      contexts: [
        { context: "eshop-ordering", lastReadAt: "1760000000000", failure: null },
        { context: "eshop-payment", lastReadAt: null, failure: "unreachable" },
      ],
    });
    const svc = topologyService(new Fetcher({ baseURL: "" }));
    const reads = await svc.reads?.();
    expect(reads).toEqual([
      { context: "eshop-ordering", lastReadAt: 1760000000000, failure: null },
      { context: "eshop-payment", lastReadAt: null, failure: "unreachable" },
    ]);
    const [url, init] = fetchMock.mock.calls[0];
    expect(String(url)).toContain("/ops/topology-reads");
    expect(init?.method).toBe("GET");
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
