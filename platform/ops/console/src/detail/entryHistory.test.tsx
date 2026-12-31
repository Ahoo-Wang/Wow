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

import { Fetcher } from "@ahoo-wang/fetcher";
import type { EventStream } from "@ahoo-wang/wow-client";
import { render, screen, within } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { I18nProvider, type Locale } from "@/i18n.tsx";
import { ParkedHistory } from "./ParkedHistory.tsx";
import {
  HISTORY_LIMIT,
  historyOf,
  historySource,
  type HistoryRead,
  type HistorySource,
} from "./entryHistory.ts";

const AT = Date.parse("2026-10-01T08:00:00Z");

const SPEC = { maxRetries: 3, initialBackoff: "PT1M", claimTtl: "PT2M" };

function entry(extra: Record<string, unknown> = {}) {
  return {
    service: "payment-service",
    context: "shop",
    subscription: "Saga.onEvent",
    aggregate: { context: "shop", name: "payment", tenantId: "(0)", id: "p-1" },
    parkingId: "park-1",
    fromVersion: 2,
    reason: "java.net.ConnectException",
    failedAt: AT,
    retries: 0,
    retrySpec: SPEC,
    recoverable: "unknown",
    status: "scheduled",
    recordedAt: AT,
    ...extra,
  };
}

function stream(
  version: number,
  name: string,
  body: unknown,
  operator?: string,
): EventStream {
  return {
    aggregateId: "id",
    tenantId: "(0)",
    version,
    commitTime: AT + version * 60_000,
    commandId: `c-${version}`,
    requestId: `r-${version}`,
    commandType: "t",
    ...(operator
      ? { operator: { id: operator, tenantId: "(0)", actedElsewhere: false } }
      : {}),
    events: [{ name: `ops.parked.${name}`, revision: 1, body }],
  };
}

/** One entry's life: parked, retried, an operator's requests, parked again, resolved. */
const STREAMS: EventStream[] = [
  stream(1, "ParkedRecorded", { entry: entry() }),
  stream(2, "ParkedRecorded", { entry: entry({ retries: 1 }) }),
  stream(3, "ParkedRecorded", {
    entry: entry({
      retries: 1,
      status: "exhausted",
      recoverable: "recoverable",
    }),
  }),
  stream(
    4,
    "ApplyRetrySpecRequested",
    { maxRetries: 5, initialBackoff: "2m" },
    "alice",
  ),
  stream(
    5,
    "MarkRecoverableRequested",
    { recoverable: "unrecoverable" },
    "alice",
  ),
  stream(6, "SkipRequested", {}, "bob"),
  stream(7, "RetryRequested", { reason: "The gateway is back." }, "alice"),
  stream(8, "ParkedRecorded", {
    entry: entry({
      parkingId: "park-2",
      failedAt: AT + 1,
      reason:
        "me.ahoo.wow.kernel.HandlerTimeoutException: timed out after 10000 ms",
    }),
  }),
  stream(9, "ParkedResolved", {
    outcome: "retried",
    resolvedAt: AT + 2,
    parkingId: "park-2",
  }),
  stream(10, "SomethingNew", {}),
];

/** A system event the kernel commits beside the entry's own (wow-client's SystemEvent). */
const TRANSFERRED: EventStream = {
  ...stream(11, "unused", {}),
  events: [
    {
      name: "wow.lifecycle.OwnerTransferred",
      revision: 1,
      body: { ownerId: "o" },
    },
  ],
};

describe("an entry's history", () => {
  it("reads each event as a step, newest first", () => {
    const items = historyOf([...STREAMS].reverse());
    expect(items.map((item) => item.kind)).toEqual([
      "unknown",
      "resolved",
      "parkedAgain",
      "retryRequested",
      "skipRequested",
      "markRecoverableRequested",
      "applyRetrySpecRequested",
      "updated",
      "retried",
      "parked",
    ]);
    const byVersion = Object.fromEntries(
      items.map((item) => [item.version, item]),
    );
    expect(byVersion[1].facts).toEqual({
      status: "scheduled",
      retries: 0,
      maxRetries: 3,
      reason: "java.net.ConnectException",
    });
    expect(byVersion[2].facts).toEqual({
      status: "scheduled",
      retries: 1,
      maxRetries: 3,
    });
    expect(byVersion[3].facts.recoverable).toBe("recoverable");
    expect(byVersion[4].facts).toEqual({ maxRetries: 5, initialBackoff: "2m" });
    expect(byVersion[4].operator).toBe("alice");
    expect(byVersion[6].facts).toEqual({});
    expect(byVersion[7].facts.reason).toBe("The gateway is back.");
    expect(byVersion[9].facts).toEqual({ outcome: "retried" });
    expect(byVersion[10].name).toBe("ops.parked.SomethingNew");
    expect(byVersion[1].at).toBe(AT + 60_000);
  });

  it("tells two parkings of one millisecond apart, and one parking read twice", () => {
    const again = (extra: Record<string, unknown>) =>
      historyOf([
        stream(1, "ParkedRecorded", { entry: entry() }),
        stream(2, "ParkedRecorded", { entry: entry(extra) }),
      ]).find((item) => item.version === 2)?.kind;
    expect(again({ parkingId: "park-2" })).toBe("parkedAgain");
    // When it failed does not name a parking.
    expect(again({ failedAt: AT + 1 })).toBe("updated");
  });

  it("reads an owning service's refusal of the last request (D226)", () => {
    const [refused] = historyOf([
      stream(8, "ActionRefused", {
        requestVersion: 7,
        action: "wow.ledger.RetryParked",
        code: "wow.auth.forbidden",
        reason: "Taken from the ops context's saga alone.",
      }),
    ]);
    expect(refused).toMatchObject({
      kind: "actionRefused",
      facts: {
        refusedAction: "wow.ledger.RetryParked",
        refusalCode: "wow.auth.forbidden",
        reason: "Taken from the ops context's saga alone.",
      },
    });
  });

  it("matches the event names the server sends, system events included", () => {
    const [transferred] = historyOf([TRANSFERRED]);
    expect(transferred).toMatchObject({
      kind: "unknown",
      name: "wow.lifecycle.OwnerTransferred",
    });
    // The short name is not what the server sends: it is not read as a step.
    const short = historyOf([
      {
        ...STREAMS[0],
        events: [{ ...STREAMS[0].events[0], name: "ParkedRecorded" }],
      },
    ]);
    expect(short[0].kind).toBe("unknown");
  });

  it("is read from the entry's event streams", async () => {
    const requests: Request[] = [];
    const fetcher = new Fetcher({ baseURL: "http://ops.test" });
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        requests.push(new Request(input, init));
        return new Response(
          JSON.stringify({ list: STREAMS.slice(0, 1), limited: false }),
          {
            status: 200,
            headers: { "Content-Type": "application/json" },
          },
        );
      }),
    );
    try {
      const { streams, cut } = await historySource(fetcher)("ops-id");
      expect(streams).toHaveLength(1);
      expect(cut).toBe(false);
      const request = requests[0];
      expect(request.url).toBe("http://ops.test/ops/parked/events/query");
      expect(await request.json()).toMatchObject({
        kind: "list",
        limit: HISTORY_LIMIT,
        filter: { field: "aggregateId", value: "ops-id" },
        sort: [{ field: "version", direction: "desc" }],
      });
    } finally {
      vi.unstubAllGlobals();
    }
  });
});

