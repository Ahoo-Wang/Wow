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
import { CallerStore, type OpsCaller } from "./caller.ts";
import { noRefresh } from "@ahoo-wang/wow-console-kit";
import { createOpsServices } from "./ops.ts";
import { accessToken } from "@ahoo-wang/wow-console-kit/testing";
import { DevelopmentCallerHeaders } from "@ahoo-wang/wow-client";

/** The ops service, answering every request with `status` (and `body`). */
function service(
  status: number,
  body = status === 200 ? '{"list":[],"limited":false}' : "{}",
) {
  const fetch = vi.fn<(url: string, init: RequestInit) => Promise<Response>>(
    async () =>
      new Response(body, {
        status,
        headers: {
          "Content-Type":
            status === 200 ? "application/json" : "application/problem+json",
        },
      }),
  );
  vi.stubGlobal("fetch", fetch);
  return fetch;
}

/** CoSec's answer to a refused token: its problem of type `slug`. */
function cosecProblem(slug: string): string {
  return JSON.stringify({
    type: `https://cosec.ahoo.me/problems/${slug}`,
    title: slug,
    status: 401,
    code: slug.toUpperCase().replaceAll("-", "_"),
    requestId: "r-1",
  });
}

function sent(fetch: ReturnType<typeof service>): Record<string, string> {
  return (fetch.mock.calls[0][1].headers ?? {}) as Record<string, string>;
}

const VIEWER: OpsCaller = { user: "victor", tenant: "(platform)", roles: [] };

describe("the ops services", () => {
  it("has the engine forget one caller's reads and writes when another signs in", () => {
    const callers = new CallerStore(null);
    const { engine } = createOpsServices(new TokenStorage(), callers);
    const forget = vi.spyOn(engine, "forgetCaller");
    callers.set({ user: "alice", tenant: "(0)", roles: [] });
    callers.set({ user: "bob", tenant: "(0)", roles: [] });
    expect(forget).toHaveBeenCalledTimes(2);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    localStorage.clear();
  });

  it("send the CoSec token signed in, and no CoSec-App-Id: the app is the token's", async () => {
    const fetch = service(200);
    const tokens = new TokenStorage();
    const callers = new CallerStore(null, tokens);
    const services = createOpsServices(tokens, callers);
    const token = accessToken({ sub: "alice" });
    callers.signIn(token);
    await services.history("p-1");
    expect(sent(fetch)).toMatchObject({ Authorization: `Bearer ${token}` });
    expect(Object.keys(sent(fetch)).map((it) => it.toLowerCase())).not.toContain(
      "cosec-app-id",
    );
    expect(sent(fetch)).not.toHaveProperty(DevelopmentCallerHeaders.USER);
  });

  it("sign the console out when the service refuses its token", async () => {
    service(401);
    const tokens = new TokenStorage();
    const callers = new CallerStore(null, tokens);
    const services = createOpsServices(tokens, callers);
    callers.signIn(accessToken({ sub: "alice" }));
    await expect(services.history("p-1")).rejects.toThrow();
    expect(callers.get()).toBeNull();
    expect(tokens.authenticated).toBe(false);
    // The sign-in page says why: a token still valid was refused.
    expect(callers.signedOut()).toBe("refused");
    // Naming a caller again clears it.
    callers.set(VIEWER);
    expect(callers.signedOut()).toBeNull();
  });

  it.each(["token-expired", "token-invalid", "token-revoked", "unauthorized"])(
    "sign the console out on CoSec's 401 %s, without refreshing the token",
    async (slug) => {
      const fetch = service(401, cosecProblem(slug));
      const refresh = vi.spyOn(noRefresh, "refresh");
      const tokens = new TokenStorage();
      const callers = new CallerStore(null, tokens);
      const services = createOpsServices(tokens, callers);
      callers.signIn(accessToken({ sub: "alice" }));
      await expect(services.history("p-1")).rejects.toThrow();
      expect(callers.get()).toBeNull();
      expect(tokens.get()).toBeNull();
      expect(callers.signedOut()).toBe("refused");
      // The CoSec client answers a `token-expired` on a token still valid
      // here with a refresh, and keeps the session when it fails other than
      // with a 401: the console signs out before it gets that far.
      expect(refresh).not.toHaveBeenCalled();
      expect(fetch).toHaveBeenCalledTimes(1);
    },
  );

  it("say a token that ran out was refused for that", async () => {
    service(401);
    const tokens = new TokenStorage();
    const callers = new CallerStore(null, tokens);
    const services = createOpsServices(tokens, callers);
    const now = Date.now();
    callers.signIn(accessToken({ sub: "alice" }, Math.floor(now / 1000) + 60));
    vi.useFakeTimers({ now: now + 120_000, toFake: ["Date"] });
    try {
      await expect(services.history("p-1")).rejects.toThrow();
    } finally {
      vi.useRealTimers();
    }
    expect(callers.get()).toBeNull();
    expect(callers.signedOut()).toBe("expired");
  });

  it("sign out a caller of headers the service refuses: a deployment reads none", async () => {
    const fetch = service(401);
    const callers = new CallerStore(null, new TokenStorage());
    const services = createOpsServices(undefined, callers);
    callers.set(VIEWER);
    await expect(services.history("p-1")).rejects.toThrow();
    expect(sent(fetch)).toMatchObject({
      [DevelopmentCallerHeaders.USER]: "victor",
    });
    // Ten panels saying "no credentials accepted here" under a caller
    // still shown as signed in told the operator nothing.
    expect(callers.get()).toBeNull();
    expect(callers.signedOut()).toBe("headers-refused");
  });

  it("refresh no token: the operator signs in again", async () => {
    await expect(
      noRefresh.refresh({ accessToken: "a", refreshToken: "a" }),
    ).rejects.toThrow("sign in again");
  });
});
