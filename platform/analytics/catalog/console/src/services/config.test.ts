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
import {
  defaultRecordConfig,
  type DataViewDefinition,
} from "@ahoo-wang/wow-view-engine";
import { afterEach, describe, expect, it, vi } from "vitest";
import { catalogViewStorePermissions } from "@/views/engine.ts";
import { SOURCES } from "@/views/sources.ts";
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
} from "./config.ts";
import type { CatalogSettings } from "./settings.ts";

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

  it("falls back to default config on 404, network error, malformed JSON, or external basePath", async () => {
    await expect(
      loadConsoleConfig(vi.fn(async () => new Response("Not Found", { status: 404 }))),
    ).resolves.toEqual(DEFAULT_CONSOLE_CONFIG);

    await expect(
      loadConsoleConfig(vi.fn(async () => Promise.reject(new Error("offline")))),
    ).resolves.toEqual(DEFAULT_CONSOLE_CONFIG);

    await expect(
      loadConsoleConfig(vi.fn(async () => jsonResponse(200, "{not-json"))),
    ).resolves.toEqual(DEFAULT_CONSOLE_CONFIG);

    await expect(
      loadConsoleConfig(
        vi.fn(async () =>
          jsonResponse(
            200,
            JSON.stringify({
              viewStore: { enabled: true, basePath: "https://evil.example" },
            }),
          ),
        ),
      ),
    ).resolves.toEqual(DEFAULT_CONSOLE_CONFIG);

    await expect(
      loadConsoleConfig(
        vi.fn(async () =>
          jsonResponse(
            200,
            JSON.stringify({
              viewStore: { enabled: true, basePath: "//evil.example" },
            }),
          ),
        ),
      ),
    ).resolves.toEqual(DEFAULT_CONSOLE_CONFIG);

    await expect(
      loadConsoleConfig(
        vi.fn(async () =>
          jsonResponse(
            200,
            JSON.stringify({
              viewStore: { enabled: true, basePath: "/\\evil.example" },
            }),
          ),
        ),
      ),
    ).resolves.toEqual(DEFAULT_CONSOLE_CONFIG);
  });
});

describe("catalogViewStorePermissions", () => {
  const baseSettings: CatalogSettings = {
    connection: "default",
    requireSourceApproval: false,
    requirePublicationApproval: false,
    rolesDecide: true,
  };

  it("derives shared, wording, and system write permissions from caller roles when rolesDecide is true", () => {
    let caller: CatalogCaller | null = {
      user: "eve",
      tenant: "(platform)",
      roles: [EDITOR_ROLE],
    };
    const permissions = catalogViewStorePermissions(
      () => caller,
      () => baseSettings,
    );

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

  it("leaves UI permissive when rolesDecide is false or settings are not loaded", () => {
    const caller: CatalogCaller = {
      user: "vic",
      tenant: "(platform)",
      roles: [],
    };
    for (const settings of [
      { ...baseSettings, rolesDecide: false },
      null,
    ] as const) {
      const permissions = catalogViewStorePermissions(
        () => caller,
        () => settings,
      )(SOURCES);
      expect(permissions.createPersonal).toBe(true);
      expect(permissions.createShared).toBe(true);
      expect(permissions.editSystem).toBe(true);
      expect(permissions.editDatasetWording).toBe(true);
      expect(permissions.instance("v-1")).toEqual({
        save: true,
        rename: true,
        delete: true,
        changeAudience: true,
      });
      expect(permissions.instance("system:all")).toEqual({
        save: false,
        rename: false,
        delete: false,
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
});
