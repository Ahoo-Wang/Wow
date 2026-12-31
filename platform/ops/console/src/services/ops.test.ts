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

import {
  AUTHORIZATION_REQUEST_INTERCEPTOR_ORDER,
  TokenStorage,
} from "@ahoo-wang/cosec-fetcher";
import { Fetcher } from "@ahoo-wang/fetcher";
import { afterEach, describe, expect, it, vi } from "vitest";
import { CallerStore, type OpsCaller } from "./caller.ts";
import {
  isUnknownOutcome,
  noRefresh,
  REQUEST_TIMEOUT,
} from "@ahoo-wang/wow-console-kit";
import { CallerChangedError } from "@/views/parkedCommands.ts";
import { createOpsServices } from "./ops.ts";
import { accessToken } from "@ahoo-wang/wow-console-kit/testing";
import {
  DevelopmentCallerHeaders,
  isWowRequestError,
  WowHeaders,
  WowRequestError,
} from "@ahoo-wang/wow-client";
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

/** The refusal to send that `error` came from, if it did. */
function unsent(error: unknown): WowRequestError | undefined {
  let at = error;
  while (at instanceof Error) {
    if (isWowRequestError(at)) return at;
    at = at.cause;
  }
  return undefined;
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
    // Else the probe asks again on a sign-in of a later test.
    otherTab.destroy();
    tokens.destroy();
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

  it("stops concurrent topology removals when A's token expires and another tab stored B's without a broadcast", async () => {
    const fetch = service(200, "{}");
    const now = Date.now();
    const seconds = Math.floor(now / 1000);
    const pairA = {
      accessToken: accessToken({ sub: "alice", tenantId: "t1" }, seconds + 60),
      refreshToken: accessToken(
        { sub: "alice", tenantId: "t1" },
        seconds + 3600,
      ),
    };
    const tokenB = accessToken({ sub: "bob", tenantId: "t1" }, seconds + 3600);
    const tokens = new TokenStorage();
    tokens.signIn(pairA);
    const callers = new CallerStore(null, tokens);
    const services = createOpsServices(tokens, callers);
    expect(callers.get()).toMatchObject({ user: "alice", tenant: "t1" });

    // Store B's token in localStorage without notifying this tab's TokenStorage cache.
    const raw = JSON.parse(localStorage.getItem(tokens.key)!) as Record<
      string,
      unknown
    >;
    localStorage.setItem(
      tokens.key,
      JSON.stringify({ ...raw, accessToken: tokenB, refreshToken: tokenB }),
    );

    vi.useFakeTimers({ now: now + 120_000, toFake: ["Date"] });
    try {
      const [first, second] = await Promise.allSettled([
        services.topology.remove("orders"),
        services.topology.remove("billing"),
      ]);
      expect(first.status).toBe("rejected");
      expect(second.status).toBe("rejected");
      expect(fetch).not.toHaveBeenCalled();
      expect(tokens.get()?.access.token).toBe(tokenB);
      expect(callers.get()).toMatchObject({ user: "bob", tenant: "t1" });
      expect(callers.signedOut()).toBeNull();
    } finally {
      vi.useRealTimers();
      tokens.destroy();
    }
  });

  describe("a request whose token changes after it started", () => {
    type Claims = Record<string, unknown>;
    const ALICE = { sub: "alice", tenantId: "t1" };

    /** A pair of `claims`, its access token live for `seconds`. */
    function pairOf(claims: Claims, seconds: number) {
      const now = Math.floor(Date.now() / 1000);
      return {
        accessToken: accessToken(claims, now + seconds),
        refreshToken: accessToken(claims, now + 7200),
      };
    }

    /**
     * Has alice remove two topologies at once with an expired pair, where
     * another tab stored one of `next` and its broadcast is still on the way:
     * the first is stopped for the expired pair, which has the stored one read.
     */
    async function removeTwo(next: Claims) {
      const removed = commandResultOf({
        type: { context: "ops", name: "topology" },
        tenantId: "(0)",
        id: "billing",
      });
      const fetch = service(200, JSON.stringify(removed));
      const now = Date.now();
      const tokens = new TokenStorage();
      try {
        tokens.signIn(pairOf(ALICE, 60));
        const callers = new CallerStore(null, tokens);
        const services = createOpsServices(tokens, callers);
        const refused = vi.spyOn(callers, "refused");
        const stored = pairOf(next, 3600);
        const otherTab = new TokenStorage({ sharedAcrossTabs: false });
        otherTab.signIn(stored);
        otherTab.destroy();
        vi.useFakeTimers({ now: now + 120_000, toFake: ["Date"] });
        const [first, second] = await Promise.allSettled([
          services.topology.remove("orders"),
          services.topology.remove("billing"),
        ]);
        // The first request's alone, whose token had expired.
        expect(refused).toHaveBeenCalledTimes(1);
        expect(first.status).toBe("rejected");
        expect(tokens.get()?.token).toEqual(stored);
        expect(callers.signedOut()).toBeNull();
        return { fetch, second, stored, caller: callers.get() };
      } finally {
        vi.useRealTimers();
        tokens.destroy();
      }
    }

    it("is stopped for the same user in another tenant, who stays signed in", async () => {
      const { fetch, second, caller } = await removeTwo({
        sub: "alice",
        tenantId: "t2",
      });
      const stopped = unsent((second as PromiseRejectedResult).reason);
      expect(stopped?.message).toContain("The caller changed");
      expect(fetch).not.toHaveBeenCalled();
      expect(caller).toMatchObject({ user: "alice", tenant: "t2" });
    });

    it("goes out with the token renewed for the same user and tenant", async () => {
      const { fetch, second, stored, caller } = await removeTwo(ALICE);
      expect(second.status).toBe("fulfilled");
      expect(fetch).toHaveBeenCalledTimes(1);
      expect(sent(fetch)).toMatchObject({
        Authorization: `Bearer ${stored.accessToken}`,
      });
      expect(caller).toMatchObject({ user: "alice", tenant: "t1" });
    });

    /**
     * Asks as `from`, or as nobody, where a pair of `to`, its access token
     * live for `seconds`, is signed in at `order` on the way.
     */
    async function askAcross(
      from: Claims | null,
      to: Claims,
      order: number,
      seconds = 900,
    ) {
      const fetch = service(200);
      const tokens = new TokenStorage();
      try {
        if (from) tokens.signIn(pairOf(from, 600));
        const callers = new CallerStore(null, tokens);
        const services = createOpsServices(tokens, callers);
        const refused = vi.spyOn(callers, "refused");
        const next = pairOf(to, seconds);
        services.fetcher.interceptors.request.use({
          name: "signs-in-on-the-way",
          order,
          intercept: () => tokens.signIn(next),
        });
        const failed = await services.fetcher.get("/ops/any").then(
          () => undefined,
          (thrown: unknown) => thrown,
        );
        expect(refused).not.toHaveBeenCalled();
        expect(tokens.get()?.token).toEqual(next);
        return { fetch, failed, next };
      } finally {
        tokens.destroy();
      }
    }

    // The second runs after the console's own check, which has the same order.
    describe.each([
      ["before it is checked", AUTHORIZATION_REQUEST_INTERCEPTOR_ORDER - 2],
      ["after it is checked", AUTHORIZATION_REQUEST_INTERCEPTOR_ORDER - 1],
    ])("%s", (_when, order) => {
      it.each<[string, Claims | null, Claims]>([
        ["another user's", ALICE, { sub: "bob", tenantId: "t1" }],
        ["the same user's in another tenant", ALICE, { sub: "alice", tenantId: "t2" }],
        ["the same user's in the default tenant", ALICE, { sub: "alice" }],
        ["a user's where nobody was signed in", null, ALICE],
      ])("is stopped, and signs nobody out: %s", async (_whose, from, to) => {
        const { fetch, failed } = await askAcross(from, to, order);
        expect(unsent(failed)?.message).toContain("The caller changed");
        expect(fetch).not.toHaveBeenCalled();
      });

      it("is stopped for the change, and signs nobody out, where another user's has expired too", async () => {
        const { fetch, failed } = await askAcross(ALICE, { sub: "bob" }, order, -60);
        expect(unsent(failed)?.message).toContain("The caller changed");
        expect(fetch).not.toHaveBeenCalled();
      });

      it.each<[string, Claims, Claims]>([
        ["renewed", ALICE, ALICE],
        ["renewed with other roles", ALICE, { ...ALICE, roles: ["ops"] }],
        ["naming the default tenant", { sub: "alice" }, { sub: "alice", tenantId: "(0)" }],
      ])("goes out with the same caller's: %s", async (_how, from, to) => {
        const { fetch, failed, next } = await askAcross(from, to, order);
        expect(failed).toBeUndefined();
        expect(sent(fetch)).toMatchObject({
          Authorization: `Bearer ${next.accessToken}`,
        });
      });
    });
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
      // Nothing renews it, so nobody has a use for it.
      expect(tokens.get()).toBeNull();
      expect(localStorage.getItem(tokens.key)).toBeNull();
    } finally {
      tokens.destroy();
    }
  });

  it("keeps an expired pair a sibling stored while a request of a refused caller of headers was on its way", async () => {
    let answer!: (response: Response) => void;
    const fetch = vi.fn(
      () => new Promise<Response>((resolve) => { answer = resolve; }),
    );
    vi.stubGlobal("fetch", fetch);
    const tokens = new TokenStorage();
    const callers = new CallerStore(null, tokens);
    const services = createOpsServices(tokens, callers);
    callers.set(VIEWER);
    const pending = services.history("p-1");
    await vi.waitFor(() => expect(fetch).toHaveBeenCalledTimes(1));
    const sibling = new TokenStorage();
    const pair = expiredPair();
    sibling.signIn(pair);
    try {
      answer(new Response("{}", { status: 401 }));
      await expect(pending).rejects.toThrow();
      expect(callers.get()).toBeNull();
      expect(callers.signedOut()).toBe("headers-refused");
      expect(tokens.reload()?.token).toEqual(pair);
    } finally {
      sibling.destroy();
      tokens.destroy();
    }
  });

  it("says why at a cold start on an expired pair, once its first request is stopped", async () => {
    const fetch = service(200);
    const tokens = new TokenStorage();
    const pair = expiredPair();
    tokens.signIn(pair);
    const callers = new CallerStore(null, tokens);
    const services = createOpsServices(tokens, callers);
    const said: unknown[] = [];
    callers.subscribe(() => said.push(callers.signedOut()));
    try {
      expect(callers.get()).toBeNull();
      expect(callers.signedOut()).toBeNull();
      await expect(services.history("p-1")).rejects.toThrow("expired");
      await expect(services.history("p-2")).rejects.toThrow("expired");
      expect(fetch).not.toHaveBeenCalled();
      expect(said).toEqual(["expired"]);
      expect(tokens.get()?.token).toEqual(pair);
    } finally {
      tokens.destroy();
    }
  });

  it("says why at a cold start on an expired pasted token, once the service refuses it", async () => {
    service(401);
    const tokens = new TokenStorage();
    const pasted = expiredPair().accessToken;
    tokens.signIn({ accessToken: pasted, refreshToken: pasted });
    const callers = new CallerStore(null, tokens);
    const services = createOpsServices(tokens, callers);
    const said: unknown[] = [];
    callers.subscribe(() => said.push(callers.signedOut()));
    try {
      await expect(services.history("p-1")).rejects.toThrow();
      expect(said).toEqual(["expired"]);
      expect(tokens.get()).toBeNull();
    } finally {
      tokens.destroy();
    }
  });

  describe("where another tab signed in as bob, its broadcast still on the way", () => {
    const ENTRY = "payment-service:Saga.onEvent:eshop-payment.payment:(0):p-1";

    /** A pair of `sub`, its access token live for `seconds`. */
    function pairOf(sub: string, seconds: number) {
      const now = Math.floor(Date.now() / 1000);
      return {
        accessToken: accessToken({ sub }, now + seconds),
        refreshToken: accessToken({ sub }, now + 3600),
      };
    }

    /** Stores `pair` as another tab does, and never tells this one. */
    function storeUntold(pair: { accessToken: string; refreshToken: string }) {
      const otherTab = new TokenStorage({ sharedAcrossTabs: false });
      otherTab.signIn(pair);
      otherTab.destroy();
    }

    const DONE = JSON.stringify(
      commandResultOf({
        type: { context: "ops", name: "parked" },
        tenantId: "(0)",
        id: ENTRY,
      }),
    );

    type Services = ReturnType<typeof createOpsServices>;

    it.each([
      [
        "a removal of a topology",
        (services: Services) => services.topology.remove("orders"),
      ],
      [
        "a command on a parked entry",
        (services: Services) => services.commands.retry(ENTRY, undefined, "1"),
      ],
      [
        "one that waits before its credentials are put on",
        (services: Services) => {
          services.fetcher.interceptors.request.use({
            name: "waits",
            order: AUTHORIZATION_REQUEST_INTERCEPTOR_ORDER - 2,
            intercept: async () => {
              storeUntold(pairOf("bob", 900));
              await Promise.resolve();
            },
          });
          return services.topology.remove("orders");
        },
      ],
    ])("sends alice's request with alice's token: %s", async (_what, send) => {
      const fetch = service(200, DONE);
      const tokens = new TokenStorage();
      const alices = pairOf("alice", 600);
      tokens.signIn(alices);
      const callers = new CallerStore(null, tokens);
      const services = createOpsServices(tokens, callers);
      const bobs = pairOf("bob", 600);
      try {
        storeUntold(bobs);
        await send(services);
        expect(fetch).toHaveBeenCalledTimes(1);
        expect(sent(fetch)).toMatchObject({
          Authorization: `Bearer ${alices.accessToken}`,
          [WowHeaders.REQUEST_ID]: expect.stringMatching(/\S/) as string,
        });
        expect(callers.get()?.user).toBe("alice");
      } finally {
        tokens.destroy();
      }
    });

    it("stops alice's request once her token has expired, and keeps bob's pair", async () => {
      const fetch = service(200, DONE);
      const now = Date.now();
      const tokens = new TokenStorage();
      tokens.signIn(pairOf("alice", 60));
      const callers = new CallerStore(null, tokens);
      const services = createOpsServices(tokens, callers);
      expect(callers.get()?.user).toBe("alice");
      vi.useFakeTimers({ now: now + 120_000, toFake: ["Date"] });
      const bobs = pairOf("bob", 600);
      try {
        storeUntold(bobs);
        await expect(services.topology.remove("orders")).rejects.toThrow();
        expect(fetch).not.toHaveBeenCalled();
        // The refusal reads what is stored before it drops anything.
        expect(tokens.reload()?.token).toEqual(bobs);
        expect(callers.get()).toMatchObject({ user: "bob", via: "cosec" });
        expect(callers.signedOut()).toBeNull();
        // What is asked from here on is bob's.
        await services.topology.remove("orders");
        expect(sent(fetch)).toMatchObject({
          Authorization: `Bearer ${bobs.accessToken}`,
        });
      } finally {
        vi.useRealTimers();
        tokens.destroy();
      }
    });
  });

  describe("a command stopped because its token has expired", () => {
    const ENTRY = "payment-service:Saga.onEvent:eshop-payment.payment:(0):p-1";
    /** A refusal before the command is taken: it says nothing of a press before it. */
    const FORBIDDEN = () =>
      new Response(
        JSON.stringify({ status: 403, code: "wow.auth.forbidden", retry: "none" }),
        { status: 403, headers: { "Content-Type": "application/problem+json" } },
      );
    const LOST = () =>
      new Response("{", {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });

    /**
     * Presses Retry with a live token for each of `before`, once more with a
     * token that expires on the way, and once with it renewed, answered
     * `FORBIDDEN`.
     */
    async function pressAround(before: (() => Response)[]) {
      const answers = [...before, FORBIDDEN];
      const fetch = vi.fn(async () => answers.shift()!());
      vi.stubGlobal("fetch", fetch);
      const start = Date.now();
      const pairAt = (from: number) => ({
        accessToken: accessToken({ sub: "alice" }, Math.floor(from / 1000) + 60),
        refreshToken: accessToken({ sub: "alice" }, Math.floor(from / 1000) + 3600),
      });
      const tokens = new TokenStorage();
      tokens.signIn(pairAt(start));
      const callers = new CallerStore(null, tokens);
      const { commands, fetcher } = createOpsServices(tokens, callers);
      // The request id of every press, of one that is never sent too.
      const ids: unknown[] = [];
      fetcher.interceptors.request.use({
        name: "request-ids",
        order: -Number.MAX_SAFE_INTEGER,
        intercept: (exchange) =>
          void ids.push(exchange.ensureRequestHeaders()[WowHeaders.REQUEST_ID]),
      });
      const press = () =>
        commands.retry(ENTRY, undefined, "1").then(
          () => undefined,
          (thrown: unknown) => thrown,
        );
      try {
        for (let made = 0; made < before.length; made += 1) await press();
        // Alice's press: her token expires before it is put on the request.
        expect(callers.get()?.user).toBe("alice");
        const pending = press();
        vi.useFakeTimers({ now: start + 120_000, toFake: ["Date"] });
        const stopped = await pending;
        expect(fetch).toHaveBeenCalledTimes(before.length);
        tokens.signIn(pairAt(start + 120_000));
        const next = await press();
        expect(fetch).toHaveBeenCalledTimes(before.length + 1);
        return { stopped, next, ids };
      } finally {
        vi.useRealTimers();
        tokens.destroy();
      }
    }

    it("is a failure, not an unknown outcome, and keeps no request id", async () => {
      const { stopped, next, ids } = await pressAround([]);
      expect(isWowRequestError(stopped)).toBe(true);
      expect((stopped as Error).message).toContain("expired");
      expect(isUnknownOutcome(stopped)).toBe(false);
      expect(ids).toHaveLength(2);
      expect(ids[0]).toMatch(/\S/);
      expect(ids[1]).not.toBe(ids[0]);
      // Nothing went before it, so the refusal is told as it is.
      expect(next).toMatchObject({ code: "wow.auth.forbidden" });
    });

    it("leaves the request id of an earlier press, and that its outcome is unknown", async () => {
      const { stopped, next, ids } = await pressAround([LOST]);
      expect(isWowRequestError(stopped)).toBe(true);
      expect(isUnknownOutcome(stopped)).toBe(false);
      expect(ids).toHaveLength(3);
      expect(new Set(ids).size).toBe(1);
      expect(next).toMatchObject({ code: "wow.command.unknown" });
    });
  });

  describe("where the refresh token is live by the clock, but inside earlyPeriod", () => {
    afterEach(() => vi.useRealTimers());

    /** A pair whose access token has 70 s left, and whose refresh token has 130. */
    function shortPair() {
      const now = Math.floor(Date.now() / 1000);
      return {
        accessToken: accessToken({ sub: "alice" }, now + 70),
        refreshToken: accessToken({ sub: "alice" }, now + 130),
      };
    }

    it("stops a request, and keeps the pair a sibling can still renew", async () => {
      const fetch = service(401);
      const tokens = new TokenStorage({ earlyPeriod: 60 });
      const pair = shortPair();
      tokens.signIn(pair);
      const callers = new CallerStore(null, tokens);
      const services = createOpsServices(tokens, callers);
      expect(callers.get()?.user).toBe("alice");
      // The access token expired 10 s ago; the refresh token has 50 s left.
      vi.useFakeTimers({ now: Date.now() + 80_000, toFake: ["Date"] });
      try {
        expect(tokens.get()?.isRefreshable).toBe(false);
        await expect(services.history("p-1")).rejects.toThrow("expired");
        expect(fetch).not.toHaveBeenCalled();
        expect(callers.signedOut()).toBe("expired");
        expect(tokens.get()?.token).toEqual(pair);
      } finally {
        tokens.destroy();
      }
    });

    it("keeps the pair on a 401, until the refresh token is dead too", async () => {
      let answer!: (response: Response) => void;
      const fetch = vi.fn(
        () => new Promise<Response>((resolve) => { answer = resolve; }),
      );
      vi.stubGlobal("fetch", fetch);
      const start = Date.now();
      const tokens = new TokenStorage({ earlyPeriod: 60 });
      const pair = shortPair();
      tokens.signIn(pair);
      const callers = new CallerStore(null, tokens);
      const services = createOpsServices(tokens, callers);
      const pending = services.history("p-1");
      await vi.waitFor(() => expect(fetch).toHaveBeenCalledTimes(1));
      vi.useFakeTimers({ now: start + 80_000, toFake: ["Date"] });
      try {
        answer(new Response(cosecProblem("token-expired"), { status: 401 }));
        await expect(pending).rejects.toThrow();
        expect(callers.signedOut()).toBe("expired");
        expect(tokens.get()?.token).toEqual(pair);

        // Once nothing can renew the pair, a refusal drops it.
        vi.setSystemTime(start + 140_000);
        const last = services.history("p-2");
        await vi.waitFor(() => expect(fetch).toHaveBeenCalledTimes(2));
        answer(new Response(cosecProblem("token-expired"), { status: 401 }));
        await expect(last).rejects.toThrow();
        expect(tokens.get()).toBeNull();
      } finally {
        tokens.destroy();
      }
    });
  });

  it("stops a request whose pair expires right before the CoSec client puts it on, without a refresh", async () => {
    const fetch = service(200);
    const refresh = vi.spyOn(noRefresh, "refresh");
    const now = Date.now();
    const pair = {
      accessToken: accessToken({ sub: "alice" }, Math.floor(now / 1000) + 60),
      refreshToken: accessToken({ sub: "alice" }, Math.floor(now / 1000) + 3600),
    };
    const tokens = new TokenStorage();
    tokens.signIn(pair);
    const callers = new CallerStore(null, tokens);
    const services = createOpsServices(tokens, callers);
    vi.useFakeTimers({ now, toFake: ["Date"] });
    // Runs after the console's own check, which has the same order.
    services.fetcher.interceptors.request.use({
      name: "clock-crosses-exp",
      order: AUTHORIZATION_REQUEST_INTERCEPTOR_ORDER - 1,
      intercept: () => void vi.setSystemTime(now + 120_000),
    });
    try {
      await expect(services.history("p-1")).rejects.toThrow("expired");
      expect(fetch).not.toHaveBeenCalled();
      expect(refresh).not.toHaveBeenCalled();
      expect(callers.get()).toBeNull();
      expect(callers.signedOut()).toBe("expired");
      expect(tokens.get()?.token).toEqual(pair);
    } finally {
      vi.useRealTimers();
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
    const lost = await services.commands
      .retry(entryId, undefined, "1")
      .catch((thrown: unknown) => thrown);
    expect(isUnknownOutcome(lost)).toBe(true);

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
    for (const { requestId } of sentIds) expect(requestId).toMatch(/\S/);
    expect(sentIds[1].requestId).not.toBe(sentIds[0].requestId);
    expect(sentIds[2].requestId).toBe(sentIds[0].requestId);
  });

  describe("a command whose presser is no longer in force when it is sent", () => {
    const ENTRY = "payment-service:Saga.onEvent:eshop-payment.payment:(0):p-1";
    const DONE = JSON.stringify(
      commandResultOf({
        type: { context: "ops", name: "parked" },
        tenantId: "(0)",
        id: ENTRY,
      }),
    );

    /** The ops service: the first answer is lost, and each after it is `DONE`. */
    function losesTheFirst() {
      const answers = ["{"];
      const fetch = vi.fn<(url: string, init: RequestInit) => Promise<Response>>(
        async () =>
          new Response(answers.shift() ?? DONE, {
            status: 200,
            headers: { "Content-Type": "application/json" },
          }),
      );
      vi.stubGlobal("fetch", fetch);
      return {
        fetch,
        ids: () =>
          fetch.mock.calls.map(([, init]) =>
            new Headers(init.headers).get(WowHeaders.REQUEST_ID),
          ),
      };
    }

    const failure = (press: Promise<unknown>) =>
      press.then(
        () => undefined,
        (thrown: unknown) => thrown,
      );

    const by = (user: string): OpsCaller => ({ user, tenant: "(0)", roles: [] });

    /** Names `user` as the caller, by a CoSec token or by headers. */
    const SIGN_IN = {
      "a CoSec token": (callers: CallerStore, user: string) =>
        void callers.signIn(accessToken({ sub: user })),
      headers: (callers: CallerStore, user: string) => callers.set(by(user)),
    };
    type Way = keyof typeof SIGN_IN;
    const WAYS: [Way, Way][] = [
      ["a CoSec token", "a CoSec token"],
      ["headers", "headers"],
      ["a CoSec token", "headers"],
      ["headers", "a CoSec token"],
    ];

    it.each(WAYS)(
      "is not sent, and keeps its request id: alice by %s, bob by %s",
      async (alices, bobs) => {
        const { fetch, ids } = losesTheFirst();
        const tokens = new TokenStorage();
        const callers = new CallerStore(null, tokens);
        const { commands } = createOpsServices(tokens, callers);
        try {
          SIGN_IN[alices](callers, "alice");
          expect(
            isUnknownOutcome(await failure(commands.retry(ENTRY, undefined, "1"))),
          ).toBe(true);

          const pending = failure(commands.retry(ENTRY, undefined, "1"));
          SIGN_IN[bobs](callers, "bob");
          const stopped = await pending;
          expect(stopped).toBeInstanceOf(CallerChangedError);
          expect(isUnknownOutcome(stopped)).toBe(false);
          expect(fetch).toHaveBeenCalledTimes(1);

          await commands.retry(ENTRY, undefined, "1");
          SIGN_IN[alices](callers, "alice");
          await commands.retry(ENTRY, undefined, "1");
          const [lost, bob, alice] = ids();
          expect(bob).not.toBe(lost);
          expect(alice).toBe(lost);
        } finally {
          tokens.destroy();
        }
      },
    );

    it.each(WAYS)(
      "is not sent with the credentials of a caller in force only while they were put on: alice by %s, bob by %s",
      async (alices, bobs) => {
        const { fetch, ids } = losesTheFirst();
        const tokens = new TokenStorage();
        const callers = new CallerStore(null, tokens);
        const { commands, fetcher } = createOpsServices(tokens, callers);
        SIGN_IN[alices](callers, "alice");
        await failure(commands.retry(ENTRY, undefined, "1"));
        // Bob is in force while the token, or the headers, are put on.
        const at =
          bobs === "headers" ? 0 : AUTHORIZATION_REQUEST_INTERCEPTOR_ORDER;
        fetcher.interceptors.request.use({
          name: "bob-signs-in",
          order: at - 1,
          intercept: () => SIGN_IN[bobs](callers, "bob"),
        });
        // Runs right after what puts them on, which has the same order.
        fetcher.interceptors.request.use({
          name: "alice-signs-in-again",
          order: at,
          intercept: () => SIGN_IN[alices](callers, "alice"),
        });
        try {
          const stopped = await failure(commands.retry(ENTRY, undefined, "1"));
          // `withCoSec` finds another's token on the request before the press
          // guard sees it; the guard finds another's headers.
          expect(stopped).toBeInstanceOf(
            bobs === "headers" ? CallerChangedError : WowRequestError,
          );
          expect((stopped as Error).message).toContain("The caller changed");
          expect(isUnknownOutcome(stopped)).toBe(false);
          expect(callers.get()?.user).toBe("alice");
          expect(fetch).toHaveBeenCalledTimes(1);

          fetcher.interceptors.request.eject("bob-signs-in");
          fetcher.interceptors.request.eject("alice-signs-in-again");
          await commands.retry(ENTRY, undefined, "1");
          expect(ids()[1]).toBe(ids()[0]);
        } finally {
          tokens.destroy();
        }
      },
    );

    it("is sent for a caller of headers beside a pasted token that has expired", async () => {
      const { fetch } = losesTheFirst();
      const tokens = new TokenStorage();
      const pasted = expiredPair().accessToken;
      tokens.signIn({ accessToken: pasted, refreshToken: pasted });
      localStorage.setItem("wow-ops-console.caller", JSON.stringify(VIEWER));
      const callers = new CallerStore(localStorage, tokens);
      const { commands } = createOpsServices(tokens, callers);
      try {
        await failure(commands.retry(ENTRY, undefined, "1"));
        expect(sent(fetch)).toMatchObject({
          [DevelopmentCallerHeaders.USER]: "victor",
        });
      } finally {
        tokens.destroy();
      }
    });
  });

  it("stops concurrent topology removals when A's token expires and another tab signed out without a broadcast", async () => {
    const fetch = service(200, "{}");
    const now = Date.now();
    const seconds = Math.floor(now / 1000);
    const pairA = {
      accessToken: accessToken({ sub: "alice", tenantId: "t1" }, seconds + 60),
      refreshToken: accessToken(
        { sub: "alice", tenantId: "t1" },
        seconds + 3600,
      ),
    };
    const tokens = new TokenStorage();
    tokens.signIn(pairA);
    const callers = new CallerStore(null, tokens);
    const services = createOpsServices(tokens, callers);
    expect(callers.get()).toMatchObject({ user: "alice", tenant: "t1" });

    // Another tab signed out without its broadcast arriving yet.
    localStorage.removeItem(tokens.key);

    vi.useFakeTimers({ now: now + 120_000, toFake: ["Date"] });
    try {
      const [first, second] = await Promise.allSettled([
        services.topology.remove("orders"),
        services.topology.remove("billing"),
      ]);
      expect(first.status).toBe("rejected");
      expect(second.status).toBe("rejected");
      expect(fetch).not.toHaveBeenCalled();
    } finally {
      vi.useRealTimers();
      tokens.destroy();
    }
  });

  it("stops after authorization attachment if storage switched to an expired other caller or from none to a caller without calling refused", async () => {
    const fetch = service(200, "{}");
    const now = Math.floor(Date.now() / 1000);
    const alice = {
      accessToken: accessToken({ sub: "alice", tenantId: "t1" }, now + 600),
      refreshToken: accessToken({ sub: "alice", tenantId: "t1" }, now + 3600),
    };
    const expiredBob = {
      accessToken: accessToken({ sub: "bob", tenantId: "t1" }, now - 60),
      refreshToken: accessToken({ sub: "bob", tenantId: "t1" }, now + 3600),
    };
    const bob = {
      accessToken: accessToken({ sub: "bob", tenantId: "t1" }, now + 600),
      refreshToken: accessToken({ sub: "bob", tenantId: "t1" }, now + 3600),
    };

    // 1. Alice's header attached, then same-order interceptor switches to expired refreshable Bob.
    const tokens1 = new TokenStorage();
    tokens1.signIn(alice);
    const callers1 = new CallerStore(null, tokens1);
    const refused1 = vi.spyOn(callers1, "refused");
    const ops1 = createOpsServices(tokens1, callers1);
    ops1.fetcher.interceptors.request.use({
      name: "switch-to-expired-bob",
      order: AUTHORIZATION_REQUEST_INTERCEPTOR_ORDER,
      intercept: () => tokens1.signIn(expiredBob),
    });
    try {
      await expect(ops1.history("p-1")).rejects.toThrow("The caller changed");
      expect(fetch).not.toHaveBeenCalled();
      expect(refused1).not.toHaveBeenCalled();
      expect(callers1.signedOut()).toBeNull();
      expect(tokens1.get()?.refresh.token).toBe(expiredBob.refreshToken);
    } finally {
      tokens1.destroy();
    }

    // 2. Request started with no CoSec token, then same-order interceptor signs Bob in.
    localStorage.clear();
    const tokens2 = new TokenStorage();
    const callers2 = new CallerStore(null, tokens2);
    const refused2 = vi.spyOn(callers2, "refused");
    const ops2 = createOpsServices(tokens2, callers2);
    ops2.fetcher.interceptors.request.use({
      name: "sign-in-bob-after-auth",
      order: AUTHORIZATION_REQUEST_INTERCEPTOR_ORDER,
      intercept: () => tokens2.signIn(bob),
    });
    try {
      await expect(ops2.history("p-1")).rejects.toThrow("The caller changed");
      expect(fetch).not.toHaveBeenCalled();
      expect(refused2).not.toHaveBeenCalled();
      expect(callers2.get()?.user).toBe("bob");
      expect(callers2.signedOut()).toBeNull();
    } finally {
      tokens2.destroy();
    }
  });
});
