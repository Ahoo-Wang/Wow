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

import type { FetchExchange } from "@ahoo-wang/fetcher";
import { TokenStorage } from "@ahoo-wang/cosec-fetcher";
import { afterEach, describe, expect, it, vi } from "vitest";
import {
  callerHeaders,
  callerKey,
  forgetOnChange,
  CallerStore,
  isOperator,
  tokenCaller,
  type OpsCaller,
} from "./caller.ts";
import {
  DEFAULT_TENANT,
  parseRoles,
  readCaller,
} from "@ahoo-wang/wow-console-kit";
import { accessToken } from "@ahoo-wang/wow-console-kit/testing";
import { DevelopmentCallerHeaders } from "@ahoo-wang/wow-client";

const ALICE: OpsCaller = {
  user: "alice",
  tenant: "(platform)",
  roles: ["viewer", "ops.operator"],
};

function exchange(): FetchExchange & { headers: Record<string, string> } {
  const headers: Record<string, string> = {};
  return {
    headers,
    ensureRequestHeaders: () => headers,
  } as unknown as FetchExchange & { headers: Record<string, string> };
}

describe("the caller", () => {
  it("reads roles as a header lists them", () => {
    expect(parseRoles(" viewer, ops.operator ,,")).toEqual([
      "viewer",
      "ops.operator",
    ]);
  });

  it("is an operator with ops.operator only", () => {
    expect(isOperator(ALICE)).toBe(true);
    expect(isOperator({ ...ALICE, roles: ["viewer"] })).toBe(false);
    expect(isOperator(null)).toBe(false);
  });

  it("is read back from storage, or not at all", () => {
    expect(readCaller(JSON.stringify(ALICE))).toEqual(ALICE);
    expect(
      readCaller(JSON.stringify({ user: " bob ", roles: [1, "x"] })),
    ).toEqual({ user: "bob", tenant: DEFAULT_TENANT, roles: ["x"] });
    expect(readCaller(JSON.stringify({ user: "" }))).toBeNull();
    expect(readCaller("{not json")).toBeNull();
    expect(readCaller(null)).toBeNull();
  });

  it("is kept on this machine, and its change told", () => {
    const store = new CallerStore(localStorage);
    const listener = vi.fn();
    const unsubscribe = store.subscribe(listener);
    store.set(ALICE);
    expect(store.get()).toEqual(ALICE);
    expect(new CallerStore(localStorage).get()).toEqual(ALICE);
    store.set(null);
    expect(new CallerStore(localStorage).get()).toBeNull();
    expect(listener).toHaveBeenCalledTimes(2);
    unsubscribe();
    store.set(ALICE);
    expect(listener).toHaveBeenCalledTimes(2);
    store.set(null);
  });

  it("works without storage", () => {
    const store = new CallerStore(null);
    store.set(ALICE);
    expect(store.get()).toEqual(ALICE);
  });

  it("is sent as the headers the ops service reads, and nothing without one", () => {
    let caller: OpsCaller | null = ALICE;
    const interceptor = callerHeaders(() => caller);
    const sent = exchange();
    interceptor.intercept(sent);
    expect(sent.headers).toEqual({
      [DevelopmentCallerHeaders.USER]: "alice",
      [DevelopmentCallerHeaders.TENANT]: "(platform)",
      [DevelopmentCallerHeaders.ROLES]: "viewer,ops.operator",
    });
    caller = { ...ALICE, roles: [] };
    const noRoles = exchange();
    interceptor.intercept(noRoles);
    expect(noRoles.headers).not.toHaveProperty(DevelopmentCallerHeaders.ROLES);
    caller = null;
    const anonymous = exchange();
    interceptor.intercept(anonymous);
    expect(anonymous.headers).toEqual({});
  });

  it("is not sent as headers when it is a CoSec token's", () => {
    const sent = exchange();
    callerHeaders(() => ({ ...ALICE, via: "cosec" })).intercept(sent);
    expect(sent.headers).toEqual({});
  });

  it("distinguishes callers whose tenant and user contain slashes", () => {
    expect(
      callerKey({ user: "c", tenant: "a/b", roles: [] }),
    ).not.toBe(callerKey({ user: "b/c", tenant: "a", roles: [] }));
  });
});

