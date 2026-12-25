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
  REQUEST_TIMEOUT,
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
