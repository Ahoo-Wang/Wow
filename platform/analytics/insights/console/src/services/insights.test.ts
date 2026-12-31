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

import { TokenStorage } from "@ahoo-wang/cosec-fetcher";
import { Fetcher } from "@ahoo-wang/fetcher";
import { DevelopmentCallerHeaders } from "@ahoo-wang/wow-client";
import {
  DEFAULT_CONSOLE_CONFIG,
  loadConsoleConfig,
  REQUEST_TIMEOUT,
} from "@ahoo-wang/wow-console-kit";
import { accessToken } from "@ahoo-wang/wow-console-kit/testing";
import { listDatasetsCached } from "@ahoo-wang/wow-view-engine";
import { afterEach, describe, expect, it, vi } from "vitest";
import {
  createInsightsServices,
  INSIGHTS_CALLER_STORAGE_KEY,
  INSIGHTS_DASHBOARD_ID,
} from "./insights.ts";

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json" },
  });
}

function remoteCapabilities(sharedCreate = true) {
  return {
    available: true,
    audiences: {
      personal: { create: true, save: true, rename: true, delete: true },
      shared: {
        create: sharedCreate,
        save: sharedCreate,
        rename: sharedCreate,
        delete: false,
      },
      system: { edit: false },
    },
    changeAudience: sharedCreate,
    preferences: { reorder: true, setDefault: true },
    datasetWording: { edit: false },
    limits: { maxPageSize: 200, maxViewConfigBytes: 65536 },
  };
}

function headersOf(init?: RequestInit): Record<string, string> {
  const out: Record<string, string> = {};
  new Headers(init?.headers).forEach((value, key) => {
    out[key.toLowerCase()] = value;
  });
  return out;
}

function hasCredentials(headers: Record<string, string>): boolean {
  return (
    Boolean(headers.authorization?.startsWith("Bearer ")) ||
    Boolean(headers[DevelopmentCallerHeaders.USER.toLowerCase()])
  );
}

function createMemoryStorage(): Storage {
  const map = new Map<string, string>();
  return {
    get length() {
      return map.size;
    },
    clear: () => map.clear(),
    getItem: (key) => map.get(key) ?? null,
    key: (index) => [...map.keys()][index] ?? null,
    removeItem: (key) => {
      map.delete(key);
    },
    setItem: (key, value) => {
      map.set(key, value);
    },
  };
}