describe("the CoSec sign-in", () => {
  afterEach(() => localStorage.clear());

  it("reads the caller from the token: its subject, tenant and roles", () => {
    const tokens = new TokenStorage();
    expect(tokenCaller(tokens)).toBeNull();
    expect(tokenCaller(null)).toBeNull();
    const exp = Math.floor(Date.now() / 1000) + 600;
    const token = accessToken({ sub: "alice", roles: ["ops.operator"] }, exp);
    tokens.signIn({ accessToken: token, refreshToken: token });
    expect(tokenCaller(tokens)).toEqual({
      user: "alice",
      // A token that names no tenant is of CoSec's default one.
      tenant: "(0)",
      roles: ["ops.operator"],
      via: "cosec",
      // When it runs out, to say so when the service refuses it then.
      expiresAt: exp * 1000,
    });
    const other = accessToken({ sub: "olga", tenantId: "t-1" });
    tokens.signIn({ accessToken: other, refreshToken: other });
    expect(tokenCaller(tokens)).toMatchObject({ tenant: "t-1", roles: [] });
  });

  it("signs in over a caller of headers, and out again", () => {
    const store = new CallerStore(localStorage, new TokenStorage());
    const listener = vi.fn();
    store.subscribe(listener);
    store.set(ALICE);
    expect(store.signsIn).toBe(true);
    expect(store.signIn(accessToken({ sub: "bob" }))).toBe(true);
    expect(store.get()).toMatchObject({ user: "bob", via: "cosec" });
    // The single sign-on: another console of this browser is signed in too.
    expect(new CallerStore(localStorage, new TokenStorage()).get()?.user).toBe(
      "bob",
    );
    store.set(null);
    expect(store.get()).toBeNull();
    expect(new CallerStore(localStorage, new TokenStorage()).get()).toBeNull();
    expect(listener).toHaveBeenCalledTimes(3);
  });

  it("follows the token another tab signs in with, or out of (#9967)", async () => {
    const store = new CallerStore(localStorage, new TokenStorage());
    const listener = vi.fn();
    store.subscribe(listener);
    // Another tab of this browser: its own token storage over the same key.
    const otherTab = new TokenStorage();
    otherTab.signIn({
      accessToken: accessToken({ sub: "bob" }),
      refreshToken: accessToken({ sub: "bob" }),
    });
    await vi.waitFor(() =>
      expect(store.get()).toMatchObject({ user: "bob", via: "cosec" }),
    );
    expect(listener).toHaveBeenCalledTimes(1);
    otherTab.signOut();
    await vi.waitFor(() => expect(store.get()).toBeNull());
    expect(listener).toHaveBeenCalledTimes(2);
  });

  it("names nobody once a token another tab took over with is signed out", async () => {
    const store = new CallerStore(localStorage, new TokenStorage());
    store.set(ALICE);
    const otherTab = new TokenStorage();
    const token = accessToken({ sub: "bob" });
    otherTab.signIn({ accessToken: token, refreshToken: token });
    await vi.waitFor(() => expect(store.get()).toMatchObject({ user: "bob" }));
    otherTab.signOut();
    await vi.waitFor(() => expect(store.get()?.user).not.toBe("bob"));
    expect(store.get()).toBeNull();
  });

  it("keeps no caller of headers where a token is in force at the start", async () => {
    new CallerStore(localStorage).set(ALICE);
    const token = accessToken({ sub: "bob" });
    new TokenStorage().signIn({ accessToken: token, refreshToken: token });
    expect(new CallerStore(localStorage, new TokenStorage()).get()).toMatchObject(
      { user: "bob" },
    );
    new TokenStorage().signOut();
    expect(new CallerStore(localStorage, new TokenStorage()).get()).toBeNull();
  });

  it("refuses a token that is not one, or has expired, and keeps the caller", () => {
    const store = new CallerStore(null, new TokenStorage());
    store.set(ALICE);
    expect(store.signIn("not-a-token")).toBe(false);
    expect(
      store.signIn(accessToken({ sub: "bob" }, Date.now() / 1000 - 60)),
    ).toBe(false);
    expect(store.get()).toEqual(ALICE);
    expect(new CallerStore(null).signIn(accessToken({ sub: "bob" }))).toBe(
      false,
    );
    expect(new CallerStore(null).signsIn).toBe(false);
  });

  it("reconciles immediately when the token storage updates ahead of the store listener (#10137)", async () => {
    const tokens = new TokenStorage();
    const store = new CallerStore(localStorage, tokens);
    const listener = vi.fn();
    store.subscribe(listener);
    store.set(ALICE);
    listener.mockClear();

    const bobToken = accessToken({ sub: "bob" });
    let observedInGap: OpsCaller | null = null;
    tokens.addListener({
      name: "probe-after-cache",
      order: -Number.MAX_SAFE_INTEGER,
      handle: () => {
        if (tokens.get()?.access.token === bobToken) {
          observedInGap = store.get();
        }
      },
    });

    const otherTab = new TokenStorage();
    otherTab.signIn({ accessToken: bobToken, refreshToken: bobToken });
    await vi.waitFor(() => expect(listener).toHaveBeenCalledTimes(1));
    expect(observedInGap).toMatchObject({ user: "bob", via: "cosec" });
    expect(store.get()).toMatchObject({ user: "bob", via: "cosec" });
  });
});

