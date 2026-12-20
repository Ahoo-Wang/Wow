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
import { afterEach, describe, expect, it, vi } from "vitest";
import { OVERVIEW } from "@/views/overview.ts";
import { PARKED } from "@/views/parked.ts";
import { opsViewStorePermissions } from "@/views/engine.ts";
import {
  CallerStore,
  OPERATOR_ROLE,
  VIEW_STORE_SHARED_WRITER_ROLE,
  VIEW_STORE_SYSTEM_WRITER_ROLE,
  type OpsCaller,
} from "./caller.ts";
import {
  CONSOLE_CONFIG_PATH,
  DEFAULT_CONSOLE_CONFIG,
  loadConsoleConfig,
} from "@ahoo-wang/wow-console-kit";
import { createOpsServices } from "./ops.ts";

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
      loadConsoleConfig(vi.fn(async () => jsonResponse(200, JSON.stringify(null)))),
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

describe("opsViewStorePermissions", () => {
  it("gates shared and system writes by view-store roles and keeps overview non-creatable", () => {
    let caller: OpsCaller | null = {
      user: "alice",
      tenant: "(platform)",
      roles: [OPERATOR_ROLE],
    };
    const permissions = opsViewStorePermissions(() => caller);

    const basicParked = permissions(PARKED);
    expect(basicParked.createPersonal).toBe(true);
    expect(basicParked.createShared).toBe(false);
    expect(basicParked.editSystem).toBe(false);
    expect(basicParked.instance("v-1")).toEqual({
      save: true,
      rename: true,
      delete: true,
      changeAudience: false,
    });
    expect(basicParked.instance("system:needs-attention")).toEqual({
      save: false,
      rename: false,
      delete: false,
      changeAudience: false,
    });

    const basicOverview = permissions(OVERVIEW);
    expect(basicOverview.createPersonal).toBe(false);
    expect(basicOverview.createShared).toBe(false);
    expect(basicOverview.editSystem).toBe(false);

    caller = {
      user: "alice",
      tenant: "(platform)",
      roles: [OPERATOR_ROLE, VIEW_STORE_SHARED_WRITER_ROLE],
    };
    const sharedParked = permissions(PARKED);
    expect(sharedParked.createPersonal).toBe(true);
    expect(sharedParked.createShared).toBe(true);
    expect(sharedParked.editSystem).toBe(false);
    expect(sharedParked.instance("v-1").changeAudience).toBe(true);
    expect(sharedParked.instance("system:needs-attention").changeAudience).toBe(
      false,
    );
    expect(permissions(OVERVIEW).createShared).toBe(false);

    caller = {
      user: "alice",
      tenant: "(platform)",
      roles: [
        OPERATOR_ROLE,
        VIEW_STORE_SHARED_WRITER_ROLE,
        VIEW_STORE_SYSTEM_WRITER_ROLE,
      ],
    };
    const adminParked = permissions(PARKED);
    expect(adminParked.editSystem).toBe(true);
    expect(permissions(OVERVIEW).editSystem).toBe(false);
  });
});

describe("ops services viewStore wiring", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    localStorage.clear();
  });

  it("uses local browserViewStore when viewStore is disabled", () => {
    const services = createOpsServices(
      new TokenStorage(),
      new CallerStore(null, new TokenStorage()),
      undefined,
      DEFAULT_CONSOLE_CONFIG,
    );
    expect(services.engine.permissions(PARKED).local).toBe(true);
    expect(services.engine.permissions(PARKED).createShared).toBe(false);
  });

  it("wires WowViewStore with configured basePath when viewStore is enabled", async () => {
    const urls: string[] = [];
    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = typeof input === "string" ? input : input.toString();
      urls.push(url);
      if (url.includes("/system-views")) {
        return jsonResponse(200, JSON.stringify({ views: [] }));
      }
      return jsonResponse(
        200,
        JSON.stringify({ list: [], nextCursor: null }),
      );
    });
    vi.stubGlobal("fetch", fetchMock);

    const tokens = new TokenStorage();
    const callers = new CallerStore(null, tokens);
    callers.set({
      user: "alice",
      tenant: "(platform)",
      roles: [OPERATOR_ROLE, VIEW_STORE_SHARED_WRITER_ROLE],
    });
    const services = createOpsServices(tokens, callers, undefined, {
      viewStore: { enabled: true, basePath: "/gw" },
    });

    expect(services.engine.permissions(PARKED).local).toBeUndefined();
    expect(services.engine.permissions(PARKED).createShared).toBe(true);
    await services.engine.list(PARKED);
    expect(urls.some((url) => url.startsWith("/gw/view-store/"))).toBe(true);
  });
});
