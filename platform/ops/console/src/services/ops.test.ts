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
import { afterEach, describe, expect, it, vi } from "vitest";
import { CallerStore, type OpsCaller } from "./caller.ts";
import { noRefresh, REQUEST_TIMEOUT } from "@ahoo-wang/wow-console-kit";
import { createOpsServices } from "./ops.ts";
import { accessToken } from "@ahoo-wang/wow-console-kit/testing";
import { DevelopmentCallerHeaders, WowHeaders } from "@ahoo-wang/wow-client";
import { commandResultOf } from "@ahoo-wang/wow-client/testing";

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

  it("wait for an answer no longer than the request timeout", () => {
    const { fetcher } = createOpsServices(new TokenStorage(), new CallerStore(null));
    expect(fetcher.timeout).toBe(REQUEST_TIMEOUT);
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

  it("signs out on an expired single sign-on pair without wiping its refresh token, and resumes once renewed", async () => {
    const fetch = service(200);
    const now = Date.now();
    const expiredAccess = accessToken(
      { sub: "alice" },
      Math.floor(now / 1000) + 60,
    );
    const validRefresh = accessToken(
      { sub: "alice" },
      Math.floor(now / 1000) + 3600,
    );
    const tokens = new TokenStorage();
    tokens.signIn({ accessToken: expiredAccess, refreshToken: validRefresh });
    const callers = new CallerStore(null, tokens);
    const services = createOpsServices(tokens, callers);
    expect(callers.get()?.user).toBe("alice");
    vi.useFakeTimers({ now: now + 120_000, toFake: ["Date"] });
    try {
      await expect(services.history("p-1")).rejects.toThrow();
      expect(fetch).not.toHaveBeenCalled();
      // Preserve the shared SSO pair so a sibling CoSec app can still refresh it.
      expect(tokens.get()?.refresh.token).toBe(validRefresh);
      expect(callers.get()).toBeNull();
      expect(callers.signedOut()).toBe("expired");

      // Once a sibling CoSec front end renews the pair, the console signs back in.
      const renewedAccess = accessToken(
        { sub: "alice" },
        Math.floor((now + 120_000) / 1000) + 600,
      );
      const siblingApp = new TokenStorage();
      try {
        siblingApp.signIn({
          accessToken: renewedAccess,
          refreshToken: validRefresh,
        });
        await vi.waitFor(() => expect(callers.get()?.user).toBe("alice"));
        expect(callers.signedOut()).toBeNull();
      } finally {
        siblingApp.destroy();
      }
    } finally {
      vi.useRealTimers();
      tokens.destroy();
    }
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

  it.each(["plain", "token-expired", "token-revoked"])(
    "keep the next caller signed in when an earlier caller's request answers 401 (%s, #10137)",
    async (kind) => {
      let answer!: (response: Response) => void;
      const fetch = vi.fn<(url: string, init: RequestInit) => Promise<Response>>(
        () => new Promise<Response>((resolve) => { answer = resolve; }),
      );
      vi.stubGlobal("fetch", fetch);
      const tokens = new TokenStorage();
      const callers = new CallerStore(null, tokens);
      const services = createOpsServices(tokens, callers);
      const aliceToken = accessToken({ sub: "alice" });
      const bobToken = accessToken({ sub: "bob" });
      callers.signIn(aliceToken);
      const pending = services.history("p-1");
      await vi.waitFor(() => expect(fetch).toHaveBeenCalledTimes(1));
      expect(sent(fetch)).toMatchObject({ Authorization: `Bearer ${aliceToken}` });
      // Another caller signs in before alice's request comes back 401.
      callers.signIn(bobToken);
      answer(
        new Response(kind === "plain" ? "{}" : cosecProblem(kind), {
          status: 401,
          headers: { "Content-Type": "application/problem+json" },
        }),
      );
      await expect(pending).rejects.toThrow();
      // Bob stays signed in, no "refused" banner, and alice's request is never replayed as bob.
      expect(callers.get()).toMatchObject({ user: "bob", via: "cosec" });
      expect(tokens.get()?.access.token).toBe(bobToken);
      expect(callers.signedOut()).toBeNull();
      expect(fetch).toHaveBeenCalledTimes(1);
    },
  );

  it("keep a renewed token or switched caller signed in when an earlier 401 arrives (#10137)", async () => {
    let answer!: (response: Response) => void;
    const fetch = vi.fn<(url: string, init: RequestInit) => Promise<Response>>(
      () => new Promise<Response>((resolve) => { answer = resolve; }),
    );
    vi.stubGlobal("fetch", fetch);
    const tokens = new TokenStorage();
    const callers = new CallerStore(null, tokens);
    const services = createOpsServices(tokens, callers);
    // 1. Same user renews token while an older token's request is in flight.
    const now = Math.floor(Date.now() / 1000);
    const oldToken = accessToken({ sub: "alice" }, now + 300);
    const newToken = accessToken({ sub: "alice" }, now + 900);
    callers.signIn(oldToken);
    const first = services.history("p-1");
    await vi.waitFor(() => expect(fetch).toHaveBeenCalledTimes(1));
    callers.signIn(newToken);
    answer(new Response("{}", { status: 401 }));
    await expect(first).rejects.toThrow();
    expect(tokens.get()?.access.token).toBe(newToken);
    expect(callers.signedOut()).toBeNull();

    // 2. Late 401 for a headers caller does not sign out a CoSec caller (or another headers caller).
    callers.set(VIEWER);
    const second = services.history("p-2");
    await vi.waitFor(() => expect(fetch).toHaveBeenCalledTimes(2));
    callers.signIn(newToken);
    answer(new Response("{}", { status: 401 }));
    await expect(second).rejects.toThrow();
    expect(callers.get()).toMatchObject({ user: "alice", via: "cosec" });
    expect(callers.signedOut()).toBeNull();

    // 3. Late 401 for an unauthenticated request does not sign out whoever signed in after.
    callers.set(null);
    const third = services.history("p-3");
    await vi.waitFor(() => expect(fetch).toHaveBeenCalledTimes(3));
    callers.set(VIEWER);
    answer(new Response("{}", { status: 401 }));
    await expect(third).rejects.toThrow();
    expect(callers.get()).toEqual(VIEWER);
    expect(callers.signedOut()).toBeNull();
  });

  it("align the caller and request credentials during another tab's sign-in broadcast (#10137)", async () => {
    const fetch = service(200);
    const tokens = new TokenStorage();
    const callers = new CallerStore(localStorage, tokens);
    const services = createOpsServices(tokens, callers);
    callers.set(VIEWER);
    const bobToken = accessToken({ sub: "bob" });
    // Intercept immediately after KeyStorage updates its cache, before CallerStore's listener runs.
    let callerDuringGap: OpsCaller | null = null;
    let requestDuringGap: Promise<unknown> | null = null;
    tokens.addListener({
      name: "probe-between-cache-and-caller",
      order: -Number.MAX_SAFE_INTEGER,
      handle: () => {
        if (tokens.get()?.access.token !== bobToken) return;
        callerDuringGap = callers.get();
        requestDuringGap = services.history("p-1");
      },
    });
    const otherTab = new TokenStorage();
    otherTab.signIn({ accessToken: bobToken, refreshToken: bobToken });
    await vi.waitFor(() => expect(requestDuringGap).not.toBeNull());
    await requestDuringGap;
    expect(callerDuringGap).toMatchObject({ user: "bob", via: "cosec" });
    expect(sent(fetch)).toMatchObject({ Authorization: `Bearer ${bobToken}` });
    expect(sent(fetch)).not.toHaveProperty(DevelopmentCallerHeaders.USER);
  });

  it("signs out cleanly within earlyPeriod while preserving a shared refresh token on request and 401 paths", async () => {
    const fetch = service(200);
    const now = Date.now();
    const access = accessToken(
      { sub: "alice" },
      Math.floor(now / 1000) + 90,
    );
    const refresh = accessToken(
      { sub: "alice" },
      Math.floor(now / 1000) + 3600,
    );
    const tokens = new TokenStorage({ earlyPeriod: 60 });
    tokens.signIn({ accessToken: access, refreshToken: refresh });
    const callers = new CallerStore(null, tokens);
    const services = createOpsServices(tokens, callers);
    expect(callers.get()?.user).toBe("alice");

    // Advance into the earlyPeriod window (before raw exp, after exp - earlyPeriod).
    vi.useFakeTimers({ now: now + 40_000, toFake: ["Date"] });
    try {
      await expect(services.history("p-1")).rejects.toThrow();
      expect(fetch).not.toHaveBeenCalled();
      expect(callers.get()).toBeNull();
      expect(callers.signedOut()).toBe("expired");
      expect(tokens.get()?.refresh.token).toBe(refresh);
    } finally {
      vi.useRealTimers();
      tokens.destroy();
    }
  });

  it("preserves a shared refresh token when a 401 arrives for an access token inside earlyPeriod", async () => {
    let answer!: (response: Response) => void;
    const fetch = vi.fn<(url: string, init: RequestInit) => Promise<Response>>(
      () =>
        new Promise<Response>((resolve) => {
          answer = resolve;
        }),
    );
    vi.stubGlobal("fetch", fetch);
    const now = Date.now();
    const access = accessToken(
      { sub: "alice" },
      Math.floor(now / 1000) + 90,
    );
    const refresh = accessToken(
      { sub: "alice" },
      Math.floor(now / 1000) + 3600,
    );
    const tokens = new TokenStorage({ earlyPeriod: 60 });
    tokens.signIn({ accessToken: access, refreshToken: refresh });
    const callers = new CallerStore(null, tokens);
    const services = createOpsServices(tokens, callers);

    // Start request while token is still valid, then expire via earlyPeriod before 401 lands.
    const pending = services.history("p-1");
    await vi.waitFor(() => expect(fetch).toHaveBeenCalledTimes(1));
    vi.useFakeTimers({ now: now + 40_000, toFake: ["Date"] });
    try {
      answer(new Response(cosecProblem("token-expired"), { status: 401 }));
      await expect(pending).rejects.toThrow();
      expect(callers.get()).toBeNull();
      expect(callers.signedOut()).toBe("expired");
      expect(tokens.get()?.refresh.token).toBe(refresh);
    } finally {
      vi.useRealTimers();
      tokens.destroy();
    }
  });

  it("preserves an expired refreshable SSO token when a headers caller is refused or bad token signIn fails", async () => {
    const now = Date.now();
    const expiredAccess = accessToken(
      { sub: "sso-user" },
      Math.floor(now / 1000) - 60,
    );
    const validRefresh = accessToken(
      { sub: "sso-user" },
      Math.floor(now / 1000) + 3600,
    );
    const tokens = new TokenStorage();
    tokens.signIn({ accessToken: expiredAccess, refreshToken: validRefresh });
    localStorage.setItem(
      "wow-ops-console.caller",
      JSON.stringify(VIEWER),
    );
    const callers = new CallerStore(localStorage, tokens);
    try {
      expect(callers.get()).toEqual(VIEWER);
      expect(callers.signIn("not-a-token")).toBe(false);
      expect(callers.signIn(expiredAccess)).toBe(false);
      expect(tokens.get()?.refresh.token).toBe(validRefresh);

      callers.refused();
      expect(callers.get()).toBeNull();
      expect(callers.signedOut()).toBe("headers-refused");
      expect(tokens.get()?.refresh.token).toBe(validRefresh);
    } finally {
      tokens.destroy();
    }
  });

  /** A single sign-on pair whose access token has expired and whose refresh token is live. */
  function expiredPair() {
    const now = Math.floor(Date.now() / 1000);
    return {
      accessToken: accessToken({ sub: "sso-user" }, now - 60),
      refreshToken: accessToken({ sub: "sso-user" }, now + 3600),
    };
  }

  it("signs out a caller of headers whose requests a stored expired pair stops, and keeps the pair", async () => {
    const fetch = service(200);
    const tokens = new TokenStorage();
    const pair = expiredPair();
    tokens.signIn(pair);
    localStorage.setItem("wow-ops-console.caller", JSON.stringify(VIEWER));
    const callers = new CallerStore(localStorage, tokens);
    const services = createOpsServices(tokens, callers);
    const listener = vi.fn();
    callers.subscribe(listener);
    try {
      expect(callers.get()).toEqual(VIEWER);
      await expect(services.history("p-1")).rejects.toThrow("expired");
      expect(fetch).not.toHaveBeenCalled();
      // Not a caller still shown as signed in, none of whose requests leaves.
      expect(callers.get()).toBeNull();
      expect(callers.signedOut()).toBe("expired");
      expect(listener).toHaveBeenCalledTimes(1);
      expect(tokens.get()?.token).toEqual(pair);
      // Naming the caller again ends the pair, and its requests leave.
      callers.set(VIEWER);
      await services.history("p-1");
      expect(sent(fetch)).toMatchObject({
        [DevelopmentCallerHeaders.USER]: "victor",
      });
      expect(sent(fetch)).not.toHaveProperty("Authorization");
    } finally {
      tokens.destroy();
    }
  });

  it("signs out a refused caller of headers whose request also carried an expired pasted token", async () => {
    service(401);
    const tokens = new TokenStorage();
    const pasted = accessToken({ sub: "bob" }, Math.floor(Date.now() / 1000) - 60);
    tokens.signIn({ accessToken: pasted, refreshToken: pasted });
    localStorage.setItem("wow-ops-console.caller", JSON.stringify(VIEWER));
    const callers = new CallerStore(localStorage, tokens);
    const services = createOpsServices(tokens, callers);
    try {
      expect(callers.get()).toEqual(VIEWER);
      await expect(services.history("p-1")).rejects.toThrow();
      expect(callers.get()).toBeNull();
      expect(callers.signedOut()).toBe("headers-refused");
      expect(tokens.get()?.access.token).toBe(pasted);
    } finally {
      tokens.destroy();
    }
  });

  it("sends a request that brings its own Authorization past an expired pair", async () => {
    const fetch = service(200);
    const tokens = new TokenStorage();
    const pair = expiredPair();
    tokens.signIn(pair);
    const services = createOpsServices(tokens, new CallerStore(null, tokens));
    try {
      await services.fetcher.get("/ops/own", {
        headers: { authorization: "Bearer own" },
      });
      expect(sent(fetch)).toMatchObject({ authorization: "Bearer own" });
      expect(sent(fetch)).not.toHaveProperty("Authorization");
      expect(tokens.get()?.token).toEqual(pair);
    } finally {
      tokens.destroy();
    }
  });

  it("drops a pasted token refused inside earlyPeriod, as one that expired", async () => {
    service(401);
    const now = Date.now();
    const tokens = new TokenStorage({ earlyPeriod: 60 });
    const callers = new CallerStore(null, tokens);
    const services = createOpsServices(tokens, callers);
    callers.signIn(accessToken({ sub: "alice" }, Math.floor(now / 1000) + 90));
    vi.useFakeTimers({ now: now + 40_000, toFake: ["Date"] });
    try {
      await expect(services.history("p-1")).rejects.toThrow();
      expect(callers.get()).toBeNull();
      expect(callers.signedOut()).toBe("expired");
      expect(tokens.get()).toBeNull();
    } finally {
      vi.useRealTimers();
      tokens.destroy();
    }
  });

  it("isolates kept command request ids per caller in createOpsServices while letting the same caller reuse after a lost answer", async () => {
    const entryId = "payment-service:Saga.onEvent:eshop-payment.payment:(0):p-1";
    const sentIds: Array<{ user: string | null; requestId: string | null }> = [];
    let attempt = 0;
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const request = new Request(input, init);
        sentIds.push({
          user: request.headers.get(DevelopmentCallerHeaders.USER),
          requestId: request.headers.get(WowHeaders.REQUEST_ID),
        });
        attempt += 1;
        if (attempt === 1) {
          return new Response(
            JSON.stringify({
              type: "about:blank",
              title: "Bad Gateway",
              status: 502,
            }),
            { status: 502, headers: { "Content-Type": "application/problem+json" } },
          );
        }
        return new Response(
          JSON.stringify(
            commandResultOf({
              type: { context: "ops", name: "parked" },
              tenantId: "(0)",
              id: entryId,
            }),
          ),
          { status: 200, headers: { "Content-Type": "application/json" } },
        );
      }),
    );

    const callers = new CallerStore(null);
    const services = createOpsServices(
      new TokenStorage(),
      callers,
      // `Request` above reads absolute URLs only.
      new Fetcher({ baseURL: "http://ops.test" }),
    );

    callers.set({ user: "alice", tenant: "(0)", roles: ["ops.operator"] });
    await services.commands.retry(entryId, undefined, "1").catch(() => {});

    // Bob issues the exact same command: must get a new request id, not Alice's.
    callers.set({ user: "bob", tenant: "(0)", roles: ["ops.operator"] });
    await services.commands.retry(entryId, undefined, "1");

    // Alice signs back in and retries: must still reuse Alice's kept request id.
    callers.set({ user: "alice", tenant: "(0)", roles: ["ops.operator"] });
    await services.commands.retry(entryId, undefined, "1");

    expect(sentIds).toHaveLength(3);
    expect(sentIds[0].user).toBe("alice");
    expect(sentIds[1].user).toBe("bob");
    expect(sentIds[2].user).toBe("alice");
    expect(sentIds[1].requestId).not.toBe(sentIds[0].requestId);
    expect(sentIds[2].requestId).toBe(sentIds[0].requestId);
  });
});