function timeline(
  source: HistorySource,
  locale: Locale = "en",
) {
  render(
    <I18nProvider initial={locale}>
      <ParkedHistory id="ops-id" source={source} />
    </I18nProvider>,
  );
  return screen.getByTestId("parked-history");
}

describe("an entry's timeline", () => {
  it("says what happened, when, and who asked", async () => {
    const section = timeline(async () => ({ streams: STREAMS, cut: false }));
    expect(section).toHaveTextContent("Reading the entry's history…");
    const steps = await within(section).findAllByRole("listitem");
    expect(steps).toHaveLength(STREAMS.length);
    expect(steps[1]).toHaveTextContent("Resolved");
    expect(steps[1]).toHaveTextContent("Retried");
    expect(steps[2]).toHaveTextContent("Parked again");
    expect(steps[2]).toHaveTextContent(
      "me.ahoo.wow.kernel.HandlerTimeoutException: timed out after 10000 ms",
    );
    expect(steps[3]).toHaveTextContent("Retry requested");
    expect(steps[3]).toHaveTextContent("by alice");
    expect(steps[5]).toHaveTextContent("Unrecoverable");
    expect(steps[6]).toHaveTextContent("Max retries 5");
    // Said for a reader, as typed or as stored alike.
    expect(steps[6]).toHaveTextContent("Initial backoff 2 min");
    expect(steps[8]).toHaveTextContent("Retry recorded");
    expect(steps[8]).toHaveTextContent("Attempts 1 of 3");
    expect(steps[9]).toHaveTextContent("Parked");
    expect(steps[9]).toHaveTextContent("v1");
    expect(steps[0]).toHaveTextContent("SomethingNew");
  });

  it("says when there is none, in Chinese too", async () => {
    const section = timeline(
      async () => ({ streams: [], cut: false }),
      "zh-CN",
    );
    expect(await within(section).findByText("没有记录历史。")).toBeVisible();
  });

  it("says why it could not be read", async () => {
    const section = timeline(async () => {
      throw new Error("403 Forbidden");
    });
    expect(await within(section).findByRole("alert")).toHaveTextContent(
      "The history could not be read: 403 Forbidden",
    );
  });

  it("says a failure that is no error as it is", async () => {
    const section = timeline(() => Promise.reject("gone"));
    expect(await within(section).findByRole("alert")).toHaveTextContent("gone");
  });

  it("passes an AbortSignal and aborts in-flight history reads on id switch and unmount (#8365)", async () => {
    const signals: AbortSignal[] = [];
    const source = vi.fn(
      (_id: string, signal?: AbortSignal) =>
        new Promise<HistoryRead>(() => {
          if (signal) signals.push(signal);
        }),
    );
    const { rerender, unmount } = render(
      <I18nProvider initial="en">
        <ParkedHistory id="ops-1" source={source} />
      </I18nProvider>,
    );
    expect(signals).toHaveLength(1);
    expect(signals[0].aborted).toBe(false);

    rerender(
      <I18nProvider initial="en">
        <ParkedHistory id="ops-2" source={source} />
      </I18nProvider>,
    );
    expect(signals).toHaveLength(2);
    expect(signals[0].aborted).toBe(true);
    expect(signals[1].aborted).toBe(false);

    unmount();
    expect(signals[1].aborted).toBe(true);
  });

  it("forwards AbortSignal from historySource to fetch (#8365)", async () => {
    const seen: AbortSignal[] = [];
    const fetcher = new Fetcher({ baseURL: "http://ops.test" });
    vi.stubGlobal(
      "fetch",
      vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
        if (init?.signal) seen.push(init.signal);
        return new Response(JSON.stringify({ list: [], limited: false }), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        });
      }),
    );
    try {
      const controller = new AbortController();
      await historySource(fetcher)("ops-id", controller.signal);
      expect(seen).toHaveLength(1);
      expect(seen[0].aborted).toBe(false);
    } finally {
      vi.unstubAllGlobals();
    }
  });
});
