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
import { DatasetResources } from "@ahoo-wang/wow-view-engine";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { CallerStore, type CatalogCaller } from "./caller.ts";
import { SettingsStore, type CatalogSettings } from "./settings.ts";
import { pendingSettings } from "./testing.ts";
import { noRefresh, REQUEST_TIMEOUT } from "@ahoo-wang/wow-console-kit";
import { SOURCES } from "@/views/sources.ts";
import { createCatalogServices } from "./catalog.ts";
import { accessToken } from "@ahoo-wang/wow-console-kit/testing";
import { DevelopmentCallerHeaders } from "@ahoo-wang/wow-client";
import { commandResultOf } from "@ahoo-wang/wow-client/testing";

/** The catalog, answering every request with `status` (and `body`). */
function service(status: number, body = status === 200 ? '{"datasets":[]}' : "{}") {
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

const VIEWER: CatalogCaller = { user: "victor", tenant: "(0)", roles: [] };

const SETTINGS: CatalogSettings = {
  connection: "warehouse",
  requireSourceApproval: false,
  requirePublicationApproval: true,
  rolesDecide: true,
};

describe("the catalog's settings", () => {
  function pendingReads() {
    const { reads, read } = pendingSettings();
    return { reads, store: new SettingsStore(read) };
  }

  /** Lets what was just answered reach the store. */
  const answered = () => new Promise((resolve) => setTimeout(resolve));

  const warn = vi.fn();
  beforeEach(() => {
    warn.mockClear();
    vi.spyOn(console, "warn").mockImplementation(warn);
  });
  afterEach(() => {
    vi.restoreAllMocks();
  });

  const ALICES = new Error("alice may not read them");
  const BOBS = new Error("bob may not read them");

  it("are read for the next caller though the one before still waits, whose failure is let go", async () => {
    const { reads, store } = pendingReads();
    store.load("alice");
    store.load("alice");
    expect(reads).toHaveLength(1);
    store.load("bob");
    expect(reads).toHaveLength(2);
    expect(store.get()).toEqual({ status: "reading" });

    reads[0].reject(ALICES);
    await answered();
    expect(store.get()).toEqual({ status: "reading" });
    expect(warn).not.toHaveBeenCalled();

    reads[1].resolve(SETTINGS);
    await answered();
    expect(store.settings()).toEqual(SETTINGS);
  });

  it("stay as the next caller's read left them, whatever the one before comes to", async () => {
    for (const late of ["resolve", "reject"] as const) {
      const { reads, store } = pendingReads();
      store.load("alice");
      store.load("bob");
      reads[1].reject(BOBS);
      await answered();
      const failed = { status: "failed", error: BOBS };
      expect(store.get()).toEqual(failed);

      if (late === "resolve") reads[0].resolve(SETTINGS);
      else reads[0].reject(ALICES);
      await answered();
      expect(store.get()).toEqual(failed);
      expect(store.settings()).toBeNull();
    }
    expect(warn).toHaveBeenCalledTimes(2);
    expect(warn).not.toHaveBeenCalledWith(expect.anything(), ALICES);
  });

  it("say one caller's failure to nobody else, and keep it while they are read again for that one", async () => {
    const { reads, store } = pendingReads();
    store.load("alice");
    reads[0].reject(ALICES);
    await answered();
    store.load("alice");
    expect(store.get()).toEqual({
      status: "failed",
      error: ALICES,
      retrying: true,
    });
    // One read at a time.
    store.load("alice");
    expect(reads).toHaveLength(2);

    store.load("bob");
    expect(store.get()).toEqual({ status: "reading" });
    expect(reads).toHaveLength(3);
  });

  it("let go of a read whose caller signed out, and are read anew for whoever signs in", async () => {
    const { reads, store } = pendingReads();
    store.load("alice");
    store.abandon();
    reads[0].reject(ALICES);
    await answered();
    expect(store.get()).toEqual({ status: "reading" });

    store.load("alice");
    expect(reads).toHaveLength(2);
    reads[1].reject(ALICES);
    await answered();
    expect(store.get()).toMatchObject({ status: "failed" });
    store.abandon();
    expect(store.get()).toEqual({ status: "reading" });
  });

  it("are the node's once read: kept for every caller, and read no more", async () => {
    const { reads, store } = pendingReads();
    store.load("alice");
    reads[0].resolve(SETTINGS);
    await answered();
    store.load("bob");
    store.abandon();
    store.load("carol");
    expect(reads).toHaveLength(1);
    expect(store.settings()).toEqual(SETTINGS);
  });
});

describe("the catalog services", () => {
  it("has the engine and the datasets forget one caller's reads and writes when another signs in", () => {
    const datasets = vi.spyOn(DatasetResources.prototype, "forgetCaller");
    const callers = new CallerStore(null);
    const { engine } = createCatalogServices(new TokenStorage(), callers);
    const forget = vi.spyOn(engine, "forgetCaller");
    callers.set({ user: "alice", tenant: "(0)", roles: [] });
    callers.set({ user: "bob", tenant: "(0)", roles: [] });
    expect(forget).toHaveBeenCalledTimes(2);
    expect(datasets).toHaveBeenCalledTimes(2);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    localStorage.clear();
  });

  it("wait for an answer no longer than the request timeout", () => {
    const { fetcher } = createCatalogServices(new TokenStorage(), new CallerStore(null));
    expect(fetcher.timeout).toBe(REQUEST_TIMEOUT);
  });

  it("send the CoSec token signed in, and no CoSec-App-Id: the app is the token's", async () => {
    const fetch = service(200);
    const tokens = new TokenStorage();
    const callers = new CallerStore(null, tokens);
    const services = createCatalogServices(tokens, callers);
    const token = accessToken({ sub: "alice" });
    callers.signIn(token);
    await services.datasets.refresh();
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
    const services = createCatalogServices(tokens, callers);
    callers.signIn(accessToken({ sub: "alice" }));
    await expect(services.datasets.refresh()).rejects.toThrow();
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
      const services = createCatalogServices(tokens, callers);
      callers.signIn(accessToken({ sub: "alice" }));
      await expect(services.datasets.refresh()).rejects.toThrow();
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
    const services = createCatalogServices(tokens, callers);
    const now = Date.now();
    callers.signIn(accessToken({ sub: "alice" }, Math.floor(now / 1000) + 60));
    vi.useFakeTimers({ now: now + 120_000, toFake: ["Date"] });
    try {
      await expect(services.datasets.refresh()).rejects.toThrow();
    } finally {
      vi.useRealTimers();
    }
    expect(callers.get()).toBeNull();
    expect(callers.signedOut()).toBe("expired");
  });

  it("sign out inside the token storage's earlyPeriod, and keep the refresh token other CoSec front ends share", async () => {
    const fetch = service(200);
    const now = Date.now();
    const seconds = Math.floor(now / 1000);
    const pair = {
      accessToken: accessToken({ sub: "alice" }, seconds + 90),
      refreshToken: accessToken({ sub: "alice" }, seconds + 3600),
    };
    const tokens = new TokenStorage({ earlyPeriod: 60 });
    tokens.signIn(pair);
    const callers = new CallerStore(null, tokens);
    const services = createCatalogServices(tokens, callers);
    expect(callers.get()?.user).toBe("alice");
    vi.useFakeTimers({ now: now + 40_000, toFake: ["Date"] });
    try {
      await expect(services.datasets.refresh()).rejects.toThrow();
      expect(fetch).not.toHaveBeenCalled();
      expect(callers.get()).toBeNull();
      expect(callers.signedOut()).toBe("expired");
      expect(tokens.get()?.token).toEqual(pair);
    } finally {
      vi.useRealTimers();
      tokens.destroy();
    }
  });

  it("stop concurrent approvals when A's token expires and another tab stored B's without a broadcast", async () => {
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
    const services = createCatalogServices(tokens, callers);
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
        services.commands.approveSource("s-1", 1),
        services.commands.approveSource("s-2", 1),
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

  it("sign out a caller of headers the service refuses: a deployment reads none", async () => {
    const fetch = service(401);
    const callers = new CallerStore(null, new TokenStorage());
    const services = createCatalogServices(undefined, callers);
    callers.set(VIEWER);
    await expect(services.datasets.refresh()).rejects.toThrow();
    expect(sent(fetch)).toMatchObject({
      [DevelopmentCallerHeaders.USER]: "victor",
    });
    // Panels saying "no credentials accepted here" under a caller still
    // shown as signed in told the data owner nothing.
    expect(callers.get()).toBeNull();
    expect(callers.signedOut()).toBe("headers-refused");
  });

  it("read the catalog's settings once, by its service route", async () => {
    const settings = {
      connection: "warehouse",
      requireSourceApproval: false,
      requirePublicationApproval: true,
      rolesDecide: true,
    };
    const fetch = service(200, JSON.stringify(settings));
    const callers = new CallerStore(null, new TokenStorage());
    const services = createCatalogServices(undefined, callers);
    callers.set(VIEWER);
    expect(services.settings.get()).toEqual({ status: "reading" });
    services.settings.load();
    services.settings.load();
    await vi.waitFor(() =>
      expect(services.settings.settings()).toEqual(settings),
    );
    expect(fetch).toHaveBeenCalledTimes(1);
    expect(String(fetch.mock.calls[0][0])).toMatch(
      /\/analytics-catalog\/settings$/,
    );
    // Where a source takes no approver, no view of the sources awaits one.
    expect(
      services.engine.definitions.get(SOURCES)?.views?.map((view) => view.id),
    ).not.toContain("unapproved");
  });

  it("hold why the settings could not be read, but for a catalog without the route", async () => {
    const failedWith = async (status: number, body?: string) => {
      service(status, body);
      const { settings } = createCatalogServices(
        undefined,
        new CallerStore(null, new TokenStorage()),
      );
      settings.load();
      await vi.waitFor(() => expect(settings.get().status).toBe("failed"));
      return settings.get();
    };
    const unavailable = await failedWith(
      503,
      JSON.stringify({
        type: "about:blank",
        title: "Service Unavailable",
        status: 503,
        code: "wow.storage.unavailable",
      }),
    );
    expect(unavailable).toMatchObject({ error: expect.any(Error) });
    // The web server's own 404: an older catalog, which has nothing to say.
    expect(await failedWith(404)).not.toHaveProperty("error");
    // A 404 with a code of the service's came from a route, which failed.
    expect(
      await failedWith(
        404,
        JSON.stringify({
          type: "about:blank",
          title: "Not Found",
          status: 404,
          code: "wow.not-found",
        }),
      ),
    ).toHaveProperty("error");
  });

  it("show every view when the settings cannot be read, and read them again later", async () => {
    service(404);
    const services = createCatalogServices(
      undefined,
      new CallerStore(null, new TokenStorage()),
    );
    services.settings.load();
    await vi.waitFor(() =>
      expect(services.settings.get()).toEqual({ status: "failed" }),
    );
    expect(
      services.engine.definitions.get(SOURCES)?.views?.map((view) => view.id),
    ).toContain("unapproved");
    services.settings.load();
    // The pages shown stay so while they are read again.
    expect(services.settings.get()).toEqual({
      status: "failed",
      retrying: true,
    });
  });

  it.each([
    [
      "the web server's",
      {
        type: "about:blank",
        title: "Not Found",
        status: 404,
        detail: "No static resource wow/dataset.",
      },
    ],
    ["a gateway's, with a code of its own", { code: "NOT_FOUND", message: "no route" }],
  ])("say a node without a dataset backend serves none, rather than its 404: %s", async (_whose, body) => {
    // What is answered for a path no route serves.
    service(404, JSON.stringify(body));
    const services = createCatalogServices(
      undefined,
      new CallerStore(null, new TokenStorage()),
    );
    expect(services.serving.get()).toBeNull();
    await expect(services.datasets.refresh()).resolves.toMatchObject({
      datasets: [],
    });
    expect(services.serving.get()).toBe(false);
  });

  it("say a failure with a code as it is: a route answered it", async () => {
    service(
      404,
      JSON.stringify({
        type: "about:blank",
        title: "Not Found",
        status: 404,
        detail: "No such catalog.",
        code: "wow.not-found",
      }),
    );
    const services = createCatalogServices(
      undefined,
      new CallerStore(null, new TokenStorage()),
    );
    await expect(services.datasets.refresh()).rejects.toThrow();
    expect(services.serving.get()).toBeNull();
  });

  it("refresh no token: the data owner signs in again", async () => {
    await expect(
      noRefresh.refresh({ accessToken: "a", refreshToken: "a" }),
    ).rejects.toThrow("sign in again");
  });

  it("send an approval with its caller's token, though another tab signed in as somebody else since", async () => {
    const fetch = service(
      200,
      JSON.stringify(
        commandResultOf({
          type: { context: "analytics-catalog", name: "source" },
          tenantId: "(0)",
          id: "s-1",
        }),
      ),
    );
    const tokens = new TokenStorage();
    const callers = new CallerStore(null, tokens);
    const services = createCatalogServices(tokens, callers);
    const aliceToken = accessToken({ sub: "alice" });
    const bobToken = accessToken({ sub: "bob" });
    callers.signIn(aliceToken);
    // Stores the token where this tab does, and never tells it.
    const otherTab = new TokenStorage({ sharedAcrossTabs: false });
    otherTab.signIn({ accessToken: bobToken, refreshToken: bobToken });
    await services.commands.approveSource("s-1", 3);
    expect(fetch).toHaveBeenCalledTimes(1);
    expect(sent(fetch)).toMatchObject({ Authorization: `Bearer ${aliceToken}` });
    expect(callers.get()?.user).toBe("alice");
    otherTab.destroy();
    tokens.destroy();
  });

  it("keep the next caller signed in when an earlier caller's request answers 401 (#10137)", async () => {
    let answer!: (response: Response) => void;
    const fetch = vi.fn<(url: string, init: RequestInit) => Promise<Response>>(
      () => new Promise<Response>((resolve) => { answer = resolve; }),
    );
    vi.stubGlobal("fetch", fetch);
    const tokens = new TokenStorage();
    const callers = new CallerStore(null, tokens);
    const services = createCatalogServices(tokens, callers);
    const aliceToken = accessToken({ sub: "alice" });
    const bobToken = accessToken({ sub: "bob" });
    callers.signIn(aliceToken);
    const pending = services.datasets.refresh();
    await vi.waitFor(() => expect(fetch).toHaveBeenCalledTimes(1));
    callers.signIn(bobToken);
    answer(
      new Response(cosecProblem("token-expired"), {
        status: 401,
        headers: { "Content-Type": "application/problem+json" },
      }),
    );
    await expect(pending).rejects.toThrow();
    expect(callers.get()).toMatchObject({ user: "bob", via: "cosec" });
    expect(tokens.get()?.access.token).toBe(bobToken);
    expect(callers.signedOut()).toBeNull();
    expect(fetch).toHaveBeenCalledTimes(1);
  });
});
