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

import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { TokenStorage } from "@ahoo-wang/cosec-fetcher";
import {
  defaultRecordConfig,
  type DataViewDefinition,
} from "@ahoo-wang/wow-view-engine";
import { afterEach, describe, expect, it, vi } from "vitest";
import { browserViewStore, catalogViewStorePermissions } from "@/views/engine.ts";
import { sources, SOURCES } from "@/views/sources.ts";
import {
  CallerStore,
  EDITOR_ROLE,
  VIEW_STORE_SHARED_WRITER_ROLE,
  VIEW_STORE_SYSTEM_WRITER_ROLE,
  type CatalogCaller,
} from "./caller.ts";
import { createCatalogServices } from "./catalog.ts";
import {
  CONSOLE_CONFIG_PATH,
  DEFAULT_CONSOLE_CONFIG,
  loadConsoleConfig,
  REQUEST_TIMEOUT,
} from "@ahoo-wang/wow-console-kit";

function jsonResponse(status: number, body: string): Response {
  return new Response(body, {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

describe("loadConsoleConfig", () => {
  it("loads enabled viewStore config and normalizes trailing slashes", async () => {
    const fetchMock = vi.fn<typeof fetch>(async () =>
      jsonResponse(
        200,
        JSON.stringify({
          viewStore: { enabled: true, basePath: " /api/v1/ " },
        }),
      ),
    );
    const config = await loadConsoleConfig(fetchMock);
    expect(fetchMock).toHaveBeenCalledWith(CONSOLE_CONFIG_PATH, {
      cache: "no-store",
      headers: { Accept: "application/json" },
      signal: expect.any(AbortSignal),
    });
    expect(config).toEqual({
      viewStore: { enabled: true, basePath: "/api/v1" },
    });
  });

  it("loads disabled viewStore config and normalizes root slash to empty string", async () => {
    const fetchMock = vi.fn<typeof fetch>(async () =>
      jsonResponse(
        200,
        JSON.stringify({
          viewStore: { enabled: false, basePath: "/" },
        }),
      ),
    );
    await expect(loadConsoleConfig(fetchMock)).resolves.toEqual({
      viewStore: { enabled: false, basePath: "" },
    });
  });

  it("gives the default configuration on 404 alone", async () => {
    await expect(
      loadConsoleConfig(vi.fn(async () => new Response("no", { status: 404 }))),
    ).resolves.toEqual(DEFAULT_CONSOLE_CONFIG);
  });

  it.each([401, 403, 500, 502, 503])("fails on %i", async (status) => {
    await expect(
      loadConsoleConfig(vi.fn(async () => new Response("no", { status }))),
    ).rejects.toMatchObject({ failure: "status", status });
  });

  it("fails when the server cannot be reached", async () => {
    await expect(
      loadConsoleConfig(vi.fn(async () => Promise.reject(new Error("offline")))),
    ).rejects.toMatchObject({ failure: "unreachable" });
  });

  it.each([
    ["a page", "<html>sign in, secret</html>"],
    ["null", "null"],
    ["no view store", "{}"],
    ["enabled as text", '{"viewStore":{"enabled":"true","basePath":""}}'],
    ...["https://evil.example", "//evil.example", "/\\evil.example"].map(
      (basePath) => [
        `the base path ${basePath}`,
        JSON.stringify({ viewStore: { enabled: true, basePath } }),
      ],
    ),
  ])("fails on an unreadable body, quoting none of it: %s", async (_what, body) => {
    const error = await loadConsoleConfig(
      vi.fn(async () => jsonResponse(200, body)),
    ).catch((caught: unknown) => caught);
    expect(error).toMatchObject({
      failure: "unreadable",
      message: "GET /console-config.json: unreadable",
    });
    expect((error as Error).cause).toBeUndefined();
  });

  it("matches the shared cross-language same-origin paths fixture", async () => {
    const table = JSON.parse(
      readFileSync(
        resolve(
          import.meta.dirname,
          "../../../../../../edge/client/src/test/resources/same-origin-paths.json",
        ),
        "utf8",
      ),
    ) as {
      readonly cases: readonly {
        readonly what: string;
        readonly value: string;
        readonly allowed: boolean;
      }[];
    };
    expect(table.cases.length).toBeGreaterThan(0);
    for (const row of table.cases) {
      const body = JSON.stringify({
        viewStore: { enabled: true, basePath: row.value },
      });
      const reading = loadConsoleConfig(
        vi.fn(async () => jsonResponse(200, body)),
      );
      if (row.allowed) {
        await expect(reading, row.what).resolves.toEqual({
          viewStore: {
            enabled: true,
            basePath: row.value.replace(/\/+$/, ""),
          },
        });
      } else {
        await expect(reading, row.what).rejects.toMatchObject({
          failure: "unreadable",
          message: "GET /console-config.json: unreadable",
        });
      }
    }
    for (const rawControl of ["\n/api", "\t/api", "/api\r", "\u0000"]) {
      await expect(
        loadConsoleConfig(
          vi.fn(async () =>
            jsonResponse(
              200,
              JSON.stringify({
                viewStore: { enabled: true, basePath: rawControl },
              }),
            ),
          ),
        ),
        `raw control char ${JSON.stringify(rawControl)}`,
      ).rejects.toMatchObject({ failure: "unreadable" });
    }
  });

  it("gives up after the request timeout", async () => {
    // Vitest's fake timers do not drive AbortSignal.timeout.
    const limit = new AbortController();
    const timeout = vi
      .spyOn(AbortSignal, "timeout")
      .mockReturnValue(limit.signal);
    try {
      const read = loadConsoleConfig(
        vi.fn<typeof fetch>(
          (_input, init) =>
            new Promise((_resolve, reject) => {
              init?.signal?.addEventListener("abort", () =>
                reject(new DOMException("timed out", "TimeoutError")),
              );
            }),
        ),
      );
      limit.abort();
      await expect(read).rejects.toMatchObject({ failure: "timeout" });
      expect(timeout).toHaveBeenCalledWith(REQUEST_TIMEOUT);
    } finally {
      timeout.mockRestore();
    }
  });

  it("gives up when the response body stalls past the request timeout", async () => {
    const limit = new AbortController();
    const timeout = vi
      .spyOn(AbortSignal, "timeout")
      .mockReturnValue(limit.signal);
    try {
      const read = loadConsoleConfig(
        vi.fn<typeof fetch>(async (_input, init) => ({
          ok: true,
          status: 200,
          text: () =>
            new Promise<string>((_resolve, reject) => {
              init?.signal?.addEventListener("abort", () =>
                reject(new DOMException("timed out", "TimeoutError")),
              );
            }),
        }) as Response),
      );
      await Promise.resolve();
      limit.abort();
      await expect(read).rejects.toMatchObject({ failure: "timeout" });
    } finally {
      timeout.mockRestore();
    }
  });
});

describe("catalogViewStorePermissions", () => {
  it("derives shared, wording, and system write permissions from caller roles", () => {
    let caller: CatalogCaller | null = {
      user: "eve",
      tenant: "(platform)",
      roles: [EDITOR_ROLE],
    };
    const permissions = catalogViewStorePermissions(() => caller);

    const basic = permissions(SOURCES);
    expect(basic.createPersonal).toBe(true);
    expect(basic.createShared).toBe(false);
    expect(basic.editSystem).toBe(false);
    expect(basic.editDatasetWording).toBe(false);
    expect(basic.instance("v-1")).toEqual({
      save: true,
      rename: true,
      delete: true,
      changeAudience: false,
    });
    expect(basic.instance("system:all")).toEqual({
      save: false,
      rename: false,
      delete: false,
      changeAudience: false,
    });

    caller = {
      user: "eve",
      tenant: "(platform)",
      roles: [EDITOR_ROLE, VIEW_STORE_SHARED_WRITER_ROLE],
    };
    const shared = permissions(SOURCES);
    expect(shared.createShared).toBe(true);
    expect(shared.editDatasetWording).toBe(true);
    expect(shared.editSystem).toBe(false);
    expect(shared.instance("v-1").changeAudience).toBe(true);
    expect(shared.instance("system:all").changeAudience).toBe(false);

    caller = {
      user: "ada",
      tenant: "(platform)",
      roles: [EDITOR_ROLE, VIEW_STORE_SYSTEM_WRITER_ROLE],
    };
    const systemOnly = permissions(SOURCES);
    expect(systemOnly.createShared).toBe(false);
    expect(systemOnly.editDatasetWording).toBe(false);
    expect(systemOnly.editSystem).toBe(true);
  });

  it("offers no write of what others read to a caller whose token names no role, or to nobody (#9972)", () => {
    for (const caller of [
      { user: "vic", tenant: "(platform)", roles: [] },
      null,
    ]) {
      const permissions = catalogViewStorePermissions(() => caller)(SOURCES);
      expect(permissions.createPersonal).toBe(true);
      expect(permissions.createShared).toBe(false);
      expect(permissions.editSystem).toBe(false);
      expect(permissions.editDatasetWording).toBe(false);
      expect(permissions.instance("v-1")).toEqual({
        save: true,
        rename: true,
        delete: true,
        changeAudience: false,
      });
    }
  });
});

describe("catalog services viewStore wiring", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    localStorage.clear();
  });

  it("uses browserViewStore and no remote dataset wordings when viewStore is disabled", async () => {
    const urls: string[] = [];
    vi.stubGlobal(
      "fetch",
      vi.fn<typeof fetch>(async (input) => {
        const url = typeof input === "string" ? input : input.toString();
        urls.push(url);
        return jsonResponse(200, JSON.stringify({ datasets: [] }));
      }),
    );

    const services = createCatalogServices(
      new TokenStorage(),
      new CallerStore(null, new TokenStorage()),
      undefined,
      DEFAULT_CONSOLE_CONFIG,
    );
    await services.engine.list(SOURCES);
    await services.datasets.refresh();
    expect(urls.some((url) => url.includes("/view-store/"))).toBe(false);
    const permissions = services.engine.permissions(SOURCES);
    expect(permissions.local).toBe(true);
    expect(permissions.createPersonal).toBe(true);
    expect(permissions.createShared).toBe(false);
    expect(permissions.instance("personal:1").changeAudience).toBe(false);
    const shared = services.engine.create(SOURCES, {
      title: "Shared sources",
      audience: "shared",
      config: defaultRecordConfig(
        services.engine.definitions.get(SOURCES) as DataViewDefinition,
      ),
    });
    await expect(services.engine.save(shared)).rejects.toThrow();
  });

  it("wires WowViewStore and WowDatasetWordings with basePath when viewStore is enabled", async () => {
    const urls: string[] = [];
    vi.stubGlobal(
      "fetch",
      vi.fn<typeof fetch>(async (input) => {
        const url = typeof input === "string" ? input : input.toString();
        urls.push(url);
        if (url.endsWith("/wow/dataset")) {
          return jsonResponse(200, JSON.stringify({ datasets: [] }));
        }
        if (url.includes("/system-views")) {
          return jsonResponse(200, JSON.stringify({ views: [] }));
        }
        return jsonResponse(
          200,
          JSON.stringify({ list: [], nextCursor: null }),
        );
      }),
    );

    const tokens = new TokenStorage();
    const callers = new CallerStore(null, tokens);
    callers.set({
      user: "ada",
      tenant: "(platform)",
      roles: [EDITOR_ROLE, VIEW_STORE_SHARED_WRITER_ROLE],
    });
    const services = createCatalogServices(tokens, callers, undefined, {
      viewStore: { enabled: true, basePath: "/gw" },
    });

    await services.engine.list(SOURCES);
    await services.datasets.refresh();
    expect(urls.some((url) => url.startsWith("/gw/view-store/"))).toBe(true);
    expect(
      urls.some((url) =>
        url.startsWith("/gw/view-store/dataset_wording/snapshot/query"),
      ),
    ).toBe(true);
  });

  it("isolates browserViewStore saved views per caller and clears state on sign-out", async () => {
    // The directory's answer and a page of sources in one: a save runs the
    // view's query first.
    vi.stubGlobal(
      "fetch",
      vi.fn<typeof fetch>(async () =>
        jsonResponse(200, JSON.stringify({ datasets: [], list: [], total: 0 })),
      ),
    );
    const tokens = new TokenStorage();
    const callers = new CallerStore(null, tokens);
    callers.set({
      user: "alice",
      tenant: "(platform)",
      roles: [EDITOR_ROLE],
    });
    const services = createCatalogServices(
      tokens,
      callers,
      undefined,
      DEFAULT_CONSOLE_CONFIG,
    );

    const def = services.engine.definitions.get(SOURCES) as DataViewDefinition;
    const aliceDraft = services.engine.create(SOURCES, {
      title: "Alice Private View",
      audience: "personal",
      config: defaultRecordConfig(def),
    });
    await services.engine.save(aliceDraft);
    expect(
      (await services.engine.list(SOURCES)).items.map((item) => item.title),
    ).toContain("Alice Private View");

    // Switching to Bob isolates saved views: Bob does not see Alice's personal view.
    callers.set({
      user: "bob",
      tenant: "(platform)",
      roles: [EDITOR_ROLE],
    });
    expect(
      (await services.engine.list(SOURCES)).items.map((item) => item.title),
    ).not.toContain("Alice Private View");

    // Signing out clears visibility of any prior caller's views.
    callers.set(null);
    expect(
      (await services.engine.list(SOURCES)).items.map((item) => item.title),
    ).not.toContain("Alice Private View");

    // They are kept for Alice, including when her roles change.
    callers.set({
      user: "alice",
      tenant: "(platform)",
      roles: [EDITOR_ROLE, VIEW_STORE_SHARED_WRITER_ROLE],
    });
    expect(
      (await services.engine.list(SOURCES)).items.map((item) => item.title),
    ).toContain("Alice Private View");
  });

  it.each([
    ["nobody is signed in", () => null],
    ["there is no caller to ask", undefined],
  ])("keeps browser views for the page alone while %s", async (_when, caller) => {
    const store = browserViewStore(caller);
    expect(store.local).toBe(true);
    const input = {
      definitionId: SOURCES,
      title: "Draft",
      scope: "personal" as const,
      config: defaultRecordConfig(sources),
    };
    const made = await store.create(input, { requestId: "r1" });
    const saved = await store.save(made.id, made.config, made.revision, {
      requestId: "r2",
    });
    const renamed = await store.rename(saved.id, "Kept", saved.revision, {
      requestId: "r3",
    });
    expect((await store.get(renamed.id)).title).toBe("Kept");
    const preferences = await store.setPreferences(
      SOURCES,
      {
        ...(await store.getPreferences(SOURCES)),
        defaultInstanceId: renamed.id,
      },
      { requestId: "r4" },
    );
    expect(preferences.defaultInstanceId).toBe(renamed.id);
    await store.delete(renamed.id, renamed.revision, { requestId: "r5" });
    expect((await store.list(SOURCES)).items).toEqual([]);
    expect(localStorage).toHaveLength(0);

    await store.create(input, { requestId: "r6" });
    store.forgetCaller?.();
    expect((await store.list(SOURCES)).items).toEqual([]);
  });
});