describe("a single sign-on pair shared with other CoSec front ends", () => {
  afterEach(() => {
    vi.useRealTimers();
    localStorage.clear();
  });

  /** A pair of `sub` whose access token expires in `seconds`, its refresh token in an hour. */
  function pairOf(sub: string, seconds: number) {
    const now = Math.floor(Date.now() / 1000);
    return {
      accessToken: accessToken({ sub }, now + seconds),
      refreshToken: accessToken({ sub }, now + 3600),
    };
  }

  it("signs out once its access token is inside earlyPeriod, tells it once, and back in when renewed", async () => {
    const tokens = new TokenStorage({ earlyPeriod: 60 });
    const pair = pairOf("alice", 90);
    tokens.signIn(pair);
    const store = new CallerStore(null, tokens);
    const listener = vi.fn();
    store.subscribe(listener);
    expect(store.get()?.user).toBe("alice");
    vi.useFakeTimers({ now: Date.now() + 40_000, toFake: ["Date"] });
    expect(store.get()).toBeNull();
    expect(store.signedOut()).toBe("expired");
    await Promise.resolve();
    expect(listener).toHaveBeenCalledTimes(1);
    expect(tokens.get()?.token).toEqual(pair);

    const sibling = new TokenStorage();
    sibling.signIn(pairOf("alice", 600));
    await vi.waitFor(() => expect(store.get()?.user).toBe("alice"));
    expect(store.signedOut()).toBeNull();
    expect(listener).toHaveBeenCalledTimes(2);
    sibling.destroy();
    tokens.destroy();
  });

  it("tells an expiry an earlier read noted before a refusal returns", () => {
    const tokens = new TokenStorage();
    const pair = pairOf("alice", 60);
    tokens.signIn(pair);
    const store = new CallerStore(null, tokens);
    const listener = vi.fn();
    store.subscribe(listener);
    vi.useFakeTimers({ now: Date.now() + 120_000, toFake: ["Date"] });
    // The read notes the expiry and tells it in a microtask.
    expect(store.get()).toBeNull();
    expect(listener).not.toHaveBeenCalled();
    store.refused();
    expect(listener).toHaveBeenCalledTimes(1);
    expect(store.signedOut()).toBe("expired");
    expect(tokens.get()?.token).toEqual(pair);
    tokens.destroy();
  });

  it("says nothing of an expiry when another tab signs out ahead of earlyPeriod", async () => {
    const tokens = new TokenStorage({ earlyPeriod: 60 });
    tokens.signIn(pairOf("alice", 600));
    const store = new CallerStore(null, tokens);
    const otherTab = new TokenStorage();
    otherTab.signOut();
    await vi.waitFor(() => expect(store.get()).toBeNull());
    expect(store.signedOut()).toBeNull();
    otherTab.destroy();
    tokens.destroy();
  });

  it("is not dropped by a refusal that comes before its broadcast", async () => {
    const tokens = new TokenStorage();
    const store = new CallerStore(null, tokens);
    store.signIn(accessToken({ sub: "alice" }, Math.floor(Date.now() / 1000) + 60));
    vi.useFakeTimers({ now: Date.now() + 120_000, toFake: ["Date"] });
    // A sibling signs in where the token pasted here has expired.
    const sibling = new TokenStorage();
    const pair = pairOf("bob", 600);
    sibling.signIn(pair);
    store.refused({ attributes: new Map(), response: {} } as FetchExchange);
    expect(sibling.reload()?.token).toEqual(pair);
    expect(store.get()?.user).toBe("bob");
    expect(store.signedOut()).toBeNull();
    sibling.destroy();
    tokens.destroy();
  });

  it("is not replaced by a pasted token that cannot sign in, nor is its caller signed out", () => {
    const tokens = new TokenStorage({ earlyPeriod: 60 });
    const pair = pairOf("alice", 600);
    tokens.signIn(pair);
    const store = new CallerStore(null, tokens);
    const listener = vi.fn();
    store.subscribe(listener);
    const soon = Math.floor(Date.now() / 1000) + 30;
    for (const bad of [
      "not-a-token",
      accessToken({ sub: "bob" }, soon - 60),
      // Inside earlyPeriod: expired as soon as it is stored.
      accessToken({ sub: "bob" }, soon),
      // Names nobody.
      accessToken({}),
    ])
      expect(store.signIn(bad)).toBe(false);
    expect(tokens.get()?.token).toEqual(pair);
    expect(store.get()?.user).toBe("alice");
    expect(listener).not.toHaveBeenCalled();
    tokens.destroy();
  });
});

describe("an engine kept over a change of caller", () => {
  it("forgets once another is in force, or none, and not for the same one again", () => {
    const callers = new CallerStore(null);
    const engine = { forgetCaller: vi.fn() };
    const alice: OpsCaller = { user: "alice", tenant: "(platform)", roles: ["a"] };
    callers.set(alice);
    const stop = forgetOnChange(callers, engine);
    callers.set({ ...alice });
    expect(engine.forgetCaller).not.toHaveBeenCalled();
    callers.set({ ...alice, user: "bob" });
    expect(engine.forgetCaller).toHaveBeenCalledTimes(1);
    callers.set(null);
    expect(engine.forgetCaller).toHaveBeenCalledTimes(2);
    stop();
    callers.set(alice);
    expect(engine.forgetCaller).toHaveBeenCalledTimes(2);
  });
});