afterEach(() => {
  window.localStorage.clear();
  vi.restoreAllMocks();
});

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

  it("starts with no session and sends no requests when signed out or token expired", () => {
    const fetchSpy = vi.fn(async () => jsonResponse({ datasets: [] }));
    const fetcher = new Fetcher({
      baseURL: "http://insights.test",
      fetch: fetchSpy,
    });
    const services = createInsightsServices({
      fetcher,
      storage: createMemoryStorage(),
    });
    try {
      expect(services.session.get()).toBeNull();
      expect(fetchSpy).not.toHaveBeenCalled();
    } finally {
      services.dispose();
    }

    const tokens = new TokenStorage();
    const expired = accessToken({ sub: "alice" }, Math.floor(Date.now() / 1000) - 60);
    tokens.signIn({ accessToken: expired, refreshToken: expired });
    const servicesExpired = createInsightsServices({
      fetcher: new Fetcher({ baseURL: "http://insights.test", fetch: fetchSpy }),
      storage: createMemoryStorage(),
      tokens,
    });
    try {
      expect(servicesExpired.session.get()).toBeNull();
      expect(fetchSpy).not.toHaveBeenCalled();
    } finally {
      servicesExpired.dispose();
      tokens.destroy();
    }
  });

  it("opens a session immediately when a valid token or stored header caller is present", () => {
    const tokens = new TokenStorage();
    tokens.signIn({
      accessToken: accessToken({ sub: "alice", tenantId: "t1" }),
      refreshToken: accessToken({ sub: "alice", tenantId: "t1" }),
    });
    const withToken = createInsightsServices({
      storage: createMemoryStorage(),
      tokens,
    });
    try {
      expect(withToken.session.get()).not.toBeNull();
      expect(withToken.callers.get()).toMatchObject({
        user: "alice",
        tenant: "t1",
        via: "cosec",
      });
    } finally {
      withToken.dispose();
      tokens.signOut();
      tokens.destroy();
    }

    const storage = createMemoryStorage();
    storage.setItem(
      INSIGHTS_CALLER_STORAGE_KEY,
      JSON.stringify({ user: "bob", tenant: "t2", roles: ["analyst"] }),
    );
    const withHeaders = createInsightsServices({ storage });
    try {
      expect(withHeaders.session.get()).not.toBeNull();
      expect(withHeaders.callers.get()).toEqual({
        user: "bob",
        tenant: "t2",
        roles: ["analyst"],
      });
    } finally {
      withHeaders.dispose();
    }
  });

  it("sends the CoSec bearer token with no CoSec-App-Id or Wow-User on every request", async () => {
    const seen: Record<string, string>[] = [];
    const fetcher = new Fetcher({
      baseURL: "http://insights.test",
      fetch: async (input, init) => {
        const headers = headersOf(init);
        seen.push(headers);
        if (!hasCredentials(headers)) return new Response(null, { status: 401 });
        const url = String(input);
        if (url.endsWith("/view-store/capabilities")) {
          return jsonResponse(remoteCapabilities());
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
      storage: createMemoryStorage(),
      config: { viewStore: { enabled: true, basePath: "/view-store" } },
    });

    try {
      const token = accessToken({ sub: "alice", tenantId: "t1" });
      expect(services.callers.signIn(token)).toBe(true);
      const ready = await services.session.get()!.app.ready();
      expect(ready.storeTier).toBe("remote");
      expect(seen.length).toBeGreaterThanOrEqual(2);
      for (const headers of seen) {
        expect(headers.authorization).toBe(`Bearer ${token}`);
        expect(headers).not.toHaveProperty("cosec-app-id");
        expect(headers).not.toHaveProperty(
          DevelopmentCallerHeaders.USER.toLowerCase(),
        );
      }
    } finally {
      services.dispose();
    }
  });

  it("sends Wow-* development headers and no Authorization for a header caller", async () => {
    const seen: Record<string, string>[] = [];
    const fetcher = new Fetcher({
      baseURL: "http://insights.test",
      fetch: async (input, init) => {
        const headers = headersOf(init);
        seen.push(headers);
        if (!hasCredentials(headers)) return new Response(null, { status: 401 });
        if (String(input).endsWith("/wow/dataset")) {
          return jsonResponse({ datasets: [] });
        }
        return new Response(null, { status: 501 });
      },
    });
    const services = createInsightsServices({
      fetcher,
      storage: createMemoryStorage(),
    });

    try {
      services.callers.set({
        user: "dev-user",
        tenant: "acme",
        roles: ["reader"],
      });
      await services.session.get()!.app.ready();
      expect(seen.length).toBeGreaterThanOrEqual(1);
      for (const headers of seen) {
        expect(headers[DevelopmentCallerHeaders.USER.toLowerCase()]).toBe(
          "dev-user",
        );
        expect(headers[DevelopmentCallerHeaders.TENANT.toLowerCase()]).toBe(
          "acme",
        );
        expect(headers[DevelopmentCallerHeaders.ROLES.toLowerCase()]).toBe(
          "reader",
        );
        expect(headers).not.toHaveProperty("authorization");
      }
    } finally {
      services.dispose();
    }
  });

  it("automatically falls back to local store when view-store capabilities return 501", async () => {
    const fetcher = new Fetcher({
      baseURL: "http://insights.test",
      fetch: async (input, init) => {
        if (!hasCredentials(headersOf(init))) {
          return new Response(null, { status: 401 });
        }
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
      storage: createMemoryStorage(),
      config: { viewStore: { enabled: true, basePath: "/view-store" } },
    });

    try {
      services.callers.signIn(accessToken({ sub: "alice" }));
      const app = services.session.get()!.app;
      const ready = await app.ready();
      expect(ready.storeTier).toBe("local");
      expect(ready.datasets).toHaveLength(0);
      expect(app.engine.definitions.has(INSIGHTS_DASHBOARD_ID)).toBe(true);
    } finally {
      services.dispose();
    }
  });

  it("upgrades to remote store when view-store capabilities succeed", async () => {
    const fetcher = new Fetcher({
      baseURL: "http://insights.test",
      fetch: async (input, init) => {
        if (!hasCredentials(headersOf(init))) {
          return new Response(null, { status: 401 });
        }
        const url = String(input);
        if (url.endsWith("/view-store/capabilities")) {
          return jsonResponse(remoteCapabilities(true));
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
      storage: createMemoryStorage(),
      config: { viewStore: { enabled: true, basePath: "/view-store" } },
    });

    try {
      services.callers.signIn(accessToken({ sub: "alice" }));
      const ready = await services.session.get()!.app.ready();
      expect(ready.storeTier).toBe("remote");
      expect(ready.capabilities?.audiences.shared.create).toBe(true);
    } finally {
      services.dispose();
    }
  });

  it.each(["capabilities", "directory", "wording", "descriptor"] as const)(
    "signs out on 401 during ready (%s) and lets the next sign-in succeed",
    async (where) => {
      let refuse = true;
      let anonymousCalls = 0;
      const fetcher = new Fetcher({
        baseURL: "http://insights.test",
        fetch: async (input, init) => {
          if (!hasCredentials(headersOf(init))) {
            anonymousCalls += 1;
            return new Response(null, { status: 401 });
          }
          const url = String(input);
          if (url.endsWith("/view-store/capabilities")) {
            return refuse && where === "capabilities"
              ? new Response(null, { status: 401 })
              : jsonResponse(remoteCapabilities());
          }
          if (url.includes("/view-store/") && url.includes("wording")) {
            return refuse && where === "wording"
              ? new Response(null, { status: 401 })
              : jsonResponse({ list: [], nextCursor: null });
          }
          if (url.endsWith("/wow/dataset")) {
            return refuse && where === "directory"
              ? new Response(null, { status: 401 })
              : jsonResponse({
                  datasets:
                    where === "descriptor"
                      ? [
                          {
                            name: "orders.sales",
                            context: "orders",
                            dataset: "sales",
                            path: "/api/datasets/orders/sales/query",
                          },
                        ]
                      : [],
                });
          }
          if (url.includes("/api/datasets/orders/sales/query")) {
            return refuse && where === "descriptor"
              ? new Response(null, { status: 401 })
              : jsonResponse({
                  model: "dataset",
                  version: "v1",
                  timeZone: "UTC",
                  record: { identity: "id", paging: ["paged"], rootOperators: [] },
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
                  fields: [],
                  elements: [],
                  dynamic: [],
                  constraints: [],
                });
          }
          return jsonResponse([]);
        },
      });
      const services = createInsightsServices({
        fetcher,
        storage: createMemoryStorage(),
        config: { viewStore: { enabled: true, basePath: "/view-store" } },
      });

      try {
        services.callers.signIn(accessToken({ sub: "alice" }));
        await services.session
          .get()!
          .app.ready()
          .catch(() => {});
        expect(services.session.get()).toBeNull();
        expect(services.callers.get()).toBeNull();
        expect(services.callers.signedOut()).toBe("refused");
        expect(anonymousCalls).toBe(0);

        refuse = false;
        services.callers.signIn(accessToken({ sub: "bob" }));
        const nextReady = await services.session.get()!.app.ready();
        expect(nextReady.storeTier).toBe("remote");
      } finally {
        services.dispose();
      }
    },
  );

  it("retires the session before a request inside earlyPeriod fails, and keeps the shared pair", async () => {
    const now = Date.now();
    const seconds = Math.floor(now / 1000);
    const pair = {
      accessToken: accessToken({ sub: "alice" }, seconds + 90),
      refreshToken: accessToken({ sub: "alice" }, seconds + 3600),
    };
    const tokens = new TokenStorage({ earlyPeriod: 60 });
    tokens.signIn(pair);
    const fetchSpy = vi.fn(async () => jsonResponse({ datasets: [] }));
    const services = createInsightsServices({
      fetcher: new Fetcher({ baseURL: "http://insights.test", fetch: fetchSpy }),
      storage: createMemoryStorage(),
      tokens,
    });
    vi.useFakeTimers({ now: now + 40_000, toFake: ["Date"] });
    try {
      const { fetcher } = services.session.get()!;
      const sessionWhenItFailed = await fetcher
        .get("/wow/dataset")
        .then(() => "answered", () => services.session.get());
      expect(sessionWhenItFailed).toBeNull();
      expect(fetchSpy).not.toHaveBeenCalled();
      expect(services.callers.signedOut()).toBe("expired");
      expect(tokens.get()?.token).toEqual(pair);
    } finally {
      vi.useRealTimers();
      services.dispose();
      tokens.destroy();
    }
  });

  it("reports expired and headers-refused reasons on 401, and drops expired SSO pairs immediately", async () => {
    const fetchSpy = vi.fn(async () => new Response(null, { status: 401 }));
    const services = createInsightsServices({
      fetcher: new Fetcher({
        baseURL: "http://insights.test",
        fetch: fetchSpy,
      }),
      storage: createMemoryStorage(),
    });

    try {
      services.callers.set({ user: "dev", tenant: "(0)", roles: [] });
      await services.session
        .get()!
        .app.ready()
        .catch(() => {});
      expect(services.session.get()).toBeNull();
      expect(services.callers.signedOut()).toBe("headers-refused");

      const now = Date.now();
      services.callers.signIn(
        accessToken({ sub: "alice" }, Math.floor(now / 1000) + 60),
      );
      vi.useFakeTimers({ now: now + 120_000, toFake: ["Date"] });
      try {
        await services.session
          .get()!
          .app.ready()
          .catch(() => {});
      } finally {
        vi.useRealTimers();
      }
      expect(services.session.get()).toBeNull();
      expect(services.callers.signedOut()).toBe("expired");
    } finally {
      services.dispose();
    }

    // Expired SSO pair (expired access token + valid refresh token):
    // sign out the portal without wiping the refresh token for sibling apps,
    // and open a fresh session once a sibling app renews the pair.
    const ssoFetch = vi.fn(async () => jsonResponse({ datasets: [] }));
    const now = Date.now();
    const validRefresh = accessToken(
      { sub: "sso" },
      Math.floor(now / 1000) + 3600,
    );
    const tokens = new TokenStorage();
    tokens.signIn({
      accessToken: accessToken({ sub: "sso" }, Math.floor(now / 1000) + 60),
      refreshToken: validRefresh,
    });
    const sso = createInsightsServices({
      fetcher: new Fetcher({
        baseURL: "http://insights.test",
        fetch: ssoFetch,
      }),
      storage: createMemoryStorage(),
      tokens,
    });
    try {
      const app = sso.session.get()!.app;
      vi.useFakeTimers({ now: now + 120_000, toFake: ["Date"] });
      try {
        await app.ready().catch(() => {});
        expect(ssoFetch).not.toHaveBeenCalled();
        expect(tokens.get()?.refresh.token).toBe(validRefresh);
        expect(sso.session.get()).toBeNull();
        expect(sso.callers.signedOut()).toBe("expired");

        const sibling = new TokenStorage();
        try {
          sibling.signIn({
            accessToken: accessToken(
              { sub: "sso" },
              Math.floor((now + 120_000) / 1000) + 600,
            ),
            refreshToken: validRefresh,
          });
          await vi.waitFor(() => expect(sso.session.get()).not.toBeNull());
          expect(sso.callers.signedOut()).toBeNull();
        } finally {
          sibling.destroy();
        }
      } finally {
        vi.useRealTimers();
      }
    } finally {
      sso.dispose();
      tokens.destroy();
    }
  });

  it("opens a fresh session with B's capabilities and tier, and drops A's queued write", async () => {
    const tokenA = accessToken({ sub: "alice", tenantId: "t1" });
    const tokenB = accessToken({ sub: "bob", tenantId: "t2" });
    let finishFirstWrite: ((response: Response) => void) | null = null;
    const writeAuths: (string | undefined)[] = [];

    const fetcher = new Fetcher({
      baseURL: "http://insights.test",
      fetch: async (input, init) => {
        const headers = headersOf(init);
        const url = String(input);
        const method = (init?.method ?? "GET").toUpperCase();
        if (url.endsWith("/view-store/capabilities")) {
          if (headers.authorization === `Bearer ${tokenA}`) {
            return jsonResponse(remoteCapabilities(true));
          }
          return new Response(null, { status: 501 });
        }
        if (url.includes("/view-store/") && url.includes("wording")) {
          return jsonResponse({ list: [], nextCursor: null });
        }
        if (url.endsWith("/wow/dataset")) {
          return jsonResponse({ datasets: [] });
        }
        if (url.includes("/view-store/") && method === "POST") {
          writeAuths.push(headers.authorization);
          return new Promise<Response>((resolve) => {
            finishFirstWrite = resolve;
          });
        }
        return jsonResponse({ list: [], nextCursor: null });
      },
    });
    const services = createInsightsServices({
      fetcher,
      storage: createMemoryStorage(),
      config: { viewStore: { enabled: true, basePath: "/view-store" } },
    });

    try {
      services.callers.signIn(tokenA);
      const sessionA = services.session.get()!;
      const readyA = await sessionA.app.ready();
      expect(readyA.storeTier).toBe("remote");
      expect(readyA.capabilities?.audiences.shared.create).toBe(true);

      const boardConfig = {
        kind: "dashboard" as const,
        columns: 24 as const,
        fixed: { op: "and" as const, children: [] },
        tabs: [],
        fields: [],
        panels: [],
        refresh: { interval: null },
      };
      const firstView = sessionA.app.engine.create(INSIGHTS_DASHBOARD_ID, {
        title: "Alice board 1",
        audience: "personal",
        config: boardConfig,
      });
      const secondView = sessionA.app.engine.create(INSIGHTS_DASHBOARD_ID, {
        title: "Alice board 2",
        audience: "personal",
        config: boardConfig,
      });

      // First write enters flight; second write queues behind it in A's engine.
      const firstWrite = sessionA.app.engine.save(firstView).catch(() => null);
      await vi.waitFor(() => expect(finishFirstWrite).not.toBeNull());
      const queuedWrite = sessionA.app.engine.save(secondView).then(
        () => null,
        (caught: unknown) => caught,
      );

      // Switch to B before the queued write leaves.
      services.callers.signIn(tokenB);
      finishFirstWrite!(
        jsonResponse({
          id: "v-1",
          definitionId: INSIGHTS_DASHBOARD_ID,
          title: "Alice board 1",
          scope: "personal",
          revision: 1,
          config: boardConfig,
        }),
      );
      await firstWrite;
      const refused = await queuedWrite;
      expect(refused).toMatchObject({
        issue: { code: "view.write.caller-changed" },
      });
      expect(writeAuths).toEqual([`Bearer ${tokenA}`]);

      const sessionB = services.session.get()!;
      expect(sessionB.id).toBeGreaterThan(sessionA.id);
      const readyB = await sessionB.app.ready();
      expect(readyB.storeTier).toBe("local");
    } finally {
      services.dispose();
    }
  });

  it("ignores a late 401 from A after B signs in", async () => {
    const tokenA = accessToken({ sub: "alice" });
    const tokenB = accessToken({ sub: "bob" });
    let finishA: ((response: Response) => void) | null = null;
    const fetcher = new Fetcher({
      baseURL: "http://insights.test",
      fetch: async (input, init) => {
        const headers = headersOf(init);
        if (headers.authorization === `Bearer ${tokenA}`) {
          return new Promise<Response>((resolve) => {
            finishA = resolve;
          });
        }
        if (String(input).endsWith("/wow/dataset")) {
          return jsonResponse({ datasets: [] });
        }
        return new Response(null, { status: 501 });
      },
    });
    const services = createInsightsServices({
      fetcher,
      storage: createMemoryStorage(),
    });

    try {
      services.callers.signIn(tokenA);
      const pendingA = services.session
        .get()!
        .app.ready()
        .catch(() => {});
      await vi.waitFor(() => expect(finishA).not.toBeNull());

      services.callers.signIn(tokenB);
      const sessionB = services.session.get()!;
      finishA!(new Response(null, { status: 401 }));
      await pendingA;

      expect(services.callers.get()?.user).toBe("bob");
      expect(services.session.get()?.id).toBe(sessionB.id);
    } finally {
      services.dispose();
    }
  });

  it("keeps the same session on same-caller token renewal and bumps session id on A->B->A", () => {
    const services = createInsightsServices({ storage: createMemoryStorage() });
    try {
      const t1 = accessToken({ sub: "alice", tenantId: "t1", roles: ["r1"] });
      const t2 = accessToken({
        sub: "alice",
        tenantId: "t1",
        roles: ["r1"],
        jti: "renewed",
      });
      const tB = accessToken({ sub: "bob", tenantId: "t1", roles: ["r1"] });

      services.callers.signIn(t1);
      const id1 = services.session.get()!.id;
      services.callers.signIn(t2);
      expect(services.session.get()!.id).toBe(id1);

      services.callers.signIn(tB);
      const id2 = services.session.get()!.id;
      services.callers.signIn(t1);
      const id3 = services.session.get()!.id;
      expect(id2).toBe(id1 + 1);
      expect(id3).toBe(id2 + 1);
    } finally {
      services.dispose();
    }
  });

  it("clears the cached dataset directory and isolates browser-local boards per tenant and user", async () => {
    let directoryCalls = 0;
    const storage = createMemoryStorage();
    const fetcher = new Fetcher({
      baseURL: "http://insights.test",
      fetch: async (input, init) => {
        const headers = headersOf(init);
        if (!hasCredentials(headers)) return new Response(null, { status: 401 });
        if (String(input).endsWith("/wow/dataset")) {
          directoryCalls += 1;
          return jsonResponse({ datasets: [] });
        }
        return jsonResponse([]);
      },
    });
    const services = createInsightsServices({ fetcher, storage });

    try {
      services.callers.set({ user: "alice", tenant: "t1", roles: ["r1"] });
      await services.session.get()!.app.ready();
      await listDatasetsCached(services.fetcher);
      await listDatasetsCached(services.fetcher);
      expect(directoryCalls).toBe(2);

      const draft = services.session.get()!.app.engine.create(
        INSIGHTS_DASHBOARD_ID,
        {
          title: "Alice Board",
          audience: "personal",
          config: {
            kind: "dashboard",
            columns: 24,
            fixed: { op: "and", children: [] },
            tabs: [],
            fields: [],
            panels: [],
            refresh: { interval: null },
          },
        },
      );
      const boardA = await services.session.get()!.app.engine.save(draft);
      expect(boardA.title).toBe("Alice Board");

      // Switch to Bob: directory cache invalidated + Bob does not see Alice's board
      services.callers.set({ user: "bob", tenant: "t1", roles: ["r1"] });
      await listDatasetsCached(services.fetcher);
      expect(directoryCalls).toBe(3);
      await services.session.get()!.app.ready();
      const bobBoards = await services.session
        .get()!
        .app.engine.store.list(INSIGHTS_DASHBOARD_ID);
      expect(bobBoards.items.map((item) => item.title)).not.toContain(
        "Alice Board",
      );

      // Switch back to Alice with different roles: Alice still sees her board
      services.callers.set({ user: "alice", tenant: "t1", roles: ["r2"] });
      await services.session.get()!.app.ready();
      const aliceBoards = await services.session
        .get()!
        .app.engine.store.list(INSIGHTS_DASHBOARD_ID);
      expect(aliceBoards.items.map((item) => item.title)).toContain(
        "Alice Board",
      );
    } finally {
      services.dispose();
    }
  });

  it("blocks any follow-up request from a retired session after A->B switch or sign-out", async () => {
    const tokenA = accessToken({ sub: "alice", tenantId: "t1" });
    const tokenB = accessToken({ sub: "bob", tenantId: "t2" });
    let finishWordingsA: ((response: Response) => void) | null = null;
    const directoryAuths: (string | undefined)[] = [];

    const fetcher = new Fetcher({
      baseURL: "http://insights.test",
      fetch: async (input, init) => {
        const headers = headersOf(init);
        const url = String(input);
        if (url.endsWith("/view-store/capabilities")) {
          return jsonResponse(remoteCapabilities());
        }
        if (url.includes("/view-store/") && url.includes("wording")) {
          return new Promise<Response>((resolve) => {
            finishWordingsA = resolve;
          });
        }
        if (url.endsWith("/wow/dataset")) {
          directoryAuths.push(headers.authorization);
          return jsonResponse({ datasets: [] });
        }
        return jsonResponse([]);
      },
    });
    const services = createInsightsServices({
      fetcher,
      storage: createMemoryStorage(),
      config: { viewStore: { enabled: true, basePath: "/view-store" } },
    });

    try {
      services.callers.signIn(tokenA);
      const sessionA = services.session.get()!;
      const readyA = sessionA.app.ready().catch(() => null);
      await vi.waitFor(() => expect(finishWordingsA).not.toBeNull());

      // Switch to B while A's wordings read is still in flight; when A's
      // wordings settles, A's retired session must NOT send GET /wow/dataset
      // under B's token (or anonymously).
      services.callers.signIn(tokenB);
      finishWordingsA!(jsonResponse({ list: [], nextCursor: null }));
      await readyA;

      expect(directoryAuths).toEqual([]);
      await expect(sessionA.fetcher.get("/wow/dataset")).rejects.toThrow(
        "The session ended because the caller changed.",
      );
      expect(directoryAuths).toEqual([]);
    } finally {
      services.dispose();
    }
  });

  it("opens no session after dispose", () => {
    const services = createInsightsServices({ storage: createMemoryStorage() });
    const listener = vi.fn();
    services.session.subscribe(listener);
    services.dispose();
    services.callers.set({ user: "alice", tenant: "(0)", roles: [] });
    expect(services.session.get()).toBeNull();
    expect(listener).not.toHaveBeenCalled();
  });
});
